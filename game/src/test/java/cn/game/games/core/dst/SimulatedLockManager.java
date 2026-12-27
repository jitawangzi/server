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

import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.util.dst.LockSimulationHook;
import io.vertx.core.Promise;

/**
 * 基于虚拟时钟的确定性分布式锁仿真管理器（零 Redis 连接）。
 * 实现 {@link LockSimulationHook}，使用 {@link DeterministicScheduler#currentActorId()} 确定性逻辑主体 ID
 * 替代物理线程 ID，通过去重 {@code ContentionWaiter} 支持线性复杂度的多键错峰租约唤醒、锁竞争等待、
 * 同主体重入保长租约、仿真 {@link RLock}（含 4 参 {@code tryLockAsync} 与 {@code unlockAsync(long)}）、
 * 直通传播异常的仿真 {@link RFuture}、内置内存 KV 批读以及 {@link ArchitectureInvariantError} 全路径原样透传。
 */
public final class SimulatedLockManager implements LockSimulationHook {

	private static final Logger log = LoggerFactory.getLogger(SimulatedLockManager.class);

	/** 单把锁在虚拟时间轴上的持有状态 */
	private static final class LockState {
		/** 当前持锁逻辑主体 ID */
		private final long ownerActorId;
		/** 同主体重入计数 */
		private int holdCount;
		/** 虚拟时钟租约到期毫秒时间戳（{@link Long#MAX_VALUE} 表示永不过期） */
		private long expiresAtMs;
		/** 阻塞等待此锁释放或过期的唤醒回调列表 */
		private final List<Runnable> releaseListeners = new ArrayList<>();

		private LockState(long ownerActorId, int holdCount, long expiresAtMs) {
			this.ownerActorId = ownerActorId;
			this.holdCount = holdCount;
			this.expiresAtMs = expiresAtMs;
		}
	}

	/** 单次锁竞争等待上下文（按 LockState 身份去重监听并限制同刻至多一个最早租约唤醒定时器，消除多键指数级放大） */
	private final class ContentionWaiter {
		/** 待加锁的有序键集合 */
		private final List<String> keys;
		/** 申请锁的逻辑主体 ID */
		private final long ownerId;
		/** 申请的租约毫秒数（<=0 表示永不过期） */
		private final long leaseMs;
		/** 等待截止虚拟时间戳 */
		private final long deadline;
		/** 等待结果 Promise（唯一完结出口，防同 tick 超时与释放竞态泄漏锁） */
		private final Promise<Boolean> promise;
		/** 已挂载监听的 LockState 身份集合（去重防重复追加） */
		private final Set<LockState> registeredStates = Collections.newSetFromMap(new IdentityHashMap<>());
		/** 当前已排期的最早租约唤醒时间戳 */
		private long scheduledWakeupAt = Long.MAX_VALUE;
		/** 当前已排期的租约唤醒取消句柄 */
		private Runnable wakeupCancelHandle;

		private ContentionWaiter(List<String> keys, long ownerId, long leaseMs, long deadline, Promise<Boolean> promise) {
			this.keys = keys;
			this.ownerId = ownerId;
			this.leaseMs = leaseMs;
			this.deadline = deadline;
			this.promise = promise;
		}

		private void cancelWakeup() {
			if (wakeupCancelHandle != null) {
				wakeupCancelHandle.run();
				wakeupCancelHandle = null;
			}
			scheduledWakeupAt = Long.MAX_VALUE;
		}

