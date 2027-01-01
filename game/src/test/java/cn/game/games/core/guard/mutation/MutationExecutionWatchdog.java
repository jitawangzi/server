package cn.game.games.core.guard.mutation;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 变异方法死循环自毁与阻塞强中断看门狗。
 * <p>
 * 采用 {@link AtomicReference} 单不可变 {@code WatchdogEpoch} 原子交接 + {@code synchronized (epoch)} 三态状态机
 * （{@code ARMED -> DISARMED / TIMED_OUT}），彻底消除定时器与 {@link #disarm()} 之间的 TOCTOU 中断泄漏与并发发布竞态；
 * 超时后采用 {@code scheduleWithFixedDelay} 按真实 {@code 100ms} 间隔有界重发中断（最多 20 次直至 {@link #disarm()}，
 * 避免 GC STW 后突发耗尽预算），并开启 {@code setRemoveOnCancelPolicy(true)} 及时回收取消任务；
 * 同时在 {@link #checkDeadline()} 中严格校验当前线程为 {@code ownerThread}，避免污染同进程 Vert.x/Netty 后台线程。
 * </p>
 */
public final class MutationExecutionWatchdog {

	private static final Logger log = LoggerFactory.getLogger(MutationExecutionWatchdog.class);

	/** 超时后周期重发中断间隔（毫秒） */
	private static final long REINTERRUPT_DELAY_MILLIS = 100L;
	/** 单纪元最大周期重发中断次数上限（防止极端场景无限刷中断） */
	private static final int MAX_REINTERRUPT_ATTEMPTS = 20;

	/** 后台单守护定时器（开启取消即移除策略防止长跑积压取消任务） */
	private static final ScheduledThreadPoolExecutor WATCHDOG_TIMER = createWatchdogTimer();

	/** 当前活跃的单变异超时纪元快照（null 表示撤防） */
	private static final AtomicReference<WatchdogEpoch> CURRENT_EPOCH = new AtomicReference<>();

	private MutationExecutionWatchdog() {
	}

	private static ScheduledThreadPoolExecutor createWatchdogTimer() {
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
			Thread t = new Thread(r, "mutation-watchdog-timer");
			t.setDaemon(true);
			return t;
		});
		executor.setRemoveOnCancelPolicy(true);
		return executor;
	}

	/**
	 * 开启单变异执行超时保护窗口（包含协作式截止时间与后台有界定时间隔中断保护）。
	 *
	 * @param timeoutMillis 最大允许执行时长（毫秒，有效区间 {@code [50, 600000]}）
	 */
	public static void arm(long timeoutMillis) {
		disarm();
		long effectiveMs = Math.min(
				Math.max(50L, timeoutMillis),
				MutationGateConfig.MAX_PER_MUTANT_TIMEOUT_MILLIS);
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveMs);
		Thread owner = Thread.currentThread();
		WatchdogEpoch epoch = new WatchdogEpoch(deadline, owner);
		// 在 epoch 监视器内完成发布与 scheduleWithFixedDelay 绑定，消除外部并发 disarm() 漏取消窗口与 GC STW 突发补发
		synchronized (epoch) {
			WatchdogEpoch previous = CURRENT_EPOCH.getAndSet(epoch);
			if (previous != null) {
				previous.disarmAndReturnTimedOut();
			}
			ScheduledFuture<?> task = WATCHDOG_TIMER.scheduleWithFixedDelay(
					epoch::triggerTimerInterruptIfActive,
					effectiveMs,
					REINTERRUPT_DELAY_MILLIS,
					TimeUnit.MILLISECONDS);
			epoch.attachTimerTask(task);
		}
	}

	/**
	 * 解除当前超时保护窗口、取消定时器并清理因看门狗中断残留的线程中断位。
	 * 通过 {@code synchronized (epoch)} 保证本方法返回后，旧纪元定时器绝不可能再向 {@code ownerThread} 发出迟到的 {@link Thread#interrupt()}。
	 *
	 * @return true 表示本窗口内曾真实触发过超时（无论由协作检查还是定时器中断触发）
	 */
	public static boolean disarm() {
		WatchdogEpoch epoch = CURRENT_EPOCH.getAndSet(null);
		if (epoch == null) {
			return false;
		}
		boolean triggered = epoch.disarmAndReturnTimedOut();
		if (triggered && Thread.currentThread() == epoch.ownerThread) {
			// 清除本轮看门狗发出的中断标志，避免泄漏污染后续变异点或 JUnit 线程
			Thread.interrupted();
		}
		return triggered;
	}

	/**
	 * 仅在当前线程为 {@code ownerThread} 且纪元仍处于 {@code STATE_ARMED} 时在 {@code synchronized (epoch)} 锁内原子撤防
	 * （供 {@link JUnit5ProbeRunner} 在 {@code @Test} 主体已因断言失败结束、即将进入 {@code @AfterEach}/{@code @AfterAll} 清理前调用）。
	 * 若临界瞬间定时器已将状态推进至 {@code STATE_TIMED_OUT}，严格保持锁存态与 {@code CURRENT_EPOCH} 原样，
	 * 交由外层 {@link #disarm()} 准确返回 {@code true} 并清理中断标志（T3-01）。
	 */
	public static void disarmBeforeTeardownIfNotTimedOut() {
		WatchdogEpoch epoch = CURRENT_EPOCH.get();
		if (epoch == null || Thread.currentThread() != epoch.ownerThread) {
			return;
		}
		if (epoch.disarmOnlyIfArmed()) {
			CURRENT_EPOCH.compareAndSet(epoch, null);
		}
	}

	/**
	 * 在已触发超时后即将进入 {@code @AfterEach}/{@code @AfterAll} 清理前调用：
	 * 立即取消后台周期中断定时器并清除当前线程中断位，避免清理阶段的锁/释放逻辑每 {@code 100ms} 被重复打断，
	 * 同时严格保留 {@code STATE_TIMED_OUT} 锁存态与 {@code CURRENT_EPOCH} 供外层 {@link #disarm()} 准确归因（P1-9）。
	 */
	public static void pauseTimerKeepTimedOutLatch() {
		WatchdogEpoch epoch = CURRENT_EPOCH.get();
		if (epoch == null || Thread.currentThread() != epoch.ownerThread) {
			return;
		}
		if (epoch.pauseTimerIfTimedOut()) {
			Thread.interrupted();
		}
	}

	/**
	 * 查询当前活跃窗口是否已触发超时（供引擎或测试观测）。
	 *
	 * @return true 表示已超时
	 */
	public static boolean isTimedOut() {
		WatchdogEpoch epoch = CURRENT_EPOCH.get();
		return epoch != null && epoch.isTimedOut();
	}

	/**
	 * 查询当前线程是否正处于单变异执行保护窗口内（用于区分基线校验与变异体评估阶段）。
	 *
	 * @return true 表示处于激活的变异评估窗口
	 */
	public static boolean isArmedForCurrentThread() {
		WatchdogEpoch epoch = CURRENT_EPOCH.get();
		return epoch != null && Thread.currentThread() == epoch.ownerThread;
	}

	/**
	 * 供织入字节码高频调用的超轻量截止时间检查钩子。
	 * 仅对发起当前变异会话的 {@code ownerThread} 生效，避免无关后台线程（Vert.x/Netty/Apollo）误触超时或污染状态。
	 */
	public static void checkDeadline() {
		WatchdogEpoch epoch = CURRENT_EPOCH.get();
		if (epoch == null || Thread.currentThread() != epoch.ownerThread) {
			return;
		}
		int state = epoch.state;
		if (state == WatchdogEpoch.STATE_DISARMED || epoch.teardownPaused) {
			return;
		}
		if (state == WatchdogEpoch.STATE_TIMED_OUT || System.nanoTime() - epoch.deadlineNanos > 0L) {
			if (epoch.markTimedOutIfArmed()) {
				throw new MutationTimeoutError("单变异点执行超出看门狗时间预算，疑似变异引发死循环");
			}
		}
	}

	private static String formatThreadStackSnapshot(Thread target) {
		StackTraceElement[] frames = target.getStackTrace();
		StringBuilder sb = new StringBuilder();
		int limit = Math.min(frames.length, 16);
		for (int i = 0; i < limit; i++) {
			if (i > 0) {
				sb.append(" <- ");
			}
			sb.append(frames[i]);
		}
		return sb.toString();
	}

	private static final class WatchdogEpoch {
		private static final int STATE_ARMED = 0;
		private static final int STATE_DISARMED = 1;
		private static final int STATE_TIMED_OUT = 2;

		private final long deadlineNanos;
		private final Thread ownerThread;
		private volatile int state = STATE_ARMED;
		private volatile boolean teardownPaused;
		private ScheduledFuture<?> timerTask;
		private int interruptAttempts;

		private WatchdogEpoch(long deadlineNanos, Thread ownerThread) {
			this.deadlineNanos = deadlineNanos;
			this.ownerThread = ownerThread;
		}

		private synchronized void attachTimerTask(ScheduledFuture<?> task) {
			if (state == STATE_DISARMED) {
				task.cancel(false);
			} else {
				this.timerTask = task;
			}
		}

		private synchronized void triggerTimerInterruptIfActive() {
			if (state == STATE_DISARMED) {
				if (timerTask != null) {
					timerTask.cancel(false);
				}
				return;
			}
			if (state == STATE_ARMED) {
				state = STATE_TIMED_OUT;
			}
			if (interruptAttempts < MAX_REINTERRUPT_ATTEMPTS) {
				interruptAttempts++;
				ownerThread.interrupt();
			} else {
				log.error("变异看门狗连续 {} 次重发中断仍未能终止阻塞或吞中断自旋，停止定时器并输出线程栈快照 thread={} stack={}",
						MAX_REINTERRUPT_ATTEMPTS,
						ownerThread.getName(),
						formatThreadStackSnapshot(ownerThread));
				if (timerTask != null) {
					timerTask.cancel(false);
					timerTask = null;
				}
			}
		}

		private synchronized boolean markTimedOutIfArmed() {
			if (state == STATE_DISARMED) {
				return false;
			}
			state = STATE_TIMED_OUT;
			return true;
		}

		private synchronized boolean disarmOnlyIfArmed() {
			if (state != STATE_ARMED) {
				return false;
			}
			state = STATE_DISARMED;
			if (timerTask != null) {
				timerTask.cancel(false);
				timerTask = null;
			}
			return true;
		}

		private synchronized boolean pauseTimerIfTimedOut() {
			if (state != STATE_TIMED_OUT) {
				return false;
			}
			this.teardownPaused = true;
			if (timerTask != null) {
				timerTask.cancel(false);
				timerTask = null;
			}
			return true;
		}

		private synchronized boolean disarmAndReturnTimedOut() {
			boolean wasTimedOut = (state == STATE_TIMED_OUT);
			state = STATE_DISARMED;
			if (timerTask != null) {
				timerTask.cancel(false);
				timerTask = null;
			}
			return wasTimedOut;
		}

		private boolean isTimedOut() {
			return state == STATE_TIMED_OUT;
		}
	}
}
