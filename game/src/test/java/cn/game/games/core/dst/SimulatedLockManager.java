package cn.game.games.core.dst;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.util.LockUtil;
import cn.game.util.dst.LockSimulationHook;
import io.vertx.core.Promise;

/**
 * 基于虚拟时钟的确定性分布式锁仿真管理器（零 Redis 连接）。
 * 实现 {@link LockSimulationHook}，对齐生产 {@link LockUtil} 的默认等待（5s）/租约（30s）与单层 {@code LOCK_} 键前缀语义：
 * <ul>
 *   <li>通过 {@link DeterministicScheduler#currentActorId()} 与按节点递增的 {@code nodeEpochs} 严格追踪锁与在途异步抢锁归属；
 *       节点断电崩溃时递增代次、取消该节点全部在途 {@code ContentionWaiter} 与定时异步抢锁回调，杜绝“幽灵任务复活持锁”；</li>
 *   <li>{@code ContentionWaiter} 在抢锁成功、超时、中断、完成或崩溃时统一从 {@code LockState.releaseListeners} 退订，避免热点锁白耗 {@code maxSteps}；</li>
 *   <li>全量异步锁回调均在 {@link DeterministicScheduler#runAsActor(long, Runnable)} 上下文中执行；</li>
 *   <li>正时长亚毫秒租约/等待向上取整为 {@code 1ms}（绝不截断为 {@code 0} 误变永不过期），且 {@code RLock#unlock}/{@code unlockAsync}
 *       对非持有者/已过期锁按 Redisson 语义抛出 {@link IllegalMonitorStateException}（{@link #unlock(RLock)} 与生产一致捕获记 {@code warn}）。</li>
 * </ul>
 */
public final class SimulatedLockManager implements LockSimulationHook {

	private static final Logger log = LoggerFactory.getLogger(SimulatedLockManager.class);

	/** 与生产 LockUtil.waitTime（5s）对齐的默认异步锁等待时间（毫秒） */
	private static final long DEFAULT_WAIT_MS = TimeUnit.SECONDS.toMillis(LockUtil.waitTime);
	/** 与生产 LockUtil.leaseTime（30s）对齐的默认异步锁租约时间（毫秒） */
	private static final long DEFAULT_LEASE_MS = TimeUnit.SECONDS.toMillis(LockUtil.leaseTime);
	/** 外部模拟持有者专用哨兵节点 ID（避免当前逻辑节点崩溃时误释放外部持锁） */
	private static final String EXTERNAL_OWNER_NODE = "__EXTERNAL__";

	/** 单把锁在虚拟时间轴上的持有状态（严格对齐 Redisson RLock 的 (clientUUID, threadId) 归属语义，禁止跨节点静默重入） */
	private static final class LockState {
		/** 当前持锁逻辑主体 ID */
		private final long ownerActorId;
		/** 当前持锁逻辑节点 ID（对齐 Redisson 客户端 UUID，跨节点互斥不可重入） */
		private final String ownerNodeId;
		/** 持锁时所属节点的启动代次（对齐新 JVM 重启后生成全新 Redisson Client UUID，禁止冷启新进程重入/解锁旧 Watchdog 锁） */
		private final int ownerNodeEpoch;
		/** 同节点同代次同主体可重入持锁计数 */
		private int holdCount;
		/** 虚拟时钟租约到期毫秒时间戳（{@link Long#MAX_VALUE} 表示 Watchdog 自动续期中） */
		private long expiresAtMs;
		/** 阻塞等待此锁释放或过期的唤醒回调列表 */
		private final List<Runnable> releaseListeners = new ArrayList<>();

		private LockState(long ownerActorId, String ownerNodeId, int ownerNodeEpoch, int initialHoldCount, long expiresAtMs) {
			this.ownerActorId = ownerActorId;
			this.ownerNodeId = ownerNodeId;
			this.ownerNodeEpoch = ownerNodeEpoch;
			this.holdCount = initialHoldCount;
			this.expiresAtMs = expiresAtMs;
		}

		private boolean isOwnedBy(long actorId, String nodeId, int nodeEpoch) {
			return this.ownerActorId == actorId
					&& this.ownerNodeId.equals(nodeId)
					&& this.ownerNodeEpoch == nodeEpoch;
		}
	}

	/** 排他租约桶持有记录（对应 Redisson RBucket.trySet） */
	private static final class ExclusiveBucketState {
		/** 持桶逻辑主体 ID */
		private final long ownerActorId;
		/** 持桶逻辑节点 ID */
		private final String ownerNodeId;
		/** 租约到期虚拟时间戳 */
		private final long expiresAtMs;

		private ExclusiveBucketState(long ownerActorId, String ownerNodeId, long expiresAtMs) {
			this.ownerActorId = ownerActorId;
			this.ownerNodeId = ownerNodeId;
			this.expiresAtMs = expiresAtMs;
		}
	}

	/** 单次锁竞争等待上下文（按 LockState 身份去重监听、退出时精准退订、并绑定节点代次防崩溃后幽灵持锁） */
	private final class ContentionWaiter {
		/** 待加锁的有序内部键集合 */
		private final List<String> keys;
		/** 申请锁的逻辑主体 ID */
		private final long ownerId;
		/** 申请锁的所属节点 ID */
		private final String ownerNodeId;
		/** 发起等待时所属节点的启动代次 */
		private final int expectedNodeEpoch;
		/** 申请的租约毫秒数（<=0 表示永不过期） */
		private final long leaseMs;
		/** 等待截止虚拟时间戳 */
		private final long deadline;
		/** 等待结果 Promise（唯一完结出口，防同 tick 超时与释放竞态泄漏锁） */
		private final Promise<Boolean> promise;
		/** 固定身份监听器引用（便于退出时从全部 LockState.releaseListeners 精准退订） */
		private final Runnable releaseListener = this::attemptOrSchedule;
		/** 已挂载监听的 LockState 身份集合（去重防重复追加） */
		private final Set<LockState> registeredStates = Collections.newSetFromMap(new IdentityHashMap<>());
		/** 当前已排期的最早租约唤醒时间戳 */
		private long scheduledWakeupAt = Long.MAX_VALUE;
		/** 当前已排期的租约唤醒取消句柄 */
		private Runnable wakeupCancelHandle;
		/** 已取消或终结标记 */
		private boolean closed;

		private ContentionWaiter(
				List<String> keys,
				long ownerId,
				String ownerNodeId,
				int expectedNodeEpoch,
				long leaseMs,
				long deadline,
				Promise<Boolean> promise) {
			this.keys = keys;
			this.ownerId = ownerId;
			this.ownerNodeId = ownerNodeId;
			this.expectedNodeEpoch = expectedNodeEpoch;
			this.leaseMs = leaseMs;
			this.deadline = deadline;
			this.promise = promise;
		}

		private void cancelWakeupOnly() {
			if (wakeupCancelHandle != null) {
				wakeupCancelHandle.run();
				wakeupCancelHandle = null;
			}
			scheduledWakeupAt = Long.MAX_VALUE;
		}

		private void detachListeners() {
			if (!registeredStates.isEmpty()) {
				for (LockState state : registeredStates) {
					state.releaseListeners.remove(releaseListener);
				}
				registeredStates.clear();
			}
		}

		private void cancelAndDetach() {
			closed = true;
			cancelWakeupOnly();
			detachListeners();
		}

