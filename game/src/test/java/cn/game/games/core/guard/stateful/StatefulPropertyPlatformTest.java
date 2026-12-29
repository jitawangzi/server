package cn.game.games.core.guard.stateful;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.GoodsModule;
import cn.game.games.core.guard.mutation.InJvmMutationEngine;
import cn.game.games.core.guard.mutation.JUnit5ProbeRunner;
import cn.game.games.core.guard.mutation.MutationGateConfig;
import cn.game.games.core.guard.mutation.MutationGateReport;
import cn.game.games.core.guard.mutation.MutationOperator;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.acceptance.SandboxResetter;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.item.ItemModule;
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
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import cn.game.games.core.guard.host.HostGuardPreconditions;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.DeterministicRng;
import io.agentsop.zerobug.stateful.RecordedStep;
import io.agentsop.zerobug.stateful.SequenceShrinker;
import io.agentsop.zerobug.stateful.ShadowInvariant;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulAction;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulFailureReport;
import io.agentsop.zerobug.stateful.StatefulPropertyAssertionError;
import io.agentsop.zerobug.stateful.StatefulPropertyEngine;
import io.agentsop.zerobug.stateful.StatefulPropertyReport;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * 第三阶段零缺陷质量铁笼平台核心门禁测试套件（Profile: {@code stateful-pbt}）。
 * <p>
 * 覆盖八大验证靶点：
 * <ol>
 *   <li>{@code TC-SPT-01}：深层多步组合缺陷捕获、Delta-Debugging 自动路径坍缩（30~40 步压缩至 {@code <= 4} 步）及 64 位种子 100% 确定性重放；</li>
 *   <li>{@code TC-SPT-02}：五类游戏服经典复杂状态 Bug（{@code transient} 漏存、00:00/05:00 口径混用、懒重置缺失、边界毫秒差一、协议连续重发双领）100% 自动拦截；</li>
 *   <li>{@code TC-SPT-03}：真实宿主 {@link Player} CBOR+Snappy 冷重载替换实例与断线重登生命周期验证；</li>
 *   <li>{@code TC-SPT-04}：真实宿主商店模块（{@link ShopHandler} / {@link ShopModule} {@code 0x15}）极简影子模型长序列轰炸实战（含余额不足拦截与奖励物品增量守恒）；</li>
 *   <li>{@code TC-SPT-05}：与第二阶段 {@link InJvmMutationEngine} 内存热变异门禁协同验证（{@code 37/37} 全杀、0 关键存活、0 超时）；</li>
 *   <li>{@code TC-SPT-06}：{@code PRODUCTION}/{@code PRESSURE} Fail-Closed 阻断、零有效动作防假绿与失败后全局时钟/随机/静音/玩家零残留验证；</li>
 *   <li>{@code TC-SPT-07}：首轮/二轮对抗审计全量加固回归（坍缩防失败类漂移、重放防错位与深拷贝、构造失败零泄漏、冷重载/重登异常透传、引擎细粒度归因/跳过步数/VME/权重归一化/RunConfig fail-fast）；</li>
 *   <li>{@code TC-SPT-08}：{@code EX-04} 架构守卫穿透与坍缩保真、第三/四/五轮对抗审计全量加固回归（含独立表冷重载、循环快照保护、Stage 4 去重与二次精简、{@code GLOBAL_STATE_LOCK} 确定性串行、严格模块 {@code suppressed}/子类穿透等）。</li>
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
    private String savedEnforcementProp;
    private RunMode savedRunMode;

    @BeforeAll
    public static void bootstrapRuntime() {
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
        ServerContext.getInstance().setRunMode();
        PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
    }

    @BeforeEach
    public void setUp() {
        savedRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
        savedEnforcementProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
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
        if (savedEnforcementProp == null) {
            System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
        } else {
            System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, savedEnforcementProp);
        }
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
        assertBugModeExpectedSignature(BuggyStatefulGiftModule.BugMode.DEEP_MULTI_STEP_QUOTA_BYPASS, firstReport);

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
            assertBugModeExpectedSignature(mode, report);
        }
    }

    private static void assertBugModeExpectedSignature(BuggyStatefulGiftModule.BugMode mode, StatefulFailureReport report) {
        List<RecordedStep> steps = report.getMinimalSteps();
        switch (mode) {
            case UNPERSISTED_TRANSIENT_COUNT -> {
                boolean hasColdReload = report.getFailurePhase() == StatefulFailureReport.FailurePhase.FINAL_COLD_RELOAD
                        || steps.stream().anyMatch(s -> s.getActionKind() == ActionKind.EVIL_FLUSH_AND_COLD_RELOAD);
                Assertions.assertTrue(hasColdReload,
                        "UNPERSISTED_TRANSIENT_COUNT 必须由冷重载检出，实际: " + report.formatReport());
            }
            case DAY0_INSTEAD_OF_DAY5_CONFUSION -> Assertions.assertTrue(
                    steps.stream().anyMatch(s -> s.getActionKind() == ActionKind.EVIL_ADVANCE_MIDNIGHT),
                    "DAY0_INSTEAD_OF_DAY5_CONFUSION 最小反例必须包含跨 00:00 恶魔动作，实际: " + report.formatReport());
            case MISSING_LAZY_RESET_ON_WRITE -> {
                boolean crossedDay5ByClock = steps.stream().anyMatch(
                        s -> s.getActionKind() == ActionKind.EVIL_ADVANCE_DAY5
                                || s.getActionKind() == ActionKind.EVIL_ADVANCE_MIDNIGHT);
                boolean firedDay5Event = steps.stream().anyMatch(
                        s -> "EvilAdvanceDay5(WithNewDay5)".equals(s.getActionName()));
                boolean hasBuy = steps.stream().anyMatch(s -> "BuyGift".equals(s.getActionName()));
                Assertions.assertTrue(crossedDay5ByClock && !firedDay5Event && hasBuy,
                        "MISSING_LAZY_RESET_ON_WRITE 最小反例必须包含无 NewDay5 事件的跨天推进与直接调用 BuyGift，实际: "
                                + report.formatReport());
            }
            case DEEP_MULTI_STEP_QUOTA_BYPASS -> {
                boolean hasMidnight = steps.stream().anyMatch(
                        s -> s.getActionKind() == ActionKind.EVIL_ADVANCE_MIDNIGHT);
                long buyCount = steps.stream().filter(s -> "BuyGift".equals(s.getActionName())).count();
                Assertions.assertTrue(hasMidnight && buyCount >= 2,
                        "DEEP_MULTI_STEP_QUOTA_BYPASS 最小反例必须包含跨 00:00 自然日动作与至少 2 次 BuyGift，实际: "
                                + report.formatReport());
            }
            case BOUNDARY_OFF_BY_ONE_LE -> {
                Assertions.assertEquals(StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, report.getFailurePhase(),
                        "BOUNDARY_OFF_BY_ONE_LE 应由 BuyGift 错误码失配检出");
                Assertions.assertTrue(
                        steps.stream().anyMatch(s -> s.getActionKind() == ActionKind.EVIL_ADVANCE_TIME_BOUNDARY),
                        "BOUNDARY_OFF_BY_ONE_LE 最小反例必须包含精准时间边界恶魔动作，实际: " + report.formatReport());
            }
            case REPLAY_DOUBLE_CLAIM -> {
                Assertions.assertEquals(StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, report.getFailurePhase(),
                        "REPLAY_DOUBLE_CLAIM 应由重复领取错误码失配检出");
                long claimOrReplay = steps.stream()
                        .filter(s -> "ClaimWelcome".equals(s.getActionName())
                                || s.getActionKind() == ActionKind.EVIL_REPLAY_LAST_PROTOCOL)
                        .count();
                Assertions.assertTrue(claimOrReplay >= 2,
                        "REPLAY_DOUBLE_CLAIM 最小反例必须包含至少 2 次领取/重发步骤，实际: " + report.formatReport());
            }
            default -> { }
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
            long recordedOfflineMillis = ctx.callInMailbox(p -> p.getData().getOfflineTime());
            Assertions.assertEquals(ctx.currentVirtualTimeMillis(), recordedOfflineMillis,
                    "P1-02: simulateDisconnectAndRelogin 必须以毫秒 epoch 写入 PlayerData.offlineTime（不得截断为秒）");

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

    // ==================== TC-SPT-04: 真实宿主商店模块（0x15）极简影子模型单品类长序列示范 ====================

    /**
     * 平台接入示范：以约 70 行极简影子模型对单一无前置条件、固定可计数发奖的真实商店限购商品发动长序列随机轰炸
     * （全商店配表多态分支覆盖仍由 {@code ShopAcceptanceSuite} {@code MATRIX_SCAN} 承担）。
     */
    @Test
    public void testRealHostShopModuleStatefulPropertyBombardment() {
        ShopStatefulPropertyRunner shopRunner = new ShopStatefulPropertyRunner();
        StatefulRunConfig shopCfg = StatefulRunConfig.builder()
                .tries(30)
                .stepRange(20, 30)
                .masterSeed(2026122704L)
                .honorSystemPropertyOverrides(true)
                .build();
        StatefulPropertyReport report = shopRunner.execute(shopCfg);

        log.info("TC-SPT-04 真实商店模块长序列轰炸通过: {}", report.formatSummary());
        Assertions.assertTrue(report.getTrialsExecuted() >= 1);
        Assertions.assertTrue(report.getTotalStepsExecuted() >= 1);
        Assertions.assertTrue(report.getKindCount(ActionKind.BUSINESS) > 0);
        // 仅在默认多组统计规模（无单种子覆写且 tries >= 10）下断言全类恶魔动作统计覆盖，兼容 CLI -Seed/-Tries 1 定向重放
        if (shopCfg.getExplicitTrialSeed() == null && shopCfg.getTries() >= 10) {
            Assertions.assertTrue(report.getTotalStepsExecuted() >= 20);
            Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_ADVANCE_MIDNIGHT) > 0,
                    "TC-SPT-04 必须实际触发跨 00:00 自然日恶魔动作");
            Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_ADVANCE_DAY5) > 0,
                    "TC-SPT-04 必须实际触发跨 05:00 业务日恶魔动作");
            Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_FLUSH_AND_COLD_RELOAD) > 0);
            Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_DISCONNECT_AND_RELOGIN) > 0,
                    "TC-SPT-04 必须实际触发模拟断线重登恶魔动作");
            Assertions.assertTrue(report.getKindCount(ActionKind.EVIL_REPLAY_LAST_PROTOCOL) > 0);
            Assertions.assertTrue(shopRunner.getInsufficientCurrencyHits() > 0,
                    "TC-SPT-04 必须实际触发真实商店货币不足（resource_not_enough）拦截校验");
            Assertions.assertTrue(shopRunner.getSuccessfulPurchases() > 0,
                    "TC-SPT-04 必须实际完成真实商店购买与奖励物品增量核对");
        } else if (shopCfg.getExplicitTrialSeed() == null) {
            log.warn("TC-SPT-04 外部覆写 tries={} (<10)，跳过多组恶魔动作统计覆盖率断言", shopCfg.getTries());
        }
    }

    // ==================== TC-SPT-05: 与第二阶段 InJvmMutationEngine 内存热变异门禁协同 ====================

    @Test
    public void testStage2InJvmMutationEngineSynergyWithStatefulBase() {
        MutationGateConfig config = new MutationGateConfig(
                List.of(SampleStatefulGiftModule.class),
                JUnit5ProbeRunner.forTestClasses(List.of(MutationSynergyGiftStatefulFixture.class)),
                Set.of(),
                Set.of(MutationOperator.values()),
                1.0,
                true,
                10_000L,
                0,
                true);

        MutationGateReport report = InJvmMutationEngine.execute(config);
        log.info("TC-SPT-05 二三阶段协同变异门禁报告:\n{}", report.formatCleanRoomDiagnosticReport());

        Assertions.assertTrue(report.getTotalMutants() >= 37,
                "SampleStatefulGiftModule 全类须扫描出 >= 37 个有效变异点（含 resetIfBusinessDayChanged 周期重置点），实际: "
                        + report.getTotalMutants());
        Assertions.assertEquals(0, report.getTimedOutCount(),
                "TC-SPT-05 不允许靠超时掩盖真实杀死率，实际 timedOut=" + report.getTimedOutCount());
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

        // 3. 失败后全局虚拟时钟、可控随机源、沙盒静音标记与沙盒玩家零残留
        GiftStatefulHarness failHarness = new GiftStatefulHarness(
                BuggyStatefulGiftModule.BugMode.UNPERSISTED_TRANSIENT_COUNT, 10L * DateUtil.DAY_MILLIS);
        Assertions.assertThrows(StatefulPropertyAssertionError.class,
                () -> failHarness.execute(StatefulRunConfig.builder()
                        .tries(30).stepRange(10, 20).masterSeed(2026122706L)
                        .honorSystemPropertyOverrides(false).build()));
        Assertions.assertEquals(0L, DateUtil.getTimeOffsetMillis(), "属性测试失败退出后虚拟时钟必须恢复 0");
        Assertions.assertFalse(Rnd.isControlledRandomEnabled(), "属性测试失败退出后 Rnd 必须复位非受控态");
        Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted(), "属性测试失败退出后沙盒静音标记必须复位");
        Assertions.assertNull(PlayerManager.getInstance().getPlayer(failHarness.sandboxPlayerId()),
                "属性测试失败退出后沙盒玩家必须彻底清理");
    }

    // ==================== TC-SPT-07: 首轮对抗审计全量加固回归（P1/P2/P3 逐项锁定） ====================

    @Test
    public void testAuditRound1HardeningRegressions() {
        // 1. P1-1: SequenceShrinker.matchesFailureClass 防止坍缩发生失败类漂移（比对 failureKey 与 SUT_EXECUTION 异常类）
        List<StatefulAction<StringBuilder, SimpleCounterModel>> driftActions = List.of(
                simpleAction("login", s -> s.append("L")),
                simpleAction("noop1", s -> { }),
                simpleAction("buy_bug", s -> {
                    if (s.indexOf("L") < 0) {
                        throw new NullPointerException("not logged in");
                    }
                    throw new IllegalStateException("real buy bug");
                }));
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> driftEval = candidate -> {
            StringBuilder state = new StringBuilder();
            List<RecordedStep> rec = new ArrayList<>();
            for (StatefulAction<StringBuilder, SimpleCounterModel> act : candidate) {
                try {
                    act.applyToSut(state);
                    rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "ok", Map.of()));
                } catch (Throwable t) {
                    rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "err", Map.of()));
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.SUT_EXECUTION, act.name(), t.getMessage(), rec, t);
                }
            }
            return SequenceShrinker.ReplayResult.passed(rec);
        };
        SequenceShrinker.ReplayResult initialDriftFail = driftEval.evaluate(driftActions);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> driftShrunk =
                SequenceShrinker.shrink(driftActions, initialDriftFail, 50, driftEval);
        Assertions.assertEquals(2, driftShrunk.getMinimalActions().size(),
                "删除 login 会漂移为 NullPointerException，坍缩器必须保留 [login, buy_bug]");
        Assertions.assertEquals("login", driftShrunk.getMinimalActions().get(0).name());
        Assertions.assertEquals("buy_bug", driftShrunk.getMinimalActions().get(1).name());
        Assertions.assertInstanceOf(IllegalStateException.class, driftShrunk.getConfirmedFailure().getRootCause());

        // 2. P2-4: 单步失败仍须执行 Phase 1 干净重放确认与 Phase 4 参数坍缩
        AtomicInteger singleStepEvalCount = new AtomicInteger();
        StatefulAction<StringBuilder, SimpleCounterModel> shrinkableSingle = new StatefulAction<>() {
            @Override public String name() { return "BigBuy"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "BigBuy(50)"; }
            @Override public ActionOutcome applyToSut(StringBuilder sut) { return ActionOutcome.ok("50"); }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
            @Override public List<StatefulAction<StringBuilder, SimpleCounterModel>> shrinkCandidates() {
                return List.of(simpleAction("BigBuy", s -> { }));
            }
        };
        SequenceShrinker.ReplayResult singleBase = SequenceShrinker.ReplayResult.failed(
                StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "BigBuy", "boom",
                List.of(new RecordedStep(1, "BigBuy", ActionKind.BUSINESS, "BigBuy(50)", "50", Map.of())),
                new AssertionError("boom"));
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> singleShrunk = SequenceShrinker.shrink(
                List.of(shrinkableSingle), singleBase, 10, cand -> {
                    singleStepEvalCount.incrementAndGet();
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "BigBuy", "boom",
                            List.of(new RecordedStep(1, "BigBuy", ActionKind.BUSINESS, cand.get(0).describe(), "ok", Map.of())),
                            new AssertionError("boom"));
                });
        Assertions.assertTrue(singleStepEvalCount.get() >= 2, "单步失败必须执行 Phase 1 重放与 Phase 4 参数收缩");
        Assertions.assertEquals("BigBuy", singleShrunk.getMinimalActions().get(0).describe());

        // 3. P1-3 & P2-8: PlayerStatefulContext 构造失败与正常关闭必须恢复既有 DateUtil 偏移、Rnd 种子与 muted 标记
        long priorOffset = 123_456L;
        DateUtil.setTimeOffsetMillis(priorOffset);
        Rnd.setControlledRandomSeed(777_888L);
        SandboxExecutionGuard.setSandboxThreadMuted(false);
        try (PlayerStatefulContext normalCtx = new PlayerStatefulContext(
                900_000_000_681L, 0, 101L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            Assertions.assertTrue(SandboxExecutionGuard.isSandboxThreadMuted());
        }
        Assertions.assertEquals(priorOffset, DateUtil.getTimeOffsetMillis(), "close() 必须恢复调用方原有 DateUtil 偏移");
        Assertions.assertEquals(777_888L, Rnd.getControlledRandomStatus().get("seed"), "close() 必须恢复调用方原有 Rnd 种子");
        Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted());

        // 构造器在 PRODUCTION 模式下抛错时不得泄漏 DateUtil / Rnd / muted
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
        ServerContext.getInstance().setRunMode();
        Assertions.assertThrows(IllegalStateException.class, () -> new PlayerStatefulContext(
                900_000_000_682L, 0, 202L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS));
        Assertions.assertEquals(priorOffset, DateUtil.getTimeOffsetMillis(), "构造失败必须恢复 DateUtil 原偏移");
        Assertions.assertEquals(777_888L, Rnd.getControlledRandomStatus().get("seed"), "构造失败必须恢复 Rnd 原种子");
        Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted(), "构造失败必须恢复 muted 原值");

        // 4. P2-6: ensureStatefulRuntimeBootstrapped 在 PRODUCTION/PRESSURE 且属性为空时不得静默降级为 TEST
        System.clearProperty(ServerContext.SERVER_RUN_MODE);
        IllegalStateException prodBootstrapEx = Assertions.assertThrows(
                IllegalStateException.class, PlayerStatefulTestBase::ensureStatefulRuntimeBootstrapped);
        Assertions.assertTrue(prodBootstrapEx.getMessage().contains("PRODUCTION_MODE_FORBIDDEN"));
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
        ServerContext.getInstance().setRunMode();
        DateUtil.resetTimeOffset();
        Rnd.resetControlledRandom();

        // 5. P1-4: 扩展夹具模块在冷重载 initFromDbAfter / 重登 onLogin 抛出的业务异常严禁被静默吞没
        try (PlayerStatefulContext errCtx = new PlayerStatefulContext(
                900_000_000_683L, 0, 303L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            errCtx.registerExtraModule("throwing_extra", new ThrowingLifecycleExtraModule());
            RuntimeException reloadEx = Assertions.assertThrows(RuntimeException.class, errCtx::flushAndColdReload);
            Assertions.assertTrue(reloadEx.getMessage().contains("EXTRA_INIT_AFTER_BOOM"),
                    "扩展夹具 initFromDbAfter 缺陷不得被吞没，实际: " + reloadEx);
            RuntimeException reloginEx = Assertions.assertThrows(RuntimeException.class, errCtx::simulateDisconnectAndRelogin);
            Assertions.assertTrue(reloginEx.getMessage().contains("EXTRA_ON_LOGIN_BOOM"),
                    "扩展夹具 onLogin 缺陷不得被吞没，实际: " + reloginEx);
        }

        // 6. P2-7: LastProtocolCall 嵌套 Map/List/数组深拷贝防污染
        Map<String, Object> nestedMap = new LinkedHashMap<>();
        nestedMap.put("k", "v1");
        List<String> nestedList = new ArrayList<>(List.of("a"));
        int[] nestedArr = new int[] { 1, 2 };
        Map<String, Object> rawPayload = new LinkedHashMap<>();
        rawPayload.put("m", nestedMap);
        rawPayload.put("l", nestedList);
        rawPayload.put("a", nestedArr);
        PlayerStatefulContext.LastProtocolCall callSnapshot = new PlayerStatefulContext.LastProtocolCall(1001, rawPayload);
        nestedMap.put("k", "MUTATED");
        nestedList.add("MUTATED");
        nestedArr[0] = 999;
        Assertions.assertEquals("v1", ((Map<?, ?>) callSnapshot.getPayload().get("m")).get("k"));
        Assertions.assertEquals(List.of("a"), callSnapshot.getPayload().get("l"));
        Assertions.assertEquals(1, ((int[]) callSnapshot.getPayload().get("a"))[0]);

        // 7. P2-1 & P2-2 & P2-3 & P3-2 & P3-3: 引擎初始态校验归因、收尾冷重载细粒度键、全跳过触发 ZERO_STEPS_EXECUTED、VME 直抛、afterActionExecuted 隔离
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> noopReg = new StatefulActionFactory.ActionRegistry<>();
        noopReg.registerBusiness("Noop", 1.0, (rng, m) -> simpleCloseableAction("Noop", false));
        // P2-1: 初始态不匹配保留 STATE_PARITY（不误报 TRIAL_BOOTSTRAP）
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> initFailEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 2).maxShrinkAttempts(0).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(1); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 999); }
                },
                noopReg, List.of());
        StatefulPropertyAssertionError initErr = Assertions.assertThrows(StatefulPropertyAssertionError.class, initFailEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.STATE_PARITY, initErr.getReport().getFailurePhase());
        Assertions.assertEquals("STATE_PARITY:v", initErr.getReport().getFailureKey());

        // P2-2: 收尾冷重载不变量归因精确到 FINAL_COLD_RELOAD:<invId>
        boolean[] finalReloadTriggered = new boolean[] { false };
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> finalInvEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(true).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        finalReloadTriggered[0] = false;
                        return () -> { };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                    @Override public void performFinalColdReload(AutoCloseable sut, SimpleCounterModel model) {
                        finalReloadTriggered[0] = true;
                    }
                },
                noopReg,
                List.of(ShadowInvariant.of("INV-FINAL-02", "收尾冷重载专项不变量", (s, m) -> {
                    if (finalReloadTriggered[0]) {
                        Assertions.fail("broken final inv");
                    }
                })));
        StatefulPropertyAssertionError finalErr = Assertions.assertThrows(StatefulPropertyAssertionError.class, finalInvEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.FINAL_COLD_RELOAD, finalErr.getReport().getFailurePhase());
        Assertions.assertEquals("FINAL_COLD_RELOAD:INV-FINAL-02", finalErr.getReport().getFailureKey());

        // P2-3: 全部动作 skipped 必须触发 ZERO_STEPS_EXECUTED
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> skipReg = new StatefulActionFactory.ActionRegistry<>();
        skipReg.registerBusiness("AlwaysSkip", 1.0, (rng, m) -> simpleCloseableAction("AlwaysSkip", true));
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> skipEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(3, 5).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                skipReg, List.of());
        IllegalStateException zeroEffEx = Assertions.assertThrows(IllegalStateException.class, skipEngine::run);
        Assertions.assertTrue(zeroEffEx.getMessage().contains("ZERO_STEPS_EXECUTED"));

        // P3-2: VirtualMachineError 必须立即穿透不进入坍缩
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> vmeReg = new StatefulActionFactory.ActionRegistry<>();
        vmeReg.registerBusiness("ThrowVme", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "ThrowVme"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "ThrowVme"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) { throw new StackOverflowError("simulated vme"); }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> vmeEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 2).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                vmeReg, List.of());
        Assertions.assertThrows(StackOverflowError.class, vmeEngine::run);

        // P3-3: harness.afterActionExecuted 异常归类为 SUT_EXECUTION 而非 OUTCOME_MISMATCH
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> afterHookEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                    @Override public void afterActionExecuted(AutoCloseable sut, StatefulAction<AutoCloseable, SimpleCounterModel> a, ActionOutcome o) {
                        throw new IllegalStateException("after hook boom");
                    }
                },
                noopReg, List.of());
        StatefulPropertyAssertionError afterHookErr = Assertions.assertThrows(StatefulPropertyAssertionError.class, afterHookEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.SUT_EXECUTION, afterHookErr.getReport().getFailurePhase());
        Assertions.assertEquals("Noop:afterActionExecuted", afterHookErr.getReport().getFailureKey());

        // 8. P2-5: StatefulRunConfig 对非法 -Dstateful.pbt.* 参数必须 fail-fast 抛 IllegalArgumentException
        try {
            System.setProperty(StatefulRunConfig.PROP_TRIES, "0");
            Assertions.assertThrows(IllegalArgumentException.class, () -> StatefulRunConfig.builder().build());
            System.clearProperty(StatefulRunConfig.PROP_TRIES);

            System.setProperty(StatefulRunConfig.PROP_MAX_STEPS, "-3");
            Assertions.assertThrows(IllegalArgumentException.class, () -> StatefulRunConfig.builder().build());
            System.clearProperty(StatefulRunConfig.PROP_MAX_STEPS);

            System.setProperty(StatefulRunConfig.PROP_MAX_SHRINK, "-1");
            Assertions.assertThrows(IllegalArgumentException.class, () -> StatefulRunConfig.builder().build());
            System.clearProperty(StatefulRunConfig.PROP_MAX_SHRINK);

            System.setProperty(StatefulRunConfig.PROP_SEED, "not-a-number");
            IllegalArgumentException badSeedEx = Assertions.assertThrows(
                    IllegalArgumentException.class, () -> StatefulRunConfig.builder().build());
            Assertions.assertTrue(badSeedEx.getMessage().contains(StatefulRunConfig.PROP_SEED));
        } finally {
            System.clearProperty(StatefulRunConfig.PROP_TRIES);
            System.clearProperty(StatefulRunConfig.PROP_MAX_STEPS);
            System.clearProperty(StatefulRunConfig.PROP_MAX_SHRINK);
            System.clearProperty(StatefulRunConfig.PROP_SEED);
        }

        // 9. P3-1: DeterministicRng.weightedPick 大权重（1e308）归一化不溢出，均衡采样两项
        DeterministicRng bigWeightRng = new DeterministicRng(2026122707L);
        List<String> twoHeavy = List.of("A", "B");
        int countA = 0;
        int countB = 0;
        for (int i = 0; i < 400; i++) {
            String picked = bigWeightRng.weightedPick(twoHeavy, s -> 1e308);
            if ("A".equals(picked)) {
                countA++;
            } else {
                countB++;
            }
        }
        Assertions.assertTrue(countA > 120 && countB > 120,
                "权重 1e308 归一化后须均衡分布而非退化到末尾项: A=" + countA + ", B=" + countB);

        // 10. Round2 P1-01: 回放存在 SKIPPED 动作时按 lastCandidateIndex 截断，严禁按 recordedSteps.size() 切掉失败步
        List<StatefulAction<StringBuilder, SimpleCounterModel>> skipThenFail = List.of(
                simpleAction("A0_SKIP", s -> { }),
                simpleAction("A1_PREP", s -> s.append("P")),
                simpleAction("A2_FAIL", s -> {
                    if (s.indexOf("P") >= 0) {
                        throw new IllegalStateException("skip_trim_bug");
                    }
                }));
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> skipAwareEval = candidate -> {
            StringBuilder state = new StringBuilder();
            List<RecordedStep> rec = new ArrayList<>();
            for (int i = 0; i < candidate.size(); i++) {
                StatefulAction<StringBuilder, SimpleCounterModel> act = candidate.get(i);
                if ("A0_SKIP".equals(act.name())) {
                    // 模拟回放期 SKIPPED（不加入 recordedSteps）
                    continue;
                }
                try {
                    act.applyToSut(state);
                    rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "ok", Map.of()));
                } catch (Throwable t) {
                    rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "err", Map.of()));
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.SUT_EXECUTION, act.name(), t.getMessage(), rec, t, i);
                }
            }
            return SequenceShrinker.ReplayResult.passed(rec);
        };
        SequenceShrinker.ReplayResult skipInitial = skipAwareEval.evaluate(skipThenFail);
        Assertions.assertEquals(2, skipInitial.getRecordedSteps().size(), "SKIPPED 步不进 recordedSteps");
        Assertions.assertEquals(2, skipInitial.getLastCandidateIndex(), "实际失败动作位于 candidate 下标 2");
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> skipShrunk =
                SequenceShrinker.shrink(skipThenFail, skipInitial, 50, skipAwareEval);
        Assertions.assertEquals(2, skipShrunk.getMinimalActions().size(), "应坍缩至 [A1_PREP, A2_FAIL]");
        Assertions.assertEquals("A1_PREP", skipShrunk.getMinimalActions().get(0).name());
        Assertions.assertEquals("A2_FAIL", skipShrunk.getMinimalActions().get(1).name());
        Assertions.assertTrue(skipAwareEval.evaluate(skipShrunk.getMinimalActions()).isFailed(),
                "坍缩产物重放必须依然复现失败（INV-02）");

        // 11. Round2 P3-01: Phase 4 遇到 null 候选参数必须 continue 而非 break
        StatefulAction<StringBuilder, SimpleCounterModel> nullThenValidShrink = new StatefulAction<>() {
            @Override public String name() { return "NullCand"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "NullCand(99)"; }
            @Override public ActionOutcome applyToSut(StringBuilder sut) { return ActionOutcome.ok("99"); }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
            @Override public List<StatefulAction<StringBuilder, SimpleCounterModel>> shrinkCandidates() {
                List<StatefulAction<StringBuilder, SimpleCounterModel>> list = new ArrayList<>();
                list.add(null);
                list.add(simpleAction("NullCand", s -> { }));
                return list;
            }
        };
        SequenceShrinker.ReplayResult nullCandBase = SequenceShrinker.ReplayResult.failed(
                StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "NullCand", "fail",
                List.of(new RecordedStep(1, "NullCand", ActionKind.BUSINESS, "NullCand(99)", "ok", Map.of())),
                new AssertionError("fail"), 0);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> nullCandShrunk = SequenceShrinker.shrink(
                List.of(nullThenValidShrink), nullCandBase, 10, cand -> SequenceShrinker.ReplayResult.failed(
                        StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "NullCand", "fail",
                        List.of(new RecordedStep(1, "NullCand", ActionKind.BUSINESS, cand.get(0).describe(), "ok", Map.of())),
                        new AssertionError("fail"), 0));
        Assertions.assertEquals("NullCand", nullCandShrunk.getMinimalActions().get(0).describe(),
                "Phase 4 遇到 null 候选必须继续尝试后续非空简化动作");

        // 12. Round2 P2-01: 动作工厂 generate() 抛错归因 FACTORY_GENERATE:<name> 且不执行无效坍缩
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> badFactoryReg =
                new StatefulActionFactory.ActionRegistry<>();
        badFactoryReg.registerBusiness("BrokenFactory", 1.0, (rng, m) -> {
            throw new IllegalArgumentException("bad factory param");
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> badFactoryEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 3).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                badFactoryReg, List.of());
        StatefulPropertyAssertionError factoryErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, badFactoryEngine::run);
        Assertions.assertEquals("FACTORY_GENERATE:BrokenFactory", factoryErr.getReport().getFailureKey());
        Assertions.assertEquals(0, factoryErr.getReport().getShrinkEvaluations());

        // 13. Round2 P2-05: 直接构造 PlayerStatefulContext 同样拦截 RunMode.PRESSURE
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRESSURE.name());
        ServerContext.getInstance().setRunMode();
        IllegalStateException pressureCtxEx = Assertions.assertThrows(IllegalStateException.class,
                () -> new PlayerStatefulContext(900_000_000_684L, 0, 404L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS));
        Assertions.assertTrue(pressureCtxEx.getMessage().contains("PRODUCTION_MODE_FORBIDDEN"));
        System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
        ServerContext.getInstance().setRunMode();

        // 14. Round2 P2-06 & P3-02: 循环引用深拷贝不栈溢出、读侧数组克隆防篡改、ActionOutcome.response 防御性拷贝
        Map<String, Object> cyclic = new LinkedHashMap<>();
        cyclic.put("arr", new int[] { 7, 8 });
        cyclic.put("self", cyclic);
        PlayerStatefulContext.LastProtocolCall cyclicCall = new PlayerStatefulContext.LastProtocolCall(2002, cyclic);
        int[] readArr = (int[]) cyclicCall.getPayload().get("arr");
        readArr[0] = -1;
        Assertions.assertEquals(7, ((int[]) cyclicCall.getPayload().get("arr"))[0],
                "修改 LastProtocolCall.getPayload() 返回的数组不得污染内部快照");

        Map<String, Object> mutableResp = new LinkedHashMap<>();
        mutableResp.put("errorCode", 0);
        mutableResp.put("tag", "orig");
        ActionOutcome protoOut = ActionOutcome.fromProtocolResponse(mutableResp);
        mutableResp.put("tag", "tampered");
        Assertions.assertEquals("orig", protoOut.getResponse().get("tag"),
                "ActionOutcome.response 必须做防御性拷贝防外部篡改");
    }

    // ==================== TC-SPT-08: EX-04 架构守卫穿透坍缩保真与第三轮对抗审计全量加固回归 ====================

    @Test
    public void testArchitectureInvariantErrorAndRound3HardeningRegressions() throws Exception {
        // 1. P1-3 (EX-04) & Round4 P1-1: ArchitectureInvariantError 必须无条件穿透归类为 ARCH_GUARD_ERROR 且坍缩期间 invariantCode 不漂移（零死分支）
        AtomicBoolean armed = new AtomicBoolean(false);
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> archReg =
                new StatefulActionFactory.ActionRegistry<>();
        archReg.registerBusiness("Arm", 10.0, (rng, m) -> armed.get() ? null : new StatefulAction<>() {
            @Override public String name() { return "Arm"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "Arm"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                armed.set(true);
                return ActionOutcome.ok("armed");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        });
        archReg.registerBusiness("NoopArch", 1.5, (rng, m) -> simpleCloseableAction("NoopArch", false));
        // 仅在首轮 armed 后由工厂生成 TriggerArchViolation，而动作自身 canApply 恒为 true：
        // 坍缩器删除 Arm 时重放必触发 OTHER_UNRELATED_CODE，验证 matchesFailureClass 拒绝漂移并强制保留 [Arm, TriggerArchViolation]
        archReg.registerBusiness("TriggerArchViolation", 2.0, (rng, m) -> !armed.get() ? null : new StatefulAction<>() {
            @Override public String name() { return "TriggerArchViolation"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "TriggerArchViolation"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                if (!armed.get()) {
                    throw new ArchitectureInvariantError("OTHER_UNRELATED_CODE", 1L, "unarmed violation");
                }
                throw new ArchitectureInvariantError("MAILBOX_CROSS_THREAD_WRITE", 9001L, "cross thread write");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> archEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(20).stepRange(6, 10).masterSeed(2026122801L)
                        .maxShrinkAttempts(100).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        armed.set(false);
                        return () -> { };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                archReg, List.of());
        StatefulPropertyAssertionError archErr = Assertions.assertThrows(StatefulPropertyAssertionError.class, archEngine::run);
        StatefulFailureReport archReport = archErr.getReport();
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.ARCH_GUARD_ERROR, archReport.getFailurePhase(),
                "EX-04: ArchitectureInvariantError 必须归类为 ARCH_GUARD_ERROR");
        Assertions.assertInstanceOf(ArchitectureInvariantError.class, archReport.getRootCause());
        Assertions.assertEquals("MAILBOX_CROSS_THREAD_WRITE", archReport.getFailureKey(),
                "Round4 P1-1: 必须无条件命中 MAILBOX_CROSS_THREAD_WRITE，严禁落入退化分支");
        Assertions.assertEquals(2, archReport.getShrunkStepCount(),
                "EX-04: 删除 Arm 会漂移到 OTHER_UNRELATED_CODE，坍缩器必须保留 [Arm, TriggerArchViolation]");
        Assertions.assertEquals("Arm", archReport.getMinimalSteps().get(0).getActionName());
        Assertions.assertEquals("TriggerArchViolation", archReport.getMinimalSteps().get(1).getActionName());
        String formattedArchReport = archReport.formatReport();
        Assertions.assertTrue(formattedArchReport.contains("zone=") && formattedArchReport.contains("baseClockEpochMillis="),
                "Round4 P3-18: StatefulFailureReport.formatReport 必须包含生效时区与基准时钟");

        // 2. P2-1: 非 SUT_EXECUTION 阶段（如 STATE_PARITY）坍缩同样校验 rootCause.getClass()，防止 AssertionError 漂移为 NPE
        List<StatefulAction<StringBuilder, SimpleCounterModel>> parityDrift = List.of(
                simpleAction("Init", s -> s.append("I")),
                simpleAction("Noise", s -> { }),
                simpleAction("Buggy", s -> s.append("B")));
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> parityDriftEval = candidate -> {
            StringBuilder state = new StringBuilder();
            List<RecordedStep> rec = new ArrayList<>();
            for (int i = 0; i < candidate.size(); i++) {
                StatefulAction<StringBuilder, SimpleCounterModel> act = candidate.get(i);
                try {
                    act.applyToSut(state);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "ok", Map.of()));
                if ("Buggy".equals(act.name())) {
                    Throwable cause = state.indexOf("I") >= 0
                            ? new AssertionError("real state parity mismatch")
                            : new NullPointerException("missing init");
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.STATE_PARITY, "STATE_PARITY",
                            cause.getMessage(), rec, cause, i);
                }
            }
            return SequenceShrinker.ReplayResult.passed(rec);
        };
        SequenceShrinker.ReplayResult parityBase = parityDriftEval.evaluate(parityDrift);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> parityShrunk =
                SequenceShrinker.shrink(parityDrift, parityBase, 50, parityDriftEval);
        Assertions.assertEquals(2, parityShrunk.getMinimalActions().size(),
                "P2-1: STATE_PARITY 阶段不得由 AssertionError 漂移为 NullPointerException");
        Assertions.assertInstanceOf(AssertionError.class, parityShrunk.getConfirmedFailure().getRootCause());

        // 3. P2-2: sut.close() 异常不得覆盖主故障归因，且 ARCH_GUARD_ERROR 与 VirtualMachineError 必须穿透
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> failStepReg =
                new StatefulActionFactory.ActionRegistry<>();
        failStepReg.registerBusiness("MismatchStep", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "MismatchStep"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "MismatchStep"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) { return ActionOutcome.ofErrorCode(1, "err1"); }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) {
                Assertions.assertEquals(0, sutOutcome.getErrorCode(), "primary mismatch");
            }
        });
        // 3a. 主失败 OUTCOME_MISMATCH + close() 抛普通 RuntimeException -> 保留主失败并挂 suppressed
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> closeMaskEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        return () -> { throw new IllegalStateException("close_secondary_boom"); };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                failStepReg, List.of());
        StatefulPropertyAssertionError closeMaskErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, closeMaskEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, closeMaskErr.getReport().getFailurePhase(),
                "P2-2: close() 普通异常不得覆盖主故障 OUTCOME_MISMATCH");
        Assertions.assertEquals("MismatchStep", closeMaskErr.getReport().getFailureKey());
        Assertions.assertEquals(1, closeMaskErr.getReport().getRootCause().getSuppressed().length);

        // 3b. 主失败 OUTCOME_MISMATCH + close() 抛 ArchitectureInvariantError -> 升级暴露 ARCH_GUARD_ERROR
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> closeArchEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        return () -> { throw new ArchitectureInvariantError("CLOSE_GUARD_BREACH", 42L, "close leak"); };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                failStepReg, List.of());
        StatefulPropertyAssertionError closeArchErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, closeArchEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.ARCH_GUARD_ERROR, closeArchErr.getReport().getFailurePhase());
        Assertions.assertEquals("CLOSE_GUARD_BREACH", closeArchErr.getReport().getFailureKey());

        // 3c. Round4 P2-3: 所有步骤通过 + close() 抛普通异常 -> 统一归类为 SUT_CLEANUP 且支持正常路径坍缩
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> okStepReg =
                new StatefulActionFactory.ActionRegistry<>();
        okStepReg.registerBusiness("OkStep", 1.0, (rng, m) -> simpleCloseableAction("OkStep", false));
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> closeOnlyEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(4, 4).maxShrinkAttempts(50)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        return () -> { throw new IllegalStateException("cleanup_failed"); };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                okStepReg, List.of());
        StatefulPropertyAssertionError closeOnlyErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, closeOnlyEngine::run);
        Assertions.assertEquals("SUT_CLEANUP", closeOnlyErr.getReport().getFailureKey());
        Assertions.assertEquals(1, closeOnlyErr.getReport().getShrunkStepCount(),
                "Round4 P2-3: 主试验与重放统一使用 SUT_CLEANUP 键名，清理失败须可正常坍缩至 1 步");

        // 4. P1-2 & Round5 P2-5: PlayerStatefulTestBase 须带 @Isolated 注解，且跨线程 PlayerStatefulContext 确定性阻塞串行（不依赖 sleep 竞态）
        Assertions.assertTrue(PlayerStatefulTestBase.class.isAnnotationPresent(Isolated.class),
                "P1-2: PlayerStatefulTestBase 必须标注 @Isolated 防止并行测试污染全局时钟/随机流");
        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch t2Started = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicInteger activeContexts = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<Thread> t2ThreadRef = new java.util.concurrent.atomic.AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> t1 = pool.submit(() -> {
                try (PlayerStatefulContext c1 = new PlayerStatefulContext(
                        900_000_000_691L, 0, 111L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
                    int nowActive = activeContexts.incrementAndGet();
                    maxConcurrent.accumulateAndGet(nowActive, Math::max);
                    holderEntered.countDown();
                    try {
                        releaseHolder.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        activeContexts.decrementAndGet();
                    }
                }
            });
            Assertions.assertTrue(holderEntered.await(5, TimeUnit.SECONDS));
            Future<?> t2 = pool.submit(() -> {
                t2ThreadRef.set(Thread.currentThread());
                t2Started.countDown();
                try (PlayerStatefulContext c2 = new PlayerStatefulContext(
                        900_000_000_692L, 0, 222L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
                    int nowActive = activeContexts.incrementAndGet();
                    maxConcurrent.accumulateAndGet(nowActive, Math::max);
                    activeContexts.decrementAndGet();
                }
            });
            Assertions.assertTrue(t2Started.await(5, TimeUnit.SECONDS));
            // 确定性轮询等待 t2 真正在 GLOBAL_STATE_LOCK 上阻塞（WAITING/BLOCKED）后再放行 t1
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean observedWaiting = false;
            while (System.nanoTime() < waitDeadline) {
                Thread.State st = t2ThreadRef.get().getState();
                if (st == Thread.State.WAITING || st == Thread.State.BLOCKED) {
                    observedWaiting = true;
                    break;
                }
                Thread.onSpinWait();
            }
            Assertions.assertTrue(observedWaiting, "Round5 P2-5: t2 必须在 GLOBAL_STATE_LOCK 上确定性阻塞等待 t1 释放");
            Assertions.assertEquals(1, activeContexts.get(), "t2 阻塞期间只允许 1 个活跃上下文");
            releaseHolder.countDown();
            t1.get(10, TimeUnit.SECONDS);
            t2.get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(1, maxConcurrent.get(),
                    "P1-2: GLOBAL_STATE_LOCK 必须保证跨线程 PlayerStatefulContext 最大并发度严格为 1");
        } finally {
            pool.shutdownNow();
        }

        // 5. P2-3 & P2-6 & P2-9: 邮箱快速路径清除外层 ExemptionReason、invokeProto 失败不改写 seq、withEvent=true 跨日与重登异常复位 islogining
        try (PlayerStatefulContext ctx = new PlayerStatefulContext(
                900_000_000_693L, 0, 333L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            // 5a. P2-3: 在同实体 + INIT_AND_LOAD 豁免内调用 runInMailbox/callInMailbox，必须清除外层豁免
            MailboxExecutionScope.runWithEntity(ctx.getPlayerId(), () ->
                    MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
                        Assertions.assertEquals(ExemptionReason.INIT_AND_LOAD, MailboxExecutionScope.currentExemption());
                        ctx.runInMailbox(p -> Assertions.assertNull(MailboxExecutionScope.currentExemption(),
                                "P2-3: runInMailbox 同实体快速路径必须清除外层 ExemptionReason"));
                        ExemptionReason insideCall = ctx.callInMailbox(p -> MailboxExecutionScope.currentExemption());
                        Assertions.assertNull(insideCall,
                                "P2-3: callInMailbox 同实体快速路径必须清除外层 ExemptionReason");
                    }));

            // 5b. P2-6: invokeProto 抛异常时不得更新 lastProtocolCall 或 protocolInvokeSeq
            long seqBefore = ctx.getProtocolInvokeSeq();
            Assertions.assertThrows(IllegalStateException.class, () -> ctx.invokeProtoWithDispatcher(
                    15000003, Map.of("shopId", 1), copy -> {
                        throw new IllegalStateException("simulated_dispatch_boom");
                    }));
            Assertions.assertEquals(seqBefore, ctx.getProtocolInvokeSeq(),
                    "P2-6: invokeProto 派发失败不得递增 protocolInvokeSeq");
            Assertions.assertFalse(ctx.hasLastProtocolCall(),
                    "P2-6: invokeProto 派发失败不得写入 lastProtocolCall");
            ActionOutcome okDispatched = ctx.invokeProtoWithDispatcher(
                    15000003, Map.of("shopId", 1), copy -> Map.of("errorCode", 0));
            Assertions.assertEquals(0, okDispatched.getErrorCode());
            Assertions.assertEquals(seqBefore + 1L, ctx.getProtocolInvokeSeq());
            Assertions.assertTrue(ctx.hasLastProtocolCall());

            // 5c. P2-9: advanceAcrossMidnight(true) 与 advanceAcrossDay5(true) 主动派发事件路径
            int dayBefore = ctx.callInMailbox(p -> p.getData().getRefreshDay());
            PlayerStatefulContext.ClockAdvanceResult midEv = ctx.advanceAcrossMidnight(true);
            Assertions.assertTrue(midEv.isRefreshEventFired());
            int dayAfter = ctx.callInMailbox(p -> p.getData().getRefreshDay());
            Assertions.assertEquals(midEv.getNewNaturalDay(), dayAfter);
            Assertions.assertNotEquals(dayBefore, dayAfter);

            int fiveBefore = ctx.callInMailbox(p -> p.getData().getRefreshFiveDay());
            PlayerStatefulContext.ClockAdvanceResult day5Ev = ctx.advanceAcrossDay5(true);
            Assertions.assertTrue(day5Ev.isRefreshEventFired());
            int fiveAfter = ctx.callInMailbox(p -> p.getData().getRefreshFiveDay());
            Assertions.assertNotEquals(fiveBefore, fiveAfter);

            // 5d. P2-9: simulateDisconnectAndRelogin 抛异常时 finally 必须复位 islogining=false
            ctx.registerExtraModule("relogin_fail_extra", new ThrowingLifecycleExtraModule());
            Assertions.assertThrows(RuntimeException.class, ctx::simulateDisconnectAndRelogin);
            Assertions.assertFalse(ctx.getPlayer().isIslogining(),
                    "P2-9: simulateDisconnectAndRelogin 异常后 islogining 必须复位 false");
        }

        // 6. P2-5: 既有 Rnd SEQUENCE 模式下构造 PlayerStatefulContext 必须显式 fail-fast 且不破坏原 SEQUENCE
        try {
            Rnd.setControlledRandomSequence(List.of(42, 99), null, 7L);
            IllegalStateException seqEx = Assertions.assertThrows(IllegalStateException.class,
                    () -> new PlayerStatefulContext(900_000_000_694L, 0, 444L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS));
            Assertions.assertTrue(seqEx.getMessage().contains("UNSUPPORTED_PRIOR_RND_MODE"));
            Assertions.assertEquals("SEQUENCE", Rnd.getControlledRandomStatus().get("mode"),
                    "P2-5: fail-fast 拒绝后不得篡改调用方原有 Rnd SEQUENCE 模式");
            Assertions.assertEquals(2, Rnd.getControlledRandomStatus().get("remainingInts"));
        } finally {
            Rnd.resetControlledRandom();
        }

        // 7. P3-1: 单种子重放模式下允许 tries=0（tries 被单种子模式强制覆写为 1）
        try {
            System.setProperty(StatefulRunConfig.PROP_SEED, "123456789");
            System.setProperty(StatefulRunConfig.PROP_TRIES, "0");
            StatefulRunConfig singleSeedCfg = StatefulRunConfig.builder().build();
            Assertions.assertEquals(1, singleSeedCfg.getTries());
            Assertions.assertEquals(123456789L, singleSeedCfg.getExplicitTrialSeed());
        } finally {
            System.clearProperty(StatefulRunConfig.PROP_SEED);
            System.clearProperty(StatefulRunConfig.PROP_TRIES);
        }

        // 8. P3-6: 示例与缺陷模块大数 count 不得 int 相加回绕突破限购上限
        try (PlayerStatefulContext overflowCtx = new PlayerStatefulContext(
                900_000_000_695L, 0, 555L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            SampleStatefulGiftModule mod = overflowCtx.registerExtraModule("overflow_gift", new SampleStatefulGiftModule());
            overflowCtx.runInMailbox(p -> {
                mod.configure(overflowCtx.currentVirtualTimeMillis() + DateUtil.DAY_MILLIS);
                PlayerHelper.addResources(p, Asset.diamond.ID, 10_000, OpType.GM);
                Assertions.assertEquals(0, mod.buyGift(p, 1, 100, 500, 3));
                Assertions.assertEquals(ErrorMsgEnum.times_limit.getId(),
                        mod.buyGift(p, Integer.MAX_VALUE, 100, 500, 3),
                        "P3-6: dailyBoughtCount + Integer.MAX_VALUE 不得 int 回绕为负而绕过限购");
            });
        }

        // 9. P2-9: replayCandidate 全 SKIPPED（0 有效步）时必须跳过 performFinalColdReload
        AtomicInteger replayFinalReloadCount = new AtomicInteger();
        AtomicBoolean failOnFirstRun = new AtomicBoolean(true);
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> skipReplayReg =
                new StatefulActionFactory.ActionRegistry<>();
        skipReplayReg.registerBusiness("MaybeSkip", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "MaybeSkip"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "MaybeSkip"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                return failOnFirstRun.get() ? ActionOutcome.ok("first") : ActionOutcome.skipped("replay_skipped");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> skipReplayEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(5)
                        .verifyFinalColdReload(true).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                    @Override public void performFinalColdReload(AutoCloseable sut, SimpleCounterModel model) {
                        if (failOnFirstRun.compareAndSet(true, false)) {
                            throw new IllegalStateException("initial_final_reload_boom");
                        }
                        replayFinalReloadCount.incrementAndGet();
                    }
                },
                skipReplayReg, List.of());
        Assertions.assertThrows(StatefulPropertyAssertionError.class, skipReplayEngine::run);
        Assertions.assertEquals(0, replayFinalReloadCount.get(),
                "P2-9: replayCandidate 有效步数为 0 时必须跳过收尾 performFinalColdReload");

        // 10. Round4 P1-2 & Round5 P2-9.4: SampleStatefulGiftModule 与 BuggyStatefulGiftModule 发奖乘法溢出须在扣钻前抛错，严禁破坏原子性
        try (PlayerStatefulContext atomicCtx = new PlayerStatefulContext(
                900_000_000_696L, 0, 666L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            SampleStatefulGiftModule cleanMod = atomicCtx.registerExtraModule("atomic_gift", new SampleStatefulGiftModule());
            BuggyStatefulGiftModule buggyMod = atomicCtx.registerExtraModule("atomic_buggy_gift", new BuggyStatefulGiftModule());
            atomicCtx.runInMailbox(p -> {
                long endMs = atomicCtx.currentVirtualTimeMillis() + DateUtil.DAY_MILLIS;
                cleanMod.configure(endMs);
                buggyMod.configureWithBug(endMs, BuggyStatefulGiftModule.BugMode.REPLAY_DOUBLE_CLAIM);
                long beforeDiamonds = p.getCurrencyModule().getCount(Asset.diamond.ID);
                if (beforeDiamonds < 1_000L) {
                    PlayerHelper.addResources(p, Asset.diamond.ID, 1_000, OpType.GM);
                    beforeDiamonds = p.getCurrencyModule().getCount(Asset.diamond.ID);
                }
                final long expectedDiamonds = beforeDiamonds;
                Assertions.assertThrows(ArithmeticException.class,
                        () -> cleanMod.buyGift(p, 2, 100, Integer.MAX_VALUE, 5));
                Assertions.assertEquals(expectedDiamonds, p.getCurrencyModule().getCount(Asset.diamond.ID),
                        "Round4 P1-2: SampleStatefulGiftModule 发奖乘法溢出时不得已扣除玩家钻石");
                Assertions.assertEquals(0, cleanMod.getDailyBoughtCount());

                Assertions.assertThrows(ArithmeticException.class,
                        () -> buggyMod.buyGift(p, 2, 100, Integer.MAX_VALUE, 5));
                Assertions.assertEquals(expectedDiamonds, p.getCurrencyModule().getCount(Asset.diamond.ID),
                        "Round5 P2-9.4: BuggyStatefulGiftModule 发奖乘法溢出时同样不得扣除玩家钻石");
                Assertions.assertEquals(0, buggyMod.getDailyBoughtCount());
            });
        }

        // 11. Round4 P2-4: SequenceShrinker Stage 2/3 候选下标去重与 granularity==2 跳过补集，杜绝重复评估
        List<StatefulAction<StringBuilder, SimpleCounterModel>> dedupSeq = List.of(
                simpleAction("A", s -> s.append("A")),
                simpleAction("X", s -> { }),
                simpleAction("B", s -> s.append("B")),
                simpleAction("Y", s -> { }));
        java.util.Set<List<String>> seenCandidates = new java.util.HashSet<>();
        AtomicInteger duplicateEvals = new AtomicInteger();
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> dedupEval = candidate -> {
            List<String> names = candidate.stream().map(StatefulAction::name).toList();
            if (!seenCandidates.add(names)) {
                duplicateEvals.incrementAndGet();
            }
            StringBuilder st = new StringBuilder();
            List<RecordedStep> rec = new ArrayList<>();
            for (int i = 0; i < candidate.size(); i++) {
                StatefulAction<StringBuilder, SimpleCounterModel> act = candidate.get(i);
                try {
                    act.applyToSut(st);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                rec.add(new RecordedStep(rec.size() + 1, act.name(), act.kind(), act.describe(), "ok", Map.of()));
                if (st.indexOf("A") >= 0 && st.indexOf("B") >= 0) {
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "AB_BUG", "ab", rec,
                            new AssertionError("ab"), i);
                }
            }
            return SequenceShrinker.ReplayResult.passed(rec);
        };
        SequenceShrinker.ReplayResult dedupInit = dedupEval.evaluate(dedupSeq);
        seenCandidates.clear();
        duplicateEvals.set(0);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> dedupRes =
                SequenceShrinker.shrink(dedupSeq, dedupInit, 50, dedupEval);
        Assertions.assertEquals(List.of("A", "B"),
                dedupRes.getMinimalActions().stream().map(StatefulAction::name).toList());
        Assertions.assertEquals(0, duplicateEvals.get(),
                "Round4 P2-4: SequenceShrinker Stage 1~3 必须零重复评估候选序列");

        // 12. Round4 P2-5 & P3-15 & Round5 P2-1/P2-9.5: STATE_PARITY 深度比对数组/类型、自引用快照环保护与坍缩防跨字段漂移
        StatefulActionFactory.ActionRegistry<AutoCloseable, ShadowModel> arrReg =
                new StatefulActionFactory.ActionRegistry<>();
        arrReg.registerBusiness("ArrStep", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "ArrStep"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "ArrStep"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) { return ActionOutcome.ok("ok"); }
            @Override public void applyToModelAndVerifyOutcome(ShadowModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, ShadowModel> arrPassEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).verifyFinalColdReload(false)
                        .honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> Map.of("arr", new int[] { 1, 2 }, "k", "ok");
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        return Map.of("arr", new int[] { 1, 2 }, "k", "ok");
                    }
                },
                arrReg, List.of());
        Assertions.assertEquals(1, arrPassEngine.run().getTrialsExecuted(),
                "Round4 P3-15: Map 内同内容数组必须深度等价通过而非按引用误报");

        // 12b. 不同原始数组元素类型（int[] vs long[]）必须报 STATE_PARITY:arr
        StatefulPropertyEngine<AutoCloseable, ShadowModel> arrTypeDiffEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> Map.of("arr", new int[] { 1, 2 }, "gold", 10);
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        return Map.of("arr", new long[] { 1L, 2L }, "gold", 10);
                    }
                },
                arrReg, List.of());
        StatefulPropertyAssertionError arrDiffErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, arrTypeDiffEngine::run);
        Assertions.assertEquals("STATE_PARITY:arr", arrDiffErr.getReport().getFailureKey(),
                "Round5 P2-9.5: int[] vs long[] 必须精确识别为 STATE_PARITY:arr");

        // 12c. Round5 P2-1: 自引用循环快照不得触发 StackOverflowError，必须正常产出 StatefulFailureReport 与 <cycle>
        StatefulPropertyEngine<AutoCloseable, ShadowModel> cyclicSnapEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("x", 1);
                            m.put("self", m);
                            return m;
                        };
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("x", 2);
                        m.put("self", m);
                        return m;
                    }
                },
                arrReg, List.of());
        StatefulPropertyAssertionError cyclicSnapErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, cyclicSnapEngine::run);
        Assertions.assertEquals("STATE_PARITY:self,x", cyclicSnapErr.getReport().getFailureKey());
        Assertions.assertTrue(cyclicSnapErr.getReport().getFailureMessage().contains("<cycle>"),
                "Round5 P2-1: 自引用快照失败报告必须输出 <cycle> 且不抛 StackOverflowError");

        // 12d. Round5 P2-9.5: 坍缩期间禁止从 STATE_PARITY:gold 漂移到 STATE_PARITY:exp
        AtomicBoolean goldModeArmed = new AtomicBoolean(false);
        AtomicBoolean triggerParity = new AtomicBoolean(false);
        StatefulActionFactory.ActionRegistry<AutoCloseable, ShadowModel> parityFieldReg =
                new StatefulActionFactory.ActionRegistry<>();
        parityFieldReg.registerBusiness("ArmGold", 10.0, (rng, m) -> goldModeArmed.get() ? null : new StatefulAction<>() {
            @Override public String name() { return "ArmGold"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "ArmGold"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                goldModeArmed.set(true);
                return ActionOutcome.ok("arm");
            }
            @Override public void applyToModelAndVerifyOutcome(ShadowModel model, ActionOutcome sutOutcome) { }
        });
        parityFieldReg.registerBusiness("TriggerParity", 3.0, (rng, m) -> !goldModeArmed.get() ? null : new StatefulAction<>() {
            @Override public String name() { return "TriggerParity"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "TriggerParity"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                triggerParity.set(true);
                return ActionOutcome.ok("trig");
            }
            @Override public void applyToModelAndVerifyOutcome(ShadowModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, ShadowModel> parityFieldEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(10).stepRange(4, 6).masterSeed(2026122905L)
                        .maxShrinkAttempts(50).verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        goldModeArmed.set(false);
                        triggerParity.set(false);
                        return () -> { };
                    }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> Map.of("gold", 100, "exp", 50);
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        if (!triggerParity.get()) {
                            return Map.of("gold", 100, "exp", 50);
                        }
                        return goldModeArmed.get()
                                ? Map.of("gold", 999, "exp", 50)
                                : Map.of("gold", 100, "exp", 888);
                    }
                },
                parityFieldReg, List.of());
        StatefulPropertyAssertionError parityFieldErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, parityFieldEngine::run);
        Assertions.assertEquals("STATE_PARITY:gold", parityFieldErr.getReport().getFailureKey());
        Assertions.assertEquals(2, parityFieldErr.getReport().getShrunkStepCount(),
                "Round5 P2-9.5: 删除 ArmGold 会漂移到 STATE_PARITY:exp，坍缩器必须保留 [ArmGold, TriggerParity]");

        // 13. Round4 P2-9 & Round5 P2-2/P3-7/P3-8: isThrownFromStrictModule 支持 suppressed、strictModuleClasses 嵌套类/子类，且禁止同线程同 playerId 嵌套
        try (PlayerStatefulContext strictCtx = new PlayerStatefulContext(
                900_000_000_697L, 0, 777L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            strictCtx.registerStrictHelperClass(StrictHelperProbe.class);
            strictCtx.registerStrictTargetModule(SampleStatefulGiftModule.class);

            Throwable fromNestedHelper = StrictHelperProbe.NestedEmitter.makeThrowable();
            Assertions.assertTrue(strictCtx.isThrownFromStrictModule(fromNestedHelper),
                    "Round4 P2-9: 伴生 Helper 的嵌套类异常必须被识别并透传");

            // Round5 P2-2: 挂在 getSuppressed() 链中的严格类异常必须被识别
            RuntimeException outerWrapper = new RuntimeException("outer_non_strict");
            outerWrapper.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement("java.lang.Object", "wait", "Object.java", 1)
            });
            outerWrapper.addSuppressed(fromNestedHelper);
            Assertions.assertTrue(strictCtx.isThrownFromStrictModule(outerWrapper),
                    "Round5 P2-2: 挂在 suppressed 上的严格类异常必须被 ArrayDeque 遍历识别");

            // Round5 P3-7/P3-8: strictModuleClasses 匹配子类（BuggyStatefulGiftModule extends SampleStatefulGiftModule）与嵌套类
            RuntimeException fromSubclass = new RuntimeException("sub_boom");
            fromSubclass.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement(BuggyStatefulGiftModule.class.getName(), "buyGift", "BuggyStatefulGiftModule.java", 50)
            });
            Assertions.assertTrue(strictCtx.isThrownFromStrictModule(fromSubclass),
                    "Round5 P3-7: 注册基类模块时子类栈帧同样必须识别为严格模块异常");
            RuntimeException fromStrictModuleNested = new RuntimeException("nested_mod_boom");
            fromStrictModuleNested.setStackTrace(new StackTraceElement[] {
                    new StackTraceElement(SampleStatefulGiftModule.class.getName() + "$1", "run", "SampleStatefulGiftModule.java", 10)
            });
            Assertions.assertTrue(strictCtx.isThrownFromStrictModule(fromStrictModuleNested),
                    "Round5 P3-8: strictModuleClasses 的嵌套类栈帧必须识别为严格模块异常");

            // Round5 P3-7: 同线程对相同 playerId 嵌套构造 PlayerStatefulContext 必须 fail-fast 防自毁外层玩家
            IllegalStateException nestedSameIdEx = Assertions.assertThrows(IllegalStateException.class,
                    () -> new PlayerStatefulContext(900_000_000_697L, 0, 778L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS));
            Assertions.assertTrue(nestedSameIdEx.getMessage().contains("NESTED_SAME_PLAYER_ID_FORBIDDEN"));
            Assertions.assertNotNull(PlayerManager.getInstance().getPlayer(900_000_000_697L),
                    "同线程同 ID 嵌套 fail-fast 后外层活跃沙盒玩家必须完好无损");
        }

        // 14. Round4 P3-13 & Round5 P2-9.2/P3-2: Stage 4 重复候选去重、持续收敛至 Param(1)，且缩短后触发 postImproved 二次逆向单删
        StatefulAction<StringBuilder, SimpleCounterModel> paramAct5 = new ParamShrinkAction(5);
        StatefulAction<StringBuilder, SimpleCounterModel> paramAct2 = new ParamShrinkAction(2);
        StatefulAction<StringBuilder, SimpleCounterModel> paramAct1 = new ParamShrinkAction(1);
        StatefulAction<StringBuilder, SimpleCounterModel> paramRoot = new ParamShrinkAction(10) {
            @Override public List<StatefulAction<StringBuilder, SimpleCounterModel>> shrinkCandidates() {
                // 故意包含自环与重复候选 [this, 5, 2, 5, 2, 1] 检验 Stage 4 去重
                return List.of(this, paramAct5, paramAct2, paramAct5, paramAct2, paramAct1);
            }
        };
        List<StatefulAction<StringBuilder, SimpleCounterModel>> stage4Multi = List.of(
                simpleAction("PrepOnlyFor10", s -> s.append("P")),
                paramRoot,
                simpleAction("Trailing", s -> s.append("T")));
        java.util.Set<List<String>> stage4Seen = new java.util.HashSet<>();
        AtomicInteger stage4Dupes = new AtomicInteger();
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> stage4Eval = cand -> {
            List<String> key = cand.stream().map(StatefulAction::describe).toList();
            if (!stage4Seen.add(key)) {
                stage4Dupes.incrementAndGet();
            }
            boolean hasPrep = cand.stream().anyMatch(a -> "PrepOnlyFor10".equals(a.name()));
            for (int i = 0; i < cand.size(); i++) {
                String desc = cand.get(i).describe();
                if ("Param(10)".equals(desc) && hasPrep && i + 1 < cand.size()) {
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "Param", "fail",
                            List.of(new RecordedStep(1, "Param", ActionKind.BUSINESS, desc, "ok", Map.of())),
                            new AssertionError("fail"), cand.size() - 1);
                }
                if ("Param(5)".equals(desc) || "Param(2)".equals(desc) || "Param(1)".equals(desc)) {
                    // 参数简化后不再需要 PrepOnlyFor10 与 Trailing，在位置 i 直接触发失败（触发缩短 + postImproved 删掉 PrepOnlyFor10）
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "Param", "fail",
                            List.of(new RecordedStep(1, "Param", ActionKind.BUSINESS, desc, "ok", Map.of())),
                            new AssertionError("fail"), i);
                }
            }
            return SequenceShrinker.ReplayResult.passed(List.of());
        };
        SequenceShrinker.ReplayResult stage4Init = stage4Eval.evaluate(stage4Multi);
        stage4Seen.clear();
        stage4Dupes.set(0);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> paramShrunk =
                SequenceShrinker.shrink(stage4Multi, stage4Init, 40, stage4Eval);
        Assertions.assertEquals(List.of("Param(1)"),
                paramShrunk.getMinimalActions().stream().map(StatefulAction::describe).toList(),
                "Round5 P2-9.2: Stage 4 缩短后 postImproved 必须删掉冗余的 PrepOnlyFor10，最终仅剩 [Param(1)]");
        Assertions.assertEquals(0, stage4Dupes.get(),
                "Round5 P3-2: Stage 4 与 postImproved 必须零重复评估候选序列");

        // 15. Round4 P3-17 & Round5 P3-3/P3-8: weightedPick 单遍提取与全类非法权重 fail-fast、nextChance(NaN) fail-fast
        DeterministicRng pickRng = new DeterministicRng(2026122817L);
        AtomicInteger extractorCalls = new AtomicInteger();
        pickRng.weightedPick(List.of("X", "Y", "Z"), item -> {
            extractorCalls.incrementAndGet();
            return 1.0;
        });
        Assertions.assertEquals(3, extractorCalls.get(),
                "Round4 P3-17: weightedPick 对每个元素只能调用一次 weightExtractor");
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.weightedPick(List.of("A", "B"), s -> "A".equals(s) ? Double.NaN : 1.0));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.weightedPick(List.of("A", "B"), s -> "A".equals(s) ? Double.POSITIVE_INFINITY : 1.0));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.weightedPick(List.of("A", "B"), s -> "A".equals(s) ? Double.NEGATIVE_INFINITY : 1.0));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.weightedPick(List.of("A", "B"), s -> -1.0));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.weightedPick(List.of("A", "B"), s -> 0.0));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> pickRng.nextChance(Double.NaN),
                "Round5 P3-3: DeterministicRng.nextChance(Double.NaN) 必须 fail-fast");

        // 16. Round5 P1-1 & P2-9.1: 独立表模块（BattleModule）经 CBOR 冷重载后仍须执行 initFromDbAfter() 恢复 transient player 引用
        try (PlayerStatefulContext standaloneCtx = new PlayerStatefulContext(
                900_000_000_698L, 0, 888L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            standaloneCtx.runInMailbox(p -> {
                cn.game.games.net.game.module.battle.BattleModule bm = p.getModule(cn.game.games.net.game.module.battle.BattleModule.class);
                Assertions.assertNotNull(bm);
                Assertions.assertTrue(bm.alwaysStoreDataInStandaloneTable(), "BattleModule 须为独立表模块");
                bm.handleEvent(new cn.game.games.core.event.PlayerEvent(
                        cn.game.games.core.event.EventTypeEnum.PLAYER_CREATE));
            });
            Player reloaded = standaloneCtx.flushAndColdReload();
            standaloneCtx.runInMailbox(p -> {
                cn.game.games.net.game.module.battle.BattleModule bm = p.getModule(cn.game.games.net.game.module.battle.BattleModule.class);
                cn.game.games.net.game.module.battle.IBattleHandler handler =
                        bm.getBattle(cn.game.protocol.manual.DungeonTypeEnum.BattleChapter.getId());
                Assertions.assertNotNull(handler, "冷重载后 BattleChapter 战斗处理器须存在");
                try {
                    java.lang.reflect.Field pf = cn.game.games.net.game.module.battle.IBattleHandler.class.getDeclaredField("player");
                    pf.setAccessible(true);
                    Assertions.assertSame(reloaded, pf.get(handler),
                            "Round5 P1-1: CBOR 冷重载后必须执行 BattleModule.initFromDbAfter() 将 IBattleHandler.player 恢复为新 Player 实例");
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError("检查 IBattleHandler.player 失败", e);
                }
            });
        }

        // 17. Round5 P2-9.3: replayCandidate 必须执行循环前初始基线核验（与 runSingleTrial 对称）
        AtomicInteger baselineCheckCount = new AtomicInteger();
        AtomicBoolean failInitialOnReplayOnly = new AtomicBoolean(false);
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> replayBaselineReg =
                new StatefulActionFactory.ActionRegistry<>();
        replayBaselineReg.registerBusiness("StepThenFail", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "StepThenFail"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "StepThenFail"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                failInitialOnReplayOnly.set(true);
                return ActionOutcome.ofErrorCode(9, "fail");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) {
                Assertions.assertEquals(0, sutOutcome.getErrorCode());
            }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> replayBaselineEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(5)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        baselineCheckCount.incrementAndGet();
                        return Map.of("v", failInitialOnReplayOnly.get() ? 999 : 0);
                    }
                },
                replayBaselineReg, List.of());
        Assertions.assertThrows(StatefulPropertyAssertionError.class, replayBaselineEngine::run);
        Assertions.assertTrue(baselineCheckCount.get() >= 2,
                "Round5 P2-9.3: replayCandidate 必须在步骤循环前执行初始基线 extractSutState 核验，实际调用次数=" + baselineCheckCount.get());

        // 18. Round5 P2-9.6: 坍缩结果中含 SKIPPED 步骤时 shrunkStepCount 必须严格等于 minimalSteps.size()
        AtomicBoolean inShrinkReplay = new AtomicBoolean(false);
        AtomicInteger stepExecCounter = new AtomicInteger(0);
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> skipCountReg =
                new StatefulActionFactory.ActionRegistry<>();
        skipCountReg.registerBusiness("SkipOnReplay", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "SkipOnReplay"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "SkipOnReplay"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                int c = stepExecCounter.incrementAndGet();
                if (inShrinkReplay.get() && c == 1) {
                    return ActionOutcome.skipped("skipped_on_replay");
                }
                return ActionOutcome.ok("ok");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) {
                if (stepExecCounter.get() >= 2) {
                    inShrinkReplay.set(true);
                    Assertions.fail("boom_step2");
                }
            }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> skipCountEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(2, 2).maxShrinkAttempts(1)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) {
                        stepExecCounter.set(0);
                        return () -> { };
                    }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                skipCountReg, List.of());
        StatefulPropertyAssertionError skipCountErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, skipCountEngine::run);
        Assertions.assertEquals(skipCountErr.getReport().getMinimalSteps().size(), skipCountErr.getReport().getShrunkStepCount(),
                "Round5 P2-9.6: 含 SKIPPED 步时 shrunkStepCount 必须与 minimalSteps.size() 严格一致");

        // 19. Round6 S3-02: deepValuesEqual 在深度 24 二元菱形共享节点 DAG 上须经记忆化在线性时间内完成（严禁 O(2^d) 爆炸）
        List<Object> dagA = List.of("leaf");
        List<Object> dagB = List.of("leaf");
        for (int d = 0; d < 24; d++) {
            dagA = List.of(dagA, dagA);
            dagB = List.of(dagB, dagB);
        }
        final Object finalDagA = dagA;
        final Object finalDagB = dagB;
        StatefulPropertyEngine<AutoCloseable, ShadowModel> dagEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).verifyFinalColdReload(false)
                        .honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> Map.of("dag", finalDagA);
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        return Map.of("dag", finalDagB);
                    }
                },
                arrReg, List.of());
        long dagStartMs = System.nanoTime() / 1_000_000L;
        Assertions.assertEquals(1, dagEngine.run().getTrialsExecuted());
        long dagElapsedMs = (System.nanoTime() / 1_000_000L) - dagStartMs;
        Assertions.assertTrue(dagElapsedMs < 1500L,
                "Round6 S3-02: 深度 24 菱形 DAG 状态比对必须记忆化线性完成，实际耗时=" + dagElapsedMs + "ms");

        // 20. Round6 S3-03 & S3-05 & S3-13: Set 内 2-环与 Map 2-环键格式化不抛 StackOverflowError；null-hostile Map 不抛 NPE；null 与 "<null>" 差异键不碰撞
        Map<Object, Object> cycA1 = new java.util.IdentityHashMap<>();
        Map<Object, Object> cycA2 = new java.util.IdentityHashMap<>();
        cycA1.put("next", cycA2);
        cycA2.put("next", cycA1);
        Map<Object, Object> cycKeyMap = new java.util.IdentityHashMap<>();
        cycKeyMap.put(cycA1, 1);
        java.util.Set<Object> cycSet = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        cycSet.add(cycA1);
        StatefulPropertyEngine<AutoCloseable, ShadowModel> cycleFormatEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) {
                        return () -> Map.of("set2Cycle", cycSet, "key2Cycle", cycKeyMap, "diff", 1);
                    }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) {
                        return Map.of("set2Cycle", cycSet, "key2Cycle", cycKeyMap, "diff", 2);
                    }
                },
                arrReg, List.of());
        StatefulPropertyAssertionError cycFormatErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, cycleFormatEngine::run);
        Assertions.assertEquals("STATE_PARITY:diff", cycFormatErr.getReport().getFailureKey());
        Assertions.assertTrue(cycFormatErr.getReport().getFailureMessage().contains("<cycle>"),
                "Round6 S3-03: Set/Map键 2-环格式化必须安全输出 <cycle> 且不抛 StackOverflowError");

        Map<String, Object> hashWithNullKey = new java.util.HashMap<>();
        hashWithNullKey.put(null, 1);
        hashWithNullKey.put("a", 1);
        StatefulPropertyEngine<AutoCloseable, ShadowModel> nullHostileEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) { return () -> hashWithNullKey; }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("a", 1); }
                },
                arrReg, List.of());
        StatefulPropertyAssertionError nullKeyErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, nullHostileEngine::run);
        Assertions.assertEquals("STATE_PARITY:<null>", nullKeyErr.getReport().getFailureKey(),
                "Round6 S3-05: 对比含 null 键 HashMap 与 null-hostile Map.of 时必须精确输出 STATE_PARITY:<null>");

        StatefulPropertyEngine<AutoCloseable, ShadowModel> literalNullKeyEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public ShadowModel createInitialModel(AutoCloseable sut) { return () -> Map.of("<null>", 1); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("<null>", 2); }
                },
                arrReg, List.of());
        StatefulPropertyAssertionError literalNullKeyErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, literalNullKeyEngine::run);
        Assertions.assertNotEquals(nullKeyErr.getReport().getFailureKey(), literalNullKeyErr.getReport().getFailureKey(),
                "Round6 S3-13: null 键与字面量 \"<null>\" 键的 diff key 不得碰撞");

        // 21. Round6 S3-04: ActionOutcome.extractErrorCode 拒绝 NaN / 小数 / 溢出 Long 静默截断为 0
        Assertions.assertEquals(-1, ActionOutcome.extractErrorCode(Map.of("errorCode", Double.NaN)));
        Assertions.assertEquals(-1, ActionOutcome.extractErrorCode(Map.of("errorCode", Double.POSITIVE_INFINITY)));
        Assertions.assertEquals(-1, ActionOutcome.extractErrorCode(Map.of("errorCode", 0.5)));
        Assertions.assertEquals(-1, ActionOutcome.extractErrorCode(Map.of("errorCode", 4294967296L)));
        Assertions.assertEquals(-1, ActionOutcome.extractErrorCode(Map.of("errorCode", new java.math.BigDecimal("0.5"))));
        Assertions.assertEquals(0, ActionOutcome.extractErrorCode(Map.of("errorCode", 0L)));
        Assertions.assertEquals(42, ActionOutcome.extractErrorCode(Map.of("errorCode", 42.0)));

        // 22. Round6 S3-06: StatefulAction.applyToSut 返回 null 必须 fail-fast，禁止静默伪造 ok
        StatefulActionFactory.ActionRegistry<AutoCloseable, SimpleCounterModel> nullOutcomeReg =
                new StatefulActionFactory.ActionRegistry<>();
        nullOutcomeReg.registerBusiness("NullOutcomeAct", 1.0, (rng, m) -> new StatefulAction<>() {
            @Override public String name() { return "NullOutcomeAct"; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return "NullOutcomeAct"; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) { return null; }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        });
        StatefulPropertyEngine<AutoCloseable, SimpleCounterModel> nullOutcomeEngine = new StatefulPropertyEngine<>(
                StatefulRunConfig.builder().tries(1).stepRange(1, 1).maxShrinkAttempts(0)
                        .verifyFinalColdReload(false).honorSystemPropertyOverrides(false).build(),
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override public AutoCloseable createSut(long s, StatefulRunConfig c) { return () -> { }; }
                    @Override public SimpleCounterModel createInitialModel(AutoCloseable sut) { return new SimpleCounterModel(0); }
                    @Override public Map<String, Object> extractSutState(AutoCloseable sut) { return Map.of("v", 0); }
                },
                nullOutcomeReg, List.of());
        StatefulPropertyAssertionError nullOutcomeErr =
                Assertions.assertThrows(StatefulPropertyAssertionError.class, nullOutcomeEngine::run);
        Assertions.assertEquals(StatefulFailureReport.FailurePhase.SUT_EXECUTION, nullOutcomeErr.getReport().getFailurePhase());
        Assertions.assertTrue(nullOutcomeErr.getReport().getFailureMessage().contains("NULL_ACTION_OUTCOME"),
                "Round6 S3-06: applyToSut 返回 null 必须以 NULL_ACTION_OUTCOME fail-fast");

        // 23. Round6 S3-07: SUT_EXECUTION 同动作同异常类但不同抛出栈帧（Bug A vs Bug B）不得在坍缩期漂移
        StatefulAction<StringBuilder, SimpleCounterModel> bugBAction = new ParamShrinkAction(1) {
            @Override public String name() { return "DualBugBuy"; }
            @Override public ActionOutcome applyToSut(StringBuilder sut) {
                throw new IllegalStateException("BUG_B: invalid count");
            }
        };
        StatefulAction<StringBuilder, SimpleCounterModel> bugAAction = new ParamShrinkAction(10) {
            @Override public String name() { return "DualBugBuy"; }
            @Override public ActionOutcome applyToSut(StringBuilder sut) {
                throw new IllegalStateException("BUG_A: overflow");
            }
            @Override public List<StatefulAction<StringBuilder, SimpleCounterModel>> shrinkCandidates() {
                return List.of(bugBAction);
            }
        };
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> sameClassSiteEval = cand -> {
            StringBuilder st = new StringBuilder();
            List<RecordedStep> rec = new ArrayList<>();
            for (int i = 0; i < cand.size(); i++) {
                StatefulAction<StringBuilder, SimpleCounterModel> a = cand.get(i);
                try {
                    a.applyToSut(st);
                    rec.add(new RecordedStep(rec.size() + 1, a.name(), a.kind(), a.describe(), "ok", Map.of()));
                } catch (Throwable t) {
                    rec.add(new RecordedStep(rec.size() + 1, a.name(), a.kind(), a.describe(), "err", Map.of()));
                    return SequenceShrinker.ReplayResult.failed(
                            StatefulFailureReport.FailurePhase.SUT_EXECUTION, a.name(), t.getMessage(), rec, t, i);
                }
            }
            return SequenceShrinker.ReplayResult.passed(rec);
        };
        List<StatefulAction<StringBuilder, SimpleCounterModel>> bugASeq = List.of(bugAAction);
        SequenceShrinker.ReplayResult bugAInit = sameClassSiteEval.evaluate(bugASeq);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> bugAShrunk =
                SequenceShrinker.shrink(bugASeq, bugAInit, 20, sameClassSiteEval);
        Assertions.assertEquals("Param(10)", bugAShrunk.getMinimalActions().get(0).describe(),
                "Round6 S3-07: Stage 4 不得从 Bug A 的 IllegalStateException 漂移到不同抛出点的 Bug B");
        Assertions.assertTrue(bugAShrunk.getConfirmedFailure().getFailureMessage().contains("BUG_A"));

        // 24. Round6 S3-08 & S3-15: 同线程不同 playerId 嵌套构造必须 fail-fast；嵌套子类 strict helper 栈帧必须命中
        try (PlayerStatefulContext outerCtx = new PlayerStatefulContext(
                900_000_000_699L, 0, 991L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS)) {
            IllegalStateException nestedDiffIdEx = Assertions.assertThrows(IllegalStateException.class,
                    () -> new PlayerStatefulContext(900_000_000_700L, 0, 992L, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS));
            Assertions.assertTrue(nestedDiffIdEx.getMessage().contains("NESTED_CONTEXT_FORBIDDEN"),
                    "Round6 S3-08: 同线程不同 playerId 嵌套构造也必须 fail-fast 保护全局 DateUtil/Rnd");

            outerCtx.registerStrictHelperClass(StrictHelperBase.class);
            Assertions.assertTrue(outerCtx.isThrownFromStrictModule(StrictHelperContainer.NestedStrictSubHelper.makeSubThrowable()),
                    "Round6 S3-15: 静态嵌套子类异常帧必须按完整类名匹配 strictHelperClasses 基类继承关系");
        }

        // 25. Round6 S3-10 & S3-12 & S3-14 & S3-16: 快照深拷贝、亚正规 evilActionWeightScale 拒绝与报告换行转义/非默认 Replay 参数
        List<String> mutableSnapList = new ArrayList<>(List.of("v1"));
        java.util.concurrent.atomic.AtomicInteger mutableAtomic = new java.util.concurrent.atomic.AtomicInteger(7);
        java.util.BitSet mutableBits = new java.util.BitSet();
        mutableBits.set(2);
        Map<String, Object> rawSnap = new LinkedHashMap<>();
        rawSnap.put("list", mutableSnapList);
        rawSnap.put("atomic", mutableAtomic);
        rawSnap.put("bits", mutableBits);
        RecordedStep deepStep = new RecordedStep(1, "Deep", ActionKind.BUSINESS, "Deep", "ok", rawSnap);
        ActionOutcome deepOutcome = ActionOutcome.fromProtocolResponse(new LinkedHashMap<>(Map.of("errorCode", 0, "list", mutableSnapList)));
        mutableSnapList.add("mutated");
        mutableAtomic.set(99);
        mutableBits.clear(2);
        Assertions.assertEquals(List.of("v1"), deepStep.getModelSnapshotAfter().get("list"),
                "Round6 S3-10: RecordedStep 必须深拷贝嵌套容器，隔离后续变更");
        Assertions.assertEquals(7, ((java.util.concurrent.atomic.AtomicInteger) deepStep.getModelSnapshotAfter().get("atomic")).get(),
                "Round6 S3-14: deepCopyValue 必须深拷贝 AtomicInteger");
        Assertions.assertTrue(((java.util.BitSet) deepStep.getModelSnapshotAfter().get("bits")).get(2),
                "Round6 S3-14: deepCopyValue 必须深拷贝 BitSet");
        Assertions.assertEquals(List.of("v1"), deepOutcome.getResponse().get("list"),
                "Round6 S3-10: ActionOutcome.response 必须深拷贝嵌套容器");

        Assertions.assertThrows(IllegalArgumentException.class,
                () -> StatefulRunConfig.builder().evilActionWeightScale(Double.MIN_VALUE).build(),
                "Round6 S3-12: 正亚正规 evilActionWeightScale 下溢为 0 时必须 fail-fast");

        StatefulFailureReport headerSanitizeReport = new StatefulFailureReport(
                1L, 2L, 0, 5, 2, 3,
                StatefulFailureReport.FailurePhase.STATE_PARITY, "KEY\nINJECT\rLINE", "msg",
                List.of(), null, StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS, "UTC\nX", 50, 120);
        String formatted = headerSanitizeReport.formatReport();
        String firstLine = formatted.split("\n")[0];
        Assertions.assertTrue(firstLine.contains("key=KEY\\nINJECT\\rLINE") && firstLine.contains("zone=UTC\\nX"),
                "Round6 S3-16: formatReport 首行必须转义 \\r/\\n 防止破坏单行日志解析");
        Assertions.assertTrue(formatted.contains("-Dstateful.pbt.maxSteps=50")
                        && formatted.contains("-Dstateful.pbt.maxShrinkAttempts=120"),
                "Round6 S3-16: Replay 行必须附带非默认 maxSteps 与 maxShrinkAttempts");

        // 26. Round6 架构优化: Stage 4 对未覆写 equals/hashCode 的自定义动作仍按值签名零重复评估
        AtomicInteger nonEqualsDupes = new AtomicInteger();
        java.util.Set<List<String>> nonEqualsSeen = new java.util.HashSet<>();
        StatefulAction<StringBuilder, SimpleCounterModel> nonEqRoot = new ParamShrinkAction(10) {
            @Override public List<StatefulAction<StringBuilder, SimpleCounterModel>> shrinkCandidates() {
                // 每次返回全新实例且未覆写 equals/hashCode，含重复参数 3、3、1
                return List.of(new ParamShrinkAction(3), new ParamShrinkAction(3), new ParamShrinkAction(1));
            }
        };
        SequenceShrinker.CandidateEvaluator<StringBuilder, SimpleCounterModel> nonEqEval = cand -> {
            List<String> descs = cand.stream().map(StatefulAction::describe).toList();
            if (!nonEqualsSeen.add(descs)) {
                nonEqualsDupes.incrementAndGet();
            }
            return SequenceShrinker.ReplayResult.failed(
                    StatefulFailureReport.FailurePhase.OUTCOME_MISMATCH, "NonEq", "f",
                    List.of(new RecordedStep(1, "Param", ActionKind.BUSINESS, descs.get(0), "ok", Map.of())),
                    new AssertionError("f"), 0);
        };
        List<StatefulAction<StringBuilder, SimpleCounterModel>> nonEqList = List.of(nonEqRoot);
        SequenceShrinker.ReplayResult nonEqInit = nonEqEval.evaluate(nonEqList);
        nonEqualsSeen.clear();
        nonEqualsDupes.set(0);
        SequenceShrinker.ShrinkResult<StringBuilder, SimpleCounterModel> nonEqRes =
                SequenceShrinker.shrink(nonEqList, nonEqInit, 20, nonEqEval);
        Assertions.assertEquals("Param(1)", nonEqRes.getMinimalActions().get(0).describe());
        Assertions.assertEquals(0, nonEqualsDupes.get(),
                "Round6 Arch: 未覆写 equals 的自定义动作在 Stage 4 仍须通过值签名去重实现零重复评估");
    }

    private static class StrictHelperBase {
    }

    private static final class StrictHelperContainer {
        static final class NestedStrictSubHelper extends StrictHelperBase {
            static RuntimeException makeSubThrowable() {
                return new IllegalStateException("nested_sub_helper_boom");
            }
        }
    }

    private static final class StrictHelperProbe {
        static final class NestedEmitter {
            static RuntimeException makeThrowable() {
                return new IllegalStateException("nested_helper_boom");
            }
        }
    }

    private static class ParamShrinkAction implements StatefulAction<StringBuilder, SimpleCounterModel> {
        private final int amount;
        ParamShrinkAction(int amount) { this.amount = amount; }
        @Override public String name() { return "Param"; }
        @Override public ActionKind kind() { return ActionKind.BUSINESS; }
        @Override public String describe() { return "Param(" + amount + ")"; }
        @Override public ActionOutcome applyToSut(StringBuilder sut) { return ActionOutcome.ok("ok"); }
        @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
    }

    private static final class SimpleCounterModel implements ShadowModel {
        final int v;
        SimpleCounterModel(int v) { this.v = v; }
        @Override public Map<String, Object> snapshotState() { return Map.of("v", v); }
    }

    private static StatefulAction<StringBuilder, SimpleCounterModel> simpleAction(
            String name, java.util.function.Consumer<StringBuilder> fn) {
        return new StatefulAction<>() {
            @Override public String name() { return name; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return name; }
            @Override public ActionOutcome applyToSut(StringBuilder sut) {
                fn.accept(sut);
                return ActionOutcome.ok("ok");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        };
    }

    private static StatefulAction<AutoCloseable, SimpleCounterModel> simpleCloseableAction(String name, boolean skipped) {
        return new StatefulAction<>() {
            @Override public String name() { return name; }
            @Override public ActionKind kind() { return ActionKind.BUSINESS; }
            @Override public String describe() { return name; }
            @Override public ActionOutcome applyToSut(AutoCloseable sut) {
                return skipped ? ActionOutcome.skipped("skip") : ActionOutcome.ok("ok");
            }
            @Override public void applyToModelAndVerifyOutcome(SimpleCounterModel model, ActionOutcome sutOutcome) { }
        };
    }

    /** 专供 P1-4 校验扩展夹具模块 initFromDbAfter / onLogin 异常不被静默吞没 */
    public static final class ThrowingLifecycleExtraModule extends BasePlayerModule {
        public ThrowingLifecycleExtraModule() { }
        @Override public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) { }
        @Override public cn.game.games.core.event.EventTypeEnum[] getEventTypes() {
            return new cn.game.games.core.event.EventTypeEnum[0];
        }
        @Override public void handleEvent(cn.game.games.core.event.PlayerEvent event) { }
        @Override public void initFromDbAfter() { throw new IllegalStateException("EXTRA_INIT_AFTER_BOOM"); }
        @Override public void onLogin() { throw new IllegalStateException("EXTRA_ON_LOGIN_BOOM"); }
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
            if ((long) dailyBoughtCount + count > GIFT_MAX_DAILY_QUOTA) {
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
     * 真实宿主 {@link ShopHandler} + {@link ShopModule} 的极简影子参考模型（~75 行，同时校验货币扣费、限购次数与奖励物品增量）。
     */
    private static final class ShopShadowModel implements ShadowModel {
        final int shopId;
        final int targetItemId;
        final int costCurrencyId;
        final long unitCost;
        final int quota;
        final boolean resetsOnNewDay;
        final Map<Integer, Long> unitRewardPerPurchase;
        final Map<Integer, Long> initialRewardBalances;
        final Map<Integer, Long> rewardBalances;
        long currencyBalance;
        long initialCurrencyBalance;
        long totalDrainedCurrency;
        long totalRefilledCurrency;
        int boughtTimes;
        int totalPurchasedCount;

        ShopShadowModel(int shopId, int targetItemId, int costCurrencyId, long unitCost,
                        int quota, boolean resetsOnNewDay, long initialBalance,
                        Map<Integer, Long> unitRewardPerPurchase,
                        Map<Integer, Long> initialRewardBalances) {
            this.shopId = shopId;
            this.targetItemId = targetItemId;
            this.costCurrencyId = costCurrencyId;
            this.unitCost = unitCost;
            this.quota = quota;
            this.resetsOnNewDay = resetsOnNewDay;
            this.currencyBalance = initialBalance;
            this.initialCurrencyBalance = initialBalance;
            this.unitRewardPerPurchase = new LinkedHashMap<>(unitRewardPerPurchase);
            this.initialRewardBalances = new LinkedHashMap<>(initialRewardBalances);
            this.rewardBalances = new LinkedHashMap<>(initialRewardBalances);
        }

        @Override
        public void onNaturalDayRefreshed(int newNaturalDay) {
            if (resetsOnNewDay) {
                this.boughtTimes = 0;
            }
        }

        int simulateBuy(int rawCount) {
            int count = rawCount <= 0 ? 1 : rawCount;
            if (quota > 0 && (long) boughtTimes + count > quota) {
                return ErrorMsgEnum.shop_item_buy_count_max.getId();
            }
            long need = unitCost * count;
            if (currencyBalance < need) {
                return ErrorMsgEnum.resource_not_enough.getId();
            }
            currencyBalance -= need;
            boughtTimes += count;
            totalPurchasedCount += count;
            for (Map.Entry<Integer, Long> e : unitRewardPerPurchase.entrySet()) {
                rewardBalances.merge(e.getKey(), e.getValue() * count, Long::sum);
            }
            return 0;
        }

        @Override
        public Map<String, Object> snapshotState() {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("currencyBalance", currencyBalance);
            s.put("boughtTimes", boughtTimes);
            for (Map.Entry<Integer, Long> e : rewardBalances.entrySet()) {
                s.put("reward_" + e.getKey(), e.getValue());
            }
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
        private Map<Integer, Long> selectedUnitRewards = new LinkedHashMap<>();
        private final AtomicInteger insufficientCurrencyHits = new AtomicInteger();
        private final AtomicInteger successfulPurchases = new AtomicInteger();

        StatefulPropertyReport execute(StatefulRunConfig config) {
            insufficientCurrencyHits.set(0);
            successfulPurchases.set(0);
            return runStatefulProperty(config);
        }

        int getInsufficientCurrencyHits() {
            return insufficientCurrencyHits.get();
        }

        int getSuccessfulPurchases() {
            return successfulPurchases.get();
        }

        @Override
        protected int targetModuleId() {
            return 0x15;
        }

        @Override
        protected void prepareSandboxPlayer(PlayerStatefulContext ctx) {
            InProcessAcceptanceKit.ensureHandlerRegistered(0x15, ShopHandler::new);
            ctx.registerStrictTargetModule(ShopModule.class);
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
            Map<Integer, Long> initialRewards = ctx.callInMailbox(p -> {
                Map<Integer, Long> map = new LinkedHashMap<>();
                for (Integer rewardId : selectedUnitRewards.keySet()) {
                    map.put(rewardId, p.getGoodsModule(rewardId).getCount(rewardId));
                }
                return map;
            });
            return new ShopShadowModel(selectedShopId, selectedConfig.ID, costId, unitCost,
                    selectedConfig.ShopItemQuota, resetsOnNewDay, balance, selectedUnitRewards, initialRewards);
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
                for (Integer rewardId : selectedUnitRewards.keySet()) {
                    s.put("reward_" + rewardId, player.getGoodsModule(rewardId).getCount(rewardId));
                }
                return s;
            });
        }

        @Override
        protected void registerBusinessActions(
                StatefulActionFactory.ActionRegistry<PlayerStatefulContext, ShopShadowModel> registry) {
            // 1. 正常/边界数量购买真实商店协议 ShopItemBuyRequest_15000003
            registry.registerBusiness("ShopBuyItem", 2.2, (rng, model) -> {
                int maxPick = Math.max(2, model.quota + 1);
                int count = rng.nextChance(0.10) ? 0 : rng.nextIntInclusive(1, Math.min(maxPick, 5));
                return new ShopBuyProtoAction(model.shopId, model.targetItemId, count,
                        insufficientCurrencyHits, successfulPurchases);
            });
            // 2. 查询商店列表协议 ShopItemListRequest_15000001
            registry.registerBusiness("ShopListQuery", 0.5,
                    (rng, model) -> new ShopListProtoAction(model.shopId));
            // 3. 购买不存在商品异常路径
            registry.registerBusiness("ShopBuyNonExist", 0.35,
                    (rng, model) -> new ShopBuyInvalidItemProtoAction(model.shopId));
            // 4. P1-5: 精确抽干货币至 unitCost（刚好够买 1 次）或 unitCost - 1（差 1 不足），覆盖真实 resource_not_enough
            registry.registerBusiness("ShopDrainCurrency", 0.55, (rng, model) -> {
                long targetLeave = rng.nextBoolean() ? model.unitCost : Math.max(0L, model.unitCost - 1L);
                return new ShopDrainCurrencyAction(model.costCurrencyId, targetLeave);
            });
            // 5. 低余额补资，使抽干验证完 resource_not_enough 后长序列仍能继续多轮购买与跨天
            registry.registerBusiness("ShopRefillCurrency", 0.45,
                    (rng, model) -> new ShopRefillCurrencyAction(model.costCurrencyId, model.unitCost * 10L));
        }

        @Override
        protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, ShopShadowModel>> invariants) {
            invariants.add(ShadowInvariant.of("INV-SHOP-01", "货币扣减净额严格等于成功购买次数×单价（含抽干/补资对账）",
                    (ctx, model) -> ctx.runInMailbox(player -> {
                        long actual = player.getCurrencyModule().getCount(model.costCurrencyId);
                        long expected = model.initialCurrencyBalance
                                - model.totalDrainedCurrency
                                + model.totalRefilledCurrency
                                - model.unitCost * model.totalPurchasedCount;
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
            invariants.add(ShadowInvariant.of("INV-SHOP-03", "商店奖励物品累计发奖增量严格等于单份发奖×成功购买次数",
                    (ctx, model) -> ctx.runInMailbox(player -> {
                        for (Map.Entry<Integer, Long> e : model.unitRewardPerPurchase.entrySet()) {
                            int rewardId = e.getKey();
                            long expected = model.initialRewardBalances.get(rewardId)
                                    + e.getValue() * model.totalPurchasedCount;
                            long actual = player.getGoodsModule(rewardId).getCount(rewardId);
                            Assertions.assertEquals(expected, actual,
                                    "商店奖励物品增量不守恒 rewardId=" + rewardId);
                        }
                    })));
        }

        private void selectRealShopAndItem(Player player) {
            Assertions.assertNotNull(ShopManager.instance(), "ShopManager 必须已加载静态配表");
            Assertions.assertNotNull(ShopItemManager.instance(), "ShopItemManager 必须已加载静态配表");
            ShopModule shopModule = player.getShopModule();

            // 优先挑选“每日重置、固定可计数奖励且非随机黑市”的真实商店商品
            int fallbackShopId = -1;
            ShopItemConfig fallbackCfg = null;
            boolean fallbackResetsDaily = false;
            Map<Integer, Long> fallbackRewards = null;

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
                    Map<Integer, Long> countableRewards = extractCountableRewards(player, cfg.Item);
                    if (countableRewards == null) {
                        continue;
                    }
                    boolean dailyReset = (shopCfg.Refresh == 1) || (shopCfg.Refresh == 4 && cfg.ResetType == 1);
                    boolean noReset = (shopCfg.Refresh == 0) || (shopCfg.Refresh == 4 && cfg.ResetType == 0);
                    if (dailyReset) {
                        selectedShopId = shopCfg.ID;
                        selectedConfig = cfg;
                        resetsOnNewDay = true;
                        selectedUnitRewards = countableRewards;
                        return;
                    }
                    if (noReset && fallbackCfg == null) {
                        fallbackShopId = shopCfg.ID;
                        fallbackCfg = cfg;
                        fallbackResetsDaily = false;
                        fallbackRewards = countableRewards;
                    }
                }
            }
            if (fallbackCfg != null) {
                selectedShopId = fallbackShopId;
                selectedConfig = fallbackCfg;
                resetsOnNewDay = fallbackResetsDaily;
                selectedUnitRewards = fallbackRewards;
                return;
            }
            throw new IllegalStateException("未在正式 ShopConfig/ShopItemConfig 中找到带货币扣费、有限购且固定可计数发奖的商店商品");
        }

        private static Map<Integer, Long> extractCountableRewards(Player player, int[][] items) {
            if (items == null || items.length == 0) {
                return null;
            }
            Map<Integer, Long> aggregated = new LinkedHashMap<>();
            for (int[] row : items) {
                if (row == null || row.length < 2 || row[0] <= 0 || row[1] <= 0) {
                    return null;
                }
                GoodsModule<?> gm;
                try {
                    gm = player.getGoodsModule(row[0]);
                } catch (Exception e) {
                    return null;
                }
                if (!(gm instanceof CurrencyModule || gm instanceof ItemModule)) {
                    return null;
                }
                aggregated.merge(row[0], (long) row[1], Long::sum);
            }
            return aggregated.isEmpty() ? null : aggregated;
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
            private final AtomicInteger insufficientHits;
            private final AtomicInteger successHits;

            ShopBuyProtoAction(int shopId, int itemId, int count,
                               AtomicInteger insufficientHits, AtomicInteger successHits) {
                this.shopId = shopId;
                this.itemId = itemId;
                this.count = count;
                this.insufficientHits = insufficientHits;
                this.successHits = successHits;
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
                if (expectedCode == ErrorMsgEnum.resource_not_enough.getId()) {
                    insufficientHits.incrementAndGet();
                } else if (expectedCode == 0) {
                    successHits.incrementAndGet();
                }
            }

            @Override
            public List<StatefulAction<PlayerStatefulContext, ShopShadowModel>> shrinkCandidates() {
                return count > 1
                        ? List.of(new ShopBuyProtoAction(shopId, itemId, 1, insufficientHits, successHits))
                        : List.of();
            }
        }

        private static final class ShopDrainCurrencyAction implements StatefulAction<PlayerStatefulContext, ShopShadowModel> {
            private final int currencyId;
            private final long targetLeave;

            ShopDrainCurrencyAction(int currencyId, long targetLeave) {
                this.currencyId = currencyId;
                this.targetLeave = targetLeave;
            }

            @Override
            public String name() {
                return "ShopDrainCurrency";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ShopDrainCurrency(leave=" + targetLeave + ")";
            }

            @Override
            public boolean canApply(ShopShadowModel model) {
                return model.currencyBalance > targetLeave;
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                long drained = sut.callInMailbox(player -> {
                    long cur = player.getCurrencyModule().getCount(currencyId);
                    long toDel = Math.max(0L, cur - targetLeave);
                    if (toDel > 0L) {
                        PlayerHelper.delResources(player, currencyId, toDel, OpType.GM);
                    }
                    return toDel;
                });
                return ActionOutcome.ok("drained=" + drained, drained);
            }

            @Override
            public void applyToModelAndVerifyOutcome(ShopShadowModel model, ActionOutcome sutOutcome) {
                Long drained = sutOutcome.getPayload();
                long delta = drained != null ? drained : 0L;
                model.currencyBalance -= delta;
                model.totalDrainedCurrency += delta;
            }
        }

        private static final class ShopRefillCurrencyAction implements StatefulAction<PlayerStatefulContext, ShopShadowModel> {
            private final int currencyId;
            private final long refillAmount;

            ShopRefillCurrencyAction(int currencyId, long refillAmount) {
                this.currencyId = currencyId;
                this.refillAmount = refillAmount;
            }

            @Override
            public String name() {
                return "ShopRefillCurrency";
            }

            @Override
            public ActionKind kind() {
                return ActionKind.BUSINESS;
            }

            @Override
            public String describe() {
                return "ShopRefillCurrency(add=" + refillAmount + ")";
            }

            @Override
            public boolean canApply(ShopShadowModel model) {
                return model.currencyBalance < model.unitCost * 5L;
            }

            @Override
            public ActionOutcome applyToSut(PlayerStatefulContext sut) {
                int addAmount = Math.toIntExact(refillAmount);
                sut.runInMailbox(player -> PlayerHelper.addResources(player, currencyId, addAmount, OpType.GM));
                return ActionOutcome.ok("refilled=" + refillAmount, refillAmount);
            }

            @Override
            public void applyToModelAndVerifyOutcome(ShopShadowModel model, ActionOutcome sutOutcome) {
                model.currencyBalance += refillAmount;
                model.totalRefilledCurrency += refillAmount;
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
