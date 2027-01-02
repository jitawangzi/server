package cn.game.games.core.guard.stateful;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.core.guard.ModuleMailboxGuardInstaller;
import cn.game.games.core.guard.host.HostGuardPreconditions;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.protocol.generated.helper.ManagerHelper;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.DeterministicRng;
import io.agentsop.zerobug.stateful.ShadowInvariant;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulAction;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulPropertyEngine;
import io.agentsop.zerobug.stateful.StatefulPropertyReport;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * 面向本服业务模块的有状态属性测试抽象基座（对标 {@code jqwik ActionChain} + 极简影子参考模型模式）。
 * <p>
 * AI 或研发人员开发新状态型玩法（商店、活动、任务、通行证、抽卡、养成、限购礼包等）时，
 * 仅需继承本基座并实现约 50~80 行的极简影子模型与业务动作注册，即可自动获得：
 * <ol>
 *   <li>六类内置游戏服“环境恶魔动作”：跨 {@code 00:00} 自然日（懒重置/事件双变体）、跨 {@code 05:00} 业务日（懒重置/事件双变体）、
 *       精准边界毫秒（{@code T-1ms / T / T+1ms}）、真实 CBOR 刷盘冷重载替换内存、模拟断线重登、连续重发上一条业务协议；</li>
 *   <li>第一阶段 {@code ScopedValue} 串行域越界织入与七段请求持久化/奖励账本守恒自动护航；</li>
 *   <li>数百至上千组长序列随机轰炸 + Delta-Debugging 自动路径坍缩（Shrink）与 64-bit 种子 100% 必现重放；</li>
 *   <li>原生 JUnit 5 运行态，可直接被第二阶段 {@code InJvmMutationEngine} 内存热变异门禁驱动。</li>
 * </ol>
 * </p>
 *
 * @param <M> 极简影子参考模型类型
 * @author shuyongqiang
 */
@Isolated
public abstract class PlayerStatefulTestBase<M extends ShadowModel> {

    private static final Logger log = LoggerFactory.getLogger(PlayerStatefulTestBase.class);

    private static final AtomicBoolean RUNTIME_BOOTSTRAPPED = new AtomicBoolean(false);
    private static final long DEFAULT_SANDBOX_PLAYER_BASE = 900_000_000_500L;

    /**
     * 确保轻量离线测试运行时（{@code ClassManager}、静态配表、事件总线与第一阶段字节码守卫）仅初始化一次。
     * 严禁在 {@code PRODUCTION} 或 {@code PRESSURE} 模式下静默降级运行模式，必须 fail-closed 抛错。
     */
    public static void ensureStatefulRuntimeBootstrapped() {
        RunMode current = ServerContext.getInstance().getRunMode();
        if (current == RunMode.PRODUCTION || current == RunMode.PRESSURE) {
            throw new IllegalStateException(
                    "PRODUCTION_MODE_FORBIDDEN: PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped 严禁在 "
                            + current + " 模式下运行，请先显式切换至 TEST/DEV/CHECK 模式");
        }
        if (RUNTIME_BOOTSTRAPPED.get()) {
            return;
        }
        synchronized (PlayerStatefulTestBase.class) {
            RunMode rechecked = ServerContext.getInstance().getRunMode();
            if (rechecked == RunMode.PRODUCTION || rechecked == RunMode.PRESSURE) {
                throw new IllegalStateException(
                        "PRODUCTION_MODE_FORBIDDEN: PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped 严禁在 "
                                + rechecked + " 模式下运行");
            }
            if (RUNTIME_BOOTSTRAPPED.get()) {
                return;
            }
            try {
                ClassManager.getInstance().init();
                ManagerHelper.init();
                if (ServerContext.getInstance().getEventBus() == null) {
                    ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
                }
                InProcessAcceptanceKit.ensureIdUtilInitialized();
                ModuleMailboxGuardInstaller.installIfEligible();
                HostGuardPreconditions.registerHostInvariantBridge();
                RUNTIME_BOOTSTRAPPED.set(true);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("初始化有状态属性测试运行时失败", e);
            }
        }
    }

