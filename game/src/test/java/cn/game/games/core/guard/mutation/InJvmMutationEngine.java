package cn.game.games.core.guard.mutation;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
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
 *   <li>复用第一阶段 {@link ModuleMailboxGuardInstaller} 与 {@link DynamicGuardAgentBridge} 的共享 {@link Instrumentation} 句柄，
 *       实现与第一阶段运行时架构守卫（{@code ModuleFieldAccessTransformer} + {@code RequestInvariantAuditor}）同场协同反证；</li>
 *   <li>在最外层 {@code finally} 无条件卸载变异转换器并重转换全部目标类，100% 恢复原始生产字节码（{@code INV-05}）。</li>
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
		RunMode runMode = ServerContext.getInstance().getRunMode();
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
					List<MutationPoint> classPoints = selectMutantswithinBudget(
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
					try {
						probeRes = config.probe().execute();
					} finally {
						MutationExecutionWatchdog.disarm();
					}
					long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - mutantStart);

					if (probeRes.passed()) {
						outcomes.add(new MutantOutcome(
								mp,
								MutationStatus.SURVIVED,
								"",
								"全部 " + probeRes.executedCases() + " 个断言单元均未捕获该变异",
								false,
								elapsedMs));
					} else {
						Throwable err = probeRes.failureThrowable();
						LinkageError linkageDefect = findBytecodeLinkageDefect(err);
						if (linkageDefect != null) {
							throw new IllegalStateException(
									"INVALID_MUTANT_BYTECODE: 变异算子产出了非法字节码或链接冲突（严禁计为假杀死） mutantId=" + mp.mutantId(),
									linkageDefect);
						}
						if (containsTimeoutInChain(err)) {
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
				throw e;
			} catch (Exception e) {
				throw new IllegalStateException("执行内存热变异过程发生异常", e);
			} finally {
				MutationExecutionWatchdog.disarm();
				transformer.clearToIdle();
				if (transformerAdded) {
					try {
						inst.removeTransformer(transformer);
					} catch (Throwable removeErr) {
						log.error("移除变异字节码转换器失败", removeErr);
					}
				}
				boolean allRestored = true;
				for (Class<?> targetClass : uniqueTargets) {
					try {
						inst.retransformClasses(targetClass);
					} catch (Throwable restoreErr) {
						allRestored = false;
						log.error("变异测试收尾还原目标类原始字节码失败 class={}", targetClass.getName(), restoreErr);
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
	private static List<MutationPoint> selectMutantswithinBudget(List<MutationPoint> all, int maxPerClass) {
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
		List<MutationPoint> selected = new ArrayList<>( critical );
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

	private static LinkageError findBytecodeLinkageDefect(Throwable t) {
		Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Throwable cur = t; cur != null && visited.add(cur); cur = cur.getCause()) {
			if (cur instanceof VerifyError || cur instanceof ClassFormatError || cur instanceof IncompatibleClassChangeError) {
				return (LinkageError) cur;
			}
			for (Throwable sup : cur.getSuppressed()) {
				if (sup instanceof VerifyError || sup instanceof ClassFormatError || sup instanceof IncompatibleClassChangeError) {
					return (LinkageError) sup;
				}
			}
		}
		return null;
	}

	private static boolean containsTimeoutInChain(Throwable t) {
		Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Throwable cur = t; cur != null && visited.add(cur); cur = cur.getCause()) {
			if (cur instanceof MutationTimeoutError) {
				return true;
			}
			for (Throwable sup : cur.getSuppressed()) {
				if (sup instanceof MutationTimeoutError) {
					return true;
				}
			}
		}
		return false;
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
