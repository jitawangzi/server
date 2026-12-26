package cn.game.games.core.guard.mutation;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.DynamicGuardAgentBridge;
import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.games.core.guard.ModuleMailboxGuardInstaller;

/**
 * JDK 25 同进程零依赖内存热变异核心编排引擎。
 * <p>
 * 执行契约：
 * <ul>
 *   <li>生产与压测模式（{@code PRODUCTION}/{@code PRESSURE}）首行物理硬阻断（{@code EX-01}）；</li>
 *   <li>先在未变异原版字节码上运行验证探针，基线未绿或零测试执行时立即 Fail-Closed 终止（{@code EX-02}）；</li>
 *   <li>对变异算子产出的任何 {@link LinkageError} 或 {@link OutOfMemoryError} 执行 Fail-Closed 硬报错，绝不误记为假杀死；</li>
 *   <li>复用第一阶段 {@link ModuleMailboxGuardInstaller} 与 {@link DynamicGuardAgentBridge} 的共享 {@link Instrumentation} 句柄，
 *       实现与第一阶段运行时架构守卫（{@code ModuleFieldAccessTransformer} + {@code RequestInvariantAuditor}）同场协同反证；</li>
 *   <li>在最外层 {@code finally} 无条件卸载变异转换器并重转换全部目标类，100% 恢复原始生产字节码（{@code INV-05}）；
 *       若异常路径下还原失败，将其作为 suppressed 异常附着透出。</li>
 * </ul>
 * </p>
 */
public final class InJvmMutationEngine {

	private static final Logger log = LoggerFactory.getLogger(InJvmMutationEngine.class);

	/** 全局进程内变异互斥锁，防止并发测试会话同时重转换同一 JVM 类定义 */
	private static final Object ENGINE_LOCK = new Object();

	private InJvmMutationEngine() {
	}

