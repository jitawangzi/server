package cn.game.games.core.guard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.dst.DeterministicClusterSim;
import cn.game.games.core.dst.SnapshotCompatCorpusVerifier;
import cn.game.games.core.guard.arch.ArchViolation;
import cn.game.games.core.guard.arch.ArchitectureBytecodeScanner;
import cn.game.games.core.guard.arch.GuardRuleId;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomViolation;
import cn.game.games.core.guard.cleanroom.CleanRoomViolationKind;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostClockAndRngAdapter;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.mutation.MutantOutcome;
import cn.game.games.core.guard.mutation.MutationGateConfig;
import cn.game.games.core.guard.mutation.MutationGateReport;
import cn.game.games.core.guard.mutation.MutationOperator;
import cn.game.games.core.guard.mutation.MutationPoint;
import cn.game.games.core.guard.mutation.MutationStatus;
import cn.game.games.core.guard.mutation.VerificationProbe;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.ShopMsg.ShopItemListRequest_15000001;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.ServerType;
import io.agentsop.zerobug.exploit.ExploitBreachReport;
import io.agentsop.zerobug.exploit.ExploitInvariantPredicate;
import io.agentsop.zerobug.exploit.ExploitLedgerSnapshot;
import io.agentsop.zerobug.exploit.ProtocolExploitFuzzer;
import io.vertx.core.Future;

/**
 * Round 3 9 项设计取舍落地（#1/#3/#4/#5/#6/#7/#9/#10/#12）专项回归测试套件。
 */
@Isolated
public class ZeroBugR3TradeoffsRegressionTest {

	public interface LbProbeRpc {
		Future<String> ping();
	}

	/** 用于验证 #3 架构扫描器拦截直接调用 CurrencyModule.setCount / addExp / getCurrencyMap 的字节码夹具 */
	public static final class SyntheticCurrencyBypassFixture {
		public static void callBypassMethods(CurrencyModule module) {
			module.setCount(Asset.gold.ID, 999L);
			module.addExp(Asset.playerExp.ID, 100);
			module.getCurrencyMap().getValue(Asset.gold.ID);
		}
	}

