package cn.game.games.net.game.module.item;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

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
import cn.game.games.cache.entity.Item;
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
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.GameConstants;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ItemMsg.ItemSellRequest_0b000007;
import cn.game.protocol.protobuf.ItemMsg.ItemSellResponse_0b000008;
import cn.game.protocol.protobuf.ItemMsg.ItemUseInfo;
import cn.game.protocol.protobuf.ItemMsg.ItemUseRequest_0b000003;
import cn.game.protocol.protobuf.ItemMsg.ItemUseResponse_0b000004;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.GoodsUpdatePush_55003501;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.exploit.ExploitInvariantPredicate;
import io.agentsop.zerobug.exploit.ExploitLedgerSnapshot;
import io.agentsop.zerobug.exploit.ProtocolExploitFuzzer;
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
 * 道具与货币背包模块（0x0b / {@link ItemModule} / {@link CurrencyModule} / {@link ItemHandler}）
 * 零缺陷质量铁笼全维度验收与黑帽红队实弹回归套件。
 * <p>
 * 完整串联 {@code io.agentsop:zero-bug-game-kit} 与本服薄适配层：
 * <ol>
 *   <li>{@link CurrencyModule#checkModuleInvariants()} 与 {@link ItemModule#checkModuleInvariants()} 三大触发点正反例校准；</li>
 *   <li>{@link ClientViewEquivalenceOracle} 三态视图全等预言机（增量折叠 View A == 内存重登 View B == CBOR 冷重载 View C）；</li>
 *   <li>{@link ProtocolExploitFuzzer} 黑帽红队实弹体检（EXP-01 溢出与非法数量、EXP-02 批量重复键折叠、
 *       EXP-03 跨表/货币串表与不可分解/不可使用道具防静默销毁、EXP-04 越界参数与乱序异常、
 *       EXP-05 20 虚拟线程并发洪泛、EXP-06 跨 00:00/05:00 毫秒卡点、EXP-08 写后强制冷重载对账）；</li>
 *   <li>{@link PlayerStatefulTestBase} 极简影子模型 + 六大内置恶魔动作长序列状态机轰炸。</li>
 * </ol>
 */
@Isolated
public class ItemCurrencyQualityCageTest {

	private static final Logger log = LoggerFactory.getLogger(ItemCurrencyQualityCageTest.class);

	private static final int ITEM_MODULE_ID = 0x0b;
	/** 道具/货币质量铁笼专用隔离沙盒玩家基址 */
	private static final long SANDBOX_BASE_ID = 900_000_081_000L;
	/** 确定性基准日 00:00:00.000 毫秒时间戳 */
	private static final long BASE_DAY_START_MILLIS = LocalDateTime.of(2026, 8, 1, 0, 0, 0)
			.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	/** 确定性基准上午 10:00:00.100 毫秒时间戳 */
	private static final long BASE_CLOCK_MILLIS = BASE_DAY_START_MILLIS + 10L * 60L * 60L * 1000L + 100L;
	/** 合成的非配置表幽灵 ID（既不在 Asset 也不在 ItemManager 中） */
	private static final int PHANTOM_CONFIG_ID = 999_999;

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
		InProcessAcceptanceKit.ensureHandlerRegistered(ITEM_MODULE_ID, ItemHandler::new);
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("item cage teardown cleanup"));
				} catch (Throwable cleanupErr) {
					log.warn("道具/货币铁笼 tearDown 清理残留审计会话异常", cleanupErr);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	// ==================== 1. CurrencyModule & ItemModule 内生不变量三大触发点正反例校准 ====================

	@Test
	public void testItemAndCurrencyModuleInvariantsCalibration() {
		long playerId = SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123001L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig sellable = requireDecomposableItem(0);

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);
			GameBaseHandler itemHandler = (GameBaseHandler) DispatcherImpl.getModuleHandlers().get(ITEM_MODULE_ID);
			Assertions.assertNotNull(itemHandler, "ItemHandler 必须已注册");

			// 正例：合法增减货币与道具、跨自然日重置、冷重载均零违背
			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, Asset.gold.ID, 500, OpType.GM, false);
				PlayerHelper.addResources(player, Asset.dailyIntegral.ID, 30, OpType.GM, false);
				PlayerHelper.addResources(player, sellable.ID, 2, OpType.GM, false);
			});
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			ctx.advanceAcrossMidnight(true);
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));
			ctx.flushAndColdReload();
			Assertions.assertDoesNotThrow(() -> spi.assertEntityInvariants(playerId));

			// 反例 A：CurrencyModule 负余额
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "CurrencyModule 负余额",
					p -> p.getCurrencyModule().getCurrencyMap().setValue(Asset.gold.ID, -1L),
					p -> p.getCurrencyModule().getCurrencyMap().setValue(Asset.gold.ID, 500L));

			// 反例 B：CurrencyModule 混入非 Asset 配置表 ID
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "CurrencyModule 混入非法配置 ID",
					p -> p.getCurrencyModule().getCurrencyMap().setValue(PHANTOM_CONFIG_ID, 10L),
					p -> p.getCurrencyModule().getCurrencyMap().removeValue(PHANTOM_CONFIG_ID));

			// 反例 C：ItemModule 归零僵尸条目（count == 0 未移除）
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule 归零僵尸条目",
					p -> p.getItemModule().get(sellable.ID).setCount(0L),
					p -> p.getItemModule().get(sellable.ID).setCount(2L));

			// 反例 D：ItemModule 负数量条目
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule 负数量条目",
					p -> p.getItemModule().get(sellable.ID).setCount(-5L),
					p -> p.getItemModule().get(sellable.ID).setCount(2L));

			// 反例 E：ItemModule 超出 int32 上限（客户端 ItemInfo 强转截断风险）
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule 超出 int32 上限",
					p -> p.getItemModule().get(sellable.ID).setCount((long) Integer.MAX_VALUE + 1L),
					p -> p.getItemModule().get(sellable.ID).setCount(2L));

			// 反例 F：ItemModule Map 键与实体 configId 不一致
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule Map 键与 configId 不一致",
					p -> p.getItemModule().get(sellable.ID).setConfigId(sellable.ID + 1),
					p -> p.getItemModule().get(sellable.ID).setConfigId(sellable.ID));

			// 反例 G：ItemModule 跨玩家串号（item.playerId != owner）
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule 跨玩家串号",
					p -> p.getItemModule().get(sellable.ID).setPlayerId(playerId + 999L),
					p -> p.getItemModule().get(sellable.ID).setPlayerId(playerId));

			// 反例 H：ItemModule 混入非 ItemConfig 配置表幽灵 ID
			Item phantomItem = new Item();
			phantomItem.setConfigId(PHANTOM_CONFIG_ID);
			phantomItem.setPlayerId(playerId);
			phantomItem.setCount(1L);
			verifyIllegalStateAtAllTriggers(ctx, spi, itemHandler, "ItemModule 混入非 ItemConfig 幽灵 ID",
					p -> p.getItemModule().getId_items().put(PHANTOM_CONFIG_ID, phantomItem),
					p -> p.getItemModule().getId_items().remove(PHANTOM_CONFIG_ID));
		}
	}

	// ==================== 2. 三态客户端视图全等预言机（View A == View B == View C） ====================

	@Test
	public void testItemAndCurrencyTriStateClientViewEquivalence() {
		long playerId = SANDBOX_BASE_ID + 2L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123002L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig chooseBox = requireHeroChooseItem();
			ItemConfig shouCaoKa = requireShouCaoKaItem();
			ItemConfig sellItemA = requireDecomposableItem(0);
			ItemConfig sellItemB = requireDecomposableItem(1);

			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, Asset.gold.ID, 1_000, OpType.GM, false);
				PlayerHelper.addResources(player, Asset.dailyIntegral.ID, 60, OpType.GM, false);
				PlayerHelper.addResources(player, Asset.DailyPoint.ID, 40, OpType.GM, false);
				PlayerHelper.addResources(player, chooseBox.ID, 4, OpType.GM, false);
				PlayerHelper.addResources(player, shouCaoKa.ID, 2, OpType.GM, false);
				PlayerHelper.addResources(player, sellItemA.ID, 5, OpType.GM, false);
				PlayerHelper.addResources(player, sellItemB.ID, 3, OpType.GM, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<InventoryClientView> oracle = new ClientViewEquivalenceOracle<>(
					spi, ItemCurrencyQualityCageTest::foldInventoryView);

			oracle.initializeFromRelogin(playerId);
			oracle.verifyTriStateEquivalence();

			// 步骤 1：使用任选宝箱（选择不同 param 档位）
			ItemUseRequest_0b000003 useBoxReq = ItemUseRequest_0b000003.newBuilder()
					.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(2).setParam(0).build())
					.addItemUse(ItemUseInfo.newBuilder()
							.setId(chooseBox.ID).setCount(1).setParam(chooseBox.Para1.length > 1 ? 1 : 0).build())
					.build();
			ProtocolDispatchResult useBoxRes = oracle.dispatchAndVerify(PbProtocol.ItemUseRequest_0b000003, useBoxReq);
			Assertions.assertEquals(0, useBoxRes.errorCode(), "使用任选宝箱应返回成功");

			// 步骤 2：使用手操卡（ItemType=13）
			ItemUseRequest_0b000003 useCardReq = ItemUseRequest_0b000003.newBuilder()
					.addItemUse(ItemUseInfo.newBuilder().setId(shouCaoKa.ID).setCount(1).setParam(0).build())
					.build();
			ProtocolDispatchResult useCardRes = oracle.dispatchAndVerify(PbProtocol.ItemUseRequest_0b000003, useCardReq);
			Assertions.assertEquals(0, useCardRes.errorCode(), "使用手操卡应返回成功");

			// 步骤 3：批量出售分解多个道具（其中 sellItemB 售罄归零并从背包移除）
			ItemSellRequest_0b000007 sellReq = ItemSellRequest_0b000007.newBuilder()
					.addId(sellItemA.ID).addCount(2)
					.addId(sellItemB.ID).addCount(3)
					.build();
			ProtocolDispatchResult sellRes = oracle.dispatchAndVerify(PbProtocol.ItemSellRequest_0b000007, sellReq);
			Assertions.assertEquals(0, sellRes.errorCode(), "批量出售可分解道具应返回成功");
			Assertions.assertEquals(0L, oracle.currentViewA().itemCount(sellItemB.ID),
					"全部售出的道具应从客户端视图清除");

			// 步骤 4：跨自然日触发 NewDay，验证日切清零货币与永久货币/道具三态视图全等
			ctx.advanceAcrossMidnight(true);
			oracle.applyExternalViewUpdate(prev -> HostInventoryViewHelper.applyAssetOverrides(
					prev, Map.of(
							Asset.dailyIntegral.ID, 0L,
							Asset.DailyPoint.ID, 0L,
							Asset.GuildBargain.ID, 1L,
							Asset.GuildQuestPoint.ID, 0L)));
			TriStateComparisonReport<InventoryClientView> postNewDayReport = oracle.verifyTriStateEquivalence();
			Assertions.assertEquals(0L, postNewDayReport.viewA().assetCount(Asset.dailyIntegral.ID));
			Assertions.assertEquals(1_000L, postNewDayReport.viewA().assetCount(Asset.gold.ID));

			// 反例校准 A：丢弃 GoodsUpdatePush_55003501 必须精准报 VIEW_A_VS_B_MISMATCH
			HostProtocolAndViewAdapter<InventoryClientView> droppingSpi = spi.withDispatchResultFilter(raw -> {
				List<Message> kept = new ArrayList<>();
				for (Message push : raw.pushes()) {
					if (!(push instanceof GoodsUpdatePush_55003501)) {
						kept.add(push);
					}
				}
				return new ProtocolDispatchResult(raw.requestMsgId(), raw.errorCode(), raw.response(), kept);
			});
			ClientViewEquivalenceOracle<InventoryClientView> droppingOracle = new ClientViewEquivalenceOracle<>(
					droppingSpi, ItemCurrencyQualityCageTest::foldInventoryView);
			droppingOracle.initializeFromRelogin(playerId);
			QualityInvariantError dropErr = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> droppingOracle.dispatchAndVerify(
							PbProtocol.ItemSellRequest_0b000007,
							ItemSellRequest_0b000007.newBuilder().addId(sellItemA.ID).addCount(1).build()),
					"丢弃扣道具 GoodsUpdatePush 后必须检出三态视图不一致");
			Assertions.assertTrue(dropErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B));
			Assertions.assertFalse(dropErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C));

			// 反例校准 B：冷重载新实例丢失 ItemModule 道具必须精准报 VIEW_B_VS_C_MISMATCH
			HostProtocolAndViewAdapter<InventoryClientView> lostColdSpi = spi.withPostColdReloadHook(
					reloaded -> reloaded.getItemModule().getId_items().clear());
			ClientViewEquivalenceOracle<InventoryClientView> lostColdOracle = new ClientViewEquivalenceOracle<>(
					lostColdSpi, ItemCurrencyQualityCageTest::foldInventoryView);
			lostColdOracle.initializeFromRelogin(playerId);
			QualityInvariantError coldErr = Assertions.assertThrows(
					QualityInvariantError.class,
					lostColdOracle::verifyTriStateEquivalence,
					"冷重载丢失道具状态必须检出 VIEW_B_VS_C_MISMATCH");
			Assertions.assertTrue(coldErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_B_VS_C));
			Assertions.assertFalse(coldErr.getContextSummary().contains(ClientViewEquivalenceOracle.MISMATCH_A_VS_B));
		}
	}

	// ==================== 3. 红队 EXP-01：整数乘法溢出、0 数量与超限数量防资产销毁 ====================

	@Test
	public void testLiveRedTeamExp01IntegerOverflowAndInvalidCount() {
		long playerId = SANDBOX_BASE_ID + 3L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123003L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig chooseBox = requireHeroChooseItem();
			ItemConfig sellItem = requireDecomposableItem(0);
			int overMaxCount = GameConstants.REQUEST_COUNT_MAX + 5;

			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, chooseBox.ID, overMaxCount, OpType.GM, false);
				PlayerHelper.addResources(player, sellItem.ID, overMaxCount, OpType.GM, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);

			int boxRewardId = chooseBox.Para1[0][0];
			int boxRewardUnit = chooseBox.Para1[0][1];
			int sellRewardId = sellItem.Decompose[0];
			int sellRewardUnit = sellItem.Decompose[1];

			ProtocolExploitFuzzer<InventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi,
					clockAdapter,
					null,
					() -> sampleLedger(ctx, chooseBox.ID, boxRewardId, sellItem.ID, sellRewardId),
					true);

			// 1. EXP-01 自动溢出矩阵攻击 ItemUseRequest.itemUse.count（含 0 / -1 / MIN / MAX / 乘法溢出点）
			ItemUseRequest_0b000003 useTemplate = ItemUseRequest_0b000003.newBuilder()
					.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(0).build())
					.build();
			Assertions.assertTrue(
					fuzzer.attackIntegerOverflow(
							playerId,
							PbProtocol.ItemUseRequest_0b000003,
							useTemplate,
							"itemUse.count",
							Math.max(2L, boxRewardUnit),
							ExploitInvariantPredicate.mustRejectWithoutStateChange()).isEmpty(),
					"ItemUseRequest 必须拒绝 0/负数/溢出数量且零账本变化");

			// 2. EXP-01 自动溢出矩阵攻击 ItemSellRequest.count（含 0 / -1 / MIN / MAX / 乘法溢出点）
			ItemSellRequest_0b000007 sellTemplate = ItemSellRequest_0b000007.newBuilder()
					.addId(sellItem.ID)
					.addCount(1)
					.build();
			Assertions.assertTrue(
					fuzzer.attackIntegerOverflow(
							playerId,
							PbProtocol.ItemSellRequest_0b000007,
							sellTemplate,
							"count",
							Math.max(2L, sellRewardUnit),
							ExploitInvariantPredicate.mustRejectWithoutStateChange()).isEmpty(),
					"ItemSellRequest 必须拒绝 0/负数/溢出数量且零账本变化");

			// 3. 定向 PoC：玩家持有 > REQUEST_COUNT_MAX（1005 个）时发送超限 count=1001，严禁先扣道具后报错销毁资产
			long sellCountBefore = getResourceCount(ctx, sellItem.ID);
			long sellRewardBefore = getResourceCount(ctx, sellRewardId);
			ProtocolDispatchResult overLimitSell = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder()
							.addId(sellItem.ID)
							.addCount(GameConstants.REQUEST_COUNT_MAX + 1)
							.build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), overLimitSell.errorCode(),
					"超过 REQUEST_COUNT_MAX 的出售请求必须返回 request_parameter_error");
			Assertions.assertEquals(sellCountBefore, getResourceCount(ctx, sellItem.ID),
					"超限出售被拒绝后不得扣除任何道具（防先扣后校销毁资产）");
			Assertions.assertEquals(sellRewardBefore, getResourceCount(ctx, sellRewardId),
					"超限出售被拒绝后不得发放任何分解奖励");
		}
	}

	// ==================== 4. 红队 EXP-02：批量数组重复键折叠防半提交/静默销毁 ====================

	@Test
	public void testLiveRedTeamExp02DuplicateArrayFolding() {
		long playerId = SANDBOX_BASE_ID + 4L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123004L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig chooseBox = requireHeroChooseItem();
			ItemConfig sellItem = requireDecomposableItem(0);
			int boxRewardId = chooseBox.Para1[0][0];
			int sellRewardId = sellItem.Decompose[0];

			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, chooseBox.ID, 1, OpType.GM, false);
				PlayerHelper.addResources(player, sellItem.ID, 1, OpType.GM, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);
			ProtocolExploitFuzzer<InventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi,
					clockAdapter,
					null,
					() -> sampleLedger(ctx, chooseBox.ID, boxRewardId, sellItem.ID, sellRewardId),
					true);

			// 1. 仅持有 1 个任选宝箱，发送重复条目 [box*1, box*1, box*1]：必须整体原子拒绝且零扣减零发奖
			ItemUseRequest_0b000003 boxTemplate = ItemUseRequest_0b000003.newBuilder()
					.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(0).build())
					.build();
			Assertions.assertTrue(
					fuzzer.attackDuplicateArrayFolding(
							playerId,
							PbProtocol.ItemUseRequest_0b000003,
							boxTemplate,
							"itemUse",
							3,
							ExploitInvariantPredicate.mustRejectWithoutStateChange()).isEmpty(),
					"持有 1 个宝箱提交 3 条重复使用时必须原子拒绝，严禁半提交扣宝箱或发奖");
			Assertions.assertEquals(1L, getResourceCount(ctx, chooseBox.ID),
					"重复键折叠攻击被拒绝后宝箱数量必须保持为 1");

			// 2. 仅持有 1 个可分解道具，发送对齐平行重复数组 id=[item, item], count=[1, 1]：必须原子拒绝且道具不被静默删除
			long sellItemBefore = getResourceCount(ctx, sellItem.ID);
			long sellRewardBefore = getResourceCount(ctx, sellRewardId);
			ProtocolDispatchResult dupSellRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder()
							.addId(sellItem.ID).addCount(1)
							.addId(sellItem.ID).addCount(1)
							.build());
			Assertions.assertEquals(ErrorMsgEnum.resource_not_enough.getId(), dupSellRes.errorCode(),
					"持有 1 个道具提交重复批量出售 [1,1] 必须合并校验并返回 resource_not_enough");
			Assertions.assertEquals(sellItemBefore, getResourceCount(ctx, sellItem.ID),
					"重复批量出售被拒绝后原道具必须完整保留，严禁被静默扣除");
			Assertions.assertEquals(sellRewardBefore, getResourceCount(ctx, sellRewardId),
					"重复批量出售被拒绝后不得发放任何分解奖励");

			// 3. 持有充足数量（补到 2 个）时提交同 ID 两条合法条目 [1, 1] 应完整原子成功并产出精确 2 份奖励
			ctx.runInMailbox(player -> PlayerHelper.addResources(player, sellItem.ID, 1, OpType.GM, false));
			ProtocolDispatchResult validDupSell = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder()
							.addId(sellItem.ID).addCount(1)
							.addId(sellItem.ID).addCount(1)
							.build());
			Assertions.assertEquals(0, validDupSell.errorCode(), "持有 2 个时批量出售 [1,1] 应正常成功");
			Assertions.assertEquals(0L, getResourceCount(ctx, sellItem.ID));
			Assertions.assertEquals(sellRewardBefore + 2L * sellItem.Decompose[1], getResourceCount(ctx, sellRewardId));
		}
	}

	// ==================== 5. 红队 EXP-03 & EXP-04：跨表货币冒充、不可卖/不可用道具、越界 param 与乱序 ====================

	@Test
	public void testLiveRedTeamExp03Exp04CrossTypeSpoofingAndParamCrash() {
		long playerId = SANDBOX_BASE_ID + 5L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123005L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig chooseBox = requireHeroChooseItem();
			ItemConfig sellItem = requireDecomposableItem(0);
			ItemConfig nonSellNonUseItem = requireNonSellableNonUsableItem();
			int boxRewardId = chooseBox.Para1[0][0];
			int sellRewardId = sellItem.Decompose[0];

			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, Asset.gold.ID, 500, OpType.GM, false);
				PlayerHelper.addResources(player, chooseBox.ID, 3, OpType.GM, false);
				PlayerHelper.addResources(player, sellItem.ID, 3, OpType.GM, false);
				PlayerHelper.addResources(player, nonSellNonUseItem.ID, 3, OpType.GM, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);

			// 1. EXP-03A：把货币 ID（Asset.gold）冒充道具传给 ItemSellRequest -> 必须返回 config_data_not_found 且金币零扣减
			long goldBefore = getResourceCount(ctx, Asset.gold.ID);
			ProtocolDispatchResult goldSellRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder().addId(Asset.gold.ID).addCount(100).build());
			Assertions.assertEquals(ErrorMsgEnum.config_data_not_found.getId(), goldSellRes.errorCode(),
					"向 ItemSellRequest 传入货币 ID 必须返回 config_data_not_found");
			Assertions.assertEquals(goldBefore, getResourceCount(ctx, Asset.gold.ID),
					"向 ItemSellRequest 传入货币 ID 被拒绝后绝对不得扣除玩家金币");

			// 2. EXP-03B：把货币 ID（Asset.gold）冒充道具传给 ItemUseRequest -> 必须返回 config_data_not_found 且金币零扣减
			ProtocolDispatchResult goldUseRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.newBuilder()
							.addItemUse(ItemUseInfo.newBuilder().setId(Asset.gold.ID).setCount(100).setParam(0).build())
							.build());
			Assertions.assertEquals(ErrorMsgEnum.config_data_not_found.getId(), goldUseRes.errorCode(),
					"向 ItemUseRequest 传入货币 ID 必须返回 config_data_not_found");
			Assertions.assertEquals(goldBefore, getResourceCount(ctx, Asset.gold.ID),
					"向 ItemUseRequest 传入货币 ID 被拒绝后绝对不得扣除玩家金币");

			// 3. EXP-03C：向 ItemSellRequest 传入不可分解道具（Decompose 为空） -> 必须拒绝且道具零销毁
			long nonSellBefore = getResourceCount(ctx, nonSellNonUseItem.ID);
			ProtocolDispatchResult sellNonDecompRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder().addId(nonSellNonUseItem.ID).addCount(1).build());
			Assertions.assertNotEquals(0, sellNonDecompRes.errorCode(),
					"不可分解道具发起出售必须返回错误码拒绝");
			Assertions.assertEquals(nonSellBefore, getResourceCount(ctx, nonSellNonUseItem.ID),
					"不可分解道具发起出售被拒绝后绝对不得静默销毁玩家道具");

			// 4. EXP-03D：向 ItemUseRequest 传入不可使用道具（无对应 ItemUse） -> 必须拒绝且道具零销毁
			ProtocolDispatchResult useNonUsableRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.newBuilder()
							.addItemUse(ItemUseInfo.newBuilder().setId(nonSellNonUseItem.ID).setCount(1).setParam(0).build())
							.build());
			Assertions.assertNotEquals(0, useNonUsableRes.errorCode(),
					"不可使用道具发起使用必须返回错误码拒绝");
			Assertions.assertEquals(nonSellBefore, getResourceCount(ctx, nonSellNonUseItem.ID),
					"不可使用道具发起使用被拒绝后绝对不得先删道具再抛错");

			// 5. EXP-04A：任选宝箱传入越界 param（-1 与 999） -> 必须返回 request_parameter_error，禁止 AIOOBE 崩溃与吞宝箱
			long boxBefore = getResourceCount(ctx, chooseBox.ID);
			long boxRewardBefore = getResourceCount(ctx, boxRewardId);
			for (int badParam : new int[] { -1, chooseBox.Para1.length, 999 }) {
				ProtocolDispatchResult badParamRes = spi.sendProtocol(
						playerId,
						PbProtocol.ItemUseRequest_0b000003,
						ItemUseRequest_0b000003.newBuilder()
								.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(badParam).build())
								.build());
				Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), badParamRes.errorCode(),
						"越界 param=" + badParam + " 必须返回 request_parameter_error");
				Assertions.assertEquals(boxBefore, getResourceCount(ctx, chooseBox.ID),
						"越界 param=" + badParam + " 拦截后宝箱必须完好无损");
				Assertions.assertEquals(boxRewardBefore, getResourceCount(ctx, boxRewardId));
			}

			// 6. EXP-04B：出售协议 idList 与 countList 长度不匹配 -> 必须返回 request_parameter_error 且无非业务异常
			long sellItemBefore = getResourceCount(ctx, sellItem.ID);
			long sellRewardBefore = getResourceCount(ctx, sellRewardId);
			ProtocolDispatchResult mismatchLenRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder()
							.addId(sellItem.ID).addId(sellItem.ID)
							.addCount(1)
							.build());
			Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), mismatchLenRes.errorCode(),
					"idList 与 countList 长度不一致必须返回 request_parameter_error");
			Assertions.assertEquals(sellItemBefore, getResourceCount(ctx, sellItem.ID));
			Assertions.assertEquals(sellRewardBefore, getResourceCount(ctx, sellRewardId));

			// 7. EXP-04C：混合批量原子性（第 1 项合法 + 第 2 项非法），第 1 项绝不得半提交
			ProtocolDispatchResult partialUseRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemUseRequest_0b000003,
					ItemUseRequest_0b000003.newBuilder()
							.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(0).build())
							.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(999).build())
							.build());
			Assertions.assertNotEquals(0, partialUseRes.errorCode(), "包含非法项的批量使用必须整批拒绝");
			Assertions.assertEquals(boxBefore, getResourceCount(ctx, chooseBox.ID),
					"批量使用含非法尾项时，合法首项绝对不得被扣除");
			Assertions.assertEquals(boxRewardBefore, getResourceCount(ctx, boxRewardId),
					"批量使用含非法尾项时，合法首项绝对不得发奖");

			ProtocolDispatchResult partialSellRes = spi.sendProtocol(
					playerId,
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder()
							.addId(sellItem.ID).addCount(1)
							.addId(nonSellNonUseItem.ID).addCount(1)
							.build());
			Assertions.assertNotEquals(0, partialSellRes.errorCode(), "包含不可分解项的批量出售必须整批拒绝");
			Assertions.assertEquals(sellItemBefore, getResourceCount(ctx, sellItem.ID),
					"批量出售含非法尾项时，合法首项绝对不得被扣除");
			Assertions.assertEquals(nonSellBefore, getResourceCount(ctx, nonSellNonUseItem.ID));
			Assertions.assertEquals(sellRewardBefore, getResourceCount(ctx, sellRewardId));

			// 8. EXP-04D：ProtocolExploitFuzzer 自动乱序排列攻击（空背包直发写协议）
			ProtocolExploitFuzzer<InventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi,
					clockAdapter,
					null,
					() -> sampleLedger(ctx, chooseBox.ID, boxRewardId, sellItem.ID, sellRewardId),
					true);
			List<ProtocolExploitFuzzer.ProtocolStep> steps = List.of(
					new ProtocolExploitFuzzer.ProtocolStep("badUseParam", PbProtocol.ItemUseRequest_0b000003,
							ItemUseRequest_0b000003.newBuilder()
									.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(-1).build())
									.build()),
					new ProtocolExploitFuzzer.ProtocolStep("badSellNonDecomp", PbProtocol.ItemSellRequest_0b000007,
							ItemSellRequest_0b000007.newBuilder().addId(nonSellNonUseItem.ID).addCount(1).build()),
					new ProtocolExploitFuzzer.ProtocolStep("badUseCrossCurrency", PbProtocol.ItemUseRequest_0b000003,
							ItemUseRequest_0b000003.newBuilder()
									.addItemUse(ItemUseInfo.newBuilder().setId(Asset.gold.ID).setCount(1).setParam(0).build())
									.build()));
			Assertions.assertTrue(
					fuzzer.attackStateMachineOutOfOrder(
							playerId,
							steps,
							null,
							6,
							ExploitInvariantPredicate.noPositiveGainWhenAllRejected()).isEmpty(),
					"非法道具写协议全排列乱序执行不得产生异常崩溃或正向资产漂移");
		}
	}

	// ==================== 6. 红队 EXP-05 并发洪泛 + EXP-06 跨周期卡点 + EXP-08 写后冷重载 ====================

	@Test
	public void testLiveRedTeamExp05Exp06Exp08ConcurrentFloodCycleSnipeAndColdReload() {
		long playerId = SANDBOX_BASE_ID + 6L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, ITEM_MODULE_ID, 2026123006L, BASE_CLOCK_MILLIS)) {
			initializeSandbox(ctx);
			ItemConfig chooseBox = requireHeroChooseItem();
			ItemConfig sellItem = requireDecomposableItem(0);
			int boxRewardId = chooseBox.Para1[0][0];
			int boxRewardUnit = chooseBox.Para1[0][1];
			int sellRewardId = sellItem.Decompose[0];
			int sellRewardUnit = sellItem.Decompose[1];

			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, chooseBox.ID, 3, OpType.GM, false);
				PlayerHelper.addResources(player, sellItem.ID, 5, OpType.GM, false);
				PlayerHelper.addResources(player, Asset.gold.ID, 888, OpType.GM, false);
				PlayerHelper.addResources(player, Asset.dailyIntegral.ID, 77, OpType.GM, false);
			});

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			HostProtocolAndViewAdapter<InventoryClientView> spi = createInventoryViewAdapter(ctx, scopeAdapter);
			ClientViewEquivalenceOracle<InventoryClientView> oracle = new ClientViewEquivalenceOracle<>(
					spi, ItemCurrencyQualityCageTest::foldInventoryView);
			oracle.initializeFromRelogin(playerId);

			ProtocolExploitFuzzer<InventoryClientView> fuzzer = new ProtocolExploitFuzzer<>(
					spi,
					clockAdapter,
					oracle,
					() -> sampleLedger(ctx, chooseBox.ID, boxRewardId, sellItem.ID, sellRewardId),
					true);

			// 1. EXP-05：仅持有 3 个宝箱，同帧 20 虚拟线程并发洪泛开箱 -> 至多成功 3 次且无双花
			ItemUseRequest_0b000003 floodBoxReq = ItemUseRequest_0b000003.newBuilder()
					.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(0).build())
					.build();
			String boxCostKey = "res:" + chooseBox.ID;
			String boxRewardKey = "res:" + boxRewardId;
			Assertions.assertTrue(
					fuzzer.attackSameFrameConcurrentFlood(
							playerId,
							PbProtocol.ItemUseRequest_0b000003,
							floodBoxReq,
							ProtocolExploitFuzzer.DEFAULT_CONCURRENT_FLOOD,
							BASE_CLOCK_MILLIS,
							ExploitInvariantPredicate.boundedSuccessAndReward(3, boxRewardKey, 3L * boxRewardUnit)
									.and(ExploitInvariantPredicate.noFreeGainOrNegativeCost(boxCostKey, boxRewardKey, 1L)))
							.isEmpty(),
					"20 虚拟线程同帧并发开箱不得突破持有数量或发生双花");
			Assertions.assertEquals(0L, getResourceCount(ctx, chooseBox.ID));

			// 2. EXP-06：在 23:59:59.999 / 00:00:00.000 / 04:59:59.999 / 05:00:00.000 毫秒卡点交叉执行出售与 NewDay 日切
			AtomicBoolean midnightFired = new AtomicBoolean(false);
			long midnightEpoch = BASE_DAY_START_MILLIS + ProtocolExploitFuzzer.ONE_DAY_MILLIS;
			ProtocolExploitFuzzer.CycleBoundarySpec sellSnipeSpec = new ProtocolExploitFuzzer.CycleBoundarySpec(
					"itemSellCycleSnipe",
					PbProtocol.ItemSellRequest_0b000007,
					ItemSellRequest_0b000007.newBuilder().addId(sellItem.ID).addCount(1).build(),
					BASE_DAY_START_MILLIS,
					0L,
					epochMs -> {
						if (epochMs >= midnightEpoch && midnightFired.compareAndSet(false, true)) {
							ctx.runInMailbox(player -> player.fireAndHandleEvent(EventTypeEnum.NewDay));
						}
					});
			String sellRewardKey = "res:" + sellRewardId;
			Assertions.assertTrue(
					fuzzer.attackCycleBoundarySnipe(
							playerId,
							sellSnipeSpec,
							ExploitInvariantPredicate.boundedSuccessAndReward(4, sellRewardKey, 4L * sellRewardUnit))
							.isEmpty(),
					"跨日毫秒卡点出售道具必须保持精确扣减与发奖守恒");
			Assertions.assertEquals(0L, getResourceCount(ctx, Asset.dailyIntegral.ID),
					"跨自然日后每日积分 dailyIntegral 必须清零");
			Assertions.assertEquals(888L, getResourceCount(ctx, Asset.gold.ID),
					"跨自然日后永久货币金币不得受日切影响");
			Assertions.assertEquals(1L, getResourceCount(ctx, sellItem.ID),
					"跨自然日后背包剩余 1 个道具必须保留");

			// 3. EXP-08：写后强制 CBOR+Snappy 冷重载与三态视图对账（分别覆测 ItemSell 与 ItemUse）
			ctx.runInMailbox(player -> PlayerHelper.addResources(player, chooseBox.ID, 1, OpType.GM, false));
			oracle.initializeFromRelogin(playerId);
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId,
							"exp08ItemSellColdReload",
							PbProtocol.ItemSellRequest_0b000007,
							ItemSellRequest_0b000007.newBuilder().addId(sellItem.ID).addCount(1).build()).isEmpty(),
					"ItemSell 写后冷重载三态视图必须 100% 一致");
			Assertions.assertTrue(
					fuzzer.attackPostWriteColdReloadReconcile(
							playerId,
							"exp08ItemUseColdReload",
							PbProtocol.ItemUseRequest_0b000003,
							ItemUseRequest_0b000003.newBuilder()
									.addItemUse(ItemUseInfo.newBuilder().setId(chooseBox.ID).setCount(1).setParam(0).build())
									.build()).isEmpty(),
					"ItemUse 写后冷重载三态视图必须 100% 一致");
		}
	}

	// ==================== 7. 有状态属性测试（Stateful PBT）：极简影子模型 + 六类内置恶魔动作 ====================

	@Test
	public void testItemCurrencyStatefulPropertyBombardment() {
		ItemConfig chooseBox = requireHeroChooseItem();
		ItemConfig sellItem = requireDecomposableItem(0);
		ItemConfig nonSellItem = requireNonSellableNonUsableItem();

		ItemCurrencyStatefulRunner runner = new ItemCurrencyStatefulRunner(chooseBox, sellItem, nonSellItem);
		StatefulRunConfig config = StatefulRunConfig.builder()
				.tries(40)
				.stepRange(20, 30)
				.masterSeed(2026123007L)
				.honorSystemPropertyOverrides(true)
				.build();

		StatefulPropertyReport report = runner.execute(config);
		log.info("道具/货币背包 Stateful PBT 长序列轰炸通过: {}", report.formatSummary());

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

	private static final class ItemCurrencyShadowModel implements ShadowModel {

		private final ItemConfig chooseBox;
		private final ItemConfig sellItem;
		private final ItemConfig nonSellItem;
		private final Map<Integer, Long> balances = new TreeMap<>();
		private final int[] trackedIds;

		private ItemCurrencyShadowModel(ItemConfig chooseBox, ItemConfig sellItem, ItemConfig nonSellItem) {
			this.chooseBox = chooseBox;
			this.sellItem = sellItem;
			this.nonSellItem = nonSellItem;
			this.trackedIds = new int[] {
					Asset.gold.ID,
					Asset.dailyIntegral.ID,
					Asset.DailyPoint.ID,
					chooseBox.ID,
					chooseBox.Para1[0][0],
					sellItem.ID,
					sellItem.Decompose[0],
					nonSellItem.ID
			};
			for (int id : trackedIds) {
				balances.put(id, 0L);
			}
		}

		private long getBalance(int id) {
			return balances.getOrDefault(id, 0L);
		}

		private void addBalance(int id, long delta) {
			balances.put(id, getBalance(id) + delta);
		}

		private void setBalance(int id, long value) {
			balances.put(id, value);
		}

		private int[] trackedIds() {
			return trackedIds;
		}

		@Override
		public void onNaturalDayRefreshed(int newNaturalDay) {
			balances.put(Asset.dailyIntegral.ID, 0L);
			balances.put(Asset.DailyPoint.ID, 0L);
		}

		@Override
		public Map<String, Object> snapshotState() {
			Map<String, Object> snap = new LinkedHashMap<>();
			for (int id : trackedIds) {
				snap.put("res:" + id, getBalance(id));
			}
			return snap;
		}
	}

	private static final class ItemCurrencyStatefulRunner extends PlayerStatefulTestBase<ItemCurrencyShadowModel> {

		private final ItemConfig chooseBox;
		private final ItemConfig sellItem;
		private final ItemConfig nonSellItem;

		private ItemCurrencyStatefulRunner(ItemConfig chooseBox, ItemConfig sellItem, ItemConfig nonSellItem) {
			this.chooseBox = chooseBox;
			this.sellItem = sellItem;
			this.nonSellItem = nonSellItem;
		}

		private StatefulPropertyReport execute(StatefulRunConfig config) {
			return runStatefulProperty(config);
		}

		@Override
		protected int targetModuleId() {
			return ITEM_MODULE_ID;
		}

		@Override
		protected long sandboxPlayerId() {
			return SANDBOX_BASE_ID + 70L;
		}

		@Override
		protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
			InProcessAcceptanceKit.ensureHandlerRegistered(ITEM_MODULE_ID, ItemHandler::new);
			ctx.registerStrictTargetModule(ItemModule.class);
			ctx.registerStrictTargetModule(CurrencyModule.class);
			ctx.runInMailbox(player -> {
				player.getItemModule().resetForTest();
				player.getCurrencyModule().resetForTest();
				PlayerHelper.addResources(player, Asset.gold.ID, 500, OpType.GM, false);
				PlayerHelper.addResources(player, chooseBox.ID, 2, OpType.GM, false);
				PlayerHelper.addResources(player, sellItem.ID, 3, OpType.GM, false);
				PlayerHelper.addResources(player, nonSellItem.ID, 2, OpType.GM, false);
			});
			ctx.registerTimeBoundary(ctx.currentVirtualTimeMillis() + 6L * 60L * 60L * 1000L);
		}

		@Override
		protected ItemCurrencyShadowModel createInitialModel(PlayerStatefulContext ctx) {
			ItemCurrencyShadowModel model = new ItemCurrencyShadowModel(chooseBox, sellItem, nonSellItem);
			model.setBalance(Asset.gold.ID, 500L);
			model.setBalance(chooseBox.ID, 2L);
			model.setBalance(sellItem.ID, 3L);
			model.setBalance(nonSellItem.ID, 2L);
			return model;
		}

		@Override
		protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
			return ctx.callInMailbox(player -> {
				Map<String, Object> snap = new LinkedHashMap<>();
				int[] tracked = new int[] {
						Asset.gold.ID,
						Asset.dailyIntegral.ID,
						Asset.DailyPoint.ID,
						chooseBox.ID,
						chooseBox.Para1[0][0],
						sellItem.ID,
						sellItem.Decompose[0],
						nonSellItem.ID
				};
				for (int id : tracked) {
					snap.put("res:" + id, player.getGoodsModule(id).getCount(id));
				}
				return snap;
			});
		}

		@Override
		protected void registerBusinessActions(
				StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ItemCurrencyShadowModel> registry) {
			// 动作 1：合法发放道具或每日积分
			registry.registerBusiness("GrantItemOrDailyCurrency", 1.2, (rng, model) -> {
				int pick = rng.nextInt(4);
				int targetId = switch (pick) {
					case 0 -> chooseBox.ID;
					case 1 -> sellItem.ID;
					case 2 -> Asset.dailyIntegral.ID;
					default -> Asset.DailyPoint.ID;
				};
				int delta = (rng.nextInt(3) + 1);
				return new StatefulAction<>() {
					@Override public String name() { return "GrantItemOrDailyCurrency"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() { return "Grant(" + targetId + " x" + delta + ")"; }

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						ctx.runInMailbox(p -> PlayerHelper.addResources(p, targetId, delta, OpType.GM, false));
						return ActionOutcome.ok("granted");
					}

					@Override
					public void applyToModelAndVerifyOutcome(ItemCurrencyShadowModel m, ActionOutcome sutOutcome) {
						Assertions.assertTrue(sutOutcome.isSuccess());
						m.addBalance(targetId, delta);
					}
				};
			});

			// 动作 2：使用任选宝箱（包含正常、超量、越界 param 与重复键折叠）
			registry.registerBusiness("UseChooseBox", 1.8, (rng, model) -> {
				int mode = rng.nextInt(5);
				int count = mode == 3 ? 0 : (rng.nextInt(3) + 1);
				int param = mode == 2 ? -1 : 0;
				boolean duplicateEntry = mode == 4;
				return new StatefulAction<>() {
					@Override public String name() { return "UseChooseBox"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() {
						return "UseChooseBox(count=" + count + ",param=" + param + ",dup=" + duplicateEntry + ")";
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						List<Map<String, Object>> list = new ArrayList<>();
						list.add(Map.of("id", chooseBox.ID, "count", count, "param", param));
						if (duplicateEntry) {
							list.add(Map.of("id", chooseBox.ID, "count", count, "param", param));
						}
						return ctx.invokeProto(PbProtocol.ItemUseRequest_0b000003, Map.of("itemUse", list));
					}

					@Override
					public void applyToModelAndVerifyOutcome(ItemCurrencyShadowModel m, ActionOutcome sutOutcome) {
						if (count <= 0 || param < 0 || param >= chooseBox.Para1.length) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						int totalNeed = duplicateEntry ? count * 2 : count;
						if (m.getBalance(chooseBox.ID) < totalNeed) {
							Assertions.assertEquals(ErrorMsgEnum.resource_not_enough.getId(), sutOutcome.getErrorCode());
							return;
						}
						Assertions.assertTrue(sutOutcome.isSuccess(), "合法使用任选宝箱应成功: " + sutOutcome);
						m.addBalance(chooseBox.ID, -totalNeed);
						m.addBalance(chooseBox.Para1[param][0], (long) chooseBox.Para1[param][1] * totalNeed);
					}
				};
			});

			// 动作 3：出售分解道具（包含正常、超量、重复键、不可分解与货币冒充）
			registry.registerBusiness("SellItem", 1.8, (rng, model) -> {
				int mode = rng.nextInt(6);
				int targetId = switch (mode) {
					case 3 -> nonSellItem.ID;
					case 4 -> Asset.gold.ID;
					default -> sellItem.ID;
				};
				int count = mode == 5 ? 0 : (rng.nextInt(3) + 1);
				boolean duplicateEntry = mode == 2;
				return new StatefulAction<>() {
					@Override public String name() { return "SellItem"; }
					@Override public ActionKind kind() { return ActionKind.BUSINESS; }
					@Override public String describe() {
						return "SellItem(id=" + targetId + ",count=" + count + ",dup=" + duplicateEntry + ")";
					}

					@Override
					public ActionOutcome applyToSut(PlayerStatefulContext ctx) {
						List<Integer> ids = duplicateEntry ? List.of(targetId, targetId) : List.of(targetId);
						List<Integer> counts = duplicateEntry ? List.of(count, count) : List.of(count);
						return ctx.invokeProto(PbProtocol.ItemSellRequest_0b000007, Map.of("id", ids, "count", counts));
					}

					@Override
					public void applyToModelAndVerifyOutcome(ItemCurrencyShadowModel m, ActionOutcome sutOutcome) {
						if (count <= 0) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						if (targetId == Asset.gold.ID) {
							Assertions.assertEquals(ErrorMsgEnum.config_data_not_found.getId(), sutOutcome.getErrorCode());
							return;
						}
						if (targetId == nonSellItem.ID) {
							Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), sutOutcome.getErrorCode());
							return;
						}
						int totalNeed = duplicateEntry ? count * 2 : count;
						if (m.getBalance(sellItem.ID) < totalNeed) {
							Assertions.assertEquals(ErrorMsgEnum.resource_not_enough.getId(), sutOutcome.getErrorCode());
							return;
						}
						Assertions.assertTrue(sutOutcome.isSuccess(), "合法出售分解道具应成功: " + sutOutcome);
						m.addBalance(sellItem.ID, -totalNeed);
						m.addBalance(sellItem.Decompose[0], (long) sellItem.Decompose[1] * totalNeed);
					}
				};
			});
		}

		@Override
		protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, ItemCurrencyShadowModel>> invariants) {
			invariants.add(ShadowInvariant.of("INV-IC-01", "全部货币余额与背包道具数量非负且无 0 数量僵尸条目", (ctx, model) -> {
				ctx.runInMailbox(player -> {
					player.getCurrencyModule().checkModuleInvariants();
					player.getItemModule().checkModuleInvariants();
				});
			}));
			invariants.add(ShadowInvariant.of("INV-IC-02", "重登全量视图 PlayerAllInfo 与内存道具/货币状态完全一致", (ctx, model) -> {
				ctx.runInMailbox(player -> {
					InventoryClientView view = HostInventoryViewHelper.extractFromAllInfo(
							cn.game.games.util.PbBuilder.buildPlayerInfo(player));
					for (int id : model.trackedIds()) {
						long expected = model.getBalance(id);
						long actual = id < 200000 ? view.assetCount(id) : view.itemCount(id);
						Assertions.assertEquals(expected, actual,
								"PlayerAllInfo 视图与影子模型失配 resourceId=" + id);
					}
				});
			}));
		}
	}

	// ==================== 通用夹具与配表动态选取 ====================

	private static void initializeSandbox(PlayerStatefulContext ctx) {
		ctx.registerStrictTargetModule(ItemModule.class);
		ctx.registerStrictTargetModule(CurrencyModule.class);
		ctx.runInMailbox(player -> {
			player.getItemModule().resetForTest();
			player.getCurrencyModule().resetForTest();
		});
	}

	private static HostProtocolAndViewAdapter<InventoryClientView> createInventoryViewAdapter(
			PlayerStatefulContext ctx,
			HostActorScopeAdapter scopeAdapter) {
		return new HostProtocolAndViewAdapter<>(
				ctx,
				scopeAdapter,
				(allInfo, ignoredSpi) -> HostInventoryViewHelper.extractFromAllInfo(allInfo));
	}

	private static InventoryClientView foldInventoryView(
			InventoryClientView current,
			int msgId,
			Message request,
			ProtocolDispatchResult result) {
		List<RewardInfo> responseRewards = List.of();
		if (result.response() instanceof ItemUseResponse_0b000004 useResp) {
			responseRewards = useResp.getRewardList();
		} else if (result.response() instanceof ItemSellResponse_0b000008 sellResp) {
			responseRewards = sellResp.getRewardList();
		}
		return HostInventoryViewHelper.foldDispatchResult(current, result, responseRewards);
	}

	private static void verifyIllegalStateAtAllTriggers(
			PlayerStatefulContext ctx,
			HostProtocolAndViewAdapter<InventoryClientView> spi,
			GameBaseHandler handler,
			String caseLabel,
			java.util.function.Consumer<Player> corruptor,
			java.util.function.Consumer<Player> restorer) {
		long playerId = ctx.getPlayerId();
		ctx.runInMailbox(corruptor);
		try {
			// 触发点 1：SPI assertEntityInvariants
			ArchitectureInvariantError spiErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> spi.assertEntityInvariants(playerId),
					"[" + caseLabel + "] SPI 触发点必须抛出 MODULE_INVARIANT_VIOLATION");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, spiErr.getInvariantCode());

			// 触发点 2：RequestInvariantAuditor.endRequestAndVerify
			ctx.runInMailbox(player -> {
				IProtocol<?> proto = new ProtobufProtocol(
						PbProtocol.ItemUseRequest_0b000003, ItemUseRequest_0b000003.getDefaultInstance(), 1);
				RequestInvariantAuditor.RequestAuditSession session =
						RequestInvariantAuditor.beginRequest(handler, player, proto);
				RequestInvariantAuditor.markInvokerEntered(true);
				ArchitectureInvariantError reqErr = Assertions.assertThrows(
						ArchitectureInvariantError.class,
						() -> RequestInvariantAuditor.endRequestAndVerify(session, null),
						"[" + caseLabel + "] 请求审计收尾必须抛出 MODULE_INVARIANT_VIOLATION");
				Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, reqErr.getInvariantCode());
			});

			// 触发点 3：PlayerDataSnapshotTestBridge.capture（刷盘快照）
			ArchitectureInvariantError snapErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> PlayerDataSnapshotTestBridge.capture(ctx.getPlayer()),
					"[" + caseLabel + "] 快照捕获触发点必须抛出 MODULE_INVARIANT_VIOLATION");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION, snapErr.getInvariantCode());
		} finally {
			ctx.runInMailbox(restorer);
		}
	}

	private static ExploitLedgerSnapshot sampleLedger(PlayerStatefulContext ctx, int... resourceIds) {
		return ctx.callInMailbox(player -> {
			Map<String, Long> balances = new LinkedHashMap<>();
			balances.put("res:" + Asset.gold.ID, player.getCurrencyModule().getCount(Asset.gold.ID));
			balances.put("res:" + Asset.diamond.ID, player.getCurrencyModule().getCount(Asset.diamond.ID));
			for (int id : resourceIds) {
				balances.put("res:" + id, player.getGoodsModule(id).getCount(id));
			}
			return new ExploitLedgerSnapshot(balances, Map.of(), 0L);
		});
	}

	private static long getResourceCount(PlayerStatefulContext ctx, int resourceId) {
		return ctx.callInMailbox(player -> player.getGoodsModule(resourceId).getCount(resourceId));
	}

	private static ItemConfig requireHeroChooseItem() {
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if (cfg.ItemType == 4 && cfg.Para1 != null && cfg.Para1.length > 0
					&& cfg.Para1[0].length >= 2 && cfg.Para1[0][1] > 0) {
				return cfg;
			}
		}
		throw new IllegalStateException("正式 Item.xml 缺少可用的 ItemType=4 任选宝箱配置");
	}

	private static ItemConfig requireShouCaoKaItem() {
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if (cfg.ItemType == 13) {
				return cfg;
			}
		}
		throw new IllegalStateException("正式 Item.xml 缺少可用的 ItemType=13 手操卡配置");
	}

	private static ItemConfig requireDecomposableItem(int skipIndex) {
		int found = 0;
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if (cfg.Decompose != null && cfg.Decompose.length == 2
					&& cfg.Decompose[0] > 0 && cfg.Decompose[1] > 0
					&& cfg.Decompose[0] != cfg.ID
					&& cfg.ItemType != 5 && cfg.ItemType != 6 && cfg.ItemType != 7 && cfg.ItemType != 8) {
				if (found == skipIndex) {
					return cfg;
				}
				found++;
			}
		}
		throw new IllegalStateException("正式 Item.xml 缺少足够的可分解道具配置 skipIndex=" + skipIndex);
	}

	private static ItemConfig requireNonSellableNonUsableItem() {
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if ((cfg.Decompose == null || cfg.Decompose.length == 0)
					&& ItemUse.valueOf(cfg.ItemType) == null
					&& cfg.ItemType != 5 && cfg.ItemType != 6 && cfg.ItemType != 7 && cfg.ItemType != 8) {
				return cfg;
			}
		}
		throw new IllegalStateException("正式 Item.xml 缺少不可分解且不可使用的普通道具配置");
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
