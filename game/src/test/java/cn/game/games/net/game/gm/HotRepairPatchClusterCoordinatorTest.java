package cn.game.games.net.game.gm;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.exception.LogicException;
import cn.game.core.hotupdate.HotUpdateRuntimeState;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClassLoader;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClusterCoordinator;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchConflictException;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchState;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.JsonUtil;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * M2 集群单飞互斥 (409)、Redis 制品槽免拷分发与自动回滚、可选双人复核（默认 false / 开启时同人 403 异人通过）、
 * 卸载后内存 ClassLoader GC 回收及与三期 redefineGeneration() 严格正交测试 (A-006, A-013)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("HotRepairPatchClusterCoordinatorTest 集群免拷分发、单飞409、双人复核与三期正交测试")
public class HotRepairPatchClusterCoordinatorTest {

	@TempDir
	Path tempRoot;

	private Path buildDir;
	private Path stagingDir;
	private Path auditFile;
	private HotRepairPatchRegistry registry;
	private final Map<String, String> fakeRedis = new ConcurrentHashMap<>();

	@BeforeEach
	public void setUp() throws Exception {
		buildDir = tempRoot.resolve("build");
		stagingDir = tempRoot.resolve("staging");
		auditFile = tempRoot.resolve("coord-audit.jsonl");
		Files.createDirectories(buildDir);
		Files.createDirectories(stagingDir);

		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED, "true");
		System.setProperty(OpsRepairService.PROP_AUDIT_FILE, auditFile.toAbsolutePath().toString());
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_DUAL_APPROVAL_REQUIRED);

		fakeRedis.clear();
		registry = new HotRepairPatchRegistry(stagingDir);
	}

	@AfterEach
	public void tearDown() {
		if (registry != null) {
			registry.clearForTest();
		}
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_DUAL_APPROVAL_REQUIRED);
		System.clearProperty(OpsRepairService.PROP_AUDIT_FILE);
	}

	@Test
	@DisplayName("1. 集群免拷分发成功、单飞冲突 409、卸载后 ClassLoader 可被 GC 且三期 redefineGeneration() 不变")
	public void testZeroCopyDeploySingleFlightGcAndHotUpdateOrthogonality() throws Exception {
		long genBefore = HotUpdateRuntimeState.redefineGeneration();
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, tempRoot.resolve("mem-deploy.jar"), "MemClusterDeployPatch", "patchMemCluster");
		byte[] jarBytes = Files.readAllBytes(jar.jarPath());

		// 模拟远端节点 game_2 收到 loadOpsRepairPatchFromArtifact 后从内存 fakeRedis 拉取并加载到独立 registry2
		HotRepairPatchRegistry remoteRegistry = new HotRepairPatchRegistry(tempRoot.resolve("staging-node2"));
		CountDownLatch remoteStarted = new CountDownLatch(1);
		CountDownLatch releaseRemote = new CountDownLatch(1);
		List<String> remoteUnloads = new CopyOnWriteArrayList<>();

		HotRepairPatchClusterCoordinator remoteNodeHelper = newCoordinator(remoteRegistry, "game_2", List.of("game_2"), Map.of(), 5000L);
		GameServerInterface remoteProxy = (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("loadOpsRepairPatchFromArtifact".equals(method.getName())) {
						remoteStarted.countDown();
						try {
							releaseRemote.await(5, TimeUnit.SECONDS);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
						Map<String, Object> r = remoteNodeHelper.loadFromArtifactSlot(
								(String) args[0], (String) args[1], (String) args[2], (String) args[3], (String) args[4]);
						return Future.succeededFuture(JsonUtil.toJsonString(r));
					}
					if ("unloadOpsRepairPatch".equals(method.getName())) {
						remoteUnloads.add("game_2");
						var ur = remoteRegistry.unloadLocalPatch((String) args[0], (String) args[1]);
						return Future.succeededFuture(JsonUtil.toJsonString(ur.toResultMap("game_2")));
					}
					return null;
				});

		HotRepairPatchClusterCoordinator coord = newCoordinator(registry, "game_1", List.of("game_1", "game_2"),
				Map.of("game_2", remoteProxy), 5000L);

		// 启动首个集群免拷分发任务，在远端尚未返回期间并发触发第二次分发 -> 必须抛 HotRepairPatchConflictException (409)
		AtomicReference<Map<String, Object>> firstResult = new AtomicReference<>();
		Thread t1 = Thread.ofVirtual().start(() -> {
			firstResult.set(coord.deployPatchBytesCluster(
					jar.fileName(), jarBytes, jar.sha256(), HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
					"", true, "dave", "zero-copy deploy", "tr-zc-1"));
		});
		Assertions.assertTrue(remoteStarted.await(3, TimeUnit.SECONDS));

		Assertions.assertThrows(HotRepairPatchConflictException.class,
				() -> coord.deployPatchBytesCluster(
						jar.fileName(), jarBytes, jar.sha256(), HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
						"", true, "dave", "concurrent conflict", "tr-zc-2"),
				"并发集群分发必须被单飞锁拒绝 (409)");

		releaseRemote.countDown();
		t1.join(5000);
		Map<String, Object> deployed = firstResult.get();
		Assertions.assertNotNull(deployed);
		Assertions.assertEquals(Boolean.TRUE, deployed.get("ok"), String.valueOf(deployed));
		Assertions.assertEquals(Boolean.TRUE, deployed.get("consistent"));
		Assertions.assertNotNull(registry.findActiveBundleByRepairId("patchMemCluster"), "本服 game_1 应已加载");
		Assertions.assertNotNull(remoteRegistry.findActiveBundleByRepairId("patchMemCluster"), "远端 game_2 应已从 Redis 制品槽免拷加载");

		// 捕获 WeakReference<HotRepairPatchClassLoader> 验证卸载后可被 GC 回收
		HotRepairPatchBundle localBundle = registry.findActiveBundleByRepairId("patchMemCluster");
		WeakReference<HotRepairPatchClassLoader> clRef = new WeakReference<>(localBundle.getClassLoader());
		String patchId = localBundle.getPatchId();

		Map<String, Object> unloadRes = coord.unloadPatchCluster(patchId, true, "dave", "gc unload", "tr-zc-u1");
		Assertions.assertEquals(Boolean.TRUE, unloadRes.get("ok"));
		Assertions.assertTrue(remoteUnloads.contains("game_2"));

		long deadline = System.currentTimeMillis() + 5000;
		while (localBundle.getState() != HotRepairPatchState.UNLOADED && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		Assertions.assertEquals(HotRepairPatchState.UNLOADED, localBundle.getState());
		localBundle = null;
		for (int i = 0; i < 20 && clRef.get() != null; i++) {
			System.gc();
			Thread.sleep(30);
		}
		Assertions.assertNull(clRef.get(), "内存隔离 ClassLoader 卸载后必须可被 GC 回收");
		Assertions.assertEquals(genBefore, HotUpdateRuntimeState.redefineGeneration(),
				"热修全生命周期与三期 redefineClasses 严格正交，redefineGeneration() 必须保持不变");
		remoteRegistry.clearForTest();
	}

	@Test
	@DisplayName("2. 单节点超时/失败自动 Fail-Closed 回滚 + 双人复核开关开/关两态（同人审批 403 / 异人通过）")
	public void testTimeoutRollbackAndOptionalDualApproval() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, tempRoot.resolve("dual-approval.jar"), "DualApprovalPatch", "patchDualApp");
		byte[] jarBytes = Files.readAllBytes(jar.jarPath());

		// 2a) 单节点超时自动 Fail-Closed 回滚
		List<String> rollbackCalled = new CopyOnWriteArrayList<>();
		GameServerInterface hangingNode = (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("loadOpsRepairPatchFromArtifact".equals(method.getName())) {
						return Promise.<String>promise().future(); // 模拟超时挂起
					}
					if ("unloadOpsRepairPatch".equals(method.getName())) {
						rollbackCalled.add("game_2");
						return Future.succeededFuture(JsonUtil.toJsonString(Map.of("serverId", "game_2", "ok", true, "notFound", true)));
					}
					return null;
				});

		HotRepairPatchClusterCoordinator timeoutCoord = newCoordinator(
				registry, "game_1", List.of("game_1", "game_2"), Map.of("game_2", hangingNode), 200L);
		Map<String, Object> toRes = timeoutCoord.deployPatchBytesCluster(
				jar.fileName(), jarBytes, jar.sha256(), HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
				"", true, "dave", "timeout rollback test", "tr-to");
		Assertions.assertEquals(Boolean.FALSE, toRes.get("ok"));
		Assertions.assertEquals(Boolean.TRUE, toRes.get("rolledBack"));
		Assertions.assertTrue(rollbackCalled.contains("game_2"), "超时节点必须收到兜底卸载防裂脑");
		Assertions.assertNull(registry.findActiveBundleByRepairId("patchDualApp"), "本服必须同步回滚卸载");
		Thread.sleep(80);
		registry.clearForTest();

		// 2b) dualApprovalRequired=false（默认）：单 ADMIN 直接部署
		Assertions.assertFalse(GmSecurityPolicy.isRepairDualApprovalRequired());
		HotRepairPatchClusterCoordinator singleAdminCoord = newCoordinator(
				registry, "game_1", List.of("game_1"), Map.of(), 5000L);
		Map<String, Object> directDeploy = singleAdminCoord.deployPatchBytesCluster(
				jar.fileName(), jarBytes, jar.sha256(), HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
				"", false, "dave", "default single admin", "tr-single");
		Assertions.assertEquals(Boolean.TRUE, directDeploy.get("ok"));
		Assertions.assertEquals("DEPLOYED", directDeploy.get("status"));
		registry.clearForTest();

		// 2c) dualApprovalRequired=true：提交仅生成 PENDING_APPROVAL 草稿；同人审批拒 403；异人 ADMIN 审批成功部署
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_DUAL_APPROVAL_REQUIRED, "true");
		Map<String, Object> draftRes = singleAdminCoord.deployPatchBytesCluster(
				jar.fileName(), jarBytes, jar.sha256(), HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
				"/* src */", false, "dave", "need dual approval", "tr-draft");
		Assertions.assertEquals(Boolean.TRUE, draftRes.get("ok"));
		Assertions.assertEquals("PENDING_APPROVAL", draftRes.get("status"));
		String draftId = String.valueOf(draftRes.get("draftId"));
		Assertions.assertNull(registry.findActiveBundleByRepairId("patchDualApp"), "未审批前不得加载");

		// 同人自审 -> LogicException(gm_not) (HTTP 403)
		LogicException selfDeny = Assertions.assertThrows(LogicException.class,
				() -> singleAdminCoord.approveDraft(draftId, "dave", "self approve", "tr-self"));
		Assertions.assertEquals(ErrorMsgEnum.gm_not.getId(), selfDeny.getErrorCode());

		// 异人 ADMIN 审批 -> 部署成功
		Map<String, Object> approved = singleAdminCoord.approveDraft(draftId, "erin", "peer reviewed", "tr-peer");
		Assertions.assertEquals(Boolean.TRUE, approved.get("ok"), String.valueOf(approved));
		Assertions.assertEquals("DEPLOYED", approved.get("status"));
		Assertions.assertEquals("erin", approved.get("approver"));
		Assertions.assertNotNull(registry.findActiveBundleByRepairId("patchDualApp"));
	}

	private HotRepairPatchClusterCoordinator newCoordinator(
			HotRepairPatchRegistry reg,
			String selfId,
			List<String> nodes,
			Map<String, GameServerInterface> proxies,
			long loadTimeoutMs) {
		OpsRepairService svc = new OpsRepairService() {
			@Override
			protected HotRepairPatchRegistry getPatchRegistry() {
				return reg;
			}
		};
		return new HotRepairPatchClusterCoordinator(reg, svc) {
			@Override
			protected String getCurrentServerId() {
				return selfId;
			}

			@Override
			protected List<String> resolveActiveGameServerIds() {
				return nodes;
			}

			@Override
			protected GameServerInterface getRemoteGameServerProxy(String serverId) {
				return proxies.get(serverId);
			}

			@Override
			protected long getLoadTimeoutMs() {
				return loadTimeoutMs;
			}

			@Override
			protected boolean isRedisInitialized() {
				return false;
			}

			@Override
			protected void writeRedisArtifact(String key, String jsonValue, int ttlMinutes) {
				fakeRedis.put(key, jsonValue);
			}

			@Override
			protected String readRedisArtifact(String key) {
				return fakeRedis.get(key);
			}
		};
	}
}
