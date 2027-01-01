package cn.game.games.core.guard;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.google.protobuf.ByteString;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomViolation;
import cn.game.games.core.guard.cleanroom.CleanRoomViolationKind;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ConversionEdge;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.EdgeKind;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ScanReport;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ShopRuleInput;
import cn.game.games.core.guard.config.ConfigEconomicArbitrageScanner.ViolationCode;
import cn.game.games.core.guard.host.HostInventoryViewHelper;
import cn.game.games.core.guard.host.HostInventoryViewHelper.InventoryClientView;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.host.HostStandaloneTableSimStore;
import cn.game.games.core.guard.host.HostSwarmConfigAdapter;
import cn.game.games.core.guard.host.ViewFieldLivenessTracker;
import cn.game.games.core.guard.mutation.MutationTimeoutError;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.gm.acceptance.AcceptanceCaseResult;
import cn.game.games.net.game.gm.acceptance.AcceptanceContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;

/**
 * Round 2 Batch C（Domain 2 静态/变异引擎 + Domain 3 PBT/重放/宿主 SPI）定向回归测试。
 */
@Isolated
public class ZeroBugR2BatchCEngineAndPbtRegressionTest {

	interface SimMapperA {
	}

	public static final class TrackedSimEntity implements DbEntity {
		private long id;
		private long playerId;
		private int beforeSaveCalls;

		public TrackedSimEntity() {
		}

		public TrackedSimEntity(long id, long playerId) {
			this.id = id;
			this.playerId = playerId;
		}

		@Override
		public Object primaryKey() {
			return id;
		}

		@Override
		public long ownerId() {
			return playerId;
		}

		@Override
		public Class<?> getMapperClass() {
			return SimMapperA.class;
		}

		@Override
		public void beforeSave() {
			beforeSaveCalls++;
		}

		public int getBeforeSaveCalls() {
			return beforeSaveCalls;
		}
	}

	record ContainerLivenessView(
			List<Integer> nums,
			Map<Integer, Integer> counts,
			int[] arr,
			char ch,
			ByteString bytes,
			OptionalInt optInt,
			OptionalLong optLong,
			OptionalDouble optDouble,
			String text) {
	}

