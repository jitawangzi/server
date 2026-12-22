package cn.game.games.core.guard;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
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
	/** 是否已完成过一次安装尝试 */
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
			attempted = true;
			try {
				Instrumentation inst = obtainInstrumentation();
				if (inst == null) {
					log.info("未获取到 JVM Instrumentation，模块串行域守卫平滑降级为显式写入口校验");
					return false;
				}
				if (!inst.isRetransformClassesSupported()) {
					log.warn("当前 JVM Instrumentation 不支持 retransformClasses，模块串行域守卫降级为显式写入口校验");
					return false;
				}
				ModuleFieldAccessTransformer transformer = new ModuleFieldAccessTransformer();
				inst.addTransformer(transformer, true);
				registeredTransformer = transformer;
				int retransformedCount = retransformLoadedModuleSubclasses(inst);
				instrumented = true;
				log.info("模块串行域字节码守卫安装完成 retransformedSubclasses={}", retransformedCount);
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
		Path tempJar = null;
		VirtualMachine vm = null;
		try {
			tempJar = createMinimalAgentJar();
			String pid = Long.toString(ProcessHandle.current().pid());
			vm = VirtualMachine.attach(pid);
			vm.loadAgent(tempJar.toAbsolutePath().toString());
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
			if (tempJar != null) {
				tempJar.toFile().deleteOnExit();
			}
		}
	}

	private static Path createMinimalAgentJar() throws IOException {
		Manifest manifest = new Manifest();
		Attributes attrs = manifest.getMainAttributes();
		attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
		attrs.putValue("Agent-Class", DynamicGuardAgentBridge.class.getName());
		attrs.putValue("Can-Redefine-Classes", "true");
		attrs.putValue("Can-Retransform-Classes", "true");

		Path jarPath = Files.createTempFile("arch-guard-agent-", ".jar");
		try (OutputStream os = Files.newOutputStream(jarPath);
				JarOutputStream jos = new JarOutputStream(os, manifest)) {
			jos.flush();
		}
		jarPath.toFile().deleteOnExit();
		return jarPath;
	}

	private static int retransformLoadedModuleSubclasses(Instrumentation inst) {
		Class<?>[] loadedClasses = inst.getAllLoadedClasses();
		if (loadedClasses == null || loadedClasses.length == 0) {
			return 0;
		}
		int count = 0;
		for (Class<?> clazz : loadedClasses) {
			if (clazz == null || clazz == BasePlayerModule.class || clazz.isInterface()) {
				continue;
			}
			if (!BasePlayerModule.class.isAssignableFrom(clazz)) {
				continue;
			}
			if (!inst.isModifiableClass(clazz)) {
				continue;
			}
			try {
				inst.retransformClasses(clazz);
				count++;
			} catch (Throwable t) {
				// 隔离单个类的重转换异常，避免影响其余模块子类完成织入
				log.warn("字节码守卫重转换单类失败，已跳过 class={}", clazz.getName(), t);
			}
		}
		return count;
	}
}
