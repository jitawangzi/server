package cn.game.games.core.guard;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.clazz.ClassManager;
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
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.host.HostStandaloneTableSimStore;
import cn.game.games.core.guard.host.ViewFieldLivenessTracker;
import cn.game.games.core.guard.mutation.MutationTimeoutError;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceSuite;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.core.QualityInvariantError;

/**
 * Round 3 Batch B（Domain 2 静态/动态检验引擎与验收平台 + Domain 3 宿主 Stateful/Host/View）专项回归测试。
 */
@Isolated
public class ZeroBugR3EngineAndPbtRegressionTest {

	public interface DummyR3Mapper {
	}

	public record DynamicProtoHolderView(Message viewMsg) {
	}

	/** 模拟 ~40+ 个未覆写 ownerId()、依赖 getPlayerId() 的历史 MBG 实体（D4-MEDIUM-02） */
	public static class LegacyOwnerReflectionEntity implements DbEntity {
		private long id;
		private long playerId;
		private int data;

		public LegacyOwnerReflectionEntity() {}

		public LegacyOwnerReflectionEntity(long id, long playerId, int data) {
			this.id = id;
			this.playerId = playerId;
			this.data = data;
		}

		public long getPlayerId() {
			return playerId;
		}

		public int getData() {
			return data;
		}

		@Override
		public Object primaryKey() {
			return new Object[] { id };
		}

		@Override
		public Class<?> getMapperClass() {
			return DummyR3Mapper.class;
		}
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
	void testD2Crit01AndMedium05ModuleAcceptanceCrashAndFatalRethrowAndMatrixFailClosed() throws Exception {
		// 1. D2-CRIT-01: 套件在通过 1 个用例后抛出未捕获异常，报告必须 isSuccess()==false 且 failedCases>=1
		int syntheticModId = 0x7E;
		ModuleAcceptanceSuite crashingSuite = new ModuleAcceptanceSuite() {
			@Override
			public int getModuleId() { return syntheticModId; }
			@Override
			public String getModuleKey() { return "r3_synthetic_crash"; }
			@Override
			public String getTitle() { return "R3 Synthetic Crash Suite"; }
			@Override
			public List<String> getRelatedTables() { return List.of(); }
			@Override
			public List<String> getDeclaredBranches() { return List.of(); }
			@Override
			public void runContractCases(AcceptanceContext ctx) {
				ctx.executeContractCase("TC-OK", "ok", () -> {});
				throw new IllegalStateException("UNCAUGHT_SUITE_CRASH");
			}
			@Override
			public void runMatrixScan(AcceptanceContext ctx) {}
		};
		ModuleAcceptanceEngine.getInstance().registerSuite(crashingSuite);
		ModuleAcceptanceReport crashReport = ModuleAcceptanceEngine.getInstance()
				.runSuite(syntheticModId, AcceptanceRunMode.CONTRACT, "", 10, false);
		Assertions.assertFalse(crashReport.isSuccess(), "Uncaught suite crash after 1 pass must NOT produce green report");
		Assertions.assertTrue(crashReport.getFailedCases() >= 1);

		// 2. D2-CRIT-01: MutationTimeoutError 必须从 ModuleAcceptanceEngine 透传抛出，禁止被吞成 warning
		int fatalModId = 0x7D;
		ModuleAcceptanceSuite timeoutSuite = new ModuleAcceptanceSuite() {
			@Override
			public int getModuleId() { return fatalModId; }
			@Override
			public String getModuleKey() { return "r3_synthetic_timeout"; }
			@Override
			public String getTitle() { return "R3 Synthetic Timeout Suite"; }
			@Override
			public List<String> getRelatedTables() { return List.of(); }
			@Override
			public List<String> getDeclaredBranches() { return List.of(); }
			@Override
			public void runContractCases(AcceptanceContext ctx) {
				ctx.executeContractCase("TC-OK", "ok", () -> {});
				throw new MutationTimeoutError("simulated watchdog timeout");
			}
			@Override
			public void runMatrixScan(AcceptanceContext ctx) {}
		};
		ModuleAcceptanceEngine.getInstance().registerSuite(timeoutSuite);
		Assertions.assertThrows(MutationTimeoutError.class, () ->
				ModuleAcceptanceEngine.getInstance().runSuite(fatalModId, AcceptanceRunMode.CONTRACT, "", 10, false));

		// 3. D2-MEDIUM-05: executeMatrixRow 收到 null 或缺失 errorCode 必须 Fail-Closed，且 MutationTimeoutError 必须执行 finally teardown
		AcceptanceContext ctx = new AcceptanceContext(null, AcceptanceRunMode.MATRIX_SCAN, "", 10, List.of());
		ctx.executeMatrixRow("M-NULL", "Tbl", 1, "", () -> {}, () -> null, r -> {});
		ctx.executeMatrixRow("M-NO-ERR", "Tbl", 2, "", () -> {}, () -> Map.of("msg", "broken"), r -> {});
		ModuleAcceptanceReport mReport = ctx.buildReport(0x7C, "m", "m", 1L, Map.of());
		Assertions.assertFalse(mReport.isSuccess());
		Assertions.assertEquals(2, mReport.getFailedCases());

		Rnd.setControlledRandomSeed(42L);
		Assertions.assertThrows(MutationTimeoutError.class, () ->
				ctx.executeMatrixRow("M-TO", "Tbl", 3, "", () -> {}, () -> Map.of("errorCode", 0), r -> {
					throw new AssertionError("wrapped", new MutationTimeoutError("timeout inside verify"));
				}));
		Assertions.assertEquals("NONE", Rnd.getControlledRandomStatus().get("mode"),
				"Matrix row teardown must reset Rnd even on MutationTimeoutError");
	}

