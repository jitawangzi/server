package cn.game.games.core.dst;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.host.HostSwarmConfigAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.dst.ExhaustiveFaultCampaign;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import io.agentsop.zerobug.stateful.SwarmConfigMutator;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.helper.ItemHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.protocol.protobuf.ShopMsg.ShopItemBuyRequest_15000003;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * Wave 3 / S6 平台验收套件：TigerBeetle 式 Swarm 极小容量变异 + SQLite 式第 k 切点确定性穷举故障循环。
 * 锁定第七章双轨握手入口类 {@code cn.game.games.core.dst.SwarmAndExhaustiveFaultTest}，
 * 支持通过 {@code -Ddst.seed=<long>} 或 {@code -Dpbt.seed=<long>} 精确重放单种子。
 */
@Isolated
public class SwarmAndExhaustiveFaultTest {

	private static final Logger log = LoggerFactory.getLogger(SwarmAndExhaustiveFaultTest.class);

	private static final int SHOP_MODULE_ID = 0x15;
	private static final long SWARM_SANDBOX_BASE_ID = 900_000_066_000L;
	private static final long DEFAULT_SEED = 2026122966L;
	private static final long BASE_CLOCK_MILLIS = LocalDateTime.of(2026, 7, 15, 10, 0, 0)
			.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli() + 100L;

	private static String suiteOriginalRunModeProp;
	private static RunMode suiteOriginalRunMode;
	private static String suiteOriginalDisableIosPayVersion;