    /**
     * 返回当前测试目标所属的业务模块号（如商店为 {@code 0x15}；纯夹具可返回 {@code 0}）。
     *
     * @return 模块号
     */
    protected int targetModuleId() {
        return 0;
    }

    /**
     * 返回沙盒玩家号段偏好 ID（默认 {@code 900_000_000_500L + targetModuleId()}）。
     *
     * @return 沙盒玩家 ID
     */
    protected long sandboxPlayerId() {
        return DEFAULT_SANDBOX_PLAYER_BASE + Math.max(0, targetModuleId());
    }

    /**
     * 在单组试验开始前为全新沙盒玩家准备前置业务状态（如注册 {@code Handler}、解锁功能、发放初始货币或注册时间边界）。
     *
     * @param ctx 干净的沙盒玩家上下文
     * @throws Exception 初始化异常
     */
    protected void prepareSandboxPlayer(PlayerStatefulContext ctx) throws Exception {
    }

    /**
     * 根据刚初始化好的沙盒上下文构造极简影子参考模型。
     *
     * @param ctx 沙盒玩家上下文
     * @return 极简影子参考模型
     * @throws Exception 初始化异常
     */
    protected abstract M createInitialModel(PlayerStatefulContext ctx) throws Exception;

    /**
     * 从真实被测沙盒玩家中提取与 {@link ShadowModel#snapshotState()} 同口径的状态快照。
     *
     * @param ctx 沙盒玩家上下文
     * @return 真实状态快照字典
     */
    protected abstract Map<String, Object> extractSutState(PlayerStatefulContext ctx);

    /**
     * 向动作注册表注册本模块的业务动作工厂（覆盖合法、边界与非法参数请求）。
     *
     * @param registry 动作注册表
     */
    protected abstract void registerBusinessActions(StatefulActionFactory.ActionRegistry<PlayerStatefulContext, M> registry);

    /**
     * 注册全局业务守恒不变量清单（对应 {@code 06_design_contract.md} 表 2 的 {@code INV-*} 条款）。
     *
     * @param invariants 不变量列表
     */
    protected void registerInvariants(List<ShadowInvariant<PlayerStatefulContext, M>> invariants) {
    }

    /**
     * 跨期/跨赛季活动重开（保留旧期玩家残留存档状态）执行结果。
     *
     * @param previousSeasonId 切换前旧期次/旧赛季标识
     * @param nextSeasonId 切换后新期次/新赛季标识
     * @param requestColdReload 是否请求基座框架在本次跨期切换后紧接着自动执行一次 {@code sut.flushAndColdReload()}（子类自身请勿重复调用刷盘冷重载）
     * @param detail 诊断描述
     */
    public record SeasonReopenResult(
            int previousSeasonId,
            int nextSeasonId,
            boolean requestColdReload,
            String detail) {
    }

    /**
     * 判断当前被测状态型模块是否启用内置“跨赛季/跨期重开携带旧数据 + CBOR 冷重载”环境恶魔动作。
     * 默认返回 {@code false} 以保持既有非赛季型模块的随机种子序列完全不变；赛季/周期活动子类返回 {@code true} 并重写
     * {@link #simulateSeasonReopenWithOldData(PlayerStatefulContext, int)} 即可自动接入长序列轰炸与路径坍缩。
     *
     * @return true 表示启用跨赛季重开恶魔动作
     */
    protected boolean isSeasonReopenEvilEnabled() {
        return false;
    }

    /**
     * 在玩家仍保留旧期已领奖位、旧积分或旧进度存档的前提下模拟旧赛季结束并重开新赛季/新期次。
     *
     * @param ctx 沙盒玩家上下文
     * @param nextSeasonStep 当前试验内单调递增的目标赛季序号（从 2 开始）
     * @return 跨期切换结果；当前前置状态不满足切换条件时返回 {@code null}（记为 skipped）
     * @throws Exception 执行异常
     */
    protected SeasonReopenResult simulateSeasonReopenWithOldData(PlayerStatefulContext ctx, int nextSeasonStep) throws Exception {
        return null;
    }

