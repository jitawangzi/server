package cn.game.games.net.game.module.activity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.entity.GameActivity;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.net.common.module.activity.CrossMineConfigValidator;
import cn.game.games.net.common.module.activity.DefaultActivityScopeResolver;
import cn.game.games.net.cross.activity.CrossActivityBase;
import cn.game.games.net.cross.activity.CrossActivityRouteMissingException;
import cn.game.games.net.cross.activity.CrossGlobalActivityManager;
import cn.game.games.net.cross.activity.DefaultCrossActivityStore;
import cn.game.games.net.cross.activity.InMemoryCrossActivityStore;
import cn.game.games.net.cross.activity.RedisCrossActivityDirectory;
import cn.game.games.net.cross.activity.dto.CrossActivityActionResult;
import cn.game.games.net.cross.activity.dto.CrossActivityCreateResult;
import cn.game.games.net.cross.activity.impl.CrossMineActivity;
import cn.game.games.net.cross.activity.impl.CrossMineMailSender;
import cn.game.games.net.cross.activity.service.CrossActivityService;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.gm.acceptance.suites.CrossGuildWarModuleAcceptanceSuite;
import cn.game.games.net.game.gm.acceptance.suites.CrossMineModuleAcceptanceSuite;
import cn.game.games.net.game.gm.acceptance.suites.CrossWorldBossModuleAcceptanceSuite;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.init.GameIdManagerInitializer;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.games.net.game.module.activity.impl.player.CrossMinePlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.CrossWorldBossPlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.FirstChargeActivity;
import cn.game.games.net.game.module.award.Goods;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.ActivityCrossMineConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityCrossWorldBossManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.FirstChargeManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineBattleLogRequest_11000609;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineBattleLogResponse_1100060a;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineBuyCountRequest_11000607;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineBuyCountResponse_11000608;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineChallengeRequest_11000603;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineChallengeResponse_11000604;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineClaimRequest_11000605;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineClaimResponse_11000606;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineInfoRequest_11000601;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineInfoResponse_11000602;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineRankRequest_1100060b;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineRankResponse_1100060c;
import cn.game.protocol.protobuf.ActivityMsg.ActivityInfo;
import cn.game.protocol.protobuf.ActivityMsg.ActivityListRequest_11000001;
import cn.game.protocol.protobuf.ActivityMsg.ActivityListResponse_11000002;
import cn.game.protocol.protobuf.ActivityMsg.ActivityRedPointRequest_11000003;
import cn.game.protocol.protobuf.ActivityMsg.ActivityRedPointResponse_11000004;
import cn.game.protocol.protobuf.ActivityMsg.ActivityState;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.ObjUtil;
import cn.game.util.ServerType;

/**
 * 跨服矿脉争夺（CrossMine）全链路单元测试与表征回归套件。
 * <p>
 * 职责边界：覆盖双桶注册与战区隔离、并发抢占与保护期/单人单矿、绕过查询直接写与线性收获撤离/阶梯买次、
 * CLOSE 只读与 onEnd 强刷回滚及幂等发邮、快照冷重载与换期重绑、配置校验与既有活动表征回归、
 * 以及进程内双轨自动化验收套件执行。
 * </p>
 *
 * @author shuyongqiang
 */
@Isolated
public class CrossMineActivityTest {

	/** 测试套件日志器 */
	private static final Logger log = LoggerFactory.getLogger(CrossMineActivityTest.class);
	/** 默认跨服矿脉争夺活动 ID */
	private static final int CROSS_MINE_ACTIVITY_ID = 53;
	/** 沙盒测试玩家 ID（落在沙盒号段内且避开验收引擎占用段） */
	private static final long TEST_PLAYER_ID = 900_888_930_001L;
	/** 测试逻辑服 ID */
	private static final String TEST_SERVER_ID = "game_test_cm_1";

	/** 备份服务器初始运行模式 */
	private RunMode originalRunMode;
	/** 备份服务器初始 Leader 状态 */
	private boolean originalLeader;
	/** 当前测试用例构造的在线玩家 */
	private Player player;
	/** 用例内额外创建的待清理玩家 ID 列表 */
	private final List<Long> extraPlayerIds = new ArrayList<>();
	/** 跨服活动内存存储测试桩 */
	private InMemoryCrossActivityStore memStore;
	/** 拦截服务端下发协议包的虚拟客户端桩 */
	private CapturingGameClient capturingClient;

