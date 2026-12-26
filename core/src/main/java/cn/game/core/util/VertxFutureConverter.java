package cn.game.core.util;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import cn.game.core.net.vertx.VxHolder;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**    
 * 一些vert.x的Future转换器
 * 将其他类型的Future转换为Vert.x的Future
 * 2025年3月19日 11:26:22
 * @author SYQ
 */
public class VertxFutureConverter {
	// 全局固定参数
	private static final long DEFAULT_TIMEOUT_MS = 30000;
	private static final JdkFutureMode DEFAULT_MODE = JdkFutureMode.POLLING; // 或 THREAD_POOL
	private static final class ExecutorHolder {
		static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(r -> {
			Thread t = new Thread(r, "vertx-future-converter");
			t.setDaemon(true);
			return t;
		});
	}
	// 线程池/轮询两种模式
	public enum JdkFutureMode {
		POLLING, THREAD_POOL
	}
	// 原始类型静态实例,不直接使用（使用泛型方法保证类型安全，方便类型转换）
	/** 应该用不到，同一个类型的 */
	private static final Function<?, ?> vertxFutureConverter = (Function<Future<?>, Future<?>>) future -> future;
	/** completionStage转换器的静态单例实现 */
	private static final Function<?, ?> completionStageConverter = (Function<CompletionStage<?>, Future<?>>) cs -> {
		if (cs == null) {
			return Future.failedFuture("CompletionStage is null");
		}
		Promise<Object> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		cs.whenComplete((result, error) -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				if (error != null) {
					promise.tryFail(error);
				} else {
					promise.tryComplete(result);
				}
			}
		});
		return promise.future();
	};
	/** JDK Future转换器的静态单例实现 */
	private static final Function<?, ?> jdkFutureConverter = (Function<java.util.concurrent.Future<?>, Future<?>>) jdkFuture -> {
		if (jdkFuture == null) {
			return Future.failedFuture("JDK Future is null");
		}
		Promise<Object> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();

		if (jdkFuture instanceof CompletableFuture) {
			CompletableFuture<?> cf = (CompletableFuture<?>) jdkFuture;
			if (cf.isDone()) {
				handleCompletedFutureRaw(cf, promise);
				return promise.future();
			}
			// 超时控制（局部捕获 vertx 避免停服清零窗口期竞态，提前完成时取消定时器避免泄漏）
			final io.vertx.core.Vertx vertx = VxHolder.vertx;
			final long timeoutTimerId = vertx != null ? vertx.setTimer(DEFAULT_TIMEOUT_MS, id -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					promise.tryFail(new TimeoutException("Timeout after " + DEFAULT_TIMEOUT_MS + "ms"));
				}
			}) : -1L;
			cf.whenComplete((result, error) -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					if (timeoutTimerId >= 0L && vertx != null) {
						vertx.cancelTimer(timeoutTimerId);
					}
					if (error != null) {
						promise.tryFail(error);
					} else {
						promise.tryComplete(result);
					}
				}
			});
			return promise.future();
		}
		// 其他 JDK Future
		if (DEFAULT_MODE == JdkFutureMode.THREAD_POOL) {
			ExecutorHolder.EXECUTOR.submit(() -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					try {
						Object result = jdkFuture.get(DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
						promise.tryComplete(result);
					} catch (TimeoutException e) {
						promise.tryFail(e);
					} catch (ExecutionException e) {
						promise.tryFail(e.getCause() != null ? e.getCause() : e);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						promise.tryFail(e);
					} catch (CancellationException e) {
						promise.tryFail("Future cancelled");
					}
				}
			});
			return promise.future();
		} else { // POLLING
			if (jdkFuture.isDone()) {
				handleCompletedFutureRaw(jdkFuture, promise);
				return promise.future();
			}
			final io.vertx.core.Vertx vertx = VxHolder.vertx;
			if (vertx == null) {
				return Future.failedFuture("VxHolder.vertx is null");
			}

			final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
			final AtomicLong timerId = new AtomicLong(-1L);
			final AtomicLong timeoutTimerId = new AtomicLong(-1L);
			long tId = vertx.setTimer(DEFAULT_TIMEOUT_MS, timeoutId -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					if (done.compareAndSet(false, true)) {
						long pId = timerId.get();
						if (pId >= 0L) {
							vertx.cancelTimer(pId);
						}
						promise.tryFail(new TimeoutException("Timeout after " + DEFAULT_TIMEOUT_MS + "ms"));
					}
				}
			});
			timeoutTimerId.set(tId);
			if (done.get()) {
				vertx.cancelTimer(tId);
			}
			long pId = vertx.setPeriodic(5, id -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					if (done.get()) {
						vertx.cancelTimer(id);
						return;
					}
					if (jdkFuture.isDone() && done.compareAndSet(false, true)) {
						vertx.cancelTimer(id);
						long toId = timeoutTimerId.get();
						if (toId >= 0L) {
							vertx.cancelTimer(toId);
						}
						handleCompletedFutureRaw(jdkFuture, promise);
					}
				}
			});
			timerId.set(pId);
			if (done.get()) {
				vertx.cancelTimer(pId);
			}
			return promise.future();
		}
	};

	// 为静态单例实现提供的辅助方法
	private static void handleCompletedFutureRaw(java.util.concurrent.Future<?> jdkFuture, Promise<Object> promise) {
		try {
			Object result = jdkFuture.get();
			promise.tryComplete(result);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			promise.tryFail(e);
		} catch (ExecutionException e) {
			promise.tryFail(e.getCause() != null ? e.getCause() : e);
		} catch (CancellationException e) {
			promise.tryFail("Future cancelled");
		}
	}

	/**
	 * 将JDK Future转换为Vert.x Future的转换器
	 * @param <T> 结果类型
	 * @return 
	 */
	@SuppressWarnings("unchecked")
	public static <T> Function<java.util.concurrent.Future<T>, Future<T>> jdkFutureConverter() {
		return (Function<java.util.concurrent.Future<T>, Future<T>>) jdkFutureConverter;
	}
	/** 
	 * CompletionStage的转换器（类型安全封装）
	 * @param <T>
	 * @return
	 */
	@SuppressWarnings("unchecked")
	public static <T> Function<CompletionStage<T>, Future<T>> completionStageConverter() {
		return (Function<CompletionStage<T>, Future<T>>) completionStageConverter;
	}

	/** 
	 * Vert.x Future的转换器
	 * @param <T>
	 * @return
	 */
	@SuppressWarnings("unchecked")
	public static <T> Function<Future<T>, Future<T>> vertxFutureConverter() {
		return (Function<Future<T>, Future<T>>) vertxFutureConverter;
	}

}