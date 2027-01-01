package cn.game.games.core.guard;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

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
import cn.game.games.core.guard.host.HostStandaloneTableSimStore;
import cn.game.games.core.guard.host.ViewFieldLivenessTracker;
import cn.game.games.core.guard.mutation.MutationExecutionWatchdog;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerExpLevelPush_01100050;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;

/**
 * Batch C（领域 2 & 领域 3）测试引擎、净室隔离、看门狗、套利扫描、独立分表仿真库、视图活性与经验折叠专项回归套件。
 */
@Isolated
public class ZeroBugBatchCEngineRegressionTest {

	enum SamplePhase {
		NONE, ACTIVE
	}

	record RichView(byte[] mask, Optional<String> note, BitSet flags, SamplePhase phase) {
	}

	public static class SampleSimRow implements DbEntity {
		private static final long serialVersionUID = 1L;
		private long id;
		private long playerId;
		private String value;
		private int beforeSaveCalls;

		public SampleSimRow() {
		}

		public SampleSimRow(long id, long playerId, String value) {
			this.id = id;
			this.playerId = playerId;
			this.value = value;
		}

		public long getId() {
			return id;
		}

		public void setId(long id) {
			this.id = id;
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}

		public String getValue() {
			return value;
		}

		public void setValue(String value) {
			this.value = value;
		}

		public int getBeforeSaveCalls() {
			return beforeSaveCalls;
		}

		public void setBeforeSaveCalls(int beforeSaveCalls) {
			this.beforeSaveCalls = beforeSaveCalls;
		}

		@Override
		public void beforeSave() {
			this.beforeSaveCalls++;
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
			return SampleSimMapper.class;
		}
	}

	interface SampleSimMapper {
	}

	@Test
	void testCleanRoomBlocksDecoyImportModuleGetterZeroExecLambdaNullTautologyAndFindField() {
		CleanRoomIsolationPolicy policy = new CleanRoomIsolationPolicy(
				Set.of("cn.game.games.net.game.module.shop.ShopModule"),
				Set.of("cn.game.games.net.game.module.shop"),
				true,
				true);

		// 1. Decoy safe import must NOT exempt player.getShopModule()
		String decoyBypass = """
				package cn.game.demo;
				import com.safe.ShopModule;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class DecoyBypassTest {
				    @Test
				    void t(cn.game.games.cache.entity.Player player) {
				        var m = player.getShopModule();
				        Assertions.assertNotNull(m);
				    }
				}
				""";
		List<CleanRoomViolation> v1 = CleanRoomIsolationVerifier.verifySource("DecoyBypassTest.java", decoyBypass, policy);
		Assertions.assertTrue(v1.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"安全包同名诱饵导入不得豁免 player.getShopModule() 隔离拦截: " + v1);

		// 2. Zero-exec forEach/ifPresent callback must NOT satisfy non-empty assertion check
		String zeroExecCallback = """
				package cn.game.demo;
				import java.util.List;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class ZeroExecTest {
				    @Test
				    void t() {
				        List.<Integer>of().forEach(x -> Assertions.assertEquals(1, x));
				    }
				}
				""";
		List<CleanRoomViolation> v2 = CleanRoomIsolationVerifier.verifySource("ZeroExecTest.java", zeroExecCallback, policy);
		Assertions.assertTrue(v2.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"空集合 forEach 回调不得冒充必执行断言: " + v2);

		// 3. assertNull(null) & findField reflection backdoor must be blocked
		String nullAndFindField = """
				package cn.game.demo;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class NullAndReflectTest {
				    @Test
				    void t() {
				        Object f = org.springframework.util.ReflectionUtils.findField(String.class, "value");
				        Assertions.assertNull((Object) null);
				    }
				}
				""";
		List<CleanRoomViolation> v3 = CleanRoomIsolationVerifier.verifySource("NullAndReflectTest.java", nullAndFindField, policy);
		Assertions.assertTrue(v3.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"ReflectionUtils.findField 必须被反射后门门禁拦截: " + v3);
		Assertions.assertTrue(v3.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"assertNull((Object) null) 恒真断言必须被空壳门禁拦截: " + v3);
	}

	@Test
	void testWatchdogTeardownPauseSuppressesCheckDeadlineWhilePreservingTimedOutLatch() throws Exception {
		MutationExecutionWatchdog.arm(60L);
		try {
			try { Thread.sleep(120L); } catch (InterruptedException ignored) {}
			Assertions.assertTrue(MutationExecutionWatchdog.isTimedOut(), "超时后 isTimedOut 应为 true");
			MutationExecutionWatchdog.pauseTimerKeepTimedOutLatch();
			// Teardown 期间调用变异类方法触发 checkDeadline() 不得再抛 MutationTimeoutError
			Assertions.assertDoesNotThrow(MutationExecutionWatchdog::checkDeadline,
					"pauseTimerKeepTimedOutLatch 后 teardown 阶段 checkDeadline 不得中断清理");
			Assertions.assertTrue(MutationExecutionWatchdog.isTimedOut(), "仍须保留 TIMED_OUT 锁存态");
		} finally {
			boolean timedOut = MutationExecutionWatchdog.disarm();
			Assertions.assertTrue(timedOut, "外层 disarm 必须准确返回 TIMED_OUT=true");
		}
	}

