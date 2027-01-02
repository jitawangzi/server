package cn.game.games.core.guard;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.stereotype.Service;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.id.IdUtil;
import cn.game.core.id.SegmentIdService;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.guard.arch.ArchViolation;
import cn.game.games.core.guard.arch.ArchitectureBytecodeScanner;
import cn.game.games.core.guard.arch.GuardRuleId;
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
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostStandaloneTableSimStore;
import cn.game.games.core.guard.host.ViewFieldLivenessTracker;
import cn.game.games.core.guard.mutation.JUnit5ProbeRunner;
import cn.game.games.core.guard.mutation.MutationExecutionWatchdog;
import cn.game.games.core.guard.mutation.VerificationProbe;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.db.DbTask;
import cn.game.games.net.game.gm.acceptance.AcceptanceContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.util.DateUtil;
import cn.game.util.IntMapWrapper;
import cn.game.util.MapWrapper;
import cn.game.util.Rnd;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * Round 4 Batch 3（Domain 2 静态/动态引擎与验收平台 + Domain 3 宿主 Stateful/Host/Replay/View）专项回归测试。
 */
@Isolated
public class ZeroBugR4EngineAndPbtRegressionTest {

	public interface DummyR4Mapper {
	}

	public static class ZeroOwnerSimEntity implements DbEntity {
		private long id;
		private int val;

		public ZeroOwnerSimEntity() {}

		public ZeroOwnerSimEntity(long id, int val) {
			this.id = id;
			this.val = val;
		}

		public int getVal() {
			return val;
		}

		public void setVal(int val) {
			this.val = val;
		}

		@Override
		public Object primaryKey() {
			return id;
		}

		@Override
		public Class<?> getMapperClass() {
			return DummyR4Mapper.class;
		}

		@Override
		public long ownerId() {
			return 0L;
		}
	}

	/** 用于验证 D2-HIGH-04 与 D2-MED-05 字节码扫描规则的测试夹具 */
	@Service
	public static final class SyntheticR4ArchFixture {
		private final IntMapWrapper unsafeSingletonIntMap = new IntMapWrapper();
		private final MapWrapper unsafeSingletonMap = new MapWrapper();

		public void bypassSetCurrencyMap(CurrencyModule module) {
			module.setCurrencyMap(unsafeSingletonMap);
			unsafeSingletonIntMap.setValue(1, 2);
		}
	}

	/** 用于验证 D2-MED-03 @AfterEach 首个失败即刻撤防/暂停看门狗的内部探针夹具 */
	public static class AfterEachFailProbeFixture {
		static final AtomicBoolean SECOND_AFTER_EACH_SAW_WATCHDOG_PAUSED = new AtomicBoolean(false);

		@Test
		void passingBody() {
		}

		@AfterEach
		void failFirst() {
			throw new AssertionError("AFTER_EACH_FAILURE");
		}

		@AfterEach
		void verifyPaused() {
			// JUnit5ProbeRunner 按声明/名称顺序执行，无论谁先谁后，只要本类失败都应已撤防或未进入 TIMED_OUT
			SECOND_AFTER_EACH_SAW_WATCHDOG_PAUSED.set(!MutationExecutionWatchdog.isTimedOut());
		}
	}

	public record SimpleLivenessView(int gold, String tag) {
	}

