package cn.game.games.core.dst;

import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.dst.AsyncSimulationHook;
import cn.game.core.guard.ArchitectureInvariantError;
import io.vertx.core.Future;

/**
 * 单 JVM 确定性事件调度器。
 * 维护按 {@code (executeAtMs, seqNo)} 全序排列的离散事件优先队列，实现 {@link AsyncSimulationHook}，
 * 并通过 {@link ScopedValue} 提供脱离物理线程 ID 的确定性逻辑执行者身份，
 * 在虚拟时间上执行协作式挂起、超时推进、挂起窗口混沌注入以及虚拟死锁/越界 Fail-Closed 保护。
 */
public final class DeterministicScheduler implements AsyncSimulationHook {

	private static final Logger log = LoggerFactory.getLogger(DeterministicScheduler.class);

	/** 默认单次仿真最大事件步数上限（对齐设计契约 DR-01） */
	public static final int DEFAULT_MAX_STEPS = 50_000;
	/** 默认单次仿真最大虚拟推进时长上限（30 天毫秒，对齐设计契约 DR-01） */
	public static final long DEFAULT_MAX_VIRTUAL_MILLIS = 30L * 86_400_000L;
	/** 默认主逻辑任务确定性 Actor ID */
	public static final long DEFAULT_ACTOR_ID = 1L;
	/** 当前执行任务的确定性逻辑 Actor ID 上下文（替代 JVM 物理线程 ID 以保障跨线程重放一致） */
	private static final ScopedValue<Long> CURRENT_ACTOR_ID = ScopedValue.newInstance();

	/** 挂起窗口混沌注入回调接口 */
	@FunctionalInterface
	public interface AwaitChaosInjector {
		/**
		 * 当业务调用进入 {@code await}/{@code join} 挂起窗口时触发混沌事件安排。
		 *
		 * @param scheduler 当前确定性调度器
		 * @param waitContext 挂起上下文标签
		 * @param timeoutMs 本次等待虚拟超时上限（无界等待时为 {@link Long#MAX_VALUE}）
		 */
		void onAwaitSuspend(DeterministicScheduler scheduler, String waitContext, long timeoutMs);
	}

	/** 离散调度事件节点 */
	private static final class ScheduledEvent implements Comparable<ScheduledEvent> {
		/** 预定执行的虚拟毫秒时间戳 */
		private final long executeAtMs;
		/** 同毫秒单调递增序号 */
		private final long seqNo;
		/** 事件诊断标签 */
		private final String label;
		/** 待执行动作体 */
		private final Runnable action;
		/** 是否由 await 挂起混沌注入器排期的异步混沌事件（执行期间保持 awaitChaosDepth>0 防止递归放大） */
		private final boolean inChaosEvent;
		/** 幂等取消标记 */
		private final AtomicBoolean cancelled = new AtomicBoolean(false);

		private ScheduledEvent(long executeAtMs, long seqNo, String label, Runnable action, boolean inChaosEvent) {
			this.executeAtMs = executeAtMs;
			this.seqNo = seqNo;
			this.label = label;
			this.action = action;
			this.inChaosEvent = inChaosEvent;
		}

		@Override
		public int compareTo(ScheduledEvent other) {
			int cmp = Long.compare(this.executeAtMs, other.executeAtMs);
			if (cmp != 0) {
				return cmp;
			}
			return Long.compare(this.seqNo, other.seqNo);
		}
	}

	/** 本次仿真种子 */
	private final long seed;
	/** 确定性虚拟时钟 */
	private final DeterministicSimClock clock;
	/** 调度器专属确定性随机流 */
	private final DeterministicRandomStream random;
	/** 仿真事件轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 最大允许执行的事件步数上限 */
	private final int maxSteps;
	/** 最大允许推进的虚拟毫秒跨度上限 */
	private final long maxVirtualMillis;
	/** 仿真起始虚拟时间原点 */
	private final long startVirtualMillis;
	/** 离散事件优先队列 */
	private final PriorityQueue<ScheduledEvent> queue = new PriorityQueue<>();
	/** 递增事件序号，保证同毫秒事件的严格确定性次序 */
	private long nextSeq = 1L;
	/** 已执行的事件步数计数 */
	private int stepsExecuted = 0;
	/** 可选的异步挂起窗口混沌注入器 */
	private AwaitChaosInjector awaitChaosInjector;
	/** 挂起混沌注入重入深度，防止混沌事件内部再次递归触发无限注入 */
	private int awaitChaosDepth = 0;
	/** 可选的事件执行上下文隔离器（用于 stepOne 清理外层栈遗留的 CURRENT_NODE，防上下文串台） */
	private java.util.function.Consumer<Runnable> stepContextIsolator;

