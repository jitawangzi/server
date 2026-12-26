package cn.game.games.core.guard.mutation;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 变异方法死循环自毁与阻塞强中断看门狗。
 * <p>
 * 采用单不可变 {@code volatile WatchdogEpoch} 原子引用 + {@code synchronized (epoch)} 三态状态机
 * （{@code ARMED -> DISARMED / TIMED_OUT}），彻底消除定时器与 {@link #disarm()} 之间的 TOCTOU 中断泄漏竞态；
 * 同时在 {@link #checkDeadline()} 中严格校验当前线程为 {@code ownerThread}，避免污染同进程 Vert.x/Netty 后台线程。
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
		// 先发布 currentEpoch 再调度定时器，消除极端线程调度延迟下的提前触发窗口
		currentEpoch = epoch;
		epoch.timerTask = WATCHDOG_TIMER.schedule(() -> epoch.triggerTimerInterruptIfArmed(), effectiveMs, TimeUnit.MILLISECONDS);
	}

	/**
	 * 解除当前超时保护窗口、取消定时器并清理因看门狗中断残留的线程中断位。
	 * 通过 {@code synchronized (epoch)} 保证本方法返回后，旧纪元定时器绝不可能再向 {@code ownerThread} 发出迟到的 {@link Thread#interrupt()}。
	 *
	 * @return true 表示本窗口内曾真实触发过超时（无论由协作检查还是定时器中断触发）
	 */
	public static boolean disarm() {
		WatchdogEpoch epoch = currentEpoch;
		currentEpoch = null;
		if (epoch == null) {
			return false;
		}
		ScheduledFuture<?> task = epoch.timerTask;
		if (task != null) {
			task.cancel(false);
		}
		boolean triggered = epoch.disarmAndReturnTimedOut();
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
		return epoch != null && epoch.isTimedOut();
	}

	/**
	 * 供织入字节码高频调用的超轻量截止时间检查钩子。
	 * 仅对发起当前变异会话的 {@code ownerThread} 生效，避免无关后台线程（Vert.x/Netty/Apollo）误触超时或污染状态。
	 */
	public static void checkDeadline() {
		WatchdogEpoch epoch = currentEpoch;
		if (epoch == null || Thread.currentThread() != epoch.ownerThread) {
			return;
		}
		int state = epoch.state;
		if (state == WatchdogEpoch.STATE_DISARMED) {
			return;
		}
		if (state == WatchdogEpoch.STATE_TIMED_OUT || System.nanoTime() - epoch.deadlineNanos > 0L) {
			if (epoch.markTimedOutIfArmed()) {
				throw new MutationTimeoutError("单变异点执行超出看门狗时间预算，疑似变异引发死循环");
			}
		}
	}

	private static final class WatchdogEpoch {
		private static final int STATE_ARMED = 0;
		private static final int STATE_DISARMED = 1;
		private static final int STATE_TIMED_OUT = 2;

		private final long deadlineNanos;
		private final Thread ownerThread;
		private volatile int state = STATE_ARMED;
		private volatile ScheduledFuture<?> timerTask;

		private WatchdogEpoch(long deadlineNanos, Thread ownerThread) {
			this.deadlineNanos = deadlineNanos;
			this.ownerThread = ownerThread;
		}

		private synchronized void triggerTimerInterruptIfArmed() {
			if (state == STATE_ARMED) {
				state = STATE_TIMED_OUT;
				ownerThread.interrupt();
			}
		}

		private synchronized boolean markTimedOutIfArmed() {
			if (state == STATE_DISARMED) {
				return false;
			}
			state = STATE_TIMED_OUT;
			return true;
		}

		private synchronized boolean disarmAndReturnTimedOut() {
			boolean wasTimedOut = (state == STATE_TIMED_OUT);
			if (state == STATE_ARMED) {
				state = STATE_DISARMED;
			}
			return wasTimedOut;
		}

		private boolean isTimedOut() {
			return state == STATE_TIMED_OUT;
		}
	}
}
