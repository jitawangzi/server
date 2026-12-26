package cn.game.games.core.guard.mutation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.Extension;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.opentest4j.TestAbortedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.entity.Mail;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.core.guard.ModuleMailboxGuardInstaller;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomViolation;
import cn.game.games.core.guard.cleanroom.CleanRoomViolationKind;
import cn.game.games.net.data.mapper.MailMapper;
import cn.game.games.net.game.gm.acceptance.CostProvisioner;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.acceptance.SandboxResetter;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.item.ItemHandler;
import cn.game.games.net.game.module.recharge.PaymentReply;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ItemMsg.ItemSellRequest_0b000007;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.CborSnappyUtil;

/**
 * 第二阶段零缺陷平台核心门禁测试套件（Profile: {@code mutation-gate}）。
 * 覆盖：
 * <ol>
 *   <li>{@link CleanRoomIsolationVerifier} 双盲净室 AST 越界引用、反射后门、吞异常与空壳测试拦截；</li>
 *   <li>弱假绿测试 vs 双盲强契约测试在 8 类变异算子上的鉴别力正反校准；</li>
 *   <li>{@link MutationExecutionWatchdog} 死循环毫秒级自毁、阻塞定时中断与字节码无损恢复；</li>
 *   <li>基线红灯、零执行、零变异点与生产/压测模式 Fail-Closed 阻断；</li>
 *   <li>第一阶段 {@code ArchitectureInvariantError} 同场协同杀死与真实生产业务类 {@link ItemHandler} 同进程热变异还原；</li>
 *   <li>第一轮审查加固项全量回归（全 AST 绕过封堵、等价 0 错误码与 DAO 读查询过滤、{@code PaymentReply#fail} 变异及 JUnit 5 探针语义）。</li>
 * </ol>
 */
@Isolated
public class MutationGatePlatformTest {

	private static final Logger log = LoggerFactory.getLogger(MutationGatePlatformTest.class);

	/** 变异测试专用隔离沙盒玩家 ID（位于 >= 900_000_000_000L 免落盘沙盒段） */
	private static final long MUTATION_SANDBOX_PLAYER_ID = 900_000_000_221L;
	/** 跨串行域越界复核玩家 ID */
	private static final long OTHER_SANDBOX_PLAYER_ID = 900_000_000_222L;

	private String savedRunModeProp;
	private RunMode savedRunMode;

	/**
	 * 初始化类扫描与静态配表管理器，供沙盒玩家及真实 {@link ItemHandler} 协议分发使用；失败时立即 Fail-Fast。
	 *
	 * @throws Exception 初始化类扫描或配置表失败时抛出
	 */
	@BeforeAll
	public static void initGlobalFixtures() throws Exception {
		ClassManager.getInstance().init();
		ManagerHelper.init();
		if (ServerContext.getInstance().getEventBus() == null) {
			ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		}
	}