	/**
	 * 以默认安全上限构造确定性调度器。
	 *
	 * @param seed 仿真种子
	 * @param clock 虚拟时钟
	 * @param random 确定性随机流
	 * @param trace 事件轨迹记录器
	 */
	public DeterministicScheduler(
			long seed,
			DeterministicSimClock clock,
			DeterministicRandomStream random,
			SimTraceRecorder trace) {
		this(seed, clock, random, trace, DEFAULT_MAX_STEPS, DEFAULT_MAX_VIRTUAL_MILLIS);
	}

	/**
	 * 以自定义步数与虚拟时间上限构造确定性调度器。
	 *
	 * @param seed 仿真种子
	 * @param clock 虚拟时钟
	 * @param random 确定性随机流
	 * @param trace 事件轨迹记录器
	 * @param maxSteps 最大允许执行步数
	 * @param maxVirtualMillis 最大允许推进虚拟毫秒跨度
	 */
	public DeterministicScheduler(
			long seed,
			DeterministicSimClock clock,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			int maxSteps,
			long maxVirtualMillis) {
		if (maxSteps <= 0) {
			throw new IllegalArgumentException("maxSteps must be > 0, actual=" + maxSteps);
		}
		if (maxVirtualMillis <= 0L) {
			throw new IllegalArgumentException("maxVirtualMillis must be > 0, actual=" + maxVirtualMillis);
		}
		this.seed = seed;
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.random = Objects.requireNonNull(random, "random must not be null");
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
		this.maxSteps = maxSteps;
		this.maxVirtualMillis = maxVirtualMillis;
		this.startVirtualMillis = clock.nowMillis();
	}

	/**
	 * 安全饱和加法：将非负增量加至基准时间戳，防止正负基准溢出回绕。
	 *
	 * @param base 基准毫秒时间戳
	 * @param nonNegativeDelta 非负增量毫秒数
	 * @return 饱和加法结果（上界为 {@link Long#MAX_VALUE}）
	 */
	public static long saturatedAdd(long base, long nonNegativeDelta) {
		if (nonNegativeDelta <= 0L) {
			return base;
		}
		if (base >= 0L && nonNegativeDelta > Long.MAX_VALUE - base) {
			return Long.MAX_VALUE;
		}
		return base + nonNegativeDelta;
	}

	/**
	 * 获取当前上下文的确定性逻辑 Actor ID（未显式绑定时固定返回 {@link #DEFAULT_ACTOR_ID}）。
	 *
	 * @return 确定性逻辑 Actor ID
	 */
	public static long currentActorId() {
		return CURRENT_ACTOR_ID.isBound() ? CURRENT_ACTOR_ID.get() : DEFAULT_ACTOR_ID;
	}

	/**
	 * 在指定确定性逻辑 Actor ID 作用域内执行动作（支持同载体线程下模拟多个并发逻辑主体互斥竞争）。
	 *
	 * @param actorId 逻辑主体 ID
	 * @param action 待执行动作
	 */
	public static void runAsActor(long actorId, Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		ScopedValue.where(CURRENT_ACTOR_ID, actorId).run(action);
	}

	/**
	 * 在指定确定性逻辑 Actor ID 作用域内执行带返回值动作。
	 *
	 * @param actorId 逻辑主体 ID
	 * @param callable 待执行任务
	 * @param <V> 返回值类型
	 * @return 执行结果
	 * @throws Exception 任务执行抛出的异常
	 */
	public static <V> V callAsActor(long actorId, java.util.concurrent.Callable<V> callable) throws Exception {
		Objects.requireNonNull(callable, "callable must not be null");
		return ScopedValue.where(CURRENT_ACTOR_ID, actorId).call(callable::call);
	}

	/**
	 * 注册单步事件执行上下文隔离器（用于隔离外层 await/join 栈帧上的节点 ScopedValue）。
	 *
	 * @param isolator 隔离包装器，可为 {@code null}
	 */
	public void setStepContextIsolator(java.util.function.Consumer<Runnable> isolator) {
		this.stepContextIsolator = isolator;
	}

