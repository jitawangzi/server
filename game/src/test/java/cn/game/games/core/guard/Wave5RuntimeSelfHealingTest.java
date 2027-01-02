package cn.game.games.core.guard;

import java.util.ArrayList;
import java.util.Arrays;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.EdgeKind;
import cn.game.games.net.game.gm.GmDispatcher;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.GmSecurityTier;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.helper.PlayerHelper.DirtyExceptionSelfHealMode;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginRequest_01000001;
import cn.game.protocol.protobuf.PlayerMsg.PlayerReconnecRequest_01000065;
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
			ProductionAssetFuse.resetForTest(offenderPid);
			ProductionAssetFuse.resetForTest(innocentPid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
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
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			DateUtil.setTimeOffsetMillis(prevOffset);
			ProductionAssetFuse.resetForTest(offenderPid);
			ProductionAssetFuse.resetForTest(innocentPid);
			cleanupNonSandboxPlayer(offenderPid, offender);
			cleanupNonSandboxPlayer(innocentPid, innocent);
			PlayerFlightRecorder.clearAllForPlayer(offenderPid);
			PlayerFlightRecorder.clearAllForPlayer(innocentPid);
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

	/**
	 * 验证首包即触发资产熔断时触发帧本身 100% 包含在固化现场内，且登录/重连敏感协议、去重未入 Invoker 包与跨 Handler 嵌套分发均被精准隔离。
	 */
	@Test
	void testFirstPacketAssetFuseIncludesTriggeringFrameAndSensitiveDeduplicatedFiltering() throws Exception {
		long pid = 77_600_401L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		boolean prevFlight = PlayerFlightRecorder.isEnabled();
		Player player = null;
		try {
			ProductionAssetFuse.resetForTest(pid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.setEnabled(true);
			PlayerFlightRecorder.clearAllForPlayer(pid);
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 1_000L, 2_500L);
			ProductionAssetFuse.setMode(FuseMode.FREEZE_AND_ALERT);

			player = registerNonSandboxOnlinePlayer(pid, 0L);
			DedupToggleClient client = new DedupToggleClient(pid);
			player.setGameClient(client);
			GameClientManager.getInstance().addGameClientPlayer(client);

			FuseAndSensitiveProbeHandler handler = new FuseAndSensitiveProbeHandler();

			// 敏感登录与重连凭证包不得进入飞行记录缓冲
			MailboxExecutionScope.runWithEntity(pid, () -> {
				handler.dispatch(client, new ProtobufProtocol(
						PbProtocol.PlayerLoginRequest_01000001,
						PlayerLoginRequest_01000001.newBuilder().setSessionId("secret_tok_abc").build(),
						1));
				handler.dispatch(client, new ProtobufProtocol(
						PbProtocol.PlayerReconnecRequest_01000065,
						PlayerReconnecRequest_01000065.newBuilder().setSessionId("secret_reconn_xyz").build(),
						2));
			});
			Assertions.assertTrue(PlayerFlightRecorder.getRecentFrames(pid).isEmpty(), "敏感认证/重连协议严禁写入飞行记录");

			// 被 needProcess 去重挡回（未进 Invoker）的重发包不得污染环形缓冲
			client.allowNeedProcess = false;
			MailboxExecutionScope.runWithEntity(pid, () -> handler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(10).setCount(1).build(),
							3)));
			Assertions.assertTrue(PlayerFlightRecorder.getRecentFrames(pid).isEmpty(), "未进入业务 Invoker 的去重重发包不得进入环形缓冲");
			client.allowNeedProcess = true;

			// 第 1 条真实进入业务的协议即触发资产熔断：固化快照必须非空且包含该触发帧本身（frameOrder=1）
			MailboxExecutionScope.runWithEntity(pid, () -> handler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(77).setItemId(999).setCount(1_500).build(),
							4)));
			AnomalyFlightDump fuseDump = PlayerFlightRecorder.getPreservedAnomalySnapshot(pid);
			Assertions.assertNotNull(fuseDump, "首包触发资产熔断时必须通过 pendingAnomalyReason 在收尾入环后完成快照固化");
			Assertions.assertEquals(1, fuseDump.frames().size(), "首包熔断快照必须恰好包含第 1 条触发帧本身");
			Assertions.assertEquals(1L, fuseDump.frames().getFirst().frameOrder());
			Assertions.assertEquals("AssetFuseTrippedException", fuseDump.frames().getFirst().exceptionType());

			// 解冻后验证跨 Handler 嵌套 dispatch：外层与内层随机采样合并入同一最外层帧，绝不覆盖丢失外层作用域
			Assertions.assertTrue(PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, player));
			PlayerFlightRecorder.clearAllForPlayer(pid);
			InnerNestedProbeHandler innerHandler = new InnerNestedProbeHandler();
			OuterNestingProbeHandler outerHandler = new OuterNestingProbeHandler(innerHandler);
			MailboxExecutionScope.runWithEntity(pid, () -> outerHandler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(2).setItemId(20).setCount(1).build(),
							5)));
			List<FlightFrame> nestedFrames = PlayerFlightRecorder.getRecentFrames(pid);
			Assertions.assertEquals(1, nestedFrames.size(), "跨 Handler 嵌套分发只应记录 1 条最外层请求帧");
			Assertions.assertEquals(2, nestedFrames.getFirst().rngInts().length, "外层与内层 Handler 的随机采样必须完整保留在同一外层作用域");
			Assertions.assertEquals(ErrorMsgEnum.resource_not_enough.ID, nestedFrames.getFirst().responseErrorCode(),
					"内层结束后外层继续下发的业务错误码不得因作用域被提前清空而丢失");
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			PlayerFlightRecorder.setEnabled(prevFlight);
			ProductionAssetFuse.resetForTest(pid);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
		}
	}

	/**
	 * 验证 Rnd 64 位长整型/高斯分布/字节数组/区间随机在录制与重放间的零错位对齐、玩家标量基线还原及超 64 次随机截断标记。
	 */
	@Test
	void testRndLongGaussianBytesDeterministicReplayAndTruncationFlag() throws Exception {
		long pid = 77_600_402L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		boolean prevFlight = PlayerFlightRecorder.isEnabled();
		Player player = null;
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.setEnabled(true);
			PlayerFlightRecorder.clearAllForPlayer(pid);
			Rnd.resetControlledRandom();

			player = registerNonSandboxOnlinePlayer(pid, 500L);
			player.getData().setLevel(88);
			player.getData().setVipExpTotal(12_345);
			SilentRecordingClient client = (SilentRecordingClient) player.getGameClient();

			RichRngAndScalarProbeHandler handler = new RichRngAndScalarProbeHandler();

			// 第 1 帧调用 70 次随机（> MAX_TAP_SAMPLES=64），必须精确打上 rngTruncated=true 标记
			MailboxExecutionScope.runWithEntity(pid, () -> handler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(70).build(),
							1)));
			List<FlightFrame> afterBurst = PlayerFlightRecorder.getRecentFrames(pid);
			Assertions.assertEquals(1, afterBurst.size());
			Assertions.assertTrue(afterBurst.getFirst().rngTruncated(), "超过 64 次随机采样必须显式置 rngTruncated=true");
			Assertions.assertEquals(Rnd.MAX_TAP_SAMPLES, afterBurst.getFirst().rngInts().length);

			// 清空缓冲后录制混合 nextLong + nextGaussian + nextBytes + nextInt(origin, bound) + PlayerData 标量依赖崩溃帧
			PlayerFlightRecorder.clearAllForPlayer(pid);
			MailboxExecutionScope.runWithEntity(pid, () -> handler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(2).setItemId(2).setCount(99).build(),
							2)));
			AnomalyFlightDump dump = PlayerFlightRecorder.getPreservedAnomalySnapshot(pid);
			Assertions.assertNotNull(dump);
			Assertions.assertNotNull(dump.playerBaseline());
			Assertions.assertEquals(88, dump.playerBaseline().level());
			Assertions.assertEquals(12_345, dump.playerBaseline().vipExpTotal());
			FlightFrame crashFrame = dump.frames().getLast();
			Assertions.assertEquals(1, crashFrame.rngLongs().length, "nextLong 样本必须独立记入 rngLongs 而不挤占 rngInts");
			Assertions.assertFalse(crashFrame.rngTruncated());

			String recordedMsg = handler.lastCrashFingerprint;
			Assertions.assertNotNull(recordedMsg);

			// 不传 CBOR 模块字节导出 JSON，纯粹依靠 FlightBundle.playerBaseline 与多流 RNG 重放复现一模一样的指纹
			String json = PlayerFlightRecorder.exportBundleJson(pid, "RNG_SCALAR_CRASH", null);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();

			RichRngAndScalarProbeHandler replayHandler = new RichRngAndScalarProbeHandler();
			ReplayReport report = FlightRecordReplayHarness.replayBundle(
					PlayerFlightRecorder.importBundleJson(json),
					0x7a,
					null,
					(rc, rp) -> replayHandler.dispatch(rc, rp),
					true);
			Assertions.assertTrue(report.isRedReproduced());
			Assertions.assertEquals(recordedMsg, report.firstRedFailure().getMessage(),
					"重放产出的长整型、高斯浮点、随机字节、区间整型与玩家等级/VIP标量必须与线上录制逐位全等");
		} finally {
			PlayerFlightRecorder.setEnabled(prevFlight);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
		}
	}

	/**
	 * 验证资产熔断器双桶加权近似滑动窗口拦截跨分钟边界 2 倍突发、钉选核心货币防 64 槽杂物驱逐，以及 ALERT_ONLY 模式下单笔超限计入分钟窗。
	 */
	@Test
	void testSlidingWindowBlocksBoundaryBurstPinsCoreCurrencyAndAlertOnlyAccumulates() throws Exception {
		long pid = 77_600_403L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		long prevOffset = DateUtil.getTimeOffsetMillis();
		Player player = null;
		try {
			ProductionAssetFuse.resetForTest(pid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.clearAllForPlayer(pid);

			player = registerNonSandboxOnlinePlayer(pid, 0L);
			final Player target = player;

			// 将当前虚拟时间对齐到某一整分钟边界前 100ms（59.9 秒处）
			DateUtil.resetTimeOffset();
			long rawNow = DateUtil.currentTimeMillis();
			long minuteFloor = (rawNow / 60_000L) * 60_000L;
			long t59900 = minuteFloor + 60_000L + 59_900L;
			DateUtil.setTimeOffsetMillis(t59900 - rawNow);

			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 2_000L, 2_500L);
			ProductionAssetFuse.setMode(FuseMode.FREEZE_AND_ALERT);

			// t=59.9s 入账 2000 钻石（未超 2500 上限）
			MailboxExecutionScope.runWithEntity(pid, () -> PlayerWriteGuard.run(target,
					() -> PlayerHelper.addResources(target, Asset.diamond.ID, 2_000, OpType.ShopTrade)));

			// 仅推进 200ms 跨越分钟桶边界至 t=60.1s，企图再刷 2000 钻石：双桶加权近似滑动窗口必须精准拦截，彻底堵死 0.2s 双倍套现
			DateUtil.setTimeOffsetMillis((t59900 + 200L) - rawNow);
			MailboxExecutionScope.runWithEntity(pid, () -> PlayerWriteGuard.run(target, () -> {
				AssetFuseTrippedException burstEx = Assertions.assertThrows(
						AssetFuseTrippedException.class,
						() -> PlayerHelper.addResources(target, Asset.diamond.ID, 2_000, OpType.ShopTrade),
						"跨分钟边界 0.2 秒内的双倍突发入账必须被双桶近似滑动窗口拦截");
				Assertions.assertEquals("MINUTE_WINDOW_EXCEEDED", burstEx.getBreachKind());
			}));
			Assertions.assertTrue(PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, target));

			// 推进满 61 秒进入全新窗口：先入账 2000 钻石，再连刷 70 种不同低价值道具（> 64 槽位上限），随后尝试再刷 600 钻石仍必须命中熔断
			long tClean = t59900 + 65_000L;
			DateUtil.setTimeOffsetMillis(tClean - rawNow);
			// 仅保留钻石为钉选核心货币，普通 70 种杂物道具不配置自定义阈值
			ProductionAssetFuse.clearCustomThresholds();
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 2_000L, 2_500L);

			MailboxExecutionScope.runWithEntity(pid, () -> PlayerWriteGuard.run(target, () -> {
				PlayerHelper.addResources(target, Asset.diamond.ID, 2_000, OpType.ShopTrade);
				for (int i = 0; i < 70; i++) {
					// 使用 gold + 不同普通数值资产/测试槽位直接打满 PlayerAssetWindow 64 槽
					ProductionAssetFuse.checkBeforeAdd(target, 900_000 + i, 1, OpType.ShopTrade);
				}
				AssetFuseTrippedException pinEx = Assertions.assertThrows(
						AssetFuseTrippedException.class,
						() -> PlayerHelper.addResources(target, Asset.diamond.ID, 600, OpType.ShopTrade),
						"刷 70 种杂物严禁将核心货币（钻石）的统计槽位驱逐清零");
				Assertions.assertEquals("MINUTE_WINDOW_EXCEEDED", pinEx.getBreachKind());
			}));
			Assertions.assertTrue(PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, target));

			// 验证 ALERT_ONLY 模式：单笔超限（1600 > 1000）告警后该笔金额仍计入分钟滑动窗，紧接着入账 1000（累计 2600 > 2500）立即触发分钟窗告警
			DateUtil.setTimeOffsetMillis((tClean + 65_000L) - rawNow);
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 1_000L, 2_500L);
			ProductionAssetFuse.setMode(FuseMode.ALERT_ONLY);
			long trips0 = ProductionAssetFuse.getTotalTripCount();
			MailboxExecutionScope.runWithEntity(pid, () -> PlayerWriteGuard.run(target, () -> {
				PlayerHelper.addResources(target, Asset.diamond.ID, 1_600, OpType.ShopTrade);
				PlayerHelper.addResources(target, Asset.diamond.ID, 1_000, OpType.ShopTrade);
			}));
			Assertions.assertEquals(trips0 + 2L, ProductionAssetFuse.getTotalTripCount(),
					"ALERT_ONLY 下首笔触发 SINGLE_ADD_EXCEEDED 后必须计入窗口，使第二笔 1000 触发 MINUTE_WINDOW_EXCEEDED");
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			DateUtil.setTimeOffsetMillis(prevOffset);
			ProductionAssetFuse.resetForTest(pid);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
		}
	}

	/**
	 * 验证 GuardOpsGm 线上运维控制面（RBAC 只读白名单、在线状态查询、飞行轨迹导出、灰度开关切换、解冻恢复与强制驱逐污染实例）。
	 */
	@Test
	@SuppressWarnings("unchecked")
	void testGuardOpsGmControlPlaneAndDirtyEvictGrayMode() throws Exception {
		long pid = 77_600_404L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		DirtyExceptionSelfHealMode prevEvictMode = PlayerHelper.getDirtySelfHealMode();
		Player player = null;
		try {
			ProductionAssetFuse.resetForTest(pid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.clearAllForPlayer(pid);

			// 核验生产态 RBAC：guard.status 与 guard.flightexport 对 READONLY 开放；unfreeze/fusethreshold 归 REPAIR；全局总开关与 forceevict 收敛至 ADMIN
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.READONLY, GmSecurityTier.OPS_SAFE, "guard.status"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.READONLY, GmSecurityTier.OPS_SAFE, "guard.flightexport"));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.OPERATOR, GmSecurityTier.OPS_REPAIR, "guard.unfreeze"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, "guard.unfreeze"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, "guard.fusethreshold"));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, "guard.fusemode"));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, "guard.evictmode"));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, "guard.forceevict"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.ADMIN, GmSecurityTier.OPS_REPAIR, "guard.fusemode"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.ADMIN, GmSecurityTier.OPS_REPAIR, "guard.evictmode"));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.ADMIN, GmSecurityTier.OPS_REPAIR, "guard.forceevict"));

			GmDispatcher gmDispatcher = new GmDispatcher(null);
			gmDispatcher.registerBean(new GuardOpsGm());
			cn.game.games.net.game.gm.repair.OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);

			player = registerNonSandboxOnlinePlayer(pid, 1_000L);
			final Player target = player;
			HalfMutatingCrashHandler crashHandler = new HalfMutatingCrashHandler();
			NoOpProbeHandler okHandler = new NoOpProbeHandler();

			// 先通过 GM 将未知异常自愈切换为 ALERT_ONLY 灰度观测模式：遭遇未知 NPE 时仅固化飞行快照，不驱逐亦不冻结
			GmResult grayRes = gmDispatcher.dispatchHttpText(0L, "guard.evictmode mode=ALERT_ONLY", "t-evict-gray", false);
			Assertions.assertTrue(grayRes.isOk());
			Assertions.assertEquals(DirtyExceptionSelfHealMode.ALERT_ONLY, PlayerHelper.getDirtySelfHealMode());

			MailboxExecutionScope.runWithEntity(pid, () -> crashHandler.dispatch(
					target.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(1).build(),
							1)));
			Assertions.assertSame(target, PlayerManager.getInstance().getPlayer(pid), "ALERT_ONLY 灰度模式下不得驱逐在线玩家");
			Assertions.assertFalse(PlayerSaveCoordinator.shared().status(pid).writeProtected(), "ALERT_ONLY 灰度模式下不得冻结玩家");
			Assertions.assertNotNull(PlayerFlightRecorder.getPreservedAnomalySnapshot(pid), "ALERT_ONLY 灰度模式下仍须自动固化崩溃飞行快照");

			// 切回 ENFORCE 强制保护模式：因玩家已携带未落盘脏改，再次遭遇未知 NPE 时进入 ANOMALY_FROZEN 隔离态
			GmResult enforceRes = gmDispatcher.dispatchHttpText(0L, "guard.evictmode mode=ENFORCE", "t-evict-on", false);
			Assertions.assertTrue(enforceRes.isOk());
			MailboxExecutionScope.runWithEntity(pid, () -> crashHandler.dispatch(
					target.getGameClient(),
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(2).setCount(1).build(),
							2)));
			Assertions.assertEquals("ANOMALY_FROZEN", PlayerSaveCoordinator.shared().status(pid).state());

			// 在玩家处于 ANOMALY_FROZEN 写保护冻结期间，guard.status 与 guard.flightexport 不受 WRITE_PROTECTED 反锁，正常导出重放包
			GmResult statusRes = gmDispatcher.dispatchAction("guard.status", 0L, Map.of("targetPlayerId", pid), "t-status", false);
			Assertions.assertTrue(statusRes.isOk());
			GmResult exportRes = gmDispatcher.dispatchAction(
					"guard.flightexport",
					0L,
					Map.of("targetPlayerId", pid, "includeModules", true, "reason", "OPS_INCIDENT_1"),
					"t-export",
					false);
			Assertions.assertTrue(exportRes.isOk());
			Map<String, Object> exportData = (Map<String, Object>) exportRes.getData();
			FlightBundle exportedBundle = PlayerFlightRecorder.importBundleJson((String) exportData.get("bundleJson"));
			Assertions.assertEquals(2, exportedBundle.frames().size());
			Assertions.assertNotNull(exportedBundle.baseCborModules());

			// 通过 guard.unfreeze 核验解冻后，玩家立即恢复正常协议收发能力
			GmResult unfreezeRes = gmDispatcher.dispatchHttpText(
					0L,
					"guard.unfreeze targetPlayerId=" + pid + " saveImmediately=false reason=OPS_VERIFIED_SAFE",
					"t-unfreeze",
					false);
			Assertions.assertTrue(unfreezeRes.isOk(), () -> "guard.unfreeze 应成功解冻: " + unfreezeRes.getSummary());
			Assertions.assertFalse(PlayerSaveCoordinator.shared().status(pid).writeProtected());

			SilentRecordingClient client = (SilentRecordingClient) target.getGameClient();
			client.lastErrorCode = 0;
			MailboxExecutionScope.runWithEntity(pid, () -> okHandler.dispatch(
					client,
					new ProtobufProtocol(
							PbProtocol.ShopItemBuyRequest_15000003,
							ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(3).setCount(1).build(),
							3)));
			Assertions.assertEquals(0, client.lastErrorCode, "解冻后正常业务协议必须恢复 0 错误码放行");

			// 再次触发异常冻结并通过 guard.forceevict 强制安全驱逐污染内存实例（无需重启整服即可释放通道与在线态）
			PlayerSaveCoordinator.shared().freezeAnomaly(pid, target, "OPS_EVICT_TEST", null);
			GmResult forceEvictRes = gmDispatcher.dispatchHttpText(
					0L,
					"guard.forceevict targetPlayerId=" + pid + " reason=DISCARD_POISONED_MEMORY",
					"t-forceevict",
					false);
			Assertions.assertTrue(forceEvictRes.isOk(), () -> "guard.forceevict 应成功驱逐: " + forceEvictRes.getSummary());
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(pid), "强制驱逐后玩家实例必须从内存在线表摘除");
			Assertions.assertFalse(target.isOnline(), "强制驱逐后玩家实例在线状态必须置为 false");
			Assertions.assertNull(GameClientManager.getInstance().getGameClientByPlayer(pid), "强制驱逐后玩家连接映射必须清理");
			Assertions.assertNull(PlayerSaveCoordinator.shared().status(pid), "强制驱逐后保存通道必须释放以便重连冷读重建");

			// 验证在线熔断模式与单资源阈值调整指令
			GmResult thrRes = gmDispatcher.dispatchHttpText(
					0L,
					"guard.fusethreshold resourceId=" + Asset.diamond.ID + " maxSingleAdd=3000 maxPerMinute=9000",
					"t-thr",
					false);
			Assertions.assertTrue(thrRes.isOk());
			Assertions.assertEquals(3_000L, ProductionAssetFuse.resolveThreshold(Asset.diamond.ID).maxSingleAdd());
			GmResult clearThrRes = gmDispatcher.dispatchHttpText(
					0L,
					"guard.fusethreshold resourceId=" + Asset.diamond.ID + " maxSingleAdd=0 maxPerMinute=0",
					"t-thr-clear",
					false);
			Assertions.assertTrue(clearThrRes.isOk());
			Assertions.assertEquals(
					ProductionAssetFuse.DEFAULT_PREMIUM_CURRENCY_RULE.maxSingleAdd(),
					ProductionAssetFuse.resolveThreshold(Asset.diamond.ID).maxSingleAdd());
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			PlayerHelper.setDirtySelfHealMode(prevEvictMode);
			ProductionAssetFuse.resetForTest(pid);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
		}
	}

	/**
	 * 验证经济套利图扫描器加固：周期重置商品（ResetType > 0）与有条件商品盲区闭合、终身福利豁免边界、EdgeKind 互斥动作防虚高及多负环并存克隆提取。
	 */
	@Test
	void testScannerResetTypeMutualExclusionAndMultiCycleCloneSafety() {
		int gold = Asset.gold.ID;
		int diamond = Asset.diamond.ID;
		int hybridItem = 299_501;
		int cycleItemA = 299_502;
		int cycleItemB = 299_503;

		// 1. 同一道具同时拥有分解（60 金币）与保底必掉（60 金币）两条互斥消耗边，花费 100 金币购买时最大可回收仅为 max(60, 60)=60 <= 100，绝不误报套利
		List<ShopRuleInput> mutualExclShop = List.of(
				new ShopRuleInput("Shop#HybridSafe", true, false, gold, 100L, 0, 0, true, List.of(new int[] { hybridItem, 1 })));
		List<ConversionEdge> mutualExclEdges = List.of(
				new ConversionEdge("Decomp#" + hybridItem, EdgeKind.ITEM_DECOMPOSE, hybridItem, 1L, gold, 60L, true),
				new ConversionEdge("Drop#" + hybridItem, EdgeKind.ITEM_MUST_DROP, hybridItem, 1L, gold, 60L, true));
		ScanReport safeHybridReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(mutualExclShop, mutualExclEdges);
		Assertions.assertTrue(safeHybridReport.isClean(),
				() -> "分解与开箱保底属于互斥消耗动作，取 max 后未超成本不得误报: " + safeHybridReport.violations());

		// 2. 带解锁条件（unconditional=false）且限购 1 次但按天重置（resetType=1）的套利商品必须被检出；且周期重置商品即便传入终身福利白名单也绝不可被豁免
		ShopRuleInput conditionalDailyResetAmp = new ShopRuleInput(
				"Shop#CondDailyAmp", true, false, diamond, 100L, 1, 1, false, List.of(new int[] { diamond, 120 }));
		ShopRuleInput finiteStarterWelfare = new ShopRuleInput(
				"Shop#StarterOnce", true, false, gold, 100L, 1, 0, false, List.of(new int[] { gold, 150 }));

		ScanReport unexemptReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(
				List.of(conditionalDailyResetAmp, finiteStarterWelfare), List.of());
		Assertions.assertEquals(2, unexemptReport.violations().stream()
				.filter(v -> v.code() == ViolationCode.DIRECT_CURRENCY_AMPLIFICATION)
				.count(), "默认不豁免时有条件周期重置商品与一次性商品的同币种直出增值均须检出");

		ScanReport exemptAttemptReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(
				List.of(conditionalDailyResetAmp, finiteStarterWelfare),
				List.of(),
				Set.of("Shop#CondDailyAmp", "Shop#StarterOnce"));
		List<String> remainingDirectSources = exemptAttemptReport.violations().stream()
				.filter(v -> v.code() == ViolationCode.DIRECT_CURRENCY_AMPLIFICATION)
				.map(ArbitrageViolation::sourceId)
				.toList();
		Assertions.assertEquals(List.of("Shop#CondDailyAmp"), remainingDirectSources,
				"终身限购福利白名单仅允许豁免 resetType==0 的非重置商品，带周期重置的 Shop#CondDailyAmp 严禁被豁免");

		// 3. 同一图中并存两条独立多跳正收益环（均由带条件每日重置商品驱动）：局部前驱克隆必须完整提取双环互不覆写破坏
		List<ShopRuleInput> dualCycleShops = List.of(
				new ShopRuleInput("Shop#DailyCycleA", true, false, gold, 100L, 3, 1, false, List.of(new int[] { cycleItemA, 1 })),
				new ShopRuleInput("Shop#DailyCycleB", true, false, diamond, 100L, 1, 2, false, List.of(new int[] { cycleItemB, 1 })));
		List<ConversionEdge> dualCycleEdges = List.of(
				new ConversionEdge("DecompA", EdgeKind.ITEM_DECOMPOSE, cycleItemA, 1L, gold, 125L, true),
				new ConversionEdge("DecompB", EdgeKind.ITEM_DECOMPOSE, cycleItemB, 1L, diamond, 130L, true));
		ScanReport dualReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(dualCycleShops, dualCycleEdges);
		long cycleViolations = dualReport.violations().stream()
				.filter(v -> v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE)
				.count();
		Assertions.assertEquals(2L, cycleViolations, "并存的两条独立周期重置正收益闭环均须被 Bellman-Ford 完整提取");
	}

	/**
	 * Batch A（D1-C1）：验证真实生产入站路径（IdVirtualThreadProcessor + MailboxProcessor 提前注入 LogContext traceId/msgId/msgName）下，
	 * GameBaseHandler#dispatch 依然准确识别 outermost=true，飞行记录仪与未知异常脏内存驱逐自愈 100% 生效。
	 */
	@Test
	void testPrepopulatedMailboxLogContextStillActivatesFlightRecorderAndDirtySelfHeal() throws Exception {
		long pid = 77_600_501L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		boolean prevFlight = PlayerFlightRecorder.isEnabled();
		DirtyExceptionSelfHealMode prevEvictMode = PlayerHelper.getDirtySelfHealMode();
		Player player = null;
		try {
			ProductionAssetFuse.resetForTest(pid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.setEnabled(true);
			PlayerFlightRecorder.clearAllForPlayer(pid);
			PlayerHelper.setDirtySelfHealMode(DirtyExceptionSelfHealMode.ENFORCE);

			player = registerNonSandboxOnlinePlayer(pid, 1_000L);
			final Player target = player;
			SilentRecordingClient client = (SilentRecordingClient) target.getGameClient();
			NoOpProbeHandler okHandler = new NoOpProbeHandler();
			HalfMutatingCrashHandler crashHandler = new HalfMutatingCrashHandler();

			ShopItemBuyRequest_15000003 req1 = ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(10).setCount(1).build();
			ProtobufProtocol proto1 = new ProtobufProtocol(PbProtocol.ShopItemBuyRequest_15000003, req1, 1);
			String msgIdHex = cn.game.util.HexUtil.toHexString(PbProtocol.ShopItemBuyRequest_15000003);
			String msgName = req1.getClass().getSimpleName();

			// 模拟 IdVirtualThreadProcessor + TaskWrapper + MailboxProcessor 入箱前已注入同协议的 traceId/msgId/msgName
			try (cn.game.util.log.LogContext.Scope prePopulated = cn.game.util.log.LogContext.replaceFromHeaders(
					"trace-prod-mailbox-001", Long.toString(pid), "acc_" + pid, "test_s1", msgIdHex, msgName)) {
				MailboxExecutionScope.runWithEntity(pid, () -> okHandler.dispatch(client, proto1));
			}
			List<FlightFrame> frames = PlayerFlightRecorder.getRecentFrames(pid);
			Assertions.assertEquals(1, frames.size(),
					"即使 IdVirtualThreadProcessor/MailboxProcessor 已预置同协议 LogContext，最外层 dispatch 仍必须激活飞行记录仪");
			Assertions.assertEquals(PbProtocol.ShopItemBuyRequest_15000003, frames.getFirst().msgId());

			// 在预置同协议 LogContext 下继续发第 2 包并触发未知 NPE：因第 1 包已打开写作用域留下未确认变更，必须固化 2 帧快照并激活写保护冻结
			ShopItemBuyRequest_15000003 req2 = ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(11).setCount(1).build();
			ProtobufProtocol proto2 = new ProtobufProtocol(PbProtocol.ShopItemBuyRequest_15000003, req2, 2);
			try (cn.game.util.log.LogContext.Scope prePopulated = cn.game.util.log.LogContext.replaceFromHeaders(
					"trace-prod-mailbox-002", Long.toString(pid), "acc_" + pid, "test_s1", msgIdHex, msgName)) {
				MailboxExecutionScope.runWithEntity(pid, () -> crashHandler.dispatch(client, proto2));
			}
			AnomalyFlightDump dump = PlayerFlightRecorder.getPreservedAnomalySnapshot(pid);
			Assertions.assertNotNull(dump, "预置 LogContext 下触发未知异常时仍须自动固化案发飞行快照");
			Assertions.assertEquals(2, dump.frames().size());
			Assertions.assertEquals("ANOMALY_FROZEN", PlayerSaveCoordinator.shared().status(pid).state(),
					"预置 LogContext 下已有前序未确认变更的实例遭遇未知异常须激活单账号写保护冻结");

			// 重建全新干净玩家并在预置同协议 LogContext 下首包触发未知 NPE：因请求前无未确认变更，必须固化首包快照并原子驱逐脏内存实例
			PlayerFlightRecorder.clearAllForPlayer(pid);
			player = registerNonSandboxOnlinePlayer(pid, 1_000L);
			SilentRecordingClient cleanClient = (SilentRecordingClient) player.getGameClient();
			try (cn.game.util.log.LogContext.Scope prePopulated = cn.game.util.log.LogContext.replaceFromHeaders(
					"trace-prod-mailbox-003", Long.toString(pid), "acc_" + pid, "test_s1", msgIdHex, msgName)) {
				MailboxExecutionScope.runWithEntity(pid, () -> crashHandler.dispatch(cleanClient, proto2));
			}
			AnomalyFlightDump cleanDump = PlayerFlightRecorder.getPreservedAnomalySnapshot(pid);
			Assertions.assertNotNull(cleanDump, "预置 LogContext 下干净实例首包异常仍须固化案发飞行快照");
			Assertions.assertEquals(1, cleanDump.frames().size());
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(pid),
					"预置 LogContext 下请求前干净实例遭遇未知异常仍须执行原子驱逐回滚");
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			PlayerHelper.setDirtySelfHealMode(prevEvictMode);
			PlayerFlightRecorder.setEnabled(prevFlight);
			ProductionAssetFuse.resetForTest(pid);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
		}
	}

	/**
	 * Batch A（D1-C2 & D1-M4）：验证驱逐前置清理在内存实例仍占位于 PlayerManager 期间完成（阻断快速重登脑裂），
	 * 以及请求期间发生中途 confirmedVersion 提交或独立表 DAO 写入时，降级为写保护冻结而非盲目驱逐。
	 */
	@Test
	void testEvictionPreCleanupOrderMidRequestCommitAndStandaloneWriteProtection() throws Exception {
		long pid = 77_600_502L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		Player player = null;
		try {
			ProductionAssetFuse.resetForTest(pid);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();

			player = registerNonSandboxOnlinePlayer(pid, 100L);
			final Player target = player;
			AtomicBoolean residentDuringPreCleanup = new AtomicBoolean(false);
			AtomicBoolean unfreezeRejectedDuringEvicting = new AtomicBoolean(false);
			AtomicBoolean removedAfterPreCleanup = new AtomicBoolean(false);

			// 1. 验证两阶段驱逐顺序：beforeRemoveCleanup 执行期间实例仍在 PlayerManager 占位且 clearAnomalyFreeze 被拒
			PlayerSaveCoordinator.UnexpectedFailureDisposition disp =
					PlayerSaveCoordinator.shared().handleUnexpectedRequestFailure(
							pid,
							target,
							true,
							PlayerSaveCoordinator.shared().confirmedVersion(pid, target),
							new NullPointerException("evict-order-check"),
							() -> {
								residentDuringPreCleanup.set(PlayerManager.getInstance().getPlayer(pid) == target);
								unfreezeRejectedDuringEvicting.set(!PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, target));
							},
							() -> {
								boolean removed = PlayerManager.getInstance().removeExactResidentInstance(target);
								removedAfterPreCleanup.set(removed);
								return removed;
							});
			Assertions.assertEquals(PlayerSaveCoordinator.UnexpectedFailureDisposition.EVICTED_CLEAN_ROLLBACK, disp);
			Assertions.assertTrue(residentDuringPreCleanup.get(), "beforeRemoveCleanup 执行期间旧实例必须仍在 PlayerManager 占位以阻断同服快速重登竞态");
			Assertions.assertTrue(unfreezeRejectedDuringEvicting.get(), "evicting 过渡态期间必须拒绝并发 clearAnomalyFreeze");
			Assertions.assertTrue(removedAfterPreCleanup.get());
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(pid));

			// 2. 验证请求期间中途 confirmedVersion 变化（initialConfirmedVersion >= 0 且 != current）时降级为 FROZEN_WRITE_PROTECTED，禁止驱逐
			player = registerNonSandboxOnlinePlayer(pid, 200L);
			final Player target2 = player;
			long initialConfirmed = PlayerSaveCoordinator.shared().confirmedVersion(pid, target2);
			Assertions.assertTrue(initialConfirmed >= 0L, "已注册在线玩家必须具有非负 confirmedVersion");
			long mismatchedNonNegativeVersion = initialConfirmed + 1L;
			PlayerSaveCoordinator.UnexpectedFailureDisposition midCommitDisp =
					PlayerSaveCoordinator.shared().handleUnexpectedRequestFailure(
							pid,
							target2,
							true,
							mismatchedNonNegativeVersion,
							new IllegalStateException("after-mid-commit"),
							() -> Assertions.fail("中途 confirmedVersion 变化后不得进入驱逐前置清理"),
							() -> {
								Assertions.fail("中途 confirmedVersion 变化后不得摘除内存实例");
								return false;
							});
			Assertions.assertEquals(PlayerSaveCoordinator.UnexpectedFailureDisposition.FROZEN_WRITE_PROTECTED, midCommitDisp,
					"请求期间主表已发生中途落盘提交时必须降级为写保护冻结，严禁盲目驱逐");
			Assertions.assertSame(target2, PlayerManager.getInstance().getPlayer(pid));
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			ProductionAssetFuse.resetForTest(pid);
			cleanupNonSandboxPlayer(pid, player);
			PlayerFlightRecorder.clearAllForPlayer(pid);
		}
	}

	/**
	 * Batch A（D1-H1, D1-H3, D1-H4, D1-M1, D1-L2）：验证 GuardOpsGm 拒绝跨玩家邮箱伪造切入、自定义熔断阈值 32 项上限与非生产复位门禁、
	 * Rnd 全 64 位区间拒绝采样与 SEQUENCE 防跨队列偷吃/重入安全，以及字节码转换器跳过新生产守卫类。
	 */
	@Test
	void testGuardOpsCrossMailboxRejectionFuseCapNonProdResetGuardRndAndTransformerSkip() throws Exception {
		long targetPid = 77_600_503L;
		long otherPid = 77_600_504L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		Player targetPlayer = null;
		try {
			// D1-M1：新增生产守卫类及其嵌套类必须在字节码织入跳过白名单内
			Assertions.assertTrue(ModuleFieldAccessTransformer.isProductionGuardClass("cn/game/games/core/guard/PlayerFlightRecorder"));
			Assertions.assertTrue(ModuleFieldAccessTransformer.isProductionGuardClass("cn/game/games/core/guard/PlayerFlightRecorder$RecordingScope"));
			Assertions.assertTrue(ModuleFieldAccessTransformer.isProductionGuardClass("cn/game/games/core/guard/ProductionAssetFuse"));
			Assertions.assertTrue(ModuleFieldAccessTransformer.isProductionGuardClass("cn/game/games/core/guard/ProductionAssetFuse$PlayerAssetWindow"));

			// D1-H4：nextLong(Long.MIN_VALUE, Long.MAX_VALUE) 拒绝采样覆盖正负两半区且不越界；SEQUENCE 整型耗尽不偷吃 doubleQueue；endThreadTap 防重复/乱序关闭
			Rnd.resetControlledRandom();
			Rnd.setControlledRandomSeed(20270101L);
			boolean sawNegative = false;
			boolean sawPositive = false;
			for (int i = 0; i < 64; i++) {
				long v = Rnd.getRandom().nextLong(Long.MIN_VALUE, Long.MAX_VALUE);
				Assertions.assertTrue(v >= Long.MIN_VALUE && v < Long.MAX_VALUE);
				if (v < 0L) {
					sawNegative = true;
				} else {
					sawPositive = true;
				}
			}
			Assertions.assertTrue(sawNegative && sawPositive, "全 64 位范围 nextLong(MIN, MAX) 必须能产出正负值而非饱和钳制在 -1L");

			Rnd.setControlledRandomSequence(List.of(7), List.of(0.125, 0.875), 999L);
			Assertions.assertEquals(7, Rnd.nextInt(10));
			Assertions.assertEquals(2, Rnd.getControlledRandomStatus().get("remainingDoubles"));
			// intQueue 已耗尽，继续调用整型随机绝不可偷吃 doubleQueue
			int fallbackInt = Rnd.nextInt(100);
			Assertions.assertTrue(fallbackInt >= 0 && fallbackInt < 100);
			Assertions.assertEquals(2, Rnd.getControlledRandomStatus().get("remainingDoubles"),
					"SEQUENCE 模式整型队列耗尽后严禁偷吃 doubleQueue 破坏浮点序列对齐");
			Assertions.assertEquals(0.125, Rnd.get(), 1e-9);
			Assertions.assertEquals(0.875, Rnd.get(), 1e-9);
			Rnd.resetControlledRandom();

			Rnd.TapSession outerTap = Rnd.beginThreadTap();
			Rnd.TapSession innerTap = Rnd.beginThreadTap();
			Rnd.nextInt(10);
			// 提前错序关闭外层 session 不得破坏栈顶活跃的 innerTap
			Rnd.TapSnapshot outerEarly = Rnd.endThreadTap(outerTap);
			Assertions.assertTrue(outerEarly.isEmpty());
			Rnd.nextInt(20);
			Rnd.TapSnapshot innerSnap = Rnd.endThreadTap(innerTap);
			Assertions.assertEquals(2, innerSnap.ints().length, "错序关闭外层 TapSession 不得影响内层活跃采样");
			Assertions.assertTrue(Rnd.endThreadTap(innerTap).isEmpty(), "重复关闭同一 TapSession 必须幂等返回 EMPTY");

			// D1-H3：自定义熔断阈值上限 32 条，第 33 条硬拒绝且 GuardOpsGm 返回明确失败
			ProductionAssetFuse.resetForTest(targetPid);
			for (int i = 1; i <= ProductionAssetFuse.MAX_CUSTOM_THRESHOLDS; i++) {
				ProductionAssetFuse.configureThreshold(800_000 + i, 100L, 500L);
			}
			Assertions.assertThrows(IllegalStateException.class,
					() -> ProductionAssetFuse.configureThreshold(800_999, 100L, 500L),
					"超出 MAX_CUSTOM_THRESHOLDS(32) 必须硬拒绝，防止自定义资源占满 64 槽");
			GuardOpsGm guardGm = new GuardOpsGm();
			GmResult capFail = guardGm.fusethreshold(800_999, 100L, 500L);
			Assertions.assertFalse(capFail.isOk());

			// D1-L2：PRODUCTION 模式下 resetForTest 与 setEnforceOnSandboxForTest 必须被 DstNonProdGuard 硬阻断
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			Assertions.assertThrows(IllegalStateException.class, () -> ProductionAssetFuse.resetForTest(targetPid),
					"PRODUCTION 模式下严禁调用 ProductionAssetFuse.resetForTest");
			Assertions.assertThrows(IllegalStateException.class, () -> ProductionAssetFuse.setEnforceOnSandboxForTest(true),
					"PRODUCTION 模式下严禁调用 ProductionAssetFuse.setEnforceOnSandboxForTest");

			// D1-H1：处于玩家 A 邮箱时调用 GuardOpsGm 操作玩家 B，必须明确拒绝而非伪造切入玩家 B 邮箱
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			targetPlayer = registerNonSandboxOnlinePlayer(targetPid, 50L);
			PlayerSaveCoordinator.shared().freezeAnomaly(targetPid, targetPlayer, "TEST_LOCK", null);
			GmResult crossMailboxRes = MailboxExecutionScope.callWithEntity(otherPid,
					() -> guardGm.unfreeze(targetPid, false, "cross-mailbox-attempt"));
			Assertions.assertFalse(crossMailboxRes.isOk(), "跨玩家邮箱调用 guard.unfreeze 必须拒绝而非伪造切入目标玩家邮箱");
			Assertions.assertEquals("ANOMALY_FROZEN", PlayerSaveCoordinator.shared().status(targetPid).state(),
					"被拒绝的跨邮箱调用不得修改目标玩家冻结状态");
		} finally {
			Rnd.resetControlledRandom();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			ProductionAssetFuse.resetForTest(targetPid);
			cleanupNonSandboxPlayer(targetPid, targetPlayer);
			PlayerFlightRecorder.clearAllForPlayer(targetPid);
		}
	}

	/**
	 * Batch A（D1-H2 & D1-M3）：验证 runIdempotentLazyReset 在失败路径放行合法跨周期重置，但成功路径仍基于原始入口快照执行双域持久化审计；
	 * 同时验证 PersistenceAuditSnapshotter 大容器尾部无序集合、JsonArray 与 POJO Map Key 语义一致性。
	 */
	@Test
	void testLazyResetPreservesSuccessDualDomainPersistenceAuditAndSnapshotterTailConsistency() throws Exception {
		long pid = 77_600_505L;
		RunMode prevMode = ServerContext.getInstance().getRunMode();
		Player player = null;
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();

			player = registerNonSandboxOnlinePlayer(pid, 100L);
			final Player target = player;
			final int probeMsgId = PbProtocol.ShopItemBuyRequest_15000003;
			ProtobufProtocol proto = new ProtobufProtocol(
					probeMsgId,
					ShopItemBuyRequest_15000003.newBuilder().setShopId(1).setItemId(1).setCount(1).build(),
					1);

			// 1. 失败路径：在 runIdempotentLazyReset 内修改主表字段后请求以业务错码失败 -> 不误报 FAILED_REQUEST_PARTIAL_MUTATION
			MailboxExecutionScope.runWithEntity(pid, () -> {
				RequestInvariantAuditor.RequestAuditSession sFail = RequestInvariantAuditor.beginRequest(null, target, proto);
				Assertions.assertNotNull(sFail);
				RequestInvariantAuditor.markInvokerEntered(true);
				RequestInvariantAuditor.runIdempotentLazyReset(target, () -> target.getCurrencyModule().setCount(Asset.gold.ID, 120L));
				Assertions.assertDoesNotThrow(() -> RequestInvariantAuditor.endRequestAndVerify(
						sFail, new LogicException(ErrorMsgEnum.resource_not_enough.ID)));
			});

			// 2. 成功路径：在 runIdempotentLazyReset 内修改主表字段但未进 PlayerWriteGuard（writeGuardEntered=false）且请求成功 ->
			//    必须仍基于原始入口基线检测到主表变更未受写保护（CODE_PERSISTENCE_ROUNDTRIP_MISMATCH），绝不可因懒重置逃逸持久化审计
			MailboxExecutionScope.runWithEntity(pid, () -> {
				RequestInvariantAuditor.RequestAuditSession sSuccess = RequestInvariantAuditor.beginRequest(null, target, proto);
				Assertions.assertNotNull(sSuccess);
				RequestInvariantAuditor.markInvokerEntered(false);
				RequestInvariantAuditor.runIdempotentLazyReset(target, () -> target.getCurrencyModule().setCount(Asset.gold.ID, 150L));
				cn.game.core.guard.ArchitectureInvariantError err = Assertions.assertThrows(
						cn.game.core.guard.ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(sSuccess, null),
						"成功路径必须保留原始入口基线，防止 runIdempotentLazyReset 中的主表变更逃逸双域持久化审计");
				Assertions.assertEquals(RequestInvariantAuditor.CODE_PERSISTENCE_ROUNDTRIP_MISMATCH, err.getInvariantCode());
			});

			// 3. D1-M3：PersistenceAuditSnapshotter 大容器（>200 项）尾部含无序 PriorityQueue 与 POJO Map Key 异构类型隔离
			java.util.List<Object> listA = new ArrayList<>();
			java.util.List<Object> listB = new ArrayList<>();
			for (int i = 0; i < 205; i++) {
				listA.add(i);
				listB.add(i);
			}
			java.util.PriorityQueue<String> pqA = new java.util.PriorityQueue<>(List.of("zeta", "alpha", "mid"));
			java.util.PriorityQueue<String> pqB = new java.util.PriorityQueue<>(List.of("mid", "zeta", "alpha"));
			listA.add(pqA);
			listB.add(pqB);
			Assertions.assertEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(listA, 0, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(listB, 0, new java.util.IdentityHashMap<>()),
					"超过 200 项容器尾部的无序 PriorityQueue 必须经排序规范化摘要保持一致");

			Map<Object, String> pojoKeyMap1 = new LinkedHashMap<>();
			pojoKeyMap1.put(new PojoKeyProbe(1L), "long-val");
			Map<Object, String> pojoKeyMap2 = new LinkedHashMap<>();
			pojoKeyMap2.put(new PojoKeyProbe("1"), "str-val");
			Assertions.assertNotEquals(
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pojoKeyMap1, 0, new java.util.IdentityHashMap<>()),
					PersistenceAuditSnapshotter.toDeterministicSnapshot(pojoKeyMap2, 0, new java.util.IdentityHashMap<>()),
					"POJO Map Key 内部字段 Long(1) 与 String(\"1\") 必须通过类型前缀隔离杜绝键碰撞");
		} finally {
			cn.game.games.net.game.gm.repair.OpsRepairService.clearAuthenticatedRole();
			if (prevMode != null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
				ServerContext.getInstance().setRunMode();
			}
			cleanupNonSandboxPlayer(pid, player);
		}
	}

	private static final class PojoKeyProbe {
		@SuppressWarnings("unused")
		private final Object value;

		private PojoKeyProbe(Object value) {
			this.value = value;
		}
	}
	// ==================== 测试辅助方法与探针夹具 ====================
	private static final class DedupToggleClient extends GameClient {
		volatile boolean allowNeedProcess = true;

		DedupToggleClient(long playerId) {
			super(null);
			setPlayerId(playerId);
			setSessionId("dedup_sess_" + playerId);
		}

		@Override
		public boolean needProcess(cn.game.core.net.protocol.IProtocol<?> protocol) {
			return allowNeedProcess;
		}

		@Override
		public boolean sendProtocol(int msgId, int seq, byte[] data, int errorCode, boolean recored) {
			if (errorCode != 0) {
				PlayerFlightRecorder.recordOutboundErrorCode(this.playerId, errorCode);
			}
			return true;
		}
	}

	private static final class FuseAndSensitiveProbeHandler extends GameBaseHandler {
		FuseAndSensitiveProbeHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x79;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.PlayerLoginRequest_01000001, (c, m) -> {
			});
			putInvoker(PbProtocol.PlayerReconnecRequest_01000065, (c, m) -> {
			});
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, (client, msg) -> {
				ShopItemBuyRequest_15000003 req = (ShopItemBuyRequest_15000003) msg;
				Player p = PlayerManager.getInstance().getPlayer(client.getPlayerId());
				if (req.getShopId() == 77) {
					PlayerHelper.addResources(p, Asset.diamond.ID, req.getCount(), OpType.ShopTrade);
				}
				client.sendProtocol(ShopItemBuyResponse_15000004.getDefaultInstance());
			});
		}
	}

	private static final class InnerNestedProbeHandler extends GameBaseHandler {
		InnerNestedProbeHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x78;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, (client, msg) -> {
				Rnd.nextInt(500);
			});
		}
	}

	private static final class OuterNestingProbeHandler extends GameBaseHandler {
		private final InnerNestedProbeHandler inner;

		OuterNestingProbeHandler(InnerNestedProbeHandler inner) {
			this.inner = inner;
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x76;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, (client, msg) -> {
				Rnd.nextInt(500);
				inner.dispatch(client, new ProtobufProtocol(
						PbProtocol.ShopItemBuyRequest_15000003,
						ShopItemBuyRequest_15000003.newBuilder().setShopId(9).setItemId(9).setCount(1).build(),
						99));
				client.sendProtocol(ShopItemBuyResponse_15000004.getDefaultInstance(), ErrorMsgEnum.resource_not_enough.ID);
			});
		}
	}

	private static final class RichRngAndScalarProbeHandler extends GameBaseHandler {
		volatile String lastCrashFingerprint;

		RichRngAndScalarProbeHandler() {
			inititialize();
		}

		@Override
		protected int getModule() {
			return 0x7a;
		}

		@Override
		protected void inititialize() {
			putInvoker(PbProtocol.ShopItemBuyRequest_15000003, this::handle);
		}

		private void handle(NetClient client, Object message) {
			ShopItemBuyRequest_15000003 req = (ShopItemBuyRequest_15000003) message;
			if (req.getCount() == 70) {
				for (int i = 0; i < 70; i++) {
					Rnd.nextInt(1_000);
				}
				client.sendProtocol(ShopItemBuyResponse_15000004.getDefaultInstance());
				return;
			}
			Player p = PlayerManager.getInstance().getPlayer(client.getPlayerId());
			long rvLong = Rnd.nextLong();
			double rvGauss = Rnd.getRandom().nextGaussian();
			byte[] rawBytes = new byte[8];
			Rnd.getRandom().nextBytes(rawBytes);
			int rvBounded = Rnd.getRandom().nextInt(10, 500);
			String fingerprint = "lv=" + p.getData().getLevel()
					+ ",vip=" + p.getData().getVipExpTotal()
					+ ",long=" + rvLong
					+ ",gauss=" + Double.doubleToRawLongBits(rvGauss)
					+ ",bytes=" + Arrays.toString(rawBytes)
					+ ",bounded=" + rvBounded;
			this.lastCrashFingerprint = fingerprint;
			if (req.getCount() == 99) {
				throw new IllegalStateException(fingerprint);
			}
			client.sendProtocol(ShopItemBuyResponse_15000004.getDefaultInstance());
		}
	}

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