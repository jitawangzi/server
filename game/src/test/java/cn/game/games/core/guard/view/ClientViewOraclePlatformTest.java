package cn.game.games.core.guard.view;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.ModuleFieldAccessGuard;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostGuardPreconditions;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.host.ViewFieldLivenessTracker;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.spi.ActorScopeSpi;
import io.agentsop.zerobug.spi.ClockAndRngSpi;
import io.agentsop.zerobug.spi.PersistenceAndFaultSpi;
import io.agentsop.zerobug.spi.ProtocolAndViewSpi;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import io.agentsop.zerobug.spi.SwarmConfigSpi;
import io.agentsop.zerobug.view.ClientViewDiffer;
import io.agentsop.zerobug.view.ClientViewEquivalenceOracle;
import io.agentsop.zerobug.view.TriStateComparisonReport;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.ItemHelper;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.FundPassConfig;
import cn.game.protocol.generated.config.FundPassRewardsConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.FundPassManager;
import cn.game.protocol.generated.manager.FundPassRewardsManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.GoodsInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerExpLevelPush_01100050;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501;
import cn.game.protocol.protobuf.RewardMsg.RewardShowPush_55002501;
import cn.game.protocol.protobuf.ShopMsg.FundPassInfo;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenResponse_15000041;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassBuyRequest_15000030;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassBuyResponse_15000031;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassRewardRequest_15000032;
import cn.game.protocol.protobuf.ShopMsg.ShopFundPassRewardResponse_15000033;
import cn.game.protocol.protobuf.ShopMsg.ShopHeishiRefreshRequest_15000005;
import cn.game.protocol.protobuf.ShopMsg.ShopHeishiRefreshResponse_15000006;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyRequest_15000003;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyResponse_15000004;
import cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001;
import cn.game.protocol.protobuf.ShopMsg.ShopItemListResponse_15000002;
import cn.game.protocol.protobuf.ShopMsg.ShopItemProto;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 客户端三态视图全等预言机、S8 轻量 SPI 与模块内生不变量平台校准测试套件。
 * 覆盖商店模块 0x15 正反例三态视图校准、ShopModule 四项内生不变量三大触发点核验、
 * 生产/压测零调用短路与薄适配 Fail-Closed 门禁，以及 SPI/view 包零业务耦合静态防线。
 */
@Isolated
public class ClientViewOraclePlatformTest {

	private static final Logger log = LoggerFactory.getLogger(ClientViewOraclePlatformTest.class);

