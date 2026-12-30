package cn.game.games.net.game.module.activity;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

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
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.GameActivity;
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
import cn.game.games.net.common.module.activity.DefaultActivityScopeResolver;
import cn.game.games.net.cross.activity.CrossActivityBase;
import cn.game.games.net.cross.activity.CrossGlobalActivityManager;
import cn.game.games.net.cross.activity.DefaultCrossActivityStore;
import cn.game.games.net.cross.activity.InMemoryCrossActivityStore;
import cn.game.games.net.cross.activity.RedisCrossActivityDirectory;
import cn.game.games.net.cross.activity.impl.CrossGuildWarActivity;
import cn.game.games.net.cross.activity.impl.CrossMineActivity;
import cn.game.games.net.cross.activity.impl.CrossWorldBossActivity;
import cn.game.games.net.cross.activity.service.CrossActivityService;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.init.GameIdManagerInitializer;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.module.activity.impl.player.ActivityWestLucky;
import cn.game.games.net.game.module.activity.impl.player.CrossGuildWarPlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.CrossWorldBossPlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.DayGiftActivity;
import cn.game.games.net.game.module.activity.impl.player.SevenDayCarnivalActivity;
import cn.game.games.net.game.module.activity.impl.player.SevenDaysSignin;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.ActivityCrossWorldBossConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.ActivityCrossGuildWarManager;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityCrossWorldBossManager;
import cn.game.protocol.generated.manager.ActivityLeiChongManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.ActivityMeiRiTeHuiManager;
import cn.game.protocol.generated.manager.ActivityServerOpenRankManager;
import cn.game.protocol.generated.manager.ActivityWestLuckyPackManager;
import cn.game.protocol.generated.manager.ActivityWestLuckyProgressManager;
import cn.game.protocol.generated.manager.ActivityWestLuckyTurntableManager;
import cn.game.protocol.generated.manager.FirstChargeManager;
import cn.game.protocol.generated.manager.FundPassManager;
import cn.game.protocol.generated.manager.SevenDaysCarnivalManager;
import cn.game.protocol.generated.manager.SevenDaysSigninManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossGuildWarAttackRequest_11000503;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossGuildWarMemberRankRequest_1100050b;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossGuildWarRewardRequest_11000505;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineChallengeRequest_11000603;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossAttackRequest_11000403;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossBuyCountRequest_11000407;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossInfoRequest_11000401;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossInfoResponse_11000402;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossRewardRequest_11000405;
import cn.game.protocol.protobuf.ActivityMsg.ActivityDayGiftBuyRequest_11000102;
import cn.game.protocol.protobuf.ActivityMsg.ActivityFirstChargeBuyRequest_11000010;
import cn.game.protocol.protobuf.ActivityMsg.ActivityFirstChargeRewardRequest_11000012;
import cn.game.protocol.protobuf.ActivityMsg.ActivityRedPointRequest_11000003;
import cn.game.protocol.protobuf.ActivityMsg.ActivityServerOpenRankListRequest_11000203;
import cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysCarnivalRequest_11000020;
import cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysSigninInfoRequest_11000024;
import cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysSigninInfoResponse_11000025;
import cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysSigninRequest_11000026;
import cn.game.protocol.protobuf.ActivityMsg.ActivityState;
import cn.game.protocol.protobuf.ActivityMsg.ActivityTaskRewardRequest_11000041;
import cn.game.protocol.protobuf.ActivityMsg.ActivityWestLuckyBuyRequest_11000095;
import cn.game.protocol.protobuf.ActivityMsg.ActivityWestLuckyCountRewardRequest_11000097;
import cn.game.protocol.protobuf.ActivityMsg.ActivityWestLuckyDrawRequest_11000093;
import cn.game.protocol.protobuf.ActivityMsg.ActivityWestLuckyInfoRequest_11000091;
import cn.game.protocol.protobuf.ActivityMsg.FundPassSignBuyRequest_11000301;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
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
 * 活动与跨服活动模块（0x11 / {@link ActivityModule} / {@link ActivityHandler} /
 * {@link CrossActivityService} / {@link CrossWorldBossActivity} / {@link CrossGuildWarActivity} / {@link CrossMineActivity}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class ActivityQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(ActivityQualityCageTest.class);

	private static final int ACTIVITY_MODULE_ID = 0x11;
	private static final String TEST_SERVER_ID = "activity_cage_s1";
	private static final long SANDBOX_BASE_ID = 900_000_099_000L;

	private static final int ACT_FIRST_CHARGE = 10;
	private static final int ACT_SEVEN_CARNIVAL = 11;
	private static final int ACT_SEVEN_SIGNIN = 12;
	private static final int ACT_DOUBLE_FIRST = 13;
	private static final int ACT_QINGSHEN = 25;
	private static final int ACT_MONTH_SIGNIN = 26;
	private static final int ACT_WEST_LUCKY_ITEM = 32;
	private static final int ACT_DAY_GIFT = 38;
	private static final int ACT_CROSS_BOSS = 51;
	private static final int ACT_CROSS_GUILD_WAR = 52;
	private static final int ACT_CROSS_MINE = 53;
	private static final int ACT_WEST_LUCKY_PROGRESS = 1001;
	private static final int ACT_FUND_PASS_SIGN = 1600;

	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 26, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;

	private static String suiteOriginalRunModeProp;
	private static RunMode suiteOriginalRunMode;
	private static String suiteOriginalDisableIosPayVersion;

	private String originalServerRunModeProp;
	private String originalGlobalGuardProp;
	private String originalReadGuardProp;
	private String originalRequestGuardProp;
	private RunMode originalRunMode;
	private long originalTimeOffsetMillis;
	private String originalServerId;
	private InMemoryCrossActivityStore memStore;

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
		GameIdManagerInitializer.initialize();
		ActivityManager.instance().load();
		SevenDaysSigninManager.instance().load();
		SevenDaysCarnivalManager.instance().load();
		FirstChargeManager.instance().load();
		ActivityWestLuckyProgressManager.instance().load();
		ActivityWestLuckyTurntableManager.instance().load();
		ActivityWestLuckyPackManager.instance().load();
		ActivityMeiRiTeHuiManager.instance().load();
		ActivityLeiChongManager.instance().load();
		ActivityServerOpenRankManager.instance().load();
		FundPassManager.instance().load();
		ActivityCrossWorldBossManager.instance().load();
		ActivityCrossGuildWarManager.instance().load();
		ActivityCrossMineManager.instance().load();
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
		originalServerId = ServerContext.getInstance().getServerId();

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.clearProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		System.clearProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
		Rnd.resetControlledRandom();
		setVirtualClock(BASE_CLOCK_MILLIS);

		ServerContext.getInstance().setServerId(TEST_SERVER_ID);
		VirtualServerView view = new VirtualServerView();
		view.ID = TEST_SERVER_ID;
		view.name = "ActivityCageS1";
		view.seq = 1;
		view.openTime = DateUtil.nowDateTime().minusDays(2);
		ServerHelper.setTestServerOpenMap(Map.of(TEST_SERVER_ID, view));

		memStore = new InMemoryCrossActivityStore();
		CrossActivityService.getInstance().setStore(memStore);
		CrossActivityService.getInstance().init();
		CrossGlobalActivityManager.getInstance().clear();
		RedisCrossActivityDirectory.getInstance().clearLocalMemory();
		CrossWorldBossActivity.resetMailSender();
		ActivityStateManager.getInstance().removeState(ACT_CROSS_BOSS);
		ActivityStateManager.getInstance().removeState(ACT_CROSS_GUILD_WAR);
		ActivityStateManager.getInstance().removeState(ACT_CROSS_MINE);
	}

	@AfterEach
	public void tearDown() {
		ActivityStateManager.getInstance().removeState(ACT_CROSS_BOSS);
		ActivityStateManager.getInstance().removeState(ACT_CROSS_GUILD_WAR);
		ActivityStateManager.getInstance().removeState(ACT_CROSS_MINE);
		CrossWorldBossActivity.resetMailSender();
		CrossGlobalActivityManager.getInstance().clear();
		RedisCrossActivityDirectory.getInstance().clearLocalMemory();
		if (memStore != null) {
			memStore.clear();
		}
		CrossActivityService.getInstance().setStore(new DefaultCrossActivityStore());
		ServerHelper.setTestServerOpenMap(null);
		if (originalServerId != null) {
			ServerContext.getInstance().setServerId(originalServerId);
		}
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("activity cage cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("活动铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. 活动模块内生不变量三大触发点正反例校准 ====================

	@Test
	public void testActivityModuleInvariantsTriTrigger() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123091L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			ctx.runInMailbox(p -> {
				openActivityForTest(p, ACT_MONTH_SIGNIN);
				openActivityForTest(p, ACT_WEST_LUCKY_PROGRESS);
				openActivityForTest(p, ACT_CROSS_BOSS);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);
			GameBaseHandler handler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(ACTIVITY_MODULE_ID);
			Assertions.assertNotNull(handler);

			// 正例：合法活动状态在三触发点与冷重载后零违背
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 1：SevenDaysSignin 重复额外奖励记录
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "duplicate SevenDaysSignin extra reward",
					p -> {
						SevenDaysSignin signin = p.getActivityModule().get(ACT_MONTH_SIGNIN);
						signin.getRewardExtra().add(10);
						signin.getRewardExtra().add(10);
					},
					p -> {
						SevenDaysSignin signin = p.getActivityModule().get(ACT_MONTH_SIGNIN);
						signin.getRewardExtra().clear();
					});

			// 反例 2：ActivityWestLucky 重复进度索引
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "duplicate ActivityWestLucky progress index",
					p -> {
						ActivityWestLucky lucky = p.getActivityModule().get(ACT_WEST_LUCKY_PROGRESS);
						lucky.getRewardIndexList().add(0);
						lucky.getRewardIndexList().add(0);
					},
					p -> {
						ActivityWestLucky lucky = p.getActivityModule().get(ACT_WEST_LUCKY_PROGRESS);
						lucky.getRewardIndexList().clear();
					});

			// 反例 3：CrossWorldBossPlayerActivity 负数次数
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "negative CrossWorldBoss dailyUsedCount",
					p -> {
						CrossWorldBossPlayerActivity bossAct = p.getActivityModule().get(ACT_CROSS_BOSS);
						bossAct.setDailyUsedCount(-1);
					},
					p -> {
						CrossWorldBossPlayerActivity bossAct = p.getActivityModule().get(ACT_CROSS_BOSS);
						bossAct.setDailyUsedCount(0);
					});
		}
	}

	// ==================== 2. 三态客户端视图全等预言机 + D7 离线过期活动冷重载不崩 ====================

	@Test
	public void testClientViewTriStateEquivalenceAndColdReload() {
		long playerId = SANDBOX_BASE_ID + 2L;
		long bossUid = 880990051L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123092L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			String scopeKey = resolveScopeKey(ACT_CROSS_BOSS, TEST_SERVER_ID);
			registerCrossWorldBoss(bossUid, scopeKey);

			ctx.runInMailbox(p -> {
				p.getActivityModule().open(ACT_SEVEN_SIGNIN, false);
				openActivityForTest(p, ACT_SEVEN_CARNIVAL);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<ActivityAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, ActivityQualityCageTest::foldActivityDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			ProtocolDispatchResult signinRes = oracle.dispatchAndVerify(
					PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_SEVEN_SIGNIN).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, signinRes.errorCode());

			ProtocolDispatchResult bossAtkRes = oracle.dispatchAndVerify(
					PbProtocol.ActivityCrossWorldBossAttackRequest_11000403,
					ActivityCrossWorldBossAttackRequest_11000403.newBuilder()
							.setActivityId(ACT_CROSS_BOSS).setDamage(500_000L).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, bossAtkRes.errorCode());

			TriStateComparisonReport<ActivityAndInventoryView> report = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(1, report.viewC().sevenSigninDay());
			Assertions.assertEquals(500_000L, report.viewC().bossMyDamage());

			// D7 回归：离线期间 SevenDayCarnival / ActivityWestLucky 过期后，执行 CBOR 冷重载不得因 player==null 抛 NPE
			ctx.runInMailbox(p -> p.getActivityModule().open(ACT_WEST_LUCKY_ITEM, false));
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + 10L * 24L * 3600L * 1000L);
			Assertions.assertDoesNotThrow(ctx::flushAndColdReload,
					"D7: 离线期间定时个人活动到期后执行 CBOR 冷重载 initFromDbAfter 绝不可因 transient player==null 抛 NPE");
		}
	}

	// ==================== 3. 本地个人活动（0x11）全量黑帽红队实弹攻击（D1–D6, D8–D10） ====================

	@Test
	public void testLocalActivityRedTeamExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123093L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			ctx.runInMailbox(p -> {
				PlayerHelper.addResources(p, Asset.diamond.ID, 100_000, OpType.None);
				PlayerHelper.addResources(p, 209001, 100, OpType.None);
				p.getActivityModule().open(ACT_FIRST_CHARGE, false);
				openActivityForTest(p, ACT_SEVEN_CARNIVAL);
				p.getActivityModule().open(ACT_SEVEN_SIGNIN, false);
				openActivityForTest(p, ACT_DOUBLE_FIRST);
				openActivityForTest(p, ACT_QINGSHEN);
				openActivityForTest(p, ACT_MONTH_SIGNIN);
				openActivityForTest(p, ACT_WEST_LUCKY_ITEM);
				p.getActivityModule().open(ACT_DAY_GIFT, false);
				openActivityForTest(p, ACT_WEST_LUCKY_PROGRESS);
				openActivityForTest(p, ACT_FUND_PASS_SIGN);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);

			// D1: 七日签到额外奖励 — 跨活动 extRewardId=10 注入、0天提前领、负数 extRewardId=-1、重复领、第31天 NPE
			ProtocolDispatchResult crossExtRes = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_SEVEN_SIGNIN).setExtRewardId(10).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, crossExtRes.errorCode(),
					"D1: 7日签到(12)绝不允许领取30日签到(26)的额外奖励 extRewardId=10");

			ProtocolDispatchResult zeroDayExtRes = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_MONTH_SIGNIN).setExtRewardId(10).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, zeroDayExtRes.errorCode(),
					"D1: 签到0天绝不允许提前领取第3天额外奖励 extRewardId=10");

			ProtocolDispatchResult negExtRes = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_MONTH_SIGNIN).setExtRewardId(-1).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, negExtRes.errorCode(),
					"D1: 负数 extRewardId=-1 必须拒绝，绝不可滑入日常签到分支");

			ctx.runInMailbox(p -> {
				SevenDaysSignin month = p.getActivityModule().get(ACT_MONTH_SIGNIN);
				setField(month, "day", 3);
			});
			ProtocolDispatchResult firstExt = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_MONTH_SIGNIN).setExtRewardId(10).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, firstExt.errorCode(), "达标后首次领取额外奖励应成功");
			ProtocolDispatchResult repeatExt = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_MONTH_SIGNIN).setExtRewardId(10).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.ID, repeatExt.errorCode(),
					"D1: 重复领取同一 extRewardId 必须返回 repeat_request 拦截");

			ctx.runInMailbox(p -> {
				SevenDaysSignin month = p.getActivityModule().get(ACT_MONTH_SIGNIN);
				setField(month, "day", 30);
				setField(month, "isSignin", false);
			});
			ProtocolDispatchResult day31Res = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_MONTH_SIGNIN).setExtRewardId(0).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, day31Res.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, day31Res.errorCode(),
					"D1: 签到满期后继续签到不得因 config==null 抛出 NPE (unknown)");

			// D2: 11000041 跨活动任务领奖绕过 SevenDaysSignin / DoubleFirstCharge
			ProtocolDispatchResult bypassSignin = spi.sendProtocol(playerId, PbProtocol.ActivityTaskRewardRequest_11000041,
					ActivityTaskRewardRequest_11000041.newBuilder()
							.setActivityId(ACT_SEVEN_SIGNIN).addTaskIds(1).addTaskIds(2).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, bypassSignin.errorCode(),
					"D2: 11000041 绝不可绕过 SevenDaysSignin 每日签到限制");
			ProtocolDispatchResult bypassDoubleFirst = spi.sendProtocol(playerId, PbProtocol.ActivityTaskRewardRequest_11000041,
					ActivityTaskRewardRequest_11000041.newBuilder()
							.setActivityId(ACT_DOUBLE_FIRST).addTaskIds(1).addTaskIds(2).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, bypassDoubleFirst.errorCode(),
					"D2: 11000041 绝不可绕过 DoubleFirstCharge 刷空奖励");

			// D3: westLuckyCountReward 重复索引 [0,0,0]、空列表、越界 [-1]、ID=32 缺失 Progress 配表 NPE
			ctx.runInMailbox(p -> {
				ActivityWestLucky lucky = p.getActivityModule().get(ACT_WEST_LUCKY_PROGRESS);
				setField(lucky, "totalNum", 10);
			});
			long itemBeforeDup = ctx.callInMailbox(p -> p.getGoodsModule(203002).getCount(203002));
			ProtocolDispatchResult dupIndexRes = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
					ActivityWestLuckyCountRewardRequest_11000097.newBuilder()
							.setActivityId(ACT_WEST_LUCKY_PROGRESS)
							.addRewardIndex(0).addRewardIndex(0).addRewardIndex(0).build());
			long itemAfterDup = ctx.callInMailbox(p -> p.getGoodsModule(203002).getCount(203002));
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, dupIndexRes.errorCode(),
					"D3: westLuckyCountReward 重复索引 [0,0,0] 必须被拒绝");
			Assertions.assertEquals(itemBeforeDup, itemAfterDup, "D3: 拒绝重复索引请求时绝不可发放任何奖励");

			ProtocolDispatchResult emptyIndexRes = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
					ActivityWestLuckyCountRewardRequest_11000097.newBuilder().setActivityId(ACT_WEST_LUCKY_PROGRESS).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, emptyIndexRes.errorCode(), "D3: 空 rewardIndexList 必须拒绝");

			ProtocolDispatchResult oobIndexRes = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
					ActivityWestLuckyCountRewardRequest_11000097.newBuilder()
							.setActivityId(ACT_WEST_LUCKY_PROGRESS).addRewardIndex(-1).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, oobIndexRes.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, oobIndexRes.errorCode(), "D3: 负索引不得抛 AIOOBE");

			ProtocolDispatchResult missingCfgCountRes = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
					ActivityWestLuckyCountRewardRequest_11000097.newBuilder()
							.setActivityId(ACT_WEST_LUCKY_ITEM).addRewardIndex(0).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, missingCfgCountRes.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, missingCfgCountRes.errorCode(),
					"D3: ID=32 无 Progress 配表时不得抛 NPE");

			ProtocolDispatchResult redPointLucky32 = spi.sendProtocol(playerId, PbProtocol.ActivityRedPointRequest_11000003,
					ActivityRedPointRequest_11000003.newBuilder().addIds(ACT_WEST_LUCKY_ITEM).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, redPointLucky32.errorCode(),
					"D3: 查询 ID=32 红点不得因 Progress 配表缺失抛 NPE");

			// D4: westLuckyDraw 十连抽误用 arrayMultiple 将 itemId 209001 乘以 10 -> 2090010 崩溃
			int savedLuckyDayLimit = cn.game.protocol.generated.config.GlobalConst.ActivityWestLuckyDayCount;
			cn.game.protocol.generated.config.GlobalConst.ActivityWestLuckyDayCount = 20;
			try {
				long ticketBefore = ctx.callInMailbox(p -> p.getItemModule().getCount(209001));
				ProtocolDispatchResult draw10Res = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyDrawRequest_11000093,
						ActivityWestLuckyDrawRequest_11000093.newBuilder()
								.setActivityId(ACT_WEST_LUCKY_ITEM).setDrawNum(10).build());
				long ticketAfter = ctx.callInMailbox(p -> p.getItemModule().getCount(209001));
				Assertions.assertEquals(ErrorMsgEnum.ok.ID, draw10Res.errorCode(),
						"D4: 转盘十连抽应正确使用 arrayMultiple3 扣除 10 张 209001 抽奖券而不是 2090010");
				Assertions.assertEquals(ticketBefore - 10L, ticketAfter, "D4: 十连抽必须精确扣除 10 张 209001");
			} finally {
				cn.game.protocol.generated.config.GlobalConst.ActivityWestLuckyDayCount = savedLuckyDayLimit;
			}

			// D5: ActivityQingShen 单行配表越界 + 不存在 taskId NPE + 空 taskIds
			ProtocolDispatchResult qingShenBadTask = spi.sendProtocol(playerId, PbProtocol.ActivityTaskRewardRequest_11000041,
					ActivityTaskRewardRequest_11000041.newBuilder()
							.setActivityId(ACT_QINGSHEN).addTaskIds(9999999).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, qingShenBadTask.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, qingShenBadTask.errorCode(),
					"D5: 不存在 taskId 不得在 canReceive 抛出 NPE");

			ProtocolDispatchResult qingShenEmpty = spi.sendProtocol(playerId, PbProtocol.ActivityTaskRewardRequest_11000041,
					ActivityTaskRewardRequest_11000041.newBuilder().setActivityId(ACT_QINGSHEN).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, qingShenEmpty.errorCode(), "D5: 空 taskIds 必须拒绝");

			// D6: FirstCharge 跨活动 chargeId + WestLuckyBuy 跨期 packId + DayGiftBuy 非法 giftId + packageBuy 防重 + FundPassSignBuy 非法 tierId
			ProtocolDispatchResult fcInvalidId = spi.sendProtocol(playerId, PbProtocol.ActivityFirstChargeRewardRequest_11000012,
					ActivityFirstChargeRewardRequest_11000012.newBuilder().setId(ACT_FIRST_CHARGE).setChargeId(999999).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, fcInvalidId.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, fcInvalidId.errorCode(), "D6: FirstCharge 非法 chargeId 不得抛 NPE");

			ProtocolDispatchResult fcCrossAct = spi.sendProtocol(playerId, PbProtocol.ActivityFirstChargeBuyRequest_11000010,
					ActivityFirstChargeBuyRequest_11000010.newBuilder().setId(ACT_FIRST_CHARGE).setChargeId(19).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, fcCrossAct.errorCode(),
					"D6: FirstCharge(10) 不得购买其他活动(20)的 chargeId=19");

			ProtocolDispatchResult wlCrossPeriod = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyBuyRequest_11000095,
					ActivityWestLuckyBuyRequest_11000095.newBuilder().setActivityId(ACT_WEST_LUCKY_ITEM).setId(2001).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, wlCrossPeriod.errorCode(),
					"D6: WestLucky(32) 不得跨期购买 NumberPeriods=35 的礼包 id=2001");

			ProtocolDispatchResult dgInvalid = spi.sendProtocol(playerId, PbProtocol.ActivityDayGiftBuyRequest_11000102,
					ActivityDayGiftBuyRequest_11000102.newBuilder().setId(ACT_DAY_GIFT).setGiftId(99999).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, dgInvalid.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, dgInvalid.errorCode(), "D6: DayGiftBuy 非法 giftId 不得抛 NPE");

			ctx.runInMailbox(p -> {
				DayGiftActivity dg = p.getActivityModule().get(ACT_DAY_GIFT);
				dg.buy(2);
				long diamondBeforePkg = p.getCurrencyModule().getCount(Asset.diamond.ID);
				dg.packageBuy();
				long diamondAfterPkg = p.getCurrencyModule().getCount(Asset.diamond.ID);
				Assertions.assertEquals(diamondBeforePkg + 20L, diamondAfterPkg,
						"D6: DayGiftActivity.packageBuy 必须跳过已购买的 giftId=2，严禁双倍发奖");
			});

			ProtocolDispatchResult fpWrongTier = spi.sendProtocol(playerId, PbProtocol.FundPassSignBuyRequest_11000301,
					FundPassSignBuyRequest_11000301.newBuilder().setActivityId(ACT_FUND_PASS_SIGN).setId(2).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, fpWrongTier.errorCode(),
					"D6: FundPassSignBuy 不得放行非签到通行证档位 id=2");

			// D8: 跨活动类型强转 ClassCastException 防御
			ProtocolDispatchResult castSignin = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninInfoRequest_11000024,
					ActivitySevenDaysSigninInfoRequest_11000024.newBuilder().setId(ACT_FIRST_CHARGE).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, castSignin.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, castSignin.errorCode(),
					"D8: 传入非 SevenDaysSignin 活动 ID 不得抛 ClassCastException");

			ProtocolDispatchResult castLucky = spi.sendProtocol(playerId, PbProtocol.ActivityWestLuckyInfoRequest_11000091,
					ActivityWestLuckyInfoRequest_11000091.newBuilder().setActivityId(ACT_FIRST_CHARGE).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, castLucky.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, castLucky.errorCode(),
					"D8: 传入非 ActivityWestLucky 活动 ID 不得抛 ClassCastException");

			// D9: serverOpenRankList 非法 type=999 NPE 与分页整型溢出
			ProtocolDispatchResult badRankType = spi.sendProtocol(playerId, PbProtocol.ActivityServerOpenRankListRequest_11000203,
					ActivityServerOpenRankListRequest_11000203.newBuilder().setType(999).setPage(1).setPageSize(10).build());
			Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, badRankType.errorCode());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, badRankType.errorCode(),
					"D9: serverOpenRankList 非法 type=999 不得抛 NPE");

			ProtocolDispatchResult overflowRankPage = spi.sendProtocol(playerId, PbProtocol.ActivityServerOpenRankListRequest_11000203,
					ActivityServerOpenRankListRequest_11000203.newBuilder()
							.setType(RankType.TotalServerOpenActivity.ID)
							.setPage(Integer.MAX_VALUE).setPageSize(100).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID, overflowRankPage.errorCode(),
					"D9: serverOpenRankList 分页整型溢出必须拒绝");

			// D10: SevenDayCarnivalActivity 第 8 天查询不得抛 NPE
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + 8L * 24L * 3600L * 1000L);
			ctx.runInMailbox(p -> {
				SevenDayCarnivalActivity carnival = p.getActivityModule().get(ACT_SEVEN_CARNIVAL);
				if (carnival != null) {
					carnival.newDay();
				}
			});
			ProtocolDispatchResult carnivalDay8 = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysCarnivalRequest_11000020,
					ActivitySevenDaysCarnivalRequest_11000020.newBuilder().setId(ACT_SEVEN_CARNIVAL).build());
			Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, carnivalDay8.errorCode(),
					"D10: SevenDayCarnival 第 8 天构建展示信息不得抛 NPE");
		}
	}

	// ==================== 4. 跨服活动全链路红队实弹攻击（D11–D18） ====================

	@Test
	public void testCrossActivityRedTeamExploits() throws Exception {
		long playerId = SANDBOX_BASE_ID + 4L;
		long bossUid = 880991051L;
		long warUid = 880991052L;
		long mineUid = 880991053L;

		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123094L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			ctx.runInMailbox(p -> setTestGuildId(p, 77001L));

			String bossScope = resolveScopeKey(ACT_CROSS_BOSS, TEST_SERVER_ID);
			String warScope = resolveScopeKey(ACT_CROSS_GUILD_WAR, TEST_SERVER_ID);
			String mineScope = resolveScopeKey(ACT_CROSS_MINE, TEST_SERVER_ID);

			CrossWorldBossActivity bossAct = registerCrossWorldBoss(bossUid, bossScope);
			CrossGuildWarActivity warAct = registerCrossGuildWar(warUid, warScope);
			CrossMineActivity mineAct = registerCrossMine(mineUid, mineScope);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);

			// D11: 跨服宗门争霸 & 世界Boss 路由闪断/本地清空后重领里程碑 — Cross 权威必须拒绝 repeat_request
			ProtocolDispatchResult warAtk = spi.sendProtocol(playerId, PbProtocol.ActivityCrossGuildWarAttackRequest_11000503,
					ActivityCrossGuildWarAttackRequest_11000503.newBuilder()
							.setActivityId(ACT_CROSS_GUILD_WAR).setStrongholdId(1).setScore(5000L).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, warAtk.errorCode());

			ProtocolDispatchResult warClaim1 = spi.sendProtocol(playerId, PbProtocol.ActivityCrossGuildWarRewardRequest_11000505,
					ActivityCrossGuildWarRewardRequest_11000505.newBuilder()
							.setActivityId(ACT_CROSS_GUILD_WAR)
							.setRewardType(CrossGuildWarActivity.REWARD_TYPE_PERSONAL)
							.setMilestoneId(1).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, warClaim1.errorCode());

			ctx.runInMailbox(p -> {
				CrossGuildWarPlayerActivity pWar = p.getActivityModule().get(ACT_CROSS_GUILD_WAR);
				pWar.getClaimedPersonalMilestoneIds().clear();
			});
			ProtocolDispatchResult warClaimDup = spi.sendProtocol(playerId, PbProtocol.ActivityCrossGuildWarRewardRequest_11000505,
					ActivityCrossGuildWarRewardRequest_11000505.newBuilder()
							.setActivityId(ACT_CROSS_GUILD_WAR)
							.setRewardType(CrossGuildWarActivity.REWARD_TYPE_PERSONAL)
							.setMilestoneId(1).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.ID, warClaimDup.errorCode(),
					"D11: Game 本地清空已领记录后重放 11000505，Cross 权威必须返回 repeat_request 阻断双领");

			CrossActivityService.getInstance().runInActivityMailbox(bossUid, () -> {
				setField(bossAct, "currentHp", bossAct.getMaxHp() * 75L / 100L);
				return null;
			});
			ProtocolDispatchResult bossAtk = spi.sendProtocol(playerId, PbProtocol.ActivityCrossWorldBossAttackRequest_11000403,
					ActivityCrossWorldBossAttackRequest_11000403.newBuilder()
							.setActivityId(ACT_CROSS_BOSS).setDamage(10_000L).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, bossAtk.errorCode());
			ProtocolDispatchResult bossClaim1 = spi.sendProtocol(playerId, PbProtocol.ActivityCrossWorldBossRewardRequest_11000405,
					ActivityCrossWorldBossRewardRequest_11000405.newBuilder()
							.setActivityId(ACT_CROSS_BOSS)
							.setRewardType(CrossWorldBossActivity.REWARD_TYPE_MILESTONE)
							.setMilestoneId(1).build());
			Assertions.assertEquals(ErrorMsgEnum.ok.ID, bossClaim1.errorCode());
			ctx.runInMailbox(p -> {
				CrossWorldBossPlayerActivity pBoss = p.getActivityModule().get(ACT_CROSS_BOSS);
				pBoss.getClaimedMilestoneIds().clear();
			});
			ProtocolDispatchResult bossClaimDup = spi.sendProtocol(playerId, PbProtocol.ActivityCrossWorldBossRewardRequest_11000405,
					ActivityCrossWorldBossRewardRequest_11000405.newBuilder()
							.setActivityId(ACT_CROSS_BOSS)
							.setRewardType(CrossWorldBossActivity.REWARD_TYPE_MILESTONE)
							.setMilestoneId(1).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.ID, bossClaimDup.errorCode(),
					"D11: Game 本地清空后重放 11000405，CrossWorldBoss 权威必须返回 repeat_request 阻断双领");

			// D12: CrossGuildWar 伪造不存在 guildId 查询成员榜 — sortedGuildMembersCache 绝不可无界增长 DoS
			for (long fakeGuildId = 900_001L; fakeGuildId <= 900_080L; fakeGuildId++) {
				ProtocolDispatchResult fakeMemberRank = spi.sendProtocol(playerId, PbProtocol.ActivityCrossGuildWarMemberRankRequest_1100050b,
						ActivityCrossGuildWarMemberRankRequest_1100050b.newBuilder()
								.setActivityId(ACT_CROSS_GUILD_WAR)
								.setGuildId(fakeGuildId).setPage(1).setPageSize(10).build());
				Assertions.assertEquals(ErrorMsgEnum.ok.ID, fakeMemberRank.errorCode());
			}
			Field memberCacheField = CrossGuildWarActivity.class.getDeclaredField("sortedGuildMembersCache");
			memberCacheField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Map<Long, ?> memberCache = (Map<Long, ?>) memberCacheField.get(warAct);
			Assertions.assertFalse(memberCache.containsKey(900_001L),
					"D12: 不存在的 guildId 查询成员榜绝不可写入 sortedGuildMembersCache 造成 OOM DoS");
			Assertions.assertTrue(memberCache.size() <= 1, "D12: 成员榜缓存大小不得随伪造 guildId 线性膨胀: size=" + memberCache.size());

			// D13: CrossActivityService.ensureActivityLeader 死路由自愈不可被快速预检短路
			long deadUid = 880991999L;
			String deadScope = "group_dead_route";
			ActivityConfig bossCfg = ActivityManager.instance().get(ACT_CROSS_BOSS);
			RedisCrossActivityDirectory.getInstance().putActive(ACT_CROSS_BOSS, deadScope, deadUid);
			var idMgr = IdCache.getManager(DistributedObjectType.CROSS_ACTIVITY);
			if (idMgr != null) {
				idMgr.clearServerId(deadUid);
				idMgr.invalidateServerId(deadUid);
			}
			CrossActivityService.getInstance().ensureActivityLeader(bossCfg, deadScope, TEST_SERVER_ID);
			long healedUid = RedisCrossActivityDirectory.getInstance().getActiveUid(ACT_CROSS_BOSS, deadScope).orElse(0L);
			String healedRoute = idMgr != null ? idMgr.getServerId(healedUid) : null;
			Assertions.assertNotNull(healedRoute, "D13: 目录存在但 IdCache 路由丢失时，ensureActivityLeader 必须穿透预检完成路由自愈");
			Assertions.assertFalse(healedRoute.isEmpty(), "D13: 自愈后路由 serverId 不能为空");

			// D14 & D17: CrossWorldBoss 落盘失败后 periodicDirtySave 严禁误清脏标，且必须在线补偿发邮 Mail(44)
			AtomicBoolean failStoreOnce = new AtomicBoolean(true);
			AtomicInteger mailCount = new AtomicInteger(0);
			CrossWorldBossActivity.setMailSender((pid, mailId, goods, notify) -> mailCount.incrementAndGet());
			InMemoryCrossActivityStore flakyStore = new InMemoryCrossActivityStore() {
				@Override
				public void save(GameActivity activity) {
					if (failStoreOnce.get()) {
						// 模拟 DefaultCrossActivityStore.save 内部吞异常后的语义对比
						throw new IllegalStateException("模拟瞬时 DB 写异常");
					}
					super.save(activity);
				}

				@Override
				public void saveOrThrow(GameActivity activity) {
					if (failStoreOnce.get()) {
						throw new IllegalStateException("模拟瞬时 DB 强刷异常");
					}
					super.saveOrThrow(activity);
				}
			};
			CrossActivityService.getInstance().setStore(flakyStore);

			CrossActivityService.getInstance().runInActivityMailbox(mineUid, () -> {
				mineAct.markDirty();
				return null;
			});
			CrossActivityService.getInstance().periodicDirtySave();
			Assertions.assertTrue(mineAct.isDirty(), "D17: DB 保存失败时 periodicDirtySave 绝不可清除脏标导致丢档");

			CrossActivityService.getInstance().runInActivityMailbox(bossUid, () -> {
				bossAct.end();
				return null;
			});
			Assertions.assertFalse(bossAct.isRankSettled(), "首次落盘失败后 rankSettled 应回滚为 false");
			Assertions.assertEquals(0, mailCount.get(), "落盘失败不得提前发邮");
			CrossActivityService.getInstance().periodicDirtySave();
			Assertions.assertTrue(bossAct.isDirty(), "D14: CLOSE && !rankSettled 阶段 periodicDirtySave 绝不可清除脏标");

			failStoreOnce.set(false);
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + 31_000L);
			CrossActivityService.getInstance().periodicDirtySave();
			Assertions.assertTrue(bossAct.isRankSettled(), "D14: DB 恢复后 periodicDirtySave 必须在线补偿结算 CrossWorldBoss");
			Assertions.assertEquals(1, mailCount.get(), "D14: 补偿结算必须补发 Mail(44)");

			// D15: 跨服活动超过 endTime 后（未触发物理定时任务），写入口必须惰性收敛并返回 not_open
			CrossActivityService.getInstance().setStore(memStore);
			long nowMs = DateUtil.currentTimeMillis();
			long shortEndTime = nowMs + 60_000L;
			CrossActivityService.getInstance().runInActivityMailbox(warUid, () -> {
				setField(warAct, "endTime", shortEndTime);
				return null;
			});
			CrossActivityService.getInstance().runInActivityMailbox(mineUid, () -> {
				setField(mineAct, "endTime", shortEndTime);
				return null;
			});
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + 11L * 60_000L);
			ProtocolDispatchResult lateWarAtk = spi.sendProtocol(playerId, PbProtocol.ActivityCrossGuildWarAttackRequest_11000503,
					ActivityCrossGuildWarAttackRequest_11000503.newBuilder()
							.setActivityId(ACT_CROSS_GUILD_WAR).setStrongholdId(1).setScore(100L).build());
			Assertions.assertEquals(ErrorMsgEnum.not_open.ID, lateWarAtk.errorCode(),
					"D15: 虚拟时钟跨过 endTime 后，CrossGuildWar 写入口必须惰性收敛并返回 not_open");
			ProtocolDispatchResult lateMineChallenge = spi.sendProtocol(playerId, PbProtocol.ActivityCrossMineChallengeRequest_11000603,
					ActivityCrossMineChallengeRequest_11000603.newBuilder()
							.setActivityId(ACT_CROSS_MINE).setMineId(6).build());
			Assertions.assertEquals(ErrorMsgEnum.not_open.ID, lateMineChallenge.errorCode(),
					"D15: 虚拟时钟跨过 endTime 后，CrossMine 挑战入口必须惰性收敛并返回 not_open");

			// D16: 多周期冷重启僵尸复活 — 旧期实体 destroyTime 已过，loadActivitiesFromDb 绝不可将其挂载为活跃实例
			long zombieUid = 880991888L;
			String zombieScope = "group_zombie";
			CrossWorldBossActivity zombieAct = new CrossWorldBossActivity();
			zombieAct.setUid(zombieUid);
			zombieAct.setServerId(TEST_SERVER_ID);
			zombieAct.setScopeKey(zombieScope);
			zombieAct.init(ACT_CROSS_BOSS, null, true);
			setField(zombieAct, "endTime", DateUtil.currentTimeMillis() - 120_000L);
			setField(zombieAct, "destroyTime", DateUtil.currentTimeMillis() - 60_000L);
			GameActivity zombieRow = new GameActivity();
			zombieRow.setId(zombieUid);
			zombieRow.setServerId(zombieScope);
			zombieRow.setConfigId(ACT_CROSS_BOSS);
			zombieRow.setState((byte) ActivityState.CLOSE_VALUE);
			zombieRow.setCreateTime(DateUtil.currentTimeMillis() - 300_000L);
			zombieRow.setParams(zombieAct.toSaveString());
			memStore.save(zombieRow);
			CrossActivityService.getInstance().loadActivitiesFromDb(List.of(zombieRow));
			Assertions.assertNull(CrossGlobalActivityManager.getInstance().getActivity(zombieUid),
					"D16: 已过自身 destroyTime 的历史跨服实体绝不可在 loadActivitiesFromDb 中复活挂载");
			Assertions.assertTrue(RedisCrossActivityDirectory.getInstance().getActiveUid(ACT_CROSS_BOSS, zombieScope).isEmpty(),
					"D16: 已过期僵尸实体不得写入活跃目录");

			// D18: calcServerOpenDayDestroyTime 必须计入 openParam 偏移
			ActivityConfig openDayCfg = buildOpenDayActivityConfig(99901, 5, 7);
			int openDay = ServerHelper.getServerOpenDay(TEST_SERVER_ID);
			long expectedDestroy = DateUtil.nextDayStartTime(DateUtil.currentTimeMillis(),
					openDayCfg.openParam + openDayCfg.destroyDuration - openDay);
			long actualDestroy = ActivityBase.calcServerOpenDayDestroyTime(openDayCfg, TEST_SERVER_ID);
			Assertions.assertEquals(expectedDestroy, actualDestroy,
					"D18: calcServerOpenDayDestroyTime 必须计入 openParam 偏移，避免 openParam>1 的活动提前销毁");
		}
	}

	// ==================== 5. EXP-01/02/03 畸形协议包模糊扫射 + 状态守恒 ====================

	@Test
	public void testProtocolExploitFuzzerSweep() {
		long playerId = SANDBOX_BASE_ID + 5L;
		long bossUid = 880992051L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123095L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			String scope = resolveScopeKey(ACT_CROSS_BOSS, TEST_SERVER_ID);
			registerCrossWorldBoss(bossUid, scope);
			ctx.runInMailbox(p -> {
				p.getActivityModule().open(ACT_FIRST_CHARGE, false);
				p.getActivityModule().open(ACT_SEVEN_SIGNIN, false);
				openActivityForTest(p, ACT_WEST_LUCKY_PROGRESS);
				p.getActivityModule().open(ACT_DAY_GIFT, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);

			Map<Integer, Message> malformedRequests = new LinkedHashMap<>();
			malformedRequests.put(PbProtocol.ActivitySevenDaysSigninInfoRequest_11000024,
					ActivitySevenDaysSigninInfoRequest_11000024.newBuilder().setId(ACT_FIRST_CHARGE).build());
			malformedRequests.put(PbProtocol.ActivitySevenDaysSigninRequest_11000026,
					ActivitySevenDaysSigninRequest_11000026.newBuilder().setId(ACT_SEVEN_SIGNIN).setExtRewardId(-99).build());
			malformedRequests.put(PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
					ActivityWestLuckyCountRewardRequest_11000097.newBuilder()
							.setActivityId(ACT_WEST_LUCKY_PROGRESS).addRewardIndex(Integer.MIN_VALUE).build());
			malformedRequests.put(PbProtocol.ActivityServerOpenRankListRequest_11000203,
					ActivityServerOpenRankListRequest_11000203.newBuilder()
							.setType(-1).setPage(Integer.MAX_VALUE).setPageSize(100).build());
			malformedRequests.put(PbProtocol.ActivityCrossWorldBossAttackRequest_11000403,
					ActivityCrossWorldBossAttackRequest_11000403.newBuilder()
							.setActivityId(ACT_CROSS_BOSS).setDamage(-100L).build());

			for (Map.Entry<Integer, Message> entry : malformedRequests.entrySet()) {
				ExploitLedgerSnapshot before = sampleActivityLedger(ctx);
				ProtocolDispatchResult res = spi.sendProtocol(playerId, entry.getKey(), entry.getValue());
				ExploitLedgerSnapshot after = sampleActivityLedger(ctx);
				Assertions.assertNotEquals(ErrorMsgEnum.ok.ID, res.errorCode(),
						"畸形协议 0x" + Integer.toHexString(entry.getKey()) + " 必须被拒绝");
				Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, res.errorCode(),
						"畸形协议 0x" + Integer.toHexString(entry.getKey()) + " 不得抛未捕获异常 unknown");
				Assertions.assertEquals(before.balances(), after.balances(),
						"畸形协议拒绝后资产账本必须严格零漂移");
				Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			}
		}
	}

	// ==================== 6. EXP-05 20 VT 并发洪峰 + EXP-08 写后冷重载对账 ====================

	@Test
	public void testConcurrentFloodAndColdReloadReconcile() throws Exception {
		long playerId = SANDBOX_BASE_ID + 6L;
		long bossUid = 880993051L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ACTIVITY_MODULE_ID, 2026123096L, BASE_CLOCK_MILLIS)) {
			initializeActivitySandbox(ctx);
			String scope = resolveScopeKey(ACT_CROSS_BOSS, TEST_SERVER_ID);
			CrossWorldBossActivity bossAct = registerCrossWorldBoss(bossUid, scope);
			ctx.runInMailbox(p -> {
				openActivityForTest(p, ACT_MONTH_SIGNIN);
				SevenDaysSignin month = p.getActivityModule().get(ACT_MONTH_SIGNIN);
				setField(month, "day", 3);
				openActivityForTest(p, ACT_WEST_LUCKY_PROGRESS);
				ActivityWestLucky lucky = p.getActivityModule().get(ACT_WEST_LUCKY_PROGRESS);
				setField(lucky, "totalNum", 10);
			});
			CrossActivityService.getInstance().runInActivityMailbox(bossUid, () -> {
				setField(bossAct, "currentHp", 1000L);
				return null;
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<ActivityAndInventoryView> spi = createActivityViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<ActivityAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, ActivityQualityCageTest::foldActivityDispatch);

			// 20 VT 并发洪峰抢领额外签到奖励、转盘进度奖励与 Boss 最后一击
			int threads = 20;
			CountDownLatch ready = new CountDownLatch(threads);
			CountDownLatch go = new CountDownLatch(1);
			CountDownLatch done = new CountDownLatch(threads);
			AtomicInteger extOk = new AtomicInteger(0);
			AtomicInteger luckyOk = new AtomicInteger(0);
			AtomicInteger bossAtkOk = new AtomicInteger(0);
			List<Throwable> errors = new CopyOnWriteArrayList<>();

			try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
				for (int i = 0; i < threads; i++) {
					pool.submit(() -> {
						ready.countDown();
						try {
							go.await(5, TimeUnit.SECONDS);
							ProtocolDispatchResult r1 = spi.sendProtocol(playerId,
									PbProtocol.ActivitySevenDaysSigninRequest_11000026,
									ActivitySevenDaysSigninRequest_11000026.newBuilder()
											.setId(ACT_MONTH_SIGNIN).setExtRewardId(10).build());
							if (r1.errorCode() == ErrorMsgEnum.ok.ID) {
								extOk.incrementAndGet();
							}
							ProtocolDispatchResult r2 = spi.sendProtocol(playerId,
									PbProtocol.ActivityWestLuckyCountRewardRequest_11000097,
									ActivityWestLuckyCountRewardRequest_11000097.newBuilder()
											.setActivityId(ACT_WEST_LUCKY_PROGRESS).addRewardIndex(0).build());
							if (r2.errorCode() == ErrorMsgEnum.ok.ID) {
								luckyOk.incrementAndGet();
							}
							ProtocolDispatchResult r3 = spi.sendProtocol(playerId,
									PbProtocol.ActivityCrossWorldBossAttackRequest_11000403,
									ActivityCrossWorldBossAttackRequest_11000403.newBuilder()
											.setActivityId(ACT_CROSS_BOSS).setDamage(1000L).build());
							if (r3.errorCode() == ErrorMsgEnum.ok.ID) {
								bossAtkOk.incrementAndGet();
							}
						} catch (Throwable t) {
							errors.add(t);
						} finally {
							done.countDown();
						}
					});
				}
				Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
				go.countDown();
				Assertions.assertTrue(done.await(15, TimeUnit.SECONDS));
			}

			Assertions.assertTrue(errors.isEmpty(), "20 VT 并发洪峰不得抛出未捕获异常: " + errors);
			Assertions.assertEquals(1, extOk.get(), "20 VT 并发领额外签到奖励只能成功 1 次");
			Assertions.assertEquals(1, luckyOk.get(), "20 VT 并发领转盘进度奖励只能成功 1 次");
			Assertions.assertEquals(1, bossAtkOk.get(), "20 VT 并发抢杀 1000 血跨服 Boss 只能成功 1 次");

			// EXP-08: 写后冷重载三态视图对账 + Cross JSON 冷重载对账
			oracle.initializeFromRelogin(playerId);
			ProtocolExploitFuzzer<ActivityAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleActivityLedger(ctx), true);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08CrossBossInfo",
							PbProtocol.ActivityCrossWorldBossInfoRequest_11000401,
							ActivityCrossWorldBossInfoRequest_11000401.newBuilder().setActivityId(ACT_CROSS_BOSS).build())
							.isEmpty());

			GameActivity savedBoss = memStore.getStore().get(bossUid);
			Assertions.assertNotNull(savedBoss, "Boss 击杀瞬间应强刷落盘");
			CrossWorldBossActivity reloadedBoss = JsonUtil.parseObjectWithType(savedBoss.getParams());
			Assertions.assertTrue(reloadedBoss.isKilled());
			Assertions.assertEquals(playerId, reloadedBoss.getKillerPlayerId());
		}
	}

	// ==================== 7. Stateful PBT 本地+跨服活动极简影子模型 + 六大内置恶魔动作 ====================

	@Test
	public void testActivityStatefulPropertyBombardment() {
		ActivityStatefulRunner runner = new ActivityStatefulRunner();
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(20)
				.stepRange(18, 25)
				.masterSeed(2026123097L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("活动+跨服活动 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class ActivityShadowModel implements ShadowModel {
		int monthSigninDay;
		boolean signedToday;
		final Set<Integer> claimedExtras = new HashSet<>();
		int bossDailyUsed;
		int bossDailyBought;
		int lastDay;

		ActivityShadowModel(int initDay) {
			this.lastDay = initDay;
		}

		void syncDayIfRolled() {
			int today = DateUtil.getDay();
			if (today != lastDay) {
				signedToday = false;
				bossDailyUsed = 0;
				bossDailyBought = 0;
				lastDay = today;
			}
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("monthSigninDay", monthSigninDay);
			snap.put("claimedExtrasCount", claimedExtras.size());
			return snap;
		}
	}

	private final class ActivityStatefulRunner extends PlayerStatefulTestBase<ActivityShadowModel> {
		private static final long PBT_BOSS_UID = 880994051L;

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return ACTIVITY_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(ACTIVITY_MODULE_ID, ActivityHandler::new);
			CrossGlobalActivityManager.getInstance().clear();
			RedisCrossActivityDirectory.getInstance().clearLocalMemory();
			memStore.clear();
			String scope = resolveScopeKey(ACT_CROSS_BOSS, TEST_SERVER_ID);
			registerCrossWorldBoss(PBT_BOSS_UID, scope);

			initializeActivitySandbox(ctx);
			ctx.runInMailbox(p -> {
				PlayerHelper.addResources(p, Asset.diamond.ID, 50_000, OpType.None);
				openActivityForTest(p, ACT_MONTH_SIGNIN);
				SevenDaysSignin month = p.getActivityModule().get(ACT_MONTH_SIGNIN);
				setField(month, "day", 0);
				setField(month, "isSignin", false);
				month.getRewardExtra().clear();
			});
			ctx.registerStrictTargetModule(ActivityModule.class);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected ActivityShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new ActivityShadowModel(DateUtil.getDay());
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				SevenDaysSignin month = p.getActivityModule().get(ACT_MONTH_SIGNIN);
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("monthSigninDay", month != null ? month.getSigninDay() : 0);
				snap.put("claimedExtrasCount", month != null ? month.getRewardExtra().size() : 0);
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ActivityShadowModel> actionRegistry) {
			// 动作 1：月签到每日签到
			actionRegistry.registerBusiness("MonthSignin", 2.0, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "MonthSignin"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "MonthSignin"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.ActivitySevenDaysSigninRequest_11000026,
							Map.of("id", ACT_MONTH_SIGNIN, "extRewardId", 0));
				}

				@Override
				public void applyToModelAndVerifyOutcome(ActivityShadowModel m, ActionOutcome sutOutcome) {
					m.syncDayIfRolled();
					boolean expectOk = !m.signedToday && m.monthSigninDay < 30;
					if (expectOk) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "月签到预期成功但失败: " + sutOutcome);
						m.monthSigninDay++;
						m.signedToday = true;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "重复/满期月签到预期失败但成功");
					}
				}
			});

			// 动作 2：月签到额外奖励（含未达标与重复攻击）
			actionRegistry.registerBusiness("MonthSigninExtra", 2.0, (rng, model) -> {
				int[] extIds = { 10, 12, 14 };
				int[] needDays = { 3, 5, 7 };
				int idx = rng.nextInt(extIds.length);
				int extId = extIds[idx];
				int needDay = needDays[idx];
				return new StatefulAction<>() {
					@Override public String name() { return "MonthSigninExtra"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "MonthSigninExtra(extId=" + extId + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.ActivitySevenDaysSigninRequest_11000026,
								Map.of("id", ACT_MONTH_SIGNIN, "extRewardId", extId));
					}

					@Override
					public void applyToModelAndVerifyOutcome(ActivityShadowModel m, ActionOutcome sutOutcome) {
						m.syncDayIfRolled();
						boolean expectOk = m.monthSigninDay >= needDay && !m.claimedExtras.contains(extId);
						if (expectOk) {
							Assertions.assertTrue(sutOutcome.isSuccess(), "达标额外签到奖励预期成功: " + sutOutcome);
							m.claimedExtras.add(extId);
						} else {
							Assertions.assertFalse(sutOutcome.isSuccess(), "未达标或已领额外奖励预期失败但成功: extId=" + extId);
						}
					}
				};
			});

			// 动作 3：跨服世界Boss 攻打
			actionRegistry.registerBusiness("CrossBossAttack", 1.8, (rng, model) -> {
				long dmg = 100_000L + rng.nextInt(300_000);
				return new StatefulAction<>() {
					@Override public String name() { return "CrossBossAttack"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "CrossBossAttack(" + dmg + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.ActivityCrossWorldBossAttackRequest_11000403,
								Map.of("activityId", ACT_CROSS_BOSS, "damage", dmg));
					}

					@Override
					public void applyToModelAndVerifyOutcome(ActivityShadowModel m, ActionOutcome sutOutcome) {
						m.syncDayIfRolled();
						Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, sutOutcome.getErrorCode(),
								"跨服世界Boss攻打不得抛未捕获异常");
						if (sutOutcome.isSuccess()) {
							m.bossDailyUsed++;
						}
					}
				};
			});

			// 动作 4：跨服世界Boss 买次数
			actionRegistry.registerBusiness("CrossBossBuyCount", 1.0, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "CrossBossBuyCount"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "CrossBossBuyCount"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.ActivityCrossWorldBossBuyCountRequest_11000407,
							Map.of("activityId", ACT_CROSS_BOSS));
				}

				@Override
				public void applyToModelAndVerifyOutcome(ActivityShadowModel m, ActionOutcome sutOutcome) {
					m.syncDayIfRolled();
					Assertions.assertNotEquals(ErrorMsgEnum.unknown.ID, sutOutcome.getErrorCode(),
							"跨服世界Boss买次数不得抛未捕获异常");
					if (sutOutcome.isSuccess()) {
						m.bossDailyBought++;
					}
				}
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, ActivityShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-ACT-01", "活动与跨服活动模块内生不变量与影子状态守恒", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getActivityModule().checkModuleInvariants();
					Assertions.assertTrue(p.getCurrencyModule().getCount(Asset.diamond.ID) >= 0L, "钻石不得为负");
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record ActivityAndInventoryView(
			int sevenSigninDay,
			boolean sevenCanSignin,
			List<Integer> sevenExtras,
			int bossUsed,
			int bossBought,
			long bossMyDamage,
			List<Integer> bossClaimed,
			InventoryClientView inventory) {
	}

	private static void initializeActivitySandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(p -> {
			p.getData().setServerId(TEST_SERVER_ID);
			p.getActivityModule().getPlayerActivityManager().setServerId(TEST_SERVER_ID);
			p.getData().setLevel(30);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 30);
		});
	}

	private static HostProtocolAndViewAdapter<ActivityAndInventoryView> createActivityViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeActivityView(allInfo, spi, ctx));
	}

	private static ActivityAndInventoryView extractAuthoritativeActivityView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<ActivityAndInventoryView> spi,
			PlayerStatefulContext ctx) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		long playerId = ctx.getPlayerId();

		int sevenDay = 0;
		boolean sevenCan = false;
		List<Integer> sevenExtras = List.of();
		boolean hasSeven = ctx.callInMailbox(p -> p.getActivityModule().get(ACT_SEVEN_SIGNIN) != null);
		if (hasSeven) {
			ProtocolDispatchResult r = spi.sendProtocol(playerId, PbProtocol.ActivitySevenDaysSigninInfoRequest_11000024,
					ActivitySevenDaysSigninInfoRequest_11000024.newBuilder().setId(ACT_SEVEN_SIGNIN).build());
			if (r.errorCode() == ErrorMsgEnum.ok.ID && r.response() instanceof ActivitySevenDaysSigninInfoResponse_11000025 resp) {
				sevenDay = resp.getDay();
				sevenCan = resp.getCanSignin();
				sevenExtras = new ArrayList<>(resp.getExtRewardIdsList());
				Collections.sort(sevenExtras);
			}
		}

		int bossUsed = 0;
		int bossBought = 0;
		long bossDamage = 0L;
		List<Integer> bossClaimed = List.of();
		if (ActivityStateManager.getInstance().getState(ACT_CROSS_BOSS) != ActivityState.NONE_VALUE) {
			ProtocolDispatchResult r = spi.sendProtocol(playerId, PbProtocol.ActivityCrossWorldBossInfoRequest_11000401,
					ActivityCrossWorldBossInfoRequest_11000401.newBuilder().setActivityId(ACT_CROSS_BOSS).build());
			if (r.errorCode() == ErrorMsgEnum.ok.ID && r.response() instanceof ActivityCrossWorldBossInfoResponse_11000402 resp) {
				bossUsed = resp.getDailyUsedCount();
				bossBought = resp.getDailyBoughtCount();
				bossDamage = resp.getMyTotalDamage();
				bossClaimed = new ArrayList<>(resp.getClaimedMilestoneIdsList());
				Collections.sort(bossClaimed);
			}
		}

		return new ActivityAndInventoryView(
				sevenDay, sevenCan, Collections.unmodifiableList(sevenExtras),
				bossUsed, bossBought, bossDamage, Collections.unmodifiableList(bossClaimed),
				inventory);
	}

	private static ActivityAndInventoryView foldActivityDispatch(
			ActivityAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		List<cn.game.protocol.protobuf.RewardMsg.RewardInfo> granted = List.of();
		if (result.errorCode() == ErrorMsgEnum.ok.ID
				&& result.response() instanceof cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysSigninResponse_11000027 signinResp) {
			granted = signinResp.getRewardsList();
		}
		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, granted);
		int sevenDay = before.sevenSigninDay();
		boolean sevenCan = before.sevenCanSignin();
		List<Integer> sevenExtras = before.sevenExtras();
		int bossUsed = before.bossUsed();
		int bossBought = before.bossBought();
		long bossDamage = before.bossMyDamage();
		List<Integer> bossClaimed = before.bossClaimed();

		if (result.errorCode() == ErrorMsgEnum.ok.ID) {
			if (msgId == PbProtocol.ActivitySevenDaysSigninRequest_11000026
					&& request instanceof ActivitySevenDaysSigninRequest_11000026 req
					&& req.getId() == ACT_SEVEN_SIGNIN) {
				if (req.getExtRewardId() > 0) {
					List<Integer> next = new ArrayList<>(sevenExtras);
					next.add(req.getExtRewardId());
					Collections.sort(next);
					sevenExtras = Collections.unmodifiableList(next);
				} else {
					sevenDay += 1;
					sevenCan = false;
				}
			} else if (msgId == PbProtocol.ActivityCrossWorldBossAttackRequest_11000403
					&& result.response() instanceof cn.game.protocol.protobuf.ActivityMsg.ActivityCrossWorldBossAttackResponse_11000404 resp) {
				bossUsed = resp.getDailyUsedCount();
				bossDamage = resp.getMyTotalDamage();
			} else if (msgId == PbProtocol.ActivityCrossWorldBossInfoRequest_11000401
					&& result.response() instanceof ActivityCrossWorldBossInfoResponse_11000402 resp) {
				bossUsed = resp.getDailyUsedCount();
				bossBought = resp.getDailyBoughtCount();
				bossDamage = resp.getMyTotalDamage();
				List<Integer> next = new ArrayList<>(resp.getClaimedMilestoneIdsList());
				Collections.sort(next);
				bossClaimed = Collections.unmodifiableList(next);
			}
		}

		return new ActivityAndInventoryView(
				sevenDay, sevenCan, sevenExtras,
				bossUsed, bossBought, bossDamage, bossClaimed,
				nextInv);
	}

	private static ExploitLedgerSnapshot sampleActivityLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("item:203002", p.getItemModule().getCount(203002));
			balances.put("item:209001", p.getItemModule().getCount(209001));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<ActivityAndInventoryView> spi,
			GameBaseHandler handler,
			String label,
			Consumer<Player> corruptor,
			Consumer<Player> restorer) {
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
					PbProtocol.ActivityRedPointRequest_11000003,
					ActivityRedPointRequest_11000003.newBuilder().addIds(ACT_MONTH_SIGNIN).build());
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(p -> handler.dispatch(p.getGameClient(), proto)),
					"触发点 3(请求收尾审计) 必须捕获 " + label);
		} finally {
			ctx.runInMailbox(restorer);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	private static String resolveScopeKey(int activityId, String serverId) {
		ActivityConfig cfg = ActivityManager.instance().get(activityId);
		return DefaultActivityScopeResolver.getInstance().resolveScopeKey(cfg, serverId);
	}

	private static CrossWorldBossActivity registerCrossWorldBoss(long uid, String scopeKey) {
		CrossWorldBossActivity act = new CrossWorldBossActivity();
		act.setUid(uid);
		act.setServerId(TEST_SERVER_ID);
		act.setScopeKey(scopeKey);
		act.init(ACT_CROSS_BOSS, null, true);
		registerCrossInstance(act, ACT_CROSS_BOSS, scopeKey);
		return act;
	}

	private static CrossGuildWarActivity registerCrossGuildWar(long uid, String scopeKey) {
		CrossGuildWarActivity act = new CrossGuildWarActivity();
		act.setUid(uid);
		act.setServerId(TEST_SERVER_ID);
		act.setScopeKey(scopeKey);
		act.init(ACT_CROSS_GUILD_WAR, null, true);
		registerCrossInstance(act, ACT_CROSS_GUILD_WAR, scopeKey);
		return act;
	}

	private static CrossMineActivity registerCrossMine(long uid, String scopeKey) {
		CrossMineActivity act = new CrossMineActivity();
		act.setUid(uid);
		act.setServerId(TEST_SERVER_ID);
		act.setScopeKey(scopeKey);
		act.init(ACT_CROSS_MINE, null, true);
		registerCrossInstance(act, ACT_CROSS_MINE, scopeKey);
		return act;
	}

	private static void registerCrossInstance(CrossActivityBase act, int configId, String scopeKey) {
		CrossGlobalActivityManager.getInstance().addActivity(act);
		RedisCrossActivityDirectory.getInstance().putActive(configId, scopeKey, act.getUid());
		var idMgr = IdCache.getManager(DistributedObjectType.CROSS_ACTIVITY);
		if (idMgr != null) {
			idMgr.setServerId(act.getUid(), TEST_SERVER_ID);
		}
		ActivityStateManager.getInstance().setState(configId, ActivityState.START_VALUE);
	}

	private static void setVirtualClock(long targetMillis) {
		DateUtil.resetTimeOffset();
		long delta = targetMillis - DateUtil.currentTimeMillis();
		DateUtil.setTimeOffsetMillis(delta);
	}

	private static void setTestGuildId(Player targetPlayer, long guildId) {
		cn.game.games.cache.entity.GuildJoin gj = new cn.game.games.cache.entity.GuildJoin();
		gj.setPlayerId(targetPlayer.getPlayerId());
		gj.setGuildId(guildId);
		setField(targetPlayer.getGuildModule(), "guildJoin", gj);
		targetPlayer.getData().setUnionId(guildId);
	}

	private static void openActivityForTest(Player p, int activityId) {
		p.getActivityModule().open(activityId, false);
		if (p.getActivityModule().get(activityId) == null) {
			ActivityConfig cfg = ActivityManager.instance().get(activityId);
			ActivityBase act = ActivityFactory.createPlayerActivityBase(cfg.type);
			act.setServerId(p.getServerId());
			act.init(activityId, p, true);
			p.getActivityModule().getPlayerActivityManager().getActivities().put(activityId, act);
		}
	}

	private static ActivityConfig buildOpenDayActivityConfig(int id, int openParam, int destroyDuration) throws Exception {
		javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
		org.w3c.dom.Document doc = factory.newDocumentBuilder().newDocument();
		org.w3c.dom.Element el = doc.createElement("Activity");
		el.setAttribute("ID", String.valueOf(id));
		el.setAttribute("type", "51");
		el.setAttribute("openType", String.valueOf(ActivityHelper.OPENTYPE_SERVER_OPEN_DAY));
		el.setAttribute("openParam", String.valueOf(openParam));
		el.setAttribute("destroyDuration", String.valueOf(destroyDuration));
		el.setAttribute("destroyDurationType", "1");
		el.setAttribute("endDuration", String.valueOf(destroyDuration));
		el.setAttribute("endDurationType", "1");
		el.setAttribute("disable", "false");
		el.setAttribute("isCross", "true");
		el.setAttribute("isMultiplayer", "true");
		el.setAttribute("isServerOnly", "false");
		el.setAttribute("levelLimit", "0");
		el.setAttribute("period", "0");
		el.setAttribute("resetType", "0");
		el.setAttribute("IconPath", "");
		el.setAttribute("viewTime", "");
		el.setAttribute("startTime", "");
		el.setAttribute("endTime", "");
		el.setAttribute("destroyTime", "");
		el.setAttribute("viewCron", "");
		el.setAttribute("startCron", "");
		el.setAttribute("endCron", "");
		el.setAttribute("destroyCron", "");
		el.setAttribute("rewards", "");
		return new ActivityConfig(el);
	}

	private static void setField(Object target, String fieldName, Object value) {
		Class<?> cls = target.getClass();
		while (cls != null) {
			try {
				Field f = cls.getDeclaredField(fieldName);
				f.setAccessible(true);
				f.set(target, value);
				return;
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (Exception e) {
				throw new RuntimeException("设置字段失败: " + fieldName, e);
			}
		}
		throw new IllegalArgumentException("未找到字段: " + fieldName);
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