    /**
     * 当跨期/跨赛季重开恶魔动作在真实被测玩家上执行完成后，同步推进极简影子参考模型进入新赛季状态。
     *
     * @param model 极简影子参考模型
     * @param result 跨期切换结果
     */
    protected void onModelSeasonReopened(M model, SeasonReopenResult result) {
    }

    /**
     * 启动有状态属性长序列轰炸与自动路径坍缩验证。
     *
     * @param config 运行配置
     * @return 通过后的覆盖统计报告
     */
    protected final StatefulPropertyReport runStatefulProperty(StatefulRunConfig config) {
        RunMode runMode = ServerContext.getInstance().getRunMode();
        if (runMode == RunMode.PRODUCTION || runMode == RunMode.PRESSURE) {
            throw new IllegalStateException("PRODUCTION_MODE_FORBIDDEN: PlayerStatefulTestBase 严禁在 " + runMode + " 模式下运行");
        }
        ensureStatefulRuntimeBootstrapped();

        StatefulActionFactory.ActionRegistry<PlayerStatefulContext, M> registry = new StatefulActionFactory.ActionRegistry<>();
        registerBusinessActions(registry);
        if (registry.isEmpty()) {
            throw new IllegalStateException("EMPTY_ACTION_REGISTRY: 子类未注册任何业务动作工厂");
        }

        // 跟踪当前试验内最近执行的一条业务动作及其对应的精确协议快照，供“连续重发上一条协议”防错位重放
        AtomicReference<LastBusinessRecord<M>> lastBusinessActionRef = new AtomicReference<>();
        AtomicInteger seasonStepCounter = new AtomicInteger(1);
        long[] lastSeenProtoSeq = new long[] { 0L };
        registerBuiltInEvilActions(registry, config, lastBusinessActionRef, seasonStepCounter);

        List<ShadowInvariant<PlayerStatefulContext, M>> invariants = new ArrayList<>();
        registerInvariants(invariants);

        StatefulPropertyEngine.TrialHarness<PlayerStatefulContext, M> harness =
                new StatefulPropertyEngine.TrialHarness<>() {
                    @Override
                    public PlayerStatefulContext createSut(long trialSeed, StatefulRunConfig cfg) throws Exception {
                        lastBusinessActionRef.set(null);
                        seasonStepCounter.set(1);
                        lastSeenProtoSeq[0] = 0L;
                        PlayerStatefulContext ctx = new PlayerStatefulContext(
                                sandboxPlayerId(), targetModuleId(), trialSeed, cfg.getBaseClockEpochMillis());
                        try {
                            prepareSandboxPlayer(ctx);
                            lastSeenProtoSeq[0] = ctx.getProtocolInvokeSeq();
                            return ctx;
                        } catch (Throwable t) {
                            try {
                                ctx.close();
                            } catch (Throwable closeErr) {
                                if (closeErr instanceof VirtualMachineError vme) {
                                    if (t != vme) {
                                        vme.addSuppressed(t);
                                    }
                                    throw vme;
                                }
                                if (closeErr != t) {
                                    t.addSuppressed(closeErr);
                                }
                            }
                            throw t;
                        }
                    }

                    @Override
                    public M createInitialModel(PlayerStatefulContext sut) throws Exception {
                        return PlayerStatefulTestBase.this.createInitialModel(sut);
                    }

                    @Override
                    public Map<String, Object> extractSutState(PlayerStatefulContext sut) {
                        return PlayerStatefulTestBase.this.extractSutState(sut);
                    }

                    @Override
                    public void performFinalColdReload(PlayerStatefulContext sut, M model) {
                        sut.flushAndColdReload();
                        model.onColdReloaded();
                    }

                    @Override
                    public void afterActionExecuted(PlayerStatefulContext sut,
                                                    StatefulAction<PlayerStatefulContext, M> action,
                                                    ActionOutcome outcome) {
                        long currentSeq = sut.getProtocolInvokeSeq();
                        long protoDelta = currentSeq - lastSeenProtoSeq[0];
                        if (action.kind() == ActionKind.BUSINESS && !outcome.isSkipped()) {
                            // 仅在单步精确发起 1 次协议调用时绑定单包快照；复合多协议或非协议动作置 null，由重放直接回放整个业务动作避免丢包脱节
                            PlayerStatefulContext.LastProtocolCall boundProto =
                                    protoDelta == 1L ? sut.getLastProtocolCall() : null;
                            lastBusinessActionRef.set(new LastBusinessRecord<>(action, boundProto));
                        }
                        lastSeenProtoSeq[0] = currentSeq;
                    }
                };

        HostGuardPreconditions.registerHostInvariantBridge();
        StatefulPropertyEngine<PlayerStatefulContext, M> engine =
                new StatefulPropertyEngine<>(config, harness, registry, invariants,
                        () -> HostGuardPreconditions.requireNonProdNonPressure("StatefulPropertyEngine#run"));
        return engine.run();
    }

