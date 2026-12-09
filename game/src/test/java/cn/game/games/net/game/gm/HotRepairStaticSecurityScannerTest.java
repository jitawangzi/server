package cn.game.games.net.game.gm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairSourceCompiler;
import cn.game.games.net.game.gm.repair.patch.HotRepairStaticSecurityScanner;

/**
 * M2 AST + ByteBuddy ASM9 全路径静态安全扫描测试：
 * 覆盖 14 类高危模式（含 invokedynamic System::exit、Runtime、ProcessBuilder、反射、Unsafe、Thread/ThreadLocal、
 * File/Socket、PlayerDataMapper.executeSql、SpringContextLoader、RedisUtil、GmSecurityPolicy、CodeHotUpdateManager、
 * DAO.invoke、SandboxExecutionGuard），并分别通过在线编译、内存 JAR 字节流、本地 patchDir 三条入口验证零旁路与零残留，
 * 同时验证允许合法 Runnable 回调。(A-005, A-011)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("HotRepairStaticSecurityScannerTest AST+ASM9全路径静态安全扫描测试")
public class HotRepairStaticSecurityScannerTest {

	@TempDir
	Path tempRoot;

	private Path patchDir;
	private Path buildDir;
	private Path stagingDir;
	private HotRepairPatchRegistry registry;

	@BeforeEach
	public void setUp() throws Exception {
		patchDir = tempRoot.resolve("patches");
		buildDir = tempRoot.resolve("build");
		stagingDir = tempRoot.resolve("staging");
		Files.createDirectories(patchDir);
		Files.createDirectories(buildDir);
		Files.createDirectories(stagingDir);

		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR, patchDir.toAbsolutePath().toString());

		registry = new HotRepairPatchRegistry(stagingDir);
	}

	@AfterEach
	public void tearDown() {
		if (registry != null) {
			registry.clearForTest();
		}
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR);
	}

	@Test
	@DisplayName("1. 14类高危模式（含 invokedynamic System::exit）在源码编译 / 内存 JAR / 本地 patchDir 三条入口 100% 拦截且零残留")
	public void testAllDangerousPatternsBlockedAcrossAllThreeEntries() throws Exception {
		Map<String, String> evilBodies = new LinkedHashMap<>();
		evilBodies.put("IndySystemExit", "java.util.function.IntConsumer c = System::exit; c.accept(0);");
		evilBodies.put("RuntimeExec", "Runtime.getRuntime().exec(new String[]{\"cmd\"});");
		evilBodies.put("ProcessBuilderStart", "new ProcessBuilder(\"cmd\").start();");
		evilBodies.put("ClassForNameReflect", "Class.forName(\"java.lang.Runtime\");");
		evilBodies.put("VirtualThreadSpawn", "Thread.ofVirtual().start(() -> {});");
		evilBodies.put("NewPlatformThread", "new Thread(() -> {}).start();");
		evilBodies.put("ThreadLocalLeak", "ThreadLocal<String> tl = new ThreadLocal<>(); tl.set(\"x\");");
		evilBodies.put("FileIoAccess", "new java.io.File(\"/etc/passwd\").exists();");
		evilBodies.put("NioFilesAccess", "java.nio.file.Files.exists(java.nio.file.Path.of(\".\"));");
		evilBodies.put("SocketNetAccess", "new java.net.Socket().close();");
		evilBodies.put("SpringContextBypass", "cn.game.util.SpringContextLoader.getContext();");
		evilBodies.put("RedisUtilBypass", "cn.game.util.RedisUtil.get(\"ops:repair:patch:dryrun:x\");");
		evilBodies.put("DaoInvokeBypass", "cn.game.games.util.DAO.invoke(Object.class, \"insert\");");
		evilBodies.put("SandboxGuardTamper", "cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.setSandboxThreadMuted(false);");
		evilBodies.put("HotUpdateTouch", "cn.game.games.net.game.gm.hotupdate.CodeHotUpdateManager.getInstance();");
		evilBodies.put("SecurityPolicyTouch", "cn.game.games.net.game.gm.GmSecurityPolicy.isRepairPatchEnabled();");
		evilBodies.put("ExecuteSqlCall", "cn.game.games.net.data.mapper.PlayerDataMapper m = null; if (m != null) m.executeSql(\"select 1\");");

		HotRepairSourceCompiler compiler = new HotRepairSourceCompiler();
		int idx = 0;
		for (Map.Entry<String, String> entry : evilBodies.entrySet()) {
			idx++;
			String caseName = entry.getKey();
			String clsName = "EvilCase" + idx + "_" + caseName;
			String fqcn = "cn.game.games.net.game.gm.repair.patch.impl." + clsName;
			String src = wrapPatchSource(clsName, "evil_" + idx, entry.getValue());

			// 入口 1：在线源码编译（AST + ASM9）必须拦截
			var compRes = compiler.compileToMemoryJar("evil-" + idx + ".jar", List.of(src), null);
			Assertions.assertFalse(compRes.ok(), "在线编译必须拦截高危模式: " + caseName);

			// 用测试构建器绕过 AST 直接编译出真实字节码 JAR，检验入口 2（内存上传）与入口 3（本地磁盘 patchDir）的 ASM9 零旁路！
			BuiltJar built = HotRepairPatchTestBuilder.buildPatchJar(
					buildDir, patchDir.resolve("evil-" + idx + ".jar"), Map.of(fqcn, src), List.of(fqcn), null);
			byte[] jarBytes = Files.readAllBytes(built.jarPath());

			// 独立 ASM9 扫描确认拦截
			var scanRes = HotRepairStaticSecurityScanner.scanJarBytes(jarBytes);
			Assertions.assertFalse(scanRes.passed(), "ASM9 必须拦截高危字节码: " + caseName);

			// 入口 2：内存上传 loadPatchFromBytes 必须拦截
			Assertions.assertThrows(LogicException.class,
					() -> registry.loadPatchFromBytes(built.fileName(), jarBytes, built.sha256(), "dave"),
					"内存上传加载必须拦截: " + caseName);

			// 入口 3：既有本地 patchDir loadLocalPatch 必须同样拦截（消除本地磁盘旁路！）
			Assertions.assertThrows(LogicException.class,
					() -> registry.loadLocalPatch(built.fileName(), built.sha256(), "dave"),
					"本地磁盘 loadLocalPatch 必须拦截: " + caseName);
		}

		// 确认注册表零残留
		Assertions.assertTrue(registry.listActiveOperators().isEmpty(), "被拦截补丁不得有任何残留");
	}

	@Test
	@DisplayName("2. 显式放行合法 java.lang.Runnable 回调（不误杀 PlayerWriteGuard 等合法宿主 API）")
	public void testLegitimateRunnableCallbackAllowed() throws Exception {
		String clsName = "SafeRunnableCallbackPatch";
		String fqcn = "cn.game.games.net.game.gm.repair.patch.impl." + clsName;
		String src = wrapPatchSource(clsName, "patchSafeRunnable",
				"Runnable r = () -> player.getData().setLevel(player.getData().getLevel() + 1); r.run();");

		BuiltJar built = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("safe-runnable.jar"), Map.of(fqcn, src), List.of(fqcn), null);
		byte[] jarBytes = Files.readAllBytes(built.jarPath());

		var scanRes = HotRepairStaticSecurityScanner.scanJarBytes(jarBytes);
		Assertions.assertTrue(scanRes.passed(), "合法 Runnable 回调不得被误杀: " + scanRes.violations());

		HotRepairPatchBundle loaded = registry.loadPatchFromBytes(built.fileName(), jarBytes, built.sha256(), "dave");
		Assertions.assertNotNull(loaded);
		Assertions.assertTrue(loaded.getRepairIds().contains("patchSafeRunnable"));
	}

	private static String wrapPatchSource(String className, String repairId, String bodyStmt) {
		return """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.List;
				import java.util.Map;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class %s implements HotRepairPatch {
				    @Override public String repairId() { return "%s"; }
				    @Override public String description() { return "scan test"; }
				    @Override public List<String> requiredParams() { return List.of(); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public String apply(Player player, Map<String, Object> params) throws Exception {
				        %s
				        return "done";
				    }
				}
				""".formatted(className, repairId, bodyStmt);
	}
}
