package cn.game.games.net.game.module.shop;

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
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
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
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.module.activity.ActivityHandler;
import cn.game.games.net.game.module.activity.ActivityModule;
import cn.game.games.net.game.module.activity.impl.player.FundPassSignActivity;
import cn.game.games.net.game.module.activity.impl.player.FundPassSignActivityData;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignAllRequest_11000303;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignAllResponse_11000304;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignBuyRequest_11000301;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignInfo;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignReceiveRequest_11000305;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignReceiveResponse_11000306;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.ShopMsg.FundPassInfo;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassBuyRequest_15000030;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassRewardRequest_15000032;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassRewardResponse_15000033;
import cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001;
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
 * 通行证模块（常驻通行证 0x15 {@link ShopModule}/{@link ShopHandler} + 30天活动登录通行证 0x11 {@link ActivityHandler}/{@link FundPassSignActivity}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class FundPassQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(FundPassQualityCageTest.class);

	private static final int SHOP_MODULE_ID = 0x15;
	private static final int ACTIVITY_MODULE_ID = 0x11;
	/** 通行证质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_085_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 10, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;
	/** 30天活动登录通行证 Activity.xml 配置 ID */
	private static final int SIGN_PASS_ACTIVITY_ID = 1600;
	/** 常驻免费通行证 ID=1（ExpType=100205 FundPass），奖励 ID=1..20（LvCondition 1..20, 每次 10 钻石） */
	private static final int FREE_SHOP_PASS_ID = 1;
	/** 常驻付费通行证 ID=2（未购买，奖励 ID=21..40） */
	private static final int PAID_SHOP_PASS_ID = 2;
	/** 30天活动通行证免费档位奖励第1天/第2天 ID（Index=14） */
	private static final int SIGN_FREE_DAY1_ID = 10001;
	private static final int SIGN_FREE_DAY2_ID = 10002;
	/** 30天活动通行证 30元付费档位第1天 ID（Index=15，默认未解锁） */
	private static final int SIGN_PAID30_DAY1_ID = 11001;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(SHOP_MODULE_ID, ShopHandler::new);
		InProcessAcceptanceKit.ensureHandlerRegistered(ACTIVITY_MODULE_ID, ActivityHandler::new);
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
		ServerHelper.setTestServerOpenMap(null);
		GameClient.endThreadLocalCapture();

		RequestInvariantAuditor.RequestAuditSession leftover = RequestInvariantAuditor.currentSession();
		try {
			if (leftover != null) {
				try {
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("fundpass cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("通行证铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. 常驻通行证 + 活动登录通行证内生不变量三大触发点校准 ====================

	@Test
	public void testFundPassModulesInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026123041L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);
			GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(SHOP_MODULE_ID);
			Assertions.assertNotNull(shopHandler);

			// 正例：领取常驻免费通行证 1 级奖励 + 活动登录通行证第 1 天免费奖励 -> 冷重载零违背
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(1).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY1_ID).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：ShopModule 通行证已领奖励塞入归属档位错位的奖励 ID（Index=2 的 21 塞入 passId=1）
			verifyIllegalStateAtAllTriggers(ctx, spi, shopHandler, "mismatched rewardId index in ShopModule",
					p -> p.getShopModule().getFundPassRewardsMap().get(FREE_SHOP_PASS_ID).add(21),
					p -> p.getShopModule().getFundPassRewardsMap().get(FREE_SHOP_PASS_ID).remove(Integer.valueOf(21)));

			// 反例 B：ShopModule 出现重复已领奖励 ID
			verifyIllegalStateAtAllTriggers(ctx, spi, shopHandler, "duplicate rewardId in ShopModule",
					p -> p.getShopModule().getFundPassRewardsMap().get(FREE_SHOP_PASS_ID).add(1),
					p -> {
						List<Integer> list = p.getShopModule().getFundPassRewardsMap().get(FREE_SHOP_PASS_ID);
						list.clear();
						list.add(1);
					});

			// 反例 C：FundPassSignActivity 未解锁槽位却标记为已领奖
			verifyIllegalStateAtAllTriggers(ctx, spi, shopHandler, "ununlocked sign slot marked rewarded",
					p -> {
						FundPassSignActivity act = p.getActivityModule().get(SIGN_PASS_ACTIVITY_ID);
						act.getSignDataMap().get(SIGN_PAID30_DAY1_ID).reward = true;
					},
					p -> {
						FundPassSignActivity act = p.getActivityModule().get(SIGN_PASS_ACTIVITY_ID);
						act.getSignDataMap().get(SIGN_PAID30_DAY1_ID).reward = false;
					});

			// 反例 D：FundPassSignActivity 累计登录天数为负
			verifyIllegalStateAtAllTriggers(ctx, spi, shopHandler, "negative loginday in FundPassSignActivity",
					p -> {
						FundPassSignActivity act = p.getActivityModule().get(SIGN_PASS_ACTIVITY_ID);
						act.setLoginday(-1);
					},
					p -> {
						FundPassSignActivity act = p.getActivityModule().get(SIGN_PASS_ACTIVITY_ID);
						act.setLoginday(1);
					});
		}
	}

	// ==================== 2. 双通行证三态客户端视图全等预言机（含 CBOR 冷重载） ====================

	@Test
	public void testFundPassTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026123042L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<FundPassAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, FundPassQualityCageTest::foldFundPassDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 步骤 1：常驻免费通行证批量领取 1、2、3 级奖励（共 30 钻石）
			ProtocolDispatchResult r1 = oracle.dispatchAndVerify(
					PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(1).addId(2).addId(3).build());
			Assertions.assertEquals(0, r1.errorCode(), "常驻免费通行证批量领取应成功");

			// 步骤 2：30 天活动登录通行证领取第 1 天免费奖励（10001 -> 6 体力）
			ProtocolDispatchResult r2 = oracle.dispatchAndVerify(
					PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY1_ID).build());
			Assertions.assertEquals(0, r2.errorCode(), "30天活动通行证第1天免费奖励领取应成功");

			TriStateComparisonReport<FundPassAndInventoryView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(List.of(1, 2, 3),
					finalReport.viewC().shopFundPasses().get(FREE_SHOP_PASS_ID));
			Assertions.assertTrue(finalReport.viewC().signSlots().get(SIGN_FREE_DAY1_ID).reward(),
					"CBOR 冷重载 View C 必须保留活动通行证第 1 天已领状态");
		}
	}

	// ==================== 3. EXP-02/03/04 常驻通行证原子性、重复键折叠与跨表越权白嫖攻击 ====================

	@Test
	public void testRedTeamShopFundPassAtomicAndCrossTableExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026123043L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);

			long diamondBefore = readAsset(ctx, Asset.diamond.ID);

			// 攻击 1（EXP-02 致命部分提交）：[合法ID=1, 重复ID=1] -> 必须原子拒绝且零发奖零脏写
			ProtocolDispatchResult dupBatch = spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(1).addId(1).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupBatch.errorCode(),
					"EXP-02 攻破：批量领取 [1, 1] 必须前置原子拒绝 repeat_request，严禁先给第 1 项发奖再报错误码");
			Assertions.assertEquals(diamondBefore, readAsset(ctx, Asset.diamond.ID), "重复批量拒绝后钻石不得变动");
			Assertions.assertTrue(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getShopModule()
					.getFundPassRewardsMap().get(FREE_SHOP_PASS_ID).isEmpty())),
					"重复批量拒绝后已领列表不得残留脏数据");

			// 攻击 2（EXP-02/04 混合部分提交）：[合法ID=1, 未购买档位ID=21] -> 必须全批原子拒绝，严禁第 1 项已入账
			ProtocolDispatchResult mixedBatch = spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(1).addId(21).build());
			Assertions.assertEquals(ErrorMsgEnum.fundpass_not_buy.getId(), mixedBatch.errorCode(),
					"混合批次含未购付费档位时必须前置拒绝 fundpass_not_buy");
			Assertions.assertEquals(diamondBefore, readAsset(ctx, Asset.diamond.ID),
					"混合批次失败后钻石必须零变动，杜绝 FAILED_REQUEST_PARTIAL_CREDIT");

			// 攻击 3（EXP-01/04）：空列表与非法奖励/通行证 ID 不得放行或抛未捕获异常
			ProtocolDispatchResult emptyIds = spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.getDefaultInstance());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), emptyIds.errorCode(),
					"空奖励 ID 列表必须返回 request_parameter_error");

			for (int badId : new int[] { 0, -1, 999_999 }) {
				ProtocolDispatchResult badReward = spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
						ShopFundPassRewardRequest_15000032.newBuilder().addId(badId).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badReward.errorCode(),
						"非法奖励 ID=" + badId + " 应返回 request_parameter_error 而非抛异常");

				ProtocolDispatchResult badBuy = spi.sendProtocol(playerId, PbProtocol.ShopFundPassBuyRequest_15000030,
						ShopFundPassBuyRequest_15000030.newBuilder().setId(badId).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badBuy.errorCode(),
						"购买非法通行证 ID=" + badId + " 应返回 request_parameter_error 而非抛异常");
			}

			// 攻击 4（EXP-03 跨表越权双领）：企图通过常驻协议领走属于 30 天活动通行证(ActivityiD=6 / Index=14)的 10001 奖励
			long energyBefore = readAsset(ctx, Asset.playerEnergy.ID);
			ProtocolDispatchResult crossPassClaim = spi.sendProtocol(playerId, PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(SIGN_FREE_DAY1_ID).build());
			Assertions.assertNotEquals(0, crossPassClaim.errorCode(),
					"EXP-03 攻破：30天活动登录通行证(ActivityiD=6)奖励 10001 严禁通过常驻 ShopFundPassRewardRequest 跨入口越权白嫖/双领！");
			Assertions.assertEquals(energyBefore, readAsset(ctx, Asset.playerEnergy.ID), "跨入口拦截后体力不得增加");

			// 攻击 5（EXP-03）：常驻购买接口拒绝购买活动专属通行证(id=15)
			ProtocolDispatchResult crossPassBuy = spi.sendProtocol(playerId, PbProtocol.ShopFundPassBuyRequest_15000030,
					ShopFundPassBuyRequest_15000030.newBuilder().setId(15).build());
			Assertions.assertNotEquals(0, crossPassBuy.errorCode(),
					"EXP-03 攻破：30天活动通行证付费档位(id=15)严禁通过常驻 ShopFundPassBuyRequest 误购");
		}
	}

	// ==================== 4. EXP-01/03/04/08 30天活动登录通行证协议错包、第1天不可领与31天越界修复验证 ====================

	@Test
	public void testRedTeamFundPassSignProtocolAndBoundaryExploits() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123044L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);

			// 验证 1：查询活动通行证总览，精确 90 个槽位（3档×30天，严禁出现不存在的 10031/11031/12031）且第 1 天 finish==1
			ProtocolDispatchResult allRes = spi.sendProtocol(playerId, PbProtocol.FundPassSignAllRequest_11000303,
					FundPassSignAllRequest_11000303.newBuilder().setActivityId(SIGN_PASS_ACTIVITY_ID).build());
			Assertions.assertEquals(0, allRes.errorCode());
			FundPassSignAllResponse_11000304 allResp = (FundPassSignAllResponse_11000304) allRes.response();
			Assertions.assertEquals(90, allResp.getInfoCount(),
					"EXP-01/06 攻破：30天活动通行证 3 档应精确为 90 个槽位(1..30天)，严禁循环 <= 导致多出幽灵 31 号槽位");

			FundPassSignInfo day1Free = allResp.getInfoList().stream()
					.filter(i -> i.getId() == SIGN_FREE_DAY1_ID).findFirst().orElseThrow();
			Assertions.assertEquals(1, day1Free.getUnlock(), "免费档第 1 天必须已解锁");
			Assertions.assertEquals(1, day1Free.getFinish(),
					"EXP-04 攻破：开服/活动首日(day=1)必须 finish=1，原代码 if(i==1) 永远为 false 导致首日永久不可领");

			// 验证 2：领取第 1 天免费奖励必须返回正式 Protobuf 回包 FundPassSignReceiveResponse_11000306（而非误传 List 给 sendProtocol）
			long energyBefore = readAsset(ctx, Asset.playerEnergy.ID);
			ProtocolDispatchResult claimDay1 = spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY1_ID).build());
			Assertions.assertEquals(0, claimDay1.errorCode(), "领取活动通行证第 1 天免费奖励应成功");
			Assertions.assertInstanceOf(FundPassSignReceiveResponse_11000306.class, claimDay1.response(),
					"EXP-08 攻破：回包必须是 FundPassSignReceiveResponse_11000306，严禁将 List<RewardInfo> 直接传给 sendProtocol");
			Assertions.assertEquals(energyBefore + 6L, readAsset(ctx, Asset.playerEnergy.ID));

			// 攻击 3（EXP-04）：重复领第 1 天 / 领未完成第 2 天 / 领未解锁付费档第 1 天 / 领不存在 ID -> 必须返回错误码而非 sendProtocol(null) NPE
			for (int invalidTaskId : new int[] { SIGN_FREE_DAY1_ID, SIGN_FREE_DAY2_ID, SIGN_PAID30_DAY1_ID, 10031, 999_999, -1 }) {
				ProtocolDispatchResult badClaim = spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
						FundPassSignReceiveRequest_11000305.newBuilder()
								.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(invalidTaskId).build());
				Assertions.assertNotEquals(0, badClaim.errorCode(),
						"非法/不可领 taskId=" + invalidTaskId + " 必须拒绝");
				Assertions.assertNotEquals(ErrorMsgEnum.unknown.getId(), badClaim.errorCode(),
						"不可领 taskId=" + invalidTaskId + " 严禁因 sendProtocol(null) 抛 NPE 返回 unknown(1)");
			}

			// 攻击 4（EXP-03）：传非法 activityId 或非 FundPassSignActivity 的其他活动 ID 不得触发 ClassCastException
			ProtocolDispatchResult wrongActAll = spi.sendProtocol(playerId, PbProtocol.FundPassSignAllRequest_11000303,
					FundPassSignAllRequest_11000303.newBuilder().setActivityId(999_999).build());
			Assertions.assertEquals(ErrorMsgEnum.activity_not_found.getId(), wrongActAll.errorCode());

			// 攻击 5（EXP-01）：FundPassSignBuyRequest 传不存在 ID 或免费 ID=14 必须返回错误码而非抛异常
			ProtocolDispatchResult badBuyId = spi.sendProtocol(playerId, PbProtocol.FundPassSignBuyRequest_11000301,
					FundPassSignBuyRequest_11000301.newBuilder().setActivityId(SIGN_PASS_ACTIVITY_ID).setId(999_999).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badBuyId.errorCode());

			ProtocolDispatchResult freeBuyId = spi.sendProtocol(playerId, PbProtocol.FundPassSignBuyRequest_11000301,
					FundPassSignBuyRequest_11000301.newBuilder().setActivityId(SIGN_PASS_ACTIVITY_ID).setId(14).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), freeBuyId.errorCode());
		}
	}

	// ==================== 5. EXP-06 跨自然日登录逐天解锁（防跳过第 2 天）+ 冷重载保真 ====================

	@Test
	public void testRedTeamFundPassSignNewDayProgressionAndColdReload() {
		long playerId = SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123045L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);

			// 第 1 天：10001 可领，10002 不可领
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY1_ID).build()).errorCode());
			Assertions.assertNotEquals(0, spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY2_ID).build()).errorCode());

			// 跨至第 2 天（NewDay）：必须精确解锁第 2 天 10002（绝不得跳到 10003！），第 3 天 10003 仍不可领
			ctx.advanceAcrossMidnight(true);
			ProtocolDispatchResult claimDay2 = spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY2_ID).build());
			Assertions.assertEquals(0, claimDay2.errorCode(),
					"EXP-06 攻破：跨入第 2 天后必须精确解锁第 2 天 10002，原代码 Begin_Free+loginday 跳过了 10002！");

			ProtocolDispatchResult claimDay3Early = spi.sendProtocol(playerId, PbProtocol.FundPassSignReceiveRequest_11000305,
					FundPassSignReceiveRequest_11000305.newBuilder()
							.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY2_ID + 1).build());
			Assertions.assertNotEquals(0, claimDay3Early.errorCode(), "第 2 天不得提前解锁第 3 天 10003");

			// 冷重载后第 1/2 天已领状态与 loginday=2 必须完整保真
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			Assertions.assertEquals(2, (int) ctx.callInMailbox(p -> ((FundPassSignActivity) p.getActivityModule()
					.get(SIGN_PASS_ACTIVITY_ID)).getLoginday()));
		}
	}

	// ==================== 6. EXP-05/08 20 虚拟线程并发洪泛防双领 + 写后强制冷重载对账 ====================

	@Test
	public void testRedTeamConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026123046L, BASE_CLOCK_MILLIS)) {
			initializeFundPassSandbox(ctx, 10);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<FundPassAndInventoryView> spi = createFundPassViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<FundPassAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, FundPassQualityCageTest::foldFundPassDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<FundPassAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleFundPassLedger(ctx), true);

			// EXP-05A：20 虚拟线程同帧并发领取常驻通行证奖励 ID=1（10 钻石）-> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.ShopFundPassRewardRequest_15000032,
							ShopFundPassRewardRequest_15000032.newBuilder().addId(1).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.diamond.ID, 10L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发领取常驻通行证奖励绝不得双领");

			// EXP-05B：20 虚拟线程同帧并发领取 30 天活动通行证第 1 天奖励 10001（6 体力）-> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.FundPassSignReceiveRequest_11000305,
							FundPassSignReceiveRequest_11000305.newBuilder()
									.setActivityId(SIGN_PASS_ACTIVITY_ID).setId(SIGN_FREE_DAY1_ID).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.playerEnergy.ID, 6L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发领取活动通行证奖励绝不得双领");

			// EXP-08：写后强制冷重载对账
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08ShopFundPassClaim", PbProtocol.ShopFundPassRewardRequest_15000032,
							ShopFundPassRewardRequest_15000032.newBuilder().addId(2).build())
							.isEmpty());
		}
	}

	// ==================== 7. Stateful PBT 双通行证极简影子模型 + 六大内置恶魔动作长序列轰炸 ====================

	@Test
	public void testFundPassStatefulPropertyBombardment() {
		FundPassStatefulRunner runner = new FundPassStatefulRunner();
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(30)
				.stepRange(18, 26)
				.masterSeed(2026123047L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("通行证模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class FundPassShadowModel implements ShadowModel {
		final List<Integer> claimedShopPass1 = new ArrayList<>();
		final List<Integer> claimedSignFreeDays = new ArrayList<>();
		int signLoginDay = 1;
		long diamond;

		FundPassShadowModel(long initialDiamond) {
			this.diamond = initialDiamond;
		}

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			this.signLoginDay++;
		}

		@Override
		public Map<String, Object> snapshotState() {
			List<Integer> shopSorted = new ArrayList<>(claimedShopPass1);
			Collections.sort(shopSorted);
			List<Integer> signSorted = new ArrayList<>(claimedSignFreeDays);
			Collections.sort(signSorted);
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("shopPass1Claimed", shopSorted);
			snap.put("signFreeClaimedDays", signSorted);
			snap.put("diamond", diamond);
			return snap;
		}
	}

	private static final class FundPassStatefulRunner extends PlayerStatefulTestBase<FundPassShadowModel> {

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return SHOP_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(SHOP_MODULE_ID, ShopHandler::new);
			InProcessAcceptanceKit.ensureHandlerRegistered(ACTIVITY_MODULE_ID, ActivityHandler::new);
			initializeFundPassSandbox(ctx, 10);
			ctx.registerStrictTargetModule(ShopModule.class);
			ctx.registerStrictTargetModule(ActivityModule.class);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected FundPassShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new FundPassShadowModel(readAsset(ctx, Asset.diamond.ID));
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				List<Integer> shopClaimed = new ArrayList<>(
						p.getShopModule().getFundPassRewardsMap().getOrDefault(FREE_SHOP_PASS_ID, List.of()));
				Collections.sort(shopClaimed);
				FundPassSignActivity signAct = p.getActivityModule().get(SIGN_PASS_ACTIVITY_ID);
				List<Integer> signDays = new ArrayList<>();
				if (signAct != null) {
					for (FundPassSignActivityData d : signAct.getSignDataMap().values()) {
						if (d.Id >= SIGN_FREE_DAY1_ID && d.Id < SIGN_FREE_DAY1_ID + 30 && d.reward) {
							signDays.add(d.day);
						}
					}
				}
				Collections.sort(signDays);
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("shopPass1Claimed", shopClaimed);
				snap.put("signFreeClaimedDays", signDays);
				snap.put("diamond", p.getCurrencyModule().getCount(Asset.diamond.ID));
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, FundPassShadowModel> registry) {
			// 动作 1：领取常驻免费通行证 1..10 级奖励（单领或两项批领）
			registry.registerBusiness("ClaimShopPassReward", 2.0, (rng, model) -> {
				int rewardId = rng.nextInt(10) + 1;
				return new StatefulAction<>() {
					@Override public String name() { return "ClaimShopPassReward"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "ClaimShopPassReward(id=" + rewardId + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.ShopFundPassRewardRequest_15000032,
								Map.of("id", List.of(rewardId)));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FundPassShadowModel m, ActionOutcome sutOutcome) {
						if (!m.claimedShopPass1.contains(rewardId)) {
							Assertions.assertTrue(sutOutcome.isSuccess(), "未领常驻通行证奖励应成功: " + sutOutcome);
							m.claimedShopPass1.add(rewardId);
							m.diamond += 10L;
						} else {
							Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), sutOutcome.getErrorCode());
						}
					}
				};
			});

			// 动作 2：领取 30 天活动登录通行证免费档位（day 1..5）
			registry.registerBusiness("ClaimSignPassFree", 2.0, (rng, model) -> {
				int day = rng.nextInt(5) + 1;
				int taskId = SIGN_FREE_DAY1_ID + day - 1;
				return new StatefulAction<>() {
					@Override public String name() { return "ClaimSignPassFree"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "ClaimSignPassFree(day=" + day + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.FundPassSignReceiveRequest_11000305,
								Map.of("activityId", SIGN_PASS_ACTIVITY_ID, "id", taskId));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FundPassShadowModel m, ActionOutcome sutOutcome) {
						boolean canClaim = day <= m.signLoginDay && !m.claimedSignFreeDays.contains(day);
						if (canClaim) {
							Assertions.assertTrue(sutOutcome.isSuccess(), "已达标活动通行证天奖励应成功: " + sutOutcome);
							m.claimedSignFreeDays.add(day);
						} else {
							Assertions.assertFalse(sutOutcome.isSuccess(), "未达标或已领活动通行证天奖励不得成功");
						}
					}
				};
			});

			// 动作 3：恶意探测（重复键批领 / 跨表领活动通行证 / 领未购付费档）验证零脏写
			registry.registerBusiness("FundPassExploitProbe", 1.2, (rng, model) -> {
				int mode = rng.nextInt(3);
				int candidateId = rng.nextInt(10) + 1;
				return new StatefulAction<>() {
					@Override public String name() { return "FundPassExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "FundPassExploitProbe#" + mode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return switch (mode) {
						case 0 -> ctx.invokeProto(PbProtocol.ShopFundPassRewardRequest_15000032,
								Map.of("id", List.of(candidateId, candidateId)));
						case 1 -> ctx.invokeProto(PbProtocol.ShopFundPassRewardRequest_15000032,
								Map.of("id", List.of(SIGN_FREE_DAY1_ID)));
						default -> ctx.invokeProto(PbProtocol.FundPassSignReceiveRequest_11000305,
								Map.of("activityId", SIGN_PASS_ACTIVITY_ID, "id", SIGN_PAID30_DAY1_ID));
						};
					}

					@Override
					public void applyToModelAndVerifyOutcome(FundPassShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertFalse(sutOutcome.isSuccess(), "恶意通行证载荷被放行: mode=" + mode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, FundPassShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-FUNDPASS-01", "商店与活动及货币模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getShopModule().checkModuleInvariants();
					p.getActivityModule().checkModuleInvariants();
					p.getCurrencyModule().checkModuleInvariants();
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record SignSlotView(int id, int day, boolean unlock, boolean finish, boolean reward) {
	}

	public record FundPassAndInventoryView(
			Map<Integer, List<Integer>> shopFundPasses,
			Map<Integer, SignSlotView> signSlots,
			InventoryClientView inventory) {
	}

	private static void initializeFundPassSandbox(PlayerStatefulContext ctx, int fundPassLevel) {
		ctx.runInMailbox(p -> {
			p.getData().setLevel(60);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 60);
			p.getFuncModule().unlockFunc(InitialUI.Passport);
			p.getFuncModule().unlockFunc(InitialUI.Shop);
			p.getShopModule().resetForTest();
			p.getPlayerModule().getExpLevelMap().setValue(Asset.FundPass.ID, fundPassLevel);
			// 确保 30 天活动登录通行证(ID=1600)已启动且重置为第 1 天
			String sid = p.getServerId();
			if (sid == null || sid.isEmpty()) {
				sid = "sandbox_s1";
				p.getData().setServerId(sid);
			}
			p.getActivityModule().getPlayerActivityManager().setServerId(sid);
			VirtualServerView openView = new VirtualServerView(sid, "SandboxS1", 1, 1000, 1, DateUtil.nowDateTime());
			ServerHelper.setTestServerOpenMap(Map.of(sid, openView));
			p.getActivityModule().open(SIGN_PASS_ACTIVITY_ID, false);
		});
	}

	private static HostProtocolAndViewAdapter<FundPassAndInventoryView> createFundPassViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeFundPassView(allInfo, spi, ctx.getPlayerId()));
	}

	private static FundPassAndInventoryView extractAuthoritativeFundPassView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<FundPassAndInventoryView> spi,
			long playerId) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		TreeMap<Integer, List<Integer>> shopPasses = new TreeMap<>();
		for (FundPassInfo info : allInfo.getFundPassList()) {
			List<Integer> ids = new ArrayList<>(info.getRewardIdsList());
			Collections.sort(ids);
			shopPasses.put(info.getId(), Collections.unmodifiableList(ids));
		}
		ProtocolDispatchResult signRes = spi.sendProtocol(
				playerId, PbProtocol.FundPassSignAllRequest_11000303,
				FundPassSignAllRequest_11000303.newBuilder().setActivityId(SIGN_PASS_ACTIVITY_ID).build());
		Assertions.assertEquals(0, signRes.errorCode(), "采集活动通行证权威视图失败");
		FundPassSignAllResponse_11000304 signResp = (FundPassSignAllResponse_11000304) signRes.response();
		TreeMap<Integer, SignSlotView> slots = new TreeMap<>();
		for (FundPassSignInfo s : signResp.getInfoList()) {
			slots.put(s.getId(), new SignSlotView(
					s.getId(), s.getDay(), s.getUnlock() == 1, s.getFinish() == 1, s.getReward() == 1));
		}
		return new FundPassAndInventoryView(
				Collections.unmodifiableMap(shopPasses),
				Collections.unmodifiableMap(slots),
				inventory);
	}

	private static FundPassAndInventoryView foldFundPassDispatch(
			FundPassAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		TreeMap<Integer, List<Integer>> shopPasses = new TreeMap<>();
		before.shopFundPasses().forEach((k, v) -> shopPasses.put(k, new ArrayList<>(v)));
		TreeMap<Integer, SignSlotView> slots = new TreeMap<>(before.signSlots());

		List<RewardInfo> responseRewards = List.of();
		if (result.errorCode() == 0 && result.response() != null) {
			if (result.response() instanceof ShopFundPassRewardResponse_15000033 shopResp
					&& request instanceof ShopFundPassRewardRequest_15000032 shopReq) {
				responseRewards = shopResp.getRewardsList();
				List<Integer> list = shopPasses.computeIfAbsent(FREE_SHOP_PASS_ID, k -> new ArrayList<>());
				for (int rewardId : shopReq.getIdList()) {
					if (!list.contains(rewardId)) {
						list.add(rewardId);
					}
				}
				Collections.sort(list);
			} else if (result.response() instanceof FundPassSignReceiveResponse_11000306 signResp
					&& request instanceof FundPassSignReceiveRequest_11000305 signReq) {
				responseRewards = signResp.getRewardsList();
				SignSlotView oldSlot = slots.get(signReq.getId());
				if (oldSlot != null) {
					slots.put(signReq.getId(), new SignSlotView(
							oldSlot.id(), oldSlot.day(), oldSlot.unlock(), oldSlot.finish(), true));
				}
			}
		}

		TreeMap<Integer, List<Integer>> frozenShopPasses = new TreeMap<>();
		shopPasses.forEach((k, v) -> frozenShopPasses.put(k, Collections.unmodifiableList(v)));
		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, responseRewards);
		return new FundPassAndInventoryView(
				Collections.unmodifiableMap(frozenShopPasses),
				Collections.unmodifiableMap(slots),
				nextInv);
	}

	private static ExploitLedgerSnapshot sampleFundPassLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.playerEnergy.ID, p.getCurrencyModule().getCount(Asset.playerEnergy.ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<FundPassAndInventoryView> spi,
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
					PbProtocol.ShopItemListRequest_15000001,
					ShopItemListRequest_15000001.newBuilder().setShopId(1).build());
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
