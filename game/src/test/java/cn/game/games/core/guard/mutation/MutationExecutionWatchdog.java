package cn.game.games.core.guard.mutation;

import java.util.concurrent.TimeUnit;

/**
 * 变异方法死循环自毁看门狗。
 * 由 {@link MutationClassFileTransformer} 仅在当前激活变异的单个目标方法入口及循环回跳头织入调用，
 * 通过无分配单调时钟比较在毫秒级预算到期时主动抛出 {@link MutationTimeoutError}。
 */
public final class MutationExecutionWatchdog {

	/** 当前是否处于受监控的单变异执行窗口 */
	private static volatile boolean active;
	/** 当前变异允许运行的最晚单调时钟纳秒时刻 */
	private static volatile long deadlineNanos;

	private MutationExecutionWatchdog() {
	}

	/**
	 * 开启单变异执行超时保护窗口。
	 *
	 * @param timeoutMillis 最大允许执行时长（毫秒，最小保底 50ms）
	 */
	public static void arm(long timeoutMillis) {
		long effectiveMs = Math.max(50L, timeoutMillis);
		deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveMs);
		active = true;
	}

	/**
	 * 解除超时保护窗口。
	 */
	public static void disarm() {
		active = false;
		deadlineNanos = 0L;
	}

	/**
	 * 供织入字节码高频调用的超轻量截止时间检查钩子。
	 * 超出预算时立即抛出 {@link MutationTimeoutError} 打断死循环。
	 */
	public static void checkDeadline() {
		if (active && System.nanoTime() - deadlineNanos > 0L) {
			throw new MutationTimeoutError("单变异点执行超出看门狗时间预算，疑似变异引发死循环");
		}
	}
}
