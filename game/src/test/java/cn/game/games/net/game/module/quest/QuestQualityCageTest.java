package cn.game.games.net.game.module.quest;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostInventoryViewHelper;
import cn.game.games.core.guard.host.HostInventoryViewHelper.InventoryClientView;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.helper.QuestHelper;
import cn.game.games.net.game.module.player.pointreward.PointRewardModule;
import cn.game.games.net.game.module.player.pointreward.PointRewardType;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.enume.QuestTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.BaseMsg.UpdateType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.QuestMsg.QuestAcceptRequest_20000026;
import cn.game.protocol.protobuf.QuestMsg.QuestChooseRewardRequest_20000033;
import cn.game.protocol.protobuf.QuestMsg.QuestGroupInfo;
import cn.game.protocol.protobuf.QuestMsg.QuestGroupPointRewardInfo;
import cn.game.protocol.protobuf.QuestMsg.QuestInfo;
import cn.game.protocol.protobuf.QuestMsg.QuestListRequest_20000001;
import cn.game.protocol.protobuf.QuestMsg.QuestPush_20200008;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveActivePointRequest_20000008;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveActivePointResponse_20000009;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveRequest_20000004;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveResponse_20000005;
import cn.game.protocol.protobuf.QuestMsg.QuestUpdateRequest_20000030;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.exploit.ExploitInvariantPredicate;
import io.agentsop.zerobug.exploit.ExploitLedgerSnapshot;
import io.agentsop.zerobug.exploit.ProtocolExploitFuzzer;
import io.agentsop.zerobug.spi.ProtocolAndViewSpi;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.ShadowInvariant;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulAction;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulPropertyReport;
import io.agentsop.zerobug.stateful.StatefulRunConfig;
import io.agentsop.zerobug.view.ClientViewEquivalenceOracle;
import io.agentsop.zerobug.view.TriStateComparisonReport;