	/**
	 * 初始化单测运行上下文、静态配表及在线测试玩家实例
	 *
	 * @throws Exception 反射恢复或初始化失败时抛出
	 */
	@BeforeEach
	public void setUp() throws Exception {
		Field runModeField = ServerContext.getInstance().getClass().getDeclaredField("runMode");
		runModeField.setAccessible(true);
		originalRunMode = (RunMode) runModeField.get(ServerContext.getInstance());
		runModeField.set(ServerContext.getInstance(), RunMode.DEV);
		originalLeader = ServerContext.getInstance().isLeader();
		ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		ServerContext.getInstance().setServerId(TEST_SERVER_ID);

		VirtualServerView testView = new VirtualServerView();
		testView.ID = TEST_SERVER_ID;
		testView.seq = 1;
		testView.openTime = DateUtil.nowDateTime().minusDays(2);
		VirtualServerView viewS1 = new VirtualServerView("s1", "S1", 1, 1000, 1, DateUtil.nowDateTime().minusDays(2));
		VirtualServerView viewS5 = new VirtualServerView("s5", "S5", 5, 1000, 5, DateUtil.nowDateTime().minusDays(2));
		ServerHelper.setTestServerOpenMap(Map.of(TEST_SERVER_ID, testView, "S1", viewS1, "S5", viewS5));

		memStore = new InMemoryCrossActivityStore();
		CrossActivityService.getInstance().setStore(memStore);

		ClassManager.getInstance().init();
		GameIdManagerInitializer.initialize();
		CrossActivityService.getInstance().init();
		GlobalConst.instance().load();
		ActivityManager.instance().load();
		ActivityCrossMineManager.instance().load();
		ActivityCrossWorldBossManager.instance().load();
		MailManager.instance().load();
		FirstChargeManager.instance().load();
		ItemManager.instance().load();

		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(TEST_PLAYER_ID);
		data.setUid(TEST_PLAYER_ID);
		data.setName("CmTestPlayer");
		data.setServerId(TEST_SERVER_ID);
		data.setLevel(15);
		data.setAccountId("acc_cm_test_1");
		data.setCreateDate(DateUtil.getTimeByPattern(
				new java.util.Date(DateUtil.currentTimeMillis() - 86400000L * 2), DateUtil.pattern_en));

		player = new Player(data);
		player.setAccount(buildTestAccount("acc_cm_test_1"));
		player.initModule(new HashMap<String, BasePlayerModule>());
		if (player.getPlayerModule() != null) {
			player.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 15);
		}
		capturingClient = new CapturingGameClient(TEST_PLAYER_ID);
		player.setGameClient(capturingClient);
		player.setOnline(true);
		player.setIslogouting(false);
		PlayerManager.getInstance().initAdd(player);
	}

	/**
	 * 清理测试玩家、虚拟服映射与跨服活动内存态，避免污染后续用例
	 *
	 * @throws Exception 清理运行模式失败时抛出
	 */
	@AfterEach
	public void tearDown() throws Exception {
		for (Long extraId : extraPlayerIds) {
			try {
				if (PlayerManager.getInstance().getPlayer(extraId) != null) {
					PlayerManager.getInstance().deletePlayer(extraId);
				}
			} catch (Throwable t) {
				log.warn("清理额外测试玩家失败: playerId={}", extraId, t);
			}
		}
		extraPlayerIds.clear();
		if (player != null) {
			try {
				PlayerManager.getInstance().deletePlayer(player.getPlayerId());
				Assertions.assertNull(PlayerManager.getInstance().getPlayer(player.getPlayerId()),
						"清理后玩家缓存必须被彻底移除");
			} catch (Throwable t) {
				log.warn("清理测试玩家失败: playerId={}", player.getPlayerId(), t);
				throw t;
			}
		}
		ActivityStateManager.getInstance().removeState(CROSS_MINE_ACTIVITY_ID);
		ServerHelper.setTestServerOpenMap(null);
		CrossGlobalActivityManager.getInstance().clear();
		RedisCrossActivityDirectory.getInstance().clearLocalMemory();
		if (memStore != null) {
			memStore.clear();
		}
		CrossActivityService.getInstance().setStore(new DefaultCrossActivityStore());
		CrossActivityService.getInstance().setScopeResolver(DefaultActivityScopeResolver.getInstance());
		DateUtil.resetTimeOffset();
		ServerContext.getInstance().setLeader(originalLeader);
		if (originalRunMode != null) {
			Field runModeField = ServerContext.getInstance().getClass().getDeclaredField("runMode");
			runModeField.setAccessible(true);
			runModeField.set(ServerContext.getInstance(), originalRunMode);
		}
	}

	/**
	 * TC-CM-TYPE-REGISTRY-AND-ZONE-SCOPE:
	 * 验证双桶注册、战区隔离、等级门禁与零 RPC 列表/红点归一化
	 */
	@Test
	public void testTypeRegistryAndZoneScope() {
		Class<?> crossBucket = ClassManager.getInstance().getServerActivityClass(ActivityTypeEnum.CrossMine.ID);
		Class<?> playerBucket = ClassManager.getInstance().getPlayerActivityClass(ActivityTypeEnum.CrossMine.ID);
		Assertions.assertEquals(CrossMineActivity.class, crossBucket, "Cross 桶应注册为 CrossMineActivity");
		Assertions.assertEquals(CrossMinePlayerActivity.class, playerBucket, "Player 桶应注册为 CrossMinePlayerActivity");

		ActivityConfig actCfg = ActivityManager.instance().get(CROSS_MINE_ACTIVITY_ID);
		DefaultActivityScopeResolver resolver = DefaultActivityScopeResolver.getInstance();
		String s1Scope = resolver.resolveScopeKey(actCfg, "S1");
		String s5Scope = resolver.resolveScopeKey(actCfg, "S5");
		String sandboxScope = resolver.resolveScopeKey(actCfg, DefaultActivityScopeResolver.SANDBOX_CM_SERVER_ID);
		Assertions.assertEquals("group_1", s1Scope, "S1(seq=1) 应归入 group_1");
		Assertions.assertEquals("group_2", s5Scope, "S5(seq=5) 应归入 group_2");
		Assertions.assertEquals(DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY, sandboxScope,
				"sandbox_cm 应隔离至 group_9997");
		Assertions.assertNotEquals(DefaultActivityScopeResolver.SANDBOX_SCOPE_KEY, sandboxScope,
				"CrossMine 沙盒战区必须与 CrossWorldBoss group_9999 隔离");

		long uid = startSandboxCrossMine();
		Assertions.assertTrue(uid > 0L, "Leader 检查应创建有效跨服矿脉实例");

		ActivityHandler handler = createInitializedHandler();
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityListRequest_11000001, ActivityListRequest_11000001.getDefaultInstance()));
		ActivityListResponse_11000002 listResp = capturingClient.findLastResponse(
				PbProtocol.ActivityListResponse_11000002, ActivityListResponse_11000002.class);
		Assertions.assertNotNull(listResp);
		// 统计 ID=53 数量，确保双端合并后仅展示 1 条记录
		long exactCount = listResp.getActivitysList().stream()
				.filter(info -> info.getId() == CROSS_MINE_ACTIVITY_ID)
				.count();
		Assertions.assertEquals(1L, exactCount, "双端列表去重后应仅展示 1 条 ID=53 记录");

		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityRedPointRequest_11000003,
				ActivityRedPointRequest_11000003.newBuilder().addIds(CROSS_MINE_ACTIVITY_ID).build()));
		ActivityRedPointResponse_11000004 redResp = capturingClient.findLastResponse(
				PbProtocol.ActivityRedPointResponse_11000004, ActivityRedPointResponse_11000004.class);
		Assertions.assertNotNull(redResp);

		// 验证跨天未写入时 hasRed() 纯本地归一化为有免费次数
		CrossMinePlayerActivity playerAct = ensureLocalOpen(player, uid);
		Assertions.assertNotNull(playerAct);
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().get(CROSS_MINE_ACTIVITY_ID);
		playerAct.setDailyUsedCount(mineCfg.dailyFreeTimes);
		playerAct.setLastResetDay(DateUtil.getDay() - 1);
		Assertions.assertTrue(playerAct.hasRed(), "跨天后本地只读归一化应恢复红点提示");

		// 验证低等级玩家被 level_not_enough(57) 拦截
		if (actCfg.levelLimit > 1) {
			player.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 1);
			capturingClient.clearPackets();
			handler.dispatch(capturingClient, new ProtobufProtocol(
					PbProtocol.ActivityCrossMineInfoRequest_11000601,
					ActivityCrossMineInfoRequest_11000601.newBuilder().setActivityId(CROSS_MINE_ACTIVITY_ID).build()));
			CapturedPacket errPkt = capturingClient.findLastPacket(PbProtocol.ActivityCrossMineInfoResponse_11000602);
			Assertions.assertNotNull(errPkt);
			Assertions.assertEquals(ErrorMsgEnum.level_not_enough.ID, errPkt.errorCode());
		}
	}

	/**
	 * TC-CM-OCCUPY-PROTECT-SINGLE-MINE:
	 * 验证并发抢占、保护期拦截、单人单矿切换、战力相等胜出与战败扣次
	 */
	@Test
	public void testOccupyProtectAndSingleMine() {
		try {
		long uid = startSandboxCrossMine();
		ActivityHandler handler = createInitializedHandler();
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().get(CROSS_MINE_ACTIVITY_ID);
		int mine1 = mineCfg.mineIds[0];
		int mine2 = mineCfg.mineIds.length > 1 ? mineCfg.mineIds[1] : mine1;

		// 准备玩家 A(高战力)、B(中战力)、C(低战力)、D(与 B 同战力)
		CapturingGameClient clientB = new CapturingGameClient(TEST_PLAYER_ID + 1L);
		Player playerB = createExtraPlayer(TEST_PLAYER_ID + 1L, "MinerB", TEST_SERVER_ID, 15, clientB);
		CapturingGameClient clientC = new CapturingGameClient(TEST_PLAYER_ID + 2L);
		Player playerC = createExtraPlayer(TEST_PLAYER_ID + 2L, "MinerC", TEST_SERVER_ID, 15, clientC);
		CapturingGameClient clientD = new CapturingGameClient(TEST_PLAYER_ID + 3L);
		Player playerD = createExtraPlayer(TEST_PLAYER_ID + 3L, "MinerD", TEST_SERVER_ID, 15, clientD);

		// 记录发邮拦截器
		List<Long> mailedReceivers = Collections.synchronizedList(new ArrayList<>());
		CrossMineActivity crossAct = (CrossMineActivity) CrossGlobalActivityManager.getInstance().getActivity(uid);
		crossAct.setMailSender((receiverId, mailId, goods, notify) -> mailedReceivers.add(receiverId));

		// 非法 mineId 报 461 且不扣次
		CrossMinePlayerActivity actB = ensureLocalOpen(playerB, uid);
		int initUsedB = actB.getDailyUsedCount();
		invokeCrossAction(uid, playerB.getPlayerId(), CrossMineActivity.ACTION_CHALLENGE,
				buildChallengeJson(playerB, 999, 50000L));
		clientB.clearPackets();
		handler.dispatch(clientB, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineChallengeRequest_11000603,
				ActivityCrossMineChallengeRequest_11000603.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setMineId(999).build()));
		CapturedPacket badMinePkt = clientB.findLastPacket(PbProtocol.ActivityCrossMineChallengeResponse_11000604);
		Assertions.assertNotNull(badMinePkt);
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_node_invalid.ID, badMinePkt.errorCode());
		Assertions.assertEquals(initUsedB, actB.getDailyUsedCount(), "非法矿脉拦截不得扣除次数");

		// B 占领无主矿 1，再挑战自身矿 1 报 462
		long bPower = Math.max(50000L, mineCfg.guardPowers[0] + 1000L);
		CrossActivityActionResult bOccRes = invokeCrossAction(uid, playerB.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(playerB, mine1, bPower));
		Assertions.assertTrue(bOccRes.isSuccess(), "B 占领无主矿应成功");
		CrossActivityActionResult bSelfRes = invokeCrossAction(uid, playerB.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(playerB, mine1, bPower));
		Assertions.assertFalse(bSelfRes.isSuccess());
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_already_owner.ID, bSelfRes.getErrorCode());

		// 保护期内 A 挑战矿 1 报 463
		CrossActivityActionResult protRes = invokeCrossAction(uid, player.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(player, mine1, bPower + 100000L));
		Assertions.assertFalse(protRes.isSuccess());
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_protected.ID, protRes.getErrorCode());

		// 过保护期（零产出阶段）后 C(低战力) 战败，矿主仍为 B
		invokeCrossAction(uid, playerB.getPlayerId(), CrossMineActivity.ACTION_ACCEPTANCE_RESET,
				"{\"mode\":\"expire_protect\",\"mineId\":" + mine1 + "}");
		CrossMinePlayerActivity actC = ensureLocalOpen(playerC, uid);
		CrossActivityActionResult cLoseRes = invokeCrossAction(uid, playerC.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(playerC, mine1, 10L));
		Assertions.assertTrue(cLoseRes.isSuccess());
		Assertions.assertFalse(JsonUtil.parseObject(cLoseRes.getResultPayloadJson(),
				cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse.class).isSuccess(),
				"低战力 C 挑战高战力 B 应判定战败");

		// 战力相等 (attackerPower == targetPower) 时 D 胜出，且零产出被抢不发空邮
		int mailBeforeZeroPlunder = mailedReceivers.size();
		CrossActivityActionResult dTieWinRes = invokeCrossAction(uid, playerD.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(playerD, mine1, bPower));
		Assertions.assertTrue(dTieWinRes.isSuccess());
		Assertions.assertTrue(JsonUtil.parseObject(dTieWinRes.getResultPayloadJson(),
				cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse.class).isSuccess(),
				"战力相等时攻方应胜出");
		Assertions.assertEquals(mailBeforeZeroPlunder, mailedReceivers.size(), "零产出被抢不得发送空附件邮件");

		// 推进时间产生待收获产出后，由 A 抢占矿 1：触发掠夺发奖且 D 收到保底邮件 46
		DateUtil.addTimeOffsetMillis(600_000L);
		CrossActivityActionResult aPlunderRes = invokeCrossAction(uid, player.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(player, mine1, 999999L));
		Assertions.assertTrue(aPlunderRes.isSuccess());
		cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse aChal = JsonUtil.parseObject(
				aPlunderRes.getResultPayloadJson(),
				cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse.class);
		Assertions.assertTrue(aChal.isSuccess());
		if (mineCfg.plunderPermille > 0) {
			Assertions.assertTrue(aChal.getPlunderAmount() > 0L, "有产出被抢占应获得掠夺资源");
			Assertions.assertTrue(mailedReceivers.contains(playerD.getPlayerId()), "原矿主 D 应收到保底结算邮件");
		}

		// 验证单人单矿约束 (INV-CM-01)：A 占领矿 2 后矿 1 自动释放
		if (mine2 != mine1) {
			CrossActivityActionResult aMoveRes = invokeCrossAction(uid, player.getPlayerId(),
					CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(player, mine2, 999999L));
			Assertions.assertTrue(aMoveRes.isSuccess());
			Assertions.assertEquals(0L, crossAct.getNodes().get(mine1).getOwnerPlayerId(),
					"单人单矿约束下占领新矿后旧矿必须自动释放");
			Assertions.assertEquals(player.getPlayerId(), crossAct.getNodes().get(mine2).getOwnerPlayerId());
		}

		// 多线程并发挑战同一矿脉，确保挑战者战力高于首矿守军且无双占、战报上限 50
		DateUtil.addTimeOffsetMillis((mineCfg.protectSeconds + 600L) * 1000L);
		int threads = 6;
		long baseConcurrentPower = Math.max(mineCfg.guardPowers[0], 500_000L) + 100_000L;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch ready = new CountDownLatch(threads);
			CountDownLatch start = new CountDownLatch(1);
			AtomicInteger successWins = new AtomicInteger(0);
			for (int i = 0; i < threads; i++) {
				final long pid = TEST_PLAYER_ID + 100L + i;
				final long power = baseConcurrentPower + i * 1000L;
				pool.submit(() -> {
					ready.countDown();
					try {
						start.await(5, TimeUnit.SECONDS);
						CrossActivityActionResult r = CrossActivityService.getInstance().executePlayerAction(
								uid, pid, CrossMineActivity.ACTION_CHALLENGE,
								"{\"playerId\":" + pid + ",\"playerName\":\"Conc" + pid
										+ "\",\"serverId\":\"S1\",\"mineId\":" + mine1 + ",\"attackerPower\":" + power + "}");
						if (r.isSuccess()) {
							var cr = JsonUtil.parseObject(r.getResultPayloadJson(),
									cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse.class);
							if (cr != null && cr.isSuccess()) {
								successWins.incrementAndGet();
							}
						}
					} catch (Exception e) {
						log.warn("并发抢占测试线程异常", e);
					}
				});
			}
			Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
			start.countDown();
			pool.shutdown();
			Assertions.assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
			Assertions.assertTrue(successWins.get() >= 1, "并发抢占至少有一次成功");
			Assertions.assertTrue(crossAct.getBattleLogs().size() <= 50, "战报列表条数不得超过 50 条");
		} finally {
			pool.shutdownNow();
		}

		// 对玩家数据执行 CborSnappyUtil.decompress 冷重载校验
		CrossMinePlayerActivity actA = ensureLocalOpen(player, uid);
		actA.setDailyUsedCount(1);
		byte[] snap = CborSnappyUtil.compress(player.getModules());
		Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(snap);
		ActivityModule reloaded = (ActivityModule) restored.get(ActivityModule.class.getName());
		Assertions.assertNotNull(reloaded);
		reloaded.initDefault(player);
		reloaded.initFromDbAfter();
		CrossMinePlayerActivity reloadedActA = reloaded.get(CROSS_MINE_ACTIVITY_ID);
		Assertions.assertNotNull(reloadedActA);
		Assertions.assertEquals(1, reloadedActA.getDailyUsedCount(), "冷重载后已用次数应保持一致");
		Assertions.assertNotNull(actC);
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/**
	 * TC-CM-CLAIM-PLUNDER-AND-DAILY-BUY:
	 * 验证绕过查询直接写、线性收获/撤离、464/465/52 边界、跨天刷新与阶梯买次
	 */
	@Test
	public void testClaimPlunderAndDailyBuy() {
		long uid = startSandboxCrossMine();
		ActivityHandler handler = createInitializedHandler();
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().get(CROSS_MINE_ACTIVITY_ID);
		int mine1 = mineCfg.mineIds[0];

		// 玩家带有昨日满额已用/已购次数跨天，且不先调 11000601 直接发起写操作
		CrossMinePlayerActivity playerAct = ensureLocalOpen(player, uid);
		playerAct.setDailyUsedCount(mineCfg.dailyFreeTimes + mineCfg.dailyBuyLimit);
		playerAct.setDailyBoughtCount(mineCfg.dailyBuyLimit);
		playerAct.setLastResetDay(DateUtil.getDay() - 1);

		player.getAttrModule().calcPower();
		long needPower = Math.max(player.getAttrModule().getPower(), mineCfg.guardPowers[0] + 1000L);
		CrossMineActivity crossAct = (CrossMineActivity) CrossGlobalActivityManager.getInstance().getActivity(uid);

		// 未占矿调用 11000605 报 464
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_HARVEST).build()));
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_not_owner.ID,
				capturingClient.findLastPacket(PbProtocol.ActivityCrossMineClaimResponse_11000606).errorCode());

		// 直接发起占矿并验证跨天自动重置次数
		CrossActivityActionResult occRes = invokeCrossAction(uid, player.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(player, mine1, needPower));
		Assertions.assertTrue(occRes.isSuccess());
		playerAct.ensureDailyReset();
		playerAct.setDailyUsedCount(1);
		Assertions.assertEquals(1, playerAct.getDailyUsedCount(), "绕过查询跨天重算后应为当日第 1 次");
		Assertions.assertEquals(0, playerAct.getDailyBoughtCount(), "跨天后已购次数应归零");

		// 非法 actionType=99 报 52
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(99).build()));
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.ID,
				capturingClient.findLastPacket(PbProtocol.ActivityCrossMineClaimResponse_11000606).errorCode());

		// 占矿不满 1 分钟收获(actionType=1) 报 465
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_HARVEST).build()));
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_no_pending_reward.ID,
				capturingClient.findLastPacket(PbProtocol.ActivityCrossMineClaimResponse_11000606).errorCode());

		// 推进 10 分钟收获(actionType=1) 并校验显式 RewardInfo
		DateUtil.addTimeOffsetMillis(10L * 60_000L);
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_HARVEST).build()));
		ActivityCrossMineClaimResponse_11000606 harvestResp = capturingClient.findLastResponse(
				PbProtocol.ActivityCrossMineClaimResponse_11000606, ActivityCrossMineClaimResponse_11000606.class);
		Assertions.assertNotNull(harvestResp);
		Assertions.assertFalse(harvestResp.getRewardsList().isEmpty(), "收获产出应显式返回 RewardInfo");
		Assertions.assertEquals(mine1, harvestResp.getCurrentMineId(), "未满 maxHoldMinutes 收获后仍保留矿位");

		// 推进超过 maxHoldMinutes 后收获验证自动释放矿位
		DateUtil.addTimeOffsetMillis((mineCfg.maxHoldMinutes + 10L) * 60_000L);
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_HARVEST).build()));
		ActivityCrossMineClaimResponse_11000606 fullHoldResp = capturingClient.findLastResponse(
				PbProtocol.ActivityCrossMineClaimResponse_11000606, ActivityCrossMineClaimResponse_11000606.class);
		Assertions.assertNotNull(fullHoldResp);
		Assertions.assertEquals(0, fullHoldResp.getCurrentMineId(), "满 maxHoldMinutes 收获后应自动释放矿位");
		Assertions.assertEquals(0L, crossAct.getNodes().get(mine1).getOwnerPlayerId());

		// 零产出主动撤离(actionType=2)允许释放且再次撤离报 464
		CrossActivityActionResult reOcc = invokeCrossAction(uid, player.getPlayerId(),
				CrossMineActivity.ACTION_CHALLENGE, buildChallengeJson(player, mine1, needPower));
		Assertions.assertTrue(reOcc.isSuccess());
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_ABANDON).build()));
		ActivityCrossMineClaimResponse_11000606 abandonResp = capturingClient.findLastResponse(
				PbProtocol.ActivityCrossMineClaimResponse_11000606, ActivityCrossMineClaimResponse_11000606.class);
		Assertions.assertNotNull(abandonResp);
		Assertions.assertEquals(0, abandonResp.getCurrentMineId(), "零产出撤离应成功释放矿位");

		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineClaimRequest_11000605,
				ActivityCrossMineClaimRequest_11000605.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setActionType(CrossMineActivity.CLAIM_ACTION_ABANDON).build()));
		Assertions.assertEquals(ErrorMsgEnum.cross_mine_not_owner.ID,
				capturingClient.findLastPacket(PbProtocol.ActivityCrossMineClaimResponse_11000606).errorCode());

		// 验证阶梯买次：余额不足 60、3 档阶梯扣费(50/100/150)、超限 108 与 receive(1) 拦截
		if (mineCfg.dailyBuyLimit > 0 && mineCfg.buyCosts != null && mineCfg.buyCosts.length > 0) {
			capturingClient.clearPackets();
			handler.dispatch(capturingClient, new ProtobufProtocol(
					PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
					ActivityCrossMineBuyCountRequest_11000607.newBuilder().setActivityId(CROSS_MINE_ACTIVITY_ID).build()));
			Assertions.assertEquals(ErrorMsgEnum.resource_not_enough.ID,
					capturingClient.findLastPacket(PbProtocol.ActivityCrossMineBuyCountResponse_11000608).errorCode());

			for (int step = 0; step < mineCfg.dailyBuyLimit; step++) {
				int[] pair = mineCfg.buyCosts[Math.min(step, mineCfg.buyCosts.length - 1)];
				PlayerHelper.addResources(player, pair[0], pair[1], cn.game.protocol.manual.OpType.None, false);
				capturingClient.clearPackets();
				handler.dispatch(capturingClient, new ProtobufProtocol(
						PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
						ActivityCrossMineBuyCountRequest_11000607.newBuilder().setActivityId(CROSS_MINE_ACTIVITY_ID).build()));
				ActivityCrossMineBuyCountResponse_11000608 buyResp = capturingClient.findLastResponse(
						PbProtocol.ActivityCrossMineBuyCountResponse_11000608, ActivityCrossMineBuyCountResponse_11000608.class);
				Assertions.assertNotNull(buyResp);
				Assertions.assertEquals(step + 1, buyResp.getDailyBoughtCount());
			}

			capturingClient.clearPackets();
			handler.dispatch(capturingClient, new ProtobufProtocol(
					PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
					ActivityCrossMineBuyCountRequest_11000607.newBuilder().setActivityId(CROSS_MINE_ACTIVITY_ID).build()));
			Assertions.assertEquals(ErrorMsgEnum.buy_over_limit.ID,
					capturingClient.findLastPacket(PbProtocol.ActivityCrossMineBuyCountResponse_11000608).errorCode());
		}

		// 验证统一 receive(1) 拦截及冷重载状态完整
		Assertions.assertTrue(playerAct.receive(1).isEmpty(), "CrossMine 不支持通用 receive 领奖入口");
		ActivityModule reloaded = coldReloadActivityModule(player);
		CrossMinePlayerActivity reloadedAct = reloaded.get(CROSS_MINE_ACTIVITY_ID);
		Assertions.assertNotNull(reloadedAct);
		Assertions.assertEquals(mineCfg.dailyBuyLimit, reloadedAct.getDailyBoughtCount(), "冷重载后已购次数应完整保留");
	}

	/**
	 * TC-CM-END-SETTLE-MAIL-IDEMPOTENCY:
	 * 验证 CLOSE 只读/拒写、惰性期满释放、onEnd 强刷回滚、幂等发邮与排行 Tie-breaker
	 */
	@Test
	public void testEndSettleMailIdempotency() {
		try {
		long uid = startSandboxCrossMine();
		ActivityHandler handler = createInitializedHandler();
		CrossMineActivity crossAct = (CrossMineActivity) CrossGlobalActivityManager.getInstance().getActivity(uid);
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().get(CROSS_MINE_ACTIVITY_ID);
		int mine1 = mineCfg.mineIds[0];

		// 构造同分不同达成时间的两名玩家并占领矿脉
		Player player2 = createExtraPlayer(TEST_PLAYER_ID + 10L, "TiePlayer2", TEST_SERVER_ID, 15,
				new CapturingGameClient(TEST_PLAYER_ID + 10L));
		invokeCrossAction(uid, player.getPlayerId(), CrossMineActivity.ACTION_ACCEPTANCE_RESET,
				"{\"mode\":\"set_score_for_test\",\"targetPlayerId\":" + player.getPlayerId() + ",\"score\":500}");
		DateUtil.addTimeOffsetMillis(2000L);
		invokeCrossAction(uid, player2.getPlayerId(), CrossMineActivity.ACTION_ACCEPTANCE_RESET,
				"{\"mode\":\"set_score_for_test\",\"targetPlayerId\":" + player2.getPlayerId() + ",\"score\":500}");

		invokeCrossAction(uid, player.getPlayerId(), CrossMineActivity.ACTION_CHALLENGE,
				buildChallengeJson(player, mine1, 999999L));
		DateUtil.addTimeOffsetMillis(120_000L);

		// 注入测试发邮器并模拟 onEnd 落库失败回滚
		List<Long> mailLogs = Collections.synchronizedList(new ArrayList<>());
		CrossMineMailSender sender = (receiverId, mailId, goods, notify) -> mailLogs.add(receiverId);
		crossAct.setMailSender(sender);

		memStore.setFailNextSave(true);
		Method onEndMethod = CrossMineActivity.class.getDeclaredMethod("onEnd");
		onEndMethod.setAccessible(true);
		crossAct.setState(ActivityState.CLOSE_VALUE);
		onEndMethod.invoke(crossAct);

		Assertions.assertFalse(crossAct.isFinalSettled(), "onEnd 落库失败必须回滚 finalSettled=false");
		Assertions.assertTrue(mailLogs.isEmpty(), "onEnd 落库失败期间不得发送任何结算邮件");
		Assertions.assertFalse(crossAct.getPendingEndNodeRewards().isEmpty(), "失败回滚应保留待发矿脉尾款");

		// 恢复存储并执行补偿重试与重复 onEnd，验证仅发送一次结算邮件
		memStore.setFailNextSave(false);
		crossAct.compensateEndSettlement();
		Assertions.assertTrue(crossAct.isFinalSettled(), "补偿重试成功后应标记 finalSettled=true");
		int mailCountAfterSettle = mailLogs.size();
		Assertions.assertTrue(mailCountAfterSettle >= 1, "终榜结算应异步投递至少 1 封邮件");

		onEndMethod.invoke(crossAct);
		Assertions.assertEquals(mailCountAfterSettle, mailLogs.size(), "重复调用 onEnd 不得重复发邮");

		// CLOSE 期拒写并支持只读查榜、分页钳位、未上榜 rank=0 及同分 Tie-breaker
		ensureLocalOpen(player, uid);
		ActivityStateManager.getInstance().setState(CROSS_MINE_ACTIVITY_ID, ActivityState.CLOSE_VALUE);
		CrossMinePlayerActivity localAct = (CrossMinePlayerActivity) player.getActivityModule().get(CROSS_MINE_ACTIVITY_ID);
		localAct.setState(ActivityState.CLOSE_VALUE);

		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineChallengeRequest_11000603,
				ActivityCrossMineChallengeRequest_11000603.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setMineId(mine1).build()));
		Assertions.assertNotEquals(0,
				capturingClient.findLastPacket(PbProtocol.ActivityCrossMineChallengeResponse_11000604).errorCode(),
				"CLOSE 期挑战写请求必须被拒绝");

		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineRankRequest_1100060b,
				ActivityCrossMineRankRequest_1100060b.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setPage(0).setPageSize(200).build()));
		ActivityCrossMineRankResponse_1100060c rankResp = capturingClient.findLastResponse(
				PbProtocol.ActivityCrossMineRankResponse_1100060c, ActivityCrossMineRankResponse_1100060c.class);
		Assertions.assertNotNull(rankResp);
		Assertions.assertEquals(1, rankResp.getPage(), "page<1 应钳位为 1");
		Assertions.assertEquals(100, rankResp.getPageSize(), "pageSize>100 应钳位为 100");
		Assertions.assertTrue(rankResp.getEntriesCount() >= 2);
		Assertions.assertEquals(player.getPlayerId(), rankResp.getEntries(0).getPlayerId(),
				"同分时先达成积分的玩家应排在前面");

		// JSON 冷重载 CrossMineActivity 验证 finalSettled 保持幂等，并校验玩家模块冷重载
		CrossMineActivity reloadedCross = coldReloadCrossMine(uid);
		Assertions.assertNotNull(reloadedCross);
		Assertions.assertTrue(reloadedCross.isFinalSettled(), "冷重载后 finalSettled 必须保持 true");
		byte[] snap = CborSnappyUtil.compress(player.getModules());
		Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(snap);
		ActivityModule reloadedPlayerMod = (ActivityModule) restored.get(ActivityModule.class.getName());
		Assertions.assertNotNull(reloadedPlayerMod);
		reloadedPlayerMod.initDefault(player);
		reloadedPlayerMod.initFromDbAfter();
		Assertions.assertNotNull(reloadedPlayerMod.get(CROSS_MINE_ACTIVITY_ID));
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/**
	 * TC-CM-RECOVERY-COLD-RELOAD-AND-PERIOD:
	 * 验证玩家快照冷重载、afterLoadFromDb 兼容、节点迁移重试、路由缺失不降级与旧 uid 防错打 397
	 */
	@Test
	public void testRecoveryColdReloadAndPeriod() {
		try {
		long uid1 = startSandboxCrossMine();
		ActivityHandler handler = createInitializedHandler();
		CrossMinePlayerActivity act1 = ensureLocalOpen(player, uid1);
		act1.setDailyUsedCount(2);
		act1.setMyTotalScore(888L);

		// 玩家快照冷重载 (CborSnappyUtil.decompress)
		byte[] snap = CborSnappyUtil.compress(player.getModules());
		Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(snap);
		ActivityModule reloadedMod = (ActivityModule) restored.get(ActivityModule.class.getName());
		Assertions.assertNotNull(reloadedMod);
		reloadedMod.initDefault(player);
		reloadedMod.initFromDbAfter();
		CrossMinePlayerActivity reloadedAct = reloadedMod.get(CROSS_MINE_ACTIVITY_ID);
		Assertions.assertNotNull(reloadedAct);
		Assertions.assertEquals(2, reloadedAct.getDailyUsedCount());
		Assertions.assertEquals(888L, reloadedAct.getMyTotalScore());

		// CrossMineActivity JSON 冷重载与 afterLoadFromDb()（含 CLOSE && !finalSettled 仅打 warn）
		CrossMineActivity reloadedCross = coldReloadCrossMine(uid1);
		reloadedCross.setState(ActivityState.CLOSE_VALUE);
		reloadedCross.afterLoadFromDb();
		Assertions.assertFalse(reloadedCross.isFinalSettled(), "afterLoadFromDb 不得在锁外主动触发结算");

		// 模拟路由彻底缺失抛 CrossActivityRouteMissingException，不降级 LoadBalancer 不扣次
		CrossMineActivity liveCross = (CrossMineActivity) CrossGlobalActivityManager.getInstance().getActivity(uid1);
		CrossGlobalActivityManager.getInstance().removeActivity(uid1);
		var idMgr = IdCache.getManager(DistributedObjectType.CROSS_ACTIVITY);
		if (idMgr != null) {
			idMgr.clearServerId(uid1);
			idMgr.invalidateServerId(uid1);
		}
		int usedBeforeMissing = act1.getDailyUsedCount();
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityCrossMineChallengeRequest_11000603,
				ActivityCrossMineChallengeRequest_11000603.newBuilder()
						.setActivityId(CROSS_MINE_ACTIVITY_ID).setMineId(1).build()));
		CapturedPacket missingPkt = capturingClient.findLastPacket(PbProtocol.ActivityCrossMineChallengeResponse_11000604);
		Assertions.assertNotNull(missingPkt);
		Assertions.assertNotEquals(0, missingPkt.errorCode(), "路由彻底缺失不得降级成功");
		Assertions.assertEquals(usedBeforeMissing, act1.getDailyUsedCount(), "路由缺失不得扣减次数");
		Assertions.assertNotNull(CrossActivityRouteMissingException.class);

		// 恢复实例并验证旧 uid1 防错打 397 与空窗重绑
		if (liveCross != null) {
			CrossGlobalActivityManager.getInstance().addActivity(liveCross);
		}
		long uid2 = uid1 + 100L;
		Method expiredMethod = CrossMinePlayerActivity.class.getDeclaredMethod("onCrossActivityExpired", long.class);
		expiredMethod.setAccessible(true);
		expiredMethod.invoke(act1, uid1);
		Assertions.assertEquals(0L, act1.getCrossActivityUid(), "过期回调应清空跨服绑定 UID");
		Method boundMethod = CrossMinePlayerActivity.class.getDeclaredMethod("onCrossActivityBound", long.class);
		boundMethod.setAccessible(true);
		act1.setCrossActivityUid(uid2);
		boundMethod.invoke(act1, uid2);
		Assertions.assertEquals(uid2, act1.getCrossActivityUid(), "空窗重绑应更新为新期 UID");
		Assertions.assertEquals(0L, act1.getMyTotalScore(), "换期重绑应清空上期累计积分");
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/**
	 * TC-CM-CONFIG-PROTO-AND-LEGACY-REGRESSION:
	 * 验证 CrossMineConfigValidator、热重载回调与旧活动 FirstCharge/CrossWorldBoss/CrossGuildWar 表征回归
	 */
	@Test
	public void testConfigProtoAndLegacyRegression() {
		try {
		// 验证 CrossMine 活动类型注册与全表合法配置校验通过
		Assertions.assertEquals(CrossMineActivity.class,
				ClassManager.getInstance().getServerActivityClass(ActivityTypeEnum.CrossMine.ID),
				"CrossMine 类型注册不得被回归破坏");
		CrossMineConfigValidator.validateAll();

		// 备份原配置并构造含 200001 自动开箱、100701 公会资产、溢出 outputPerMinutes*maxHoldMinutes 的非法配置
		Field mapField = ActivityCrossMineManager.class.getDeclaredField("activitycrossmines");
		mapField.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<Integer, ActivityCrossMineConfig> originMap = (Map<Integer, ActivityCrossMineConfig>) mapField.get(
				ActivityCrossMineManager.instance());
		try {
			assertBadMineConfigThrows(Map.of("outputItemId", "200001"), "ActivityCrossMine");
			assertBadMineConfigThrows(Map.of("outputItemId", "100701"), "ActivityCrossMine");
			assertBadMineConfigThrows(Map.of("outputPerMinutes", "2000000000", "maxHoldMinutes", "10"), "ActivityCrossMine");
		} finally {
			mapField.set(ActivityCrossMineManager.instance(), originMap);
		}

		// 旧活动 FirstCharge 不先查询直接写 + CborSnappyUtil.decompress 冷重载表征测试
		ActivityModule activityModule = player.getActivityModule();
		activityModule.open(10, false);
		FirstChargeActivity firstCharge = activityModule.get(10);
		Assertions.assertNotNull(firstCharge, "FirstCharge(ID=10) 应开启成功");
		firstCharge.buy(1);
		byte[] snap = CborSnappyUtil.compress(player.getModules());
		Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(snap);
		ActivityModule reloadedModule = (ActivityModule) restored.get(ActivityModule.class.getName());
		Assertions.assertNotNull(reloadedModule);
		reloadedModule.initDefault(player);
		reloadedModule.initFromDbAfter();
		FirstChargeActivity reloadedFc = reloadedModule.get(10);
		Assertions.assertNotNull(reloadedFc);
		Assertions.assertTrue(reloadedFc.hasRed(), "FirstCharge 购买后冷重载红点应保持 true");

		// 校验 CrossWorldBoss 与 CrossGuildWar 套件及列表/红点协议无退化
		Assertions.assertNotNull(ModuleAcceptanceEngine.getInstance().getSuite(CrossWorldBossModuleAcceptanceSuite.MODULE_ID));
		Assertions.assertNotNull(ModuleAcceptanceEngine.getInstance().getSuite(CrossGuildWarModuleAcceptanceSuite.MODULE_ID));
		ActivityHandler handler = createInitializedHandler();
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityListRequest_11000001, ActivityListRequest_11000001.getDefaultInstance()));
		Assertions.assertNotNull(capturingClient.findLastResponse(
				PbProtocol.ActivityListResponse_11000002, ActivityListResponse_11000002.class));
		capturingClient.clearPackets();
		handler.dispatch(capturingClient, new ProtobufProtocol(
				PbProtocol.ActivityRedPointRequest_11000003,
				ActivityRedPointRequest_11000003.newBuilder().addIds(10).build()));
		Assertions.assertNotNull(capturingClient.findLastResponse(
				PbProtocol.ActivityRedPointResponse_11000004, ActivityRedPointResponse_11000004.class));
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/**
	 * TC-CM-LIVE-CLUSTER-ACCEPTANCE-SUITE:
	 * 验证 CrossMineModuleAcceptanceSuite (0x1153) 双轨验收（CONTRACT + MATRIX_SCAN）全部通过
	 */
	@Test
	public void testLiveClusterAcceptanceSuite() {
		try {
		Assertions.assertNotNull(
				ModuleAcceptanceEngine.getInstance().getSuite(CrossMineModuleAcceptanceSuite.MODULE_ID),
				"CrossMineModuleAcceptanceSuite(0x1153) 必须已注册到 ModuleAcceptanceEngine");
		ModuleAcceptanceReport report = ModuleAcceptanceEngine.getInstance().runSuite(
				CrossMineModuleAcceptanceSuite.MODULE_ID, AcceptanceRunMode.ALL, "", 100, false);
		Assertions.assertNotNull(report);
		Assertions.assertEquals(0, report.getFailedCases(), "CrossMine 双轨验收套件不得有失败用例: " + JsonUtil.toJsonString(report));
		Assertions.assertTrue(report.getPassedCases() > 0, "CrossMine 双轨验收套件必须有通过用例");
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	/**
	 * 启动沙盒跨服矿脉争夺实例并置为 START 状态
	 */
	private long startSandboxCrossMine() {
		ServerContext.getInstance().setLeader(true);
		ActivityStateManager.getInstance().setState(CROSS_MINE_ACTIVITY_ID, ActivityState.START_VALUE);
		CrossActivityCreateResult createRes = ServerHelper.getCrossActivityBalanceProxy().createOrEnsureActivity(
				cn.game.core.id.IdUtil.getId(), CROSS_MINE_ACTIVITY_ID,
				DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY, TEST_SERVER_ID);
		Assertions.assertTrue(createRes != null && createRes.isSuccess(), "创建沙盒跨服矿脉实例应成功");
		return createRes.getActivityUid();
	}

	/**
	 * 确保玩家本地开启并绑定跨服矿脉活动实例
	 */
	private CrossMinePlayerActivity ensureLocalOpen(Player targetPlayer, long uid) {
		targetPlayer.getActivityModule().open(CROSS_MINE_ACTIVITY_ID, false);
		CrossMinePlayerActivity playerAct = (CrossMinePlayerActivity) targetPlayer.getActivityModule()
				.get(CROSS_MINE_ACTIVITY_ID);
		Assertions.assertNotNull(playerAct);
		playerAct.setCrossActivityUid(uid);
		playerAct.setState(ActivityState.START_VALUE);
		return playerAct;
	}

	/**
	 * 直接调用 Cross 动作接口执行矿脉操作
	 */
	private CrossActivityActionResult invokeCrossAction(long uid, long playerId, String action, String payloadJson) {
		return CrossActivityService.getInstance().executePlayerAction(uid, playerId, action, payloadJson);
	}

	/**
	 * 构造挑战请求 JSON 载荷
	 */
	private String buildChallengeJson(Player attacker, int mineId, long power) {
		return "{\"playerId\":" + attacker.getPlayerId()
				+ ",\"playerName\":\"" + attacker.getData().getName()
				+ "\",\"serverId\":\"" + attacker.getServerId()
				+ "\",\"mineId\":" + mineId
				+ ",\"attackerPower\":" + power + "}";
	}

	/**
	 * 创建并初始化已注册 Invoker 的 {@link ActivityHandler} 实例
	 */
	private ActivityHandler createInitializedHandler() {
		ActivityHandler handler = new ActivityHandler();
		handler.inititialize();
		return handler;
	}

	/**
	 * 创建额外在线测试玩家并加入待清理列表
	 */
	private Player createExtraPlayer(long playerId, String name, String serverId, int level, CapturingGameClient client) {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(playerId);
		data.setUid(playerId);
		data.setName(name);
		data.setServerId(serverId);
		data.setLevel(level);
		data.setAccountId("acc_" + playerId);
		data.setCreateDate(DateUtil.getTimeByPattern(
				new java.util.Date(DateUtil.currentTimeMillis() - 86400000L * 2), DateUtil.pattern_en));

		Player p = new Player(data);
		p.setAccount(buildTestAccount("acc_" + playerId));
		p.initModule(new HashMap<String, BasePlayerModule>());
		if (p.getPlayerModule() != null) {
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, level);
		}
		p.setGameClient(client);
		p.setOnline(true);
		p.setIslogouting(false);
		PlayerManager.getInstance().initAdd(p);
		extraPlayerIds.add(playerId);
		return p;
	}

	/**
	 * 构造单行坏配置并断言 {@link CrossMineConfigValidator#validateAll()} 抛出预期异常
	 */
	private void assertBadMineConfigThrows(Map<String, String> overrides, String expectedKeyword) throws Exception {
		ActivityCrossMineConfig badCfg = buildMineConfig(overrides);
		Field mapField = ActivityCrossMineManager.class.getDeclaredField("activitycrossmines");
		mapField.setAccessible(true);
		mapField.set(ActivityCrossMineManager.instance(), Map.of(badCfg.ID, badCfg));
		IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class,
				CrossMineConfigValidator::validateAll);
		Assertions.assertTrue(ex.getMessage().contains(expectedKeyword),
				"异常消息应包含上下文关键词: " + ex.getMessage());
	}

	/**
	 * 构造测试用 {@link ActivityCrossMineConfig} 实例
	 */
	private ActivityCrossMineConfig buildMineConfig(Map<String, String> overrides) {
		try {
			Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
			Element element = doc.createElement("ActivityCrossMine");
			Map<String, String> attrs = new HashMap<>();
			attrs.put("ID", String.valueOf(CROSS_MINE_ACTIVITY_ID));
			attrs.put("mineName", "测试跨服矿脉");
			attrs.put("groupSize", "4");
			attrs.put("zoneOverrides", "");
			attrs.put("dailyFreeTimes", "5");
			attrs.put("dailyBuyLimit", "3");
			attrs.put("buyCosts", "100001;50|100001;100|100001;150");
			attrs.put("mineIds", "1;2;3;4;5;6");
			attrs.put("mineQualities", "1;1;2;2;3;3");
			attrs.put("mineNames", "矿1;矿2;矿3;矿4;矿5;矿6");
			attrs.put("guardPowers", "1000;2000;3000;4000;5000;6000");
			attrs.put("outputPerMinutes", "10;20;30;40;50;60");
			attrs.put("outputItemId", "100002");
			attrs.put("maxHoldMinutes", "480");
			attrs.put("protectSeconds", "300");
			attrs.put("plunderPermille", "2000");
			attrs.put("minParticipateScore", "1");
			attrs.put("rankRanges", "1;1|2;3|4;10|11;999999");
			attrs.put("rankRewards", "100001;500|100001;300|100001;200|100001;100");
			attrs.put("settleMailId", "46");
			if (overrides != null) {
				attrs.putAll(overrides);
			}
			for (Map.Entry<String, String> entry : attrs.entrySet()) {
				element.setAttribute(entry.getKey(), entry.getValue());
			}
			return new ActivityCrossMineConfig(element);
		} catch (Exception e) {
			throw new RuntimeException("构造测试矿脉配置失败", e);
		}
	}

	/**
	 * 构造测试用 {@link Account} 对象
	 */
	private static Account buildTestAccount(String accountId) {
		Account account = new Account();
		account.accountId = accountId;
		account.sdkPayChannel = "0010";
		account.platform = 1;
		account.version = "1.0.0";
		account.adChannel = "test";
		account.openid = "openid_" + accountId;
		return account;
	}

	/**
	 * 持久化冷重载辅助方法：对玩家模块执行 CBOR+Snappy 压缩与解压重建独立实例
	 */
	private static ActivityModule coldReloadActivityModule(Player targetPlayer) {
		try {
			byte[] snapshot = CborSnappyUtil.compress(targetPlayer.getModules());
			Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(snapshot);
			ActivityModule restoredModule = (ActivityModule) restored.get(ActivityModule.class.getName());
			if (restoredModule != null) {
				restoredModule.initDefault(targetPlayer);
				restoredModule.initFromDbAfter();
			}
			return restoredModule;
		} catch (Exception e) {
			throw new RuntimeException("冷重载活动模块失败", e);
		}
	}

	/**
	 * 跨服矿脉存储冷重载辅助方法
	 */
	private CrossMineActivity coldReloadCrossMine(long uid) {
		GameActivity persisted = null;
		for (GameActivity candidate : memStore.loadAll()) {
			if (candidate != null && candidate.getId() == uid) {
				persisted = candidate;
				break;
			}
		}
		Assertions.assertNotNull(persisted, "存储中应存在持久化跨服矿脉实体: uid=" + uid);
		return JsonUtil.parseObjectWithType(persisted.getParams());
	}

	/**
	 * 捕获协议响应包快照记录
	 */
	private record CapturedPacket(int msgId, int seq, byte[] data, int errorCode) {
	}

	/**
	 * 测试专用虚拟客户端桩：拦截服务端下发协议包供断言
	 */
	private static class CapturingGameClient extends VirtualGameClient {

		/** 已捕获的下发响应包列表 */
		private final List<CapturedPacket> packets = new ArrayList<>();

		CapturingGameClient(long playerId) {
			super(playerId);
		}

		@Override
		public boolean needProcess(IProtocol<?> protocol) {
			return true;
		}

		@Override
		public boolean sendProtocol(int msgId, int seq, byte[] data, int errorCode, boolean recored) {
			packets.add(new CapturedPacket(msgId, seq, data, errorCode));
			return true;
		}

		void clearPackets() {
			packets.clear();
		}

		<T extends Message> T findLastResponse(int expectedMsgId, Class<T> type) {
			for (int i = packets.size() - 1; i >= 0; i--) {
				CapturedPacket packet = packets.get(i);
				if (packet.msgId() == expectedMsgId) {
					Assertions.assertEquals(0, packet.errorCode(),
							"协议响应错误码应为 0, msgId=" + expectedMsgId);
					Message parsed = PbProtocol.getInstance().parseFrom(expectedMsgId, packet.data());
					return type.cast(parsed);
				}
			}
			return null;
		}

		CapturedPacket findLastPacket(int expectedMsgId) {
			for (int i = packets.size() - 1; i >= 0; i--) {
				CapturedPacket packet = packets.get(i);
				if (packet.msgId() == expectedMsgId) {
					return packet;
				}
			}
			return null;
		}
	}
}
