package cn.game.games.core.guard.stateful;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.guard.mutation.InJvmMutationEngine;
import cn.game.games.core.guard.mutation.JUnit5ProbeRunner;
import cn.game.games.core.guard.mutation.MutationGateConfig;
import cn.game.games.core.guard.mutation.MutationGateReport;
import cn.game.games.core.guard.mutation.MutationOperator;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxResetter;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 第三阶段零缺陷质量铁笼平台核心门禁测试套件（Profile: {@code stateful-pbt}）。
 * <p>
 * 覆盖六大验证靶点：
 * <ol>
 *   <li>{@code TC-SPT-01}：深层多步组合缺陷捕获、Delta-Debugging 自动路径坍缩（30~40 步压缩至 {@code <= 4} 步）及 64 位种子 100% 确定性重放；</li>
 *   <li>{@code TC-SPT-02}：五类游戏服经典复杂状态 Bug（{@code transient} 漏存、00:00/05:00 口径混用、懒重置缺失、边界毫秒差一、协议连续重发双领）100% 自动拦截；</li>
 *   <li>{@code TC-SPT-03}：真实宿主 {@link Player} CBOR+Snappy 冷重载替换实例与断线重登生命周期验证；</li>
 *   <li>{@code TC-SPT-04}：真实宿主商店模块（{@link ShopHandler} / {@link ShopModule} {@code 0x15}）极简影子模型长序列轰炸实战通过；</li>
 *   <li>{@code TC-SPT-05}：与第二阶段 {@link InJvmMutationEngine} 内存热变异门禁协同验证（0 高危存活）；</li>
 *   <li>{@code TC-SPT-06}：{@code PRODUCTION}/{@code PRESSURE} Fail-Closed 阻断、零有效动作防假绿与失败后全局时钟/随机/玩家零残留验证。</li>
 * </ol>
 * </p>
 *
 * @author shuyongqiang
 */
@Isolated
public class StatefulPropertyPlatformTest {

    private static final Logger log = LoggerFactory.getLogger(StatefulPropertyPlatformTest.class);

    private static final String EXTRA_GIFT_KEY = "sample_stateful_gift";
    private static final int GIFT_UNIT_DIAMOND_COST = 100;
    private static final int GIFT_UNIT_GOLD_REWARD = 500;
    private static final int GIFT_MAX_DAILY_QUOTA = 3;
    private static final int GIFT_WELCOME_GOLD = 300;
    private static final long GIFT_INITIAL_DIAMONDS = 10_000L;

    private String savedRunModeProp;
    private RunMode savedRunMode;

    @BeforeAll
    public static void bootstrapRuntime() {
        PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
    }

    @BeforeEach
    public void setUp() {
        savedRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
        savedRunMode = ServerContext.getInstance().getRunMode();
        System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
        ServerContext.getInstance().setRunMode();
        DateUtil.resetTimeOffset();
        Rnd.resetControlledRandom();
    }

    @AfterEach
    public void tearDown() {
        DateUtil.resetTimeOffset();
        Rnd.resetControlledRandom();
        if (savedRunMode != null) {
            System.setProperty(ServerContext.SERVER_RUN_MODE, savedRunMode.name());
            ServerContext.getInstance().setRunMode();
        }
        if (savedRunModeProp == null) {
            System.clearProperty(ServerContext.SERVER_RUN_MODE);
        } else {
            System.setProperty(ServerContext.SERVER_RUN_MODE, savedRunModeProp);
        }
    }

    // ==================== TC-SPT-01: 自动路径坍缩与 64-bit 种子 100% 确定性重放 ====================

    @Test
    public void testShrinkerCollapsesDeepBugAndSeedReplaysDeterministically() {
        GiftStatefulHarness buggyHarness = new GiftStatefulHarness(
                BuggyStatefulGiftModule.BugMode.DEEP_MULTI_STEP_QUOTA_BYPASS, 50L * DateUtil.DAY_MILLIS);

        StatefulRunConfig discoverCfg = StatefulRunConfig.builder()
                .tries(80)
                .stepRange(25, 40)
                .masterSeed(2026122701L)
                .maxShrinkAttempts(200)
                .honorSystemPropertyOverrides(false)
                .build();

        StatefulPropertyAssertionError firstError = Assertions.assertThrows(
                StatefulPropertyAssertionError.class,
                () -> buggyHarness.execute(discoverCfg),
                "必须捕获深层多步组合缺陷（买满限购 -> 跨 00:00 未跨 05:00 -> 再买穿透）");

        StatefulFailureReport firstReport = firstError.getReport();
        log.info("TC-SPT-01 坍缩结果:\n{}", firstReport.formatReport());

        Assertions.assertNotEquals(StatefulFailureReport.FailurePhase.SUT_EXECUTION, firstReport.getFailurePhase(),
                "必须是业务逻辑/状态偏差捕获，不能是初始化或执行期意外异常: " + firstReport.getFailureMessage());
        Assertions.assertNotEquals(StatefulFailureReport.FailurePhase.ARCH_GUARD_ERROR, firstReport.getFailurePhase(),
                "不应触发架构守卫误报: " + firstReport.getFailureMessage());
        Assertions.assertTrue(firstReport.getShrunkStepCount() >= 2 && firstReport.getShrunkStepCount() <= 4,
                "坍缩后步数应收缩至 [2, 4] 步，实际: " + firstReport.getShrunkStepCount());
        Assertions.assertTrue(firstReport.getShrunkStepCount() <= firstReport.getOriginalStepCount(),
                "坍缩后步数不得超过原始失败步数");
        Assertions.assertEquals(firstReport.getShrunkStepCount(), firstReport.getMinimalSteps().size(),
                "最短反例步骤数须与报告一致");

        // 持 failingTrialSeed 在独立配置下精确重放，验证 100% 确定性复现且轨迹逐字一致
        StatefulRunConfig replayCfg = StatefulRunConfig.builder()
                .replayTrialSeed(firstReport.getFailingTrialSeed())
                .stepRange(25, 40)
                .maxShrinkAttempts(200)
                .honorSystemPropertyOverrides(false)
                .build();

        StatefulPropertyAssertionError replayError = Assertions.assertThrows(
                StatefulPropertyAssertionError.class,
                () -> buggyHarness.execute(replayCfg),
                "持 failingTrialSeed 重放必须 100% 必现同一故障");

        StatefulFailureReport replayReport = replayError.getReport();
        Assertions.assertEquals(firstReport.getFailingTrialSeed(), replayReport.getFailingTrialSeed());
        Assertions.assertEquals(firstReport.getFailurePhase(), replayReport.getFailurePhase());
        Assertions.assertEquals(firstReport.getShrunkStepCount(), replayReport.getShrunkStepCount());
        List<String> firstLines = firstReport.getMinimalSteps().stream().map(RecordedStep::formatLine).toList();
        List<String> replayLines = replayReport.getMinimalSteps().stream().map(RecordedStep::formatLine).toList();
        Assertions.assertEquals(firstLines, replayLines, "相同 seed 两次独立重放的最短反例轨迹必须逐字一致");
    }