	private String originalServerRunModeProp;
	private String originalGlobalGuardProp;
	private RunMode originalRunMode;
	private long originalTimeOffsetMillis;
	private int[][] originalBoxRandomId;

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
		originalRunMode = ServerContext.getInstance().getRunMode();
		originalTimeOffsetMillis = DateUtil.getTimeOffsetMillis();
		originalBoxRandomId = GlobalConst.BoxRandomId;

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
		Rnd.resetControlledRandom();
		ensureValidBoxRandomConfig();
	}

	@AfterEach
	public void tearDown() {
		GlobalConst.BoxRandomId = originalBoxRandomId;
		restoreProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, originalGlobalGuardProp);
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
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("s6 teardown cleanup"));
				} catch (Throwable t) {
					log.warn("S6 tearDown 清理残留请求审计会话异常", t);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	/**
	 * 验证 SwarmConfigMutator 按确定性种子将内存配表压缩至 [1..3]，且即使作用域内抛异常也能 100% 无损还原。
	 */
	@Test
	public void testSwarmConfigMutatorShrinksLimitsAndRestoresLosslesslyOnException() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED);
		Map<Integer, Integer> originalQuotas = capturePositiveShopQuotas();
		int originalBoxAdvertNum = GlobalConst.BoxAdvertNum;
		int originalHeishiFreeRefresh = GlobalConst.HeishiFreeRefresh;

		HostSwarmConfigAdapter adapter = new HostSwarmConfigAdapter();
		SwarmConfigMutator mutator = new SwarmConfigMutator(adapter);

		// 1. 同一确定性种子下产生完全一致的极小化阈值，并落入 [1, 3]
		Map<String, Integer> firstApplied = mutator.callWithMinimalLimits(seed, Map.of(), () -> {
			Assertions.assertTrue(GlobalConst.BoxAdvertNum >= 1 && GlobalConst.BoxAdvertNum <= 3,
					"Swarm 压缩后的 BoxAdvertNum 必须落入 [1, 3]");
			Assertions.assertTrue(GlobalConst.HeishiFreeRefresh >= 1 && GlobalConst.HeishiFreeRefresh <= 3,
					"Swarm 压缩后的 HeishiFreeRefresh 必须落入 [1, 3]");
			for (ShopItemConfig cfg : ShopItemManager.instance().list()) {
				if (cfg != null && originalQuotas.containsKey(cfg.ID)) {
					Assertions.assertTrue(cfg.ShopItemQuota >= 1 && cfg.ShopItemQuota <= 3,
							"Swarm 压缩后的商品限购必须落入 [1, 3] itemId=" + cfg.ID);
				}
			}
			return adapter.lastAppliedLimits();
		});
		assertConfigRestored(originalQuotas, originalBoxAdvertNum, originalHeishiFreeRefresh);

		Map<String, Integer> secondApplied = mutator.callWithMinimalLimits(seed, Map.of(), adapter::lastAppliedLimits);
		Assertions.assertEquals(firstApplied, secondApplied, "相同种子下的 Swarm 极小化配置必须完全确定一致");
		assertConfigRestored(originalQuotas, originalBoxAdvertNum, originalHeishiFreeRefresh);

		// 2. 作用域内抛出异常时，finally 仍必须 100% 无损还原全部配表字段
		RuntimeException boom = Assertions.assertThrows(
				RuntimeException.class,
				() -> mutator.runWithMinimalLimits(seed + 1L, Map.of(HostSwarmConfigAdapter.KEY_SHOP_QUOTA, 1), () -> {
					Assertions.assertEquals(1, adapter.lastAppliedLimits().get(HostSwarmConfigAdapter.KEY_SHOP_QUOTA));
					throw new RuntimeException("INJECTED_SWARM_BODY_FAILURE");
				}));
		Assertions.assertEquals("INJECTED_SWARM_BODY_FAILURE", boom.getMessage());
		assertConfigRestored(originalQuotas, originalBoxAdvertNum, originalHeishiFreeRefresh);

		// 3. 未知覆写键必须 Fail-Closed 拒绝（NA-07），避免拼写错误造成静默假绿
		IllegalArgumentException unknownKeyErr = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> adapter.applyMinimalLimits(seed, Map.of("shop.unknownLimitKey", 1)),
				"未知 Swarm 覆写键必须立即抛出 IllegalArgumentException");
		Assertions.assertTrue(unknownKeyErr.getMessage().contains("SWARM_UNKNOWN_OVERRIDE_KEY"));

		// 4. 同线程嵌套（含子层放大 quota 且非 LIFO 关闭）及跨线程并发作用域拒绝（NA-02），严格 try/finally 防止断言失败泄漏全局配表
		AutoCloseable outer = null;
		AutoCloseable inner = null;
		try {
			outer = adapter.applyMinimalLimits(seed, Map.of(
					HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 1,
					HostSwarmConfigAdapter.KEY_SHOP_QUOTA, 1));
			Assertions.assertEquals(1, GlobalConst.BoxAdvertNum);
			// 跨线程并发调用必须被进程级 SWARM_LOCK 拒绝
			AtomicReference<Throwable> crossThreadErr = new AtomicReference<>();
			Thread concurrentThread = Thread.startVirtualThread(() -> {
				try (AutoCloseable ignored = adapter.applyMinimalLimits(seed, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 2))) {
					// 不应进入
				} catch (Throwable t) {
					crossThreadErr.set(t);
				}
			});
			concurrentThread.join(5_000L);
			Assertions.assertInstanceOf(IllegalStateException.class, crossThreadErr.get(),
					"其他线程并发申请 Swarm 作用域必须抛 IllegalStateException");
			Assertions.assertTrue(crossThreadErr.get().getMessage().contains("SWARM_CONCURRENT_SCOPE_FORBIDDEN"));

			inner = adapter.applyMinimalLimits(seed, Map.of(
					HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 2,
					HostSwarmConfigAdapter.KEY_SHOP_QUOTA, 3));
			Assertions.assertEquals(2, GlobalConst.BoxAdvertNum);
			// 校验内层 quota=3 是基于原始正式配表（而非外层已压缩的 1）计算，且非 LIFO 先关 outer 仍保持内层生效
			boolean foundQuotaGt1 = false;
			for (ShopItemConfig cfg : ShopItemManager.instance().list()) {
				if (cfg != null && originalQuotas.getOrDefault(cfg.ID, 0) >= 3 && cfg.ShopItemQuota == 3) {
					foundQuotaGt1 = true;
					break;
				}
			}
			Assertions.assertTrue(foundQuotaGt1, "嵌套内层覆写 KEY_SHOP_QUOTA=3 必须基于原始基线而非外层已压缩值计算");
			outer.close();
			outer = null;
			Assertions.assertEquals(2, GlobalConst.BoxAdvertNum, "非 LIFO 先关闭外层句柄时内层配置必须继续生效");
			inner.close();
			inner = null;
		} catch (Exception e) {
			Assertions.fail("嵌套/非 LIFO 关闭不应抛出异常: " + e.getMessage(), e);
		} finally {
			closeQuietly(inner);
			closeQuietly(outer);
		}
		assertConfigRestored(originalQuotas, originalBoxAdvertNum, originalHeishiFreeRefresh);
		Assertions.assertTrue(adapter.lastAppliedLimits().isEmpty(), "全部 Swarm 作用域退出后 lastAppliedLimits 必须归位为空");

		// 5. restoreHandle.close() 抛出 ArchitectureInvariantError 时必须原错穿透而非二次包装（NA-09）
		ArchitectureInvariantError closeInvariantErr = new ArchitectureInvariantError(
				"SWARM_CLOSE_INVARIANT_PROBE", 0L, "injected close invariant error");
		SwarmConfigMutator throwingCloseMutator = new SwarmConfigMutator(
				(ignoredSeed, ignoredOverrides) -> () -> {
					throw closeInvariantErr;
				});
		ArchitectureInvariantError propagated = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> throwingCloseMutator.runWithMinimalLimits(seed, Map.of(), () -> {
				}),
				"restoreHandle.close() 抛出的 ArchitectureInvariantError 必须原错穿透");
		Assertions.assertSame(closeInvariantErr, propagated);
	}

	/**
	 * 真实商店 0x15 实战：Swarm 将限购次数与广告开箱上限压缩至 1，2 步协议即稳定引爆限购边界并零污染还原。
	 */
	@Test
	public void testSwarmMinimalLimitsAcceleratesRealShopQuotaAndBoxBoundaryCollisions() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED + 1L);
		Map<Integer, Integer> originalQuotas = capturePositiveShopQuotas();
		int originalBoxAdvertNum = GlobalConst.BoxAdvertNum;
		int originalHeishiFreeRefresh = GlobalConst.HeishiFreeRefresh;

		HostSwarmConfigAdapter swarmAdapter = new HostSwarmConfigAdapter();
		SwarmConfigMutator mutator = new SwarmConfigMutator(swarmAdapter);

		long playerId = SWARM_SANDBOX_BASE_ID + 1L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, seed, BASE_CLOCK_MILLIS)) {
			initializeShopSandbox(ctx);
			ShopQuotaSample sample = findMultiQuotaShopItem(ctx);
			ctx.runInMailbox(player -> PlayerHelper.addResources(player, sample.costResourceId(), 100_000, OpType.None));

			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<Integer> protocolAdapter = new HostProtocolAndViewAdapter<>(
					ctx, scopeAdapter, (allInfo, ignored) -> allInfo.getHeishiFreshTimesCount());

			Map<String, Integer> overrides = Map.of(
					HostSwarmConfigAdapter.KEY_SHOP_QUOTA, 1,
					HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 1);

			mutator.runWithMinimalLimits(seed, overrides, () -> {
				// 压缩前原本可买多次的商品，在 Swarm quota=1 下第 1 次成功、第 2 次立刻触发 shop_item_buy_count_max
				ShopItemBuyRequest_15000003 buyReq = ShopItemBuyRequest_15000003.newBuilder()
						.setShopId(sample.shopId())
						.setItemId(sample.itemId())
						.setCount(1)
						.build();
				ProtocolDispatchResult firstBuy = protocolAdapter.sendProtocol(
						playerId, PbProtocol.ShopItemBuyRequest_15000003, buyReq);
				Assertions.assertEquals(0, firstBuy.errorCode(), "Swarm quota=1 首购应成功");

				ProtocolDispatchResult secondBuy = protocolAdapter.sendProtocol(
						playerId, PbProtocol.ShopItemBuyRequest_15000003, buyReq);
				Assertions.assertEquals(ErrorMsgEnum.shop_item_buy_count_max.getId(), secondBuy.errorCode(),
						"Swarm quota=1 第 2 步必须瞬间命中限购上限");

				// 广告开箱在 BoxAdvertNum=1 下第 1 次成功、第 2 次立刻命中 times_limit
				ShopBoxOpenRequest_15000040 boxReq = ShopBoxOpenRequest_15000040.newBuilder().setWatchAds(true).build();
				ProtocolDispatchResult firstBox = protocolAdapter.sendProtocol(
						playerId, PbProtocol.ShopBoxOpenRequest_15000040, boxReq);
				Assertions.assertEquals(0, firstBox.errorCode(), "Swarm BoxAdvertNum=1 首开应成功");

				ProtocolDispatchResult secondBox = protocolAdapter.sendProtocol(
						playerId, PbProtocol.ShopBoxOpenRequest_15000040, boxReq);
				Assertions.assertEquals(ErrorMsgEnum.times_limit.getId(), secondBox.errorCode(),
						"Swarm BoxAdvertNum=1 第 2 步必须瞬间命中次数上限");

				protocolAdapter.assertEntityInvariants(playerId);
			});
		}

		// 验证退出 Swarm 作用域后配表 100% 恢复原值
		assertConfigRestored(originalQuotas, originalBoxAdvertNum, originalHeishiFreeRefresh);
	}

	/**
	 * SQLite 式第 k 切点穷举故障循环（反例）：针对缺乏幂等去重的脆弱跨服转账链路，
	 * 在 <= 4 次确定性循环内 100% 必现捕获 COMMITTED_BUT_TIMEOUT 双花与 POWER_LOSS 总账撕裂。
	 */
	@Test
	public void testExhaustiveFaultCampaignCatchesVulnerableDoubleSpendAtExactCutPoint() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED + 2L);
		long playerId = 200_001L;

		try (DeterministicClusterSim cluster = DeterministicClusterSim.open(seed).withDefaultTopology()) {
			AtomicReference<CrossTransferSim> simRef = new AtomicReference<>();
			HostPersistenceAndFaultAdapter faultSpi = new HostPersistenceAndFaultAdapter(
					() -> {
						cluster.crashAndColdBoot("GameServer-1");
						CrossTransferSim sim = simRef.get();
						if (sim != null) {
							sim.onNodePowerLoss();
						}
					});
			ExhaustiveFaultCampaign campaign = new ExhaustiveFaultCampaign(faultSpi);

			// 1a. 本地无幂等保护的脆弱跨服转账在 COMMITTED_BUT_TIMEOUT 第 1/4 切点（DEDUCT_LOCAL_GOLD）必现双重扣款
			QualityInvariantError cbtCut1Err = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> campaign.runExhaustive(
							seed,
							playerId,
							HostPersistenceAndFaultAdapter.FAULT_COMMITTED_BUT_TIMEOUT,
							pass -> simRef.set(new CrossTransferSim(cluster, false, false)),
							() -> simRef.get().executeTransfer("TX-VULN-1", 100L),
							() -> simRef.get().retryAfterFault("TX-VULN-1", 100L),
							() -> simRef.get().assertLedgerConserved()),
					"本地无防重跨服转账在 COMMITTED_BUT_TIMEOUT 下必须必现检出第 1/4 切点总账撕裂");
			Assertions.assertEquals(ExhaustiveFaultCampaign.CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
					cbtCut1Err.getInvariantCode());
			Assertions.assertTrue(cbtCut1Err.getContextSummary().contains("cutPoint=1/4"),
					"应精准定位第 1/4 切点（DEDUCT_LOCAL_GOLD）双重扣款: " + cbtCut1Err.getContextSummary());
			Assertions.assertTrue(cbtCut1Err.getContextSummary().contains("seed=" + seed),
					"诊断摘要必须携带单种子重放标识: " + cbtCut1Err.getContextSummary());

			// 1b. 本地已防重但跨服 RPC 缺 txId 幂等的脆弱实现：Pass 1 安全通过，精准在第 2/4 切点（RPC_CREDIT_CROSS_SERVER）必现远端双花
			QualityInvariantError cbtCut2Err = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> campaign.runExhaustive(
							seed,
							playerId,
							HostPersistenceAndFaultAdapter.FAULT_COMMITTED_BUT_TIMEOUT,
							pass -> simRef.set(new CrossTransferSim(cluster, false, true)),
							() -> simRef.get().executeTransfer("TX-VULN-RPC-2", 100L),
							() -> simRef.get().retryAfterFault("TX-VULN-RPC-2", 100L),
							() -> simRef.get().assertLedgerConserved()),
					"远端无 txId 幂等去重的跨服转账必须精准在第 2/4 切点（RPC_CREDIT_CROSS_SERVER）检出跨服双花");
			Assertions.assertEquals(ExhaustiveFaultCampaign.CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
					cbtCut2Err.getInvariantCode());
			Assertions.assertTrue(cbtCut2Err.getContextSummary().contains("cutPoint=2/4"),
					"必须精准定位第 2/4 切点（RPC_CREDIT_CROSS_SERVER）跨服双花: " + cbtCut2Err.getContextSummary());
			Assertions.assertTrue(cbtCut2Err.getContextSummary().contains("RPC_CREDIT_CROSS_SERVER"),
					"诊断摘要必须包含 RPC_CREDIT_CROSS_SERVER 切点标签: " + cbtCut2Err.getContextSummary());

			// 2. POWER_LOSS 拔电源崩溃在缺乏 WAL 恢复的脆弱链路上 100% 必现总账丢失/撕裂（经真实 DST 节点易失内存销毁）
			QualityInvariantError powerLossErr = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> campaign.runExhaustive(
							seed,
							playerId,
							HostPersistenceAndFaultAdapter.FAULT_POWER_LOSS,
							pass -> simRef.set(new CrossTransferSim(cluster, false, false)),
							() -> simRef.get().executeTransfer("TX-VULN-2", 100L),
							() -> simRef.get().retryAfterFault("TX-VULN-2", 100L),
							() -> simRef.get().assertLedgerConserved()),
					"脆弱跨服转账在 POWER_LOSS 第 k 切点穷举下必须必现检出总账撕裂");
			Assertions.assertEquals(ExhaustiveFaultCampaign.CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
					powerLossErr.getInvariantCode());
			Assertions.assertTrue(powerLossErr.getContextSummary().contains("faultKind=POWER_LOSS"),
					"诊断摘要应记录 POWER_LOSS 故障类别: " + powerLossErr.getContextSummary());
		}
	}

	/**
	 * SQLite 式第 k 切点穷举故障循环（正例）：幂等事务表 + WAL 恢复的加固跨服转账链路，
	 * 在 TIMEOUT / COMMITTED_BUT_TIMEOUT / POWER_LOSS 全部 3 × 4 = 12 个确定性故障切点 100% 总账守恒通过。
	 */
	@Test
	public void testExhaustiveFaultCampaignHardenedIdempotentFlowPassesAllCutPoints() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED + 3L);
		long playerId = 200_002L;

		try (DeterministicClusterSim cluster = DeterministicClusterSim.open(seed).withDefaultTopology()) {
			AtomicReference<CrossTransferSim> simRef = new AtomicReference<>();
			HostPersistenceAndFaultAdapter faultSpi = new HostPersistenceAndFaultAdapter(
					() -> {
						cluster.crashAndColdBoot("GameServer-1");
						CrossTransferSim sim = simRef.get();
						if (sim != null) {
							sim.onNodePowerLoss();
						}
					});
			ExhaustiveFaultCampaign campaign = new ExhaustiveFaultCampaign(faultSpi);

			for (String faultKind : List.of(
					HostPersistenceAndFaultAdapter.FAULT_TIMEOUT,
					HostPersistenceAndFaultAdapter.FAULT_COMMITTED_BUT_TIMEOUT,
					HostPersistenceAndFaultAdapter.FAULT_POWER_LOSS)) {
				String txId = "TX-HARDENED-" + faultKind;
				ExhaustiveFaultCampaign.CampaignSummary summary = campaign.runExhaustive(
						seed,
						playerId,
						faultKind,
						pass -> simRef.set(new CrossTransferSim(cluster, true, true)),
						() -> simRef.get().executeTransfer(txId, 100L),
						() -> simRef.get().retryAfterFault(txId, 100L),
						() -> simRef.get().assertLedgerConserved());

				Assertions.assertEquals(4, summary.totalCutPoints(), "Pass 0 应精确录制 4 个副作用切点");
				Assertions.assertEquals(4, summary.executedPasses(), faultKind + " 必须穷举完所有 4 个切点");
				Assertions.assertEquals(
						List.of("DEDUCT_LOCAL_GOLD", "RPC_CREDIT_CROSS_SERVER", "SAVE_MAIN_SNAPSHOT", "WRITE_STANDALONE_AUDIT_LOG"),
						summary.cutPointLabels());
			}
		}
	}

	/**
	 * 验证 HostPersistenceAndFaultAdapter 真实 CBOR+Snappy 快照编解码往返，以及 PRODUCTION/PRESSURE 下两大 S6 适配器的 Fail-Closed 门禁。
	 */
	@Test
	public void testHostPersistenceAndFaultAdapterSnapshotRoundTripAndFailClosed() {
		long playerId = SWARM_SANDBOX_BASE_ID + 5L;
		HostPersistenceAndFaultAdapter faultAdapter = new HostPersistenceAndFaultAdapter();
		HostSwarmConfigAdapter swarmAdapter = new HostSwarmConfigAdapter();

		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, DEFAULT_SEED + 5L, BASE_CLOCK_MILLIS)) {
			initializeShopSandbox(ctx);
			byte[] encoded = faultAdapter.encodeSnapshot(playerId);
			Assertions.assertTrue(encoded.length > 0, "快照编码字节流必须非空");
			Assertions.assertDoesNotThrow(() -> faultAdapter.decodeAndVerifySnapshot(playerId, encoded),
					"合规 CBOR+Snappy 快照应通过冷反序列化与内生不变量校验");
		}

		// 验证 PRODUCTION / PRESSURE 下全部入口 Fail-Closed
		for (RunMode forbiddenMode : List.of(RunMode.PRODUCTION, RunMode.PRESSURE)) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, forbiddenMode.name());
			ServerContext.getInstance().setRunMode();

			IllegalStateException swarmEx = Assertions.assertThrows(
					IllegalStateException.class,
					() -> swarmAdapter.applyMinimalLimits(DEFAULT_SEED, Map.of()),
					forbiddenMode + " 模式下 HostSwarmConfigAdapter 必须 Fail-Closed");
			Assertions.assertTrue(swarmEx.getMessage().contains("HOST_GUARD_MODE_FORBIDDEN"));

			IllegalStateException faultEx = Assertions.assertThrows(
					IllegalStateException.class,
					() -> faultAdapter.recordFaultCutPoints(() -> {
					}),
					forbiddenMode + " 模式下 HostPersistenceAndFaultAdapter 必须 Fail-Closed");
			Assertions.assertTrue(faultEx.getMessage().contains("HOST_GUARD_MODE_FORBIDDEN"));
		}
	}

	/**
	 * 验证零切点空场景必须 Fail-Closed 抛 NO_FAULT_CUT_POINTS_RECORDED，杜绝假绿灯。
	 */
	@Test
	public void testExhaustiveFaultCampaignFailClosedWhenZeroCutPointsRecorded() {
		HostPersistenceAndFaultAdapter faultSpi = new HostPersistenceAndFaultAdapter();
		ExhaustiveFaultCampaign campaign = new ExhaustiveFaultCampaign(faultSpi);
		IllegalStateException ex = Assertions.assertThrows(
				IllegalStateException.class,
				() -> campaign.runExhaustive(
						DEFAULT_SEED,
						200_099L,
						HostPersistenceAndFaultAdapter.FAULT_TIMEOUT,
						pass -> {
						},
						() -> {
						},
						() -> {
						},
						() -> {
						}));
		Assertions.assertTrue(ex.getMessage().contains("NO_FAULT_CUT_POINTS_RECORDED"),
				"零切点场景必须 Fail-Closed 报错: " + ex.getMessage());

		// AVS-02：Pass k 切点标签相对 Pass 0 发生漂移时必须 Fail-Closed 抛出 EXHAUSTIVE_FAULT_RECONCILIATION_FAILED（根因为 CUT_POINT_DRIFT_DETECTED）
		java.util.concurrent.atomic.AtomicInteger driftPassCounter = new java.util.concurrent.atomic.AtomicInteger();
		QualityInvariantError driftErr = Assertions.assertThrows(
				QualityInvariantError.class,
				() -> campaign.runExhaustive(
						DEFAULT_SEED + 10L,
						200_100L,
						HostPersistenceAndFaultAdapter.FAULT_TIMEOUT,
						pass -> driftPassCounter.set(pass),
						() -> {
							String label = driftPassCounter.get() == 0 ? "CUT_A" : "CUT_DRIFTED";
							HostPersistenceAndFaultAdapter.executeAtCutPoint(label, () -> {
							});
						},
						() -> {
						},
						() -> {
						}),
				"Pass k 切点标签相对 Pass 0 漂移必须 Fail-Closed 拒绝");
		Assertions.assertEquals(ExhaustiveFaultCampaign.CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
				driftErr.getInvariantCode());
		Assertions.assertTrue(driftErr.getContextSummary().contains("CUT_POINT_DRIFT_DETECTED"),
				"漂移异常诊断摘要必须包含 CUT_POINT_DRIFT_DETECTED: " + driftErr.getContextSummary());

		// AVS-04：业务链路将 InjectedCutPointFaultException 包装进 RuntimeException 时仍能沿异常链解包识别为预期注入故障
		ExhaustiveFaultCampaign.CampaignSummary wrappedSummary = campaign.runExhaustive(
				DEFAULT_SEED + 11L,
				200_101L,
				HostPersistenceAndFaultAdapter.FAULT_TIMEOUT,
				pass -> {
				},
				() -> {
					try {
						HostPersistenceAndFaultAdapter.executeAtCutPoint("WRAPPED_CUT_POINT", () -> {
						});
					} catch (RuntimeException inner) {
						throw new RuntimeException("simulated DAO/Future wrapper", inner);
					}
				},
				() -> {
				},
				() -> {
				});
		Assertions.assertEquals(1, wrappedSummary.totalCutPoints());
		Assertions.assertEquals(1, wrappedSummary.executedPasses());

		// R2-AVS-01：Pass 1 故障注入退栈过程中（如 try-with-resources close）触发 ArchitectureInvariantError 作为 suppressed 附着到注入故障上时，必须直接穿透，严禁被注入故障掩盖
		java.util.concurrent.atomic.AtomicInteger unwindPass = new java.util.concurrent.atomic.AtomicInteger();
		ArchitectureInvariantError unwindAie = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> campaign.runExhaustive(
						DEFAULT_SEED + 12L,
						200_102L,
						HostPersistenceAndFaultAdapter.FAULT_TIMEOUT,
						pass -> unwindPass.set(pass),
						() -> {
							try (AutoCloseable guard = () -> {
								if (unwindPass.get() > 0) {
									throw new ArchitectureInvariantError("MAILBOX_WRITE_VIOLATION", 200_102L, "unwinding breach");
								}
							}) {
								HostPersistenceAndFaultAdapter.executeAtCutPoint("UNWIND_CUT", () -> {
								});
							} catch (Exception e) {
								throw new RuntimeException(e);
							}
						},
						() -> {
						},
						() -> {
						}),
				"切点退栈触发 ArchitectureInvariantError 时绝不可被当作预期注入故障吞没");
		Assertions.assertEquals("MAILBOX_WRITE_VIOLATION", unwindAie.getInvariantCode());

		// R2-NA-06：多适配器交错非 LIFO 关闭后各实例 lastAppliedLimits 精确同步且绝不残留过期快照
		HostSwarmConfigAdapter adapterA = new HostSwarmConfigAdapter();
		HostSwarmConfigAdapter adapterB = new HostSwarmConfigAdapter();
		AutoCloseable h1 = null;
		AutoCloseable h2 = null;
		AutoCloseable h3 = null;
		try {
			h1 = adapterA.applyMinimalLimits(DEFAULT_SEED + 20L, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 1));
			h2 = adapterA.applyMinimalLimits(DEFAULT_SEED + 21L, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 2));
			h3 = adapterB.applyMinimalLimits(DEFAULT_SEED + 22L, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 3));
			h1.close();
			h1 = null;
			Assertions.assertEquals(2, adapterA.lastAppliedLimits().get(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM),
					"关闭 adapterA 外层 h1 时，adapterA 仍持有活跃内层 h2");
			h2.close();
			h2 = null;
			Assertions.assertTrue(adapterA.lastAppliedLimits().isEmpty(),
					"关闭 adapterA 全部句柄后，adapterA.lastAppliedLimits 必须归空而非回退到已关 h1");
			h3.close();
			h3 = null;
			Assertions.assertTrue(adapterA.lastAppliedLimits().isEmpty());
			Assertions.assertTrue(adapterB.lastAppliedLimits().isEmpty());
		} catch (Exception e) {
			Assertions.fail("多适配器交错非 LIFO 关闭不应抛异常: " + e.getMessage(), e);
		} finally {
			closeQuietly(h3);
			closeQuietly(h2);
			closeQuietly(h1);
		}
	}

	// ==================== 内部跨服转账 4 切点仿真模型 ====================

	/**
	 * 模拟跨服扣费转账 4 个副作用切点（本地扣费 -> 跨服加账 RPC -> 本地主表落盘 -> 独立审计表落盘）。
	 * {@code hardened == false} 时不记录幂等 txId 且不写 WAL；{@code hardened == true} 时基于持久化 txId 幂等表与 WAL 恢复保证全局总账守恒。
	 */
	/** 真实 DST 跨服加账 RPC 接口（运行在 CrossServer-1 节点上下文中） */
	public interface CrossCreditRpc {
		long credit(String txId, long amount);
	}

	private static final class CrossTransferSim {
		private static final long INITIAL_TOTAL = 1_000L;
		private static final String MEM_KEY_LOCAL_GOLD = "localGold";

		private final DeterministicClusterSim cluster;
		private final boolean hardened;
		private final boolean localDeductGuarded;
		private long localDbGold = INITIAL_TOTAL;
		private long crossDbBalance = 0L;
		private final Set<String> crossCommittedTxIds = new HashSet<>();
		private final Set<String> localAuditTxIds = new HashSet<>();
		private final Map<String, Long> pendingWal = new HashMap<>();

		private CrossTransferSim(DeterministicClusterSim cluster, boolean hardened, boolean localDeductGuarded) {
			this.cluster = cluster;
			this.hardened = hardened;
			this.localDeductGuarded = localDeductGuarded;
			this.cluster.node("GameServer-1").putMemory(MEM_KEY_LOCAL_GOLD, INITIAL_TOTAL);
			this.cluster.node("CrossServer-1").registerService(CrossCreditRpc.class, (txId, amount) -> {
				if (hardened) {
					if (crossCommittedTxIds.add(txId)) {
						crossDbBalance += amount;
					}
				} else {
					crossDbBalance += amount;
				}
				return crossDbBalance;
			});
		}

		private long readLocalMemoryGold() {
			Long val = cluster.node("GameServer-1").getMemory(MEM_KEY_LOCAL_GOLD);
			return val == null ? localDbGold : val;
		}

		private void writeLocalMemoryGold(long value) {
			cluster.node("GameServer-1").putMemory(MEM_KEY_LOCAL_GOLD, value);
		}

		void executeTransfer(String txId, long amount) {
			// 切点 1：GameServer-1 易失内存扣费（加固/防重模式同步落盘 WAL 以便断电对账）
			HostPersistenceAndFaultAdapter.executeAtCutPoint("DEDUCT_LOCAL_GOLD", () -> {
				if (hardened || localDeductGuarded) {
					if (pendingWal.containsKey(txId) || localAuditTxIds.contains(txId)) {
						return;
					}
					pendingWal.put(txId, amount);
				}
				writeLocalMemoryGold(readLocalMemoryGold() - amount);
			});

			// 切点 2：通过真实 DeterministicRpcTransport 跨节点调用 CrossServer-1 加账
			HostPersistenceAndFaultAdapter.executeAtCutPoint("RPC_CREDIT_CROSS_SERVER", () -> {
				cluster.runAsNode("GameServer-1", () -> {
					CrossCreditRpc proxy = cluster.rpcTransport().resolveProxy(
							CrossCreditRpc.class,
							cn.game.core.net.rpc.CallType.PointToPoint,
							"CrossServer-1",
							cn.game.util.ServerType.Cross,
							0L);
					proxy.credit(txId, amount);
				});
			});

			// 切点 3：主表持久化落盘
			HostPersistenceAndFaultAdapter.executeAtCutPoint("SAVE_MAIN_SNAPSHOT", () -> {
				localDbGold = readLocalMemoryGold();
			});

			// 切点 4：独立审计表写入并清理 WAL
			HostPersistenceAndFaultAdapter.executeAtCutPoint("WRITE_STANDALONE_AUDIT_LOG", () -> {
				localAuditTxIds.add(txId);
				pendingWal.remove(txId);
			});
		}

		void onNodePowerLoss() {
			// GameServer-1 易失内存已被 cluster.crashAndColdBoot("GameServer-1") 真实销毁，冷启后仅从持久化主表恢复
			writeLocalMemoryGold(localDbGold);
		}

		void retryAfterFault(String txId, long amount) {
			if (!hardened) {
				// 脆弱实现盲目重发整条转账链路（即使本地有 WAL 防重，但远端无 txId 幂等，重试会在第 2/4 切点触发双花）
				if ((readLocalMemoryGold() >= amount || pendingWal.containsKey(txId)) && !localAuditTxIds.contains(txId)) {
					executeTransfer(txId, amount);
				}
				return;
			}
			// 加固实现：先检查 WAL 与跨服幂等表执行补偿对账，再确保未完成事务幂等收敛到终态
			if (localAuditTxIds.contains(txId)) {
				localDbGold = INITIAL_TOTAL - crossDbBalance;
				writeLocalMemoryGold(localDbGold);
				pendingWal.remove(txId);
				return;
			}
			boolean crossCommitted = crossCommittedTxIds.contains(txId);
			if (crossCommitted) {
				// 远端已确认入账：直接收敛本地主表并补齐审计表，绝不重复跨服加账
				localDbGold = INITIAL_TOTAL - crossDbBalance;
				writeLocalMemoryGold(localDbGold);
				localAuditTxIds.add(txId);
				pendingWal.remove(txId);
			} else if (pendingWal.containsKey(txId)) {
				// 远端未入账但本地扣过 WAL：先回滚内存到持久化基线，再完整幂等重试一次
				writeLocalMemoryGold(localDbGold);
				pendingWal.remove(txId);
				executeTransfer(txId, amount);
			} else {
				// 切点 1 之前失败，尚未产生任何副作用：安全重试一次
				executeTransfer(txId, amount);
			}
		}

		void assertLedgerConserved() {
			long localMemGold = readLocalMemoryGold();
			long persistedTotal = localDbGold + crossDbBalance;
			if (persistedTotal != INITIAL_TOTAL) {
				throw new AssertionError("全局持久化总账不守恒: localDbGold=" + localDbGold
						+ ", crossDbBalance=" + crossDbBalance
						+ ", persistedTotal=" + persistedTotal
						+ ", expected=" + INITIAL_TOTAL);
			}
			if (localMemGold != localDbGold) {
				throw new AssertionError("本地内存与持久化主表不一致: localMemoryGold=" + localMemGold
						+ ", localDbGold=" + localDbGold);
			}
			if (localDbGold < 0L || crossDbBalance < 0L) {
				throw new AssertionError("账户出现非法负余额: localDbGold=" + localDbGold
						+ ", crossDbBalance=" + crossDbBalance);
			}
		}
	}

	private static void closeQuietly(AutoCloseable handle) {
		if (handle != null) {
			try {
				handle.close();
			} catch (Exception e) {
				log.warn("Swarm 测试清理关闭句柄失败", e);
			}
		}
	}

	// ==================== 商店辅助方法 ====================

	private record ShopQuotaSample(int shopId, int itemId, int costResourceId) {
	}

	private static void initializeShopSandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(player -> {
			ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
			PlayerWriteGuard.run(player, () -> {
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Shop);
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Passport);
				player.getShopModule().handleEvent(new PlayerEvent(EventTypeEnum.LoginFinish, player));
			});
		});
	}

	private static ShopQuotaSample findMultiQuotaShopItem(PlayerStatefulContext ctx) {
		final ShopQuotaSample[] holder = new ShopQuotaSample[1];
		ctx.runInMailbox(player -> {
			ShopModule shopModule = player.getShopModule();
			for (ShopConfig shopCfg : ShopManager.instance().list()) {
				if (shopCfg == null || shopCfg.ID == 17) {
					continue;
				}
				List<ShopItem> items = shopModule.getShopItems(shopCfg.ID);
				if (items == null) {
					continue;
				}
				for (ShopItem item : items) {
					ShopItemConfig cfg = ShopItemManager.instance().getNullable(item.getItemId());
					if (cfg == null || cfg.ShopItemQuota <= 1 || cfg.PurchaseParameter == null || cfg.PurchaseParameter.length < 3) {
						continue;
					}
					if (cfg.PurchaseParameter[0] != 1 || cfg.PurchaseParameter[2] <= 0) {
						continue;
					}
					if (cfg.UnlockCondition > 0 && !PlayerHelper.checkCondition(player, cfg.UnlockCondition)) {
						continue;
					}
					if (cfg.BuyCondition > 0 && !PlayerHelper.checkCondition(player, cfg.BuyCondition)) {
						continue;
					}
					int costId = cfg.PurchaseParameter[1];
					int type = ItemHelper.getGoodsType(costId);
					if (type != GoodsTypeEnum.Resource.getId() && type != GoodsTypeEnum.Item.getId()) {
						continue;
					}
					holder[0] = new ShopQuotaSample(shopCfg.ID, cfg.ID, costId);
					return;
				}
			}
		});
		Assertions.assertNotNull(holder[0], "正式配表应存在原限购大于 1 的资源付费商品以验证 Swarm 压缩加速效应");
		return holder[0];
	}

	private static Map<Integer, Integer> capturePositiveShopQuotas() {
		Map<Integer, Integer> snapshot = new LinkedHashMap<>();
		for (ShopItemConfig cfg : ShopItemManager.instance().list()) {
			if (cfg != null && cfg.ShopItemQuota > 0) {
				snapshot.put(cfg.ID, cfg.ShopItemQuota);
			}
		}
		return snapshot;
	}

	private static void assertConfigRestored(
			Map<Integer, Integer> originalQuotas,
			int originalBoxAdvertNum,
			int originalHeishiFreeRefresh) {
		Assertions.assertEquals(originalBoxAdvertNum, GlobalConst.BoxAdvertNum, "GlobalConst.BoxAdvertNum 未无损还原");
		Assertions.assertEquals(originalHeishiFreeRefresh, GlobalConst.HeishiFreeRefresh,
				"GlobalConst.HeishiFreeRefresh 未无损还原");
		for (ShopItemConfig cfg : ShopItemManager.instance().list()) {
			if (cfg != null && originalQuotas.containsKey(cfg.ID)) {
				Assertions.assertEquals(originalQuotas.get(cfg.ID), cfg.ShopItemQuota,
						"ShopItemConfig.ShopItemQuota 未无损还原 itemId=" + cfg.ID);
			}
		}
	}

	private static void ensureValidBoxRandomConfig() {
		int[][] current = GlobalConst.BoxRandomId;
		boolean valid = current != null && current.length > 0;
		if (valid) {
			for (int[] row : current) {
				if (row == null || row.length < 2 || RandomGivenManager.instance().getNullable(row[1]) == null) {
					valid = false;
					break;
				}
			}
		}
		if (!valid) {
			Collection<RandomGivenConfig> all = RandomGivenManager.instance().list();
			RandomGivenConfig fallback = all.stream().findFirst()
					.orElseThrow(() -> new IllegalStateException("RandomGivenManager 配表为空"));
			GlobalConst.BoxRandomId = new int[][] { { 0, fallback.ID } };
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
