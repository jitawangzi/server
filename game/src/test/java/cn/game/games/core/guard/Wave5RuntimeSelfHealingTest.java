package cn.game.games.core.guard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.guard.PlayerFlightRecorder.AnomalyFlightDump;
import cn.game.games.core.guard.PlayerFlightRecorder.FlightBundle;
import cn.game.games.core.guard.PlayerFlightRecorder.FlightFrame;
import cn.game.games.core.guard.ProductionAssetFuse.AssetFuseTrippedException;
import cn.game.games.core.guard.ProductionAssetFuse.FuseMode;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ArbitrageViolation;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ConversionEdge;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ScanReport;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ShopRuleInput;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ViolationCode;
import cn.game.games.core.guard.replay.FlightRecordReplayHarness;
import cn.game.games.core.guard.replay.FlightRecordReplayHarness.ReplayReport;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeartbeatRequest_01000005;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyRequest_15000003;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyResponse_15000004;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulAction;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulPropertyReport;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * 第五波中期「黑盒运行期可观测自愈、纳米资产熔断、经济套利图扫描与跨赛季重开恶魔动作」端到端闭环验证套件。
 *
 * @author shuyongqiang
 */
@Isolated
class Wave5RuntimeSelfHealingTest {

	@BeforeAll
	static void bootstrapRuntime() {
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
	}

