package cn.game.games.core.guard.mutation;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 变异方法死循环自毁与阻塞强中断看门狗。
 * <p>
 * 采用单不可变 {@code volatile WatchdogEpoch} 原子快照彻底消除双 volatile 撤防竞态；
 * 同时结合字节码织入的协作式 {@link #checkDeadline()} 与后台守护定时器线程中断，
 * 既能在纯 CPU 死循环中毫秒级抛出 {@link MutationTimeoutError}，也能打断因变异引发的阻塞等待或 {@code catch (Throwable)} 自旋。
 * </p>
 */
public final class MutationExecutionWatchdog {

	/** 后台单守护定时器，用于在探针阻塞（sleep/wait/lock/IO）或吞掉 Error 时触发线程中断 */
	private static final ScheduledExecutorService WATCHDOG_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "mutation-watchdog-timer");
		t.setDaemon(true);
		return t;
	});

	/** 当前活跃的单变异超时纪元快照（null 表示撤防） */
	private static volatile WatchdogEpoch currentEpoch;

	private MutationExecutionWatchdog() {
	}

	/**
	 * 开启单变异执行超时保护窗口（包含协作式截止时间与后台定时中断保护）。
	 *
	 * @param timeoutMillis 最大允许执行时长（毫秒，最小保底 50ms）
	 */
	public static void arm(long timeoutMillis) {
		disarm();
		long effectiveMs = Math.max(50L, timeoutMillis);
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveMs);
		Thread owner = Thread.currentThread();
		WatchdogEpoch epoch = new WatchdogEpoch(deadline, owner);
		epoch.timerTask = WATCHDOG_TIMER.schedule(() -> {
			if (!epoch.disarmed.get()) {
				epoch.timedOut.set(true);
				epoch.ownerThread.interrupt();
			}
		}, effectiveMs, TimeUnit.MILLISECONDS);
		currentEpoch = epoch;
	}

	/**
	 * 解除当前超时保护窗口、取消定时器并清理因看门狗中断残留的线程中断位。
	 *
	 * @return true 表示本窗口内曾真实触发过超时（无论由协作检查还是定时器中断触发）
	 */
	public static boolean disarm() {
		WatchdogEpoch epoch = currentEpoch;
		currentEpoch = null;
		if (epoch == null) {
			return false;
		}
		epoch.disarmed.set(true);
		ScheduledFuture<?> task = epoch.timerTask;
		if (task != null) {
			task.cancel(false);
		}
		boolean triggered = epoch.timedOut.get();
		if (triggered && Thread.currentThread() == epoch.ownerThread) {
			// 清除本轮看门狗发出的中断标志，避免泄漏污染后续变异点或 JUnit 线程
			Thread.interrupted();
		}
		return triggered;
	}

	/**
	 * 查询当前活跃窗口是否已触发超时（供引擎或测试观测）。
	 *
	 * @return true 表示已超时
	 */
	public static boolean isTimedOut() {
		WatchdogEpoch epoch = currentEpoch;
		return epoch != null && !epoch.disarmed.get() && epoch.timedOut.get();
	}

	/**
	 * 供织入字节码高频调用的超轻量截止时间检查钩子。
	 * 仅读取单一不可变快照引用，杜绝撤防竞态；超出预算时置位超时标记并立即抛出 {@link MutationTimeoutError}。
	 */
	public static void checkDeadline() {
		WatchdogEpoch epoch = currentEpoch;
		if (epoch == null || epoch.disarmed.get()) {
			return;
		}
		if (epoch.timedOut.get() || System.nanoTime() - epoch.deadlineNanos > 0L) {
			epoch.timedOut.set(true);
			throw new MutationTimeoutError("单变异点执行超出看门狗时间预算，疑似变异引发死循环");
		}
	}

	private static final class WatchdogEpoch {
		private final long deadlineNanos;
		private final Thread ownerThread;
		private final AtomicBoolean timedOut = new AtomicBoolean(false);
		private final AtomicBoolean disarmed = new AtomicBoolean(false);
		private volatile ScheduledFuture<?> timerTask;

		private WatchdogEpoch(long deadlineNanos, Thread ownerThread) {
			this.deadlineNanos = deadlineNanos;
			this.ownerThread = ownerThread;
		}
	}
}
