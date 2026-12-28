package cn.game.core.task;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.PeriodicTrigger;
import org.springframework.scheduling.support.TaskUtils;
import org.springframework.util.ErrorHandler;

import cn.game.util.log.LogContext;

/**    
 * 定时任务调度器，主要可以处理cron表达式类型的任务
 * 2025年1月16日 16:08:30
 * @author SYQ
 */
public class SchedulerService {
	private static Logger log = LoggerFactory.getLogger(SchedulerService.class);
	/** 保持 Spring 调度入口既有的异常记录策略；非生产态命中架构不变量违背时单点记录并透传重抛防止静默吞没。 */
	private static final ErrorHandler SCHEDULE_ERROR_HANDLER = t -> {
		try (LogContext.Scope logScope = LogContext.emptySnapshot().attach()) {
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("Spring scheduled task triggered ArchitectureInvariantError code={}",
						invariant.getInvariantCode(), invariant);
				if (shouldRethrowInvariantInScheduler()) {
					throw invariant;
				}
				return;
			}
			log.error("Unexpected error occurred in spring scheduled task: {}",
					t != null ? LogContext.maskSensitiveText(t.getMessage()) : "unknown", t);
		}
	};

	private static boolean shouldRethrowInvariantInScheduler() {
		try {
			return cn.game.core.guard.GuardEnforcementMode.resolveWriteMode(
					cn.game.core.base.ServerContext.getInstance().getRunMode())
					!= cn.game.core.guard.GuardEnforcementMode.DISABLED;
		} catch (Throwable t) {
			// 与生产 Fail-Safe 保持一致：读取运行模式异常时不向周期调度器重抛以免静默终止定时任务
			log.warn("读取运行模式判断调度器不变量重抛策略失败，按 Fail-Safe 仅记录日志不重抛", t);
			return false;
		}
	}

	private static final SchedulerService INSTANCE = new SchedulerService();
	private final ThreadPoolTaskScheduler taskScheduler;
	private final Object shutdownLock = new Object();

	private SchedulerService() {
		this(new ThreadPoolTaskScheduler());
	}

	/**
	 * 装配独立调度资源，允许测试控制墙钟而不修改全局单例。
	 * @param taskScheduler 本服务负责初始化和关闭的调度器
	 */
	SchedulerService(ThreadPoolTaskScheduler taskScheduler) {
		this.taskScheduler = taskScheduler;
		this.taskScheduler.setPoolSize(5);
		this.taskScheduler.setThreadNamePrefix("SpringTaskScheduler-");
		this.taskScheduler.setWaitForTasksToCompleteOnShutdown(true);
		this.taskScheduler.setAwaitTerminationSeconds(5);
		this.taskScheduler.setErrorHandler(SCHEDULE_ERROR_HANDLER);
		this.taskScheduler.initialize();
	}

	public static SchedulerService getInstance() {
		return INSTANCE;
	}

	/** 
	 * 立即执行一次任务
	 * @param task
	 */
	public void executeTask(Runnable task) {
		taskScheduler.execute(TaskUtils.decorateTaskWithErrorHandler(
				new ErrorHandlingRunnable(task, LogContext.capture()), SCHEDULE_ERROR_HANDLER, false));
	}

	/**
	 * 相对等待后执行一次任务，不早于指定延迟；调度拥塞可以导致晚执行。
	 * @param task 到期动作，异常沿用调度服务的日志策略
	 * @param delay 相对等待时长，零或负值按底层执行器契约立即受理
	 * @param timeUnit 等待时长单位，保留底层执行器支持的纳秒精度
	 * @return 可取消或等待实际执行完成的句柄
	 */
	public ScheduledFuture<?> scheduleTask(Runnable task, long delay, TimeUnit timeUnit) {
		// 相对等待直接交给单调计时的执行器，避免墙钟校准和毫秒截断缩短重试间隔。
		return taskScheduler.getScheduledExecutor().schedule(
				TaskUtils.decorateTaskWithErrorHandler(new ErrorHandlingRunnable(task, LogContext.capture()), SCHEDULE_ERROR_HANDLER, false),
				delay, timeUnit);
	}

	/** 
	 * 使用 cron 表达式执行任务
	 * @param task
	 * @param cronExpression
	 * @return
	 */
	public ScheduledFuture<?> scheduleCronTask(Runnable task, String cronExpression) {
		return taskScheduler.schedule(new ErrorHandlingRunnable(task, null), new CronTrigger(cronExpression));
	}

	/** 
	 * 立即执行一次，然后以固定频率执行任务，以任务开始时间点为基准
	 * @param task
	 * @param period
	 * @param timeUnit
	 * @return
	 */
	public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long period, TimeUnit timeUnit) {
		return taskScheduler.scheduleAtFixedRate(new ErrorHandlingRunnable(task, null), toDuration(period, timeUnit));
	}

	/**
	 * 先等待初始延迟，然后执行一次，之后以固定频率执行任务，以任务开始时间点为基准
	 * @param task 要执行的任务
	 * @param initialDelay 初始延迟时间
	 * @param period 固定频率的周期
	 * @param timeUnit 时间单位
	 * @return ScheduledFuture<?> 可用于控制任务的执行
	 */
	public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long initialDelay, long period, TimeUnit timeUnit) {
		// 使用单调时钟执行器避免墙钟跳变与毫秒截断，同时保留外层 SCHEDULE_ERROR_HANDLER 异常处理语义
		return taskScheduler.getScheduledExecutor().scheduleAtFixedRate(
				TaskUtils.decorateTaskWithErrorHandler(new ErrorHandlingRunnable(task, null), SCHEDULE_ERROR_HANDLER, true),
				initialDelay, period, timeUnit);
	}

	/**
	 * 先等待初始延迟，然后执行一次，之后以固定延迟执行任务（以任务结束时间点为基准）
	 * @param task 要执行的任务
	 * @param initialDelay 初始延迟时间
	 * @param delay 固定延迟时间
	 * @param timeUnit 时间单位
	 * @return ScheduledFuture<?> 可用于控制任务的执行
	 */
	public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit timeUnit) {
		PeriodicTrigger trigger = new PeriodicTrigger(toDuration(delay, timeUnit));
		// 设置初始延迟
		trigger.setInitialDelay(toDuration(initialDelay, timeUnit));
		// 关键配置：设置为 false 表示使用固定延迟模式（任务结束后间隔）
		trigger.setFixedRate(false);
		return taskScheduler.schedule(new ErrorHandlingRunnable(task, null), trigger);
	}

	/** 
	 * 立即执行一次，之后固定延迟执行任务，以任务结束时间点为基准
	 * @param task
	 * @param delay
	 * @param timeUnit
	 * @return
	 */
	public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long delay, TimeUnit timeUnit) {
		return taskScheduler.scheduleWithFixedDelay(new ErrorHandlingRunnable(task, null), toDuration(delay, timeUnit));
	}

	// 关闭调度器
	public void shutdown() {
		synchronized (shutdownLock) {
			taskScheduler.shutdown();
		}
	}

	/**
	 * 受停服共享预算约束的关闭调度器重载。
	 *
	 * @param timeoutSeconds 最大等待秒数（<=0 时立即停止等待，防止挤占停服刷盘窗口）
	 */
	public void shutdown(long timeoutSeconds) {
		synchronized (shutdownLock) {
			ScheduledExecutorService executor = taskScheduler.getScheduledExecutor();
			if (timeoutSeconds <= 0L) {
				executor.shutdownNow();
				return;
			}
			long boundedSeconds = Math.min(timeoutSeconds, 60L);
			executor.shutdown();
			try {
				if (!executor.awaitTermination(boundedSeconds, TimeUnit.SECONDS)) {
					log.warn("SchedulerService timed out waiting {}s for scheduled tasks, forcing shutdownNow", boundedSeconds);
					executor.shutdownNow();
				}
			} catch (InterruptedException e) {
				executor.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
	}

	/** 
	 * 取消任务
	 * @param scheduledTask
	 */
	public void cancelTask(ScheduledFuture<?> scheduledTask) {
		if (scheduledTask != null && !scheduledTask.isCancelled()) {
			scheduledTask.cancel(false);
		}
	}

	private Duration toDuration(long time, TimeUnit timeUnit) {
		return Duration.ofNanos(timeUnit.toNanos(time));
	}
	private class ErrorHandlingRunnable implements Runnable {
		private final Runnable task;
		private final LogContext.Snapshot callerSnap;

		public ErrorHandlingRunnable(Runnable task, LogContext.Snapshot callerSnap) {
			this.task = task;
			this.callerSnap = callerSnap;
		}

		@Override
		public void run() {
			// 一次性任务继承提交方 MDC 快照；周期任务挂载空快照清空残留键并在退出时还原，
			// 且将 catch 保留在作用域内，确保异常日志携带完整 MDC 并脱敏异常消息
			try (LogContext.Scope logScope = (callerSnap != null ? callerSnap : LogContext.emptySnapshot()).attach()) {
				try {
					task.run();
				} catch (Exception e) {
					cn.game.core.guard.ArchitectureInvariantError invariant =
							cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
					if (invariant != null) {
						// 交由外层 SCHEDULE_ERROR_HANDLER 单点记录日志并按运行模式裁决，避免重复日志
						throw invariant;
					}
					log.error("Error occurred while executing task: {}", LogContext.maskSensitiveText(e.getMessage()), e);
					// 可以在这里添加更多的错误处理逻辑，比如发送警报邮件等
				} catch (Error err) {
					cn.game.core.guard.ArchitectureInvariantError invariant =
							cn.game.core.guard.ArchitectureInvariantError.findInChain(err);
					if (invariant != null) {
						// 交由外层 SCHEDULE_ERROR_HANDLER 单点记录日志并按运行模式裁决，避免重复日志
						throw invariant;
					}
					log.error("Fatal error occurred while executing task: {}", LogContext.maskSensitiveText(err.getMessage()), err);
					throw err;
				}
			}
		}
	}
}