		private void attemptOrSchedule() {
			if (promise.future().isComplete() || clock.nowMillis() > deadline) {
				cancelWakeup();
				return;
			}
			if (tryAcquireKeys(keys, ownerId, leaseMs)) {
				cancelWakeup();
				promise.tryComplete(Boolean.TRUE);
				return;
			}
			long earliestExpiry = Long.MAX_VALUE;
			for (String key : keys) {
				LockState state = locks.get(key);
				if (state != null && state.ownerActorId != ownerId) {
					if (state.expiresAtMs < earliestExpiry) {
						earliestExpiry = state.expiresAtMs;
					}
					if (registeredStates.add(state)) {
						state.releaseListeners.add(this::attemptOrSchedule);
					}
				}
			}
			if (earliestExpiry <= deadline && earliestExpiry < Long.MAX_VALUE) {
				long wakeupAt = Math.max(clock.nowMillis(), earliestExpiry);
				if (wakeupCancelHandle == null || wakeupAt < scheduledWakeupAt) {
					cancelWakeup();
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

	/** 显式回调分发的仿真 RFuture 状态载体（防止 CompletableFuture.whenComplete 吞没 ArchitectureInvariantError） */
	private static final class SimulatedRFutureState<V> {
		/** 底层结果容器 */
		private final CompletableFuture<V> future = new CompletableFuture<>();
		/** 通过 RFuture#onComplete 注册的回调列表 */
		private final List<BiConsumer<? super V, ? super Throwable>> listeners = new ArrayList<>();

		private void complete(V value) {
			if (!future.complete(value)) {
				return;
			}
			notifyListeners(value, null);
		}

		private void completeExceptionally(Throwable cause) {
			if (!future.completeExceptionally(cause)) {
				return;
			}
			notifyListeners(null, cause);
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
	/** 当前锁状态表（lockKey -> LockState） */
	private final Map<String, LockState> locks = new LinkedHashMap<>();
	/** 非重入排他标记表（acquire/acquireAsync 语义对应 Redisson RBucket.setIfAbsent） */
	private final Map<String, Long> exclusiveBuckets = new LinkedHashMap<>();
	/** 内置仿真 KV 存储（替代 {@code lockAndRunAsyncBatch} 中的真实 Redis 批读） */
	private final Map<String, Object> simulatedKv = new HashMap<>();
	/** 已触发的锁租约过期次数计数 */
	private int leaseExpiryCount = 0;

	/**
	 * 构造确定性分布式锁仿真管理器。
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
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.random = Objects.requireNonNull(random, "random must not be null");
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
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
	 * 检查指定锁键在当前虚拟时间是否处于锁定状态。
	 *
	 * @param key 锁键
	 * @return {@code true} 表示仍被持有且未过期
	 */
	public boolean isKeyLocked(String key) {
		purgeExpiredLock(key);
		return locks.containsKey(key);
	}

	/**
	 * 由测试或并发场景模拟另一个远端/逻辑持有者抢占锁并按虚拟租约过期。
	 *
	 * @param key 锁键
	 * @param fakeOwnerActorId 模拟持有者逻辑 ID（应与当前 {@link DeterministicScheduler#currentActorId()} 不同）
	 * @param leaseMs 虚拟租约毫秒（{@code <= 0} 表示永不过期）
	 * @return {@code true} 表示抢占成功
	 */
	public boolean acquireForExternalOwner(String key, long fakeOwnerActorId, long leaseMs) {
		return tryAcquireKeys(Collections.singletonList(key), fakeOwnerActorId, leaseMs);
	}

	/**
	 * 释放指定模拟外部持有者持有的锁键。
	 *
	 * @param key 锁键
	 * @param fakeOwnerActorId 模拟持有者逻辑 ID
	 * @return {@code true} 表示释放成功
	 */
	public boolean releaseForExternalOwner(String key, long fakeOwnerActorId) {
		return releaseKeys(Collections.singletonList(key), fakeOwnerActorId, false);
	}

	/**
	 * 强制释放指定逻辑主体持有的全部锁（支持节点崩溃后立即释放持锁策略）。
	 *
	 * @param ownerActorId 目标逻辑主体 ID
	 */
	public void releaseAllLocksForActor(long ownerActorId) {
		List<String> heldKeys = new ArrayList<>();
		for (Map.Entry<String, LockState> entry : new ArrayList<>(locks.entrySet())) {
			if (entry.getValue().ownerActorId == ownerActorId) {
				heldKeys.add(entry.getKey());
			}
		}
		if (!heldKeys.isEmpty()) {
			releaseKeys(heldKeys, ownerActorId, true);
		}
	}

	@Override
	public boolean acquire(String key, long leaseTime, TimeUnit unit) {
		if (key == null) {
			return false;
		}
		long now = clock.nowMillis();
		Long existingExpiry = exclusiveBuckets.get(key);
		if (existingExpiry != null && existingExpiry <= now) {
			exclusiveBuckets.remove(key);
			leaseExpiryCount++;
			trace.record("LOCK", "LOCK_LEASE_EXPIRY", "bucket=" + key);
			existingExpiry = null;
		}
		if (existingExpiry != null) {
			trace.record("LOCK", "ACQUIRE_CONTENDED", "key=" + key);
			return false;
		}
		long leaseMs = toMillisOrInfinite(leaseTime, unit);
		long expiresAt = leaseMs == Long.MAX_VALUE ? Long.MAX_VALUE : DeterministicScheduler.saturatedAdd(now, leaseMs);
		exclusiveBuckets.put(key, expiresAt);
		trace.record("LOCK", "ACQUIRE_OK", "key=" + key + ",leaseMs=" + leaseMs);
		return true;
	}

	@Override
	public RFuture<Boolean> acquireAsync(String key, long leaseTime, TimeUnit unit) {
		SimulatedRFutureState<Boolean> state = new SimulatedRFutureState<>();
		int delay = random.nextIntBetween(0, 2);
		scheduler.scheduleAfter(delay, "lock.acquireAsync:" + key, () -> state.complete(acquire(key, leaseTime, unit)));
		return wrapRFuture(state);
	}

	@Override
	public RLock tryLockSync(long waitTime, long leaseTime, TimeUnit unit, String... lockKeys) {
		List<String> normalized = normalizeKeys(lockKeys);
		if (normalized.isEmpty()) {
			return null;
		}
		long ownerId = DeterministicScheduler.currentActorId();
		long leaseMs = leaseTime <= 0L ? -1L : toMillis(leaseTime, unit);
		long waitMs = waitTime <= 0L ? 0L : toMillis(waitTime, unit);

		if (tryAcquireKeys(normalized, ownerId, leaseMs)) {
			return createSimulatedRLock(normalized);
		}
		if (waitMs <= 0L) {
			trace.record("LOCK", "TRYLOCK_FAIL", "keys=" + normalized);
			return null;
		}

		// 在虚拟时间窗口内通过去重 ContentionWaiter 等待锁释放或全部阻塞键租约到期
		Promise<Boolean> acquiredPromise = Promise.promise();
		long deadline = DeterministicScheduler.saturatedAdd(clock.nowMillis(), waitMs);
		ContentionWaiter waiter = new ContentionWaiter(normalized, ownerId, leaseMs, deadline, acquiredPromise);
		waiter.attemptOrSchedule();

		try {
			Boolean ok = scheduler.awaitWithException(acquiredPromise.future(), waitMs, TimeUnit.MILLISECONDS);
			if (Boolean.TRUE.equals(ok)) {
				return createSimulatedRLock(normalized);
			}
			return null;
		} catch (TimeoutException e) {
			log.warn("DST 仿真锁等待虚拟超时 keys={} waitMs={}", normalized, waitMs, e);
			waiter.cancelWakeup();
			acquiredPromise.tryComplete(Boolean.FALSE);
			if (clock.nowMillis() == deadline && tryAcquireKeys(normalized, ownerId, leaseMs)) {
				return createSimulatedRLock(normalized);
			}
			trace.record("LOCK", "TRYLOCK_TIMEOUT", "keys=" + normalized + ",waitMs=" + waitMs);
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			waiter.cancelWakeup();
			acquiredPromise.tryComplete(Boolean.FALSE);
			log.warn("DST 仿真锁等待被中断 keys={}", normalized, e);
			return null;
		} catch (ExecutionException e) {
			waiter.cancelWakeup();
			acquiredPromise.tryComplete(Boolean.FALSE);
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DST 仿真锁等待透传架构不变量违背 keys={} code={}", normalized, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST 仿真锁等待异常 keys={}", normalized, e);
			return null;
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
		List<String> normalized = normalizeKeys(lockKeys);
		SimulatedRFutureState<Boolean> state = new SimulatedRFutureState<>();
		long ownerId = DeterministicScheduler.currentActorId();
		int delay = random.nextIntBetween(0, 2);
		scheduler.scheduleAfter(delay, "lock.lockAsync:" + normalized, () -> {
			boolean ok = !normalized.isEmpty() && tryAcquireKeys(normalized, ownerId, 10_000L);
			state.complete(ok);
		});
		return wrapRFuture(state);
	}

	@Override
	public void lockAndRunAsync(Consumer<? super Boolean> action, String... lockKeys) {
		Objects.requireNonNull(action, "action must not be null");
		List<String> normalized = normalizeKeys(lockKeys);
		long ownerId = DeterministicScheduler.currentActorId();
		int delay = random.nextIntBetween(0, 2);
		scheduler.scheduleAfter(delay, "lock.lockAndRunAsync:" + normalized, () -> {
			boolean acquired = !normalized.isEmpty() && tryAcquireKeys(normalized, ownerId, 10_000L);
			try {
				action.accept(acquired);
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
				if (acquired) {
					releaseKeys(normalized, ownerId, false);
				}
			}
		});
	}

	@Override
	public void lockAndRunAsyncBatch(Consumer<List<?>> action, Consumer<?> failAction, String... keys) {
		Objects.requireNonNull(action, "action must not be null");
		List<String> keyList = keys == null ? Collections.emptyList() : Arrays.asList(keys);
		List<String> normalized = normalizeKeys(keys);
		long ownerId = DeterministicScheduler.currentActorId();
		int delay = random.nextIntBetween(0, 2);
		scheduler.scheduleAfter(delay, "lock.lockAndRunAsyncBatch:" + normalized, () -> {
			boolean acquired = !normalized.isEmpty() && tryAcquireKeys(normalized, ownerId, 10_000L);
			if (!acquired) {
				if (failAction != null) {
					failAction.accept(null);
				}
				return;
			}
			try {
				List<Object> values = new ArrayList<>(keyList.size());
				for (String key : keyList) {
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
				releaseKeys(normalized, ownerId, false);
			}
		});
	}

	@Override
	public void unlock(RLock lock) {
		if (lock == null) {
			return;
		}
		lock.unlock();
	}

	@Override
	public RLock initLock(String... lockKeys) {
		return createSimulatedRLock(normalizeKeys(lockKeys));
	}

	private boolean tryAcquireKeys(List<String> keys, long ownerId, long leaseMs) {
		long now = clock.nowMillis();
		for (String key : keys) {
			purgeExpiredLock(key);
			LockState existing = locks.get(key);
			if (existing != null && existing.ownerActorId != ownerId) {
				return false;
			}
		}
		long expiresAt = leaseMs <= 0L ? Long.MAX_VALUE : DeterministicScheduler.saturatedAdd(now, leaseMs);
		for (String key : keys) {
			LockState existing = locks.get(key);
			if (existing == null) {
				locks.put(key, new LockState(ownerId, 1, expiresAt));
			} else {
				existing.holdCount++;
				// 同主体重入保长不缩租约
				existing.expiresAtMs = Math.max(existing.expiresAtMs, expiresAt);
			}
		}
		trace.record("LOCK", "LOCK_ACQUIRED", "keys=" + keys + ",owner=" + ownerId + ",leaseMs=" + leaseMs);
		return true;
	}

	private boolean releaseKeys(List<String> keys, long ownerId, boolean force) {
		boolean releasedAny = false;
		List<Runnable> pendingWakeups = new ArrayList<>();
		for (String key : keys) {
			purgeExpiredLock(key);
			LockState state = locks.get(key);
			if (state == null) {
				continue;
			}
			if (!force && state.ownerActorId != ownerId) {
				continue;
			}
			state.holdCount--;
			if (force || state.holdCount <= 0) {
				locks.remove(key);
				pendingWakeups.addAll(state.releaseListeners);
				state.releaseListeners.clear();
				releasedAny = true;
			}
		}
		if (releasedAny) {
			trace.record("LOCK", "LOCK_RELEASED", "keys=" + keys + ",owner=" + ownerId + ",force=" + force);
			for (Runnable wakeup : pendingWakeups) {
				scheduler.enqueueImmediate("lock.wakeup", wakeup);
			}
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

	private List<String> normalizeKeys(String... lockKeys) {
		if (lockKeys == null || lockKeys.length == 0) {
			return Collections.emptyList();
		}
		TreeSet<String> sorted = new TreeSet<>();
		for (String key : lockKeys) {
			if (key != null && !key.isEmpty()) {
				sorted.add(key);
			}
		}
		return new ArrayList<>(sorted);
	}

	private static long toMillis(long value, TimeUnit unit) {
		return unit == null ? value : unit.toMillis(value);
	}

	private static long toMillisOrInfinite(long leaseTime, TimeUnit unit) {
		if (leaseTime <= 0L) {
			return Long.MAX_VALUE;
		}
		return toMillis(leaseTime, unit);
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
		String lockName = String.join(",", keys);
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			long callerId = DeterministicScheduler.currentActorId();
			switch (name) {
				case "getName":
					return lockName;
				case "toString":
					return "SimulatedRLock[" + lockName + "]";
				case "hashCode":
					return System.identityHashCode(proxy);
				case "equals":
					return proxy == (args == null || args.length == 0 ? null : args[0]);
				case "isLocked":
					for (String k : keys) {
						if (isKeyLocked(k)) {
							return true;
						}
					}
					return false;
				case "isHeldByCurrentThread":
					return isHeldBy(keys, callerId);
				case "isHeldByThread":
					return isHeldBy(keys, ((Number) args[0]).longValue());
				case "getHoldCount":
					return holdCountOf(keys, callerId);
				case "lock":
					long lockLeaseMs = (args != null && args.length >= 2)
							? toMillis(((Number) args[0]).longValue(), (TimeUnit) args[1])
							: -1L;
					if (!tryAcquireKeys(keys, callerId, lockLeaseMs)) {
						Promise<Boolean> lockPromise = Promise.promise();
						ContentionWaiter lockWaiter = new ContentionWaiter(keys, callerId, lockLeaseMs, Long.MAX_VALUE, lockPromise);
						lockWaiter.attemptOrSchedule();
						scheduler.join(lockPromise.future());
					}
					return null;
				case "tryLock":
					if (args == null || args.length == 0) {
						return tryAcquireKeys(keys, callerId, -1L);
					}
					if (args.length == 2) {
						long wait = ((Number) args[0]).longValue();
						TimeUnit unit = (TimeUnit) args[1];
						return tryLockSync(wait, -1L, unit, keys.toArray(new String[0])) != null;
					}
					long wait = ((Number) args[0]).longValue();
					long lease = ((Number) args[1]).longValue();
					TimeUnit unit = (TimeUnit) args[2];
					return tryLockSync(wait, lease, unit, keys.toArray(new String[0])) != null;
				case "tryLockAsync":
					return handleTryLockAsync(keys, callerId, args);
				case "unlock":
					releaseKeys(keys, callerId, false);
					return null;
				case "forceUnlock":
					return releaseKeys(keys, callerId, true);
				case "unlockAsync":
					long targetOwner = (args != null && args.length >= 1) ? ((Number) args[0]).longValue() : callerId;
					SimulatedRFutureState<Void> unlockState = new SimulatedRFutureState<>();
					scheduler.enqueueImmediate("lock.unlockAsync", () -> {
						releaseKeys(keys, targetOwner, false);
						unlockState.complete(null);
					});
					return wrapRFuture(unlockState);
				case "remainTimeToLive":
					if (keys.isEmpty()) {
						return -2L;
					}
					purgeExpiredLock(keys.get(0));
					LockState st = locks.get(keys.get(0));
					if (st == null) {
						return -2L;
					}
					return st.expiresAtMs == Long.MAX_VALUE ? -1L : Math.max(0L, st.expiresAtMs - clock.nowMillis());
				default:
					throw new UnsupportedOperationException("SimulatedRLock does not support method: " + name);
			}
		};
		return (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[] { RLock.class }, handler);
	}

	private RFuture<Boolean> handleTryLockAsync(List<String> keys, long defaultCallerId, Object[] args) {
		long effectiveOwner = defaultCallerId;
		long asyncWaitMs = 0L;
		long asyncLeaseMs = 10_000L;
		if (args != null) {
			if (args.length == 1 && args[0] instanceof Number num) {
				effectiveOwner = num.longValue();
			} else if (args.length == 2 && args[1] instanceof TimeUnit unit) {
				asyncWaitMs = toMillis(((Number) args[0]).longValue(), unit);
			} else if (args.length == 3 && args[2] instanceof TimeUnit unit) {
				asyncWaitMs = toMillis(((Number) args[0]).longValue(), unit);
				asyncLeaseMs = toMillis(((Number) args[1]).longValue(), unit);
			} else if (args.length == 4 && args[2] instanceof TimeUnit unit) {
				asyncWaitMs = toMillis(((Number) args[0]).longValue(), unit);
				asyncLeaseMs = toMillis(((Number) args[1]).longValue(), unit);
				effectiveOwner = ((Number) args[3]).longValue();
			}
		}

		final long ownerId = effectiveOwner;
		final long waitMs = Math.max(0L, asyncWaitMs);
		final long leaseMs = asyncLeaseMs;
		SimulatedRFutureState<Boolean> tryState = new SimulatedRFutureState<>();

		scheduler.enqueueImmediate("lock.tryLockAsync", () -> {
			if (tryAcquireKeys(keys, ownerId, leaseMs)) {
				tryState.complete(Boolean.TRUE);
				return;
			}
			if (waitMs <= 0L) {
				tryState.complete(Boolean.FALSE);
				return;
			}
			// 以 waitPromise 作为唯一终态裁决出口，防止超时与同 tick 锁释放竞态造成永久泄漏锁
			Promise<Boolean> waitPromise = Promise.promise();
			long waitDeadline = DeterministicScheduler.saturatedAdd(clock.nowMillis(), waitMs);
			ContentionWaiter waiter = new ContentionWaiter(keys, ownerId, leaseMs, waitDeadline, waitPromise);
			waitPromise.future().onComplete(ar -> {
				waiter.cancelWakeup();
				tryState.complete(ar.succeeded() && Boolean.TRUE.equals(ar.result()));
			});
			waiter.attemptOrSchedule();
			scheduler.scheduleAt(waitDeadline, "lock.tryLockAsyncTimeout", () -> {
				waiter.cancelWakeup();
				waitPromise.tryComplete(Boolean.FALSE);
			});
		});
		return wrapRFuture(tryState);
	}

	private boolean isHeldBy(List<String> keys, long ownerId) {
		if (keys.isEmpty()) {
			return false;
		}
		for (String k : keys) {
			purgeExpiredLock(k);
			LockState st = locks.get(k);
			if (st == null || st.ownerActorId != ownerId) {
				return false;
			}
		}
		return true;
	}

	private int holdCountOf(List<String> keys, long ownerId) {
		if (keys.isEmpty()) {
			return 0;
		}
		purgeExpiredLock(keys.get(0));
		LockState st = locks.get(keys.get(0));
		return (st != null && st.ownerActorId == ownerId) ? st.holdCount : 0;
	}

	@SuppressWarnings("unchecked")
	private <V> RFuture<V> wrapRFuture(SimulatedRFutureState<V> state) {
		CompletableFuture<V> cf = state.future;
		InvocationHandler handler = (proxy, method, args) -> {
			String name = method.getName();
			switch (name) {
				case "toString":
					return "SimulatedRFuture[" + cf + "]";
				case "hashCode":
					return System.identityHashCode(proxy);
				case "equals":
					return proxy == (args == null || args.length == 0 ? null : args[0]);
				case "isSuccess":
					return cf.isDone() && !cf.isCompletedExceptionally() && !cf.isCancelled();
				case "isCancellable":
					return !cf.isDone();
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
					scheduler.runUntil(cf::isDone, "RFuture." + name);
					return proxy;
				case "get":
					if (args != null && args.length == 2) {
						long timeout = ((Number) args[0]).longValue();
						TimeUnit unit = (TimeUnit) args[1];
						Promise<V> bridge = Promise.promise();
						state.addOnComplete((v, err) -> {
							if (err != null) {
								bridge.tryFail(err);
							} else {
								bridge.tryComplete(v);
							}
						});
						return scheduler.awaitWithException(bridge.future(), timeout, unit);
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
					return target.invoke(cf, args);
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