	/**
	 * 按给定配置执行完整内存热变异反证流程并返回结构化报告。
	 *
	 * @param config 变异门禁配置
	 * @return 结构化变异门禁报告
	 */
	public static MutationGateReport execute(MutationGateConfig config) {
		if (config == null) {
			throw new IllegalArgumentException("MutationGateConfig 不能为空");
		}
		ServerContext ctx = ServerContext.getInstance();
		RunMode runMode = ctx != null ? ctx.getRunMode() : null;
		if (runMode == RunMode.PRODUCTION || runMode == RunMode.PRESSURE) {
			throw new IllegalStateException("严禁在生产或压测模式下运行内存字节码热变异引擎 runMode=" + runMode);
		}

		synchronized (ENGINE_LOCK) {
			Instrumentation inst = acquireInstrumentationOrThrow();
			Set<Class<?>> uniqueTargets = new LinkedHashSet<>(config.targetClasses());
			for (Class<?> target : uniqueTargets) {
				if (target.isInterface() || target.isAnnotation() || target.isArray() || target.isPrimitive()) {
					throw new IllegalArgumentException("变异目标类必须是具体可实例化/可执行类: " + target.getName());
				}
				if (!inst.isModifiableClass(target)) {
					throw new IllegalStateException("目标类在当前 JVM 中不可重转换 (isModifiableClass=false): " + target.getName());
				}
			}

			// 基线前置核验：未变异状态下目标测试必须真实运行且 100% 全绿
			long baselineStart = System.nanoTime();
			VerificationProbe.ProbeExecutionResult baselineResult = config.probe().execute();
			long baselineDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - baselineStart);
			if (!baselineResult.passed()) {
				throw new IllegalStateException(
						"BASELINE_TEST_FAILED: 启动变异前原版字节码基线测试未通过 failingCase="
								+ baselineResult.failingCaseName(),
						baselineResult.failureThrowable());
			}
			if (baselineResult.executedCases() <= 0) {
				throw new IllegalStateException(
						"ZERO_TESTS_EXECUTED: 基线探针实际执行的测试方法数为 0，拒绝产生假绿灯 probe="
								+ config.probe().getProbeName());
			}

			MutationClassFileTransformer transformer = new MutationClassFileTransformer();
			boolean transformerAdded = false;
			boolean restoredCleanly = false;
			Throwable primaryFailure = null;
			List<MutantOutcome> outcomes = new ArrayList<>();

			try {
				inst.addTransformer(transformer, true);
				transformerAdded = true;

				// 阶段一：在真实转换链位置执行零修改发现扫描，枚举全部目标类的变异点
				List<ClassBoundMutant> scheduled = new ArrayList<>();
				for (Class<?> targetClass : uniqueTargets) {
					transformer.beginDiscovery(
							targetClass,
							config.allowedTargetMethods(),
							config.enabledOperators());
					inst.retransformClasses(targetClass);
					if (transformer.getLastTransformError() != null) {
						throw new IllegalStateException(
								"枚举目标类字节码变异点失败: " + targetClass.getName(),
								transformer.getLastTransformError());
					}
					List<MutationPoint> classPoints = selectMutantsWithinBudget(
							transformer.getDiscoveredPoints(),
							config.maxMutantsPerClass());
					for (MutationPoint mp : classPoints) {
						scheduled.add(new ClassBoundMutant(targetClass, mp));
					}
				}

				if (scheduled.isEmpty() && config.failOnZeroMutants()) {
					throw new IllegalStateException(
							"ZERO_MUTANTS_DISCOVERED: 目标类未发现任何可变异业务指令，请核查 targetClasses/allowedTargetMethods 配置");
				}

				// 阶段二：逐个变异点单点热替换、运行首败短路探针并立即复位
				Class<?> currentlyMutatedClass = null;
				for (ClassBoundMutant item : scheduled) {
					if (currentlyMutatedClass != null && currentlyMutatedClass != item.targetClass()) {
						transformer.clearToIdle();
						inst.retransformClasses(currentlyMutatedClass);
						currentlyMutatedClass = null;
					}

					MutationPoint mp = item.point();
					transformer.activateMutant(item.targetClass(), mp);
					inst.retransformClasses(item.targetClass());
					currentlyMutatedClass = item.targetClass();

					if (transformer.getLastTransformError() != null || !transformer.isActiveMutantApplied()) {
						throw new IllegalStateException(
								"MUTATION_NOT_APPLIED: 变异点未能成功织入生效 mutantId=" + mp.mutantId(),
								transformer.getLastTransformError());
					}

					long mutantStart = System.nanoTime();
					MutationExecutionWatchdog.arm(config.perMutantTimeoutMillis());
					VerificationProbe.ProbeExecutionResult probeRes;
					boolean watchdogTimedOut;
					try {
						probeRes = config.probe().execute();
					} finally {
						watchdogTimedOut = MutationExecutionWatchdog.disarm();
					}
					long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mutantStart);

					if (probeRes.passed()) {
						if (watchdogTimedOut) {
							outcomes.add(new MutantOutcome(
									mp,
									MutationStatus.TIMED_OUT,
									config.probe().getProbeName(),
									"MutationTimeoutError: 看门狗定时器在探针阻塞或吞异常返回前已触发超时中断",
									false,
									elapsedMs));
						} else {
							outcomes.add(new MutantOutcome(
									mp,
									MutationStatus.SURVIVED,
									"",
									"全部 " + probeRes.executedCases() + " 个断言单元均未捕获该变异",
									false,
									elapsedMs));
						}
					} else {
						Throwable err = probeRes.failureThrowable();
						Throwable infraDefect = findInvalidBytecodeOrJvmDefect(err);
						if (infraDefect != null) {
							throw new IllegalStateException(
									"INVALID_MUTANT_BYTECODE: 变异算子产出了非法字节码、链接冲突或 JVM 内存耗尽（严禁计为假杀死） mutantId=" + mp.mutantId(),
									infraDefect);
						}
						// 仅按主异常 cause 链判定 TIMED_OUT，避免 @Test 正常断言失败后 @AfterEach 超时附着 suppressed 将 KILLED 误降级为 TIMED_OUT
						if (isPrimaryCauseTimeout(err, watchdogTimedOut)) {
							outcomes.add(new MutantOutcome(
									mp,
									MutationStatus.TIMED_OUT,
									probeRes.failingCaseName(),
									summarizeThrowable(err),
									false,
									elapsedMs));
						} else {
							boolean archKill = ArchitectureInvariantError.findInChain(err) != null;
							outcomes.add(new MutantOutcome(
									mp,
									MutationStatus.KILLED,
									probeRes.failingCaseName(),
									summarizeThrowable(err),
									archKill,
									elapsedMs));
						}
					}
				}
			} catch (RuntimeException e) {
				primaryFailure = e;
				throw e;
			} catch (Error e) {
				primaryFailure = e;
				throw e;
			} catch (Exception e) {
				RuntimeException wrapped = new IllegalStateException("执行内存热变异过程发生异常", e);
				primaryFailure = wrapped;
				throw wrapped;
			} finally {
				MutationExecutionWatchdog.disarm();
				transformer.clearToIdle();
				if (transformerAdded) {
					try {
						inst.removeTransformer(transformer);
					} catch (Throwable removeErr) {
						log.error("移除变异字节码转换器失败", removeErr);
						if (primaryFailure != null) {
							primaryFailure.addSuppressed(removeErr);
						}
					}
				}
				boolean allRestored = true;
				for (Class<?> targetClass : uniqueTargets) {
					try {
						inst.retransformClasses(targetClass);
					} catch (Throwable restoreErr) {
						allRestored = false;
						log.error("变异测试收尾还原目标类原始字节码失败 class={}", targetClass.getName(), restoreErr);
						if (primaryFailure != null) {
							primaryFailure.addSuppressed(restoreErr);
						}
					}
				}
				restoredCleanly = allRestored;
			}