	/**
	 * 设置异步等待挂起窗口的混沌注入器。
	 *
	 * @param injector 混沌注入回调，可为 {@code null} 表示关闭
	 */
	public void setAwaitChaosInjector(AwaitChaosInjector injector) {
		this.awaitChaosInjector = injector;
	}

	/**
	 * 获取当前调度器绑定的虚拟时钟。
	 *
	 * @return 确定性虚拟时钟
	 */
	public DeterministicSimClock clock() {
		return clock;
	}

	/**
	 * 获取调度器专属随机流。
	 *
	 * @return 确定性随机流
	 */
	public DeterministicRandomStream random() {
		return random;
	}

	/**
	 * 获取仿真事件轨迹记录器。
	 *
	 * @return 轨迹记录器
	 */
	public SimTraceRecorder trace() {
		return trace;
	}

	/**
	 * 返回已执行的离散事件总步数。
	 *
	 * @return 已执行步数
	 */
	public int stepsExecuted() {
		return stepsExecuted;
	}

	/**
	 * 在指定绝对虚拟时间戳安排一个离散事件，返回取消句柄。
	 *
	 * @param executeAtMs 目标虚拟执行时间（若早于当前虚拟时间则按当前时间执行）
	 * @param label 事件诊断标签
	 * @param action 事件执行体
	 * @return 幂等取消句柄
	 */
	public Runnable scheduleAt(long executeAtMs, String label, Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		long normalized = Math.max(clock.nowMillis(), executeAtMs);
		ScheduledEvent event = new ScheduledEvent(normalized, nextSeq++, label == null ? "event" : label, action, awaitChaosDepth > 0);
		queue.offer(event);
		return () -> event.cancelled.set(true);
	}

	/**
	 * 在当前虚拟时间延迟指定毫秒后安排一个离散事件，返回取消句柄。
	 *
	 * @param delayMs 延迟毫秒数（必须 {@code >= 0}）
	 * @param label 事件诊断标签
	 * @param action 事件执行体
	 * @return 幂等取消句柄
	 */
	public Runnable scheduleAfter(long delayMs, String label, Runnable action) {
		if (delayMs < 0L) {
			throw new IllegalArgumentException("delayMs must be >= 0, actual=" + delayMs);
		}
		long target = saturatedAdd(clock.nowMillis(), delayMs);
		return scheduleAt(target, label, action);
	}

	/**
	 * 在当前虚拟时间延迟指定毫秒后安排一个离散事件，返回单调递增的事件序列号（供标准 {@code SimEventScheduler} 桥接使用）。
	 *
	 * @param delayMs 延迟毫秒数（必须 {@code >= 0}）
	 * @param label 事件诊断标签
	 * @param action 事件执行体
	 * @return 确定性正整数事件序号
	 */
	public long scheduleAfterReturningSeq(long delayMs, String label, Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		if (delayMs < 0L) {
			throw new IllegalArgumentException("delayMs must be >= 0, actual=" + delayMs);
		}
		long target = saturatedAdd(clock.nowMillis(), delayMs);
		long normalized = Math.max(clock.nowMillis(), target);
		long seq = nextSeq++;
		ScheduledEvent event = new ScheduledEvent(normalized, seq, label == null ? "event" : label, action, awaitChaosDepth > 0);
		queue.offer(event);
		return seq;
	}

	/**
	 * 在当前虚拟时间立即入队一个离散任务（适用于 {@code Executor} 方法引用）。
	 *
	 * @param action 待执行任务
	 */
	public void enqueueImmediate(Runnable action) {
		scheduleAfter(0L, "immediate", action);
	}

	/**
	 * 在当前虚拟时间立即入队一个带标签的离散任务。
	 *
	 * @param label 任务诊断标签
	 * @param action 待执行任务
	 */
	public void enqueueImmediate(String label, Runnable action) {
		scheduleAfter(0L, label, action);
	}

	/**
	 * 查看队首未取消事件的预定执行时间；队列为空时返回 {@code -1L}。
	 *
	 * @return 下一事件虚拟时间戳或 {@code -1L}
	 */
	public long peekNextEventTimeMs() {
		discardCancelledHead();
		ScheduledEvent head = queue.peek();
		return head == null ? -1L : head.executeAtMs;
	}

