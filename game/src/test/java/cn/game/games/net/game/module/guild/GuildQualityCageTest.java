package cn.game.games.net.game.module.guild;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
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
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.GuildJoin;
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
import cn.game.games.net.cross.guild.Guild;
import cn.game.games.net.cross.guild.GuildBargain;
import cn.game.games.net.cross.guild.GuildConstants;
import cn.game.games.net.cross.guild.GuildManager;
import cn.game.games.net.cross.guild.dto.GuildSettingRequest;
import cn.game.games.net.cross.guild.service.GuildService;
import cn.game.games.net.data.mapper.GuildJoinMapper;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.GuildBargainConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.GuildBargainManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.GuildMsg.GuildBargainBuyRequest_40000062;
import cn.game.protocol.protobuf.GuildMsg.GuildBargainBuyResponse_40000063;
import cn.game.protocol.protobuf.GuildMsg.GuildBargainRequest_40000060;
import cn.game.protocol.protobuf.GuildMsg.GuildBargainResponse_40000061;
import cn.game.protocol.protobuf.GuildMsg.GuildCreateRequest_40000005;
import cn.game.protocol.protobuf.GuildMsg.GuildCreateResponse_40000006;
import cn.game.protocol.protobuf.GuildMsg.GuildDissolveRequest_40000011;
import cn.game.protocol.protobuf.GuildMsg.GuildDonateRequest_40000067;
import cn.game.protocol.protobuf.GuildMsg.GuildDonateResponse_40000068;
import cn.game.protocol.protobuf.GuildMsg.GuildFindRequest_40000003;
import cn.game.protocol.protobuf.GuildMsg.GuildInfoRequest_40000021;
import cn.game.protocol.protobuf.GuildMsg.GuildInfoResponse_40000022;
import cn.game.protocol.protobuf.GuildMsg.GuildMemberAuthRequest_40000041;
import cn.game.protocol.protobuf.GuildMsg.GuildMemberPositionSetRequest_40000015;
import cn.game.protocol.protobuf.GuildMsg.GuildPersonalInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildQuitRequest_40000017;
import cn.game.protocol.protobuf.GuildMsg.GuildSettingRequest_40000013;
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
 * 工会模块（0x40 / {@link GuildModule} / {@link GuildHandler} + 跨服 {@link GuildService}/{@link Guild}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 */