		private void attemptOrSchedule() {
			if (closed || promise.future().isComplete() || clock.nowMillis() > deadline) {
				cancelAndDetach();
				return;
			}
			if (currentNodeEpoch(ownerNodeId) != expectedNodeEpoch) {
				cancelAndDetach();
				promise.tryFail(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNodeId));
				return;
			}
			if (tryAcquireKeys(keys, ownerId, ownerNodeId, expectedNodeEpoch, leaseMs)) {
				cancelAndDetach();
				promise.tryComplete(Boolean.TRUE);
				return;
			}
			long earliestExpiry = Long.MAX_VALUE;
			for (String key : keys) {
				LockState state = locks.get(key);
				if (state != null && !state.isOwnedBy(ownerId, ownerNodeId, expectedNodeEpoch)) {
					if (state.expiresAtMs < earliestExpiry) {
						earliestExpiry = state.expiresAtMs;
					}
					if (registeredStates.add(state)) {
						state.releaseListeners.add(releaseListener);
					}
				}
			}
			if (earliestExpiry <= deadline && earliestExpiry < Long.MAX_VALUE) {
				long wakeupAt = Math.max(clock.nowMillis(), earliestExpiry);
				if (wakeupCancelHandle == null || wakeupAt < scheduledWakeupAt) {
					cancelWakeupOnly();
					scheduledWakeupAt = wakeupAt;
					wakeupCancelHandle = scheduler.scheduleAt(wakeupAt, "lock.leaseWakeup:" + keys, () -> {
						wakeupCancelHandle = null;
						scheduledWakeupAt = Long.MAX_VALUE;
						attemptOrSchedule();
					});
				}
			}
		}
	}

	/** 显式回调分发的仿真 RFuture 状态载体（防止 CompletableFuture.whenComplete 吞没 ArchitectureInvariantError，且支持确定性哈希与 cancel 联动清理） */
	private static final class SimulatedRFutureState<V> {
		/** 单调递增的确定性身份编号（替代 System.identityHashCode 保障 INV-01） */
		private final long id;
		/** 底层结果容器 */
		private final CompletableFuture<V> future = new CompletableFuture<>();
		/** 通过 RFuture#onComplete 注册的回调列表 */
		private final List<BiConsumer<? super V, ? super Throwable>> listeners = new ArrayList<>();
		/** 外部主动调用 RFuture#cancel 时的清理句柄（取消排期任务、退订 ContentionWaiter 并注销 pendingNodeOps） */
		private Runnable onCancel;

		private SimulatedRFutureState(long id) {
			this.id = id;
		}

		private void setOnCancel(Runnable onCancel) {
			this.onCancel = onCancel;
		}

		private boolean isDone() {
			return future.isDone();
		}

		private void complete(V value) {
			this.onCancel = null;
			if (!future.complete(value)) {
				return;
			}
			notifyListeners(value, null);
		}

		private void completeExceptionally(Throwable cause) {
			this.onCancel = null;
			if (!future.completeExceptionally(cause)) {
				return;
			}
			notifyListeners(null, cause);
		}

		private boolean cancel(boolean mayInterruptIfRunning) {
			if (future.isDone()) {
				return false;
			}
			Runnable hook = this.onCancel;
			this.onCancel = null;
			boolean cancelled = future.cancel(mayInterruptIfRunning);
			if (cancelled) {
				if (hook != null) {
					try {
						hook.run();
					} catch (Throwable t) {
						ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
						if (invariant != null) {
							log.error("DST RFuture.cancel 联动清理透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
							throw invariant;
						}
						log.warn("DST RFuture.cancel 联动清理排期任务与等待者异常", t);
					}
				}
				notifyListeners(null, new CancellationException("SimulatedRFuture cancelled"));
			}
			return cancelled;
		}

		private void addOnComplete(BiConsumer<? super V, ? super Throwable> listener) {
			if (listener == null) {
				return;
			}
			if (future.isDone()) {
				V val = future.isCompletedExceptionally() ? null : future.getNow(null);
				Throwable err = extractCause(future);
				invokeListener(listener, val, err);
				return;
			}
			listeners.add(listener);
		}

		private void removeOnComplete(BiConsumer<? super V, ? super Throwable> listener) {
			if (listener != null) {
				listeners.remove(listener);
			}
		}

		private void notifyListeners(V value, Throwable err) {
			if (listeners.isEmpty()) {
				return;
			}
			List<BiConsumer<? super V, ? super Throwable>> snapshot = new ArrayList<>(listeners);
			listeners.clear();
			for (BiConsumer<? super V, ? super Throwable> listener : snapshot) {
				invokeListener(listener, value, err);
			}
		}

		private void invokeListener(BiConsumer<? super V, ? super Throwable> listener, V value, Throwable err) {
			try {
				listener.accept(value, err);
			} catch (Throwable t) {
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("DST RFuture.onComplete 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.warn("DST RFuture.onComplete 回调抛出异常", t);
				if (t instanceof RuntimeException re) {
					throw re;
				}
				if (t instanceof Error e) {
					throw e;
				}
				throw new RuntimeException("SimulatedRFuture onComplete failed", t);
			}
		}
	}

	/** 关联确定性调度器 */
	private final DeterministicScheduler scheduler;
	/** 关联虚拟时钟 */
	private final DeterministicSimClock clock;
	/** 锁仿真专属随机流 */
	private final DeterministicRandomStream random;
	/** 轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 当前逻辑节点 ID 提供者 */
	private final Supplier<String> currentNodeIdSupplier;
	/** 异步锁回调节点身份恢复执行器（恢复 CURRENT_NODE 上下文） */
	private final BiConsumer<String, Runnable> nodeContextRunner;

	/** 两阶段节点崩溃挂起操作：阶段一纯取消排期/退订等待者（零回调），阶段二统一失败化 Promise/RFuture */
	private record PendingNodeOp(Runnable cancelTimersAndDetach, Runnable failCallback) {
	}

	/** 两阶段节点崩溃锁清理句柄：阶段一仅销毁锁表/取消排期/递增代次并收集回调，阶段二统一派发取消与唤醒通知 */
	public static final class PreparedNodeCrash {
		private final String normalizedNode;
		private final int nextEpoch;
		private final List<PendingNodeOp> cancelledOps;
		private final List<Runnable> orderedWakeups;
		private final List<Runnable> orderedReschedules;
		private final int releasedLocks;
		private final int releasedBuckets;
		private final int downgradedWatchdogs;

		private PreparedNodeCrash(
				String normalizedNode,
				int nextEpoch,
				List<PendingNodeOp> cancelledOps,
				List<Runnable> orderedWakeups,
				List<Runnable> orderedReschedules,
				int releasedLocks,
				int releasedBuckets,
				int downgradedWatchdogs) {
			this.normalizedNode = normalizedNode;
			this.nextEpoch = nextEpoch;
			this.cancelledOps = cancelledOps;
			this.orderedWakeups = orderedWakeups;
			this.orderedReschedules = orderedReschedules;
			this.releasedLocks = releasedLocks;
			this.releasedBuckets = releasedBuckets;
			this.downgradedWatchdogs = downgradedWatchdogs;
		}
	}
	/** 当前锁状态表（internalLockKey -> LockState） */
	private final Map<String, LockState> locks = new LinkedHashMap<>();
	/** 非重入排他标记表（acquire/acquireAsync 语义对应 Redisson RBucket.trySet） */
	private final Map<String, ExclusiveBucketState> exclusiveBuckets = new LinkedHashMap<>();
	/** 内置仿真 KV 存储（替代 {@code lockAndRunAsyncBatch} 中的真实 Redis 批读） */
	private final Map<String, Object> simulatedKv = new HashMap<>();
	/** 按节点递增的启动代次（用于识别并拦截崩溃节点的幽灵等锁/异步回调） */
	private final Map<String, Integer> nodeEpochs = new HashMap<>();
	/** 按节点登记的在途等待者与异步抢锁取消句柄 */
	private final Map<String, List<PendingNodeOp>> pendingNodeOps = new HashMap<>();
	/** 节点崩溃时是否立即释放该节点持有的 RLock 可重入锁（默认 true；关闭可用于模拟 Watchdog 30s TTL 残留窗） */
	private boolean releaseLocksOnNodeCrash = true;
	/** 节点崩溃时是否立即释放该节点创建的排他租约桶（默认 false，忠实还原 Redis RBucket.trySet 纯 TTL 租约语义） */
	private boolean releaseExclusiveBucketsOnNodeCrash = false;
	/** 仿真 RFuture 确定性单调身份编号计数器（替代 System.identityHashCode 保障 INV-01） */
	private long nextFutureId = 1L;
	/** 已触发的锁租约过期次数计数 */
	private int leaseExpiryCount = 0;

	/**
	 * 构造确定性分布式锁仿真管理器（默认节点 ID 为 {@code DEFAULT}）。
	 *
	 * @param scheduler 确定性调度器
	 * @param clock 虚拟时钟
	 * @param random 确定性随机流
	 * @param trace 轨迹记录器
	 */
	public SimulatedLockManager(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			DeterministicRandomStream random,
			SimTraceRecorder trace) {
		this(scheduler, clock, random, trace, () -> "DEFAULT");
	}

	/**
	 * 构造带节点身份跟踪的确定性分布式锁仿真管理器。
	 *
	 * @param scheduler 确定性调度器
	 * @param clock 虚拟时钟
	 * @param random 确定性随机流
	 * @param trace 轨迹记录器
	 * @param currentNodeIdSupplier 当前逻辑节点 ID 提供者
	 */
	public SimulatedLockManager(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			Supplier<String> currentNodeIdSupplier) {
		this(scheduler, clock, random, trace, currentNodeIdSupplier, (nodeId, action) -> action.run());
	}

	public SimulatedLockManager(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			Supplier<String> currentNodeIdSupplier,
			BiConsumer<String, Runnable> nodeContextRunner) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.random = Objects.requireNonNull(random, "random must not be null");
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
		this.currentNodeIdSupplier = currentNodeIdSupplier == null ? () -> "DEFAULT" : currentNodeIdSupplier;
		this.nodeContextRunner = nodeContextRunner == null ? (nodeId, action) -> action.run() : nodeContextRunner;
	}

	private void runInOwnerContext(String ownerNode, long ownerId, Runnable action) {
		nodeContextRunner.accept(ownerNode, () -> DeterministicScheduler.runAsActor(ownerId, action));
	}

	/**
	 * 配置节点崩溃时是否立即释放该节点持有的 {@code RLock} 锁（默认 {@code true}；设为 {@code false} 可演练 Watchdog 30s TTL 残留）。
	 *
	 * @param releaseOnCrash 是否在崩溃时立即释放 RLock
	 */
	public void setReleaseLocksOnNodeCrash(boolean releaseOnCrash) {
		this.releaseLocksOnNodeCrash = releaseOnCrash;
	}

	/**
	 * 配置节点崩溃时是否立即释放该节点创建的排他租约桶（默认 {@code false}，忠实还原 Redis {@code RBucket.trySet} 纯 TTL 语义）。
	 *
	 * @param releaseOnCrash 是否在崩溃时立即释放排他租约桶
	 */
	public void setReleaseExclusiveBucketsOnNodeCrash(boolean releaseOnCrash) {
		this.releaseExclusiveBucketsOnNodeCrash = releaseOnCrash;
	}

	/**
	 * 向内置仿真 KV 存储写入键值（用于 {@code lockAndRunAsyncBatch} 零 Redis 读数）。
	 *
	 * @param key 键
	 * @param value 值
	 */
	public void putSimulatedKv(String key, Object value) {
		simulatedKv.put(key, value);
	}

	/**
	 * 从内置仿真 KV 存储读取键值。
	 *
	 * @param key 键
	 * @return 值或 {@code null}
	 */
	public Object getSimulatedKv(String key) {
		return simulatedKv.get(key);
	}

	/**
	 * 返回仿真期间累计观察到的锁租约过期次数。
	 *
	 * @return 租约过期次数
	 */
	public int leaseExpiryCount() {
		return leaseExpiryCount;
	}

	/**
	 * 检查指定业务锁键在当前虚拟时间是否处于锁定状态（自动按 {@link LockUtil#getLockKey(String)} 映射）。
	 *
	 * @param key 业务锁键
	 * @return {@code true} 表示仍被持有且未过期
	 */
	public boolean isKeyLocked(String key) {
		if (key == null || key.isBlank()) {
			return false;
		}
		String internalKey = LockUtil.getLockKey(key);
		purgeExpiredLock(internalKey);
		return locks.containsKey(internalKey);
	}

	/**
	 * 由测试或并发场景模拟另一个远端/逻辑持有者抢占锁并按虚拟租约过期（自动按 {@link LockUtil#getLockKey(String)} 映射，
	 * 归属固定外部哨兵节点 {@code __EXTERNAL__}，不随当前逻辑节点崩溃被误释放）。
	 *
	 * @param key 业务锁键
	 * @param fakeOwnerActorId 模拟持有者逻辑 ID（应与当前 {@link DeterministicScheduler#currentActorId()} 不同）
	 * @param leaseMs 虚拟租约毫秒（{@code <= 0} 表示 Watchdog 自动续期）
	 * @return {@code true} 表示抢占成功
	 */
	public boolean acquireForExternalOwner(String key, long fakeOwnerActorId, long leaseMs) {
		return acquireForExternalOwner(key, fakeOwnerActorId, EXTERNAL_OWNER_NODE, leaseMs);
	}

	/**
	 * 由测试或并发场景以显式指定节点归属模拟外部持有者抢占锁。
	 *
	 * @param key 业务锁键
	 * @param fakeOwnerActorId 模拟持有者逻辑 ID
	 * @param ownerNodeId 显式归属节点 ID
	 * @param leaseMs 虚拟租约毫秒（{@code <= 0} 表示 Watchdog 自动续期）
	 * @return {@code true} 表示抢占成功
	 */
	public boolean acquireForExternalOwner(String key, long fakeOwnerActorId, String ownerNodeId, long leaseMs) {
		return tryAcquireKeys(Collections.singletonList(LockUtil.getLockKey(key)), fakeOwnerActorId, normalizeNode(ownerNodeId), leaseMs);
	}

	/**
	 * 释放指定模拟外部持有者持有的业务锁键。
	 *
	 * @param key 业务锁键
	 * @param fakeOwnerActorId 模拟持有者逻辑 ID
	 * @return {@code true} 表示释放成功
	 */
	public boolean releaseForExternalOwner(String key, long fakeOwnerActorId) {
		return releaseKeys(Collections.singletonList(LockUtil.getLockKey(key)), fakeOwnerActorId, EXTERNAL_OWNER_NODE, false, false);
	}

	/**
	 * 强制释放指定逻辑主体持有的全部可重入锁与排他租约桶。
	 *
	 * @param ownerActorId 目标逻辑主体 ID
	 */
	public void releaseAllLocksForActor(long ownerActorId) {
		String nodeId = currentNodeId();
		int nodeEpoch = currentNodeEpoch(nodeId);
		List<String> heldKeys = new ArrayList<>();
		for (Map.Entry<String, LockState> entry : new ArrayList<>(locks.entrySet())) {
			if (entry.getValue().isOwnedBy(ownerActorId, nodeId, nodeEpoch)) {
				heldKeys.add(entry.getKey());
			}
		}
		if (!heldKeys.isEmpty()) {
			releaseKeys(heldKeys, ownerActorId, nodeId, nodeEpoch, true, false);
		}
		List<String> heldBuckets = new ArrayList<>();
		for (Map.Entry<String, ExclusiveBucketState> entry : new ArrayList<>(exclusiveBuckets.entrySet())) {
			ExclusiveBucketState bucket = entry.getValue();
			if (bucket.ownerActorId == ownerActorId && nodeId.equals(bucket.ownerNodeId)) {
				heldBuckets.add(entry.getKey());
			}
		}
		for (String bucket : heldBuckets) {
			exclusiveBuckets.remove(bucket);
		}
		if (!heldBuckets.isEmpty()) {
			trace.record("LOCK", "EXCLUSIVE_BUCKETS_RELEASED", "actor=" + ownerActorId + ",node=" + nodeId + ",count=" + heldBuckets.size());
		}
	}

	/**
	 * 在目标节点断电崩溃时：
	 * <ol>
	 *   <li>始终递增目标节点 {@code nodeEpochs} 并取消该节点全部在途等待者与异步抢锁回调，彻底杜绝冷启后“幽灵任务复活持锁”；</li>
	 *   <li>当 {@link #setReleaseLocksOnNodeCrash(boolean)} 为 {@code true}（默认）时，按节点精准扣减崩溃节点持锁计数（仅当总计数归零时释放锁，不误伤跨节点重入的存活节点），并释放该节点的排他租约桶；</li>
	 *   <li>当 {@link #setReleaseLocksOnNodeCrash(boolean)} 为 {@code false} 时，将该崩溃节点独占持有的 Watchdog 无限期锁（{@code leaseTime <= 0}）降级为 {@code now + 30s} 默认租约过期，精确还原 Redisson Watchdog 随节点宕机停止续期。</li>
	 * </ol>
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 */
	public void releaseAllLocksForNode(String nodeId) {
		drainPreparedNodeCrash(prepareNodeCrash(nodeId));
	}

	/**
	 * 节点崩溃锁清理阶段一（纯状态销毁，不触发任何同步用户回调）：
	 * 递增目标节点代次、摘除在途等待句柄、清理/降级该节点持有锁与排他租约桶，并返回阶段二待派发清单。
	 */
	public PreparedNodeCrash prepareNodeCrash(String nodeId) {
		String normalizedNode = normalizeNode(nodeId);
		int nextEpoch = currentNodeEpoch(normalizedNode) + 1;
		nodeEpochs.put(normalizedNode, nextEpoch);

		List<PendingNodeOp> removedOps = pendingNodeOps.remove(normalizedNode);
		List<PendingNodeOp> cancelledOps = removedOps == null ? List.of() : new ArrayList<>(removedOps);
		// 阶段一立即取消该节点全部挂起定时排期并退订 ContentionWaiter（纯内部状态清理，零用户回调）
		for (PendingNodeOp op : cancelledOps) {
			if (op.cancelTimersAndDetach() != null) {
				try {
					op.cancelTimersAndDetach().run();
				} catch (Throwable ignored) {
					// 取消排期与退订仅置位内部状态
				}
			}
		}

		int releasedLocks = 0;
		int releasedBuckets = 0;
		int downgradedWatchdogs = 0;
		List<Runnable> orderedWakeups = new ArrayList<>();
		List<Runnable> orderedReschedules = new ArrayList<>();
		long watchdogExpiryAt = DeterministicScheduler.saturatedAdd(clock.nowMillis(), DEFAULT_LEASE_MS);
		if (releaseLocksOnNodeCrash) {
			Set<Runnable> seenWakeups = Collections.newSetFromMap(new IdentityHashMap<>());
			for (Map.Entry<String, LockState> entry : new ArrayList<>(locks.entrySet())) {
				LockState state = entry.getValue();
				if (normalizedNode.equals(state.ownerNodeId)) {
					releasedLocks++;
					locks.remove(entry.getKey());
					for (Runnable wakeup : state.releaseListeners) {
						if (seenWakeups.add(wakeup)) {
							orderedWakeups.add(wakeup);
						}
					}
					state.releaseListeners.clear();
				}
			}
		} else {
			// Watchdog 失活语义：将崩溃节点持有的无限租约降级为 now + DEFAULT_LEASE_MS (30s) 到期
			Set<Runnable> seenReschedules = Collections.newSetFromMap(new IdentityHashMap<>());
			for (LockState state : locks.values()) {
				if (normalizedNode.equals(state.ownerNodeId) && state.expiresAtMs == Long.MAX_VALUE) {
					state.expiresAtMs = watchdogExpiryAt;
					downgradedWatchdogs++;
					for (Runnable wakeup : state.releaseListeners) {
						if (seenReschedules.add(wakeup)) {
							orderedReschedules.add(wakeup);
						}
					}
				}
			}
		}
		if (releaseExclusiveBucketsOnNodeCrash) {
			List<String> heldBuckets = new ArrayList<>();
			for (Map.Entry<String, ExclusiveBucketState> entry : new ArrayList<>(exclusiveBuckets.entrySet())) {
				if (normalizedNode.equals(entry.getValue().ownerNodeId)) {
					heldBuckets.add(entry.getKey());
				}
			}
			for (String bucket : heldBuckets) {
				exclusiveBuckets.remove(bucket);
			}
			releasedBuckets = heldBuckets.size();
		} else {
			// 默认忠实还原 Redis RBucket.trySet 纯 TTL 租约：节点崩溃不删除未到期桶，仅将非法无限租约收敛为默认 30s
			for (Map.Entry<String, ExclusiveBucketState> entry : new ArrayList<>(exclusiveBuckets.entrySet())) {
				ExclusiveBucketState bucket = entry.getValue();
				if (normalizedNode.equals(bucket.ownerNodeId) && bucket.expiresAtMs == Long.MAX_VALUE) {
					exclusiveBuckets.put(entry.getKey(),
							new ExclusiveBucketState(bucket.ownerActorId, bucket.ownerNodeId, watchdogExpiryAt));
					downgradedWatchdogs++;
				}
			}
		}
		return new PreparedNodeCrash(
				normalizedNode, nextEpoch, cancelledOps, orderedWakeups, orderedReschedules,
				releasedLocks, releasedBuckets, downgradedWatchdogs);
	}

	/**
	 * 节点崩溃锁清理阶段二（失败回调与等待者唤醒派发）：
	 * 仅在节点易失内存/保存协调器/锁表全部销毁完毕后执行，确保用户失败回调观测到一致的冷启后状态。
	 */
	public void drainPreparedNodeCrash(PreparedNodeCrash prepared) {
		if (prepared == null) {
			return;
		}
		int cancelledCount = 0;
		VirtualMachineError fatalVme = null;
		ArchitectureInvariantError highestInvariant = null;
		for (PendingNodeOp op : prepared.cancelledOps) {
			cancelledCount++;
			if (op.failCallback() == null) {
				continue;
			}
			try {
				op.failCallback().run();
			} catch (Throwable t) {
				if (t instanceof VirtualMachineError vme) {
					if (fatalVme == null) {
						fatalVme = vme;
					} else if (fatalVme != vme) {
						fatalVme.addSuppressed(vme);
					}
				} else {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("取消崩溃节点在途锁任务透传架构不变量违背 node={} code={}",
								prepared.normalizedNode, invariant.getInvariantCode(), invariant);
						if (highestInvariant == null) {
							highestInvariant = invariant;
						} else if (highestInvariant != invariant) {
							highestInvariant.addSuppressed(invariant);
						}
					} else {
						log.warn("取消崩溃节点在途锁任务异常 node={}", prepared.normalizedNode, t);
					}
				}
			}
		}
		for (Runnable wakeup : prepared.orderedWakeups) {
			scheduler.enqueueImmediate("lock.nodeCrashWakeup", wakeup);
		}
		for (Runnable reschedule : prepared.orderedReschedules) {
			scheduler.enqueueImmediate("lock.watchdogExpirySchedule", reschedule);
		}
		if (cancelledCount > 0 || prepared.releasedLocks > 0 || prepared.releasedBuckets > 0 || prepared.downgradedWatchdogs > 0) {
			trace.record(prepared.normalizedNode, "NODE_CRASH_LOCKS_RELEASED",
					"epoch=" + prepared.nextEpoch + ",cancelledOps=" + cancelledCount
							+ ",locks=" + prepared.releasedLocks + ",buckets=" + prepared.releasedBuckets
							+ ",watchdogDowngraded=" + prepared.downgradedWatchdogs);
		}
		if (fatalVme != null) {
			if (highestInvariant != null) {
				fatalVme.addSuppressed(highestInvariant);
			}
			throw fatalVme;
		}
		if (highestInvariant != null) {
			throw highestInvariant;
		}
	}

	@Override
	public boolean acquire(String key, long leaseTime, TimeUnit unit) {
		return acquireForNode(key, leaseTime, unit, DeterministicScheduler.currentActorId(), currentNodeId());
	}

	@Override
	public RFuture<Boolean> acquireAsync(String key, long leaseTime, TimeUnit unit) {
		SimulatedRFutureState<Boolean> state = new SimulatedRFutureState<>(nextFutureId++);
		long ownerId = DeterministicScheduler.currentActorId();
		String ownerNode = currentNodeId();
		int capturedEpoch = currentNodeEpoch(ownerNode);
		int delay = random.nextIntBetween(0, 2);
		Runnable[] cancelRef = new Runnable[1];
		PendingNodeOp op = new PendingNodeOp(
				() -> {
					if (cancelRef[0] != null) {
						cancelRef[0].run();
					}
				},
				() -> runInOwnerContext(ownerNode, ownerId, () ->
						state.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNode))));
		state.setOnCancel(() -> {
			untrackPendingNodeOp(ownerNode, op);
			op.cancelTimersAndDetach().run();
			op.failCallback().run();
		});
		trackPendingNodeOp(ownerNode, op);
		cancelRef[0] = scheduler.scheduleAfter(delay, "lock.acquireAsync:" + key, () -> {
			untrackPendingNodeOp(ownerNode, op);
			if (state.isDone()) {
				return;
			}
			if (currentNodeEpoch(ownerNode) != capturedEpoch) {
				runInOwnerContext(ownerNode, ownerId, () ->
						state.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNode)));
				return;
			}
			runInOwnerContext(ownerNode, ownerId, () -> state.complete(acquireForNode(key, leaseTime, unit, ownerId, ownerNode)));
		});
		return wrapRFuture(state);
	}

	private boolean acquireForNode(String key, long leaseTime, TimeUnit unit, long ownerId, String ownerNode) {
		if (key == null) {
			return false;
		}
		long now = clock.nowMillis();
		ExclusiveBucketState existing = exclusiveBuckets.get(key);
		if (existing != null && existing.expiresAtMs <= now) {
			exclusiveBuckets.remove(key);
			leaseExpiryCount++;
			trace.record("LOCK", "LOCK_LEASE_EXPIRY", "bucket=" + key);
			existing = null;
		}
		if (existing != null) {
			trace.record("LOCK", "ACQUIRE_CONTENDED", "key=" + key);
			return false;
		}
		long leaseMs = toMillisOrInfinite(leaseTime, unit);
		long expiresAt = leaseMs == Long.MAX_VALUE ? Long.MAX_VALUE : DeterministicScheduler.saturatedAdd(now, leaseMs);
		exclusiveBuckets.put(key, new ExclusiveBucketState(ownerId, ownerNode, expiresAt));
		trace.record("LOCK", "ACQUIRE_OK", "key=" + key + ",leaseMs=" + leaseMs);
		return true;
	}

	@Override
	public RLock tryLockSync(long waitTime, long leaseTime, TimeUnit unit, String... lockKeys) {
		List<String> normalized = normalizeLockKeys(lockKeys);
		if (normalized.isEmpty()) {
			return null;
		}
		return tryLockInternalKeysSync(normalized, waitTime, leaseTime, unit);
	}

	private RLock tryLockInternalKeysSync(List<String> internalKeys, long waitTime, long leaseTime, TimeUnit unit) {
		long ownerId = DeterministicScheduler.currentActorId();
		String ownerNode = currentNodeId();
		int capturedEpoch = currentNodeEpoch(ownerNode);
		long leaseMs = leaseTime <= 0L ? -1L : toPositiveMillis(leaseTime, unit);
		long waitMs = waitTime <= 0L ? 0L : toPositiveMillis(waitTime, unit);

		if (tryAcquireKeys(internalKeys, ownerId, ownerNode, leaseMs)) {
			return createSimulatedRLock(internalKeys);
		}
		if (waitMs <= 0L) {
			trace.record("LOCK", "TRYLOCK_FAIL", "keys=" + internalKeys);
			return null;
		}

		Promise<Boolean> acquiredPromise = Promise.promise();
		long deadline = DeterministicScheduler.saturatedAdd(clock.nowMillis(), waitMs);
		ContentionWaiter waiter = new ContentionWaiter(
				internalKeys, ownerId, ownerNode, capturedEpoch, leaseMs, deadline, acquiredPromise);
		PendingNodeOp op = new PendingNodeOp(
				waiter::cancelAndDetach,
				() -> acquiredPromise.tryComplete(Boolean.FALSE));
		trackPendingNodeOp(ownerNode, op);
		waiter.attemptOrSchedule();

		try {
			Boolean ok = scheduler.awaitWithException(acquiredPromise.future(), waitMs, TimeUnit.MILLISECONDS);
			if (Boolean.TRUE.equals(ok)) {
				return createSimulatedRLock(internalKeys);
			}
			return null;
		} catch (TimeoutException e) {
			waiter.cancelAndDetach();
			acquiredPromise.tryComplete(Boolean.FALSE);
			if (currentNodeEpoch(ownerNode) == capturedEpoch
					&& clock.nowMillis() == deadline
					&& tryAcquireKeys(internalKeys, ownerId, ownerNode, leaseMs)) {
				return createSimulatedRLock(internalKeys);
			}
			log.warn("DST 仿真锁等待虚拟超时 keys={} waitMs={}", internalKeys, waitMs, e);
			trace.record("LOCK", "TRYLOCK_TIMEOUT", "keys=" + internalKeys + ",waitMs=" + waitMs);
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			waiter.cancelAndDetach();
			acquiredPromise.tryComplete(Boolean.FALSE);
			log.warn("DST 仿真锁等待被中断 keys={}", internalKeys, e);
			return null;
		} catch (ExecutionException e) {
			waiter.cancelAndDetach();
			acquiredPromise.tryComplete(Boolean.FALSE);
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DST 仿真锁等待透传架构不变量违背 keys={} code={}", internalKeys, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST 仿真锁等待异常 keys={}", internalKeys, e);
			return null;
		} finally {
			waiter.cancelAndDetach();
			untrackPendingNodeOp(ownerNode, op);
		}
	}

	@Override
	public RLock tryLockNoWait(int leaseTime, String... keys) {
		return tryLockSync(0L, leaseTime, TimeUnit.SECONDS, keys);
	}

	@Override
	public RLock tryLockNoExpiredNoWaitSync(String... lockKeys) {
		return tryLockSync(0L, -1L, TimeUnit.SECONDS, lockKeys);
	}

	@Override
	public RFuture<Boolean> lockAsync(String... lockKeys) {
		List<String> normalized = normalizeLockKeys(lockKeys);
		long ownerId = DeterministicScheduler.currentActorId();
		String ownerNode = currentNodeId();
		return scheduleAsyncAcquire(normalized, ownerId, ownerNode, DEFAULT_WAIT_MS, DEFAULT_LEASE_MS, "lock.lockAsync", true);
	}

	@Override
	public void lockAndRunAsync(Consumer<? super Boolean> action, String... lockKeys) {
		Objects.requireNonNull(action, "action must not be null");
		List<String> normalized = normalizeLockKeys(lockKeys);
		long ownerId = DeterministicScheduler.currentActorId();
		String ownerNode = currentNodeId();
		int capturedEpoch = currentNodeEpoch(ownerNode);
		RFuture<Boolean> acquireFuture = scheduleAsyncAcquire(
				normalized, ownerId, ownerNode, DEFAULT_WAIT_MS, DEFAULT_LEASE_MS, "lock.lockAndRunAsync", true);
		acquireFuture.onComplete((acquired, err) -> {
			if (currentNodeEpoch(ownerNode) != capturedEpoch) {
				// 发起节点已断电崩溃，严禁复活执行崩溃前的业务回调
				return;
			}
			runInOwnerContext(ownerNode, ownerId, () -> {
				boolean ok = err == null && Boolean.TRUE.equals(acquired);
				try {
					action.accept(ok);
				} catch (Throwable t) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("DST lockAndRunAsync 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
						throw invariant;
					}
					log.warn("DST lockAndRunAsync 回调异常 keys={}", normalized, t);
					if (t instanceof RuntimeException re) {
						throw re;
					}
					throw new RuntimeException("lockAndRunAsync callback failed", t);
				} finally {
					if (ok) {
						releaseKeys(normalized, ownerId, ownerNode, capturedEpoch, false, false);
					}
				}
			});
		});
	}

	@Override
	public void lockAndRunAsyncBatch(Consumer<List<?>> action, Consumer<?> failAction, String... keys) {
		Objects.requireNonNull(action, "action must not be null");
		List<String> rawKeyList = keys == null ? Collections.emptyList() : Arrays.asList(keys);
		// 对齐修复后的生产 LockUtil#lockAndRunAsync(batch)：单层 LOCK_ 前缀
		List<String> normalized = normalizeLockKeys(keys);
		long ownerId = DeterministicScheduler.currentActorId();
		String ownerNode = currentNodeId();
		int capturedEpoch = currentNodeEpoch(ownerNode);
		RFuture<Boolean> acquireFuture = scheduleAsyncAcquire(
				normalized, ownerId, ownerNode, DEFAULT_WAIT_MS, DEFAULT_LEASE_MS, "lock.lockAndRunAsyncBatch", true);
		acquireFuture.onComplete((acquired, err) -> {
			if (currentNodeEpoch(ownerNode) != capturedEpoch) {
				// 发起节点已断电崩溃，严禁复活执行崩溃前的批读回调
				return;
			}
			runInOwnerContext(ownerNode, ownerId, () -> {
				boolean ok = err == null && Boolean.TRUE.equals(acquired);
				if (!ok) {
					if (failAction != null) {
						failAction.accept(null);
					}
					return;
				}
				try {
					List<Object> values = new ArrayList<>(rawKeyList.size());
					for (String key : rawKeyList) {
						values.add(simulatedKv.get(key));
					}
					action.accept(values);
				} catch (Throwable t) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("DST lockAndRunAsyncBatch 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
						throw invariant;
					}
					log.warn("DST lockAndRunAsyncBatch 回调异常 keys={}", normalized, t);
					if (t instanceof RuntimeException re) {
						throw re;
					}
					throw new RuntimeException("lockAndRunAsyncBatch callback failed", t);
				} finally {
					releaseKeys(normalized, ownerId, ownerNode, capturedEpoch, false, false);
				}
			});
		});
	}

	@Override
	public void unlock(RLock lock) {
		if (lock == null) {
			return;
		}
		try {
			lock.unlock();
		} catch (IllegalMonitorStateException e) {
			// 对齐生产 LockUtil#unlock：unlockAsync 失败仅记 warn 不向调用方抛未检异常
			log.warn("DST LockUtil.unlock 忽略非持有者或已过期锁释放异常 lock={}", lock.getName(), e);
		}
	}

	@Override
	public RLock initLock(String... lockKeys) {
		if (lockKeys == null || lockKeys.length == 0) {
			throw new IllegalArgumentException("locks cannot be null or empty");
		}
		List<String> normalized = normalizeLockKeys(lockKeys);
		if (normalized.isEmpty()) {
			throw new IllegalArgumentException("locks cannot be null or empty");
		}
		return createSimulatedRLock(normalized);
	}

	private RFuture<Boolean> scheduleAsyncAcquire(
			List<String> internalKeys,
			long ownerId,
			String ownerNode,
			long waitMs,
			long leaseMs,
			String labelPrefix,
			boolean jitterInitialDelay) {
		int capturedEpoch = currentNodeEpoch(ownerNode);
		SimulatedRFutureState<Boolean> tryState = new SimulatedRFutureState<>(nextFutureId++);
		int initialDelay = jitterInitialDelay ? random.nextIntBetween(0, 2) : 0;

		Runnable[] initialCancelRef = new Runnable[1];
		Runnable[] timeoutCancelRef = new Runnable[1];
		ContentionWaiter[] waiterRef = new ContentionWaiter[1];
		PendingNodeOp op = new PendingNodeOp(
				() -> {
					if (initialCancelRef[0] != null) {
						initialCancelRef[0].run();
					}
					if (timeoutCancelRef[0] != null) {
						timeoutCancelRef[0].run();
					}
					if (waiterRef[0] != null) {
						waiterRef[0].cancelAndDetach();
					}
				},
				() -> runInOwnerContext(ownerNode, ownerId, () ->
						tryState.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNode))));
		tryState.setOnCancel(() -> {
			untrackPendingNodeOp(ownerNode, op);
			op.cancelTimersAndDetach().run();
			op.failCallback().run();
		});
		trackPendingNodeOp(ownerNode, op);

		Runnable attemptTask = () -> {
			if (tryState.isDone()) {
				untrackPendingNodeOp(ownerNode, op);
				return;
			}
			if (currentNodeEpoch(ownerNode) != capturedEpoch) {
				untrackPendingNodeOp(ownerNode, op);
				runInOwnerContext(ownerNode, ownerId, () ->
						tryState.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNode)));
				return;
			}
			if (internalKeys.isEmpty()) {
				untrackPendingNodeOp(ownerNode, op);
				runInOwnerContext(ownerNode, ownerId, () -> tryState.complete(Boolean.FALSE));
				return;
			}
			if (tryAcquireKeys(internalKeys, ownerId, ownerNode, capturedEpoch, leaseMs)) {
				untrackPendingNodeOp(ownerNode, op);
				runInOwnerContext(ownerNode, ownerId, () -> tryState.complete(Boolean.TRUE));
				return;
			}
			if (waitMs <= 0L) {
				untrackPendingNodeOp(ownerNode, op);
				runInOwnerContext(ownerNode, ownerId, () -> tryState.complete(Boolean.FALSE));
				return;
			}
			Promise<Boolean> waitPromise = Promise.promise();
			long waitDeadline = DeterministicScheduler.saturatedAdd(clock.nowMillis(), waitMs);
			ContentionWaiter waiter = new ContentionWaiter(
					internalKeys, ownerId, ownerNode, capturedEpoch, leaseMs, waitDeadline, waitPromise);
			waiterRef[0] = waiter;
			waitPromise.future().onComplete(ar -> {
				waiter.cancelAndDetach();
				if (timeoutCancelRef[0] != null) {
					timeoutCancelRef[0].run();
				}
				untrackPendingNodeOp(ownerNode, op);
				if (tryState.isDone()) {
					if (ar.succeeded() && Boolean.TRUE.equals(ar.result())) {
						// 若极端竞态下 RFuture 已被取消但等待者刚获锁，立即回滚释放防止漏锁
						releaseKeys(internalKeys, ownerId, ownerNode, capturedEpoch, false, false);
					}
					return;
				}
				if (ar.failed()) {
					runInOwnerContext(ownerNode, ownerId, () -> tryState.completeExceptionally(ar.cause()));
					return;
				}
				runInOwnerContext(ownerNode, ownerId, () -> tryState.complete(Boolean.TRUE.equals(ar.result())));
			});
			waiter.attemptOrSchedule();
			timeoutCancelRef[0] = scheduler.scheduleAt(waitDeadline, labelPrefix + "Timeout:" + internalKeys, () -> {
				waiter.cancelAndDetach();
				if (tryState.isDone()) {
					return;
				}
				if (currentNodeEpoch(ownerNode) != capturedEpoch) {
					waitPromise.tryFail(new CancellationException("DST_LOCK_NODE_CRASHED node=" + ownerNode));
					return;
				}
				if (!waitPromise.future().isComplete()
						&& clock.nowMillis() == waitDeadline
						&& tryAcquireKeys(internalKeys, ownerId, ownerNode, capturedEpoch, leaseMs)) {
					waitPromise.tryComplete(Boolean.TRUE);
					return;
				}
				waitPromise.tryComplete(Boolean.FALSE);
			});
		};

		if (jitterInitialDelay) {
			initialCancelRef[0] = scheduler.scheduleAfter(initialDelay, labelPrefix + ":" + internalKeys, attemptTask);
		} else {
			initialCancelRef[0] = scheduler.scheduleAfter(0L, labelPrefix + ":" + internalKeys, attemptTask);
		}
		return wrapRFuture(tryState);
	}

	private boolean tryAcquireKeys(List<String> keys, long ownerId, String ownerNode, long leaseMs) {
		return tryAcquireKeys(keys, ownerId, ownerNode, currentNodeEpoch(ownerNode), leaseMs);
	}

	private boolean tryAcquireKeys(List<String> keys, long ownerId, String ownerNode, int ownerEpoch, long leaseMs) {
		long now = clock.nowMillis();
		for (String key : keys) {
			purgeExpiredLock(key);
			LockState existing = locks.get(key);
			if (existing != null && !existing.isOwnedBy(ownerId, ownerNode, ownerEpoch)) {
				return false;
			}
		}
		long expiresAt = leaseMs <= 0L ? Long.MAX_VALUE : DeterministicScheduler.saturatedAdd(now, leaseMs);
		for (String key : keys) {
			LockState existing = locks.get(key);
			if (existing == null) {
				locks.put(key, new LockState(ownerId, ownerNode, ownerEpoch, 1, expiresAt));
			} else {
				existing.holdCount++;
				// 同节点同代次同主体重入保长不缩租约
				existing.expiresAtMs = Math.max(existing.expiresAtMs, expiresAt);
			}
		}
		trace.record("LOCK", "LOCK_ACQUIRED", "keys=" + keys + ",owner=" + ownerId + ",node=" + ownerNode + ",epoch=" + ownerEpoch + ",leaseMs=" + leaseMs);
		return true;
	}

	private boolean releaseKeys(List<String> keys, long ownerId, String releaseNodeId, boolean force, boolean strictOwnerCheck) {
		return releaseKeys(keys, ownerId, releaseNodeId, currentNodeEpoch(releaseNodeId), force, strictOwnerCheck);
	}

	private boolean releaseKeys(List<String> keys, long ownerId, String releaseNodeId, int releaseEpoch, boolean force, boolean strictOwnerCheck) {
		if (strictOwnerCheck && !force) {
			for (String key : keys) {
				purgeExpiredLock(key);
				LockState state = locks.get(key);
				if (state == null || !state.isOwnedBy(ownerId, releaseNodeId, releaseEpoch)) {
					throw new IllegalMonitorStateException(
							"attempt to unlock lock, not locked by current (node=" + releaseNodeId + ", epoch=" + releaseEpoch + ", actorId=" + ownerId + "), key=" + key);
				}
			}
		}
		boolean releasedAny = false;
		List<Runnable> orderedWakeups = new ArrayList<>();
		Set<Runnable> seenWakeups = Collections.newSetFromMap(new IdentityHashMap<>());
		for (String key : keys) {
			purgeExpiredLock(key);
			LockState state = locks.get(key);
			if (state == null) {
				continue;
			}
			if (!force && !state.isOwnedBy(ownerId, releaseNodeId, releaseEpoch)) {
				continue;
			}
			boolean fullyReleased = force || (--state.holdCount <= 0);
			if (fullyReleased) {
				locks.remove(key);
				for (Runnable wakeup : state.releaseListeners) {
					if (seenWakeups.add(wakeup)) {
						orderedWakeups.add(wakeup);
					}
				}
				state.releaseListeners.clear();
				releasedAny = true;
			}
		}
		if (releasedAny) {
			trace.record("LOCK", "LOCK_RELEASED", "keys=" + keys + ",owner=" + ownerId + ",node=" + releaseNodeId + ",force=" + force);
		}
		for (Runnable wakeup : orderedWakeups) {
			scheduler.enqueueImmediate("lock.wakeup", wakeup);
		}
		return releasedAny;
	}

	private void purgeExpiredLock(String key) {
		LockState state = locks.get(key);
		if (state != null && state.expiresAtMs <= clock.nowMillis()) {
			locks.remove(key);
			leaseExpiryCount++;
			trace.record("LOCK", "LOCK_LEASE_EXPIRY", "key=" + key + ",expiredAt=" + state.expiresAtMs);
			List<Runnable> wakeups = new ArrayList<>(state.releaseListeners);
			state.releaseListeners.clear();
			for (Runnable wakeup : wakeups) {
				scheduler.enqueueImmediate("lock.leaseExpiryWakeup", wakeup);
			}
		}
	}

	/** 对齐生产 LockUtil#initLock：为每个非空白业务锁键统一附加单层 {@code LOCK_} 前缀并按字典序去重排序。 */
	private List<String> normalizeLockKeys(String... lockKeys) {
		if (lockKeys == null || lockKeys.length == 0) {
			return Collections.emptyList();
		}
		TreeSet<String> sorted = new TreeSet<>();
		for (String key : lockKeys) {
			if (key != null && !key.isBlank()) {
				sorted.add(LockUtil.getLockKey(key));
			}
		}
		return new ArrayList<>(sorted);
	}

	private int currentNodeEpoch(String nodeId) {
		return nodeEpochs.getOrDefault(normalizeNode(nodeId), 1);
	}

	private void trackPendingNodeOp(String nodeId, PendingNodeOp cancelOp) {
		pendingNodeOps.computeIfAbsent(normalizeNode(nodeId), k -> new ArrayList<>()).add(cancelOp);
	}

	private void untrackPendingNodeOp(String nodeId, PendingNodeOp cancelOp) {
		String normalized = normalizeNode(nodeId);
		List<PendingNodeOp> list = pendingNodeOps.get(normalized);
		if (list != null) {
			list.remove(cancelOp);
			if (list.isEmpty()) {
				pendingNodeOps.remove(normalized, list);
			}
		}
	}

	private String currentNodeId() {
		return normalizeNode(currentNodeIdSupplier.get());
	}

	private static String normalizeNode(String nodeId) {
		return (nodeId == null || nodeId.isBlank()) ? "DEFAULT" : nodeId;
	}

	/** 将正时长转换为毫秒，亚毫秒正时长向上取整为 1ms，防止静默截断为 0ms 误升级为永不过期。 */
	private static long toPositiveMillis(long value, TimeUnit unit) {
		if (value <= 0L) {
			return 0L;
		}
		long millis = unit == null ? value : unit.toMillis(value);
		return Math.max(1L, millis);
	}

	private static long toMillisOrInfinite(long leaseTime, TimeUnit unit) {
		if (leaseTime <= 0L) {
			return Long.MAX_VALUE;
		}
		return toPositiveMillis(leaseTime, unit);
	}

	private static Throwable extractCause(CompletableFuture<?> cf) {
		if (!cf.isCompletedExceptionally()) {
			return null;
		}
		if (cf.isCancelled()) {
			return new CancellationException("SimulatedRFuture cancelled");
		}
		return cf.exceptionNow();
	}

	private RLock createSimulatedRLock(List<String> keys) {
		String displayName = keys.size() == 1 ? keys.get(0) : "MultiLock" + keys;
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			long callerId = DeterministicScheduler.currentActorId();
			String callerNode = currentNodeId();
			switch (name) {
				case "toString":
					return "SimulatedRLock[" + displayName + "]";
				case "hashCode":
					return keys.hashCode();
				case "equals":
					return proxy == (args == null || args.length == 0 ? null : args[0]);
				case "getName":
					return displayName;
				case "isLocked":
					for (String k : keys) {
						purgeExpiredLock(k);
						if (locks.containsKey(k)) {
							return true;
						}
					}
					return false;
				case "isHeldByCurrentThread":
					return isHeldBy(keys, callerId, callerNode);
				case "isHeldByThread":
					return isHeldBy(keys, ((Number) args[0]).longValue(), callerNode);
				case "getHoldCount":
					return holdCountOf(keys, callerId, callerNode);
				case "lock":
					long rawLockLease = (args != null && args.length >= 2) ? ((Number) args[0]).longValue() : -1L;
					long lockLeaseMs = rawLockLease <= 0L ? -1L : toPositiveMillis(rawLockLease, (TimeUnit) args[1]);
					if (!tryAcquireKeys(keys, callerId, callerNode, lockLeaseMs)) {
						int capturedEpoch = currentNodeEpoch(callerNode);
						Promise<Boolean> lockPromise = Promise.promise();
						ContentionWaiter lockWaiter = new ContentionWaiter(
								keys, callerId, callerNode, capturedEpoch, lockLeaseMs, Long.MAX_VALUE, lockPromise);
						PendingNodeOp op = new PendingNodeOp(
								lockWaiter::cancelAndDetach,
								() -> lockPromise.tryFail(new CancellationException("DST_LOCK_NODE_CRASHED node=" + callerNode)));
						trackPendingNodeOp(callerNode, op);
						try {
							lockWaiter.attemptOrSchedule();
							scheduler.join(lockPromise.future());
						} finally {
							lockWaiter.cancelAndDetach();
							untrackPendingNodeOp(callerNode, op);
						}
					}
					return null;
				case "tryLock":
					if (args == null || args.length == 0) {
						return tryAcquireKeys(keys, callerId, callerNode, -1L);
					}
					if (args.length == 2) {
						long wait = ((Number) args[0]).longValue();
						TimeUnit unit = (TimeUnit) args[1];
						return tryLockInternalKeysSync(keys, wait, -1L, unit) != null;
					}
					long wait = ((Number) args[0]).longValue();
					long lease = ((Number) args[1]).longValue();
					TimeUnit unit = (TimeUnit) args[2];
					return tryLockInternalKeysSync(keys, wait, lease, unit) != null;
				case "tryLockAsync":
					return handleTryLockAsync(keys, callerId, callerNode, args);
				case "unlock":
					releaseKeys(keys, callerId, callerNode, false, true);
					return null;
				case "forceUnlock":
					return releaseKeys(keys, callerId, callerNode, true, false);
				case "unlockAsync":
					long targetOwner = (args != null && args.length >= 1) ? ((Number) args[0]).longValue() : callerId;
					int unlockEpoch = currentNodeEpoch(callerNode);
					SimulatedRFutureState<Void> unlockState = new SimulatedRFutureState<>(nextFutureId++);
					Runnable[] unlockCancelRef = new Runnable[1];
					PendingNodeOp unlockOp = new PendingNodeOp(
							() -> {
								if (unlockCancelRef[0] != null) {
									unlockCancelRef[0].run();
								}
							},
							() -> runInOwnerContext(callerNode, targetOwner, () ->
									unlockState.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + callerNode))));
					unlockState.setOnCancel(() -> {
						untrackPendingNodeOp(callerNode, unlockOp);
						unlockOp.cancelTimersAndDetach().run();
						unlockOp.failCallback().run();
					});
					trackPendingNodeOp(callerNode, unlockOp);
					unlockCancelRef[0] = scheduler.scheduleAfter(0L, "lock.unlockAsync:" + keys, () -> {
						untrackPendingNodeOp(callerNode, unlockOp);
						if (unlockState.isDone()) {
							return;
						}
						if (currentNodeEpoch(callerNode) != unlockEpoch) {
							runInOwnerContext(callerNode, targetOwner, () ->
									unlockState.completeExceptionally(new CancellationException("DST_LOCK_NODE_CRASHED node=" + callerNode)));
							return;
						}
						runInOwnerContext(callerNode, targetOwner, () -> {
							try {
								releaseKeys(keys, targetOwner, callerNode, unlockEpoch, false, true);
								unlockState.complete(null);
							} catch (IllegalMonitorStateException imse) {
								log.warn("DST unlockAsync 非持有者或已过期锁释放失败 keys={} owner={}", keys, targetOwner, imse);
								unlockState.completeExceptionally(imse);
							}
						});
					});
					return wrapRFuture(unlockState);
				case "remainTimeToLive":
					return remainTimeToLiveOf(keys);
				default:
					throw new UnsupportedOperationException("SimulatedRLock does not support method: " + name);
			}
		};
		return (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[] { RLock.class }, handler);
	}

	private RFuture<Boolean> handleTryLockAsync(List<String> keys, long defaultCallerId, String callerNode, Object[] args) {
		long effectiveOwner = defaultCallerId;
		long asyncWaitMs = 0L;
		// 对齐 Redisson tryLockAsync 0/1/2 参默认 watchdog 语义（-1L）
		long asyncLeaseMs = -1L;
		if (args != null) {
			if (args.length == 1 && args[0] instanceof Number num) {
				effectiveOwner = num.longValue();
			} else if (args.length == 2 && args[1] instanceof TimeUnit unit) {
				asyncWaitMs = toPositiveMillis(((Number) args[0]).longValue(), unit);
			} else if (args.length == 3 && args[1] instanceof TimeUnit unit && args[2] instanceof Number threadIdNum) {
				// Redisson 3 参重载：tryLockAsync(long waitTime, TimeUnit unit, long threadId)
				asyncWaitMs = toPositiveMillis(((Number) args[0]).longValue(), unit);
				effectiveOwner = threadIdNum.longValue();
			} else if (args.length == 3 && args[2] instanceof TimeUnit unit) {
				asyncWaitMs = toPositiveMillis(((Number) args[0]).longValue(), unit);
				long rawLease = ((Number) args[1]).longValue();
				asyncLeaseMs = rawLease <= 0L ? -1L : toPositiveMillis(rawLease, unit);
			} else if (args.length == 4 && args[2] instanceof TimeUnit unit) {
				asyncWaitMs = toPositiveMillis(((Number) args[0]).longValue(), unit);
				long rawLease = ((Number) args[1]).longValue();
				asyncLeaseMs = rawLease <= 0L ? -1L : toPositiveMillis(rawLease, unit);
				effectiveOwner = ((Number) args[3]).longValue();
			}
		}
		return scheduleAsyncAcquire(keys, effectiveOwner, callerNode, Math.max(0L, asyncWaitMs), asyncLeaseMs, "lock.tryLockAsync", false);
	}

	private boolean isHeldBy(List<String> keys, long ownerId, String ownerNode) {
		if (keys.isEmpty()) {
			return false;
		}
		int nodeEpoch = currentNodeEpoch(ownerNode);
		for (String k : keys) {
			purgeExpiredLock(k);
			LockState st = locks.get(k);
			if (st == null || !st.isOwnedBy(ownerId, ownerNode, nodeEpoch)) {
				return false;
			}
		}
		return true;
	}

	private int holdCountOf(List<String> keys, long ownerId, String ownerNode) {
		if (keys.isEmpty()) {
			return 0;
		}
		int nodeEpoch = currentNodeEpoch(ownerNode);
		int minHold = Integer.MAX_VALUE;
		for (String k : keys) {
			purgeExpiredLock(k);
			LockState st = locks.get(k);
			if (st == null || !st.isOwnedBy(ownerId, ownerNode, nodeEpoch)) {
				return 0;
			}
			minHold = Math.min(minHold, st.holdCount);
		}
		return minHold == Integer.MAX_VALUE ? 0 : minHold;
	}

	private long remainTimeToLiveOf(List<String> keys) {
		if (keys.isEmpty()) {
			return -2L;
		}
		long minTtl = Long.MAX_VALUE;
		long now = clock.nowMillis();
		for (String k : keys) {
			purgeExpiredLock(k);
			LockState st = locks.get(k);
			if (st == null) {
				return -2L;
			}
			if (st.expiresAtMs != Long.MAX_VALUE) {
				long remaining = Math.max(0L, st.expiresAtMs - now);
				minTtl = Math.min(minTtl, remaining);
			}
		}
		return minTtl == Long.MAX_VALUE ? -1L : minTtl;
	}

	@SuppressWarnings("unchecked")
	private <V> RFuture<V> wrapRFuture(SimulatedRFutureState<V> state) {
		CompletableFuture<V> cf = state.future;
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			switch (name) {
				case "toString":
					return "SimulatedRFuture[id=" + state.id + ",done=" + cf.isDone() + "]";
				case "hashCode":
					return Long.hashCode(state.id);
				case "equals":
					return proxy == (args == null || args.length == 0 ? null : args[0]);
				case "isSuccess":
					return cf.isDone() && !cf.isCompletedExceptionally() && !cf.isCancelled();
				case "isCancellable":
					return !cf.isDone();
				case "cancel":
					boolean mayInterrupt = (args != null && args.length >= 1 && args[0] instanceof Boolean b) && b;
					return state.cancel(mayInterrupt);
				case "cause":
					return extractCause(cf);
				case "getNow":
					return cf.isDone() && !cf.isCompletedExceptionally() ? cf.getNow(null) : null;
				case "onComplete":
					BiConsumer<? super V, ? super Throwable> action = (BiConsumer<? super V, ? super Throwable>) args[0];
					state.addOnComplete(action);
					return proxy;
				case "sync":
				case "syncUninterruptibly":
					scheduler.runUntil(cf::isDone, "RFuture." + name);
					rethrowIfFailed(cf, name);
					return proxy;
				case "await":
				case "awaitUninterruptibly":
					if (args == null || args.length == 0) {
						scheduler.runUntil(cf::isDone, "RFuture." + name);
						return proxy;
					}
					long awaitTimeout = ((Number) args[0]).longValue();
					TimeUnit awaitUnit = args.length >= 2 ? (TimeUnit) args[1] : TimeUnit.MILLISECONDS;
					if (cf.isDone()) {
						ArchitectureInvariantError doneInv = ArchitectureInvariantError.findInChain(extractCause(cf));
						if (doneInv != null) {
							throw doneInv;
						}
						return Boolean.TRUE;
					}
					Promise<Boolean> awaitBridge = Promise.promise();
					BiConsumer<V, Throwable> awaitListener = (v, err) -> {
						ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(err);
						if (inv != null) {
							awaitBridge.tryFail(inv);
						} else {
							awaitBridge.tryComplete(Boolean.TRUE);
						}
					};
					state.addOnComplete(awaitListener);
					try {
						scheduler.awaitWithException(awaitBridge.future(), awaitTimeout, awaitUnit);
						return Boolean.TRUE;
					} catch (TimeoutException te) {
						return Boolean.FALSE;
					} catch (ExecutionException ee) {
						ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(ee);
						if (inv != null) {
							throw inv;
						}
						return Boolean.TRUE;
					} finally {
						state.removeOnComplete(awaitListener);
					}
				case "get":
					if (args != null && args.length == 2) {
						long timeout = ((Number) args[0]).longValue();
						TimeUnit unit = (TimeUnit) args[1];
						Promise<V> bridge = Promise.promise();
						BiConsumer<V, Throwable> bridgeListener = (v, err) -> {
							if (err != null) {
								bridge.tryFail(err);
							} else {
								bridge.tryComplete(v);
							}
						};
						state.addOnComplete(bridgeListener);
						try {
							return scheduler.awaitWithException(bridge.future(), timeout, unit);
						} catch (ExecutionException ee) {
							if (ee.getCause() instanceof CancellationException ce) {
								throw ce;
							}
							throw ee;
						} finally {
							state.removeOnComplete(bridgeListener);
						}
					}
					scheduler.runUntil(cf::isDone, "RFuture.get");
					Throwable getErr = extractCause(cf);
					ArchitectureInvariantError getInv = ArchitectureInvariantError.findInChain(getErr);
					if (getInv != null) {
						log.error("DST RFuture.get 透传架构不变量违背 code={}", getInv.getInvariantCode(), getInv);
						throw getInv;
					}
					return cf.get();
				case "join":
					scheduler.runUntil(cf::isDone, "RFuture.join");
					rethrowIfFailed(cf, "join");
					return cf.join();
				case "toCompletableFuture":
					return cf;
				default:
					Method target = CompletableFuture.class.getMethod(name, method.getParameterTypes());
					try {
						return target.invoke(cf, args);
					} catch (java.lang.reflect.InvocationTargetException ite) {
						Throwable targetEx = ite.getTargetException();
						ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(targetEx);
						if (inv != null) {
							throw inv;
						}
						throw targetEx;
					}
			}
		};
		return (RFuture<V>) Proxy.newProxyInstance(RFuture.class.getClassLoader(), new Class<?>[] { RFuture.class }, handler);
	}

	private void rethrowIfFailed(CompletableFuture<?> cf, String opName) {
		Throwable err = extractCause(cf);
		if (err == null) {
			return;
		}
		ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(err);
		if (invariant != null) {
			log.error("DST RFuture.{} 透传架构不变量违背 code={}", opName, invariant.getInvariantCode(), invariant);
			throw invariant;
		}
		if (err instanceof Error e) {
			throw e;
		}
		if (err instanceof RuntimeException re) {
			throw re;
		}
		throw new RuntimeException("SimulatedRFuture " + opName + " failed", err);
	}
}
