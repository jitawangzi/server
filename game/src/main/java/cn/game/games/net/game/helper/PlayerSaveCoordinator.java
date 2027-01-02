package cn.game.games.net.game.helper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.PlayerData;
import cn.game.util.DateUtil;
import cn.game.util.dst.DstNonProdGuard;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 按玩家 ID 保持单个真实写入在途，等待超时不释放写入权；结果不明时隔离后继。
 * 状态独立于连接与 Player 生命周期，所有状态转换在按 ID 的短临界区完成。
 * IO、等待者通知均在临界区外，不依赖玩家邮箱，允许玩家任务同步等待保存。
 * 业务入口按保守变更作用域跟踪风险；确认仅清除快照覆盖的版本，不提供跨进程恢复证明。
 */
public final class PlayerSaveCoordinator {
    /** 保存状态和恢复裁决日志。 */
    private static final Logger log = LoggerFactory.getLogger(PlayerSaveCoordinator.class);
    /** 自动化验收沙盒玩家起始号段；该号段仅驻留内存并在变更时即时虚拟确认，不写入持久化介质。 */
    public static final long SANDBOX_PLAYER_ID_MIN = 900_000_000_000L;
    /** 运行时临时标记的纯内存测试玩家ID（如测试控制台用指定小号段ID创建的虚拟角色），同样免落盘并不触发写保护。 */
    private static final Set<Long> MEMORY_ONLY_SANDBOX_IDS = ConcurrentHashMap.newKeySet();

    /**
     * 标记指定玩家ID为纯内存沙盒玩家，避免无库记录时因自动保存失败触发 WRITE_PROTECTED 锁死
     *
     * @param playerId 玩家ID
     */
    public static void markMemoryOnlySandboxPlayer(long playerId) {
        if (playerId > 0 && playerId < SANDBOX_PLAYER_ID_MIN) {
            MEMORY_ONLY_SANDBOX_IDS.add(playerId);
        }
    }

    /**
     * 取消纯内存沙盒玩家标记
     *
     * @param playerId 玩家ID
     */
    public static void unmarkMemoryOnlySandboxPlayer(long playerId) {
        MEMORY_ONLY_SANDBOX_IDS.remove(playerId);
    }

