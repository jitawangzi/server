package cn.game.games.net.game.module.mail;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import cn.game.games.cache.entity.Mail;
import cn.game.games.cache.entity.Player;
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
import cn.game.games.net.data.mapper.MailMapper;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.module.award.Goods;
import cn.game.protocol.generated.config.MailConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.MailMsg.MailDeleteRequest_12000007;
import cn.game.protocol.protobuf.MailMsg.MailInfo;
import cn.game.protocol.protobuf.MailMsg.MailListRequest_12000001;
import cn.game.protocol.protobuf.MailMsg.MailListResponse_12000002;
import cn.game.protocol.protobuf.MailMsg.MailNewPush_12010001;
import cn.game.protocol.protobuf.MailMsg.MailReceiveRequest_12000005;
import cn.game.protocol.protobuf.MailMsg.MailReceiveResponse_12000006;
import cn.game.protocol.protobuf.MailMsg.MailSeeRequest_12000003;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.core.QualityInvariantError;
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
 * 邮件模块（0x12 / {@link MailModule} / {@link MailHandler} / {@link Mail}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 * <p>
 * 串联 {@code io.agentsop:zero-bug-game-kit} 与 {@link HostStandaloneTableSimStore}（真实独立分表落盘/冷读仿真）：
 * <ol>
 *   <li>{@link MailModule#checkModuleInvariants()} 三大触发点正反例校准；</li>
 *   <li>{@link ClientViewEquivalenceOracle} 三态视图全等预言机（含独立分表冷重载与公告邮件软删落盘对账）；</li>
 *   <li>{@link ProtocolExploitFuzzer} 黑帽红队实弹体检（EXP-01/04 负/畸形 UID 防误触发全量删领、
 *       EXP-07 已读未领附件防删除销毁、EXP-06 虚拟时钟与过期秒界及过期未读邮件清理、
 *       EXP-05 20 虚拟线程并发洪泛防双领、EXP-08 写后强制独立表冷重载三态对账）；</li>
 *   <li>{@link PlayerStatefulTestBase} 极简影子模型 + 六大内置恶魔动作 + 真实独立表冷重载长序列轰炸。</li>
 * </ol>
 */
@Isolated
public class MailQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(MailQualityCageTest.class);

	private static final int MAIL_MODULE_ID = 0x12;
	/** 邮件质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_082_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 9, 1, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;
	/** 带配置奖励且有过期时间的邮件模板 ID（Mail.xml ID=18: 100元宝 + 2000金币，有效期 2592000 秒） */
	private static final int CONFIG_REWARD_MAIL_ID = 18;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(MAIL_MODULE_ID, MailHandler::new);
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
		MailHelper.clearGlobalMail();
		standaloneStore = HostStandaloneTableSimStore.install();
	}

	@AfterEach
	public void tearDown() {
		if (standaloneStore != null) {
			standaloneStore.close();
			standaloneStore = null;
		}
		MailHelper.clearGlobalMail();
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("mail cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("邮件铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. MailModule 内生不变量三大触发点正反例校准 ====================

	@Test
	public void testMailModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123011L, BASE_CLOCK_MILLIS)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			Mail rewardMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.gold.ID, 200)), false);
			long mailUid = rewardMail.getId();

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);
			GameBaseHandler mailHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(MAIL_MODULE_ID);
			Assertions.assertNotNull(mailHandler, "MailHandler 必须已注册");

			// 正例：在线发邮 -> 已读 -> 领奖 -> 独立表冷重载均零违背
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(mailUid)).build()).errorCode());
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(mailUid)).build()).errorCode());
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：globalMailId 为负数
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "globalMailId < 0",
					p -> p.getMailModule().setGlobalMailId(-1L),
					p -> p.getMailModule().setGlobalMailId(0L));

			// 反例 B：邮件主键与 Map 索引键不一致
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "mail.id != mapKey",
					p -> p.getMailModule().get(mailUid).setId(mailUid + 7L),
					p -> p.getMailModule().get(mailUid).setId(mailUid));

			// 反例 C：邮件主键 <= 0
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "mail.id <= 0",
					p -> p.getMailModule().get(mailUid).setId(0L),
					p -> p.getMailModule().get(mailUid).setId(mailUid));

			// 反例 D：跨玩家邮件串号
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "cross-player mail.playerId",
					p -> p.getMailModule().get(mailUid).setPlayerId(playerId + 999L),
					p -> p.getMailModule().get(mailUid).setPlayerId(playerId));

			// 反例 E：负时间戳
			int origCreateTime = ctx.callInMailbox(p -> p.getMailModule().get(mailUid).getCreateTime());
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "negative createTime",
					p -> p.getMailModule().get(mailUid).setCreateTime(-10),
					p -> p.getMailModule().get(mailUid).setCreateTime(origCreateTime));

			// 反例 F：已领取且有 receiveTime 却处于未读非法态
			verifyIllegalStateAtAllTriggers(ctx, spi, mailHandler, "received with receiveTime > 0 but see == false",
					p -> p.getMailModule().get(mailUid).setSee(false),
					p -> p.getMailModule().get(mailUid).setSee(true));
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（含独立分表冷重载 + 公告软删落盘对账） ====================

	@Test
	public void testMailTriStateClientViewEquivalenceAndNoticePersistence() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123012L, BASE_CLOCK_MILLIS)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			Mail explicitMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.diamond.ID, 120), new Goods(Asset.gold.ID, 500)), false);
			Mail configMail = sendConfigMailOnline(ctx, CONFIG_REWARD_MAIL_ID, false);
			Mail noticeMail = sendNoticeMailOnline(ctx, false);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<MailAndInventoryClientView> oracle = new ClientViewEquivalenceOracle<>(
					spi, MailQualityCageTest::foldMailAndInventoryView);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 步骤 1：单封已读
			ProtocolDispatchResult seeRes = oracle.dispatchAndVerify(
					PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(explicitMail.getId())).build());
			Assertions.assertEquals(0, seeRes.errorCode());
			Assertions.assertTrue(oracle.currentViewA().mails().get(explicitMail.getId()).see());

			// 步骤 2：单封领取附件 -> 校验货币入账 + 邮件已读已领 + 独立表冷重载全等
			ProtocolDispatchResult receiveRes = oracle.dispatchAndVerify(
					PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(explicitMail.getId())).build());
			Assertions.assertEquals(0, receiveRes.errorCode());
			Assertions.assertEquals(120L, oracle.currentViewA().inventory().assetCount(Asset.diamond.ID));
			Assertions.assertEquals(500L, oracle.currentViewA().inventory().assetCount(Asset.gold.ID));

			// 步骤 3：一键领取剩余可领配置表邮件（ID=18: 100元宝 + 2000金币）
			ProtocolDispatchResult batchReceiveRes = oracle.dispatchAndVerify(
					PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid("").build());
			Assertions.assertEquals(0, batchReceiveRes.errorCode());
			Assertions.assertEquals(220L, oracle.currentViewA().inventory().assetCount(Asset.diamond.ID));
			Assertions.assertEquals(2500L, oracle.currentViewA().inventory().assetCount(Asset.gold.ID));

			// 步骤 4：已读并删除公告邮件（Type=1）-> 必须落盘更新 isDeleted=true，冷重载后绝不得复活！
			ProtocolDispatchResult seeNoticeRes = oracle.dispatchAndVerify(
					PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(noticeMail.getId())).build());
			Assertions.assertEquals(0, seeNoticeRes.errorCode());

			ProtocolDispatchResult deleteNoticeRes = oracle.dispatchAndVerify(
					PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid(String.valueOf(noticeMail.getId())).build());
			Assertions.assertEquals(0, deleteNoticeRes.errorCode());
			Assertions.assertFalse(oracle.currentViewA().mails().containsKey(noticeMail.getId()),
					"删除公告邮件后 View A 不应再展示该公告邮件");

			// 步骤 5：删除已领取的普通邮件并核验三态全等
			ProtocolDispatchResult delExplicitRes = oracle.dispatchAndVerify(
					PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid(String.valueOf(explicitMail.getId())).build());
			Assertions.assertEquals(0, delExplicitRes.errorCode());
			TriStateComparisonReport<MailAndInventoryClientView> finalReport = oracle.verifyTriStateEquivalence();
			Assertions.assertTrue(finalReport.viewC().mails().containsKey(configMail.getId()));
			Assertions.assertFalse(finalReport.viewC().mails().containsKey(explicitMail.getId()));
			Assertions.assertFalse(finalReport.viewC().mails().containsKey(noticeMail.getId()),
					"独立表冷重载 View C 绝不得复活已软删除的公告邮件");

			// 反例校准 A：丢弃领取回包奖励 -> 检出 VIEW_A_VS_B_MISMATCH
			Mail extraMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.gold.ID, 333)), false);
			HostProtocolAndViewAdapter<MailAndInventoryClientView> stripRewardSpi = spi.withDispatchResultFilter(raw -> {
				if (raw.response() instanceof MailReceiveResponse_12000006) {
					return new ProtocolDispatchResult(raw.requestMsgId(), raw.errorCode(),
							MailReceiveResponse_12000006.getDefaultInstance(), raw.pushes());
				}
				return raw;
			});
			ClientViewEquivalenceOracle<MailAndInventoryClientView> stripOracle = new ClientViewEquivalenceOracle<>(
					stripRewardSpi, MailQualityCageTest::foldMailAndInventoryView);
			stripOracle.initializeFromRelogin(playerId);
			QualityInvariantError dropErr = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> stripOracle.dispatchAndVerify(
							PbProtocol.MailReceiveRequest_12000005,
							MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(extraMail.getId())).build()));
			Assertions.assertTrue(dropErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B));
			Assertions.assertFalse(dropErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C));

			// 反例校准 B：模拟冷重载丢失邮件分表数据 -> 检出 VIEW_B_VS_C_MISMATCH
			HostProtocolAndViewAdapter<MailAndInventoryClientView> lostColdSpi = spi.withPostColdReloadHook(
					reloaded -> reloaded.getMailModule().list().clear());
			ClientViewEquivalenceOracle<MailAndInventoryClientView> lostColdOracle = new ClientViewEquivalenceOracle<>(
					lostColdSpi, MailQualityCageTest::foldMailAndInventoryView);
			lostColdOracle.initializeFromRelogin(playerId);
			QualityInvariantError coldErr = Assertions.assertThrows(
					QualityInvariantError.class,
					lostColdOracle::verifyTriStateEquivalence);
			Assertions.assertTrue(coldErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C));
			Assertions.assertFalse(coldErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B));
		}
	}

	// ==================== 3. 红队 EXP-01 & EXP-04：非数字畸形 UID 防崩溃 + uid="-1" 批量删除约定校验 ====================

	@Test
	public void testLiveRedTeamExp01Exp04MalformedUidAndBatchSentinelContract() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123013L, BASE_CLOCK_MILLIS)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			Mail unreadRewardMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.diamond.ID, 500)), false);
			Mail readPlainMail = sendPlainMailOnline(ctx, false);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);

			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(readPlainMail.getId())).build()).errorCode());

			// 1. 非数字/超长溢出 UID 必须返回 request_parameter_error，禁止抛未捕获 NumberFormatException 或误修改状态
			List<String> malformedUids = List.of("abc", "12.3", "999999999999999999999999");
			for (String badUid : malformedUids) {
				ProtocolDispatchResult delRes = spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
						MailDeleteRequest_12000007.newBuilder().setUid(badUid).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), delRes.errorCode(),
						"MailDeleteRequest 非数字 uid=" + badUid + " 必须返回 request_parameter_error");
				Assertions.assertNotNull(ctx.callInMailbox(p -> p.getMailModule().get(readPlainMail.getId())));

				ProtocolDispatchResult recRes = spi.sendProtocol(playerId, PbProtocol.MailReceiveRequest_12000005,
						MailReceiveRequest_12000005.newBuilder().setUid(badUid).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), recRes.errorCode(),
						"MailReceiveRequest 非数字 uid=" + badUid + " 必须返回 request_parameter_error");
				Assertions.assertEquals(0L, getCurrencyCount(ctx, Asset.diamond.ID));

				ProtocolDispatchResult seeRes = spi.sendProtocol(playerId, PbProtocol.MailSeeRequest_12000003,
						MailSeeRequest_12000003.newBuilder().setUid(badUid).build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), seeRes.errorCode(),
						"MailSeeRequest 非数字 uid=" + badUid + " 必须返回 request_parameter_error");
				Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getMailModule().get(unreadRewardMail.getId()).getSee())));
			}

			// 2. 负 type 参数拒绝校验
			ProtocolDispatchResult negTypeRes = spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid("-1").setType(-1).build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), negTypeRes.errorCode(),
					"MailDeleteRequest 传入负数 type 必须返回 request_parameter_error");

			// 3. 保留 uid="-1" 批量删除协议设计约定：可删已读无附件邮件，同时绝不误删未读/未领附件邮件
			ProtocolDispatchResult batchDelRes = spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid("-1").build());
			Assertions.assertEquals(0, batchDelRes.errorCode(), "uid=\"-1\" 按批量删除约定应返回成功");
			Assertions.assertNull(ctx.callInMailbox(p -> p.getMailModule().get(readPlainMail.getId())),
					"uid=\"-1\" 批量删除应清理已读无附件邮件");
			Assertions.assertNotNull(ctx.callInMailbox(p -> p.getMailModule().get(unreadRewardMail.getId())),
					"uid=\"-1\" 批量删除不得删除未读/未领附件邮件");

			// 4. EXP-04：利用 ProtocolExploitFuzzer 全排列乱序轰炸非法邮件协议流
			ProtocolExploitFuzzer<MailAndInventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, null, () -> sampleMailLedger(ctx), true);
			List<ProtocolExploitFuzzer.ProtocolStep> badSteps = List.of(
					new ProtocolExploitFuzzer.ProtocolStep("badListFilter", PbProtocol.MailListRequest_12000001,
							MailListRequest_12000001.newBuilder().setFilterValue(99).build()),
					new ProtocolExploitFuzzer.ProtocolStep("badDeleteUid", PbProtocol.MailDeleteRequest_12000007,
							MailDeleteRequest_12000007.newBuilder().setUid("bad_del_uid").build()),
					new ProtocolExploitFuzzer.ProtocolStep("badReceiveUid", PbProtocol.MailReceiveRequest_12000005,
							MailReceiveRequest_12000005.newBuilder().setUid("not_a_number").build()));
			Assertions.assertTrue(
					fuzzer.attackStateMachineOutOfOrder(
							playerId, badSteps, null, 6,
							ExploitInvariantPredicate.noPositiveGainWhenAllRejected()).isEmpty(),
					"非法邮件协议乱序全排列不得触发异常或状态污染");
		}
	}

	// ==================== 4. 红队 EXP-07：已读未领附件防删除静默销毁 ====================

	@Test
	public void testLiveRedTeamExp07UnclaimedAttachmentDeleteProtection() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123014L, BASE_CLOCK_MILLIS)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			Mail rewardMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.diamond.ID, 888), new Goods(Asset.gold.ID, 1234)), false);
			Mail plainMail = sendPlainMailOnline(ctx, false);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);

			// 两封邮件均标为已读，但 rewardMail 尚未领取附件
			Assertions.assertEquals(0, spi.sendProtocol(playerId, PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid("").build()).errorCode());

			// 1. 单封删除已读未领附件邮件 -> 绝不得销毁该邮件
			spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid(String.valueOf(rewardMail.getId())).build());
			Assertions.assertNotNull(ctx.callInMailbox(p -> p.getMailModule().get(rewardMail.getId())),
					"单封删除绝不得销毁已读但未领取附件的邮件");

			// 2. 按类型批量删除 -> 绝不得销毁未领附件邮件
			spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setType(rewardMail.getType()).build());
			Assertions.assertNotNull(ctx.callInMailbox(p -> p.getMailModule().get(rewardMail.getId())),
					"按类型删除绝不得销毁未领取附件的邮件");

			// 3. 一键删除全部已读邮件 -> 应删掉无附件的 plainMail，同时完整保留未领附件的 rewardMail
			spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid("").build());
			Assertions.assertNull(ctx.callInMailbox(p -> p.getMailModule().get(plainMail.getId())),
					"无附件的已读邮件应允许被一键删除");
			Assertions.assertNotNull(ctx.callInMailbox(p -> p.getMailModule().get(rewardMail.getId())),
					"一键删除已读绝不得销毁尚未领取附件的邮件");

			// 4. 领取后资产完整到账，此时再次删除应成功且独立表同步清除
			ProtocolDispatchResult recRes = spi.sendProtocol(playerId, PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(rewardMail.getId())).build());
			Assertions.assertEquals(0, recRes.errorCode());
			Assertions.assertEquals(888L, getCurrencyCount(ctx, Asset.diamond.ID));
			Assertions.assertEquals(1234L, getCurrencyCount(ctx, Asset.gold.ID));

			spi.sendProtocol(playerId, PbProtocol.MailDeleteRequest_12000007,
					MailDeleteRequest_12000007.newBuilder().setUid(String.valueOf(rewardMail.getId())).build());
			Assertions.assertNull(ctx.callInMailbox(p -> p.getMailModule().get(rewardMail.getId())),
					"已领取附件的邮件应可正常删除");
			ctx.flushAndColdReload();
			Assertions.assertNull(ctx.callInMailbox(p -> p.getMailModule().get(rewardMail.getId())),
					"冷重载后已删除的邮件不得复活");
		}
	}

	// ==================== 5. 红队 EXP-06：虚拟时钟口径对齐、过期毫秒卡点与过期未读清理 ====================

	@Test
	public void testLiveRedTeamExp06VirtualClockAndExpiryBoundarySnipe() {
		long playerId = SANDBOX_BASE_ID + 5L;
		// 将虚拟时钟设定在比真实墙钟晚 60 天的位置，直接检验 Mail.valueOf / MailModule.see 是否绕过 DateUtil
		long shiftedBaseMillis = System.currentTimeMillis() + 60L * 24L * 60L * 60L * 1000L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123015L, shiftedBaseMillis)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			MailConfig config18 = MailManager.instance().get(CONFIG_REWARD_MAIL_ID);
			Assertions.assertTrue(config18.Expiration > 0, "MailConfig ID=18 应配置正数过期秒数");

			// 1. 偏移时钟下新发送的带有效期邮件必须按 DateUtil 记 createTime，不得瞬间过期
			Mail freshMail = sendConfigMailOnline(ctx, CONFIG_REWARD_MAIL_ID, false);
			int nowSec = ctx.callInMailbox(p -> DateUtil.currentTimeSeconds());
			Assertions.assertTrue(Math.abs(freshMail.getCreateTime() - nowSec) <= 2,
					"Mail.valueOf 必须使用 DateUtil 虚拟时钟记 createTime，期望约=" + nowSec + "，实际=" + freshMail.getCreateTime());
			Assertions.assertTrue(MailRewards.claimable(freshMail, nowSec),
					"虚拟时钟偏移下新发邮件必须可正常领取");

			// 2. 检验 MailModule.see 使用 DateUtil 记 seeTime
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);
			spi.sendProtocol(playerId, PbProtocol.MailSeeRequest_12000003,
					MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(freshMail.getId())).build());
			int recordedSeeTime = ctx.callInMailbox(p -> p.getMailModule().get(freshMail.getId()).getSeeTime());
			Assertions.assertTrue(Math.abs(recordedSeeTime - nowSec) <= 2,
					"MailModule.see 必须使用 DateUtil 虚拟时钟记 seeTime，期望约=" + nowSec + "，实际=" + recordedSeeTime);

			// 3. 精确边界卡点：推进至 expireTime 整秒仍可领取，另一封推进至 expireTime + 1 秒不可领取
			Mail exactBoundaryMail = sendConfigMailOnline(ctx, CONFIG_REWARD_MAIL_ID, false);
			Mail expiredUnreadMail = sendConfigMailOnline(ctx, CONFIG_REWARD_MAIL_ID, false);
			long exactExpireMillis = (long) exactBoundaryMail.getExpireTime() * 1000L;

			ctx.advanceClockTo(exactExpireMillis);
			ProtocolDispatchResult atDeadlineRes = spi.sendProtocol(playerId, PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(exactBoundaryMail.getId())).build());
			Assertions.assertEquals(0, atDeadlineRes.errorCode());
			Assertions.assertEquals(100L, getCurrencyCount(ctx, Asset.diamond.ID), "恰好在过期秒边界应成功领奖");

			// 推进至过期后 +2 秒，expiredUnreadMail 绝不得被领取，且冷重载 initFromDbAfter 必须真正清理掉该过期未读邮件
			ctx.advanceClockTo(exactExpireMillis + 2000L);
			ProtocolDispatchResult afterDeadlineRes = spi.sendProtocol(playerId, PbProtocol.MailReceiveRequest_12000005,
					MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(expiredUnreadMail.getId())).build());
			Assertions.assertEquals(0, afterDeadlineRes.errorCode());
			Assertions.assertEquals(100L, getCurrencyCount(ctx, Asset.diamond.ID), "过期后尝试领取绝不得发放任何奖励");
			Assertions.assertFalse(Boolean.TRUE.equals(ctx.callInMailbox(p -> p.getMailModule().get(expiredUnreadMail.getId()).getReceive())));

			// 触发冷重载（执行真实 initFromDb + initFromDbAfter），验证过期未读邮件被彻底清除（内存与独立表均清除）
			ctx.flushAndColdReload();
			Assertions.assertNull(ctx.callInMailbox(p -> p.getMailModule().get(expiredUnreadMail.getId())),
					"initFromDbAfter 必须能清理已过期的未读邮件，不得被玩家删除守卫卡死导致永久堆积");
		}
	}

	// ==================== 6. 红队 EXP-05 20 虚拟线程并发洪泛 + EXP-08 写后强制冷重载对账 ====================

	@Test
	public void testLiveRedTeamExp05Exp08ConcurrentFloodAndColdReloadReconcile() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, MAIL_MODULE_ID, 2026123016L, BASE_CLOCK_MILLIS)) {
			bindStandaloneMailStore(ctx, standaloneStore);

			Mail singleFloodMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.diamond.ID, 300)), false);
			Mail batchFloodMailA = sendRewardMailOnline(ctx, List.of(new Goods(Asset.gold.ID, 400)), false);
			Mail batchFloodMailB = sendRewardMailOnline(ctx, List.of(new Goods(Asset.gold.ID, 600)), false);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi = createMailViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<MailAndInventoryClientView> oracle = new ClientViewEquivalenceOracle<>(
					spi, MailQualityCageTest::foldMailAndInventoryView);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<MailAndInventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi, clockAdapter, oracle, () -> sampleMailLedger(ctx), true);

			// 1. EXP-05A：单封邮件 20 虚拟线程同帧并发领奖 -> 精确入账 300 元宝，0 双领
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.MailReceiveRequest_12000005,
							MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(singleFloodMail.getId())).build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD, "res:" + Asset.diamond.ID, 300L))
							.isEmpty(),
					"20 虚拟线程同帧并发领取单封邮件绝不得双领");
			Assertions.assertEquals(300L, getCurrencyCount(ctx, Asset.diamond.ID));

			// 2. EXP-05B：一键领取 20 虚拟线程同帧并发洪泛 -> 精确入账 400+600=1000 金币，0 双领
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.MailReceiveRequest_12000005,
							MailReceiveRequest_12000005.newBuilder().setUid("").build(),
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(
									ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD, "res:" + Asset.gold.ID, 1000L))
							.isEmpty(),
					"20 虚拟线程同帧并发一键领取绝不得双领");
			Assertions.assertEquals(1000L, getCurrencyCount(ctx, Asset.gold.ID));

			// 3. EXP-08：写后强制独立表冷重载与三态视图对账（覆测 See / Receive / Delete）
			Mail reconcileMail = sendRewardMailOnline(ctx, List.of(new Goods(Asset.diamond.ID, 50)), false);
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08MailSee", PbProtocol.MailSeeRequest_12000003,
							MailSeeRequest_12000003.newBuilder().setUid(String.valueOf(reconcileMail.getId())).build())
							.isEmpty());
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08MailReceive", PbProtocol.MailReceiveRequest_12000005,
							MailReceiveRequest_12000005.newBuilder().setUid(String.valueOf(reconcileMail.getId())).build())
							.isEmpty());
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId, "exp08MailDelete", PbProtocol.MailDeleteRequest_12000007,
							MailDeleteRequest_12000007.newBuilder().setUid(String.valueOf(reconcileMail.getId())).build())
							.isEmpty());
			Assertions.assertNotNull(batchFloodMailA);
			Assertions.assertNotNull(batchFloodMailB);
		}
	}

	// ==================== 7. Stateful PBT：邮件极简影子模型 + 六大内置恶魔动作 + 独立表冷重载 ====================

	@Test
	public void testMailStatefulPropertyBombardment() {
		MailStatefulRunner runner = new MailStatefulRunner(standaloneStore);
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(30)
				.stepRange(20, 30)
				.masterSeed(2026123017L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("邮件模块 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

		Assertions.assertTrue(report.getTrialsExecuted() >= 1);
		Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
		Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
		if (config.getExplicitTrialSeed() == null && config.getTries() >= 10) {
			Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_ADVANCE_MIDNIGHT) > 0);
			Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_ADVANCE_DAY5) > 0);
			Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_FLUSH_AND_COLD_RELOAD) > 0);
			Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_DISCONNECT_AND_RELOGIN) > 0);
			Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_REPLAY_LAST_PROTOCOL) > 0);
		}
	}

	// ==================== 影子模型与 Stateful PBT 运行器 ====================

	private static final class MailShadowEntry {
		private final long uid;
		private final long goldReward;
		private boolean see;
		private boolean receive;

		private MailShadowEntry(long uid, long goldReward) {
			this.uid = uid;
			this.goldReward = goldReward;
		}

		private boolean isClaimable() {
			return !receive && goldReward > 0L;
		}
	}

	private static final class MailShadowModel implements ShadowModel {
		private final Map<Long, MailShadowEntry> mails = new TreeMap<>();
		private long goldBalance;

		private void addMail(long uid, long goldReward) {
			mails.put(uid, new MailShadowEntry(uid, goldReward));
		}

		private List<Long> orderedUids() {
			return new ArrayList<>(mails.keySet());
		}

		private void seeSingle(long uid) {
			MailShadowEntry entry = mails.get(uid);
			if (entry != null) {
				entry.see = true;
			}
		}

		private void seeAll() {
			for (MailShadowEntry entry : mails.values()) {
				entry.see = true;
			}
		}

		private void receiveSingle(long uid) {
			MailShadowEntry entry = mails.get(uid);
			if (entry != null && entry.isClaimable()) {
				entry.see = true;
				entry.receive = true;
				goldBalance += entry.goldReward;
			}
		}

		private void receiveAll() {
			for (MailShadowEntry entry : mails.values()) {
				if (entry.isClaimable()) {
					entry.see = true;
					entry.receive = true;
					goldBalance += entry.goldReward;
				}
			}
		}

		private void deleteSingle(long uid) {
			MailShadowEntry entry = mails.get(uid);
			if (entry != null && entry.see && !entry.isClaimable()) {
				mails.remove(uid);
			}
		}

		private void deleteAll() {
			mails.values().removeIf(entry -> entry.see && !entry.isClaimable());
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("gold", goldBalance);
			snap.put("mailCount", mails.size());
			snap.put("unreadCount", (int) mails.values().stream().filter(m -> !m.see).count());
			snap.put("claimableCount", (int) mails.values().stream().filter(MailShadowEntry::isClaimable).count());
			return snap;
		}
	}

	private static final class MailStatefulRunner extends PlayerStatefulTestBase<MailShadowModel> {

		private final HostStandaloneTableSimStore store;

		private MailStatefulRunner(HostStandaloneTableSimStore store) {
			this.store = store;
		}

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return MAIL_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(MAIL_MODULE_ID, MailHandler::new);
			bindStandaloneMailStore(ctx, store);
			ctx.runInMailbox(player -> player.getCurrencyModule().resetForTest());
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 6L * 60L * 60L * 1000L);
		}

		@Override
		protected MailShadowModel createInitialModel(PlayerStatefulContext ctx) {
			return new MailShadowModel();
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(player -> {
				MailModule mm = player.getMailModule();
				int nowSec = DateUtil.currentTimeSeconds();
				int visible = 0;
				int unread = 0;
				int claimable = 0;
				for (Mail m : mm.list()) {
					if (m.getIsDeleted()) {
						continue;
					}
					visible++;
					if (!m.getSee()) {
						unread++;
					}
					if (MailRewards.claimable(m, nowSec)) {
						claimable++;
					}
				}
				Map<String, Object> snap = new LinkedHashMap<>();
				snap.put("gold", player.getCurrencyModule().getCount(Asset.gold.ID));
				snap.put("mailCount", visible);
				snap.put("unreadCount", unread);
				snap.put("claimableCount", claimable);
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, MailShadowModel> registry) {
			// 动作 1：发送带金币附件或纯文本邮件
			registry.registerBusiness("SendMail", 1.8, (rng, model) -> {
				boolean withReward = rng.nextInt(3) != 0;
				int gold = withReward ? (rng.nextInt(5) + 1) * 50 : 0;
				return new StatefulAction<>() {
					private long assignedUid;

					@Override public String name() { return "SendMail"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "SendMail(gold=" + gold + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						Mail mail = gold > 0
								? sendRewardMailOnline(ctx, List.of(new Goods(Asset.gold.ID, gold)), false)
								: sendPlainMailOnline(ctx, false);
						assignedUid = mail.getId();
						return ActionOutcome.ok("uid=" + assignedUid);
					}

					@Override
					public void applyToModelAndVerifyOutcome(MailShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertTrue(sutOutcome.isSuccess());
						m.addMail(assignedUid, gold);
					}
				};
			});

			// 动作 2：查看邮件（单封/一键已读/非法 UID）
			registry.registerBusiness("SeeMail", 1.5, (rng, model) -> {
				List<Long> uids = model.orderedUids();
				int mode = rng.nextInt(4);
				boolean badUid = mode == 3;
				boolean batch = mode == 2 || uids.isEmpty();
				int pickIdx = uids.isEmpty() ? 0 : rng.nextInt(uids.size());
				long targetUid = (!badUid && !batch) ? uids.get(pickIdx) : 0L;
				return new StatefulAction<>() {
					@Override public String name() { return "SeeMail"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() {
						return badUid ? "SeeMail(badUid=bad_see)" : (batch ? "SeeMail(batch)" : "SeeMail(uid=" + targetUid + ")");
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						String uidStr = badUid ? "bad_see" : (batch ? "" : String.valueOf(targetUid));
						return ctx.invokeProto(PbProtocol.MailSeeRequest_12000003, Map.of("uid", uidStr));
					}

					@Override
					public void applyToModelAndVerifyOutcome(MailShadowModel m, ActionOutcome sutOutcome) {
						if (badUid) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						if (!batch && !m.mails.containsKey(targetUid)) {
							Assertions.assertEquals(ErrorMsgEnum.player_data_not_found.getId(), sutOutcome.getErrorCode());
							return;
						}
						Assertions.assertTrue(sutOutcome.isSuccess());
						if (batch) {
							m.seeAll();
						} else {
							m.seeSingle(targetUid);
						}
					}
				};
			});

			// 动作 3：领取邮件（单封/一键领取/非法 UID）
			registry.registerBusiness("ReceiveMail", 1.8, (rng, model) -> {
				List<Long> uids = model.orderedUids();
				int mode = rng.nextInt(4);
				boolean badUid = mode == 3;
				boolean batch = mode == 2 || uids.isEmpty();
				int pickIdx = uids.isEmpty() ? 0 : rng.nextInt(uids.size());
				long targetUid = (!badUid && !batch) ? uids.get(pickIdx) : 0L;
				return new StatefulAction<>() {
					@Override public String name() { return "ReceiveMail"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() {
						return badUid ? "ReceiveMail(badUid=bad)" : (batch ? "ReceiveMail(batch)" : "ReceiveMail(uid=" + targetUid + ")");
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						String uidStr = badUid ? "bad_uid" : (batch ? "" : String.valueOf(targetUid));
						return ctx.invokeProto(PbProtocol.MailReceiveRequest_12000005, Map.of("uid", uidStr));
					}

					@Override
					public void applyToModelAndVerifyOutcome(MailShadowModel m, ActionOutcome sutOutcome) {
						if (badUid) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						Assertions.assertTrue(sutOutcome.isSuccess());
						if (batch) {
							m.receiveAll();
						} else {
							m.receiveSingle(targetUid);
						}
					}
				};
			});

			// 动作 4：删除邮件（单封/一键删除/负 UID）
			registry.registerBusiness("DeleteMail", 1.5, (rng, model) -> {
				List<Long> uids = model.orderedUids();
				int mode = rng.nextInt(4);
				boolean badUid = mode == 3;
				boolean batch = mode == 2 || uids.isEmpty();
				int pickIdx = uids.isEmpty() ? 0 : rng.nextInt(uids.size());
				long targetUid = (!badUid && !batch) ? uids.get(pickIdx) : 0L;
				return new StatefulAction<>() {
					@Override public String name() { return "DeleteMail"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() {
						return badUid ? "DeleteMail(badUid=bad_del)" : (batch ? "DeleteMail(all,-1)" : "DeleteMail(uid=" + targetUid + ")");
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						String uidStr = badUid ? "bad_del" : (batch ? "-1" : String.valueOf(targetUid));
						return ctx.invokeProto(PbProtocol.MailDeleteRequest_12000007, Map.of("uid", uidStr, "type", 0));
					}

					@Override
					public void applyToModelAndVerifyOutcome(MailShadowModel m, ActionOutcome sutOutcome) {
						if (badUid) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						Assertions.assertTrue(sutOutcome.isSuccess());
						if (batch) {
							m.deleteAll();
						} else {
							m.deleteSingle(targetUid);
						}
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, MailShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-MAIL-01", "邮件与货币模块内生不变量恒成立", (ctx, model) -> {
				ctx.runInMailbox(player -> {
					player.getMailModule().checkModuleInvariants();
					player.getCurrencyModule().checkModuleInvariants();
				});
			}));
			invariants.add(ShadowInvariant.of("INV-MAIL-02", "邮件内存视图与独立分表已持久化行数保持一致", (ctx, model) -> {
				int dbRows = store.rowCount(MailMapper.class, ctx.getPlayerId());
				int memRows = ctx.callInMailbox(p -> p.getMailModule().list().size());
				Assertions.assertEquals(memRows, dbRows, "非公告邮件的内存数量应与独立表仿真库行数严格一致");
			}));
		}
	}

	// ==================== 三态客户端视图数据结构与折叠器 ====================

	public record MailViewRow(long uid, int mailId, int type, boolean see, boolean receive, int attachmentCount) {
	}

	public record MailAndInventoryClientView(
			InventoryClientView inventory,
			Map<Long, MailViewRow> mails) {
		public MailAndInventoryClientView {
			Objects.requireNonNull(inventory, "inventory 不允许为 null");
			mails = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(mails, "mails 不允许为 null")));
		}
	}

	private static HostProtocolAndViewAdapter<MailAndInventoryClientView> createMailViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, spi) -> extractMailAndInventoryView(allInfo, spi, ctx.getPlayerId()));
	}

	private static MailAndInventoryClientView extractMailAndInventoryView(
			cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo allInfo,
			ProtocolAndViewSpi<MailAndInventoryClientView> spi,
			long playerId) {
		InventoryClientView inventory = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		ProtocolDispatchResult listRes = spi.sendProtocol(
				playerId, PbProtocol.MailListRequest_12000001, MailListRequest_12000001.getDefaultInstance());
		Assertions.assertEquals(0, listRes.errorCode(), "采集权威邮件列表视图失败");
		MailListResponse_12000002 resp = (MailListResponse_12000002) listRes.response();
		TreeMap<Long, MailViewRow> rows = new TreeMap<>();
		for (MailInfo info : resp.getMailsList()) {
			long uid = Long.parseLong(info.getUid());
			rows.put(uid, new MailViewRow(
					uid, info.getId(), info.getType(), info.getSee(), info.getReceive(), info.getAttachmentsCount()));
		}
		return new MailAndInventoryClientView(inventory, rows);
	}

	private static MailAndInventoryClientView foldMailAndInventoryView(
			MailAndInventoryClientView current,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		List<RewardInfo> responseRewards = List.of();
		if (result.response() instanceof MailReceiveResponse_12000006 receiveResp) {
			responseRewards = receiveResp.getRewardsList();
		}
		InventoryClientView nextInv = HostInventoryViewHelper.foldDispatchResult(
				current.inventory(), result, responseRewards);

		TreeMap<Long, MailViewRow> nextMails = new TreeMap<>(current.mails());
		for (Message push : result.pushes()) {
			if (push instanceof MailNewPush_12010001 newPush && newPush.hasMail()) {
				MailInfo info = newPush.getMail();
				long uid = Long.parseLong(info.getUid());
				nextMails.put(uid, new MailViewRow(
						uid, info.getId(), info.getType(), info.getSee(), info.getReceive(), info.getAttachmentsCount()));
			}
		}

		if (result.errorCode() == 0) {
			if (msgId == PbProtocol.MailSeeRequest_12000003 && request instanceof MailSeeRequest_12000003 seeReq) {
				long uid = seeReq.getUid().isEmpty() ? 0L : Long.parseLong(seeReq.getUid());
				if (uid > 0L) {
					MailViewRow row = nextMails.get(uid);
					if (row != null) {
						nextMails.put(uid, new MailViewRow(row.uid(), row.mailId(), row.type(), true, row.receive(), row.attachmentCount()));
					}
				} else {
					for (Map.Entry<Long, MailViewRow> e : new ArrayList<>(nextMails.entrySet())) {
						MailViewRow row = e.getValue();
						nextMails.put(e.getKey(), new MailViewRow(row.uid(), row.mailId(), row.type(), true, row.receive(), row.attachmentCount()));
					}
				}
			} else if (msgId == PbProtocol.MailReceiveRequest_12000005 && request instanceof MailReceiveRequest_12000005 recReq) {
				long uid = recReq.getUid().isEmpty() ? 0L : Long.parseLong(recReq.getUid());
				if (uid > 0L) {
					MailViewRow row = nextMails.get(uid);
					if (row != null && !responseRewards.isEmpty()) {
						nextMails.put(uid, new MailViewRow(row.uid(), row.mailId(), row.type(), true, true, row.attachmentCount()));
					}
				} else if (!responseRewards.isEmpty()) {
					for (Map.Entry<Long, MailViewRow> e : new ArrayList<>(nextMails.entrySet())) {
						MailViewRow row = e.getValue();
						if (!row.receive() && row.type() != 1 && (row.attachmentCount() > 0 || row.mailId() == CONFIG_REWARD_MAIL_ID)) {
							nextMails.put(e.getKey(), new MailViewRow(row.uid(), row.mailId(), row.type(), true, true, row.attachmentCount()));
						}
					}
				}
			} else if (msgId == PbProtocol.MailDeleteRequest_12000007 && request instanceof MailDeleteRequest_12000007 delReq) {
				long uid = delReq.getUid().isEmpty() ? 0L : Long.parseLong(delReq.getUid());
				if (uid > 0L) {
					MailViewRow row = nextMails.get(uid);
					if (row != null && canDeleteInView(row)) {
						nextMails.remove(uid);
					}
				} else if (delReq.getType() > 0) {
					int targetType = delReq.getType();
					nextMails.values().removeIf(row -> row.type() == targetType && canDeleteInView(row));
				} else {
					nextMails.values().removeIf(MailQualityCageTest::canDeleteInView);
				}
			}
		}
		return new MailAndInventoryClientView(nextInv, nextMails);
	}

	private static boolean canDeleteInView(MailViewRow row) {
		if (!row.see()) {
			return false;
		}
		boolean hasUnclaimed = !row.receive() && row.type() != 1
				&& (row.attachmentCount() > 0 || row.mailId() == CONFIG_REWARD_MAIL_ID);
		return !hasUnclaimed;
	}

	// ==================== 通用夹具方法 ====================

	private static void bindStandaloneMailStore(PlayerStatefulContext ctx, HostStandaloneTableSimStore store) {
		store.clearPlayerRows(MailMapper.class, ctx.getPlayerId());
		ctx.registerStrictTargetModule(MailModule.class);
		ctx.registerStandaloneTableRehydrator(
				MailModule.class,
				() -> store.loadRows(MailMapper.class, ctx.getPlayerId(), Mail.class));
		ctx.runInMailbox(player -> player.getMailModule().resetForTest());
	}

	private static Mail sendRewardMailOnline(PlayerStatefulContext ctx, List<Goods> attachments, boolean notify) {
		return ctx.callInMailbox(player -> {
			Mail mail = Mail.valueOf(player.getPlayerId(), 0, null, "系统", "奖励邮件", "请查收附件", 2, attachments);
			player.getMailModule().sendOnline(mail, notify);
			return mail;
		});
	}

	private static Mail sendPlainMailOnline(PlayerStatefulContext ctx, boolean notify) {
		return ctx.callInMailbox(player -> {
			Mail mail = Mail.valueOf(player.getPlayerId(), 0, null, "系统", "通知邮件", "纯文本内容", 2, null);
			player.getMailModule().sendOnline(mail, notify);
			return mail;
		});
	}

	private static Mail sendConfigMailOnline(PlayerStatefulContext ctx, int mailConfigId, boolean notify) {
		return ctx.callInMailbox(player -> {
			Mail mail = Mail.valueOfMailId(player.getPlayerId(), mailConfigId);
			player.getMailModule().sendOnline(mail, notify);
			return mail;
		});
	}

	private static Mail sendNoticeMailOnline(PlayerStatefulContext ctx, boolean notify) {
		return ctx.callInMailbox(player -> {
			int noticeMailId = MailHelper.getNoticeMailId();
			Mail mail;
			if (noticeMailId > 0) {
				mail = Mail.valueOfMailId(player.getPlayerId(), noticeMailId);
			} else {
				mail = Mail.valueOf(player.getPlayerId(), 0, null, "系统公告", "更新公告", "维护公告正文", 1, null);
			}
			// 强制标记公告类型，确保覆盖 MailModule#notice 软删除分支
			mail.setType((byte) 1);
			player.getMailModule().sendOnline(mail, notify);
			if (noticeMailId <= 0) {
				// 当正式配表无 Type=1 公告模板时，通过反射挂载 notice 引用仅用于校准软删除分支
				try {
					var noticeField = MailModule.class.getDeclaredField("notice");
					noticeField.setAccessible(true);
					noticeField.set(player.getMailModule(), mail);
				} catch (Exception e) {
					throw new IllegalStateException("初始化测试公告引用失败", e);
				}
			}
			return mail;
		});
	}

	private static ExploitLedgerSnapshot sampleMailLedger(PlayerStatefulContext ctx) {
		return ctx.callInMailbox(player -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.gold.ID, player.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.diamond.ID, player.getCurrencyModule().getCount(Asset.diamond.ID));
			balances.put("mail:visible", (long) player.getMailModule().legacyList().size());
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static long getCurrencyCount(PlayerStatefulContext ctx, int assetId) {
		return ctx.callInMailbox(player -> player.getCurrencyModule().getCount(assetId));
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			HostProtocolAndViewAdapter<MailAndInventoryClientView> spi,
			GameBaseHandler handler,
			String caseLabel,
			java.util.function.Consumer<Player> corruptor,
			java.util.function.Consumer<Player> restorer) {
		long playerId = ctx.getPlayerId();
		ctx.runInMailbox(corruptor);
		try {
			ArchitectureInvariantError spiErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> spi.assertEntityInvariants(playerId),
					"[" + caseLabel + "] SPI 触发点必须抛出 MODULE_INVARIANT_VIOLATION");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, spiErr.getInvariantCode());

			ctx.runInMailbox(player -> {
				IProtocol<?> proto = new ProtobufProtocol(
						PbProtocol.MailReceiveRequest_12000005, MailReceiveRequest_12000005.getDefaultInstance(), 1);
				RequestInvariantAuditor.RequestAuditSession session =
						RequestInvariantAuditor.beginRequest(handler, player, proto);
				RequestInvariantAuditor.markInvokerEntered(true);
				ArchitectureInvariantError reqErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(session, null),
						"[" + caseLabel + "] 请求审计收尾必须抛出 MODULE_INVARIANT_VIOLATION");
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, reqErr.getInvariantCode());
			});

			ArchitectureInvariantError snapErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> PlayerDataSnapshotTestBridge.capture(ctx.getPlayer()),
					"[" + caseLabel + "] 快照捕获触发点必须抛出 MODULE_INVARIANT_VIOLATION");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, snapErr.getInvariantCode());
		} finally {
			ctx.runInMailbox(restorer);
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
