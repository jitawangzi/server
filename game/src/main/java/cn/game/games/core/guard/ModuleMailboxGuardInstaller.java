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
	/** 是否已完成过一次成功的或不可重试的安装尝试 */
	private static volatile boolean attempted;
	/** 字节码转换器是否已成功注册并完成已加载子类重转换 */
	private static volatile boolean instrumented;
	/** 已注册的字段访问转换器实例 */
	private static volatile ModuleFieldAccessTransformer registeredTransformer;

	private ModuleMailboxGuardInstaller() {
	}

	/**
	 * 若当前运行模式允许则幂等安装模块字段访问字节码守卫。
	 *
	 * @return true 表示字节码守卫已完成安装并激活
	 */
	public static boolean installIfEligible() {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (GuardEnforcementMode.resolveWriteMode(runMode) == GuardEnforcementMode.DISABLED) {
			return false;
		}
		if (instrumented) {
			return true;
		}
		synchronized (INSTALL_LOCK) {
			if (instrumented) {
				return true;
			}
			if (attempted) {
				return false;
			}
			try {
				Instrumentation inst = obtainInstrumentation();
				if (inst == null) {
					// 暂态失败（如临时目录瞬时不可写）不永久锁死，允许后续请求重试
					log.info("未获取到 JVM Instrumentation，模块串行域守卫平滑降级为显式写入口校验");
					return false;
				}
				if (!inst.isRetransformClassesSupported()) {
					attempted = true;
					log.warn("当前 JVM Instrumentation 不支持 retransformClasses，模块串行域守卫降级为显式写入口校验");
					return false;
				}
				ModuleFieldAccessTransformer transformer = registeredTransformer;
				if (transformer == null) {
					transformer = new ModuleFieldAccessTransformer();
					inst.addTransformer(transformer, true);
					registeredTransformer = transformer;
				}
				RetransformResult result = retransformLoadedModuleSubclasses(inst);
				attempted = true;
				if (result.candidateCount > 0 && result.succeededCount == 0) {
					log.warn("模块串行域字节码守卫重转换全部失败 candidates={} failed={}",
							result.candidateCount, result.failedCount);
					return false;
				}
				instrumented = true;
				if (result.failedCount > 0) {
					log.warn("模块串行域字节码守卫安装完成（部分类重转换失败） succeeded={} failed={} candidates={}",
							result.succeededCount, result.failedCount, result.candidateCount);
				} else {
					log.info("模块串行域字节码守卫安装完成 retransformedClasses={}", result.succeededCount);
				}
				return true;
			} catch (Throwable t) {
				log.warn("模块串行域字节码守卫安装失败，已平滑降级为显式写入口校验", t);
				return false;
			}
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

	private static Instrumentation obtainInstrumentation() {
		HotUpdateInstrumentationBridge.ProbeResult probe = HotUpdateInstrumentationBridge.probeAgent();
		if (probe.isPresent()) {
			log.info("模块串行域守卫复用已挂载代理 agent={} mode={}", probe.agentClassName(), probe.attachMode());
			return probe.instrumentation();
		}
		Instrumentation dynamicExisting = DynamicGuardAgentBridge.getInstrumentation();
		if (dynamicExisting != null) {
			return dynamicExisting;
		}
		return selfAttachDynamicAgent();
	}

	private static Instrumentation selfAttachDynamicAgent() {
		VirtualMachine vm = null;
		try {
			Path agentJar = getOrCreateSharedAgentJar();
			String pid = Long.toString(ProcessHandle.current().pid());
			vm = VirtualMachine.attach(pid);
			vm.loadAgent(agentJar.toAbsolutePath().toString());
			return DynamicGuardAgentBridge.getInstrumentation();
		} catch (Throwable t) {
			log.warn("动态自挂载架构守卫 Agent 失败，可能受 -Djdk.attach.allowAttachSelf 限制", t);
			return null;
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
		Path tempDir = Path.of(System.getProperty("java.io.tmpdir"));
		String rawUser = System.getProperty("user.name", "default");
		String safeUser = rawUser.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
		Path targetJar = tempDir.resolve("arch-guard-agent-v1-" + safeUser + ".jar");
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

		Path stagingJar = Files.createTempFile(tempDir, "arch-guard-agent-staging-", ".jar");
		try {
			try (OutputStream os = Files.newOutputStream(stagingJar);
					JarOutputStream jos = new JarOutputStream(os, manifest)) {
				jos.flush();
			}
			try {
				try {
					Files.move(stagingJar, targetJar, StandardCopyOption.ATOMIC_MOVE);
				} catch (AtomicMoveNotSupportedException e) {
					log.warn("当前文件系统不支持原子移动 Agent JAR，回退普通移动 target={}", targetJar, e);
					Files.move(stagingJar, targetJar);
				}
			} catch (IOException e) {
				// 并发进程创建（FileAlreadyExistsException）或 Windows 句柄锁定（AccessDeniedException）时校验并复用已就绪文件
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

	private static boolean isValidAgentJar(Path jarPath, String expectedAgentClass) {
		try {
			// 拒绝符号链接，防止共享 /tmp 目录下同名路径被符号链接劫持
			if (Files.isSymbolicLink(jarPath)
					|| !Files.isRegularFile(jarPath, LinkOption.NOFOLLOW_LINKS)
					|| Files.size(jarPath) <= 0L) {
				return false;
			}
			try (JarFile jarFile = new JarFile(jarPath.toFile())) {
				Manifest manifest = jarFile.getManifest();
				if (manifest == null) {
					return false;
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
			return new RetransformResult(0, 0, 0);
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
		for (int i = 0; i < candidates.size(); i += RETRANSFORM_BATCH_SIZE) {
			int end = Math.min(candidates.size(), i + RETRANSFORM_BATCH_SIZE);
			List<Class<?>> batch = candidates.subList(i, end);
			int[] counts = retransformBatchWithBinarySplit(inst, batch);
			succeeded += counts[0];
			failed += counts[1];
		}
		return new RetransformResult(candidates.size(), succeeded, failed);
	}

	private static int[] retransformBatchWithBinarySplit(Instrumentation inst, List<Class<?>> batch) {
		if (batch.isEmpty()) {
			return new int[] { 0, 0 };
		}
		try {
			inst.retransformClasses(batch.toArray(new Class<?>[0]));
			return new int[] { batch.size(), 0 };
		} catch (Throwable t) {
			if (batch.size() == 1) {
				// 隔离单个类的重转换异常，避免影响其余类完成织入
				log.warn("字节码守卫重转换单类失败，已跳过 class={}", batch.get(0).getName(), t);
				return new int[] { 0, 1 };
			}
			int mid = batch.size() >>> 1;
			int[] left = retransformBatchWithBinarySplit(inst, batch.subList(0, mid));
			int[] right = retransformBatchWithBinarySplit(inst, batch.subList(mid, batch.size()));
			return new int[] { left[0] + right[0], left[1] + right[1] };
		}
	}

	private record RetransformResult(int candidateCount, int succeededCount, int failedCount) {
	}

	private static boolean isRetransformTargetClass(Class<?> clazz) {
		String name = clazz.getName();
		// 与 ModuleFieldAccessTransformer 对齐：非生产态覆盖已加载的 cn.game.games. 类以兜底拦截外部读写非 private 模块字段
		if (name.startsWith("cn.game.games.")) {
			return true;
		}
		if (BasePlayerModule.class.isAssignableFrom(clazz)) {
			return true;
		}
		if (!name.startsWith("cn.game.") || !name.contains("$")) {
			return false;
		}
		try {
			Class<?> nestHost = clazz.getNestHost();
			if (nestHost != null && nestHost != clazz && nestHost != BasePlayerModule.class
					&& BasePlayerModule.class.isAssignableFrom(nestHost)) {
				return true;
			}
		} catch (LinkageError e) {
			log.warn("读取类 NestHost 失败，跳过嵌套类重转换判定 class={}", name, e);
		}
		for (Class<?> enclosing = clazz.getEnclosingClass(); enclosing != null; enclosing = enclosing.getEnclosingClass()) {
			if (enclosing != BasePlayerModule.class && BasePlayerModule.class.isAssignableFrom(enclosing)) {
				return true;
			}
		}
		return false;
	}
}
