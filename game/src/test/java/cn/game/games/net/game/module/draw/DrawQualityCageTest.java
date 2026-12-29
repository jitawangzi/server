package cn.game.games.net.game.module.draw;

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
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.config.DrawConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.DrawManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfo;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfoRequest_37000011;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfoResponse_37000012;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRecruitRequest_37000015;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRecruitResponse_37000016;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRefreshRequest_37000013;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroRefreshResponse_37000014;
import cn.game.protocol.protobuf.DrawMsg.DrawInfo;
import cn.game.protocol.protobuf.DrawMsg.DrawListRequest_37000001;
import cn.game.protocol.protobuf.DrawMsg.DrawListResponse_37000002;
import cn.game.protocol.protobuf.DrawMsg.DrawRequest_37000003;
import cn.game.protocol.protobuf.DrawMsg.DrawResponse_37000004;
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
 * 抽卡模块（0x37 / {@link DrawModule} / {@link DrawHandler} / {@link HeroRecruit}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class DrawQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(DrawQualityCageTest.class);

	private static final int DRAW_MODULE_ID = 0x37;
	/** 抽卡质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_083_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 1, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;
	/** 高级抽卡池 ID（DrawAdvNum=1, DrawConsumeId=203001;1） */
	private static final int NORMAL_DRAW_ID = 1;
	/** 至尊抽卡池 ID（DrawAdvNum=0, DrawConsumeId=203002;1） */
	private static final int SUPREME_DRAW_ID = 2;
	/** 无随机掉落表卡池 ID（Draw.xml ID=101: DrawRandomId=0） */
	private static final int NO_DROP_DRAW_ID = 101;
	/** 高级抽卡消耗道具 ID */
	private static final int NORMAL_TICKET_ID = 203001;
	/** 至尊抽卡/英雄招募第一档消耗道具 ID */
	private static final int SUPREME_TICKET_ID = 203002;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(DRAW_MODULE_ID, DrawHandler::new);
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("draw cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("抽卡铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. DrawModule 内生不变量三大触发点正反例校准 ====================

	@Test
	public void testDrawModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123021L, BASE_CLOCK_MILLIS)) {
			initializeDrawSandbox(ctx, 50, 50, 10_000L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);
			GameBaseHandler drawHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(DRAW_MODULE_ID);
			Assertions.assertNotNull(drawHandler, "DrawHandler 必须已注册");

			// 正例：单抽与招募后三大触发点零违背
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setCount(1).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.DrawHeroRecruitRequest_37000015,
					DrawHeroRecruitRequest_37000015.newBuilder().setMultiple(1).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：非法心愿英雄 ID
			verifyIllegalStateAtAllTriggers(ctx, spi, drawHandler, "invalid wishHeroId",
					p -> p.getModule(DrawModule.class).setWishHeroId(999_999),
					p -> p.getModule(DrawModule.class).setWishHeroId(0));

			// 反例 B：招募倍数越界（multiple = 0）
			verifyIllegalStateAtAllTriggers(ctx, spi, drawHandler, "heroRecruit.multiple out of [1,3]",
					p -> p.getModule(DrawModule.class).getHeroRecruit().setMultiple(0),
					p -> p.getModule(DrawModule.class).getHeroRecruit().setMultiple(1));

			// 反例 C：招募累计次数为负
			verifyIllegalStateAtAllTriggers(ctx, spi, drawHandler, "heroRecruit.recruitCount < 0",
					p -> p.getModule(DrawModule.class).getHeroRecruit().setRecruitCount(-1),
					p -> p.getModule(DrawModule.class).getHeroRecruit().setRecruitCount(1));

			// 反例 D：槽位 isDraw 非法值
			verifyIllegalStateAtAllTriggers(ctx, spi, drawHandler, "slot.isDraw not in {0,1}",
					p -> p.getModule(DrawModule.class).getHeroRecruit().getDrawHeroInPoolList().get(0).setIsDraw(2),
					p -> p.getModule(DrawModule.class).getHeroRecruit().getDrawHeroInPoolList().get(0).setIsDraw(0));
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（含 CBOR 冷重载） ====================

	@Test
	public void testDrawTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123022L, BASE_CLOCK_MILLIS)) {
			initializeDrawSandbox(ctx, 20, 20, 5_000L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<DrawAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, DrawQualityCageTest::foldDrawDispatch);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 连续执行：免费单抽(池1) -> 道具单抽(池1) -> 查询招募 -> 首次招募 -> 免费刷新招募池
			ProtocolDispatchResult r1 = oracle.dispatchAndVerify(PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertEquals(0, r1.errorCode(), "高级卡池首次免费单抽应成功");

			ProtocolDispatchResult r2 = oracle.dispatchAndVerify(PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setCount(1).build());
			Assertions.assertEquals(0, r2.errorCode(), "高级卡池消耗抽卡券单抽应成功");

			ProtocolDispatchResult r3 = oracle.dispatchAndVerify(PbProtocol.DrawHeroInfoRequest_37000011,
					DrawHeroInfoRequest_37000011.getDefaultInstance());
			Assertions.assertEquals(0, r3.errorCode(), "查询英雄招募信息应成功");

			ProtocolDispatchResult r4 = oracle.dispatchAndVerify(PbProtocol.DrawHeroRecruitRequest_37000015,
					DrawHeroRecruitRequest_37000015.newBuilder().setMultiple(1).build());
			Assertions.assertEquals(0, r4.errorCode(), "首次英雄招募应成功");

			ProtocolDispatchResult r5 = oracle.dispatchAndVerify(PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(30).build());
			Assertions.assertEquals(0, r5.errorCode(), "首次池自动刷新后的付费刷新英雄池应成功");

			TriStateComparisonReport<DrawAndInventoryView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(1, finalReport.viewC().drawPools().get(NORMAL_DRAW_ID).freeDrawCount());
			Assertions.assertEquals(19L, finalReport.viewC().inventory().itemCount(NORMAL_TICKET_ID));
		}
	}

	// ==================== 3. EXP-01/03/04 免费白嫖多连、无广告池白嫖与非法参数红队攻击 ====================

	@Test
	public void testRedTeamFreeDrawAndParameterExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123023L, BASE_CLOCK_MILLIS)) {
			initializeDrawSandbox(ctx, 0, 0, 100L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);

			long goldBefore = readAsset(ctx, Asset.gold.ID);
			long diamondBefore = readAsset(ctx, Asset.diamond.ID);

			// 攻击 1（EXP-01）：freeOnce=true + ten=false + count=10 企图零消耗白嫖十连
			ProtocolDispatchResult freeTenBypass = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).setCount(10).build());
			Assertions.assertNotEquals(0, freeTenBypass.errorCode(),
					"EXP-01 攻破：freeOnce=true + count=10 必须被拒绝，严禁零消耗白嫖多连抽");
			Assertions.assertEquals(goldBefore, readAsset(ctx, Asset.gold.ID), "拒绝后金币不得增加");

			// 攻击 2（EXP-03）：DrawAdvNum=0 的至尊卡池(ID=2) 企图用 freeOnce=true 白嫖免费单抽
			ProtocolDispatchResult supremeFreeBypass = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(SUPREME_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertNotEquals(0, supremeFreeBypass.errorCode(),
					"EXP-03 攻破：DrawAdvNum=0 的卡池(ID=2)严禁通过 freeOnce=true 白嫖");
			Assertions.assertEquals(goldBefore, readAsset(ctx, Asset.gold.ID), "至尊卡池非法免费抽不得增加金币");

			// 攻击 3（EXP-01）：负 count（-1 / Integer.MIN_VALUE）企图静默回退扣钱单抽
			ProtocolDispatchResult negCountRes = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setCount(-1).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), negCountRes.errorCode(),
					"EXP-01 攻破：负数 count 必须返回 request_parameter_error 而非静默回退为单抽");

			ProtocolDispatchResult minIntCountRes = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setCount(Integer.MIN_VALUE).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), minIntCountRes.errorCode(),
					"EXP-01 攻破：Integer.MIN_VALUE count 必须返回 request_parameter_error");

			// 攻击 4（EXP-04）：不存在的卡池 ID（0 / -1 / 999999）不得抛出未捕获异常
			for (int badId : new int[] { 0, -1, 999_999 }) {
				ProtocolDispatchResult badDraw = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
						DrawRequest_37000003.newBuilder().setId(badId).setCount(1).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badDraw.errorCode(),
						"非法卡池 ID=" + badId + " 应返回 request_parameter_error 而非抛异常");

				ProtocolDispatchResult badPage = spi.sendProtocol(playerId, PbProtocol.DrawListRequest_37000001,
						DrawListRequest_37000001.newBuilder().setId(badId).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badPage.errorCode(),
						"查询非法卡池 ID=" + badId + " 应返回 request_parameter_error");
			}

			// 攻击 5（EXP-03）：DrawRandomId=0 的非标准卡池(ID=101, 消耗50元宝) 严禁扣元宝后抛异常吞资产
			ProtocolDispatchResult noDropRes = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NO_DROP_DRAW_ID).setCount(1).build());
			Assertions.assertNotEquals(0, noDropRes.errorCode(),
					"DrawRandomId=0 的卡池(101)不得成功执行");
			Assertions.assertEquals(diamondBefore, readAsset(ctx, Asset.diamond.ID),
					"EXP-03 攻破：无掉落配置卡池(101)必须在扣费前拦截，严禁先扣 50 元宝再崩溃吞资产");
		}
	}

	// ==================== 4. EXP-02/04 英雄招募首次池无限重抽 pos=1 与未解锁多倍越权 ====================

	@Test
	public void testRedTeamHeroRecruitFirstPoolDupAndMultipleBypass() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123024L, BASE_CLOCK_MILLIS)) {
			initializeDrawSandbox(ctx, 10, 10, 10_000L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);

			// 攻击 1（EXP-04）：新号 recruitCount=0 (< GachaTripleTime=3)，企图越权发 multiple=3 三倍招募
			ProtocolDispatchResult unauthTriple = spi.sendProtocol(playerId, PbProtocol.DrawHeroRecruitRequest_37000015,
					DrawHeroRecruitRequest_37000015.newBuilder().setMultiple(3).build());
			Assertions.assertNotEquals(0, unauthTriple.errorCode(),
					"EXP-04 攻破：recruitCount < GachaTripleTime 时严禁越权发起 multiple=3 多倍招募");

			// 攻击 2（EXP-02/04）：首次未刷新池中若含其他高品质(Quality>=4)槽位，首次抽完 pos=1 不刷新时，
			// 第二次招募严禁因 notRefresh()==true 再次硬编码命中已抽过的 pos=1 造成无限刷红将
			ctx.runInMailbox(p -> {
				List<DrawHeroInPool> pool = p.getModule(DrawModule.class).getHeroRecruit().getDrawHeroInPoolList();
				pool.set(0, new DrawHeroInPool(211609, 10, 0, 0)); // 唐僧碎片(Quality=5)保留在未刷新首次池
			});
			int firstPos1ItemId = ctx.callInMailbox(p -> p.getModule(DrawModule.class)
					.getHeroRecruit().getDrawHeroInPoolList().get(1).getItemId());
			long pos1ItemBefore = readItem(ctx, firstPos1ItemId);

			ProtocolDispatchResult recruit1 = spi.sendProtocol(playerId, PbProtocol.DrawHeroRecruitRequest_37000015,
					DrawHeroRecruitRequest_37000015.newBuilder().setMultiple(1).build());
			Assertions.assertEquals(0, recruit1.errorCode(), "首次 1 倍招募应成功");
			long pos1ItemAfterFirst = readItem(ctx, firstPos1ItemId);
			Assertions.assertTrue(pos1ItemAfterFirst > pos1ItemBefore, "首次招募应必中 pos=1 的新手碎片");

			ProtocolDispatchResult recruit2 = spi.sendProtocol(playerId, PbProtocol.DrawHeroRecruitRequest_37000015,
					DrawHeroRecruitRequest_37000015.newBuilder().setMultiple(1).build());
			Assertions.assertEquals(0, recruit2.errorCode(), "第二次招募应成功命中池中未抽槽位");
			DrawHeroRecruitResponse_37000016 resp2 = (DrawHeroRecruitResponse_37000016) recruit2.response();
			Assertions.assertEquals(pos1ItemAfterFirst, readItem(ctx, firstPos1ItemId),
					"EXP-02/04 攻破：首次池第二次招募重复抽中了已抽过的 pos=1 碎片！无限刷红将漏洞未修复");
			Assertions.assertTrue(resp2.getDrawHeroInfo().getRecruitedPosCount() == 2
					|| resp2.getDrawHeroInfo().getRecruitedPosCount() == 0,
					"第二次招募后应推进至 2 或因抽完高品质卡自动刷新归 0，绝不能卡死在 1");
		}
	}

	// ==================== 5. EXP-01/06 刷新负数冷却扣负钻、边界秒狙击与高 VIP 越界 ====================

	@Test
	public void testRedTeamHeroRefreshNegativeCooldownAndHighVip() {
		long playerId = SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123025L, BASE_CLOCK_MILLIS)) {
			initializeDrawSandbox(ctx, 10, 10, 10_000L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);

			// 攻击 1（EXP-01）：负 clientGold 企图刷新必须拒绝
			ProtocolDispatchResult negGold = spi.sendProtocol(playerId, PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(-10).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), negGold.errorCode(),
					"EXP-01 攻破：负数 clientGold 刷新必须返回 request_parameter_error");

			// 攻击 2（EXP-04/06）：新手未抽且未计时(heroRefreshTime=0)时携带足额 clientGold 刷新，严禁算出负分钟扣负钻失败
			long diamondBeforeFirstRefresh = readAsset(ctx, Asset.diamond.ID);
			ProtocolDispatchResult initRefresh = spi.sendProtocol(playerId, PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(100).build());
			Assertions.assertEquals(0, initRefresh.errorCode(),
					"EXP-01/06 攻破：heroRefreshTime=0 携带足额钻石刷新时不得因负分钟扣负钻而报 resource_not_enough");
			Assertions.assertTrue(readAsset(ctx, Asset.diamond.ID) <= diamondBeforeFirstRefresh,
					"刷新绝不能导致钻石反增");

			// 攻击 3（EXP-06）：虚拟时钟推进至正好等于 GachaRefreshTime（t == 0）及超过 120 秒（t == -120）
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + (long) GlobalConst.GachaRefreshTime * 1000L);
			long diamondAtZero = readAsset(ctx, Asset.diamond.ID);
			ProtocolDispatchResult refreshAtZero = spi.sendProtocol(playerId, PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(0).build());
			Assertions.assertEquals(0, refreshAtZero.errorCode(),
					"EXP-06 攻破：冷却刚好归零(t=0)时应免费刷新成功，不得多收 1 钻");
			Assertions.assertEquals(diamondAtZero, readAsset(ctx, Asset.diamond.ID),
					"冷却归零免费刷新不应扣除钻石");

			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + (long) (GlobalConst.GachaRefreshTime + 120) * 1000L);
			long diamondPastCooldown = readAsset(ctx, Asset.diamond.ID);
			ProtocolDispatchResult refreshPast = spi.sendProtocol(playerId, PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(0).build());
			Assertions.assertEquals(0, refreshPast.errorCode(),
					"EXP-06 攻破：冷却超时 120 秒(t=-120)直接刷新不得因 minute=-1 传负值给 delResources 导致卡死失败");
			Assertions.assertEquals(diamondPastCooldown, readAsset(ctx, Asset.diamond.ID),
					"冷却超时免费刷新不应扣除钻石");

			// 攻击 4（EXP-01）：VIP 等级超过 UltimateCardDrawVIPWeight 配置表行数（如 VIP 20）时刷新不得数组越界
			ctx.runInMailbox(p -> p.getData().setVipLevel(20));
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + (long) GlobalConst.GachaRefreshTime * 1000L);
			ProtocolDispatchResult highVipRefresh = spi.sendProtocol(playerId, PbProtocol.DrawHeroRefreshRequest_37000013,
					DrawHeroRefreshRequest_37000013.newBuilder().setGold(0).build());
			Assertions.assertEquals(0, highVipRefresh.errorCode(),
					"EXP-01 攻破：高 VIP 等级刷新英雄招募池不得触发 UltimateCardDrawVIPWeight 数组越界");
		}
	}

	// ==================== 6. EXP-05/06/08 20虚拟线程并发洪泛、跨日重置与写后强制冷重载 ====================

	@Test
	public void testRedTeamConcurrentFloodDailyResetAndColdReload() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, DRAW_MODULE_ID, 2026123026L, BASE_CLOCK_MILLIS)) {
			// 给恰好 1 张高级券 + 0 友情点，并发 20 线程发 1 次单抽只能成功恰好 1 次（产出 100 金币）
			initializeDrawSandbox(ctx, 1, 0, 0L);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<DrawAndInventoryView> spi = createDrawViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<DrawAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, DrawQualityCageTest::foldDrawDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<DrawAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleDrawLedger(ctx), true);

			// EXP-05：20 虚拟线程同帧并发抢同一张单抽券 -> 最多成功 1 次且额外金币产出 <= 100
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.DrawRequest_37000003,
							DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setCount(1).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.gold.ID, 100L))
							.isEmpty(),
					"EXP-05 攻破：仅持 1 张抽卡券在 20 虚拟线程并发洪泛下只能成功 1 次");
			Assertions.assertEquals(0L, readItem(ctx, NORMAL_TICKET_ID), "并发后抽卡券应精确归 0");

			// EXP-06：免费单抽 1 次后，同日再次免费抽必拒；跨自然日但未满 24h 仍拦截；满 24h 后恢复
			ProtocolDispatchResult free1 = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertEquals(0, free1.errorCode(), "首次免费单抽应成功");
			ProtocolDispatchResult freeDup = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertNotEquals(0, freeDup.errorCode(), "同日重复免费单抽必须被拒绝");

			ctx.advanceAcrossMidnight(true);
			ProtocolDispatchResult freeBefore24h = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertNotEquals(0, freeBefore24h.errorCode(), "跨自然日但未满 24h 冷却时免费单抽仍应拦截");

			ctx.advanceClockTo(BASE_CLOCK_MILLIS + 24L * 3600L * 1000L + 1000L);
			ProtocolDispatchResult freeAfter24h = spi.sendProtocol(playerId, PbProtocol.DrawRequest_37000003,
					DrawRequest_37000003.newBuilder().setId(NORMAL_DRAW_ID).setFreeOnce(true).build());
			Assertions.assertEquals(0, freeAfter24h.errorCode(), "满 24h 且跨日后免费单抽应恢复成功");

			// EXP-08：写后强制 CBOR 冷重载，立即发送 HeroInfo 请求（验证 initFromDbAfter 正确回绑 heroRecruit.player，无 NPE）
			ctx.flushAndColdReload();
			ProtocolDispatchResult infoAfterReload = spi.sendProtocol(playerId, PbProtocol.DrawHeroInfoRequest_37000011,
					DrawHeroInfoRequest_37000011.getDefaultInstance());
			Assertions.assertEquals(0, infoAfterReload.errorCode(),
					"EXP-08 攻破：CBOR 冷重载后立即查询 HeroInfo 不得因 transient player 为 null 而 NPE");
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	// ==================== 7. Stateful PBT 极简影子模型 + 六大内置恶魔动作长序列轰炸 ====================

	@Test
	public void testDrawStatefulPropertyBombardment() {
		DrawStatefulRunner runner = new DrawStatefulRunner();
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(30)
				.stepRange(18, 26)
				.masterSeed(2026123027L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("抽卡模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class DrawShadowModel implements ShadowModel {
		long normalTicket;
		int freeDrawCount1;
		int lastFreeTime1;
		int recruitCount;

		DrawShadowModel(long normalTicket) {
			this.normalTicket = normalTicket;
		}

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			this.freeDrawCount1 = 0;
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("normalTicket", normalTicket);
			snap.put("freeDrawCount1", freeDrawCount1);
			snap.put("recruitCount", recruitCount);
			return snap;
		}
	}

	private static final class DrawStatefulRunner extends PlayerStatefulTestBase<DrawShadowModel> {

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return DRAW_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(DRAW_MODULE_ID, DrawHandler::new);
			initializeDrawSandbox(ctx, 25, 25, 20_000L);
			ctx.registerStrictTargetModule(DrawModule.class);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + (long) GlobalConst.GachaRefreshTime * 1000L);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected DrawShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new DrawShadowModel(readItem(ctx, NORMAL_TICKET_ID));
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				DrawModule dm = p.getModule(DrawModule.class);
				HeroRecruit hr = dm.getHeroRecruit();
				Map<String, Object> state = new LinkedHashMap<>();
				state.put("normalTicket", p.getItemModule().getCount(NORMAL_TICKET_ID));
				state.put("freeDrawCount1", dm.getFreeDrawCount().getValue(NORMAL_DRAW_ID));
				state.put("recruitCount", hr.getRecruitCount());
				return state;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, DrawShadowModel> registry) {
			// 动作 1：高级池单抽（合法消耗券）
			registry.registerBusiness("DrawNormalOnce", 1.8, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "DrawNormalOnce"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "DrawNormalOnce"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.DrawRequest_37000003, Map.of("id", NORMAL_DRAW_ID, "count", 1));
				}

				@Override
				public void applyToModelAndVerifyOutcome(DrawShadowModel m, ActionOutcome sutOutcome) {
					if (m.normalTicket >= 1L) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "持券单抽不应失败: " + sutOutcome);
						m.normalTicket -= 1L;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "无券且无友情点单抽不应成功");
					}
				}
			});

			// 动作 2：高级池免费单抽（检验跨日与 24h 冷却双门禁）
			registry.registerBusiness("DrawNormalFreeOnce", 1.5, (rng, model) -> new StatefulAction<>() {
				private int invokeNowSec;

				@Override public String name() { return "DrawNormalFreeOnce"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "DrawNormalFreeOnce"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					invokeNowSec = (int) (ctx.currentVirtualTimeMillis() / 1000L);
					return ctx.invokeProto(PbProtocol.DrawRequest_37000003,
							Map.of("id", NORMAL_DRAW_ID, "freeOnce", true));
				}

				@Override
				public void applyToModelAndVerifyOutcome(DrawShadowModel m, ActionOutcome sutOutcome) {
					boolean canFree = m.freeDrawCount1 < 1
							&& (m.lastFreeTime1 == 0 || invokeNowSec >= m.lastFreeTime1 + DateUtil.DAY_SECONDS);
					if (canFree) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "满足冷却免费单抽不应失败: " + sutOutcome);
						m.freeDrawCount1 += 1;
						m.lastFreeTime1 = invokeNowSec;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "冷却中/超限免费单抽被攻破放行");
					}
				}
			});

			// 动作 3：英雄招募（覆盖 1 倍合法与未解锁 3 倍非法）
			registry.registerBusiness("HeroRecruit", 1.8, (rng, model) -> {
				int multi = rng.nextInt(4) == 0 ? 3 : 1;
				return new StatefulAction<>() {
					@Override public String name() { return "HeroRecruit"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "HeroRecruit(x" + multi + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return ctx.invokeProto(PbProtocol.DrawHeroRecruitRequest_37000015, Map.of("multiple", multi));
					}

					@Override
					public void applyToModelAndVerifyOutcome(DrawShadowModel m, ActionOutcome sutOutcome) {
						boolean allowMulti = multi == 1 || m.recruitCount >= GlobalConst.GachaTripleTime;
						if (!allowMulti) {
							Assertions.assertFalse(sutOutcome.isSuccess(), "未解锁多倍招募越权成功");
							return;
						}
						if (sutOutcome.isSuccess()) {
							m.recruitCount += 1;
						}
					}
				};
			});

			// 动作 4：英雄招募查询与刷新
			registry.registerBusiness("HeroInfoOrRefresh", 1.2, (rng, model) -> {
				boolean doRefresh = rng.nextInt(2) == 0;
				return new StatefulAction<>() {
					@Override public String name() { return doRefresh ? "HeroRefresh" : "HeroInfo"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return doRefresh ? "HeroRefresh(gold=100)" : "HeroInfo"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						if (!doRefresh) {
							return ctx.invokeProto(PbProtocol.DrawHeroInfoRequest_37000011, Map.of());
						}
						return ctx.invokeProto(PbProtocol.DrawHeroRefreshRequest_37000013, Map.of("gold", 100));
					}

					@Override
					public void applyToModelAndVerifyOutcome(DrawShadowModel m, ActionOutcome sutOutcome) {
						if (!doRefresh) {
							Assertions.assertTrue(sutOutcome.isSuccess(), "HeroInfo 查询失败: " + sutOutcome);
						} else {
							Assertions.assertTrue(
									sutOutcome.isSuccess() || sutOutcome.getErrorCode() == ErrorMsgEnum.resource_not_enough.getId(),
									"合法刷新返回异常错误码: " + sutOutcome);
						}
					}
				};
			});

			// 动作 5：随机注入恶意非法载荷（负 count / 无广告池免费白嫖 / 免费十连）验证零脏写
			registry.registerBusiness("ExploitProbe", 1.0, (rng, model) -> {
				int attackMode = rng.nextInt(3);
				return new StatefulAction<>() {
					@Override public String name() { return "ExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "ExploitProbe#" + attackMode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						Map<String, Object> payload = switch (attackMode) {
						case 0 -> Map.of("id", NORMAL_DRAW_ID, "freeOnce", true, "count", 10);
						case 1 -> Map.of("id", SUPREME_DRAW_ID, "freeOnce", true);
						default -> Map.of("id", NORMAL_DRAW_ID, "count", -5);
						};
						return ctx.invokeProto(PbProtocol.DrawRequest_37000003, payload);
					}

					@Override
					public void applyToModelAndVerifyOutcome(DrawShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertFalse(sutOutcome.isSuccess(), "恶意抽卡载荷被放行: mode=" + attackMode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, DrawShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-DRAW-01", "抽卡/货币/道具模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getModule(DrawModule.class).checkModuleInvariants();
					p.getCurrencyModule().checkModuleInvariants();
					p.getItemModule().checkModuleInvariants();
				});
			}));
			invariants.add(ShadowInvariant.of("INV-DRAW-02", "英雄招募池槽位恒为 3 且钻石非负", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					Assertions.assertEquals(3, p.getModule(DrawModule.class).getHeroRecruit().getDrawHeroInPoolList().size());
					Assertions.assertTrue(p.getCurrencyModule().getCount(Asset.diamond.ID) >= 0L);
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record DrawPoolView(
			int id,
			int freeDrawCount,
			int wishHeroId,
			int wishHeroTimes,
			boolean inFreeCooldown) {
	}

	public record HeroRecruitView(
			List<Integer> itemIds,
			List<Integer> itemCounts,
			List<Integer> recruitedPositions,
			boolean canMultiple,
			int multiple,
			int luckyValue) {
	}

	public record DrawAndInventoryView(
			Map<Integer, DrawPoolView> drawPools,
			HeroRecruitView heroRecruit,
			InventoryClientView inventory) {
	}

	private static void initializeDrawSandbox(
			PlayerStatefulContext ctx,
			int normalTickets,
			int supremeTickets,
			long diamonds) {
		ctx.runInMailbox(p -> {
			p.getData().setLevel(60);
			p.getFuncModule().unlockFunc(InitialUI.PleaseGod);
			for (DrawConfig cfg : DrawManager.instance().list()) {
				InitialUI ui = InitialUI.getNullable(cfg.OpenLevel);
				if (ui != null) {
					p.getFuncModule().unlockFunc(ui);
				}
			}
			long initNormal = p.getItemModule().getCount(NORMAL_TICKET_ID);
			if (initNormal > 0) {
				p.getItemModule().del(NORMAL_TICKET_ID, initNormal, OpType.None);
			}
			long initSupreme = p.getItemModule().getCount(SUPREME_TICKET_ID);
			if (initSupreme > 0) {
				p.getItemModule().del(SUPREME_TICKET_ID, initSupreme, OpType.None);
			}
			long initFriendCoin = p.getCurrencyModule().getCount(100006);
			if (initFriendCoin > 0) {
				p.getCurrencyModule().del(100006, initFriendCoin, OpType.None);
			}
			long initDiamond = p.getCurrencyModule().getCount(Asset.diamond.ID);
			if (initDiamond > 0) {
				p.getCurrencyModule().del(Asset.diamond.ID, initDiamond, OpType.None);
			}
			if (normalTickets > 0) {
				PlayerHelper.addResources(p, NORMAL_TICKET_ID, normalTickets, OpType.None);
			}
			if (supremeTickets > 0) {
				PlayerHelper.addResources(p, SUPREME_TICKET_ID, supremeTickets, OpType.None);
			}
			if (diamonds > 0) {
				PlayerHelper.addResources(p, Asset.diamond.ID, (int) diamonds, OpType.None);
			}
			DrawModule dm = p.getModule(DrawModule.class);
			dm.getHeroRecruit().setPlayer(p);
			dm.getHeroRecruit().initHeros();
		});
	}

	private static HostProtocolAndViewAdapter<DrawAndInventoryView> createDrawViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeDrawView(allInfo, spi, ctx.getPlayerId()));
	}

	private static DrawAndInventoryView extractAuthoritativeDrawView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<DrawAndInventoryView> spi,
			long playerId) {
		InventoryClientView inventoryView = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		TreeMap<Integer, DrawPoolView> pools = new TreeMap<>();
		for (int poolId : new int[] { NORMAL_DRAW_ID, SUPREME_DRAW_ID }) {
			ProtocolDispatchResult pageRes = spi.sendProtocol(
					playerId, PbProtocol.DrawListRequest_37000001,
					DrawListRequest_37000001.newBuilder().setId(poolId).build());
			Assertions.assertEquals(0, pageRes.errorCode(), "采集卡池视图失败: poolId=" + poolId);
			DrawInfo info = ((DrawListResponse_37000002) pageRes.response()).getDraw();
			pools.put(poolId, new DrawPoolView(
					poolId,
					info.getFreeDrawCount(),
					info.getWishHeroId(),
					info.getWishHeroTimes(),
					info.getNextFreeTime() > 0));
		}
		ProtocolDispatchResult heroRes = spi.sendProtocol(
				playerId, PbProtocol.DrawHeroInfoRequest_37000011,
				DrawHeroInfoRequest_37000011.getDefaultInstance());
		Assertions.assertEquals(0, heroRes.errorCode(), "采集英雄招募视图失败");
		DrawHeroInfo heroInfo = ((DrawHeroInfoResponse_37000012) heroRes.response()).getDrawHeroInfo();
		return new DrawAndInventoryView(
				Collections.unmodifiableMap(pools),
				toHeroRecruitView(heroInfo),
				inventoryView);
	}

	private static HeroRecruitView toHeroRecruitView(DrawHeroInfo info) {
		List<Integer> recruited = new ArrayList<>(info.getRecruitedPosList());
		Collections.sort(recruited);
		return new HeroRecruitView(
				List.copyOf(info.getItemIdList()),
				List.copyOf(info.getItemCountList()),
				Collections.unmodifiableList(recruited),
				info.getCanMultiple(),
				info.getMultiple(),
				info.getLuckyValue());
	}

	private static DrawAndInventoryView foldDrawDispatch(
			DrawAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult dispatchResult) {
		TreeMap<Integer, DrawPoolView> pools = new TreeMap<>(before.drawPools());
		HeroRecruitView recruitView = before.heroRecruit();
		List<RewardInfo> responseRewards = List.of();
		if (dispatchResult.errorCode() == 0 && dispatchResult.response() != null) {
			Message resp = dispatchResult.response();
			if (resp instanceof DrawResponse_37000004 drawResp) {
				responseRewards = drawResp.getRewardsList();
				if (drawResp.hasDraw() && request instanceof DrawRequest_37000003 drawReq) {
					DrawInfo info = drawResp.getDraw();
					int poolId = drawReq.getId();
					if (pools.containsKey(poolId)) {
						pools.put(poolId, new DrawPoolView(
								poolId,
								info.getFreeDrawCount(),
								info.getWishHeroId(),
								info.getWishHeroTimes(),
								info.getNextFreeTime() > 0));
					}
				}
			} else if (resp instanceof DrawHeroInfoResponse_37000012 infoResp && infoResp.hasDrawHeroInfo()) {
				recruitView = toHeroRecruitView(infoResp.getDrawHeroInfo());
			} else if (resp instanceof DrawHeroRefreshResponse_37000014 refreshResp && refreshResp.hasDrawHeroInfo()) {
				recruitView = toHeroRecruitView(refreshResp.getDrawHeroInfo());
			} else if (resp instanceof DrawHeroRecruitResponse_37000016 recruitResp) {
				responseRewards = recruitResp.getItemsList();
				if (recruitResp.hasDrawHeroInfo()) {
					recruitView = toHeroRecruitView(recruitResp.getDrawHeroInfo());
				}
			}
		}
		InventoryClientView nextInventory = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), dispatchResult, responseRewards);
		return new DrawAndInventoryView(Collections.unmodifiableMap(pools), recruitView, nextInventory);
	}

	private static ExploitLedgerSnapshot sampleDrawLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("item:" + NORMAL_TICKET_ID, p.getItemModule().getCount(NORMAL_TICKET_ID));
			balances.put("item:" + SUPREME_TICKET_ID, p.getItemModule().getCount(SUPREME_TICKET_ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<DrawAndInventoryView> spi,
			GameBaseHandler handler,
			String label,
			java.util.function.Consumer<Player> corruptor,
			java.util.function.Consumer<Player> restorer) {
		long playerId = ctx.getPlayerId();
		ctx.runInMailbox(corruptor);
		try {
			// 触发点 1：显式模块不变量断言
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> spi.assertEntityInvariants(playerId),
					"触发点 1(显式断言) 必须捕获 " + label);

			// 触发点 2：刷盘前快照序列化校验
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(PlayerDataSnapshotTestBridge::capture),
					"触发点 2(刷盘快照前) 必须捕获 " + label);

			// 触发点 3：协议请求收尾七段审计校验
			IProtocol<Message> proto = new ProtobufProtocol(
					PbProtocol.DrawListRequest_37000001,
					DrawListRequest_37000001.newBuilder().setId(NORMAL_DRAW_ID).build());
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

	private static long readItem(PlayerStatefulContext ctx, int itemId) {
		return ctx.callInMailbox(p -> p.getItemModule().getCount(itemId));
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