	/**
	 * 查看队首最多 {@code limit} 条未取消事件标签，辅助虚拟死锁与步数/时间超限诊断。
	 *
	 * @param limit 最多采样条数
	 * @return 队首待执行事件摘要
	 */
	private String sampleHeadEvents(int limit) {
		discardCancelledHead();
		if (queue.isEmpty() || limit <= 0) {
			return "[]";
		}
		java.util.List<ScheduledEvent> copy = new java.util.ArrayList<>();
		for (ScheduledEvent ev : queue) {
			if (!ev.cancelled.get()) {
				copy.add(ev);
			}
		}
		java.util.Collections.sort(copy);
		StringBuilder sb = new StringBuilder("[");
		int count = Math.min(limit, copy.size());
		for (int i = 0; i < count; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			ScheduledEvent ev = copy.get(i);
			sb.append(ev.label).append('@').append(ev.executeAtMs);
		}
		if (copy.size() > count) {
			sb.append(", ...+").append(copy.size() - count);
		}
		sb.append(']');
		return sb.toString();
	}

	/**
	 * 执行单个最早到期的离散事件，并同步推进虚拟时钟与安全边界检查。
	 *
	 * @return {@code true} 表示成功执行一个事件，{@code false} 表示事件队列已空
	 */
	public boolean stepOne() {
		discardCancelledHead();
		ScheduledEvent head = queue.peek();
		if (head == null) {
			return false;
		}
		if (stepsExecuted >= maxSteps) {
			throw new DeterministicDeadlockException(
					"MAX_STEPS_EXCEEDED",
					seed,
					clock.nowMillis(),
					stepsExecuted,
					"nextEvents=" + sampleHeadEvents(5) + ", maxSteps=" + maxSteps);
		}
		// 先校验时间上限再弹出队首事件，确保 MAX_VIRTUAL_TIME_EXCEEDED 异常诊断仍包含该罪魁祸首事件
		advanceClockWithLimit(head.executeAtMs, head.label);
		ScheduledEvent next = queue.poll();
		stepsExecuted++;
		if (next.inChaosEvent) {
			awaitChaosDepth++;
		}
		try {
			Runnable isolatedRun = () -> ScopedValue.where(CURRENT_ACTOR_ID, DEFAULT_ACTOR_ID).run(next.action);
			java.util.function.Consumer<Runnable> isolator = this.stepContextIsolator;
			if (isolator != null) {
				isolator.accept(isolatedRun);
			} else {
				isolatedRun.run();
			}
		} catch (Throwable t) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("DST 调度器透传架构不变量违背 event={} code={}", next.label, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST 调度事件执行抛出异常 event={}", next.label, t);
			if (t instanceof RuntimeException re) {
				throw re;
			}
			if (t instanceof Error err) {
				throw err;
			}
			throw new RuntimeException("DST scheduled event failed: " + next.label, t);
		} finally {
			if (next.inChaosEvent) {
				awaitChaosDepth--;
			}
		}
		return true;
	}

	/**
	 * 持续驱动队列直至所有已排期事件执行完毕。
	 */
	public void drainAll() {
		while (stepOne()) {
			// 持续推进直到队列清空或触发安全上限
		}
	}

	/**
	 * 推进并执行全部早于等于目标虚拟时间戳的事件，最后将虚拟时钟推进至目标时间。
	 *
	 * @param targetVirtualTimeMs 目标虚拟时间（毫秒）
	 */
	public void drainUntil(long targetVirtualTimeMs) {
		while (true) {
			long nextAt = peekNextEventTimeMs();
			if (nextAt < 0L || nextAt > targetVirtualTimeMs) {
				break;
			}
			stepOne();
		}
		if (targetVirtualTimeMs > clock.nowMillis()) {
			advanceClockWithLimit(targetVirtualTimeMs, "drainUntil");
		}
	}