	/** 商店模块号 */
	private static final int SHOP_MODULE_ID = 0x15;
	/** 校准测试专用隔离沙盒玩家基址（避开存量测试常用号段） */
	private static final long ORACLE_SANDBOX_BASE_ID = 900_000_021_500L;
	/** 确定性虚拟时钟基准（停在整秒后 100ms，避免测试步内跨秒抖动） */
	private static final long BASE_CLOCK_EPOCH_MILLIS = LocalDateTime.of(2026, 6, 15, 10, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() + 100L;
	/** 造数货币安全上限（严格控制在正 int 范围内，避免 PbBuilder 强转溢出） */
	private static final int SAFE_PROVISION_CURRENCY = 100_000;
	/** 静态扫描受禁全限定名前缀正则 */
	private static final Pattern FORBIDDEN_FQN_PATTERN = Pattern.compile(
			"\\b(cn\\.game\\.protocol\\.|cn\\.game\\.util\\.|org\\.slf4j\\.|cn\\.game\\.games\\.(?!core\\.guard\\.(?:spi|view)\\.))");
	/** 静态扫描静态导入正则（覆盖多空白分隔写法） */
	private static final Pattern IMPORT_STATIC_PATTERN = Pattern.compile("^import\\s+static\\b");
	/** 静态扫描行首 package 声明片段正则 */
	private static final Pattern PACKAGE_DECL_PREFIX_PATTERN = Pattern.compile("^package\\s+[^;]+;");

	private static String suiteOriginalRunModeProp;
	private static RunMode suiteOriginalRunMode;
	private static String suiteOriginalDisableIosPayVersion;

	private String originalServerRunModeProp;
	private String originalGlobalGuardProp;
	private String originalReadGuardProp;
	private String originalRequestGuardProp;
	private RunMode originalRunMode;
	private long originalTimeOffsetMillis;
	private int[][] originalBoxRandomId;

	/**
	 * 初始化离线测试运行时与商店协议处理器。
	 */
	@BeforeAll
	public static void beforeAll() {
		suiteOriginalRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		suiteOriginalRunMode = ServerContext.getInstance().getRunMode();
		suiteOriginalDisableIosPayVersion = Config.disableIosPayClientVersion;
		if (Config.disableIosPayClientVersion == null) {
			// 离线单测未加载完整 Config，补齐空字符串防 PlayerModule#buildPlayerAllInfo 向 Protobuf 传 null
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		InProcessAcceptanceKit.ensureHandlerRegistered(SHOP_MODULE_ID, ShopHandler::new);
	}

	/**
	 * 恢复测试套件启动前的全局运行模式属性。
	 */
	@AfterAll
	public static void afterAll() {
		Config.disableIosPayClientVersion = suiteOriginalDisableIosPayVersion;
		if (suiteOriginalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunModeProp);
	}

	/**
	 * 备份当前全局属性并将单测初始化为 TEST 强校验模式。
	 */
	@BeforeEach
	public void setUp() {
		originalServerRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		originalGlobalGuardProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		originalReadGuardProp = System.getProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		originalRequestGuardProp = System.getProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		originalRunMode = ServerContext.getInstance().getRunMode();
		originalTimeOffsetMillis = DateUtil.getTimeOffsetMillis();
		originalBoxRandomId = GlobalConst.BoxRandomId;

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.clearProperty(GuardEnforcementMode.PROP_MAILBOX_READ_MODE);
		System.clearProperty(GuardEnforcementMode.PROP_REQUEST_MODE);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
		Rnd.resetControlledRandom();
		ensureValidBoxRandomConfig();
	}

	/**
	 * 无条件恢复运行模式、系统属性、虚拟时钟、可控随机源与残留审计/捕获上下文。
	 */
	@AfterEach
	public void tearDown() {
		GlobalConst.BoxRandomId = originalBoxRandomId;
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("test teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("tearDown 清理残留请求审计会话时发生异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	/**
	 * TC-ZBK-01：商店模块 0x15 多步协议流正例三态视图全等校验。
	 * 覆盖资源付费商品购买、黑市刷新、看广告开箱、通行证领奖与合法空列表、
	 * 以及跨自然日 NewDay 后冷却时间折算与日切清零同步。
	 */
	@Test
	public void testShopMultiStepTriStateEquivalencePositive() {
		long playerId = ORACLE_SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122901L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);

			ShopBuySample buySample = findResourcePaidShopItem(ctx);
			int heishiShopId = findHeishiShopId();
			FundPassRewardSample fundPassSample = findClaimableFundPassReward(ctx);

			// 造数阶段在建立 View A 基线前完成，货币严格控制在正 int 范围内避免强转溢出
			provisionResourcesForShopSamples(ctx, buySample, fundPassSample);

			Set<Integer> trackedShopIds = new LinkedHashSet<>();
			trackedShopIds.add(buySample.shopId());
			trackedShopIds.add(heishiShopId);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ShopClientView> spi = createShopViewAdapter(ctx, scopeAdapter, trackedShopIds);
			ClientViewEquivalenceOracle<ShopClientView> oracle = new ClientViewEquivalenceOracle<>(
					spi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));

			ViewFieldLivenessTracker<ShopClientView> liveness = new ViewFieldLivenessTracker<>(
					ShopClientView.class,
					fundPassSample == null ? Set.of("fundPass") : Set.of());

			// 建立初始 View A 并验证合法空通行证列表 [] 通过不变量与三态全等核验
			ShopClientView initialView = oracle.initializeFromRelogin(playerId);
			liveness.observe(initialView);
			Assertions.assertTrue(
					initialView.fundPass().values().stream().anyMatch(List::isEmpty),
					"初始免费通行证应包含合法空已领列表 [] 以验证零误报");
			oracle.verifyTriStateEquivalence();

			// 购买资源付费商品并验证三态视图全等
			ShopItemBuyRequest_15000003 buyReq = ShopItemBuyRequest_15000003.newBuilder()
					.setShopId(buySample.shopId())
					.setItemId(buySample.itemId())
					.setCount(1)
					.build();
			ProtocolDispatchResult buyResult = oracle.dispatchAndVerify(PbProtocol.ShopItemBuyRequest_15000003, buyReq);
			Assertions.assertEquals(0, buyResult.errorCode(), "购买资源付费商品应返回成功");
			liveness.observeOracle(oracle);

			// 刷新黑市商店并验证三态视图全等
			ShopHeishiRefreshRequest_15000005 refreshReq = ShopHeishiRefreshRequest_15000005.newBuilder()
					.setShopId(heishiShopId)
					.build();
			ProtocolDispatchResult refreshResult = oracle.dispatchAndVerify(
					PbProtocol.ShopHeishiRefreshRequest_15000005, refreshReq);
			Assertions.assertEquals(0, refreshResult.errorCode(), "刷新黑市应返回成功");

			// 看广告免费开宝箱并验证冷却剩余秒数与三态视图全等
			ShopBoxOpenRequest_15000040 boxReq = ShopBoxOpenRequest_15000040.newBuilder()
					.setWatchAds(true)
					.build();
			ProtocolDispatchResult boxResult = oracle.dispatchAndVerify(PbProtocol.ShopBoxOpenRequest_15000040, boxReq);
			Assertions.assertEquals(0, boxResult.errorCode(), "看广告开宝箱应返回成功");
			Assertions.assertTrue(oracle.currentViewA().nextFreeOpenBoxTime() > 0,
					"看广告开箱后剩余冷却秒数应大于 0");
			liveness.observeOracle(oracle);

			// 存在可领通行证档位时领取通行证奖励并验证三态视图全等
			if (fundPassSample != null) {
				ShopFundPassRewardRequest_15000032 passReq = ShopFundPassRewardRequest_15000032.newBuilder()
						.addId(fundPassSample.rewardConfigId())
						.build();
				ProtocolDispatchResult passResult = oracle.dispatchAndVerify(
						PbProtocol.ShopFundPassRewardRequest_15000032, passReq);
				Assertions.assertEquals(0, passResult.errorCode(), "领取通行证奖励应返回成功");
			}

			// 推进虚拟时钟跨自然日并触发 NewDay，同步折算冷却时间与日切清零项后核验三态全等
			ctx.syncVirtualClockToDateUtil();
			int oldSeconds = DateUtil.currentTimeSeconds();
			ctx.advanceAcrossMidnight(true);
			ctx.syncVirtualClockToDateUtil();
			int newSeconds = DateUtil.currentTimeSeconds();
			long deltaSeconds = Math.max(0L, (long) newSeconds - (long) oldSeconds);

			Map<Integer, Map<Integer, Integer>> refreshedLists = queryTrackedShopItemLists(spi, playerId, trackedShopIds);
			oracle.applyExternalViewUpdate(prev -> applyNewDayToShopView(prev, deltaSeconds, refreshedLists));
			liveness.observeOracle(oracle);
			liveness.assertAllFieldsLive("ShopMultiStepPositive");
			TriStateComparisonReport<ShopClientView> report = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(playerId, report.entityId());
			Assertions.assertTrue(report.stepsFolded() >= 3, "应完成至少 3 步商店协议折叠");

			// 显式核验跨天后真实 CBOR 冷重载构造全新 Player 实例且三态视图仍保持全等
			Player playerBeforeColdReload = ctx.getPlayer();
			Player playerAfterColdReload = ctx.flushAndColdReload();
			Assertions.assertNotSame(playerBeforeColdReload, playerAfterColdReload,
					"显式 CBOR 冷重载必须重建全新 Player 内存实例");
			TriStateComparisonReport<ShopClientView> postReloadReport = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(playerId, postReloadReport.entityId());
		}
	}

	/**
	 * TC-ZBK-02：商店模块 0x15 漏推增量 GoodsUpdatePush_55003501 反例校准。
	 * 验证预言机精准检出 VIEW_A_VS_B_MISMATCH 且不误标 VIEW_B_VS_C_MISMATCH。
	 */
	@Test
	public void testDroppedGoodsUpdatePushDetectedAsViewAVsBMismatch() {
		long playerId = ORACLE_SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122902L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			ShopBuySample buySample = findResourcePaidShopItem(ctx);
			provisionResourcesForShopSamples(ctx, buySample, null);

			Set<Integer> trackedShopIds = Set.of(buySample.shopId());
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ShopClientView> droppingSpi = createShopViewAdapter(ctx, scopeAdapter, trackedShopIds)
					.withDispatchResultFilter(raw -> {
						List<Message> keptPushes = new ArrayList<>();
						for (Message push : raw.pushes()) {
							if (!(push instanceof cn.game.protocol.protobuf.RewardMsg.GoodsUpdatePush_55003501)) {
								keptPushes.add(push);
							}
						}
						return new ProtocolDispatchResult(raw.requestMsgId(), raw.errorCode(), raw.response(), keptPushes);
					});

			ClientViewEquivalenceOracle<ShopClientView> oracle = new ClientViewEquivalenceOracle<>(
					droppingSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			oracle.initializeFromRelogin(playerId);

			ShopItemBuyRequest_15000003 buyReq = ShopItemBuyRequest_15000003.newBuilder()
					.setShopId(buySample.shopId())
					.setItemId(buySample.itemId())
					.setCount(1)
					.build();

			QualityInvariantError err = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> oracle.dispatchAndVerify(PbProtocol.ShopItemBuyRequest_15000003, buyReq),
					"丢弃扣费 GoodsUpdatePush 后三态校验必须失败");

			Assertions.assertEquals(
					ClientViewEquivalenceOracle.CODE_CLIENT_VIEW_TRI_STATE_MISMATCH,
					err.getInvariantCode());
			Assertions.assertTrue(err.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B),
					"诊断摘要必须包含 VIEW_A_VS_B_MISMATCH: " + err.getContextSummary());
			Assertions.assertFalse(err.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C),
					"内存与冷重载一致时不得误标 VIEW_B_VS_C_MISMATCH: " + err.getContextSummary());
			Assertions.assertTrue(err.getContextSummary().contains(String.valueOf(buySample.costResourceId())),
					"诊断摘要应指出缺失同步的扣费资源 ID=" + buySample.costResourceId() + ": " + err.getContextSummary());
		}
	}

	/**
	 * TC-ZBK-03：重登全量 buildPlayerAllInfo 分别漏填 heishiFreshTimes、fundPass、nextFreeOpenBoxTime 反例校准。
	 */
	@Test
	public void testReloginMissingFieldDetectedAsTriStateMismatch() {
		long playerId = ORACLE_SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122903L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			int heishiShopId = findHeishiShopId();
			FundPassRewardSample fundPassSample = findClaimableFundPassReward(ctx);
			Assertions.assertNotNull(fundPassSample, "配表应存在可用的免费通行证奖励档位以校准 fundPass 漏填反例");
			provisionResourcesForShopSamples(ctx, null, fundPassSample);

			Set<Integer> trackedShopIds = Set.of(heishiShopId);
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ShopClientView> normalSpi = createShopViewAdapter(ctx, scopeAdapter, trackedShopIds);

			// 校验漏填 heishiFreshTimes
			ClientViewEquivalenceOracle<ShopClientView> heishiOracle = new ClientViewEquivalenceOracle<>(
					normalSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			heishiOracle.initializeFromRelogin(playerId);
			ProtocolDispatchResult refreshRes = heishiOracle.dispatchOnly(
					PbProtocol.ShopHeishiRefreshRequest_15000005,
					ShopHeishiRefreshRequest_15000005.newBuilder().setShopId(heishiShopId).build());
			Assertions.assertEquals(0, refreshRes.errorCode());
			assertReloginOmissionDetected(
					normalSpi.withAllInfoBuilder(p -> PbBuilder.buildPlayerInfo(p).toBuilder().clearHeishiFreshTimes().build()),
					playerId,
					heishiOracle.currentViewA(),
					trackedShopIds,
					"heishiFreshTimes");

			// 校验漏填 fundPass
			ClientViewEquivalenceOracle<ShopClientView> passOracle = new ClientViewEquivalenceOracle<>(
					normalSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			passOracle.initializeFromRelogin(playerId);
			ProtocolDispatchResult passRes = passOracle.dispatchOnly(
					PbProtocol.ShopFundPassRewardRequest_15000032,
					ShopFundPassRewardRequest_15000032.newBuilder().addId(fundPassSample.rewardConfigId()).build());
			Assertions.assertEquals(0, passRes.errorCode());
			assertReloginOmissionDetected(
					normalSpi.withAllInfoBuilder(p -> PbBuilder.buildPlayerInfo(p).toBuilder().clearFundPass().build()),
					playerId,
					passOracle.currentViewA(),
					trackedShopIds,
					"fundPass");

			// 校验漏填 nextFreeOpenBoxTime
			ClientViewEquivalenceOracle<ShopClientView> boxOracle = new ClientViewEquivalenceOracle<>(
					normalSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			boxOracle.initializeFromRelogin(playerId);
			ProtocolDispatchResult boxRes = boxOracle.dispatchOnly(
					PbProtocol.ShopBoxOpenRequest_15000040,
					ShopBoxOpenRequest_15000040.newBuilder().setWatchAds(true).build());
			Assertions.assertEquals(0, boxRes.errorCode());
			assertReloginOmissionDetected(
					normalSpi.withAllInfoBuilder(p -> PbBuilder.buildPlayerInfo(p).toBuilder().clearNextFreeOpenBoxTime().build()),
					playerId,
					boxOracle.currentViewA(),
					trackedShopIds,
					"nextFreeOpenBoxTime");
		}
	}

	/**
	 * TC-ZBK-04：冷重载新实例丢失 heishiRefreshTimesMap / lastFreeOpenBoxTime 及真实 transient 字段模块佐证。
	 * 验证精准检出 VIEW_B_VS_C_MISMATCH 且不误标 VIEW_A_VS_B_MISMATCH。
	 */
	@Test
	public void testColdReloadDroppedFieldDetectedAsViewBVsCMismatch() {
		long playerId = ORACLE_SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122904L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			int heishiShopId = findHeishiShopId();
			Set<Integer> trackedShopIds = Set.of(heishiShopId);
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<ShopClientView> baseSpi = createShopViewAdapter(ctx, scopeAdapter, trackedShopIds);

			// 场景 A：冷重载新实例模拟丢失 heishiRefreshTimesMap
			HostProtocolAndViewAdapter<ShopClientView> dropHeishiSpi = baseSpi.withPostColdReloadHook(
					reloaded -> reloaded.getShopModule().getHeishiRefreshTimesMap().clear());
			ClientViewEquivalenceOracle<ShopClientView> heishiOracle = new ClientViewEquivalenceOracle<>(
					dropHeishiSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			heishiOracle.initializeFromRelogin(playerId);
			ProtocolDispatchResult refreshRes = heishiOracle.dispatchOnly(
					PbProtocol.ShopHeishiRefreshRequest_15000005,
					ShopHeishiRefreshRequest_15000005.newBuilder().setShopId(heishiShopId).build());
			Assertions.assertEquals(0, refreshRes.errorCode());
			QualityInvariantError heishiErr = Assertions.assertThrows(
					QualityInvariantError.class,
					heishiOracle::verifyTriStateEquivalence);
			assertViewBVsCMismatch(heishiErr, "heishiFreshTimes");

			// 场景 A 续：冷重载新实例模拟丢失 lastFreeOpenBoxTime
			HostProtocolAndViewAdapter<ShopClientView> dropBoxTimeSpi = baseSpi.withPostColdReloadHook(
					reloaded -> reloaded.getShopModule().setLastFreeOpenBoxTime(0));
			ClientViewEquivalenceOracle<ShopClientView> boxOracle = new ClientViewEquivalenceOracle<>(
					dropBoxTimeSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
			boxOracle.initializeFromRelogin(playerId);
			ProtocolDispatchResult boxRes = boxOracle.dispatchOnly(
					PbProtocol.ShopBoxOpenRequest_15000040,
					ShopBoxOpenRequest_15000040.newBuilder().setWatchAds(true).build());
			Assertions.assertEquals(0, boxRes.errorCode());
			QualityInvariantError boxErr = Assertions.assertThrows(
					QualityInvariantError.class,
					boxOracle::verifyTriStateEquivalence);
			assertViewBVsCMismatch(boxErr, "nextFreeOpenBoxTime");

			// 场景 B：注册含真实 transient 业务字段的测试模块，在 runInMailbox 内直改后走真实 CBOR 冷重载佐证
			TransientFieldProbeModule probeModule = ctx.registerExtraModule(
					"transientProbe", new TransientFieldProbeModule());
			HostProtocolAndViewAdapter<TransientProbeView> probeSpi = new HostProtocolAndViewAdapter<>(
					ctx,
					scopeAdapter,
					(allInfo, ignoredSpi) -> {
						TransientFieldProbeModule active = ctx.getExtraModule("transientProbe", TransientFieldProbeModule.class);
						Assertions.assertNotNull(active, "扩展测试模块应存在于当前玩家上下文");
						return new TransientProbeView(active.getDurableCounter(), active.getVolatileCounter());
					});
			ClientViewEquivalenceOracle<TransientProbeView> probeOracle = new ClientViewEquivalenceOracle<>(
					probeSpi, (cur, msgId, req, res) -> cur);
			probeOracle.initializeFromRelogin(playerId);

			// 直接在邮箱内更新持久化与 transient 字段并推进 View A，避免协议分发期被 RequestInvariantAuditor 抢先拦截
			ctx.runInMailbox(player -> {
				probeModule.setDurableCounter(7);
				probeModule.setVolatileCounter(42);
			});
			probeOracle.applyExternalViewUpdate(prev -> new TransientProbeView(7, 42));

			QualityInvariantError transientErr = Assertions.assertThrows(
					QualityInvariantError.class,
					probeOracle::verifyTriStateEquivalence);
			assertViewBVsCMismatch(transientErr, "volatileCounter");

			// 显式核验真实 CBOR 冷重载重建新实例：durableCounter 留存而 transient volatileCounter 归零
			Player beforeProbeReload = ctx.getPlayer();
			Player afterProbeReload = ctx.flushAndColdReload();
			Assertions.assertNotSame(beforeProbeReload, afterProbeReload,
					"探针模块冷重载必须重建全新 Player 内存实例");
			ctx.runInMailbox(player -> {
				TransientFieldProbeModule reloadedProbe = ctx.getExtraModule(
						"transientProbe", TransientFieldProbeModule.class);
				Assertions.assertNotNull(reloadedProbe, "冷重载后应保留已注册扩展测试模块");
				Assertions.assertEquals(7, reloadedProbe.getDurableCounter(), "持久化字段在冷重载后必须保留");
				Assertions.assertEquals(0, reloadedProbe.getVolatileCounter(), "transient 字段在冷重载后必须归零");
			});
		}
	}

	/**
	 * TC-ZBK-05：ShopModule 四项内生不变量（8 类非法态）、自定义异常包装/穿透、未初始化跳过、
	 * 三大触发点（含失败请求跳过与快照不清空 modules）、DEV/WARN_ONLY 多模块遍历限频及写越界不可降级校准。
	 */
	@Test
	public void testShopModuleInvariantViolationsCaughtAtAllThreeTriggers() {
		long playerId = ORACLE_SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122905L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<Integer> spi = new HostProtocolAndViewAdapter<>(
					ctx, scopeAdapter, (allInfo, ignoredSpi) -> 0);
			GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(SHOP_MODULE_ID);
			Assertions.assertNotNull(shopHandler, "ShopHandler 必须已注册");

			ShopItemSample quotaSample = findQuotaShopItem(ctx);
			int heishiShopId = findHeishiShopId();

			// 逐一验证 ShopModule 全部非法状态在三大触发点均 100% 被拦截
			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "itemBuyTimes < 0",
					shop -> shop.getShopItem(quotaSample.shopId(), quotaSample.itemId()).setItemBuyTimes(-1),
					shop -> shop.getShopItem(quotaSample.shopId(), quotaSample.itemId()).setItemBuyTimes(0));

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "itemBuyTimes > ShopItemQuota",
					shop -> shop.getShopItem(quotaSample.shopId(), quotaSample.itemId())
							.setItemBuyTimes(quotaSample.quota() + 1),
					shop -> shop.getShopItem(quotaSample.shopId(), quotaSample.itemId()).setItemBuyTimes(0));

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "freeOpenBoxCount < 0",
					shop -> shop.setFreeOpenBoxCount(-1),
					shop -> shop.setFreeOpenBoxCount(0));

			if (GlobalConst.BoxAdvertNum > 0) {
				verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "freeOpenBoxCount > BoxAdvertNum",
						shop -> shop.setFreeOpenBoxCount(GlobalConst.BoxAdvertNum + 1),
						shop -> shop.setFreeOpenBoxCount(0));
			}

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "lastFreeOpenBoxTime < 0",
					shop -> shop.setLastFreeOpenBoxTime(-1),
					shop -> shop.setLastFreeOpenBoxTime(0));

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "heishiRefreshTimes < 0",
					shop -> shop.getHeishiRefreshTimesMap().setValue(heishiShopId, -1),
					shop -> shop.getHeishiRefreshTimesMap().clear());

			int syntheticPassId = 999_901;
			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "fundPassRewardsMap null 列表引用",
					shop -> shop.getFundPassRewardsMap().put(syntheticPassId, null),
					shop -> shop.getFundPassRewardsMap().remove(syntheticPassId));

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "fundPassRewardsMap 含 null 元素",
					shop -> shop.getFundPassRewardsMap().put(syntheticPassId, new ArrayList<>(Arrays.asList((Integer) null))),
					shop -> shop.getFundPassRewardsMap().remove(syntheticPassId));

			verifyShopIllegalStateAtAllTriggers(ctx, spi, shopHandler, "fundPassRewardsMap 含重复奖励 ID",
					shop -> shop.getFundPassRewardsMap().put(syntheticPassId, new ArrayList<>(Arrays.asList(101, 101))),
					shop -> shop.getFundPassRewardsMap().remove(syntheticPassId));

			// 验证失败请求（抛出 LogicException 或回包非零错误码）若留下模块非法态仍被拦截（F-CTL-10），
			// 而干净失败请求不误报、且已有 ArchitectureInvariantError 异常不被二次覆盖
			ctx.runInMailbox(player -> {
				IProtocol<?> proto = new ProtobufProtocol(
						PbProtocol.ShopItemListRequest_15000001,
						ShopItemListRequest_15000001.newBuilder().setShopId(1).build(), 1);
				// 健康状态下的失败请求不得误报
				RequestInvariantAuditor.RequestAuditSession cleanFail = RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
				RequestInvariantAuditor.markInvokerEntered(true);
				Assertions.assertDoesNotThrow(
						() -> RequestInvariantAuditor.endRequestAndVerify(cleanFail, new LogicException(ErrorMsgEnum.unknown.getId())),
						"健康玩家抛出业务异常的失败请求不得误报");

				player.getShopModule().setFreeOpenBoxCount(-1);
				try {
					RequestInvariantAuditor.RequestAuditSession s1 = RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
					RequestInvariantAuditor.markInvokerEntered(true);
					ArchitectureInvariantError logicFailErr = Assertions.assertThrows(
							ArchitectureInvariantError.class,
							() -> RequestInvariantAuditor.endRequestAndVerify(s1, new LogicException(ErrorMsgEnum.unknown.getId())),
							"抛出业务异常却遗留模块非法态的半截事务必须触发 MODULE_INVARIANT_VIOLATION");
					Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, logicFailErr.getInvariantCode());

					RequestInvariantAuditor.RequestAuditSession s2 = RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
					RequestInvariantAuditor.markInvokerEntered(true);
					RequestInvariantAuditor.recordOutboundPacket(
							playerId, PbProtocol.ShopItemListResponse_15000002, 1,
							ShopItemListResponse_15000002.getDefaultInstance().toByteArray(),
							ErrorMsgEnum.request_parameter_error.getId());
					ArchitectureInvariantError errCodeFailErr = Assertions.assertThrows(
							ArchitectureInvariantError.class,
							() -> RequestInvariantAuditor.endRequestAndVerify(s2, null),
							"回包非零错误码却遗留模块非法态的半截事务必须触发 MODULE_INVARIANT_VIOLATION");
					Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, errCodeFailErr.getInvariantCode());

					// 请求已抛出 ArchitectureInvariantError 时不得触发二次模块检查覆盖原根因
					RequestInvariantAuditor.RequestAuditSession s3 = RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
					RequestInvariantAuditor.markInvokerEntered(true);
					ArchitectureInvariantError primaryArchErr = new ArchitectureInvariantError(
							"PRIMARY_ROOT_CAUSE", playerId, "original failure");
					Assertions.assertDoesNotThrow(
							() -> RequestInvariantAuditor.endRequestAndVerify(s3, primaryArchErr),
							"已存在 ArchitectureInvariantError 根因时失败收尾不得再抛二次 MODULE_INVARIANT_VIOLATION 覆盖原错");

					// R2-CTL-01：请求已抛出致命 VirtualMachineError（如 StackOverflowError）时必须直接放行，严禁降级覆盖为 ArchitectureInvariantError
					RequestInvariantAuditor.RequestAuditSession s4 = RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
					RequestInvariantAuditor.markInvokerEntered(true);
					Assertions.assertDoesNotThrow(
							() -> RequestInvariantAuditor.endRequestAndVerify(s4, new StackOverflowError("simulated SOE")),
							"抛出致命 VirtualMachineError 时 endRequestAndVerify 必须直接短路放行");
				} finally {
					player.getShopModule().setFreeOpenBoxCount(0);
				}
			});

			// 验证自定义模块抛 AssertionError / IllegalStateException 统一包装、自定义 ArchitectureInvariantError 原错穿透、未初始化模块跳过
			Player player = ctx.getPlayer();
			String customKey = "test.custom.invariant.probe";
			try {
				ThrowingInvariantModule assertionModule = new ThrowingInvariantModule(
						() -> {
							throw new AssertionError("raw assertion failure");
						});
				registerRawModule(ctx, customKey, assertionModule, true);
				ArchitectureInvariantError wrappedAssertion = Assertions.assertThrows(
						ArchitectureInvariantError.class, () -> spi.assertEntityInvariants(playerId));
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
						wrappedAssertion.getInvariantCode());
				Assertions.assertInstanceOf(AssertionError.class, wrappedAssertion.getCause());

				ThrowingInvariantModule illegalStateModule = new ThrowingInvariantModule(
						() -> {
							throw new IllegalStateException("raw illegal state");
						});
				registerRawModule(ctx, customKey, illegalStateModule, true);
				ArchitectureInvariantError wrappedRuntime = Assertions.assertThrows(
						ArchitectureInvariantError.class, () -> spi.assertEntityInvariants(playerId));
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
						wrappedRuntime.getInvariantCode());
				Assertions.assertInstanceOf(IllegalStateException.class, wrappedRuntime.getCause());

				ArchitectureInvariantError customInvariant = new ArchitectureInvariantError(
						"CUSTOM_DOMAIN_INVARIANT", playerId, "custom invariant detail");
				ThrowingInvariantModule customErrModule = new ThrowingInvariantModule(() -> {
					throw customInvariant;
				});
				registerRawModule(ctx, customKey, customErrModule, true);
				ArchitectureInvariantError passthrough = Assertions.assertThrows(
						ArchitectureInvariantError.class, () -> spi.assertEntityInvariants(playerId));
				Assertions.assertSame(customInvariant, passthrough, "自定义 ArchitectureInvariantError 必须原错穿透不二次包装");

				ThrowingInvariantModule uninitializedModule = new ThrowingInvariantModule(() -> {
					throw new AssertionError("should never run on uninitialized module");
				});
				registerRawModule(ctx, customKey, uninitializedModule, false);
				Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId),
						"未初始化模块不得触发 checkModuleInvariants");
				int uninitCount = ctx.callInMailbox(p -> uninitializedModule.getInvocationCount());
				Assertions.assertEquals(0, uninitCount);
			} finally {
				ctx.runInMailbox(p -> p.getModules().remove(customKey));
			}

			// 验证 DEV（WARN_ONLY）模式遍历双违背模块均被检查且不中断请求与快照，同时验证写越界违背不可降级
			String warnKey1 = "test.warn.probe.1";
			String warnKey2 = "test.warn.probe.2";
			AtomicInteger warnCalls1 = new AtomicInteger();
			AtomicInteger warnCalls2 = new AtomicInteger();
			ThrowingInvariantModule warnModule1 = new ThrowingInvariantModule(() -> {
				warnCalls1.incrementAndGet();
				throw new IllegalStateException("warn violation 1");
			});
			ThrowingInvariantModule warnModule2 = new ThrowingInvariantModule(() -> {
				warnCalls2.incrementAndGet();
				throw new ArchitectureInvariantError("CUSTOM_WARN_CODE", playerId, "warn violation 2");
			});
			try {
				registerRawModule(ctx, warnKey1, warnModule1, true);
				registerRawModule(ctx, warnKey2, warnModule2, true);
				switchRunMode(RunMode.DEV);

				ctx.runInMailbox(p -> {
					IProtocol<?> proto = new ProtobufProtocol(
							PbProtocol.ShopItemListRequest_15000001,
							ShopItemListRequest_15000001.newBuilder().setShopId(1).build(), 1);
					RequestInvariantAuditor.RequestAuditSession s = RequestInvariantAuditor.beginRequest(shopHandler, p, proto);
					RequestInvariantAuditor.markInvokerEntered(true);
					Assertions.assertDoesNotThrow(() -> RequestInvariantAuditor.endRequestAndVerify(s, null),
							"DEV WARN_ONLY 下请求收尾不变量违背不得抛异常");
				});
				Assertions.assertEquals(1, warnCalls1.get(), "WARN_ONLY 必须检查第一个违背模块");
				Assertions.assertEquals(1, warnCalls2.get(), "WARN_ONLY 必须继续检查第二个违背模块而不提前中断");

				Assertions.assertDoesNotThrow(() -> PlayerDataSnapshotTestBridge.capture(player),
						"DEV WARN_ONLY 下快照捕获遇到普通不变量违背不得抛异常");
				Assertions.assertEquals(2, warnCalls1.get(), "快照捕获在 WARN_ONLY 下也必须检查第一个模块");
				Assertions.assertEquals(2, warnCalls2.get(), "快照捕获在 WARN_ONLY 下也必须检查第二个模块");

				// 写越界违背在 WARN_ONLY 下不可降级，必须强制抛出 MAILBOX_WRITE_VIOLATION
				ThrowingInvariantModule writeViolationModule = new ThrowingInvariantModule(() -> {
					throw new ArchitectureInvariantError(
							ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, playerId, "illegal write in invariant");
				});
				registerRawModule(ctx, warnKey1, writeViolationModule, true);
				ArchitectureInvariantError writeErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> PlayerDataSnapshotTestBridge.capture(player),
						"MAILBOX_WRITE_VIOLATION 在 WARN_ONLY 模式下必须不可降级仍抛出");
				Assertions.assertEquals(ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION, writeErr.getInvariantCode());
			} finally {
				switchRunMode(RunMode.TEST);
				ctx.runInMailbox(p -> {
					p.getModules().remove(warnKey1);
					p.getModules().remove(warnKey2);
				});
			}
		}
	}

	/**
	 * TC-ZBK-06：生产、压测与 runMode == null 三种禁止模式下绝对零调用短路，
	 * 以及本服薄适配层全部公开入口 Fail-Closed 验证。
	 */
	@Test
	public void testProductionAndPressureShortCircuitAndHostFailClosed() throws Exception {
		long playerId = ORACLE_SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122906L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			Player player = ctx.getPlayer();
			GameBaseHandler shopHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(SHOP_MODULE_ID);
			Assertions.assertNotNull(shopHandler);

			String probeKey = "test.prod.shortcircuit.probe";
			AtomicInteger probeCalls = new AtomicInteger();
			ThrowingInvariantModule probe = new ThrowingInvariantModule(probeCalls::incrementAndGet);
			registerRawModule(ctx, probeKey, probe, true);

			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter();
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<Integer> protoAdapter = new HostProtocolAndViewAdapter<>(
					ctx, scopeAdapter, (allInfo, ignoredSpi) -> 0);

			try {
				for (RunMode mode : Arrays.asList(RunMode.PRODUCTION, RunMode.PRESSURE, null)) {
					int beforeCount = probeCalls.get();
					RunModeSnapshot saved = applyServerRunModeForTest(mode);
					try {
						IProtocol<?> proto = new ProtobufProtocol(
								PbProtocol.ShopItemListRequest_15000001,
								ShopItemListRequest_15000001.newBuilder().setShopId(1).build(), 1);
						RequestInvariantAuditor.RequestAuditSession session =
								RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
						Assertions.assertNull(session, "禁止模式下 beginRequest 必须返回 null: mode=" + mode);
						RequestInvariantAuditor.endRequestAndVerify(session, null);
						RequestInvariantAuditor.verifyModuleInvariants(player, "FORBIDDEN_MODE_TEST");
						RequestInvariantAuditor.verifyModuleInvariants(
								player, GuardEnforcementMode.FAIL_FAST, "FORBIDDEN_MODE_TEST", 0);
						PlayerDataSnapshotTestBridge.capture(player);

						Assertions.assertEquals(beforeCount, probeCalls.get(),
								"禁止模式下 checkModuleInvariants 调用计数必须严格为 0: mode=" + mode);

						// 逐一验证 host 薄适配层全部 12 个公开入口均首行 Fail-Closed
						assertHostModeForbidden(clockAdapter::nowMillis, mode, "nowMillis");
						assertHostModeForbidden(() -> clockAdapter.advanceMillis(1000L), mode, "advanceMillis");
						assertHostModeForbidden(() -> clockAdapter.setFixedTimeMillis(BASE_CLOCK_EPOCH_MILLIS),
								mode, "setFixedTimeMillis");
						assertHostModeForbidden(clockAdapter::clearFixedTime, mode, "clearFixedTime");
						assertHostModeForbidden(() -> clockAdapter.resetSeed(123L), mode, "resetSeed");

						assertHostModeForbidden(
								() -> scopeAdapter.callInEntityScope(playerId, () -> "ok"),
								mode, "callInEntityScope");
						assertHostModeForbidden(() -> scopeAdapter.evictEntity(playerId), mode, "evictEntity");

						ShopItemListRequest_15000001 listReq = ShopItemListRequest_15000001.newBuilder()
								.setShopId(1).build();
						assertHostModeForbidden(
								() -> protoAdapter.sendProtocol(playerId, PbProtocol.ShopItemListRequest_15000001, listReq),
								mode, "sendProtocol");
						assertHostModeForbidden(
								() -> protoAdapter.sendProtocolConcurrent(
										playerId, PbProtocol.ShopItemListRequest_15000001, listReq, 2),
								mode, "sendProtocolConcurrent");
						assertHostModeForbidden(
								() -> protoAdapter.captureReloginFullView(playerId),
								mode, "captureReloginFullView");
						assertHostModeForbidden(
								() -> protoAdapter.coldReloadAndCaptureFullView(playerId),
								mode, "coldReloadAndCaptureFullView");
						assertHostModeForbidden(
								() -> protoAdapter.assertEntityInvariants(playerId),
								mode, "assertEntityInvariants");
					} finally {
						restoreServerRunMode(saved);
					}
				}
			} finally {
				ctx.runInMailbox(p -> p.getModules().remove(probeKey));
			}
		}
	}

	/**
	 * TC-ZBK-07：S8 五大轻量 SPI 与 view 引擎零业务耦合静态防线、反射签名锁定，
	 * 以及差分边界、双差与兜底标记、固定时钟、并发分发与幂等驱逐自检。
	 */
	@Test
	public void testSpiAndViewPackageZeroBusinessCoupling() throws Exception {
		// S8 物理瘦身防回流：宿主 guard/spi 必须已清空、guard/view 仅保留测试入口，通用引擎全部源自 zero-bug-game-kit
		Path hostViewDir = resolveGuardTestPackageDir("view");
		Path hostSpiDir = hostViewDir.getParent().resolve("spi");
		Assertions.assertFalse(Files.exists(hostSpiDir),
				"S8 物理瘦身后宿主不应再保留重复 guard/spi 目录: " + hostSpiDir);
		List<Path> localViewEngineFiles = listJavaFilesExcluding(hostViewDir, Set.of("ClientViewOraclePlatformTest.java"));
		Assertions.assertTrue(localViewEngineFiles.isEmpty(),
				"S8 物理瘦身后宿主 guard/view 仅保留测试入口类，不得残留重复引擎文件: " + localViewEngineFiles);

		Assertions.assertTrue(ClockAndRngSpi.class.getName().startsWith("io.agentsop.zerobug.spi."),
				"ClockAndRngSpi 必须来自独立组件库 io.agentsop.zerobug.spi");
		Assertions.assertTrue(ClientViewEquivalenceOracle.class.getName().startsWith("io.agentsop.zerobug.view."),
				"ClientViewEquivalenceOracle 必须来自独立组件库 io.agentsop.zerobug.view");

		Path kitRoot = resolveZeroBugKitMainSourceDir();
		List<Path> spiFiles = listJavaFilesExcluding(kitRoot.resolve("spi"), Set.of());
		List<Path> viewEngineFiles = listJavaFilesExcluding(kitRoot.resolve("view"), Set.of());
		Assertions.assertTrue(spiFiles.size() >= 6, "zero-bug-game-kit spi 包应包含至少 6 个源码文件");
		Assertions.assertEquals(4, viewEngineFiles.size(), "zero-bug-game-kit view 包应精确包含 4 个引擎源码文件");

		List<Path> allProtectedFiles = new ArrayList<>();
		allProtectedFiles.addAll(spiFiles);
		allProtectedFiles.addAll(viewEngineFiles);
		for (Path javaFile : allProtectedFiles) {
			verifyZeroBusinessCouplingInSource(javaFile);
		}

		// 通过反射核验 5 大 SPI 与 ProtocolDispatchResult 精确方法签名
		verifySpiSignatures();

		// 校验 ProtocolDispatchResult 拒绝含 null 推送并保证不可变
		List<Message> listWithNull = new ArrayList<>();
		listWithNull.add(null);
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ProtocolDispatchResult(1, 0, null, listWithNull),
				"ProtocolDispatchResult.pushes 含 null 元素必须抛 IllegalArgumentException");
		ProtocolDispatchResult cleanDispatch = new ProtocolDispatchResult(1, 0, null, List.of());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> cleanDispatch.pushes().add(ShopItemListRequest_15000001.getDefaultInstance()),
				"ProtocolDispatchResult.pushes 必须不可变");

		// 校验 DefaultStructuralViewDiffer：异构键排序、Protobuf map 字段无序等价、循环引用与 MAX_DIFF_DEPTH=32
		ClientViewDiffer<Object> differ = ClientViewDiffer.structuralDefault();

		Map<Object, Object> heteroLeft = new LinkedHashMap<>();
		heteroLeft.put(1, "int-val");
		heteroLeft.put("1", "str-val-left");
		Map<Object, Object> heteroRight = new LinkedHashMap<>();
		heteroRight.put("1", "str-val-right");
		heteroRight.put(1, "int-val");
		List<String> heteroDiffs = differ.diff(heteroLeft, heteroRight);
		Assertions.assertEquals(1, heteroDiffs.size(), "异构键 Integer(1) 与 String(1) 不得碰撞: " + heteroDiffs);
		Assertions.assertTrue(heteroDiffs.get(0).contains("String:1"), "差异路径应标注键类型: " + heteroDiffs);

		PlayerAllInfo protoMapA = PlayerAllInfo.newBuilder()
				.putHeishiFreshTimes(2, 1)
				.putHeishiFreshTimes(5, 3)
				.build();
		PlayerAllInfo protoMapB = PlayerAllInfo.newBuilder()
				.putHeishiFreshTimes(5, 3)
				.putHeishiFreshTimes(2, 1)
				.build();
		Assertions.assertTrue(differ.diff(protoMapA, protoMapB).isEmpty(),
				"Protobuf map 字段不同插入顺序应语义等价");
		PlayerAllInfo protoMapC = PlayerAllInfo.newBuilder()
				.putHeishiFreshTimes(5, 4)
				.putHeishiFreshTimes(2, 1)
				.build();
		List<String> protoMapDiffs = differ.diff(protoMapA, protoMapC);
		Assertions.assertEquals(1, protoMapDiffs.size());
		Assertions.assertTrue(protoMapDiffs.get(0).contains("heishiFreshTimes[Integer:5]"),
				"Protobuf map 差异应定位精确键路径: " + protoMapDiffs);

		Map<String, Object> cycleA = new HashMap<>();
		cycleA.put("self", cycleA);
		Map<String, Object> cycleB = new HashMap<>();
		cycleB.put("self", cycleB);
		Assertions.assertTrue(differ.diff(cycleA, cycleB).isEmpty(), "同构循环引用应安全终止且判等");
		Map<String, Object> nonCycle = new HashMap<>();
		nonCycle.put("self", new HashMap<>());
		List<String> cycleDiffs = differ.diff(cycleA, nonCycle);
		Assertions.assertFalse(cycleDiffs.isEmpty(), "循环图与非循环图应产出差异且不栈溢出");

		Map<String, Object> deepLeft = buildNestedMap(ClientViewDiffer.DefaultStructuralViewDiffer.MAX_DIFF_DEPTH + 4, "L");
		Map<String, Object> deepRight = buildNestedMap(ClientViewDiffer.DefaultStructuralViewDiffer.MAX_DIFF_DEPTH + 4, "R");
		List<String> deepDiffs = differ.diff(deepLeft, deepRight);
		Assertions.assertTrue(deepDiffs.stream().anyMatch(d -> d.contains("<maxDepth>")),
				"超过 MAX_DIFF_DEPTH=32 应产出 <maxDepth> 截断条目: " + deepDiffs);

		// AVS-06：基本类型数组与装箱数组不可误判全等；第 32 层嵌套空 Protobuf 消息不应误报 <maxDepth>
		List<String> arrayTypeDiffs = differ.diff(new int[] { 1, 2 }, new Integer[] { 1, 2 });
		Assertions.assertFalse(arrayTypeDiffs.isEmpty(),
				"基本类型数组 int[] 与装箱数组 Integer[] 必须检出组件类型差异");
		Map<String, Object> exactDepthLeft = buildNestedMapWithLeaf(
				ClientViewDiffer.DefaultStructuralViewDiffer.MAX_DIFF_DEPTH, PlayerAllInfo.getDefaultInstance());
		Map<String, Object> exactDepthRight = buildNestedMapWithLeaf(
				ClientViewDiffer.DefaultStructuralViewDiffer.MAX_DIFF_DEPTH, PlayerAllInfo.getDefaultInstance());
		List<String> emptyProtoAtDepthDiffs = differ.diff(exactDepthLeft, exactDepthRight);
		Assertions.assertTrue(emptyProtoAtDepthDiffs.isEmpty(),
				"恰好位于 MAX_DIFF_DEPTH 的全空 Protobuf 消息等价比对不应误报 <maxDepth>: " + emptyProtoAtDepthDiffs);

		// 校验 TreeMap / TreeSet 与含异构键/null 键的 HashMap / HashSet 比较不抛 CCE/NPE 并产出可读差异
		TreeMap<Integer, String> orderedMap = new TreeMap<>();
		orderedMap.put(1, "same");
		Map<Object, Object> mixedMap = new HashMap<>();
		mixedMap.put(1, "same");
		mixedMap.put("1", "hetero-str");
		mixedMap.put(null, "null-key-val");
		List<String> treeVsHashDiffs = Assertions.assertDoesNotThrow(
				() -> differ.diff(orderedMap, mixedMap),
				"TreeMap 与含异构键及 null 键的 HashMap 比对不得抛出 ClassCastException 或 NullPointerException");
		Assertions.assertTrue(treeVsHashDiffs.stream().anyMatch(d -> d.contains("String:1")),
				"差异应包含异构 String 键: " + treeVsHashDiffs);
		Assertions.assertTrue(treeVsHashDiffs.stream().anyMatch(d -> d.contains("<null>")),
				"差异应包含 null 键: " + treeVsHashDiffs);

		TreeSet<Integer> orderedSet = new TreeSet<>();
		orderedSet.add(1);
		Set<Object> mixedSet = new HashSet<>();
		mixedSet.add(1);
		mixedSet.add("1");
		mixedSet.add(null);
		List<String> treeSetDiffs = Assertions.assertDoesNotThrow(
				() -> differ.diff(orderedSet, mixedSet),
				"TreeSet 与含异构元素及 null 的 HashSet 比对不得抛出 ClassCastException 或 NullPointerException");
		Assertions.assertEquals(2, treeSetDiffs.size(), "Set 差异应精确检出 2 个多余元素: " + treeSetDiffs);

		// 校验双差标记（A != B && B != C）、VIEW_A_VS_C_MISMATCH 兜底分支与自定义 differ 返回 null 的 Fail-Fast
		verifyOracleDualAndFallbackDiagnosticTags();
		ProtocolAndViewSpi<String> nullDiffSpi = new StubViewSpi<>("VIEW_A", "VIEW_A");
		ClientViewEquivalenceOracle<String> nullDiffOracle = new ClientViewEquivalenceOracle<>(
				nullDiffSpi, (cur, msgId, req, res) -> cur, (left, right) -> null);
		nullDiffOracle.initialize(1003L, "VIEW_A");
		Assertions.assertThrows(NullPointerException.class, nullDiffOracle::verifyTriStateEquivalence,
				"自定义 differ 返回 null 必须抛出 NullPointerException，禁止静默视作等价假绿灯");

		// 校验 HostClockAndRngAdapter 固定时钟生命周期及外部固定时钟激活时的 advanceMillis Fail-Fast
		HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter();
		try {
			clockAdapter.setFixedTimeMillis(BASE_CLOCK_EPOCH_MILLIS);
			Assertions.assertTrue(DateUtil.isFixedClockActive());
			Assertions.assertEquals(BASE_CLOCK_EPOCH_MILLIS, clockAdapter.nowMillis());
			clockAdapter.setFixedTimeMillis(BASE_CLOCK_EPOCH_MILLIS + 5_000L);
			Assertions.assertEquals(BASE_CLOCK_EPOCH_MILLIS + 5_000L, clockAdapter.nowMillis(),
					"同实例重复 setFixedTimeMillis 应原地更新而不触发重复 CAS 错误");
			clockAdapter.advanceMillis(2_500L);
			Assertions.assertEquals(BASE_CLOCK_EPOCH_MILLIS + 7_500L, clockAdapter.nowMillis());
		} finally {
			clockAdapter.clearFixedTime();
		}
		Assertions.assertFalse(DateUtil.isFixedClockActive(), "clearFixedTime 后应精准卸载固定时钟");

		LongSupplier externalFixedClock = () -> BASE_CLOCK_EPOCH_MILLIS;
		DateUtil.setFixedClock(externalFixedClock);
		try {
			IllegalStateException extErr = Assertions.assertThrows(
					IllegalStateException.class,
					() -> clockAdapter.advanceMillis(1_000L),
					"存在外部固定时钟时调用 advanceMillis 必须快速失败");
			Assertions.assertTrue(
					extErr.getMessage() != null && extErr.getMessage().contains("EXTERNAL_FIXED_CLOCK_ACTIVE"),
					"异常消息应包含 EXTERNAL_FIXED_CLOCK_ACTIVE: " + extErr.getMessage());
		} finally {
			DateUtil.clearFixedClock(externalFixedClock);
		}

		// 校验 HostProtocolAndViewAdapter#sendProtocolConcurrent(concurrency=4) 与 HostActorScopeAdapter#evictEntity 幂等
		long playerId = ORACLE_SANDBOX_BASE_ID + 7L;
		HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, 2026122907L, BASE_CLOCK_EPOCH_MILLIS)) {
			initializeShopSandbox(ctx);
			HostProtocolAndViewAdapter<Integer> protoAdapter = new HostProtocolAndViewAdapter<>(
					ctx, scopeAdapter, (allInfo, ignoredSpi) -> 0);

			ShopItemListRequest_15000001 listReq = ShopItemListRequest_15000001.newBuilder().setShopId(1).build();
			List<ProtocolDispatchResult> concurrentResults = protoAdapter.sendProtocolConcurrent(
					playerId, PbProtocol.ShopItemListRequest_15000001, listReq, 4);
			Assertions.assertEquals(4, concurrentResults.size(), "并发度 4 必须返回 4 条分发结果");
			for (ProtocolDispatchResult res : concurrentResults) {
				Assertions.assertEquals(0, res.errorCode(), "并发只读查询均应成功");
				Assertions.assertInstanceOf(ShopItemListResponse_15000002.class, res.response());
			}

			// 连续两次 evictEntity 必须幂等，且随后 try-with-resources close() 不抛异常
			scopeAdapter.evictEntity(playerId);
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(playerId), "驱逐后玩家应从 PlayerManager 移除");
			Assertions.assertDoesNotThrow(() -> scopeAdapter.evictEntity(playerId), "重复驱逐已释放玩家必须幂等");
		}
	}

	// ==================== 商店 0x15 视图模型与折叠辅助 ====================

	/**
	 * 商店模块规范化客户端视图快照。
	 * 仅存于测试校准类内部，避免污染通用 view 引擎的零业务耦合边界。
	 */
	record ShopClientView(
			Map<Integer, Long> assets,
			Map<Integer, Long> items,
			Map<Integer, List<Integer>> fundPass,
			Map<Integer, Integer> heishiFreshTimes,
			int nextFreeOpenBoxTime,
			Map<Integer, Map<Integer, Integer>> shopItemBuyTimes) {
	}

	/** 真实 transient 持久化反例佐证视图 */
	record TransientProbeView(int durableCounter, int volatileCounter) {
	}

	/** 动态选样出的资源付费限购商品 */
	private record ShopBuySample(int shopId, int itemId, int costResourceId, int costAmount, int quota) {
	}

	/** 动态选样出的含限购配额商店商品 */
	private record ShopItemSample(int shopId, int itemId, int quota) {
	}

	/** 动态选样出的可领取通行证奖励 */
	private record FundPassRewardSample(int passId, int rewardConfigId, int expType, int requiredLevel) {
	}

	/**
	 * 确保内存 GlobalConst.BoxRandomId 指向 RandomGiven 配表中真实存在的掉落 ID（测试结束在 @AfterEach 无条件还原）。
	 * 兼容当前配表保留旧合并游戏 BoxRandomId（60001..60010）但 RandomGiven 表已清理旧 ID 的场景。
	 */
	private static void ensureValidBoxRandomConfig() {
		RandomGivenManager rgm = RandomGivenManager.instance();
		if (rgm == null) {
			return;
		}
		if (GlobalConst.BoxRandomId != null && GlobalConst.BoxRandomId.length > 0) {
			boolean allValid = true;
			for (int[] row : GlobalConst.BoxRandomId) {
				if (row == null || row.length < 2 || rgm.getNullable(row[1]) == null) {
					allValid = false;
					break;
				}
			}
			if (allValid) {
				return;
			}
		}
		RandomGivenConfig chosen = null;
		for (RandomGivenConfig cfg : rgm.list()) {
			if (cfg.MustGiven != null && cfg.MustGiven.length > 0
					&& (cfg.FixedNumRandomDrop == null || cfg.FixedNumRandomDrop.length == 0)
					&& (cfg.RandomNumber == null || cfg.RandomNumber.length == 0)) {
				chosen = cfg;
				break;
			}
		}
		if (chosen == null && !rgm.list().isEmpty()) {
			chosen = rgm.list().iterator().next();
		}
		if (chosen != null) {
			GlobalConst.BoxRandomId = new int[][] { { 1, chosen.ID }, { 999, chosen.ID } };
		}
	}

	private static void initializeShopSandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(player -> {
			ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
			PlayerWriteGuard.run(player, () -> {
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Shop);
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Passport);
				// 离线单测无 Spring 容器时广播全局 LoginFinish 会触碰未注入 TagSystem，直接向 ShopModule 派发以确保通行证初始化
				player.getShopModule().handleEvent(new PlayerEvent(EventTypeEnum.LoginFinish, player));
			});
		});
	}

	private static HostProtocolAndViewAdapter<ShopClientView> createShopViewAdapter(
			PlayerStatefulContext ctx,
			ActorScopeSpi scopeAdapter,
			Set<Integer> trackedShopIds) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractShopView(allInfo, spi, ctx.getPlayerId(), trackedShopIds));
	}

	private static ShopClientView extractShopView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<ShopClientView> spi,
			long entityId,
			Set<Integer> trackedShopIds) {
		TreeMap<Integer, Long> assets = new TreeMap<>(allInfo.getAssetsMap());

		TreeMap<Integer, Long> items = new TreeMap<>();
		for (ItemInfo info : allInfo.getItemsList()) {
			long merged = items.getOrDefault(info.getId(), 0L) + info.getCount();
			if (merged > 0L) {
				items.put(info.getId(), merged);
			}
		}

		TreeMap<Integer, List<Integer>> fundPass = new TreeMap<>();
		for (FundPassInfo fp : allInfo.getFundPassList()) {
			List<Integer> sortedIds = new ArrayList<>(fp.getRewardIdsList());
			Collections.sort(sortedIds);
			fundPass.put(fp.getId(), sortedIds);
		}

		TreeMap<Integer, Integer> heishiFreshTimes = new TreeMap<>();
		for (Map.Entry<Integer, Integer> entry : allInfo.getHeishiFreshTimesMap().entrySet()) {
			if (entry.getValue() != null && entry.getValue() > 0) {
				heishiFreshTimes.put(entry.getKey(), entry.getValue());
			}
		}

		Map<Integer, Map<Integer, Integer>> shopItemBuyTimes = queryTrackedShopItemLists(spi, entityId, trackedShopIds);
		return new ShopClientView(
				assets,
				items,
				fundPass,
				heishiFreshTimes,
				allInfo.getNextFreeOpenBoxTime(),
				shopItemBuyTimes);
	}

	private static Map<Integer, Map<Integer, Integer>> queryTrackedShopItemLists(
			ProtocolAndViewSpi<?> spi,
			long entityId,
			Set<Integer> trackedShopIds) {
		TreeMap<Integer, Map<Integer, Integer>> result = new TreeMap<>();
		List<Integer> sortedShopIds = new ArrayList<>(trackedShopIds);
		Collections.sort(sortedShopIds);
		for (int shopId : sortedShopIds) {
			ShopItemListRequest_15000001 req = ShopItemListRequest_15000001.newBuilder().setShopId(shopId).build();
			ProtocolDispatchResult res = spi.sendProtocol(entityId, PbProtocol.ShopItemListRequest_15000001, req);
			Assertions.assertEquals(0, res.errorCode(), "按需查询商店商品列表必须成功 shopId=" + shopId);
			Assertions.assertInstanceOf(ShopItemListResponse_15000002.class, res.response());
			ShopItemListResponse_15000002 listResp = (ShopItemListResponse_15000002) res.response();
			TreeMap<Integer, Integer> itemTimes = new TreeMap<>();
			for (ShopItemProto proto : listResp.getItemsList()) {
				itemTimes.put(proto.getItemId(), proto.getBuyTimes());
			}
			result.put(shopId, itemTimes);
		}
		return result;
	}

	private static ShopClientView foldShopView(
			ShopClientView current,
			int requestMsgId,
			Message request,
			ProtocolDispatchResult result,
			Set<Integer> trackedShopIds) {
		if (result.errorCode() != 0) {
			return current;
		}

		TreeMap<Integer, Long> assets = new TreeMap<>(current.assets());
		TreeMap<Integer, Long> items = new TreeMap<>(current.items());
		TreeMap<Integer, List<Integer>> fundPass = new TreeMap<>();
		for (Map.Entry<Integer, List<Integer>> entry : current.fundPass().entrySet()) {
			fundPass.put(entry.getKey(), new ArrayList<>(entry.getValue()));
		}
		TreeMap<Integer, Integer> heishiFreshTimes = new TreeMap<>(current.heishiFreshTimes());
		int nextFreeOpenBoxTime = current.nextFreeOpenBoxTime();
		TreeMap<Integer, Map<Integer, Integer>> shopItemBuyTimes = new TreeMap<>();
		for (Map.Entry<Integer, Map<Integer, Integer>> entry : current.shopItemBuyTimes().entrySet()) {
			shopItemBuyTimes.put(entry.getKey(), new TreeMap<>(entry.getValue()));
		}

		// 先按到达顺序折叠推送包，再折叠业务响应奖励，与服务端先扣费后发奖时序保持一致
		Set<Integer> expOverwrittenAssetIds = new HashSet<>();
		for (Message push : result.pushes()) {
			if (push instanceof cn.game.protocol.protobuf.RewardMsg.GoodsUpdatePush_55003501 updatePush) {
				for (GoodsInfo goods : updatePush.getUpdateList()) {
					int goodsType = ItemHelper.getGoodsType(goods.getId());
					if (goodsType == GoodsTypeEnum.Resource.getId()) {
						// 货币归零在 MapWrapper 中保留 0L 键
						assets.put(goods.getId(), (long) goods.getCount());
					} else if (goodsType == GoodsTypeEnum.Item.getId()) {
						// 道具归零在 AbstractItemModule 中移除键
						if (goods.getCount() > 0) {
							items.put(goods.getId(), (long) goods.getCount());
						} else {
							items.remove(goods.getId());
						}
					}
				}
			} else if (push instanceof PlayerExpLevelPush_01100050 expPush) {
				int expAssetId = expPush.getExpLevel().getId();
				expOverwrittenAssetIds.add(expAssetId);
				assets.put(expAssetId, (long) expPush.getExpLevel().getExp());
			} else if (push instanceof RewardPush_55000501 rewardPush) {
				applyRewardInfos(rewardPush.getRewardsList(), assets, items, expOverwrittenAssetIds);
			} else if (push instanceof RewardShowPush_55002501) {
				// RewardShowPush 按协议契约仅作前端展示，严禁修改本地资产与道具账本
			}
		}

		Message resp = result.response();
		if (resp instanceof ShopItemBuyResponse_15000004 buyResp && request instanceof ShopItemBuyRequest_15000003 buyReq) {
			applyRewardInfos(buyResp.getRewardsList(), assets, items, expOverwrittenAssetIds);
			if (trackedShopIds.contains(buyReq.getShopId())) {
				int delta = Math.max(1, buyReq.getCount());
				Map<Integer, Integer> shopMap = shopItemBuyTimes.computeIfAbsent(
						buyReq.getShopId(), ignored -> new TreeMap<>());
				shopMap.put(buyReq.getItemId(), shopMap.getOrDefault(buyReq.getItemId(), 0) + delta);
			}
		} else if (resp instanceof ShopHeishiRefreshResponse_15000006 refreshResp
				&& request instanceof ShopHeishiRefreshRequest_15000005 refreshReq) {
			int shopId = refreshReq.getShopId();
			heishiFreshTimes.put(shopId, heishiFreshTimes.getOrDefault(shopId, 0) + 1);
			if (trackedShopIds.contains(shopId)) {
				TreeMap<Integer, Integer> refreshed = new TreeMap<>();
				for (ShopItemProto item : refreshResp.getItemsList()) {
					refreshed.put(item.getItemId(), item.getBuyTimes());
				}
				shopItemBuyTimes.put(shopId, refreshed);
			}
		} else if (resp instanceof ShopBoxOpenResponse_15000041 boxResp
				&& request instanceof ShopBoxOpenRequest_15000040 boxReq) {
			applyRewardInfos(boxResp.getRewardsList(), assets, items, expOverwrittenAssetIds);
			if (boxReq.getWatchAds()) {
				nextFreeOpenBoxTime = GlobalConst.BoxAdvertTime * 60 * 60;
			}
		} else if (resp instanceof ShopFundPassBuyResponse_15000031
				&& request instanceof ShopFundPassBuyRequest_15000030 passBuyReq) {
			fundPass.putIfAbsent(passBuyReq.getId(), new ArrayList<>());
		} else if (resp instanceof ShopFundPassRewardResponse_15000033 passResp
				&& request instanceof ShopFundPassRewardRequest_15000032 passReq) {
			applyRewardInfos(passResp.getRewardsList(), assets, items, expOverwrittenAssetIds);
			for (int rewardId : passReq.getIdList()) {
				FundPassRewardsConfig cfg = FundPassRewardsManager.instance().get(rewardId);
				List<Integer> claimed = fundPass.computeIfAbsent(cfg.Index, ignored -> new ArrayList<>());
				if (!claimed.contains(rewardId)) {
					claimed.add(rewardId);
					Collections.sort(claimed);
				}
			}
		}

		return new ShopClientView(assets, items, fundPass, heishiFreshTimes, nextFreeOpenBoxTime, shopItemBuyTimes);
	}

	private static void applyRewardInfos(
			List<RewardInfo> rewards,
			Map<Integer, Long> assets,
			Map<Integer, Long> items,
			Set<Integer> expOverwrittenAssetIds) {
		for (RewardInfo reward : rewards) {
			if (reward.hasAsset()) {
				int assetId = reward.getAsset().getId();
				Asset assetEnum = Asset.getNullable(assetId);
				// 经验类资产由 PlayerExpLevelPush_01100050 绝对覆写，跳过增量累加防双重计数与未知 ID NPE
				if (expOverwrittenAssetIds.contains(assetId) || (assetEnum != null && assetEnum.Type == 2)) {
					continue;
				}
				assets.put(assetId, assets.getOrDefault(assetId, 0L) + reward.getAsset().getCount());
			}
			if (reward.hasItem()) {
				int itemId = reward.getItem().getId();
				long delta = reward.getItem().getCount();
				if (delta > 0L) {
					items.put(itemId, items.getOrDefault(itemId, 0L) + delta);
				}
			}
		}
	}

	private static ShopClientView applyNewDayToShopView(
			ShopClientView previous,
			long deltaSeconds,
			Map<Integer, Map<Integer, Integer>> refreshedShopItems) {
		TreeMap<Integer, Long> assets = new TreeMap<>(previous.assets());
		// 对齐 CurrencyModule#handleEvent(NewDay) 与 GuildModule#handleEvent(NewDay) 跨天资产重置口径
		assets.put(Asset.dailyIntegral.ID, 0L);
		assets.put(Asset.DailyPoint.ID, 0L);
		assets.put(Asset.GuildBargain.ID, 1L);
		assets.put(Asset.GuildQuestPoint.ID, 0L);

		TreeMap<Integer, Long> items = new TreeMap<>(previous.items());
		TreeMap<Integer, List<Integer>> fundPass = new TreeMap<>();
		for (Map.Entry<Integer, List<Integer>> entry : previous.fundPass().entrySet()) {
			fundPass.put(entry.getKey(), new ArrayList<>(entry.getValue()));
		}
		int elapsed = (int) Math.min(Integer.MAX_VALUE, deltaSeconds);
		int decayedCd = Math.max(0, previous.nextFreeOpenBoxTime() - elapsed);

		return new ShopClientView(
				assets,
				items,
				fundPass,
				new TreeMap<>(),
				decayedCd,
				refreshedShopItems);
	}

	// ==================== 动态配表选样与反例断言辅助 ====================

	private static ShopBuySample findResourcePaidShopItem(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(player -> {
			ShopModule shopModule = player.getShopModule();
			for (ShopConfig shopConfig : ShopManager.instance().list()) {
				if (shopConfig.ID == 17) {
					continue;
				}
				List<ShopItem> items = shopModule.getShopItems(shopConfig.ID);
				if (items == null || items.isEmpty()) {
					continue;
				}
				for (ShopItem shopItem : items) {
					ShopItemConfig cfg = ShopItemManager.instance().getNullable(shopItem.getItemId());
					if (cfg == null || cfg.PurchaseParameter == null
							|| cfg.PurchaseParameter.length < 3
							|| cfg.PurchaseParameter[0] != 1
							|| cfg.PurchaseParameter[2] <= 0) {
						continue;
					}
					if (cfg.UnlockCondition > 0 && !PlayerHelper.checkCondition(player, cfg.UnlockCondition)) {
						continue;
					}
					if (!PlayerHelper.checkCondition(player, cfg.BuyCondition)) {
						continue;
					}
					int costResourceId = cfg.PurchaseParameter[1];
					int costAmount = cfg.PurchaseParameter[2];
					if (Asset.getNullable(costResourceId) == null || costAmount > SAFE_PROVISION_CURRENCY / 2) {
						continue;
					}
					return new ShopBuySample(shopConfig.ID, cfg.ID, costResourceId, costAmount, cfg.ShopItemQuota);
				}
			}
			throw new IllegalStateException("正式配表中未找到可用的资源付费商店商品");
		});
	}

	private static ShopItemSample findQuotaShopItem(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(player -> {
			ShopModule shopModule = player.getShopModule();
			for (ShopConfig shopConfig : ShopManager.instance().list()) {
				List<ShopItem> items = shopModule.getShopItems(shopConfig.ID);
				if (items == null || items.isEmpty()) {
					continue;
				}
				for (ShopItem shopItem : items) {
					ShopItemConfig cfg = ShopItemManager.instance().getNullable(shopItem.getItemId());
					if (cfg != null && cfg.ShopItemQuota > 0) {
						return new ShopItemSample(shopConfig.ID, cfg.ID, cfg.ShopItemQuota);
					}
				}
			}
			throw new IllegalStateException("正式配表中未找到带限购配额的商店商品");
		});
	}

	private static int findHeishiShopId() {
		for (ShopConfig shopConfig : ShopManager.instance().list()) {
			if (shopConfig.Type == 2) {
				return shopConfig.ID;
			}
		}
		throw new IllegalStateException("正式配表中未找到 Type=2 的黑市商店配置");
	}

	private static FundPassRewardSample findClaimableFundPassReward(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(player -> {
			Map<Integer, List<Integer>> passMap = player.getShopModule().getFundPassRewardsMap();
			Collection<FundPassRewardsConfig> allRewards = FundPassRewardsManager.instance().list();
			for (FundPassRewardsConfig rewardCfg : allRewards) {
				if (!passMap.containsKey(rewardCfg.Index)) {
					continue;
				}
				FundPassConfig passCfg = FundPassManager.instance().getNullable(rewardCfg.Index);
				if (passCfg == null) {
					continue;
				}
				if (PlayerHelper.checkCondition(player, rewardCfg.Condition)) {
					return new FundPassRewardSample(
							rewardCfg.Index, rewardCfg.ID, passCfg.ExpType, rewardCfg.LvCondition);
				}
			}
			return null;
		});
	}

	private static void provisionResourcesForShopSamples(
			PlayerStatefulContext ctx,
			ShopBuySample buySample,
			FundPassRewardSample fundPassSample) {
		ctx.runInMailbox(player -> PlayerWriteGuard.run(player, () -> {
			if (buySample != null) {
				player.getCurrencyModule().setCount(buySample.costResourceId(), SAFE_PROVISION_CURRENCY);
			}
			player.getCurrencyModule().setCount(Asset.diamond.ID, SAFE_PROVISION_CURRENCY);
			if (fundPassSample != null && fundPassSample.requiredLevel() > 0 && fundPassSample.expType() > 0) {
				int curLv = player.getPlayerModule().getExpLevelMap().getValue(fundPassSample.expType());
				if (curLv < fundPassSample.requiredLevel()) {
					player.getPlayerModule().getExpLevelMap().setValue(
							fundPassSample.expType(), fundPassSample.requiredLevel());
				}
			}
		}));
	}

	private static void assertReloginOmissionDetected(
			HostProtocolAndViewAdapter<ShopClientView> defectiveSpi,
			long playerId,
			ShopClientView expectedViewA,
			Set<Integer> trackedShopIds,
			String expectedFieldName) {
		ClientViewEquivalenceOracle<ShopClientView> defectiveOracle = new ClientViewEquivalenceOracle<>(
				defectiveSpi, (cur, msgId, req, res) -> foldShopView(cur, msgId, req, res, trackedShopIds));
		defectiveOracle.initialize(playerId, expectedViewA);
		QualityInvariantError err = Assertions.assertThrows(
				QualityInvariantError.class,
				defectiveOracle::verifyTriStateEquivalence,
				"重登全量漏填字段必须被三态预言机拦截 field=" + expectedFieldName);
		Assertions.assertEquals(ClientViewEquivalenceOracle.CODE_CLIENT_VIEW_TRI_STATE_MISMATCH, err.getInvariantCode());
		Assertions.assertTrue(err.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B),
				"漏填重登字段应命中 VIEW_A_VS_B_MISMATCH: " + err.getContextSummary());
		Assertions.assertTrue(err.getContextSummary().contains(expectedFieldName),
				"诊断摘要必须精准定位缺失字段 " + expectedFieldName + ": " + err.getContextSummary());
	}

	private static void assertViewBVsCMismatch(QualityInvariantError err, String expectedFieldName) {
		Assertions.assertEquals(
				ClientViewEquivalenceOracle.CODE_CLIENT_VIEW_TRI_STATE_MISMATCH,
				err.getInvariantCode());
		Assertions.assertTrue(err.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C),
				"冷重载丢字段必须命中 VIEW_B_VS_C_MISMATCH: " + err.getContextSummary());
		Assertions.assertFalse(err.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B),
				"内存态一致时不得误标 VIEW_A_VS_B_MISMATCH: " + err.getContextSummary());
		Assertions.assertTrue(err.getContextSummary().contains(expectedFieldName),
				"诊断摘要应指出冷重载丢失字段 " + expectedFieldName + ": " + err.getContextSummary());
	}

	private static void verifyShopIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<?> spi,
			GameBaseHandler shopHandler,
			String caseLabel,
			java.util.function.Consumer<ShopModule> corruptor,
			java.util.function.Consumer<ShopModule> restorer) {
		long playerId = ctx.getPlayerId();
		ctx.runInMailbox(player -> {
			ShopModule shop = player.getShopModule();
			corruptor.accept(shop);
			try {
				// 触发点 A：请求收尾审计 RequestInvariantAuditor#endRequestAndVerify
				IProtocol<?> proto = new ProtobufProtocol(
						PbProtocol.ShopItemListRequest_15000001,
						ShopItemListRequest_15000001.newBuilder().setShopId(1).build(), 1);
				RequestInvariantAuditor.RequestAuditSession session =
						RequestInvariantAuditor.beginRequest(shopHandler, player, proto);
				Assertions.assertNotNull(session, "TEST 模式下应创建请求审计会话");
				RequestInvariantAuditor.markInvokerEntered(true);
				ArchitectureInvariantError reqErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(session, null),
						"请求收尾触发点未拦截非法状态: " + caseLabel);
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, reqErr.getInvariantCode());
				Assertions.assertNull(RequestInvariantAuditor.currentSession(), "异常退出后必须清理 ACTIVE_SESSION");

				// 触发点 B：保存快照前置门禁 PlayerDataSnapshot#capture（同时验证违背时不提前清空 source.modules）
				byte[] sentinelBytes = new byte[] { 1, 2, 3 };
				player.getData().setModules(sentinelBytes);
				ArchitectureInvariantError snapErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> PlayerDataSnapshotTestBridge.capture(player),
						"保存快照触发点未拦截非法状态: " + caseLabel);
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, snapErr.getInvariantCode());
				Assertions.assertSame(sentinelBytes, player.getData().getModules(),
						"快照门禁阻断时不得提前清空 source.getModules(): " + caseLabel);

				// 触发点 C：SPI 主动断言 ProtocolAndViewSpi#assertEntityInvariants
				ArchitectureInvariantError spiErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> spi.assertEntityInvariants(playerId),
						"SPI 主动断言触发点未拦截非法状态: " + caseLabel);
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, spiErr.getInvariantCode());
			} finally {
				restorer.accept(shop);
			}
		});
	}

	private static void registerRawModule(
			PlayerStatefulContext ctx,
			String key,
			BasePlayerModule module,
			boolean initialize) {
		ctx.runInMailbox(player -> {
			if (initialize) {
				module.initDefault(player);
			}
			player.getModules().put(key, module);
		});
	}

	// ==================== 静态包隔离与 SPI 签名核验辅助 ====================

	private static Path resolveZeroBugKitMainSourceDir() {
		Path fromRoot = Path.of(".ai-stack", "zero-bug-game-kit", "src", "main", "java", "io", "agentsop", "zerobug");
		if (Files.isDirectory(fromRoot)) {
			return fromRoot;
		}
		Path fromGameModule = Path.of("..", ".ai-stack", "zero-bug-game-kit", "src", "main", "java", "io", "agentsop", "zerobug");
		if (Files.isDirectory(fromGameModule)) {
			return fromGameModule;
		}
		throw new IllegalStateException("无法定位 .ai-stack/zero-bug-game-kit 主源码目录");
	}

	private static Path resolveGuardTestPackageDir(String subPackage) {
		Path fromRoot = Path.of("game", "src", "test", "java", "cn", "game", "games", "core", "guard", subPackage);
		if (Files.isDirectory(fromRoot)) {
			return fromRoot;
		}
		Path fromGameModule = Path.of("src", "test", "java", "cn", "game", "games", "core", "guard", subPackage);
		if (Files.isDirectory(fromGameModule)) {
			return fromGameModule;
		}
		throw new IllegalStateException("无法定位受保护包目录 subPackage=" + subPackage
				+ "，已尝试 " + fromRoot.toAbsolutePath() + " 与 " + fromGameModule.toAbsolutePath());
	}

	private static List<Path> listJavaFilesExcluding(Path dir, Set<String> excludedFileNames) throws Exception {
		List<Path> files = new ArrayList<>();
		try (Stream<Path> stream = Files.list(dir)) {
			stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java"))
					.filter(p -> !excludedFileNames.contains(p.getFileName().toString()))
					.sorted()
					.forEach(files::add);
		}
		return files;
	}

	private static void verifyZeroBusinessCouplingInSource(Path javaFile) throws Exception {
		String rawSource = Files.readString(javaFile, StandardCharsets.UTF_8);
		String stripped = stripCommentsAndStringLiterals(rawSource);
		String[] lines = stripped.split("\\R");
		for (int i = 0; i < lines.length; i++) {
			int lineNumber = i + 1;
			String trimmed = lines[i].trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			// 仅剥离行首 package 声明片段，保留同行其余代码以防单行内联绕过静态扫描
			String effectiveLine = PACKAGE_DECL_PREFIX_PATTERN.matcher(trimmed).replaceFirst("").trim();
			if (effectiveLine.isEmpty()) {
				continue;
			}
			Assertions.assertFalse(IMPORT_STATIC_PATTERN.matcher(effectiveLine).find(),
					() -> "受保护源码禁止 import static: " + javaFile.getFileName() + ":" + lineNumber);
			Matcher matcher = FORBIDDEN_FQN_PATTERN.matcher(effectiveLine);
			boolean matched = matcher.find();
			String matchedPrefix = matched ? matcher.group() : "";
			Assertions.assertFalse(matched,
					() -> "受保护源码出现受禁包依赖 [" + matchedPrefix + "]: "
							+ javaFile.getFileName() + ":" + lineNumber + " -> " + effectiveLine);
		}
	}

	/**
	 * 使用状态机剥离单行注释、块注释、字符/字符串字面量与 JDK 文本块，保留代码标识符结构供零业务耦合静态扫描使用。
	 */
	private static String stripCommentsAndStringLiterals(String source) {
		StringBuilder out = new StringBuilder(source.length());
		int len = source.length();
		boolean inLineComment = false;
		boolean inBlockComment = false;
		boolean inTextBlock = false;
		boolean inString = false;
		boolean inChar = false;

		for (int i = 0; i < len; i++) {
			char c = source.charAt(i);
			char next = (i + 1 < len) ? source.charAt(i + 1) : '\0';
			char third = (i + 2 < len) ? source.charAt(i + 2) : '\0';
			if (inLineComment) {
				if (c == '\n' || c == '\r') {
					inLineComment = false;
					out.append(c);
				}
				continue;
			}
			if (inBlockComment) {
				if (c == '*' && next == '/') {
					inBlockComment = false;
					// 块注释替换为单空格，防止相邻标识符拼接绕过正则边界检测
					out.append(' ');
					i++;
				} else if (c == '\n' || c == '\r') {
					out.append(c);
				}
				continue;
			}
			if (inTextBlock) {
				if (c == '\\' && i + 1 < len) {
					if (next == '\n' || next == '\r') {
						out.append(next);
					}
					i++;
				} else if (c == '"' && next == '"' && third == '"') {
					inTextBlock = false;
					i += 2;
				} else if (c == '\n' || c == '\r') {
					// 保留文本块内换行符，维持源码行号精确对齐
					out.append(c);
				}
				continue;
			}
			if (inString) {
				if (c == '\\' && i + 1 < len) {
					i++;
				} else if (c == '"') {
					inString = false;
				}
				continue;
			}
			if (inChar) {
				if (c == '\\' && i + 1 < len) {
					i++;
				} else if (c == '\'') {
					inChar = false;
				}
				continue;
			}
			if (c == '/' && next == '/') {
				inLineComment = true;
				i++;
				continue;
			}
			if (c == '/' && next == '*') {
				inBlockComment = true;
				i++;
				continue;
			}
			if (c == '"' && next == '"' && third == '"') {
				inTextBlock = true;
				out.append("\"\"");
				i += 2;
				continue;
			}
			if (c == '"') {
				inString = true;
				out.append("\"\"");
				continue;
			}
			if (c == '\'') {
				inChar = true;
				out.append("''");
				continue;
			}
			out.append(c);
		}
		return out.toString();
	}

	private static void verifySpiSignatures() throws NoSuchMethodException {
		assertMethodSignature(ClockAndRngSpi.class, "nowMillis", long.class);
		assertMethodSignature(ClockAndRngSpi.class, "advanceMillis", void.class, long.class);
		assertMethodSignature(ClockAndRngSpi.class, "setFixedTimeMillis", void.class, long.class);
		assertMethodSignature(ClockAndRngSpi.class, "clearFixedTime", void.class);
		assertMethodSignature(ClockAndRngSpi.class, "resetSeed", void.class, long.class);

		assertMethodSignature(ActorScopeSpi.class, "callInEntityScope", Object.class, long.class, Callable.class);
		assertMethodSignature(ActorScopeSpi.class, "evictEntity", void.class, long.class);

		Assertions.assertTrue(ProtocolDispatchResult.class.isRecord(), "ProtocolDispatchResult 必须为 Java record");
		assertMethodSignature(ProtocolDispatchResult.class, "requestMsgId", int.class);
		assertMethodSignature(ProtocolDispatchResult.class, "errorCode", int.class);
		assertMethodSignature(ProtocolDispatchResult.class, "response", Message.class);
		assertMethodSignature(ProtocolDispatchResult.class, "pushes", List.class);

		assertMethodSignature(ProtocolAndViewSpi.class, "sendProtocol",
				ProtocolDispatchResult.class, long.class, int.class, Message.class);
		assertMethodSignature(ProtocolAndViewSpi.class, "sendProtocolConcurrent",
				List.class, long.class, int.class, Message.class, int.class);
		assertMethodSignature(ProtocolAndViewSpi.class, "captureReloginFullView", Object.class, long.class);
		assertMethodSignature(ProtocolAndViewSpi.class, "coldReloadAndCaptureFullView", Object.class, long.class);
		assertMethodSignature(ProtocolAndViewSpi.class, "assertEntityInvariants", void.class, long.class);

		assertMethodSignature(PersistenceAndFaultSpi.class, "encodeSnapshot", byte[].class, long.class);
		assertMethodSignature(PersistenceAndFaultSpi.class, "decodeAndVerifySnapshot",
				void.class, long.class, byte[].class);
		assertMethodSignature(PersistenceAndFaultSpi.class, "recordFaultCutPoints", int.class, Runnable.class);
		assertMethodSignature(PersistenceAndFaultSpi.class, "runWithFaultAt",
				void.class, int.class, String.class, Runnable.class);

		assertMethodSignature(SwarmConfigSpi.class, "applyMinimalLimits",
				AutoCloseable.class, long.class, Map.class);
	}

	private static void assertMethodSignature(
			Class<?> owner,
			String name,
			Class<?> expectedReturnType,
			Class<?>... paramTypes) throws NoSuchMethodException {
		Method method = owner.getMethod(name, paramTypes);
		Assertions.assertEquals(expectedReturnType, method.getReturnType(),
				owner.getSimpleName() + "#" + name + " 返回类型必须与握手文档一致");
	}

	private static Map<String, Object> buildNestedMap(int depth, String leafValue) {
		return buildNestedMapWithLeaf(depth, leafValue);
	}

	private static Map<String, Object> buildNestedMapWithLeaf(int depth, Object leafValue) {
		Map<String, Object> root = new LinkedHashMap<>();
		Map<String, Object> current = root;
		for (int i = 0; i < depth; i++) {
			Map<String, Object> child = new LinkedHashMap<>();
			current.put("level" + i, child);
			current = child;
		}
		current.put("leaf", leafValue);
		return root;
	}

	private static void verifyOracleDualAndFallbackDiagnosticTags() {
		ProtocolAndViewSpi<String> dualMismatchSpi = new StubViewSpi<>("VIEW_B", "VIEW_C");
		ClientViewEquivalenceOracle<String> dualOracle = new ClientViewEquivalenceOracle<>(
				dualMismatchSpi, (cur, msgId, req, res) -> cur);
		dualOracle.initialize(1001L, "VIEW_A");
		QualityInvariantError dualErr = Assertions.assertThrows(
				QualityInvariantError.class, dualOracle::verifyTriStateEquivalence);
		Assertions.assertTrue(dualErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B),
				"双差场景必须包含 VIEW_A_VS_B_MISMATCH: " + dualErr.getContextSummary());
		Assertions.assertTrue(dualErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C),
				"双差场景必须同时包含 VIEW_B_VS_C_MISMATCH: " + dualErr.getContextSummary());

		ProtocolAndViewSpi<String> fallbackSpi = new StubViewSpi<>("VIEW_B", "VIEW_C");
		ClientViewDiffer<String> nonTransitiveDiffer = (left, right) -> {
			if ("VIEW_A".equals(left) && "VIEW_C".equals(right)) {
				return List.of("root: non-transitive diff");
			}
			return List.of();
		};
		ClientViewEquivalenceOracle<String> fallbackOracle = new ClientViewEquivalenceOracle<>(
				fallbackSpi, (cur, msgId, req, res) -> cur, nonTransitiveDiffer);
		fallbackOracle.initialize(1002L, "VIEW_A");
		QualityInvariantError fallbackErr = Assertions.assertThrows(
				QualityInvariantError.class, fallbackOracle::verifyTriStateEquivalence);
		Assertions.assertTrue(fallbackErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_C),
				"非传递差分器兜底分支必须标记 VIEW_A_VS_C_MISMATCH: " + fallbackErr.getContextSummary());

		// AVS-05：即使 View A == View B == View C，冷重载重建实例后必须复核 assertEntityInvariants 以检出非视图内生状态腐化
		AtomicInteger invariantChecks = new AtomicInteger();
		boolean[] coldReloaded = new boolean[] { false };
		ProtocolAndViewSpi<String> postReloadCorruptSpi = new ProtocolAndViewSpi<>() {
			@Override
			public ProtocolDispatchResult sendProtocol(long entityId, int msgId, Message request) {
				return new ProtocolDispatchResult(msgId, 0, null, List.of());
			}

			@Override
			public List<ProtocolDispatchResult> sendProtocolConcurrent(long entityId, int msgId, Message request, int concurrency) {
				return List.of();
			}

			@Override
			public String captureReloginFullView(long entityId) {
				return "SAME_VIEW";
			}

			@Override
			public String coldReloadAndCaptureFullView(long entityId) {
				coldReloaded[0] = true;
				return "SAME_VIEW";
			}

			@Override
			public void assertEntityInvariants(long entityId) {
				invariantChecks.incrementAndGet();
				if (coldReloaded[0]) {
					throw new ArchitectureInvariantError(
							RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
							entityId,
							"post-cold-reload non-view state corrupted");
				}
			}
		};
		ClientViewEquivalenceOracle<String> postReloadOracle = new ClientViewEquivalenceOracle<>(
				postReloadCorruptSpi, (cur, msgId, req, res) -> cur);
		postReloadOracle.initialize(1004L, "SAME_VIEW");
		Assertions.assertEquals(1004L, postReloadOracle.getEntityId());
		ArchitectureInvariantError postReloadErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				postReloadOracle::verifyTriStateEquivalence,
				"冷重载后非视图持久化态违背内生不变量必须在 verifyTriStateEquivalence 中被检出");
		Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, postReloadErr.getInvariantCode());
		Assertions.assertEquals(2, invariantChecks.get(), "三态校验必须分别在冷重载前后各执行一次 assertEntityInvariants");
	}

	/**
	 * 验证客户端视图字段活性追踪器（{@link ViewFieldLivenessTracker}）：
	 * 即使三态预言机满足 {@code 0 == 0 == 0} 恒等，只要存在全程未被赋值的死字段（Java Record 或 Protobuf Message）必须立即抛错，
	 * 同时拦截拼写错误的豁免字段名与全豁免作弊。
	 */
	@Test
	public void testViewFieldLivenessBlocksDeadZeroFieldsAcrossRecordAndProtobuf() {
		record SampleView(int activeCount, int deadBonusRate, List<Integer> items) {
		}
		SampleView v1 = new SampleView(1, 0, List.of(101));
		SampleView v2 = new SampleView(2, 0, List.of(101, 102));

		// 三态预言机自身因 A == B == C (deadBonusRate 均为 0) 会判全等通过
		ClientViewEquivalenceOracle<SampleView> tautologyOracle = new ClientViewEquivalenceOracle<>(
				new StubViewSpi<>(v2, v2),
				(cur, msgId, req, res) -> v2);
		tautologyOracle.initializeFromRelogin(1001L);
		tautologyOracle.dispatchAndVerify(1, ShopItemBuyRequest_15000003.getDefaultInstance());

		// 活性追踪器必须精准抓出 deadBonusRate 全程恒为 0 的死投影盲区
		ViewFieldLivenessTracker<SampleView> recordTracker = new ViewFieldLivenessTracker<>(SampleView.class);
		recordTracker.observe(v1);
		recordTracker.observeOracle(tautologyOracle);
		QualityInvariantError deadRecordErr = Assertions.assertThrows(
				QualityInvariantError.class,
				() -> recordTracker.assertAllFieldsLive("SampleRecordDeadField"));
		Assertions.assertEquals(ViewFieldLivenessTracker.CODE_VIEW_FIELD_NEVER_POPULATED, deadRecordErr.getInvariantCode());
		Assertions.assertTrue(deadRecordErr.getMessage().contains("deadBonusRate"),
				"报错消息必须精确指出死字段名 deadBonusRate: " + deadRecordErr.getMessage());

		// 显式豁免 deadBonusRate 后应通过；拼写错误或豁免全部字段必须立即抛 IllegalArgumentException
		ViewFieldLivenessTracker<SampleView> exemptedTracker = new ViewFieldLivenessTracker<>(
				SampleView.class, Set.of("deadBonusRate"));
		exemptedTracker.observe(v2);
		Assertions.assertDoesNotThrow(() -> exemptedTracker.assertAllFieldsLive("SampleRecordExempted"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ViewFieldLivenessTracker<>(SampleView.class, Set.of("typoField")));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> new ViewFieldLivenessTracker<>(SampleView.class, Set.of("activeCount", "deadBonusRate", "items")));

		// Protobuf Message 视图模式：ShopItemBuyRequest_15000003 若漏填 count（恒为默认 0）同样必须被抓获
		ViewFieldLivenessTracker<ShopItemBuyRequest_15000003> protoTracker = new ViewFieldLivenessTracker<>(
				ShopItemBuyRequest_15000003.class);
		protoTracker.observe(ShopItemBuyRequest_15000003.newBuilder().setShopId(15).setItemId(1001).build());
		QualityInvariantError deadProtoErr = Assertions.assertThrows(
				QualityInvariantError.class,
				() -> protoTracker.assertAllFieldsLive("ProtoDeadCountField"));
		Assertions.assertEquals(ViewFieldLivenessTracker.CODE_VIEW_FIELD_NEVER_POPULATED, deadProtoErr.getInvariantCode());
		Assertions.assertTrue(deadProtoErr.getMessage().contains("count"),
				"Protobuf 死字段检测应指出未填充的 count: " + deadProtoErr.getMessage());
		protoTracker.observe(ShopItemBuyRequest_15000003.newBuilder().setShopId(15).setItemId(1001).setCount(1).build());
		Assertions.assertDoesNotThrow(() -> protoTracker.assertAllFieldsLive("ProtoAllFieldsLive"));
	}

	// ==================== 运行模式切换与还原辅助 ====================

	private record RunModeSnapshot(RunMode runMode, boolean initialized) {
	}

	private static RunModeSnapshot applyServerRunModeForTest(RunMode targetMode) throws Exception {
		ServerContext ctx = ServerContext.getInstance();
		Field runModeField = ServerContext.class.getDeclaredField("runMode");
		Field initField = ServerContext.class.getDeclaredField("runModeInitialized");
		runModeField.setAccessible(true);
		initField.setAccessible(true);
		RunModeSnapshot snapshot = new RunModeSnapshot(
				(RunMode) runModeField.get(ctx),
				initField.getBoolean(ctx));
		if (targetMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, targetMode.name());
		}
		// 显式保持 runModeInitialized=true，避免 getRunMode() 在 null 分支重新从环境变量懒加载覆盖
		runModeField.set(ctx, targetMode);
		initField.setBoolean(ctx, true);
		return snapshot;
	}

	private static void restoreServerRunMode(RunModeSnapshot snapshot) throws Exception {
		ServerContext ctx = ServerContext.getInstance();
		Field runModeField = ServerContext.class.getDeclaredField("runMode");
		Field initField = ServerContext.class.getDeclaredField("runModeInitialized");
		runModeField.setAccessible(true);
		initField.setAccessible(true);
		runModeField.set(ctx, snapshot.runMode());
		initField.setBoolean(ctx, snapshot.initialized());
		if (snapshot.runMode() != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, snapshot.runMode().name());
		}
	}

	private static void assertHostModeForbidden(Executable action, RunMode mode, String methodName) {
		IllegalStateException err = Assertions.assertThrows(
				IllegalStateException.class,
				action,
				"禁止模式 " + mode + " 下 " + methodName + " 必须 Fail-Closed 抛 IllegalStateException");
		Assertions.assertTrue(
				err.getMessage() != null && err.getMessage().contains(HostGuardPreconditions.CODE_HOST_GUARD_MODE_FORBIDDEN),
				methodName + " 异常消息必须包含 HOST_GUARD_MODE_FORBIDDEN: " + err.getMessage());
	}

	private static void switchRunMode(RunMode mode) {
		System.setProperty(ServerContext.SERVER_RUN_MODE, mode.name());
		ServerContext.getInstance().setRunMode();
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}

	// ==================== 测试夹具内部类 ====================

	/**
	 * 含真实 transient 业务字段的测试模块，用于在 TC-ZBK-04 中经真实 CBOR+Snappy 冷重载验证丢字段检出。
	 */
	public static final class TransientFieldProbeModule extends BasePlayerModule {
		private static final EventTypeEnum[] EVENTS = new EventTypeEnum[0];

		/** 正常持久化字段 */
		private int durableCounter;
		/** 故意标注 transient 的易失业务字段，冷重载后将归零 */
		private transient int volatileCounter;

		/** 默认无参构造器，供 Player 类扫描与 CBOR 冷读重建使用 */
		public TransientFieldProbeModule() {
		}

		public int getDurableCounter() {
			return durableCounter;
		}

		public void setDurableCounter(int durableCounter) {
			this.durableCounter = durableCounter;
		}

		public int getVolatileCounter() {
			return volatileCounter;
		}

		public void setVolatileCounter(int volatileCounter) {
			this.volatileCounter = volatileCounter;
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return EVENTS;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/**
	 * 可编程行为与调用计数的不变量自检探针模块。
	 */
	public static final class ThrowingInvariantModule extends BasePlayerModule {
		private static final EventTypeEnum[] EVENTS = new EventTypeEnum[0];

		/** 探针行为回调（标注 transient 避免 CBOR 快照序列化 Runnable 闭包失败） */
		private final transient Runnable invariantAction;
		/** 自检触发次数计数器（标注 transient 仅作内存观测） */
		private final transient AtomicInteger invocationCount = new AtomicInteger();

		/** 默认无参构造器，供 Player 类扫描实例化（默认空行为，不影响其他测试玩家） */
		public ThrowingInvariantModule() {
			this(() -> {
			});
		}

		private ThrowingInvariantModule(Runnable invariantAction) {
			this.invariantAction = invariantAction;
		}

		private int getInvocationCount() {
			return invocationCount.get();
		}

		@Override
		public void checkModuleInvariants() {
			invocationCount.incrementAndGet();
			invariantAction.run();
		}

		@Override
		public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return EVENTS;
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/**
	 * 仅用于 TC-ZBK-07 校验预言机双差与兜底分类标记的极简桩 SPI。
	 */
	private static final class StubViewSpi<TView> implements ProtocolAndViewSpi<TView> {
		private final TView viewB;
		private final TView viewC;

		private StubViewSpi(TView viewB, TView viewC) {
			this.viewB = viewB;
			this.viewC = viewC;
		}

		@Override
		public ProtocolDispatchResult sendProtocol(long entityId, int msgId, Message request) {
			return new ProtocolDispatchResult(msgId, 0, null, List.of());
		}

		@Override
		public List<ProtocolDispatchResult> sendProtocolConcurrent(
				long entityId, int msgId, Message request, int concurrency) {
			return List.of();
		}

		@Override
		public TView captureReloginFullView(long entityId) {
			return viewB;
		}

		@Override
		public TView coldReloadAndCaptureFullView(long entityId) {
			return viewC;
		}

		@Override
		public void assertEntityInvariants(long entityId) {
		}
	}
}