	@Test
	void testConfigEconomicArbitrageMultiOutputBundleCrossShopCycle() {
		int gold = Asset.gold.ID;
		int diamond = Asset.diamond.ID;
		int partA = 399_001;
		int partB = 399_002;
		// 商店1：100 金币买 (partA + partB)；两者分解各得 60 钻石 -> 合计 120 钻石；商店2：100 钻石买 100 金币 -> 跨店 1.2x 套利环
		List<ShopRuleInput> shops = List.of(
				new ShopRuleInput("Shop#BundleCross", true, false, gold, 100L, 0, 1, true,
						List.of(new int[] { partA, 1 }, new int[] { partB, 1 })),
				new ShopRuleInput("Shop#DiaToGold", true, false, diamond, 100L, 0, 1, true,
						List.of(new int[] { gold, 100 })));
		List<ConversionEdge> edges = List.of(
				new ConversionEdge("DecompA", EdgeKind.ITEM_DECOMPOSE, partA, 1L, diamond, 60L, true),
				new ConversionEdge("DecompB", EdgeKind.ITEM_DECOMPOSE, partB, 1L, diamond, 60L, true));

		ScanReport report = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(shops, edges);
		Assertions.assertTrue(report.violations().stream().anyMatch(v -> v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE),
				"多产出组合礼包跨店兑换正收益环必须被超边精准检出: " + report.violations());
	}

	@Test
	void testHostStandaloneTableSimStoreStrictInsertUpdateBeforeSaveAndSelectByPk() {
		long ownerId = 900_000_880_001L;
		try (HostStandaloneTableSimStore store = HostStandaloneTableSimStore.install()) {
			SampleSimRow row1 = new SampleSimRow(1001L, ownerId, "v1");
			// 1. updateByPrimaryKey on non-existent row MUST return 0 (no phantom upsert)
			Object updatedMissing = store.invokeSync(SampleSimMapper.class, MapperConstant.updateByPrimaryKey, row1);
			Assertions.assertEquals(0, updatedMissing);
			Assertions.assertEquals(0, store.rowCount(SampleSimMapper.class, ownerId));

			// 2. insert triggers beforeSave() and enforces PK uniqueness
			Assertions.assertEquals(Integer.valueOf(1), store.invokeSync(SampleSimMapper.class, MapperConstant.insert, row1));
			Assertions.assertEquals(1, store.rowCount(SampleSimMapper.class, ownerId));
			SampleSimRow loaded1 = store.invokeSync(SampleSimMapper.class, MapperConstant.selectByPrimaryKey, 1001L);
			Assertions.assertNotNull(loaded1);
			Assertions.assertEquals("v1", loaded1.getValue());
			Assertions.assertEquals(1, loaded1.getBeforeSaveCalls(), "insert 必须先调用 entity.beforeSave()");

			Assertions.assertThrows(IllegalStateException.class,
					() -> store.invokeSync(SampleSimMapper.class, MapperConstant.insert, new SampleSimRow(1001L, ownerId, "dup")),
					"重复主键 insert 必须抛 DUPLICATE_PRIMARY_KEY");

			// 3. updateByPrimaryKey on existing row updates cleanly
			row1.setValue("v2");
			Assertions.assertEquals(Integer.valueOf(1), store.invokeSync(SampleSimMapper.class, MapperConstant.updateByPrimaryKey, row1));
			SampleSimRow loaded2 = store.invokeSync(SampleSimMapper.class, MapperConstant.selectByPrimaryKey, 1001L);
			Assertions.assertEquals("v2", loaded2.getValue());
			Assertions.assertEquals(2, loaded2.getBeforeSaveCalls());
		}
	}

	@Test
	void testViewFieldLivenessHandlesOptionalBitSetEnumDefaultAndByteArrayTransitions() {
		ViewFieldLivenessTracker<RichView> tracker = new ViewFieldLivenessTracker<>(RichView.class);
		tracker.observe(new RichView(new byte[0], Optional.empty(), new BitSet(), SamplePhase.NONE));
		Assertions.assertEquals(Set.of("mask", "note", "flags", "phase"), tracker.getUnpopulatedFields(),
				"空 byte[]、Optional.empty()、空 BitSet、默认 Enum(ordinal=0) 均不得被误判为已激活字段");
		Assertions.assertThrows(QualityInvariantError.class, () -> tracker.assertAllFieldsLive("rich-dead"));

		BitSet activeBits = new BitSet();
		activeBits.set(2);
		tracker.observe(new RichView(new byte[] { 1, 2 }, Optional.of("ok"), activeBits, SamplePhase.ACTIVE));
		Assertions.assertDoesNotThrow(() -> tracker.assertAllFieldsLive("rich-live"));
	}

	@Test
	void testHostInventoryViewHelperDoesNotDoubleAddExpWhenExpLevelPushPresent() {
		int expId = Asset.playerExp.ID;
		InventoryClientView before = new InventoryClientView(Map.of(expId, 100L), Map.of());
		PlayerExpLevelPush_01100050.Builder expPushBuilder = PlayerExpLevelPush_01100050.newBuilder();
		expPushBuilder.getExpLevelBuilder().setId(expId).setLevel(2).setExp(150);
		PlayerExpLevelPush_01100050 expPush = expPushBuilder.build();
		RewardInfo expReward = RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(expId).setCount(50).build())
				.build();
		ProtocolDispatchResult dispatch = new ProtocolDispatchResult(0x15000003, 0, null, List.of(expPush));

		InventoryClientView after = HostInventoryViewHelper.foldDispatchResult(before, dispatch, List.of(expReward));
		Assertions.assertEquals(150L, after.assetCount(expId),
				"PlayerExpLevelPush_01100050 已同步绝对经验值时，responseRewards 中的同 ID 经验不得再次累加导致双倍经验");
	}
}