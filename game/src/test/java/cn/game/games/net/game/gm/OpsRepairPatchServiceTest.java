package cn.game.games.net.game.gm;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.OpsRepairBatchManager;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClusterCoordinator;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchState;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.JsonUtil;
import cn.game.util.ObjUtil;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 热补丁跨入口 ADMIN 硬鉴权、同 SHA-256 DryRun 演练门禁状态机、跨服双通道 RPC 与多节点集群协调测试 (A-003, A-004, A-005)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsRepairPatchServiceTest 补丁权限、DryRun门禁与集群同步测试")
public class OpsRepairPatchServiceTest {

	@TempDir
	Path tempRoot;

	private Path patchDir;
	private Path buildDir;
	private Path stagingDir;
	private Path auditFile;
	private HotRepairPatchRegistry registry;
	private Player player;
	private Player player2;

	@BeforeEach
	public void setUp() throws Exception {
		setRunMode(RunMode.PRODUCTION);
		ClassManager.getInstance().init();

		patchDir = tempRoot.resolve("patches");
		buildDir = tempRoot.resolve("build");
		stagingDir = tempRoot.resolve("staging");
		auditFile = tempRoot.resolve("ops-repair-patch-audit.jsonl");
		Files.createDirectories(patchDir);
		Files.createDirectories(buildDir);
		Files.createDirectories(stagingDir);

		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR, patchDir.toAbsolutePath().toString());
		System.setProperty(OpsRepairService.PROP_AUDIT_FILE, auditFile.toAbsolutePath().toString());
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_PACKAGE_PREFIX);

		registry = new HotRepairPatchRegistry(stagingDir);

		cleanLane(99988001L);
		cleanLane(99988002L);
		player = createOnlinePlayer(99988001L, 10);
		player2 = createOnlinePlayer(99988002L, 12);
		PlayerManager.getInstance().initAdd(player);
		PlayerManager.getInstance().initAdd(player2);
	}

	@AfterEach
	public void tearDown() throws Exception {
		OpsRepairService.clearAuthenticatedRole();
		OpsRepairService.clearAuthenticatedOperator();
		OpsRepairService.clearCurrentBatchId();
		if (registry != null) {
			registry.clearForTest();
		}
		HotRepairPatchRegistry.getInstance().clearForTest();
		setRunMode(RunMode.DEV);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR);
		System.clearProperty(OpsRepairService.PROP_AUDIT_FILE);
		removePlayer(player);
		removePlayer(player2);
	}

	@Test
	@DisplayName("1. PRODUCTION 跨入口 ADMIN 硬鉴权矩阵（ADMIN/REPAIR/OPERATOR/READONLY/null 与 GmDispatcher）")
	public void testProductionCrossEntryAdminAuthMatrix() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("auth-matrix.jar"), "AuthMatrixPatch", "patchAuthCheck");
		HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "dave");

		OpsRepairService svc = newServiceWithRegistry(registry, "game_1", null, null);
		OpsRepairBatchManager batchMgr = new OpsRepairBatchManager(svc);
		GmDispatcher isolatedDispatcher = new GmDispatcher();
		HotRepairPatchRegistry.getInstance().loadLocalPatch(jar.fileName(), jar.sha256(), "dave");
		isolatedDispatcher.registerBean(OpsRepairService.getInstance());

		// 非 ADMIN 角色与 null（模拟聊天/0x77 GmDispatcher 无 HTTP RBAC 角色）全部拒绝
		List<GmRole> deniedRoles = new ArrayList<>();
		deniedRoles.add(null);
		deniedRoles.add(GmRole.READONLY);
		deniedRoles.add(GmRole.OPERATOR);
		deniedRoles.add(GmRole.REPAIR);

		for (GmRole role : deniedRoles) {
			OpsRepairService.setAuthenticatedRole(role);
			GmResult execRes = svc.execute("patchAuthCheck", player.getPlayerId(), "{\"targetLevel\":20}",
					"auth test", true, "tester", false, bundle.getSha256(), null);
			Assertions.assertFalse(execRes.isOk(), "角色 " + role + " 必须被拒绝执行补丁");
			Assertions.assertEquals(ErrorMsgEnum.gm_not.getId(), execRes.getErrorCode());

			GmResult batchRes = batchMgr.submitBatch("patchAuthCheck", List.of(player.getPlayerId()),
					"{\"targetLevel\":20}", "auth batch", true, "tester", false, 0, false, 5, bundle.getSha256());
			Assertions.assertFalse(batchRes.isOk(), "角色 " + role + " 必须被拒绝提交补丁批量任务");
			Assertions.assertEquals(ErrorMsgEnum.gm_not.getId(), batchRes.getErrorCode());

			GmResult dispRes = isolatedDispatcher.dispatchAction("repair.execute", 0L, Map.of(
					"repairId", "patchAuthCheck",
					"playerId", player.getPlayerId(),
					"params", "{\"targetLevel\":20}",
					"reason", "dispatcher auth",
					"dryRun", true,
					"expectedPatchSha256", bundle.getSha256()), "trace-disp", false);
			Assertions.assertFalse(dispRes.isOk(), "GmDispatcher 下角色 " + role + " 必须被拒绝");
			Assertions.assertEquals(ErrorMsgEnum.gm_not.getId(), dispRes.getErrorCode());
		}
		Assertions.assertEquals(10, player.getData().getLevel(), "被拒绝期间绝不能修改玩家数据");

		// ADMIN 在 patchEnabled=true 下 DryRun 放行
		OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
		GmResult adminDry = svc.execute("patchAuthCheck", player.getPlayerId(), "{\"targetLevel\":20}",
				"admin dryrun", true, "dave", false, bundle.getSha256(), null);
		Assertions.assertTrue(adminDry.isOk(), "ADMIN 应允许执行补丁 DryRun: " + adminDry.getSummary());
		Assertions.assertEquals(10, player.getData().getLevel(), "DryRun 零副作用");

		// patchEnabled=false 时即便是 ADMIN 也必须被 Fail-Closed 拒绝
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "false");
		GmResult disabledRes = svc.execute("patchAuthCheck", player.getPlayerId(), "{\"targetLevel\":20}",
				"disabled check", true, "dave", false, bundle.getSha256(), null);
		Assertions.assertFalse(disabledRes.isOk());
		Assertions.assertEquals(ErrorMsgEnum.production_gm_not_allow.getId(), disabledRes.getErrorCode());
	}

	@Test
	@DisplayName("2. DryRun 演练门禁完整状态流转（单人、批量 PARTIAL_FAILED 不解锁、批量全成功解锁、Unload+Reload 重置）")
	public void testDryRunGateFullLifecycleAndBatchRules() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("dryrun-flow.jar"), "DryRunFlowPatch", "patchDryFlow");
		HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "dave");

		OpsRepairService svc = newServiceWithRegistry(registry, "game_1", null, null);
		OpsRepairBatchManager batchMgr = new OpsRepairBatchManager(svc);
		OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
		OpsRepairService.setAuthenticatedOperator("dave");

		// 1) 未 DryRun 前 Real 拒绝（单人 & 批量）
		GmResult realBlocked1 = svc.execute("patchDryFlow", player.getPlayerId(), "{\"targetLevel\":15}",
				"real before dry", false, "dave", false, bundle.getSha256(), null);
		Assertions.assertFalse(realBlocked1.isOk());
		Assertions.assertTrue(realBlocked1.getSummary().contains("DryRun"));

		GmResult batchRealBlocked = batchMgr.submitBatch("patchDryFlow", List.of(player.getPlayerId()),
				"{\"targetLevel\":15}", "batch real before dry", false, "dave", false, 0, false, 5, bundle.getSha256());
		Assertions.assertFalse(batchRealBlocked.isOk());

		// 2) 失败的 DryRun（targetLevel=0 抛异常）不得解锁
		GmResult failedDry = svc.execute("patchDryFlow", player.getPlayerId(), "{\"targetLevel\":0}",
				"failed dry", true, "dave", false, bundle.getSha256(), null);
		Assertions.assertFalse(failedDry.isOk());
		Assertions.assertFalse(registry.isDryRunVerified("patchDryFlow", bundle.getSha256()));

		// 3) 批量 PARTIAL_FAILED DryRun（player1 在线成功 + 99988999 离线不存在失败）绝不得解锁！
		GmResult partialBatch = batchMgr.submitBatch("patchDryFlow", List.of(player.getPlayerId(), 99988999L),
				"{\"targetLevel\":15}", "partial dry batch", true, "dave", false, 0, false, 5, bundle.getSha256());
		Assertions.assertTrue(partialBatch.isOk(), partialBatch.getSummary());
		String partialBatchId = String.valueOf(((Map<?, ?>) partialBatch.getData()).get("batchId"));
		Map<String, Object> partialDone = waitForBatchTerminal(batchMgr, partialBatchId, 5000);
		Assertions.assertEquals("PARTIAL_FAILED", partialDone.get("status"));
		Assertions.assertFalse(registry.isDryRunVerified("patchDryFlow", bundle.getSha256()),
				"PARTIAL_FAILED 批量 DryRun 严禁解锁凭证");

		// 4) 批量全成功 COMPLETED DryRun 解锁！
		GmResult okBatchDry = batchMgr.submitBatch("patchDryFlow", List.of(player.getPlayerId(), player2.getPlayerId()),
				"{\"targetLevel\":16}", "ok dry batch", true, "dave", false, 0, false, 5, bundle.getSha256());
		Assertions.assertTrue(okBatchDry.isOk());
		String okDryBatchId = String.valueOf(((Map<?, ?>) okBatchDry.getData()).get("batchId"));
		Map<String, Object> okDryDone = waitForBatchTerminal(batchMgr, okDryBatchId, 5000);
		Assertions.assertEquals("COMPLETED", okDryDone.get("status"));
		Assertions.assertTrue(registry.isDryRunVerified("patchDryFlow", bundle.getSha256()),
				"COMPLETED 且 failCount==0 批量 DryRun 应解锁凭证");

		// 5) 解锁后单人 Real 与批量 Real 均放行生效
		GmResult singleRealOk = svc.execute("patchDryFlow", player.getPlayerId(), "{\"targetLevel\":18}",
				"real after dry", false, "dave", false, bundle.getSha256(), null);
		Assertions.assertTrue(singleRealOk.isOk(), singleRealOk.getSummary());
		Assertions.assertEquals(18, player.getData().getLevel());

		GmResult batchRealOk = batchMgr.submitBatch("patchDryFlow", List.of(player2.getPlayerId()),
				"{\"targetLevel\":22}", "batch real after dry", false, "dave", false, 0, false, 5, bundle.getSha256());
		Assertions.assertTrue(batchRealOk.isOk(), batchRealOk.getSummary());
		String batchRealId = String.valueOf(((Map<?, ?>) batchRealOk.getData()).get("batchId"));
		Map<String, Object> batchRealDone = waitForBatchTerminal(batchMgr, batchRealId, 5000);
		Assertions.assertEquals("COMPLETED", batchRealDone.get("status"));
		Assertions.assertEquals(22, player2.getData().getLevel());

		// 6) Unload + Reload 同 SHA-256 后门禁必须重置，Real 再次被拒
		HotRepairPatchRegistry.UnloadResult unload = registry.unloadLocalPatch(bundle.getPatchId(), "dave");
		Assertions.assertTrue(unload.isOk());
		waitForState(bundle, HotRepairPatchState.UNLOADED, 5000);
		Assertions.assertFalse(registry.isDryRunVerified("patchDryFlow", bundle.getSha256()));

		HotRepairPatchBundle reloaded = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "dave");
		GmResult realAfterReload = svc.execute("patchDryFlow", player.getPlayerId(), "{\"targetLevel\":25}",
				"real after reload", false, "dave", false, reloaded.getSha256(), null);
		Assertions.assertFalse(realAfterReload.isOk(), "卸载重载后必须重新 DryRun 才允许 Real");
	}

	@Test
	@DisplayName("3. 在途 DryRun 于 DRAINING 后完成不回写凭证")
	public void testInFlightDryRunAfterDrainingDoesNotWriteCredential() throws Exception {
		String fqcn = "cn.game.games.net.game.gm.repair.patch.impl.SlowDryPatch";
		String src = """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.List;
				import java.util.Map;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class SlowDryPatch implements HotRepairPatch {
				    @Override public String repairId() { return "patchSlowDry"; }
				    @Override public String description() { return "slow dry"; }
				    @Override public List<String> requiredParams() { return List.of(); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public String apply(Player p, Map<String, Object> params) throws Exception {
				        Thread.sleep(250);
				        return "slow ok";
				    }
				}
				""";
		BuiltJar jar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, patchDir.resolve("slow-dry.jar"), Map.of(fqcn, src), List.of(fqcn), null);
		HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "dave");
		OpsRepairService svc = newServiceWithRegistry(registry, "game_1", null, null);

		AtomicReference<GmResult> dryResult = new AtomicReference<>();
		CountDownLatch started = new CountDownLatch(1);
		Thread t = Thread.ofVirtual().start(() -> {
			OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
			OpsRepairService.setAuthenticatedOperator("dave");
			try {
				started.countDown();
				dryResult.set(svc.execute("patchSlowDry", player.getPlayerId(), "{}", "slow dry", true, "dave", false, bundle.getSha256(), null));
			} finally {
				OpsRepairService.clearAuthenticatedRole();
				OpsRepairService.clearAuthenticatedOperator();
			}
		});
		Assertions.assertTrue(started.await(2, TimeUnit.SECONDS));
		long waitInFlight = System.currentTimeMillis() + 2000;
		while (bundle.getInFlightCount() == 0 && System.currentTimeMillis() < waitInFlight) {
			Thread.sleep(10);
		}
		Assertions.assertEquals(1, bundle.getInFlightCount());

		registry.unloadLocalPatch(bundle.getPatchId(), "dave");
		Assertions.assertEquals(HotRepairPatchState.DRAINING, bundle.getState());

		t.join(5000);
		Assertions.assertNotNull(dryResult.get());
		Assertions.assertTrue(dryResult.get().isOk());
		Assertions.assertFalse(registry.isDryRunVerified("patchSlowDry", bundle.getSha256()),
				"在途 DryRun 于 DRAINING 后完成绝不能回写演练凭证");
		waitForState(bundle, HotRepairPatchState.UNLOADED, 5000);
	}

	@Test
	@DisplayName("4. 跨服双通道转发（内置 8 参 vs 补丁 9 参）、跨服 DryRun 解锁与远端 SHA-256 校验")
	public void testCrossServerDualChannelAndRemoteValidation() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("remote-patch.jar"), "RemoteChannelPatch", "patchRemoteFlow");
		HotRepairPatchBundle bundle = registry.loadLocalPatch(jar.fileName(), jar.sha256(), "dave");

		AtomicInteger legacy8Calls = new AtomicInteger();
		AtomicInteger patch9Calls = new AtomicInteger();
		AtomicReference<String> capturedRemoteSha = new AtomicReference<>();

		GameServerInterface mockProxy = (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("executeOpsRepair".equals(method.getName())) {
						legacy8Calls.incrementAndGet();
						GmResult ok = GmResult.success("legacy remote ok", Map.of("repairId", args[0], "playerId", args[1]));
						ok.withDryRun((Boolean) args[4]).withTraceId((String) args[7]);
						return Future.succeededFuture(JsonUtil.toJsonString(ok));
					}
					if ("executeOpsRepairWithPatch".equals(method.getName())) {
						patch9Calls.incrementAndGet();
						capturedRemoteSha.set((String) args[8]);
						GmResult ok = GmResult.success("patch remote ok", Map.of("repairId", args[0], "playerId", args[1]));
						ok.withDryRun((Boolean) args[4]).withTraceId((String) args[7]);
						return Future.succeededFuture(JsonUtil.toJsonString(ok));
					}
					return null;
				});

		long remotePid = 99988199L;
		OpsRepairService forwardSvc = newServiceWithRegistry(registry, "game_1", "game_2", mockProxy);
		OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
		OpsRepairService.setAuthenticatedOperator("dave");

		// 内置算子走原 8 参
		GmResult builtInFwd = forwardSvc.execute("tdlv", remotePid, "{\"level\":15}", "builtin fwd", true, "dave");
		Assertions.assertTrue(builtInFwd.isOk());
		Assertions.assertEquals(1, legacy8Calls.get());
		Assertions.assertEquals(0, patch9Calls.get());

		// 补丁算子跨服 DryRun 走新 9 参并自动解锁 DryRun 凭证
		GmResult patchDryFwd = forwardSvc.execute("patchRemoteFlow", remotePid, "{\"targetLevel\":30}",
				"patch fwd dry", true, "dave", false, bundle.getSha256(), null);
		Assertions.assertTrue(patchDryFwd.isOk(), patchDryFwd.getSummary());
		Assertions.assertEquals(1, patch9Calls.get());
		Assertions.assertEquals(bundle.getSha256(), capturedRemoteSha.get());
		Assertions.assertTrue(registry.isDryRunVerified("patchRemoteFlow", bundle.getSha256()),
				"跨服在线转发 DryRun 成功后应在发起节点解锁凭证");

		// 远端旧 8 参入口拒绝补丁 repairId
		OpsRepairService remoteHostSvc = newServiceWithRegistry(registry, "game_2", null, null);
		GmResult old8Reject = remoteHostSvc.executeOnlineRemote("patchRemoteFlow", player.getPlayerId(),
				"{\"targetLevel\":30}", "old8 reject", true, "dave", false, "t1");
		Assertions.assertFalse(old8Reject.isOk());
		Assertions.assertEquals(ErrorMsgEnum.gm_cmd_not_exist.getId(), old8Reject.getErrorCode());

		// 远端新 9 参入口：SHA-256 不一致拒绝，一致放行（无需 AUTHENTICATED_ROLE ThreadLocal）
		OpsRepairService.clearAuthenticatedRole();
		GmResult badShaRemote = remoteHostSvc.executeOnlineRemoteWithPatch("patchRemoteFlow", player.getPlayerId(),
				"{\"targetLevel\":30}", "bad sha", true, "dave", false, "t2", "f".repeat(64));
		Assertions.assertFalse(badShaRemote.isOk());

		GmResult okRemote = remoteHostSvc.executeOnlineRemoteWithPatch("patchRemoteFlow", player.getPlayerId(),
				"{\"targetLevel\":30}", "ok remote", true, "dave", false, "t3", bundle.getSha256());
		Assertions.assertTrue(okRemote.isOk(), okRemote.getSummary());
	}

	@Test
	@DisplayName("5. 3 节点集群协调：全成功、单节点失败自动回滚、单节点超时兜底回滚与一致性判定")
	public void testThreeNodeClusterLoadRollbackAndConsistency() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("cluster-3node.jar"), "ClusterThreeNodePatch", "patchCluster3");
		OpsRepairService svc = newServiceWithRegistry(registry, "game_1", null, null);

		// 5a: 3 节点全成功
		List<String> unloadCalledOn = new CopyOnWriteArrayList<>();
		Map<String, GameServerInterface> okProxies = Map.of(
				"game_2", mockClusterNode("game_2", true, false, false, jar, unloadCalledOn, "ACTIVE"),
				"game_3", mockClusterNode("game_3", true, false, false, jar, unloadCalledOn, "ACTIVE"));

		HotRepairPatchClusterCoordinator coordOk = newTestCoordinator(registry, svc, "game_1",
				List.of("game_1", "game_2", "game_3"), okProxies, 300L);
		Map<String, Object> loadOk = coordOk.loadPatchCluster(jar.fileName(), jar.sha256(), true, "dave", "cluster ok", "tr-ok");
		Assertions.assertEquals(Boolean.TRUE, loadOk.get("ok"), String.valueOf(loadOk));
		Assertions.assertEquals(Boolean.TRUE, loadOk.get("consistent"));
		Assertions.assertEquals(Boolean.FALSE, loadOk.get("rolledBack"));
		Assertions.assertEquals(3, loadOk.get("nodeCount"));

		// 查询集群一致性：一致
		Map<String, Object> statusConsistent = coordOk.queryClusterPatchStatus(true);
		Assertions.assertEquals(Boolean.TRUE, statusConsistent.get("consistent"));
		Assertions.assertEquals(3, statusConsistent.get("nodeCount"));

		// 集群卸载
		Map<String, Object> unloadClusterRes = coordOk.unloadPatchCluster(String.valueOf(loadOk.get("patchId")), true, "dave", "cleanup", "tr-u1");
		Assertions.assertEquals(Boolean.TRUE, unloadClusterRes.get("ok"));
		Thread.sleep(100);
		registry.clearForTest();

		// 5b: 单节点失败 -> 自动 Fail-Closed 回滚已成功节点（game_1 本地 + game_2 远端）
		unloadCalledOn.clear();
		Map<String, GameServerInterface> failNodeProxies = Map.of(
				"game_2", mockClusterNode("game_2", true, false, false, jar, unloadCalledOn, "ACTIVE"),
				"game_3", mockClusterNode("game_3", false, false, false, jar, unloadCalledOn, "NONE"));
		HotRepairPatchClusterCoordinator coordFail = newTestCoordinator(registry, svc, "game_1",
				List.of("game_1", "game_2", "game_3"), failNodeProxies, 300L);
		Map<String, Object> loadFail = coordFail.loadPatchCluster(jar.fileName(), jar.sha256(), true, "dave", "cluster fail", "tr-fail");
		Assertions.assertEquals(Boolean.FALSE, loadFail.get("ok"));
		Assertions.assertEquals(Boolean.TRUE, loadFail.get("rolledBack"));
		Assertions.assertTrue(unloadCalledOn.contains("game_2"), "已成功的远端节点 game_2 必须被回滚卸载");
		Assertions.assertFalse(unloadCalledOn.contains("game_3"), "明确加载失败且未超时的 game_3 无需回滚");
		Assertions.assertNull(registry.findActiveBundleByRepairId("patchCluster3"), "本服 game_1 必须被回滚摘除");
		Thread.sleep(100);
		registry.clearForTest();

		// 5c: 单节点超时 -> 自动向已成功节点 AND 超时节点补发兜底卸载防裂脑
		unloadCalledOn.clear();
		Map<String, GameServerInterface> timeoutProxies = Map.of(
				"game_2", mockClusterNode("game_2", true, false, false, jar, unloadCalledOn, "ACTIVE"),
				"game_3", mockClusterNode("game_3", true, true, false, jar, unloadCalledOn, "ACTIVE"));
		HotRepairPatchClusterCoordinator coordTimeout = newTestCoordinator(registry, svc, "game_1",
				List.of("game_1", "game_2", "game_3"), timeoutProxies, 250L);
		Map<String, Object> loadTimeout = coordTimeout.loadPatchCluster(jar.fileName(), jar.sha256(), true, "dave", "cluster timeout", "tr-to");
		Assertions.assertEquals(Boolean.FALSE, loadTimeout.get("ok"));
		Assertions.assertEquals(Boolean.TRUE, loadTimeout.get("rolledBack"));
		Assertions.assertTrue(unloadCalledOn.contains("game_2"), "已成功节点 game_2 必须回滚");
		Assertions.assertTrue(unloadCalledOn.contains("game_3"), "超时节点 game_3 必须收到兜底卸载防裂脑");
		Assertions.assertNull(registry.findActiveBundleByRepairId("patchCluster3"), "本服 game_1 必须被回滚");

		// 5d: 一致性矩阵偏差检测（本服无补丁但 game_2 报告存在补丁 -> consistent=false）
		Map<String, Object> statusDiverged = coordTimeout.queryClusterPatchStatus(true);
		Assertions.assertEquals(Boolean.FALSE, statusDiverged.get("consistent"));
	}

	private GameServerInterface mockClusterNode(
			String serverId,
			boolean loadSuccess,
			boolean loadHangTimeout,
			boolean unloadFail,
			BuiltJar jar,
			List<String> unloadRecorder,
			String listPatchState) {
		String patchId = jar.fileName() + "@" + jar.sha256().substring(0, 12);
		return (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("loadOpsRepairPatch".equals(method.getName())) {
						if (loadHangTimeout) {
							return Promise.<String>promise().future();
						}
						if (loadSuccess) {
							return Future.succeededFuture(JsonUtil.toJsonString(Map.of(
									"serverId", serverId, "ok", true, "patchId", patchId,
									"jarFileName", jar.fileName(), "sha256", jar.sha256(),
									"state", "ACTIVE", "repairIds", List.of("patchCluster3"))));
						}
						return Future.succeededFuture(JsonUtil.toJsonString(Map.of(
								"serverId", serverId, "ok", false, "error", "simulated disk missing on " + serverId)));
					}
					if ("unloadOpsRepairPatch".equals(method.getName())) {
						unloadRecorder.add(serverId);
						if (unloadFail) {
							return Future.failedFuture("simulated unload error");
						}
						return Future.succeededFuture(JsonUtil.toJsonString(Map.of(
								"serverId", serverId, "ok", true, "patchId", patchId, "state", "DRAINING", "inFlight", 0)));
					}
					if ("listOpsRepairPatches".equals(method.getName())) {
						List<Map<String, Object>> patches = "ACTIVE".equals(listPatchState)
								? List.of(Map.of("patchId", patchId, "sha256", jar.sha256(), "state", "ACTIVE", "inFlight", 0))
								: List.of();
						return Future.succeededFuture(JsonUtil.toJsonString(Map.of(
								"serverId", serverId, "ok", true, "patchEnabled", true,
								"activeCount", patches.size(), "drainingCount", 0, "patches", patches)));
					}
					return null;
				});
	}

	private HotRepairPatchClusterCoordinator newTestCoordinator(
			HotRepairPatchRegistry reg,
			OpsRepairService svc,
			String selfId,
			List<String> nodes,
			Map<String, GameServerInterface> proxies,
			long loadTimeoutMs) {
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
				if (selfId.equals(serverId)) {
					throw new AssertionError("严禁对本服调用远程代理");
				}
				return proxies.get(serverId);
			}

			@Override
			protected long getLoadTimeoutMs() {
				return loadTimeoutMs;
			}
		};
	}

	private OpsRepairService newServiceWithRegistry(
			HotRepairPatchRegistry reg,
			String currentServerId,
			String remoteServerIdForMissingPlayers,
			GameServerInterface remoteProxy) {
		return new OpsRepairService() {
			@Override
			protected HotRepairPatchRegistry getPatchRegistry() {
				return reg;
			}

			@Override
			protected String getCurrentServerId() {
				return currentServerId;
			}

			@Override
			protected String getPlayerServerId(long playerId) {
				return remoteServerIdForMissingPlayers != null ? remoteServerIdForMissingPlayers : "";
			}

			@Override
			protected GameServerInterface getRemoteGameServerProxy(String serverId) {
				return remoteProxy;
			}

			@Override
			protected Player loadOfflinePlayer(long playerId) {
				return null;
			}

			@Override
			protected void persistPlayerCache(long playerId) {
			}

			@Override
			protected void persistSimplePlayer(Player p) {
			}
		};
	}

	private Player createOnlinePlayer(long pid, int level) {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("PatchTester_" + pid);
		data.setServerId("game_1");
		data.setLevel(level);
		data.setFightPower(1000);
		Player p = new Player(data);
		p.setOnline(true);
		return p;
	}

	private void removePlayer(Player p) {
		if (p == null) {
			return;
		}
		try {
			p.cancelAllTimer();
		} catch (Throwable ignored) {
		}
		cleanLane(p.getPlayerId());
	}

	private void cleanLane(long pid) {
		try {
			PlayerSaveCoordinator coord = PlayerSaveCoordinator.shared();
			Field lanesField = PlayerSaveCoordinator.class.getDeclaredField("lanes");
			lanesField.setAccessible(true);
			Map<?, ?> lanes = (Map<?, ?>) lanesField.get(coord);
			if (lanes != null) {
				lanes.remove(pid);
			}
		} catch (Throwable ignored) {
		}
		try {
			PlayerManager.getInstance().getAllPlayer().remove(pid);
		} catch (Throwable ignored) {
		}
	}

	private void waitForState(HotRepairPatchBundle bundle, HotRepairPatchState expected, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (bundle.getState() != expected && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		Assertions.assertEquals(expected, bundle.getState());
	}

	private Map<String, Object> waitForBatchTerminal(OpsRepairBatchManager mgr, String batchId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		Map<String, Object> snap = mgr.getBatchStatus(batchId);
		while (snap != null && !Boolean.TRUE.equals(snap.get("terminal")) && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
			snap = mgr.getBatchStatus(batchId);
		}
		Assertions.assertNotNull(snap);
		Assertions.assertEquals(Boolean.TRUE, snap.get("terminal"), "批量任务应在超时内结束: " + snap);
		return snap;
	}

	private void setRunMode(RunMode mode) throws Exception {
		Field modeField = ServerContext.class.getDeclaredField("runMode");
		modeField.setAccessible(true);
		modeField.set(ServerContext.getInstance(), mode);
	}
}