    /**
     * 判断指定玩家是否为自动化验收沙盒玩家
     *
     * @param playerId 玩家ID
     * @return true表示属于沙盒免落盘号段
     */
    public static boolean isSandboxPlayerId(long playerId) {
        return playerId >= SANDBOX_PLAYER_ID_MIN || MEMORY_ONLY_SANDBOX_IDS.contains(playerId);
    }
    /** 当前进程共享保存通道；首次使用才初始化资源。 */
    private static final class Shared {
        /** 独立等待计时器，不执行数据库工作。 */
        private static final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon(true).name("player-save-timeout").factory());
        /** 以墙钟建立诊断时间原点，运行时用单调时长，避免校时回拨冻结五分钟风险计时。 */
        private static final long timeOrigin = DateUtil.currentTimeMillis(), nanoOrigin = System.nanoTime();
        /** 每玩家最多 16 个排队快照；所有请求都不合并，默认等待 30 秒。 */
        private static final PlayerSaveCoordinator instance = new PlayerSaveCoordinator(16, 30_000,
                new PlayerSnapshotWriter()::write, (action, delay) -> {
                    var scheduled = timer.schedule(action, delay, TimeUnit.MILLISECONDS);
                    return () -> scheduled.cancel(false);
                }, () -> timeOrigin + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanoOrigin));
    }
    /** 非生产确定性仿真覆写实例或按节点分流提供者；生产与压测态恒为 null */
    private static final AtomicReference<Object> SIMULATION_OVERRIDE = new AtomicReference<>();

    /**
     * 安装非生产确定性仿真保存协调器覆写（生产/压测态硬拒绝，且禁止嵌套覆盖）。
     *
     * @param override 仿真协调器实例
     * @throws IllegalStateException 处于受保护运行态或已存在活跃覆写时抛出
     */
    public static void installSimulationOverride(PlayerSaveCoordinator override) {
        DstNonProdGuard.requireNonProduction("PlayerSaveCoordinator#installSimulationOverride");
        Objects.requireNonNull(override, "override must not be null");
        if (!SIMULATION_OVERRIDE.compareAndSet(null, override)) {
            throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": PlayerSaveCoordinator simulation override already active");
        }
    }

    /**
     * 精准 CAS 卸载此前安装的仿真保存协调器覆写。
     *
     * @param expected 预期当前活跃覆写实例
     * @return {@code true} 表示卸载成功
     */
    public static boolean uninstallSimulationOverride(PlayerSaveCoordinator expected) {
        if (expected == null) {
            return false;
        }
        return SIMULATION_OVERRIDE.compareAndSet(expected, null);
    }

    /** 同包 DST 多节点仿真按当前节点返回物理隔离协调器实例的覆写入口（零生产 public API 扩容）。 */
    static void installSimulationOverrideProvider(java.util.function.Supplier<PlayerSaveCoordinator> provider) {
        DstNonProdGuard.requireNonProduction("PlayerSaveCoordinator#installSimulationOverrideProvider");
        Objects.requireNonNull(provider, "provider must not be null");
        if (!SIMULATION_OVERRIDE.compareAndSet(null, provider)) {
            throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": PlayerSaveCoordinator simulation override already active");
        }
    }

    /** 精准 CAS 卸载同包多节点仿真协调器提供者。 */
    static boolean uninstallSimulationOverrideProvider(java.util.function.Supplier<PlayerSaveCoordinator> expected) {
        if (expected == null) {
            return false;
        }
        return SIMULATION_OVERRIDE.compareAndSet(expected, null);
    }

    /** @return 进程内统一通道，不能以新实例绕过 UNKNOWN */
    @SuppressWarnings("unchecked")
    public static PlayerSaveCoordinator shared() {
        Object override = SIMULATION_OVERRIDE.get();
        if (override == null) {
            return Shared.instance;
        }
        if (override instanceof PlayerSaveCoordinator direct) {
            return direct;
        }
        return ((java.util.function.Supplier<PlayerSaveCoordinator>) override).get();
    }
    /** 实际事务结果；NOT_WRITTEN 必须有未写入证明，任何不明异常使用 UNKNOWN。 */
    enum Outcome { COMMITTED, NOT_WRITTEN, UNKNOWN }
    /** 写入器的真实结果，不含调用者等待期限。 */
    record WriteResult(Outcome outcome, Throwable cause) {}
    /** 专用写入器必须在显式提交确认后成功，不得返回带等待超时的包装 Future。 */
    @FunctionalInterface
    interface Writer {
        /** @param data 已封存参数 @param insert 是否创建 @return 真实执行结果 */
        Future<WriteResult> write(PlayerData data, boolean insert);
    }
    /** 可替换计时器，用于确定性超时测试。 */
    @FunctionalInterface
    interface Timer {
        /** @param action 到期动作 @param delayMillis 等待毫秒 @return 取消本次计时的动作 */
        Runnable schedule(Runnable action, long delayMillis);
    }
    /** 每次确认都绑定其自身代次与快照覆盖时点。 */
    public record Receipt(long playerId, long generation, long capturedAt, long committedAt) {}
    /** 已返回的超时/失败不被人工核对改写；诊断通过 status 读取。 */
    public record Submission(long generation, Future<Receipt> result) {}
    /** 明确区分拒绝、无操作、未写入及结果不明，均不能当作持久化成功。 */
    public static final class SaveFailure extends IllegalStateException {
        /** 可供调用方区分的稳定原因。 */
        public final String code;
        /** @param code 失败原因 @param playerId 玩家 @param generation 保存代次 @param cause 原因链 */
        SaveFailure(String code, long playerId, long generation, Throwable cause) {
            super(code + " playerId=" + playerId + " generation=" + generation, cause);
            this.code = code;
        }
    }
    /** 供诊断与后续保护使用；null 变更时间表示未知，不能用快照时间冒充业务变更时间。 */
    public record Status(String coordinatorId, long playerId, String state, long generation, int queued,
            long lastConfirmedGeneration, long lastConfirmedAt, long confirmedSnapshotAt,
            boolean observedDirty, Long earliestUnsavedChangeAt, Long riskFirstObservedSnapshotAt,
            boolean waiterTimedOut, boolean workerExited, String failure, long lastAttemptAt,
            long riskAgeMillis, boolean warning, boolean writeProtected, int consecutiveFailures,
            long retryAt, boolean automaticBlocked, int deferredTimers,
            Integer confirmedPaymentOrders, Long confirmedModulesUtf8Bytes) {}
    /** 受信运维核对后的裁决，不提供强制跳过 UNKNOWN 的选项。 */
    public enum Resolution { COMMITTED, NOT_COMMITTED }
    /**
     * 受信运维证据引用。必须先排除数据库及代理后端的旧命令/事务晚提交，再核对持久化结果。
     * 字符串只是审计记录，程序无法验证外部证明；禁止由普通客户端或单次 SELECT 自动生成。
     */
    public record RecoveryEvidence(String operator, String databaseTarget, String incidentReference,
            String oldTransactionTerminationEvidence, String persistedResultEvidence) {
        /** 构造时要求所有核对信息完整，不将非空字符串宣称为机器证明。 */
        public RecoveryEvidence {
            for (String field : List.of(operator, databaseTarget, incidentReference,
                    oldTransactionTerminationEvidence, persistedResultEvidence)) {
                if (field.isBlank()) { throw new IllegalArgumentException("恢复必须提供完整的受信核对记录"); }
            }
        }
    }
    /** 本实例身份，防止跨进程或陈旧恢复指令误放行。 */
    private final String identity = UUID.randomUUID().toString();
    /** 按 ID 的短临界区与状态，健康清理时释放。 */
    private final ConcurrentHashMap<Long, Lane> lanes = new ConcurrentHashMap<>();
    /** 实例内代次不复用，清理后重新登录也不能匹配旧指令。 */
    private final AtomicLong generations = new AtomicLong();
    /** 最大等待队列长度，不含一个在途写入。 */
    private final int capacity;
    /** 每个等待视图的最长等待毫秒。 */
    private final long waitMillis;
    /** 不带等待超时的实际事务入口。 */
    private final Writer writer;
    /** 独立计时器。 */
    private final Timer timer;
    /** 可控毫秒时钟。 */
    private final LongSupplier clock;
    /** 仅在确认提交并完成回执后，由有界独立出口消费快照标量。 */
    private final java.util.function.Consumer<PaymentCapacityMonitor.Sample> capacityObserver;
    /** 可选确定性通知执行器；为 null 时走既有生产虚拟线程通知路径，不改变生产行为与基线签名。 */
    private final Executor notifier;
    /** 墙钟回拨不得缩短已观察风险。 */
    private final java.util.concurrent.atomic.AtomicInteger automaticOutstanding = new java.util.concurrent.atomic.AtomicInteger();
    /** 墙钟观察上界。 */
    private final AtomicLong monotonicTime = new AtomicLong();
    /** 固定五分钟预算；预留一分钟数据库处理余量。 */
    private final RiskPolicy policy;
    /** 可验证的风险与重试边界；不得将预算配置为超过用户允许的五分钟。 */
    record RiskPolicy(long saveAfter, long warnAfter, long budget, int maxRetries, long backoff, int dispatchLimit) {
        RiskPolicy {
            if (saveAfter <= 0 || saveAfter >= warnAfter || warnAfter >= budget || budget > 300_000
                    || maxRetries < 0 || maxRetries > 8 || backoff <= 0 || dispatchLimit <= 0) {
                throw new IllegalArgumentException("保存阈值必须满足 0 < 提前保存 < 告警 < 预算 <= 300000");
            }
        }
        /** @return 默认提前240秒、270秒告警、300秒保护，最多三次自动重试 */
        static RiskPolicy defaults() { return new RiskPolicy(240_000, 270_000, 300_000, 3, 1_000, 128); }
    }
    /** 每次延期都有独立身份，取消后重新登记同一Runnable不能被旧投递误执行。 */
    private record DeferredTimer(Runnable action) {}
    /** 一段尚未确认的变化；只在接受快照时封段，内存受保存队列容量约束。 */
    private static final class Change {
        long version, at;
        Change(long version, long at) { this.version = version; this.at = at; }
    }
    /** 捕获开始时点和覆盖版本，不能用序列化完成时点冒充覆盖起点。 */
    public record Capture(long version, long at) {}
    /** 同步业务作用域；跨快照的活动作用域始终保留原始风险时间。 */
    public final class Mutation implements AutoCloseable {
        private final long id, version, at;
        private final Object owner;
        private boolean closed;
        private Mutation(long id, Object owner, long version, long at) {
            this.id = id; this.owner = owner; this.version = version; this.at = at;
        }
        @Override
        public void close() {
            lanes.computeIfPresent(id, (key, lane) -> {
                if (!closed && lane.owner == owner && lane.mutations.remove(this)) {
                    if (isSandboxPlayerId(id)) {
                        lane.confirmedVersion = lane.version;
                        lane.changes.clear();
                        lane.dirtyAt = null;
                        lane.snapshotAt = null;
                        if (!lane.paymentFrozen && !lane.anomalyFrozen) {
                            lane.protectedWrite = false;
                        }
                        lane.warned = false;
                    } else if (lane.sealedVersion >= version) {
                        changed(lane, at);
                    }
                    closed = true;
                }
                return lane;
            });
        }
    }
    /** 一个玩家的已观察状态，仅在该键的 compute 内访问。 */
    private static final class Lane {
        /** 当前权威对象身份，不让旧对象提交覆盖新对象。 */
        Object owner;
        /** 当前实际写入或 UNKNOWN 原请求。 */
        Job active;
        /** 严格 FIFO；不合并关键或普通保存。 */
        final ArrayDeque<Job> queue = new ArrayDeque<>();
        /** 结果不明时保持 active，不释放写入权。 */
        boolean unknown;
        /** 支付部分副作用或凭证失败后永久隔离本对象，普通保存/迟到成功不自动解除。 */
        boolean paymentFrozen;
        boolean anomalyFrozen;
        /** 已观察变更及已确认覆盖版本；拒绝也增加前者。 */
        long version, confirmedVersion;
        /** 最近已确认提交的回执。 */
        Receipt confirmed;
        /** 最近确认回执覆盖的容量；未确认或探针失败为 null，不用构建快照伪装已落库。 */
        PaymentCapacityMonitor.Sample confirmedCapacity;
        /** 未明确埋点时保持 null，避免伪造最早业务变更时点。 */
        Long dirtyAt;
        /** 封存边界之后的变更合并在同一段，避免逐请求保留日志。 */
        long sealedVersion, captureVersion, lastAttemptAt, retryAt, terminalSequence;
        final ArrayDeque<Change> changes = new ArrayDeque<>();
        final Set<Mutation> mutations = new HashSet<>();
        /** 已到期但因保护尚未执行的一次性任务，最多64个，不重放业务异常。 */
        final ArrayDeque<DeferredTimer> deferredTimers = new ArrayDeque<>();
        boolean timerPending;
        boolean protectedWrite, warned, automaticPending, automaticBlocked, evicting;
        /** 最近一次由真实数据库写入失败建立的自动保存阻断标记（不被 clearAnomalyFreeze 误抹）。 */
        boolean dbFailureBlocked;
        int failures;
        /** 当前风险期间首次观察到快照的时点；部分确认不将其伪装为当前最早未确认快照。 */
        Long snapshotAt;
        /** 最近失败信息。 */
        String failure;
        /** 最近一次真实数据库写入失败摘要（不被 clearAnomalyFreeze 误抹）。 */
        String lastDbFailure;
        /** @return 是否必须保留权威对象 */
        boolean risky() { return active != null || !queue.isEmpty() || version > confirmedVersion || !mutations.isEmpty(); }
    }
    /** 一次请求独占的快照、代次与等待视图。 */
    private static final class Job {
        /** 封存快照，仅供本次写入器读取。 */
        final PlayerData data;
        /** 创建或更新操作。 */
        final boolean insert;
        /** 请求代次、捕获时间及覆盖的已观察版本。 */
        final long generation, capturedAt, version;
        /** 无邮箱/Vert.x Context 绑定的等待 Promise。 */
        final Promise<Receipt> waiter = Promise.promise();
        /** 独立等待计时取消句柄，支持排队过程中即完成的竞争。 */
        volatile Runnable cancelTimer = () -> {};
        /** 当前请求是否已有等待超时，状态由键临界区保护。 */
        boolean timedOut;
        /** @param data 参数 @param insert 操作 @param generation 代次 @param capturedAt 捕获时间 @param version 覆盖版本 */
        Job(PlayerData data, boolean insert, long generation, long capturedAt, long version) {
            this.data = data; this.insert = insert; this.generation = generation;
            this.capturedAt = capturedAt; this.version = version;
        }
    }
    /** @param capacity 排队上限 @param waitMillis 等待期限 @param writer 真实写入器 @param timer 独立计时器 @param clock 毫秒时钟 */
    PlayerSaveCoordinator(int capacity, long waitMillis, Writer writer, Timer timer, LongSupplier clock) {
        this(capacity, waitMillis, writer, timer, clock, RiskPolicy.defaults());
    }
    /** 测试注入策略和时钟，生产使用固定预算。 */
    PlayerSaveCoordinator(int capacity, long waitMillis, Writer writer, Timer timer, LongSupplier clock, RiskPolicy policy) {
        this(capacity, waitMillis, writer, timer, clock, policy, PaymentCapacityMonitor::committed);
    }
    /** @param capacity 队列上限 @param waitMillis 等待期限 @param writer 写入器 @param timer 计时器 @param clock 时钟 @param policy 风险策略 @param capacityObserver 已提交容量出口 */
    PlayerSaveCoordinator(int capacity, long waitMillis, Writer writer, Timer timer, LongSupplier clock, RiskPolicy policy,
            java.util.function.Consumer<PaymentCapacityMonitor.Sample> capacityObserver) {
        this(capacity, waitMillis, writer, timer, clock, policy, capacityObserver, null);
    }
    /** 含可选确定性通知执行器的仿真构造重载；notifier 为 null 时完全沿用既有生产通知路径。 */
    PlayerSaveCoordinator(int capacity, long waitMillis, Writer writer, Timer timer, LongSupplier clock, RiskPolicy policy,
            java.util.function.Consumer<PaymentCapacityMonitor.Sample> capacityObserver, Executor notifier) {
        if (capacity < 1 || waitMillis < 1) { throw new IllegalArgumentException("保存容量和等待期限必须为正"); }
        this.capacity = capacity; this.waitMillis = waitMillis;
        this.writer = Objects.requireNonNull(writer); this.timer = Objects.requireNonNull(timer);
        this.clock = Objects.requireNonNull(clock); this.policy = Objects.requireNonNull(policy);
        this.capacityObserver = Objects.requireNonNull(capacityObserver);
        this.notifier = notifier;
    }
    /** @param owner 权威对象 @param id 玩家；捕获前登记风险，准备失败也不能清理玩家 */
    public Capture preparing(Object owner, long id) {
        AtomicReference<Capture> result = new AtomicReference<>();
        lanes.compute(id, (key, lane) -> {
            requireOwner(lane, owner, id);
            if (lane.paymentFrozen || lane.anomalyFrozen) {
                throw new SaveFailure(lane.paymentFrozen ? "PAYMENT_FROZEN" : "ANOMALY_FROZEN", id, 0, null);
            }
            if (isSandboxPlayerId(id)) {
                lane.confirmedVersion = lane.version;
                lane.changes.clear();
                lane.dirtyAt = null;
                lane.snapshotAt = null;
                lane.protectedWrite = false;
                lane.warned = false;
                result.set(new Capture(lane.version, now()));
                return lane;
            }
            long at = now();
            // beforeSave 也可能修改聚合字段，捕获失败仍保留原始风险。
            changed(lane, at);
            lane.lastAttemptAt = at;
            lane.captureVersion = lane.version;
            lane.sealedVersion = Math.max(lane.sealedVersion, lane.version);
            result.set(new Capture(lane.version, at));
            return lane;
        });
        return result.get();
    }
    /**
     * 接收已经捕获的参数，不在 IO 回调中访问在线 Player；拒绝也保留已观察未保存状态。
     * @param owner 权威玩家身份 @param data 独占参数 @param insert 是否创建 @return 本代等待视图
     */
    public Submission submit(Object owner, PlayerData data, boolean insert) {
        return submit(owner, data, insert, null);
    }
    /** 带捕获边界的生产入口；旧测试/手工快照入口按提交时观察到的变化保守登记。 */
    public Submission submit(Object owner, PlayerData data, boolean insert, Capture capture) {
        long id = data.getPlayerId();
        long generation = generations.incrementAndGet();
        if (isSandboxPlayerId(id)) {
            AtomicReference<Receipt> sandboxReceipt = new AtomicReference<>();
            AtomicReference<SaveFailure> sandboxRejected = new AtomicReference<>();
            lanes.compute(id, (key, lane) -> {
                if (lane == null) { lane = new Lane(); lane.owner = owner; }
                if (lane.owner != owner) {
                    sandboxRejected.set(new SaveFailure("OWNER_CHANGED", id, generation, null));
                    return lane;
                }
                if (lane.paymentFrozen || lane.anomalyFrozen) {
                    String code = lane.paymentFrozen ? "PAYMENT_FROZEN" : "ANOMALY_FROZEN";
                    lane.failure = code;
                    sandboxRejected.set(new SaveFailure(code, id, generation, null));
                    return lane;
                }
                long nowMs = now();
                Receipt r = new Receipt(id, generation, capture == null ? nowMs : capture.at(), nowMs);
                lane.confirmed = r;
                lane.confirmedVersion = lane.version;
                lane.changes.clear();
                lane.dirtyAt = null;
                lane.snapshotAt = null;
                lane.protectedWrite = false;
                lane.warned = false;
                sandboxReceipt.set(r);
                return lane;
            });
            if (sandboxRejected.get() != null) {
                return new Submission(generation, Future.failedFuture(sandboxRejected.get()));
            }
            return new Submission(generation, Future.succeededFuture(sandboxReceipt.get()));
        }
        AtomicReference<Job> accepted = new AtomicReference<>();
        AtomicReference<Job> start = new AtomicReference<>();
        AtomicReference<SaveFailure> rejected = new AtomicReference<>();
        lanes.compute(id, (key, lane) -> {
            if (lane == null) { lane = new Lane(); lane.owner = owner; }
            if (lane.owner != owner) {
                rejected.set(new SaveFailure("OWNER_CHANGED", id, generation, null));
                return lane;
            }
            if (capture == null) { changed(lane, now()); }
            lane.lastAttemptAt = now();
            if (lane.snapshotAt == null) { lane.snapshotAt = capture == null ? now() : capture.at(); }
            if (lane.paymentFrozen || lane.anomalyFrozen || lane.unknown || lane.queue.size() >= capacity) {
                String code = lane.paymentFrozen ? "PAYMENT_FROZEN" : lane.anomalyFrozen ? "ANOMALY_FROZEN" : lane.unknown ? "UNKNOWN_BLOCKED" : "QUEUE_FULL";
                lane.failure = code;
                rejected.set(new SaveFailure(code, id, generation, null));
                return lane;
            }
            Job job = new Job(data, insert, generation, capture == null ? now() : capture.at(),
                    capture == null ? lane.version : capture.version());
            lane.sealedVersion = Math.max(lane.sealedVersion, job.version);
            accepted.set(job);
            if (lane.active == null) { lane.active = job; start.set(job); }
            else { lane.queue.addLast(job); }
            return lane;
        });
        if (rejected.get() != null) { return new Submission(generation, Future.failedFuture(rejected.get())); }
        Job job = accepted.get();
        try {
            job.cancelTimer = timer.schedule(() -> timeout(id, job), waitMillis);
            if (job.waiter.future().isComplete()) { job.cancelTimer.run(); }
        } catch (RuntimeException failure) {
            log.error("保存等待计时失败，真实写入仍由通道跟踪 playerId={}", id, failure);
            job.waiter.tryFail(failure);
        }
        if (start.get() != null) { start(id, start.get()); }
        return new Submission(generation, job.waiter.future());
    }
    /** @param id 玩家 @param job 到期请求；只结束等待，不移除请求或释放写入权 */
    private void timeout(long id, Job job) {
        AtomicReference<Boolean> waiting = new AtomicReference<>(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.active == job || lane.queue.contains(job)) { job.timedOut = true; waiting.set(true); }
            return lane;
        });
        if (waiting.get()) {
            Runnable notify = () -> job.waiter.tryFail(new SaveFailure("WAIT_TIMEOUT", id, job.generation, null));
            if (notifier != null) { notifier.execute(notify); }
            else { Thread.startVirtualThread(notify); }
        }
    }
    /** @param id 玩家 @param job 已预留写入权的请求，IO 与回调必须在键临界区外执行 */
    private void start(long id, Job job) {
        try {
            writer.write(job.data, job.insert).onComplete(result -> {
                if (result.failed()) {
                    ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(result.cause());
                    if (invariant != null) {
                        log.error("保存异步写入透传架构不变量违背 playerId={} generation={} code={}",
                                id, job.generation, invariant.getInvariantCode(), invariant);
                        abortOnInvariantError(id, job, invariant);
                        return;
                    }
                }
                finish(id, job, result.succeeded()
                        ? result.result() : new WriteResult(Outcome.UNKNOWN, result.cause()));
            });
        } catch (Throwable failure) {
            ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(failure);
            if (invariant != null) {
                log.error("保存同步提交透传架构不变量违背 playerId={} generation={} code={}",
                        id, job.generation, invariant.getInvariantCode(), invariant);
                abortOnInvariantError(id, job, invariant);
                throw invariant;
            }
            log.error("保存提交器异常，无法证明未写入，隔离 playerId={} generation={}", id, job.generation, failure);
            finish(id, job, new WriteResult(Outcome.UNKNOWN, failure));
        }
    }
    /** 架构不变量违背属于致命缺陷，禁止降级为 UNKNOWN 或触发支付冻结掩盖根因；仅当本 job 为活动任务且通道未进入 UNKNOWN 时清退活动位与整条排队队列，防止后续提交越过队头破坏 FIFO。 */
    private void abortOnInvariantError(long id, Job job, ArchitectureInvariantError invariant) {
        AtomicReference<Boolean> matched = new AtomicReference<>(false);
        List<Job> stranded = new ArrayList<>();
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.active != job || lane.unknown) {
                return lane;
            }
            matched.set(true);
            lane.terminalSequence++;
            lane.active = null;
            stranded.addAll(lane.queue);
            lane.queue.clear();
            refreshRisk(id, lane);
            return lane;
        });
        if (!matched.get()) {
            return;
        }
        cancelTimerSafely(id, job);
        job.waiter.tryFail(invariant);
        for (Job queued : stranded) {
            cancelTimerSafely(id, queued);
            queued.waiter.tryFail(invariant);
        }
    }
    /** 保护性取消等待计时器，防止计时器异常阻断保存终态回执通知。 */
    private static void cancelTimerSafely(long playerId, Job job) {
        try {
            Runnable cancel = job.cancelTimer;
            if (cancel != null) {
                cancel.run();
            }
        } catch (RuntimeException e) {
            log.warn("取消保存等待计时器异常 playerId={} generation={}", playerId, job.generation, e);
        }
    }
    /** @param id 玩家 @param job 本次请求 @param result 实际终态，先预留并启动后继再通知等待者 */
    private void finish(long id, Job job, WriteResult result) {
        final WriteResult effectiveResult = (result != null && result.outcome() != null)
                ? result
                : new WriteResult(Outcome.UNKNOWN, new NullPointerException("Writer returned null WriteResult or outcome"));
        ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(effectiveResult.cause());
        if (invariant != null) {
            log.error("保存结果透传架构不变量违背 playerId={} generation={} code={}",
                    id, job.generation, invariant.getInvariantCode(), invariant);
            abortOnInvariantError(id, job, invariant);
            return;
        }
        AtomicReference<Job> next = new AtomicReference<>();
        AtomicReference<Receipt> receipt = new AtomicReference<>();
        List<Job> paymentFrozenRejected = new ArrayList<>();
        boolean[] paymentFrozenTriggered = new boolean[1];
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.active != job || lane.unknown) { return lane; }
            lane.terminalSequence++;
            if (effectiveResult.outcome() == Outcome.COMMITTED) { receipt.set(confirm(id, lane, job)); }
            else {
                failed(lane, effectiveResult.cause(), effectiveResult.outcome() == Outcome.NOT_WRITTEN);
                if (PlayerDataSnapshot.durablePayment(job.data) != null) {
                    lane.paymentFrozen = true;
                    lane.protectedWrite = true;
                    lane.automaticBlocked = true;
                    lane.failure = "PAYMENT_FROZEN";
                    paymentFrozenRejected.addAll(lane.queue);
                    lane.queue.clear();
                    paymentFrozenTriggered[0] = true;
                }
            }
            if (effectiveResult.outcome() == Outcome.UNKNOWN) { lane.unknown = true; }
            else { lane.active = lane.paymentFrozen ? null : lane.queue.pollFirst(); next.set(lane.active); }
            refreshRisk(id, lane);
            return lane;
        });
        if (paymentFrozenTriggered[0]) {
            for (Job queued : paymentFrozenRejected) {
                cancelTimerSafely(id, queued);
                queued.waiter.tryFail(new SaveFailure("PAYMENT_FROZEN", id, queued.generation, effectiveResult.cause()));
            }
            log.warn("支付未确认，冻结原玩家后续修改和保存 playerId={}", id, effectiveResult.cause());
        }
        // 无论后继任务 start 是否同步抛出架构不变量违背，均必须先完成当前 job 的计时器取消与回执通知
        Runnable notify = () -> {
            if (effectiveResult.outcome() == Outcome.COMMITTED) {
                // 先完成回执，再以有界出口发布；指标、日志或注入观察者均不能延迟已提交的结果。
                // 当 notifier != null（DST 确定性仿真模式）时跳过进程级后台观测线程，严守 DC-05 零线程逃逸约束。
                job.waiter.tryComplete(receipt.get());
                if (receipt.get() != null && notifier == null) {
                    PaymentCapacityMonitor.publish(PlayerDataSnapshot.capacity(job.data), capacityObserver);
                }
            } else {
                log.warn("玩家保存未确认 playerId={} generation={} outcome={}", id, job.generation, effectiveResult.outcome(), effectiveResult.cause());
                job.waiter.tryFail(new SaveFailure(effectiveResult.outcome().name(), id, job.generation, effectiveResult.cause()));
            }
        };
        Throwable nextFailure = null;
        try {
            if (next.get() != null) { start(id, next.get()); }
        } catch (Throwable t) {
            log.error("后继保存任务启动抛出异常，先完成前序回执通知后原样重抛 playerId={} generation={}", id, job.generation, t);
            nextFailure = t;
        }
        cancelTimerSafely(id, job);
        if (notifier != null) { notifier.execute(notify); }
        else { Thread.startVirtualThread(notify); }
        if (nextFailure instanceof Error err) { throw err; }
        if (nextFailure instanceof RuntimeException re) { throw re; }
        if (nextFailure != null) { throw new RuntimeException(nextFailure); }
    }
    /** @param id 玩家 @param lane 所属状态 @param job 已确认请求 @return 本代提交回执 */
    private Receipt confirm(long id, Lane lane, Job job) {
        Receipt receipt = new Receipt(id, job.generation, job.capturedAt, now());
        lane.confirmed = receipt; lane.confirmedVersion = job.version;
        lane.confirmedCapacity = PlayerDataSnapshot.capacity(job.data);
        while (!lane.changes.isEmpty() && lane.changes.peekFirst().version <= job.version) { lane.changes.removeFirst(); }
        lane.failures = 0; lane.retryAt = 0;
        lane.dbFailureBlocked = false; lane.lastDbFailure = null;
        lane.automaticBlocked = lane.paymentFrozen || lane.anomalyFrozen;
        if (lane.version == job.version) { lane.snapshotAt = null; if (!lane.paymentFrozen && !lane.anomalyFrozen) { lane.failure = null; } }
        updateDirtyAt(lane);
        return receipt;
    }
    /**
     * 受信服务端运维入口：只有排除旧事务晚提交并核对结果后才调用；不执行自动读值解锁。
     * @param coordinatorId 从诊断获得的本进程身份 @param id 玩家 @param generation 原 UNKNOWN 代次
     * @param resolution 已核对的结果 @param evidence 外部核对证据 @return 核对后的即时状态
     */
    public Status reconcile(String coordinatorId, long id, long generation, Resolution resolution, RecoveryEvidence evidence) {
        Objects.requireNonNull(evidence); Objects.requireNonNull(resolution);
        AtomicReference<Job> next = new AtomicReference<>();
        lanes.compute(id, (key, lane) -> {
            if (!identity.equals(coordinatorId) || lane == null || !lane.unknown || lane.active.generation != generation) {
                throw new IllegalStateException("恢复身份/代次/UNKNOWN 不匹配，保持原状态");
            }
            // UNKNOWN 仅由真实写入器退出后的结果建立；外部数据库终止证明仍须由受信运维提供。
            log.warn("人工核对保存 playerId={} generation={} resolution={} evidence={}", id, generation, resolution, evidence);
            if (resolution == Resolution.COMMITTED) { confirm(id, lane, lane.active); }
            lane.unknown = false;
            lane.active = lane.queue.pollFirst(); next.set(lane.active);
            refreshRisk(id, lane);
            return lane;
        });
        if (next.get() != null) { start(id, next.get()); }
        return status(id);
    }
    /** @param id 玩家 @return 当前状态，未知玩家返回 null，不将其视为已持久化 */
    public Status status(long id) {
        AtomicReference<Status> value = new AtomicReference<>();
        lanes.computeIfPresent(id, (key, lane) -> {
            refreshRisk(id, lane);
            Receipt c = lane.confirmed;
            value.set(new Status(identity, id, lane.unknown ? "UNKNOWN" : lane.paymentFrozen ? "PAYMENT_FROZEN" : lane.anomalyFrozen ? "ANOMALY_FROZEN" : lane.active != null ? "IN_FLIGHT" : "IDLE",
                    lane.active == null ? 0 : lane.active.generation, lane.queue.size(), c == null ? 0 : c.generation(),
                    c == null ? 0 : c.committedAt(), c == null ? 0 : c.capturedAt(), lane.version > lane.confirmedVersion || !lane.mutations.isEmpty(),
                    lane.dirtyAt, lane.snapshotAt, lane.active != null && lane.active.timedOut, lane.unknown, lane.failure,
                    lane.lastAttemptAt, age(lane), lane.warned, lane.protectedWrite, lane.failures, lane.retryAt, lane.automaticBlocked, lane.deferredTimers.size(),
                    lane.confirmedCapacity == null ? null : lane.confirmedCapacity.orders(),
                    lane.confirmedCapacity == null ? null : lane.confirmedCapacity.modulesUtf8Bytes()));
            return lane;
        });
        return value.get();
    }
    /** @param id 玩家 @return 是否处于 ANOMALY_FROZEN 写保护冻结状态 */
    public boolean isAnomalyFrozen(long id) {
        java.util.concurrent.atomic.AtomicBoolean frozen = new java.util.concurrent.atomic.AtomicBoolean(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            frozen.set(lane.anomalyFrozen);
            return lane;
        });
        return frozen.get();
    }
    /** @param id 玩家 @return 是否处于 PAYMENT_FROZEN 支付冻结状态 */
    public boolean isPaymentFrozen(long id) {
        java.util.concurrent.atomic.AtomicBoolean frozen = new java.util.concurrent.atomic.AtomicBoolean(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            frozen.set(lane.paymentFrozen);
            return lane;
        });
        return frozen.get();
    }
    /** @param id 玩家 @return 是否处于异常冻结或支付冻结写保护状态（冻结态登出仅断连，不得落盘或改写下线元数据） */
    public boolean isAnomalyOrPaymentFrozen(long id) {
        java.util.concurrent.atomic.AtomicBoolean frozen = new java.util.concurrent.atomic.AtomicBoolean(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            frozen.set(lane.anomalyFrozen || lane.paymentFrozen);
            return lane;
        });
        return frozen.get();
    }
    /** @param disconnectedResident 判断仍驻留但连接已断开的玩家 @return 含脏、在途或 UNKNOWN 的诊断快照 */
    public List<Status> disconnectedDirtyPlayers(LongPredicate disconnectedResident) {
        List<Status> result = new ArrayList<>();
        for (long id : lanes.keySet()) {
            Status status = status(id);
            if (status != null && (status.observedDirty() || !status.state().equals("IDLE")) && disconnectedResident.test(id)) {
                result.add(status);
            }
        }
        return List.copyOf(result);
    }
    /** @param id 玩家 @param changedAt 首次已知变更时间；调用者负责真实变更埋点，不能用保存尝试时间代替 */
    public void markDirty(long id, long changedAt) {
        if (isSandboxPlayerId(id)) {
            return;
        }
        lanes.computeIfPresent(id, (key, lane) -> {
            changed(lane, Math.min(now(), changedAt));
            return lane;
        });
    }
    /** @return 单调观察时钟；回拨期间风险不会变年轻 */
    private long now() { return monotonicTime.accumulateAndGet(clock.getAsLong(), Math::max); }
    /** 验证权威对象，不能用旧回调或未登记对象重新建通道。 */
    private void requireOwner(Lane lane, Object owner, long id) {
        if (lane == null) { throw new SaveFailure("PLAYER_NOT_REGISTERED", id, 0, null); }
        if (lane.owner != owner) { throw new SaveFailure("OWNER_CHANGED", id, 0, null); }
    }
    /** 登记保守业务变更；同一未封存区段只保留最早时间。 */
    private void changed(Lane lane, long at) {
        lane.version++;
        compactChanges(lane);
        Change tail = lane.changes.peekLast();
        if (tail != null && tail.version > lane.sealedVersion) { tail.version = lane.version; tail.at = Math.min(tail.at, at); }
        else { lane.changes.addLast(new Change(lane.version, at)); }
        updateDirtyAt(lane);
    }
    /** 已终结且无快照引用的区段重新合并；显式失败保存也不能让风险日志无限增长。 */
    private void compactChanges(Lane lane) {
        java.util.TreeSet<Long> boundaries = new java.util.TreeSet<>();
        if (lane.active != null) { boundaries.add(lane.active.version); }
        for (Job job : lane.queue) { boundaries.add(job.version); }
        if (lane.captureVersion > lane.confirmedVersion) { boundaries.add(lane.captureVersion); }
        ArrayDeque<Change> compact = new ArrayDeque<>();
        for (Change change : lane.changes) {
            Change tail = compact.peekLast();
            Long boundary = tail == null ? null : boundaries.ceiling(tail.version);
            if (tail != null && (boundary == null || boundary >= change.version)) {
                tail.version = change.version; tail.at = Math.min(tail.at, change.at);
            } else { compact.addLast(change); }
        }
        lane.changes.clear(); lane.changes.addAll(compact);
    }
    /** 测试有界风险日志，不公开可修改的内部集合。 */
    int changeSegments(long id) {
        AtomicReference<Integer> size = new AtomicReference<>(0);
        lanes.computeIfPresent(id, (key, lane) -> { compactChanges(lane); size.set(lane.changes.size()); return lane; });
        return size.get();
    }
    /** 活动业务不能因中途保存成功而短暂变干净。 */
    private void updateDirtyAt(Lane lane) {
        lane.dirtyAt = null;
        for (Change change : lane.changes) { lane.dirtyAt = lane.dirtyAt == null ? change.at : Math.min(lane.dirtyAt, change.at); }
        for (Mutation mutation : lane.mutations) { lane.dirtyAt = lane.dirtyAt == null ? mutation.at : Math.min(lane.dirtyAt, mutation.at); }
    }
    /** @return 最早尚未覆盖的保守业务变更年龄 */
    private long age(Lane lane) { return lane.dirtyAt == null ? 0 : Math.max(0, now() - lane.dirtyAt); }
    /** 保护一旦触发，只在所有风险被确认消除后解除。 */
    private void refreshRisk(long id, Lane lane) {
        updateDirtyAt(lane);
        long age = age(lane);
        if (!lane.warned && age >= policy.warnAfter()) { log.warn("玩家保存风险接近预算 playerId={} ageMs={}", id, age); lane.warned = true; }
        if (lane.paymentFrozen || lane.anomalyFrozen || lane.unknown || age >= policy.budget()) { lane.protectedWrite = true; }
        if (!lane.risky() && !lane.unknown && !lane.paymentFrozen && !lane.anomalyFrozen) { lane.protectedWrite = false; lane.warned = false; }
    }
    /** 在实际执行业务前检查，排队时的检查不能替代此处检查。 */
    public Mutation beginMutation(long id, Object owner) {
        AtomicReference<Mutation> result = new AtomicReference<>();
        lanes.compute(id, (key, lane) -> {
            requireOwner(lane, owner, id); refreshRisk(id, lane);
            if (lane.protectedWrite) { throw new SaveFailure("WRITE_PROTECTED", id, 0, null); }
            if (lane.mutations.size() >= 64) { throw new SaveFailure("MUTATION_CAPACITY", id, 0, null); }
            long at = now(); changed(lane, at);
            Mutation mutation = new Mutation(id, owner, lane.version, at);
            lane.mutations.add(mutation); result.set(mutation);
            return lane;
        });
        return result.get();
    }
    /** 只对明确尚未写入且暂时不可受理的错误重试；配置/行数错误不得热循环。 */
    private boolean retryable(Throwable cause) {
        for (Throwable c = cause; c != null; c = c.getCause()) {
            if (c instanceof cn.game.core.execute.TaskNotExecutedException || c instanceof java.util.concurrent.RejectedExecutionException || c instanceof java.sql.SQLTransientException
                    || c instanceof org.springframework.jdbc.CannotGetJdbcConnectionException) { return true; }
        }
        return false;
    }
    /** 实际失败不改变最早业务变化时间；重试次数不因新业务变化重置。 */
    private void failed(Lane lane, Throwable cause, boolean knownNotWritten) {
        String failureText = String.valueOf(cause);
        lane.failure = failureText;
        lane.lastDbFailure = failureText;
        lane.failures++;
        lane.dbFailureBlocked = !knownNotWritten || !retryable(cause) || lane.failures > policy.maxRetries();
        lane.automaticBlocked = lane.dbFailureBlocked || lane.paymentFrozen || lane.anomalyFrozen;
        lane.retryAt = now() + Math.min(30_000, policy.backoff() * (1L << Math.min(8, lane.failures - 1)));
    }
    /** @return 无在途/不明/排队/活动业务时才能自动捕获新的快照 */
    private boolean automaticEligible(Lane lane) {
        return lane.version > lane.confirmedVersion && lane.active == null && lane.queue.isEmpty() && !lane.unknown && !lane.paymentFrozen && !lane.anomalyFrozen
                && lane.mutations.isEmpty() && !lane.automaticBlocked && now() >= lane.retryAt
                && (lane.failures > 0 || age(lane) >= policy.saveAfter());
    }
    /** 一次性业务timer到期时执行；只有明确开始前的保护拒绝才延期。 */
    public void runOrDeferTimer(long id, Object owner, Runnable action) {
        Mutation mutation;
        try { mutation = beginMutation(id, owner); }
        catch (SaveFailure failure) {
            if (!"WRITE_PROTECTED".equals(failure.code)) { throw failure; }
            lanes.compute(id, (key, lane) -> {
                requireOwner(lane, owner, id);
                if (lane.deferredTimers.size() >= 64) { throw new SaveFailure("TIMER_BACKLOG_FULL", id, 0, failure); }
                lane.deferredTimers.addLast(new DeferredTimer(action)); return lane;
            });
            return;
        }
        try (mutation) { action.run(); }
    }
    /** 玩家取消全部timer时同时取消尚未开始的延期任务。 */
    public void cancelDeferredTimers(long id, Object owner) {
        lanes.computeIfPresent(id, (key, lane) -> { if (lane.owner == owner) { lane.deferredTimers.clear(); } return lane; });
    }
    /** 健康恢复后在相同玩家邮箱执行一次，出队与门禁原子化；旧owner/取消的任务不再执行。 */
    private void sweepTimers(BiFunction<Long, Supplier<Future<?>>, Future<?>> dispatch) {
        int dispatched = 0;
        for (long id : lanes.keySet()) {
            if (automaticOutstanding.get() >= policy.dispatchLimit()) { break; }
            AtomicReference<Lane> reserved = new AtomicReference<>(); AtomicReference<DeferredTimer> action = new AtomicReference<>();
            lanes.computeIfPresent(id, (key, lane) -> {
                refreshRisk(id, lane);
                if (!lane.protectedWrite && !lane.timerPending && !lane.deferredTimers.isEmpty()) {
                    if (automaticOutstanding.incrementAndGet() <= policy.dispatchLimit()) {
                        lane.timerPending = true; reserved.set(lane); action.set(lane.deferredTimers.peekFirst());
                    } else { automaticOutstanding.decrementAndGet(); }
                }
                return lane;
            });
            Lane reservation = reserved.get(); if (reservation == null) { continue; }
            Future<?> result;
            try {
                result = dispatch.apply(id, () -> {
                    AtomicReference<Mutation> scope = new AtomicReference<>();
                    lanes.computeIfPresent(id, (key, lane) -> {
                        refreshRisk(id, lane);
                        if (lane == reservation && !lane.protectedWrite && lane.deferredTimers.peekFirst() == action.get()) {
                            lane.deferredTimers.removeFirst(); long at = now(); changed(lane, at);
                            Mutation mutation = new Mutation(id, lane.owner, lane.version, at);
                            lane.mutations.add(mutation); scope.set(mutation);
                        }
                        return lane;
                    });
                    if (scope.get() != null) { try (Mutation ignored = scope.get()) { action.get().action().run(); } }
                    return Future.succeededFuture();
                });
            } catch (RuntimeException failure) { log.warn("延期timer投递失败 playerId={}", id, failure); result = Future.failedFuture(failure); }
            result.onComplete(done -> {
                automaticOutstanding.decrementAndGet();
                lanes.computeIfPresent(id, (key, lane) -> { if (lane == reservation) { lane.timerPending = false; } return lane; });
                if (done.failed()) { log.warn("延期timer未完成，已开始的业务不重放 playerId={}", id, done.cause()); }
            });
            if (++dispatched >= policy.dispatchLimit()) { break; }
        }
    }
    /**
     * 独立维护扫描，连接/玩家业务定时器取消后仍运行。每玩家最多一个待派发任务，每轮有上限。
     * dispatch 必须将传入任务放入玩家邮箱；save 仅在真正执行时调用，不在扫描线程捕获数据。
     */
    public void sweep(BiFunction<Long, Supplier<Future<?>>, Future<?>> dispatch, BiFunction<Long, Object, Future<?>> save) {
        sweepTimers(dispatch);
        int dispatched = 0;
        for (long id : lanes.keySet()) {
            if (automaticOutstanding.get() >= policy.dispatchLimit()) { break; }
            AtomicReference<Lane> reserved = new AtomicReference<>();
            lanes.computeIfPresent(id, (key, lane) -> {
                refreshRisk(id, lane);
                if (!lane.automaticPending && automaticEligible(lane)) {
                    int count = automaticOutstanding.incrementAndGet();
                    if (count <= policy.dispatchLimit()) { lane.automaticPending = true; reserved.set(lane); }
                    else { automaticOutstanding.decrementAndGet(); }
                }
                return lane;
            });
            Lane reservation = reserved.get();
            if (reservation == null) { continue; }
            AtomicLong terminalBefore = new AtomicLong(-1);
            try {
                dispatch.apply(id, () -> {
                    AtomicReference<Boolean> allowed = new AtomicReference<>(false);
                    lanes.computeIfPresent(id, (key, lane) -> {
                        allowed.set(lane == reservation && lane.automaticPending && automaticEligible(lane));
                        if (allowed.get()) { terminalBefore.set(lane.terminalSequence); }
                        return lane;
                    });
                    return allowed.get() ? save.apply(id, reservation.owner) : Future.succeededFuture();
                }).onComplete(result -> {
                    automaticOutstanding.decrementAndGet();
                    lanes.computeIfPresent(id, (key, lane) -> {
                        if (lane == reservation) {
                            lane.automaticPending = false;
                            // 实际写入的失败由 finish 处理，等待超时不创建重试；此处分派/捕获异常有界停住。
                            if (result.failed() && lane.active == null
                                    && (terminalBefore.get() < 0 || lane.terminalSequence == terminalBefore.get())) {
                                failed(lane, result.cause(), true);
                            }
                        }
                        return lane;
                    });
                });
            } catch (RuntimeException failure) {
                log.warn("自动保存派发失败 playerId={}", id, failure);
                automaticOutstanding.decrementAndGet();
                lanes.computeIfPresent(id, (key, lane) -> {
                    if (lane == reservation) { lane.automaticPending = false; failed(lane, failure, true); }
                    return lane;
                });
            }
            if (++dispatched >= policy.dispatchLimit()) { break; }
        }
    }
    /** @param id 玩家 @param owner 待登记对象 @param register 原子登记动作，有旧对象时必须拒绝替换 */
    public void register(long id, Object owner, Runnable register) {
        lanes.compute(id, (key, lane) -> {
            if (lane != null && lane.owner != owner) { throw new IllegalStateException("旧玩家仍驻留，禁止替换 playerId=" + id); }
            register.run();
            if (lane == null) { lane = new Lane(); lane.owner = owner; }
            return lane;
        });
    }
    /** @param id 玩家 @param owner 原对象身份 @param remove 身份匹配删除动作 @return 仅健康且确实删除时为 true */
    public boolean release(long id, Object owner, BooleanSupplier remove) {
        AtomicReference<Boolean> removed = new AtomicReference<>(false);
        lanes.compute(id, (key, lane) -> {
            if (lane != null && (lane.owner != owner || lane.risky() || lane.paymentFrozen || lane.anomalyFrozen)) { return lane; }
            removed.set(remove.getAsBoolean());
            if (removed.get()) {
                MEMORY_ONLY_SANDBOX_IDS.remove(id);
            }
            return removed.get() ? null : lane;
        });
        return removed.get();
    }

    /**
     * 清理离线临时未落盘实例在加载或失败/演练阶段产生的未持久化脏标记。
     * 仅当通道仍归属于该临时对象，且无在途/排队写入、无 UNKNOWN、无支付冻结、无活动写作用域时放行。
     *
     * @param id 玩家 ID
     * @param owner 离线临时玩家对象身份
     * @return true 表示通道已处于可安全 release 的干净状态（或通道本就不存在）
     */
    public boolean clearUnpersistedOfflineTempDirty(long id, Object owner) {
        if (owner == null) {
            return false;
        }
        AtomicReference<Boolean> clean = new AtomicReference<>(true);
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.owner != owner || lane.active != null || !lane.queue.isEmpty()
                    || lane.unknown || lane.paymentFrozen || lane.anomalyFrozen || !lane.mutations.isEmpty()) {
                clean.set(false);
                return lane;
            }
            lane.confirmedVersion = lane.version;
            lane.changes.clear();
            lane.dirtyAt = null;
            lane.snapshotAt = null;
            lane.protectedWrite = false;
            lane.warned = false;
            lane.failure = null;
            clean.set(true);
            return lane;
        });
        return clean.get();
    }

    /**
     * 冻结已产生副作用的原对象；允许真实在途事务结束，但禁止后继快照覆盖数据库。
     * @param id 玩家 @param owner 原对象；写入器已经绑定代次时可为 null @param cause 失败原因
     */
    public void freezePayment(long id, Object owner, Throwable cause) {
        List<Job> rejected = new ArrayList<>();
        lanes.computeIfPresent(id, (key, lane) -> {
            if (owner != null && lane.owner != owner) { return lane; }
            lane.paymentFrozen = true; lane.protectedWrite = true; lane.automaticBlocked = true;
            lane.failure = "PAYMENT_FROZEN";
            rejected.addAll(lane.queue); lane.queue.clear();
            return lane;
        });
        for (Job job : rejected) {
            cancelTimerSafely(id, job);
            job.waiter.tryFail(new SaveFailure("PAYMENT_FROZEN", id, job.generation, cause));
        }
        log.warn("支付未确认，冻结原玩家后续修改和保存 playerId={}", id, cause);
    }

    /** @param id 玩家 @param owner 原对象；当前隔离不能被迟到的数据库成功查询自动解除 */
    public void requirePaymentReady(long id, Object owner) {
        lanes.compute(id, (key, lane) -> {
            requireOwner(lane, owner, id);
            if (lane.paymentFrozen || lane.anomalyFrozen || lane.unknown) {
                throw new SaveFailure(lane.anomalyFrozen && !lane.paymentFrozen ? "ANOMALY_FROZEN" : "PAYMENT_FROZEN", id, 0, null);
            }
            return lane;
        });
    }

    /**
     * 未知运行时异常触发后的单账号内存实例处置结果。
     */
    public enum UnexpectedFailureDisposition {
        /** 通道不存在或权威对象已变更，忽略本次处置 */
        IGNORED,
        /** 请求进入前无任何未确认历史脏改且无在途保存，已原子摘除本请求污染的脏内存实例以强制下次冷读回滚 */
        EVICTED_CLEAN_ROLLBACK,
        /** 请求进入前已存在未落盘历史脏改、在途写入、UNKNOWN 或冻结状态，保留内存实例并立即激活单玩家写保护冻结 */
        FROZEN_WRITE_PROTECTED
    }

    /**
     * 判断指定权威玩家在进入新请求前是否已携带尚未确认落盘的历史变更、在途保存、结果不明或冻结保护态。
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例
     * @return true 表示存在未确认状态，发生未知异常时不可直接驱逐内存对象
     */
    /**
     * 查询指定玩家通道当前已确认落盘的版本号（供请求入口快照基线比对，防御异常前中途已提交落盘仍被误驱逐）。
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例
     * @return 已确认落盘版本号；通道不存在或实例不匹配时返回 -1
     */
    public long confirmedVersion(long id, Object owner) {
        if (owner == null) {
            return -1L;
        }
        AtomicReference<Long> confirmed = new AtomicReference<>(-1L);
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.owner == owner) {
                confirmed.set(lane.confirmedVersion);
            }
            return lane;
        });
        return confirmed.get();
    }

    public boolean hasUnconfirmedChanges(long id, Object owner) {
        if (owner == null) {
            return false;
        }
        AtomicReference<Boolean> dirty = new AtomicReference<>(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            if (lane.owner == owner && (lane.risky() || !lane.deferredTimers.isEmpty() || lane.unknown || lane.paymentFrozen || lane.anomalyFrozen || lane.protectedWrite)) {
                dirty.set(true);
            }
            return lane;
        });
        return dirty.get();
    }

    /**
     * 因运行时资产异常熔断或未知异常保护立即冻结该单一玩家的后续业务修改与自动保存，同进程其他在线玩家不受影响。
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例（为 null 时匹配当前通道驻留对象）
     * @param reason 冻结原因编码
     * @param cause 触发异常（可为 null）
     * @return true 表示成功命中并冻结该玩家保存通道
     */
    public boolean freezeAnomaly(long id, Object owner, String reason, Throwable cause) {
        AtomicReference<Boolean> frozen = new AtomicReference<>(false);
        List<Job> rejected = new ArrayList<>();
        String effectiveReason = (reason == null || reason.isBlank()) ? "ANOMALY_FROZEN" : reason;
        lanes.computeIfPresent(id, (key, lane) -> {
            if (owner != null && lane.owner != owner) {
                return lane;
            }
            lane.anomalyFrozen = true;
            lane.protectedWrite = true;
            lane.automaticBlocked = true;
            lane.failure = effectiveReason;
            rejected.addAll(lane.queue);
            lane.queue.clear();
            frozen.set(true);
            return lane;
        });
        for (Job job : rejected) {
            cancelTimerSafely(id, job);
            job.waiter.tryFail(new SaveFailure("ANOMALY_FROZEN", id, job.generation, cause));
        }
        if (frozen.get()) {
            log.error("玩家触发运行时异常熔断保护，已阻断后续业务修改与自动落库 playerId={} reason={}", id, effectiveReason, cause);
        }
        return frozen.get();
    }

    /**
     * 解除单玩家的运行时异常冻结保护标记（供受信运维修复恢复或测试隔离清理使用）。
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例（为 null 时匹配当前通道）
     * @return true 表示成功解除异常冻结标记
     */
    public boolean clearAnomalyFreeze(long id, Object owner) {
        AtomicReference<Boolean> cleared = new AtomicReference<>(false);
        lanes.computeIfPresent(id, (key, lane) -> {
            if (owner != null && lane.owner != owner) {
                return lane;
            }
            if (lane.anomalyFrozen && !lane.evicting) {
                lane.anomalyFrozen = false;
                if (!lane.paymentFrozen && !lane.unknown) {
                    lane.protectedWrite = false;
                    lane.automaticBlocked = lane.dbFailureBlocked || lane.failures > policy.maxRetries();
                    lane.failure = lane.lastDbFailure;
                } else if (lane.paymentFrozen) {
                    lane.failure = "PAYMENT_FROZEN";
                } else if (lane.lastDbFailure != null) {
                    lane.failure = lane.lastDbFailure;
                }
                refreshRisk(id, lane);
                cleared.set(true);
            }
            return lane;
        });
        return cleared.get();
    }

    /**
     * 受信运维强制安全驱逐已处于 {@code ANOMALY_FROZEN} 的脏内存玩家实例（回滚未落盘污染状态，无需重启整服即可让玩家重连从数据库冷读干净存档）。
     * <p>
     * 严格拒绝驱逐存在在途数据库写入（{@code active != null}）、结果不明（{@code UNKNOWN}）、支付冻结（{@code PAYMENT_FROZEN}）或活动写作用域的玩家，
     * 防止在事务未决或支付对账隔离期间误丢权威实例。
     * </p>
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例（为 null 时匹配当前通道驻留对象）
     * @param operatorReason 运维审批原因记录
     * @param removeAction 临界区内执行的无重入在线缓存精确摘除回调
     * @return true 表示成功摘除脏内存实例并释放保存通道
     */
    public boolean forceEvictFrozenAnomaly(
            long id,
            Object owner,
            String operatorReason,
            BooleanSupplier removeAction) {
        return forceEvictFrozenAnomaly(id, owner, operatorReason, null, removeAction);
    }

    /**
     * 两阶段安全驱逐已处于 {@code ANOMALY_FROZEN} 的脏内存玩家实例：
     * 第一阶段在通道临界区先标 {@code evicting=true} 封锁一切写入/解冻，随后在临界区外且实例仍占位于 {@code PlayerManager} 期间执行
     * {@code beforeRemoveCleanup}（清理在线态、跨服下线广播、缓存与 Redis {@code PLAYER_SERVER_ID} 路由锁），杜绝快速重登脑裂，
     * 最后原子摘除内存实例并释放保存通道。
     */
    public boolean forceEvictFrozenAnomaly(
            long id,
            Object owner,
            String operatorReason,
            Runnable beforeRemoveCleanup,
            BooleanSupplier removeAction) {
        if (removeAction == null) {
            return false;
        }
        AtomicReference<Boolean> reserved = new AtomicReference<>(false);
        AtomicReference<Boolean> evicted = new AtomicReference<>(false);
        List<Job> rejected = new ArrayList<>();
        lanes.compute(id, (key, lane) -> {
            if (lane == null || (owner != null && lane.owner != owner)) {
                return lane;
            }
            if (!lane.anomalyFrozen
                    || lane.evicting
                    || lane.paymentFrozen
                    || lane.unknown
                    || lane.active != null
                    || !lane.mutations.isEmpty()) {
                return lane;
            }
            rejected.addAll(lane.queue);
            lane.queue.clear();
            if (beforeRemoveCleanup == null) {
                boolean removed = removeAction.getAsBoolean();
                if (!removed) {
                    return lane;
                }
                lane.deferredTimers.clear();
                MEMORY_ONLY_SANDBOX_IDS.remove(id);
                evicted.set(true);
                return null;
            }
            lane.evicting = true;
            lane.protectedWrite = true;
            lane.automaticBlocked = true;
            reserved.set(true);
            return lane;
        });
        for (Job job : rejected) {
            cancelTimerSafely(id, job);
            job.waiter.tryFail(new SaveFailure("FORCE_EVICTED_ANOMALY", id, job.generation, null));
        }
        if (reserved.get()) {
            try {
                beforeRemoveCleanup.run();
            } catch (Throwable cleanupEx) {
                if (cleanupEx instanceof VirtualMachineError vme) {
                    throw vme;
                }
                log.warn("运维强制驱逐前清理回调异常（仍将继续完成内存实例摘除并返回驱逐结果以确保路由锁释放） playerId={}", id, cleanupEx);
            } finally {
                lanes.compute(id, (key, lane) -> {
                    if (lane == null || (owner != null && lane.owner != owner)) {
                        return lane;
                    }
                    boolean removed = removeAction.getAsBoolean();
                    if (!removed) {
                        lane.evicting = false;
                        return lane;
                    }
                    lane.deferredTimers.clear();
                    MEMORY_ONLY_SANDBOX_IDS.remove(id);
                    evicted.set(true);
                    return null;
                });
            }
        }
        if (evicted.get()) {
            log.warn("运维强制驱逐 ANOMALY_FROZEN 脏内存实例，玩家下次登录将从数据库冷读恢复 playerId={} reason={}",
                    id, operatorReason);
        }
        return evicted.get();
    }

    /**
     * 在最外层请求遭遇未知运行时异常且写作用域已全部关闭后，按请求前净脏状态原子执行驱逐回滚或写保护冻结。
     *
     * @param id 玩家 ID
     * @param owner 权威玩家实例
     * @param cleanBeforeRequest 请求进入前该玩家是否无任何未确认历史变更
     * @param cause 未知运行时异常
     * @param removeAction 临界区内执行的无重入在线缓存精确摘除回调
     * @return 处置结果枚举
     */
    public UnexpectedFailureDisposition handleUnexpectedRequestFailure(
            long id,
            Object owner,
            boolean cleanBeforeRequest,
            Throwable cause,
            BooleanSupplier removeAction) {
        return handleUnexpectedRequestFailure(id, owner, cleanBeforeRequest, -1L, cause, null, removeAction);
    }

    /**
     * 在最外层请求遭遇未知运行时异常且写作用域已全部关闭后，按请求前净脏状态、确认版本一致性与外部清理回调原子执行驱逐回滚或写保护冻结。
     * 若请求期间已发生中途主表落盘（{@code confirmedVersion != initialConfirmedVersion}），禁止盲目驱逐，统一降级为写保护冻结。
     */
    public UnexpectedFailureDisposition handleUnexpectedRequestFailure(
            long id,
            Object owner,
            boolean cleanBeforeRequest,
            long initialConfirmedVersion,
            Throwable cause,
            Runnable beforeRemoveCleanup,
            BooleanSupplier removeAction) {
        if (owner == null || removeAction == null) {
            return UnexpectedFailureDisposition.IGNORED;
        }
        AtomicReference<UnexpectedFailureDisposition> disposition =
                new AtomicReference<>(UnexpectedFailureDisposition.IGNORED);
        AtomicReference<Boolean> reservedForEvict = new AtomicReference<>(false);
        List<Job> rejected = new ArrayList<>();
        String reason = "UNEXPECTED_EXCEPTION_PROTECTED:" + (cause != null ? cause.getClass().getSimpleName() : "Unknown");
        lanes.compute(id, (key, lane) -> {
            if (lane == null || lane.owner != owner || lane.evicting) {
                return lane;
            }
            boolean confirmedVersionUnchanged = initialConfirmedVersion < 0L
                    || lane.confirmedVersion == initialConfirmedVersion;
            boolean safeToEvict = cleanBeforeRequest
                    && confirmedVersionUnchanged
                    && lane.active == null
                    && lane.queue.isEmpty()
                    && lane.deferredTimers.isEmpty()
                    && !lane.unknown
                    && !lane.paymentFrozen
                    && !lane.anomalyFrozen
                    && lane.mutations.isEmpty();
            if (safeToEvict) {
                if (beforeRemoveCleanup == null) {
                    boolean removed = removeAction.getAsBoolean();
                    if (removed) {
                        MEMORY_ONLY_SANDBOX_IDS.remove(id);
                        disposition.set(UnexpectedFailureDisposition.EVICTED_CLEAN_ROLLBACK);
                        return null;
                    }
                } else {
                    lane.evicting = true;
                    lane.anomalyFrozen = true;
                    lane.protectedWrite = true;
                    lane.automaticBlocked = true;
                    lane.failure = reason;
                    reservedForEvict.set(true);
                    return lane;
                }
            }
            lane.anomalyFrozen = true;
            lane.protectedWrite = true;
            lane.automaticBlocked = true;
            lane.failure = reason;
            rejected.addAll(lane.queue);
            lane.queue.clear();
            disposition.set(UnexpectedFailureDisposition.FROZEN_WRITE_PROTECTED);
            return lane;
        });
        for (Job job : rejected) {
            cancelTimerSafely(id, job);
            job.waiter.tryFail(new SaveFailure("ANOMALY_FROZEN", id, job.generation, cause));
        }
        if (reservedForEvict.get()) {
            try {
                beforeRemoveCleanup.run();
            } catch (Throwable cleanupEx) {
                if (cleanupEx instanceof VirtualMachineError vme) {
                    throw vme;
                }
                log.warn("未知异常驱逐前清理回调异常（仍将继续完成内存实例摘除并返回驱逐结果以确保路由锁释放） playerId={}", id, cleanupEx);
            } finally {
                lanes.compute(id, (key, lane) -> {
                    if (lane == null || lane.owner != owner) {
                        return lane;
                    }
                    boolean removed = removeAction.getAsBoolean();
                    if (removed) {
                        MEMORY_ONLY_SANDBOX_IDS.remove(id);
                        disposition.set(UnexpectedFailureDisposition.EVICTED_CLEAN_ROLLBACK);
                        return null;
                    }
                    lane.evicting = false;
                    disposition.set(UnexpectedFailureDisposition.FROZEN_WRITE_PROTECTED);
                    return lane;
                });
            }
        }
        return disposition.get();
    }

    /** 构造冻结态严格登出失败凭证（区分 PAYMENT_FROZEN 与 ANOMALY_FROZEN），避免跨服踢人/关服误判成功 */
    public SaveFailure createFrozenLogoutFailure(long id) {
        Lane lane = lanes.get(id);
        String code = (lane != null && lane.paymentFrozen) ? "PAYMENT_FROZEN" : "ANOMALY_FROZEN";
        return new SaveFailure(code, id, 0L, null);
    }
}
