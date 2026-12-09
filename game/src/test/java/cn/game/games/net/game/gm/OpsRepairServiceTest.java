package cn.game.games.net.game.gm;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.redisson.api.RLock;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.command.PlayerGm;
import cn.game.games.net.game.gm.repair.OpsRepairBatchManager;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.develop.DevelopModule;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.util.JsonUtil;
import cn.game.util.ObjUtil;
import io.vertx.core.Future;

/**
 * 生产受控具名修数服务、热重扫与生产门禁验证测试 (TC-C15-OPS-REPAIR-AND-PROD-GATE)
 * 覆盖条款：BR-16, EX-09, EX-12, AC-15, DC-17, DC-18, DR-09, DR-10, TW-06
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsRepairService 生产受控具名修数服务测试 (TC-C15-OPS-REPAIR-AND-PROD-GATE)")
public class OpsRepairServiceTest {

	private Player player;
	private OpsRepairService repairService;
	private Path tempAuditFile;

	@BeforeEach
	public void setUp() throws Exception {
		setRunMode(RunMode.DEV);
		ClassManager.getInstance().init();

		tempAuditFile = Files.createTempFile("ops-repair-audit-test-", ".jsonl");
		System.setProperty("gm.repair.auditFile", tempAuditFile.toAbsolutePath().toString());

		repairService = OpsRepairService.getInstance();
		repairService.initAuditLogger();

		long testPid = 99990005L;
		cleanLane(testPid);

		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(testPid);
		data.setUid(testPid);
		data.setName("OpsRepairTestPlayer");
		data.setServerId("game_test");
		data.setLevel(10);
		data.setExp(100);
		data.setVipLevel(1);
		data.setRefreshDay(20261115);
		data.setOfflineTime(System.currentTimeMillis());

		player = new Player(data);
		player.setOnline(true);
		PlayerHelper.addResources(player, Asset.gold.ID, 500, OpType.GM, false);

		PlayerManager.getInstance().initAdd(player);

		// 初始化 GmDispatcher 注册 repair 动作
		GmDispatcher dispatcher = GmDispatcher.getInstance();
		if (!dispatcher.hasCommand("player.time.offset")) { dispatcher.registerBean(new PlayerGm()); }
		if (!dispatcher.hasCommand("repair.list")) { dispatcher.registerBean(repairService); }
		
	}

	@AfterEach
	public void tearDown() throws Exception {
		setRunMode(RunMode.DEV);
		System.clearProperty("gm.repair.auditFile");
		if (tempAuditFile != null) {
			Files.deleteIfExists(tempAuditFile);
		}
		if (player != null) {
			cleanLane(player.getPlayerId());
		}
	}

	@Test
	@DisplayName("1. 具名修数算子元数据列表查询 (repair.list 在 DEV 与 PRODUCTION 均可用)")
	public void testRepairListAvailableInProduction() throws Exception {
		// 在 DEV 模式下查询
		List<Map<String, Object>> listDev = repairService.list();
		Assertions.assertNotNull(listDev);
		Assertions.assertEquals(9, listDev.size());

		// 验证 9 个内置算子存在且携带声明式 uiSchema
		List<String> repairIds = listDev.stream().map(m -> (String) m.get("repairId")).toList();
		Assertions.assertTrue(repairIds.contains("tdlv"));
		Assertions.assertTrue(repairIds.contains("questState"));
		Assertions.assertTrue(repairIds.contains("battleHighest"));
		Assertions.assertTrue(repairIds.contains("recalcPower"));
		Assertions.assertTrue(repairIds.contains("deductDuplicateItem"));
		Assertions.assertTrue(repairIds.contains("dataFix"));
		Assertions.assertTrue(repairIds.contains("adjustResourceOrItem"));
		Assertions.assertTrue(repairIds.contains("fixQuestStateGeneric"));
		Assertions.assertTrue(repairIds.contains("fixUnlockOrProgress"));
		for (Map<String, Object> opMeta : listDev) {
			Assertions.assertTrue(opMeta.get("uiSchema") instanceof Map, "内置算子应携带声明式 uiSchema: " + opMeta.get("repairId"));
		}

		// 切换到 PRODUCTION 模式，验证 repair.list (OPS_SAFE) 仍可调用
		setRunMode(RunMode.PRODUCTION);
		GmResult resProd = GmDispatcher.getInstance().dispatchAction("repair.list", 0, Map.of(), "trace-list-prod", false);
		Assertions.assertTrue(resProd.isOk(), "repair.list 作为 OPS_SAFE 必须在生产环境可查");
	}

	@Test
	@DisplayName("2. dryRun=true 演练执行：沙箱克隆、零副作用与字段级 JSON Diff 生成")
	public void testRepairExecuteDryRunDiff() throws Exception {
		long pid = player.getPlayerId();
		int oldLevel = player.getDevelopModule().getHeavenlyDaoLevel();

		// 执行 dryRun=true
		GmResult result = repairService.execute(
				"tdlv",
				pid,
				"{\"level\": 15}",
				"天道等级演练对比",
				true,
				"tester-dryrun");

		Assertions.assertTrue(result.isOk(), "dryRun 执行应成功: " + result.getMessage() + ", code=" + result.getErrorCode());
		Assertions.assertTrue(result.isDryRun(), "返回体 dryRun 标记应为 true");
		Assertions.assertNotNull(result.getDiff(), "dryRun 应产出结构化 Diff 记录");

		List<?> diffList = (List<?>) result.getDiff();
		Assertions.assertFalse(diffList.isEmpty(), "Diff 列表不能为空");

		// 验证真实在线玩家数据完全未变（零副作用）
		Assertions.assertEquals(oldLevel, player.getDevelopModule().getHeavenlyDaoLevel(),
				"dryRun=true 真实玩家天道等级绝不能改变");
	}

	@Test
	@DisplayName("3. dryRun=false 真实修数：状态变更、持久化与审计记录")
	public void testRepairExecuteRealMutation() throws Exception {
		long pid = player.getPlayerId();
		int targetLevel = 18;

		// 执行真实修改
		GmResult result = repairService.execute(
				"tdlv",
				pid,
				"{\"level\": " + targetLevel + "}",
				"生产天道修为真实修复",
				false,
				"ops-admin");

		Assertions.assertTrue(result.isOk(), "真实修数执行应成功: " + result.getMessage() + ", code=" + result.getErrorCode());
		Assertions.assertFalse(result.isDryRun(), "返回体 dryRun 标记应为 false");
		Assertions.assertEquals(targetLevel, player.getDevelopModule().getHeavenlyDaoLevel(),
				"真实玩家天道等级应已修改生效");
	}

	@Test
	@DisplayName("4. 审计日志：本地 JSONL 文件落盘与 repair.auditLog 内存查询")
	public void testOpsRepairAuditLog() throws Exception {
		long pid = player.getPlayerId();

		// 执行一次修数产生日志
		repairService.execute("recalcPower", pid, "{}", "战力重算", false, "ops-auditor");

		// 通过 repair.auditLog 查询
		List<Map<String, Object>> logs = repairService.auditLog(pid, 10);
		Assertions.assertNotNull(logs);
		Assertions.assertFalse(logs.isEmpty(), "应能查询到修数审计日志");

		Map<String, Object> latest = logs.get(0);
		Assertions.assertEquals("recalcPower", latest.get("repairId"));
		Assertions.assertEquals("战力重算", latest.get("reason"));
		Assertions.assertEquals("ops-auditor", latest.get("operator"));

		// 检查本地 JSONL 文件内容
		List<String> lines = Files.readAllLines(tempAuditFile);
		Assertions.assertFalse(lines.isEmpty(), "JSONL 审计日志文件必须包含落盘记录");
		Assertions.assertTrue(lines.stream().anyMatch(line -> line.contains("recalcPower") && line.contains("战力重算")),
				"JSONL 记录内容必须与审计字段一致");
	}

	@Test
	@DisplayName("5. repair.rescan (gm.hotReloadScan) 热更新重扫测试")
	public void testRepairRescan() throws Exception {
		GmResult rescanResult = repairService.rescan();
		Assertions.assertTrue(rescanResult.isOk(), "rescan 重扫应成功");
		Map<?, ?> data = (Map<?, ?>) rescanResult.getData();
		Assertions.assertNotNull(data);
		Assertions.assertTrue(((Number) data.get("actionCount")).intValue() > 0, "重扫后动作数应大于0");

		// 验证别名 gm.hotReloadScan 同样生效
		GmResult aliasResult = GmDispatcher.getInstance().dispatchAction("gm.hotReloadScan", 0, Map.of(), "trace-rescan", false);
		Assertions.assertTrue(aliasResult.isOk(), "别名 gm.hotReloadScan 应正确分发");
	}

	@Test
	@DisplayName("6. 生产门禁排他性：PRODUCTION 模式放行 OPS_REPAIR / OPS_SAFE，硬阻断 DEV_TEST_ONLY")
	public void testProductionGateExclusivity() throws Exception {
		setRunMode(RunMode.PRODUCTION);

		// DEV_TEST_ONLY 动作（如 time.offset）必须被阻断
		GmResult blockDev = GmDispatcher.getInstance().dispatchAction("player.time.offset", 0, Map.of("offset", "+1h"), "trace-gate-1", false);
		Assertions.assertFalse(blockDev.isOk(), "生产模式必须阻断 DEV_TEST_ONLY 动作");
		Assertions.assertEquals(ErrorMsgEnum.production_gm_not_allow.ID, blockDev.getErrorCode());

		// OPS_SAFE 动作（如 repair.list）必须放行
		GmResult allowSafe = GmDispatcher.getInstance().dispatchAction("repair.list", 0, Map.of(), "trace-gate-2", false);
		Assertions.assertTrue(allowSafe.isOk(), "生产模式必须放行 OPS_SAFE 动作");

		// OPS_REPAIR 动作（如 repair.rescan）必须放行
		GmResult allowRepair = GmDispatcher.getInstance().dispatchAction("repair.rescan", 0, Map.of(), "trace-gate-3", false);
		Assertions.assertTrue(allowRepair.isOk(), "生产模式必须放行 OPS_REPAIR 动作");
	}

	@Test
	@DisplayName("7. 离线修数并发保护与 finally 清理闭环验证")
	public void testOfflineLockAndCleanup() throws Exception {
		long offlinePid = 99990006L;
		cleanLane(offlinePid);

		// 确保该离线玩家在内存中不存在
		Assertions.assertNull(PlayerManager.getInstance().getPlayer(offlinePid));

		// 模拟加锁冲突或者离线执行
		boolean locked = repairService.acquireOfflineLock(offlinePid);
		Assertions.assertTrue(locked, "首次尝试获取离线玩家分布式锁应成功");

		// 再次获取相同锁应失败（跨线程模拟并发冲突）
		java.util.concurrent.atomic.AtomicBoolean acquiredOther = new java.util.concurrent.atomic.AtomicBoolean(true);
		Thread lockThread = new Thread(() -> acquiredOther.set(repairService.tryAcquireOfflineLockOnly(offlinePid)));
		lockThread.start();
		lockThread.join();
		Assertions.assertFalse(acquiredOther.get(), "锁已被占用时跨线程再次获取应冲突失败");

		// 释放锁
		repairService.releaseOfflineLock(offlinePid);

		// 释放后再获取应成功
		boolean reLocked = repairService.acquireOfflineLock(offlinePid);
		Assertions.assertTrue(reLocked, "释放锁后应能再次成功获取");
		repairService.releaseOfflineLock(offlinePid);
	}

	@Test
	@DisplayName("8. dataFix 算子不支持 dryRun 保护及参数边界校验")
	public void testDataFixDryRunRejection() throws Exception {
		long pid = player.getPlayerId();
		GmResult resDry = repairService.execute("dataFix", pid, "{\"methodName\":\"testFix\"}", "修数测试", true, "tester");
		Assertions.assertFalse(resDry.isOk(), "dataFix 算子严禁 dryRun 演练模式");
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, resDry.getErrorCode());

		GmResult resEmpty = repairService.execute("dataFix", pid, "{}", "缺少methodName", false, "tester");
		Assertions.assertFalse(resEmpty.isOk(), "缺少必填参数必须快速失败");
	}

	@Test
	@DisplayName("9. tdlv 下限校验与 battleHighest 别名 stuck_battle 校验")
	public void testTdlvBoundaryAndBattleAlias() throws Exception {
		long pid = player.getPlayerId();
		GmResult resBadLevel = repairService.execute("tdlv", pid, "{\"level\": 0}", "无效等级", false, "tester");
		Assertions.assertFalse(resBadLevel.isOk(), "等级<=0必须被拦截");

		GmResult resAlias = repairService.execute("stuck_battle", pid, "{\"highestBattleId\": 20}", "清理卡死战斗", false, "tester");
		Assertions.assertTrue(resAlias.isOk(), "算子别名 stuck_battle 应能正常执行修数");
	}

	@Test
	@DisplayName("10. 非法 params JSON 必须 Fail-Fast 返回 request_parameter_error")
	public void testInvalidParamsJsonFailFast() {
		long pid = player.getPlayerId();
		GmResult res = repairService.execute("tdlv", pid, "{broken_json", "非法JSON测试", true, "tester");
		Assertions.assertFalse(res.isOk(), "非法 params JSON 必须直接失败，不能静默回退为空 Map");
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, res.getErrorCode());
		Assertions.assertTrue(res.getSummary().contains("params JSON 格式错误"));
	}

	@Test
	@DisplayName("11. 离线锁生产/Redis环境 Fail-Closed 且测试子类不污染全局单例")
	public void testOfflineLockFailClosedAndSingletonIsolation() throws Exception {
		OpsRepairService singletonBefore = OpsRepairService.getInstance();
		long offlinePid = 99990011L;

		OpsRepairService redisFailSub = new OpsRepairService() {
			@Override
			protected RLock acquireDistributedOfflineLock(long playerId, boolean wait) {
				throw new IllegalStateException("simulated redisson failure");
			}

			@Override
			protected boolean isRedisInitialized() {
				return true;
			}
		};

		// 确认测试子类不会覆盖全局单例
		Assertions.assertSame(singletonBefore, OpsRepairService.getInstance(),
				"匿名测试子类实例化绝不能污染 OpsRepairService 全局单例");

		// Redis 可用时（即使 DEV 模式）捕获异常也必须 fail-closed 返回 false，并释放本地锁
		Assertions.assertFalse(redisFailSub.acquireOfflineLock(offlinePid), "Redis异常时 acquireOfflineLock 必须 Fail-Closed");
		Assertions.assertFalse(redisFailSub.tryAcquireOfflineLockOnly(offlinePid), "Redis异常时 tryAcquireOfflineLockOnly 必须 Fail-Closed");

		// PRODUCTION 模式下即使无 Redis，异常同样必须 fail-closed
		OpsRepairService prodFailSub = new OpsRepairService() {
			@Override
			protected RLock acquireDistributedOfflineLock(long playerId, boolean wait) {
				throw new IllegalStateException("simulated prod redisson failure");
			}

			@Override
			protected boolean isRedisInitialized() {
				return false;
			}
		};
		setRunMode(RunMode.PRODUCTION);
		Assertions.assertFalse(prodFailSub.acquireOfflineLock(offlinePid), "PRODUCTION 模式 Redisson 异常必须返回 false");
		Assertions.assertFalse(prodFailSub.tryAcquireOfflineLockOnly(offlinePid), "PRODUCTION 模式 tryAcquireOfflineLockOnly 异常必须返回 false");
	}

	@Test
	@DisplayName("12. 在线 dryRun=true 不产生 PlayerData.fightPower 假阳性 Diff 且返回 sandboxNotice")
	public void testOnlineDryRunNoFightPowerFalsePositiveAndSandboxNotice() {
		long pid = player.getPlayerId();
		player.getData().setFightPower(54321);
		player.getData().setUnionId(888L);
		player.getData().setUnionName("TestGuild");

		// questState 在无卡死任务时不会修改 fightPower，验证沙箱克隆不会产生 fightPower 假阳性 Diff
		GmResult res = repairService.execute("questState", pid, "{}", "检查沙箱标量无假阳性Diff", true, "tester");
		Assertions.assertTrue(res.isOk(), "在线 dryRun 应成功: " + res.getSummary());
		Assertions.assertTrue(res.isDryRun());
		List<?> diffs = (List<?>) res.getDiff();
		Assertions.assertNotNull(diffs);
		boolean hasFightPowerDiff = diffs.stream()
				.filter(Map.class::isInstance)
				.map(m -> String.valueOf(((Map<?, ?>) m).get("path")))
				.anyMatch(p -> p.contains("fightPower"));
		Assertions.assertFalse(hasFightPowerDiff, "fightPower 未修改时在线 dryRun 不得产生假阳性 Diff: " + diffs);
		Assertions.assertEquals(54321, player.getData().getFightPower(), "原玩家 fightPower 不得被修改");

		Map<?, ?> data = (Map<?, ?>) res.getData();
		Assertions.assertNotNull(data);
		Assertions.assertEquals(OpsRepairService.SANDBOX_NOTICE, data.get("sandboxNotice"));
	}

	@Test
	@DisplayName("13. 单表模式下离线 dryRun 与失败离线清理不泄漏临时实例与 PLAYER_SERVER_ID，未决保存时保留路由键")
	public void testOfflineSingleTableCleanupAndRouteKeyProtection() throws Exception {
		long dryPid = 999900131L;
		long failOpPid = 999900132L;
		long frozenPid = 999900133L;
		cleanLane(dryPid);
		cleanLane(failOpPid);
		cleanLane(frozenPid);

		try {
			// 13a: 离线 dryRun=true，模拟 PlayerHelper.loadPlayerFromDb 在单表模式下经 PlayerWriteGuard 标脏
			AtomicBoolean dryRouteDeleted = new AtomicBoolean(false);
			AtomicBoolean dryPersistCalled = new AtomicBoolean(false);
			OpsRepairService drySvc = new OpsRepairService() {
				@Override
				protected Player loadOfflinePlayer(long playerId) {
					Player temp = createTempOfflinePlayer(playerId);
					PlayerManager.getInstance().initAdd(temp);
					// 模拟 initPlayerModuleFromDb -> PlayerWriteGuard 标脏 PlayerSaveCoordinator
					PlayerWriteGuard.run(temp, () -> {});
					return temp;
				}

				@Override
				protected void persistPlayerCache(long playerId) {
					dryPersistCalled.set(true);
				}

				@Override
				protected void persistSimplePlayer(Player p) {
					dryPersistCalled.set(true);
				}

				@Override
				protected void deletePlayerServerIdRoute(long playerId) {
					dryRouteDeleted.set(true);
				}
			};
			GmResult dryRes = drySvc.execute("tdlv", dryPid, "{\"level\":12}", "离线演练清理测试", true, "tester");
			Assertions.assertTrue(dryRes.isOk(), "离线 dryRun 应成功: " + dryRes.getSummary());
			Assertions.assertFalse(dryPersistCalled.get(), "离线 dryRun 严禁触发持久化保存");
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(dryPid), "离线 dryRun 结束后不得泄漏临时 Player");
			Assertions.assertNull(PlayerSaveCoordinator.shared().status(dryPid), "离线 dryRun 结束后不得残留脏 SaveCoordinator lane");
			Assertions.assertTrue(dryRouteDeleted.get(), "clearPlayer 成功时必须删除 PLAYER_SERVER_ID 路由键");

			// 13b: 离线 dryRun=false 且算子在落盘前业务失败（如 level=0）-> 清理临时实例并删除路由键
			AtomicBoolean failOpRouteDeleted = new AtomicBoolean(false);
			OpsRepairService failOpSvc = new OpsRepairService() {
				@Override
				protected Player loadOfflinePlayer(long playerId) {
					Player temp = createTempOfflinePlayer(playerId);
					PlayerManager.getInstance().initAdd(temp);
					PlayerWriteGuard.run(temp, () -> {});
					return temp;
				}

				@Override
				protected void deletePlayerServerIdRoute(long playerId) {
					failOpRouteDeleted.set(true);
				}
			};
			GmResult failOpRes = failOpSvc.execute("tdlv", failOpPid, "{\"level\":0}", "离线失败清理测试", false, "tester");
			Assertions.assertFalse(failOpRes.isOk(), "非法等级参数应失败");
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(failOpPid), "算子失败时不得泄漏离线临时 Player");
			Assertions.assertNull(PlayerSaveCoordinator.shared().status(failOpPid), "算子失败时不得残留脏 lane");
			Assertions.assertTrue(failOpRouteDeleted.get(), "算子未落盘失败且清理成功时应释放 PLAYER_SERVER_ID");

			// 13c: 离线 dryRun=false，落盘失败且 PlayerSaveCoordinator 处于冻结/风险态 -> clearPlayer 返回 false，绝不误删路由键
			AtomicBoolean frozenRouteDeleted = new AtomicBoolean(false);
			setRunMode(RunMode.PRODUCTION);
			OpsRepairService frozenSvc = new OpsRepairService() {
				@Override
				protected RLock acquireDistributedOfflineLock(long playerId, boolean wait) {
					return createNoopRLock();
				}

				@Override
				protected Player loadOfflinePlayer(long playerId) {
					Player temp = createTempOfflinePlayer(playerId);
					PlayerManager.getInstance().initAdd(temp);
					return temp;
				}

				@Override
				protected void persistPlayerCache(long playerId) {
					Player p = PlayerManager.getInstance().getPlayer(playerId);
					PlayerSaveCoordinator.shared().freezePayment(playerId, p, new IllegalStateException("simulated unknown save"));
					throw new IllegalStateException("simulated save failure");
				}

				@Override
				protected void deletePlayerServerIdRoute(long playerId) {
					frozenRouteDeleted.set(true);
				}
			};
			GmResult frozenRes = frozenSvc.execute("tdlv", frozenPid, "{\"level\":15}", "离线未决保存保护测试", false, "tester");
			Assertions.assertFalse(frozenRes.isOk(), "生产离线落盘失败必须返回失败");
			Assertions.assertNotNull(PlayerManager.getInstance().getPlayer(frozenPid), "保存处于风险冻结态时必须保留临时对象");
			Assertions.assertFalse(frozenRouteDeleted.get(), "clearPlayer 返回 false 时严禁误删 PLAYER_SERVER_ID 路由键");
		} finally {
			cleanLane(dryPid);
			cleanLane(failOpPid);
			cleanLane(frozenPid);
		}
	}

	@Test
	@DisplayName("14. executeOffline 二次在线切换分支（本服上线 / 跨服上线）且离线锁仅释放一次")
	public void testExecuteOfflineSecondaryOnlineSwitchLocalAndRemote() throws Exception {
		// 14a: 初次判定离线 -> 获取离线锁 -> 二次检查发现已在本服上线 -> 单次释放锁 -> 转本服在线执行
		long localSwitchPid = player.getPlayerId();
		AtomicInteger localOnlineCalls = new AtomicInteger(0);
		AtomicInteger localReleaseCount = new AtomicInteger(0);
		AtomicBoolean localLoadCalled = new AtomicBoolean(false);

		OpsRepairService localSwitchSvc = new OpsRepairService() {
			@Override
			protected boolean isOnlineInCurrentServer(long playerId) {
				// 第 1 次在 execute() 返回 false 进入离线分支；第 2 次在 executeOffline() 二次检查返回 true
				return localOnlineCalls.incrementAndGet() >= 2;
			}

			@Override
			protected String getPlayerServerId(long playerId) {
				return "";
			}

			@Override
			public void releaseOfflineLock(long playerId) {
				localReleaseCount.incrementAndGet();
				super.releaseOfflineLock(playerId);
			}

			@Override
			protected Player loadOfflinePlayer(long playerId) {
				localLoadCalled.set(true);
				throw new AssertionError("切换本服在线后不应再加载离线 DB");
			}
		};

		GmResult localRes = localSwitchSvc.execute("tdlv", localSwitchPid, "{\"level\":16}", "离线转本服在线竞态测试", true, "tester");
		Assertions.assertTrue(localRes.isOk(), "离线二次检查转本服在线应成功: " + localRes.getSummary());
		Assertions.assertFalse(localLoadCalled.get(), "转本服在线后不得调用 loadOfflinePlayer");
		Assertions.assertEquals(1, localReleaseCount.get(), "离线锁在切换在线分支中必须仅释放一次，杜绝双释放竞态");

		// 14b: 初次判定离线 -> 获取离线锁 -> 二次检查发现已在远端服上线 -> 单次释放锁 -> 转跨服 RPC
		long remoteSwitchPid = 999900142L;
		AtomicInteger remoteCheckCalls = new AtomicInteger(0);
		AtomicInteger remoteReleaseCount = new AtomicInteger(0);
		AtomicBoolean remoteLoadCalled = new AtomicBoolean(false);
		AtomicReference<String> forwardedServer = new AtomicReference<>();

		GameServerInterface mockProxy = createMockGameServerProxy((repairId, pid, paramsJson, reason, dryRun, op, kick, traceId) -> {
			GmResult r = GmResult.success("remote switched ok", Map.of("repairId", repairId, "playerId", pid, "dryRun", dryRun));
			r.withDryRun(dryRun).withTraceId(traceId).withDiff(List.of(Map.of("path", "DevelopModule.heavenlyDaoLevel", "before", 1, "after", 22)));
			return Future.succeededFuture(JsonUtil.toJsonString(r));
		});

		OpsRepairService remoteSwitchSvc = new OpsRepairService() {
			@Override
			protected boolean isOnlineInCurrentServer(long playerId) {
				return false;
			}

			@Override
			protected String getPlayerServerId(long playerId) {
				// 第 1 次在 execute() 返回空进入离线；第 2 次在 executeOffline() 二次检查返回远端服
				return remoteCheckCalls.incrementAndGet() >= 2 ? "game_remote_2" : "";
			}

			@Override
			protected GameServerInterface getRemoteGameServerProxy(String serverId) {
				forwardedServer.set(serverId);
				return mockProxy;
			}

			@Override
			public void releaseOfflineLock(long playerId) {
				remoteReleaseCount.incrementAndGet();
				super.releaseOfflineLock(playerId);
			}

			@Override
			protected Player loadOfflinePlayer(long playerId) {
				remoteLoadCalled.set(true);
				throw new AssertionError("切换跨服在线后不应再加载离线 DB");
			}
		};

		GmResult remoteRes = remoteSwitchSvc.execute("tdlv", remoteSwitchPid, "{\"level\":22}", "离线转跨服在线竞态测试", true, "tester");
		Assertions.assertTrue(remoteRes.isOk(), "离线二次检查转跨服在线应成功: " + remoteRes.getSummary());
		Assertions.assertEquals("game_remote_2", forwardedServer.get());
		Assertions.assertFalse(remoteLoadCalled.get(), "转跨服在线后不得调用 loadOfflinePlayer");
		Assertions.assertEquals(1, remoteReleaseCount.get(), "离线锁在切换跨服在线分支中必须仅释放一次");
		Assertions.assertEquals("game_remote_2", ((Map<?, ?>) remoteRes.getData()).get("executedServerId"));
	}

	@Test
	@DisplayName("15. 跨服点对点在线转发、远端下线不回环与 ServerHelper.getGameServerProxy 防误用校验")
	public void testCrossServerForwardAndRemoteOfflineRace() {
		long remotePid = 99990015L;
		AtomicReference<String> capturedOp = new AtomicReference<>();
		AtomicReference<String> capturedTrace = new AtomicReference<>();

		GameServerInterface mockProxy = createMockGameServerProxy((repairId, pid, paramsJson, reason, dryRun, op, kick, traceId) -> {
			capturedOp.set(op);
			capturedTrace.set(traceId);
			GmResult remote = GmResult.success("远端修数成功", Map.of("repairId", repairId, "playerId", pid, "dryRun", dryRun));
			remote.withDryRun(dryRun).withTraceId(traceId).withDiff(List.of(Map.of("path", "PlayerData.level", "before", 10, "after", 20)));
			return Future.succeededFuture(JsonUtil.toJsonString(remote));
		});

		OpsRepairService forwardSvc = new OpsRepairService() {
			@Override
			protected String getCurrentServerId() {
				return "game_node_1";
			}

			@Override
			protected boolean isOnlineInCurrentServer(long playerId) {
				return false;
			}

			@Override
			protected String getPlayerServerId(long playerId) {
				return "game_node_2";
			}

			@Override
			protected GameServerInterface getRemoteGameServerProxy(String serverId) {
				Assertions.assertEquals("game_node_2", serverId);
				return mockProxy;
			}
		};

		GmResult res = forwardSvc.execute("tdlv", remotePid, "{\"level\":20}", "跨服转发测试", true, "ops-carol");
		Assertions.assertTrue(res.isOk(), "跨服转发应成功: " + res.getSummary());
		Assertions.assertEquals("ops-carol", capturedOp.get());
		Assertions.assertNotNull(capturedTrace.get());
		Assertions.assertEquals(capturedTrace.get(), res.getTraceId());
		Map<?, ?> data = (Map<?, ?>) res.getData();
		Assertions.assertEquals("game_node_2", data.get("executedServerId"));
		Assertions.assertEquals("game_node_1", data.get("forwardedFromServerId"));

		// 发起方节点审计日志必须已合并写入
		List<Map<String, Object>> audits = forwardSvc.auditLog(remotePid, 5);
		Assertions.assertFalse(audits.isEmpty(), "发起方节点应记录跨服修数合并审计");
		Assertions.assertEquals("game_node_2", audits.get(0).get("executedServerId"));

		// 远端到达时玩家刚下线：返回 player_not_online，不二次转发、不盲转离线
		GmResult goneRes = repairService.executeOnlineRemote("tdlv", 999900159L, "{\"level\":20}", "下线竞态测试", false, "ops-carol", false, "trace-gone");
		Assertions.assertFalse(goneRes.isOk());
		Assertions.assertEquals(ErrorMsgEnum.player_not_online.ID, goneRes.getErrorCode());

		// ServerHelper.getGameServerProxy 严格点对点参数校验
		Assertions.assertThrows(IllegalArgumentException.class, () -> ServerHelper.getGameServerProxy(""));
		String curSid = ServerContext.getInstance().getServerId();
		if (curSid != null && !curSid.isBlank()) {
			Assertions.assertThrows(IllegalArgumentException.class, () -> ServerHelper.getGameServerProxy(curSid));
		}
		Assertions.assertThrows(IllegalStateException.class, () -> ServerHelper.getGameServerProxy("non_self_node_xyz"));
	}

	@Test
	@DisplayName("16. 修后踢重连 (kickAfterRepair) 严格触发条件：dryRun/离线/落盘失败绝不踢人，成功仅踢一次")
	public void testKickAfterRepairStrictConditions() throws Exception {
		long pid = player.getPlayerId();
		AtomicInteger kickCalls = new AtomicInteger(0);
		AtomicBoolean failSave = new AtomicBoolean(false);
		AtomicBoolean failKick = new AtomicBoolean(false);

		OpsRepairService kickSvc = new OpsRepairService() {
			@Override
			protected void persistPlayerCache(long playerId) {
				if (failSave.get()) {
					throw new IllegalStateException("simulated saveClientCache failure");
				}
			}

			@Override
			protected void persistSimplePlayer(Player p) {
				// no-op success
			}

			@Override
			protected void performPostRepairKick(long playerId) {
				kickCalls.incrementAndGet();
				if (failKick.get()) {
					throw new IllegalStateException("simulated logout error");
				}
			}
		};

		// 1) dryRun=true + kickAfterRepair=true -> 绝不踢人
		GmResult dryKick = kickSvc.execute("tdlv", pid, "{\"level\":19}", "演练不踢人", true, "tester", true);
		Assertions.assertTrue(dryKick.isOk());
		Assertions.assertEquals(0, kickCalls.get(), "dryRun=true 绝不能触发踢人");

		// 2) saveClientCache 失败 + kickAfterRepair=true -> 绝不踢人（DEV 与 PRODUCTION 均不踢）
		failSave.set(true);
		GmResult devSaveFail = kickSvc.execute("tdlv", pid, "{\"level\":20}", "保存失败不踢人DEV", false, "tester", true);
		Assertions.assertTrue(devSaveFail.isOk());
		Assertions.assertEquals(0, kickCalls.get(), "DEV 模式落盘失败时同样绝不能触发踢人");

		setRunMode(RunMode.PRODUCTION);
		GmResult prodSaveFail = kickSvc.execute("tdlv", pid, "{\"level\":21}", "保存失败不踢人PROD", false, "tester", true);
		Assertions.assertFalse(prodSaveFail.isOk());
		Assertions.assertEquals(0, kickCalls.get(), "PRODUCTION 模式落盘失败时绝不能触发踢人");
		setRunMode(RunMode.DEV);

		// 3) 在线真实修数 + 落盘成功 + kickAfterRepair=true -> 触发 1 次踢人
		failSave.set(false);
		GmResult okKick = kickSvc.execute("tdlv", pid, "{\"level\":22}", "落盘成功踢重连", false, "tester", true);
		Assertions.assertTrue(okKick.isOk());
		Assertions.assertEquals(1, kickCalls.get(), "在线真实修数落盘成功后必须触发恰好一次安全踢下线");
		Map<?, ?> okData = (Map<?, ?>) okKick.getData();
		Assertions.assertEquals(Boolean.TRUE, okData.get("kickTriggered"));
		Assertions.assertEquals(Boolean.TRUE, okData.get("kickOk"));

		// 4) 踢人异常时不覆盖修数落盘已成功的事实，仅回传 kickOk=false
		failKick.set(true);
		GmResult kickErrRes = kickSvc.execute("tdlv", pid, "{\"level\":23}", "踢人异常不覆盖修数成功", false, "tester", true);
		Assertions.assertTrue(kickErrRes.isOk(), "踢人异常不得覆盖已成功的修数结果");
		Map<?, ?> errData = (Map<?, ?>) kickErrRes.getData();
		Assertions.assertEquals(Boolean.TRUE, errData.get("kickTriggered"));
		Assertions.assertEquals(Boolean.FALSE, errData.get("kickOk"));
		Assertions.assertNotNull(errData.get("kickError"));
	}

	@Test
	@DisplayName("17. dataFix 允许 playerId=0 全局执行且不盲调离线加载，其余算子拒绝 playerId<=0")
	public void testDataFixZeroPlayerIdConsistency() {
		AtomicBoolean offlineLoadCalled = new AtomicBoolean(false);
		OpsRepairService svc = new OpsRepairService() {
			@Override
			protected Player loadOfflinePlayer(long playerId) {
				offlineLoadCalled.set(true);
				throw new AssertionError("dataFix(playerId=0) 不得触发 loadPlayerFromDb(0)");
			}
		};

		// 非 dataFix 算子传 playerId=0 必须拒绝
		GmResult zeroTdlv = svc.execute("tdlv", 0L, "{\"level\":10}", "非法0玩家ID", true, "tester");
		Assertions.assertFalse(zeroTdlv.isOk());
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, zeroTdlv.getErrorCode());

		// dataFix 传 playerId=0 直接走全局算子分支，不触发离线加载
		GmResult zeroDataFix = svc.execute("dataFix", 0L, "{\"methodName\":\"nonExistentDataFixMethod\"}", "全局dataFix测试", false, "tester");
		Assertions.assertFalse(zeroDataFix.isOk());
		Assertions.assertFalse(offlineLoadCalled.get(), "dataFix(playerId=0) 绝不能调用 loadPlayerFromDb(0)");
		Assertions.assertTrue(zeroDataFix.getSummary().contains("DataFixManager"),
				"应直接路由到 DataFixManager 调用分支而非 player_not_exist: " + zeroDataFix.getSummary());
	}

	@Test
	@DisplayName("18. 受控异步批量修数：禁止 dataFix、上限拦截、去重、熔断 SKIPPED_CIRCUIT_OPEN 与主动取消")
	public void testOpsRepairBatchManagerLifecycle() throws Exception {
		long pid = player.getPlayerId();
		OpsRepairBatchManager batchManager = new OpsRepairBatchManager(repairService);

		// 1) 显式禁止批量调用 dataFix
		GmResult rejectDataFix = batchManager.submitBatch("dataFix", List.of(pid), "{\"methodName\":\"x\"}", "禁止批量dataFix", false, "tester", false, 0, false, 5);
		Assertions.assertFalse(rejectDataFix.isOk());
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, rejectDataFix.getErrorCode());

		// 2) 超上限拦截
		List<Long> overLimit = new ArrayList<>();
		for (long i = 1; i <= OpsRepairBatchManager.HARD_MAX_BATCH_SIZE + 1; i++) {
			overLimit.add(i);
		}
		GmResult rejectLimit = batchManager.submitBatch("tdlv", overLimit, "{\"level\":10}", "超上限测试", true, "tester", false, 0, false, 5);
		Assertions.assertFalse(rejectLimit.isOk());
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, rejectLimit.getErrorCode());

		// 3) 重复 playerId 去重 + DryRun 异步执行完成
		GmResult dryBatch = batchManager.submitBatch("tdlv", List.of(pid, pid), "{\"level\":25}", "批量去重演练", true, "ops-batch", false, 0, false, 5);
		Assertions.assertTrue(dryBatch.isOk(), "提交批量修数应成功: " + dryBatch.getSummary());
		String batchId = String.valueOf(((Map<?, ?>) dryBatch.getData()).get("batchId"));
		Map<String, Object> done = waitForBatchTerminal(batchManager, batchId, 5000);
		Assertions.assertEquals("COMPLETED", done.get("status"));
		Assertions.assertEquals(1, done.get("total"), "重复 playerId 必须去重");
		Assertions.assertEquals(1, done.get("duplicateRemovedCount"));
		Assertions.assertEquals(1, done.get("successCount"));
		Assertions.assertEquals(0, done.get("failCount"));

		// 4) 连续失败触发熔断，剩余玩家标记为 SKIPPED_CIRCUIT_OPEN
		OpsRepairService alwaysFailSvc = new OpsRepairService() {
			@Override
			protected boolean isOnlineInCurrentServer(long playerId) {
				return false;
			}

			@Override
			protected String getPlayerServerId(long playerId) {
				return "";
			}

			@Override
			protected Player loadOfflinePlayer(long playerId) {
				return null;
			}
		};
		OpsRepairBatchManager failBatchMgr = new OpsRepairBatchManager(alwaysFailSvc);
		GmResult cbSubmit = failBatchMgr.submitBatch("tdlv", List.of(101L, 102L, 103L, 104L), "{\"level\":10}", "熔断测试", true, "tester", false, 0, true, 5);
		Assertions.assertTrue(cbSubmit.isOk());
		String cbBatchId = String.valueOf(((Map<?, ?>) cbSubmit.getData()).get("batchId"));
		Map<String, Object> cbDone = waitForBatchTerminal(failBatchMgr, cbBatchId, 5000);
		Assertions.assertEquals("CIRCUIT_OPEN", cbDone.get("status"));
		Assertions.assertEquals(Boolean.TRUE, cbDone.get("circuitOpen"));
		Assertions.assertEquals(1, cbDone.get("failCount"), "failFast=true 时首错即熔断");
		Assertions.assertEquals(3, cbDone.get("skippedCount"));
		List<?> cbItems = (List<?>) cbDone.get("items");
		long skippedCircuitCount = cbItems.stream()
				.filter(Map.class::isInstance)
				.filter(m -> "SKIPPED_CIRCUIT_OPEN".equals(((Map<?, ?>) m).get("status")))
				.count();
		Assertions.assertEquals(3, skippedCircuitCount);

		// 5) 主动取消在途批次
		GmResult cancelSubmit = batchManager.submitBatch("tdlv", List.of(pid, 999900181L, 999900182L), "{\"level\":10}", "中止测试", true, "tester", false, 500, false, 5);
		Assertions.assertTrue(cancelSubmit.isOk());
		String cancelBatchId = String.valueOf(((Map<?, ?>) cancelSubmit.getData()).get("batchId"));
		Thread.sleep(50);
		Map<String, Object> cancelledSnap = batchManager.cancelBatch(cancelBatchId, "ops-canceller");
		Assertions.assertNotNull(cancelledSnap);
		Map<String, Object> cancelDone = waitForBatchTerminal(batchManager, cancelBatchId, 5000);
		Assertions.assertEquals("CANCELLED", cancelDone.get("status"));
		Assertions.assertEquals(Boolean.TRUE, cancelDone.get("cancelled"));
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

	private Player createTempOfflinePlayer(long pid) {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("OfflinePlayer_" + pid);
		data.setServerId("game_test");
		data.setLevel(10);
		data.setExp(50);
		data.setVipLevel(1);
		data.setRefreshDay(20261115);
		data.setOfflineTime(System.currentTimeMillis());
		Player temp = new Player(data);
		temp.setOnline(false);
		return temp;
	}

	private RLock createNoopRLock() {
		return (RLock) Proxy.newProxyInstance(
				RLock.class.getClassLoader(),
				new Class<?>[] { RLock.class },
				(proxy, method, args) -> {
					if ("isHeldByCurrentThread".equals(method.getName())) {
						return false;
					}
					if (method.getReturnType() == boolean.class) {
						return false;
					}
					return null;
				});
	}

	@FunctionalInterface
	private interface MockOpsRepairRemoteHandler {
		Future<String> handle(String repairId, long playerId, String paramsJson, String reason,
				boolean dryRun, String operator, boolean kickAfterRepair, String traceId);
	}

	private GameServerInterface createMockGameServerProxy(MockOpsRepairRemoteHandler handler) {
		return (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("executeOpsRepair".equals(method.getName())) {
						return handler.handle(
								(String) args[0],
								(Long) args[1],
								(String) args[2],
								(String) args[3],
								(Boolean) args[4],
								(String) args[5],
								(Boolean) args[6],
								(String) args[7]);
					}
					if (method.getReturnType() == boolean.class) {
						return false;
					}
					return null;
				});
	}

	@Test
	@DisplayName("M1-1. adjustResourceOrItem 正负向校验、超限拒绝、扣减非负钳制与 DryRun 零污染")
	public void testAdjustResourceOrItemOperator() throws Exception {
		long pid = player.getPlayerId();
		long initGold = player.getCurrencyModule().getCount(Asset.gold.ID);

		// 1) 非法 configId 拒绝
		GmResult badId = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":99999999,\"delta\":10}", "bad id", true, "tester");
		Assertions.assertFalse(badId.isOk());

		// 2) 超出单次绝对值上限拒绝
		long overMax = GmSecurityPolicy.DEFAULT_REPAIR_RESOURCE_MAX_DELTA + 1;
		GmResult overLimit = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":" + Asset.gold.ID + ",\"delta\":" + overMax + "}", "over limit", true, "tester");
		Assertions.assertFalse(overLimit.isOk());

		// 3) 非堆叠实体（Hero=3xxxxx）禁止负向扣减
		GmResult heroDeduct = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":300001,\"delta\":-1}", "non-stackable deduct", true, "tester");
		Assertions.assertFalse(heroDeduct.isOk());

		// 4) DryRun 正向补发零副作用
		GmResult dryAdd = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":" + Asset.gold.ID + ",\"delta\":200}", "dry add", true, "tester");
		Assertions.assertTrue(dryAdd.isOk(), dryAdd.getSummary());
		Assertions.assertEquals(initGold, player.getCurrencyModule().getCount(Asset.gold.ID));

		// 5) 真实正向补发生效
		GmResult realAdd = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":" + Asset.gold.ID + ",\"delta\":200}", "real add", false, "tester");
		Assertions.assertTrue(realAdd.isOk(), realAdd.getSummary());
		Assertions.assertEquals(initGold + 200, player.getCurrencyModule().getCount(Asset.gold.ID));

		// 6) allowClampToZero=false 余额不足拒绝
		GmResult strictDeduct = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":" + Asset.gold.ID + ",\"delta\":-99999,\"allowClampToZero\":false}",
				"strict deduct", false, "tester");
		Assertions.assertFalse(strictDeduct.isOk());
		Assertions.assertEquals(initGold + 200, player.getCurrencyModule().getCount(Asset.gold.ID));

		// 7) allowClampToZero=true 钳制扣至 0 绝不扣成负数
		GmResult clampDeduct = repairService.execute("adjustResourceOrItem", pid,
				"{\"configId\":" + Asset.gold.ID + ",\"delta\":-99999,\"allowClampToZero\":true}",
				"clamp deduct", false, "tester");
		Assertions.assertTrue(clampDeduct.isOk(), clampDeduct.getSummary());
		Assertions.assertEquals(0L, player.getCurrencyModule().getCount(Asset.gold.ID));
	}

	@Test
	@DisplayName("M1-2. fixUnlockOrProgress 精确单功能解锁(1001不触发全解锁)与主线进度校准 + fixQuestStateGeneric")
	public void testFixUnlockOrProgressAndQuestGeneric() throws Exception {
		long pid = player.getPlayerId();
		player.getFuncModule().initFuncOpenData();
		// 选一个高 ID（>127，强转 byte 会成负数）的未解锁功能：InitialUI.CardBook (200104) 或 Supervalue (100102)
		Assertions.assertFalse(player.getFuncModule().isFuncOpen(cn.game.protocol.generated.enume.InitialUI.Supervalue));
		Assertions.assertFalse(player.getFuncModule().isFuncOpen(cn.game.protocol.generated.enume.InitialUI.Build));

		// 1) 非法 InitialUI ID 拒绝
		GmResult badFunc = repairService.execute("fixUnlockOrProgress", pid,
				"{\"mode\":\"UNLOCK_FUNC\",\"funcId\":9999999}", "bad func", false, "tester");
		Assertions.assertFalse(badFunc.isOk());

		// 2) 精确解锁 Supervalue(100102)，确认 Build(100112) 仍保持未解锁（绝不误触发全解锁）
		GmResult unlockOne = repairService.execute("fixUnlockOrProgress", pid,
				"{\"mode\":\"UNLOCK_FUNC\",\"funcId\":100102}", "unlock single func", false, "tester");
		Assertions.assertTrue(unlockOne.isOk(), unlockOne.getSummary());
		Assertions.assertTrue(player.getFuncModule().isFuncOpen(cn.game.protocol.generated.enume.InitialUI.Supervalue));
		Assertions.assertFalse(player.getFuncModule().isFuncOpen(cn.game.protocol.generated.enume.InitialUI.Build),
				"精确解锁单个功能绝不能误触发全功能解锁");

		// 3) 校验 Main(1001) 精确解锁
		GmResult unlockMain = repairService.execute("fixUnlockOrProgress", pid,
				"{\"mode\":\"UNLOCK_FUNC\",\"funcId\":1001}", "unlock 1001", false, "tester");
		Assertions.assertTrue(unlockMain.isOk(), unlockMain.getSummary());
		Assertions.assertTrue(player.getFuncModule().isFuncOpen(cn.game.protocol.generated.enume.InitialUI.Main));

		// 4) SET_BATTLE_HIGHEST 校验与执行
		GmResult badBattle = repairService.execute("fixUnlockOrProgress", pid,
				"{\"mode\":\"SET_BATTLE_HIGHEST\",\"highestBattleId\":0}", "bad battle", false, "tester");
		Assertions.assertFalse(badBattle.isOk());
		GmResult okBattle = repairService.execute("fixUnlockOrProgress", pid,
				"{\"mode\":\"SET_BATTLE_HIGHEST\",\"highestBattleId\":110020,\"clearAttacking\":true}",
				"set battle", false, "tester");
		Assertions.assertTrue(okBattle.isOk(), okBattle.getSummary());
		Assertions.assertEquals(110020, player.getBattleModule().getMainBattleHighest());

		// 5) fixQuestStateGeneric 非法 action 拒绝 & 持有任务状态精确流转
		GmResult badAction = repairService.execute("fixQuestStateGeneric", pid,
				"{\"questId\":1001,\"action\":\"DROP_TABLE\"}", "bad action", false, "tester");
		Assertions.assertFalse(badAction.isOk());

		int targetQuestId = 777001;
		int targetQuestType = cn.game.protocol.generated.enume.QuestTypeEnum.MainLine.ID;
		if (cn.game.protocol.generated.manager.QuestManager.instance() != null
				&& cn.game.protocol.generated.manager.QuestManager.instance().list() != null
				&& !cn.game.protocol.generated.manager.QuestManager.instance().list().isEmpty()) {
			GmResult missingQuest = repairService.execute("fixQuestStateGeneric", pid,
					"{\"questId\":99999999,\"action\":\"SET_CAN_REWARD\"}", "missing quest", false, "tester");
			Assertions.assertFalse(missingQuest.isOk());
			cn.game.protocol.generated.config.QuestConfig chosen = null;
			for (cn.game.protocol.generated.config.QuestConfig qc : cn.game.protocol.generated.manager.QuestManager.instance().list()) {
				if (qc != null && player.getQuestModule().getGroup(qc.Type) != null) {
					chosen = qc;
					break;
				}
			}
			if (chosen != null) {
				targetQuestId = chosen.ID;
				targetQuestType = chosen.Type;
			}
		}

		cn.game.games.net.game.module.quest.Quest q = new cn.game.games.net.game.module.quest.Quest(pid, targetQuestId);
		q.setState(cn.game.games.net.game.helper.QuestHelper.ACCEPTED);
		Map<Integer, cn.game.games.net.game.module.quest.Quest> grp = player.getQuestModule().getGroup(targetQuestType);
		if (grp != null) {
			grp.put(targetQuestId, q);
			GmResult setReward = repairService.execute("fixQuestStateGeneric", pid,
					"{\"questId\":" + targetQuestId + ",\"action\":\"SET_CAN_REWARD\"}", "set reward", false, "tester");
			Assertions.assertTrue(setReward.isOk(), setReward.getSummary());
			Assertions.assertEquals(cn.game.games.net.game.helper.QuestHelper.CAN_GIVEWARD, q.getState());

			GmResult resetQ = repairService.execute("fixQuestStateGeneric", pid,
					"{\"questId\":" + targetQuestId + ",\"action\":\"RESET\"}", "reset quest", false, "tester");
			Assertions.assertTrue(resetQ.isOk(), resetQ.getSummary());
			Assertions.assertEquals(cn.game.games.net.game.helper.QuestHelper.ACCEPTED, q.getState());

			GmResult removeQ = repairService.execute("fixQuestStateGeneric", pid,
					"{\"questId\":" + targetQuestId + ",\"action\":\"REMOVE\"}", "remove quest", false, "tester");
			Assertions.assertTrue(removeQ.isOk(), removeQ.getSummary());
			Assertions.assertNull(grp.get(targetQuestId));
		}
	}

	private void setRunMode(RunMode mode) throws Exception {
		Field modeField = ServerContext.class.getDeclaredField("runMode");
		modeField.setAccessible(true);
		modeField.set(ServerContext.getInstance(), mode);
	}

	private void cleanLane(long pid) throws Exception {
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
			PlayerManager pm = PlayerManager.getInstance();
			Field mapField = PlayerManager.class.getDeclaredField("id_players");
			mapField.setAccessible(true);
			Map<?, ?> map = (Map<?, ?>) mapField.get(pm);
			if (map != null) {
				map.remove(pid);
			}
		} catch (Throwable ignored) {
		}
	}
}