/**
 * 任务模块（0x20 / {@link QuestModule} / {@link QuestHandler} / {@link Quest} / {@link PointRewardModule}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class QuestQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(QuestQualityCageTest.class);

	private static final int QUEST_MODULE_ID = 0x20;
	/** 任务质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_084_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳（2026-10-05 星期一） */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 5, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;
	/** 日常登录任务 ID（奖励 10 点 DailyPoint） */
	private static final int DAILY_LOGIN_QUEST_ID = 1;
	/** 日常快速挂机任务 ID（Condition=1107 QuickHangup，奖励 10 点 DailyPoint） */
	private static final int DAILY_QUICK_PATROL_QUEST_ID = 8;

	private static String suiteOriginalRunModeProp;
	private static RunMode suiteOriginalRunMode;
	private static String suiteOriginalDisableIosPayVersion;

	private String originalServerRunModeProp;
	private String originalGlobalGuardProp;
	private String originalReadGuardProp;
	private String originalRequestGuardProp;
	private RunMode originalRunMode;
	private long originalTimeOffsetMillis;

	@BeforeAll
	public static void beforeAll() {
		suiteOriginalRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		suiteOriginalRunMode = ServerContext.getInstance().getRunMode();
		suiteOriginalDisableIosPayVersion = Config.disableIosPayClientVersion;
		if (Config.disableIosPayClientVersion == null) {
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		InProcessAcceptanceKit.ensureHandlerRegistered(QUEST_MODULE_ID, QuestHandler::new);
	}

	@AfterAll
	public static void afterAll() {
		Config.disableIosPayClientVersion = suiteOriginalDisableIosPayVersion;
		if (suiteOriginalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunModeProp);
	}

	@BeforeEach
	public void setUp() {
		originalServerRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		originalGlobalGuardProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		originalReadGuardProp = System.getProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		originalRequestGuardProp = System.getProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		originalRunMode = ServerContext.getInstance().getRunMode();
		originalTimeOffsetMillis = DateUtil.getTimeOffsetMillis();

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.clearProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		System.clearProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
		Rnd.resetControlledRandom();
	}

	@AfterEach
	public void tearDown() {
		restoreProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, originalGlobalGuardProp);
		restoreProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE, originalReadGuardProp);
		restoreProperty(GuardEnforcementMode.PROP_REQUEST_MODE, originalRequestGuardProp);
		if (originalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, originalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, originalServerRunModeProp);
		DateUtil.setTimeOffsetMillis(originalTimeOffsetMillis);
		Rnd.resetControlledRandom();
		GameClient.endThreadLocalCapture();

		RequestInvariantAuditor.RequestAuditSession leftover = RequestInvariantAuditor.currentSession();
		try {
			if (leftover != null) {
				try {
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("quest cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("任务铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. QuestModule & PointRewardModule 内生不变量三大触发点校准 ====================

	@Test
	public void testQuestAndPointRewardInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123031L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);
			// 触发一次快速挂机事件，使日常登录(ID=1) + 日常挂机(ID=8) 共计 20 点 DailyPoint 可开启第 0 档积分宝箱
			ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);
			GameBaseHandler questHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(QUEST_MODULE_ID);
			Assertions.assertNotNull(questHandler, "QuestHandler 必须已注册");

			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder()
							.addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_QUICK_PATROL_QUEST_ID).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(0).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：Quest.state 非法越界值
			verifyIllegalStateAtAllTriggers(ctx, spi, questHandler, "quest.state out of range",
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setState((byte) 99),
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setState(QuestHelper.REWARDED));

			// 反例 B：Quest 已领奖但 finishedTimes == 0
			verifyIllegalStateAtAllTriggers(ctx, spi, questHandler, "REWARDED quest with finishedTimes=0",
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setFinishedTimes(0),
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setFinishedTimes(1));

			// 反例 C：Quest 跨玩家串号
			verifyIllegalStateAtAllTriggers(ctx, spi, questHandler, "cross-player quest.playerId",
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setPlayerId(playerId + 999L),
					p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).setPlayerId(playerId));

			// 反例 D：PointRewardModule 出现重复已领宝箱索引
			verifyIllegalStateAtAllTriggers(ctx, spi, questHandler, "duplicate claimed point reward index",
					p -> p.getPointRewardModule().getActiveRewardList(PointRewardType.QUEST, QuestTypeEnum.Daily.ID).add(0),
					p -> {
						List<Integer> list = p.getPointRewardModule()
								.getActiveRewardList(PointRewardType.QUEST, QuestTypeEnum.Daily.ID);
						list.clear();
						list.add(0);
					});
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（任务状态 + 积分宝箱 + 背包 + CBOR冷重载） ====================

	@Test
	public void testQuestTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123032L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);
			ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<QuestAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, QuestQualityCageTest::foldQuestDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 批量领取 2 个日常任务 -> 校验均变 REWARDED + DailyPoint 增长至 20 + 冷重载 View A == B == C
			ProtocolDispatchResult recRes = oracle.dispatchAndVerify(
					PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder()
							.addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_QUICK_PATROL_QUEST_ID).build());
			Assertions.assertEquals(0, recRes.errorCode(), "批量领取日常任务奖励应成功");
			Assertions.assertEquals((int) QuestHelper.REWARDED,
					oracle.currentViewA().quests().get(DAILY_LOGIN_QUEST_ID).state());
			Assertions.assertEquals((int) QuestHelper.REWARDED,
					oracle.currentViewA().quests().get(DAILY_QUICK_PATROL_QUEST_ID).state());

			// 领取日常积分宝箱 0 档 -> 校验 activePoints 索引 + 奖励背包 + 冷重载全等
			ProtocolDispatchResult ptRes = oracle.dispatchAndVerify(
					PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(0).build());
			Assertions.assertEquals(0, ptRes.errorCode(), "领取日常积分第 0 档宝箱应成功");

			TriStateComparisonReport<QuestAndInventoryView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertTrue(finalReport.viewC().claimedPointIndices()
					.getOrDefault(QuestTypeEnum.Daily.ID, List.of()).contains(0),
					"CBOR 冷重载 View C 必须保留已领积分宝箱索引 0");
		}
	}

	// ==================== 3. EXP-04/01 外挂一键伪造任务进度大洞（QuestUpdateRequest_20000030）与空指针攻击 ====================

	@Test
	public void testRedTeamClientUpdateForgeAndNullCrashExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123033L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);

			int unfinishedQuestId = findFirstUnfinishedDailyQuestId(ctx);
			Assertions.assertTrue(unfinishedQuestId > 0, "应存在进行中的未完成日常任务");

			// 攻击 1（EXP-04 致命外挂）：直接发 QuestUpdateRequest_20000030 企图凭空刷满任意服务端任务进度
			ProtocolDispatchResult forgeUpdate = spi.sendProtocol(playerId, PbProtocol.QuestUpdateRequest_20000030,
					QuestUpdateRequest_20000030.newBuilder()
							.setId(unfinishedQuestId).setIndex(0).setCount(999_999).build());
			Assertions.assertNotEquals(0, forgeUpdate.errorCode(),
					"EXP-04 攻破：未启用的 QuestUpdateRequest_20000030 严禁允许外挂凭空推进服务端任务进度！");
			byte stateAfterForge = ctx.callInMailbox(p -> p.getQuestModule().get(unfinishedQuestId).getState());
			Assertions.assertEquals(QuestHelper.ACCEPTED, stateAfterForge,
					"遭 QuestUpdate 攻击后，未完成任务状态必须保持 ACCEPTED，严禁变为可领奖");

			// 攻击 2（EXP-04）：QuestChooseRewardRequest_20000033 对未完成/不存在任务严禁 NPE 返回 errorCode=1
			ProtocolDispatchResult chooseUnfinished = spi.sendProtocol(playerId, PbProtocol.QuestChooseRewardRequest_20000033,
					QuestChooseRewardRequest_20000033.newBuilder().setId(unfinishedQuestId).setIndex(0).build());
			Assertions.assertEquals(ErrorMsgEnum.player_check_error.getId(), chooseUnfinished.errorCode(),
					"EXP-04 攻破：chooseReward 对未完成任务不得因 receive 返回 null 而抛 NPE(errorCode=1)");

			ProtocolDispatchResult chooseInvalid = spi.sendProtocol(playerId, PbProtocol.QuestChooseRewardRequest_20000033,
					QuestChooseRewardRequest_20000033.newBuilder().setId(999_999).setIndex(0).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), chooseInvalid.errorCode(),
					"chooseReward 对不存在任务 ID 应返回 request_parameter_error");

			// 攻击 3（EXP-01/04）：非法任务类型 / 无积分宝箱配置的任务类型 / 非法任务 ID 严禁抛未捕获异常
			for (int badType : new int[] { 0, -1, 999 }) {
				ProtocolDispatchResult badList = spi.sendProtocol(playerId, PbProtocol.QuestListRequest_20000001,
						QuestListRequest_20000001.newBuilder().setType(badType).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badList.errorCode(),
						"QuestList 非法 type=" + badType + " 必须返回 request_parameter_error");

				ProtocolDispatchResult badActive = spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
						QuestReceiveActivePointRequest_20000008.newBuilder().setType(badType).addIndex(0).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badActive.errorCode(),
						"QuestReceiveActivePoint 非法 type=" + badType + " 必须返回 request_parameter_error");
			}

			// 成就类型(Achievement=3) 不在 QuestPointReward.xml 中，严禁在 PointRewardData.valueOf 抛未捕获异常
			ProtocolDispatchResult noPointCfg = spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Achievement.ID).addIndex(0).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), noPointCfg.errorCode(),
					"EXP-03 攻破：无积分宝箱配置的任务类型(Achievement)必须返回 request_parameter_error 而非抛异常");

			// 非法任务 ID 领奖 / 接取不得抛异常
			for (int badId : new int[] { 0, -1, 999_999 }) {
				ProtocolDispatchResult badReceive = spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
						QuestReceiveRequest_20000004.newBuilder().addIds(badId).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badReceive.errorCode(),
						"QuestReceive 非法 id=" + badId + " 应返回 request_parameter_error");

				ProtocolDispatchResult badAccept = spi.sendProtocol(playerId, PbProtocol.QuestAcceptRequest_20000026,
						QuestAcceptRequest_20000026.newBuilder().setId(badId).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badAccept.errorCode(),
						"QuestAccept 非法 id=" + badId + " 应返回 request_parameter_error");
			}
		}
	}

	// ==================== 4. EXP-02 批量重复键折叠攻击（任务领奖 & 积分宝箱） ====================

	@Test
	public void testRedTeamDuplicateIdsAndPointIndexFoldAttack() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123034L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);
			ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);

			long dailyPointBefore = readAsset(ctx, Asset.DailyPoint.ID);

			// 攻击 1（EXP-02）：批量领奖数组塞入 [1, 1, 1] 重复键，必须稳定拒绝且零脏写
			ProtocolDispatchResult dupQuestIds = spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder()
							.addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_LOGIN_QUEST_ID).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupQuestIds.errorCode(),
					"EXP-02 攻破：批量任务领奖包含重复 ID 时应直接返回 repeat_request，防止重复记日志与异常领奖");
			Assertions.assertEquals(dailyPointBefore, readAsset(ctx, Asset.DailyPoint.ID),
					"重复 ID 拒绝后积分不得变化");

			// 正常领取 2 个任务 -> 精确加 20 点 DailyPoint
			ProtocolDispatchResult okReceive = spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder()
							.addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_QUICK_PATROL_QUEST_ID).build());
			Assertions.assertEquals(0, okReceive.errorCode(), "正常批量领取应成功");
			Assertions.assertEquals(dailyPointBefore + 20L, readAsset(ctx, Asset.DailyPoint.ID));

			// 攻击 2（EXP-02）：积分宝箱重复索引 [0, 0] 与越界索引 [99] 必须拦截且不发奖
			long energyBefore = readAsset(ctx, Asset.playerEnergy.ID);
			ProtocolDispatchResult dupPoint = spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(0).addIndex(0).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupPoint.errorCode(),
					"积分宝箱重复索引 [0, 0] 必须返回 repeat_request");
			Assertions.assertEquals(energyBefore, readAsset(ctx, Asset.playerEnergy.ID));

			ProtocolDispatchResult outOfRangePoint = spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(99).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), outOfRangePoint.errorCode());
		}
	}

	// ==================== 5. EXP-06 虚拟时钟与跨日重置 + EXP-08 冷重载无 NPE ====================

	@Test
	public void testRedTeamVirtualClockDailyWeeklyResetAndColdReload() {
		long playerId = SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123035L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);
			ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);

			ProtocolDispatchResult rec1 = spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder()
							.addIds(DAILY_LOGIN_QUEST_ID).addIds(DAILY_QUICK_PATROL_QUEST_ID).build());
			Assertions.assertEquals(0, rec1.errorCode());

			// 验证 Quest.endTime 使用 DateUtil 虚拟时钟（与当前虚拟时间偏差 < 5s，而非系统真实墙钟）
			long endTime = ctx.callInMailbox(p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).getEndTime());
			long diff = Math.abs(endTime - ctx.currentVirtualTimeMillis());
			Assertions.assertTrue(diff < 5_000L,
					"EXP-06 攻破：Quest.endTime 必须使用 DateUtil.currentTimeMillis() 虚拟时钟而非 System.currentTimeMillis()，实际偏差=" + diff + "ms");

			// 领取日常积分宝箱 0 档 -> 重复领必拒
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(0).build()).errorCode());
			Assertions.assertNotEquals(0, spi.sendProtocol(playerId, PbProtocol.QuestReceiveActivePointRequest_20000008,
					QuestReceiveActivePointRequest_20000008.newBuilder()
							.setType(QuestTypeEnum.Daily.ID).addIndex(0).build()).errorCode());

			// 跨自然日 NewDay：日常任务重置 + 日常积分归 0 + 日常积分宝箱已领记录清空
			ctx.advanceAcrossMidnight(true);
			Assertions.assertEquals(0L, readAsset(ctx, Asset.DailyPoint.ID), "跨日后 DailyPoint 必须清零");
			Assertions.assertTrue(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getPointRewardModule()
					.getActiveRewardList(PointRewardType.QUEST, QuestTypeEnum.Daily.ID).isEmpty())),
					"跨日后日常积分宝箱已领列表必须清空");

			// 跨日后再次完成登录日常任务并冷重载（验证已领奖任务反序列化冷重载无 NPE 且状态保真）
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.QuestReceiveRequest_20000004,
					QuestReceiveRequest_20000004.newBuilder().addIds(DAILY_LOGIN_QUEST_ID).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			Assertions.assertEquals(Byte.valueOf(QuestHelper.REWARDED),
					ctx.callInMailbox(p -> p.getQuestModule().get(DAILY_LOGIN_QUEST_ID).getState()));
		}
	}

	// ==================== 6. EXP-05/08 20 虚拟线程并发洪泛防双领 + 写后强制冷重载对账 ====================

	@Test
	public void testRedTeamConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, QUEST_MODULE_ID, 2026123036L, BASE_CLOCK_MILLIS)) {
			initializeQuestSandbox(ctx);
			ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<QuestAndInventoryView> spi = createQuestViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<QuestAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, QuestQualityCageTest::foldQuestDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<QuestAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleQuestLedger(ctx), true);

			// EXP-05A：20 虚拟线程同帧并发领取同一日常任务 -> 精确只成功 1 次（DailyPoint 增量 <= 10）
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.QuestReceiveRequest_20000004,
							QuestReceiveRequest_20000004.newBuilder().addIds(DAILY_LOGIN_QUEST_ID).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.DailyPoint.ID, 10L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程同帧并发领取同一任务绝不得双领");
			Assertions.assertEquals(10L, readAsset(ctx, Asset.DailyPoint.ID));

			// EXP-08：写后强制冷重载对账（领取第 2 个日常任务攒满 20 点 DailyPoint）
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08QuestReceive", PbProtocol.QuestReceiveRequest_20000004,
							QuestReceiveRequest_20000004.newBuilder().addIds(DAILY_QUICK_PATROL_QUEST_ID).build())
							.isEmpty());
			Assertions.assertEquals(20L, readAsset(ctx, Asset.DailyPoint.ID));

			// EXP-05B：20 虚拟线程同帧并发领取第 0 档日常积分宝箱（奖励 12 体力）-> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.QuestReceiveActivePointRequest_20000008,
							QuestReceiveActivePointRequest_20000008.newBuilder()
									.setType(QuestTypeEnum.Daily.ID).addIndex(0).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.playerEnergy.ID, 12L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程同帧并发领取积分宝箱绝不得双领");
		}
	}

	// ==================== 7. Stateful PBT 极简影子模型 + 六大内置恶魔动作长序列轰炸 ====================

	@Test
	public void testQuestStatefulPropertyBombardment() {
		QuestStatefulRunner runner = new QuestStatefulRunner();
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(30)
				.stepRange(18, 26)
				.masterSeed(2026123037L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("任务模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class QuestShadowModel implements ShadowModel {
		boolean loginQuestClaimed;
		boolean patrolQuestReady;
		boolean patrolQuestClaimed;
		long dailyPoint;
		boolean box0Claimed;

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			this.loginQuestClaimed = false;
			this.patrolQuestReady = false;
			this.patrolQuestClaimed = false;
			this.dailyPoint = 0L;
			this.box0Claimed = false;
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("loginQuestClaimed", loginQuestClaimed);
			snap.put("patrolQuestClaimed", patrolQuestClaimed);
			snap.put("dailyPoint", dailyPoint);
			snap.put("box0Claimed", box0Claimed);
			return snap;
		}
	}

	private static final class QuestStatefulRunner extends PlayerStatefulTestBase<QuestShadowModel> {

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return QUEST_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(QUEST_MODULE_ID, QuestHandler::new);
			initializeQuestSandbox(ctx);
			ctx.registerStrictTargetModule(QuestModule.class);
			ctx.registerStrictTargetModule(PointRewardModule.class);
			ctx.registerTimeBoundary(BASE_DAY_START_MILLIS + 24L * 3600L * 1000L);
		}

		@Override
		protected QuestShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new QuestShadowModel();
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				Quest loginQ = p.getQuestModule().get(DAILY_LOGIN_QUEST_ID);
				Quest patrolQ = p.getQuestModule().get(DAILY_QUICK_PATROL_QUEST_ID);
				boolean loginClaimed = loginQ != null && loginQ.getState() == QuestHelper.REWARDED;
				boolean patrolClaimed = patrolQ != null && patrolQ.getState() == QuestHelper.REWARDED;
				boolean box0 = p.getPointRewardModule()
						.getActiveRewardList(PointRewardType.QUEST, QuestTypeEnum.Daily.ID).contains(0);
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("loginQuestClaimed", loginClaimed);
				snap.put("patrolQuestClaimed", patrolClaimed);
				snap.put("dailyPoint", p.getCurrencyModule().getCount(Asset.DailyPoint.ID));
				snap.put("box0Claimed", box0);
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, QuestShadowModel> registry) {
			// 动作 1：领取登录日常任务（+10 DailyPoint）
			registry.registerBusiness("ClaimLoginDailyQuest", 1.8, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "ClaimLoginDailyQuest"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "ClaimLoginDailyQuest"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.QuestReceiveRequest_20000004,
							Map.of("ids", List.of(DAILY_LOGIN_QUEST_ID)));
				}

				@Override
				public void applyToModelAndVerifyOutcome(QuestShadowModel m, ActionOutcome sutOutcome) {
					if (!m.loginQuestClaimed) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "未领取登录日常应领取成功: " + sutOutcome);
						m.loginQuestClaimed = true;
						m.dailyPoint += 10L;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "已领登录日常不得重复领取");
					}
				}
			});

			// 动作 2：触发快速挂机事件推进日常任务 ID=8
			registry.registerBusiness("CompletePatrolDailyQuest", 1.6, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "CompletePatrolDailyQuest"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "CompletePatrolDailyQuest"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					ctx.runInMailbox(p -> p.fireAndHandleEvent(EventTypeEnum.Patrol, true));
					return ActionOutcome.ok("patrol-fired");
				}

				@Override
				public void applyToModelAndVerifyOutcome(QuestShadowModel m, ActionOutcome sutOutcome) {
					if (!m.patrolQuestClaimed) {
						m.patrolQuestReady = true;
					}
				}
			});

			// 动作 3：领取快速挂机日常任务（+10 DailyPoint）
			registry.registerBusiness("ClaimPatrolDailyQuest", 1.8, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "ClaimPatrolDailyQuest"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "ClaimPatrolDailyQuest"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.QuestReceiveRequest_20000004,
							Map.of("ids", List.of(DAILY_QUICK_PATROL_QUEST_ID)));
				}

				@Override
				public void applyToModelAndVerifyOutcome(QuestShadowModel m, ActionOutcome sutOutcome) {
					if (m.patrolQuestReady && !m.patrolQuestClaimed) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "已完成挂机日常应领取成功: " + sutOutcome);
						m.patrolQuestClaimed = true;
						m.dailyPoint += 10L;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "未完成或已领挂机日常不得领取成功");
					}
				}
			});

			// 动作 4：领取日常积分第 0 档宝箱（门槛 20 DailyPoint）
			registry.registerBusiness("ClaimDailyPointBox0", 1.8, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "ClaimDailyPointBox0"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "ClaimDailyPointBox0"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.QuestReceiveActivePointRequest_20000008,
							Map.of("type", QuestTypeEnum.Daily.ID, "index", List.of(0)));
				}

				@Override
				public void applyToModelAndVerifyOutcome(QuestShadowModel m, ActionOutcome sutOutcome) {
					boolean canClaim = m.dailyPoint >= 20L && !m.box0Claimed;
					if (canClaim) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "达标日常积分宝箱 0 应领取成功: " + sutOutcome);
						m.box0Claimed = true;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "未达标或已领宝箱 0 不得成功");
					}
				}
			});

			// 动作 5：随机恶意探测（外挂伪造进度 / 重复ID / 非法type）验证零脏写
			registry.registerBusiness("QuestExploitProbe", 1.2, (rng, model) -> {
				int mode = rng.nextInt(3);
				return new StatefulAction<>() {
					@Override public String name() { return "QuestExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "QuestExploitProbe#" + mode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return switch (mode) {
						case 0 -> ctx.invokeProto(PbProtocol.QuestUpdateRequest_20000030,
								Map.of("id", 2, "index", 0, "count", 100));
						case 1 -> ctx.invokeProto(PbProtocol.QuestReceiveRequest_20000004,
								Map.of("ids", List.of(DAILY_LOGIN_QUEST_ID, DAILY_LOGIN_QUEST_ID)));
						default -> ctx.invokeProto(PbProtocol.QuestReceiveActivePointRequest_20000008,
								Map.of("type", QuestTypeEnum.Achievement.ID, "index", List.of(0)));
						};
					}

					@Override
					public void applyToModelAndVerifyOutcome(QuestShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertFalse(sutOutcome.isSuccess(), "恶意任务载荷被放行: mode=" + mode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, QuestShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-QUEST-01", "任务与积分宝箱及货币模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getQuestModule().checkModuleInvariants();
					p.getPointRewardModule().checkModuleInvariants();
					p.getCurrencyModule().checkModuleInvariants();
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record QuestRowView(int id, int state, List<Integer> finishCount) {
	}

	public record QuestAndInventoryView(
			Map<Integer, QuestRowView> quests,
			Map<Integer, List<Integer>> claimedPointIndices,
			InventoryClientView inventory) {
	}

	private static void initializeQuestSandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(p -> {
			p.getData().setLevel(60);
			p.getFuncModule().unlockFunc(InitialUI.Task);
			p.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Task);
			p.getCurrencyModule().setCount(Asset.DailyPoint.ID, 0);
			p.getCurrencyModule().setCount(Asset.WeeklyPoint.ID, 0);
		});
	}

	private static int findFirstUnfinishedDailyQuestId(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<Integer, Quest> daily = p.getQuestModule().getGroup(QuestTypeEnum.Daily);
			for (Map.Entry<Integer, Quest> e : new TreeMap<>(daily).entrySet()) {
				if (e.getValue().getState() == QuestHelper.ACCEPTED) {
					return e.getKey();
				}
			}
			return -1;
		});
	}

	private static HostProtocolAndViewAdapter<QuestAndInventoryView> createQuestViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeQuestView(allInfo));
	}

	private static QuestAndInventoryView extractAuthoritativeQuestView(PlayerAllInfo allInfo) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		TreeMap<Integer, QuestRowView> questMap = new TreeMap<>();
		for (QuestGroupInfo group : allInfo.getQuestGroupsList()) {
			for (QuestInfo info : group.getQuestsList()) {
				questMap.put(info.getId(), new QuestRowView(
						info.getId(), info.getState(), List.copyOf(info.getFinishCountList())));
			}
		}
		TreeMap<Integer, List<Integer>> pointMap = new TreeMap<>();
		for (QuestGroupPointRewardInfo pInfo : allInfo.getQuestGroupPointRewardsList()) {
			List<Integer> sorted = new ArrayList<>(pInfo.getIndexList());
			Collections.sort(sorted);
			if (!sorted.isEmpty()) {
				pointMap.put(pInfo.getGroup(), Collections.unmodifiableList(sorted));
			}
		}
		return new QuestAndInventoryView(
				Collections.unmodifiableMap(questMap),
				Collections.unmodifiableMap(pointMap),
				inventory);
	}

	private static QuestAndInventoryView foldQuestDispatch(
			QuestAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		TreeMap<Integer, QuestRowView> questMap = new TreeMap<>(before.quests());
		TreeMap<Integer, List<Integer>> pointMap = new TreeMap<>();
		before.claimedPointIndices().forEach((k, v) -> pointMap.put(k, new ArrayList<>(v)));

		// 折叠任务状态变化推送 QuestPush_20200008
		for (Message push : result.pushes()) {
			if (push instanceof QuestPush_20200008 questPush && questPush.hasQuest()) {
				QuestInfo q = questPush.getQuest();
				if (questPush.getType() == UpdateType.DELETE) {
					questMap.remove(q.getId());
				} else {
					questMap.put(q.getId(), new QuestRowView(
							q.getId(), q.getState(), List.copyOf(q.getFinishCountList())));
				}
			}
		}

		List<RewardInfo> responseRewards = List.of();
		if (result.errorCode() == 0 && result.response() != null) {
			if (result.response() instanceof QuestReceiveResponse_20000005 recResp) {
				responseRewards = recResp.getRewardsList();
			} else if (result.response() instanceof QuestReceiveActivePointResponse_20000009 ptResp) {
				responseRewards = ptResp.getRewardsList();
				if (request instanceof QuestReceiveActivePointRequest_20000008 ptReq) {
					List<Integer> claimed = pointMap.computeIfAbsent(ptReq.getType(), k -> new ArrayList<>());
					for (int idx : ptReq.getIndexList()) {
						if (idx >= 0 && !claimed.contains(idx)) {
							claimed.add(idx);
						}
					}
					Collections.sort(claimed);
				}
			}
		}

		TreeMap<Integer, List<Integer>> cleanPointMap = new TreeMap<>();
		pointMap.forEach((k, v) -> {
			if (!v.isEmpty()) {
				cleanPointMap.put(k, Collections.unmodifiableList(v));
			}
		});
		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, responseRewards);
		return new QuestAndInventoryView(
				Collections.unmodifiableMap(questMap),
				Collections.unmodifiableMap(cleanPointMap),
				nextInv);
	}

	private static ExploitLedgerSnapshot sampleQuestLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.DailyPoint.ID, p.getCurrencyModule().getCount(Asset.DailyPoint.ID));
			balances.put("res:" + Asset.WeeklyPoint.ID, p.getCurrencyModule().getCount(Asset.WeeklyPoint.ID));
			balances.put("res:" + Asset.playerEnergy.ID, p.getCurrencyModule().getCount(Asset.playerEnergy.ID));
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<QuestAndInventoryView> spi,
			GameBaseHandler handler,
			String label,
			java.util.function.Consumer<Player> corruptor,
			java.util.function.Consumer<Player> restorer) {
		long playerId = ctx.getPlayerId();
		ctx.runInMailbox(corruptor);
		try {
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> spi.assertEntityInvariants(playerId),
					"触发点 1(显式断言) 必须捕获 " + label);

			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(PlayerDataSnapshotTestBridge::capture),
					"触发点 2(刷盘快照前) 必须捕获 " + label);

			IProtocol<Message> proto = new ProtobufProtocol(
					PbProtocol.QuestListRequest_20000001,
					QuestListRequest_20000001.newBuilder().setType(QuestTypeEnum.Daily.ID).build());
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(p -> handler.dispatch(p.getGameClient(), proto)),
					"触发点 3(请求收尾审计) 必须捕获 " + label);
		} finally {
			ctx.runInMailbox(restorer);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	private static long readAsset(PlayerStatefulContext ctx, int assetId) {
		return ctx.callInMailbox(p -> p.getCurrencyModule().getCount(assetId));
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
