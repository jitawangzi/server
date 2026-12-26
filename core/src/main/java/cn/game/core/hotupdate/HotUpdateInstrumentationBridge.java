package cn.game.core.hotupdate;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JVM Instrumentation 桥接实现。
 * <p>
 * 通过 {@link ClassLoader#getSystemClassLoader()} 顺序反射探测：
 * <ol>
 *   <li>本仓零依赖代理：{@code cn.game.hotupdate.agent.HotUpdateAgent}</li>
 *   <li>外部兼容代理：{@code cn.syq.hot.agent.HotUpdateAgent}</li>
 * </ol>
 * 单元测试可通过 {@link #setOverrideForTest(ClassRedefiner)} 注入内存 Fake {@link ClassRedefiner}。
 * </p>
 *
 * @author shuyongqiang
 */
public final class HotUpdateInstrumentationBridge implements ClassRedefiner {

	private static final Logger log = LoggerFactory.getLogger(HotUpdateInstrumentationBridge.class);

	public static final String PRIMARY_AGENT_CLASS = "cn.game.hotupdate.agent.HotUpdateAgent";
	public static final String LEGACY_EXTERNAL_AGENT_CLASS = "cn.syq.hot.agent.HotUpdateAgent";
	private static final List<String> CANDIDATE_AGENT_CLASSES = List.of(
			PRIMARY_AGENT_CLASS,
			LEGACY_EXTERNAL_AGENT_CLASS);

	private static final HotUpdateInstrumentationBridge INSTANCE = new HotUpdateInstrumentationBridge();
	private static volatile ClassRedefiner testOverride;
	/** 串行化原始字节码抓取与恢复重转换生命周期，避免并发 retransform 互相污染热更新基准字节码 */
	private static final Object CAPTURE_LOCK = new Object();
	/** 按类粒度全局引用计数标记正在执行原始字节码抓取的目标类（跨线程可见，防止并发重转换将已织入字节码喂给抓取回调） */
	private static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.util.concurrent.atomic.AtomicInteger> CAPTURING_RAW_BYTECODE_COUNTS =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** 记录退出原始字节码抓取后恢复串行域守卫重转换失败的类名，便于健康检查与单测诊断 */
	private static final java.util.Set<String> FAILED_RECOVERY_CLASSES =
			java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 线程局部记录当前恢复 retransformClasses / redefineClasses 期间守卫转换器内部吞掉异常的类名 */
	private static final ThreadLocal<java.util.Set<String>> ACTIVE_TRANSFORM_FAILURES = new ThreadLocal<>();
	/** 一旦探测到已附加且有效的热更新代理，缓存其不可变探测结果避免重复反射 */
	private static volatile ProbeResult cachedActiveProbe;
	/** 原始字节码抓取结束后用于恢复运行时字节码守卫的可选回调（避免 core 依赖 game，生产/压测态保持 null 零开销） */
	private static volatile java.util.function.Predicate<Class<?>> postCaptureRetransformPredicate;
	/** 热更新 redefineClasses 提交成功后用于刷新运行时守卫元数据缓存的可选回调（防止失败回滚毒化缓存） */
	private static volatile java.util.function.Consumer<ClassDefinition[]> postRedefineCommitHook;

	private HotUpdateInstrumentationBridge() {
	}

	/**
	 * 注册热更新 {@code redefineClasses} 提交成功后的守卫元数据刷新回调。
	 *
	 * @param hook 回调（传 null 表示清除）
	 */
	public static void setPostRedefineCommitHook(java.util.function.Consumer<ClassDefinition[]> hook) {
		postRedefineCommitHook = hook;
	}

	/**
	 * 由运行时字节码守卫转换器在吞掉单类转换异常并返回 {@code null} 时回调登记，
	 * 避免热更新恢复 {@code retransformClasses} 或 {@code redefineClasses} 误判为恢复成功而静默剥离守卫。
	 *
	 * @param className 转换失败的类名（支持内部名 {@code a/b/C} 或全限定名 {@code a.b.C}）
	 */
	public static void reportGuardTransformFailure(String className) {
		java.util.Set<String> failures = ACTIVE_TRANSFORM_FAILURES.get();
		if (failures == null || className == null || className.isBlank()) {
			return;
		}
		failures.add(className);
		failures.add(className.replace('/', '.'));
	}

	/**
	 * 在 {@link #CAPTURE_LOCK} 串行保护下执行字节码重转换操作（固定锁序：{@code INSTALL_LOCK -> CAPTURE_LOCK}），
	 * 防止批量守卫重转换或热更新 {@code redefineClasses} 与原始字节码抓取并发交错。
	 *
	 * @param action 需在抓包锁下执行的操作
	 */
	public static void runUnderCaptureLock(Runnable action) {
		if (action == null) {
			return;
		}
		synchronized (CAPTURE_LOCK) {
			action.run();
		}
	}

	/**
	 * 查询抓包后恢复串行域守卫重转换失败的类名集合只读快照（用于健康检查与单测诊断）。
	 *
	 * @return 恢复失败类名不可变集合
	 */
	public static java.util.Set<String> getFailedRecoveryClasses() {
		return java.util.Set.copyOf(FAILED_RECOVERY_CLASSES);
	}

	/** 清空恢复失败诊断记录（仅供单测隔离使用） */
	public static void clearFailedRecoveryClassesForTest() {
		FAILED_RECOVERY_CLASSES.clear();
	}

	/**
	 * 判断当前 JVM 是否正在执行热更新原始字节码抓取（任意目标类）。
	 *
	 * @return true 表示存在正在抓取的目标类
	 */
	public static boolean isCapturingRawBytecode() {
		return !CAPTURING_RAW_BYTECODE_COUNTS.isEmpty();
	}

	/**
	 * 判断当前 JVM 是否正在抓取指定目标类的原始字节码。
	 * 首次类加载时 {@code classBeingRedefined} 为 {@code null}，始终返回 {@code false}，不影响正常织入。
	 *
	 * @param targetClass 正在被重转换的类（首次加载为 {@code null}）
	 * @return true 表示应仅对当前目标类临时绕过运行时字节码织入
	 */
	public static boolean isCapturingRawBytecode(Class<?> targetClass) {
		if (targetClass == null || CAPTURING_RAW_BYTECODE_COUNTS.isEmpty()) {
			return false;
		}
		java.util.concurrent.atomic.AtomicInteger counter = CAPTURING_RAW_BYTECODE_COUNTS.get(targetClass);
		return counter != null && counter.get() > 0;
	}

	/**
	 * 注册或清除原始字节码抓取完成后的守卫重织判定回调。
	 *
	 * @param predicate 返回 true 时在退出该目标类最外层抓取后重新触发 {@code retransformClasses}
	 */
	public static void setPostCaptureRetransformPredicate(java.util.function.Predicate<Class<?>> predicate) {
		postCaptureRetransformPredicate = predicate;
	}

	public static HotUpdateInstrumentationBridge getInstance() {
		return INSTANCE;
	}

	/**
	 * 获取当前生效的 {@link ClassRedefiner}（测试覆写优先，生产默认返回真实桥接单例）。
	 *
	 * @return 生效的 ClassRedefiner
	 */
	public static ClassRedefiner getActiveRedefiner() {
		ClassRedefiner override = testOverride;
		return override != null ? override : INSTANCE;
	}

	/**
	 * 注入或清除测试用 {@link ClassRedefiner}（传 {@code null} 恢复真实 Instrumentation 桥接）。
	 *
	 * @param override 测试替身或 {@code null}
	 */
	public static void setOverrideForTest(ClassRedefiner override) {
		testOverride = override;
	}

	/**
	 * 探测结果。
	 */
	public record ProbeResult(Instrumentation instrumentation, String agentClassName, String attachMode, long attachedAtEpochMs) {
		public boolean isPresent() {
			return instrumentation != null;
		}
	}

	/**
	 * 启动期探测是否已通过 {@code -javaagent} (premain) 提前挂载代理，若已挂载则更新全局状态并返回 {@code true}。
	 *
	 * @return true 表示已探测到可用 Instrumentation
	 */
	public static boolean detectPremain() {
		ProbeResult probe = probeAgent();
		if (!probe.isPresent()) {
			return false;
		}
		if ("AGENTMAIN".equalsIgnoreCase(probe.attachMode())) {
			HotUpdateRuntimeState.markAgentmainActive(probe.agentClassName(), probe.attachedAtEpochMs());
		} else {
			HotUpdateRuntimeState.markPremainActive(probe.agentClassName(), probe.attachedAtEpochMs());
		}
		return true;
	}

	/**
	 * 动态 Attach 完成后同步最新探测到的代理状态。
	 *
	 * @return true 表示已成功观测到代理持有的 Instrumentation
	 */
	public static boolean syncAfterDynamicAttach() {
		ProbeResult probe = probeAgent();
		if (!probe.isPresent()) {
			return false;
		}
		if ("PREMAIN".equalsIgnoreCase(probe.attachMode())) {
			HotUpdateRuntimeState.markPremainActive(probe.agentClassName(), probe.attachedAtEpochMs());
		} else {
			HotUpdateRuntimeState.markAgentmainActive(probe.agentClassName(), probe.attachedAtEpochMs());
		}
		return true;
	}

	/**
	 * 通过系统类加载器顺序反射探测已挂载的 HotUpdateAgent。
	 *
	 * @return 探测结果
	 */
	public static ProbeResult probeAgent() {
		ProbeResult cached = cachedActiveProbe;
		if (cached != null && cached.isPresent()) {
			return cached;
		}
		ClassLoader sysLoader = ClassLoader.getSystemClassLoader();
		for (String className : CANDIDATE_AGENT_CLASSES) {
			ProbeResult result = probeSingleClass(className, sysLoader);
			if (result.isPresent()) {
				cachedActiveProbe = result;
				return result;
			}
		}
		return new ProbeResult(null, "", "NONE", 0L);
	}

	private static ProbeResult probeSingleClass(String className, ClassLoader loader) {
		if (loader == null) {
			return new ProbeResult(null, "", "NONE", 0L);
		}
		try {
			Class<?> agentClass = Class.forName(className, false, loader);
			Method getInstMethod = agentClass.getMethod("getInstrumentation");
			Object rawInst = getInstMethod.invoke(null);
			if (!(rawInst instanceof Instrumentation inst)) {
				return new ProbeResult(null, "", "NONE", 0L);
			}
			String mode = invokeOptionalString(agentClass, "getAttachMode", "");
			long attachedAt = invokeOptionalLong(agentClass, "getAttachedAtEpochMs", 0L);
			return new ProbeResult(inst, className, mode, attachedAt);
		} catch (ClassNotFoundException | NoClassDefFoundError ignored) {
			return new ProbeResult(null, "", "NONE", 0L);
		} catch (Throwable t) {
			log.debug("反射探测热更新代理类失败 className={}", className, t);
			return new ProbeResult(null, "", "NONE", 0L);
		}
	}

	private static String invokeOptionalString(Class<?> clazz, String methodName, String defaultValue) {
		try {
			Method m = clazz.getMethod(methodName);
			Object val = m.invoke(null);
			return val != null ? String.valueOf(val) : defaultValue;
		} catch (Throwable ignored) {
			return defaultValue;
		}
	}

	private static long invokeOptionalLong(Class<?> clazz, String methodName, long defaultValue) {
		try {
			Method m = clazz.getMethod(methodName);
			Object val = m.invoke(null);
			return val instanceof Number n ? n.longValue() : defaultValue;
		} catch (Throwable ignored) {
			return defaultValue;
		}
	}

	private Instrumentation resolveInstrumentation() {
		ProbeResult probe = probeAgent();
		if (probe.isPresent()) {
			if (HotUpdateRuntimeState.getStatus() == HotUpdateRuntimeState.AttachStatus.NOT_CONFIGURED) {
				if ("AGENTMAIN".equalsIgnoreCase(probe.attachMode())) {
					HotUpdateRuntimeState.markAgentmainActive(probe.agentClassName(), probe.attachedAtEpochMs());
				} else {
					HotUpdateRuntimeState.markPremainActive(probe.agentClassName(), probe.attachedAtEpochMs());
				}
			}
			return probe.instrumentation();
		}
		return null;
	}

	@Override
	public boolean isAvailable() {
		Instrumentation inst = resolveInstrumentation();
		return inst != null && inst.isRedefineClassesSupported();
	}

	@Override
	public String getAttachMode() {
		ProbeResult probe = probeAgent();
		if (probe.isPresent()) {
			if (probe.attachMode() != null && !probe.attachMode().isBlank()) {
				return probe.attachMode();
			}
			String stateMode = HotUpdateRuntimeState.getAttachMode();
			return (stateMode != null && !stateMode.isBlank() && !"NONE".equals(stateMode)) ? stateMode : "PREMAIN";
		}
		return HotUpdateRuntimeState.getAttachMode();
	}

	@Override
	public String getStatusDetail() {
		ProbeResult probe = probeAgent();
		if (probe.isPresent()) {
			Instrumentation inst = probe.instrumentation();
			return "agent=" + probe.agentClassName()
					+ ", mode=" + getAttachMode()
					+ ", redefineSupported=" + inst.isRedefineClassesSupported()
					+ ", retransformSupported=" + inst.isRetransformClassesSupported();
		}
		String lastError = HotUpdateRuntimeState.getLastError();
		String status = HotUpdateRuntimeState.getStatus().name();
		return (lastError == null || lastError.isBlank()) ? status : status + ": " + lastError;
	}

	@Override
	public boolean isRetransformSupported() {
		Instrumentation inst = resolveInstrumentation();
		return inst != null && inst.isRetransformClassesSupported();
	}

	@Override
	public boolean isModifiableClass(Class<?> clazz) {
		if (clazz == null) {
			return false;
		}
		Instrumentation inst = resolveInstrumentation();
		return inst != null && inst.isModifiableClass(clazz);
	}

	@Override
	public Class<?>[] getAllLoadedClasses() {
		Instrumentation inst = resolveInstrumentation();
		if (inst == null) {
			return new Class<?>[0];
		}
		Class<?>[] loaded = inst.getAllLoadedClasses();
		return loaded != null ? loaded : new Class<?>[0];
	}

	@Override
	public byte[] captureCurrentBytecode(Class<?> targetClass, ClassLoader expectedLoader) throws Exception {
		if (targetClass == null) {
			throw new IllegalArgumentException("targetClass 不能为空");
		}
		Instrumentation inst = resolveInstrumentation();
		return captureCurrentBytecodeWithInstrumentation(inst, targetClass, expectedLoader);
	}

	private static byte[] captureCurrentBytecodeWithInstrumentation(
			Instrumentation inst,
			Class<?> targetClass,
			ClassLoader expectedLoader) throws Exception {
		if (targetClass == null) {
			throw new IllegalArgumentException("targetClass 不能为空");
		}
		if (inst == null) {
			throw new IllegalStateException("热更新 Agent 未挂载或 Instrumentation 不可用");
		}
		if (!inst.isRetransformClassesSupported()) {
			throw new IllegalStateException("当前 JVM Instrumentation 不支持 retransformClasses，无法安全捕获实时基线字节码");
		}
		if (!inst.isModifiableClass(targetClass)) {
			throw new IllegalStateException("目标类不可修改 (isModifiableClass=false): " + targetClass.getName());
		}

		final String targetInternalName = targetClass.getName().replace('.', '/');
		final AtomicReference<byte[]> captured = new AtomicReference<>();
		final java.util.concurrent.atomic.AtomicBoolean retransformAttempted = new java.util.concurrent.atomic.AtomicBoolean(false);
		final ClassFileTransformer transformer = new ClassFileTransformer() {
			@Override
			public byte[] transform(
					ClassLoader loader,
					String className,
					Class<?> classBeingRedefined,
					ProtectionDomain protectionDomain,
					byte[] classfileBuffer) {
				if (classBeingRedefined == targetClass || targetInternalName.equals(className)) {
					retransformAttempted.set(true);
				}
				if (loader == expectedLoader
						&& targetInternalName.equals(className)
						&& classfileBuffer != null
						&& classfileBuffer.length > 0) {
					captured.compareAndSet(null, classfileBuffer.clone());
				}
				return null;
			}
		};

		synchronized (CAPTURE_LOCK) {
			java.util.concurrent.atomic.AtomicInteger depthCounter = CAPTURING_RAW_BYTECODE_COUNTS.computeIfAbsent(
					targetClass, ignored -> new java.util.concurrent.atomic.AtomicInteger(0));
			depthCounter.incrementAndGet();
			boolean transformerAdded = false;
			Throwable primary = null;
			try {
				inst.addTransformer(transformer, true);
				transformerAdded = true;
				inst.retransformClasses(targetClass);
			} catch (Throwable t) {
				primary = t;
				throw t;
			} finally {
				if (transformerAdded) {
					inst.removeTransformer(transformer);
				}
				int remaining = depthCounter.decrementAndGet();
				if (remaining <= 0) {
					CAPTURING_RAW_BYTECODE_COUNTS.remove(targetClass, depthCounter);
				}
				// 仅在真正进入过 JVM 重转换回调后退出最外层抓取时，立即触发守卫重织（避免前置拒绝异常触发冗余重转换）
				if (remaining <= 0 && retransformAttempted.get()) {
					java.util.function.Predicate<Class<?>> predicate = postCaptureRetransformPredicate;
					if (predicate != null && predicate.test(targetClass)) {
						Throwable recoveryFailure = null;
						boolean silentTransformFailed = false;
						for (int attempt = 0; attempt < 2; attempt++) {
							java.util.Set<String> prevFailures = ACTIVE_TRANSFORM_FAILURES.get();
							java.util.Set<String> currentFailures = new java.util.HashSet<>();
							ACTIVE_TRANSFORM_FAILURES.set(currentFailures);
							try {
								inst.retransformClasses(targetClass);
								if (currentFailures.contains(targetInternalName)
										|| currentFailures.contains(targetClass.getName())) {
									silentTransformFailed = true;
									recoveryFailure = new IllegalStateException(
											"Guard transformer swallowed exception during recovery retransform: " + targetClass.getName());
									continue;
								}
								FAILED_RECOVERY_CLASSES.remove(targetClass.getName());
								recoveryFailure = null;
								silentTransformFailed = false;
								break;
							} catch (Throwable t) {
								cn.game.core.guard.ArchitectureInvariantError invariant =
										cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
								if (invariant != null) {
									log.error("热更新抓取原始字节码后恢复守卫触发架构不变量违背 class={}", targetClass.getName(), invariant);
									if (primary != null && primary != invariant) {
										invariant.addSuppressed(primary);
									}
									throw invariant;
								}
								recoveryFailure = t;
							} finally {
								if (prevFailures != null) {
									ACTIVE_TRANSFORM_FAILURES.set(prevFailures);
								} else {
									ACTIVE_TRANSFORM_FAILURES.remove();
								}
							}
						}
						if (recoveryFailure != null || silentTransformFailed) {
							FAILED_RECOVERY_CLASSES.add(targetClass.getName());
							log.error("热更新抓取原始字节码后恢复串行域守卫重转换连续失败（已登记降级诊断） class={}",
									targetClass.getName(), recoveryFailure);
						}
					}
				}
			}
		}

		byte[] bytes = captured.get();
		if (bytes == null || bytes.length == 0) {
			throw new IllegalStateException("未能捕获目标类当前生效字节码（类加载器不匹配或 JVM 未回调）: " + targetClass.getName());
		}
		return bytes;
	}

	@Override
	public void redefineClasses(ClassDefinition... definitions) throws Exception {
		if (definitions == null || definitions.length == 0) {
			throw new IllegalArgumentException("definitions 不能为空");
		}
		Instrumentation inst = resolveInstrumentation();
		if (inst == null) {
			throw new IllegalStateException("热更新 Agent 未挂载或 Instrumentation 不可用");
		}
		if (!inst.isRedefineClassesSupported()) {
			throw new IllegalStateException("当前 JVM Instrumentation 不支持 redefineClasses");
		}
		redefineClassesWithInstrumentation(inst, definitions);
	}

	private static void redefineClassesWithInstrumentation(
			Instrumentation inst,
			ClassDefinition... definitions) throws Exception {
		synchronized (CAPTURE_LOCK) {
			java.util.Set<String> prevFailures = ACTIVE_TRANSFORM_FAILURES.get();
			java.util.Set<String> currentFailures = new java.util.HashSet<>();
			ACTIVE_TRANSFORM_FAILURES.set(currentFailures);
			try {
				inst.redefineClasses(definitions);
				java.util.function.Consumer<ClassDefinition[]> commitHook = postRedefineCommitHook;
				if (commitHook != null) {
					try {
						commitHook.accept(definitions);
					} catch (Throwable hookErr) {
						cn.game.core.guard.ArchitectureInvariantError invariant =
								cn.game.core.guard.ArchitectureInvariantError.findInChain(hookErr);
						if (invariant != null) {
							log.error("热更新 redefineClasses 后刷新守卫元数据触发架构不变量违背", invariant);
							throw invariant;
						}
						log.error("热更新 redefineClasses 后刷新守卫元数据钩子异常（继续执行守卫恢复重试检查）", hookErr);
					}
				}
				for (ClassDefinition def : definitions) {
					if (def == null || def.getDefinitionClass() == null) {
						continue;
					}
					Class<?> targetClass = def.getDefinitionClass();
					String dottedName = targetClass.getName();
					String internalName = dottedName.replace('.', '/');
					if (currentFailures.contains(dottedName) || currentFailures.contains(internalName)) {
						boolean recovered = retryGuardRetransformAfterRedefine(inst, targetClass, dottedName, internalName);
						if (recovered) {
							FAILED_RECOVERY_CLASSES.remove(dottedName);
						} else {
							FAILED_RECOVERY_CLASSES.add(dottedName);
							log.error("热更新 redefineClasses 期间串行域守卫转换失败且恢复重试未成功，目标类可能已静默丢失织入（已登记降级诊断） class={}", dottedName);
						}
					} else {
						FAILED_RECOVERY_CLASSES.remove(dottedName);
					}
				}
			} finally {
				if (prevFailures != null) {
					ACTIVE_TRANSFORM_FAILURES.set(prevFailures);
				} else {
					ACTIVE_TRANSFORM_FAILURES.remove();
				}
			}
		}
	}

	private static boolean retryGuardRetransformAfterRedefine(
			Instrumentation inst,
			Class<?> targetClass,
			String dottedName,
			String internalName) {
		if (!inst.isRetransformClassesSupported() || !inst.isModifiableClass(targetClass)) {
			return false;
		}
		java.util.Set<String> prev = ACTIVE_TRANSFORM_FAILURES.get();
		java.util.Set<String> retryFailures = new java.util.HashSet<>();
		ACTIVE_TRANSFORM_FAILURES.set(retryFailures);
		try {
			inst.retransformClasses(targetClass);
			return !retryFailures.contains(dottedName) && !retryFailures.contains(internalName);
		} catch (Throwable t) {
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("热更新 redefineClasses 后恢复守卫触发架构不变量违背 class={}", dottedName, invariant);
				throw invariant;
			}
			log.warn("热更新 redefineClasses 后恢复守卫重试 retransformClasses 异常 class={}", dottedName, t);
			return false;
		} finally {
			if (prev != null) {
				ACTIVE_TRANSFORM_FAILURES.set(prev);
			} else {
				ACTIVE_TRANSFORM_FAILURES.remove();
			}
		}
	}
}
