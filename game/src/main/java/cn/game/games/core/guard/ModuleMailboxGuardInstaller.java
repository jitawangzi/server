package cn.game.games.core.guard;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.tools.attach.VirtualMachine;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.DynamicGuardAgentBridge;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.games.core.BasePlayerModule;

/**
 * 玩家模块串行域字节码守卫安装器。
 * 生产与压测模式首行物理短路；非生产模式优先复用 {@link HotUpdateInstrumentationBridge}，
 * 未预挂载时通过 JDK 25 {@code VirtualMachine.attach} 动态挂载临时最小 Manifest Agent JAR 激活织入。
 */
public final class ModuleMailboxGuardInstaller {

	private static final Logger log = LoggerFactory.getLogger(ModuleMailboxGuardInstaller.class);

	/** 并发安装互斥门闩，避免多个线程在 attach 与 retransform 尚未完成时提前返回未就绪态 */
	private static final Object INSTALL_LOCK = new Object();
	/** 暂态 attach 失败指数退避冷却窗口（纳秒）：30s -> 60s -> 300s，超出后永久降级避免全局锁风暴 */
	private static final long[] RETRY_BACKOFF_NANOS = {
			30_000_000_000L, 60_000_000_000L, 300_000_000_000L
	};
	/** 是否已完成过一次成功的或不可重试的安装尝试 */
	private static volatile boolean attempted;
	/** 是否进入过暂态失败退避窗口（配合 nextRetryNanos 在锁外快速短路） */
	private static volatile boolean waitingBackoff;
	/** 下次允许重试暂态 attach 的单调时间戳（纳秒） */
	private static volatile long nextRetryNanos;
	/** 已累计的暂态失败次数 */
	private static int transientFailures;
	/** 字节码转换器是否已成功注册并完成已加载子类重转换 */
	private static volatile boolean instrumented;
	/** 标识字节码守卫正处于分批重转换安装窗口或已激活（覆盖安装期间并发热更新抓包的恢复竞态） */
	private static volatile boolean installingOrInstrumented;
	/** 已注册的字段访问转换器实例 */
	private static volatile ModuleFieldAccessTransformer registeredTransformer;
	/** 最近一次安装周期内转换或重转换失败的模块/目标类名只读快照（用于部分失败诊断） */
	private static volatile java.util.Set<String> lastModuleFailureClasses = java.util.Set.of();

	/** Instrumentation 获取结果（区分永久性失败与可退避重试的暂态失败） */
	record AttachProbeResult(Instrumentation instrumentation, boolean permanentFailure) {
	}

	private ModuleMailboxGuardInstaller() {
	}

	/**
	 * 若当前运行模式允许则幂等安装模块字段访问字节码守卫。
	 *
	 * @return true 表示字节码守卫已完成安装并激活
	 */
	public static boolean installIfEligible() {
		return installIfEligibleWithProbe(ModuleMailboxGuardInstaller::obtainInstrumentation);
	}

