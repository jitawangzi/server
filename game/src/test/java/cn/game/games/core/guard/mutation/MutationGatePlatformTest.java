package cn.game.games.core.guard.mutation;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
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
import cn.game.games.net.game.module.item.ItemHandler;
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
 *   <li>{@link MutationExecutionWatchdog} 死循环毫秒级自毁与字节码无损恢复；</li>
 *   <li>基线红灯、零执行、零变异点与生产/压测模式 Fail-Closed 阻断；</li>
 *   <li>第一阶段 {@code ArchitectureInvariantError} 同场协同杀死与真实生产业务类 {@link ItemHandler} 同进程热变异还原。</li>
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
	 * 初始化类扫描与静态配表管理器，供沙盒玩家及真实 {@link ItemHandler} 协议分发使用。
	 */
	@BeforeAll
	public static void initGlobalFixtures() {
		try {
			ClassManager.getInstance().init();
			ManagerHelper.init();
			if (ServerContext.getInstance().getEventBus() == null) {
				ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
			}
		} catch (Throwable t) {
			log.warn("初始化变异门禁测试全局静态配表依赖告警", t);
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
		Assertions.assertTrue(report.getTotalMutants() >= 12,
				"两类样本应发现完整覆盖 8 类算子的变异点集合，实际=" + report.getTotalMutants());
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
		Assertions.assertTrue(report.getTimedOutCount() >= 1,
				"iinc +1 翻转为 -1 产生的死循环必须被看门狗主动熔断并记为 TIMED_OUT");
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
		Assertions.assertEquals(0, liveReport.getCriticalSurvivors().size(),
				"真实生产类 ItemHandler#sell 的扣道具、发分解奖励与错误码回包等高危变异必须 100% 杀死");

		// 变异结束后再跑一次探针，确认生产 ItemHandler 字节码已 100% 完好恢复
		VerificationProbe.ProbeExecutionResult postRestore = liveItemSellProbe.execute();
		Assertions.assertTrue(postRestore.passed(), "热变异卸载还原后生产 ItemHandler 协议处理必须完全正常");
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
					if (ItemManager.instance().getNullable(Asset.gold.ID) == null) {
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
					}

					return ProbeExecutionResult.success(3);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(1, "itemSellContract", t);
				} finally {
					SandboxExecutionGuard.releaseSandboxPlayer(player);
				}
			}
		};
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
	 * 模拟典型的“弱假绿测试”内部夹具（加 {@code @Disabled} 避免外部 Surefire 独立将其当顶层套件误跑，专供 {@link JUnit5ProbeRunner} 调用验证？
	 * 注意 {@link JUnit5ProbeRunner} 同样遵循 {@code @Disabled}，因此命名不以 {@code Test} 结尾即可免被 Surefire 顶层自动匹配）。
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

					// STM 反例 1：非法购买数量 0 与负数均必须返回 request_parameter_error
					LogicException zeroEx = Assertions.assertThrows(LogicException.class,
							() -> svc.buyGift(player, mod, 20261225, 0, 50, 3, Asset.diamond.ID, Asset.gold.ID, 200));
					Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), zeroEx.getErrorCode());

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
