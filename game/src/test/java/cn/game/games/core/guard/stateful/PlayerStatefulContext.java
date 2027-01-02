package cn.game.games.core.guard.stateful;

import java.lang.reflect.Array;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.Assertions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * 面向本 Java 游戏服务端的有状态属性测试沙盒上下文。
 * <p>
 * 统一封装：
 * <ul>
 *   <li>免落盘隔离沙盒玩家（{@code >= 900_000_000_000L}）的创建、邮箱串行域绑定与 {@link #close()} 零残留释放；</li>
 *   <li>确定性虚拟时钟锚定与单调推进（跨 {@code 00:00} 自然日、跨 {@code 05:00} 业务日、精准边界毫秒 {@code T-1/T/T+1}）；</li>
 *   <li>真实 {@link CborSnappyUtil} 主表快照刷盘与内存 {@link Player} 实例冷重载替换；</li>
 *   <li>模拟断线重登（{@code PlayerHelper.refresh} + {@code LoginFinish} + {@code onLogin}）；</li>
 *   <li>协议模拟调用捕获与原样重放（供 {@link ActionKind#EVIL_REPLAY_LAST_PROTOCOL} 使用）。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class PlayerStatefulContext implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PlayerStatefulContext.class);

    /**
     * 进程级互斥锁：串行化对全局 {@code DateUtil} 虚拟时钟、{@code Rnd} 可控随机源与默认沙盒玩家号段的独占占用，
     * 防止 JUnit 5 并行执行时不同试验互相污染全局时钟/随机流或互毁同 ID 沙盒玩家（同线程重入安全）。
     */
    private static final ReentrantLock GLOBAL_STATE_LOCK = new ReentrantLock();

    /**
     * 暴露进程级全局状态互斥锁供同进程确定性重放基座共享，防止并发互踩时钟/随机源。
     *
     * @return 全局状态互斥锁
     */
    public static ReentrantLock globalStateLock() {
        return GLOBAL_STATE_LOCK;
    }

    /** 记录当前线程内正在活跃占用的沙盒玩家 ID，禁止同线程对同一 playerId 嵌套构造导致外层活跃玩家被销毁 */
    private static final ThreadLocal<Set<Long>> ACTIVE_THREAD_PLAYER_IDS = ThreadLocal.withInitial(HashSet::new);

    /**
     * 最近一次捕获的业务协议请求快照（深拷贝不可变载荷，供“连续重发上一条协议”恶魔动作原样重放）。
     */
    public static final class LastProtocolCall {
        private final int msgId;
        private final Map<String, Object> payload;

        public LastProtocolCall(int msgId, Map<String, Object> payload) {
            this.msgId = msgId;
            this.payload = payload != null
                    ? deepCopyUnmodifiableMap(payload)
                    : Collections.emptyMap();
        }

        public int getMsgId() {
            return msgId;
        }

        public Map<String, Object> getPayload() {
            return deepCopyUnmodifiableMap(payload);
        }
    }

    /**
     * 虚拟时钟推进结果记录，用于同步驱动 {@link ShadowModel}。
     */
    public static final class ClockAdvanceResult {
        private final long oldEpochMillis;
        private final long newEpochMillis;
        private final int oldNaturalDay;
        private final int newNaturalDay;
        private final int oldBusinessDay5;
        private final int newBusinessDay5;
        private final boolean refreshEventFired;

        public ClockAdvanceResult(long oldEpochMillis, long newEpochMillis,
                                  int oldNaturalDay, int newNaturalDay,
                                  int oldBusinessDay5, int newBusinessDay5,
                                  boolean refreshEventFired) {
            this.oldEpochMillis = oldEpochMillis;
            this.newEpochMillis = newEpochMillis;
            this.oldNaturalDay = oldNaturalDay;
            this.newNaturalDay = newNaturalDay;
            this.oldBusinessDay5 = oldBusinessDay5;
            this.newBusinessDay5 = newBusinessDay5;
            this.refreshEventFired = refreshEventFired;
        }

        public long getOldEpochMillis() {
            return oldEpochMillis;
        }

        public long getNewEpochMillis() {
            return newEpochMillis;
        }

        public int getOldNaturalDay() {
            return oldNaturalDay;
        }

        public int getNewNaturalDay() {
            return newNaturalDay;
        }

        public int getOldBusinessDay5() {
            return oldBusinessDay5;
        }

        public int getNewBusinessDay5() {
            return newBusinessDay5;
        }

        public boolean isRefreshEventFired() {
            return refreshEventFired;
        }
    }

    /**
     * 模拟断线重登执行结果。
     */
    public static final class ReloginResult {
        private final int currentNaturalDay;
        private final int currentBusinessDay5;
        private final boolean naturalDayRefreshed;
        private final boolean businessDay5Refreshed;

        public ReloginResult(int currentNaturalDay, int currentBusinessDay5,
                             boolean naturalDayRefreshed, boolean businessDay5Refreshed) {
            this.currentNaturalDay = currentNaturalDay;
            this.currentBusinessDay5 = currentBusinessDay5;
            this.naturalDayRefreshed = naturalDayRefreshed;
            this.businessDay5Refreshed = businessDay5Refreshed;
        }

        public int getCurrentNaturalDay() {
            return currentNaturalDay;
        }

        public int getCurrentBusinessDay5() {
            return currentBusinessDay5;
        }

        public boolean isNaturalDayRefreshed() {
            return naturalDayRefreshed;
        }

        public boolean isBusinessDay5Refreshed() {
            return businessDay5Refreshed;
        }
    }

    private final long playerId;
    private final long trialSeed;
    private final boolean previousMuted;
    private final long previousTimeOffsetMillis;
    private final Map<String, Object> previousRndStatus;
    private Player currentPlayer;
    private long virtualClockMillis;
    private LastProtocolCall lastProtocolCall;
    private long protocolInvokeSeq;
    private final List<Long> registeredTimeBoundaries = new ArrayList<>();
    /** 供纯测试夹具 BasePlayerModule（未扫描入 Player.allModuleClass）同步接受真实 CBOR 冷重载的扩展槽位 */
    private final Map<String, BasePlayerModule> extraColdReloadModules = new LinkedHashMap<>();
    /** 独立分表模块冷重载数据源（如 MailModule -> 仿真分表持久化行），冷重载时走真实 loadFromDb 链路 */
    private final Map<Class<? extends BasePlayerModule>, java.util.function.Supplier<List<?>>> standaloneTableRehydrators = new LinkedHashMap<>();
    /** 多独立分表模块冷重载数据提供器：返回按 defaultDbMapperClass() 顺序排列的各表结果列表 */
    private final Map<Class<? extends BasePlayerModule>, java.util.function.Supplier<List<Object>>> multiTableRehydrators = new LinkedHashMap<>();
    /** 声明在冷重载/重登生命周期中严禁吞没任何异常的目标生产模块类集合 */
    private final Set<Class<? extends BasePlayerModule>> strictModuleClasses = new LinkedHashSet<>();
    /** 声明在离线重登事件分发中严禁吞没异常的伴生 Helper / 业务协作类集合 */
    private final Set<Class<?>> strictHelperClasses = new LinkedHashSet<>();
    private final Map<String, Object> attributes = new LinkedHashMap<>();
    private boolean closed;

    /**
     * 创建并初始化一个干净的沙盒玩家有状态测试上下文。
     *
     * @param preferredPlayerId 期望的沙盒玩家 ID（自动对齐到 {@code >= 900_000_000_000L}）
     * @param moduleId 目标模块号
     * @param trialSeed 当前试验 64 位种子
     * @param baseClockEpochMillis 确定性初始虚拟时钟毫秒时间戳
     */
    public PlayerStatefulContext(long preferredPlayerId, int moduleId, long trialSeed, long baseClockEpochMillis) {
        this.playerId = preferredPlayerId >= PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN
                ? preferredPlayerId
                : PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + Math.max(1000L, Math.abs(preferredPlayerId % 1_000_000L));
        this.trialSeed = trialSeed;

        GLOBAL_STATE_LOCK.lock();
        boolean lockTransferred = false;
        boolean globalStateMutated = false;
        boolean playerIdClaimed = false;
        try {
            Set<Long> activeIds = ACTIVE_THREAD_PLAYER_IDS.get();
            if (!activeIds.isEmpty()) {
                String code = activeIds.contains(this.playerId)
                        ? "NESTED_SAME_PLAYER_ID_FORBIDDEN"
                        : "NESTED_CONTEXT_FORBIDDEN";
                throw new IllegalStateException(
                        code + ": 严禁在同一线程内嵌套构造 PlayerStatefulContext（当前活跃 playerIds="
                                + activeIds + "，新 playerId=" + this.playerId
                                + "），否则会破坏进程全局 DateUtil/Rnd 隔离或销毁外层活跃沙盒玩家");
            }
            if (DateUtil.isFixedClockActive()) {
                throw new IllegalStateException(
                        "EXTERNAL_FIXED_CLOCK_ACTIVE: 检测到外部固定时钟处于激活态，禁止构造偏移时钟模式的 PlayerStatefulContext");
            }
            this.previousMuted = SandboxExecutionGuard.isSandboxThreadMuted();
            this.previousTimeOffsetMillis = DateUtil.getTimeOffsetMillis();
            this.previousRndStatus = Rnd.getControlledRandomStatus();
            if (this.previousRndStatus != null && "SEQUENCE".equals(this.previousRndStatus.get("mode"))) {
                throw new IllegalStateException(
                        "UNSUPPORTED_PRIOR_RND_MODE: 检测到调用前 Rnd 处于 SEQUENCE 受控模式，为避免破坏预设随机序列，"
                                + "请先调用 Rnd.resetControlledRandom() 或改用 SEED 模式后再构造 PlayerStatefulContext");
            }

            RunMode runMode = ServerContext.getInstance().getRunMode();
            if (runMode == RunMode.PRODUCTION || runMode == RunMode.PRESSURE) {
                throw new IllegalStateException(
                        "PRODUCTION_MODE_FORBIDDEN: " + runMode + " 模式下严禁创建沙盒测试角色");
            }

            // 1. 锚定虚拟时钟与可控随机源，保证试验起点完全确定
            globalStateMutated = true;
            this.virtualClockMillis = baseClockEpochMillis;
            syncVirtualClockToDateUtil();
            Rnd.setControlledRandomSeed(trialSeed ^ 0x5EEDBEEFL);
            SandboxExecutionGuard.setSandboxThreadMuted(true);

            // 2. 若存在同 ID 旧残留先强制销毁，确保全新冷启动
            Player stale = PlayerManager.getInstance().getPlayer(this.playerId);
            if (stale != null) {
                SandboxExecutionGuard.releaseSandboxPlayer(stale);
            }

            // 3. 创建全新单次初始化沙盒玩家（避免 SandboxExecutionGuard 重复调用 initPlayerModule 导致 eventBus 残留幽灵模块）
            this.currentPlayer = createCleanSandboxPlayer(this.playerId, moduleId);
            ACTIVE_THREAD_PLAYER_IDS.get().add(this.playerId);
            playerIdClaimed = true;
            lockTransferred = true;
        } catch (Throwable t) {
            if (playerIdClaimed) {
                releaseActiveThreadPlayerId(this.playerId);
            }
            if (globalStateMutated) {
                try {
                    restoreGlobalState();
                } catch (Throwable restoreErr) {
                    if (restoreErr != t) {
                        t.addSuppressed(restoreErr);
                    }
                }
            }
            if (!lockTransferred) {
                GLOBAL_STATE_LOCK.unlock();
            }
            throw t;
        }
    }

    public long getPlayerId() {
        return playerId;
    }

    public long getTrialSeed() {
        return trialSeed;
    }

    /**
     * 获取当前在内存中的活跃 {@link Player} 实例（注意：{@link #flushAndColdReload()} 后引用会切换为全新对象）。
     *
     * @return 当前活跃玩家实例
     */
    public Player getPlayer() {
        return currentPlayer;
    }

    /**
     * 返回当前锚定的虚拟时钟毫秒时间戳，并同步刷新 {@link DateUtil} 偏移量消除墙钟漂移。
     *
     * @return 当前虚拟时间戳（毫秒）
     */
    public long currentVirtualTimeMillis() {
        syncVirtualClockToDateUtil();
        return virtualClockMillis;
    }

    /**
     * 获取当前虚拟时钟对应的自然日编号（{@code DateUtil.getDay()}）。
     *
     * @return 自然日编号
     */
    public int currentNaturalDay() {
        syncVirtualClockToDateUtil();
        return DateUtil.getDay();
    }

    /**
     * 获取当前虚拟时钟对应的 05:00 业务日编号（{@code DateUtil.getDayCustom()}）。
     *
     * @return 05:00 业务日编号
     */
    public int currentBusinessDay5() {
        syncVirtualClockToDateUtil();
        return DateUtil.getDayCustom();
    }

    private volatile java.util.function.LongConsumer ownedFixedClockUpdater;

    /**
     * 供绑定的 {@code HostClockAndRngAdapter} 注入协同固定时钟更新回调（传入 {@code null} 表示解绑），
     * 确保 {@link #syncVirtualClockToDateUtil()} 既不误报外部固定时钟冲突，也能将虚拟时钟推进同步写入固定时钟锚点。
     */
    public void setOwnedFixedClockUpdater(java.util.function.LongConsumer updater) {
        this.ownedFixedClockUpdater = updater;
    }

    /**
     * @deprecated 请改用 {@link #setOwnedFixedClockUpdater(java.util.function.LongConsumer)}
     */
    @Deprecated
    public void setOwnedFixedClockActive(boolean active) {
        this.ownedFixedClockUpdater = active ? (ignored -> {}) : null;
    }

    /**
     * 将 {@link DateUtil} 偏移量重新对齐到当前虚拟时钟锚点，消除单测执行期间数毫秒墙钟漂移对边界毫秒校验的干扰。
     */
    public void syncVirtualClockToDateUtil() {
        if (DateUtil.isFixedClockActive()) {
            java.util.function.LongConsumer updater = this.ownedFixedClockUpdater;
            if (updater != null) {
                updater.accept(this.virtualClockMillis);
                return;
            }
            throw new IllegalStateException(
                    "EXTERNAL_FIXED_CLOCK_ACTIVE: 检测到外部固定时钟激活，PlayerStatefulContext 偏移时钟同步已被阻断");
        }
        long wallNow = System.currentTimeMillis();
        DateUtil.setTimeOffsetMillis(virtualClockMillis - wallNow);
    }

    /**
     * 供时钟适配器在切换/释放固定时钟时同步对齐虚拟时钟锚点，防止退出固定时钟后时间倒退。
     *
     * @param epochMillis 最新有效时间戳（毫秒）
     */
    public void syncVirtualClockAnchor(long epochMillis) {
        this.virtualClockMillis = epochMillis;
    }

    /**
     * 注册业务时间边界时间戳（如活动结束时间、礼包过期时间），供 {@link ActionKind#EVIL_ADVANCE_TIME_BOUNDARY}
     * 轰炸 {@code T-500ms / T / T+1ms}。
     * <p>
     * 注：受宿主 {@code DateUtil} 偏移式时钟（{@code System.currentTimeMillis() + offsetMillis}，非冻结时钟）机制限制，
     * 前边界采用 {@code T-500ms} 防止跨毫秒量化假红，精确 {@code T}（{@code offset=0ms}）为尽力对齐。
     * </p>
     *
     * @param boundaryEpochMillis 边界毫秒时间戳
     */
    public void registerTimeBoundary(long boundaryEpochMillis) {
        if (!registeredTimeBoundaries.contains(boundaryEpochMillis)) {
            registeredTimeBoundaries.add(boundaryEpochMillis);
            Collections.sort(registeredTimeBoundaries);
        }
    }

    public List<Long> getRegisteredTimeBoundaries() {
        return Collections.unmodifiableList(registeredTimeBoundaries);
    }

    /**
     * 挂接测试夹具专用的 {@link BasePlayerModule}（未注册在生产 {@code Player.allModuleClass} 中），
     * 使其在 {@link #flushAndColdReload()} 期间同步经历真实的 {@link CborSnappyUtil} 序列化与反序列化冷重建。
     *
     * @param key 模块键名
     * @param module 夹具模块实例
     * @param <T> 模块类型
     * @return 已绑定的模块实例
     */
    public <T extends BasePlayerModule> T registerExtraModule(String key, T module) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(module, "module");
        runInMailbox(player -> {
            MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> module.initDefault(player));
            extraColdReloadModules.put(key, module);
        });
        return module;
    }

    /**
     * 获取当前最新的扩展测试夹具模块实例（{@link #flushAndColdReload()} 后自动指向冷反序列化产生的新实例）。
     *
     * @param key 模块键名
     * @param type 期望类型
     * @param <T> 模块类型
     * @return 最新模块实例
     */
    public <T extends BasePlayerModule> T getExtraModule(String key, Class<T> type) {
        BasePlayerModule m = extraColdReloadModules.get(key);
        return m == null ? null : type.cast(m);
    }

    /**
     * 声明被测目标生产模块类：在冷重载 {@code initFromDbAfter()} 与断线重登 {@code onLogin()} 阶段
     * 严禁吞没该模块抛出的任何异常，防止离线容错掩盖真实持久化/重登缺陷。
     *
     * @param moduleClass 被测生产模块类
     */
    public void registerStrictTargetModule(Class<? extends BasePlayerModule> moduleClass) {
        Objects.requireNonNull(moduleClass, "moduleClass");
        strictModuleClasses.add(moduleClass);
    }

    /**
     * 声明与目标模块伴生的 Helper / 协作类：在离线重登事件分发链路中，
     * 若异常栈帧途经该类或其内部类，同样严禁静默吞没。
     *
     * @param helperClass 伴生协作类
     */
    /**
     * 为独立分表模块注册冷重载持久化数据源，使 {@link #flushAndColdReload()} 在冷重建新实例时
     * 执行真实 {@code BasePlayerModule#loadFromDb}（含 {@code initFromDb} 与 {@code initFromDbAfter}）。
     *
     * @param moduleClass           独立分表模块类（如 {@code MailModule.class}）
     * @param persistedRowsSupplier 仿真分表冷读行提供器
     */
    public void registerStandaloneTableRehydrator(
            Class<? extends BasePlayerModule> moduleClass,
            java.util.function.Supplier<List<?>> persistedRowsSupplier) {
        Objects.requireNonNull(moduleClass, "moduleClass");
        Objects.requireNonNull(persistedRowsSupplier, "persistedRowsSupplier");
        standaloneTableRehydrators.put(moduleClass, persistedRowsSupplier);
    }

    /**
     * 为多独立分表模块（如 {@code FriendModule} 含 Friend + FriendApplication 两张表）注册仿真冷重载提供器。
     *
     * @param moduleClass          目标模块类
     * @param perTableResultsBatch 按 {@code defaultDbMapperClass()} 顺序返回的各表查询结果
     */
    public void registerMultiTableRehydrator(
            Class<? extends BasePlayerModule> moduleClass,
            java.util.function.Supplier<List<Object>> perTableResultsBatch) {
        Objects.requireNonNull(moduleClass, "moduleClass");
        Objects.requireNonNull(perTableResultsBatch, "perTableResultsBatch");
        multiTableRehydrators.put(moduleClass, perTableResultsBatch);
    }

    public void registerStrictHelperClass(Class<?> helperClass) {
        Objects.requireNonNull(helperClass, "helperClass");
        strictHelperClasses.add(helperClass);
    }

    public void putAttribute(String key, Object value) {
        attributes.put(key, value);
    }

    @SuppressWarnings("unchecked")
    public <T> T getAttribute(String key) {
        return (T) attributes.get(key);
    }

    /**
     * 在当前沙盒玩家的 {@link MailboxExecutionScope} 串行域内执行操作。
     *
     * @param action 操作回调
     */
    public void runInMailbox(Consumer<Player> action) {
        Objects.requireNonNull(action, "action");
        if (!DateUtil.isFixedClockActive()) {
            syncVirtualClockToDateUtil();
        }
        Long currentEntityId = MailboxExecutionScope.currentEntityId();
        if (currentEntityId != null && currentEntityId.longValue() == playerId
                && MailboxExecutionScope.currentExemption() == null) {
            action.accept(currentPlayer);
        } else {
            MailboxExecutionScope.runWithEntity(playerId, () -> action.accept(currentPlayer));
        }
    }

    /**
     * 在当前沙盒玩家的 {@link MailboxExecutionScope} 串行域内执行查询或计算并返回结果。
     *
     * @param action 计算回调
     * @param <T> 返回类型
     * @return 计算结果
     */
    public <T> T callInMailbox(Function<Player, T> action) {
        Objects.requireNonNull(action, "action");
        if (!DateUtil.isFixedClockActive()) {
            syncVirtualClockToDateUtil();
        }
        Long currentEntityId = MailboxExecutionScope.currentEntityId();
        if (currentEntityId != null && currentEntityId.longValue() == playerId
                && MailboxExecutionScope.currentExemption() == null) {
            return action.apply(currentPlayer);
        }
        try {
            return MailboxExecutionScope.callWithEntity(playerId, () -> action.apply(currentPlayer));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("邮箱内执行回调失败 playerId=" + playerId, e);
        }
    }

    /**
     * 通过正式协议分发入口调用业务协议，并深拷贝记录请求快照供“连续重发上一条协议”恶魔动作使用。
     *
     * @param msgId Protobuf 请求协议号
     * @param payload 请求参数字典
     * @return 结构化执行结果
     */
    public ActionOutcome invokeProto(int msgId, Map<String, Object> payload) {
        return invokeProtoWithDispatcher(msgId, payload,
                dispatchCopy -> InProcessAcceptanceKit.invokeProto(playerId, msgId, dispatchCopy));
    }

    ActionOutcome invokeProtoWithDispatcher(int msgId, Map<String, Object> payload,
                                            Function<Map<String, Object>, Map<String, Object>> dispatcher) {
        syncVirtualClockToDateUtil();
        LastProtocolCall snapshot = new LastProtocolCall(msgId, payload);
        Map<String, Object> dispatchCopy = deepCopyMutableMap(snapshot.getPayload());
        Map<String, Object> res = dispatcher.apply(dispatchCopy);
        this.lastProtocolCall = snapshot;
        this.protocolInvokeSeq++;
        return ActionOutcome.fromProtocolResponse(res);
    }

    public boolean hasLastProtocolCall() {
        return lastProtocolCall != null;
    }

    public LastProtocolCall getLastProtocolCall() {
        return lastProtocolCall;
    }

    /**
     * 返回本上下文内通过 {@link #invokeProto(int, Map)} 成功发起协议调用的单调递增序号。
     *
     * @return 协议调用计数
     */
    public long getProtocolInvokeSeq() {
        return protocolInvokeSeq;
    }

    /**
     * 原样重发最近一次捕获的业务协议请求。
     *
     * @return 重发协议结果（若尚无历史请求返回跳过结果）
     */
    public ActionOutcome replayLastProtocol() {
        if (lastProtocolCall == null) {
            return ActionOutcome.skipped("尚无历史业务协议可重放");
        }
        return replayProtocolCall(lastProtocolCall);
    }

    /**
     * 使用指定不可变协议快照发起原样重放（防坍缩删步或混合动作场景下的协议错位）。
     *
     * @param call 目标协议调用快照
     * @return 重放结果
     */
    public ActionOutcome replayProtocolCall(LastProtocolCall call) {
        if (call == null) {
            return ActionOutcome.skipped("目标协议快照为空");
        }
        syncVirtualClockToDateUtil();
        Map<String, Object> dispatchCopy = deepCopyMutableMap(call.getPayload());
        Map<String, Object> res = InProcessAcceptanceKit.invokeProto(playerId, call.getMsgId(), dispatchCopy);
        return ActionOutcome.fromProtocolResponse(res);
    }

    /**
     * 将虚拟时钟单调推进至目标时间戳（若目标时间不晚于当前锚点则不回退时间）。
     *
     * @param targetEpochMillis 目标毫秒时间戳
     * @return 推进前后时间与日期快照
     */
    public ClockAdvanceResult advanceClockTo(long targetEpochMillis) {
        syncVirtualClockToDateUtil();
        long oldMillis = this.virtualClockMillis;
        int oldNaturalDay = DateUtil.getDay();
        int oldBusinessDay5 = DateUtil.getDayCustom();

        long effectiveTarget = Math.max(oldMillis, targetEpochMillis);
        this.virtualClockMillis = effectiveTarget;
        syncVirtualClockToDateUtil();

        int newNaturalDay = DateUtil.getDay();
        int newBusinessDay5 = DateUtil.getDayCustom();
        return new ClockAdvanceResult(oldMillis, effectiveTarget, oldNaturalDay, newNaturalDay,
                oldBusinessDay5, newBusinessDay5, false);
    }

    /**
     * 推进虚拟时钟越过下一个 {@code 00:00} 自然日边界（停在次日 {@code 00:00:05}，有意位于 {@code 05:00} 业务日之前）。
     *
     * @param fireRefreshDayEvent true 表示触发 {@link PlayerHelper#refreshDay(Player)}（派发 {@code NewDay}）；
     *                            false 表示故意不调刷新以逼出“跨自然日未查直接写”懒重置缺陷
     * @return 时钟推进结果
     */
    public ClockAdvanceResult advanceAcrossMidnight(boolean fireRefreshDayEvent) {
        syncVirtualClockToDateUtil();
        long oldMillis = this.virtualClockMillis;
        int oldNaturalDay = DateUtil.getDay();
        int oldBusinessDay5 = DateUtil.getDayCustom();

        ZoneId zone = DateUtil.currentZoneId();
        LocalDate nextDate = Instant.ofEpochMilli(oldMillis).atZone(zone).toLocalDate().plusDays(1);
        long nextMidnightPlus5s = nextDate.atTime(0, 0, 5).atZone(zone).toInstant().toEpochMilli();

        this.virtualClockMillis = Math.max(oldMillis + 1000L, nextMidnightPlus5s);
        syncVirtualClockToDateUtil();

        if (fireRefreshDayEvent) {
            runInMailbox(player -> PlayerWriteGuard.run(player, () -> PlayerHelper.refreshDay(player)));
        }

        int newNaturalDay = DateUtil.getDay();
        int newBusinessDay5 = DateUtil.getDayCustom();
        return new ClockAdvanceResult(oldMillis, this.virtualClockMillis, oldNaturalDay, newNaturalDay,
                oldBusinessDay5, newBusinessDay5, fireRefreshDayEvent);
    }

    /**
     * 推进虚拟时钟越过下一个 {@code 05:00} 业务日边界（停在目标日 {@code 05:00:05}）。
     * 若当前时间位于 {@code 00:00~04:59}，则推进至当日 {@code 05:00:05}；否则推进至次日 {@code 05:00:05}。
     *
     * @param fireRefreshFiveDayEvent true 表示触发 {@link PlayerHelper#refreshFiveDay(Player)}（派发 {@code NewDay5}）；
     *                                false 表示故意不调刷新以检验 05:00 懒重置自愈
     * @return 时钟推进结果
     */
    public ClockAdvanceResult advanceAcrossDay5(boolean fireRefreshFiveDayEvent) {
        syncVirtualClockToDateUtil();
        long oldMillis = this.virtualClockMillis;
        int oldNaturalDay = DateUtil.getDay();
        int oldBusinessDay5 = DateUtil.getDayCustom();

        ZoneId zone = DateUtil.currentZoneId();
        LocalDateTime nowDt = Instant.ofEpochMilli(oldMillis).atZone(zone).toLocalDateTime();
        LocalDate targetDate = nowDt.getHour() < 5 ? nowDt.toLocalDate() : nowDt.toLocalDate().plusDays(1);
        long targetDay5Plus5s = targetDate.atTime(5, 0, 5).atZone(zone).toInstant().toEpochMilli();

        this.virtualClockMillis = Math.max(oldMillis + 1000L, targetDay5Plus5s);
        syncVirtualClockToDateUtil();

        if (fireRefreshFiveDayEvent) {
            runInMailbox(player -> PlayerWriteGuard.run(player, () -> PlayerHelper.refreshFiveDay(player)));
        }

        int newNaturalDay = DateUtil.getDay();
        int newBusinessDay5 = DateUtil.getDayCustom();
        return new ClockAdvanceResult(oldMillis, this.virtualClockMillis, oldNaturalDay, newNaturalDay,
                oldBusinessDay5, newBusinessDay5, fireRefreshFiveDayEvent);
    }

    /**
     * 执行真实 CBOR+Snappy 刷盘快照并销毁原内存 {@link Player}，从冷读二进制字节流重建全新 {@link Player} 替换进 {@link PlayerManager}。
     * 同时对通过 {@link #registerExtraModule(String, BasePlayerModule)} 挂载的测试夹具模块执行同样的 CBOR 冷读往返，
     * 精准捕获误标 {@code transient} / {@code @JsonIgnore} 或未进入保存链的持久化缺陷。
     *
     * @return 冷重载产生的新 {@link Player} 实例（严格满足 {@code newPlayer != oldPlayer}）
     */
    public Player flushAndColdReload() {
        syncVirtualClockToDateUtil();
        return callInMailbox(oldPlayer -> {
            PlayerData source = oldPlayer.getData();
            byte[] mainModulesBytes;
            byte[] extraModulesBytes = null;

            try {
                mainModulesBytes = MailboxExecutionScope.callWithExemption(ExemptionReason.SAVE_SNAPSHOT, () -> {
                    source.beforeSave();
                    return CborSnappyUtil.compress(oldPlayer.getModules());
                });
                if (!extraColdReloadModules.isEmpty()) {
                    extraModulesBytes = MailboxExecutionScope.callWithExemption(ExemptionReason.SAVE_SNAPSHOT,
                            () -> CborSnappyUtil.compress(new LinkedHashMap<>(extraColdReloadModules)));
                }
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("冷重载压缩玩家模块快照失败 playerId=" + playerId, e);
            }

            PlayerData clonedData = copyPlayerDataFields(source, mainModulesBytes);
            Account savedAccount = oldPlayer.getAccount();

            // P2-02: 先确认 PlayerManager.deletePlayer 成功释放再销毁旧定时器与虚拟连接，避免 deletePlayer 返回 null 时残留半残实例
            Player deleted = PlayerManager.getInstance().deletePlayer(oldPlayer);
            if (deleted == null) {
                throw new IllegalStateException(
                        "COLD_RELOAD_DELETE_PLAYER_FAILED: PlayerManager.deletePlayer 返回 null（可能仍处于 paymentFrozen 或未决保存锁定），playerId="
                                + playerId);
            }
            // P1-1: 旧实例已从管理器删除后立即清空 currentPlayer，防止后续构造或注册异常导致悬空指针
            this.currentPlayer = null;
            oldPlayer.cancelAllTimer();
            if (oldPlayer.getGameClient() != null) {
                GameClientManager.getInstance().removeGameClient(
                        oldPlayer.getGameClient(), cn.game.core.net.client.LogoutType.ServerClose);
            }

            // 严格经 Player(PlayerData) -> initPlayerModule() -> CborSnappyUtil.decompress 冷反序列化重建
            Player reloaded = null;
            VirtualGameClient newClient = null;
            boolean clientRegistered = false;
            boolean playerRegistered = false;
            try {
                reloaded = new Player(clonedData);
                if (savedAccount != null) {
                    reloaded.setAccount(savedAccount);
                } else {
                    Account defaultAccount = new Account();
                    defaultAccount.sdkPayChannel = "0010";
                    defaultAccount.platform = 1;
                    defaultAccount.version = "";
                    defaultAccount.openid = "sandbox_openid_" + playerId;
                    reloaded.setAccount(defaultAccount);
                }
                reloaded.setOnline(true);
                reloaded.setIslogining(false);
                reloaded.setIslogouting(false);

                newClient = new VirtualGameClient(playerId);
                reloaded.setGameClient(newClient);
                GameClientManager.getInstance().addGameClientPlayer(newClient);
                clientRegistered = true;
                PlayerManager.getInstance().initAdd(reloaded);
                playerRegistered = true;
                Assertions.assertNotSame(oldPlayer, reloaded, "冷重载必须替换全新 Player 内存实例");
                // 立即同步 currentPlayer 引用，确保即使后续 initFromDbAfter 抛错，close() 也能正确释放新实例而非旧实例
                this.currentPlayer = reloaded;
            } catch (Throwable t) {
                this.currentPlayer = null;
                if (playerRegistered && reloaded != null) {
                    try {
                        SandboxExecutionGuard.releaseSandboxPlayer(reloaded);
                    } catch (Throwable cleanupErr) {
                        if (cleanupErr != t) {
                            t.addSuppressed(cleanupErr);
                        }
                    }
                } else {
                    if (clientRegistered && newClient != null) {
                        try {
                            GameClientManager.getInstance().removeGameClient(
                                    newClient, cn.game.core.net.client.LogoutType.ServerClose);
                        } catch (Throwable cleanupErr) {
                            if (cleanupErr != t) {
                                t.addSuppressed(cleanupErr);
                            }
                        }
                    }
                    // S3-09: 若在 new Player(clonedData) 或注册阶段失败，补清旧玩家在 SandboxExecutionGuard 中的条件绕过/公会/路由元数据
                    try {
                        SandboxExecutionGuard.releaseSandboxPlayer(oldPlayer);
                    } catch (Throwable cleanupErr) {
                        if (cleanupErr != t) {
                            t.addSuppressed(cleanupErr);
                        }
                    }
                }
                throw t;
            }

            final Player finalReloaded = reloaded;

            // P1-1: 本沙盒冷重载对全部模块（含独立表模块）均走 CBOR 往返反序列化而非生产 loadFromDb(listIterator)
            // （生产 loadFromDb 内部自行调用 initFromDbAfter），因此必须按 getModuleSorted() 对全部模块调用 initFromDbAfter()
            // 以恢复 MailModule.notice / BattleModule.battlesMap[*].player 等瞬态字段
            MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
                List<BasePlayerModule> loadedModules = finalReloaded.getModuleSorted();
                if (loadedModules != null) {
                    for (BasePlayerModule m : loadedModules) {
                        if (m != null) {
                            java.util.function.Supplier<List<Object>> multiRehydrator = multiTableRehydrators.get(m.getClass());
                            java.util.function.Supplier<List<?>> rehydrator = standaloneTableRehydrators.get(m.getClass());
                            if (multiRehydrator != null) {
                                List<Object> tableBatch = multiRehydrator.get();
                                List<cn.game.games.net.game.db.DbTask> dbTasks = new ArrayList<>();
                                m.initDbTasks(dbTasks);
                                m.loadFromDb((tableBatch != null ? tableBatch : new ArrayList<>()).listIterator());
                            } else if (rehydrator != null) {
                                List<?> persistedRows = rehydrator.get();
                                List<cn.game.games.net.game.db.DbTask> dbTasks = new ArrayList<>();
                                m.initDbTasks(dbTasks);
                                boolean singleRowByPk = !dbTasks.isEmpty()
                                        && cn.game.games.net.game.constant.MapperConstant.selectByPrimaryKey.equals(dbTasks.get(0).getMethod());
                                List<Object> tableBatch = new ArrayList<>(1);
                                if (singleRowByPk) {
                                    tableBatch.add(persistedRows != null && !persistedRows.isEmpty() ? persistedRows.get(0) : null);
                                } else {
                                    tableBatch.add(persistedRows != null ? persistedRows : new ArrayList<>());
                                }
                                m.loadFromDb(tableBatch.listIterator());
                            } else {
                                invokeInitFromDbAfter(m, isStrictModule(m));
                            }
                        }
                    }
                }
            });

            // 同步冷反序列化扩展夹具模块（纯测试夹具严禁吞异常，保持 LinkedHashMap 注册顺序）
            if (extraModulesBytes != null) {
                final byte[] bytesToRead = extraModulesBytes;
                Map<String, BasePlayerModule> restoredExtras;
                List<BasePlayerModule> initializedExtras = new ArrayList<>();
                try {
                    restoredExtras = MailboxExecutionScope.callWithExemption(
                            ExemptionReason.INIT_AND_LOAD, () -> {
                                Map<String, BasePlayerModule> decompressed = CborSnappyUtil.decompress(bytesToRead);
                                if (decompressed != null) {
                                    for (BasePlayerModule m : decompressed.values()) {
                                        if (m != null) {
                                            m.initDefault(finalReloaded);
                                            initializedExtras.add(m);
                                            m.initFromDbAfter();
                                        }
                                    }
                                }
                                return decompressed;
                            });
                } catch (Throwable t) {
                    for (BasePlayerModule m : initializedExtras) {
                        try {
                            if (m instanceof cn.game.games.core.event.PlayerEventHandler handler) { finalReloaded.getPlayerEventBus().unregister(handler); }
                        } catch (Throwable ignored) {
                            // 清理半初始化扩展夹具监听防事件总线残留幽灵实例
                        }
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    if (t instanceof Error err) {
                        throw err;
                    }
                    throw new RuntimeException("冷重载反序列化扩展夹具模块失败 playerId=" + playerId, t);
                }
                extraColdReloadModules.clear();
                if (restoredExtras != null) {
                    extraColdReloadModules.putAll(restoredExtras);
                }
            }

            return reloaded;
        });
    }

    /**
     * 模拟玩家断线并重新登录，严格对齐生产 {@link PlayerHelper#initAfterLogin(Player)} 顺序：
     * {@code LoginStart} → {@code setLoginDate} → {@link PlayerHelper#refresh(Player)} → {@code LoginFinish} → {@code LoginSuccess} → {@code onLogin()}，
     * 并在 {@code finally} 中确保复位 {@code islogining=false}。
     *
     * @return 重登刷新结果（报告本次重登是否实际触发了自然日或 05:00 业务日刷新）
     */
    public ReloginResult simulateDisconnectAndRelogin() {
        syncVirtualClockToDateUtil();
        return callInMailbox(player -> {
            int beforeDay = player.getData().getRefreshDay();
            int beforeFiveDay = player.getData().getRefreshFiveDay();

            // 模拟断线标记（严格对齐线上 PlayerData.offlineTime 毫秒口径）
            player.setOnline(false);
            player.getData().setOfflineTime(DateUtil.currentTimeMillis());

            // 模拟重连与登录刷新链路
            player.setOnline(true);
            player.setIslogining(true);
            player.setIslogouting(false);
            try {
                PlayerWriteGuard.run(player, () -> {
                    fireEventPreservingErrors(player, EventTypeEnum.LoginStart);
                    player.getData().setLoginDate(DateUtil.getStringDate());
                    PlayerHelper.refresh(player);
                    fireEventPreservingErrors(player, EventTypeEnum.LoginFinish);
                    fireEventPreservingErrors(player, EventTypeEnum.LoginSuccess);
                    List<BasePlayerModule> sortedModules = player.getModuleSorted();
                    if (sortedModules != null) {
                        for (BasePlayerModule module : sortedModules) {
                            if (module != null) {
                                invokeOnLogin(module, isStrictModule(module));
                            }
                        }
                    }
                    for (BasePlayerModule extra : extraColdReloadModules.values()) {
                        if (extra != null) {
                            extra.onLogin();
                        }
                    }
                });
            } finally {
                player.setIslogining(false);
            }

            int afterDay = player.getData().getRefreshDay();
            int afterFiveDay = player.getData().getRefreshFiveDay();
            return new ReloginResult(
                    DateUtil.getDay(),
                    DateUtil.getDayCustom(),
                    afterDay != beforeDay,
                    afterFiveDay != beforeFiveDay);
        });
    }

    /**
     * 解锁全部功能并配置常规等级前置条件，便捷复用于各业务状态机试验。
     *
     * @param level 等级
     * @param vipLevel VIP 等级
     * @param chapter 主线章节
     */
    public void satisfyFunctionsAndLevel(int level, int vipLevel, int chapter) {
        runInMailbox(player -> ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, level, vipLevel, chapter));
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Throwable releaseFailure = null;
        try {
            if (currentPlayer != null) {
                Player toRelease = currentPlayer;
                currentPlayer = null;
                SandboxExecutionGuard.releaseSandboxPlayer(toRelease);
            }
        } catch (Throwable t) {
            releaseFailure = t;
        } finally {
            extraColdReloadModules.clear();
            cn.game.games.core.guard.PlayerFlightRecorder.clearAllForPlayer(this.playerId);
            cn.game.games.core.guard.ProductionAssetFuse.removePlayerWindow(this.playerId);
            try {
                restoreGlobalState();
            } catch (Throwable restoreErr) {
                if (releaseFailure != null) {
                    if (restoreErr != releaseFailure) {
                        releaseFailure.addSuppressed(restoreErr);
                    }
                } else {
                    releaseFailure = restoreErr;
                }
            } finally {
                releaseActiveThreadPlayerId(this.playerId);
                if (GLOBAL_STATE_LOCK.isHeldByCurrentThread()) {
                    GLOBAL_STATE_LOCK.unlock();
                }
            }
        }
        if (releaseFailure != null) {
            if (releaseFailure instanceof Error e) {
                throw e;
            }
            ArchitectureInvariantError found = ArchitectureInvariantError.findInChain(releaseFailure);
            if (found != null) {
                throw found;
            }
            if (releaseFailure instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("释放状态机测试沙盒玩家失败 playerId=" + playerId, releaseFailure);
        }
    }

    private static void releaseActiveThreadPlayerId(long pid) {
        Set<Long> set = ACTIVE_THREAD_PLAYER_IDS.get();
        set.remove(pid);
        if (set.isEmpty()) {
            ACTIVE_THREAD_PLAYER_IDS.remove();
        }
    }

    private void restoreGlobalState() {
        if (previousTimeOffsetMillis == 0L) {
            DateUtil.resetTimeOffset();
        } else {
            DateUtil.setTimeOffsetMillis(previousTimeOffsetMillis);
        }
        restoreControlledRandom(previousRndStatus);
        SandboxExecutionGuard.setSandboxThreadMuted(previousMuted);
    }

    /**
     * 恢复构造前的受控随机源模式（注：在不侵入生产 {@code Rnd.java} 的边界下，
     * 对外层 {@code SEED} 模式仅按原种子重建，不保留外层随机数流消费游标；外层 {@code SEQUENCE} 模式已在构造入口 fail-fast 拒绝）。
     */
    private static void restoreControlledRandom(Map<String, Object> previousStatus) {
        if (previousStatus != null && "SEED".equals(previousStatus.get("mode"))) {
            Object seedObj = previousStatus.get("seed");
            if (seedObj instanceof Number num) {
                Rnd.setControlledRandomSeed(num.longValue());
                return;
            }
        }
        Rnd.resetControlledRandom();
    }

    private boolean isStrictModule(BasePlayerModule module) {
        if (module == null || strictModuleClasses.isEmpty()) {
            return false;
        }
        for (Class<? extends BasePlayerModule> cls : strictModuleClasses) {
            if (cls.isInstance(module)) {
                return true;
            }
        }
        return false;
    }

    private static Player createCleanSandboxPlayer(long effectiveId, int moduleId) {
        RunMode runMode = ServerContext.getInstance().getRunMode();
        if (runMode == RunMode.PRODUCTION || runMode == RunMode.PRESSURE) {
            throw new IllegalStateException(
                    "PRODUCTION_MODE_FORBIDDEN: " + runMode + " 模式下严禁创建沙盒测试角色");
        }
        try {
            return MailboxExecutionScope.callWithEntity(effectiveId, () -> {
                PlayerData data = new PlayerData();
                cn.game.util.ObjUtil.setDefaultValue(data);
                data.setPlayerId(effectiveId);
                data.setUid(effectiveId);
                data.setAccountId("sandbox_" + effectiveId);
                data.setName("StatefulSandbox_" + moduleId);
                String serverId = ServerContext.getInstance().getServerId();
                data.setServerId(serverId != null ? serverId : "1");
                data.setLevel(100);
                data.setVipLevel(14);
                data.setRefreshDay(DateUtil.getDay());
                data.setRefreshWeek(DateUtil.getWeek());
                data.setRefreshMonth(DateUtil.getMonth());
                int fiveTime = (int) (DateUtil.getDayHourTimestamp(5) / 1000);
                long nowSec = DateUtil.currentTimeSeconds();
                data.setRefreshFiveDay(nowSec < fiveTime ? (int) (fiveTime - DateUtil.DAY_SECONDS) : fiveTime);
                String nowStr = DateUtil.getStringDate();
                data.setCreateDate(nowStr);
                data.setLoginDate(nowStr);

                // Player(PlayerData) 构造器内已单次调用 initPlayerModule()，绝不重复调用防止 eventBus 残留幽灵模块
                Player player = new Player(data);
                Account account = new Account();
                account.sdkPayChannel = "0010";
                account.platform = 1;
                account.version = "";
                account.openid = "sandbox_openid_" + effectiveId;
                player.setAccount(account);

                player.setOnline(true);
                player.setIslogining(false);
                player.setIslogouting(false);
                VirtualGameClient vClient = new VirtualGameClient(effectiveId);
                player.setGameClient(vClient);
                // P1-03: 一旦注册进全局管理器，后半段任意异常必须强制回滚释放 Player 与 VirtualGameClient，杜绝全局泄漏
                try {
                    GameClientManager.getInstance().addGameClientPlayer(vClient);
                    PlayerManager.getInstance().initAdd(player);

                    ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
                    MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
                        List<BasePlayerModule> loadedModules = player.getModuleSorted();
                        if (loadedModules != null) {
                            for (BasePlayerModule m : loadedModules) {
                                if (m != null) {
                                    invokeInitFromDbAfter(m, false);
                                }
                            }
                        }
                    });
                    return player;
                } catch (Throwable t) {
                    try {
                        SandboxExecutionGuard.releaseSandboxPlayer(player);
                    } catch (Throwable cleanupErr) {
                        t.addSuppressed(cleanupErr);
                    }
                    throw t;
                }
            });
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("创建洁净沙盒玩家失败 playerId=" + effectiveId, e);
        }
    }

    private void fireEventPreservingErrors(Player player, EventTypeEnum eventType) {
        try {
            player.fireAndHandleEvent(eventType);
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                throw invariant;
            }
            if (isThrownFromStrictModule(t)) {
                throw new IllegalStateException(
                        "被测目标模块在离线重登事件 " + eventType + " 监听处理中失败", t);
            }
            log.warn("离线重登事件 {} 捕获非架构守卫异常（可能为外围离线依赖缺失，请留意目标模块是否受影响）: {}",
                    eventType, t.toString());
        }
    }

    boolean isThrownFromStrictModule(Throwable t) {
        if (t == null || (strictModuleClasses.isEmpty() && strictHelperClasses.isEmpty())) {
            return false;
        }
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Throwable> queue = new ArrayDeque<>();
        queue.add(t);
        while (!queue.isEmpty()) {
            Throwable cur = queue.poll();
            if (cur == null || !seen.add(cur)) {
                continue;
            }
            for (StackTraceElement frame : cur.getStackTrace()) {
                if (matchesAnyStrictClass(frame.getClassName())) {
                    return true;
                }
            }
            for (Throwable sup : cur.getSuppressed()) {
                if (sup != null && !seen.contains(sup)) {
                    queue.add(sup);
                }
            }
            Throwable cause = cur.getCause();
            if (cause != null && !seen.contains(cause)) {
                queue.add(cause);
            }
        }
        return false;
    }

    private boolean matchesAnyStrictClass(String clsName) {
        if (clsName == null) {
            return false;
        }
        for (Class<? extends BasePlayerModule> strictCls : strictModuleClasses) {
            String strictName = strictCls.getName();
            if (strictName.equals(clsName) || clsName.startsWith(strictName + "$")) {
                return true;
            }
        }
        for (Class<?> helperCls : strictHelperClasses) {
            String helperName = helperCls.getName();
            if (helperName.equals(clsName) || clsName.startsWith(helperName + "$")) {
                return true;
            }
        }
        if (clsName.startsWith("cn.game.")) {
            if (matchesStrictHierarchyByClassName(clsName)) {
                return true;
            }
            int dollarIdx = clsName.indexOf('$');
            if (dollarIdx > 0 && matchesStrictHierarchyByClassName(clsName.substring(0, dollarIdx))) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesStrictHierarchyByClassName(String candidateClassName) {
        try {
            Class<?> frameClass = Class.forName(candidateClassName, false, PlayerStatefulContext.class.getClassLoader());
            for (Class<? extends BasePlayerModule> strictCls : strictModuleClasses) {
                if (strictCls.isAssignableFrom(frameClass)) {
                    return true;
                }
            }
            for (Class<?> helperCls : strictHelperClasses) {
                if (helperCls.isAssignableFrom(frameClass)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 动态生成类或不可加载类跳过子类检查
        }
        return false;
    }

    private static void invokeInitFromDbAfter(BasePlayerModule module, boolean strict) {
        try {
            module.initFromDbAfter();
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                throw invariant;
            }
            if (strict) {
                throw new IllegalStateException(
                        "被测目标模块 " + module.getClass().getSimpleName() + " 冷重载 initFromDbAfter() 失败", t);
            }
            log.warn("冷重载外围模块 {} initFromDbAfter 捕获离线依赖异常: {}",
                    module.getClass().getSimpleName(), t.toString());
        }
    }

    private static void invokeOnLogin(BasePlayerModule module, boolean strict) {
        try {
            module.onLogin();
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                throw invariant;
            }
            if (strict) {
                throw new IllegalStateException(
                        "被测目标模块 " + module.getClass().getSimpleName() + " 重登 onLogin() 失败", t);
            }
            log.warn("离线重登外围模块 {} onLogin 捕获离线依赖异常: {}",
                    module.getClass().getSimpleName(), t.toString());
        }
    }

    static Map<String, Object> deepCopyUnmodifiableMap(Map<String, Object> source) {
        IdentityHashMap<Object, Object> visited = new IdentityHashMap<>();
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        Map<String, Object> wrapped = Collections.unmodifiableMap(copy);
        visited.put(source, wrapped);
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue(), true, visited));
        }
        return wrapped;
    }

    private static Map<String, Object> deepCopyMutableMap(Map<String, Object> source) {
        IdentityHashMap<Object, Object> visited = new IdentityHashMap<>();
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        visited.put(source, copy);
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue(), false, visited));
        }
        return copy;
    }

    private static Object deepCopyValue(Object value, boolean unmodifiable, IdentityHashMap<Object, Object> visited) {
        if (value == null) {
            return null;
        }
        if (visited.containsKey(value)) {
            return visited.get(value);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size());
            Object result = unmodifiable ? Collections.unmodifiableMap(copy) : copy;
            visited.put(value, result);
            for (Map.Entry<?, ?> e : map.entrySet()) {
                copy.put(deepCopyValue(e.getKey(), unmodifiable, visited),
                        deepCopyValue(e.getValue(), unmodifiable, visited));
            }
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            Object result = unmodifiable ? Collections.unmodifiableList(copy) : copy;
            visited.put(value, result);
            for (Object item : list) {
                copy.add(deepCopyValue(item, unmodifiable, visited));
            }
            return result;
        }
        if (value instanceof Set<?> set) {
            Set<Object> copy = new LinkedHashSet<>(set.size());
            Object result = unmodifiable ? Collections.unmodifiableSet(copy) : copy;
            visited.put(value, result);
            for (Object item : set) {
                copy.add(deepCopyValue(item, unmodifiable, visited));
            }
            return result;
        }
        if (value instanceof Collection<?> col) {
            List<Object> copy = new ArrayList<>(col.size());
            Object result = unmodifiable ? Collections.unmodifiableList(copy) : copy;
            visited.put(value, result);
            for (Object item : col) {
                copy.add(deepCopyValue(item, unmodifiable, visited));
            }
            return result;
        }
        if (value instanceof Date date) {
            return new Date(date.getTime());
        }
        if (value instanceof Calendar cal) {
            return cal.clone();
        }
        if (value instanceof BitSet bs) {
            return bs.clone();
        }
        if (value instanceof AtomicInteger ai) {
            return new AtomicInteger(ai.get());
        }
        if (value instanceof AtomicLong al) {
            return new AtomicLong(al.get());
        }
        if (value instanceof AtomicBoolean ab) {
            return new AtomicBoolean(ab.get());
        }
        if (value instanceof StringBuilder sb) {
            return new StringBuilder(sb);
        }
        if (value instanceof StringBuffer sb) {
            return new StringBuffer(sb);
        }
        Class<?> cls = value.getClass();
        if (cls.isArray()) {
            int len = Array.getLength(value);
            Object arrCopy = Array.newInstance(cls.getComponentType(), len);
            visited.put(value, arrCopy);
            for (int i = 0; i < len; i++) {
                Object elem = Array.get(value, i);
                Array.set(arrCopy, i, cls.getComponentType().isPrimitive()
                        ? elem
                        : deepCopyValue(elem, unmodifiable, visited));
            }
            return arrCopy;
        }
        return value;
    }

    /**
     * 对齐 {@code PlayerDataSnapshot#captureInternal} 复制全部主表持久化字段，构造与在线对象彻底隔离的冷读数据载体。
     */
    private static PlayerData copyPlayerDataFields(PlayerData source, byte[] compressedModules) {
        PlayerData copy = new PlayerData();
        copy.setPlayerId(source.getPlayerId());
        copy.setUid(source.getUid());
        copy.setChannelId(source.getChannelId());
        copy.setDeviceId(source.getDeviceId());
        copy.setAccountId(source.getAccountId());
        copy.setIsGm(source.getIsGm());
        copy.setServerId(source.getServerId());
        copy.setGender(source.getGender());
        copy.setName(source.getName());
        copy.setRegion(source.getRegion());
        copy.setExp(source.getExp());
        copy.setLevel(source.getLevel());
        copy.setVipExpTotal(source.getVipExpTotal());
        copy.setVipLevel(source.getVipLevel());
        copy.setFightPower(source.getFightPower());
        copy.setHead(source.getHead());
        copy.setHeadFrame(source.getHeadFrame());
        copy.setImage(source.getImage());
        copy.setChatBox(source.getChatBox());
        copy.setCreateDate(source.getCreateDate());
        copy.setLoginDate(source.getLoginDate());
        copy.setOfflineTime(source.getOfflineTime());
        copy.setRefreshMonth(source.getRefreshMonth());
        copy.setRefreshWeek(source.getRefreshWeek());
        copy.setRefreshDay(source.getRefreshDay());
        copy.setRefreshFiveDay(source.getRefreshFiveDay());
        copy.setTitle(source.getTitle());
        copy.setUnionId(source.getUnionId());
        copy.setUnionName(source.getUnionName());
        copy.setCombat(source.getCombat());
        copy.setDay(source.getDay());
        copy.setGameTime(source.getGameTime());
        copy.setModules(compressedModules);
        return copy;
    }
}