    // ==================== TC-SPT-02: 五类游戏服经典复杂状态 Bug 自动捕获校准 ====================

    @Test
    public void testFiveClassicGameServerStateBugsAreAutomaticallyCaught() {
        // 0. 零缺陷基线模式先验证 100% 绿灯且全部恶魔动作均有覆盖
        GiftStatefulHarness cleanHarness = new GiftStatefulHarness(
                null, 3L * DateUtil.DAY_MILLIS);
        StatefulPropertyReport cleanReport = cleanHarness.execute(StatefulRunConfig.builder()
                .tries(40)
                .stepRange(20, 30)
                .masterSeed(2026122702L)
                .honorSystemPropertyOverrides(false)
                .build());
        Assertions.assertEquals(40, cleanReport.getTrialsExecuted());
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.BUSINESS) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_ADVANCE_MIDNIGHT) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_ADVANCE_DAY5) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_ADVANCE_TIME_BOUNDARY) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_FLUSH_AND_COLD_RELOAD) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_DISCONNECT_AND_RELOGIN) > 0);
        Assertions.assertTrue(cleanReport.getKindCount(ActionKind.EVIL_REPLAY_LAST_PROTOCOL) > 0);

        // 1~5. 分别注入五类经典游戏服复杂状态 Bug，验证全部被内置恶魔动作与影子模型精准捕获并坍缩
        Map<BuggyStatefulGiftModule.BugMode, Long> bugModesWithWindow = new LinkedHashMap<>();
        bugModesWithWindow.put(BuggyStatefulGiftModule.BugMode.UNPERSISTED_TRANSIENT_COUNT, 50L * DateUtil.DAY_MILLIS);
        bugModesWithWindow.put(BuggyStatefulGiftModule.BugMode.DAY0_INSTEAD_OF_DAY5_CONFUSION, 50L * DateUtil.DAY_MILLIS);
        bugModesWithWindow.put(BuggyStatefulGiftModule.BugMode.MISSING_LAZY_RESET_ON_WRITE, 50L * DateUtil.DAY_MILLIS);
        bugModesWithWindow.put(BuggyStatefulGiftModule.BugMode.BOUNDARY_OFF_BY_ONE_LE, 2L * DateUtil.HOUR_MILLIS);
        bugModesWithWindow.put(BuggyStatefulGiftModule.BugMode.REPLAY_DOUBLE_CLAIM, 50L * DateUtil.DAY_MILLIS);

        int idx = 0;
        for (Map.Entry<BuggyStatefulGiftModule.BugMode, Long> entry : bugModesWithWindow.entrySet()) {
            idx++;
            final long bugSeed = 2026122710L + idx;
            BuggyStatefulGiftModule.BugMode mode = entry.getKey();
            GiftStatefulHarness harness = new GiftStatefulHarness(mode, entry.getValue());
            StatefulPropertyAssertionError err = Assertions.assertThrows(
                    StatefulPropertyAssertionError.class,
                    () -> harness.execute(StatefulRunConfig.builder()
                            .tries(80)
                            .stepRange(18, 30)
                            .masterSeed(bugSeed)
                            .maxShrinkAttempts(150)
                            .honorSystemPropertyOverrides(false)
                            .build()),
                    "必须自动捕获注入缺陷: " + mode);
            StatefulFailureReport report = err.getReport();
            log.info("TC-SPT-02 捕获缺陷 [{}]: {} -> {} 步, phase={}",
                    mode, report.getOriginalStepCount(), report.getShrunkStepCount(), report.getFailurePhase());
            Assertions.assertNotEquals(StatefulFailureReport.FailurePhase.SUT_EXECUTION, report.getFailurePhase(),
                    "缺陷 [" + mode + "] 不应由非预期执行异常触发: " + report.getFailureMessage());
            Assertions.assertNotEquals(StatefulFailureReport.FailurePhase.ARCH_GUARD_ERROR, report.getFailurePhase(),
                    "缺陷 [" + mode + "] 不应触发架构守卫误报: " + report.getFailureMessage());
            Assertions.assertTrue(report.getShrunkStepCount() >= 1 && report.getShrunkStepCount() <= 5,
                    "缺陷 [" + mode + "] 坍缩步数应 <= 5，实际: " + report.getShrunkStepCount());
        }
    }

    // ==================== TC-SPT-03: 真实宿主 Player CBOR 冷重载与断线重登自检 ====================

    @Test
    public void testRealPlayerColdReloadAndReloginLifecycle() {
        long testPid = 900_000_000_613L;
        try (PlayerStatefulContext ctx = new PlayerStatefulContext(
                testPid, 0x15, 2026122703L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            Player before = ctx.getPlayer();
            long initialDiamonds = ctx.callInMailbox(p -> {
                PlayerHelper.addResources(p, Asset.diamond.ID, 2500, OpType.GM);
                return p.getCurrencyModule().getCount(Asset.diamond.ID);
            });

            // 1. 触发真实 CBOR+Snappy 冷重载并校验内存对象已彻底替换、货币与模块状态 100% 保留
            Player reloaded = ctx.flushAndColdReload();
            Assertions.assertNotSame(before, reloaded, "冷重载后必须为全新 Player 实例");
            Assertions.assertSame(reloaded, PlayerManager.getInstance().getPlayer(testPid),
                    "PlayerManager 缓存必须指向冷重载新实例");
            long diamondsAfterReload = ctx.callInMailbox(p -> p.getCurrencyModule().getCount(Asset.diamond.ID));
            Assertions.assertEquals(initialDiamonds, diamondsAfterReload, "冷重载后货币余额必须 100% 保持一致");

            // 2. 跨 00:00（不发事件）-> 模拟断线重登 -> 应仅触发自然日刷新，不触发 05:00 业务日刷新
            PlayerStatefulContext.ClockAdvanceResult midnightRes = ctx.advanceAcrossMidnight(false);
            Assertions.assertEquals(midnightRes.getOldNaturalDay() + 1, midnightRes.getNewNaturalDay());
            Assertions.assertEquals(midnightRes.getOldBusinessDay5(), midnightRes.getNewBusinessDay5(),
                    "00:00:05 仍位于 05:00 之前，业务日编号不得提前推进");

            PlayerStatefulContext.ReloginResult reloginAfterMidnight = ctx.simulateDisconnectAndRelogin();
            Assertions.assertTrue(reloginAfterMidnight.isNaturalDayRefreshed(), "跨 00:00 重登应触发自然日刷新");
            Assertions.assertFalse(reloginAfterMidnight.isBusinessDay5Refreshed(), "未跨 05:00 重登不得触发业务日刷新");

            // 3. 再跨 05:00（不发事件）-> 再次重登 -> 应触发 05:00 业务日刷新，不重复触发自然日刷新
            PlayerStatefulContext.ClockAdvanceResult day5Res = ctx.advanceAcrossDay5(false);
            Assertions.assertEquals(day5Res.getOldBusinessDay5() + 1, day5Res.getNewBusinessDay5());
            PlayerStatefulContext.ReloginResult reloginAfterDay5 = ctx.simulateDisconnectAndRelogin();
            Assertions.assertFalse(reloginAfterDay5.isNaturalDayRefreshed(), "同一自然日 05:00 重登不得重复触发自然日刷新");
            Assertions.assertTrue(reloginAfterDay5.isBusinessDay5Refreshed(), "跨 05:00 重登应触发业务日刷新");
        }

        // close() 后必须零残留
        Assertions.assertEquals(0L, DateUtil.getTimeOffsetMillis(), "上下文关闭后虚拟时钟必须清零");
        Assertions.assertNull(PlayerManager.getInstance().getPlayer(testPid), "上下文关闭后沙盒玩家必须销毁");
    }

    // ==================== TC-SPT-04: 真实宿主商店模块（0x15）极简影子模型长序列实战 ====================

    @Test
    public void testRealHostShopModuleStatefulPropertyBombardment() {
        ShopStatefulPropertyRunner shopRunner = new ShopStatefulPropertyRunner();
        StatefulPropertyReport report = shopRunner.execute(StatefulRunConfig.builder()
                .tries(30)
                .stepRange(20, 30)
                .masterSeed(2026122704L)
                .honorSystemPropertyOverrides(true)
                .build());

        log.info("TC-SPT-04 真实商店模块长序列轰炸通过: {}", report.formatSummary());
        Assertions.assertTrue(report.getTrialsExecuted() >= 1);
        Assertions.assertTrue(report.getTotalStepsExecuted() >= 20);
        Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
        Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_FLUSH_AND_COLD_RELOAD) > 0);
        Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_REPLAY_LAST_PROTOCOL) > 0);
    }

    // ==================== TC-SPT-05: 与第二阶段 InJvmMutationEngine 内存热变异门禁协同 ====================

    @Test
    public void testStage2InJvmMutationEngineSynergyWithStatefulBase() {
        MutationGateConfig config = new MutationGateConfig(
                List.of(SampleStatefulGiftModule.class),
                JUnit5ProbeRunner.forTestClasses(List.of(MutationSynergyGiftStatefulFixture.class)),
                Set.of("buyGift", "claimWelcomeOnce", "resetIfBusinessDayChanged"),
                Set.of(MutationOperator.values()),
                0.85,
                true,
                10_000L,
                0,
                true);

        MutationGateReport report = InJvmMutationEngine.execute(config);
        log.info("TC-SPT-05 二三阶段协同变异门禁报告:\n{}", report.formatCleanRoomDiagnosticReport());

        Assertions.assertTrue(report.getTotalMutants() >= 5,
                "SampleStatefulGiftModule 须扫描出有效变异点，实际: " + report.getTotalMutants());
        report.assertGatePassed();
    }

    // ==================== TC-SPT-06: 生产态阻断、零动作 Fail-Closed 与失败后全局清理 ====================

    @Test
    public void testProductionFailClosedZeroActionGuardAndCleanup() {
        // 1. PRODUCTION 与 PRESSURE 模式下首行拒绝启动
        GiftStatefulHarness harness = new GiftStatefulHarness(
                null, 10L * DateUtil.DAY_MILLIS);
        for (RunMode forbidden : List.of(RunMode.PRODUCTION, RunMode.PRESSURE)) {
            System.setProperty(ServerContext.SERVER_RUN_MODE, forbidden.name());
            ServerContext.getInstance().setRunMode();
            IllegalStateException ex = Assertions.assertThrows(
                    IllegalStateException.class,
                    () -> harness.execute(StatefulRunConfig.builder().tries(1).stepRange(1, 2)
                            .honorSystemPropertyOverrides(false).build()),
                    forbidden + " 模式必须硬拒绝执行");
            Assertions.assertTrue(ex.getMessage().contains("PRODUCTION_MODE_FORBIDDEN"));
        }

        // 切回 TEST 模式
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
        ServerContext.getInstance().setRunMode();

        // 2. 空动作注册表 Fail-Closed
        PlayerStatefulTestBase<GiftShadowModel> emptyActionBase = new PlayerStatefulTestBase<>() {
            @Override
            protected GiftShadowModel createInitialModel(PlayerStatefulContext ctx) {
                return new GiftShadowModel(GIFT_INITIAL_DIAMONDS, 0L,
                        ctx.currentVirtualTimeMillis() + DateUtil.DAY_MILLIS, ctx.currentBusinessDay5());
            }

            @Override
            protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
                return Map.of();
            }

            @Override
            protected void registerBusinessActions(StatefulActionFactory.ActionRegistry<PlayerStatefulContext, GiftShadowModel> registry) {
                // 故意不注册任何动作
            }
        };
        IllegalStateException emptyEx = Assertions.assertThrows(
                IllegalStateException.class,
                () -> emptyActionBase.runStatefulProperty(StatefulRunConfig.builder().tries(1).stepRange(1, 2)
                        .honorSystemPropertyOverrides(false).build()));
        Assertions.assertTrue(emptyEx.getMessage().contains("EMPTY_ACTION_REGISTRY"));

        // 3. 失败后全局虚拟时钟与沙盒玩家零残留
        GiftStatefulHarness failHarness = new GiftStatefulHarness(
                BuggyStatefulGiftModule.BugMode.UNPERSISTED_TRANSIENT_COUNT, 10L * DateUtil.DAY_MILLIS);
        Assertions.assertThrows(StatefulPropertyAssertionError.class,
                () -> failHarness.execute(StatefulRunConfig.builder()
                        .tries(30).stepRange(10, 20).masterSeed(2026122706L)
                        .honorSystemPropertyOverrides(false).build()));
        Assertions.assertEquals(0L, DateUtil.getTimeOffsetMillis(), "属性测试失败退出后虚拟时钟必须恢复 0");
        Assertions.assertNull(PlayerManager.getInstance().getPlayer(failHarness.sandboxPlayerId()),
                "属性测试失败退出后沙盒玩家必须彻底清理");
    }

    // ==================== 辅助极简影子模型与夹具实现（示范 50~80 行接入范式） ====================

    /**
     * 供第二阶段 {@link InJvmMutationEngine} 驱动的 JUnit 5 有状态属性探针夹具。
     * 同时纳入本功能 {@code 06_design_contract.md} 的 {@code mutation-target} 靶点。
     */
    public static final class MutationSynergyGiftStatefulFixture {
        @Test
        public void statefulGiftPropertyKillsMutants() {
            GiftStatefulHarness harness = new GiftStatefulHarness(
                    null, 3L * DateUtil.DAY_MILLIS);
            // 覆盖：正常购买、超额拦截、精确货币余额==单价与余额不足边界、T-1/T/T+1 时间边界、05:00 懒重置、一次性欢迎礼防重与 CBOR 冷重载
            harness.execute(StatefulRunConfig.builder()
                    .tries(12)
                    .stepRange(20, 28)
                    .masterSeed(2026122799L)
                    .maxShrinkAttempts(0)
                    .honorSystemPropertyOverrides(false)
                    .build());
        }
    }

    /**
     * 极简限购礼包影子参考模型（纯内存字段，约 55 行，不碰任何缓存与框架）。
     */
    private static final class GiftShadowModel implements ShadowModel {
        long diamonds;
        long gold;
        final long initialDiamonds;
        long currentTimeMillis;
        final long activityEndMillis;
        int currentDay5;
        int lastResetDay5;
        int dailyBoughtCount;
        int totalBoughtCount;
        boolean welcomeClaimed;

        GiftShadowModel(long initialDiamonds, long initialGold, long activityEndMillis, int initialDay5) {
            this.initialDiamonds = initialDiamonds;
            this.diamonds = initialDiamonds;
            this.gold = initialGold;
            this.activityEndMillis = activityEndMillis;
            this.currentDay5 = initialDay5;
            this.lastResetDay5 = initialDay5;
        }

        @Override
        public void onClockAdvanced(long oldEpochMillis, long newEpochMillis,
                                    int oldNaturalDay, int newNaturalDay,
                                    int oldBusinessDay5, int newBusinessDay5) {
            this.currentTimeMillis = newEpochMillis;
            this.currentDay5 = newBusinessDay5;
        }

        @Override
        public void onBusinessDay5Refreshed(int newBusinessDay5) {
            this.currentDay5 = newBusinessDay5;
            if (this.lastResetDay5 != newBusinessDay5) {
                this.dailyBoughtCount = 0;
                this.lastResetDay5 = newBusinessDay5;
            }
        }

        void lazyResetDay5() {
            if (this.lastResetDay5 != this.currentDay5) {
                this.dailyBoughtCount = 0;
                this.lastResetDay5 = this.currentDay5;
            }
        }

        int simulateBuy(int count) {
            if (count <= 0) {
                return ErrorMsgEnum.request_parameter_error.getId();
            }
            if (currentTimeMillis >= activityEndMillis) {
                return ErrorMsgEnum.not_open.getId();
            }
            lazyResetDay5();
            if (dailyBoughtCount + count > GIFT_MAX_DAILY_QUOTA) {
                return ErrorMsgEnum.times_limit.getId();
            }
            long cost = (long) GIFT_UNIT_DIAMOND_COST * count;
            if (diamonds < cost) {
                return ErrorMsgEnum.resource_not_enough.getId();
            }
            diamonds -= cost;
            gold += (long) GIFT_UNIT_GOLD_REWARD * count;
            dailyBoughtCount += count;
            totalBoughtCount += count;
            return 0;
        }

        int simulateClaimWelcome() {
            if (welcomeClaimed) {
                return ErrorMsgEnum.repeat_request.getId();
            }
            gold += GIFT_WELCOME_GOLD;
            welcomeClaimed = true;
            return 0;
        }

        @Override
        public Map<String, Object> snapshotState() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("diamonds", diamonds);
            m.put("gold", gold);
            m.put("dailyBoughtCount", dailyBoughtCount);
            m.put("totalBoughtCount", totalBoughtCount);
            m.put("lastResetDay5", lastResetDay5);
            m.put("welcomeClaimed", welcomeClaimed);
            return m;
        }
    }

    private static final class GiftStatefulHarness extends PlayerStatefulTestBase<GiftShadowModel> {
        private final BuggyStatefulGiftModule.BugMode bugMode;
        private final long activityDurationMillis;
        private long configuredActivityEndMillis;

        GiftStatefulHarness(BuggyStatefulGiftModule.BugMode bugMode, long activityDurationMillis) {
            this.bugMode = bugMode;
            this.activityDurationMillis = activityDurationMillis;
        }

        StatefulPropertyReport execute(StatefulRunConfig config) {
            return runStatefulProperty(config);
        }

        @Override
        protected long sandboxPlayerId() {
            return 900_000_000_620L + (bugMode == null ? 0 : (bugMode.ordinal() + 1));
        }

        @Override
        protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
            long endMillis = ctx.currentVirtualTimeMillis() + activityDurationMillis;
            this.configuredActivityEndMillis = endMillis;
            ctx.registerTimeBoundary(endMillis);
            SampleStatefulGiftModule mod = bugMode == null ? new SampleStatefulGiftModule() : new BuggyStatefulGiftModule();
            ctx.registerExtraModule(EXTRA_GIFT_KEY, mod);
            ctx.runInMailbox(p -> {
                if (mod instanceof BuggyStatefulGiftModule buggy) {
                    buggy.configureWithBug(endMillis, bugMode);
                } else {
                    mod.configure(endMillis);
                }
                // 将钻石与金币精确置为已知基线，便于绝对守恒校验
                long curDiamond = p.getCurrencyModule().getCount(Asset.diamond.ID);
                if (curDiamond > 0L) {
                    PlayerHelper.delResources(p, Asset.diamond.ID, curDiamond, OpType.GM);
                }
                PlayerHelper.addResources(p, Asset.diamond.ID, (int) GIFT_INITIAL_DIAMONDS, OpType.GM);
                long curGold = p.getCurrencyModule().getCount(Asset.gold.ID);
                if (curGold > 0L) {
                    PlayerHelper.delResources(p, Asset.gold.ID, curGold, OpType.GM);
                }
            });
        }

        @Override
        protected GiftShadowModel createInitialModel(PlayerStatefulContext ctx) {
            GiftShadowModel model = new GiftShadowModel(GIFT_INITIAL_DIAMONDS, 0L,
                    this.configuredActivityEndMillis, ctx.currentBusinessDay5());
            model.currentTimeMillis = ctx.currentVirtualTimeMillis();
            return model;
        }

        @Override
        protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
            return ctx.callInMailbox(p -> {
                SampleStatefulGiftModule mod = ctx.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("diamonds", p.getCurrencyModule().getCount(Asset.diamond.ID));
                m.put("gold", p.getCurrencyModule().getCount(Asset.gold.ID));
                m.put("dailyBoughtCount", mod.getDailyBoughtCount());
                m.put("totalBoughtCount", mod.getTotalBoughtCount());
                m.put("lastResetDay5", mod.getLastResetDay5());
                m.put("welcomeClaimed", mod.isWelcomeClaimed());
                return m;
            });
        }

        @Override
        protected void registerBusinessActions(
                StatefulActionFactory.ActionRegistry<PlayerStatefulContext, GiftShadowModel> registry) {
            // 动作 1：购买礼包（随机合法份数 1..4 及边界 0）
            registry.registerBusiness("BuyGift", 2.0, (rng, model) -> {
                int count = rng.nextChance(0.10) ? 0 : rng.nextIntInclusive(1, 4);
                return new BuyGiftAction(count);
            });
            // 动作 2：查询礼包状态（触发查询懒重置）
            registry.registerBusiness("QueryGift", 0.5, (rng, model) -> new QueryGiftAction());
            // 动作 3：领取一次性欢迎礼
            registry.registerBusiness("ClaimWelcome", 0.7, (rng, model) -> new ClaimWelcomeAction());
            // 动作 4：精确调整钻石至单价临界值（100）或不足阈值（50），打击 < 与 <= 差一变异
            registry.registerBusiness("SpendMostDiamonds", 0.6, (rng, model) ->
                    new DrainDiamondsAction(rng.nextBoolean() ? GIFT_UNIT_DIAMOND_COST : 50L));
        }

        @Override
        protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, GiftShadowModel>> invariants) {
            invariants.add(ShadowInvariant.of("INV-GIFT-01", "资产净额守恒（累计消耗钻石与产出金币严格匹配成交份数）",
                    (ctx, model) -> ctx.runInMailbox(p -> {
                        SampleStatefulGiftModule mod = ctx.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                        long expectedGold = (long) mod.getTotalBoughtCount() * GIFT_UNIT_GOLD_REWARD
                                + (mod.isWelcomeClaimed() ? GIFT_WELCOME_GOLD : 0L);
                        Assertions.assertEquals(expectedGold, p.getCurrencyModule().getCount(Asset.gold.ID),
                                "金币总产出必须等于已购份数×单价 + 欢迎礼");
                        Assertions.assertTrue(p.getCurrencyModule().getCount(Asset.diamond.ID) >= 0L,
                                "钻石余额永不得为负");
                    })));
            invariants.add(ShadowInvariant.of("INV-GIFT-02", "单日限购计数严格界限守恒 [0, maxDailyQuota]",
                    (ctx, model) -> ctx.runInMailbox(p -> {
                        SampleStatefulGiftModule mod = ctx.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                        int c = mod.getDailyBoughtCount();
                        Assertions.assertTrue(c >= 0 && c <= GIFT_MAX_DAILY_QUOTA,
                                "每日已购次数越界: " + c + " > " + GIFT_MAX_DAILY_QUOTA);
                    })));
        }

        private static final class BuyGiftAction implements StatefulAction<PlayerStatefulContext, GiftShadowModel> {
            private final int count;

            BuyGiftAction(int count) {
                this.count = count;
            }

            @Override
            public String name() {
                return "BuyGift";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "BuyGift(count=" + count + ")";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                int code = sut.callInMailbox(p -> {
                    SampleStatefulGiftModule mod = sut.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                    return mod.buyGift(p, count, GIFT_UNIT_DIAMOND_COST, GIFT_UNIT_GOLD_REWARD, GIFT_MAX_DAILY_QUOTA);
                });
                return ActionOutcome.ofErrorCode(code, "buyGift(count=" + count + ")->err=" + code);
            }

            @Override
            public void applyToModelAndVerifyOutcome(GiftShadowModel model, ActionOutcome sutOutcome) {
                int expected = model.simulateBuy(count);
                Assertions.assertEquals(expected, sutOutcome.getErrorCode(),
                        "BuyGift(count=" + count + ") 返回错误码与影子模型不一致");
            }

            @Override
            public List<StatefulAction<PlayerStatefulContext, GiftShadowModel>> shrinkCandidates() {
                if (count > 1) {
                    return List.of(new BuyGiftAction(1));
                }
                return List.of();
            }
        }

        private static final class QueryGiftAction implements StatefulAction<PlayerStatefulContext, GiftShadowModel> {
            @Override
            public String name() {
                return "QueryGift";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "QueryGift()";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                int cnt = sut.callInMailbox(p -> {
                    SampleStatefulGiftModule mod = sut.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                    return mod.queryDailyBoughtCount();
                });
                return ActionOutcome.ok("dailyBought=" + cnt, cnt);
            }

            @Override
            public void applyToModelAndVerifyOutcome(GiftShadowModel model, ActionOutcome sutOutcome) {
                model.lazyResetDay5();
                Integer actual = sutOutcome.getPayload();
                Assertions.assertEquals(model.dailyBoughtCount, actual, "QueryGift 返回已购次数与模型不一致");
            }
        }

        private static final class ClaimWelcomeAction implements StatefulAction<PlayerStatefulContext, GiftShadowModel> {
            @Override
            public String name() {
                return "ClaimWelcome";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ClaimWelcome()";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                int code = sut.callInMailbox(p -> {
                    SampleStatefulGiftModule mod = sut.getExtraModule(EXTRA_GIFT_KEY, SampleStatefulGiftModule.class);
                    return mod.claimWelcomeOnce(p, GIFT_WELCOME_GOLD);
                });
                return ActionOutcome.ofErrorCode(code, "claimWelcome->err=" + code);
            }

            @Override
            public void applyToModelAndVerifyOutcome(GiftShadowModel model, ActionOutcome sutOutcome) {
                int expected = model.simulateClaimWelcome();
                Assertions.assertEquals(expected, sutOutcome.getErrorCode(), "ClaimWelcome 错误码与模型不一致");
            }
        }

        private static final class DrainDiamondsAction implements StatefulAction<PlayerStatefulContext, GiftShadowModel> {
            private final long leaveAmount;

            DrainDiamondsAction(long leaveAmount) {
                this.leaveAmount = leaveAmount;
            }

            @Override
            public String name() {
                return "DrainDiamonds";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "DrainDiamonds(leave=" + leaveAmount + ")";
            }

            @Override
            public boolean canApply(GiftShadowModel model) {
                return model.diamonds > leaveAmount;
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                long drained = sut.callInMailbox(p -> {
                    long cur = p.getCurrencyModule().getCount(Asset.diamond.ID);
                    long toDel = Math.max(0L, cur - leaveAmount);
                    if (toDel > 0L) {
                        PlayerHelper.delResources(p, Asset.diamond.ID, toDel, OpType.GM);
                    }
                    return toDel;
                });
                return ActionOutcome.ok("drained=" + drained, drained);
            }

            @Override
            public void applyToModelAndVerifyOutcome(GiftShadowModel model, ActionOutcome sutOutcome) {
                Long drained = sutOutcome.getPayload();
                model.diamonds -= (drained != null ? drained : 0L);
            }
        }
    }

    // ==================== 真实宿主商店模块（0x15）有状态属性测试示范 ====================

    /**
     * 真实宿主 {@link ShopHandler} + {@link ShopModule} 的极简影子参考模型（~50 行）。
     */
    private static final class ShopShadowModel implements ShadowModel {
        final int shopId;
        final int targetItemId;
        final int costCurrencyId;
        final long unitCost;
        final int quota;
        final boolean resetsOnNewDay;
        long currencyBalance;
        long initialCurrencyBalance;
        int boughtTimes;
        int totalPurchasedCount;

        ShopShadowModel(int shopId, int targetItemId, int costCurrencyId, long unitCost,
                        int quota, boolean resetsOnNewDay, long initialBalance) {
            this.shopId = shopId;
            this.targetItemId = targetItemId;
            this.costCurrencyId = costCurrencyId;
            this.unitCost = unitCost;
            this.quota = quota;
            this.resetsOnNewDay = resetsOnNewDay;
            this.currencyBalance = initialBalance;
            this.initialCurrencyBalance = initialBalance;
        }

        @Override
        public void onNaturalDayRefreshed(int newNaturalDay) {
            if (resetsOnNewDay) {
                this.boughtTimes = 0;
            }
        }

        int simulateBuy(int rawCount) {
            int count = rawCount <= 0 ? 1 : rawCount;
            if (quota > 0 && boughtTimes + count > quota) {
                return ErrorMsgEnum.shop_item_buy_count_max.getId();
            }
            long need = unitCost * count;
            if (currencyBalance < need) {
                return ErrorMsgEnum.resource_not_enough.getId();
            }
            currencyBalance -= need;
            boughtTimes += count;
            totalPurchasedCount += count;
            return 0;
        }

        @Override
        public Map<String, Object> snapshotState() {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("currencyBalance", currencyBalance);
            s.put("boughtTimes", boughtTimes);
            return s;
        }
    }

    /**
     * 基于 {@link PlayerStatefulTestBase} 的真实宿主商店模块（{@code 0x15}）长序列属性测试。
     */
    private static final class ShopStatefulPropertyRunner extends PlayerStatefulTestBase<ShopShadowModel> {
        private static final long INITIAL_CURRENCY = 200_000L;

        private int selectedShopId = -1;
        private ShopItemConfig selectedConfig;
        private boolean resetsOnNewDay;

        StatefulPropertyReport execute(StatefulRunConfig config) {
            return runStatefulProperty(config);
        }

        @Override
        protected int targetModuleId() {
            return 0x15;
        }

        @Override
        protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
            InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
            ctx.satisfyFunctionsAndLevel(100, 14, 100);

            ctx.runInMailbox(player -> {
                SandboxResetter.resetModules(player, "shop");
                if (selectedConfig == null) {
                    selectRealShopAndItem(player);
                }
                ShopItemConfig cfg = selectedConfig;
                int costId = cfg.PurchaseParameter[1];
                // 确保货币余额精确对齐基线，便于绝对守恒校验
                long cur = player.getCurrencyModule().getCount(costId);
                if (cur > 0L) {
                    PlayerHelper.delResources(player, costId, cur, OpType.GM);
                }
                PlayerHelper.addResources(player, costId, (int) INITIAL_CURRENCY, OpType.GM);
            });
        }

        @Override
        protected ShopShadowModel createInitialModel(PlayerStatefulContext ctx) {
            int costId = selectedConfig.PurchaseParameter[1];
            long unitCost = selectedConfig.PurchaseParameter[2];
            long balance = ctx.callInMailbox(p -> p.getCurrencyModule().getCount(costId));
            return new ShopShadowModel(selectedShopId, selectedConfig.ID, costId, unitCost,
                    selectedConfig.ShopItemQuota, resetsOnNewDay, balance);
        }

        @Override
        protected Map<String, Object> extractSutState(PlayerStatefulContext ctx) {
            int costId = selectedConfig.PurchaseParameter[1];
            int itemId = selectedConfig.ID;
            int shopId = selectedShopId;
            return ctx.callInMailbox(player -> {
                ShopItem si = player.getShopModule().getShopItem(shopId, itemId);
                int buyTimes = si != null ? si.getItemBuyTimes() : -1;
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("currencyBalance", player.getCurrencyModule().getCount(costId));
                s.put("boughtTimes", buyTimes);
                return s;
            });
        }

        @Override
        protected void registerBusinessActions(
                StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ShopShadowModel> registry) {
            // 1. 正常/边界数量购买真实商店协议 ShopItemBuyRequest_15000003
            registry.registerBusiness("ShopBuyItem", 2.0, (rng, model) -> {
                int maxPick = Math.max(2, model.quota + 1);
                int count = rng.nextChance(0.10) ? 0 : rng.nextIntInclusive(1, Math.min(maxPick, 5));
                return new ShopBuyProtoAction(model.shopId, model.targetItemId, count);
            });
            // 2. 查询商店列表协议 ShopItemListRequest_15000001
            registry.registerBusiness("ShopListQuery", 0.6,
                    (rng, model) -> new ShopListProtoAction(model.shopId));
            // 3. 购买不存在商品异常路径
            registry.registerBusiness("ShopBuyNonExist", 0.4,
                    (rng, model) -> new ShopBuyInvalidItemProtoAction(model.shopId));
        }

        @Override
        protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, ShopShadowModel>> invariants) {
            invariants.add(ShadowInvariant.of("INV-SHOP-01", "货币扣减净额严格等于成功购买次数×单价",
                    (ctx, model) -> ctx.runInMailbox(player -> {
                        long actual = player.getCurrencyModule().getCount(model.costCurrencyId);
                        long expected = model.initialCurrencyBalance - model.unitCost * model.totalPurchasedCount;
                        Assertions.assertEquals(expected, actual, "商店货币净额守恒违背");
                        Assertions.assertTrue(actual >= 0L, "货币余额不得为负");
                    })));
            invariants.add(ShadowInvariant.of("INV-SHOP-02", "限购商品已购次数永不超过配表上限",
                    (ctx, model) -> ctx.runInMailbox(player -> {
                        ShopItem si = player.getShopModule().getShopItem(model.shopId, model.targetItemId);
                        Assertions.assertNotNull(si, "目标商店商品不得无故消失");
                        Assertions.assertTrue(si.getItemBuyTimes() >= 0 && si.getItemBuyTimes() <= model.quota,
                                "商店已购次数越界: " + si.getItemBuyTimes() + " / " + model.quota);
                    })));
        }

        private void selectRealShopAndItem(Player player) {
            Assertions.assertNotNull(ShopManager.instance(), "ShopManager 必须已加载静态配表");
            Assertions.assertNotNull(ShopItemManager.instance(), "ShopItemManager 必须已加载静态配表");
            ShopModule shopModule = player.getShopModule();

            // 优先挑选“每日重置且非随机黑市”的真实商店商品（直接验证跨 00:00 自然日重置与冷重载）
            int fallbackShopId = -1;
            ShopItemConfig fallbackCfg = null;
            boolean fallbackResetsDaily = false;

            for (ShopConfig shopCfg : ShopManager.instance().list()) {
                // 跳过随机黑市(Type=2)、宗门商店(ID=17)与随功能开启事件重刷的特殊人参果树商店(Type=18)
                if (shopCfg.ItemRefreshType == 2 || shopCfg.Type == 2 || shopCfg.ID == 17 || shopCfg.Type == 18) {
                    continue;
                }
                List<ShopItem> shopItems = shopModule.getShopItems(shopCfg.ID);
                if (shopItems == null || shopItems.isEmpty()) {
                    continue;
                }
                for (ShopItem si : shopItems) {
                    ShopItemConfig cfg = ShopItemManager.instance().getNullable(si.getItemId());
                    if (cfg == null
                            || cfg.ShopItemQuota <= 0
                            || cfg.UnlockCondition != 0
                            || cfg.BuyCondition != 0
                            || cfg.PurchaseParameter == null || cfg.PurchaseParameter.length < 3
                            || cfg.PurchaseParameter[0] != 1
                            || cfg.PurchaseParameter[2] <= 0
                            || rewardContainsAsset(cfg.Item, cfg.PurchaseParameter[1])) {
                        continue;
                    }
                    boolean dailyReset = (shopCfg.Refresh == 1) || (shopCfg.Refresh == 4 && cfg.ResetType == 1);
                    boolean noReset = (shopCfg.Refresh == 0) || (shopCfg.Refresh == 4 && cfg.ResetType == 0);
                    if (dailyReset) {
                        selectedShopId = shopCfg.ID;
                        selectedConfig = cfg;
                        resetsOnNewDay = true;
                        return;
                    }
                    if (noReset && fallbackCfg == null) {
                        fallbackShopId = shopCfg.ID;
                        fallbackCfg = cfg;
                        fallbackResetsDaily = false;
                    }
                }
            }
            if (fallbackCfg != null) {
                selectedShopId = fallbackShopId;
                selectedConfig = fallbackCfg;
                resetsOnNewDay = fallbackResetsDaily;
                return;
            }
            throw new IllegalStateException("未在正式 ShopConfig/ShopItemConfig 中找到带货币扣费且有限购的固定商店商品");
        }

        private static boolean rewardContainsAsset(int[][] items, int assetId) {
            if (items == null) {
                return false;
            }
            for (int[] row : items) {
                if (row != null && row.length >= 1 && row[0] == assetId) {
                    return true;
                }
            }
            return false;
        }

        private static final class ShopBuyProtoAction implements StatefulAction<PlayerStatefulContext, ShopShadowModel> {
            private final int shopId;
            private final int itemId;
            private final int count;

            ShopBuyProtoAction(int shopId, int itemId, int count) {
                this.shopId = shopId;
                this.itemId = itemId;
                this.count = count;
            }

            @Override
            public String name() {
                return "ShopBuyItem";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ShopBuyItem(shopId=" + shopId + ", itemId=" + itemId + ", count=" + count + ")";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("shopId", shopId);
                req.put("itemId", itemId);
                req.put("count", count);
                return sut.invokeProto(PbProtocol.ShopItemBuyRequest_15000003, req);
            }

            @Override
            public void applyToModelAndVerifyOutcome(ShopShadowModel model, ActionOutcome sutOutcome) {
                int expectedCode = model.simulateBuy(count);
                Assertions.assertEquals(expectedCode, sutOutcome.getErrorCode(),
                        "ShopBuyItem 错误码与影子模型不一致: " + describe());
            }

            @Override
            public List<StatefulAction<PlayerStatefulContext, ShopShadowModel>> shrinkCandidates() {
                return count > 1 ? List.of(new ShopBuyProtoAction(shopId, itemId, 1)) : List.of();
            }
        }

        private static final class ShopListProtoAction implements StatefulAction<PlayerStatefulContext, ShopShadowModel> {
            private final int shopId;

            ShopListProtoAction(int shopId) {
                this.shopId = shopId;
            }

            @Override
            public String name() {
                return "ShopListQuery";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ShopListQuery(shopId=" + shopId + ")";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                return sut.invokeProto(PbProtocol.ShopItemListRequest_15000001, Map.of("shopId", shopId));
            }

            @Override
            public void applyToModelAndVerifyOutcome(ShopShadowModel model, ActionOutcome sutOutcome) {
                Assertions.assertEquals(0, sutOutcome.getErrorCode(), "ShopListQuery 应始终成功");
            }
        }

        private static final class ShopBuyInvalidItemProtoAction
                implements StatefulAction<PlayerStatefulContext, ShopShadowModel> {
            private final int shopId;

            ShopBuyInvalidItemProtoAction(int shopId) {
                this.shopId = shopId;
            }

            @Override
            public String name() {
                return "ShopBuyNonExist";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ShopBuyNonExist(shopId=" + shopId + ", itemId=99999999)";
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("shopId", shopId);
                req.put("itemId", 99999999);
                req.put("count", 1);
                return sut.invokeProto(PbProtocol.ShopItemBuyRequest_15000003, req);
            }

            @Override
            public void applyToModelAndVerifyOutcome(ShopShadowModel model, ActionOutcome sutOutcome) {
                Assertions.assertEquals(ErrorMsgEnum.shop_item_not_exist.getId(), sutOutcome.getErrorCode(),
                        "购买不存在商品必须返回 shop_item_not_exist 且零副作用");
            }
        }
    }
}
