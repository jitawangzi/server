package cn.game.games.net.game.gm;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.exception.LogicException;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClassLoader;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchState;
import cn.game.util.ObjUtil;

/**
 * 热补丁隔离加载器、安全预扫描、碰撞防护与非阻塞排空卸载单元测试 (A-001, A-002)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("HotRepairPatchLoaderTest 隔离补丁加载与排空卸载测试")
public class HotRepairPatchLoaderTest {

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
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR, patchDir.toAbsolutePath().toString());
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_PACKAGE_PREFIX);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_MAX_BYTES);

		registry = new HotRepairPatchRegistry(stagingDir);
	}

	@AfterEach
	public void tearDown() {
		if (registry != null) {
			registry.clearForTest();
		}
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_PACKAGE_PREFIX);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_MAX_BYTES);
	}

	@Test
	@DisplayName("1. 开关默认关闭 Fail-Closed 与包白名单前缀强校验")
	public void testFailClosedWhenDisabledAndPackagePrefixValidation() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("valid-disabled.jar"), "DisabledCheckPatch", "patchDisabledCheck");

		// 默认关闭
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		Assertions.assertFalse(GmSecurityPolicy.isRepairPatchEnabled());
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin"));
		assertStagingEmpty();

		// 显式 false 同样拒绝
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "false");
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin"));

		// 非法白名单包前缀全部拒绝
		List<String> forbiddenPrefixes = List.of(
				"", "   ", "no.trailing.dot",
				"java.lang.", "javax.crypto.", "sun.misc.", "jdk.internal.",
				"io.vertx.core.", "org.springframework.context.", "cn.game.core.base.",
				"cn.game.", "cn.game.games.net.game.gm.repair.", "cn.game.games.net.game.gm.repair.patch.");
		for (String bad : forbiddenPrefixes) {
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> GmSecurityPolicy.validateRepairPatchPackagePrefix(bad),
					"非法包前缀必须被拒绝: " + bad);
		}
		// 合法默认前缀与自定义子包允许
		Assertions.assertDoesNotThrow(() -> GmSecurityPolicy.validateRepairPatchPackagePrefix(GmSecurityPolicy.DEFAULT_REPAIR_PATCH_PACKAGE_PREFIX));
		Assertions.assertDoesNotThrow(() -> GmSecurityPolicy.validateRepairPatchPackagePrefix("cn.game.games.net.game.gm.repair.patch.hotfix."));
	}

	@Test
	@DisplayName("2. 路径穿越、非 .jar、符号链接逃逸与坏 SHA-256 精确拦截且零残留")
	public void testPathTraversalSymlinkAndBadSha256Rejected() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("good.jar"), "GoodShaPatch", "patchGoodSha");

		// 路径穿越与非法文件名
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch("../good.jar", jar.sha256(), "admin"));
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch("sub/good.jar", jar.sha256(), "admin"));
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch("sub\\good.jar", jar.sha256(), "admin"));
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch("notajar.txt", jar.sha256(), "admin"));

		// 坏 SHA-256（格式非法与摘要不匹配）
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch(jar.fileName(), "short", "admin"));
		String wrongSha = "0".repeat(64);
		Assertions.assertThrows(LogicException.class, () -> registry.loadLocalPatch(jar.fileName(), wrongSha, "admin"));
		assertStagingEmpty();

		// 符号链接逃逸测试（若当前 Windows 环境具备符号链接创建权限）
		Path outsideJar = tempRoot.resolve("outside-secret.jar");
		BuiltJar outBuilt = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, outsideJar, "OutsideSecretPatch", "patchOutsideSecret");
		Path symlinkInPatchDir = patchDir.resolve("symlink-escape.jar");
		boolean symlinkCreated = false;
		try {
			Files.createSymbolicLink(symlinkInPatchDir, outsideJar);
			symlinkCreated = true;
		} catch (Throwable ignored) {
			// Windows 无管理员/开发者模式时跳过符号链接物理创建，其余路径校验已完整覆盖
		}
		if (symlinkCreated) {
			List<Map<String, Object>> scanned = registry.listAvailableJars();
			Assertions.assertTrue(scanned.stream().noneMatch(m -> "symlink-escape.jar".equals(m.get("fileName"))),
					"只读扫描必须过滤逃逸符号链接");
			Assertions.assertThrows(LogicException.class,
					() -> registry.loadLocalPatch("symlink-escape.jar", outBuilt.sha256(), "admin"),
					"符号链接逃逸必须被拦截");
			assertStagingEmpty();
		}
	}

	@Test
	@DisplayName("3. JAR 预扫描拦截越权包名、Multi-Release、module-info、非法 SPI、空 affectedModules 与内置算子重名")
	public void testJarPrescanSecurityAndCollisionGuards() throws Exception {
		// 3a: 越权包名类
		String evilFqcn = "com.attacker.evil.EvilPatch";
		String evilSrc = """
				package com.attacker.evil;
				import java.util.*;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class EvilPatch implements HotRepairPatch {
				    public String repairId() { return "evilOp"; }
				    public String description() { return "evil"; }
				    public List<String> requiredParams() { return List.of(); }
				    public List<String> optionalParams() { return List.of(); }
				    public List<String> affectedModules() { return List.of("PlayerData"); }
				    public String apply(Player p, Map<String, Object> params) { return "bad"; }
				}
				""";
		BuiltJar evilPkgJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("evil-pkg.jar"), Map.of(evilFqcn, evilSrc), List.of(evilFqcn), null);
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(evilPkgJar.fileName(), evilPkgJar.sha256(), "admin"));

		// 3b: Multi-Release META-INF/versions 绕过
		String validFqcn = "cn.game.games.net.game.gm.repair.patch.impl.MrBypassPatch";
		String validSrc = validPatchSource("MrBypassPatch", "patchMrBypass", "List.of(\"PlayerData\")");
		BuiltJar mrJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("mr-bypass.jar"), Map.of(validFqcn, validSrc), List.of(validFqcn),
				Map.of("META-INF/versions/17/cn/game/games/net/game/gm/repair/patch/impl/MrBypassPatch.class", new byte[] { 1, 2, 3 }));
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(mrJar.fileName(), mrJar.sha256(), "admin"));

		// 3c: module-info.class 拦截
		BuiltJar modInfoJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("mod-info.jar"), Map.of(validFqcn, validSrc), List.of(validFqcn),
				Map.of("module-info.class", new byte[] { 1, 2, 3 }));
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(modInfoJar.fileName(), modInfoJar.sha256(), "admin"));

		// 3d: 非目标 SPI 服务文件拦截
		BuiltJar badSpiJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("bad-spi.jar"), Map.of(validFqcn, validSrc), List.of(validFqcn),
				Map.of("META-INF/services/java.lang.Runnable", "cn.game.games.net.game.gm.repair.patch.impl.Fake".getBytes(StandardCharsets.UTF_8)));
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(badSpiJar.fileName(), badSpiJar.sha256(), "admin"));

		// 3e: SPI 声明越权类名拦截
		BuiltJar badSpiClassJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("bad-spi-cls.jar"), Map.of(validFqcn, validSrc), List.of("java.lang.String"), null);
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(badSpiClassJar.fileName(), badSpiClassJar.sha256(), "admin"));

		// 3f: 空 affectedModules() 拦截
		String emptyModFqcn = "cn.game.games.net.game.gm.repair.patch.impl.EmptyModPatch";
		BuiltJar emptyModJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("empty-mod.jar"),
				Map.of(emptyModFqcn, validPatchSource("EmptyModPatch", "patchEmptyMod", "List.of()")),
				List.of(emptyModFqcn), null);
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(emptyModJar.fileName(), emptyModJar.sha256(), "admin"));

		// 3g: 与内置算子及历史别名重名拦截（tdlv / fixQuestState / stuck_battle / dataFix）
		for (String reserved : List.of("tdlv", "fixQuestState", "stuck_battle", "dataFix")) {
			String clsName = "Collide_" + reserved + "_Patch";
			String fqcn = "cn.game.games.net.game.gm.repair.patch.impl." + clsName;
			BuiltJar colJar = HotRepairPatchTestBuilder.buildPatchJar(
					buildDir, patchDir.resolve("collide-" + reserved + ".jar"),
					Map.of(fqcn, validPatchSource(clsName, reserved, "List.of(\"PlayerData\")")),
					List.of(fqcn), null);
			Assertions.assertThrows(LogicException.class,
					() -> registry.loadLocalPatch(colJar.fileName(), colJar.sha256(), "admin"),
					"与内置算子/别名重名必须拒绝: " + reserved);
		}
		assertStagingEmpty();
	}

	@Test
	@DisplayName("4. Parent-First 复用宿主类、在途执行 CountDownLatch 并发排空、Windows 源 JAR 可删除与 ClassLoader GC 回收")
	public void testParentFirstDrainingUnloadWindowsDeleteAndGc() throws Exception {
		// 构造一个支持通过静态钩子? 不，使用 params 传递 CountDownLatch 实现零静态泄漏的在途排空测试！
		String fqcn = "cn.game.games.net.game.gm.repair.patch.impl.BlockingDrainPatch";
		String src = """
				package cn.game.games.net.game.gm.repair.patch.impl;

				import java.util.List;
				import java.util.Map;
				import java.util.concurrent.CountDownLatch;
				import java.util.concurrent.TimeUnit;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;

				public class BlockingDrainPatch implements HotRepairPatch {
				    @Override
				    public String repairId() { return "patchDrainTest"; }
				    @Override
				    public String description() { return "在途排空并发测试补丁"; }
				    @Override
				    public List<String> requiredParams() { return List.of(); }
				    @Override
				    public List<String> optionalParams() { return List.of(); }
				    @Override
				    public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override
				    public String apply(Player player, Map<String, Object> params) throws Exception {
				        CountDownLatch entered = (CountDownLatch) params.get("entered");
				        CountDownLatch release = (CountDownLatch) params.get("release");
				        if (entered != null) { entered.countDown(); }
				        if (release != null) { release.await(5, TimeUnit.SECONDS); }
				        return "hostPlayerSame=" + (Player.class.getClassLoader() == player.getClass().getClassLoader());
				    }
				}
				""";

		BuiltJar jar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("drain-test.jar"), Map.of(fqcn, src), List.of(fqcn), null);

		// 扫描目录验证可见且不加载类
		List<Map<String, Object>> available = registry.listAvailableJars();
		Assertions.assertEquals(1, available.size());
		Assertions.assertEquals(jar.sha256(), available.get(0).get("sha256"));

		// 加载补丁并验证 Parent-First
		HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin");
		Assertions.assertEquals(HotRepairPatchState.ACTIVE, bundle.getState());
		Path stagingJarPath = bundle.getStagingJar();
		Assertions.assertTrue(Files.exists(stagingJarPath));

		WeakReference<HotRepairPatchClassLoader> clRef = new WeakReference<>(bundle.getClassLoader());
		Assertions.assertSame(bundle.getClassLoader(), bundle.getOperator("patchDrainTest").getInstance().getClass().getClassLoader());
		Assertions.assertNotSame(bundle.getClassLoader(), Player.class.getClassLoader(), "Player 必须由父加载器加载 (Parent-First)");

		// 启动在途执行线程
		PlayerData pd = new PlayerData();
		ObjUtil.setDefaultValue(pd);
		pd.setPlayerId(10001L);
		Player player = new Player(pd);

		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicReference<String> execOut = new AtomicReference<>();
		AtomicReference<Throwable> execErr = new AtomicReference<>();

		Thread inFlightThread = Thread.ofVirtual().start(() -> {
			HotRepairPatchRegistry.AcquireResult acq = registry.tryAcquire("patchDrainTest", jar.sha256());
			Assertions.assertTrue(acq.isOk());
			try {
				Map<String, Object> p = new LinkedHashMap<>();
				p.put("entered", entered);
				p.put("release", release);
				execOut.set(acq.getEntry().getInstance().apply(player, p));
			} catch (Throwable t) {
				execErr.set(t);
			} finally {
				registry.release(acq.getBundle());
			}
		});

		Assertions.assertTrue(entered.await(3, TimeUnit.SECONDS), "在途执行应进入 apply()");
		Assertions.assertEquals(1, bundle.getInFlightCount());

		// 触发排空卸载：必须毫秒级非阻塞返回 DRAINING
		long unloadStartNs = System.nanoTime();
		HotRepairPatchRegistry.UnloadResult unloadRes = registry.unloadLocalPatch(bundle.getPatchId(), "admin");
		long unloadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - unloadStartNs);
		Assertions.assertTrue(unloadRes.isOk());
		Assertions.assertTrue(unloadMs < 500, "排空卸载绝不能阻塞等待在途执行，实际耗时=" + unloadMs + "ms");
		Assertions.assertEquals(HotRepairPatchState.DRAINING, bundle.getState());

		// DRAINING 期间拒绝新执行与同名重载
		HotRepairPatchRegistry.AcquireResult rejectedNew = registry.tryAcquire("patchDrainTest", jar.sha256());
		Assertions.assertFalse(rejectedNew.isOk());
		Assertions.assertTrue(rejectedNew.getMessage().contains("DRAINING"));
		Assertions.assertThrows(LogicException.class,
				() -> registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin"),
				"DRAINING 期间禁止同名补丁重载");

		// 放行在途执行，验证自动异步转 UNLOADED 并清理 stagingJar
		release.countDown();
		inFlightThread.join(3000);
		Assertions.assertNull(execErr.get());
		Assertions.assertEquals("hostPlayerSame=true", execOut.get());

		long deadline = System.currentTimeMillis() + 5000;
		while (bundle.getState() != HotRepairPatchState.UNLOADED && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		Assertions.assertEquals(HotRepairPatchState.UNLOADED, bundle.getState());
		Assertions.assertFalse(Files.exists(stagingJarPath), "排空关闭后 stagingJar 必须删除干净");

		// Windows 源目录 JAR 可立即删除（无文件锁泄漏）
		Files.delete(jar.jarPath());
		Assertions.assertFalse(Files.exists(jar.jarPath()), "Windows 下源 JAR 必须无文件句柄占用并可立即删除");

		// 清空局部强引用并尝试 GC，验证 ClassLoader 可被回收
		bundle = null;
		unloadRes = null;
		for (int i = 0; i < 20 && clRef.get() != null; i++) {
			System.gc();
			Thread.sleep(30);
		}
		Assertions.assertNull(clRef.get(), "卸载后的 HotRepairPatchClassLoader 应可被 GC 回收，无 Metaspace 泄漏");
	}

	@Test
	@DisplayName("5. 并发 tryAcquire/release 与 unloadLocalPatch 竞态压测：绝不残留 UNLOADED 句柄阻塞重载 (BUG-0002)")
	public void testConcurrentAcquireReleaseUnloadReloadLeavesNoStuckDrainingBundle() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("race-unload-reload.jar"), "RaceUnloadReloadPatch", "patchRaceReload");

		for (int round = 0; round < 20; round++) {
			HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin");
			CountDownLatch startLatch = new CountDownLatch(1);
			CountDownLatch doneLatch = new CountDownLatch(4);
			for (int w = 0; w < 4; w++) {
				Thread.ofVirtual().start(() -> {
					try {
						startLatch.await(2, TimeUnit.SECONDS);
						for (int k = 0; k < 40; k++) {
							HotRepairPatchRegistry.AcquireResult acq = registry.tryAcquire("patchRaceReload", jar.sha256());
							if (acq.isOk()) {
								registry.release(acq.getBundle());
							}
						}
					} catch (InterruptedException ignored) {
						Thread.currentThread().interrupt();
					} finally {
						doneLatch.countDown();
					}
				});
			}

			startLatch.countDown();
			HotRepairPatchRegistry.UnloadResult ur = registry.unloadLocalPatch(bundle.getPatchId(), "admin");
			Assertions.assertTrue(ur.isOk(), "round=" + round + " 卸载应成功");
			Assertions.assertTrue(doneLatch.await(5, TimeUnit.SECONDS));

			long deadline = System.currentTimeMillis() + 5000;
			while ((bundle.getState() != HotRepairPatchState.UNLOADED || registry.findBundle(bundle.getPatchId()) != null)
					&& System.currentTimeMillis() < deadline) {
				Thread.sleep(10);
			}
			Assertions.assertEquals(HotRepairPatchState.UNLOADED, bundle.getState(), "round=" + round + " 应转入 UNLOADED");
			Assertions.assertNull(registry.findBundle(bundle.getPatchId()),
					"round=" + round + " UNLOADED 句柄绝不能残留于 drainingBundles");
			Map<String, Object> snap = registry.buildLocalStatusSnapshot("game_1");
			Assertions.assertEquals(0, snap.get("activeCount"));
			Assertions.assertEquals(0, snap.get("drainingCount"));
			Assertions.assertTrue(((List<?>) snap.get("patches")).isEmpty());
		}

		// 最终确认仍可正常重新加载同名补丁（validateNoCollisionsLocked 不被残留条目阻塞）
		HotRepairPatchBundle finalLoaded = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin");
		Assertions.assertEquals(HotRepairPatchState.ACTIVE, finalLoaded.getState());
	}

	@Test
	@DisplayName("6. UTF-8 BOM 编码 SPI 文件兼容加载与 LogicException 可读诊断提取")
	public void testUtf8BomSpiAndDescribeThrowable() throws Exception {
		String fqcn = "cn.game.games.net.game.gm.repair.patch.impl.BomSpiPatch";
		String src = validPatchSource("BomSpiPatch", "patchBomSpi", "List.of(\"DevelopModule\")");
		byte[] bomSpiBytes = ("\uFEFF" + fqcn + "\n").getBytes(StandardCharsets.UTF_8);
		BuiltJar jar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir,
				patchDir.resolve("bom-spi.jar"),
				Map.of(fqcn, src),
				null,
				Map.of(HotRepairPatchRegistry.SPI_RESOURCE, bomSpiBytes));

		HotRepairPatchBundle loaded = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "admin");
		Assertions.assertEquals(HotRepairPatchState.ACTIVE, loaded.getState());
		Assertions.assertTrue(loaded.getRepairIds().contains("patchBomSpi"));

		LogicException le = new LogicException(52, "详细中文错误原因");
		Assertions.assertEquals("详细中文错误原因", HotRepairPatchRegistry.describeThrowable(le));
		Assertions.assertEquals("详细中文错误原因", HotRepairPatchRegistry.describeThrowable(new RuntimeException("outer", le)));
	}

	private String validPatchSource(String className, String repairId, String affectedModulesExpr) {
		return """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.List;
				import java.util.Map;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class %s implements HotRepairPatch {
				    @Override public String repairId() { return "%s"; }
				    @Override public String description() { return "test"; }
				    @Override public List<String> requiredParams() { return List.of(); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return %s; }
				    @Override public String apply(Player p, Map<String, Object> params) { return "ok"; }
				}
				""".formatted(className, repairId, affectedModulesExpr);
	}

	private void assertStagingEmpty() throws Exception {
		try (Stream<Path> s = Files.list(stagingDir)) {
			List<Path> leftovers = s.filter(Files::isRegularFile).toList();
			Assertions.assertTrue(leftovers.isEmpty(), "失败加载不得残留 staging 文件: " + leftovers);
		}
	}
}
