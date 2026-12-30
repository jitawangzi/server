package cn.game.games.net.game.module.rank;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.redisson.api.RScoredSortedSet;
import org.redisson.client.protocol.ScoredEntry;
import org.redisson.misc.CompletableFutureWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostInventoryViewHelper;
import cn.game.games.core.guard.host.HostInventoryViewHelper.InventoryClientView;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.cross.guild.SimpleGuild;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.BaseMsg.PlayerRankInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildRankList;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.RankMsg.RankInfo;
import cn.game.protocol.protobuf.RankMsg.RankListRequest_35000001;
import cn.game.protocol.protobuf.RankMsg.RankListResponse_35000002;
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
 * 排行榜模块（0x35 / {@link RankModule} / {@link RankHandler} / {@link RankHelper} / {@link RankService}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class RankQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(RankQualityCageTest.class);

	private static final int RANK_MODULE_ID = 0x35;
	private static final String TEST_SERVER_ID = "rank_sandbox_s1";
	/** 排行榜质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_098_000L;
	/** 排行榜模拟竞争对手 ID（位于非沙盒区，专门写入离线内存 ZSET 仿真器） */
	private static final long COMPETITOR_BASE_ID = 200_001L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 25, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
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
	private OfflineZSetRegistry offlineZSets;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(RANK_MODULE_ID, RankHandler::new);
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

		offlineZSets = new OfflineZSetRegistry();
		RankService.setOfflineRankSetProvider(offlineZSets::getOrCreate);
	}

	@AfterEach
	public void tearDown() {
		RankService.setOfflineRankSetProvider(null);
		offlineZSets = null;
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("rank cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("排行榜铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. 排行榜模块内生不变量三大触发点正反例校准 ====================

	@Test
	public void testRankModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123081L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<RankAndInventoryView> spi = createRankViewAdapter(ctx, scopeAdapter);
			GameBaseHandler handler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(RANK_MODULE_ID);
			Assertions.assertNotNull(handler);

			// 正例：合法玩家在所有 RankType 下 checkModuleInvariants 均零异常通过，冷重载后零违背
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId),
					"RankModule.checkModuleInvariants 对全量 RankType.values() 必须零异常且非负");
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例：玩家等级篡改为负数 -> RankModule.getScore(Level) 返回负分，三大触发点均必须拦截！
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "negative player level score",
					p -> {
						p.getData().setLevel(-10);
						p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, -10);
					},
					p -> {
						p.getData().setLevel(60);
						p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 60);
					});
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（分页榜单 + 自身排名 + 冷重载） ====================

	@Test
	public void testRankTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123082L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);
			seedLevelRankCompetitors(5);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<RankAndInventoryView> spi = createRankViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<RankAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, RankQualityCageTest::foldRankDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 合法分页查询第 1 页和第 2 页，验证三态视图与冷重载严格一致
			ProtocolDispatchResult p1 = oracle.dispatchAndVerify(
					PbProtocol.RankListRequest_35000001,
					RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(1).setPageSize(3).build());
			Assertions.assertEquals(0, p1.errorCode());
			RankListResponse_35000002 resp1 = (RankListResponse_35000002) p1.response();
			Assertions.assertEquals(3, resp1.getRankInfo().getPlayersCount());
			Assertions.assertEquals(1, resp1.getRankInfo().getPlayers(0).getRank());
			Assertions.assertEquals("60", resp1.getRankInfo().getMyRankInfo().getScore());

			ProtocolDispatchResult p2 = oracle.dispatchAndVerify(
					PbProtocol.RankListRequest_35000001,
					RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(2).setPageSize(3).build());
			Assertions.assertEquals(0, p2.errorCode());
			RankListResponse_35000002 resp2 = (RankListResponse_35000002) p2.response();
			Assertions.assertEquals(2, resp2.getRankInfo().getPlayersCount());
			Assertions.assertEquals(4, resp2.getRankInfo().getPlayers(0).getRank());

			TriStateComparisonReport<RankAndInventoryView> report = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(5, report.viewC().top5LevelEntries().size());
		}
	}

	// ==================== 3. 红队 EXP-01/04 非法类型 NPE、分页乘法溢出负索引、getTopN(0) 全榜泄漏、全量 RankType 查询崩溃 ====================

	@Test
	public void testRedTeamInvalidTypePaginationOverflowTopNZeroAndAllRankTypesExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123083L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);
			seedLevelRankCompetitors(12);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<RankAndInventoryView> spi = createRankViewAdapter(ctx, scopeAdapter);

			// 攻击 1（EXP-01/04）：非法 RankType（0 / -1 / 99999）必须返回 request_parameter_error，严禁 RankType.get(type) 抛 NPE！
			for (int badType : new int[] { 0, -1, 99999 }) {
				ProtocolDispatchResult res = spi.sendProtocol(playerId, PbProtocol.RankListRequest_35000001,
						RankListRequest_35000001.newBuilder().setType(badType).setPage(1).setPageSize(10).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), res.errorCode(),
						"EXP-01 攻破：非法 RankType=" + badType + " 必须返回 request_parameter_error，原代码 RankType.get 直接 NPE！");
			}

			// 攻击 2（EXP-01 整数乘法溢出负索引）：page=21474837, pageSize=100 溢出成负索引触发 Redis 倒数/全量查榜！
			ProtocolDispatchResult overflowPage1 = spi.sendProtocol(playerId, PbProtocol.RankListRequest_35000001,
					RankListRequest_35000001.newBuilder()
							.setType(RankType.Level.ID).setPage(21_474_837).setPageSize(100).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), overflowPage1.errorCode(),
					"EXP-01 攻破：page*pageSize 整数溢出必须前置拦截 request_parameter_error！");

			ProtocolDispatchResult overflowPage2 = spi.sendProtocol(playerId, PbProtocol.RankListRequest_35000001,
					RankListRequest_35000001.newBuilder()
							.setType(RankType.Level.ID).setPage(Integer.MAX_VALUE).setPageSize(100).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), overflowPage2.errorCode());

			// 直接调用 RankService.getPage 防溢出也必须返回空列表而非负索引查出整张表！
			Assertions.assertTrue(RankService.getInstance().getPage(TEST_SERVER_ID, RankType.Level, 21_474_837, 100).isEmpty(),
					"EXP-01 攻破：RankService.getPage 溢出分页必须返回空列表而非传负数索引给 Redis！");

			// 攻击 3（EXP-01 getTopN(0) / getTopN(-1) 传 0..-1 给 Redis 返回全量榜 DoS 漏洞）：
			Assertions.assertTrue(RankService.getInstance().getTopN(TEST_SERVER_ID, RankType.Level, 0).isEmpty(),
					"EXP-01 攻破：getTopN(0) 严禁调用 entryRangeReversed(0, -1) 返回全榜！");
			Assertions.assertTrue(RankService.getInstance().getTopN(TEST_SERVER_ID, RankType.Level, -5).isEmpty());
			Assertions.assertTrue(RankService.getInstance().getTopNAsync(TEST_SERVER_ID, RankType.Level, 0)
					.toCompletableFuture().join().isEmpty());

			// 攻击 4（EXP-04 全量 32 个 RankType 遍历查询）：未上榜玩家查询任意合法 RankType（含大王巡山/战力/龙塔等）绝不得抛 IllegalArgumentException 或拆箱 NPE！
			for (RankType rt : RankType.values()) {
				ProtocolDispatchResult res = spi.sendProtocol(playerId, PbProtocol.RankListRequest_35000001,
						RankListRequest_35000001.newBuilder().setType(rt.ID).setPage(1).setPageSize(10).build());
				Assertions.assertEquals(0, res.errorCode(),
						"EXP-04 攻破：未上榜玩家查询合法排行榜 RankType=" + rt + "(id=" + rt.ID + ") 发生崩溃！errorCode=" + res.errorCode());
				RankListResponse_35000002 resp = (RankListResponse_35000002) res.response();
				Assertions.assertNotNull(resp.getRankInfo().getMyRankInfo());
				Assertions.assertFalse(resp.getRankInfo().getMyRankInfo().getPlayer().getId().isEmpty(),
						"myRankInfo 在 Redis 无自身 SimplePlayer 缓存时应自动回退在线 Player 快照，不得下发空玩家信息");
			}
		}
	}

	// ==================== 4. 红队 EXP-01/06 分数合成精度钳制、先到先得时间权重与缺失配置防护 ====================

	@Test
	public void testRedTeamScoreSynthesisTimeTieBreakAndMissingConfigExploits() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123084L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);

			RankService rs = RankService.getInstance();
			long pEarly = COMPETITOR_BASE_ID + 101L;
			long pLate = COMPETITOR_BASE_ID + 102L;

			// 验证 1：同分“先到先得”——t0 先达成 500 分，t0+60s 后达成 500 分 -> 先达成者必须排第 1，且分数均精确为 500
			withOfflineRankWrite(() -> rs.setScore(TEST_SERVER_ID, RankType.Level, pEarly, 500L));
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + 60_000L);
			withOfflineRankWrite(() -> rs.setScore(TEST_SERVER_ID, RankType.Level, pLate, 500L));

			List<RankEntry> top2 = rs.getTopN(TEST_SERVER_ID, RankType.Level, 2);
			Assertions.assertEquals(2, top2.size());
			Assertions.assertEquals(pEarly, top2.get(0).getId(), "同分必须先达成者排第 1");
			Assertions.assertEquals(500L, top2.get(0).getScore());
			Assertions.assertEquals(pLate, top2.get(1).getId());
			Assertions.assertEquals(500L, top2.get(1).getScore());

			// 攻击 2（EXP-01 负 secondaryScore 倒扣 1 分 + 超大 secondaryScore 进位污染主分）：
			long pNegSec = COMPETITOR_BASE_ID + 103L;
			long pHugeSec = COMPETITOR_BASE_ID + 104L;
			withOfflineRankWrite(() -> rs.setScoreAsync(TEST_SERVER_ID, RankType.Battle, pNegSec, 100L, -50_000L).toCompletableFuture().join());
			Assertions.assertEquals(100L, rs.getScore(TEST_SERVER_ID, RankType.Battle, pNegSec),
					"EXP-01 攻破：负 secondaryScore 导致小数位为负并使整数主分倒扣 1 分（100 -> 99）！");

			withOfflineRankWrite(() -> rs.setScoreAsync(TEST_SERVER_ID, RankType.Battle, pHugeSec, 100L, 1_000_000_000L).toCompletableFuture().join());
			Assertions.assertEquals(100L, rs.getScore(TEST_SERVER_ID, RankType.Battle, pHugeSec),
					"EXP-01 攻破：超大 secondaryScore 乘以 TIME_PRECISION_FACTOR >= 1.0 发生进位污染整数主分！");

			// 攻击 3（EXP-04 配置缺失崩溃）：Rank.xml 无 ID=3(CurrentHeroCombat)，调用 updateHeroCombatRank 绝不得抛异常崩溃！
			Assertions.assertDoesNotThrow(() -> ctx.runInMailbox(p -> p.getModule(RankModule.class).updateHeroCombatRank()),
					"Rank.xml 无 CurrentHeroCombat(3) 时 updateHeroCombatRank 应使用 getNullable 安全降级而非抛异常！");

			// 攻击 4：2030 年后虚拟时钟下（nowSeconds > BASE_END_TIME_SECONDS），setScore 仍须精确不倒扣 1 分
			long year2032Millis = LocalDateTime.of(2032, 1, 1, 0, 0, 0)
					.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
			ctx.advanceClockTo(year2032Millis);
			long pFuture = COMPETITOR_BASE_ID + 105L;
			withOfflineRankWrite(() -> rs.setScore(TEST_SERVER_ID, RankType.Level, pFuture, 888L));
			Assertions.assertEquals(888L, rs.getScore(TEST_SERVER_ID, RankType.Level, pFuture),
					"2030 年后时间差钳位 >= 0 必须保证主分精确为 888");
		}
	}

	// ==================== 5. 红队公会有无归属防穿透 + A+B=S 实时总榜增量守恒校验 ====================

	@Test
	public void testRedTeamGuildRankZeroBypassAndABSumConservation() {
		long playerId = SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123085L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);

			RankService rs = RankService.getInstance();
			long g1 = 880_000_001L;
			long g2 = 880_000_002L;
			withOfflineRankWrite(() -> {
				rs.setScore(TEST_SERVER_ID, RankType.Guild, g1, 90_000L);
				rs.setScore(TEST_SERVER_ID, RankType.Guild, g2, 45_000L);
			});
			SimpleGuild sg1 = new SimpleGuild();
			sg1.setId(g1);
			sg1.setName("榜一公会");
			sg1.setLv(5);
			sg1.setServerId(TEST_SERVER_ID);
			RedisLocalCache.getInstance().put(CacheType.ZONG_MEN_SIMPLE_DATA.key(g1), sg1);

			// 验证 1：无公会玩家（guildId == 0）查公会榜，不应误把 guildId=0 当作榜单成员或触发空指针，myRankInfo 应为 rank=-1, score="0"
			GuildRankList guildRankList = ctx.callInMailbox(p -> RankHelper.getGuildRankList(p, 1, 10));
			Assertions.assertEquals(2, guildRankList.getGuildRanksCount());
			Assertions.assertEquals(-1, guildRankList.getMyRankInfo().getRank());
			Assertions.assertEquals("0", guildRankList.getMyRankInfo().getScore());

			// 验证 2：A + B = S 实时总榜增量维护严格守恒
			long pid = COMPETITOR_BASE_ID + 201L;
			withOfflineRankWrite(() -> rs.initOrResetABAndSum(TEST_SERVER_ID, pid,
					RankType.DaDaoZhengFengSeason, RankType.DaDaoZhengFengDay, RankType.TotalServerOpenActivity,
					1000L, 250L));
			Assertions.assertEquals(1250L, rs.getScore(TEST_SERVER_ID, RankType.TotalServerOpenActivity, pid));

			// B 升高到 400 (+150) -> S = 1400
			long[] sumHolder = new long[3];
			withOfflineRankWrite(() -> {
				sumHolder[0] = rs.onRealScoreChangedUpdateSum(TEST_SERVER_ID, pid,
						RankType.DaDaoZhengFengDay, RankType.TotalServerOpenActivity, 400L);
				sumHolder[1] = rs.onRealScoreChangedUpdateSum(TEST_SERVER_ID, pid,
						RankType.DaDaoZhengFengDay, RankType.TotalServerOpenActivity, 100L);
				sumHolder[2] = rs.onHistScoreChangedUpdateSum(TEST_SERVER_ID, pid,
						RankType.DaDaoZhengFengSeason, RankType.TotalServerOpenActivity, 1500L);
			});
			Assertions.assertEquals(1400L, sumHolder[0]);
			Assertions.assertEquals(1100L, sumHolder[1]);
			Assertions.assertEquals(1600L, sumHolder[2]);
			Assertions.assertEquals(1600L, rs.getScore(TEST_SERVER_ID, RankType.TotalServerOpenActivity, pid));
		}
	}

	// ==================== 6. EXP-05/08 20 虚拟线程并发查榜与并发刷分 + 冷重载三态对账 ====================

	@Test
	public void testRedTeamConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, RANK_MODULE_ID, 2026123086L, BASE_CLOCK_MILLIS)) {
			initializeRankSandbox(ctx);
			seedLevelRankCompetitors(15);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<RankAndInventoryView> spi = createRankViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<RankAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, RankQualityCageTest::foldRankDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<RankAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleRankLedger(ctx), true);

			// EXP-05：20 虚拟线程同帧并发查询排行榜 -> 全部稳定成功零异常且资产零波动
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.RankListRequest_35000001,
							RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(1).setPageSize(10).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.noPositiveGainWhenAllRejected())
							.isEmpty(),
					"EXP-05：20 虚拟线程并发查榜不得触发任何异常或状态破坏");

			// EXP-08：写后/查后强制冷重载三态视图对账
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08RankQuery", PbProtocol.RankListRequest_35000001,
							RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(1).setPageSize(5).build())
							.isEmpty());
		}
	}

	// ==================== 7. Stateful PBT 排行榜极简影子模型 + 六大内置恶魔动作长序列轰炸 ====================

	@Test
	public void testRankStatefulPropertyBombardment() {
		RankStatefulRunner runner = new RankStatefulRunner(offlineZSets);
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(25)
				.stepRange(18, 26)
				.masterSeed(2026123087L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("排行榜模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class RankShadowModel implements ShadowModel {
		final Map<Long, Long> scores = new LinkedHashMap<>();

		RankShadowModel(Map<Long, Long> initialScores) {
			scores.putAll(initialScores);
		}

		long topScore() {
			long max = 0L;
			for (long v : scores.values()) {
				if (v > max) {
					max = v;
				}
			}
			return max;
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("rankSize", scores.size());
			snap.put("topScore", topScore());
			return snap;
		}
	}

	private static final class RankStatefulRunner extends PlayerStatefulTestBase<RankShadowModel> {
		private static final long[] COMPETITORS = {
				COMPETITOR_BASE_ID + 701L, COMPETITOR_BASE_ID + 702L, COMPETITOR_BASE_ID + 703L,
				COMPETITOR_BASE_ID + 704L, COMPETITOR_BASE_ID + 705L
		};
		private final OfflineZSetRegistry registry;

		private RankStatefulRunner(OfflineZSetRegistry registry) {
			this.registry = registry;
		}

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return RANK_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(RANK_MODULE_ID, RankHandler::new);
			registry.clear();
			initializeRankSandbox(ctx);
			RankService rs = RankService.getInstance();
			for (int i = 0; i < COMPETITORS.length; i++) {
				long cid = COMPETITORS[i];
				seedCompetitorSimplePlayer(cid, 10 + i * 5);
				long initScore = 10L + i * 5L; withOfflineRankWrite(() -> rs.setScore(TEST_SERVER_ID, RankType.Level, cid, initScore));
			}
			ctx.registerStrictTargetModule(RankModule.class);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected RankShadowModel createInitialModel(PlayerStatefulContext ctx) {
			Map<Long, Long> init = new LinkedHashMap<>();
			for (int i = 0; i < COMPETITORS.length; i++) {
				init.put(COMPETITOR_BASE_ID + 701L + i, 10L + i * 5L);
			}
			return new RankShadowModel(init);
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			RankService rs = RankService.getInstance();
			int size = rs.getRankSize(TEST_SERVER_ID, RankType.Level);
			List<RankEntry> top1 = rs.getTopN(TEST_SERVER_ID, RankType.Level, 1);
			long topScore = top1.isEmpty() ? 0L : top1.get(0).getScore();
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("rankSize", size);
			snap.put("topScore", topScore);
			return snap;
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, RankShadowModel> actionRegistry) {
			// 动作 1：合法分页查询随机 RankType
			actionRegistry.registerBusiness("QueryValidRank", 2.0, (rng, model) -> {
				RankType[] allTypes = RankType.values();
				RankType chosen = allTypes[rng.nextInt(allTypes.length)];
				int page = rng.nextInt(2) + 1;
				int pageSize = rng.nextInt(5) + 1;
				return new StatefulAction<>() {
					@Override public String name() { return "QueryValidRank"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "QueryValidRank(type=" + chosen + ",p=" + page + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.RankListRequest_35000001,
								Map.of("type", chosen.ID, "page", page, "pageSize", pageSize));
					}

					@Override
					public void applyToModelAndVerifyOutcome(RankShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "合法 RankType=" + chosen + " 查询必须成功: " + sutOutcome);
					}
				};
			});

			// 动作 2：模拟竞争对手上分并核验榜单排序不变式
			actionRegistry.registerBusiness("UpdateCompetitorScore", 1.8, (rng, model) -> {
				long cid = COMPETITORS[rng.nextInt(COMPETITORS.length)];
				long newScore = rng.nextInt(200) + 1L;
				return new StatefulAction<>() {
					@Override public String name() { return "UpdateCompetitorScore"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "UpdateCompetitorScore(cid=" + cid + ",score=" + newScore + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						withOfflineRankWrite(() -> RankService.getInstance().setScore(TEST_SERVER_ID, RankType.Level, cid, newScore));
						return ActionOutcome.ok("UpdateCompetitorScore");
					}

					@Override
					public void applyToModelAndVerifyOutcome(RankShadowModel m, ActionOutcome sutOutcome) {
						m.scores.put(cid, newScore);
					}
				};
			});

			// 动作 3：恶意参数攻击探针（非法 type / 溢出分页 / 0 pageSize）必须稳定返回 request_parameter_error
			actionRegistry.registerBusiness("RankExploitProbe", 1.5, (rng, model) -> {
				int mode = rng.nextInt(3);
				return new StatefulAction<>() {
					@Override public String name() { return "RankExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "RankExploitProbe#" + mode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return switch (mode) {
						case 0 -> ctx.invokeProto(PbProtocol.RankListRequest_35000001,
								Map.of("type", 99999, "page", 1, "pageSize", 10));
						case 1 -> ctx.invokeProto(PbProtocol.RankListRequest_35000001,
								Map.of("type", RankType.Level.ID, "page", 21_474_837, "pageSize", 100));
						default -> ctx.invokeProto(PbProtocol.RankListRequest_35000001,
								Map.of("type", RankType.Level.ID, "page", 1, "pageSize", 0));
						};
					}

					@Override
					public void applyToModelAndVerifyOutcome(RankShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode(),
								"恶意排行榜参数必须返回 request_parameter_error: mode=" + mode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, RankShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-RANK-01", "排行榜模块内生不变量与榜内分值单调递减恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> p.getModule(RankModule.class).checkModuleInvariants());
				List<RankEntry> all = RankService.getInstance().getTopN(TEST_SERVER_ID, RankType.Level, 20);
				for (int i = 1; i < all.size(); i++) {
					Assertions.assertTrue(all.get(i - 1).getScore() >= all.get(i).getScore(),
							"排行榜分数必须严格非递增排列");
					Assertions.assertEquals(i + 1, all.get(i).getRank(), "排名必须从 1 连续递增");
				}
			}));
		}
	}

	// ==================== 离线轻量 Redis ZSET 仿真器（精准还原负数索引/降序/同分排序语义） ====================

	private static final class OfflineZSetRegistry {
		private final Map<String, InMemoryZSet> sets = new ConcurrentHashMap<>();

		RScoredSortedSet<Long> getOrCreate(String key) {
			InMemoryZSet backing = sets.computeIfAbsent(key, k -> new InMemoryZSet());
			return backing.asProxy();
		}

		void clear() {
			sets.clear();
		}
	}

	private static final class InMemoryZSet {
		private final Map<Long, Double> scoreMap = new ConcurrentHashMap<>();

		synchronized List<ScoredEntry<Long>> sortedDesc() {
			List<Map.Entry<Long, Double>> entries = new ArrayList<>(scoreMap.entrySet());
			entries.sort(Comparator.<Map.Entry<Long, Double>>comparingDouble(Map.Entry::getValue).reversed()
					.thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())));
			List<ScoredEntry<Long>> list = new ArrayList<>(entries.size());
			for (Map.Entry<Long, Double> e : entries) {
				list.add(new ScoredEntry<>(e.getValue(), e.getKey()));
			}
			return list;
		}

		synchronized Collection<ScoredEntry<Long>> entryRangeReversed(int start, int end) {
			List<ScoredEntry<Long>> desc = sortedDesc();
			int size = desc.size();
			if (size == 0) {
				return Collections.emptyList();
			}
			// 精准模拟 Redis ZREVRANGE 负数索引（-1 代表末尾元素）
			int s = start < 0 ? Math.max(0, size + start) : start;
			int e = end < 0 ? size + end : Math.min(size - 1, end);
			if (s > e || s >= size || e < 0) {
				return Collections.emptyList();
			}
			return new ArrayList<>(desc.subList(s, e + 1));
		}

		synchronized Integer revRank(Long member) {
			if (!scoreMap.containsKey(member)) {
				return null;
			}
			List<ScoredEntry<Long>> desc = sortedDesc();
			for (int i = 0; i < desc.size(); i++) {
				if (desc.get(i).getValue().equals(member)) {
					return i;
				}
			}
			return null;
		}

		@SuppressWarnings("unchecked")
		RScoredSortedSet<Long> asProxy() {
			return (RScoredSortedSet<Long>) Proxy.newProxyInstance(
					RScoredSortedSet.class.getClassLoader(),
					new Class<?>[] { RScoredSortedSet.class },
					(proxy, method, args) -> {
						String name = method.getName();
						return switch (name) {
						case "add" -> {
							double s = ((Number) args[0]).doubleValue();
							Long m = (Long) args[1];
							yield scoreMap.put(m, s) == null;
						}
						case "addAsync" -> {
							double s = ((Number) args[0]).doubleValue();
							Long m = (Long) args[1];
							boolean added = scoreMap.put(m, s) == null;
							yield new CompletableFutureWrapper<>(added);
						}
						case "addScore" -> {
							Long m = (Long) args[0];
							double delta = ((Number) args[1]).doubleValue();
							yield scoreMap.merge(m, delta, Double::sum);
						}
						case "addScoreAsync" -> {
							Long m = (Long) args[0];
							double delta = ((Number) args[1]).doubleValue();
							yield new CompletableFutureWrapper<>(scoreMap.merge(m, delta, Double::sum));
						}
						case "getScore" -> scoreMap.get((Long) args[0]);
						case "getScoreAsync" -> new CompletableFutureWrapper<>(scoreMap.get((Long) args[0]));
						case "revRank" -> revRank((Long) args[0]);
						case "revRankAsync" -> new CompletableFutureWrapper<>(revRank((Long) args[0]));
						case "entryRangeReversed" -> entryRangeReversed((Integer) args[0], (Integer) args[1]);
						case "entryRangeReversedAsync" ->
								new CompletableFutureWrapper<>(entryRangeReversed((Integer) args[0], (Integer) args[1]));
						case "size" -> scoreMap.size();
						case "sizeAsync" -> new CompletableFutureWrapper<>(scoreMap.size());
						case "remove" -> scoreMap.remove((Long) args[0]) != null;
						case "removeAsync" -> new CompletableFutureWrapper<>(scoreMap.remove((Long) args[0]) != null);
						case "valueRange" -> {
							double low = ((Number) args[0]).doubleValue();
							double high = ((Number) args[2]).doubleValue();
							int offset = args.length >= 6 ? (Integer) args[4] : 0;
							int count = args.length >= 6 ? (Integer) args[5] : Integer.MAX_VALUE;
							List<Long> matched = new ArrayList<>();
							for (ScoredEntry<Long> e : sortedDesc()) {
								if (e.getScore() >= low && e.getScore() <= high) {
									matched.add(e.getValue());
								}
							}
							int from = Math.min(Math.max(0, offset), matched.size());
							int to = Math.min(matched.size(), from + Math.max(0, count));
							yield new ArrayList<>(matched.subList(from, to));
						}
						case "valueRangeAsync" -> {
							double low = ((Number) args[0]).doubleValue();
							double high = ((Number) args[2]).doubleValue();
							int offset = args.length >= 6 ? (Integer) args[4] : 0;
							int count = args.length >= 6 ? (Integer) args[5] : Integer.MAX_VALUE;
							List<Long> matched = new ArrayList<>();
							for (ScoredEntry<Long> e : sortedDesc()) {
								if (e.getScore() >= low && e.getScore() <= high) {
									matched.add(e.getValue());
								}
							}
							int from = Math.min(Math.max(0, offset), matched.size());
							int to = Math.min(matched.size(), from + Math.max(0, count));
							yield new CompletableFutureWrapper<>(new ArrayList<>(matched.subList(from, to)));
						}
						default -> throw new UnsupportedOperationException("InMemoryZSet unsupported method: " + name);
						};
					});
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record RankRowView(int rank, String playerId, String score) {
	}

	public record RankAndInventoryView(
			int myLevelRank,
			String myLevelScore,
			List<RankRowView> top5LevelEntries,
			InventoryClientView inventory) {
	}

	private static void initializeRankSandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(p -> {
			p.getData().setServerId(TEST_SERVER_ID);
			p.getData().setLevel(60);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 60);
		});
	}

	private static void seedLevelRankCompetitors(int count) {
		RankService rs = RankService.getInstance();
		for (int i = 0; i < count; i++) {
			long cid = COMPETITOR_BASE_ID + i;
			int level = 100 - i * 3;
			seedCompetitorSimplePlayer(cid, level);
			withOfflineRankWrite(() -> rs.setScore(TEST_SERVER_ID, RankType.Level, cid, level));
		}
	}

	private static void seedCompetitorSimplePlayer(long playerId, int level) {
		SimplePlayer sp = new SimplePlayer();
		sp.setId(playerId);
		sp.setName("RankPeer_" + playerId);
		sp.setLevel(level);
		sp.setServerId(TEST_SERVER_ID);
		RedisLocalCache.getInstance().put(CacheType.PLAYER_SIMPLE.key(playerId), sp);
	}

	private static HostProtocolAndViewAdapter<RankAndInventoryView> createRankViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeRankView(allInfo, spi, ctx.getPlayerId()));
	}

	private static RankAndInventoryView extractAuthoritativeRankView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<RankAndInventoryView> spi,
			long playerId) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		ProtocolDispatchResult res = spi.sendProtocol(
				playerId, PbProtocol.RankListRequest_35000001,
				RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(1).setPageSize(5).build());
		Assertions.assertEquals(0, res.errorCode(), "采集排行榜权威视图失败");
		RankInfo info = ((RankListResponse_35000002) res.response()).getRankInfo();
		List<RankRowView> rows = new ArrayList<>();
		for (PlayerRankInfo p : info.getPlayersList()) {
			rows.add(new RankRowView(p.getRank(), p.getPlayer().getId(), p.getScore()));
		}
		return new RankAndInventoryView(
				info.getMyRankInfo().getRank(),
				info.getMyRankInfo().getScore(),
				Collections.unmodifiableList(rows),
				inventory);
	}

	private static RankAndInventoryView foldRankDispatch(
			RankAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, List.of());
		return new RankAndInventoryView(
				before.myLevelRank(), before.myLevelScore(), before.top5LevelEntries(), nextInv);
	}

	private static ExploitLedgerSnapshot sampleRankLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<RankAndInventoryView> spi,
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
					PbProtocol.RankListRequest_35000001,
					RankListRequest_35000001.newBuilder().setType(RankType.Level.ID).setPage(1).setPageSize(5).build());
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(p -> handler.dispatch(p.getGameClient(), proto)),
					"触发点 3(请求收尾审计) 必须捕获 " + label);
		} finally {
			ctx.runInMailbox(restorer);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	private static void withOfflineRankWrite(Runnable action) {
		Assertions.assertNull(cn.game.util.RedisUtil.getRedis(), "离线内存 ZSET 写入仅限无 Redis 离线测试");
		boolean prevMuted = SandboxExecutionGuard.isSandboxThreadMuted();
		SandboxExecutionGuard.setSandboxThreadMuted(false);
		try {
			action.run();
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
		}
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