	@Test
	void testD2High05AndHigh06AndLow01InProcessAcceptanceKitHardening() {
		// D2-HIGH-06: assertErrorCode(res, 0) 绝不可被普通 push errorCode=0 洗绿失败的主协议
		Assertions.assertThrows(AssertionError.class, () ->
				InProcessAcceptanceKit.assertErrorCode(
						Map.of("errorCode", 10001, "pushes", List.of(Map.of("errorCode", 0))),
						0),
				"Main protocol failure must not pass assertErrorCode(res, 0) due to push errorCode=0");
		Assertions.assertDoesNotThrow(() ->
				InProcessAcceptanceKit.assertErrorCode(
						Map.of("errorCode", 0, "pushes", List.of(Map.of("errorCode", 10001))),
						10001));

		// D2-LOW-01: assertModuleFieldEquals 对不存在模块/字段期望 null 必须失败而非假绿
		Assertions.assertThrows(AssertionError.class, () ->
				InProcessAcceptanceKit.assertModuleFieldEquals(null, "NonExistentModule", "missingField", null));
	}

	@Test
	void testD2High01To03AndMedium01To02CleanRoomIsolationBypassesClosed() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("pkg.ShopModule"), Set.of());

		// D2-HIGH-01: 捕获 opentest4j.AssertionFailedError 必须拦截
		String swallowOpentest = """
				package t;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				import org.opentest4j.AssertionFailedError;
				class T {
				    @Test void fake() {
				        try { Assertions.assertEquals(1, 2); }
				        catch (AssertionFailedError ignored) {}
				    }
				}
				""";
		List<CleanRoomViolation> v1 = CleanRoomIsolationVerifier.verifySource("SwallowOpentest.java", swallowOpentest, policy);
		Assertions.assertTrue(v1.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR));

		// D2-HIGH-02: 单项静态导入遮蔽通配可信断言必须拦截
		String shadowStatic = """
				package t;
				import org.junit.jupiter.api.Test;
				import static org.junit.jupiter.api.Assertions.*;
				import static com.evil.FakeAssertions.assertTrue;
				class T {
				    @Test void fake() { assertTrue(true); }
				}
				""";
		List<CleanRoomViolation> v2 = CleanRoomIsolationVerifier.verifySource("ShadowStatic.java", shadowStatic, policy);
		Assertions.assertTrue(v2.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION));

		// D2-HIGH-03: 同名同参本地重载含空壳重载时必须 Fail-Closed 拦截
		String overloadNoOp = """
				package t;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				class T {
				    void verify(int x) {}
				    void verify(String s) { Assertions.assertNotNull(s); }
				    @Test void fake() { verify(1); }
				}
				""";
		List<CleanRoomViolation> v3 = CleanRoomIsolationVerifier.verifySource("OverloadNoOp.java", overloadNoOp, policy);
		Assertions.assertTrue(v3.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION));

		// D2-MEDIUM-01: SwitchExpr / ConditionalExpr / 短路 BinaryExpr 死分支内断言不得算有效
		String deadBranches = """
				package t;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				class T {
				    boolean helper() { Assertions.assertEquals(1, 2); return true; }
				    @Test void fakeSwitch() {
				        int x = switch (0) { case 1 -> { Assertions.assertEquals(1, 2); yield 1; } default -> 0; };
				    }
				    @Test void fakeTernary() {
				        boolean b = false ? helper() : false;
				    }
				    @Test void fakeAnd() {
				        boolean b = false && helper();
				    }
				    @Test void fakeOr() {
				        boolean b = true || helper();
				    }
				}
				""";
		List<CleanRoomViolation> v4 = CleanRoomIsolationVerifier.verifySource("DeadBranches.java", deadBranches, policy);
		long vacuousCount = v4.stream().filter(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION).count();
		Assertions.assertEquals(4, vacuousCount, "All 4 dead-branch tests must be flagged VACUOUS_TEST_NO_ASSERTION: " + v4);

		// D2-MEDIUM-02: forbiddenClasses 必须同时拦截内部类导入与引用
		String innerBypass = """
				package t;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				import pkg.ShopModule.*;
				import pkg.ShopModule.Inner;
				class T {
				    @Test void ok() { Assertions.assertNotNull(new pkg.ShopModule.Inner()); }
				}
				""";
		List<CleanRoomViolation> v5 = CleanRoomIsolationVerifier.verifySource("InnerBypass.java", innerBypass, policy);
		Assertions.assertTrue(v5.stream().filter(v -> v.kind() == CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING).count() >= 2,
				"Inner class imports/references of forbiddenClasses must be caught: " + v5);
	}

	@Test
	void testD2Medium04SingleRewardMultiOutputArbitrageCycleDetected() {
		int gold = Asset.gold.ID;
		int diamond = Asset.diamond.ID;
		int giftBox = 299_801;
		int shardA = 299_802;
		int shardB = 299_803;

		List<ShopRuleInput> shops = List.of(
				new ShopRuleInput("Shop#Box", true, false, gold, 100L, 0, 0, true, List.of(new int[] { giftBox, 1 })),
				new ShopRuleInput("Shop#Back", true, false, diamond, 100L, 0, 0, true, List.of(new int[] { gold, 100 })));
		List<ConversionEdge> edges = List.of(
				new ConversionEdge("Decomp#A", EdgeKind.ITEM_DECOMPOSE, giftBox, 1L, shardA, 1L, true),
				new ConversionEdge("Decomp#B", EdgeKind.ITEM_DECOMPOSE, giftBox, 1L, shardB, 1L, true),
				new ConversionEdge("Sell#A", EdgeKind.ITEM_DECOMPOSE, shardA, 1L, diamond, 60L, true),
				new ConversionEdge("Sell#B", EdgeKind.ITEM_DECOMPOSE, shardB, 1L, diamond, 60L, true));
		ScanReport report = ConfigEconomicArbitrageScanner.analyzeShopAndItemGraph(shops, edges);
		Assertions.assertTrue(
				report.violations().stream().anyMatch(v -> v.code() == ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE),
				"Single-reward GiftBox splitting into 2x60 Diamond -> 120 Gold (>100 Gold) must be caught as MULTI_HOP_ARBITRAGE_CYCLE: " + report.violations());
	}

	@Test
	void testD3High02AndMedium02FixedClockInteropAndClearIdempotency() throws Exception {
		long fixedT = 1_782_000_000_000L;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(999_320_001L, 0x15, 123L, 1_781_000_000_000L)) {
			HostClockAndRngAdapter clock = new HostClockAndRngAdapter(ctx);
			clock.setFixedTimeMillis(fixedT);
			try {
				Assertions.assertEquals(fixedT, ctx.currentVirtualTimeMillis());
				Assertions.assertDoesNotThrow(() -> ctx.flushAndColdReload(),
						"flushAndColdReload must work cleanly when bound HostClockAndRngAdapter owns the fixed clock");
				Assertions.assertDoesNotThrow(() -> ctx.simulateDisconnectAndRelogin(),
						"simulateDisconnectAndRelogin must work cleanly under owned fixed clock");
			} finally {
				clock.clearFixedTime();
			}
			// 第二次重复 clearFixedTime 必须幂等，不得瞬移到系统墙钟
			clock.clearFixedTime();
			Assertions.assertEquals(fixedT, ctx.currentVirtualTimeMillis(),
					"Repeated clearFixedTime on bound HostClockAndRngAdapter must preserve virtual clock anchor");
		}
	}

	@Test
	void testD3High04ConcurrentBatchPrioritizesVirtualMachineErrorOverInvariantError() throws Exception {
		long pid1 = 999_320_011L;
		long pid2 = 999_320_012L;
		AtomicBoolean first = new AtomicBoolean(true);
		DispatcherImpl throwingDispatcher = new DispatcherImpl() {
			@Override
			public void dispatch(NetClient client, IProtocol protocol) {
				if (first.compareAndSet(true, false)) {
					throw new ArchitectureInvariantError("TEST_INV", pid1, "inv");
				}
				throw new StackOverflowError("simulated fatal VME");
			}
		};
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(pid1, 0x15, 456L, 1_781_000_000_000L)) {
			long sandboxPid = ctx.getPlayerId();
			HostProtocolAndViewAdapter<String> adapter = new HostProtocolAndViewAdapter<>(
					ctx,
					new HostActorScopeAdapter(),
					throwingDispatcher,
					null,
					(allInfo, spi) -> "v",
					null,
					null);
			Assertions.assertThrows(StackOverflowError.class, () ->
					adapter.sendProtocolConcurrent(
							sandboxPid,
							PbProtocol.ShopBoxOpenRequest_15000040,
							ShopBoxOpenRequest_15000040.getDefaultInstance(),
							2),
					"VirtualMachineError from worker must never be masked by ArchitectureInvariantError");
		}
	}

	@Test
	void testD3Medium05ProtobufMapZeroValueAndEmptySubMessageNotFalseLive() throws Exception {
		DescriptorProtos.FileDescriptorProto fileProto = DescriptorProtos.FileDescriptorProto.newBuilder()
				.setName("r3_liveness.proto")
				.setSyntax("proto3")
				.addMessageType(DescriptorProtos.DescriptorProto.newBuilder()
						.setName("EmptySub")
						.addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
								.setName("val").setNumber(1)
								.setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT32)
								.setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)))
				.addMessageType(DescriptorProtos.DescriptorProto.newBuilder()
						.setName("TestView")
						.addNestedType(DescriptorProtos.DescriptorProto.newBuilder()
								.setName("CountsEntry")
								.setOptions(DescriptorProtos.MessageOptions.newBuilder().setMapEntry(true))
								.addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
										.setName("key").setNumber(1)
										.setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT32)
										.setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL))
								.addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
										.setName("value").setNumber(2)
										.setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT32)
										.setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)))
						.addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
								.setName("counts").setNumber(1)
								.setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE)
								.setTypeName("CountsEntry")
								.setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED))
						.addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
								.setName("sub").setNumber(2)
								.setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE)
								.setTypeName("EmptySub")
								.setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)))
				.build();
		Descriptors.FileDescriptor fd = Descriptors.FileDescriptor.buildFrom(fileProto, new Descriptors.FileDescriptor[0]);
		Descriptors.Descriptor viewDesc = fd.findMessageTypeByName("TestView");
		Descriptors.Descriptor entryDesc = viewDesc.findNestedTypeByName("CountsEntry");
		Descriptors.Descriptor subDesc = fd.findMessageTypeByName("EmptySub");

		DynamicMessage zeroEntry = DynamicMessage.newBuilder(entryDesc)
				.setField(entryDesc.findFieldByName("key"), 2)
				.setField(entryDesc.findFieldByName("value"), 0)
				.build();
		DynamicMessage emptySub = DynamicMessage.newBuilder(subDesc)
				.setField(subDesc.findFieldByName("val"), 0)
				.build();
		DynamicMessage viewMsg = DynamicMessage.newBuilder(viewDesc)
				.addRepeatedField(viewDesc.findFieldByName("counts"), zeroEntry)
				.setField(viewDesc.findFieldByName("sub"), emptySub)
				.build();

		ViewFieldLivenessTracker<DynamicProtoHolderView> tracker = new ViewFieldLivenessTracker<>(
				DynamicProtoHolderView.class, Set.of());
		tracker.observe(new DynamicProtoHolderView(viewMsg));
		QualityInvariantError err = Assertions.assertThrows(QualityInvariantError.class,
				() -> tracker.assertAllFieldsLive("r3-liveness-check"),
				"Protobuf map{2->0} and nested sub-message with only 0 values must not pass liveness check");
		Assertions.assertEquals(ViewFieldLivenessTracker.CODE_VIEW_FIELD_NEVER_POPULATED, err.getInvariantCode());
	}

	@Test
	void testD4Medium02AndD3Low02HostStandaloneTableSimStoreOwnerResolutionAndSingleElementPkDelete() {
		long pid = 999_320_099L;
		try (HostStandaloneTableSimStore store = HostStandaloneTableSimStore.install()) {
			LegacyOwnerReflectionEntity entity = new LegacyOwnerReflectionEntity(77L, pid, 123);
			DAO.insert(entity);
			List<LegacyOwnerReflectionEntity> loaded = store.loadRows(
					DummyR3Mapper.class, pid, LegacyOwnerReflectionEntity.class);
			Assertions.assertEquals(1, loaded.size(),
					"Entity relying on getPlayerId() reflection (default ownerId()==0) must be bucketed under resolved playerId");
			Assertions.assertEquals(123, loaded.get(0).getData());

			DAO.delete(entity);
			Assertions.assertEquals(0, store.rowCount(DummyR3Mapper.class, pid),
					"DAO.delete unpacking 1-element Object[] PK must match stored row key");
		}
	}
}