    /**
     * 扩展 {@link StatefulAction} 的本服可选重放适配接口：
     * 当业务动作依赖自定义 {@link ActionOutcome#getPayload()} 或复合返回结构时，可实现本接口并覆写
     * {@link #replayOnSut(PlayerStatefulContext, PlayerStatefulContext.LastProtocolCall)}，
     * 避免内置 {@code EvilReplayLastProtocol} 仅回放裸协议导致自定义 payload 缺失。
     *
     * @param <M> 影子参考模型类型
     */
    public interface PlayerStatefulAction<M extends ShadowModel> extends StatefulAction<PlayerStatefulContext, M> {
        /**
         * 执行重放该业务动作时对 SUT 的自定义适配逻辑；默认直接原样重发捕获到的单包协议快照，无快照时回退 {@link #applyToSut(PlayerStatefulContext)}。
         *
         * @param sut 当前玩家沙盒上下文
         * @param lastCall 最近一次单协议调用快照（复合动作时可能为 {@code null}）
         * @return 供 {@link #applyToModelAndVerifyOutcome(ShadowModel, ActionOutcome)} 消费的结构化执行结果
         * @throws Exception 执行异常
         */
        default ActionOutcome replayOnSut(
                PlayerStatefulContext sut,
                PlayerStatefulContext.LastProtocolCall lastCall) throws Exception {
            if (lastCall != null) {
                return sut.replayProtocolCall(lastCall);
            }
            return applyToSut(sut);
        }
    }

    /**
     * 套件级业务协议重放钩子：内置 {@code EvilReplayLastProtocol} 统一经由本方法执行重放。
     * 优先委托实现了 {@link PlayerStatefulAction} 的动作覆写 {@code replayOnSut}，否则沿用默认单包协议原样重放。
     *
     * @param sut 当前玩家沙盒上下文
     * @param action 目标业务动作
     * @param lastCall 捕获到的最近单协议快照（可能为 {@code null}）
     * @return 重放执行结果
     * @throws Exception 执行异常
     */
    protected ActionOutcome replayBusinessActionOnSut(
            PlayerStatefulContext sut,
            StatefulAction<PlayerStatefulContext, M> action,
            PlayerStatefulContext.LastProtocolCall lastCall) throws Exception {
        if (action instanceof PlayerStatefulAction<M> customReplayable) {
            return customReplayable.replayOnSut(sut, lastCall);
        }
        if (lastCall != null) {
            return sut.replayProtocolCall(lastCall);
        }
        return action.applyToSut(sut);
    }