	@BeforeAll
	static void bootstrap() {
		if (Config.disableIosPayClientVersion == null) {
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
	}

	@AfterEach
	void resetGlobalState() {
		OpsRepairService.clearAuthenticatedRole();
		ProductionAssetFuse.clearCustomThresholds();
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@Test
	void testTradeoff01FuseThresholdTieredRbacAndHardCap() {
		GuardOpsGm gm = new GuardOpsGm();
		int diamondId = Asset.diamond.ID;
		ProductionAssetFuse.ThresholdRule base = ProductionAssetFuse.resolveDefaultThreshold(diamondId);

		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
		ServerContext.getInstance().setRunMode();
		try {
			// 未认证拒绝
			OpsRepairService.clearAuthenticatedRole();
			Assertions.assertFalse(gm.fusethreshold(diamondId, 1_000L, 2_000L).isOk());

			// REPAIR 允许在默认阈值 2 倍以内调整并恢复默认
			OpsRepairService.setAuthenticatedRole(GmRole.REPAIR);
			GmResult okWithin2x = gm.fusethreshold(diamondId, base.maxSingleAdd() * 2L, base.maxPerMinute() * 2L);
			Assertions.assertTrue(okWithin2x.isOk(), "REPAIR 应允许在 2 倍默认阈值以内调参: " + okWithin2x.getMessage());
			Assertions.assertTrue(gm.fusethreshold(diamondId, 0L, 0L).isOk(), "REPAIR 应允许恢复默认阈值");

			// REPAIR 超过默认阈值 2 倍被拦截，要求 ADMIN
			GmResult repairOverCap = gm.fusethreshold(diamondId, base.maxSingleAdd() * 2L + 1L, base.maxPerMinute() * 2L + 1L);
			Assertions.assertFalse(repairOverCap.isOk(), "REPAIR 超过默认阈值 2 倍必须被拦截");
			Assertions.assertTrue(repairOverCap.getMessage().contains("ADMIN"));

			// ADMIN 允许在硬上限内放宽超过 2 倍
			OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
			GmResult adminOk = gm.fusethreshold(diamondId, base.maxSingleAdd() * 5L, base.maxPerMinute() * 5L);
			Assertions.assertTrue(adminOk.isOk(), "ADMIN 应在系统硬上限内允许超过 2 倍调参: " + adminOk.getMessage());

			// 即使 ADMIN 也禁止设置超过系统硬上限（如 Long.MAX_VALUE）变相静默关闭熔断
			GmResult adminOverHardCap = gm.fusethreshold(diamondId, Long.MAX_VALUE, Long.MAX_VALUE);
			Assertions.assertFalse(adminOverHardCap.isOk(), "超过系统硬上限必须拒绝，不得变相关闭熔断");
			Assertions.assertTrue(adminOverHardCap.getMessage().contains("guard.fusemode"));
		} finally {
			OpsRepairService.clearAuthenticatedRole();
			ProductionAssetFuse.clearCustomThresholds();
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
		}
	}

	@Test
	void testTradeoff03ArchScannerBlocksCurrencySetCountAddExpAndGetCurrencyMapBypass() throws Exception {
		Path testClassesDir = Path.of("game/target/test-classes");
		if (!Files.isDirectory(testClassesDir)) {
			testClassesDir = Path.of("target/test-classes");
		}
		Path mainClassesDir = Path.of("game/target/classes");
		if (!Files.isDirectory(mainClassesDir)) {
			mainClassesDir = Path.of("target/classes");
		}
		List<ArchViolation> violations = ArchitectureBytecodeScanner.scanDirectories(
				List.of(testClassesDir, mainClassesDir),
				Map.of());
		List<String> targets = violations.stream()
				.filter(v -> v.ruleId() == GuardRuleId.ARCH_FORBIDDEN_API
						&& SyntheticCurrencyBypassFixture.class.getName().equals(v.ownerClass()))
				.map(ArchViolation::targetSymbol)
				.toList();
		Assertions.assertTrue(targets.stream().anyMatch(s -> s.contains("CurrencyModule.setCount:")),
				"必须拦截直调 CurrencyModule.setCount，实际=" + targets);
		Assertions.assertTrue(targets.stream().anyMatch(s -> s.contains("CurrencyModule.addExp:")),
				"必须拦截直调 CurrencyModule.addExp，实际=" + targets);
		Assertions.assertTrue(targets.stream().anyMatch(s -> s.contains("CurrencyModule.getCurrencyMap:")),
				"必须拦截直调 CurrencyModule.getCurrencyMap，实际=" + targets);
	}

	@Test
	void testTradeoff04MutationGateStrictMinMutantsDefaultCatchesSmallTargetAllTimeout() {
		VerificationProbe dummyProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "DummyProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		MutationPoint point = new MutationPoint(
				"M1",
				ZeroBugR3TradeoffsRegressionTest.class.getName(),
				"demo",
				"()V",
				"ZeroBugR3TradeoffsRegressionTest.java",
				1,
				MutationOperator.CONDITIONALS_BOUNDARY,
				0,
				"IF_ICMPLT",
				"IF_ICMPLE",
				"hint");

		MutationGateConfig strictDefault = MutationGateConfig.defaultGate(List.of(ZeroBugR3TradeoffsRegressionTest.class), dummyProbe);
		Assertions.assertEquals(1, strictDefault.minMutantsForTimedOutRatioGuard(),
				"defaultGate 必须默认启用严格样本基数 1，消除 1~2 变异点全超时假绿盲区");

		MutationGateReport strictReport = new MutationGateReport(
				strictDefault,
				1,
				5L,
				List.of(
						new MutantOutcome(point, MutationStatus.TIMED_OUT, "c1", "to", false, 50L),
						new MutantOutcome(point, MutationStatus.TIMED_OUT, "c2", "to", false, 50L)),
				true);
		Assertions.assertFalse(strictReport.isTimedOutRatioOk(), "严格基数 1 下 2/2 TIMED_OUT 必须拦截");
		Assertions.assertFalse(strictReport.isGatePassed(), "严格基数 1 下 2/2 TIMED_OUT 不得放行");

		// 显式指定兼容 10 参构造器（样本基数 3）仍为单点看门狗夹具保留显式跳过语义
		MutationGateConfig compatWatchdogCfg = new MutationGateConfig(
				List.of(ZeroBugR3TradeoffsRegressionTest.class),
				dummyProbe,
				Set.of(),
				Set.of(MutationOperator.CONDITIONALS_BOUNDARY),
				0.80,
				true,
				2500L,
				0,
				true,
				0.50);
		MutationGateReport compatReport = new MutationGateReport(
				compatWatchdogCfg,
				1,
				5L,
				List.of(
						new MutantOutcome(point, MutationStatus.TIMED_OUT, "c1", "to", false, 50L),
						new MutantOutcome(point, MutationStatus.TIMED_OUT, "c2", "to", false, 50L)),
				true);
		Assertions.assertTrue(compatReport.isTimedOutRatioOk());
		Assertions.assertTrue(compatReport.formatCleanRoomDiagnosticReport().contains("guard=skipped<3"));
	}

	@Test
	void testTradeoff05ModuleAcceptanceReportStrictSuccessSeparatesUncoveredAndTruncated() {
		ModuleAcceptanceReport clean = new ModuleAcceptanceReport(
				0x15, "shop", "Shop", AcceptanceRunMode.ALL, 3, 3, 0, 0, 0, 0, 0, 10L,
				List.of(Map.of("branch", "B1", "covered", true, "hitCount", 2)),
				List.of(),
				List.of());
		Assertions.assertTrue(clean.isSuccess());
		Assertions.assertTrue(clean.isStrictSuccess());
		Assertions.assertEquals(Boolean.TRUE, clean.toMap().get("strictSuccess"));

		ModuleAcceptanceReport uncovered = new ModuleAcceptanceReport(
				0x15, "shop", "Shop", AcceptanceRunMode.ALL, 3, 3, 0, 0, 0, 0, 0, 10L,
				List.of(Map.of("branch", "B2", "covered", false, "hitCount", 0)),
				List.of(),
				List.of("UNCOVERED_BRANCH: B2"));
		Assertions.assertTrue(uncovered.isSuccess(), "默认 isSuccess 保持向后兼容");
		Assertions.assertTrue(uncovered.hasUncoveredBranches());
		Assertions.assertFalse(uncovered.isStrictSuccess(), "严格 CI 裁决必须拦截 UNCOVERED_BRANCH");
		Assertions.assertFalse(uncovered.isStrictSuccess(true), "即使放行矩阵截断也必须拦截 UNCOVERED_BRANCH");

		ModuleAcceptanceReport truncated = new ModuleAcceptanceReport(
				0x15, "shop", "Shop", AcceptanceRunMode.ALL, 3, 3, 0, 0, 0, 0, 0, 10L,
				List.of(Map.of("branch", "B1", "covered", true, "hitCount", 1)),
				List.of(),
				List.of("MATRIX_TRUNCATED: capped at 100"));
		Assertions.assertTrue(truncated.isSuccess());
		Assertions.assertTrue(truncated.isMatrixTruncated());
		Assertions.assertFalse(truncated.isStrictSuccess(), "未显式放行预算截断时 isStrictSuccess() 必须返回 false");
		Assertions.assertTrue(truncated.isStrictSuccess(true), "显式声明预算上限放行截断时 isStrictSuccess(true) 返回 true");
	}

	@Test
	void testTradeoff06CleanRoomBlocksAssertJStringReflectiveExtractorsAllowsMethodRef() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop"));

		String badStringExtracting = """
				package demo;
				import org.junit.jupiter.api.Test;
				import static org.assertj.core.api.Assertions.assertThat;
				public class BadAssertjTest {
					@Test void t() {
						Object obj = new Object();
						assertThat(obj).extracting("secretCount").isEqualTo(1);
					}
				}
				""";
		List<CleanRoomViolation> v1 = CleanRoomIsolationVerifier.verifySource("BadAssertjTest.java", badStringExtracting, policy);
		Assertions.assertTrue(v1.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"必须拦截 AssertJ extracting(\"secretCount\") 字符串字段反射: " + v1);

		String badRecursiveCmp = """
				package demo;
				import org.junit.jupiter.api.Test;
				import static org.assertj.core.api.Assertions.assertThat;
				public class BadRecursiveCmpTest {
					@Test void t() {
						Object a = new Object();
						Object b = new Object();
						assertThat(a).usingRecursiveComparison().isEqualTo(b);
					}
				}
				""";
		List<CleanRoomViolation> v2 = CleanRoomIsolationVerifier.verifySource("BadRecursiveCmpTest.java", badRecursiveCmp, policy);
		Assertions.assertTrue(v2.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"必须拦截 AssertJ usingRecursiveComparison 反射字段对比: " + v2);

		String goodMethodRefExtracting = """
				package demo;
				import org.junit.jupiter.api.Test;
				import static org.assertj.core.api.Assertions.assertThat;
				public class GoodMethodRefTest {
					@Test void t() {
						Object obj = "hello";
						assertThat(obj).extracting(Object::toString).isEqualTo("hello");
					}
				}
				""";
		List<CleanRoomViolation> v3 = CleanRoomIsolationVerifier.verifySource("GoodMethodRefTest.java", goodMethodRefExtracting, policy);
		Assertions.assertTrue(v3.isEmpty(), "方法引用形式的 extracting(Object::toString) 必须合法放行: " + v3);
	}