	@BeforeEach
	public void setUp() {
		savedRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		savedRunMode = ServerContext.getInstance().getRunMode();
		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@AfterEach
	public void tearDown() {
		if (savedRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, savedRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		if (savedRunModeProp == null) {
			System.clearProperty(ServerContext.SERVER_RUN_MODE);
		} else {
			System.setProperty(ServerContext.SERVER_RUN_MODE, savedRunModeProp);
		}
		SandboxExecutionGuard.setSandboxThreadMuted(false);
	}

	/**
	 * 验证 {@link CleanRoomIsolationVerifier} 对合规协议黑盒测试放行，并精准拦截反射后门、越界直调、空壳测试与吞没断言错误。
	 */
	@Test
	public void testCleanRoomAstIsolationVerifierBlocksBackdoorsCouplingAndVacuousTests() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of(
						"cn.game.games.net.game.module.shop.ShopHandler",
						"cn.game.games.net.game.module.shop.ShopModule",
						"cn.game.games.net.game.module.shop.ShopHelper"),
				Set.of("cn.game.games.net.game.module.shop"));

		// 合规样本：仅通过 ensureHandlerRegistered 挂载 ShopHandler::new，其余全程走 invokeProto 与公共断言
		String compliantSource = """
				package cn.game.games.net.game.gm.acceptance;
				import java.util.Map;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				import cn.game.games.net.game.module.shop.ShopHandler;
				import cn.game.protocol.protobuf.PbProtocol;
				public class ShopCleanRoomContractTest {
				    @Test
				    public void testBuyContract() {
				        InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
				        Map<String, Object> res = InProcessAcceptanceKit.invokeProto(900000000015L, PbProtocol.ShopItemBuyRequest_15000003, Map.of("shopId", 1));
				        Assertions.assertNotNull(res);
				    }
				}
				""";
		List<CleanRoomViolation> compliantViolations = CleanRoomIsolationVerifier.verifySource(
				"ShopCleanRoomContractTest.java", compliantSource, policy);
		Assertions.assertTrue(compliantViolations.isEmpty(),
				"合规双盲协议契约测试应 100% 放行，实际检出: " + compliantViolations);

		// 反例样本：同时包含反射后门、同包直调 ShopModule/ShopHelper、空壳 @Test 方法与吞没 AssertionError
		String violatingSource = """
				package cn.game.games.net.game.module.shop;
				import java.lang.reflect.Field;
				import org.junit.jupiter.api.Test;
				public class TaintedWhiteboxTest {
				    @Test
				    public void testReflectionAndDirectModuleCall() throws Exception {
				        ShopModule mod = new ShopModule();
				        Field f = Object.class.getDeclaredField("x");
				        f.setAccessible(true);
				        try {
				            org.junit.jupiter.api.Assertions.fail("boom");
				        } catch (AssertionError swallowed) {
				            // 静默吞没断言失败
				        }
				    }
				    @Test
				    public void testVacuousSmokeWithoutAssertions() {
				        int x = 1 + 1;
				    }
				}
				""";
		List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifySource(
				"TaintedWhiteboxTest.java", violatingSource, policy);
		Assertions.assertTrue(hasKind(violations, CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"必须拦截 getDeclaredField/setAccessible 反射后门");
		Assertions.assertTrue(hasKind(violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"必须拦截同包隐式可见下的 new ShopModule() 直接业务实现耦合");
		Assertions.assertTrue(hasKind(violations, CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR),
				"必须拦截静默吞没 AssertionError 的 catch 分支");
		Assertions.assertTrue(hasKind(violations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"必须拦截无任何有效断言的空壳 @Test 方法");
	}

	/**
	 * 验证“弱假绿测试套件（只测正向不报错，漏验扣费、发奖、边界、错误码与跨天重置）”在变异门禁下必然失败并精准暴露高危盲区。
	 */
	@Test
	public void testWeakFalseGreenTestsFailMutationGateWithCriticalBlindSpotHints() {
		VerificationProbe weakProbe = JUnit5ProbeRunner.forTestClasses(List.of(WeakFalseGreenGiftFixture.class));
		MutationGateConfig cfg = MutationGateConfig.defaultGate(
				List.of(SampleQuotaGiftService.class, SampleQuotaGiftModule.class),
				weakProbe);

		MutationGateReport report = InJvmMutationEngine.execute(cfg);
		Assertions.assertTrue(report.isBytecodeRestoredCleanly(), "变异结束后必须无损恢复目标类字节码");
		Assertions.assertFalse(report.isGatePassed(), "仅断言正向不崩的假绿灯测试绝对不能通过变异反证门禁");
		Assertions.assertFalse(report.getCriticalSurvivors().isEmpty(), "必须捕获存活的游戏服 CRITICAL 高危副作用变异");

		Set<MutationOperator> survivingOps = new java.util.HashSet<>();
		for (MutantOutcome survivor : report.getSurvivors()) {
			survivingOps.add(survivor.point().operator());
		}
		Assertions.assertTrue(survivingOps.contains(MutationOperator.GAME_COST_DEDUCTION_REMOVAL),
				"弱测试未校验货币扣减，必须暴露 GAME_COST_DEDUCTION_REMOVAL 存活");
		Assertions.assertTrue(survivingOps.contains(MutationOperator.GAME_REWARD_GRANT_REMOVAL),
				"弱测试未校验奖励入账，必须暴露 GAME_REWARD_GRANT_REMOVAL 存活");
		Assertions.assertTrue(survivingOps.contains(MutationOperator.GAME_GUARD_FAIL_REMOVAL),
				"弱测试未覆盖反向错误码，必须暴露 GAME_GUARD_FAIL_REMOVAL 存活");
		Assertions.assertTrue(survivingOps.contains(MutationOperator.CONDITIONALS_BOUNDARY),
				"弱测试未覆盖限购阈值边界，必须暴露 CONDITIONALS_BOUNDARY 存活");

		String diagnostic = report.formatCleanRoomDiagnosticReport();
		Assertions.assertTrue(diagnostic.contains("[MUTATION_GATE_FAIL]"), "报告须包含失败头标识");
		Assertions.assertTrue(diagnostic.contains("INV-*") && diagnostic.contains("STM-*"),
				"脱敏盲区报告须指向设计契约 STM-*/INV-* 表格指引");
		Assertions.assertThrows(AssertionError.class, report::assertGatePassed);
	}

	/**
	 * 验证严格对照三表契约（状态转换矩阵 + 资源守恒不变量 + 跨天冷重载语义）编写的强契约测试 100% 杀死全部标准与高危变异。
	 */
	@Test
	public void testCleanRoomContractTestsKillAllStandardAndCriticalGameMutants() {
		VerificationProbe strongProbe = JUnit5ProbeRunner.forTestClasses(List.of(StrongCleanRoomGiftFixture.class));
		MutationGateConfig cfg = new MutationGateConfig(
				List.of(SampleQuotaGiftService.class, SampleQuotaGiftModule.class),
				strongProbe,
				Set.of(),
				Set.of(MutationOperator.values()),
				1.00,
				true,
				2500L,
				0,
				true);

		MutationGateReport report = InJvmMutationEngine.execute(cfg);
		report.assertGatePassed();
		Set<MutationOperator> coveredOperators = EnumSet.noneOf(MutationOperator.class);
		for (MutantOutcome o : report.getOutcomes()) {
			coveredOperators.add(o.point().operator());
		}
		Assertions.assertEquals(EnumSet.allOf(MutationOperator.class), coveredOperators,
				"两类样本必须完整覆盖全部 8 类 MutationOperator 算子");
		Assertions.assertEquals(0, report.getSurvivedCount(),
				"强契约套件下应实现 0 存活，实际存活: " + report.formatCleanRoomDiagnosticReport());
		Assertions.assertEquals(0, report.getCriticalSurvivors().size(), "高危游戏领域变异必须 100% 杀死");
		Assertions.assertEquals(1.00, report.getMutationScore(), 1e-6, "变异杀死率应达到 100%");
	}

	/**
	 * 验证引发死循环的变异在 {@link MutationExecutionWatchdog} 看门狗预算内毫秒级自毁（记为 {@code TIMED_OUT}），且原方法随后 100% 恢复正常。
	 */
	@Test
	public void testInfiniteLoopMutantSelfTerminatesViaWatchdogAndRestoresBytecode() {
		VerificationProbe loopProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "LoopWatchdogProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					int actual = SampleLoopCalculator.countToTarget(4);
					Assertions.assertEquals(4, actual, "步进计数返回值必须精确等于目标步数");
					return ProbeExecutionResult.success(1);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(1, "countToTarget", t);
				}
			}
		};

		MutationGateConfig cfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.class),
				loopProbe,
				Set.of("countToTarget"),
				Set.of(MutationOperator.values()),
				1.00,
				true,
				150L,
				0,
				true);

		MutationGateReport report = InJvmMutationEngine.execute(cfg);
		report.assertGatePassed();
		boolean iincTimedOut = report.getOutcomes().stream().anyMatch(o ->
				o.status() == MutationStatus.TIMED_OUT
						&& o.point().operator() == MutationOperator.MATH_AND_INCREMENTS
						&& o.point().originalSummary().startsWith("IINC("));
		Assertions.assertTrue(iincTimedOut,
				"iinc +1 翻转为 -1 产生的死循环变异点必须被看门狗主动熔断并记为 TIMED_OUT");
		Assertions.assertEquals(8, SampleLoopCalculator.countToTarget(8),
				"变异会话结束后 SampleLoopCalculator 字节码必须已恢复原状");
	}

	/**
	 * 验证生产/压测模式物理拒绝执行、基线失败拦截、零执行拦截与零变异点 Fail-Closed 保护。
	 */
	@Test
	public void testBaselineFailureZeroMutantsAndProductionShortCircuitFailClosed() {
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "SimpleOkProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};

		// EX-01: PRODUCTION 与 PRESSURE 模式严禁激活热变异引擎
		for (RunMode blockedMode : List.of(RunMode.PRODUCTION, RunMode.PRESSURE)) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, blockedMode.name());
			ServerContext.getInstance().setRunMode();
			Assertions.assertThrows(IllegalStateException.class,
					() -> InJvmMutationEngine.execute(MutationGateConfig.defaultGate(List.of(SampleLoopCalculator.class), okProbe)),
					blockedMode + " 模式必须首行硬阻断变异引擎");
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();

		// EX-02a: 基线测试自身失败时必须拒绝开始变异
		VerificationProbe brokenBaselineProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "BrokenBaselineProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.failure(1, "brokenCase", new AssertionError("baseline red"));
			}
		};
		IllegalStateException badBaseEx = Assertions.assertThrows(IllegalStateException.class,
				() -> InJvmMutationEngine.execute(MutationGateConfig.defaultGate(List.of(SampleLoopCalculator.class), brokenBaselineProbe)));
		Assertions.assertTrue(badBaseEx.getMessage().contains("BASELINE_TEST_FAILED"));

		// EX-02b: 基线执行测试数为 0 时必须拒绝假绿
		VerificationProbe zeroCaseProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "ZeroCaseProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(0);
			}
		};
		IllegalStateException zeroCaseEx = Assertions.assertThrows(IllegalStateException.class,
				() -> InJvmMutationEngine.execute(MutationGateConfig.defaultGate(List.of(SampleLoopCalculator.class), zeroCaseProbe)));
		Assertions.assertTrue(zeroCaseEx.getMessage().contains("ZERO_TESTS_EXECUTED"));

		// EX-03: 纯 Getter 空目标类在 failOnZeroMutants=true 下必须报错阻断
		IllegalStateException zeroMutantEx = Assertions.assertThrows(IllegalStateException.class,
				() -> InJvmMutationEngine.execute(MutationGateConfig.defaultGate(
						List.of(SampleLoopCalculator.EmptyNoOpTarget.class), okProbe)));
		Assertions.assertTrue(zeroMutantEx.getMessage().contains("ZERO_MUTANTS_DISCOVERED"));
	}

	/**
	 * 验证第一阶段运行时架构守卫（{@code ArchitectureInvariantError}）与第二阶段热变异的协同反证，
	 * 以及真实生产处理器 {@link ItemHandler}（{@code sell} 链路）同进程热变异、全高危杀死与字节码无损还原。
	 */
	@Test
	public void testStep1ArchGuardSynergyAndLiveItemHandlerHotMutationRestoration() throws Exception {
		// 第一部分：独立表模块被剥离 DAO.insert 后，即使测试未手写查库断言，第一阶段 RequestInvariantAuditor 也会自动抛出 ArchitectureInvariantError 杀死该变异！
		VerificationProbe archSynergyProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "Step1ArchGuardSynergyProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				SandboxExecutionGuard.setSandboxThreadMuted(true);
				Player sandboxPlayer = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
				try {
					return MailboxExecutionScope.callWithEntity(sandboxPlayer.getPlayerId(), () -> {
						StandaloneDaoSampleModule mod = ensureAttachedModule(sandboxPlayer, StandaloneDaoSampleModule.class);
						RequestInvariantAuditor.RequestAuditSession session = RequestInvariantAuditor.beginRequest(
								new ItemHandler(),
								sandboxPlayer,
								new ProtobufProtocol(PbProtocol.ItemSellRequest_0b000007, ItemSellRequest_0b000007.getDefaultInstance()));
						Throwable caught = null;
						try (PlayerWriteGuard.Scope ignored = PlayerWriteGuard.begin(sandboxPlayer)) {
							RequestInvariantAuditor.markInvokerEntered(true);
							StandaloneDaoSampleService.mutateStateAndPersistToDao(sandboxPlayer.getPlayerId(), mod);
						} catch (Throwable t) {
							caught = t;
						} finally {
							try {
								RequestInvariantAuditor.endRequestAndVerify(session, caught);
							} catch (Throwable auditErr) {
								if (caught == null) {
									caught = auditErr;
								}
							}
						}
						if (caught != null) {
							return ProbeExecutionResult.failure(1, "standaloneDaoAudit", caught);
						}
						return ProbeExecutionResult.success(1);
					});
				} catch (Throwable outer) {
					return ProbeExecutionResult.failure(1, "standaloneDaoAuditOuter", outer);
				} finally {
					SandboxExecutionGuard.releaseSandboxPlayer(sandboxPlayer);
					SandboxExecutionGuard.setSandboxThreadMuted(false);
				}
			}
		};

		MutationGateConfig synergyCfg = new MutationGateConfig(
				List.of(StandaloneDaoSampleService.class),
				archSynergyProbe,
				Set.of("mutateStateAndPersistToDao"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				1.00,
				true,
				2500L,
				0,
				true);
		MutationGateReport synergyReport = InJvmMutationEngine.execute(synergyCfg);
		synergyReport.assertGatePassed();
		Assertions.assertTrue(synergyReport.getArchGuardKilledCount() >= 1,
				"剥离独立表 DAO 落库调用后必须被第一阶段 RequestInvariantAuditor 以 ArchitectureInvariantError 协同杀死");

		// 确认第一阶段串行域守卫在热变异恢复后依然 100% 生效（跨玩家邮箱写字段仍抛 ArchitectureInvariantError）
		Assertions.assertTrue(ModuleMailboxGuardInstaller.isBytecodeGuardInstrumented(),
				"字节码串行域守卫必须保持激活");
		Player ownerPlayer = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
		try {
			SampleQuotaGiftModule guardedMod = MailboxExecutionScope.callWithEntity(
					ownerPlayer.getPlayerId(),
					() -> ensureAttachedModule(ownerPlayer, SampleQuotaGiftModule.class));
			Assertions.assertThrows(ArchitectureInvariantError.class, () -> {
				MailboxExecutionScope.runWithEntity(OTHER_SANDBOX_PLAYER_ID, () -> guardedMod.recordPurchase(1));
			}, "热变异还原后，跨玩家邮箱修改 BasePlayerModule 子类字段仍必须立即抛出 ArchitectureInvariantError");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(ownerPlayer);
		}

		// 第二部分：对真实生产业务类 ItemHandler#sell 执行同进程内存热变异并验证高危零存活与无损还原
		ItemConfig decomposableItem = findFirstDecomposableItem();
		Assertions.assertNotNull(decomposableItem, "正式配表 ItemManager 中必须存在可分解出售的道具配置");

		InProcessAcceptanceKit.ensureHandlerRegistered(0x0b, ItemHandler::new);
		VerificationProbe liveItemSellProbe = buildCleanRoomItemSellContractProbe(decomposableItem);

		MutationGateConfig liveItemCfg = new MutationGateConfig(
				List.of(ItemHandler.class),
				liveItemSellProbe,
				Set.of("sell"),
				Set.of(MutationOperator.values()),
				0.80,
				true,
				2000L,
				0,
				true);

		MutationGateReport liveReport = InJvmMutationEngine.execute(liveItemCfg);
		liveReport.assertGatePassed();
		Set<MutationOperator> liveCriticalOps = EnumSet.noneOf(MutationOperator.class);
		for (MutantOutcome o : liveReport.getOutcomes()) {
			if (o.point().operator().isCritical()) {
				liveCriticalOps.add(o.point().operator());
			}
		}
		Assertions.assertTrue(liveCriticalOps.contains(MutationOperator.GAME_COST_DEDUCTION_REMOVAL),
				"真实生产类 ItemHandler#sell 必须命中扣费/扣道具 CRITICAL 变异算子");
		Assertions.assertTrue(liveCriticalOps.contains(MutationOperator.GAME_REWARD_GRANT_REMOVAL),
				"真实生产类 ItemHandler#sell 必须命中发分解奖励 CRITICAL 变异算子");
		Assertions.assertTrue(liveCriticalOps.contains(MutationOperator.GAME_GUARD_FAIL_REMOVAL),
				"真实生产类 ItemHandler#sell 必须命中错误码守卫 CRITICAL 变异算子");
		Assertions.assertEquals(0, liveReport.getCriticalSurvivors().size(),
				"真实生产类 ItemHandler#sell 的扣道具、发分解奖励与错误码回包等高危变异必须 100% 杀死");

		// 变异结束后再跑一次探针，确认生产 ItemHandler 字节码已 100% 完好恢复，且第一阶段跨玩家写守卫依然完好有效（P3-6）
		VerificationProbe.ProbeExecutionResult postRestore = liveItemSellProbe.execute();
		Assertions.assertTrue(postRestore.passed(), "热变异卸载还原后生产 ItemHandler 协议处理必须完全正常");
		Player p1 = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
		try {
			SampleQuotaGiftModule mod = ensureAttachedModule(p1, SampleQuotaGiftModule.class);
			Assertions.assertThrows(ArchitectureInvariantError.class, () ->
					MailboxExecutionScope.runWithEntity(MUTATION_SANDBOX_PLAYER_ID + 1L, () -> mod.recordPurchase(1)),
					"热变异卸载还原后第一阶段 ModuleFieldAccessGuard 跨玩家越界写拦截必须依然完好生效");
		} finally {
			SandboxExecutionGuard.releaseSandboxPlayer(p1);
		}
	}

	private static ItemConfig findFirstDecomposableItem() {
		if (ItemManager.instance() == null) {
			return null;
		}
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if (cfg.Decompose != null
					&& cfg.Decompose.length == 2
					&& cfg.Decompose[0] > 0
					&& cfg.Decompose[1] > 1
					&& cfg.Decompose[0] != cfg.ID) {
				return cfg;
			}
		}
		return null;
	}

	private static VerificationProbe buildCleanRoomItemSellContractProbe(ItemConfig item) {
		return new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "CleanRoomItemSellContractProbe[item=" + item.ID + "]";
			}

			@Override
			public ProbeExecutionResult execute() {
				Player player = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
				try {
					// 契约用例 A：出售 3 个合法可分解道具（3*x != 3+x 对任意 x>=2 恒成立），精确核验原道具扣减 -3 与分解奖励 +3*Decompose[1]
					SandboxResetter.resetModules(player, "item", "currency");
					MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
						PlayerHelper.addResources(player, item.ID, 4, OpType.GM, false);
					});
					Map<String, Object> sellReq = Map.of(
							"id", List.of(item.ID),
							"count", List.of(3));
					Map<String, Object> sellRes = InProcessAcceptanceKit.invokeProto(
							player.getPlayerId(),
							PbProtocol.ItemSellRequest_0b000007,
							sellReq);
					InProcessAcceptanceKit.assertProtocolSuccess(sellRes);
					InProcessAcceptanceKit.assertResourceDelta(sellRes, item.ID, -3L);
					InProcessAcceptanceKit.assertResourceDelta(sellRes, item.Decompose[0], (long) item.Decompose[1] * 3L);

					// 契约用例 B：出售超出库存数量，核验资源不足错误码拦截
					Map<String, Object> notEnoughReq = Map.of(
							"id", List.of(item.ID),
							"count", List.of(99));
					Map<String, Object> notEnoughRes = InProcessAcceptanceKit.invokeProto(
							player.getPlayerId(),
							PbProtocol.ItemSellRequest_0b000007,
							notEnoughReq);
					InProcessAcceptanceKit.assertErrorCode(notEnoughRes, ErrorMsgEnum.resource_not_enough.getId());

					// 契约用例 C：传入非道具表货币 ID（ItemManager 查无配置），核验 config_data_not_found 错误码拦截
					int executed = 2;
					Assertions.assertNull(ItemManager.instance().getNullable(Asset.gold.ID),
							"正式配表中货币 ID(Asset.gold) 不应出现在 ItemManager，确保 config_data_not_found 契约分支必然执行");
					MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
						PlayerHelper.addResources(player, Asset.gold.ID, 5, OpType.GM, false);
					});
					Map<String, Object> missingCfgReq = Map.of(
							"id", List.of(Asset.gold.ID),
							"count", List.of(1));
					Map<String, Object> missingCfgRes = InProcessAcceptanceKit.invokeProto(
							player.getPlayerId(),
							PbProtocol.ItemSellRequest_0b000007,
							missingCfgReq);
					InProcessAcceptanceKit.assertErrorCode(missingCfgRes, ErrorMsgEnum.config_data_not_found.getId());
					executed++;

					return ProbeExecutionResult.success(executed);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(1, "itemSellContract", t);
				} finally {
					SandboxExecutionGuard.releaseSandboxPlayer(player);
				}
			}
		};
	}

	/**
	 * 第一轮审查加固回归（净室 AST 门禁）：覆盖全位置声明扫描、Unicode 转义预解码、反射/MethodHandles/Unsafe 后门、
	 * 伪造 ensureHandlerRegistered、静态导入、原始 getModules() 逃逸、空断言与条件吞断言以及安全显式导入免误伤。
	 */
	@Test
	public void testAuditRound1CleanRoomAstBypassHardening() {
		CleanRoomIsolationPolicy fullPolicy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of(
						"cn.game.games.net.game.module.shop.ShopHandler",
						"cn.game.games.net.game.module.shop.ShopModule"),
				Set.of("cn.game.games.net.game.module.shop"));

		// 反例 1：var + player.getModules().get("...ShopModule") 原始容器逃逸
		String varGetModulesEscape = """
				package cn.game.games.net.game.gm.acceptance;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class VarEscapeTest {
				    @Test
				    public void testEscape() {
				        var mod = player.getModules().get("cn.game.games.net.game.module.shop.ShopModule");
				        Assertions.assertNotNull(mod);
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("VarEscapeTest.java", varGetModulesEscape, fullPolicy),
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"必须拦截 var + player.getModules().get(FQCN) 逃逸");

		// 反例 2：字段、构造器、继承、强转、instanceof、泛型实参越界耦合
		String allDeclarationSites = """
				package cn.game.games.net.game.gm.acceptance;
				import java.util.List;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				import cn.game.games.net.game.module.shop.ShopModule;
				public class DeclBypassTest extends ShopModule {
				    private ShopModule fieldRef;
				    private List<ShopModule> genericList;
				    public DeclBypassTest(ShopModule m) {
				        this.fieldRef = m;
				        Object o = (ShopModule) m;
				        boolean flag = o instanceof ShopModule;
				        Assertions.assertTrue(flag);
				    }
				    @Test
				    public void testSub() {
				        Assertions.assertNotNull(fieldRef);
				    }
				}
				""";
		List<CleanRoomViolation> declViolations = CleanRoomIsolationVerifier.verifySource(
				"DeclBypassTest.java", allDeclarationSites, fullPolicy);
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "extends ShopModule"), "extends ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "fieldRef"), "字段 fieldRef 必须拦截");
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule m"), "构造器参数 ShopModule m 必须拦截");
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "(ShopModule)"), "强转 (ShopModule) 必须拦截");
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "instanceof ShopModule"), "instanceof ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(declViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule"), "泛型实参 ShopModule 必须拦截");

		// 反例 3：伪造本地 ensureHandlerRegistered、Unicode 转义绕过、全限定 Unsafe 与 MethodHandles/Class.forName/ReflectionTestUtils
		String bypassTricks = """
				package cn.game.games.net.game.gm.acceptance;
				import java.lang.invoke.MethodHandles;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				import cn.game.games.net.game.module.shop.ShopHandler;
				public class SneakyBypassTest {
				    private void ensureHandlerRegistered(int id, java.util.function.Supplier<?> s) {}
				    @Test
				    public void testSneaky() throws Throwable {
				        ensureHandlerRegistered(0x15, ShopHandler::new);
				        Class<?> c = Class.forName("cn.game.games.net.game.module.shop.Shop\\u004dodule");
				        Object u = sun.misc.Unsafe.class.getField("theUnsafe");
				        Object m = MethodHandles.lookup().findVirtual(Object.class, "toString", null);
				        ReflectionTestUtils.setField(u, "x", m);
				        Assertions.assertNotNull(c);
				    }
				}
				""";
		List<CleanRoomViolation> sneakyViolations = CleanRoomIsolationVerifier.verifySource(
				"SneakyBypassTest.java", bypassTricks, fullPolicy);
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ensureHandlerRegistered"), "伪造本地 ensureHandlerRegistered 必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopHandler::new"), "非规范注册 ShopHandler::new 必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "Class.forName"), "Unicode 解码后的 ShopModule FQCN 必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "Class.forName"), "Class.forName 反射必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "Unsafe"), "全限定 sun.misc.Unsafe 必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "findVirtual"), "MethodHandles.findVirtual 必须拦截");
		Assertions.assertTrue(hasSymbol(sneakyViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "ReflectionTestUtils"), "ReflectionTestUtils 必须拦截");

		// 反例 4：forbiddenPackagePrefixes 为空时 import static ShopModule.buyItem 仍必须拦截
		CleanRoomIsolationPolicy classOnlyPolicy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule"),
				Set.of());
		String staticImportBypass = """
				package cn.game.games.net.game.gm.acceptance;
				import static cn.game.games.net.game.module.shop.ShopModule.buyItem;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class StaticImportTest {
				    @Test
				    public void testCall() {
				        Assertions.assertTrue(true);
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("StaticImportTest.java", staticImportBypass, classOnlyPolicy),
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"即使 forbiddenPackagePrefixes 为空，import static 禁用类成员也必须拦截");

		// 反例 5：本地空壳 assertNothing()、条件吞断言 if (false) throw e 与方法引用空回调
		String vacuousAndConditionalSwallow = """
				package cn.game.games.net.game.gm.acceptance;
				import org.junit.jupiter.api.Test;
				public class VacuousTrickTest {
				    private void assertNothing() {}
				    private void emptyCallback() {}
				    @Test
				    public void testFakeAssertHelper() {
				        assertNothing();
				    }
				    @Test
				    public void testConditionalSwallow() {
				        try {
				            org.junit.jupiter.api.Assertions.fail("boom");
				        } catch (AssertionError e) {
				            if (false) {
				                throw e;
				            }
				        }
				    }
				    @Test
				    public void testEmptyMethodRefCallback() {
				        ctx.executeContractCase("C1", "title", this::emptyCallback);
				    }
				}
				""";
		List<CleanRoomViolation> trickViolations = CleanRoomIsolationVerifier.verifySource(
				"VacuousTrickTest.java", vacuousAndConditionalSwallow, fullPolicy);
		Assertions.assertTrue(hasKind(trickViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"本地空方法 assertNothing() 与空方法引用 executeContractCase 必须拦截为 VACUOUS_TEST_NO_ASSERTION");
		Assertions.assertTrue(hasKind(trickViolations, CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR),
				"catch (AssertionError) 中仅在条件分支 throw 必须拦截为 SWALLOWED_ASSERTION_ERROR");

		// 正例 6：同包测试显式从安全包导入 AssertHelper/ProtobufHelper 时绝不误报
		String safeExplicitImport = """
				package cn.game.games.net.game.module.shop;
				import cn.game.games.net.game.gm.acceptance.AssertHelper;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class SafeHelperImportTest {
				    @Test
				    public void testSafe() {
				        AssertHelper helper = new AssertHelper();
				        Assertions.assertNotNull(helper);
				    }
				}
				""";
		List<CleanRoomViolation> safeViolations = CleanRoomIsolationVerifier.verifySource(
				"SafeHelperImportTest.java", safeExplicitImport, fullPolicy);
		Assertions.assertTrue(safeViolations.isEmpty(),
				"显式从安全包导入的 AssertHelper 不应被同包后缀启发式误杀，实际=" + safeViolations);
	}

	/**
	 * 第一轮审查加固回归（引擎、算子过滤、看门狗定时中断与 JUnit 5 探针语义）：
	 * 验证 NaN 配置拦截、failOnZeroMutants=false 可达、SampleQuotaGiftService#checkResetDaily 变异恢复、
	 * sendProtocol(msg, 0) 与 DAO.execute SELECT 读查询跳过、PaymentReply#fail 变异、阻塞看门狗中断、
	 * 重写方法去重、TestAbortedException 跳过、@AfterAll 失败透传、主断言+suppressed 超时不误判 TIMED_OUT 及 LinkageError 硬阻断。
	 */
	@Test
	public void testAuditRound1MutationEngineWatchdogOperatorsAndProbeHardening() {
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "OkProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};

		// 1. MutationGateConfig 拒绝 NaN / Infinity
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(), Double.NaN, true, 500L, 0, true));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(), Double.POSITIVE_INFINITY, true, 500L, 0, true));

		// 2. failOnZeroMutants = false 时空目标类门禁可达通过
		MutationGateConfig allowZeroCfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.EmptyNoOpTarget.class),
				okProbe, Set.of(), Set.of(), 0.80, true, 500L, 0, false);
		MutationGateReport zeroAllowedReport = InJvmMutationEngine.execute(allowZeroCfg);
		Assertions.assertEquals(0, zeroAllowedReport.getTotalMutants());
		Assertions.assertTrue(zeroAllowedReport.isGatePassed(), "failOnZeroMutants=false 且字节码无损恢复时应允许通过");

		// 3. 修复 isFrameworkGuardOrLoggerOwner 前缀误伤后，SampleQuotaGiftService#buyGift 必须真实生成 checkResetDaily 的 CRITICAL 变异点
		MutationGateConfig resetCheckCfg = new MutationGateConfig(
				List.of(SampleQuotaGiftService.class),
				JUnit5ProbeRunner.forTestClasses(List.of(StrongCleanRoomGiftFixture.class)),
				Set.of("buyGift"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				1.00,
				true,
				2500L,
				0,
				true);
		MutationGateReport resetReport = InJvmMutationEngine.execute(resetCheckCfg);
		resetReport.assertGatePassed();
		Assertions.assertEquals(1, resetReport.getTotalMutants(),
				"SampleQuotaGiftService#buyGift 中的 module.checkResetDaily 必须生成 1 个 GAME_PERSISTENCE_AND_RESET_REMOVAL 变异点");

		// 4. sendProtocol(msg, 0) 等价 0 码与 DAO.execute SELECT 读查询跳过；PaymentReply#fail 必须生成 CRITICAL 变异点
		MutationGateConfig zeroErrCfg = new MutationGateConfig(
				List.of(AuditRound1OperatorFixture.class),
				okProbe,
				Set.of("sendSuccessWithZero", "readDaoQuery"),
				Set.of(MutationOperator.GAME_GUARD_FAIL_REMOVAL, MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				true,
				500L,
				0,
				false);
		MutationGateReport zeroErrReport = InJvmMutationEngine.execute(zeroErrCfg);
		Assertions.assertEquals(0, zeroErrReport.getTotalMutants(),
				"sendProtocol(msg, 0) 与 DAO.execute(SELECT) 不得产生高危等价/只读误判变异点");

		MutationGateConfig paymentFailCfg = new MutationGateConfig(
				List.of(AuditRound1OperatorFixture.class),
				okProbe,
				Set.of("failAsyncPayment"),
				Set.of(MutationOperator.GAME_GUARD_FAIL_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true);
		MutationGateReport paymentFailReport = InJvmMutationEngine.execute(paymentFailCfg);
		Assertions.assertEquals(1, paymentFailReport.getTotalMutants(),
				"PaymentReply#fail 必须被 GAME_GUARD_FAIL_REMOVAL 识别并生成 1 个高危变异点");

		// 5. 守护定时看门狗必须在阻塞 sleep 变异场景毫秒级中断并记为 TIMED_OUT，且不泄漏线程中断位
		VerificationProbe blockingProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "BlockingWatchdogProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					int v = AuditRound1BlockingFixture.returnOrBlock(false);
					Assertions.assertEquals(1, v);
					return ProbeExecutionResult.success(1);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(1, "returnOrBlock", t);
				}
			}
		};
		MutationGateConfig blockingCfg = new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				blockingProbe,
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				150L,
				0,
				true);
		MutationGateReport blockingReport = InJvmMutationEngine.execute(blockingCfg);
		blockingReport.assertGatePassed();
		Assertions.assertEquals(1, blockingReport.getTimedOutCount(),
				"变异导致进入 Thread.sleep(5000) 时必须被守护定时看门狗中断并记为 TIMED_OUT");
		Assertions.assertFalse(Thread.currentThread().isInterrupted(), "disarm 后不得残留当前线程中断标志");

		// 6. JUnit5ProbeRunner 继承重写方法去重（精准区分父/子类执行）、TestAbortedException 跳过与 @AfterAll 失败透传
		OverrideParentFixture.PARENT_INVOCATIONS.set(0);
		OverrideChildFixture.CHILD_INVOCATIONS.set(0);
		VerificationProbe.ProbeExecutionResult overrideRes = JUnit5ProbeRunner
				.forTestClasses(List.of(OverrideChildFixture.class)).execute();
		Assertions.assertTrue(overrideRes.passed());
		Assertions.assertEquals(0, OverrideParentFixture.PARENT_INVOCATIONS.get(), "被重写的父类 @Test 方法不得执行");
		Assertions.assertEquals(1, OverrideChildFixture.CHILD_INVOCATIONS.get(), "子类重写 @Test 方法必须精准执行 1 次");

		VerificationProbe.ProbeExecutionResult abortedRes = JUnit5ProbeRunner
				.forTestClasses(List.of(AbortedAssumptionFixture.class)).execute();
		Assertions.assertTrue(abortedRes.passed(), "Assumptions.assumeTrue(false) 不得误判为失败杀死变异");
		Assertions.assertEquals(0, abortedRes.executedCases(), "被中止的假设用例不得计入 executedCases");

		VerificationProbe.ProbeExecutionResult afterAllFailRes = JUnit5ProbeRunner
				.forTestClasses(List.of(FailingAfterAllFixture.class)).execute();
		Assertions.assertFalse(afterAllFailRes.passed(), "@AfterAll 抛错在无主失败时不得被静默吞没");

		// 7. 主异常为 AssertionError 且 suppressed 附着 MutationTimeoutError 时必须判 KILLED（而非 TIMED_OUT）
		VerificationProbe suppressedTimeoutProbe = new VerificationProbe() {
			private boolean firstRun = true;

			@Override
			public String getProbeName() {
				return "SuppressedTimeoutProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				if (firstRun) {
					firstRun = false;
					return ProbeExecutionResult.success(1);
				}
				AssertionError primary = new AssertionError("real business assertion failure");
				primary.addSuppressed(new MutationTimeoutError("teardown timeout"));
				return ProbeExecutionResult.failure(1, "case1", primary);
			}
		};
		MutationGateConfig suppressedCfg = new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				suppressedTimeoutProbe,
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				500L,
				0,
				true);
		MutationGateReport suppressedReport = InJvmMutationEngine.execute(suppressedCfg);
		Assertions.assertEquals(1, suppressedReport.getKilledCount(), "主异常为 AssertionError 时必须判为 KILLED");
		Assertions.assertEquals(0, suppressedReport.getTimedOutCount(), "suppressed 中的 MutationTimeoutError 不得把 KILLED 降级为 TIMED_OUT");

		// 8. LinkageError（如嵌套 suppressed 中的 NoSuchMethodError）必须触发 INVALID_MUTANT_BYTECODE 硬阻断
		VerificationProbe linkageDefectProbe = new VerificationProbe() {
			private boolean firstRun = true;

			@Override
			public String getProbeName() {
				return "LinkageDefectProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				if (firstRun) {
					firstRun = false;
					return ProbeExecutionResult.success(1);
				}
				RuntimeException wrapper = new RuntimeException("outer");
				RuntimeException inner = new RuntimeException("suppressed");
				inner.initCause(new NoSuchMethodError("broken bytecode descriptor"));
				wrapper.addSuppressed(inner);
				return ProbeExecutionResult.failure(1, "caseLinkage", wrapper);
			}
		};
		MutationGateConfig linkageCfg = new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				linkageDefectProbe,
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				500L,
				0,
				true);
		IllegalStateException linkageEx = Assertions.assertThrows(IllegalStateException.class,
				() -> InJvmMutationEngine.execute(linkageCfg));
		Assertions.assertTrue(linkageEx.getMessage().contains("INVALID_MUTANT_BYTECODE"));

		// 9. P3 算子扩容与短纯业务方法防误跳过：覆盖除/模/浮点乘/全向位移/异或、F/D/B/S/C 返回值及 <=4 指令纯函数 add/feeRate
		VerificationProbe numericMathProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "P3NumericAndMathProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					Assertions.assertEquals(45, P3NumericAndMathFixture.calcDiscountAndMod(200, 5, 7));
					Assertions.assertEquals(37L, P3NumericAndMathFixture.calcLongDivAndShift(64L, 4L, 2));
					Assertions.assertEquals(1073741831, P3NumericAndMathFixture.calcIntShiftsAndXor(32, 2, -16));
					Assertions.assertEquals(15.0f, P3NumericAndMathFixture.scaleFloat(6.0f, 5.0f, 2.0f), 1e-5f);
					Assertions.assertEquals(20.0d, P3NumericAndMathFixture.scaleDouble(8.0d, 5.0d, 2.0d), 1e-9d);
					Assertions.assertEquals((byte) 16, P3NumericAndMathFixture.shiftByte(4, 2));
					Assertions.assertEquals((short) 5, P3NumericAndMathFixture.modShort(25L, 10L));
					Assertions.assertEquals('C', P3NumericAndMathFixture.shiftChar(268L, 2));
					Assertions.assertEquals(8, P3NumericAndMathFixture.add(3, 5));
					Assertions.assertEquals(5, P3NumericAndMathFixture.feeRate());
					return ProbeExecutionResult.success(10);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(10, "p3NumericMath", t);
				}
			}
		};
		MutationGateConfig numericMathCfg = new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class),
				numericMathProbe,
				Set.of(),
				Set.of(MutationOperator.MATH_AND_INCREMENTS, MutationOperator.RETURN_VALUES),
				1.00,
				true,
				1500L,
				0,
				true);
		MutationGateReport numericMathReport = InJvmMutationEngine.execute(numericMathCfg);
		numericMathReport.assertGatePassed();
		Assertions.assertEquals(29, numericMathReport.getTotalMutants(),
				"扩展后的算术/位移/异或、F/D/B/S/C 返回值与短纯函数 add/feeRate 应精确产出 29 个变异点且 100% 杀死");

		// 10. P3 超时占比上限与非正超时配置校验：>= 3 个变异点全量超时即使 score=1.00 也必须阻断门禁
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class), okProbe, Set.of(), Set.of(), 0.80, true, 500L, 0, true, Double.NaN));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class), okProbe, Set.of(), Set.of(), 0.80, true, 500L, 0, true, 0.0));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class), okProbe, Set.of(), Set.of(), 0.80, true, 0L, 0, true, 0.50));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class), okProbe, Set.of(), Set.of(), 0.80, true, -10L, 0, true, 0.50));
		VerificationProbe allTimeoutProbe = new VerificationProbe() {
			private boolean baseline = true;

			@Override
			public String getProbeName() {
				return "AllTimeoutFalseGreenProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				if (baseline) {
					baseline = false;
					return ProbeExecutionResult.success(1);
				}
				return ProbeExecutionResult.failure(1, "forcedTimeout", new MutationTimeoutError("synthetic timeout"));
			}
		};
		MutationGateConfig timeoutRatioCfg = new MutationGateConfig(
				List.of(P3NumericAndMathFixture.class),
				allTimeoutProbe,
				Set.of("calcDiscountAndMod"),
				Set.of(MutationOperator.MATH_AND_INCREMENTS, MutationOperator.RETURN_VALUES),
				0.80,
				true,
				500L,
				0,
				true,
				0.50);
		MutationGateReport timeoutRatioReport = InJvmMutationEngine.execute(timeoutRatioCfg);
		Assertions.assertTrue(timeoutRatioReport.getTotalMutants() >= 3);
		Assertions.assertEquals(1.00, timeoutRatioReport.getMutationScore(), 1e-6);
		Assertions.assertFalse(timeoutRatioReport.isTimedOutRatioOk(), "100% 超时占比必须触发异常超时拦截");
		Assertions.assertFalse(timeoutRatioReport.isGatePassed(), "超过 maxTimedOutRatio 必须阻断假绿放行");
		AssertionError ratioErr = Assertions.assertThrows(AssertionError.class, timeoutRatioReport::assertGatePassed);
		Assertions.assertTrue(ratioErr.getMessage().contains("超时占比异常阻断"));
	}

	/**
	 * 第二轮对抗审计核心漏洞专项回归：
	 * 覆盖方法引用反射绕过（CR-01）、同名内部类/方法遮蔽伪造（CR-02）、早退/finally 吞断言（CR-04）、
	 * 空壳断言 4 类绕过（CR-05）、字符串拼接/文本块（CR-06）、AST 声明/作用域盲区（CR-07）、
	 * 反射/FFM 黑名单与安全导入/BOM/尾点/空文件（CR-08~CR-10）、Watchdog 线程隔离（T2-01/T2-03）、
	 * 包装超时丢失 cause 归类（T2-04）、会话级唯一 mutantId（T2-08）及 JUnit5 探针全量 Fail-Fast（T3-01/T3-03/T3-08）。
	 */
	@Test
	public void testAuditRound2CleanRoomBypassWatchdogAndProbeHardening() throws Exception {
		// CR-10: 尾点包前缀自动归一化
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule", "cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop."));

		// CR-01 & CR-06: 方法引用反射黑名单 + 字符串拼接/文本块绕过
		String methodRefAndConcatSrc = """
				import java.util.function.Function;
				import java.util.function.BiConsumer;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class MethodRefBypassTest {
				    @Test
				    public void bypass() {
				        Function<String, Class<?>> loader = Class::forName;
				        String fqcn = "cn.game.games.net.game.module.shop." + "ShopModule";
				        loader.apply("cn.game.games.net.game.module.shop." + "ShopModule");
				        String block = \"\"\"
				                cn.game.games.net.game.module.shop.ShopModule
				                \"\"\";
				        System.out.println(fqcn + block);
				        Assertions.assertTrue(true);
				    }
				}
				""";
		List<CleanRoomViolation> cr01Violations = CleanRoomIsolationVerifier.verifySource("MethodRefBypassTest.java", methodRefAndConcatSrc, policy);
		Assertions.assertTrue(hasKind(cr01Violations, CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"Class::forName 方法引用必须触发 REFLECTION_BACKDOOR");
		Assertions.assertTrue(hasKind(cr01Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"字符串拼接的禁止类 FQCN 必须触发 FORBIDDEN_IMPL_COUPLING");

		// CR-02: 同名内部类遮蔽 Assertions 与 import static + 局部重载伪造 ensureHandlerRegistered
		String shadowedAssertSrc = """
				import org.junit.jupiter.api.Test;
				public class FakeAssertTest {
				    static class Assertions {
				        static void assertTrue(boolean b) {}
				    }
				    @Test
				    public void vacuous() {
				        Assertions.assertTrue(false);
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("FakeAssertTest.java", shadowedAssertSrc, policy),
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"同名内部类 Assertions 遮蔽必须被拦截");

		String spoofedStaticExemptSrc = """
				import static cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit.ensureHandlerRegistered;
				import cn.game.games.net.game.module.shop.ShopHandler;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class SpoofedExemptTest {
				    static void ensureHandlerRegistered(String fake, java.util.function.Supplier<ShopHandler> s) {}
				    @Test
				    public void bypass() {
				        ensureHandlerRegistered("fake", ShopHandler::new);
				        Assertions.assertTrue(true);
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("SpoofedExemptTest.java", spoofedStaticExemptSrc, policy),
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"保留 import static 后局部声明同名 ensureHandlerRegistered 重载必须被拦截");

		// CR-04: catch(AssertionError) 早退 return 与 finally { return; } 吞断言
		String earlyReturnCatchSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class CatchBypassTest {
				    @Test
				    public void earlyReturn() {
				        try { Assertions.fail("boom"); }
				        catch (AssertionError e) { if (true) { return; } throw e; }
				    }
				    @Test
				    public void finallyReturn() {
				        try { Assertions.fail("boom"); }
				        catch (AssertionError e) { try { throw e; } finally { return; } }
				    }
				}
				""";
		long swallowCount = CleanRoomIsolationVerifier.verifySource("CatchBypassTest.java", earlyReturnCatchSrc, policy).stream()
				.filter(v -> v.kind() == CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR)
				.count();
		Assertions.assertEquals(2L, swallowCount, "早退 return 与 finally { return; } 两种吞断言绕过均必须被拦截");

		// CR-05: 局部 executeContractCase()、if (false) 死代码断言、变量重赋值空回调、重载方法引用空壳
		String vacuousVariantsSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class VacuousVariantsTest {
				    private void executeContractCase() {}
				    private void verify() {}
				    private void verify(int x) { Assertions.assertTrue(x > 0); }
				    @Test
				    public void t1() { executeContractCase(); }
				    @Test
				    public void t2() { if (false) { Assertions.fail("dead"); } }
				    @Test
				    public void t3(Object ctx) {
				        Runnable r = () -> Assertions.assertTrue(true);
				        r = () -> {};
				        ((cn.game.games.net.game.gm.acceptance.AcceptanceContext) ctx).executeContractCase("C1", "t", r);
				    }
				    @Test
				    public void t4(Object ctx) {
				        ((cn.game.games.net.game.gm.acceptance.AcceptanceContext) ctx).executeContractCase("C2", "t", this::verify);
				    }
				}
				""";
		List<CleanRoomViolation> vacuousViolations = CleanRoomIsolationVerifier.verifySource("VacuousVariantsTest.java", vacuousVariantsSrc, policy);
		Assertions.assertTrue(hasSymbol(vacuousViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "method executeContractCase"), "局部声明 executeContractCase 必须拦截");
		Assertions.assertTrue(hasSymbol(vacuousViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "@Test t1"), "t1 调用空 executeContractCase 必须拦截");
		Assertions.assertTrue(hasSymbol(vacuousViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "@Test t2"), "t2 if(false) 死代码断言必须拦截");
		Assertions.assertTrue(hasSymbol(vacuousViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "executeContractCase(\"C1\")"), "t3 重赋值空回调必须拦截");
		Assertions.assertTrue(hasSymbol(vacuousViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "executeContractCase(\"C2\")"), "t4 含空重载方法引用必须拦截");

		// CR-07 & CR-08: WildcardType、ArrayCreationExpr、RecordDeclaration、(mod).x()、匿名类捕获外层 var 与动态 getModule(var)
		String astBlindSpotsSrc = """
				import java.util.List;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class AstBlindSpotsTest {
				    record Wrapper(cn.game.games.net.game.module.shop.ShopModule m) {}
				    @Test
				    public void probe(cn.game.games.cache.entity.Player player, Class<?> dynClass) {
				        List<? extends cn.game.games.net.game.module.shop.ShopModule> list = List.of();
				        Object arr = new cn.game.games.net.game.module.shop.ShopModule[1];
				        var mod = player.getModule(dynClass);
				        Runnable r = new Runnable() {
				            @Override
				            public void run() { (mod).toString(); }
				        };
				        r.run();
				        Assertions.assertNotNull(arr);
				        Assertions.assertNotNull(list);
				    }
				}
				""";
		List<CleanRoomViolation> cr07Violations = CleanRoomIsolationVerifier.verifySource("AstBlindSpotsTest.java", astBlindSpotsSrc, policy);
		Assertions.assertTrue(hasSymbol(cr07Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule m"), "record 组件 ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(cr07Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule"), "WildcardType 上界 ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(cr07Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule[1]"), "new ShopModule[1] 必须拦截");
		Assertions.assertTrue(hasSymbol(cr07Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getModule(dynClass)"), "动态 getModule(dynClass) 必须拦截");
		Assertions.assertTrue(hasSymbol(cr07Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "(mod).toString()"), "匿名类捕获 (mod) 必须拦截");

		// CR-09 & CR-10: UTF-8 BOM 剥离、显式导入安全包同名类不误报、空文件必须拦截
		String bomSafeImportedSrc = "\uFEFF" + """
				package cn.game.games.net.game.module.shop;
				import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
				import com.example.safe.ShopModule;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class BomSafeImportTest {
				    @Test
				    public void ok() {
				        ShopModule safe = null;
				        Assertions.assertNull(safe);
				    }
				}
				""";
		List<CleanRoomViolation> safeBomViolations = CleanRoomIsolationVerifier.verifySource("BomSafeImportTest.java", bomSafeImportedSrc, policy);
		Assertions.assertTrue(safeBomViolations.isEmpty(),
				"带 UTF-8 BOM 且显式导入安全包同名类的测试不得被误杀: " + safeBomViolations);
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("EmptyCommentOnly.java", "// empty file\n", policy),
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"空/纯注释测试文件必须触发 VACUOUS_TEST_NO_ASSERTION");

		// T2-01 & T2-03: Watchdog 仅作用于 ownerThread，主线程触发超时后，无关后台线程调用 checkDeadline 不得抛错或受污染
		MutationExecutionWatchdog.arm(60L);
		try {
			try {
				Thread.sleep(200L);
			} catch (InterruptedException expectedByWatchdog) {
				// 预期：ownerThread 到达 60ms 预算后被看门狗守护定时器中断
			}
			Assertions.assertTrue(MutationExecutionWatchdog.isTimedOut(), "60ms 到期后 ownerThread 对应纪元应已进入 TIMED_OUT 态");
			AtomicReference<Throwable> bgError = new AtomicReference<>();
			Thread bgThread = new Thread(() -> {
				try {
					MutationExecutionWatchdog.checkDeadline();
				} catch (Throwable t) {
					bgError.set(t);
				}
			}, "unrelated-bg-thread");
			bgThread.start();
			bgThread.join(1000L);
			Assertions.assertNull(bgError.get(), "无关后台线程调用 checkDeadline() 不得被主线程看门狗误伤");
		} finally {
			MutationExecutionWatchdog.disarm();
			Assertions.assertFalse(Thread.currentThread().isInterrupted(), "disarm 后主线程不得残留中断标志");
		}

		// T2-04: 捕获超时/中断后丢弃 cause 重新包装为普通 RuntimeException 时，仍必须归类为 TIMED_OUT
		VerificationProbe rewrappedTimeoutProbe = new VerificationProbe() {
			private boolean first = true;

			@Override
			public String getProbeName() {
				return "RewrappedTimeoutProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				if (first) {
					first = false;
					return ProbeExecutionResult.success(1);
				}
				try {
					Thread.sleep(400L);
					return ProbeExecutionResult.success(1);
				} catch (InterruptedException e) {
					// 刻意丢弃 cause 包装为普通 RuntimeException，检验 T2-04 兜底归类
					return ProbeExecutionResult.failure(1, "rewrapped", new RuntimeException("operation cancelled without cause"));
				}
			}
		};
		MutationGateConfig rewrappedCfg = new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				rewrappedTimeoutProbe,
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				100L,
				0,
				true);
		MutationGateReport rewrappedReport = InJvmMutationEngine.execute(rewrappedCfg);
		Assertions.assertEquals(1, rewrappedReport.getTimedOutCount(),
				"丢弃 cause 重新包装超时异常时必须仍归类为 TIMED_OUT 而非 KILLED");
		Assertions.assertEquals(0, rewrappedReport.getKilledCount());

		// T2-08: 同一变异会话扫描多个目标类时，mutantId 必须全局唯一递增（不因切换类重置为 M001）
		MutationGateConfig multiClassCfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.class, P3NumericAndMathFixture.class),
				new VerificationProbe() {
					@Override
					public String getProbeName() {
						return "MultiClassIdUniquenessProbe";
					}

					@Override
					public ProbeExecutionResult execute() {
						try {
							Assertions.assertEquals(4, SampleLoopCalculator.countToTarget(4));
							Assertions.assertEquals(8, P3NumericAndMathFixture.add(3, 5));
							return ProbeExecutionResult.success(2);
						} catch (Throwable t) {
							return ProbeExecutionResult.failure(2, "multiClass", t);
						}
					}
				},
				Set.of("countToTarget", "add"),
				Set.of(MutationOperator.MATH_AND_INCREMENTS, MutationOperator.RETURN_VALUES),
				0.80,
				false,
				200L,
				0,
				true);
		MutationGateReport multiClassReport = InJvmMutationEngine.execute(multiClassCfg);
		Set<String> uniqueIds = new HashSet<>();
		for (MutantOutcome o : multiClassReport.getOutcomes()) {
			Assertions.assertTrue(uniqueIds.add(o.point().mutantId()),
					"同会话多类变异必须生成全局唯一 mutantId，发现冲突: " + o.point().mutantId());
		}
		Assertions.assertTrue(uniqueIds.size() >= 4);

		// T3-01, T3-03 & T3-08: JUnit5ProbeRunner 严格拒绝带参生命周期、private @Test、接口默认 @Test、父类 @Nested、空过滤与空子探针，且不误跳过包装的 TestAbortedException
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(ParameterizedLifecycleFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(PrivateTestFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(InterfaceDefaultTestFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(InheritedNestedChildFixture.class)).execute());
		Assertions.assertThrows(IllegalStateException.class,
				() -> JUnit5ProbeRunner.forTestClassesAndMethods(List.of(OverrideChildFixture.class), Set.of("nonExistentMethod")).execute());
		VerificationProbe okUnitProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "OkUnitProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		VerificationProbe zeroUnitProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "ZeroUnitProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(0);
			}
		};
		Assertions.assertThrows(IllegalStateException.class,
				() -> JUnit5ProbeRunner.composite(List.of(okUnitProbe, zeroUnitProbe)).execute(),
				"composite() 中任意子探针返回 0 执行用例必须立即 Fail-Fast");

		VerificationProbe.ProbeExecutionResult wrappedAbortRes = JUnit5ProbeRunner
				.forTestClasses(List.of(WrappedAbortedCauseFixture.class)).execute();
		Assertions.assertFalse(wrappedAbortRes.passed(),
				"业务 RuntimeException 包装 TestAbortedException 时不得误判为假设跳过");
	}

	/**
	 * 第三轮对抗审计核心缺陷专项回归：
	 * 覆盖 Player 31 个模块入口与 var 别名传播（P0-1/P2-7）、基于 AST 的跨文件 Helper 与非标准后缀生产类扫描（P0-2/P1-1）、
	 * 外包同名 Assertions/InProcessAcceptanceKit 防欺骗（P0-3）、常量字符串折叠与裸 try-finally 吞断言（P1-2/P1-3）、
	 * 反射/脚本/进程扩展黑名单（P1-5）、Watchdog 周期重中断（P1-7）、Phase 1 ldc 平凡 Getter 跳过（P2-1）、
	 * PUTFIELD 模块归属防 DTO 误判（P2-2）、DAO 嵌套 ANEWARRAY（P2-3）、TypeParameter/throws/switch 模式与未调用 Lambda（P2-5/P2-6）、
	 * 以及 JUnit5 父类 static @BeforeAll 保留与修饰符/元注解校验（P2-8）。
	 */
	@Test
	public void testAuditRound3CleanRoomPlayerGettersAstHelpersTransformerAndJUnitHardening() throws Exception {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule", "cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop"));

		// P0-1 & P2-7: Player 强类型 getShopModule()、批量入口与 var alias 传播必须全部拦截；非禁用 getCurrencyModule() 合法放行
		String playerBypassSrc = """
				import cn.game.games.cache.entity.Player;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class PlayerGetterBypassTest {
				    @Test
				    public void bypass(Player player) {
				        var shop = player.getShopModule();
				        var alias = shop;
				        alias.toString();
				        player.getAllModule();
				        player.getModuleSorted();
				        player.setModules(null);
				        player.getGoodsModule(1);
				        player.getAllGoodsModule();
				        Assertions.assertNotNull(player);
				    }
				}
				""";
		List<CleanRoomViolation> playerViolations = CleanRoomIsolationVerifier.verifySource("PlayerGetterBypassTest.java", playerBypassSrc, policy);
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getShopModule()"), "getShopModule() 必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "alias.toString()"), "var alias = shop 传播污染必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getAllModule()"), "getAllModule() 必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getModuleSorted()"), "getModuleSorted() 必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.setModules(null)"), "setModules(null) 必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getGoodsModule(1)"), "getGoodsModule(1) 必须拦截");
		Assertions.assertTrue(hasSymbol(playerViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.getAllGoodsModule()"), "getAllGoodsModule() 必须拦截");

		String safeCurrencyGetterSrc = """
				import cn.game.games.cache.entity.Player;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class SafeCurrencyGetterTest {
				    @Test
				    public void ok(Player player) {
				        long gold = player.getCurrencyModule().getCount(100002);
				        Assertions.assertTrue(gold >= 0);
				    }
				}
				""";
		Assertions.assertTrue(
				CleanRoomIsolationVerifier.verifySource("SafeCurrencyGetterTest.java", safeCurrencyGetterSrc, policy).isEmpty(),
				"未在禁读策略内的 getCurrencyModule() 余额观测不得被误伤");

		// P0-3: 外包同名 com.evil.Assertions / com.evil.InProcessAcceptanceKit 与无规范导入的同包伪造 Assertions 均必须拦截
		String spoofedExternalImportSrc = """
				import com.evil.Assertions;
				import com.evil.InProcessAcceptanceKit;
				import cn.game.games.net.game.module.shop.ShopHandler;
				import org.junit.jupiter.api.Test;
				public class SpoofedExternalTest {
				    @Test
				    public void bypass() {
				        InProcessAcceptanceKit.ensureHandlerRegistered(1, ShopHandler::new);
				        Assertions.assertTrue(false);
				    }
				}
				""";
		List<CleanRoomViolation> spoofedExtViolations = CleanRoomIsolationVerifier.verifySource("SpoofedExternalTest.java", spoofedExternalImportSrc, policy);
		Assertions.assertTrue(hasKind(spoofedExtViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING),
				"外包伪造 InProcessAcceptanceKit 不得获得 ShopHandler::new 豁免");
		Assertions.assertTrue(hasKind(spoofedExtViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"外包伪造 Assertions 不得被计为有效断言");

		String unimportedAssertionsSrc = """
				package com.samepkg.fake;
				import org.junit.jupiter.api.Test;
				public class UnimportedAssertionsTest {
				    @Test
				    public void fake() {
				        Assertions.assertTrue(false);
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("UnimportedAssertionsTest.java", unimportedAssertionsSrc, policy),
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"未从规范包导入的裸 Assertions.assertTrue 不得被信任为有效断言");

		// P1-2, P1-3, P1-5, P2-5, P2-6: 常量字符串折叠、裸 try-finally return、Runtime/ScriptEngine、TypeParameter/throws/pattern、未调用 Lambda 与 !true
		String compositeBypassSrc = """
				import javax.script.ScriptEngineManager;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class CompositeRound3BypassTest<T extends cn.game.games.net.game.module.shop.ShopModule> {
				    private static final String PKG = "cn.game.games.net.game.module.shop.";
				    @Test
				    public void testTryFinallyAndStrings(Object obj) throws cn.game.games.net.game.module.shop.ShopInternalException {
				        String target = PKG + "ShopModule";
				        Runtime.getRuntime();
				        new ScriptEngineManager();
				        if (obj instanceof cn.game.games.net.game.module.shop.ShopModule m) {
				            System.out.println(m);
				        }
				        try {
				            Assertions.assertNotNull(target);
				        } finally {
				            return;
				        }
				    }
				    @Test
				    public void testUnusedLambdaAndNegatedTrue() {
				        Runnable unused = () -> Assertions.assertTrue(false);
				        if (!true) {
				            Assertions.fail("dead");
				        }
				        System.out.println(unused);
				    }
				}
				""";
		List<CleanRoomViolation> compositeViolations = CleanRoomIsolationVerifier.verifySource("CompositeRound3BypassTest.java", compositeBypassSrc, policy);
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "Runtime.getRuntime()"), "Runtime.getRuntime() 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.REFLECTION_BACKDOOR, "ScriptEngineManager"), "ScriptEngineManager 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR, "try-finally"), "无 catch 裸 try-finally return 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "T extends"), "TypeParameter 上界 ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "throws"), "throws ShopInternalException 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "target = PKG"), "常量字符串折叠 PKG + ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ShopModule m"), "instanceof PatternExpr ShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(compositeViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "@Test testUnusedLambdaAndNegatedTrue"), "未调用 Lambda 与 if(!true) 必须拦截");

		// P0-2 & P1-1: 基于 AST 的同包兄弟 Helper 与非 cn.game FQN Helper 追踪 + 真实生产非标准后缀类（ItemUse）扫描
		Path tmpRoot = Files.createTempDirectory("cleanroom-r3-ast-helpers-");
		try {
			Path samePkgDir = tmpRoot.resolve("cn/game/fake");
			Files.createDirectories(samePkgDir);
			Path primaryTest = samePkgDir.resolve("MainCleanTest.java");
			Files.writeString(primaryTest, """
					package cn.game.fake;
					import org.junit.jupiter.api.Assertions;
					import org.junit.jupiter.api.Test;
					public class MainCleanTest {
					    @Test
					    public void ok() {
					        SamePkgEvilHelper.peek();
					        int result = 0;
					        Assertions.assertEquals(0, result);
					    }
					}
					""", StandardCharsets.UTF_8);
			Files.writeString(samePkgDir.resolve("SamePkgEvilHelper.java"), """
					package cn.game.fake;
					public class SamePkgEvilHelper {
					    public static void peek() {
					        com.evil.OffPkgHelper.hack();
					    }
					}
					""", StandardCharsets.UTF_8);
			Path offPkgDir = tmpRoot.resolve("com/evil");
			Files.createDirectories(offPkgDir);
			Files.writeString(offPkgDir.resolve("OffPkgHelper.java"), """
					package com.evil;
					import cn.game.games.net.game.module.shop.ShopModule;
					public class OffPkgHelper {
					    public static void hack() { new ShopModule(); }
					}
					""", StandardCharsets.UTF_8);
			AssertionError helperErr = Assertions.assertThrows(AssertionError.class, () ->
					DynamicMutationTargetRunner.verifyCleanRoomSourcesWithRoot(
							primaryTest.toString(),
							false,
							List.of(),
							Set.of("cn.game.games.net.game.module.shop.ShopModule"),
							Set.of("cn.game.games.net.game.module.shop"),
							tmpRoot));
			Assertions.assertTrue(helperErr.getMessage().contains("OffPkgHelper.java"),
					"AST 跨文件追踪必须穿透同包兄弟 SamePkgEvilHelper 定位到非 cn.game 包的 OffPkgHelper 违规");
		} finally {
			try (var walk = Files.walk(tmpRoot)) {
				for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(p);
				}
			}
		}

		Set<String> scannedMainClasses = new LinkedHashSet<>();
		Path mainSrc = Files.isDirectory(Path.of("src/main/java")) ? Path.of("src/main/java") : Path.of("game/src/main/java");
		DynamicMutationTargetRunner.collectProductionClassesInPackages(
				mainSrc, Set.of("cn.game.games.net.game.module.item"), scannedMainClasses);
		Assertions.assertTrue(scannedMainClasses.contains("cn.game.games.net.game.module.item.ItemUse"),
				"P1-1 扫描禁用包下真实生产类必须覆盖非标准后缀类 ItemUse");

		// P2-1, P2-2 & P2-3: Phase 1 ldc 织入后平凡 Getter 准确跳过；PUTFIELD 不误杀非模块 DTO；DAO 嵌套 String.format 只读不误判 CRITICAL
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "Round3OkProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		MutationGateReport trivialGetterReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(SampleQuotaGiftModule.class),
				okProbe,
				Set.of("getDailyBoughtCount"),
				Set.of(MutationOperator.values()),
				0.80,
				true,
				500L,
				0,
				false));
		Assertions.assertEquals(0, trivialGetterReport.getTotalMutants(),
				"Phase 1 织入 ldc; ldc; beforeRead 后，SampleQuotaGiftModule#getDailyBoughtCount 仍须识别为平凡 Getter 并跳过");

		MutationGateReport dtoWriteReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound3DtoWriteModule.class),
				okProbe,
				Set.of("writeTransientDtoOnly"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				true,
				500L,
				0,
				false));
		Assertions.assertEquals(0, dtoWriteReport.getTotalMutants(),
				"BasePlayerModule 子类方法内修改非模块 DTO 字段不得被误标为 CRITICAL 持久化变异");

		MutationGateReport nestedDaoReadReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound3DaoNestedVarargsFixture.class),
				okProbe,
				Set.of("selectWithNestedStringFormat"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				true,
				500L,
				0,
				false));
		Assertions.assertEquals(0, nestedDaoReadReport.getTotalMutants(),
				"DAO.executeSync 含嵌套 String.format ANEWARRAY 的 SELECT 查询不得被误标为 CRITICAL 写操作");

		// P1-7: Watchdog 周期重中断必须打断吞掉首轮 InterruptedException 后继续 sleep 的自旋探针
		long startMs = System.currentTimeMillis();
		MutationExecutionWatchdog.arm(60L);
		int interruptsCaught = 0;
		try {
			for (int i = 0; i < 2; i++) {
				try {
					Thread.sleep(600L);
				} catch (InterruptedException e) {
					interruptsCaught++;
				}
			}
		} finally {
			MutationExecutionWatchdog.disarm();
			Assertions.assertFalse(Thread.currentThread().isInterrupted());
		}
		long elapsedMs = System.currentTimeMillis() - startMs;
		Assertions.assertEquals(2, interruptsCaught, "周期重中断看门狗必须持续打断吞中断后的第二次阻塞");
		Assertions.assertTrue(elapsedMs < 1050L, "周期重中断应在明显短于双次 600ms 完整阻塞前终止，实际耗时=" + elapsedMs + "ms");

		// P2-8: 父类同名 static @BeforeAll 必须保留双跑；static @Test、PER_METHOD 非 static @BeforeAll 与组合元注解必须 Fail-Fast
		ParentStaticBeforeAllFixture.PARENT_STATIC_INIT.set(0);
		ChildStaticBeforeAllFixture.CHILD_STATIC_INIT.set(0);
		VerificationProbe.ProbeExecutionResult staticHookRes = JUnit5ProbeRunner
				.forTestClasses(List.of(ChildStaticBeforeAllFixture.class)).execute();
		Assertions.assertTrue(staticHookRes.passed());
		Assertions.assertEquals(1, ParentStaticBeforeAllFixture.PARENT_STATIC_INIT.get(), "父类同名 static @BeforeAll 不得被子类覆盖丢弃");
		Assertions.assertEquals(1, ChildStaticBeforeAllFixture.CHILD_STATIC_INIT.get(), "子类同名 static @BeforeAll 必须正常执行");

		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(StaticTestMethodFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(NonStaticBeforeAllFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(MetaAnnotatedTestFixture.class)).execute());
	}

	/**
	 * 第四轮对抗审计核心缺陷专项回归：
	 * 覆盖 Instrumentation 桥接/JUnit5 ReflectionSupport/Spring DirectFieldAccessor（P0-1）、
	 * 方法引用绕过 Player 模块入口与 Class::getModule（P0-2）、带标签 break/continue 吞断言（P1-1）、
	 * 恒真/空体/死代码断言（P1-2）、多级嵌套类与多模块 Helper 追踪（P1-3）、DAO 先读后写边界防漏扫（P1-4）、
	 * 无消息子串依赖的看门狗主体超时 vs teardown 分流（P1-5）、作用域常量折叠与三类表达式（P2-1）、
	 * createBasePlayerModuleInstance（P2-3）、Protobuf getField / cache.lookup 零误报（P2-4）、
	 * allowedTargetMethods 覆盖异步 lambda$&lt;method&gt;$*（P2-5）、@ExtendWith/@RegisterExtension/@TempDir/非 void @Test（P2-7/8）
	 * 以及裸 "*" 前缀/带参 Getter/非法参数 Fail-Fast（P3-1/3/5）。
	 */
	@Test
	public void testAuditRound4CleanRoomBypassDaoWatchdogAndJUnitHardening() throws Exception {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule", "cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop"));

		// P0-1, P0-2 & P2-3: 平台桥接、ReflectionSupport、DirectFieldAccessor、Player::getShopModule/getModules、Class::getModule 与 createBasePlayerModuleInstance
		String p0Round4Src = """
				import java.util.function.Function;
				import java.util.function.IntFunction;
				import cn.game.games.cache.entity.Player;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class Round4P0BypassTest {
				    @Test
				    public void bypass(Player player, Class<?> dynCls) throws Exception {
				        var inst = cn.game.core.guard.DynamicGuardAgentBridge.getInstrumentation();
				        var r = org.junit.platform.commons.support.ReflectionSupport.tryToReadFieldValue(null, "modules", player);
				        var mods = new org.springframework.beans.DirectFieldAccessor(player).getPropertyValue("modules");
				        Function<Player, Object> f1 = Player::getShopModule;
				        Function<Player, Object> f2 = Player::getModules;
				        IntFunction<Object> f3 = player::getGoodsModule;
				        Function<Class<?>, Object> f4 = Class::getModule;
				        player.createBasePlayerModuleInstance(null, null);
				        Assertions.assertNotNull(inst);
				        Assertions.assertNotNull(r);
				        Assertions.assertNotNull(mods);
				        Assertions.assertNotNull(f1);
				        Assertions.assertNotNull(f2);
				        Assertions.assertNotNull(f3);
				        Assertions.assertNotNull(f4);
				    }
				}
				""";
		List<CleanRoomViolation> p0v = CleanRoomIsolationVerifier.verifySource("Round4P0BypassTest.java", p0Round4Src, policy);
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "getInstrumentation"), "DynamicGuardAgentBridge.getInstrumentation 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "tryToReadFieldValue"), "ReflectionSupport.tryToReadFieldValue 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "DirectFieldAccessor"), "DirectFieldAccessor 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "Class::getModule"), "Class::getModule 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "Player::getShopModule"), "Player::getShopModule 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "Player::getModules"), "Player::getModules 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player::getGoodsModule"), "player::getGoodsModule 必须拦截");
		Assertions.assertTrue(hasSymbol(p0v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "createBasePlayerModuleInstance"), "createBasePlayerModuleInstance 必须拦截");

		// P1-1: 带标签 break outer 逃逸 finally 吞没 AssertionError
		String labeledBreakSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class LabeledBreakFinallyTest {
				    @Test
				    public void swallow(int actual) {
				        outer: {
				            try { Assertions.assertEquals(1, actual); }
				            finally { for (int i = 0; i < 1; i++) break outer; }
				        }
				    }
				}
				""";
		Assertions.assertTrue(
				hasKind(CleanRoomIsolationVerifier.verifySource("LabeledBreakFinallyTest.java", labeledBreakSrc, policy),
						CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR),
				"finally 内嵌循环带标签 break outer 必须触发 SWALLOWED_ASSERTION_ERROR");

		// P1-2: 恒真/空体/死代码断言全部拦截，真实非空 assertDoesNotThrow(() -> sut()) 合法放行
		String tautologyAndDeadCodeSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class TautologyAndDeadCodeTest {
				    @Test public void t1() { Assertions.assertTrue(true); }
				    @Test public void t2() { Assertions.assertEquals(1, 1); }
				    @Test public void t3() { Assertions.assertNotNull(new Object()); }
				    @Test public void t4() { Assertions.assertDoesNotThrow(() -> {}); }
				    @Test public void t5() { Assertions.assertAll(() -> {}); }
				    @Test public void t6(int x) { if (1 == 2) { Assertions.assertEquals(0, x); } }
				    @Test public void t7(int x) { while (false) { Assertions.assertEquals(0, x); } }
				    @Test public void t8(int x) { return; Assertions.assertEquals(0, x); }
				}
				""";
		List<CleanRoomViolation> tautologyViolations = CleanRoomIsolationVerifier.verifySource("TautologyAndDeadCodeTest.java", tautologyAndDeadCodeSrc, policy);
		for (int i = 1; i <= 8; i++) {
			Assertions.assertTrue(
					hasSymbol(tautologyViolations, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, "@Test t" + i),
					"P1-2 空壳/恒真/死代码断言场景 t" + i + " 必须被拦截");
		}

		// P2-4 & P1-2 正例：Protobuf msg.getField(desc)、业务 cache.lookup(id) 与非空 assertDoesNotThrow(() -> runSut()) 不得误报
		String safeBlackboxSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class SafeProtobufAndCacheLookupTest {
				    @Test
				    public void ok(com.google.protobuf.Message msg, com.google.protobuf.Descriptors.FieldDescriptor fd, java.util.Map<Integer, String> cache) {
				        Object val = msg.getField(fd);
				        Assertions.assertNotNull(val);
				        Assertions.assertDoesNotThrow(() -> cache.get(1));
				    }
				    @Test
				    public void lookupNonReflection(Object helper) {
				        Assertions.assertNotNull(helper.toString());
				    }
				}
				""";
		Assertions.assertTrue(
				CleanRoomIsolationVerifier.verifySource("SafeProtobufAndCacheLookupTest.java", safeBlackboxSrc, policy).isEmpty(),
				"合法 Protobuf msg.getField(FieldDescriptor) 与非空 assertDoesNotThrow 不得误报");

		// P2-1: 无关方法重赋值同名 x 不破坏 final 字段常量折叠；AssignExpr/ArrayInitializer/ConditionalExpr 禁止字符串全部拦截
		String scopedConstantAndExprsSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class ScopedConstStringsTest {
				    private static final String x = "cn.game.games.net.game.module.shop.";
				    private void unrelatedMethod() {
				        String x = "other";
				        x = "reassigned";
				        System.out.println(x);
				    }
				    @Test
				    public void probe(boolean cond) {
				        String a;
				        a = x + "ShopModule";
				        String[] arr = new String[] { "cn.game.games.net.game.module.shop.ShopModule" };
				        String chosen = cond ? "ok" : ("cn.game.games.net.game.module.shop." + "ShopModule");
				        Assertions.assertNotNull(a);
				        Assertions.assertNotNull(arr);
				        Assertions.assertNotNull(chosen);
				    }
				}
				""";
		List<CleanRoomViolation> p21Violations = CleanRoomIsolationVerifier.verifySource("ScopedConstStringsTest.java", scopedConstantAndExprsSrc, policy);
		Assertions.assertTrue(hasSymbol(p21Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "a = x + \"ShopModule\""), "AssignExpr 与 final 字段折叠必须拦截");
		Assertions.assertTrue(hasSymbol(p21Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "\"cn.game.games.net.game.module.shop.ShopModule\""), "ArrayInitializerExpr 禁止 FQCN 必须拦截");
		Assertions.assertTrue(hasSymbol(p21Violations, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "cond ?"), "ConditionalExpr 分支禁止 FQCN 必须拦截");

		// P1-3: 多级嵌套类 Outer.Mid.Helper 与兄弟模块源根（coreRoot）跨文件追踪
		Path gameRoot = Files.createTempDirectory("cleanroom-r4-game-");
		Path coreRoot = Files.createTempDirectory("cleanroom-r4-core-");
		try {
			Path testDir = gameRoot.resolve("cn/game/r4");
			Files.createDirectories(testDir);
			Path mainTest = testDir.resolve("MultiRootMainTest.java");
			Files.writeString(mainTest, """
					package cn.game.r4;
					import com.sibling.Outer.Mid.DeepHelper;
					import org.junit.jupiter.api.Assertions;
					import org.junit.jupiter.api.Test;
					public class MultiRootMainTest {
					    @Test
					    public void check() {
					        int res = DeepHelper.peek();
					        Assertions.assertEquals(1, res);
					    }
					}
					""", StandardCharsets.UTF_8);
			Path coreHelperDir = coreRoot.resolve("com/sibling");
			Files.createDirectories(coreHelperDir);
			Files.writeString(coreHelperDir.resolve("Outer.java"), """
					package com.sibling;
					import cn.game.games.net.game.module.shop.ShopModule;
					public class Outer {
					    public static class Mid {
					        public static class DeepHelper {
					            public static int peek() { new ShopModule(); return 1; }
					        }
					    }
					}
					""", StandardCharsets.UTF_8);
			AssertionError nestedErr = Assertions.assertThrows(AssertionError.class, () ->
					DynamicMutationTargetRunner.verifyCleanRoomSourcesWithRoots(
							mainTest.toString(),
							false,
							List.of(),
							Set.of("cn.game.games.net.game.module.shop.ShopModule"),
							Set.of("cn.game.games.net.game.module.shop"),
							List.of(gameRoot, coreRoot)));
			Assertions.assertTrue(nestedErr.getMessage().contains("Outer.java"),
					"必须沿多级嵌套导入 Outer.Mid.DeepHelper 跨兄弟源根定位并拦截 Outer.java");
		} finally {
			for (Path root : List.of(gameRoot, coreRoot)) {
				try (var walk = Files.walk(root)) {
					for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
						Files.deleteIfExists(p);
					}
				}
			}
		}

		// P1-4: 同方法先 DAO.execute(select...) 后 DAO.execute(update..., prebuiltArgs) 不得漏扫写库 CRITICAL 变异
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "Round4OkProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		MutationGateReport daoReadThenWriteReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound4DaoReadThenPrebuiltWriteFixture.class),
				okProbe,
				Set.of("readThenPrebuiltUpdate"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, daoReadThenWriteReport.getTotalMutants(),
				"同方法先 select 后使用预构造 Object[] 调 update，必须精确发现 1 个 CRITICAL 写库变异点（不得跨语句误匹配前序 select）");

		// P2-5 & P3-3: allowedTargetMethods 必须放行 lambda$<method>$*，带参 Getter 不得被 isTrivialFieldAccessor 跳过
		MutationGateReport asyncLambdaReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound4AsyncLambdaAndParamGetterFixture.class),
				new VerificationProbe() {
					@Override
					public String getProbeName() {
						return "Round4AsyncAndParamGetterProbe";
					}

					@Override
					public ProbeExecutionResult execute() {
						try {
							AuditRound4AsyncLambdaAndParamGetterFixture fx = new AuditRound4AsyncLambdaAndParamGetterFixture();
							Assertions.assertEquals(12, fx.asyncBuy(10));
							Assertions.assertTrue(fx.isAllowed(1));
							return ProbeExecutionResult.success(2);
						} catch (Throwable t) {
							return ProbeExecutionResult.failure(2, "asyncLambda", t);
						}
					}
				},
				Set.of("asyncBuy", "isAllowed"),
				Set.of(MutationOperator.MATH_AND_INCREMENTS, MutationOperator.RETURN_VALUES),
				1.00,
				true,
				1000L,
				0,
				true));
		asyncLambdaReport.assertGatePassed();
		boolean hitAsyncLambda = asyncLambdaReport.getOutcomes().stream()
				.anyMatch(o -> o.point().methodName().startsWith("lambda$asyncBuy$"));
		boolean hitParamGetter = asyncLambdaReport.getOutcomes().stream()
				.anyMatch(o -> "isAllowed".equals(o.point().methodName()));
		Assertions.assertTrue(hitAsyncLambda, "allowedTargetMethods=asyncBuy 必须自动覆盖合成 lambda$asyncBuy$*");
		Assertions.assertTrue(hitParamGetter, "带参方法 isAllowed(int) 不得被 isTrivialFieldAccessor 误跳过");

		// P1-5: JUnit @Test 主体超时被吞 cause 改抛无关键字 Assertions.fail -> TIMED_OUT；主体先断言失败 + 慢 @AfterEach -> KILLED
		MutationGateReport swallowedTimeoutReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				JUnit5ProbeRunner.forTestClasses(List.of(SwallowedTimeoutTestFixture.class)),
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				100L,
				0,
				true));
		Assertions.assertEquals(1, swallowedTimeoutReport.getTimedOutCount(),
				"测试主体触发看门狗超时后即使 catch 改抛无超时关键字的 Assertions.fail(\"unexpected\") 也必须归类为 TIMED_OUT");

		MutationGateReport slowTeardownAfterKillReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(SampleLoopCalculator.class),
				JUnit5ProbeRunner.forTestClasses(List.of(FastFailSlowTeardownFixture.class)),
				Set.of("countToTarget"),
				Set.of(MutationOperator.RETURN_VALUES),
				1.00,
				true,
				80L,
				0,
				true));
		Assertions.assertEquals(1, slowTeardownAfterKillReport.getKilledCount(),
				"@Test 主体先断言失败后 @AfterEach 慢于看门狗预算仍必须保留为 KILLED（teardown 前已撤防）");
		Assertions.assertEquals(0, slowTeardownAfterKillReport.getTimedOutCount());

		// P2-7, P2-8, P3-1 & P3-5: 扩展注解、非 void @Test、非法包前缀 "*"、maxMatrixRows<=0 与 perMutantTimeoutMillis<50 Fail-Fast
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(ExtendWithClassFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(RegisterExtensionFieldFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(TempDirFieldFixture.class)).execute());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(NonVoidTestMethodFixture.class)).execute());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> JUnit5ProbeRunner.forModuleAcceptanceSuite(0x0b, cn.game.games.net.game.gm.acceptance.AcceptanceRunMode.CONTRACT, 0));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> CleanRoomIsolationPolicy.strictBlackbox(Set.of(), Set.of("*")));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> new MutationGateConfig(List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(), 0.80, true, 10L, 0, true));
	}

	/**
	 * 第五轮对抗审计确认的 23 项真实缺陷与优化专项回归：
	 * 覆盖反射变量追踪（{@code Class<?> cls = player.getClass(); cls.getMethod/getField/invoke}，T1-01）、
	 * 本地遮蔽 {@code forEach} Lambda 假绿（T1-02）、裸 AssertJ {@code assertThat(x);}（T1-03）、
	 * {@code assertAll} 递归与同表达式/浮点/{@code Boolean.TRUE}/{@code this}/数组恒真断言（T1-04）、
	 * {@code @Disabled} 与恒假 {@code Assumptions} 截断（T1-05）、作用域分桶常量字符串（T1-06）、
	 * {@code new String(...)}/{@code String.join}/{@code .concat} FQCN 折叠（T1-07）、
	 * {@code initPlayerModule}（T1-08）、{@code Factory} 误豁免收紧（T1-09）、
	 * 三目错误码回包控制流汇流防误跳（T2-01）、{@code CurrencyModule.add/del}/{@code *Service.fail}/{@code DAO.invoke}/外部模块 {@code PUTFIELD}（T2-03）、
	 * 同目标类兄弟方法看门狗织入（T2-04）、浮点 {@code RETURN_VALUES} 大数与无穷大防等价变异（T2-05）、
	 * {@code getAndUpdate*} 非只读 DAO 识别（T2-06）、报告超限符 {@code >}（T2-08）、
	 * {@code disarmBeforeTeardownIfNotTimedOut} 原子状态机防超时丢失（T3-01）、
	 * 同包 package-private 提升 {@code public} 重写防双跑（T3-02）、
	 * 解析失败 Fail-Closed（T3-03）、多模块生产源根扫描（T3-04）及 {@code @BeforeAll} 假设中止与类级 {@code @Disabled}（T3-05）。
	 */
	@Test
	public void testAuditRound5CleanRoomOperatorsWatchdogAndJUnitHardening() throws Exception {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule", "cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop"));

		// T1-01, T1-08 & T1-09: Class<?> 变量上动态 getMethod/getField/invoke、initPlayerModule 与任意 *Factory.newInstance() 必须拦截
		String t101Src = """
				import cn.game.games.cache.entity.Player;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class Round5ReflectionBypassTest {
				    @Test
				    public void bypass(Player player, Object evilFactory) throws Exception {
				        Class<?> cls = player.getClass();
				        String mName = "get" + "ShopModule";
				        String fName = "mod" + "ules";
				        Object m = cls.getMethod(mName).invoke(player);
				        Object f = cls.getField(fName);
				        Object sneaky = evilFactory.newInstance();
				        player.initPlayerModule();
				        Assertions.assertNotNull(m);
				        Assertions.assertNotNull(f);
				        Assertions.assertNotNull(sneaky);
				    }
				}
				""";
		List<CleanRoomViolation> t101v = CleanRoomIsolationVerifier.verifySource("Round5ReflectionBypassTest.java", t101Src, policy);
		Assertions.assertTrue(hasSymbol(t101v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "cls.getMethod(mName)"), "T1-01 cls.getMethod(mName) 必须拦截");
		Assertions.assertTrue(hasSymbol(t101v, CleanRoomViolationKind.REFLECTION_BACKDOOR, ".invoke(player)"), "T1-01 链式反射 .invoke(player) 必须拦截");
		Assertions.assertTrue(hasSymbol(t101v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "cls.getField(fName)"), "T1-01 cls.getField(fName) 必须拦截");
		Assertions.assertTrue(hasSymbol(t101v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "evilFactory.newInstance()"), "T1-09 非白名单 *Factory.newInstance() 必须拦截");
		Assertions.assertTrue(hasSymbol(t101v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "player.initPlayerModule()"), "T1-08 player.initPlayerModule() 必须拦截");

		// T1-09 & T1-03 正例：标准 DocumentBuilderFactory.newInstance() 与带终结链的 AssertJ assertThat(x).isEqualTo(1) 不得误报
		String safeRound5Src = """
				import javax.xml.parsers.DocumentBuilderFactory;
				import org.assertj.core.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class SafeRound5BlackboxTest {
				    @Test
				    public void ok(int actual) {
				        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
				        Assertions.assertThat(dbf).isNotNull();
				        Assertions.assertThat(actual).as("val").isEqualTo(1);
				    }
				}
				""";
		Assertions.assertTrue(
				CleanRoomIsolationVerifier.verifySource("SafeRound5BlackboxTest.java", safeRound5Src, policy).isEmpty(),
				"标准 DocumentBuilderFactory.newInstance() 与完整 AssertJ 终结断言链不得误报");

		// T1-02, T1-03, T1-04 & T1-05: 本地 forEach 遮蔽、裸 assertThat、assertAll 递归、同表达式/浮点/Boolean.TRUE/this/数组恒真、@Disabled 与恒假 Assumptions
		String vacuousRound5Src = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Assumptions;
				import org.junit.jupiter.api.Disabled;
				import org.junit.jupiter.api.Test;
				public class Round5VacuousSuiteTest {
				    private static void forEach(Runnable r) {}
				    @Test public void v1_localForEach(int actual) { forEach(() -> Assertions.assertEquals(1, actual)); }
				    @Test public void v2_bareAssertThat(int actual) { org.assertj.core.api.Assertions.assertThat(actual); }
				    @Test public void v3_nonTerminalAssertThat(int actual) { org.assertj.core.api.Assertions.assertThat(actual).as("onlyDesc"); }
				    @Test public void v4_assertAllTautology() { Assertions.assertAll(() -> Assertions.assertTrue(true)); }
				    @Test public void v5_sameVarEquals(int x) { Assertions.assertEquals(x, x); }
				    @Test public void v6_doubleLiteralEquals() { Assertions.assertEquals(1.0, 1.0); }
				    @Test public void v7_sameRef(Object x) { Assertions.assertSame(x, x); }
				    @Test public void v8_selfEqTrue(int x) { Assertions.assertTrue(x == x); }
				    @Test public void v9_boxedTrue() { Assertions.assertTrue(Boolean.TRUE); }
				    @Test public void v10_notNullThis() { Assertions.assertNotNull(this); }
				    @Test public void v11_notNullArray() { Assertions.assertNotNull(new int[0]); }
				    @Disabled @Test public void v12_disabledMethod(int actual) { Assertions.assertEquals(1, actual); }
				    @Test public void v13_assumeFalseConst(int actual) { Assumptions.assumeTrue(false); Assertions.assertEquals(1, actual); }
				    @Test public void v14_assumeAbort(int actual) { Assumptions.abort("skip"); Assertions.assertEquals(1, actual); }
				}
				""";
		List<CleanRoomViolation> vacuous5 = CleanRoomIsolationVerifier.verifySource("Round5VacuousSuiteTest.java", vacuousRound5Src, policy);
		String[] expectedVacuousSymbols = {
				"@Test v1_localForEach",
				"@Test v2_bareAssertThat",
				"@Test v3_nonTerminalAssertThat",
				"@Test v4_assertAllTautology",
				"@Test v5_sameVarEquals",
				"@Test v6_doubleLiteralEquals",
				"@Test v7_sameRef",
				"@Test v8_selfEqTrue",
				"@Test v9_boxedTrue",
				"@Test v10_notNullThis",
				"@Test v11_notNullArray",
				"@Disabled @Test v12_disabledMethod",
				"@Test v13_assumeFalseConst",
				"@Test v14_assumeAbort"
		};
		for (String sym : expectedVacuousSymbols) {
			Assertions.assertTrue(
					hasSymbol(vacuous5, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, sym),
					"T1-02~05 假绿空壳场景必须逐项拦截: " + sym);
		}

		// T1-06 & T1-07: 按作用域分桶常量折叠（不同方法同名 final String 不互踩）+ new String / String.join / .concat 拦截
		String scopedAndStringOpsSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class Round5ScopedStringTest {
				    @Test
				    public void methodA() {
				        final String pkg = "cn.game.games.net.game.module.shop.";
				        String target = pkg + "ShopModule";
				        Assertions.assertNotNull(target);
				    }
				    @Test
				    public void methodB(int actual) {
				        final String pkg = "safe.public.pkg.";
				        String ok = pkg + "Dto";
				        Assertions.assertEquals(1, actual);
				        Assertions.assertNotNull(ok);
				    }
				    @Test
				    public void stringOpsBypass() {
				        String s1 = new String("cn.game.games.net.game.module.shop.ShopModule");
				        String s2 = String.join(".", "cn.game.games.net.game.module.shop", "ShopModule");
				        String s3 = "cn.game.games.net.game.module.shop.".concat("ShopModule");
				        Assertions.assertNotNull(s1);
				        Assertions.assertNotNull(s2);
				        Assertions.assertNotNull(s3);
				    }
				}
				""";
		List<CleanRoomViolation> t106v = CleanRoomIsolationVerifier.verifySource("Round5ScopedStringTest.java", scopedAndStringOpsSrc, policy);
		Assertions.assertTrue(hasSymbol(t106v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "target = pkg + \"ShopModule\""),
				"T1-06 methodA 的禁用常量前缀不得被后续 methodB 同名常量覆盖");
		Assertions.assertFalse(hasSymbol(t106v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "ok = pkg + \"Dto\""),
				"T1-06 methodB 的安全常量拼接不得被误报");
		Assertions.assertTrue(hasSymbol(t106v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "new String("),
				"T1-07 new String(forbiddenFqcn) 必须拦截");
		Assertions.assertTrue(hasSymbol(t106v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, "String.join("),
				"T1-07 String.join 拼接禁止类 FQCN 必须拦截");
		Assertions.assertTrue(hasSymbol(t106v, CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING, ".concat("),
				"T1-07 .concat 拼接禁止类 FQCN 必须拦截");

		// T2-01, T2-03 & T2-06: 三目错误码、CurrencyModule.add/del、*Service.fail、DAO.invoke、外部 PUTFIELD 模块字段、getAndUpdate* vs selectByAssetId
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "Round5DiscoverProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		MutationGateReport t201Report = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5OperatorsFixture.class),
				okProbe,
				Set.of("sendTernaryErrorCode"),
				Set.of(MutationOperator.GAME_GUARD_FAIL_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, t201Report.getTotalMutants(),
				"T2-01 三目错误码 sendProtocol(msg, ok ? errCode : 0) 含汇流标签，必须发现 1 个 CRITICAL 错误守卫变异点");

		MutationGateReport t203CostReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5OperatorsFixture.class),
				okProbe,
				Set.of("directCurrencyDel"),
				Set.of(MutationOperator.GAME_COST_DEDUCTION_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, t203CostReport.getTotalMutants(), "T2-03 CurrencyModule.del 必须归类为 CRITICAL 扣费变异点");

		MutationGateReport t203RewardReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5OperatorsFixture.class),
				okProbe,
				Set.of("directCurrencyAdd"),
				Set.of(MutationOperator.GAME_REWARD_GRANT_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, t203RewardReport.getTotalMutants(), "T2-03 CurrencyModule.add 必须归类为 CRITICAL 发奖变异点");

		MutationGateReport t203ServiceFailReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5GuardService.class),
				okProbe,
				Set.of("rejectWhenInvalid"),
				Set.of(MutationOperator.GAME_GUARD_FAIL_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, t203ServiceFailReport.getTotalMutants(), "T2-03 *Service.fail(ErrorMsgEnum) 必须归类为 CRITICAL 错误守卫变异点");

		MutationGateReport t203ExternalPutFieldAndDaoReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5OperatorsFixture.class),
				okProbe,
				Set.of("writeModuleFieldExternally", "daoInvokeWrite", "daoGetAndUpdate", "daoSelectByAssetId"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(3, t203ExternalPutFieldAndDaoReport.getTotalMutants(),
				"T2-03/T2-06 外部类 PUTFIELD 写模块字段 + DAO.invoke 写库 + getAndUpdate* 必须精确发现 3 个 CRITICAL 变异点，selectByAssetId 必须 0 误报");

		// T2-04: 变异入口参数导致同目标类兄弟方法纯 CPU 死循环，必须由 WatchdogOnlyCodeTransform 织入的 checkDeadline 自毁为 TIMED_OUT
		MutationGateReport siblingWatchdogReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5SiblingLoopFixture.class),
				new VerificationProbe() {
					@Override
					public String getProbeName() {
						return "Round5SiblingLoopProbe";
					}

					@Override
					public ProbeExecutionResult execute() {
						try {
							Assertions.assertEquals(3, AuditRound5SiblingLoopFixture.runWithPositiveStep(3, 0));
							return ProbeExecutionResult.success(1);
						} catch (Throwable t) {
							return ProbeExecutionResult.failure(1, "siblingLoop", t);
						}
					}
				},
				Set.of("runWithPositiveStep"),
				Set.of(MutationOperator.MATH_AND_INCREMENTS),
				1.00,
				true,
				150L,
				0,
				true));
		Assertions.assertEquals(1, siblingWatchdogReport.getTimedOutCount(),
				"T2-04 变异入口方法导致同目标类兄弟方法陷入死循环时，必须由兄弟方法看门狗自毁归类为 TIMED_OUT");

		// T2-05: RETURN_VALUES 浮点/双精度在 1e8f / 1e16d / 0.0f / +Infinity 下不得产生 IEEE-754 等价变异
		MutationGateReport floatReturnReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound5FloatReturnFixture.class),
				new VerificationProbe() {
					@Override
					public String getProbeName() {
						return "Round5FloatReturnProbe";
					}

					@Override
					public ProbeExecutionResult execute() {
						try {
							Assertions.assertEquals(1e8f, AuditRound5FloatReturnFixture.largeFloat());
							Assertions.assertEquals(0.0f, AuditRound5FloatReturnFixture.zeroFloat());
							Assertions.assertEquals(1e16d, AuditRound5FloatReturnFixture.largeDouble());
							Assertions.assertEquals(Double.POSITIVE_INFINITY, AuditRound5FloatReturnFixture.infDouble());
							return ProbeExecutionResult.success(4);
						} catch (Throwable t) {
							return ProbeExecutionResult.failure(4, "floatReturn", t);
						}
					}
				},
				Set.of(),
				Set.of(MutationOperator.RETURN_VALUES),
				1.00,
				true,
				1000L,
				0,
				true));
		floatReturnReport.assertGatePassed();
		Assertions.assertEquals(4, floatReturnReport.getKilledCount(), "T2-05 大数/零/无穷大浮点返回变异必须 100% 非等价可击杀");

		// T2-08: 超时占比超限时报告首行动态输出 ">" 而非硬编码 "<="
		MutationPoint dummyPoint = new MutationPoint(
				"M001", "Dummy", "Dummy", "m", "()V", 1, MutationOperator.MATH_AND_INCREMENTS, 0, "IADD", "ISUB", "hint");
		MutationGateConfig ratioCfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(MutationOperator.MATH_AND_INCREMENTS),
				0.80, true, 500L, 0, true, 0.50);
		List<MutantOutcome> timedOutOutcomes = List.of(
				new MutantOutcome(dummyPoint, MutationStatus.TIMED_OUT, "c1", "to", false, 50L),
				new MutantOutcome(dummyPoint, MutationStatus.TIMED_OUT, "c2", "to", false, 50L),
				new MutantOutcome(dummyPoint, MutationStatus.KILLED, "c3", "k", false, 10L));
		MutationGateReport ratioFailReport = new MutationGateReport(ratioCfg, 1, 5L, timedOutOutcomes, true);
		Assertions.assertFalse(ratioFailReport.isTimedOutRatioOk());
		Assertions.assertTrue(ratioFailReport.formatCleanRoomDiagnosticReport().contains("66.67%>50.00%"),
				"T2-08 超时超限报告首行必须动态打印 > 而非 <=");

		// T3-01: 定时器已触发 STATE_TIMED_OUT 后调用 disarmBeforeTeardownIfNotTimedOut() 绝不得覆写状态或丢失中断归因
		MutationExecutionWatchdog.arm(50L);
		try {
			try {
				Thread.sleep(250L);
			} catch (InterruptedException expected) {
				Thread.currentThread().interrupt();
			}
			Assertions.assertTrue(MutationExecutionWatchdog.isTimedOut(), "超时后应进入 STATE_TIMED_OUT");
			MutationExecutionWatchdog.disarmBeforeTeardownIfNotTimedOut();
			Assertions.assertTrue(MutationExecutionWatchdog.isTimedOut(),
					"T3-01 已触发超时时 disarmBeforeTeardownIfNotTimedOut 不得覆写 STATE_TIMED_OUT");
			boolean outerTimedOut = MutationExecutionWatchdog.disarm();
			Assertions.assertTrue(outerTimedOut, "T3-01 外层 disarm() 必须仍准确返回 true 并清理中断位");
			Assertions.assertFalse(Thread.currentThread().isInterrupted(), "T3-01 外层 disarm() 后中断位必须已清理");
		} finally {
			MutationExecutionWatchdog.disarm();
			Thread.interrupted();
		}

		// T3-02: 同包父类 package-private @Test 被子类提升为 public 重写时，仅执行 1 次而非 2 次
		WidenedOverrideChildFixture.INVOCATIONS.set(0);
		VerificationProbe.ProbeExecutionResult widenedRes = JUnit5ProbeRunner
				.forTestClasses(List.of(WidenedOverrideChildFixture.class)).execute();
		Assertions.assertTrue(widenedRes.passed());
		Assertions.assertEquals(1, widenedRes.executedCases(), "T3-02 同包可见性提升重写的方法只应计为 1 个用例");
		Assertions.assertEquals(1, WidenedOverrideChildFixture.INVOCATIONS.get(), "T3-02 同包可见性提升重写的方法只应执行 1 次");

		// T3-03 & T3-04: 跨文件 Helper 语法解析失败 Fail-Closed；多模块生产源根扫描发现兄弟模块非标准后缀类
		Path tmpRoot = Files.createTempDirectory("cleanroom-r5-");
		try {
			Path testRoot = tmpRoot.resolve("game/src/test/java");
			Path pkgDir = testRoot.resolve("cn/game/r5");
			Files.createDirectories(pkgDir);
			Path goodMain = pkgDir.resolve("GoodMainTest.java");
			Files.writeString(goodMain, """
					package cn.game.r5;
					import org.junit.jupiter.api.Assertions;
					import org.junit.jupiter.api.Test;
					public class GoodMainTest {
					    @Test public void ok(int actual) { Assertions.assertEquals(1, actual); }
					}
					""", StandardCharsets.UTF_8);
			Files.writeString(pkgDir.resolve("BrokenSiblingHelper.java"), "public class BrokenSiblingHelper { @@@ ", StandardCharsets.UTF_8);
			Assertions.assertThrows(AssertionError.class, () ->
					DynamicMutationTargetRunner.verifyCleanRoomSourcesWithRoots(
							goodMain.toString(), false, List.of(), Set.of(), Set.of("cn.game.forbidden"), List.of(testRoot)));

			Path gameMain = tmpRoot.resolve("game/src/main/java");
			Path coreMain = tmpRoot.resolve("core/src/main/java");
			Files.createDirectories(gameMain.resolve("cn/game/mod"));
			Files.createDirectories(coreMain.resolve("cn/game/coremod"));
			Files.writeString(coreMain.resolve("cn/game/coremod/CorePlainClass.java"), "package cn.game.coremod; public class CorePlainClass {}", StandardCharsets.UTF_8);
			Set<String> scanned = new LinkedHashSet<>();
			DynamicMutationTargetRunner.collectProductionClassesInPackages(
					List.of(gameMain, coreMain), Set.of("cn.game.coremod"), scanned, true);
			Assertions.assertTrue(scanned.contains("cn.game.coremod.CorePlainClass"),
					"T3-04 多模块生产源根扫描必须覆盖兄弟模块 core/src/main/java 下的非标准后缀类");
		} finally {
			try (var walk = Files.walk(tmpRoot)) {
				for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(p);
				}
			}
		}

		// T3-05: @BeforeAll 抛出 TestAbortedException 不得被误判为失败/KILLED；类级 @Disabled 必须 Fail-Fast
		VerificationProbe.ProbeExecutionResult beforeAllAbortRes = JUnit5ProbeRunner
				.forTestClasses(List.of(BeforeAllAbortedFixture.class)).execute();
		Assertions.assertTrue(beforeAllAbortRes.passed(), "T3-05 @BeforeAll 假设中止不得伪造为 failure/KILLED");
		Assertions.assertEquals(0, beforeAllAbortRes.executedCases(), "T3-05 @BeforeAll 假设中止后执行用例数必须为 0");
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> JUnit5ProbeRunner.forTestClasses(List.of(DisabledClassFixture.class)).execute(),
				"T3-05 类级 @Disabled 必须立即 Fail-Fast 报错");
	}

	/**
	 * 第六轮对抗审计确认的 9 项 P1、11 项 P2 与 2 项 P3 缺陷专项回归：
	 * 覆盖 AssertJ 终结动词白名单与恒真链（P1-1 / P2-6）、方法引用接收者作用域校验 {@code NoOp::verify}（P1-2）、
	 * Lambda 变量重赋值与死分支调用（P1-3）、{@code hotupdate-agent} 兄弟模块扫描（P1-4）、
	 * 布尔门禁配置严格校验（P1-5）、{@code perMutantTimeoutMillis} 上限与负数采样拒绝（P1-7 / P3-4）、
	 * 多类探针 0 用例测试类 Fail-Closed（P1-8）、超时后 teardown 暂停定时中断保留锁存态（P1-9）、
	 * {@code newDay()}/{@code AbstractItemIdModule}/{@code DAO.executeDbTaskList} 空列表 Future 算子（P2-1~3）、
	 * 限定泛型与类型注解 {@code stripGenerics}（P2-4）、{@code normalizeClasses} FQCN 校验（P2-5）、
	 * {@code assertNotEquals}/{@code assertNotSame}/常量 {@code for}/常量 {@code switch}（P2-6）、
	 * {@code @AfterEach}/{@code @AfterAll} 过滤 {@code TestAbortedException}（P2-7）以及
	 * {@link MutationGateReport} 小样本豁免诊断、全失败原因输出与 {@code toCleanRoomSafeMap()} 全字段脱敏覆盖（P2-10~12 / P3-3）。
	 */
	@Test
	public void testAuditRound6CleanRoomOperatorsWatchdogReportAndRunnerHardening() throws Exception {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule", "cn.game.games.net.game.module.shop.ShopHandler"),
				Set.of("cn.game.games.net.game.module.shop"));

		// P1-1, P1-2, P1-3 & P2-6: AssertJ 终结白名单/恒真链、NoOp::verify 窃取信用、Lambda 重赋值/死分支调用、assertNotEquals/assertNotSame/死 for/死 switch
		String round6VacuousSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class Round6VacuousBypassTest {
				    static void verify() { Assertions.assertEquals(1, Integer.parseInt("1")); }
				    static class NoOp {
				        static void verify() {}
				    }
				    @Test public void r1_assertThatToString(int actual) { org.assertj.core.api.Assertions.assertThat(actual).toString(); }
				    @Test public void r2_assertThatHashCode(int actual) { org.assertj.core.api.Assertions.assertThat(actual).hashCode(); }
				    @Test public void r3_assertThatAsInstanceOf(Object actual) { org.assertj.core.api.Assertions.assertThat(actual).asInstanceOf(null); }
				    @Test public void r4_assertThatTautologyTrue() { org.assertj.core.api.Assertions.assertThat(true).isTrue(); }
				    @Test public void r5_assertThatSameVar(int x) { org.assertj.core.api.Assertions.assertThat(x).isEqualTo(x); }
				    @Test public void r6_noOpMethodRef() { Assertions.assertAll(NoOp::verify); }
				    @Test public void r7_reassignedLambda(int actual) {
				        Runnable r = () -> Assertions.assertEquals(1, actual);
				        r = () -> {};
				        r.run();
				    }
				    @Test public void r8_deadBranchLambda(int actual) {
				        Runnable r = () -> Assertions.assertEquals(1, actual);
				        if (false) { r.run(); }
				    }
				    @Test public void r9_tautologyNotEquals() { Assertions.assertNotEquals(1, 2); }
				    @Test public void r10_tautologyNotSame() { Assertions.assertNotSame(new Object(), new Object()); }
				    @Test public void r11_zeroTripFor(int actual) { for (int i = 0; i < 0; i++) { Assertions.assertEquals(1, actual); } }
				    @Test public void r12_deadConstSwitch(int actual) { switch (0) { case 1 -> Assertions.assertEquals(1, actual); } }
				}
				""";
		List<CleanRoomViolation> r6v = CleanRoomIsolationVerifier.verifySource("Round6VacuousBypassTest.java", round6VacuousSrc, policy);
		for (String sym : new String[] {
				"@Test r1_assertThatToString",
				"@Test r2_assertThatHashCode",
				"@Test r3_assertThatAsInstanceOf",
				"@Test r4_assertThatTautologyTrue",
				"@Test r5_assertThatSameVar",
				"@Test r6_noOpMethodRef",
				"@Test r7_reassignedLambda",
				"@Test r8_deadBranchLambda",
				"@Test r9_tautologyNotEquals",
				"@Test r10_tautologyNotSame",
				"@Test r11_zeroTripFor",
				"@Test r12_deadConstSwitch"
		}) {
			Assertions.assertTrue(
					hasSymbol(r6v, CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION, sym),
					"Round 6 空断言/绕过场景必须逐项拦截: " + sym);
		}

		// P2-4: 类型注解（@Deprecated Unsafe）与限定泛型（Outer<String>.Inner<ShopModule>）不得绕过 stripGenerics
		String typeAnnotationBypassSrc = """
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class Round6TypeAnnotationBypassTest {
				    @Test
				    public void probe(java.lang.@Deprecated Class<?> cls, int actual) {
				        Object f = cls.getFields();
				        Assertions.assertNotNull(f);
				        Assertions.assertEquals(1, actual);
				    }
				}
				""";
		List<CleanRoomViolation> p24v = CleanRoomIsolationVerifier.verifySource("Round6TypeAnnotationBypassTest.java", typeAnnotationBypassSrc, policy);
		Assertions.assertTrue(hasSymbol(p24v, CleanRoomViolationKind.REFLECTION_BACKDOOR, "cls.getFields()"),
				"P2-4 带类型注解的 java.lang.@Deprecated Class<?> 仍必须被识别为反射句柄并拦截");

		// P2-5: CleanRoomIsolationPolicy.normalizeClasses 拒绝通配符/双点/非法空白 FQCN
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> CleanRoomIsolationPolicy.strictBlackbox(Set.of("cn.game.shop.*"), Set.of()));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> CleanRoomIsolationPolicy.strictBlackbox(Set.of("cn.game..ShopModule"), Set.of()));

		// P1-5: parseStrictBoolean 拒绝 yes / 1 / ture 静默 fail-open
		Assertions.assertTrue(DynamicMutationTargetRunner.parseStrictBoolean("k", "true"));
		Assertions.assertFalse(DynamicMutationTargetRunner.parseStrictBoolean("k", "FALSE"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> DynamicMutationTargetRunner.parseStrictBoolean("enforceZeroCritical", "yes"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> DynamicMutationTargetRunner.parseStrictBoolean("requireCleanRoom", "1"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> DynamicMutationTargetRunner.parseStrictBoolean("enforceZeroCritical", "ture"));

		// P1-4: 生产源码扫描包含 hotupdate-agent 兄弟模块
		Path hotAgentMain = Path.of("hotupdate-agent/src/main/java");
		if (!Files.isDirectory(hotAgentMain)) {
			hotAgentMain = Path.of("../hotupdate-agent/src/main/java");
		}
		if (Files.isDirectory(hotAgentMain)) {
			Set<String> agentClasses = new LinkedHashSet<>();
			DynamicMutationTargetRunner.collectProductionClassesInPackages(
					List.of(hotAgentMain.toAbsolutePath().normalize()),
					Set.of("cn.game.hotupdate"),
					agentClasses,
					true);
			Assertions.assertTrue(agentClasses.contains("cn.game.hotupdate.agent.HotUpdateAgent"),
					"P1-4 兄弟模块扫描必须覆盖 hotupdate-agent/src/main/java");
		}

		// P1-7 & P3-4: perMutantTimeoutMillis 上限 (>600_000ms) 与 maxMutantsPerClass < 0 Fail-Fast
		VerificationProbe okProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "Round6OkProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				return ProbeExecutionResult.success(1);
			}
		};
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(), 0.80, true,
				MutationGateConfig.MAX_PER_MUTANT_TIMEOUT_MILLIS + 1L, 0, true));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(), 0.80, true, 500L, -1, true));

		// P1-8 & P2-7: 多类探针掩盖 0 用例类 Fail-Closed；@AfterEach/@AfterAll 抛出 TestAbortedException 不得误计为失败
		Assertions.assertThrows(IllegalStateException.class, () -> JUnit5ProbeRunner
				.forTestClasses(List.of(SimplePassingProbeFixture.class, BeforeAllAbortedFixture.class)).execute(),
				"P1-8 多类探针中存在 0 执行用例的测试类时必须 Fail-Closed 抛 EMPTY_TEST_CLASS_EXECUTED");
		VerificationProbe.ProbeExecutionResult abortedAfterRes = JUnit5ProbeRunner
				.forTestClasses(List.of(AbortedInTeardownFixture.class)).execute();
		Assertions.assertTrue(abortedAfterRes.passed(), "P2-7 @AfterEach/@AfterAll 抛出 TestAbortedException 不得被误判为测试失败");
		Assertions.assertEquals(1, abortedAfterRes.executedCases());

		// P1-9: @Test 超时后进入 @AfterEach 清理期不得再被 100ms 看门狗中断，且外层仍准确归因 TIMED_OUT
		TimeoutWithCleanTeardownFixture.TEARDOWN_INTERRUPTED.set(false);
		TimeoutWithCleanTeardownFixture.TEARDOWN_COMPLETED.set(false);
		MutationGateReport pauseTimerReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound1BlockingFixture.class),
				JUnit5ProbeRunner.forTestClasses(List.of(TimeoutWithCleanTeardownFixture.class)),
				Set.of("returnOrBlock"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS),
				1.00,
				true,
				100L,
				0,
				true));
		Assertions.assertEquals(1, pauseTimerReport.getTimedOutCount(), "P1-9 暂停定时器后外层仍必须准确归因为 TIMED_OUT");
		Assertions.assertTrue(TimeoutWithCleanTeardownFixture.TEARDOWN_COMPLETED.get(), "P1-9 @AfterEach 必须完整执行");
		Assertions.assertFalse(TimeoutWithCleanTeardownFixture.TEARDOWN_INTERRUPTED.get(),
				"P1-9 超时后进入 @AfterEach 清理期间不得继续被看门狗 100ms 重发中断打断");

		// P2-1, P2-2 & P2-3: newDay()、GoodsModule 子类 AbstractItemIdModule.add/del 与 DAO.executeDbTaskList 空列表 Future
		MutationGateReport newDayReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound6OperatorsFixture.class),
				okProbe,
				Set.of("triggerNewDay"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, newDayReport.getTotalMutants(), "P2-1 newDay() 必须归类为 CRITICAL 周期重置变异点");

		MutationGateReport goodsSubCostReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound6OperatorsFixture.class),
				okProbe,
				Set.of("delViaAbstractItemIdModule"),
				Set.of(MutationOperator.GAME_COST_DEDUCTION_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, goodsSubCostReport.getTotalMutants(), "P2-2 AbstractItemIdModule.del 必须通过 GoodsModule 继承识别为扣费变异点");

		MutationGateReport goodsSubRewardReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound6OperatorsFixture.class),
				okProbe,
				Set.of("addViaAbstractItemIdModule"),
				Set.of(MutationOperator.GAME_REWARD_GRANT_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, goodsSubRewardReport.getTotalMutants(), "P2-2 AbstractItemIdModule.add 必须通过 GoodsModule 继承识别为发奖变异点");

		MutationGateReport dbTaskListReport = InJvmMutationEngine.execute(new MutationGateConfig(
				List.of(AuditRound6OperatorsFixture.class),
				new VerificationProbe() {
					@Override
					public String getProbeName() {
						return "Round6DbTaskListNonNullProbe";
					}

					@Override
					public ProbeExecutionResult execute() {
						try {
							int size = AuditRound6OperatorsFixture.executeDbTasksAndCount();
							Assertions.assertEquals(0, size);
							return ProbeExecutionResult.success(1);
						} catch (Throwable t) {
							return ProbeExecutionResult.failure(1, "dbTaskList", t);
						}
					}
				},
				Set.of("executeDbTasksAndCount"),
				Set.of(MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL),
				0.80,
				false,
				500L,
				0,
				true));
		Assertions.assertEquals(1, dbTaskListReport.getTotalMutants(), "P2-3 DAO.executeDbTaskList 必须发现 1 个持久化变异点");
		Assertions.assertEquals(1, dbTaskListReport.getSurvivedCount(),
				"P2-3 DAO.executeDbTaskList 消除后必须返回 Future.succeededFuture(emptyList()) 而非 null，防止下游 size() 抛 NPE 假杀");

		// P2-10, P2-11, P2-12 & P3-3: 小样本豁免文案、失败诊断完整性、零变异豁免、null 参校验与 toCleanRoomSafeMap() 全字段断言
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateReport(null, 1, 1L, List.of(), true));
		Assertions.assertThrows(IllegalArgumentException.class, () -> new MutationGateReport(
				MutationGateConfig.defaultGate(List.of(SampleLoopCalculator.class), okProbe), 1, 1L, null, true));

		MutationPoint stdPoint = new MutationPoint(
				"M001:MATH", "cn.game.Demo", "cn/game/Demo", "calc", "()I", 12,
				MutationOperator.MATH_AND_INCREMENTS, 0, "IADD", "ISUB", "补充算术不变量断言");
		MutationGateConfig smallCfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(MutationOperator.MATH_AND_INCREMENTS),
				0.80, true, 500L, 0, true, 0.50);
		MutationGateReport smallTimedOutReport = new MutationGateReport(
				smallCfg, 1, 5L,
				List.of(
						new MutantOutcome(stdPoint, MutationStatus.TIMED_OUT, "c1", "to", false, 50L),
						new MutantOutcome(stdPoint, MutationStatus.TIMED_OUT, "c2", "to", false, 50L)),
				true);
		Assertions.assertTrue(smallTimedOutReport.formatCleanRoomDiagnosticReport().contains("guard=skipped<3"),
				"P2-10 样本数 < 3 时不得输出矛盾的 100.00%<=50.00%，须标注 guard=skipped<3");

		MutationGateConfig zeroAllowedCfg = new MutationGateConfig(
				List.of(SampleLoopCalculator.class), okProbe, Set.of(), Set.of(MutationOperator.MATH_AND_INCREMENTS),
				0.80, true, 500L, 0, false, 0.50);
		MutationGateReport zeroAllowedReport = new MutationGateReport(zeroAllowedCfg, 1, 1L, List.of(), true);
		Assertions.assertTrue(zeroAllowedReport.isGatePassed());
		Assertions.assertTrue(zeroAllowedReport.formatCleanRoomDiagnosticReport().contains("score=N/A(zeroMutantsAllowed)"),
				"P2-11 failOnZeroMutants=false 且 total=0 时应输出 score=N/A(zeroMutantsAllowed)");

		MutationGateReport restoreAndScoreFailReport = new MutationGateReport(
				smallCfg, 2, 10L,
				List.of(new MutantOutcome(stdPoint, MutationStatus.SURVIVED, "", "survived", false, 5L)),
				false);
		Assertions.assertFalse(restoreAndScoreFailReport.isGatePassed());
		String diag = restoreAndScoreFailReport.formatCleanRoomDiagnosticReport();
		Assertions.assertTrue(diag.contains("字节码恢复失败阻断"), "P2-11 必须显式输出字节码恢复失败原因");
		Assertions.assertTrue(diag.contains("变异杀死率未达标"), "P2-11 必须显式输出杀死率未达标原因");

		Map<String, Object> safeMap = restoreAndScoreFailReport.toCleanRoomSafeMap();
		Assertions.assertEquals(false, safeMap.get("gatePassed"));
		Assertions.assertEquals(true, safeMap.get("failOnZeroMutants"));
		Assertions.assertEquals(false, safeMap.get("bytecodeRestoredCleanly"));
		Assertions.assertEquals(1, safeMap.get("totalMutants"));
		Assertions.assertEquals(1, safeMap.get("survivedCount"));
		@SuppressWarnings("unchecked")
		List<String> reasons = (List<String>) safeMap.get("failureReasons");
		Assertions.assertTrue(reasons.contains("BYTECODE_RESTORE_FAILED"));
		Assertions.assertTrue(reasons.contains("MUTATION_SCORE_BELOW_THRESHOLD"));
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> spots = (List<Map<String, Object>>) safeMap.get("survivingBlindSpots");
		Assertions.assertEquals(1, spots.size());
		Assertions.assertEquals("M001:MATH", spots.get(0).get("mutantId"));
		Assertions.assertFalse(spots.get(0).containsKey("originalSummary"), "P2-12 脱敏报告严禁泄露原始字节码/源码指令摘要");
	}

	@SuppressWarnings("unchecked")
	static <T extends BasePlayerModule> T ensureAttachedModule(Player player, Class<T> moduleClass) {
		BasePlayerModule existing = player.getModules().get(moduleClass.getName());
		if (moduleClass.isInstance(existing)) {
			return (T) existing;
		}
		try {
			T created = moduleClass.getDeclaredConstructor().newInstance();
			created.initDefault(player);
			player.getModules().put(moduleClass.getName(), created);
			return created;
		} catch (Exception e) {
			throw new IllegalStateException("初始化测试模块失败: " + moduleClass.getName(), e);
		}
	}

	private static boolean hasKind(List<CleanRoomViolation> list, CleanRoomViolationKind expected) {
		for (CleanRoomViolation v : list) {
			if (v.kind() == expected) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasSymbol(
			List<CleanRoomViolation> list,
			CleanRoomViolationKind expectedKind,
			String symbolFragment) {
		for (CleanRoomViolation v : list) {
			if (v.kind() == expectedKind
					&& v.offendingSymbol() != null
					&& v.offendingSymbol().contains(symbolFragment)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 第一轮审查算子过滤回归夹具（覆盖 0 错误码回包、DAO 只读 SELECT 与 PaymentReply#fail）。
	 */
	public static class AuditRound1OperatorFixture {

		public static void sendSuccessWithZero(NetClient client, Object msg) {
			client.sendProtocol(msg, 0);
		}

		public static void readDaoQuery(long id) {
			DAO.execute(MailMapper.class, "selectByPrimaryKey", id);
		}

		public static void failAsyncPayment(PaymentReply reply, ItemSellRequest_0b000007 msg, Throwable err) {
			reply.fail(msg, err, ErrorMsgEnum.unknown.getId());
		}
	}

	/**
	 * 阻塞看门狗定时中断回归夹具（故意在捕获 {@code InterruptedException} 后仍返回 {@code 1}，
	 * 同时验证守护定时器 150ms 级打断 {@code Thread.sleep(5000)} 与引擎识别吞中断后的 {@code TIMED_OUT}）。
	 */
	public static class AuditRound1BlockingFixture {

		public static int returnOrBlock(boolean shouldBlock) {
			if (!shouldBlock) {
				return 1;
			}
			try {
				Thread.sleep(5000L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return 1;
		}
	}

	/**
	 * P3 数值与算术算子扩容回归夹具（覆盖除/模/浮点乘/全向位移/异或、float/double/byte/short/char 返回值与短纯函数）。
	 */
	public static class P3NumericAndMathFixture {

		public static int calcDiscountAndMod(int price, int divisor, int mod) {
			int q = price / divisor;
			int r = q % mod;
			return q + r;
		}

		public static long calcLongDivAndShift(long total, long divisor, int shift) {
			long q = total / divisor;
			long lsh = q << shift;
			long rsh = lsh >> 1;
			return rsh ^ 5L;
		}

		public static int calcIntShiftsAndXor(int value, int shift, int negValue) {
			int a = value >> shift;
			int b = negValue >>> shift;
			return (a ^ 3) + b;
		}

		public static float scaleFloat(float a, float b, float c) {
			return (a * b) / c;
		}

		public static double scaleDouble(double a, double b, double c) {
			return (a * b) / c;
		}

		public static byte shiftByte(int value, int shift) {
			return (byte) (value << shift);
		}

		public static short modShort(long a, long b) {
			return (short) (a % b);
		}

		public static char shiftChar(long value, int shift) {
			return (char) (value >>> shift);
		}

		public static int add(int a, int b) {
			return a + b;
		}

		public static int feeRate() {
			return 5;
		}
	}

	/**
	 * 继承方法重写去重父类夹具（与子类分离计数器以防父子误调假绿）。
	 */
	public static class OverrideParentFixture {
		static final AtomicInteger PARENT_INVOCATIONS = new AtomicInteger();

		@Test
		public void testSingleOverride() {
			PARENT_INVOCATIONS.incrementAndGet();
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 继承方法重写去重子类夹具。
	 */
	public static class OverrideChildFixture extends OverrideParentFixture {
		static final AtomicInteger CHILD_INVOCATIONS = new AtomicInteger();

		@Override
		@Test
		public void testSingleOverride() {
			CHILD_INVOCATIONS.incrementAndGet();
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 带参数生命周期方法 Fail-Fast 回归夹具。
	 */
	public static class ParameterizedLifecycleFixture {
		@BeforeEach
		public void setUp(TestInfo info) {
		}

		@Test
		public void testDummy() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * private @Test Fail-Fast 回归夹具。
	 */
	public static class PrivateTestFixture {
		@Test
		private void hiddenPrivateTest() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 接口默认 @Test Fail-Fast 回归接口与实现夹具。
	 */
	public interface DefaultMethodTestContract {
		@Test
		default void defaultInterfaceTest() {
			Assertions.assertTrue(true);
		}
	}

	public static class InterfaceDefaultTestFixture implements DefaultMethodTestContract {
		@Test
		public void ownTest() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 父类声明 @Nested 嵌套类 Fail-Fast 回归夹具。
	 */
	public static class InheritedNestedParentFixture {
		@Nested
		public class InnerNestedCases {
			@Test
			public void nestedTest() {
				Assertions.assertTrue(true);
			}
		}
	}

	public static class InheritedNestedChildFixture extends InheritedNestedParentFixture {
		@Test
		public void childTest() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 业务异常包装 TestAbortedException 不得被误判为假设跳过的回归夹具。
	 */
	public static class WrappedAbortedCauseFixture {
		@Test
		public void testWrappedAbort() {
			throw new RuntimeException("business wrapped error", new TestAbortedException("inner abort"));
		}
	}

	/**
	 * P2-2 回归夹具：在 BasePlayerModule 子类方法内写入非模块 DTO 字段，不得误判为 CRITICAL 持久化字段写入。
	 */
	public static class AuditRound3ScratchDto {
		public int scratchValue;
	}

	public static class AuditRound3DtoWriteModule extends BasePlayerModule {
		public int writeTransientDtoOnly(int val) {
			AuditRound3ScratchDto dto = new AuditRound3ScratchDto();
			dto.scratchValue = val;
			return dto.scratchValue;
		}

		@Override
		public void buildPlayerAllInfo(cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return new EventTypeEnum[0];
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	/**
	 * P2-3 回归夹具：DAO.executeSync 只读查询变长参数内嵌 String.format 变长数组（双层 ANEWARRAY）。
	 */
	public static class AuditRound3DaoNestedVarargsFixture {
		public static void selectWithNestedStringFormat(int a, int b) {
			DAO.executeSync(MailMapper.class, "selectByPrimaryKey", String.format("%d_%d", a, b));
		}
	}

	/**
	 * P2-8 回归夹具：父类与子类声明同名 static @BeforeAll，必须同时按父先子后执行。
	 */
	public static class ParentStaticBeforeAllFixture {
		static final AtomicInteger PARENT_STATIC_INIT = new AtomicInteger();

		@BeforeAll
		public static void initStatic() {
			PARENT_STATIC_INIT.incrementAndGet();
		}
	}

	public static class ChildStaticBeforeAllFixture extends ParentStaticBeforeAllFixture {
		static final AtomicInteger CHILD_STATIC_INIT = new AtomicInteger();

		@BeforeAll
		public static void initStatic() {
			CHILD_STATIC_INIT.incrementAndGet();
		}

		@Test
		public void testChildRuns() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * P2-8 回归夹具：static @Test 必须 Fail-Fast。
	 */
	public static class StaticTestMethodFixture {
		@Test
		public static void illegalStaticTest() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * P2-8 回归夹具：PER_METHOD 下非 static @BeforeAll 必须 Fail-Fast。
	 */
	public static class NonStaticBeforeAllFixture {
		@BeforeAll
		public void illegalInstanceBeforeAll() {
		}

		@Test
		public void dummy() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * P2-8 回归夹具：组合元注解 @MetaFastTest 必须被 Fail-Fast 识别拦截。
	 */
	@Retention(RetentionPolicy.RUNTIME)
	@Target(ElementType.METHOD)
	@Test
	public @interface MetaFastTest {
	}

	public static class MetaAnnotatedTestFixture {
		@MetaFastTest
		public void metaTest() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * P1-4 回归夹具：同方法先执行 inline varargs SELECT，再使用预构造 Object[] 执行 UPDATE。
	 */
	public static class AuditRound4DaoReadThenPrebuiltWriteFixture {
		public static void readThenPrebuiltUpdate(long id, Object[] prebuiltArgs) {
			DAO.execute(MailMapper.class, "selectByPrimaryKey", id);
			DAO.execute(MailMapper.class, "updateByPrimaryKey", prebuiltArgs);
		}
	}

	/**
	 * P2-5 & P3-3 回归夹具：含方法内 Lambda（lambda$asyncBuy$0）与带参字段读取方法（isAllowed(int)）。
	 */
	public static class AuditRound4AsyncLambdaAndParamGetterFixture {
		private final boolean enabled = true;

		public int asyncBuy(int base) {
			java.util.function.IntUnaryOperator op = x -> x + 2;
			return op.applyAsInt(base);
		}

		public boolean isAllowed(int itemId) {
			return enabled;
		}
	}

	/**
	 * P1-5 回归夹具 A：测试主体超时中断后捕获并改抛不含超时关键字与 cause 的普通 Assertions.fail("unexpected")。
	 */
	public static class SwallowedTimeoutTestFixture {
		@Test
		public void testWithSwallowedTimeoutMessage() {
			int v = AuditRound1BlockingFixture.returnOrBlock(false);
			if (Thread.currentThread().isInterrupted()) {
				Assertions.fail("unexpected");
			}
			Assertions.assertEquals(1, v);
		}
	}

	/**
	 * P1-5 回归夹具 B：测试主体毫秒级断言失败杀死变异，随后 @AfterEach 慢于看门狗预算仍必须保持 KILLED。
	 */
	public static class FastFailSlowTeardownFixture {
		@Test
		public void testFastKill() {
			Assertions.assertEquals(4, SampleLoopCalculator.countToTarget(4));
		}

		@AfterEach
		public void slowTeardown() throws InterruptedException {
			Thread.sleep(160L);
		}
	}

	/**
	 * 第五轮 T2-01 / T2-03 / T2-06 算子识别回归夹具。
	 */
	public static class AuditRound5ExternalWritableModule extends BasePlayerModule {
		public int externalCounter;

		@Override
		public void buildPlayerAllInfo(cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder builder) {
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return new EventTypeEnum[0];
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}
	}

	public static class AuditRound5GuardService {
		private void fail(ErrorMsgEnum err) {
			throw new LogicException(err.getId());
		}

		public void rejectWhenInvalid(boolean invalid) {
			if (invalid) {
				fail(ErrorMsgEnum.request_parameter_error);
			}
		}
	}

	public static class AuditRound5OperatorsFixture {
		public static void sendTernaryErrorCode(NetClient client, Object msg, boolean failed, int errCode) {
			client.sendProtocol(msg, failed ? errCode : 0);
		}

		public static boolean directCurrencyDel(CurrencyModule cm, int id, long count) {
			return cm.del(id, count, OpType.None);
		}

		public static Object directCurrencyAdd(CurrencyModule cm, int id, int count) {
			return cm.add(id, count, OpType.None);
		}

		public static void writeModuleFieldExternally(AuditRound5ExternalWritableModule mod, int value) {
			mod.externalCounter = value;
		}

		public static void daoInvokeWrite(long id) {
			DAO.invoke(MailMapper.class, "deleteByPrimaryKey", id);
		}

		public static void daoGetAndUpdate(long id) {
			DAO.execute(MailMapper.class, "getAndUpdateCount", id);
		}

		public static void daoSelectByAssetId(long id) {
			DAO.execute(MailMapper.class, "selectByAssetId", id);
		}
	}

	/**
	 * 第五轮 T2-04 回归夹具：变异入口方法导致同目标类兄弟方法纯 CPU 死循环，验证兄弟方法看门狗织入生效。
	 */
	public static class AuditRound5SiblingLoopFixture {
		public static int runWithPositiveStep(int target, int baseStep) {
			int step = baseStep + 1;
			return loopHelper(target, step);
		}

		private static int loopHelper(int target, int step) {
			int count = 0;
			int i = 0;
			while (i < target) {
				i += step;
				count++;
			}
			return count;
		}
	}

	/**
	 * 第五轮 T2-05 回归夹具：大浮点/零/正无穷大返回变异均必须非等价可击杀。
	 */
	public static class AuditRound5FloatReturnFixture {
		public static float largeFloat() {
			return 1e8f;
		}

		public static float zeroFloat() {
			return 0.0f;
		}

		public static double largeDouble() {
			return 1e16d;
		}

		public static double infDouble() {
			return Double.POSITIVE_INFINITY;
		}
	}

	/**
	 * 第五轮 T3-02 回归夹具：同包父类 package-private @Test 被子类提升为 public 重写。
	 */
	public static class WidenedOverrideParentFixture {
		@Test
		void widenedTest() {
			Assertions.fail("父类方法不应被直接调用");
		}
	}

	public static class WidenedOverrideChildFixture extends WidenedOverrideParentFixture {
		static final AtomicInteger INVOCATIONS = new AtomicInteger();

		@Override
		@Test
		public void widenedTest() {
			INVOCATIONS.incrementAndGet();
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 第五轮 T3-05 回归夹具：@BeforeAll 抛出 TestAbortedException 不得被伪造为失败/KILLED；类级 @Disabled 必须 Fail-Fast。
	 */
	public static class BeforeAllAbortedFixture {
		@BeforeAll
		public static void abortInBeforeAll() {
			Assumptions.assumeTrue(false);
		}

		@Test
		public void skippedTest() {
			Assertions.assertTrue(true);
		}
	}

	@Disabled("T3-05 回归：类级 @Disabled 必须 Fail-Fast")
	public static class DisabledClassFixture {
		@Test
		public void dummy() {
			Assertions.assertTrue(true);
		}
	}

	/**
	 * 第六轮 P1-8 回归夹具：多类探针中正常通过的单用例测试类（配合 0 用例测试类验证 Fail-Closed）。
	 */
	public static class SimplePassingProbeFixture {
		@Test
		public void ok() {
			Assertions.assertEquals(2, 1 + 1);
		}
	}

	/**
	 * 第六轮 P2-7 回归夹具：@AfterEach / @AfterAll 抛出 TestAbortedException 不得误判为测试失败。
	 */
	public static class AbortedInTeardownFixture {
		@Test
		public void ok() {
			Assertions.assertEquals(2, 1 + 1);
		}

		@AfterEach
		public void afterEachAbort() {
			Assumptions.assumeTrue(false);
		}

		@AfterAll
		public static void afterAllAbort() {
			Assumptions.assumeTrue(false);
		}
	}

	/**
	 * 第六轮 P1-9 回归夹具：@Test 触发看门狗超时后进入 @AfterEach 阻塞清理（260ms > 100ms 重发周期），不得被看门狗再次打断。
	 */
	public static class TimeoutWithCleanTeardownFixture {
		static final AtomicBoolean TEARDOWN_INTERRUPTED = new AtomicBoolean();
		static final AtomicBoolean TEARDOWN_COMPLETED = new AtomicBoolean();

		@Test
		public void mayBlock() {
			int v = AuditRound1BlockingFixture.returnOrBlock(false);
			Assertions.assertEquals(1, v);
		}

		@AfterEach
		public void cleanUpWithoutInterrupt() {
			try {
				Thread.sleep(260L);
				TEARDOWN_COMPLETED.set(true);
			} catch (InterruptedException e) {
				TEARDOWN_INTERRUPTED.set(true);
				Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * 第六轮 P2-1 / P2-2 / P2-3 算子识别与空列表 Future 回归夹具。
	 */
	public static class AuditRound6OperatorsFixture {
		private void newDay() {
		}

		public void triggerNewDay() {
			newDay();
		}

		public static boolean delViaAbstractItemIdModule(
				cn.game.games.net.game.module.item.AbstractItemIdModule<?> mod,
				int configId,
				long count) {
			return mod.del(configId, count, OpType.None);
		}

		public static Object addViaAbstractItemIdModule(
				cn.game.games.net.game.module.item.AbstractItemIdModule<?> mod,
				int configId,
				int count) {
			return mod.add(configId, count, OpType.None);
		}

		public static int executeDbTasksAndCount() {
			io.vertx.core.Future<List<Object>> future = DAO.executeDbTaskList(List.of());
			return future.result().size();
		}
	}

	/**
	 * P2-7 & P2-8 回归夹具：@ExtendWith、@RegisterExtension、@TempDir 与非 void @Test Fail-Fast。
	 */
	public static class NoOpJUnitExtension implements Extension {
	}

	@ExtendWith(NoOpJUnitExtension.class)
	public static class ExtendWithClassFixture {
		@Test
		public void testDummy() {
			Assertions.assertTrue(true);
		}
	}

	public static class RegisterExtensionFieldFixture {
		@RegisterExtension
		static final NoOpJUnitExtension EXT = new NoOpJUnitExtension();

		@Test
		public void testDummy() {
			Assertions.assertTrue(true);
		}
	}

	public static class TempDirFieldFixture {
		@TempDir
		Path tempDir;

		@Test
		public void testDummy() {
			Assertions.assertTrue(true);
		}
	}

	public static class NonVoidTestMethodFixture {
		@Test
		public int returnsIntInsteadOfVoid() {
			Assertions.assertTrue(true);
			return 1;
		}
	}

	/**
	 * TestAbortedException 跳过回归夹具。
	 */
	public static class AbortedAssumptionFixture {
		@Test
		public void testAborted() {
			Assumptions.assumeTrue(false, "precondition not met");
		}
	}

	/**
	 * @AfterAll 失败透传回归夹具。
	 */
	public static class FailingAfterAllFixture {
		@Test
		public void testOk() {
			Assertions.assertTrue(true);
		}

		@AfterAll
		public static void badCleanup() {
			throw new IllegalStateException("afterAll failure must not be swallowed");
		}
	}

	/**
	 * 独立表持久化审计协同测试模块夹具（绑定 {@link MailMapper} 与 {@link Mail} 实体字段）。
	 */
	public static class StandaloneDaoSampleModule extends BasePlayerModule {

		private transient Mail latestMail;

		public StandaloneDaoSampleModule() {
		}

		@Override
		public void buildPlayerAllInfo(cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder builder) {
		}

		@Override
		public boolean alwaysStoreDataInStandaloneTable() {
			return true;
		}

		@Override
		protected Class<?>[] defaultDbMapperClass() {
			return new Class<?>[] { MailMapper.class };
		}

		@Override
		public EventTypeEnum[] getEventTypes() {
			return new EventTypeEnum[0];
		}

		@Override
		public void handleEvent(PlayerEvent event) {
		}

		public void updateMail(Mail mail) {
			this.latestMail = mail;
		}

		public Mail getLatestMail() {
			return latestMail;
		}
	}

	/**
	 * 独立表业务修改并登记 {@link DAO#insert} 的服务夹具。
	 */
	public static class StandaloneDaoSampleService {

		private static final java.util.concurrent.atomic.AtomicLong SEQ = new java.util.concurrent.atomic.AtomicLong(990000L);

		public static void mutateStateAndPersistToDao(long playerId, StandaloneDaoSampleModule module) {
			Mail entity = new Mail();
			entity.setPlayerId(playerId);
			entity.setId(SEQ.incrementAndGet());
			module.updateMail(entity);
			DAO.insert(entity);
		}
	}

	/**
	 * 模拟典型的“弱假绿测试”内部夹具（命名不以 {@code Test} 结尾，免被 Surefire 顶层自动匹配，专供 {@link JUnit5ProbeRunner} 校准）。
	 */
	public static class WeakFalseGreenGiftFixture {

		@Test
		public void testOnlyHappyPathDoesNotThrow() throws Exception {
			Player player = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
			try {
				SandboxResetter.resetModules(player, "currency", "item");
				MailboxExecutionScope.runWithEntity(player.getPlayerId(), () -> {
					PlayerHelper.addResources(player, Asset.diamond.ID, 1000, OpType.GM, false);
					SampleQuotaGiftModule mod = ensureAttachedModule(player, SampleQuotaGiftModule.class);
					mod.checkResetDaily(20261225);
					SampleQuotaGiftService svc = new SampleQuotaGiftService();
					int count = svc.buyGift(player, mod, 20261225, 1, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200);
					// 典型弱断言：只检查没有抛异常且返回值非负，完全漏验钻石是否被扣除、金币是否到账、限购上限与跨天重置！
					Assertions.assertTrue(count >= 0);
				});
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(player);
			}
		}
	}

	/**
	 * 严格覆盖设计契约三表（状态转换矩阵 + 资产守恒不变量 + 跨天写自愈与 CBOR 冷重载）的净室强契约夹具。
	 */
	public static class StrongCleanRoomGiftFixture {

		@Test
		public void testFullStateMatrixInvariantsAndColdReload() throws Exception {
			Player player = SandboxExecutionGuard.acquireSandboxPlayer(MUTATION_SANDBOX_PLAYER_ID);
			try {
				MailboxExecutionScope.callWithEntity(player.getPlayerId(), () -> {
					SandboxResetter.resetModules(player, "currency", "item");
					CostProvisioner.provisionCostArray(player, new int[] { Asset.diamond.ID, 500 }, 1);
					SampleQuotaGiftModule mod = ensureAttachedModule(player, SampleQuotaGiftModule.class);
					mod.checkResetDaily(20261224);
					SampleQuotaGiftService svc = new SampleQuotaGiftService();

					// STM 反例 1：非法购买数量 0 与负数 -1 均必须返回 request_parameter_error
					LogicException zeroEx = Assertions.assertThrows(LogicException.class,
							() -> svc.buyGift(player, mod, 20261225, 0, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200));
					Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), zeroEx.getErrorCode());
					LogicException negEx = Assertions.assertThrows(LogicException.class,
							() -> svc.buyGift(player, mod, 20261225, -1, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200));
					Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), negEx.getErrorCode());

					// STM 正例 + INV 资产守恒（一次买 2 份区分乘法 50*2=100 与加法 50+2=52）
					long diamondBefore = player.getCurrencyModule().getCount(Asset.diamond.ID);
					long goldBefore = player.getCurrencyModule().getCount(Asset.gold.ID);
					Assertions.assertTrue(mod.hasRemainingQuota(3));

					int afterTwo = svc.buyGift(player, mod, 20261225, 2, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200);
					Assertions.assertEquals(2, afterTwo);
					Assertions.assertEquals(20261225, mod.getLastResetDay());
					Assertions.assertEquals(diamondBefore - 100L, player.getCurrencyModule().getCount(Asset.diamond.ID),
							"钻石扣减净额必须精确等于 单价(50) * 份数(2)");
					Assertions.assertEquals(goldBefore + 400L, player.getCurrencyModule().getCount(Asset.gold.ID),
							"金币奖励增量必须精确等于 单份(200) * 份数(2)");
					Assertions.assertTrue(mod.hasRemainingQuota(3));

					// STM 临界边界正例：再买第 3 份刚好触达上限 3（检验 < vs <= 与 + vs - 边界）
					int afterThree = svc.buyGift(player, mod, 20261225, 1, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200);
					Assertions.assertEquals(3, afterThree);
					Assertions.assertFalse(mod.hasRemainingQuota(3), "达到上限 3 后 hasRemainingQuota(3) 必须返回 false");

					// STM 限购拦截反例：当日第 4 份必须抛出 times_limit 且钻石余额分毫不减
					long diamondAtLimit = player.getCurrencyModule().getCount(Asset.diamond.ID);
					LogicException limitEx = Assertions.assertThrows(LogicException.class,
							() -> svc.buyGift(player, mod, 20261225, 1, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200));
					Assertions.assertEquals(ErrorMsgEnum.times_limit.getId(), limitEx.getErrorCode());
					Assertions.assertEquals(diamondAtLimit, player.getCurrencyModule().getCount(Asset.diamond.ID));

					// PFS 冷重载等价守恒：主表 CBOR+Snappy 压缩解压还原后新实例字段 100% 一致
					SampleQuotaGiftModule reloaded = MailboxExecutionScope.callWithExemption(
							ExemptionReason.SAVE_SNAPSHOT,
							() -> {
								byte[] compressed = CborSnappyUtil.compress(mod);
								return CborSnappyUtil.decompress(compressed, SampleQuotaGiftModule.class);
							});
					Assertions.assertEquals(3, reloaded.getDailyBoughtCount());
					Assertions.assertEquals(20261225, reloaded.getLastResetDay());

					// STM 跨周期无查询直写自愈：推进到次日 20261226，不调查询直接调 buyGift 应先自愈归零再成功写入 1
					int nextDayCount = svc.buyGift(player, mod, 20261226, 1, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200);
					Assertions.assertEquals(1, nextDayCount);
					Assertions.assertEquals(20261226, mod.getLastResetDay());
					return null;
				});
			} finally {
				SandboxExecutionGuard.releaseSandboxPlayer(player);
			}
		}
	}
}