    /**
     * 按配置自动装配六类游戏服标准“环境恶魔动作”。
     */
    private void registerBuiltInEvilActions(StatefulActionFactory.ActionRegistry<PlayerStatefulContext, M> registry,
                                            StatefulRunConfig config,
                                            AtomicReference<LastBusinessRecord<M>> lastBusinessActionRef,
                                            AtomicInteger seasonStepCounter) {
        double scale = config.getEvilActionWeightScale();
        if (scale <= 0.0) {
            return;
        }

        // 1. 跨 00:00 自然日（懒重置不发事件 + 触发 NewDay 事件双变体）
        if (config.isEnableEvilMidnight() && 0.35 * scale > 0.0) {
            registry.register("EvilAdvanceMidnight", ActionKind.EVIL_ADVANCE_MIDNIGHT, 0.35 * scale, (rng, model) -> {
                boolean fireEvent = rng.nextBoolean();
                return new AdvanceMidnightAction<>(fireEvent);
            });
        }

        // 2. 跨 05:00 业务日（懒重置不发事件 + 触发 NewDay5 事件双变体）
        if (config.isEnableEvilDay5() && 0.35 * scale > 0.0) {
            registry.register("EvilAdvanceDay5", ActionKind.EVIL_ADVANCE_DAY5, 0.35 * scale, (rng, model) -> {
                boolean fireEvent = rng.nextBoolean();
                return new AdvanceDay5Action<>(fireEvent);
            });
        }

        // 3. 精准边界毫秒推进（针对已注册边界时间戳 T-500ms / T / T+1ms；前边界留 500ms 墙钟抖动余量防非冻结 DateUtil 跨毫秒假红）
        if (config.isEnableEvilBoundaryMillis() && 0.30 * scale > 0.0) {
            registry.register("EvilAdvanceBoundaryMillis", ActionKind.EVIL_ADVANCE_TIME_BOUNDARY, 0.30 * scale, (rng, model) -> {
                int offsetChoice = rng.nextInt(3);
                long offsetMs = offsetChoice == 0 ? -500L : (offsetChoice == 1 ? 0L : 1L);
                int indexSeed = rng.nextInt(1024);
                return new AdvanceBoundaryMillisAction<>(indexSeed, offsetMs);
            });
        }

        // 4. 刷盘 CBOR 快照并销毁重建内存 Player 实例
        if (config.isEnableEvilColdReload() && 0.35 * scale > 0.0) {
            registry.register("EvilFlushAndColdReload", ActionKind.EVIL_FLUSH_AND_COLD_RELOAD, 0.35 * scale,
                    (rng, model) -> new FlushAndColdReloadAction<>());
        }

        // 5. 模拟断线重登（触发 refresh + LoginFinish + onLogin）
        if (config.isEnableEvilRelogin() && 0.25 * scale > 0.0) {
            registry.register("EvilDisconnectAndRelogin", ActionKind.EVIL_DISCONNECT_AND_RELOGIN, 0.25 * scale,
                    (rng, model) -> new DisconnectAndReloginAction<>());
        }

        // 6. 连续重发上一条业务协议（打击非幂等、重复领奖与限购穿透）
        if (config.isEnableEvilReplayLastProtocol() && 0.35 * scale > 0.0) {
            registry.register("EvilReplayLastProtocol", ActionKind.EVIL_REPLAY_LAST_PROTOCOL, 0.35 * scale, (rng, model) -> {
                LastBusinessRecord<M> last = lastBusinessActionRef.get();
                if (last == null) {
                    return null;
                }
                return new ReplayLastBusinessAction<>(this, last.action, last.capturedProtoCall, lastBusinessActionRef);
            });
        }

        // 跨期/跨赛季重开携带旧期残留数据 + CBOR 冷重载（专杀旧期已领位污染新赛季、旧积分跨期不归零或反序列化残留）
        if (isSeasonReopenEvilEnabled() && 0.30 * scale > 0.0) {
            registry.register("EvilSeasonReopenWithOldData", ActionKind.EVIL_ADVANCE_TIME_BOUNDARY, 0.30 * scale,
                    (rng, model) -> new SeasonReopenWithOldDataAction<>(this, seasonStepCounter, seasonStepCounter.get() + 1));
        }
    }

    private static final class LastBusinessRecord<M extends ShadowModel> {
        final StatefulAction<PlayerStatefulContext, M> action;
        final PlayerStatefulContext.LastProtocolCall capturedProtoCall;