	@Test
	void testCleanRoomBlocksHostReflectUtilVarShadowingAnonClassCastAndEmptyTimeout() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule"),
				Set.of("cn.game.games.net.game.module.shop"));

		String hostReflectSrc = """
				package cn.game.demo;
				import cn.game.util.reflect.Invokers;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class T1 {
					@Test void t() throws Exception {
						Object res = Invokers.invokePublic(new Object(), "toString");
						Assertions.assertNotNull(res);
					}
				}
				""";
		List<CleanRoomViolation> v1 = CleanRoomIsolationVerifier.verifySource("T1.java", hostReflectSrc, policy);
		Assertions.assertTrue(v1.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"cn.game.util.reflect.Invokers 必须被拦截: " + v1);

		String varShadowSrc = """
				package cn.game.demo;
				import org.junit.jupiter.api.Test;
				public class T2 {
					static class Fake { void assertTrue(boolean b) {} }
					@Test void t() {
						Fake Assertions = new Fake();
						Assertions.assertTrue(false);
					}
				}
				""";
		List<CleanRoomViolation> v2 = CleanRoomIsolationVerifier.verifySource("T2.java", varShadowSrc, policy);
		Assertions.assertTrue(v2.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"局部变量名 Assertions 遮蔽静态类必须被拦截: " + v2);

		String anonClassSrc = """
				package cn.game.demo;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class T3 {
					@Test void t() {
						int x = 1;
						Runnable r = new Runnable() {
							@Override public void run() { Assertions.assertEquals(2, x); }
						};
					}
				}
				""";
		List<CleanRoomViolation> v3 = CleanRoomIsolationVerifier.verifySource("T3.java", anonClassSrc, policy);
		Assertions.assertTrue(v3.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"未执行匿名类体内的断言不得被算作有效断言: " + v3);

		String emptyTimeoutSrc = """
				package cn.game.demo;
				import java.time.Duration;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class T4 {
					@Test void t() {
						Assertions.assertTimeout(Duration.ofSeconds(1), () -> {});
					}
				}
				""";
		List<CleanRoomViolation> v4 = CleanRoomIsolationVerifier.verifySource("T4.java", emptyTimeoutSrc, policy);
		Assertions.assertTrue(v4.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"空体 assertTimeout 必须被判为空壳断言: " + v4);

		String castInvokeSrc = """
				package cn.game.demo;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class T5 {
					@Test void t(Object m, Object target) throws Exception {
						Object r = ((java.lang.reflect.Method) m).invoke(target);
						Assertions.assertNotNull(r);
					}
				}
				""";
		List<CleanRoomViolation> v5 = CleanRoomIsolationVerifier.verifySource("T5.java", castInvokeSrc, policy);
		Assertions.assertTrue(v5.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"((Method) m).invoke(...) 必须被识别为反射后门: " + v5);
	}

	@Test
	void testAcceptanceContextRethrowsMutationTimeoutPreservesCauseAndAvoidsWarningDuplication() {
		AcceptanceContext ctx = new AcceptanceContext(null, AcceptanceRunMode.ALL, "", 100, List.of("BRANCH_UNCOVERED"));
		Assertions.assertThrows(MutationTimeoutError.class, () ->
				ctx.executeContractCase("C-TIMEOUT", "timeout", () -> {
					throw new MutationTimeoutError("simulated watchdog timeout");
				}));

		ArchitectureInvariantError inv = new ArchitectureInvariantError("TEST_INV", 1L, "ctx");
		ctx.executeContractCase("C-INV", "inv", () -> {
			throw inv;
		});
		List<AcceptanceCaseResult> resList = ctx.getResults();
		Assertions.assertEquals(1, resList.size());
		Assertions.assertSame(inv, resList.get(0).getFailureThrowable(),
				"AcceptanceCaseResult 必须保留原始 ArchitectureInvariantError 因果链");

		ctx.executeMatrixRow("M-1", "ShopItem", 1, "B1",
				() -> {},
				() -> Map.of("errorCode", 0),
				r -> Assertions.fail("config expectation failed"));
		AcceptanceCaseResult matrixRes = ctx.getResults().get(1);
		Assertions.assertEquals("[CODE_DEFECT]", matrixRes.getDefectCategory(),
				"阶段4业务 AssertionError 不得被关键字误判为 [CONFIG_DEFECT]");

		ModuleAcceptanceReport r1 = ctx.buildReport(0x15, "shop", "Shop", 10L);
		ModuleAcceptanceReport r2 = ctx.buildReport(0x15, "shop", "Shop", 10L);
		Assertions.assertEquals(r1.getWarnings().size(), r2.getWarnings().size(),
				"重复调用 buildReport 不得污染 warnings 导致 UNCOVERED_BRANCH 重复追加");
	}

	@Test
	void testArbitrageScannerExactBundleUnitRateAvoidsScalingFalsePositiveAndTruncationFalseNegative() {
		int coinA = 100001;
		int coinB = 100002;
		int itemX = 200001;
		int itemY = 200002;
		// 10000 coinA 买 1 itemX + 1 itemY；itemX 分解产 1 coinB，itemY 无产出 -> combinedYield=1.0, rate=1/10000=0.0001
		// 反向 1 coinB 买 5000 coinA -> 乘积 = 0.5 < 1.0，绝不是套利环；旧 Math.max(1, round(yield*1000)) 不会误放大，
		// 再测 1 coinA 买 1 itemX(产 0.0001 coinB) + 1 itemY(产 0.0001 coinB) = 0.0002，反向 1 coinB -> 2000 coinA（乘积 0.4 < 1.0）
		// 旧代码 scaledOut=max(1, round(0.2))=1, scaledIn=1000 -> rate=0.001 -> 0.001*2000=2.0 误报套利！
		List<ShopRuleInput> safeShops = List.of(
				new ShopRuleInput("Shop#TinyBundle", true, false, coinA, 1L, 0, 0, true,
						List.of(new int[] { itemX, 1 }, new int[] { itemY, 1 })),
				new ShopRuleInput("Shop#Reverse", true, false, coinB, 1L, 0, 0, true,
						List.of(new int[] { coinA, 2000 })));
		List<ConversionEdge> tinyEdges = List.of(
				new ConversionEdge("DecompX", EdgeKind.ITEM_DECOMPOSE, itemX, 10000L, coinB, 1L, true),
				new ConversionEdge("DecompY", EdgeKind.ITEM_DECOMPOSE, itemY, 10000L, coinB, 1L, true));
		ScanReport safeReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(safeShops, tinyEdges);
		Assertions.assertTrue(safeReport.isClean(),
				"精确浮点汇率 0.0002 * 2000 = 0.4 < 1.0 不应被整数缩放误差误报为套利环: " + safeReport.violations());
	}

	@Test
	void testSimStoreOwnerIsolationAtomicInsertBatchAndSingleBeforeSaveViaDao() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		long ownerA = 900_000_991_001L;
		long ownerB = 900_000_991_002L;
		try (HostStandaloneTableSimStore store = HostStandaloneTableSimStore.install()) {
			TrackedSimEntity rowA = new TrackedSimEntity(10L, ownerA);
			TrackedSimEntity rowB = new TrackedSimEntity(20L, ownerB);

			// 通过 DAO.insert 写入应只触发 1 次 beforeSave()（而非 DAO 与 SimStore 双重调用）
			DAO.insert(rowA);
			Assertions.assertEquals(1, rowA.getBeforeSaveCalls(), "DAO.insert 经 SimStore 应仅触发 1 次 beforeSave()");

			DAO.insert(rowB);
			// 指定 ownerA 查询 ownerB 的主键 20L 必须返回 null（禁止跨玩家串读）
			Object crossRead = store.executeAsync(ownerA, SimMapperA.class, MapperConstant.selectByPrimaryKey, 20L).result();
			Assertions.assertNull(crossRead, "指定 ownerId>0 时 selectByPrimaryKey 禁止越权读取其他玩家行");

			// 指定 ownerA 删除 ownerB 的主键 20L 必须返回 0 且 ownerB 行完好
			Object crossDel = store.executeAsync(ownerA, SimMapperA.class, MapperConstant.deleteByPrimaryKey, 20L).result();
			Assertions.assertEquals(0, crossDel);
			Assertions.assertEquals(1, store.rowCount(SimMapperA.class, ownerB));

			// insertBatch 第二项主键冲突必须原子回滚，第一项不得半提交残留
			TrackedSimEntity batchOk = new TrackedSimEntity(30L, ownerA);
			TrackedSimEntity batchDup = new TrackedSimEntity(10L, ownerA);
			Assertions.assertThrows(IllegalStateException.class,
					() -> store.insertBatch(SimMapperA.class, List.of(batchOk, batchDup)));
			Assertions.assertEquals(1, store.rowCount(SimMapperA.class, ownerA),
					"insertBatch 遇到重复主键必须两阶段原子回滚，不得残留 batchOk");
		}
	}

	@Test
	void testViewFieldLivenessRecursiveContainersAndInventoryHelperMergesAndSkipsExp() {
		ViewFieldLivenessTracker<ContainerLivenessView> tracker = new ViewFieldLivenessTracker<>(ContainerLivenessView.class);
		tracker.observe(new ContainerLivenessView(
				List.of(0), Map.of(1, 0), new int[] { 0 }, '\0', ByteString.EMPTY,
				OptionalInt.of(0), OptionalLong.of(0L), OptionalDouble.of(0.0), null));
		// null -> "" 均属未填充，绝不能误判 text 为已激活
		tracker.observe(new ContainerLivenessView(
				List.of(0, 0), Map.of(2, 0), new int[] { 0, 0 }, '\0', ByteString.EMPTY,
				OptionalInt.empty(), OptionalLong.empty(), OptionalDouble.empty(), ""));
		Assertions.assertEquals(9, tracker.getUnpopulatedFields().size(),
				"全零容器/数组/null->空串/空ByteString/零Optional/NUL字符均必须保持未激活: " + tracker.getUnpopulatedFields());
		Assertions.assertThrows(QualityInvariantError.class, () -> tracker.assertAllFieldsLive("all-dead"));

		tracker.observe(new ContainerLivenessView(
				List.of(0, 7), Map.of(1, 5), new int[] { 0, 3 }, 'A', ByteString.copyFromUtf8("x"),
				OptionalInt.of(1), OptionalLong.of(2L), OptionalDouble.of(0.5), "ok"));
		Assertions.assertDoesNotThrow(() -> tracker.assertAllFieldsLive("all-live"));

		// HostInventoryViewHelper: 合并同 ID ItemInfo、忽略 Type==2 经验资产、同时处理同条 RewardInfo 中的 asset + item
		PlayerAllInfo allInfo = PlayerAllInfo.newBuilder()
				.addItems(ItemInfo.newBuilder().setId(300001).setCount(3))
				.addItems(ItemInfo.newBuilder().setId(300001).setCount(4))
				.build();
		InventoryClientView initView = HostInventoryViewHelper.extractFromAllInfo(allInfo);
		Assertions.assertEquals(7L, initView.itemCount(300001), "extractFromAllInfo 必须累加合并同 ID 道具槽位");

		RewardInfo combinedReward = RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(Asset.GuildExp.ID).setCount(50))
				.setItem(ItemInfo.newBuilder().setId(300001).setCount(2))
				.build();
		InventoryClientView folded = HostInventoryViewHelper.foldDispatchResult(
				initView, new ProtocolDispatchResult(0x15000003, 0, null, List.of()), List.of(combinedReward));
		Assertions.assertEquals(0L, folded.assetCount(Asset.GuildExp.ID), "Type==2 经验资产不得误折叠进货币余额表");
		Assertions.assertEquals(9L, folded.itemCount(300001), "同条 RewardInfo 同时含 asset 与 item 时 item 不得被 else-if 漏掉");
	}

	@Test
	void testFaultAdapterPrevalidatesKindReplayObservationStackNestedAndSwarmBlocksCrossThreadClose() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();

		// 1. 未知故障类型必须在 scenario 运行前直接 fail-fast
		HostPersistenceAndFaultAdapter faultAdapter = new HostPersistenceAndFaultAdapter();
		AtomicBoolean scenarioRan = new AtomicBoolean(false);
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> faultAdapter.runWithFaultAt(1, "TYPO_TIMEOUT", () -> scenarioRan.set(true)));
		Assertions.assertFalse(scenarioRan.get(), "非法 faultKind 必须在运行 scenario 前提前拦截");

		// 2. PlayerFlightRecorder 重放异常观测支持嵌套栈帧
		PlayerFlightRecorder.beginReplayFrameObservation();
		RuntimeException outerErr = new RuntimeException("outer");
		PlayerFlightRecorder.recordObservedDispatchFailure(outerErr);
		PlayerFlightRecorder.beginReplayFrameObservation();
		RuntimeException innerErr = new RuntimeException("inner");
		PlayerFlightRecorder.recordObservedDispatchFailure(innerErr);
		Assertions.assertSame(innerErr, PlayerFlightRecorder.endReplayFrameObservation());
		Assertions.assertSame(outerErr, PlayerFlightRecorder.endReplayFrameObservation());
		Assertions.assertNull(PlayerFlightRecorder.endReplayFrameObservation());

		// 3. HostSwarmConfigAdapter 禁止跨线程关闭 RestoreHandle
		HostSwarmConfigAdapter swarm = new HostSwarmConfigAdapter();
		AutoCloseable handle = swarm.applyMinimalLimits(42L, Map.of(HostSwarmConfigAdapter.KEY_BOX_ADVERT_NUM, 2));
		try {
			AtomicReference<Throwable> crossThreadErr = new AtomicReference<>();
			Thread other = new Thread(() -> {
				try {
					handle.close();
				} catch (Throwable t) {
					crossThreadErr.set(t);
				}
			});
			other.start();
			other.join(5000L);
			Assertions.assertNotNull(crossThreadErr.get(), "非持有线程关闭 Swarm RestoreHandle 必须报错");
			Assertions.assertTrue(crossThreadErr.get().getMessage().contains("SWARM_CROSS_THREAD_CLOSE_FORBIDDEN"));
		} finally {
			handle.close();
		}
	}
}