	/**
	 * 使用指定探针执行并发安全、带永久失败熔断与暂态指数退避的安装流程（供单测验证无锁风暴重试行为）。
	 */
	static boolean installIfEligibleWithProbe(java.util.function.Supplier<AttachProbeResult> probe) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (GuardEnforcementMode.resolveWriteMode(runMode) == GuardEnforcementMode.DISABLED) {
			return false;
		}
		if (instrumented) {
			return true;
		}
		// 锁外快速短路：永久失败熔断或处于暂态退避冷却期内时绝不竞争全局 INSTALL_LOCK
		if (attempted || (waitingBackoff && System.nanoTime() - nextRetryNanos < 0L)) {
			return false;
		}
		synchronized (INSTALL_LOCK) {
			if (instrumented) {
				return true;
			}
			if (attempted || (waitingBackoff && System.nanoTime() - nextRetryNanos < 0L)) {
				return false;
			}
			Instrumentation probeResultRefForCleanup = null;
			try {
				AttachProbeResult probeResult = probe.get();
				Instrumentation inst = probeResult != null ? probeResult.instrumentation() : null;
				probeResultRefForCleanup = inst;
				if (inst == null) {
					boolean permanent = probeResult != null && probeResult.permanentFailure();
					recordAttachFailure(permanent);
					return false;
				}
				if (!inst.isRetransformClassesSupported()) {
					attempted = true;
					waitingBackoff = false;
					log.warn("当前 JVM Instrumentation 不支持 retransformClasses，模块串行域守卫降级为显式写入口校验");
					return false;
				}
				ModuleFieldAccessTransformer transformer = registeredTransformer;
				if (transformer == null) {
					transformer = new ModuleFieldAccessTransformer();
					inst.addTransformer(transformer, true);
					registeredTransformer = transformer;
				}
				// 在分批重转换启动前即注册热更新抓包恢复回调，覆盖分批重转换窗口内前序已织入类被并发抓包剥离的竞态
				installingOrInstrumented = true;
				HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(
						clazz -> installingOrInstrumented && clazz != null && isRetransformTargetClass(clazz));
				HotUpdateInstrumentationBridge.setPostRedefineCommitHook(transformer::refreshMetaAfterRedefine);
				RetransformResult result;
				int wovenCount;
				int moduleWovenCount;
				int moduleSucceededCount;
				int moduleFailureCount;
				int otherFailureCount;
				java.util.Set<String> moduleFailureClasses;
				java.util.Set<String> wovenClassNamesForRollback;
				transformer.beginInstallTracking();
				try {
					result = retransformLoadedModuleSubclasses(inst);
				} finally {
					wovenCount = transformer.getInstallWovenCount();
					moduleWovenCount = transformer.getInstallModuleWovenCount();
					moduleSucceededCount = transformer.getInstallModuleSucceededCount();
					moduleFailureCount = transformer.getInstallModuleFailureCount();
					otherFailureCount = transformer.getInstallOtherFailureCount();
					moduleFailureClasses = transformer.getInstallModuleFailureClasses();
					wovenClassNamesForRollback = transformer.getInstallAllWovenClassesSnapshot();
					transformer.endInstallTracking();
				}
				int transformFailureCount = moduleFailureCount + otherFailureCount;
				java.util.Set<String> mergedFailureClasses = new java.util.LinkedHashSet<>(moduleFailureClasses);
				mergedFailureClasses.addAll(result.failedClasses());
				lastModuleFailureClasses = mergedFailureClasses.isEmpty()
						? java.util.Set.of()
						: java.util.Collections.unmodifiableSet(mergedFailureClasses);
				attempted = true;
				waitingBackoff = false;
				boolean allFailedByException = result.candidateCount > 0 && result.succeededCount == 0;
				// TEST/CHECK（FAIL_FAST）下任意 BasePlayerModule 子类织入失败即熔断，避免部分静默丢守卫；DEV（WARN_ONLY）保持全失败熔断
				boolean failFastMode = !runMode.isDev();
				boolean moduleGuardBroken = failFastMode
						? moduleFailureCount > 0
						: (moduleFailureCount > 0 && moduleWovenCount == 0);
				if (allFailedByException || moduleGuardBroken) {
					installingOrInstrumented = false;
					inst.removeTransformer(transformer);
					registeredTransformer = null;
					HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(null);
					HotUpdateInstrumentationBridge.setPostRedefineCommitHook(null);
					int restoredCount = rollbackWovenClassesOnCircuitBreak(inst, wovenClassNamesForRollback);
					log.error("模块串行域字节码守卫重转换失败已熔断并移除转换器 failFast={} candidates={} succeeded={} failed={} woven={} restoredAfterRollback={} moduleWoven={} moduleSucceeded={} moduleFailures={} moduleFailureClasses={} otherFailures={}",
							failFastMode, result.candidateCount, result.succeededCount, result.failedCount, wovenCount, restoredCount, moduleWovenCount, moduleSucceededCount, moduleFailureCount, lastModuleFailureClasses, otherFailureCount);
					return false;
				}
				instrumented = true;
				if (result.failedCount > 0 || transformFailureCount > 0) {
					log.warn("模块串行域字节码守卫安装完成（部分类重转换失败） succeeded={} failed={} candidates={} woven={} moduleFailures={} moduleFailureClasses={} otherFailures={}",
							result.succeededCount, result.failedCount, result.candidateCount, wovenCount, moduleFailureCount, lastModuleFailureClasses, otherFailureCount);
				} else {
					log.info("模块串行域字节码守卫安装完成 retransformedClasses={} wovenClasses={}",
							result.succeededCount, wovenCount);
				}
				return true;
			} catch (Throwable t) {
				if (!instrumented && registeredTransformer != null) {
					installingOrInstrumented = false;
					ModuleFieldAccessTransformer leaked = registeredTransformer;
					registeredTransformer = null;
					HotUpdateInstrumentationBridge.setPostCaptureRetransformPredicate(null);
					HotUpdateInstrumentationBridge.setPostRedefineCommitHook(null);
					try {
						// best-effort 清理已挂载但尚未激活成功的转换器，防止状态不一致与对象残留
						if (probeResultRefForCleanup != null) {
							probeResultRefForCleanup.removeTransformer(leaked);
						}
					} catch (Throwable cleanupErr) {
						log.warn("安装异常后移除残留字节码转换器失败", cleanupErr);
					}
				}
				recordAttachFailure(isPermanentAttachFailure(t));
				log.warn("模块串行域字节码守卫安装失败，已平滑降级为显式写入口校验", t);
				return false;
			}
		}
	}

	private static int rollbackWovenClassesOnCircuitBreak(Instrumentation inst, java.util.Set<String> wovenInternalNames) {
		if (inst == null || wovenInternalNames == null || wovenInternalNames.isEmpty() || !inst.isRetransformClassesSupported()) {
			return 0;
		}
		List<Class<?>> toRestore = new ArrayList<>();
		for (Class<?> loaded : inst.getAllLoadedClasses()) {
			if (loaded == null || !inst.isModifiableClass(loaded)) {
				continue;
			}
			String internalName = loaded.getName().replace('.', '/');
			if (wovenInternalNames.contains(internalName)) {
				toRestore.add(loaded);
			}
		}
		int restored = 0;
		for (Class<?> clazz : toRestore) {
			try {
				inst.retransformClasses(clazz);
				restored++;
			} catch (Throwable rollbackErr) {
				log.warn("字节码守卫熔断回滚单个已织入类失败 class={}", clazz.getName(), rollbackErr);
			}
		}
		return restored;
	}

	private static void recordAttachFailure(boolean permanent) {
		if (permanent || transientFailures >= RETRY_BACKOFF_NANOS.length) {
			attempted = true;
			waitingBackoff = false;
			log.warn("模块串行域字节码守卫已熔断永久降级为显式写入口校验 permanent={} transientFailures={}",
					permanent, transientFailures);
			return;
		}
		long backoffNanos = RETRY_BACKOFF_NANOS[transientFailures++];
		nextRetryNanos = System.nanoTime() + backoffNanos;
		waitingBackoff = true;
		log.info("未获取到 JVM Instrumentation，模块串行域守卫平滑降级并进入退避冷却 retryInSec={} attempt={}/{}",
				backoffNanos / 1_000_000_000L, transientFailures, RETRY_BACKOFF_NANOS.length);
	}

	private static boolean isPermanentAttachFailure(Throwable t) {
		java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Throwable cursor = t; cursor != null && visited.add(cursor); cursor = cursor.getCause()) {
			if (cursor instanceof NoClassDefFoundError
					|| cursor instanceof ClassNotFoundException
					|| cursor instanceof UnsupportedOperationException
					|| cursor instanceof com.sun.tools.attach.AttachNotSupportedException) {
				return true;
			}
			String msg = cursor.getMessage();
			if (msg != null && (msg.contains("Can not attach to current VM")
					|| msg.contains("allowAttachSelf")
					|| msg.contains("Operation not permitted"))) {
				return true;
			}
		}
		return false;
	}

	/** 供单测隔离验证失败熔断与退避状态机 */
	static void resetAttachStateForTest() {
		synchronized (INSTALL_LOCK) {
			attempted = false;
			waitingBackoff = false;
			nextRetryNanos = 0L;
			transientFailures = 0;
		}
	}

	/**
	 * 查询字节码守卫是否已真正完成转换器注册及已加载类重转换。
	 *
	 * @return true 表示字节码守卫已激活就绪
	 */
	public static boolean isBytecodeGuardInstrumented() {
		return instrumented;
	}

	/**
	 * 取得当前已注册的转换器实例（仅供内部诊断或单测核验）。
	 *
	 * @return 转换器实例，未安装时返回 null
	 */
	public static ModuleFieldAccessTransformer getRegisteredTransformer() {
		return registeredTransformer;
	}

	/**
	 * 查询最近一次安装周期内转换或重转换失败的模块/目标类名只读集合（用于部分失败可观测诊断）。
	 *
	 * @return 失败类名不可变集合
	 */
	public static java.util.Set<String> getLastModuleFailureClasses() {
		return lastModuleFailureClasses;
	}

	private static AttachProbeResult obtainInstrumentation() {
		HotUpdateInstrumentationBridge.ProbeResult probe = HotUpdateInstrumentationBridge.probeAgent();
		if (probe.isPresent()) {
			log.info("模块串行域守卫复用已挂载代理 agent={} mode={}", probe.agentClassName(), probe.attachMode());
			return new AttachProbeResult(probe.instrumentation(), false);
		}
		Instrumentation dynamicExisting = DynamicGuardAgentBridge.getInstrumentation();
		if (dynamicExisting != null) {
			return new AttachProbeResult(dynamicExisting, false);
		}
		return selfAttachDynamicAgent();
	}

	private static AttachProbeResult selfAttachDynamicAgent() {
		VirtualMachine vm = null;
		try {
			Path agentJar = getOrCreateSharedAgentJar();
			String pid = Long.toString(ProcessHandle.current().pid());
			vm = VirtualMachine.attach(pid);
			vm.loadAgent(agentJar.toAbsolutePath().toString());
			Instrumentation attached = DynamicGuardAgentBridge.getInstrumentation();
			if (attached == null) {
				log.warn("动态自挂载 Agent 返回但 Instrumentation 为空（可能存在类加载器隔离），按永久失败降级");
				return new AttachProbeResult(null, true);
			}
			return new AttachProbeResult(attached, false);
		} catch (Throwable t) {
			boolean permanent = isPermanentAttachFailure(t);
			log.warn("动态自挂载架构守卫 Agent 失败 permanent={}，可能受 -Djdk.attach.allowAttachSelf 限制", permanent, t);
			return new AttachProbeResult(null, permanent);
		} finally {
			if (vm != null) {
				try {
					vm.detach();
				} catch (IOException e) {
					log.warn("动态自挂载架构守卫 Agent 后 detach 异常", e);
				}
			}
		}
	}

	/**
	 * 获取或原子创建固定版本名的共享最小 Manifest Agent JAR，避免 Windows 句柄锁定导致临时目录无限堆积。
	 *
	 * @return 可用于 {@link VirtualMachine#loadAgent(String)} 的 JAR 路径
	 * @throws IOException 临时文件写入或移动失败时抛出
	 */
	private static Path getOrCreateSharedAgentJar() throws IOException {
		Path baseTempDir = Path.of(System.getProperty("java.io.tmpdir"));
		String rawUser = System.getProperty("user.name", "default");
		String safeUser = rawUser.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
		String userHash = shortSha256Hex(rawUser);
		// 使用按原始用户名哈希隔离的私有子目录（POSIX 下收紧为 0700），防止共享 /tmp 劫持与用户名归一化碰撞
		Path userDir = baseTempDir.resolve("arch-guard-agent-" + safeUser + "-" + userHash);
		ensurePrivateUserDirectory(userDir);
		Path targetJar = userDir.resolve("arch-guard-agent-v1.jar");
		String expectedAgentClass = DynamicGuardAgentBridge.class.getName();
		if (isValidAgentJar(targetJar, expectedAgentClass)) {
			return targetJar;
		}
		Manifest manifest = new Manifest();
		Attributes attrs = manifest.getMainAttributes();
		attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
		attrs.putValue("Agent-Class", expectedAgentClass);
		attrs.putValue("Can-Redefine-Classes", "true");
		attrs.putValue("Can-Retransform-Classes", "true");

		Path stagingJar = Files.createTempFile(userDir, "arch-guard-agent-staging-", ".jar");
		try {
			try (OutputStream os = Files.newOutputStream(stagingJar);
					JarOutputStream jos = new JarOutputStream(os, manifest)) {
				jos.flush();
			}
			applyStrictPosixPermissions(stagingJar, false);
			verifyNoGroupOrWorldWriteIfPosix(stagingJar);
			try {
				try {
					Files.move(stagingJar, targetJar, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				} catch (AtomicMoveNotSupportedException e) {
					log.warn("当前文件系统不支持原子移动 Agent JAR，回退普通移动 target={}", targetJar, e);
					Files.move(stagingJar, targetJar, StandardCopyOption.REPLACE_EXISTING);
				}
			} catch (IOException e) {
				// 并发进程创建（FileAlreadyExistsException）或 Windows 句柄锁定（AccessDeniedException）时校验属主、权限与条目后复用
				if (isValidAgentJar(targetJar, expectedAgentClass)) {
					log.warn("共享 Agent JAR 已被并发进程创建或占用，校验通过后直接复用 target={}", targetJar, e);
				} else {
					throw e;
				}
			}
			return targetJar;
		} finally {
			try {
				Files.deleteIfExists(stagingJar);
			} catch (IOException e) {
				log.warn("清理 Agent JAR 暂存文件失败 path={}", stagingJar, e);
			}
		}
	}

	private static void ensurePrivateUserDirectory(Path userDir) throws IOException {
		if (Files.isSymbolicLink(userDir)) {
			throw new IOException("拒绝使用符号链接作为架构守卫 Agent 临时目录: " + userDir);
		}
		if (!Files.exists(userDir, LinkOption.NOFOLLOW_LINKS)) {
			Files.createDirectories(userDir);
		} else if (!Files.isDirectory(userDir, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("架构守卫 Agent 临时路径不是目录: " + userDir);
		}
		verifyCurrentOwnerIfSupported(userDir);
		applyStrictPosixPermissions(userDir, true);
		verifyNoGroupOrWorldWriteIfPosix(userDir);
	}

	private static void verifyCurrentOwnerIfSupported(Path path) throws IOException {
		if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			return;
		}
		String expectedOwner = System.getProperty("user.name");
		if (expectedOwner == null || expectedOwner.isBlank()) {
			return;
		}
		String actualOwner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).getName();
		if (!expectedOwner.equals(actualOwner)) {
			throw new IOException("架构守卫 Agent 临时路径属主不匹配 path=" + path + " actual=" + actualOwner + " expected=" + expectedOwner);
		}
	}

	private static void applyStrictPosixPermissions(Path path, boolean directory) {
		if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			return;
		}
		try {
			String spec = directory ? "rwx------" : "rw-------";
			Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(spec));
		} catch (IOException | RuntimeException e) {
			log.warn("设置架构守卫 Agent 临时路径 POSIX 权限失败 path={}", path, e);
		}
	}

	private static void verifyNoGroupOrWorldWriteIfPosix(Path path) throws IOException {
		if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			return;
		}
		java.util.Set<java.nio.file.attribute.PosixFilePermission> perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
		if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
				|| perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) {
			throw new IOException("架构守卫 Agent 临时路径存在非安全写权限 path=" + path + " perms=" + perms);
		}
	}

	private static String shortSha256Hex(String input) {
		try {
			java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return java.util.HexFormat.of().formatHex(hash).substring(0, 8);
		} catch (java.security.NoSuchAlgorithmException e) {
			log.warn("计算用户名 SHA-256 哈希失败，回退默认标识", e);
			return Integer.toHexString(input.hashCode());
		}
	}

	private static boolean isValidAgentJar(Path jarPath, String expectedAgentClass) {
		try {
			// 拒绝符号链接，防止共享 /tmp 目录下同名路径被符号链接劫持
			if (Files.isSymbolicLink(jarPath)
					|| !Files.isRegularFile(jarPath, LinkOption.NOFOLLOW_LINKS)
					|| Files.size(jarPath) <= 0L) {
				return false;
			}
			verifyCurrentOwnerIfSupported(jarPath);
			verifyNoGroupOrWorldWriteIfPosix(jarPath);
			try (JarFile jarFile = new JarFile(jarPath.toFile())) {
				Manifest manifest = jarFile.getManifest();
				if (manifest == null) {
					return false;
				}
				// 仅允许最小 Manifest JAR（禁止夹带任何 .class 或额外资源，防止 loadAgent 污染系统 classpath）
				java.util.Enumeration<java.util.jar.JarEntry> entries = jarFile.entries();
				while (entries.hasMoreElements()) {
					String entryName = entries.nextElement().getName();
					if (!"META-INF/MANIFEST.MF".equals(entryName) && !"META-INF/".equals(entryName)) {
						log.warn("检测到共享 Agent JAR 含非预期条目，拒绝复用 path={} entry={}", jarPath, entryName);
						return false;
					}
				}
				Attributes attrs = manifest.getMainAttributes();
				return expectedAgentClass.equals(attrs.getValue("Agent-Class"))
						&& "true".equalsIgnoreCase(attrs.getValue("Can-Retransform-Classes"));
			}
		} catch (IOException e) {
			log.warn("校验共享 Agent JAR Manifest 失败，将尝试重建 path={}", jarPath, e);
			return false;
		}
	}

	private static final int RETRANSFORM_BATCH_SIZE = 64;

	private static RetransformResult retransformLoadedModuleSubclasses(Instrumentation inst) {
		Class<?>[] loadedClasses = inst.getAllLoadedClasses();
		if (loadedClasses == null || loadedClasses.length == 0) {
			return new RetransformResult(0, 0, 0, java.util.Set.of());
		}
		List<Class<?>> candidates = new ArrayList<>();
		for (Class<?> clazz : loadedClasses) {
			if (clazz == null || clazz == BasePlayerModule.class || clazz.isInterface() || clazz.isArray() || clazz.isPrimitive()) {
				continue;
			}
			if (!isRetransformTargetClass(clazz) || !inst.isModifiableClass(clazz)) {
				continue;
			}
			candidates.add(clazz);
		}
		int succeeded = 0;
		int failed = 0;
		java.util.Set<String> failedClasses = new java.util.LinkedHashSet<>();
		for (int i = 0; i < candidates.size(); i += RETRANSFORM_BATCH_SIZE) {
			int end = Math.min(candidates.size(), i + RETRANSFORM_BATCH_SIZE);
			List<Class<?>> batch = candidates.subList(i, end);
			int[] counts = retransformBatchWithBinarySplit(inst, batch, failedClasses);
			succeeded += counts[0];
			failed += counts[1];
		}
		return new RetransformResult(candidates.size(), succeeded, failed, failedClasses);
	}

	private static int[] retransformBatchWithBinarySplit(
			Instrumentation inst,
			List<Class<?>> batch,
			java.util.Set<String> failedClasses) {
		if (batch.isEmpty()) {
			return new int[] { 0, 0 };
		}
		final Throwable[] failureHolder = new Throwable[1];
		// 严格保持 INSTALL_LOCK -> CAPTURE_LOCK 锁序，避免批量重转换与热更新 captureCurrentBytecode 交错竞态
		HotUpdateInstrumentationBridge.runUnderCaptureLock(() -> {
			try {
				inst.retransformClasses(batch.toArray(new Class<?>[0]));
			} catch (Throwable t) {
				failureHolder[0] = t;
			}
		});
		if (failureHolder[0] == null) {
			return new int[] { batch.size(), 0 };
		}
		Throwable t = failureHolder[0];
		if (batch.size() == 1) {
			// 隔离单个类的重转换异常，避免影响其余类完成织入，同时记录失败类名便于上层诊断
			String failedName = batch.get(0).getName();
			failedClasses.add(failedName);
			log.warn("字节码守卫重转换单类失败，已跳过 class={}", failedName, t);
			return new int[] { 0, 1 };
		}
		int mid = batch.size() >>> 1;
		int[] left = retransformBatchWithBinarySplit(inst, batch.subList(0, mid), failedClasses);
		int[] right = retransformBatchWithBinarySplit(inst, batch.subList(mid, batch.size()), failedClasses);
		return new int[] { left[0] + right[0], left[1] + right[1] };
	}

	private record RetransformResult(int candidateCount, int succeededCount, int failedCount, java.util.Set<String> failedClasses) {
	}

	private static boolean isRetransformTargetClass(Class<?> clazz) {
		if (clazz == BasePlayerModule.class) {
			return false;
		}
		String internalName = clazz.getName().replace('.', '/');
		// 与 ModuleFieldAccessTransformer.transform 保持完全一致的过滤范围，并跳过基类与生产守卫类自身
		return internalName.startsWith(ModuleFieldAccessTransformer.TARGET_PACKAGE_PREFIX_INTERNAL)
				&& !ModuleFieldAccessTransformer.isProductionGuardClass(internalName);
	}
}