        LastBusinessRecord(StatefulAction<PlayerStatefulContext, M> action,
                           PlayerStatefulContext.LastProtocolCall capturedProtoCall) {
            this.action = action;
            this.capturedProtoCall = capturedProtoCall;
        }
    }

    // ==================== 六类内置环境恶魔具体动作实现 ====================

    private static final class AdvanceMidnightAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        private final boolean fireRefreshEvent;

        AdvanceMidnightAction(boolean fireRefreshEvent) {
            this.fireRefreshEvent = fireRefreshEvent;
        }

        @Override
        public String name() {
            return fireRefreshEvent ? "EvilAdvanceMidnight(WithNewDay)" : "EvilAdvanceMidnight(LazyNoEvent)";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_ADVANCE_MIDNIGHT;
        }

        @Override
        public String describe() {
            return "EvilAdvanceMidnight(fireRefreshDay=" + fireRefreshEvent + ")";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) {
            PlayerStatefulContext.ClockAdvanceResult res = sut.advanceAcrossMidnight(fireRefreshEvent);
            return ActionOutcome.ok(
                    "day " + res.getOldNaturalDay() + "->" + res.getNewNaturalDay()
                            + ", day5 " + res.getOldBusinessDay5() + "->" + res.getNewBusinessDay5(),
                    res);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            PlayerStatefulContext.ClockAdvanceResult res = sutOutcome.getPayload();
            model.onClockAdvanced(res.getOldEpochMillis(), res.getNewEpochMillis(),
                    res.getOldNaturalDay(), res.getNewNaturalDay(),
                    res.getOldBusinessDay5(), res.getNewBusinessDay5());
            if (res.isRefreshEventFired()) {
                model.onNaturalDayRefreshed(res.getNewNaturalDay());
            }
        }
    }

    private static final class AdvanceDay5Action<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        private final boolean fireRefreshEvent;

        AdvanceDay5Action(boolean fireRefreshEvent) {
            this.fireRefreshEvent = fireRefreshEvent;
        }

        @Override
        public String name() {
            return fireRefreshEvent ? "EvilAdvanceDay5(WithNewDay5)" : "EvilAdvanceDay5(LazyNoEvent)";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_ADVANCE_DAY5;
        }

        @Override
        public String describe() {
            return "EvilAdvanceDay5(fireRefreshFiveDay=" + fireRefreshEvent + ")";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) {
            PlayerStatefulContext.ClockAdvanceResult res = sut.advanceAcrossDay5(fireRefreshEvent);
            return ActionOutcome.ok(
                    "day " + res.getOldNaturalDay() + "->" + res.getNewNaturalDay()
                            + ", day5 " + res.getOldBusinessDay5() + "->" + res.getNewBusinessDay5(),
                    res);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            PlayerStatefulContext.ClockAdvanceResult res = sutOutcome.getPayload();
            model.onClockAdvanced(res.getOldEpochMillis(), res.getNewEpochMillis(),
                    res.getOldNaturalDay(), res.getNewNaturalDay(),
                    res.getOldBusinessDay5(), res.getNewBusinessDay5());
            if (res.isRefreshEventFired()) {
                model.onBusinessDay5Refreshed(res.getNewBusinessDay5());
            }
        }
    }

    private static final class AdvanceBoundaryMillisAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        private final int boundaryIndexSeed;
        private final long offsetMillis;

        AdvanceBoundaryMillisAction(int boundaryIndexSeed, long offsetMillis) {
            this.boundaryIndexSeed = boundaryIndexSeed;
            this.offsetMillis = offsetMillis;
        }

        @Override
        public String name() {
            return "EvilAdvanceBoundaryMillis";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_ADVANCE_TIME_BOUNDARY;
        }

        @Override
        public String describe() {
            return "EvilAdvanceBoundaryMillis(offset=" + (offsetMillis >= 0 ? "+" : "") + offsetMillis + "ms)";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) {
            List<Long> boundaries = sut.getRegisteredTimeBoundaries();
            if (boundaries.isEmpty()) {
                return ActionOutcome.skipped("无已注册时间边界");
            }
            long now = sut.currentVirtualTimeMillis();
            List<Long> candidates = new ArrayList<>();
            for (Long b : boundaries) {
                long target = b + offsetMillis;
                if (target >= now) {
                    candidates.add(target);
                }
            }
            if (candidates.isEmpty()) {
                return ActionOutcome.skipped("全部已注册时间边界均已越过");
            }
            long chosenTarget = candidates.get(Math.floorMod(boundaryIndexSeed, candidates.size()));
            PlayerStatefulContext.ClockAdvanceResult res = sut.advanceClockTo(chosenTarget);
            return ActionOutcome.ok("clock->" + res.getNewEpochMillis() + " (offset=" + offsetMillis + "ms)", res);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            PlayerStatefulContext.ClockAdvanceResult res = sutOutcome.getPayload();
            if (res != null) {
                model.onClockAdvanced(res.getOldEpochMillis(), res.getNewEpochMillis(),
                        res.getOldNaturalDay(), res.getNewNaturalDay(),
                        res.getOldBusinessDay5(), res.getNewBusinessDay5());
            }
        }
    }

    private static final class FlushAndColdReloadAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        @Override
        public String name() {
            return "EvilFlushAndColdReload";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_FLUSH_AND_COLD_RELOAD;
        }

        @Override
        public String describe() {
            return "EvilFlushAndColdReload(CborSnappy compress->decompress & replace Player)";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) {
            sut.flushAndColdReload();
            return ActionOutcome.ok("coldReloaded playerId=" + sut.getPlayerId());
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            model.onColdReloaded();
        }
    }

    private static final class DisconnectAndReloginAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        @Override
        public String name() {
            return "EvilDisconnectAndRelogin";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_DISCONNECT_AND_RELOGIN;
        }

        @Override
        public String describe() {
            return "EvilDisconnectAndRelogin(refresh + LoginFinish + onLogin)";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) {
            PlayerStatefulContext.ReloginResult res = sut.simulateDisconnectAndRelogin();
            return ActionOutcome.ok(
                    "relogin(dayRefreshed=" + res.isNaturalDayRefreshed()
                            + ", day5Refreshed=" + res.isBusinessDay5Refreshed() + ")",
                    res);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            PlayerStatefulContext.ReloginResult res = sutOutcome.getPayload();
            if (res != null) {
                model.onRelogin(res.getCurrentNaturalDay(), res.getCurrentBusinessDay5(),
                        res.isNaturalDayRefreshed(), res.isBusinessDay5Refreshed());
            }
        }
    }

    private static final class ReplayLastBusinessAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        private final PlayerStatefulTestBase<M> ownerSuite;
        private final StatefulAction<PlayerStatefulContext, M> target;
        private final PlayerStatefulContext.LastProtocolCall capturedProtoCall;
        private final AtomicReference<LastBusinessRecord<M>> lastBusinessActionRef;

        ReplayLastBusinessAction(PlayerStatefulTestBase<M> ownerSuite,
                                 StatefulAction<PlayerStatefulContext, M> target,
                                 PlayerStatefulContext.LastProtocolCall capturedProtoCall,
                                 AtomicReference<LastBusinessRecord<M>> lastBusinessActionRef) {
            this.ownerSuite = ownerSuite;
            this.target = target;
            this.capturedProtoCall = capturedProtoCall;
            this.lastBusinessActionRef = lastBusinessActionRef;
        }

        @Override
        public String name() {
            return "EvilReplayLastProtocol";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_REPLAY_LAST_PROTOCOL;
        }

        @Override
        public String describe() {
            StatefulAction<PlayerStatefulContext, M> effective =
                    this.lastExecutedTarget != null ? this.lastExecutedTarget : target;
            return "EvilReplayLastProtocol[" + effective.describe() + "]";
        }

        @Override
        public boolean canApply(M model) {
            LastBusinessRecord<M> currentLast = lastBusinessActionRef.get();
            if (currentLast != null && matchesReplayTarget(currentLast.action)) {
                return currentLast.action.canApply(model);
            }
            return target.canApply(model);
        }

        private StatefulAction<PlayerStatefulContext, M> lastExecutedTarget;

        private boolean matchesReplayTarget(StatefulAction<PlayerStatefulContext, M> candidate) {
            return candidate == target || (candidate != null && target.name().equals(candidate.name()));
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) throws Exception {
            this.lastExecutedTarget = null;
            LastBusinessRecord<M> currentLast = lastBusinessActionRef.get();
            if (currentLast == null || !matchesReplayTarget(currentLast.action)) {
                return ActionOutcome.skipped("目标业务动作不在当前执行链末尾（可能已被坍缩删除），跳过协议重放");
            }
            // 当末尾动作并非原始 target 实例（如 Stage 2/3 删除原动作后落到同名复合动作，或 Stage 4 坍缩替换参数）时，
            // 仅可使用当前末尾动作自身捕获的协议快照，严禁错拿原 target 的 capturedProtoCall 跨动作错配导致 SUT/模型失步
            PlayerStatefulContext.LastProtocolCall effectiveProto =
                    currentLast.action == target
                            ? (currentLast.capturedProtoCall != null ? currentLast.capturedProtoCall : capturedProtoCall)
                            : currentLast.capturedProtoCall;
            if (currentLast.action != target && effectiveProto == null && capturedProtoCall != null) {
                return ActionOutcome.skipped("当前末尾同名动作未捕获单包协议快照，跳过防跨动作协议错配");
            }
            this.lastExecutedTarget = currentLast.action;
            return ownerSuite.replayBusinessActionOnSut(sut, currentLast.action, effectiveProto);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            StatefulAction<PlayerStatefulContext, M> effectiveTarget =
                    this.lastExecutedTarget != null ? this.lastExecutedTarget : target;
            effectiveTarget.applyToModelAndVerifyOutcome(model, sutOutcome);
        }
    }

    private static final class SeasonReopenWithOldDataAction<M extends ShadowModel>
            implements StatefulAction<PlayerStatefulContext, M> {
        private final PlayerStatefulTestBase<M> ownerSuite;
        private final AtomicInteger seasonStepCounter;
        private final int plannedNextSeason;
        private volatile Boolean lastRequestColdReload;

        SeasonReopenWithOldDataAction(PlayerStatefulTestBase<M> ownerSuite, AtomicInteger seasonStepCounter, int plannedNextSeason) {
            this.ownerSuite = ownerSuite;
            this.seasonStepCounter = seasonStepCounter;
            this.plannedNextSeason = plannedNextSeason;
        }

        @Override
        public String name() {
            return "EvilSeasonReopenWithOldData";
        }

        @Override
        public ActionKind kind() {
            return ActionKind.EVIL_ADVANCE_TIME_BOUNDARY;
        }

        @Override
        public String describe() {
            return "EvilSeasonReopenWithOldData(targetSeason=" + plannedNextSeason
                    + ", requestColdReload=" + (lastRequestColdReload != null ? lastRequestColdReload : "?") + ")";
        }

        @Override
        public ActionOutcome applyToSut(PlayerStatefulContext sut) throws Exception {
            int nextSeason = Math.max(plannedNextSeason, seasonStepCounter.get() + 1);
            SeasonReopenResult res = ownerSuite.simulateSeasonReopenWithOldData(sut, nextSeason);
            if (res == null) {
                return ActionOutcome.skipped("当前状态不支持跨期重开");
            }
            this.lastRequestColdReload = res.requestColdReload();
            seasonStepCounter.set(nextSeason);
            if (res.requestColdReload()) {
                sut.flushAndColdReload();
            }
            return ActionOutcome.ok(
                    "seasonReopen(" + res.previousSeasonId() + "->" + res.nextSeasonId()
                            + ", coldReload=" + res.requestColdReload() + ")",
                    res);
        }

        @Override
        public void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome) {
            SeasonReopenResult res = sutOutcome.getPayload();
            if (res != null) {
                ownerSuite.onModelSeasonReopened(model, res);
                if (res.requestColdReload()) {
                    model.onColdReloaded();
                }
            }
        }
    }
}