	/**
	 * 推进调度直到条件成立；若事件队列彻底耗尽仍未成立则立即抛出虚拟死锁异常。
	 *
	 * @param condition 目标满足条件
	 * @param waitDescription 挂起等待点描述
	 */
	public void runUntil(BooleanSupplier condition, String waitDescription) {
		Objects.requireNonNull(condition, "condition must not be null");
		while (!condition.getAsBoolean()) {
			if (!stepOne()) {
				throw new DeterministicDeadlockException(
						"VIRTUAL_DEADLOCK",
						seed,
						clock.nowMillis(),
						stepsExecuted,
						"condition never satisfied: " + waitDescription);
			}
		}
	}

	/**
	 * 在最大虚拟跨度限额保护下显式推进虚拟时钟至目标时间戳。
	 *
	 * @param targetMs 目标虚拟时间
	 * @param label 推进原因标签
	 */
	public void advanceClockSafelyTo(long targetMs, String label) {
		advanceClockWithLimit(targetMs, label);
	}

	@Override
	public <T> T awaitWithException(Future<T> future, long timeout, TimeUnit unit)
			throws InterruptedException, TimeoutException, ExecutionException {
		if (future == null) {
			return null;
		}
		if (future.isComplete()) {
			return extractFutureResult(future);
		}
		long rawTimeoutMs = unit == null ? Math.max(0L, timeout) : unit.toMillis(Math.max(0L, timeout));
		// 亚毫秒正超时（如 500 MICROSECONDS）向上取整为 1ms，避免静默截断为 0ms 导致立即超时
		long timeoutMs = (timeout > 0L && rawTimeoutMs == 0L) ? 1L : rawTimeoutMs;
		long deadline = saturatedAdd(clock.nowMillis(), timeoutMs);
		long[] completedAtMs = new long[] { Long.MAX_VALUE };
		Runnable beforeClockAdvance = () -> {
			if (future.isComplete() && completedAtMs[0] == Long.MAX_VALUE) {
				completedAtMs[0] = clock.nowMillis();
			}
		};
		clock.addBeforeAdvanceListener(beforeClockAdvance);
		try {
			future.onComplete(ar -> completedAtMs[0] = Math.min(completedAtMs[0], clock.nowMillis()));

			triggerAwaitChaos("awaitWithException", timeoutMs);
			if (future.isComplete()) {
				completedAtMs[0] = Math.min(completedAtMs[0], clock.nowMillis());
			}

			while (!future.isComplete()) {
				if (deadline != Long.MAX_VALUE && clock.nowMillis() > deadline) {
					trace.record("SCHEDULER", "AWAIT_TIMEOUT", "timeoutMs=" + timeoutMs + ",clockPastDeadline=" + clock.nowMillis());
					throw new TimeoutException("DST virtual await timeout after " + timeoutMs + "ms (clock jumped past deadline=" + deadline + ", seed=" + seed + ")");
				}
				long nextAt = peekNextEventTimeMs();
				if (nextAt < 0L || nextAt > deadline) {
					if (deadline == Long.MAX_VALUE) {
						// 饱和至 Long.MAX_VALUE 表示实质无界等待，事件队列耗尽且 Future 未完成时判定为虚拟死锁而非伪超时
						throw new DeterministicDeadlockException(
								"VIRTUAL_DEADLOCK",
								seed,
								clock.nowMillis(),
								stepsExecuted,
								"awaitWithException(saturated deadline) with no pending events, head=" + sampleHeadEvents(5));
					}
					if (deadline > clock.nowMillis()) {
						advanceClockWithLimit(deadline, "awaitTimeout");
					}
					trace.record("SCHEDULER", "AWAIT_TIMEOUT", "timeoutMs=" + timeoutMs);
					throw new TimeoutException("DST virtual await timeout after " + timeoutMs + "ms (seed=" + seed + ")");
				}
				stepOne();
				if (future.isComplete()) {
					completedAtMs[0] = Math.min(completedAtMs[0], clock.nowMillis());
				}
			}
		} finally {
			clock.removeBeforeAdvanceListener(beforeClockAdvance);
		}
		// 架构不变量违背享有最高重抛优先级，严禁被超 deadline 的 TimeoutException 掩盖
		if (future.failed()) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(future.cause());
			if (invariant != null) {
				log.error("DST awaitWithException 透传架构不变量违背（优先于超时） code={}", invariant.getInvariantCode(), invariant);
				throw invariant;
			}
		}
		if (deadline != Long.MAX_VALUE && completedAtMs[0] != Long.MAX_VALUE && completedAtMs[0] > deadline) {
			trace.record("SCHEDULER", "AWAIT_TIMEOUT",
					"timeoutMs=" + timeoutMs + ",completedAfterDeadlineAt=" + completedAtMs[0]);
			throw new TimeoutException("DST virtual await timeout after " + timeoutMs + "ms (completed after deadline at "
					+ completedAtMs[0] + " > " + deadline + ", seed=" + seed + ")");
		}
		return extractFutureResult(future);
	}

	@Override
	public <T> T join(Future<T> future) {
		if (future == null) {
			return null;
		}
		if (!future.isComplete()) {
			triggerAwaitChaos("join", Long.MAX_VALUE);
		}
		while (!future.isComplete()) {
			if (!stepOne()) {
				throw new DeterministicDeadlockException(
						"VIRTUAL_DEADLOCK",
						seed,
						clock.nowMillis(),
						stepsExecuted,
						"AsyncUtils.join waiting on incomplete Future with empty event queue");
			}
		}
		if (future.succeeded()) {
			return future.result();
		}
		Throwable cause = future.cause();
		ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
		if (invariant != null) {
			log.error("DST join 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
			throw invariant;
		}
		if (cause instanceof RuntimeException re) {
			throw re;
		}
		if (cause instanceof Error err) {
			throw err;
		}
		throw new RuntimeException("DST join failed", cause);
	}

	private void triggerAwaitChaos(String context, long timeoutMs) {
		AwaitChaosInjector injector = this.awaitChaosInjector;
		if (injector == null || awaitChaosDepth > 0) {
			return;
		}
		awaitChaosDepth++;
		try {
			injector.onAwaitSuspend(this, context, timeoutMs);
		} finally {
			awaitChaosDepth--;
		}
	}

	private <T> T extractFutureResult(Future<T> future) throws ExecutionException {
		if (future.succeeded()) {
			return future.result();
		}
		Throwable cause = future.cause();
		ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
		if (invariant != null) {
			log.error("DST awaitWithException 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
			throw invariant;
		}
		throw new ExecutionException(cause);
	}

	/**
	 * 检查目标虚拟时间戳是否处于当前 {@code maxVirtualMillis} 预算范围内，避免默认混沌注入器在短预算仿真下误触假死锁。
	 *
	 * @param targetMs 目标虚拟毫秒时间戳
	 * @return {@code true} 表示允许推进至 {@code targetMs}
	 */
	public boolean canAdvanceTo(long targetMs) {
		long current = clock.nowMillis();
		if (targetMs <= current) {
			return true;
		}
		try {
			return Math.subtractExact(targetMs, startVirtualMillis) <= maxVirtualMillis;
		} catch (ArithmeticException overflow) {
			log.warn("DST 虚拟时间预算预检计算溢出 targetMs={} startVirtualMillis={}", targetMs, startVirtualMillis, overflow);
			return false;
		}
	}

	private void advanceClockWithLimit(long targetMs, String label) {
		long current = clock.nowMillis();
		if (targetMs <= current) {
			return;
		}
		long elapsed;
		try {
			elapsed = Math.subtractExact(targetMs, startVirtualMillis);
		} catch (ArithmeticException overflow) {
			log.warn("DST 虚拟时间跨度计算溢出 targetMs={} startVirtualMillis={}", targetMs, startVirtualMillis, overflow);
			throw new DeterministicDeadlockException(
					"MAX_VIRTUAL_TIME_EXCEEDED",
					seed,
					current,
					stepsExecuted,
					"targetMs=" + targetMs + ", startMs=" + startVirtualMillis
							+ ", maxVirtualMillis=" + maxVirtualMillis + ", label=" + label
							+ ", nextEvents=" + sampleHeadEvents(5));
		}
		if (elapsed > maxVirtualMillis) {
			throw new DeterministicDeadlockException(
					"MAX_VIRTUAL_TIME_EXCEEDED",
					seed,
					current,
					stepsExecuted,
					"targetMs=" + targetMs + ", elapsedMs=" + elapsed
							+ ", maxVirtualMillis=" + maxVirtualMillis + ", label=" + label
							+ ", nextEvents=" + sampleHeadEvents(5));
		}
		clock.advanceTo(targetMs);
	}

	private void discardCancelledHead() {
		while (!queue.isEmpty() && queue.peek().cancelled.get()) {
			queue.poll();
		}
	}
}
