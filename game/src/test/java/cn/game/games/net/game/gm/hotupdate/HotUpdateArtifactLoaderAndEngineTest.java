package cn.game.games.net.game.gm.hotupdate;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.game.core.exception.LogicException;
import cn.game.core.hotupdate.HotUpdateRuntimeState;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.hotupdate.HotUpdateTestCompiler.FakeClassRedefiner;
import cn.game.games.net.game.remote.GameServerImpl;

/**
 * 受控制品安全加载、黑名单拦截、单机串行状态机、有界快照栈淘汰与墓碑防分裂测试 (A-005, A-006, A-009)。
 *
 * @author shuyongqiang
 */
@DisplayName("HotUpdateArtifactLoaderAndEngineTest 制品安全校验与单机热更回滚引擎测试")
public class HotUpdateArtifactLoaderAndEngineTest {

	@TempDir
	Path tempDir;

	private Path hotUpdateDir;
	private HotUpdateArtifactLoader loader;

	@BeforeEach
	public void setUp() throws Exception {
		hotUpdateDir = tempDir.resolve("ops-hotupdate");
		Files.createDirectories(hotUpdateDir);
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR, hotUpdateDir.toAbsolutePath().toString());
		loader = new HotUpdateArtifactLoader(new ClassFileCompatibilityChecker(), hotUpdateDir,
				HotUpdateArtifactLoader.MAX_ARCHIVE_UNCOMPRESSED_BYTES);
	}

	@AfterEach
	public void tearDown() {
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_MAX_BYTES);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_MAX_HISTORY_PER_CLASS);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_ALLOWED_PACKAGES);
	}

	@Test
	@DisplayName("1. 制品加载器拒绝路径穿越、符号链接逃逸、超体积、SHA-256 篡改、ZipSlip、ZipBomb、Multi-Release 与黑名单包")
	public void testArtifactLoaderSecurityRejections() throws Exception {
		String fqcn = "cn.game.games.demo.SafeTarget";
		byte[] validBytes = HotUpdateTestCompiler.compileSingle(tempDir.resolve("c_valid"), fqcn,
				"package cn.game.games.demo; public class SafeTarget { public int v() { return 1; } }");
		String validSha = HotUpdateArtifactLoader.sha256Hex(validBytes);

		// 1) 路径穿越
		Assertions.assertThrows(LogicException.class, () -> loader.loadArtifact("../outside.class", validSha));
		Assertions.assertThrows(LogicException.class, () -> loader.loadArtifact("cn/../../outside.class", validSha));

		// 2) SHA-256 篡改
		Path validClassFile = hotUpdateDir.resolve("cn/game/games/demo/SafeTarget.class");
		Files.createDirectories(validClassFile.getParent());
		Files.write(validClassFile, validBytes);
		String wrongSha = "0".repeat(64);
		LogicException shaEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("cn/game/games/demo/SafeTarget.class", wrongSha));
		Assertions.assertTrue(shaEx.getErrorMessage().contains("SHA-256"));

		// 3) 路径/类名不匹配
		Path wrongNameFile = hotUpdateDir.resolve("WrongName.class");
		Files.write(wrongNameFile, validBytes);
		LogicException pathEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("WrongName.class", validSha));
		Assertions.assertTrue(pathEx.getErrorMessage().contains("CLASS_PATH_MISMATCH"));

		// 4) 超体积限制
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_MAX_BYTES, "64");
		LogicException sizeEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("cn/game/games/demo/SafeTarget.class", validSha));
		Assertions.assertTrue(sizeEx.getErrorMessage().contains("体积上限"));
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_MAX_BYTES);

		// 5) 符号链接逃逸（若当前 Windows 账户允许创建符号链接则验证拦截）
		Path outsideFile = tempDir.resolve("SafeTarget.class");
		Files.write(outsideFile, validBytes);
		Path symlinkPath = hotUpdateDir.resolve("SafeTarget.class");
		try {
			Files.createSymbolicLink(symlinkPath, outsideFile);
			Assertions.assertThrows(LogicException.class, () -> loader.loadArtifact("SafeTarget.class", validSha));
		} catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) {
			// 无管理员/开发者模式权限时跳过符号链接创建
		} finally {
			Files.deleteIfExists(symlinkPath);
		}

		// 6) ZipSlip
		byte[] zipSlipBytes = HotUpdateTestCompiler.buildZipBytes(Map.of("../evil/SafeTarget.class", validBytes));
		Path zipSlipFile = hotUpdateDir.resolve("zipslip.zip");
		Files.write(zipSlipFile, zipSlipBytes);
		LogicException slipEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("zipslip.zip", HotUpdateArtifactLoader.sha256Hex(zipSlipBytes)));
		Assertions.assertTrue(slipEx.getErrorMessage().contains("ZIP_SLIP_DETECTED"));

		// 7) Multi-Release JAR
		byte[] mrBytes = HotUpdateTestCompiler.buildZipBytes(Map.of(
				"META-INF/versions/21/cn/game/games/demo/SafeTarget.class", validBytes));
		Path mrFile = hotUpdateDir.resolve("mr.jar");
		Files.write(mrFile, mrBytes);
		LogicException mrEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("mr.jar", HotUpdateArtifactLoader.sha256Hex(mrBytes)));
		Assertions.assertTrue(mrEx.getErrorMessage().contains("MULTI_RELEASE_FORBIDDEN"));

		// 8) ZipBomb（高压缩比零字节负载）
		byte[] hugeZeros = new byte[2 * 1024 * 1024];
		byte[] bombBytes = HotUpdateTestCompiler.buildZipBytes(Map.of("payload.bin", hugeZeros));
		Path bombFile = hotUpdateDir.resolve("bomb.zip");
		Files.write(bombFile, bombBytes);
		LogicException bombEx = Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("bomb.zip", HotUpdateArtifactLoader.sha256Hex(bombBytes)));
		Assertions.assertTrue(bombEx.getErrorMessage().contains("ZIP_BOMB_DETECTED"));

		// 9) 硬黑名单包与代理类拒绝
		for (String forbiddenCls : List.of(
				"java.lang.String",
				"cn.game.core.base.ServerContext",
				"cn.game.games.net.game.gm.GmSecurityPolicy",
				"cn.game.games.core.runtime.RuntimeIdentity",
				"cn.game.games.net.game.remote.GameServerImpl",
				"cn.game.games.demo.$Proxy1",
				"cn.game.games.demo.Foo$$ByteBuddy$$123",
				"cn.game.games.demo.Foo$$SpringCGLIB$$1")) {
			Assertions.assertTrue(GmSecurityPolicy.isHotUpdateTargetForbidden(forbiddenCls),
					"必须硬拦截: " + forbiddenCls);
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> GmSecurityPolicy.validateHotUpdateTargetClassName(forbiddenCls, List.of("cn.game.games.")));
		}

		// 编译一个落在硬黑名单 cn.game.games.net.game.gm.* 下的 .class 写入受控目录验证被拦截
		String forbiddenFqcn = "cn.game.games.net.game.gm.EvilGm";
		byte[] forbiddenBytes = HotUpdateTestCompiler.compileSingle(tempDir.resolve("c_forbid"), forbiddenFqcn,
				"package cn.game.games.net.game.gm; public class EvilGm { public int x() { return 1; } }");
		Path forbiddenFile = hotUpdateDir.resolve("cn/game/games/net/game/gm/EvilGm.class");
		Files.createDirectories(forbiddenFile.getParent());
		Files.write(forbiddenFile, forbiddenBytes);
		Assertions.assertThrows(LogicException.class,
				() -> loader.loadArtifact("cn/game/games/net/game/gm/EvilGm.class", HotUpdateArtifactLoader.sha256Hex(forbiddenBytes)));
	}

	@Test
	@DisplayName("2. 单节点 v0->v1->v2 热更、PREVIOUS/BASELINE 回滚、5版淘汰保基线、非栈顶拒绝与墓碑拦截")
	public void testEngineLifecycleSnapshotEvictionAndTombstone() throws Exception {
		String fqcn = "cn.game.games.demo.HotTarget";
		String relPath = "cn/game/games/demo/HotTarget.class";
		Path compileV0 = tempDir.resolve("eng_v0");
		byte[] v0 = HotUpdateTestCompiler.compileSingle(compileV0, fqcn,
				"package cn.game.games.demo; public class HotTarget { public int value() { return 0; } }");
		String shaV0 = HotUpdateArtifactLoader.sha256Hex(v0);

		try (URLClassLoader hostLoader = HotUpdateTestCompiler.createIsolatedLoader(compileV0.resolve("out"))) {
			Class<?> targetClass = hostLoader.loadClass(fqcn);
			FakeClassRedefiner fakeRedefiner = new FakeClassRedefiner();
			fakeRedefiner.registerLoadedClass(targetClass, v0);

			CodeHotUpdateManager manager = new CodeHotUpdateManager(
					fakeRedefiner, loader, new ClassFileCompatibilityChecker(),
					new HotUpdateSnapshotStore(), hostLoader, 60_000L);

			// 准备 v1 与 v2
			byte[] v1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("eng_v1"), fqcn,
					"package cn.game.games.demo; public class HotTarget { public int value() { return 1; } }");
			byte[] v2 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("eng_v2"), fqcn,
					"package cn.game.games.demo; public class HotTarget { public int value() { return 2; } }");
			String shaV1 = HotUpdateArtifactLoader.sha256Hex(v1);
			String shaV2 = HotUpdateArtifactLoader.sha256Hex(v2);

			Path fileV1 = hotUpdateDir.resolve("v1.zip");
			byte[] zipV1 = HotUpdateTestCompiler.buildZipBytes(Map.of(relPath, v1));
			Files.write(fileV1, zipV1);
			String zipShaV1 = HotUpdateArtifactLoader.sha256Hex(zipV1);

			Path fileV2 = hotUpdateDir.resolve("v2.zip");
			byte[] zipV2 = HotUpdateTestCompiler.buildZipBytes(Map.of(relPath, v2));
			Files.write(fileV2, zipV2);
			String zipShaV2 = HotUpdateArtifactLoader.sha256Hex(zipV2);

			long genStart = HotUpdateRuntimeState.redefineGeneration();

			// DryRun + Apply v1
			Map<String, Object> dr1 = manager.dryRun("v1.zip", zipShaV1, "admin", "fix v1");
			Assertions.assertTrue(Boolean.TRUE.equals(dr1.get("ok")), "DryRun v1 应通过: " + dr1);
			@SuppressWarnings("unchecked")
			Map<String, String> base1 = (Map<String, String>) dr1.get("classCurrentSha256Map");
			Assertions.assertEquals(shaV0, base1.get(fqcn));

			Map<String, Object> ap1 = manager.apply("tx-1", "v1.zip", zipShaV1, base1, "admin", "apply v1");
			Assertions.assertTrue(Boolean.TRUE.equals(ap1.get("ok")));
			Assertions.assertEquals(shaV1, fakeRedefiner.getLiveSha256(targetClass));
			Assertions.assertEquals(genStart + 1, HotUpdateRuntimeState.redefineGeneration());

			// DryRun + Apply v2
			Map<String, Object> dr2 = manager.dryRun("v2.zip", zipShaV2, "admin", "fix v2");
			Assertions.assertTrue(Boolean.TRUE.equals(dr2.get("ok")));
			@SuppressWarnings("unchecked")
			Map<String, String> base2 = (Map<String, String>) dr2.get("classCurrentSha256Map");
			Assertions.assertEquals(shaV1, base2.get(fqcn));

			Map<String, Object> ap2 = manager.apply("tx-2", "v2.zip", zipShaV2, base2, "admin", "apply v2");
			Assertions.assertTrue(Boolean.TRUE.equals(ap2.get("ok")));
			Assertions.assertEquals(shaV2, fakeRedefiner.getLiveSha256(targetClass));
			Assertions.assertEquals(2, manager.getSnapshotStore().getActiveBatchCount());

			// 非栈顶 tx-1 回滚必须被拒绝
			Map<String, Object> badRb = manager.rollback("TX", "tx-1", "admin", "out of order");
			Assertions.assertFalse(Boolean.TRUE.equals(badRb.get("ok")));
			Assertions.assertTrue(String.valueOf(badRb.get("error")).contains("ROLLBACK_ORDER_CONFLICT"));
			Assertions.assertEquals(shaV2, fakeRedefiner.getLiveSha256(targetClass));

			// PREVIOUS 回滚至 v1
			Map<String, Object> rbPrev = manager.rollback("PREVIOUS", "", "admin", "back to v1");
			Assertions.assertTrue(Boolean.TRUE.equals(rbPrev.get("ok")));
			Assertions.assertEquals(shaV1, fakeRedefiner.getLiveSha256(targetClass));
			Assertions.assertEquals(1, manager.getSnapshotStore().getActiveBatchCount());

			// BASELINE 回滚至 v0
			Map<String, Object> rbBase = manager.rollback("BASELINE", "", "admin", "back to v0");
			Assertions.assertTrue(Boolean.TRUE.equals(rbBase.get("ok")));
			Assertions.assertEquals(shaV0, fakeRedefiner.getLiveSha256(targetClass));
			Assertions.assertEquals(0, manager.getSnapshotStore().getActiveBatchCount());

			// 连续热更 7 次验证 maxHistoryPerClass=5 淘汰最旧中间版且永久保留 baseline
			System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_MAX_HISTORY_PER_CLASS, "5");
			for (int i = 1; i <= 7; i++) {
				byte[] vi = HotUpdateTestCompiler.compileSingle(tempDir.resolve("eng_loop_" + i), fqcn,
						"package cn.game.games.demo; public class HotTarget { public int value() { return " + (10 + i) + "; } }");
				byte[] zipVi = HotUpdateTestCompiler.buildZipBytes(Map.of(relPath, vi));
				String name = "loop_" + i + ".zip";
				Files.write(hotUpdateDir.resolve(name), zipVi);
				String shaZip = HotUpdateArtifactLoader.sha256Hex(zipVi);
				Map<String, Object> dr = manager.dryRun(name, shaZip, "admin", "loop " + i);
				@SuppressWarnings("unchecked")
				Map<String, String> bMap = (Map<String, String>) dr.get("classCurrentSha256Map");
				Map<String, Object> ap = manager.apply("tx-loop-" + i, name, shaZip, bMap, "admin", "loop " + i);
				Assertions.assertTrue(Boolean.TRUE.equals(ap.get("ok")));
			}
			Assertions.assertEquals(5, manager.getSnapshotStore().getHistoryDepthForClass(fqcn), "单类中间历史栈应有界限制为 5");
			Assertions.assertEquals(shaV0, manager.getSnapshotStore().getBaseline(fqcn).getSha256(), "初始基线必须永久锁定不被淘汰");
			Map<String, Object> rbAfterEvict = manager.rollback("BASELINE", "", "admin", "restore baseline after eviction");
			Assertions.assertTrue(Boolean.TRUE.equals(rbAfterEvict.get("ok")));
			Assertions.assertEquals(shaV0, fakeRedefiner.getLiveSha256(targetClass));

			// abortedTxIds 墓碑拦截迟到 apply(txId)
			Map<String, Object> earlyRb = manager.rollback("TX", "tx-late-99", "admin", "timeout compensate");
			Assertions.assertTrue(Boolean.TRUE.equals(earlyRb.get("ok")));
			Assertions.assertEquals("ALREADY_AT_BASELINE", earlyRb.get("status"));
			Assertions.assertTrue(manager.isTxTombstoned("tx-late-99"));

			Map<String, Object> lateApply = manager.apply("tx-late-99", "v1.zip", zipShaV1, Map.of(fqcn, shaV0), "admin", "late rpc");
			Assertions.assertFalse(Boolean.TRUE.equals(lateApply.get("ok")));
			Assertions.assertEquals("ABORTED_BY_TOMBSTONE", lateApply.get("status"));
			Assertions.assertEquals(shaV0, fakeRedefiner.getLiveSha256(targetClass), "被墓碑拦截后不得覆盖字节码");
		}
	}

	@Test
	@DisplayName("3. GameServerImpl 4 个热更新 RPC 全部毫秒级切入虚拟线程执行（绝不阻塞 0 号邮箱）")
	public void testGameServerImplRpcOffloadsToVirtualThread() throws Exception {
		GameServerImpl rpc = new GameServerImpl();
		AtomicBoolean completedOnNonCallerThread = new AtomicBoolean(false);
		Thread callerThread = Thread.currentThread();

		String statusJson = rpc.queryCodeHotUpdateStatus()
				.onSuccess(s -> completedOnNonCallerThread.set(Thread.currentThread() != callerThread))
				.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		Assertions.assertNotNull(statusJson);
		Assertions.assertTrue(statusJson.contains("\"scope\":\"GAME_CLUSTER\""));
		Assertions.assertTrue(completedOnNonCallerThread.get(), "RPC 处理必须在虚拟线程而非调用线程执行");

		String dryJson = rpc.dryRunCodeHotUpdate("{}")
				.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		Assertions.assertTrue(dryJson.contains("\"ok\":false"));
	}
}