	@BeforeAll
	static void initRuntime() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		ManagerHelper.init();
	}

	@AfterEach
	void tearDown() {
		Rnd.resetControlledRandom();
		DateUtil.resetTimeOffset();
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@Test
	void testD2Crit01InProcessAcceptanceKitProtectsProdAndInitializedSegmentService() throws Exception {
		Field segField = IdUtil.class.getDeclaredField("segmentService");
		segField.setAccessible(true);
		Object originalSeg = segField.get(null);
		try {
			// 1. 生产模式严禁覆写 segmentService
			SegmentIdService prodSentinel = new SegmentIdService();
			segField.set(null, prodSentinel);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			InProcessAcceptanceKit.ensureIdUtilInitialized();
			Assertions.assertSame(prodSentinel, segField.get(null),
					"PRODUCTION 模式下 ensureIdUtilInitialized 严禁覆写 IdUtil.segmentService");

			// 2. 非生产模式下已初始化（generators 非空）的 SegmentIdService 也不得被覆写
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			SegmentIdService initializedSeg = new SegmentIdService();
			Field genField = SegmentIdService.class.getDeclaredField("generators");
			genField.setAccessible(true);
			@SuppressWarnings("unchecked")
			Map<Object, Object> genMap = (Map<Object, Object>) genField.get(initializedSeg);
			genMap.put(IdUtil.IdType.PLAYER, new Object());
			segField.set(null, initializedSeg);
			InProcessAcceptanceKit.ensureIdUtilInitialized();
			Assertions.assertSame(initializedSeg, segField.get(null),
					"已初始化 generators 的真实 SegmentIdService 不得被兜底替身覆盖");

			// 3. segmentService == null 时安装兜底替身，且按 IdType.initialId 起跳
			segField.set(null, null);
			InProcessAcceptanceKit.ensureIdUtilInitialized();
			SegmentIdService fallback = (SegmentIdService) segField.get(null);
			Assertions.assertNotNull(fallback);
			Assertions.assertTrue(fallback.nextId(IdUtil.IdType.PLAYER) > IdUtil.IdType.PLAYER.getInitialId(),
					"PLAYER 兜底号段必须尊重 IdType.PLAYER.getInitialId()");
			Assertions.assertTrue(fallback.nextId(IdUtil.IdType.GUILD) > IdUtil.IdType.GUILD.getInitialId(),
					"GUILD 兜底号段必须尊重 IdType.GUILD.getInitialId()");
		} finally {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			segField.set(null, originalSeg);
		}
	}

	@Test
	void testD2High01To03AndMed01CleanRoomIsolationHardening() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(Set.of("pkg.ShopModule"), Set.of());

		// 1. D2-HIGH-01: 局部同名空壳 assertFakeNoop() 与 fail() 在 wildcard 静态导入下必须被拦截
		String localFakeAssertSource = """
				package cn.game.games.cleanroom.r4;
				import org.junit.jupiter.api.Test;
				import static org.junit.jupiter.api.Assertions.*;
				public class LocalFakeAssertTest {
					private static void assertFakeNoop(int x) {}
					@Test void t1() { assertFakeNoop(1); }
				}
				""";
		List<CleanRoomViolation> v1 = CleanRoomIsolationVerifier.verifySource("LocalFakeAssertTest.java", localFakeAssertSource, policy);
		Assertions.assertTrue(v1.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"局部空壳 assertFakeNoop() 不得借由 import static Assertions.* 混过空壳断言门禁: " + v1);

		String localFakeFailSource = """
				package cn.game.games.cleanroom.r4;
				import org.junit.jupiter.api.Test;
				import static org.junit.jupiter.api.Assertions.*;
				public class LocalFakeFailTest {
					private static void fail() {}
					@Test void t1() { fail(); }
				}
				""";
		List<CleanRoomViolation> vFail = CleanRoomIsolationVerifier.verifySource("LocalFakeFailTest.java", localFakeFailSource, policy);
		Assertions.assertTrue(vFail.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"局部伪造 fail() 必须被拦截: " + vFail);

		// 2. D2-HIGH-02: Hamcrest 2/3 参 MatcherAssert.assertThat 必须被识别为合法有效断言
		String hamcrestSource = """
				package cn.game.games.cleanroom.r4;
				import org.junit.jupiter.api.Test;
				import org.hamcrest.MatcherAssert;
				import org.hamcrest.Matchers;
				public class HamcrestValidTest {
					int actual = 1;
					@Test void t2() { MatcherAssert.assertThat(actual, Matchers.is(1)); }
					@Test void t3() { MatcherAssert.assertThat("ok", actual, Matchers.is(1)); }
				}
				""";
		List<CleanRoomViolation> vHam = CleanRoomIsolationVerifier.verifySource("HamcrestValidTest.java", hamcrestSource, policy);
		Assertions.assertTrue(vHam.isEmpty(),
				"合法 Hamcrest 2/3 参 MatcherAssert.assertThat 不得被误判为裸 AssertJ 构建器: " + vHam);

		// 3. D2-HIGH-03: AssertJ 字符串变量/拼接提取与 filteredOn/isEqualToIgnoringGivenFields 必须被拦截，Lambda/方法引用放行
		String assertjBypassSource = """
				package cn.game.games.cleanroom.r4;
				import org.junit.jupiter.api.Test;
				import static org.assertj.core.api.Assertions.assertThat;
				public class AssertjReflectBypassTest {
					record Box(int v) {}
					@Test void tVarExtract() {
						String f = "v";
						assertThat(new Box(1)).extracting(f).isEqualTo(1);
					}
					@Test void tFilteredOn() {
						assertThat(java.util.List.of(new Box(1))).filteredOn("v", 1).isNotEmpty();
					}
					@Test void tIgnoringFields() {
						assertThat(new Box(1)).isEqualToIgnoringGivenFields(new Box(1), "v");
					}
				}
				""";
		List<CleanRoomViolation> vAssertj = CleanRoomIsolationVerifier.verifySource("AssertjReflectBypassTest.java", assertjBypassSource, policy);
		long reflCount = vAssertj.stream().filter(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR).count();
		Assertions.assertTrue(reflCount >= 3,
				"AssertJ 变量 extracting / 字符串 filteredOn / isEqualToIgnoringGivenFields 均须触发 REFLECTION_BACKDOOR，实际=" + vAssertj);

		// 4. D2-MED-01: JUnit 4 前置消息重载恒真断言必须拦截
		String junit4TautologySource = """
				package cn.game.games.cleanroom.r4;
				import org.junit.jupiter.api.Test;
				import org.junit.Assert;
				public class JUnit4TautologyTest {
					@Test void t1() { Assert.assertTrue("always true", true); }
					@Test void t2() { Assert.assertEquals("same", 1, 1); }
					@Test void t3() { Assert.assertNotNull("self", this); }
				}
				""";
		List<CleanRoomViolation> vJ4 = CleanRoomIsolationVerifier.verifySource("JUnit4TautologyTest.java", junit4TautologySource, policy);
		long vacCount = vJ4.stream().filter(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION).count();
		Assertions.assertEquals(3, vacCount,
				"JUnit 4 前置消息恒真断言（assertTrue/assertEquals/assertNotNull）均须被识别为空壳测试，实际=" + vJ4);
	}

	@Test
	void testD2High04AndMed05ArchScannerBlocksSetCurrencyMapAndMapWrapperContainers() {
		Path testClassesDir = Path.of("game/target/test-classes");
		Path mainClassesDir = Path.of("game/target/classes");
		if (!testClassesDir.toFile().isDirectory()) {
			testClassesDir = Path.of("target/test-classes");
			mainClassesDir = Path.of("target/classes");
		}
		List<ArchViolation> violations = ArchitectureBytecodeScanner.scanDirectories(
				List.of(testClassesDir, mainClassesDir),
				Map.of());
		List<ArchViolation> fixtureViolations = violations.stream()
				.filter(v -> SyntheticR4ArchFixture.class.getName().equals(v.ownerClass()))
				.toList();
		Assertions.assertTrue(
				fixtureViolations.stream().anyMatch(v -> v.ruleId() == GuardRuleId.ARCH_FORBIDDEN_API
						&& v.targetSymbol().contains("CurrencyModule.setCurrencyMap:")),
				"必须拦截直调 CurrencyModule.setCurrencyMap，实际=" + fixtureViolations);
		Assertions.assertTrue(
				fixtureViolations.stream().anyMatch(v -> v.ruleId() == GuardRuleId.ARCH_STATELESS_SINGLETON
						&& v.targetSymbol().contains("IntMapWrapper")),
				"必须将 IntMapWrapper 纳入非线程安全可变容器拦截，实际=" + fixtureViolations);
		Assertions.assertTrue(
				fixtureViolations.stream().anyMatch(v -> v.ruleId() == GuardRuleId.ARCH_STATELESS_SINGLETON
						&& v.targetSymbol().contains("MapWrapper")),
				"必须将 MapWrapper 纳入非线程安全可变容器拦截，实际=" + fixtureViolations);
	}

	@Test
	void testD2Med02ArbitrageScannerRepeatableBundleExcludesNonRepeatableItemEdges() {
		// 商店1（无限可重复）：100 金币 -> 1 宝箱A + 1 宝箱B
		// 商店2（无限可重复）：100 钻石 -> 200 金币
		// 宝箱A/B 到钻石的兑换边为一次性（unlimitedRepeatable=false），不得混入可重复跨店环图
		ShopRuleInput shop1 = new ShopRuleInput("Shop#1", true, false, 1, 100L, 0, 1, true,
				List.of(new int[] { 2001, 1 }, new int[] { 2002, 1 }));
		ShopRuleInput shop2 = new ShopRuleInput("Shop#2", true, false, 2, 100L, 0, 1, true,
				List.of(new int[] { 1, 200 }));

		List<ConversionEdge> nonRepeatableItemEdges = List.of(
				new ConversionEdge("Item#2001->2", EdgeKind.ITEM_DECOMPOSE, 2001, 1L, 2, 60L, false),
				new ConversionEdge("Item#2002->2", EdgeKind.ITEM_DECOMPOSE, 2002, 1L, 2, 60L, false));
		ScanReport noCycleReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(
				List.of(shop1, shop2), nonRepeatableItemEdges);
		Assertions.assertFalse(
				noCycleReport.violations().stream().anyMatch(v -> v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE),
				"非可重复道具兑换边不得污染 #bundle-> 超边触发跨店正收益环误报: " + noCycleReport.violations());

		List<ConversionEdge> repeatableItemEdges = List.of(
				new ConversionEdge("Item#2001->2", EdgeKind.ITEM_DECOMPOSE, 2001, 1L, 2, 60L, true),
				new ConversionEdge("Item#2002->2", EdgeKind.ITEM_DECOMPOSE, 2002, 1L, 2, 60L, true));
		ScanReport cycleReport = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(
				List.of(shop1, shop2), repeatableItemEdges);
		Assertions.assertTrue(
				cycleReport.violations().stream().anyMatch(v -> v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE),
				"可重复道具兑换边构成跨店正收益环时仍须准确检出");
	}

	@Test
	void testD2Med03AndMed04AfterEachWatchdogDisarmAndReportContractMatrixEmptyChecks() {
		// 1. D2-MED-03: JUnit5ProbeRunner 在 @AfterEach 捕获首个失败后立即撤防并保留真实失败而非 TIMED_OUT
		AfterEachFailProbeFixture.SECOND_AFTER_EACH_SAW_WATCHDOG_PAUSED.set(false);
		MutationExecutionWatchdog.arm(2000L);
		try {
			VerificationProbe.ProbeExecutionResult res = JUnit5ProbeRunner
					.forTestClasses(List.of(AfterEachFailProbeFixture.class))
					.execute();
			Assertions.assertFalse(res.passed(), "@AfterEach 抛出 AssertionError 必须标记探针失败");
			Assertions.assertFalse(MutationExecutionWatchdog.isTimedOut(), "未超时场景下不得误报 TIMED_OUT");
			Assertions.assertFalse(MutationExecutionWatchdog.isArmedForCurrentThread(), "@AfterEach 首个失败后看门狗必须已撤防");
			Assertions.assertTrue(AfterEachFailProbeFixture.SECOND_AFTER_EACH_SAW_WATCHDOG_PAUSED.get());
		} finally {
			MutationExecutionWatchdog.disarm();
		}

		// 2. D2-MED-04: CONTRACT 模式如实报告未覆盖分支告警但 isStrictSuccess 不因未跑矩阵而误杀；MATRIX_SCAN/ALL 存在 MATRIX_EMPTY 时 strictSuccess=false；total==0 视为未覆盖
		AcceptanceContext contractCtx = new AcceptanceContext(null, AcceptanceRunMode.CONTRACT, null, 10,
				List.of("BRANCH_A", "BRANCH_B"));
		contractCtx.executeContractCase("TC-1", "pass", () -> {});
		ModuleAcceptanceReport contractReport = contractCtx.buildReport(0x7D, "r4_contract", "R4 Contract", 10L);
		Assertions.assertTrue(contractReport.hasUncoveredBranches(), "CONTRACT 模式仍须如实记录未覆盖分支供诊断");
		Assertions.assertTrue(contractReport.isStrictSuccess(), "CONTRACT 模式用例全通过时 isStrictSuccess 必须为 true，不得因未跑矩阵而误杀");

		ModuleAcceptanceReport emptyMatrixReport = new ModuleAcceptanceReport(
				0x7D, "r4_matrix", "R4 Matrix", AcceptanceRunMode.MATRIX_SCAN,
				1, 1, 0, 0, 0, 0, 0, 10L,
				List.of(Map.of("branchKey", "B1", "total", 1, "covered", true)),
				List.of(),
				List.of("MATRIX_EMPTY: no rows"));
		Assertions.assertTrue(emptyMatrixReport.isMatrixEmpty(), "MATRIX_EMPTY 告警必须被 isMatrixEmpty() 识别");
		Assertions.assertFalse(emptyMatrixReport.isStrictSuccess(), "MATRIX_SCAN 模式下 MATRIX_EMPTY 必须令 isStrictSuccess=false");

		ModuleAcceptanceReport zeroTotalBranchReport = new ModuleAcceptanceReport(
				0x7D, "r4_matrix", "R4 Matrix", AcceptanceRunMode.ALL,
				1, 1, 0, 0, 0, 0, 0, 10L,
				List.of(Map.of("branchKey", "B_ZERO", "total", 0)),
				List.of(),
				List.of());
		Assertions.assertTrue(zeroTotalBranchReport.hasUncoveredBranches(),
				"branchCoverage 中 total==0 时即使未显式提供 covered/hitCount 字段也必须判定 hasUncoveredBranches=true");
	}

	@Test
	void testD3High01AndMed02StatefulFixedClockPropagationAndDisableAllEvilActions() throws Exception {
		// 1. D3-HIGH-01: HostClockAndRngAdapter 绑定 PlayerStatefulContext 启用固定时钟后，ctx.advanceClockTo 必须真实推进 DateUtil
		long baseEpoch = 1_767_225_600_000L; // 2026-01-01T00:00:00Z
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(999_420_001L, 0x15, 123L, baseEpoch)) {
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter(ctx);
			try {
				clockAdapter.setFixedTimeMillis(baseEpoch);
				Assertions.assertEquals(baseEpoch, DateUtil.currentTimeMillis());
				ctx.advanceClockTo(baseEpoch + 5_000L);
				Assertions.assertEquals(baseEpoch + 5_000L, DateUtil.currentTimeMillis(),
						"协同固定时钟模式下 PlayerStatefulContext.advanceClockTo 必须回写 HostClockAndRngAdapter.fixedEpochMillis");
			} finally {
				clockAdapter.clearFixedTime();
			}
		}

		// 2. D3-MED-02: disableAllEvilActions() 必须同时禁用 EvilSeasonReopenWithOldData
		PlayerStatefulTestBase<ShadowModel> suite = new PlayerStatefulTestBase<>() {
			@Override
			protected ShadowModel createInitialModel(PlayerStatefulContext c) {
				return () -> Map.of();
			}
			@Override
			protected Map<String, Object> extractSutState(PlayerStatefulContext c) {
				return Map.of();
			}
			@Override
			protected void registerBusinessActions(StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ShadowModel> registry) {}
			@Override
			protected boolean isSeasonReopenEvilEnabled() { return true; }
		};
		StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ShadowModel> reg = new StatefulActionFactory.ActionRegistry<>();
		StatefulRunConfig cfg = StatefulRunConfig.builder().disableAllEvilActions().build();
		java.lang.reflect.Method registerEvil = PlayerStatefulTestBase.class.getDeclaredMethod(
				"registerBuiltInEvilActions",
				StatefulActionFactory.ActionRegistry.class,
				StatefulRunConfig.class,
				java.util.concurrent.atomic.AtomicReference.class,
				java.util.concurrent.atomic.AtomicInteger.class);
		registerEvil.setAccessible(true);
		registerEvil.invoke(suite, reg, cfg, new java.util.concurrent.atomic.AtomicReference<>(), new java.util.concurrent.atomic.AtomicInteger(1));
		Assertions.assertTrue(reg.isEmpty(),
				"disableAllEvilActions() 后不得注册任何内置恶魔动作（包括 EvilSeasonReopenWithOldData）");
	}

	@Test
	void testD3Med03AndLow02HostStandaloneSimStoreAndViewFieldLivenessCleanup() {
		// 1. D3-MED-03: HostStandaloneTableSimStore 支持 updateBatch、deletePlayerData、insertBatch 透传 ownerId 与跳过 null DbTask
		try (HostStandaloneTableSimStore store = HostStandaloneTableSimStore.install()) {
			long owner = 940101L;
			ZeroOwnerSimEntity e1 = new ZeroOwnerSimEntity(1L, 10);
			ZeroOwnerSimEntity e2 = new ZeroOwnerSimEntity(2L, 20);

			// insertBatch 透传显式 ownerId 给 ownerId()==0 的实体
			Object inserted = DAO.execute(owner, DummyR4Mapper.class, MapperConstant.insertBatch, List.of(e1, e2)).result();
			Assertions.assertEquals(2, inserted);
			Assertions.assertEquals(2, store.rowCount(DummyR4Mapper.class, owner),
					"insertBatch 必须将外层 ownerId 透传给 ownerId()==0 的实体");

			// updateBatch 逐条更新已有行
			e1.setVal(111);
			e2.setVal(222);
			Object updated = DAO.execute(owner, DummyR4Mapper.class, MapperConstant.updateBatch, List.of(e1, e2)).result();
			Assertions.assertEquals(2, updated);
			List<ZeroOwnerSimEntity> loadedRows = store.loadRows(DummyR4Mapper.class, owner, ZeroOwnerSimEntity.class);
			Assertions.assertEquals(2, loadedRows.size());
			Assertions.assertEquals(111, loadedRows.stream().filter(r -> Long.valueOf(1L).equals(r.primaryKey())).findFirst().orElseThrow().getVal());

			// executeDbTaskListSync 跳过 null DbTask 不抛 NPE
			List<Object> taskRes = store.executeDbTaskListSync(Arrays.asList(null, new DbTask(DummyR4Mapper.class, MapperConstant.selectByPlayerId, owner)));
			Assertions.assertEquals(1, taskRes.size(), "executeDbTaskListSync 应安全跳过 null DbTask");

			// deletePlayerData 清理玩家全部行
			Object deleted = DAO.execute(owner, DummyR4Mapper.class, MapperConstant.deletePlayerData, owner).result();
			Assertions.assertEquals(2, deleted);
			Assertions.assertEquals(0, store.rowCount(DummyR4Mapper.class, owner),
					"MapperConstant.deletePlayerData 必须清理指定玩家的全部行");
		}

		// 2. D3-LOW-02: ViewFieldLivenessTracker 移除冗余只写字段后仍精准检出活跃/恒零字段
		Assertions.assertThrows(NoSuchFieldException.class,
				() -> ViewFieldLivenessTracker.class.getDeclaredField("firstObservedValues"),
				"死字段 firstObservedValues 应已清理");
		ViewFieldLivenessTracker<SimpleLivenessView> tracker = new ViewFieldLivenessTracker<>(SimpleLivenessView.class);
		tracker.observe(new SimpleLivenessView(0, ""));
		Assertions.assertEquals(Set.of("gold", "tag"), tracker.getUnpopulatedFields());
		tracker.observe(new SimpleLivenessView(100, "vip"));
		Assertions.assertTrue(tracker.getUnpopulatedFields().isEmpty());
	}
}