	@Test
	void testTradeoff07L2ProtocolExploitFuzzerCrossEntityConcurrentFloodViaHostAdapter() throws Exception {
		long pid1 = 900_930_001L;
		long pid2 = 900_930_002L;
		cn.game.games.cache.entity.Player p1 = registerOnlinePlayer(pid1);
		cn.game.games.cache.entity.Player p2 = registerOnlinePlayer(pid2);
		try {
			p1.setGameClient(new cn.game.games.net.game.gm.proto.VirtualGameClient(pid1));
			p2.setGameClient(new cn.game.games.net.game.gm.proto.VirtualGameClient(pid2));
			java.util.concurrent.CountDownLatch bothEntered = new java.util.concurrent.CountDownLatch(2);
			java.util.concurrent.atomic.AtomicBoolean overlapped = new java.util.concurrent.atomic.AtomicBoolean(false);
			cn.game.core.net.socket.controller.DispatcherImpl probeDispatcher = new cn.game.core.net.socket.controller.DispatcherImpl() {
				@Override
				@SuppressWarnings("rawtypes")
				public void dispatch(cn.game.core.net.client.NetClient client, cn.game.core.net.protocol.IProtocol protocol) {
					bothEntered.countDown();
					try {
						if (bothEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
							overlapped.set(true);
						}
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
					client.sendProtocol(
							cn.game.protocol.protobuf.ShopMsg.ShopItemListResponse_15000002.getDefaultInstance(), 0);
				}
			};
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostClockAndRngAdapter clockAdapter = new HostClockAndRngAdapter();
			HostProtocolAndViewAdapter<String> protocolAdapter = new HostProtocolAndViewAdapter<>(
					null,
					scopeAdapter,
					probeDispatcher,
					p -> cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.getDefaultInstance(),
					(allInfo, ignored) -> "ok",
					null,
					null);
			Assertions.assertTrue(protocolAdapter.supportsCrossEntityConcurrentDispatch(),
					"HostProtocolAndViewAdapter 必须声明支持跨实体并发分发 SPI");

			ProtocolExploitFuzzer<String> fuzzer = new ProtocolExploitFuzzer<>(
					protocolAdapter,
					clockAdapter,
					null,
					() -> new ExploitLedgerSnapshot(Map.of(), Map.of(), 0L),
					false);
			List<ExploitBreachReport> breaches = fuzzer.attackCrossEntityConcurrentFlood(
					List.of(pid1, pid2),
					PbProtocol.ShopItemListRequest_15000001,
					ShopItemListRequest_15000001.newBuilder().setShopId(1).build(),
					1_760_000_000_000L,
					ExploitInvariantPredicate.boundedSuccessAndReward(1, "gold", 0L));
			Assertions.assertTrue(overlapped.get(), "跨实体 EXP-05 必须触发两个不同玩家的真并行执行");
			Assertions.assertEquals(1, breaches.size(),
					"当两个不同玩家并发都成功（超过 maxSuccess=1）时，L2 ProtocolExploitFuzzer 必须检出 EXP-05 违背");
		} finally {
			cn.game.games.net.game.manager.PlayerManager.getInstance().deletePlayer(pid1);
			cn.game.games.net.game.manager.PlayerManager.getInstance().deletePlayer(pid2);
			try { p1.cancelAllTimer(); } catch (Throwable ignored) {}
			try { p2.cancelAllTimer(); } catch (Throwable ignored) {}
		}
	}

	private static cn.game.games.cache.entity.Player registerOnlinePlayer(long pid) throws Exception {
		cn.game.games.cache.entity.PlayerData data = new cn.game.games.cache.entity.PlayerData();
		cn.game.util.ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("R3T_" + pid);
		data.setAccountId("r3t_acc_" + pid);
		cn.game.games.cache.entity.Player player = cn.game.core.guard.MailboxExecutionScope.callWithEntity(pid, () ->
				cn.game.core.guard.MailboxExecutionScope.callWithExemption(
						cn.game.core.guard.ExemptionReason.INIT_AND_LOAD,
						() -> new cn.game.games.cache.entity.Player(data)));
		player.setOnline(true);
		cn.game.games.net.game.manager.PlayerManager.getInstance().initAdd(player);
		return player;
	}

	@Test
	void testTradeoff09HostClockAdapterClearFixedTimeUnloadsClockBeforeModeRejection() {
		HostClockAndRngAdapter adapter = new HostClockAndRngAdapter();
		adapter.setFixedTimeMillis(1_760_000_000_000L);
		Assertions.assertTrue(DateUtil.isFixedClockActive(), "前置固定时钟应处于激活态");
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, adapter::clearFixedTime);
			Assertions.assertTrue(ex.getMessage().contains("HOST_GUARD_MODE_FORBIDDEN"));
			Assertions.assertFalse(DateUtil.isFixedClockActive(),
					"即使处于 PRODUCTION 模式，clearFixedTime() 仍须先卸载本实例持有的全局固定时钟再抛异常，严禁静态时钟泄漏");
		} finally {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			adapter.clearFixedTime();
		}
	}

	@Test
	void testTradeoff10DeterministicRpcTransportLoadBalancerFiltersRegisteredServiceNodes() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(70010L).withDefaultTopology()) {
			sim.addNode("CrossServer-2", ServerType.Cross);
			AtomicInteger hits = new AtomicInteger(0);
			// 仅在 CrossServer-1 注册 LbProbeRpc，CrossServer-2 在线但未注册该服务
			sim.node("CrossServer-1").registerService(LbProbeRpc.class, () -> {
				hits.incrementAndGet();
				return Future.succeededFuture("CrossServer-1");
			});
			LbProbeRpc proxy = RpcFactory.getImpl(LbProbeRpc.class, null, CallType.LoadBalancer, null, ServerType.Cross);
			for (int i = 0; i < 10; i++) {
				Future<String> f = sim.callAsNode("GameServer-1", proxy::ping);
				sim.scheduler().drainAll();
				Assertions.assertTrue(f.succeeded(), "LoadBalancer 第 " + i + " 次调用应优先路由至已注册该服务的节点");
				Assertions.assertEquals("CrossServer-1", f.result());
			}
			Assertions.assertEquals(10, hits.get());
		}
	}

	@Test
	void testTradeoff12SnapshotCompatVerifierRejectsOrphanSnapshotFiles(@TempDir Path tempDir) throws Exception {
		Path realDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		Path sampleFile = realDir.resolve("v1_minimal_legacy_player.cbor.snappy");
		byte[] bytes = Files.readAllBytes(sampleFile);
		String sha = SnapshotCompatCorpusVerifier.sha256Hex(bytes);

		Files.write(tempDir.resolve("v1_minimal_legacy_player.cbor.snappy"), bytes);
		// 写入一个未在 corpus-manifest.json 中登记的孤儿快照文件
		Files.write(tempDir.resolve("unregistered_orphan.cbor.snappy"), bytes);
		String manifest = """
				{
				  "schemaVersion": "1.0",
				  "snapshots": [
				    {
				      "file": "v1_minimal_legacy_player.cbor.snappy",
				      "schemaVersion": "v1.0-minimal-subset",
				      "sha256": "%s",
				      "expectedSemantics": {
				        "expectedMinGold": 1500,
				        "expectedMinModuleCount": 3
				      }
				    }
				  ]
				}
				""".formatted(sha);
		Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME), manifest, StandardCharsets.UTF_8);

		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(new HostPersistenceAndFaultAdapter());
		ArchitectureInvariantError err = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, 900_940_000L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, err.getInvariantCode());
		Assertions.assertTrue(err.getMessage().contains("CORPUS_ORPHAN_SNAPSHOT_FILE"),
				"必须拦截未登记在 manifest 中的孤儿快照文件: " + err.getMessage());
	}
}
