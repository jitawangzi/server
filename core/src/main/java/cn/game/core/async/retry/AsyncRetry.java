package cn.game.core.async.retry;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import cn.game.core.task.SchedulerService;

/**
 * 异步重试工具类
 * 先使用SchedulerService执行重试任务
 */
public class AsyncRetry {
	private static final Duration delay = Duration.ofSeconds(5);
	private static RetryConfig defaultConfig = new RetryConfig.Builder().maxAttempts(3).delay(delay).build();
	/**
	 * 执行异步重试操作
	 * @param operation 要重试的操作
	 * @param config 重试配置
	 * @return 操作结果
	 */
	public static <T> CompletableFuture<AttemptResult<T>> execute(Function<Integer, CompletionStage<T>> operation, RetryConfig config) {
		java.util.Objects.requireNonNull(operation, "operation must not be null");
		java.util.Objects.requireNonNull(config, "config must not be null");
		java.util.Objects.requireNonNull(config.resultPredicate, "config.resultPredicate must not be null");
		java.util.Objects.requireNonNull(config.delay, "config.delay must not be null");
		return executeWithRetryInternal(operation, config, 0, cn.game.util.log.LogContext.capture());
	}

	/** 
	 * 默认带间隔时间的重试操作
	 * @param <T>
	 * @param operation
	 * @return
	 */
	public static <T> CompletableFuture<AttemptResult<T>> executeWithDelay(Function<Integer, CompletionStage<T>> operation) {
		java.util.Objects.requireNonNull(operation, "operation must not be null");
		return executeWithRetryInternal(operation, defaultConfig, 0, cn.game.util.log.LogContext.capture());
	}

	/** 
	 * 延迟执行任务
	 * @param <T>
	 * @param task
	 * @param delay
	 * @return
	 */
	private static <T> CompletableFuture<T> delayedExecution(Supplier<CompletableFuture<T>> task, Duration delay,
			cn.game.util.log.LogContext.Snapshot logSnap) {
		CompletableFuture<T> future = new CompletableFuture<>();
		try {
			SchedulerService.getInstance().scheduleTask(() -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					CompletableFuture<T> next = task.get();
					if (next == null) {
						future.completeExceptionally(new NullPointerException("AsyncRetry delayed task returned null"));
						return;
					}
					next.whenComplete((res, ex) -> {
						if (ex != null) {
							future.completeExceptionally(ex);
						} else {
							future.complete(res);
						}
					});
				} catch (Throwable t) {
					future.completeExceptionally(t);
				}
			}, delay.toMillis(), TimeUnit.MILLISECONDS);
		} catch (Throwable t) {
			future.completeExceptionally(t);
		}

		return future;
	}

	private static <T> CompletableFuture<AttemptResult<T>> executeWithRetryInternal(Function<Integer, CompletionStage<T>> operation,
			RetryConfig config, int attempt, cn.game.util.log.LogContext.Snapshot logSnap) {
		if (attempt >= config.maxAttempts) {
			return CompletableFuture.completedFuture(
					new AttemptResult.Builder<T>().success(false).message("Max attempts reached").attemptCount(attempt).build());
		}

		CompletionStage<T> stage;
		try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
			try {
				stage = operation.apply(attempt);
			} catch (Throwable t) {
				stage = CompletableFuture.failedFuture(t);
			}
		}
		if (stage == null) {
			stage = CompletableFuture.failedFuture(new NullPointerException("AsyncRetry operation returned null"));
		}
		return stage
				.thenApply(result -> new AttemptResult.Builder<T>().success(true).data(result).attemptCount(attempt + 1).build())
				.exceptionally(throwable -> new AttemptResult.Builder<T>().success(false)
						.error(throwable)
						.attemptCount(attempt + 1)
						.build())
				.thenCompose(result -> {
					try (cn.game.util.log.LogContext.Scope retryScope = logSnap.attach()) {
						boolean shouldRetry = !result.isSuccess()
								? matchesRetryOn(result.getError(), config.retryOn)
								: !config.resultPredicate.test(result.getData());

						if (shouldRetry && attempt + 1 < config.maxAttempts) {
							return delayedExecution(() -> executeWithRetryInternal(operation, config, attempt + 1, logSnap),
									config.delay, logSnap);
						}
						return CompletableFuture.completedFuture(result);
					}
				})
				.toCompletableFuture();
	}

	private static boolean matchesRetryOn(Throwable error, Class<? extends Throwable>[] retryOn) {
		if (retryOn == null || retryOn.length == 0) {
			return true;
		}
		if (error == null) {
			return false;
		}
		Throwable unwrapped = error;
		while ((unwrapped instanceof java.util.concurrent.CompletionException
				|| unwrapped instanceof java.util.concurrent.ExecutionException) && unwrapped.getCause() != null) {
			unwrapped = unwrapped.getCause();
		}
		for (Class<? extends Throwable> expected : retryOn) {
			if (expected != null && (expected.isInstance(unwrapped) || expected.isInstance(error))) {
				return true;
			}
		}
		return false;
	}

}