			MutationGateReport report = new MutationGateReport(
					config,
					baselineResult.executedCases(),
					baselineDurationMs,
					outcomes,
					restoredCleanly);
			log.info(report.formatCleanRoomDiagnosticReport());
			return report;
		}
	}

	/**
	 * 当设置单类采样预算上限时，优先 100% 保留全部高危游戏领域变异点（{@code CRITICAL}），再均匀选取标准变异点。
	 */
	private static List<MutationPoint> selectMutantsWithinBudget(List<MutationPoint> all, int maxPerClass) {
		if (maxPerClass <= 0 || all.size() <= maxPerClass) {
			return all;
		}
		List<MutationPoint> critical = new ArrayList<>();
		List<MutationPoint> standard = new ArrayList<>();
		for (MutationPoint p : all) {
			if (p.operator().isCritical()) {
				critical.add(p);
			} else {
				standard.add(p);
			}
		}
		List<MutationPoint> selected = new ArrayList<>(critical);
		int remaining = maxPerClass - selected.size();
		if (remaining > 0 && !standard.isEmpty()) {
			if (standard.size() <= remaining) {
				selected.addAll(standard);
			} else {
				double step = (double) standard.size() / (double) remaining;
				for (int i = 0; i < remaining; i++) {
					int idx = Math.min(standard.size() - 1, (int) Math.floor(i * step));
					selected.add(standard.get(idx));
				}
			}
		}
		return selected;
	}

	private static Instrumentation acquireInstrumentationOrThrow() {
		// 优先触发第一阶段守卫安装器，复用其用户隔离共享 Agent JAR 并激活串行域守卫同场协同校验
		ModuleMailboxGuardInstaller.installIfEligible();
		HotUpdateInstrumentationBridge.ProbeResult probe = HotUpdateInstrumentationBridge.probeAgent();
		if (probe.isPresent() && probe.instrumentation().isRetransformClassesSupported()) {
			return probe.instrumentation();
		}
		Instrumentation dynamic = DynamicGuardAgentBridge.getInstrumentation();
		if (dynamic != null && dynamic.isRetransformClassesSupported()) {
			return dynamic;
		}
		throw new IllegalStateException(
				"未能获取支持 retransformClasses 的 JVM Instrumentation，请确认测试启动参数包含 -XX:+EnableDynamicAgentLoading -Djdk.attach.allowAttachSelf=true");
	}

	/**
	 * 全图 DFS 递归扫描 {@code cause} 与嵌套 {@code suppressed} 异常链，捕获任意 {@link LinkageError} 或 {@link OutOfMemoryError}。
	 * 注意 {@link StackOverflowError} 可能是无限递归变异的合法触发结果，不归类为非法字节码错误。
	 */
	private static Throwable findInvalidBytecodeOrJvmDefect(Throwable root) {
		return dfsFind(root, Collections.newSetFromMap(new IdentityHashMap<>()));
	}

	private static Throwable dfsFind(Throwable cur, Set<Throwable> visited) {
		if (cur == null || !visited.add(cur)) {
			return null;
		}
		if (cur instanceof LinkageError || cur instanceof OutOfMemoryError) {
			return cur;
		}
		Throwable fromCause = dfsFind(cur.getCause(), visited);
		if (fromCause != null) {
			return fromCause;
		}
		for (Throwable sup : cur.getSuppressed()) {
			Throwable fromSup = dfsFind(sup, visited);
			if (fromSup != null) {
				return fromSup;
			}
		}
		return null;
	}

	/**
	 * 检查主异常 {@code cause} 链是否因看门狗超时或看门狗中断失败；
	 * 同时处理被测代码捕获 {@link InterruptedException}/{@link MutationTimeoutError} 后重新包装并丢失 {@code cause} 的场景
	 * （包含测试层 {@code catch (Throwable t) { Assertions.fail("...: " + t.getMessage()); }} 未传 cause 但消息含超时特征的场景）：
	 * 当看门狗已真实超时且主异常并非独立业务断言/架构守卫失败时，统一归类为 {@code TIMED_OUT}（防止逃逸 {@code maxTimedOutRatio} 门禁）；
	 * 若主异常链中明确存在与超时无关的 {@link AssertionError} 或 {@link ArchitectureInvariantError}，则保留为 {@code KILLED}（避免 teardown 超时误降级）。
	 */
	private static boolean isPrimaryCauseTimeout(Throwable root, boolean watchdogTimedOut) {
		Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		boolean hasAssertionOrArchFailure = false;
		boolean assertionMessageMentionsTimeout = false;
		for (Throwable cur = root; cur != null && visited.add(cur); cur = cur.getCause()) {
			if (cur instanceof MutationTimeoutError) {
				return true;
			}
			if (watchdogTimedOut && cur instanceof InterruptedException) {
				return true;
			}
			if (cur instanceof AssertionError || cur instanceof ArchitectureInvariantError) {
				hasAssertionOrArchFailure = true;
				String msg = cur.getMessage();
				if (watchdogTimedOut && msg != null
						&& (msg.contains("MutationTimeoutError")
								|| msg.contains("看门狗")
								|| msg.contains("sleep interrupted"))) {
					assertionMessageMentionsTimeout = true;
				}
			}
		}
		if (watchdogTimedOut && assertionMessageMentionsTimeout) {
			return true;
		}
		return watchdogTimedOut && !hasAssertionOrArchFailure;
	}

	private static String summarizeThrowable(Throwable t) {
		if (t == null) {
			return "";
		}
		ArchitectureInvariantError archErr = ArchitectureInvariantError.findInChain(t);
		if (archErr != null) {
			return "[KILLED_BY_ARCH_GUARD] " + archErr.getClass().getSimpleName() + ": " + archErr.getMessage();
		}
		String msg = t.getMessage();
		return msg == null || msg.isBlank()
				? t.getClass().getSimpleName()
				: (t.getClass().getSimpleName() + ": " + (msg.length() > 160 ? msg.substring(0, 160) + "..." : msg));
	}

	private record ClassBoundMutant(Class<?> targetClass, MutationPoint point) {
	}
}