	/**
	 * 验证每玩家 32 包环形飞行记录仪、心跳自动过滤、随机序列捕获、崩溃现场固化以及导出 JSON 后在本地 100% 确定性重放转 RED。
	 */
	@Test
	void testFlightRecorderRingBufferAndDeterministicJsonReplayToRed() throws Exception {
		long onlinePid = 77_600_101L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		long prevOffset = DateUtil.getTimeOffsetMillis();
		boolean prevFlightEnabled = PlayerFlightRecorder.isEnabled();
		Player onlinePlayer = null;
		SilentRecordingClient client = null;
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.setEnabled(true);
			PlayerFlightRecorder.clearAllForPlayer(onlinePid);
			Rnd.resetControlledRandom();

			onlinePlayer = registerNonSandboxOnlinePlayer(onlinePid, 1_000L);
			client = (SilentRecordingClient) onlinePlayer.getGameClient();

			FlightProbeHandler handler = new FlightProbeHandler();
			byte[] baseCborBeforeWindow = null;

			// 先发送心跳包，验证心跳绝不污染 32 槽位飞行记录环形缓冲
			final SilentRecordingClient finalClient = client;
			MailboxExecutionScope.runWithEntity(onlinePid, () -> handler.dispatch(
					finalClient,
					new ProtobufProtocol(
							PbProtocol.PlayerHeartbeatRequest_01000005,
							PlayerHeartbeatRequest_01000005.getDefaultInstance(),
							1)));
			Assertions.assertTrue(PlayerFlightRecorder.getRecentFrames(onlinePid).isEmpty(), "心跳包不得占用飞行记录槽位");

			// 连续发送 36 条带随机抽样的正式协议包（超过 32 槽上限触发环形覆盖）：
			// 在第 5 帧执行前抓取 CBOR 模块基准快照，确保后续帧 5..36 恰好填满 32 槽位环形窗口，且第 36 帧触发崩溃
			for (int step = 1; step <= 36; step++) {
				if (step == 5) {
					final Player snapTarget = onlinePlayer;
					baseCborBeforeWindow = MailboxExecutionScope.callWithExemption(
							ExemptionReason.SAVE_SNAPSHOT,
							() -> CborSnappyUtil.compress(snapTarget.getModules()));
				}
				DateUtil.setTimeOffsetMillis(step * 1_500L);
				int reqCount = (step == 36) ? 77 : 1;
				ShopItemBuyRequest_15000003 req = ShopItemBuyRequest_15000003.newBuilder()
						.setShopId(1)
						.setItemId(100 + step)
						.setCount(reqCount)
						.build();
				int seq = 10 + step;
				MailboxExecutionScope.runWithEntity(onlinePid, () -> handler.dispatch(
						finalClient,
						new ProtobufProtocol(PbProtocol.ShopItemBuyRequest_15000003, req, seq)));
			}

			// 第 36 帧触发未知运行时异常且请求前已有前 35 帧未落盘脏改，验证异常现场已被自动固化至保留池
			AnomalyFlightDump dump = PlayerFlightRecorder.getPreservedAnomalySnapshot(onlinePid);
			Assertions.assertNotNull(dump, "未知运行时异常触发瞬间必须自动固化最近 32 包飞行记录现场");
			Assertions.assertEquals(PlayerFlightRecorder.RING_CAPACITY, dump.frames().size(), "环形缓冲容量必须严格保持 32 帧");
			Assertions.assertEquals(5L, dump.frames().getFirst().frameOrder(), "前 4 帧应被环形缓冲自然淘汰，首帧为第 5 帧");
			FlightFrame crashFrame = dump.frames().getLast();
			Assertions.assertEquals(36L, crashFrame.frameOrder());
			Assertions.assertEquals("IllegalStateException", crashFrame.exceptionType());
			Assertions.assertEquals(1, crashFrame.rngInts().length, "必须精确录制该帧消耗的整型随机样本");
			Assertions.assertEquals(1, crashFrame.rngDoubles().length, "必须精确录制该帧消耗的浮点随机样本");

			// 模拟玩家下线清理活跃缓冲后，仍能从异常固化池一键导出完整 JSON 重放包
			PlayerFlightRecorder.removeActiveBuffer(onlinePid);
			String exportedJson = PlayerFlightRecorder.exportBundleJson(onlinePid, "ONLINE_CRASH_36", baseCborBeforeWindow);
			FlightBundle imported = PlayerFlightRecorder.importBundleJson(exportedJson);
			Assertions.assertEquals(32, imported.frames().size());

			// 切回 TEST 模式通过 FlightRecordReplayHarness 一键确定性重放全部 32 帧并精确复现第 36 帧 RED 崩溃
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			FlightProbeHandler replayHandler = new FlightProbeHandler();
			ReplayReport report = FlightRecordReplayHarness.replayBundle(
					imported,
					0x7e,
					null,
					(replayClient, replayProto) -> replayHandler.dispatch(replayClient, replayProto),
					true);

			Assertions.assertTrue(report.isRedReproduced(), "本地飞行记录重放必须 100% 确定性复现线上 RED 异常");
			Assertions.assertEquals(32, report.outcomes().size(), "重放应在完整复现前 31 帧状态与随机序列后于第 32 帧（frameOrder=36）精准命中 RED");
			Assertions.assertEquals(crashFrame.exceptionType(), report.firstRedFailure().getClass().getSimpleName());
			Assertions.assertTrue(report.firstRedFailure().getMessage().contains("expectedRng=" + crashFrame.rngInts()[0]),
					"重放崩溃现场携带的随机抽样值必须与线上录制帧 100% 一致");
		} finally {
			DateUtil.setTimeOffsetMillis(prevOffset);
			PlayerFlightRecorder.setEnabled(prevFlightEnabled);
			cleanupNonSandboxPlayer(onlinePid, onlinePlayer);
			PlayerFlightRecorder.clearAllForPlayer(onlinePid);
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
		}
	}

	/**
	 * 验证生产纳米级资产异常熔断器：豁免 Init/GM、单笔与 1 分钟滑动窗口双重拦截、仅冻结违规单账号不影响同服无辜玩家，以及 ALERT_ONLY 平滑降级。
	 */
	@Test
	void testProductionAssetFuseFreezesSingleAccountAndAlertOnlyDowngrade() throws Exception {
		long offenderPid = 77_600_201L;
		long innocentPid = 77_600_202L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		long prevOffset = DateUtil.getTimeOffsetMillis();
		Player offender = null;
		Player innocent = null;
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			ProductionAssetFuse.resetForTest(offenderPid);
			ProductionAssetFuse.resetForTest(innocentPid);
			PlayerFlightRecorder.clearAllForPlayer(offenderPid);
			PlayerFlightRecorder.clearAllForPlayer(innocentPid);

			offender = registerNonSandboxOnlinePlayer(offenderPid, 0L);
			innocent = registerNonSandboxOnlinePlayer(innocentPid, 0L);

			// 配置钻石（100001）测试熔断阈值：单笔上限 1000，每分钟累计上限 2500
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 1_000L, 2_500L);
			ProductionAssetFuse.setMode(FuseMode.FREEZE_AND_ALERT);

			final Player finalOffender = offender;
			final Player finalInnocent = innocent;

			// Init 与 GM 渠道大额发放必须被正常豁免
			MailboxExecutionScope.runWithEntity(offenderPid, () -> PlayerWriteGuard.run(finalOffender, () -> {
				PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 10_000, OpType.Init);
				PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 10_000, OpType.GM);
			}));
			Assertions.assertEquals(20_000L, offender.getCurrencyModule().getCount(Asset.diamond.ID));

			// 先记录一条飞行帧以便校验熔断触发瞬间自动固化案发现场
			NoOpProbeHandler handler = new NoOpProbeHandler();
			MailboxExecutionScope.runWithEntity(offenderPid, () -> handler.dispatch(
					finalOffender.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(1).build(),
							1)));

			// 单笔越界：尝试通过常规业务渠道单次发放 1500 钻石（> 1000），必须在入账前抛异常阻断并冻结该单账号
			MailboxExecutionScope.runWithEntity(offenderPid, () -> PlayerWriteGuard.run(finalOffender, () -> {
				AssetFuseTrippedException ex = Assertions.assertThrows(
						AssetFuseTrippedException.class,
						() -> PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 1_500, OpType.ShopTrade));
				Assertions.assertEquals("SINGLE_ADD_EXCEEDED", ex.getBreachKind());
			}));
			Assertions.assertEquals(20_000L, offender.getCurrencyModule().getCount(Asset.diamond.ID),
					"熔断必须在真实入账前拦截，违规钻石余额不得增加");
			Assertions.assertNotNull(PlayerFlightRecorder.getPreservedAnomalySnapshot(offenderPid),
					"资产熔断触发时必须自动固化该玩家最近 32 包飞行轨迹");

			PlayerSaveCoordinator.Status offenderStatus = PlayerSaveCoordinator.shared().status(offenderPid);
			Assertions.assertNotNull(offenderStatus);
			Assertions.assertTrue(offenderStatus.writeProtected(), "违规账号必须立即进入单账号写保护隔离态");
			Assertions.assertEquals("ANOMALY_FROZEN", offenderStatus.state());

			// 违规账号后续业务协议在入口 checkExt 即被 WRITE_PROTECTED 拦截（返回 system_overload），不再执行业务体
			SilentRecordingClient offenderClient = (SilentRecordingClient) offender.getGameClient();
			offenderClient.lastErrorCode = 0;
			MailboxExecutionScope.runWithEntity(offenderPid, () -> handler.dispatch(
					offenderClient,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(2).setCount(1).build(),
							2)));
			Assertions.assertEquals(ErrorMsgEnum.system_overload.ID, offenderClient.lastErrorCode);

			// 同服另一名正常玩家完全不受影响，可正常收发协议并发放合法奖励
			SilentRecordingClient innocentClient = (SilentRecordingClient) innocent.getGameClient();
			MailboxExecutionScope.runWithEntity(innocentPid, () -> {
				handler.dispatch(
						innocentClient,
						new ProtobufProtocol(
								PbProtocol.ShopItemBuyRequest_15000003,
								ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(1).build(),
								1));
				PlayerWriteGuard.run(finalInnocent,
						() -> PlayerHelper.addResources(finalInnocent, Asset.diamond.ID, 800, OpType.ShopTrade));
			});
			Assertions.assertEquals(800L, innocent.getCurrencyModule().getCount(Asset.diamond.ID));
			Assertions.assertFalse(PlayerSaveCoordinator.shared().status(innocentPid).writeProtected());

			// 解除冻结后验证 1 分钟滑动窗口累计熔断与跨分钟自动恢复
			Assertions.assertTrue(PlayerSaveCoordinator.shared().clearAnomalyFreeze(offenderPid, offender));
			MailboxExecutionScope.runWithEntity(offenderPid, () -> PlayerWriteGuard.run(finalOffender, () -> {
				PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 1_000, OpType.ShopTrade);
				PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 1_000, OpType.ShopTrade);
				AssetFuseTrippedException winEx = Assertions.assertThrows(
						AssetFuseTrippedException.class,
						() -> PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 600, OpType.ShopTrade));
				Assertions.assertEquals("MINUTE_WINDOW_EXCEEDED", winEx.getBreachKind());
			}));
			Assertions.assertEquals(22_000L, offender.getCurrencyModule().getCount(Asset.diamond.ID));
			Assertions.assertTrue(PlayerSaveCoordinator.shared().clearAnomalyFreeze(offenderPid, offender));

			// 推进虚拟时钟跨越 61 秒，新分钟窗口恢复正常入账
			DateUtil.setTimeOffsetMillis(prevOffset + 61_000L);
			MailboxExecutionScope.runWithEntity(offenderPid, () -> PlayerWriteGuard.run(finalOffender,
					() -> PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 900, OpType.ShopTrade)));
			Assertions.assertEquals(22_900L, offender.getCurrencyModule().getCount(Asset.diamond.ID));

			// 验证 ALERT_ONLY 平滑降级模式：计入熔断告警计数与快照，但不抛错亦不冻结写保护
			ProductionAssetFuse.setMode(FuseMode.ALERT_ONLY);
			long tripsBefore = ProductionAssetFuse.getTotalTripCount();
			MailboxExecutionScope.runWithEntity(offenderPid, () -> PlayerWriteGuard.run(finalOffender,
					() -> PlayerHelper.addResources(finalOffender, Asset.diamond.ID, 5_000, OpType.ShopTrade)));
			Assertions.assertEquals(tripsBefore + 1L, ProductionAssetFuse.getTotalTripCount());
			Assertions.assertEquals(27_900L, offender.getCurrencyModule().getCount(Asset.diamond.ID));
			Assertions.assertFalse(PlayerSaveCoordinator.shared().status(offenderPid).writeProtected());
		} finally {
			DateUtil.setTimeOffsetMillis(prevOffset);
			ProductionAssetFuse.resetForTest(offenderPid);
			ProductionAssetFuse.resetForTest(innocentPid);
			cleanupNonSandboxPlayer(offenderPid, offender);
			cleanupNonSandboxPlayer(innocentPid, innocent);
			PlayerFlightRecorder.clearAllForPlayer(offenderPid);
			PlayerFlightRecorder.clearAllForPlayer(innocentPid);
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
		}
	}
	/**
	 * 验证未知运行时异常的分级自愈策略：
	 * 请求前无历史脏改的玩家直接安全驱逐脏内存实例回滚；请求前已有未落盘合法变更的玩家保留实例并立即激活单账号写保护冻结；正常业务异常（LogicException）零干扰。
	 */
	@Test
	void testUnexpectedRuntimeExceptionEvictsCleanPlayerButProtectsUnsavedOrPaymentFrozenPlayer() throws Exception {
		long cleanVictimPid = 77_600_301L;
		long dirtyVictimPid = 77_600_302L;
		long businessErrPid = 77_600_303L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		Player cleanVictim = null;
		Player dirtyVictim = null;
		Player businessErrPlayer = null;
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.clearAllForPlayer(cleanVictimPid);
			PlayerFlightRecorder.clearAllForPlayer(dirtyVictimPid);
			PlayerFlightRecorder.clearAllForPlayer(businessErrPid);

			cleanVictim = registerNonSandboxOnlinePlayer(cleanVictimPid, 1_000L);
			dirtyVictim = registerNonSandboxOnlinePlayer(dirtyVictimPid, 1_000L);
			businessErrPlayer = registerNonSandboxOnlinePlayer(businessErrPid, 1_000L);

			HalfMutatingCrashHandler crashHandler = new HalfMutatingCrashHandler();

			// 分支 A：cleanVictim 请求进入前无任何未确认历史脏改 -> 协议执行中途将金币改脏为 999999 后抛 NPE，必须直接驱逐该脏内存实例
			Assertions.assertFalse(PlayerSaveCoordinator.shared().hasUnconfirmedChanges(cleanVictimPid, cleanVictim));
			final Player finalCleanVictim = cleanVictim;
			MailboxExecutionScope.runWithEntity(cleanVictimPid, () -> crashHandler.dispatch(
					finalCleanVictim.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(1).build(),
							1)));
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(cleanVictimPid),
					"请求前无未落盘脏改的玩家遭遇未知 NPE 半截脏改后，必须立即从内存在线表摘除以强制下次冷读回滚");
			Assertions.assertNull(PlayerSaveCoordinator.shared().status(cleanVictimPid),
					"干净驱逐后保存通道应同步释放以便新登录实例重新注册");
			Assertions.assertNotNull(PlayerFlightRecorder.getPreservedAnomalySnapshot(cleanVictimPid),
					"驱逐前必须已将案发 32 包飞行记录固化留存");

			// 分支 B：dirtyVictim 先完成一笔合法未落盘修改（hasUnconfirmedChanges == true），随后下一条请求中途抛 NPE -> 绝不丢弃前序合法脏数据，原地冻结写保护
			final Player finalDirtyVictim = dirtyVictim;
			MailboxExecutionScope.runWithEntity(dirtyVictimPid, () -> PlayerWriteGuard.run(finalDirtyVictim,
					() -> PlayerHelper.addResources(finalDirtyVictim, Asset.gold.ID, 500, OpType.ShopTrade)));
			Assertions.assertTrue(PlayerSaveCoordinator.shared().hasUnconfirmedChanges(dirtyVictimPid, dirtyVictim));

			MailboxExecutionScope.runWithEntity(dirtyVictimPid, () -> crashHandler.dispatch(
					finalDirtyVictim.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(2).setCount(1).build(),
							2)));
			Assertions.assertSame(dirtyVictim, PlayerManager.getInstance().getPlayer(dirtyVictimPid),
					"已携带前序未落盘变更的玩家遭遇未知异常时严禁盲目驱逐导致前序资产丢失");
			PlayerSaveCoordinator.Status dirtyStatus = PlayerSaveCoordinator.shared().status(dirtyVictimPid);
			Assertions.assertNotNull(dirtyStatus);
			Assertions.assertTrue(dirtyStatus.writeProtected(), "必须立即激活单账号写保护阻断后续修改");
			Assertions.assertTrue(dirtyStatus.automaticBlocked(), "必须阻断自动定时落盘防止半截脏快照覆盖数据库");
			Assertions.assertEquals("ANOMALY_FROZEN", dirtyStatus.state());

			// 分支 C：常规业务拒绝异常（LogicException）既不驱逐也不触发写保护冻结
			final Player finalBusinessPlayer = businessErrPlayer;
			MailboxExecutionScope.runWithEntity(businessErrPid, () -> crashHandler.dispatch(
					finalBusinessPlayer.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(99).setItemId(1).setCount(1).build(),
							1)));
			Assertions.assertSame(businessErrPlayer, PlayerManager.getInstance().getPlayer(businessErrPid));
			Assertions.assertFalse(PlayerSaveCoordinator.shared().status(businessErrPid).writeProtected());
		} finally {
			cleanupNonSandboxPlayer(cleanVictimPid, cleanVictim);
			cleanupNonSandboxPlayer(dirtyVictimPid, dirtyVictim);
			cleanupNonSandboxPlayer(businessErrPid, businessErrPlayer);
			PlayerFlightRecorder.clearAllForPlayer(cleanVictimPid);
			PlayerFlightRecorder.clearAllForPlayer(dirtyVictimPid);
			PlayerFlightRecorder.clearAllForPlayer(businessErrPid);
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
		}
	}

	/**
	 * 验证跨表经济套利正循环图扫描器：100% 正式配表全量通过 + 合成 0 价/无限免费/直出增值/买后分解套利/三跳开箱分解闭环 100% 检出。
	 */
	@Test
	void testConfigEconomicArbitrageScannerLiveTablesAndSyntheticLoops() {
		ScanReport liveReport = ConfigEconomicArbitrageScanner.scanLiveConfigs();
		Assertions.assertTrue(liveReport.scannedShopItems() > 100, "必须扫描全量正式 ShopItem 配表");
		Assertions.assertTrue(liveReport.scannedItems() > 100, "必须扫描全量正式 Item 配表");
		Assertions.assertTrue(liveReport.scannedConsumes() > 0, "必须扫描正式 Consume 配表");
		Assertions.assertTrue(liveReport.isClean(),
				() -> "正式 XML 配表存在经济套利或非法消耗/产出隐患: " + liveReport.violations());

		// 构造覆盖 5 类典型策划配表漏洞的合成图样本，验证每一类均被精准捕获
		int gold = Asset.gold.ID;
		int diamond = Asset.diamond.ID;
		int chestItem = 299_001;
		int tokenItem = 299_002;
		int bundlePartA = 299_003;
		int bundlePartB = 299_004;

		List<ShopRuleInput> syntheticShops = List.of(
				new ShopRuleInput("Shop#ZeroPrice", true, false, gold, 0L, 0, true, List.of(new int[] { tokenItem, 1 })),
				new ShopRuleInput("Shop#UnlimitedFree", false, true, 0, 0L, 0, true, List.of(new int[] { diamond, 10 })),
				new ShopRuleInput("Shop#DirectAmp", true, false, diamond, 100L, 5, true, List.of(new int[] { diamond, 150 })),
				new ShopRuleInput("Shop#BundleDecompose", true, false, gold, 100L, 10, true,
						List.of(new int[] { bundlePartA, 1 }, new int[] { bundlePartB, 1 })),
				// 三跳无限循环：100 金币 -> 1 任选箱(299001) -> 任选 2 枚代币(299002) -> 每枚分解 60 金币（共 120 金币，单轮净赚 20%）
				new ShopRuleInput("Shop#ThreeHopStart", true, false, gold, 100L, 0, true, List.of(new int[] { chestItem, 1 })));

		List<ConversionEdge> syntheticEdges = List.of(
				new ConversionEdge("ItemDecompose#" + bundlePartA, bundlePartA, 1L, gold, 60L, true),
				new ConversionEdge("ItemDecompose#" + bundlePartB, bundlePartB, 1L, gold, 60L, true),
				new ConversionEdge("ItemSelectChest#" + chestItem + "->" + tokenItem, chestItem, 1L, tokenItem, 2L, true),
				new ConversionEdge("ItemDecompose#" + tokenItem, tokenItem, 1L, gold, 60L, true));

		ScanReport syntheticReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(syntheticShops, syntheticEdges);
		Set<ViolationCode> hitCodes = new HashSet<>();
		ArbitrageViolation multiHopHit = null;
		for (ArbitrageViolation v : syntheticReport.violations()) {
			hitCodes.add(v.code());
			if (v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE) {
				multiHopHit = v;
			}
		}
		Assertions.assertTrue(hitCodes.contains(ViolationCode.NON_POSITIVE_CURRENCY_PRICE));
		Assertions.assertTrue(hitCodes.contains(ViolationCode.UNLIMITED_FREE_SHOP_ITEM));
		Assertions.assertTrue(hitCodes.contains(ViolationCode.DIRECT_CURRENCY_AMPLIFICATION));
		Assertions.assertTrue(hitCodes.contains(ViolationCode.BUY_DECOMPOSE_ARBITRAGE_LOOP));
		Assertions.assertNotNull(multiHopHit, "Bellman-Ford 对数负权环必须精准检出三跳开箱分解正收益闭环");
		Assertions.assertEquals(1.20, multiHopHit.cycleMultiplier(), 1e-6);
		Assertions.assertEquals(4, multiHopHit.cyclePath().size(), "三跳闭合环路径应包含 4 个首尾闭合节点");
		Assertions.assertEquals(multiHopHit.cyclePath().getFirst(), multiHopHit.cyclePath().getLast());
	}

	/**
	 * 验证有状态属性测试基座内置跨赛季重开携带旧数据恶魔动作（EvilSeasonReopenWithOldData）：
	 * 自动击穿并坍缩“新赛季重开漏清旧赛季已领奖位 + CBOR 冷重载残留”缺陷，并在修复隔离后全绿通过。
	 */
	@Test
	void testStatefulPbtEvilSeasonReopenCatchesDirtyOldSeasonState() {
		StatefulRunConfig cfg = StatefulRunConfig.builder()
				.masterSeed(20261230L)
				.tries(24)
				.stepRange(8, 20)
				.build();

		// 反例校准：模块在切入新赛季时漏清 claimedTiers，必被 EvilSeasonReopenWithOldData 击穿并坍缩出最短反例
		SeasonalPassStatefulFixture buggySuite = new SeasonalPassStatefulFixture(true);
		AssertionError caught = Assertions.assertThrows(
				AssertionError.class,
				() -> buggySuite.executeCampaign(cfg),
				"跨赛季重开漏清旧期已领奖位缺陷必须被 EvilSeasonReopenWithOldData 自动击穿");
		Assertions.assertTrue(caught.getMessage().contains("EvilSeasonReopenWithOldData"),
				() -> "坍缩后的必现反例路径应直接定位 EvilSeasonReopenWithOldData 恶魔动作: " + caught.getMessage());

		// 正例验证：切入新赛季时同步清空旧期已领奖位且经 CBOR 冷重载后状态与影子模型完全一致
		SeasonalPassStatefulFixture fixedSuite = new SeasonalPassStatefulFixture(false);
		StatefulPropertyReport passReport = fixedSuite.executeCampaign(cfg);
		Assertions.assertEquals(24, passReport.getTrialsExecuted());
		Assertions.assertTrue(passReport.getActionCount("EvilSeasonReopenWithOldData") > 0,
				"正例测试必须实际触发 EvilSeasonReopenWithOldData 恶魔动作并完成跨期 CBOR 冷重载对账");
	}

	// ==================== 测试辅助方法与探针夹具 ====================

	private static Player registerNonSandboxOnlinePlayer(long playerId, long initialGold) throws Exception {
		Assertions.assertFalse(PlayerSaveCoordinator.isSandboxPlayerId(playerId), "本辅助方法仅用于创建非沙盒正式号段玩家");
		cleanupNonSandboxPlayer(playerId, PlayerManager.getInstance().getPlayer(playerId));

		PlayerData data = new PlayerData();
		data.setPlayerId(playerId);
		data.setUid(playerId);
		data.setServerId("test_s1");
		data.setName("Wave5_" + playerId);
		data.setLevel(50);
		data.setRefreshDay(DateUtil.getDay());
		data.setRefreshWeek(DateUtil.getWeek());
		data.setRefreshMonth(DateUtil.getMonth());

		Account account = new Account();
		account.accountId = "acc_" + playerId;
		account.openid = "oid_" + playerId;

		SilentRecordingClient client = new SilentRecordingClient(playerId);
		Player player = MailboxExecutionScope.callWithEntity(playerId, () ->
				MailboxExecutionScope.callWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
					Player p = new Player(data);
					p.setAccount(account);
					p.setGameClient(client);
					p.setOnline(true);
					p.setIslogining(false);
					p.setIslogouting(false);
					if (initialGold > 0L) {
						p.getCurrencyModule().setCount(Asset.gold.ID, initialGold);
					}
					return p;
				}));
		GameClientManager.getInstance().addGameClientPlayer(client);
		PlayerManager.getInstance().initAdd(player);
		return player;
	}

	private static void cleanupNonSandboxPlayer(long playerId, Player playerRef) {
		Player current = PlayerManager.getInstance().getPlayer(playerId);
		Player target = current != null ? current : playerRef;
		if (target != null) {
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(playerId, target);
			PlayerSaveCoordinator.shared().clearUnpersistedOfflineTempDirty(playerId, target);
			if (target.getGameClient() != null) {
				GameClientManager.getInstance().removeGameClient(
						target.getGameClient(), cn.game.core.net.client.LogoutType.TestRequest);
			}
			PlayerHelper.clearPlayer(target);
		}
	}

	private static final class SilentRecordingClient extends GameClient {
		volatile int lastErrorCode;
		volatile int sendCount;

		SilentRecordingClient(long playerId) {
			super(null);
			setPlayerId(playerId);
			setSessionId("sess_" + playerId);
		}

		@Override
		public boolean needProcess(cn.game.core.net.protocol.IProtocol<?> protocol) {
			return true;
		}

		@Override
		public boolean sendProtocol(int msgId, int seq, byte[] data, int errorCode, boolean recored) {
			if (errorCode != 0) {
				PlayerFlightRecorder.recordOutboundErrorCode(this.playerId, errorCode);
			}
			cn.game.core.base.RunMode runMode = ServerContext.getInstance().getRunMode();
			if (runMode != null && !runMode.isProduction() && !runMode.isPressure()) {
				RequestInvariantAuditor.recordOutboundPacket(this.playerId, msgId, seq, data, errorCode);
				cn.game.games.net.game.gm.proto.ProtocolCaptureSession cap = ACTIVE_CAPTURE.get();
				if (cap != null && cap.matchesClient(this)) {
					cap.capture(msgId, seq, data, errorCode);
				}
			}
			this.lastErrorCode = errorCode;
			this.sendCount++;
			return true;
		}
	}

	private static final class FlightProbeHandler extends GameBaseHandler {
		FlightProbeHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x7e;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.PlayerHeartbeatRequest_01000005, (client, msg) -> {
			});
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, this::handleProbePacket);
		}

		private void handleProbePacket(NetClient client, Object message) {
			ShopItemBuyRequest_15000003 req = (ShopItemBuyRequest_15000003) message;
			Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
			int drawInt = Rnd.nextInt(10_000);
			double drawDouble = Rnd.nextDouble();
			long bonus = (drawInt % 17) + (drawDouble >= 0.5 ? 3L : 1L) + (req.getItemId() % 5);
			if (req.getCount() == 77) {
				long currentGold = player.getCurrencyModule().getCount(Asset.gold.ID);
				throw new IllegalStateException("flight-crash: gold=" + currentGold + ", expectedRng=" + drawInt);
			}
			List<cn.game.protocol.protobuf.RewardMsg.RewardInfo> rewards =
					PlayerHelper.addResources(player, Asset.gold.ID, (int) bonus, OpType.ShopTrade);
			client.sendProtocol(ShopItemBuyResponse_15000004.newBuilder().addAllRewards(rewards).build());
		}
	}

	private static final class NoOpProbeHandler extends GameBaseHandler {
		NoOpProbeHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x7c;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003,
					(client, msg) -> client.sendProtocol(ShopItemBuyResponse_15000004.getDefaultInstance()));
		}
	}

	private static final class HalfMutatingCrashHandler extends GameBaseHandler {
		HalfMutatingCrashHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x7b;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, this::handle);
		}

		private void handle(NetClient client, Object msg) {
			ShopItemBuyRequest_15000003 req = (ShopItemBuyRequest_15000003) msg;
			if (req.getShopId() == 99) {
				throw new LogicException(ErrorMsgEnum.resource_not_enough.getId());
			}
			Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
			// 先半途篡改内存余额模拟崩溃前的半截脏写，紧接着抛出空指针异常
			player.getCurrencyModule().setCount(Asset.gold.ID, 999_999L);
			throw new NullPointerException("simulated-unexpected-npe-after-memory-mutation");
		}
	}

	/**
	 * 用于验证跨赛季重开携带旧数据恶魔动作的赛季战令测试模块（支持注入“新赛季漏清旧期已领奖集合”经典缺陷）。
	 */
	public static final class SeasonalPassProbeModule extends BasePlayerModule {
		private int seasonId = 1;
		private int seasonPoints = 0;
		private Set<Integer> claimedTiers = new HashSet<>();
		private boolean buggyForgetClearClaimedOnNewSeason;

		public SeasonalPassProbeModule() {
		}

		public int getSeasonId() {
			return seasonId;
		}

		public void setSeasonId(int seasonId) {
			this.seasonId = seasonId;
		}

		public int getSeasonPoints() {
			return seasonPoints;
		}

		public void setSeasonPoints(int seasonPoints) {
			this.seasonPoints = seasonPoints;
		}

		public Set<Integer> getClaimedTiers() {
			return claimedTiers;
		}

		public void setClaimedTiers(Set<Integer> claimedTiers) {
			this.claimedTiers = claimedTiers != null ? claimedTiers : new HashSet<>();
		}

		public boolean isBuggyForgetClearClaimedOnNewSeason() {
			return buggyForgetClearClaimedOnNewSeason;
		}

		public void setBuggyForgetClearClaimedOnNewSeason(boolean buggyForgetClearClaimedOnNewSeason) {
			this.buggyForgetClearClaimedOnNewSeason = buggyForgetClearClaimedOnNewSeason;
		}

		public void addPoints(int delta) {
			if (delta > 0) {
				this.seasonPoints += delta;
			}
		}

		public boolean claimTier(int tier) {
			int requiredPoints = tier * 10;
			if (seasonPoints < requiredPoints || claimedTiers.contains(tier)) {
				return false;
			}
			claimedTiers.add(tier);
			return true;
		}

		public void reopenNextSeason(int nextSeason) {
			if (nextSeason <= this.seasonId) {
				return;
			}
			this.seasonId = nextSeason;
			this.seasonPoints = 0;
			if (!buggyForgetClearClaimedOnNewSeason) {
				this.claimedTiers.clear();
			}
		}

		@Override
		public cn.game.games.core.event.EventTypeEnum[] getEventTypes() {
			return new cn.game.games.core.event.EventTypeEnum[0];
		}

		@Override
		public void handleEvent(cn.game.games.core.event.PlayerEvent event) {
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}
	}

	private static final class SeasonalPassShadowModel implements ShadowModel {
		int seasonId = 1;
		int seasonPoints = 0;
		final Set<Integer> claimedTiers = new HashSet<>();

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("seasonId", seasonId);
			snap.put("seasonPoints", seasonPoints);
			List<Integer> sorted = new ArrayList<>(claimedTiers);
			sorted.sort(Integer::compareTo);
			snap.put("claimedTiers", sorted);
			return snap;
		}
	}

	private static final class SeasonalPassStatefulFixture extends PlayerStatefulTestBase<SeasonalPassShadowModel> {
		private static final String EXTRA_KEY = "seasonalPassProbe";
		private final boolean injectCrossSeasonBug;

		SeasonalPassStatefulFixture(boolean injectCrossSeasonBug) {
			this.injectCrossSeasonBug = injectCrossSeasonBug;
		}

		StatefulPropertyReport executeCampaign(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected long sandboxPlayerId() {
			return 900_000_880_101L;
		}

		@Override
		protected boolean isSeasonReopenEvilEnabled() {
			return true;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			ctx.runInMailbox(p -> {
				SeasonalPassProbeModule mod = new SeasonalPassProbeModule();
				mod.setBuggyForgetClearClaimedOnNewSeason(injectCrossSeasonBug);
				mod.initDefault(p);
				ctx.registerExtraModule(EXTRA_KEY, mod);
			});
		}

		@Override
		protected SeasonalPassShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new SeasonalPassShadowModel();
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				SeasonalPassProbeModule mod = ctx.getExtraModule(EXTRA_KEY, SeasonalPassProbeModule.class);
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("seasonId", mod.getSeasonId());
				snap.put("seasonPoints", mod.getSeasonPoints());
				List<Integer> sorted = new ArrayList<>(mod.getClaimedTiers());
				sorted.sort(Integer::compareTo);
				snap.put("claimedTiers", sorted);
				return snap;
			});
		}

		@Override
		protected SeasonReopenResult simulateSeasonReopenWithOldData(PlayerStatefulContext ctx, int nextSeasonStep) {
			return ctx.callInMailbox(p -> {
				SeasonalPassProbeModule mod = ctx.getExtraModule(EXTRA_KEY, SeasonalPassProbeModule.class);
				int prev = mod.getSeasonId();
				PlayerWriteGuard.run(p, () -> mod.reopenNextSeason(nextSeasonStep));
				return new SeasonReopenResult(prev, nextSeasonStep, true, "reopenSeason->" + nextSeasonStep);
			});
		}

		@Override
		protected void onModelSeasonReopened(SeasonalPassShadowModel model, SeasonReopenResult result) {
			model.seasonId = result.nextSeasonId();
			model.seasonPoints = 0;
			model.claimedTiers.clear();
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, SeasonalPassShadowModel> registry) {
			registry.register("EarnSeasonPoints", ActionKind.BUSINESS, 1.0, (rng, model) -> {
				int pts = (rng.nextInt(3) + 1) * 10;
				return new StatefulAction<>() {
					@Override
					public String name() {
						return "EarnSeasonPoints";
					}

					@Override
					public ActionKind kind() {
						return ActionKind.BUSINESS;
					}

					@Override
					public String describe() {
						return "EarnSeasonPoints(+" + pts + ")";
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext sut) {
						SeasonalPassProbeModule mod = sut.getExtraModule(EXTRA_KEY, SeasonalPassProbeModule.class);
						sut.runInMailbox(p -> PlayerWriteGuard.run(p, () -> mod.addPoints(pts)));
						return ActionOutcome.ok("pts+" + pts);
					}

					@Override
					public void applyToModelAndVerifyOutcome(SeasonalPassShadowModel m, ActionOutcome outcome) {
						m.seasonPoints += pts;
					}
				};
			});

			registry.register("ClaimSeasonTier", ActionKind.BUSINESS, 1.0, (rng, model) -> {
				int tier = rng.nextInt(3) + 1;
				return new StatefulAction<>() {
					@Override
					public String name() {
						return "ClaimSeasonTier";
					}

					@Override
					public ActionKind kind() {
						return ActionKind.BUSINESS;
					}

					@Override
					public String describe() {
						return "ClaimSeasonTier(tier=" + tier + ")";
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext sut) {
						SeasonalPassProbeModule mod = sut.getExtraModule(EXTRA_KEY, SeasonalPassProbeModule.class);
						AtomicBoolean ok = new AtomicBoolean(false);
						sut.runInMailbox(p -> PlayerWriteGuard.run(p, () -> ok.set(mod.claimTier(tier))));
						return ok.get() ? ActionOutcome.ok("claimed:" + tier) : ActionOutcome.ofErrorCode(1, "cannot_claim");
					}

					@Override
					public void applyToModelAndVerifyOutcome(SeasonalPassShadowModel m, ActionOutcome outcome) {
						boolean expectedOk = m.seasonPoints >= tier * 10 && !m.claimedTiers.contains(tier);
						Assertions.assertEquals(expectedOk, outcome.isSuccess(),
								"赛季档位领奖结果与影子模型不一致 tier=" + tier + ", season=" + m.seasonId);
						if (expectedOk) {
							m.claimedTiers.add(tier);
						}
					}
				};
			});
		}
	}
}