package cn.game.games.net.game.module.friend;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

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
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Friend;
import cn.game.games.cache.entity.FriendApplication;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostInventoryViewHelper;
import cn.game.games.core.guard.host.HostInventoryViewHelper.InventoryClientView;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.host.HostStandaloneTableSimStore;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.data.mapper.FriendApplicationMapper;
import cn.game.games.net.data.mapper.FriendMapper;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.FriendMsg.FriendApplicationRequest_30000007;
import cn.game.protocol.protobuf.FriendMsg.FriendApplicationResponse_30000008;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyListRequest_30000053;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyListResponse_30000054;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyRequest_30000005;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackListRequest_30000051;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackListResponse_30000052;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackRequest_30000010;
import cn.game.protocol.protobuf.FriendMsg.FriendDeleteRequest_30000009;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftInfo;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftReceiveRequest_30000014;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftReceiveResponse_30000015;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftRequest_30000012;
import cn.game.protocol.protobuf.FriendMsg.FriendInfo;
import cn.game.protocol.protobuf.FriendMsg.FriendListRequest_30000001;
import cn.game.protocol.protobuf.FriendMsg.FriendListResponse_30000002;
import cn.game.protocol.protobuf.FriendMsg.FriendRecommendRequest_30000003;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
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
 * 好友模块（0x30 / {@link FriendModule} / {@link FriendHandler} / {@link Friend} / {@link FriendApplication}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class FriendQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(FriendQualityCageTest.class);

	private static final int FRIEND_MODULE_ID = 0x30;
	/** 好友质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_095_000L;
	/** 虚拟好友/申请人隔离 ID 基址（沙盒区间内，确保不触发任何远程 RPC） */
	private static final long PEER_BASE_ID = 900_000_096_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 20, 0, 0, 0)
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
	private HostStandaloneTableSimStore standaloneStore;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(FRIEND_MODULE_ID, FriendHandler::new);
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
		standaloneStore = HostStandaloneTableSimStore.install();
	}

	@AfterEach
	public void tearDown() {
		if (standaloneStore != null) {
			standaloneStore.close();
			standaloneStore = null;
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("friend cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("好友铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. 好友模块内生不变量三大触发点正反例校准 ====================

	@Test
	public void testFriendModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		long peer1 = PEER_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123071L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(peer1);
			seedIncomingApplication(ctx, peer1);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);
			GameBaseHandler handler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(FRIEND_MODULE_ID);
			Assertions.assertNotNull(handler);

			// 正例：同意好友申请 -> 送礼 -> 双独立分表冷重载，不变量零违背
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendApplicationRequest_30000007,
					FriendApplicationRequest_30000007.newBuilder()
							.addPlayerIds(String.valueOf(peer1)).setAgree(true).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(peer1)).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：receive=true 却 gifted=false（未收礼却已领礼）
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "receive=true without gifted=true",
					p -> {
						Friend f = p.getModule(FriendModule.class).getFriend(peer1);
						f.setGifted(false);
						f.setReceive(true);
					},
					p -> p.getModule(FriendModule.class).getFriend(peer1).setReceive(false));

			// 反例 B：sendGiftCount 超过 GlobalConst.FriendValueGive
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "sendGiftCount exceeds FriendValueGive",
					p -> p.getModule(FriendModule.class).setSendGiftCount(GlobalConst.FriendValueGive + 1),
					p -> p.getModule(FriendModule.class).setSendGiftCount(1));

			// 反例 C：refreshCount 超过 GlobalConst.FriendFresh
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "refreshCount exceeds FriendFresh",
					p -> p.getModule(FriendModule.class).setRefreshCount(GlobalConst.FriendFresh + 1),
					p -> p.getModule(FriendModule.class).setRefreshCount(0));

			// 反例 D：亲密度为负
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "negative friend intimate",
					p -> p.getModule(FriendModule.class).getFriend(peer1).setIntimate(-5),
					p -> p.getModule(FriendModule.class).getFriend(peer1).setIntimate(0));
		}
	}

	// ==================== 2. 双独立表冷重载三态客户端视图全等预言机 ====================

	@Test
	public void testFriendTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		long peer1 = PEER_BASE_ID + 11L;
		long peer2 = PEER_BASE_ID + 12L;
		long peer3 = PEER_BASE_ID + 13L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123072L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(peer1);
			seedPeerSimplePlayer(peer2);
			seedPeerSimplePlayer(peer3);
			seedIncomingApplication(ctx, peer1);
			seedIncomingApplication(ctx, peer2);
			seedIncomingApplication(ctx, peer3);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<FriendAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, FriendQualityCageTest::foldFriendDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 步骤 1：同意 peer1 与 peer2 的好友申请
			ProtocolDispatchResult acc = oracle.dispatchAndVerify(
					PbProtocol.FriendApplicationRequest_30000007,
					FriendApplicationRequest_30000007.newBuilder()
							.addPlayerIds(String.valueOf(peer1))
							.addPlayerIds(String.valueOf(peer2))
							.setAgree(true)
							.build());
			Assertions.assertEquals(0, acc.errorCode());

			// 步骤 2：拒绝 peer3 的好友申请
			ProtocolDispatchResult rej = oracle.dispatchAndVerify(
					PbProtocol.FriendApplicationRequest_30000007,
					FriendApplicationRequest_30000007.newBuilder()
							.addPlayerIds(String.valueOf(peer3))
							.setAgree(false)
							.build());
			Assertions.assertEquals(0, rej.errorCode());

			// 步骤 3：给 peer1 送礼
			ProtocolDispatchResult sendGift = oracle.dispatchAndVerify(
					PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(peer1)).build());
			Assertions.assertEquals(0, sendGift.errorCode());

			// 模拟 peer1 回礼（落库并重采样权威基线），再通过正式协议领取友情点
			ctx.runInMailbox(p -> {
				Friend f1 = p.getModule(FriendModule.class).getFriend(peer1);
				f1.setGifted(true);
				DAO.update(f1);
			});
			oracle.initializeFromRelogin(playerId);

			// 步骤 4：领取 peer1 友情点（+FriendValueEverytime）
			ProtocolDispatchResult recv = oracle.dispatchAndVerify(
					PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(peer1)).build());
			Assertions.assertEquals(0, recv.errorCode());

			// 步骤 5：将 peer2 拉黑，然后删除 peer1
			ProtocolDispatchResult blk = oracle.dispatchAndVerify(
					PbProtocol.FriendBlackRequest_30000010,
					FriendBlackRequest_30000010.newBuilder().setId(String.valueOf(peer2)).build());
			Assertions.assertEquals(0, blk.errorCode());

			ProtocolDispatchResult del = oracle.dispatchAndVerify(
					PbProtocol.FriendDeleteRequest_30000009,
					FriendDeleteRequest_30000009.newBuilder().setId(String.valueOf(peer1)).build());
			Assertions.assertEquals(0, del.errorCode());

			TriStateComparisonReport<FriendAndInventoryView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertFalse(finalReport.viewC().friends().containsKey(peer1), "删除好友后冷重载 View C 不得残留");
			Assertions.assertTrue(finalReport.viewC().blackIds().contains(peer2), "拉黑好友后冷重载 View C 必须保留在黑名单");
			Assertions.assertTrue(finalReport.viewC().applyIds().isEmpty(), "已处理申请在冷重载 View C 必须清空");
		}
	}

	// ==================== 3. 红队 EXP-01/02/04/07 赠礼/领礼计数虚耗、黑名单领友情点、畸形非数字脏写 ====================

	@Test
	public void testRedTeamGiftAndReceiveQuotaLeakBlacklistAndMalformedExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		long peer1 = PEER_BASE_ID + 21L;
		long blackPeer = PEER_BASE_ID + 22L;
		long stranger = PEER_BASE_ID + 23L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123073L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(peer1);
			seedPeerSimplePlayer(blackPeer);
			ctx.runInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				fm.addFriend(peer1, "sandbox_s1", Friend.FRIEND);
				fm.addFriend(blackPeer, "sandbox_s1", Friend.FRIEND);
				// 两位好友均已送礼
				Friend f1 = fm.getFriend(peer1);
				f1.setGifted(true);
				DAO.update(f1);
				Friend fb = fm.getFriend(blackPeer);
				fb.setGifted(true);
				DAO.update(fb);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);

			// 攻击 1（EXP-01/04 畸形载荷 + 失败脏写）：传 ["abc"] 必须返回 request_parameter_error 且不得污染 sendGiftCount / giftReceiveCount！
			ProtocolDispatchResult badGift = spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId("abc").build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badGift.errorCode(),
					"EXP-01 攻破：送礼传入非数字字符串必须返回 request_parameter_error 而非 NumberFormatException");
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()),
					"送礼参数失败后 sendGiftCount 必须保持 0，杜绝 FAILED_REQUEST_PARTIAL_MUTATION");

			ProtocolDispatchResult badRecv = spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId("not_a_num").build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badRecv.errorCode());
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()),
					"领礼参数失败后 giftReceiveCount 必须保持 0");

			// 攻击 2（EXP-02 重复键 & 无效目标不得虚耗每日送礼/领礼额度）：
			ProtocolDispatchResult dupGift = spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder()
							.addFriendId(String.valueOf(peer1)).addFriendId(String.valueOf(peer1)).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupGift.errorCode(),
					"EXP-02 攻破：送礼重复 ID 列表必须拦截 repeat_request，杜绝虚耗每日送礼次数");
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()));

			// 对陌生人送礼/领礼不能虚耗次数
			spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(stranger)).build());
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()),
					"向非好友送礼不得消耗每日 sendGiftCount 额度");
			spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(stranger)).build());
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()),
					"向非好友领礼不得消耗每日 giftReceiveCount 额度");

			// 攻击 3（EXP-03/04 黑名单照领友情点漏洞）：拉黑 blackPeer 后，严禁再领取其友情点！
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendBlackRequest_30000010,
					FriendBlackRequest_30000010.newBuilder().setId(String.valueOf(blackPeer)).build()).errorCode());
			long friendshipBefore = readAsset(ctx, Asset.FriendshipValue.ID);
			spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(blackPeer)).build());
			Assertions.assertEquals(friendshipBefore, readAsset(ctx, Asset.FriendshipValue.ID),
					"EXP-03 攻破：已被拉黑的玩家严禁继续领取友情点（原 giftReceive 漏判 isFriend）！");
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()));

			// 攻击 4（EXP-02 重复键领礼）：[peer1, peer1] 必须前置拦截且零发奖零计数
			ProtocolDispatchResult dupRecv = spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder()
							.addFriendId(String.valueOf(peer1)).addFriendId(String.valueOf(peer1)).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupRecv.errorCode());
			Assertions.assertEquals(friendshipBefore, readAsset(ctx, Asset.FriendshipValue.ID));

			// 正例：单次合法领礼精确 +FriendValueEverytime 且 giftReceiveCount 精确 +1
			ProtocolDispatchResult okRecv = spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(peer1)).build());
			Assertions.assertEquals(0, okRecv.errorCode());
			Assertions.assertEquals(friendshipBefore + GlobalConst.FriendValueEverytime, readAsset(ctx, Asset.FriendshipValue.ID));
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()));
		}
	}

	// ==================== 4. 红队 EXP-02/04/07 申请原子性防部分提交、满好友同意不吞申请、自加防护与刷新上限 ====================

	@Test
	public void testRedTeamApplyAtomicityFullFriendPreserveAndRefreshCapExploits() {
		long playerId = SANDBOX_BASE_ID + 4L;
		long strangerA = PEER_BASE_ID + 31L;
		long blackB = PEER_BASE_ID + 32L;
		long applicantC = PEER_BASE_ID + 33L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123074L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(strangerA);
			seedPeerSimplePlayer(blackB);
			seedPeerSimplePlayer(applicantC);
			ctx.runInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				fm.addFriend(blackB, "sandbox_s1", Friend.BLACK);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);

			// 攻击 1（S1 FAILED_REQUEST_PARTIAL_MUTATION）：批量申请 [陌生人A, 黑名单B] 必须全批原子拒绝，严禁 A 已写入 myApplications 且计数 +2！
			ProtocolDispatchResult mixedApply = spi.sendProtocol(playerId, PbProtocol.FriendApplyRequest_30000005,
					FriendApplyRequest_30000005.newBuilder()
							.addPlayerIds(String.valueOf(strangerA))
							.addPlayerIds(String.valueOf(blackB))
							.build());
			Assertions.assertEquals(ErrorMsgEnum.black_friend_not_send.getId(), mixedApply.errorCode());
			Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getModule(FriendModule.class)
					.getMyApplications().contains(strangerA))),
					"EXP-04 攻破：批量申请因含黑名单 B 被拒绝时，A 绝不得被提前写入 myApplications！");
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getApplicationCount()),
					"批量申请失败后 applicationCount 必须保持 0！");

			// 攻击 2（EXP-01/02）：申请自己 / 非数字字符串 / 重复 ID / 空列表 均不得增加 applicationCount 或抛异常
			ProtocolDispatchResult selfApply = spi.sendProtocol(playerId, PbProtocol.FriendApplyRequest_30000005,
					FriendApplyRequest_30000005.newBuilder().addPlayerIds(String.valueOf(playerId)).build());
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getApplicationCount()),
					"向自己发起好友申请不得消耗每日 applicationCount");
			Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getModule(FriendModule.class)
					.addFriend(playerId, "sandbox_s1", Friend.FRIEND))),
					"addFriend 严禁允许把自己加为好友");

			ProtocolDispatchResult badBlack = spi.sendProtocol(playerId, PbProtocol.FriendBlackRequest_30000010,
					FriendBlackRequest_30000010.newBuilder().setId("bad_id").build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badBlack.errorCode());
			ProtocolDispatchResult badDel = spi.sendProtocol(playerId, PbProtocol.FriendDeleteRequest_30000009,
					FriendDeleteRequest_30000009.newBuilder().setId("bad_id").build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badDel.errorCode());

			// 攻击 3（EXP-07 满好友同意申请反被吞没漏洞）：填满 GlobalConst.FriendMax 后同意 applicantC，申请记录必须保留而非永久删除！
			int origFriendMax = GlobalConst.FriendMax;
			try {
				GlobalConst.FriendMax = 1;
				ctx.runInMailbox(p -> p.getModule(FriendModule.class).addFriend(strangerA, "sandbox_s1", Friend.FRIEND));
				seedIncomingApplication(ctx, applicantC);

				ProtocolDispatchResult fullAccept = spi.sendProtocol(playerId, PbProtocol.FriendApplicationRequest_30000007,
						FriendApplicationRequest_30000007.newBuilder()
								.addPlayerIds(String.valueOf(applicantC)).setAgree(true).build());
				Assertions.assertEquals(0, fullAccept.errorCode());
				FriendApplicationResponse_30000008 accResp = (FriendApplicationResponse_30000008) fullAccept.response();
				Assertions.assertTrue(accResp.getFriendIdsList().isEmpty(), "好友已满时不应加入好友列表");
				Assertions.assertTrue(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getModule(FriendModule.class)
						.getAllApplications().containsKey(applicantC))),
						"EXP-07 攻破：好友已满导致同意失败时，严禁提前删库吞掉 applicantC 的好友申请！");
			} finally {
				GlobalConst.FriendMax = origFriendMax;
			}

			// 攻击 4（EXP-01/07 推荐刷新次数超限后继续自增破坏不变量）：连续请求 FriendFresh + 3 次推荐，refreshCount 必须封顶在 FriendFresh
			for (int i = 0; i < GlobalConst.FriendFresh + 3; i++) {
				ProtocolDispatchResult recRes = spi.sendProtocol(playerId, PbProtocol.FriendRecommendRequest_30000003,
						FriendRecommendRequest_30000003.getDefaultInstance());
				Assertions.assertEquals(0, recRes.errorCode());
			}
			int finalRefreshCount = ctx.callInMailbox(p -> p.getModule(FriendModule.class).getRefreshCount());
			Assertions.assertEquals(GlobalConst.FriendFresh, finalRefreshCount,
					"超过每日推荐上限后走缓存返回，refreshCount 严禁继续递增突破 GlobalConst.FriendFresh");
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	// ==================== 5. 红队 EXP-06 跨自然日重置（送礼/领礼/申请/刷新全部清零）+ 双分表冷重载保真 ====================

	@Test
	public void testRedTeamNewDayResetAndStandaloneReloadFidelity() {
		long playerId = SANDBOX_BASE_ID + 5L;
		long peer1 = PEER_BASE_ID + 41L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123075L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(peer1);
			ctx.runInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				fm.addFriend(peer1, "sandbox_s1", Friend.FRIEND);
				Friend f1 = fm.getFriend(peer1);
				f1.setGifted(true);
				DAO.update(f1);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);

			// 当日送礼 + 领礼
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(peer1)).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendGiftReceiveRequest_30000014,
					FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(peer1)).build()).errorCode());
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()));
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()));

			// 跨至次日（NewDay）：计数与好友 gift/gifted/receive 全部重置并落库，冷重载后可再次送礼
			ctx.advanceAcrossMidnight(true);
			ctx.flushAndColdReload();

			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()));
			Assertions.assertEquals(0, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()));
			Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getModule(FriendModule.class).getFriend(peer1).getGift())));
			Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getModule(FriendModule.class).getFriend(peer1).getReceive())));

			// 次日再次送礼成功
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.FriendGiftRequest_30000012,
					FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(peer1)).build()).errorCode());
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()));
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	// ==================== 6. EXP-05/08 20 虚拟线程同帧并发洪泛防双领友情点 + 写后强制冷重载对账 ====================

	@Test
	public void testRedTeamConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		long peer1 = PEER_BASE_ID + 51L;
		long peer2 = PEER_BASE_ID + 52L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, FRIEND_MODULE_ID, 2026123076L, BASE_CLOCK_MILLIS)) {
			initializeFriendSandbox(ctx, standaloneStore);
			seedPeerSimplePlayer(peer1);
			seedPeerSimplePlayer(peer2);
			ctx.runInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				fm.addFriend(peer1, "sandbox_s1", Friend.FRIEND);
				fm.addFriend(peer2, "sandbox_s1", Friend.FRIEND);
				Friend f1 = fm.getFriend(peer1);
				f1.setGifted(true);
				DAO.update(f1);
				Friend f2 = fm.getFriend(peer2);
				f2.setGifted(true);
				DAO.update(f2);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<FriendAndInventoryView> spi = createFriendViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<FriendAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, FriendQualityCageTest::foldFriendDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<FriendAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleFriendLedger(ctx), true);

			// EXP-05A：20 虚拟线程并发领取 peer1 的友情点 -> 友情点总增量严禁超过 1 * FriendValueEverytime
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.FriendGiftReceiveRequest_30000014,
							FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(peer1)).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
									"res:" + Asset.FriendshipValue.ID,
									GlobalConst.FriendValueEverytime))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发领取好友友情点绝不得双领！");
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getGiftReceiveCount()),
					"并发领同一好友友情点后 giftReceiveCount 必须精确为 1");

			// EXP-05B：20 虚拟线程并发给 peer1 送礼 -> sendGiftCount 精确为 1
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.FriendGiftRequest_30000012,
							FriendGiftRequest_30000012.newBuilder().addFriendId(String.valueOf(peer1)).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.noPositiveGainWhenAllRejected())
							.isEmpty());
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getModule(FriendModule.class).getSendGiftCount()),
					"并发给同一好友送礼后 sendGiftCount 必须精确为 1");

			// EXP-08：写后强制双独立分表冷重载三态视图对账
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08FriendGiftReceive", PbProtocol.FriendGiftReceiveRequest_30000014,
							FriendGiftReceiveRequest_30000014.newBuilder().addFriendId(String.valueOf(peer2)).build())
							.isEmpty());
		}
	}

	// ==================== 7. Stateful PBT 好友极简影子模型 + 六大内置恶魔动作 + 双独立表冷重载长序列轰炸 ====================

	@Test
	public void testFriendStatefulPropertyBombardment() {
		FriendStatefulRunner runner = new FriendStatefulRunner(standaloneStore);
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(25)
				.stepRange(18, 26)
				.masterSeed(2026123077L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("好友模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class FriendShadowModel implements ShadowModel {
		final TreeSet<Long> friends = new TreeSet<>();
		final TreeSet<Long> blacks = new TreeSet<>();
		final TreeSet<Long> incomingApplies = new TreeSet<>();
		final TreeSet<Long> giftedSentToday = new TreeSet<>();
		final TreeSet<Long> giftedFromPeer = new TreeSet<>();
		final TreeSet<Long> giftReceivedToday = new TreeSet<>();
		int sendGiftCount;
		int giftReceiveCount;
		long friendshipValue;

		FriendShadowModel(List<Long> initFriends, List<Long> initApplies, long initialFriendship) {
			friends.addAll(initFriends);
			giftedFromPeer.addAll(initFriends);
			incomingApplies.addAll(initApplies);
			this.friendshipValue = initialFriendship;
		}

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			sendGiftCount = 0;
			giftReceiveCount = 0;
			giftedSentToday.clear();
			giftedFromPeer.clear();
			giftReceivedToday.clear();
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("friends", new ArrayList<>(friends));
			snap.put("blacks", new ArrayList<>(blacks));
			snap.put("incomingApplies", new ArrayList<>(incomingApplies));
			snap.put("sendGiftCount", sendGiftCount);
			snap.put("giftReceiveCount", giftReceiveCount);
			snap.put("friendshipValue", friendshipValue);
			return snap;
		}
	}

	private static final class FriendStatefulRunner extends PlayerStatefulTestBase<FriendShadowModel> {
		private static final long[] POOL_PEERS = {
				PEER_BASE_ID + 701L, PEER_BASE_ID + 702L, PEER_BASE_ID + 703L,
				PEER_BASE_ID + 704L, PEER_BASE_ID + 705L
		};
		private final HostStandaloneTableSimStore store;

		private FriendStatefulRunner(HostStandaloneTableSimStore store) {
			this.store = store;
		}

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return FRIEND_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(FRIEND_MODULE_ID, FriendHandler::new);
			store.clearPlayerRows(FriendMapper.class, ctx.getPlayerId());
			store.clearPlayerRows(FriendApplicationMapper.class, ctx.getPlayerId());
			initializeFriendSandbox(ctx, store);
			for (long peerId : POOL_PEERS) {
				seedPeerSimplePlayer(peerId);
			}
			ctx.runInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				for (int i = 0; i < 3; i++) {
					fm.addFriend(POOL_PEERS[i], "sandbox_s1", Friend.FRIEND);
					Friend f = fm.getFriend(POOL_PEERS[i]);
					f.setGifted(true);
					DAO.update(f);
				}
			});
			seedIncomingApplication(ctx, POOL_PEERS[3]);
			seedIncomingApplication(ctx, POOL_PEERS[4]);
			ctx.registerStrictTargetModule(FriendModule.class);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected FriendShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new FriendShadowModel(
					List.of(POOL_PEERS[0], POOL_PEERS[1], POOL_PEERS[2]),
					List.of(POOL_PEERS[3], POOL_PEERS[4]),
					readAsset(ctx, Asset.FriendshipValue.ID));
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				FriendModule fm = p.getModule(FriendModule.class);
				TreeSet<Long> fIds = new TreeSet<>();
				for (Friend f : fm.getAllFriends()) {
					fIds.add(f.getFriendId());
				}
				TreeSet<Long> bIds = new TreeSet<>();
				for (Friend f : fm.getAllBlack()) {
					bIds.add(f.getFriendId());
				}
				TreeSet<Long> aIds = new TreeSet<>(fm.getAllApplications().keySet());
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("friends", new ArrayList<>(fIds));
				snap.put("blacks", new ArrayList<>(bIds));
				snap.put("incomingApplies", new ArrayList<>(aIds));
				snap.put("sendGiftCount", fm.getSendGiftCount());
				snap.put("giftReceiveCount", fm.getGiftReceiveCount());
				snap.put("friendshipValue", p.getCurrencyModule().getCount(Asset.FriendshipValue.ID));
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, FriendShadowModel> registry) {
			// 动作 1：给好友送礼
			registry.registerBusiness("SendGift", 2.0, (rng, model) -> {
				long peer = POOL_PEERS[rng.nextInt(POOL_PEERS.length)];
				return new StatefulAction<>() {
					@Override public String name() { return "SendGift"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "SendGift(peer=" + peer + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.FriendGiftRequest_30000012,
								Map.of("friendId", List.of(String.valueOf(peer))));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FriendShadowModel m, ActionOutcome sutOutcome) {
						boolean eligible = m.friends.contains(peer) && !m.giftedSentToday.contains(peer);
						if (eligible && m.sendGiftCount + 1 > GlobalConst.FriendValueGive) {
							Assertions.assertEquals(ErrorMsgEnum.times_limit.getId(), sutOutcome.getErrorCode());
						} else {
							Assertions.assertTrue(sutOutcome.isSuccess(), "送礼应成功或无害跳过: " + sutOutcome);
							if (eligible) {
								m.giftedSentToday.add(peer);
								m.sendGiftCount++;
							}
						}
					}
				};
			});

			// 动作 2：领取好友友情点
			registry.registerBusiness("ReceiveGift", 2.0, (rng, model) -> {
				long peer = POOL_PEERS[rng.nextInt(POOL_PEERS.length)];
				return new StatefulAction<>() {
					@Override public String name() { return "ReceiveGift"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "ReceiveGift(peer=" + peer + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.FriendGiftReceiveRequest_30000014,
								Map.of("friendId", List.of(String.valueOf(peer))));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FriendShadowModel m, ActionOutcome sutOutcome) {
						boolean eligible = m.friends.contains(peer)
								&& m.giftedFromPeer.contains(peer)
								&& !m.giftReceivedToday.contains(peer);
						if (eligible && m.giftReceiveCount + 1 > GlobalConst.FriendValueReceive) {
							Assertions.assertEquals(ErrorMsgEnum.times_limit.getId(), sutOutcome.getErrorCode());
						} else {
							Assertions.assertTrue(sutOutcome.isSuccess(), "领礼应成功或无害跳过: " + sutOutcome);
							if (eligible) {
								m.giftReceivedToday.add(peer);
								m.giftReceiveCount++;
								m.friendshipValue += GlobalConst.FriendValueEverytime;
							}
						}
					}
				};
			});

			// 动作 3：处理好友申请（同意/拒绝）
			registry.registerBusiness("HandleApplication", 1.5, (rng, model) -> {
				long peer = POOL_PEERS[3 + rng.nextInt(2)];
				boolean agree = rng.nextBoolean();
				return new StatefulAction<>() {
					@Override public String name() { return "HandleApplication"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "HandleApplication(peer=" + peer + ",agree=" + agree + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.FriendApplicationRequest_30000007,
								Map.of("playerIds", List.of(String.valueOf(peer)), "agree", agree));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FriendShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertTrue(sutOutcome.isSuccess());
						if (m.incomingApplies.contains(peer)) {
							if (!agree) {
								m.incomingApplies.remove(peer);
							} else if (m.friends.size() < GlobalConst.FriendMax) {
								m.incomingApplies.remove(peer);
								if (!m.friends.contains(peer)) {
									m.blacks.remove(peer);
									m.friends.add(peer);
								}
							}
						}
					}
				};
			});

			// 动作 4：拉黑好友
			registry.registerBusiness("BlackFriend", 0.8, (rng, model) -> {
				long peer = POOL_PEERS[rng.nextInt(POOL_PEERS.length)];
				return new StatefulAction<>() {
					@Override public String name() { return "BlackFriend"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "BlackFriend(peer=" + peer + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.FriendBlackRequest_30000010,
								Map.of("id", String.valueOf(peer)));
					}

					@Override
					public void applyToModelAndVerifyOutcome(FriendShadowModel m, ActionOutcome sutOutcome) {
						if (m.friends.contains(peer)) {
							Assertions.assertTrue(sutOutcome.isSuccess());
							m.friends.remove(peer);
							m.blacks.add(peer);
						} else {
							Assertions.assertEquals(ErrorMsgEnum.player_check_error.getId(), sutOutcome.getErrorCode());
						}
					}
				};
			});

			// 动作 5：非法与重复键攻击探针（零脏写）
			registry.registerBusiness("FriendExploitProbe", 1.2, (rng, model) -> {
				int mode = rng.nextInt(3);
				long dupPeer = POOL_PEERS[0];
				return new StatefulAction<>() {
					@Override public String name() { return "FriendExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "FriendExploitProbe#" + mode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return switch (mode) {
						case 0 -> ctx.invokeProto(PbProtocol.FriendGiftReceiveRequest_30000014,
								Map.of("friendId", List.of(String.valueOf(dupPeer), String.valueOf(dupPeer))));
						case 1 -> ctx.invokeProto(PbProtocol.FriendGiftRequest_30000012,
								Map.of("friendId", List.of("bad_id")));
						default -> ctx.invokeProto(PbProtocol.FriendDeleteRequest_30000009,
								Map.of("id", "invalid"));
						};
					}

					@Override
					public void applyToModelAndVerifyOutcome(FriendShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertFalse(sutOutcome.isSuccess(), "非法好友载荷被放行: mode=" + mode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, FriendShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-FRIEND-01", "好友与货币模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getModule(FriendModule.class).checkModuleInvariants();
					p.getCurrencyModule().checkModuleInvariants();
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record FriendEntryView(boolean giftToFriend, boolean giftToMe, boolean receive) {
	}

	public record FriendAndInventoryView(
			Map<Long, FriendEntryView> friends,
			List<Long> blackIds,
			List<Long> applyIds,
			InventoryClientView inventory) {
	}

	private static void initializeFriendSandbox(PlayerStatefulContext ctx, HostStandaloneTableSimStore store) {
		long playerId = ctx.getPlayerId();
		ctx.registerMultiTableRehydrator(FriendModule.class, () -> {
			List<Friend> friendRows = store.loadRows(FriendMapper.class, playerId, Friend.class);
			List<FriendApplication> appRows = store.loadRows(FriendApplicationMapper.class, playerId, FriendApplication.class);
			List<Object> batch = new ArrayList<>(2);
			batch.add(friendRows);
			batch.add(appRows);
			return batch;
		});
		ctx.runInMailbox(p -> {
			if (p.getServerId() == null || p.getServerId().isEmpty()) {
				p.getData().setServerId("sandbox_s1");
			}
			p.getData().setLevel(60);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 60);
			p.getFuncModule().unlockFunc(InitialUI.Friend);
		});
	}

	private static void seedPeerSimplePlayer(long peerId) {
		SimplePlayer sp = new SimplePlayer();
		sp.setId(peerId);
		sp.setName("Peer_" + peerId);
		sp.setLevel(50);
		sp.setOnline(false);
		sp.setServerId("sandbox_s1");
		RedisLocalCache.getInstance().put(CacheType.PLAYER_SIMPLE.key(peerId), sp);
	}

	private static void seedIncomingApplication(PlayerStatefulContext ctx, long applyPlayerId) {
		ctx.runInMailbox(p -> {
			FriendApplication app = FriendApplication.valueOf(p.getPlayerId(), applyPlayerId, "sandbox_s1");
			FriendModule fm = p.getModule(FriendModule.class);
			fm.addApplication(app);
			DAO.insert(app);
		});
	}

	private static HostProtocolAndViewAdapter<FriendAndInventoryView> createFriendViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeFriendView(allInfo, spi, ctx.getPlayerId()));
	}

	private static FriendAndInventoryView extractAuthoritativeFriendView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<FriendAndInventoryView> spi,
			long playerId) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);

		ProtocolDispatchResult listRes = spi.sendProtocol(
				playerId, PbProtocol.FriendListRequest_30000001, FriendListRequest_30000001.getDefaultInstance());
		Assertions.assertEquals(0, listRes.errorCode(), "采集好友列表权威视图失败");
		FriendListResponse_30000002 listResp = (FriendListResponse_30000002) listRes.response();
		TreeMap<Long, FriendEntryView> friendMap = new TreeMap<>();
		for (FriendInfo fi : listResp.getFriendsList()) {
			long fid = Long.parseLong(fi.getPlayer().getId());
			FriendGiftInfo g = fi.getGift();
			friendMap.put(fid, new FriendEntryView(g.getGiftToFriend(), g.getGiftToMe(), g.getReceive()));
		}

		ProtocolDispatchResult blackRes = spi.sendProtocol(
				playerId, PbProtocol.FriendBlackListRequest_30000051,
				cn.game.protocol.protobuf.FriendMsg.FriendBlackListRequest_30000051.getDefaultInstance());
		Assertions.assertEquals(0, blackRes.errorCode(), "采集黑名单权威视图失败");
		FriendBlackListResponse_30000052 blackResp = (FriendBlackListResponse_30000052) blackRes.response();
		List<Long> blackIds = new ArrayList<>();
		blackResp.getPlayersList().forEach(sp -> blackIds.add(Long.parseLong(sp.getId())));
		Collections.sort(blackIds);

		ProtocolDispatchResult applyRes = spi.sendProtocol(
				playerId, PbProtocol.FriendApplyListRequest_30000053, FriendApplyListRequest_30000053.getDefaultInstance());
		Assertions.assertEquals(0, applyRes.errorCode(), "采集好友申请列表权威视图失败");
		FriendApplyListResponse_30000054 applyResp = (FriendApplyListResponse_30000054) applyRes.response();
		List<Long> applyIds = new ArrayList<>();
		applyResp.getPlayersList().forEach(sp -> applyIds.add(Long.parseLong(sp.getId())));
		Collections.sort(applyIds);

		return new FriendAndInventoryView(
				Collections.unmodifiableMap(friendMap),
				Collections.unmodifiableList(blackIds),
				Collections.unmodifiableList(applyIds),
				inventory);
	}

	private static FriendAndInventoryView foldFriendDispatch(
			FriendAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		TreeMap<Long, FriendEntryView> friends = new TreeMap<>(before.friends());
		TreeSet<Long> blacks = new TreeSet<>(before.blackIds());
		TreeSet<Long> applies = new TreeSet<>(before.applyIds());
		List<RewardInfo> responseRewards = List.of();

		if (result.errorCode() == 0 && result.response() != null) {
			if (msgId == PbProtocol.FriendApplicationRequest_30000007
					&& request instanceof FriendApplicationRequest_30000007 req
					&& result.response() instanceof FriendApplicationResponse_30000008 resp) {
				if (req.getAgree()) {
					for (String fidStr : resp.getFriendIdsList()) {
						long fid = Long.parseLong(fidStr);
						applies.remove(fid);
						blacks.remove(fid);
						friends.put(fid, new FriendEntryView(false, false, false));
					}
				} else {
					for (String pidStr : req.getPlayerIdsList()) {
						applies.remove(Long.parseLong(pidStr));
					}
				}
			} else if (msgId == PbProtocol.FriendGiftRequest_30000012
					&& request instanceof FriendGiftRequest_30000012 req) {
				for (String fidStr : req.getFriendIdList()) {
					long fid = Long.parseLong(fidStr);
					FriendEntryView old = friends.get(fid);
					if (old != null) {
						friends.put(fid, new FriendEntryView(true, old.giftToMe(), old.receive()));
					}
				}
			} else if (msgId == PbProtocol.FriendGiftReceiveRequest_30000014
					&& request instanceof FriendGiftReceiveRequest_30000014 req
					&& result.response() instanceof FriendGiftReceiveResponse_30000015 resp) {
				responseRewards = resp.getRewardsList();
				for (String fidStr : req.getFriendIdList()) {
					long fid = Long.parseLong(fidStr);
					FriendEntryView old = friends.get(fid);
					if (old != null && old.giftToMe() && !old.receive()) {
						friends.put(fid, new FriendEntryView(old.giftToFriend(), true, true));
					}
				}
			} else if (msgId == PbProtocol.FriendBlackRequest_30000010
					&& request instanceof FriendBlackRequest_30000010 req) {
				long fid = Long.parseLong(req.getId());
				friends.remove(fid);
				blacks.add(fid);
			} else if (msgId == PbProtocol.FriendDeleteRequest_30000009
					&& request instanceof FriendDeleteRequest_30000009 req) {
				long fid = Long.parseLong(req.getId());
				friends.remove(fid);
				blacks.remove(fid);
			}
		}

		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, responseRewards);
		return new FriendAndInventoryView(
				Collections.unmodifiableMap(friends),
				Collections.unmodifiableList(new ArrayList<>(blacks)),
				Collections.unmodifiableList(new ArrayList<>(applies)),
				nextInv);
	}

	private static ExploitLedgerSnapshot sampleFriendLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.FriendshipValue.ID, p.getCurrencyModule().getCount(Asset.FriendshipValue.ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<FriendAndInventoryView> spi,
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
					PbProtocol.FriendListRequest_30000001,
					FriendListRequest_30000001.getDefaultInstance());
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