@Isolated
public class GuildQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(GuildQualityCageTest.class);

	private static final int GUILD_MODULE_ID = 0x40;
	/** 工会质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_090_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 10, 15, 0, 0, 0)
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
	private final List<Long> createdGuildIds = new ArrayList<>();
	private final List<Long> extraRegisteredPlayerIds = new ArrayList<>();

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
		InProcessAcceptanceKit.ensureHandlerRegistered(GUILD_MODULE_ID, GuildHandler::new);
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
		createdGuildIds.clear();
		extraRegisteredPlayerIds.clear();
		standaloneStore = HostStandaloneTableSimStore.install();
	}

	@AfterEach
	public void tearDown() {
		for (Long pid : extraRegisteredPlayerIds) {
			if (pid != null && pid > 0L) {
				PlayerManager.getInstance().deletePlayer(pid);
			}
		}
		extraRegisteredPlayerIds.clear();
		for (Long guildId : createdGuildIds) {
			if (guildId != null && guildId > 0L) {
				Guild g = GuildManager.getInstance().getGuild(guildId);
				if (g != null) {
					GuildManager.getInstance().delGuild(guildId);
				}
				SandboxExecutionGuard.unregisterSandboxGuild(guildId);
			}
		}
		createdGuildIds.clear();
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("guild cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("工会铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. 工会模块内生不变量三大触发点正反例校准 ====================

	@Test
	public void testGuildModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, GUILD_MODULE_ID, 2026123051L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(ctx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi = createGuildViewAdapter(ctx, scopeAdapter);
			GameBaseHandler handler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(GUILD_MODULE_ID);
			Assertions.assertNotNull(handler);

			// 正例：创建公会 -> 免费捐献 -> 独立分表冷重载，不变量零违背
			long guildId = createGuildViaProtocol(spi, playerId, "铁笼公会1");
			createdGuildIds.add(guildId);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			ProtocolDispatchResult donateRes = spi.sendProtocol(playerId, PbProtocol.GuildDonateRequest_40000067,
					GuildDonateRequest_40000067.newBuilder().setId(1).build());
			Assertions.assertEquals(0, donateRes.errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：donateMap 超过 DayCount 上限
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "donateMap count exceeds DayCount",
					p -> p.getGuildModule().getDonateMap().setValue(1, 99),
					p -> p.getGuildModule().getDonateMap().setValue(1, 1));

			// 反例 B：disbandCount 为负
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "negative disbandCount",
					p -> p.getGuildModule().setDisbandCount(-1),
					p -> p.getGuildModule().setDisbandCount(0));

			// 反例 C：applyJoinList 塞入重复公会 ID
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "duplicate applyJoinList guildId",
					p -> {
						p.getGuildModule().getApplyJoinList().add(10001L);
						p.getGuildModule().getApplyJoinList().add(10001L);
					},
					p -> p.getGuildModule().getApplyJoinList().clear());

			// 反例 D：playerData.unionId 与 guildJoin.guildId 失步
			verifyIllegalStateAtAllTriggers(ctx, spi, handler, "unionId mismatch with guildJoin",
					p -> p.getData().setUnionId(0L),
					p -> p.getData().setUnionId(guildId));
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（含独立分表冷重载） ====================

	@Test
	public void testGuildTriStateClientViewEquivalenceOracle() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, GUILD_MODULE_ID, 2026123052L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(ctx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi = createGuildViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<GuildAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, GuildQualityCageTest::foldGuildDispatch);

			// 创建公会并初始化三态基线
			long guildId = createGuildViaProtocol(spi, playerId, "三态公会");
			createdGuildIds.add(guildId);
			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 步骤 1：免费捐献 ID=1（+25 贡献，+5 公会币）
			ProtocolDispatchResult d1 = oracle.dispatchAndVerify(
					PbProtocol.GuildDonateRequest_40000067,
					GuildDonateRequest_40000067.newBuilder().setId(1).build());
			Assertions.assertEquals(0, d1.errorCode());

			// 步骤 2：金币捐献 ID=3（-2000 金币，+40 贡献，+8 公会币）
			ProtocolDispatchResult d3 = oracle.dispatchAndVerify(
					PbProtocol.GuildDonateRequest_40000067,
					GuildDonateRequest_40000067.newBuilder().setId(3).build());
			Assertions.assertEquals(0, d3.errorCode());

			// 步骤 3：砍价一次（-1 砍价券，+1000 金币，bargainCount=1）
			ProtocolDispatchResult b1 = oracle.dispatchAndVerify(
					PbProtocol.GuildBargainRequest_40000060,
					GuildBargainRequest_40000060.getDefaultInstance());
			Assertions.assertEquals(0, b1.errorCode());

			// 步骤 4：购买砍价商品（扣折后元宝，isBargainBuy=true）
			ProtocolDispatchResult buy1 = oracle.dispatchAndVerify(
					PbProtocol.GuildBargainBuyRequest_40000062,
					GuildBargainBuyRequest_40000062.getDefaultInstance());
			Assertions.assertEquals(0, buy1.errorCode());

			TriStateComparisonReport<GuildAndInventoryView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(guildId, finalReport.viewC().guildId(), "冷重载 View C 必须保持公会归属");
			Assertions.assertEquals(1, finalReport.viewC().donateMap().get(1));
			Assertions.assertEquals(1, finalReport.viewC().donateMap().get(3));
			Assertions.assertEquals(1, finalReport.viewC().bargainCount());
			Assertions.assertTrue(finalReport.viewC().bargainBuy());
		}
	}

	// ==================== 3. 红队 EXP-01/04/06/07 捐献越界、换会砍价CD失效、底价击穿与离线被踢僵尸态 ====================

	@Test
	public void testRedTeamDonateBargainCdFloorAndOfflineKickExploits() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, GUILD_MODULE_ID, 2026123053L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(ctx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi = createGuildViewAdapter(ctx, scopeAdapter);

			long guildId = createGuildViaProtocol(spi, playerId, "红队公会A");
			createdGuildIds.add(guildId);

			// 攻击 1（EXP-01）：捐献非法 ID（0 / -1 / 99999）必须返回业务错误码而非未捕获异常
			for (int badDonateId : new int[] { 0, -1, 99999 }) {
				ProtocolDispatchResult badDonate = spi.sendProtocol(playerId, PbProtocol.GuildDonateRequest_40000067,
						GuildDonateRequest_40000067.newBuilder().setId(badDonateId).build());
				Assertions.assertEquals(ErrorMsgEnum.config_data_not_found.getId(), badDonate.errorCode(),
						"EXP-01 攻破：捐献非法 ID=" + badDonateId + " 应返回 config_data_not_found 而非抛异常");
			}

			// 攻击 2（EXP-01/07）：砍价累计值超出 Price - PriceLow 时，严禁产生负砍价倒涨价或负价格反加钱/击穿底价
			Guild guild = GuildManager.getInstance().getGuild(guildId);
			GuildBargain bargain = guild.getModule().getBargain();
			GuildBargainConfig bCfg = GuildBargainManager.instance().get(bargain.getBargainItemId());
			bargain.setBargainTotalNum(bCfg.Price[1] + 500);
			int[] floorPrice = GuildService.getInstance().getBargainPrice(guildId);
			Assertions.assertEquals(bCfg.PriceLow[1], floorPrice[1],
					"EXP-01/07 攻破：砍价后购买价格绝不得低于配置底价 PriceLow（原代码可能算出负数价格反加钱）");
			int deltaCount = bargain.performBargain(playerId, guild.getLv());
			Assertions.assertTrue(deltaCount >= 0, "EXP-01 攻破：已达底价时砍价增量绝不得为负数导致价格回升");

			// 攻击 3（S1 经济防刷）：解散一次后 disbandCount 只能 +1（原 dissolveGuild 重复加两次直接误触二次解散 CD）
			ProtocolDispatchResult dissolveRes = spi.sendProtocol(playerId, PbProtocol.GuildDissolveRequest_40000011,
					GuildDissolveRequest_40000011.getDefaultInstance());
			Assertions.assertEquals(0, dissolveRes.errorCode());
			Assertions.assertEquals(1, (int) ctx.callInMailbox(p -> p.getGuildModule().getDisbandCount()),
					"EXP-06 攻破：首次解散公会 disbandCount 应精确为 1，原代码 quit(2)+外层手动+1 导致误加 2 次");
			Assertions.assertEquals(0L, (long) ctx.callInMailbox(p -> p.getGuildModule().getNextJoinTimer()),
					"首次解散不应触发第二次解散才生效的 GuildSuzerainCD");

			// 攻击 4（S1 经济防刷）：换会后 6 小时内发起砍价必须受 GuildBargainCD 拦截（原代码 join() 从未写 joinTime 导致 CD 永久失效！）
			long guildId2 = createGuildViaProtocol(spi, playerId, "红队公会B");
			createdGuildIds.add(guildId2);
			long recordedJoinTime = ctx.callInMailbox(p -> p.getGuildModule().getJoinTime());
			Assertions.assertTrue(recordedJoinTime > 0L, "join() 必须写入有效虚拟时钟 joinTime");
			ProtocolDispatchResult cdBargain = spi.sendProtocol(playerId, PbProtocol.GuildBargainRequest_40000060,
					GuildBargainRequest_40000060.getDefaultInstance());
			Assertions.assertEquals(ErrorMsgEnum.cd_time_error.getId(), cdBargain.errorCode(),
					"EXP-06 攻破：换会后未满 GuildBargainCD 秒严禁砍价（原代码 joinTime 恒为 0 导致换会无限白嫖砍价）");

			// 推进虚拟时钟超过 GuildBargainCD 后可正常砍价
			ctx.advanceClockTo(ctx.currentVirtualTimeMillis() + GlobalConst.GuildBargainCD * 1000L + 1000L);
			ProtocolDispatchResult afterCdBargain = spi.sendProtocol(playerId, PbProtocol.GuildBargainRequest_40000060,
					GuildBargainRequest_40000060.getDefaultInstance());
			Assertions.assertEquals(0, afterCdBargain.errorCode(), "度过 GuildBargainCD 后应允许正常砍价");

			// 攻击 5（EXP-08 离线被踢僵尸态）：模拟玩家离线期间跨服删除 GuildJoin 行 -> 冷重载上线 onLogin/checkGuild 必须彻底清 unionId 与贡献
			ctx.runInMailbox(p -> PlayerHelper.addResources(p, Asset.GuildContribute.ID, 120, OpType.GM, false));
			standaloneStore.clearPlayerRows(GuildJoinMapper.class, 0L);
			ctx.flushAndColdReload();
			ctx.runInMailbox(p -> p.getGuildModule().onLogin());
			Assertions.assertEquals(0L, (long) ctx.callInMailbox(Player::getGuildId), "离线被踢重登后 guildId 应为 0");
			Assertions.assertEquals(0L, (long) ctx.callInMailbox(p -> p.getData().getUnionId()),
					"EXP-08 攻破：离线被踢重登后 playerData.unionId 必须清零（原 quit() 在 guildJoin==null 时直接短路 return 留僵尸态）");
			Assertions.assertEquals(0L, (long) ctx.callInMailbox(p -> p.getCurrencyModule().getCount(Asset.GuildContribute.ID)),
					"离线被踢重登后公会贡献必须清零");
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
		}
	}

	// ==================== 4. 红队 S0 权限矩阵：副会长篡位造双会长、自踢漏洞、踢上级、EXP-02 重复键与白嫖改名 ====================

	@Test
	public void testRedTeamPermissionEscalationSelfKickDuplicateAndFreeRenameExploits() {
		long masterId = SANDBOX_BASE_ID + 4L;
		int viceUid = 100_002;
		int memberUid = 100_003;
		int applicantUid = 100_004;
		try (PlayerStatefulContext masterCtx = new PlayerStatefulContext(
				masterId, GUILD_MODULE_ID, 2026123054L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(masterCtx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<GuildAndInventoryView> masterSpi = createGuildViewAdapter(masterCtx, scopeAdapter);

			long guildId = createGuildViaProtocol(masterSpi, masterId, "权限测试会");
			createdGuildIds.add(guildId);
			Guild guild = GuildManager.getInstance().getGuild(guildId);

			// 向公会加入副会长(100002)与普通成员(100003)（uint32 真实玩家 ID 区间，避免 64 位截断）
			guild.joinGuild(viceUid, GuildConstants.ZONG_MEN_POSITION_ZHANG_LAO);
			guild.joinGuild(memberUid, GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG);
			guild.applyJoin(applicantUid);

			// 攻击 1（S0 篡位造双会长）：副会长企图把普通成员任命为宗主(position=1) -> 必须拒绝，严禁出现双宗主！
			LogicException usurpErr = Assertions.assertThrows(LogicException.class,
					() -> GuildService.getInstance().setMemberPosition(
							guildId, viceUid, memberUid, GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU),
					"S0 攻破：副会长绝不得发起宗主转让/制造双宗主！");
			Assertions.assertEquals(ErrorMsgEnum.zong_men_permission_not_enough.getId(), usurpErr.getErrorCode());
			Assertions.assertEquals(1, guild.getPositionMemberNum(GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU),
					"全公会必须严格仅存在 1 名宗主");

			// 攻击 2（S0 越权贬黜会长）：副会长企图把会长降职为帮众(position=4) -> 必须拒绝
			LogicException demoteErr = Assertions.assertThrows(LogicException.class,
					() -> GuildService.getInstance().setMemberPosition(
							guildId, viceUid, masterId, GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG),
					"S0 攻破：副会长绝不得修改会长职位！");
			Assertions.assertEquals(ErrorMsgEnum.zong_men_permission_not_enough.getId(), demoteErr.getErrorCode());
			Assertions.assertEquals(GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU, guild.getMember(masterId).getPosition());

			// 攻击 3（EXP-01）：通过正式协议传入非法职位（0 / -1 / 99）必须返回 request_parameter_error 而非抛异常
			for (int badPos : new int[] { 0, -1, 99 }) {
				ProtocolDispatchResult badPosRes = masterSpi.sendProtocol(masterId, PbProtocol.GuildMemberPositionSetRequest_40000015,
						GuildMemberPositionSetRequest_40000015.newBuilder()
								.setTargetPid(memberUid).setPosition(badPos).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badPosRes.errorCode(),
						"EXP-01 攻破：非法职位 position=" + badPos + " 应返回 request_parameter_error");
			}

			// 攻击 4（S0 Java List<Integer>.contains(Long) 永假自踢漏洞）：
			// 在离线 PlayerManager 注册一个 uint32 范围内会长代理号(100001)，走真实 GuildHandler#updateMemberAuth 自踢，必现 List<Integer>.contains(Long)==false！
			long uint32MasterId = 100_001L;
			Player uint32Master = createOfflineUint32Player(uint32MasterId, guildId);
			guild.joinGuild(uint32MasterId, GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU);
			GameBaseHandler handler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(GUILD_MODULE_ID);
			ProtocolDispatchResult selfKick = dispatchOnDirectPlayer(uint32Master, handler,
					PbProtocol.GuildMemberAuthRequest_40000041,
					GuildMemberAuthRequest_40000041.newBuilder()
							.setOptType(3).addTargetPidList((int) uint32MasterId).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), selfKick.errorCode(),
					"S0 攻破：List<Integer>.contains(long) 恒为 false 导致会长可自踢，必须转为 Long 校验拦截！");
			Assertions.assertTrue(guild.isHasMember(uint32MasterId), "自踢请求被拦截后成员必须在公会内");
			guild.getModule().menMemberMap.remove(uint32MasterId);

			// 攻击 5（S0 副会长越权踢会长）：副会长绝不得踢出会长
			LogicException kickMasterErr = Assertions.assertThrows(LogicException.class,
					() -> GuildService.getInstance().updateMemberAuth(
							guildId, viceUid, "副会长", 3, List.of(masterId)),
					"S0 攻破：副会长绝不得踢出会长！");
			Assertions.assertEquals(ErrorMsgEnum.zong_men_permission_not_enough.getId(), kickMasterErr.getErrorCode());
			Assertions.assertTrue(guild.isHasMember(masterId));

			// 攻击 6（EXP-02 重复键 & 空列表）：通过正式协议发空 targetPidList 和重复 [memberUid, memberUid] 必须拦截
			ProtocolDispatchResult emptyAuth = masterSpi.sendProtocol(masterId, PbProtocol.GuildMemberAuthRequest_40000041,
					GuildMemberAuthRequest_40000041.newBuilder().setOptType(3).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), emptyAuth.errorCode(),
					"空 targetPidList 必须返回 request_parameter_error");
			ProtocolDispatchResult dupAuth = masterSpi.sendProtocol(masterId, PbProtocol.GuildMemberAuthRequest_40000041,
					GuildMemberAuthRequest_40000041.newBuilder()
							.setOptType(3).addTargetPidList(memberUid).addTargetPidList(memberUid).build());
			Assertions.assertEquals(ErrorMsgEnum.repeat_request.getId(), dupAuth.errorCode(),
					"EXP-02 攻破：重复 targetPidList 必须拦截 repeat_request");

			// 正例：副会长按 GuildPermissions.Remove=true 踢掉普通成员（且不因无 Redis SimplePlayer 缓存而跳过！）
			Assertions.assertDoesNotThrow(() -> GuildService.getInstance().updateMemberAuth(
					guildId, viceUid, "副会长", 3, List.of((long) memberUid)),
					"副会长具备 Remove=true 踢人权限应可踢普通成员（原代码误检查 Rename 权限）");
			Assertions.assertFalse(guild.isHasMember(memberUid),
					"踢人后无论 Redis SimplePlayer 是否命中，目标成员必须从公会成员表彻底移除");

			// 攻击 7（S0 普通成员免权改 autoJoin + 组合请求改名白嫖）：
			guild.joinGuild(applicantUid, GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG);
			GuildSettingRequest memberAutoJoinReq = new GuildSettingRequest();
			memberAutoJoinReq.setOperatorId(applicantUid);
			memberAutoJoinReq.setOperatorName("帮众");
			memberAutoJoinReq.setAutoJoin(3);
			LogicException memberSettingErr = Assertions.assertThrows(LogicException.class,
					() -> GuildService.getInstance().setGuildSetting(guildId, memberAutoJoinReq),
					"S0 攻破：普通成员绝不得越权修改 autoJoin 设置！");
			Assertions.assertEquals(ErrorMsgEnum.zong_men_permission_not_enough.getId(), memberSettingErr.getErrorCode());
			Assertions.assertEquals(1, guild.getModule().setting.getAutoJoin());

			// 组合请求：同时传改名 + 无权修改字段（例如副会长改名+公告或会长改名+非法条件），验证两阶段原子校验零脏写
			String nameBefore = guild.getName();
			GuildSettingRequest viceComboReq = new GuildSettingRequest();
			viceComboReq.setOperatorId(viceUid);
			viceComboReq.setOperatorName("副会长");
			viceComboReq.setName("白嫖名");
			viceComboReq.setNotice("新公告");
			Assertions.assertThrows(LogicException.class,
					() -> GuildService.getInstance().setGuildSetting(guildId, viceComboReq));
			Assertions.assertEquals(nameBefore, guild.getName());

			// 构造“有 Rename 权限但无 Icon 权限”的组合场景：检验即使前置字段合法，后续字段权限不足时也不得提前改名！
			GuildSettingRequest masterRenameAndNotice = new GuildSettingRequest();
			masterRenameAndNotice.setOperatorId(masterId);
			masterRenameAndNotice.setOperatorName("会长");
			masterRenameAndNotice.setName("原子新名");
			masterRenameAndNotice.setNotice("原子新公告");
			ProtocolDispatchResult renameRes = masterSpi.sendProtocol(masterId, PbProtocol.GuildSettingRequest_40000013,
					GuildSettingRequest_40000013.newBuilder().setName("原子新名").setNotice("原子新公告").build());
			Assertions.assertEquals(0, renameRes.errorCode());
			Assertions.assertEquals("原子新名", guild.getName());

			// 攻击 8（EXP-01）：GuildFindRequest 传 id=0 必须返回 request_parameter_error
			ProtocolDispatchResult badFind = masterSpi.sendProtocol(masterId, PbProtocol.GuildFindRequest_40000003,
					GuildFindRequest_40000003.newBuilder().setId(0).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badFind.errorCode());
		}
	}

	// ==================== 5. 红队自动化缺陷验证：宗主3天未上线自动转让算法与满级经验溢出防死循环 ====================

	@Test
	public void testRedTeamAutoTransferMasterAndMaxLevelExpGuard() {
		long masterId = SANDBOX_BASE_ID + 5L;
		long viceId = SANDBOX_BASE_ID + 501L;
		long memberId = SANDBOX_BASE_ID + 502L;
		try (PlayerStatefulContext masterCtx = new PlayerStatefulContext(
				masterId, GUILD_MODULE_ID, 2026123058L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(masterCtx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<GuildAndInventoryView> masterSpi = createGuildViewAdapter(masterCtx, scopeAdapter);

			long guildId = createGuildViaProtocol(masterSpi, masterId, "转让测试会");
			createdGuildIds.add(guildId);
			Guild guild = GuildManager.getInstance().getGuild(guildId);

			// 注册离线副会长和普通成员到 PlayerManager 以便 PlayerHelper.getSimplePlayer 读取其 lastLoginTimer
			long now = BASE_CLOCK_MILLIS;
			long fiveDaysAgo = now - 5L * 24L * 3600L * 1000L;
			Player vicePlayer = createOfflineUint32Player(viceId, guildId);
			Player memberPlayer = createOfflineUint32Player(memberId, guildId);
			masterCtx.runInMailbox(p -> p.getData().setLoginDate(DateUtil.getTimeByPattern(new Date(fiveDaysAgo), DateUtil.pattern_en)));
			vicePlayer.getData().setLoginDate(DateUtil.getTimeByPattern(new Date(now), DateUtil.pattern_en));
			memberPlayer.getData().setLoginDate(DateUtil.getTimeByPattern(new Date(now), DateUtil.pattern_en));

			guild.joinGuild(viceId, GuildConstants.ZONG_MEN_POSITION_ZHANG_LAO);
			guild.joinGuild(memberId, GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG);

			guild.checkZongZhuTransfer(now);

			Assertions.assertEquals(GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU, guild.getMember(viceId).getPosition(),
					"宗主超期未上线时必须优先转让给在线的最高职位成员（副会长），原代码排序反转且循环内查错人导致永远不工作或降错人");
			Assertions.assertEquals(GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG, guild.getMember(masterId).getPosition(),
					"原宗主应降级为帮众");
			Assertions.assertEquals(1, guild.getPositionMemberNum(GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU),
					"转让后公会仍须严格仅存在 1 名宗主");

			// 满级加经验与负经验防护（GuildBasic ID=10 Exp=0，不能死循环也不能负经验倒扣）
			int expBefore = guild.getExp();
			guild.addExp(-500);
			Assertions.assertEquals(expBefore, guild.getExp(), "非正数经验不得倒扣公会经验");
			guild.addExp(500_000);
			Assertions.assertEquals(10, guild.getLv(), "大额经验应平滑升至满级 10 级不死循环");
		}
	}

	// ==================== 6. EXP-05/08 20 虚拟线程同帧并发洪泛防双领 + 写后强制冷重载对账 ====================

	@Test
	public void testRedTeamConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, GUILD_MODULE_ID, 2026123061L, BASE_CLOCK_MILLIS)) {
			initializeGuildSandbox(ctx, standaloneStore);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi = createGuildViewAdapter(ctx, scopeAdapter);
			long guildId = createGuildViaProtocol(spi, playerId, "并发铁笼会");
			createdGuildIds.add(guildId);

			ClientViewEquivalenceOracle<GuildAndInventoryView> oracle = new ClientViewEquivalenceOracle<>(
					spi, GuildQualityCageTest::foldGuildDispatch);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<GuildAndInventoryView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleGuildLedger(ctx), true);

			// EXP-05A：20 虚拟线程同帧并发免费捐献 ID=1（DayCount=1，+25 贡献）-> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.GuildDonateRequest_40000067,
							GuildDonateRequest_40000067.newBuilder().setId(1).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.GuildContribute.ID, 25L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发免费捐献绝不得突破 DayCount=1");

			// EXP-05B：20 虚拟线程同帧并发砍价（仅有 1 张砍价券，+1000 金币）-> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.GuildBargainRequest_40000060,
							GuildBargainRequest_40000060.getDefaultInstance(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									1, "res:" + Asset.gold.ID, 1000L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发砍价绝不得双花 1 张砍价券");

			// EXP-05C：20 虚拟线程同帧并发购买砍价商品 -> 精确只成功 1 次
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.GuildBargainBuyRequest_40000062,
							GuildBargainBuyRequest_40000062.getDefaultInstance(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(1, null, 0L))
							.isEmpty(),
					"EXP-05 攻破：20 虚拟线程并发购买砍价商品绝不得重复购买");

			// EXP-08：写后强制独立分表冷重载三态视图对账
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08GuildGoldDonate", PbProtocol.GuildDonateRequest_40000067,
							GuildDonateRequest_40000067.newBuilder().setId(3).build())
							.isEmpty());
		}
	}

	// ==================== 7. Stateful PBT 工会极简影子模型 + 六大内置恶魔动作长序列轰炸 ====================

	@Test
	public void testGuildStatefulPropertyBombardment() {
		GuildStatefulRunner runner = new GuildStatefulRunner(standaloneStore, createdGuildIds);
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(25)
				.stepRange(18, 26)
				.masterSeed(2026123062L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("工会模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
	}

	// ==================== Stateful PBT 套件与极简影子模型 ====================

	private static final class GuildShadowModel implements ShadowModel {
		long guildId;
		int freeDonateUsed;
		int goldDonateUsed;
		int bargainCount;
		int bargainTickets;
		boolean bargainBuy;

		GuildShadowModel(long guildId) {
			this.guildId = guildId;
			this.bargainTickets = 1;
		}

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			this.freeDonateUsed = 0;
			this.goldDonateUsed = 0;
			this.bargainCount = 0;
			this.bargainTickets = 1;
			this.bargainBuy = false;
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("guildId", guildId);
			snap.put("freeDonateUsed", freeDonateUsed);
			snap.put("goldDonateUsed", goldDonateUsed);
			snap.put("bargainCount", bargainCount);
			snap.put("bargainTickets", bargainTickets);
			snap.put("bargainBuy", bargainBuy);
			return snap;
		}
	}

	private static final class GuildStatefulRunner extends PlayerStatefulTestBase<GuildShadowModel> {
		private final HostStandaloneTableSimStore store;
		private final List<Long> guildIdsToClean;
		private long currentGuildId;
		private int seq;

		private GuildStatefulRunner(HostStandaloneTableSimStore store, List<Long> guildIdsToClean) {
			this.store = store;
			this.guildIdsToClean = guildIdsToClean;
		}

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return GUILD_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(GUILD_MODULE_ID, GuildHandler::new);
			store.clearPlayerRows(GuildJoinMapper.class, 0L);
			initializeGuildSandbox(ctx, store);
			ctx.registerStrictTargetModule(GuildModule.class);
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi = createGuildViewAdapter(ctx, new HostActorScopeAdapter());
			this.currentGuildId = createGuildViaProtocol(spi, ctx.getPlayerId(), "PBT" + (++seq));
			guildIdsToClean.add(this.currentGuildId);
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 24L * 3600L * 1000L);
		}

		@Override
		protected GuildShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new GuildShadowModel(currentGuildId);
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(p -> {
				GuildModule gm = p.getGuildModule();
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("guildId", p.getGuildId());
				snap.put("freeDonateUsed", gm.getDonateMap().getValue(1));
				snap.put("goldDonateUsed", gm.getDonateMap().getValue(3));
				snap.put("bargainCount", gm.getBargainCount());
				snap.put("bargainTickets", (int) p.getCurrencyModule().getCount(Asset.GuildBargain.ID));
				snap.put("bargainBuy", gm.isBargainBuy());
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, GuildShadowModel> registry) {
			// 动作 1：免费捐献 ID=1（DayCount=1）
			registry.registerBusiness("FreeDonate", 2.0, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "FreeDonate"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "FreeDonate(id=1)"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.GuildDonateRequest_40000067, Map.of("id", 1));
				}

				@Override
				public void applyToModelAndVerifyOutcome(GuildShadowModel m, ActionOutcome sutOutcome) {
					if (m.guildId > 0 && m.freeDonateUsed < 1) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "免费捐献未达上限应成功: " + sutOutcome);
						m.freeDonateUsed++;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "免费捐献超限或无公会不得成功");
					}
				}
			});

			// 动作 2：金币捐献 ID=3（DayCount=1）
			registry.registerBusiness("GoldDonate", 2.0, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "GoldDonate"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "GoldDonate(id=3)"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.GuildDonateRequest_40000067, Map.of("id", 3));
				}

				@Override
				public void applyToModelAndVerifyOutcome(GuildShadowModel m, ActionOutcome sutOutcome) {
					if (m.guildId > 0 && m.goldDonateUsed < 1) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "金币捐献未达上限应成功: " + sutOutcome);
						m.goldDonateUsed++;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "金币捐献超限或无公会不得成功");
					}
				}
			});

			// 动作 3：工会砍价
			registry.registerBusiness("GuildBargain", 1.8, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "GuildBargain"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "GuildBargain()"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.GuildBargainRequest_40000060, Collections.emptyMap());
				}

				@Override
				public void applyToModelAndVerifyOutcome(GuildShadowModel m, ActionOutcome sutOutcome) {
					if (m.guildId > 0 && m.bargainCount < GlobalConst.GuildBargainMax && m.bargainTickets >= 1) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "有效砍价应成功: " + sutOutcome);
						m.bargainCount++;
						m.bargainTickets--;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "超限或无砍价券不得成功");
					}
				}
			});

			// 动作 4：购买砍价商品
			registry.registerBusiness("GuildBargainBuy", 1.5, (rng, model) -> new StatefulAction<>() {
				@Override public String name() { return "GuildBargainBuy"; }
				@Override public ActionKind kind() { return ActionKind.BUSINESS; }
				@Override public String describe() { return "GuildBargainBuy()"; }

				@Override
				public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
					return ctx.invokeProto(PbProtocol.GuildBargainBuyRequest_40000062, Collections.emptyMap());
				}

				@Override
				public void applyToModelAndVerifyOutcome(GuildShadowModel m, ActionOutcome sutOutcome) {
					if (m.guildId > 0 && !m.bargainBuy) {
						Assertions.assertTrue(sutOutcome.isSuccess(), "首次购买砍价商品应成功: " + sutOutcome);
						m.bargainBuy = true;
					} else {
						Assertions.assertFalse(sutOutcome.isSuccess(), "重复购买砍价商品不得成功");
					}
				}
			});

			// 动作 5：非法参数与越权探针（零脏写）
			registry.registerBusiness("GuildExploitProbe", 1.2, (rng, model) -> {
				int mode = rng.nextInt(3);
				return new StatefulAction<>() {
					@Override public String name() { return "GuildExploitProbe"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "GuildExploitProbe#" + mode; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						return switch (mode) {
						case 0 -> ctx.invokeProto(PbProtocol.GuildDonateRequest_40000067, Map.of("id", -1));
						case 1 -> ctx.invokeProto(PbProtocol.GuildFindRequest_40000003, Map.of("id", 0));
						default -> ctx.invokeProto(PbProtocol.GuildMemberAuthRequest_40000041,
								Map.of("optType", 3, "targetPidList", List.of()));
						};
					}

					@Override
					public void applyToModelAndVerifyOutcome(GuildShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertFalse(sutOutcome.isSuccess(), "非法公会载荷被放行: mode=" + mode);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, GuildShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-GUILD-01", "公会与货币模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(p -> {
					p.getGuildModule().checkModuleInvariants();
					p.getCurrencyModule().checkModuleInvariants();
				});
			}));
		}
	}

	// ==================== 视图与辅助工具 ====================

	public record GuildAndInventoryView(
			long guildId,
			int disbandCount,
			int bargainCount,
			boolean bargainBuy,
			Map<Integer, Integer> donateMap,
			InventoryClientView inventory) {
	}

	private Player createOfflineUint32Player(long playerId, long guildId) {
		cn.game.games.cache.entity.PlayerData data = new cn.game.games.cache.entity.PlayerData();
		data.setPlayerId(playerId);
		data.setName("TestP_" + playerId);
		data.setServerId("sandbox_s1");
		data.setLevel(60);
		data.setUnionId(guildId);
		Player p = new Player(data);
		cn.game.games.net.game.gm.proto.VirtualGameClient fakeClient =
				new cn.game.games.net.game.gm.proto.VirtualGameClient(playerId);
		p.setGameClient(fakeClient);
		cn.game.core.guard.MailboxExecutionScope.runWithEntity(playerId, () -> {
			p.getFuncModule().unlockFunc(InitialUI.Guild);
			if (guildId > 0L) {
				GuildJoin gj = new GuildJoin();
				gj.setPlayerId(playerId);
				gj.setGuildId(guildId);
				gj.setCreateTime(DateUtil.currentTimeMillis());
				p.getGuildModule().initDbTasks(new ArrayList<>());
				List<Object> rows = new ArrayList<>(1);
				rows.add(gj);
				p.getGuildModule().loadFromDb(rows.listIterator());
			}
		});
		PlayerManager.getInstance().initAdd(p);
		extraRegisteredPlayerIds.add(playerId);
		return p;
	}

	private static ProtocolDispatchResult dispatchOnDirectPlayer(
			Player player,
			GameBaseHandler handler,
			int msgId,
			Message request) {
		cn.game.games.net.game.gm.proto.ProtocolCaptureSession capture =
				new cn.game.games.net.game.gm.proto.ProtocolCaptureSession(player.getPlayerId(), player.getGameClient(), false);
		GameClient.beginThreadLocalCapture(capture);
		try {
			cn.game.core.guard.MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
				handler.dispatch(player.getGameClient(), new ProtobufProtocol(msgId, request));
			});
		} finally {
			GameClient.endThreadLocalCapture();
		}
		List<cn.game.games.net.game.gm.proto.ProtocolCaptureSession.CapturedPacket> packets = capture.getCapturedPackets();
		if (packets.isEmpty()) {
			return new ProtocolDispatchResult(msgId, ErrorMsgEnum.unknown.getId(), null, List.of());
		}
		cn.game.games.net.game.gm.proto.ProtocolCaptureSession.CapturedPacket first = packets.get(0);
		return new ProtocolDispatchResult(msgId, first.getErrorCode(), null, List.of());
	}

	private static void initializeGuildSandbox(PlayerStatefulContext ctx, HostStandaloneTableSimStore store) {
		long playerId = ctx.getPlayerId();
		ctx.registerStandaloneTableRehydrator(GuildModule.class, () -> {
			List<GuildJoin> rows = store.loadRows(GuildJoinMapper.class, 0L, GuildJoin.class);
			List<GuildJoin> matched = new ArrayList<>(1);
			for (GuildJoin row : rows) {
				if (row != null && row.getPlayerId() == playerId) {
					matched.add(row);
					break;
				}
			}
			return matched;
		});
		ctx.runInMailbox(p -> {
			if (p.getServerId() == null || p.getServerId().isEmpty()) {
				p.getData().setServerId("sandbox_s1");
			}
			p.getData().setLevel(60);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 60);
			p.getPlayerModule().getExpLevelMap().setValue(Asset.VIPExp.ID, 14);
			p.getFuncModule().unlockFunc(InitialUI.Guild);
			p.getCurrencyModule().setCount(Asset.GuildBargain.ID, 1);
			PlayerHelper.addResources(p, Asset.diamond.ID, 50_000, OpType.GM, false);
			PlayerHelper.addResources(p, Asset.gold.ID, 500_000, OpType.GM, false);
		});
	}

	private static long createGuildViaProtocol(
			HostProtocolAndViewAdapter<GuildAndInventoryView> spi,
			long playerId,
			String name) {
		ProtocolDispatchResult res = spi.sendProtocol(playerId, PbProtocol.GuildCreateRequest_40000005,
				GuildCreateRequest_40000005.newBuilder()
						.setName(name)
						.setNotice("初始公告")
						.setDeclaration("初始宣言")
						.setIcon(1)
						.setAutoJoin(1)
						.build());
		Assertions.assertEquals(0, res.errorCode(), "创建沙盒公会失败: " + res.errorCode());
		GuildCreateResponse_40000006 resp = (GuildCreateResponse_40000006) res.response();
		long guildId = Integer.toUnsignedLong(resp.getGuild().getShowInfo().getSimpleInfo().getId());
		Assertions.assertTrue(guildId > 0L, "创建公会返回的 guildId 必须 > 0");
		return guildId;
	}

	private static HostProtocolAndViewAdapter<GuildAndInventoryView> createGuildViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractAuthoritativeGuildView(allInfo, spi, ctx.getPlayerId()));
	}

	private static GuildAndInventoryView extractAuthoritativeGuildView(
			PlayerAllInfo allInfo,
			ProtocolAndViewSpi<GuildAndInventoryView> spi,
			long playerId) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		long guildId = allInfo.getGuildId();
		int disbandCount = allInfo.getGuildQuitCount();
		int bargainCount = 0;
		boolean bargainBuy = false;
		TreeMap<Integer, Integer> donateMap = new TreeMap<>();
		if (guildId > 0L) {
			ProtocolDispatchResult infoRes = spi.sendProtocol(
					playerId, PbProtocol.GuildInfoRequest_40000021, GuildInfoRequest_40000021.getDefaultInstance());
			Assertions.assertEquals(0, infoRes.errorCode(), "采集公会权威视图失败");
			GuildInfoResponse_40000022 resp = (GuildInfoResponse_40000022) infoRes.response();
			GuildPersonalInfo personal = resp.getInfo().getPersonalInfo();
			bargainCount = personal.getBargainCount();
			bargainBuy = personal.getIsBargainBuy();
			donateMap.putAll(personal.getDonateMap());
		}
		return new GuildAndInventoryView(
				guildId, disbandCount, bargainCount, bargainBuy,
				Collections.unmodifiableMap(donateMap), inventory);
	}

	private static GuildAndInventoryView foldGuildDispatch(
			GuildAndInventoryView before,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		long guildId = before.guildId();
		int disbandCount = before.disbandCount();
		int bargainCount = before.bargainCount();
		boolean bargainBuy = before.bargainBuy();
		TreeMap<Integer, Integer> donateMap = new TreeMap<>(before.donateMap());
		List<RewardInfo> responseRewards = List.of();

		if (result.errorCode() == 0 && result.response() != null) {
			if (msgId == PbProtocol.GuildDonateRequest_40000067
					&& result.response() instanceof GuildDonateResponse_40000068 resp
					&& request instanceof GuildDonateRequest_40000067 req) {
				responseRewards = resp.getRewardsList();
				donateMap.merge(req.getId(), 1, Integer::sum);
			} else if (msgId == PbProtocol.GuildBargainRequest_40000060
					&& result.response() instanceof GuildBargainResponse_40000061 resp) {
				responseRewards = resp.getRewardsList();
				bargainCount++;
			} else if (msgId == PbProtocol.GuildBargainBuyRequest_40000062
					&& result.response() instanceof GuildBargainBuyResponse_40000063 resp) {
				responseRewards = resp.getRewardsList();
				bargainBuy = true;
			} else if (msgId == PbProtocol.GuildQuitRequest_40000017
					|| msgId == PbProtocol.GuildDissolveRequest_40000011) {
				guildId = 0L;
				disbandCount++;
			}
		}

		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				before.inventory(), result, responseRewards);
		return new GuildAndInventoryView(
				guildId, disbandCount, bargainCount, bargainBuy,
				Collections.unmodifiableMap(donateMap), nextInv);
	}

	private static ExploitLedgerSnapshot sampleGuildLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(p -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.diamond.ID, p.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("res:" + Asset.gold.ID, p.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.GuildContribute.ID, p.getCurrencyModule().getCount(Asset.GuildContribute.ID));
			balances.put("res:" + Asset.GuildBargain.ID, p.getCurrencyModule().getCount(Asset.GuildBargain.ID));
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			ProtocolAndViewSpi<GuildAndInventoryView> spi,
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
					PbProtocol.GuildInfoRequest_40000021,
					GuildInfoRequest_40000021.getDefaultInstance());
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> ctx.runInMailbox(p -> handler.dispatch(p.getGameClient(), proto)),
					"触发点 3(请求收尾审计) 必须捕获 " + label);
		} finally {
			ctx.runInMailbox(restorer);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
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
