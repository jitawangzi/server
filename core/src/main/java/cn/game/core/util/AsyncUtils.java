package cn.game.core.util;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.dst.AsyncSimulationHook;
import cn.game.core.dst.AsyncSimulationHooks;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.vertx.VxHolder;
import cn.game.util.ai.annotation.AiExport;
import cn.game.util.perf.PerfTelemetry;
import org.redisson.api.RFuture;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.impl.VertxThread;

/**    
 * 异步相关工具类
 * 
 * 2025年1月20日 15:40:19
 * @author SYQ
 */
public class AsyncUtils {
	private static final Logger logger = LoggerFactory.getLogger(AsyncUtils.class);
	
    // 阻塞操作的警告阈值（毫秒）
    private static final long WARN_THRESHOLD_MS = 50;
    private static final long ERROR_THRESHOLD_MS = 200;
    
    // 是否允许在 EventLoop 上执行短暂阻塞
    private static boolean allowEventLoopBlocking = false;
    
	public static boolean isEventLoopThread() {
		Thread currentThread = Thread.currentThread();
		return currentThread instanceof VertxThread && ((VertxThread) currentThread).isWorker() == false; 
	}
	/** 
	 * 检查当前线程是不是eventLoop线程, 如果是则抛出异常
	 */
	public static void checkEventLoop() {
		if (isEventLoopThread()) {
			throw new IllegalStateException(
					"Blocking operation cannot be executed on EventLoop thread. " + "Current thread: " + Thread.currentThread().getName());
		}
	}

	/** 
	 * 检查当前线程是不是Vertx线程, 如果不是则抛出异常
	 */
	public static void checkVertxThread() {
		Thread currentThread = Thread.currentThread();
		if (currentThread instanceof VertxThread == false) {
			throw new IllegalStateException("this operation must be in vertx thread. " + " Current thread: " + currentThread.getName());
		}
	}

	public static boolean isVertxThread() {
		return Thread.currentThread() instanceof VertxThread;
	}
	
	/** 
	 * 包裹可能出现异常的同步代码，避免同步代码异常没有返回Future 
	 * @param <T>
	 * @param supplier
	 * @return
	 */
	public static <T> Future<T> fromSync(Supplier<Future<T>> supplier) {
	    try {
	        return supplier.get();
	    } catch (Throwable t) {
	        return Future.failedFuture(t);
	    }
	}

	/** 
	 * 同步等待Vertx 的Future完成,谨慎使用
	 * 注意不要在vert.x的EventLoop线程中阻塞等待结果，会让线程无法处理其他事件， 
	 * 也包括本Future可能的事件。出现“卡死”现象
	 * @param <T>
	 * @param future
	 * @param timeout
	 * @param unit
	 * @return 结果
	 * @throws 原始异常
	 */
	@AiExport
	public static <T> T awaitWithException(Future<T> future, long timeout, TimeUnit unit)
			throws InterruptedException, TimeoutException, ExecutionException {
		checkEventLoop();
		try {
			AsyncSimulationHook dst = AsyncSimulationHooks.current();
			if (dst != null) {
				return dst.awaitWithException(future, timeout, unit);
			}
			if (Thread.currentThread().isVirtual() || !isVertxThread()) {
				return future.await(timeout, unit);
			}
			return future.toCompletionStage().toCompletableFuture().get(timeout, unit);
		} catch (ExecutionException e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步 awaitWithException 透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
			logger.warn("异步 awaitWithException 执行失败，原样抛出", e);
			throw e;
		} catch (RuntimeException e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步 awaitWithException 运行时异常透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
			logger.warn("异步 awaitWithException 抛出运行时异常，原样抛出", e);
			throw e;
		}
	}

	/** 
	 *  {@link #awaitWithException(Future, long, TimeUnit)} 简化异常处理
	 * @param <T>
	 * @param future
	 * @param timeout
	 * @param unit
	 * @return
	 * @throws RuntimeException 如果发生异常则抛出运行时异常
	 * 通过getCause()获取具体异常信息
	 */
	@AiExport
	public static <T> T await(Future<T> future, long timeout, TimeUnit unit) {
		try {
			return awaitWithException(future, timeout, unit);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步等待中断链透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
//			由于需要通过getCause()获取具体异常信息，调用方记录具体异常会有点麻烦
			// 所以在这里统一记录一下，以免丢失原始异常信息
			logger.error("Interrupted while waiting for async result", e);
			throw new RuntimeException(e);
		} catch (TimeoutException e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步等待超时链透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
			logger.error("Timeout waiting for async result after {} {}", timeout, unit, e);
			throw new RuntimeException(e);
		} catch (ExecutionException e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步等待执行异常链透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			logger.error("Async execution failed", cause);
			throw new RuntimeException(cause);
		} catch (Exception e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				logger.error("异步等待异常链透传架构不变量违背 code={}", invariant.getInvariantCode(), e);
				throw invariant;
			}
			logger.error("Async operation failed", e);
			throw new RuntimeException(e);
		}
	}

	/** 
	 * 同步等待Vertx 的Future完成，默认超时 30 秒
	 * @param <T>
	 * @param future
	 * @return
	 */
	@AiExport
	public static <T> T await(Future<T> future) {
		return await(future, 30, TimeUnit.SECONDS); // 默认超时 30 秒
	}

	public static <T> T join(Future<T> future) {
		checkEventLoop();
		try {
			AsyncSimulationHook dst = AsyncSimulationHooks.current();
			if (dst != null) {
				return dst.join(future);
			}
			return future.toCompletionStage().toCompletableFuture().join();
		} catch (Throwable t) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				logger.error("异步 join 透传架构不变量违背 code={}", invariant.getInvariantCode(), t);
				throw invariant;
			}
			logger.warn("异步 join 失败，原样抛出", t);
			throw t;
		}
	}

	/**
	* 通用跨服务调用处理器，按顺序调用多个远程接口实例，累积得到结果，适用于数据分布在多个服务器实例中的场景
	* @param interfaces 远程接口实例列表
	* @param callExecutor 远程调用执行函数（需自行处理异常）
	* @param accumulator 结果累积函数
	* @param stoppingCondition 停止条件判断
	* @param initialValue 初始累积值
	* @param <T> 远程接口类型
	* @param <R> 单个调用结果类型
	* @param <A> 累积结果类型
	* @return 包含最终累积结果的Future
	*/
	public static <T, R, A> Future<A> sequentialCollect(List<T> interfaces, Function<T, Future<R>> callExecutor,
			BiFunction<R, A, A> accumulator, Predicate<A> stoppingCondition, A initialValue) {

		return new SequentialCollector<>(interfaces, callExecutor, accumulator, stoppingCondition, initialValue).execute();
	}

	private static class SequentialCollector<T, R, A> {
		private final Iterator<T> interfaceIterator;
		private final Function<T, Future<R>> callExecutor;
		private final BiFunction<R, A, A> accumulator;
		private final Predicate<A> stoppingCondition;
		private A currentAccumulation;

		SequentialCollector(List<T> interfaces, Function<T, Future<R>> callExecutor, BiFunction<R, A, A> accumulator,
				Predicate<A> stoppingCondition, A initialValue) {
			this.interfaceIterator = interfaces.iterator();
			this.callExecutor = callExecutor;
			this.accumulator = accumulator;
			this.stoppingCondition = stoppingCondition;
			this.currentAccumulation = initialValue;
		}

		Future<A> execute() {
			return processNext();
		}

		private Future<A> processNext() {
			// 终止条件：没有更多接口或满足停止条件
			if (!interfaceIterator.hasNext() || stoppingCondition.test(currentAccumulation)) {
				return Future.succeededFuture(currentAccumulation);
			}

			T nextInterface = interfaceIterator.next();
			return callExecutor.apply(nextInterface).compose(this::handleResult).compose(ignored -> processNext());
		}

		private Future<Void> handleResult(R result) {
			currentAccumulation = accumulator.apply(result, currentAccumulation);
			return Future.succeededFuture();
		}
	}

	/**
	 * 在指定context中执行任务，并把任务的结果封装成Future返回。 
	 * 任务的返回值支持同步结果和各种异步结果类型
	 * @param <T> 结果类型
	 * @param <R> 任务返回类型（可以是同步结果或异步结果容器） 
	 * @param context 执行上下文
	 * @param callOnCallerThread 是否在调用者线程执行回调
	 * （true=调用者线程，false=执行线程）
	 * 	注意这个参数只针对调用者线程是vertx的线程才有效。
	 * @param supplier 任务提供者
	 * @param mapper 将任务结果映射到Future<T>的函数，如果为null则直接使用supplier结果作为同步结果
	 * @return 包含结果的Future
	 */
	@SuppressWarnings("unchecked")
	public static <T, R> Future<T> runOnContext(Context context, boolean callOnCallerThread, Callable<R> supplier,
			Function<R, Future<T>> mapper) {
		Promise<T> promise = Promise.promise();
		if (callOnCallerThread && Thread.currentThread() instanceof VertxThread == false) {
			promise.fail("callOnCallerThread 只针对调用者线程是vertx的线程才有效");
			return promise.future();
		}
		// 捕获调用者上下文与日志 MDC 快照
		Context callerContext = Vertx.currentContext();
		final boolean useCallerContext = callOnCallerThread && callerContext != null;
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();

		context.runOnContext(v -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				try {
					R result = supplier.call();
					try {
						if (mapper == null) {
							// 同步结果处理
							if (useCallerContext) {
								callerContext.runOnContext(v2 -> {
									try (cn.game.util.log.LogContext.Scope cbScope = logSnap.attach()) {
										promise.tryComplete((T) result);
									}
								});
							} else {
								promise.tryComplete((T) result);
							}
						} else {
							// 异步结果处理
							Future<T> future = mapper.apply(result);
							if (useCallerContext) {
								future.onComplete(ar -> {
									callerContext.runOnContext(v2 -> {
										try (cn.game.util.log.LogContext.Scope cbScope = logSnap.attach()) {
											if (ar.succeeded())
												promise.tryComplete(ar.result());
											else
												promise.tryFail(ar.cause());
										}
									});
								});
							} else {
								future.onComplete(ar -> {
									try (cn.game.util.log.LogContext.Scope cbScope = logSnap.attach()) {
										if (ar.succeeded())
											promise.tryComplete(ar.result());
										else
											promise.tryFail(ar.cause());
									}
								});
							}
						}
					} catch (ClassCastException e) {
						handleFailure(promise, new RuntimeException("Type conversion error", e), callerContext, useCallerContext, logSnap);
					} catch (Exception e) {
						handleFailure(promise, new RuntimeException("Error processing result", e), callerContext, useCallerContext, logSnap);
					}
				} catch (Exception e) {
					handleFailure(promise, e, callerContext, useCallerContext, logSnap);
				} catch (Error e) {
					handleFailure(promise, e, callerContext, useCallerContext, logSnap);
					throw e;
				}
			}
		});

		return promise.future();
	}

	// 默认回调行为的重载（默认在执行线程回调）
	public static <T, R> Future<T> runOnContext(Context context, Callable<R> supplier, Function<R, Future<T>> mapper) {
		return runOnContext(context, false, supplier, mapper);
	}

	// 辅助方法：统一处理失败情况
	private static <T> void handleFailure(Promise<T> promise, Throwable t, Context callerContext, boolean callOnCallerThread,
			cn.game.util.log.LogContext.Snapshot logSnap) {
		if (callOnCallerThread && callerContext != null) {
			callerContext.runOnContext(v -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					promise.tryFail(t);
				}
			});
		} else {
			promise.tryFail(t);
		}
	}

	/** 
	 * 
	 * 智能类型检测的通用方法
	 * 自动检测返回类型并应用合适的转换器
	 * @param <T>
	 * @param context
	 * @param callOnCallerThread
	 * @param supplier
	 * @return
	 */
	public static <T> Future<T> runOnContextAuto(Context context, boolean callOnCallerThread, Callable<?> supplier) {
		return runOnContext(context, callOnCallerThread, supplier, result -> toVertxFuture(result));
	}

	// 默认回调在执行线程中执行
	public static <T> Future<T> runOnContextAuto(Context context, Callable<?> supplier) {
		return runOnContextAuto(context, false, supplier);
	}

	/** 
	 * 把其他类型的Future，转换为Vertx的Future
	 * @param <T>
	 * @param otherFuture， 也可以是一个普通的结果类型
	 * @return
	 */
	@SuppressWarnings("unchecked")
	public static <T> Future<T> toVertxFuture(Object otherFuture) {
		if (otherFuture instanceof Future) {
			return (Future<T>) otherFuture;
		}
		if (otherFuture instanceof CompletionStage) {
			if (otherFuture instanceof RFuture<?>) {
				PerfTelemetry.observeDirectRedisStageIfUnseen((CompletionStage<?>) otherFuture);
			}
			return (Future<T>) VertxFutureConverter.completionStageConverter().apply((CompletionStage<Object>) otherFuture);
		}
		if (otherFuture instanceof java.util.concurrent.Future) {
			return (Future<T>) VertxFutureConverter.jdkFutureConverter().apply((java.util.concurrent.Future<Object>) otherFuture);
		}
		// 如果是其他类型，默认为是一个普通的结果类型，不是异步类型， 直接返回一个成功的Future
		return Future.succeededFuture((T) otherFuture);
	}

	/** 
	 * 将多个异步的Future转换为Vertx的Future列表
	 * @param <T>
	 * @param futures
	 * @return
	 */
	public static <T> List<Future<T>> toVertxFutures(Object... futures) {
		if (futures == null || futures.length == 0) {
			return List.of();
		}
		List<Future<T>> list = new java.util.ArrayList<>(futures.length);
		for (Object future : futures) {
			list.add(toVertxFuture(future));
		}
		return list;
	}

	/** 
	 * 异步结果适配到{@link io.vertx.core.Future#compose}
	 * @param <T>
	 * @param future1
	 * @param future2
	 * @return
	 */
	public static <T> Future<T> compose(Object future1, Object future2) {
		return toVertxFuture(future1).compose(t -> toVertxFuture(future2));
	}

	public static <T> Future<T> compose(List<?> futures) {
		if (futures == null || futures.isEmpty()) {
			return Future.succeededFuture();
		}
		Future<T> future = toVertxFuture(futures.get(0));
		for (int i = 1; i < futures.size(); i++) {
			future = compose(future, futures.get(i));
		}
		return future;
	}
	
    /**
     * 安全地执行可能阻塞的操作
     * - 如果不在 EventLoop 上，直接执行
     * - 如果在 EventLoop 上，使用 executeBlocking
     */
	@Deprecated
    public static <T> T safeExecute(String operationName, Supplier<T> supplier) {
        Context context = Vertx.currentContext();
        
        // 不在 Vert.x 上下文或不在 EventLoop 上，直接执行
        if (context == null || !context.isEventLoopContext()) {
            return executeWithMonitoring(operationName, supplier, false);
        }
        
        // 在 EventLoop 上，使用 executeBlocking
        if (allowEventLoopBlocking) {
            return executeBlockingOnEventLoop(context, operationName, supplier);
        } else {
            // 严格模式：禁止 EventLoop 阻塞
            throw new IllegalStateException(
                "不允许在 EventLoop 上执行阻塞操作: " + operationName
            );
        }
    }
    
	 /**
     * 在 EventLoop 上安全执行阻塞操作
     */
    private static <T> T executeBlockingOnEventLoop(Context context, String operationName, Supplier<T> supplier) {
        
        // 如果当前不是 EventLoop 线程，直接执行
        if (!isEventLoopThread()) {
//            logger.debug("当前线程不是 EventLoop，直接执行: {}", operationName);
            return executeWithMonitoring(operationName, supplier, true);
        }
        // 如果是 EventLoop 线程，使用独立的线程池执行
        logger.warn("在 EventLoop 线程上执行阻塞操作，切换到专用线程池: {}", operationName);
        cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
        CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
            try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
                return executeWithMonitoring(operationName, supplier, true);
            }
        });
        try {
            return future.get(3000, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            logger.error("执行阻塞操作超时: " + operationName, e);
            throw new RuntimeException("执行阻塞操作超时: " + operationName, e);
        } catch (Exception e) {
            logger.error("执行阻塞操作失败: " + operationName, e);
            throw new RuntimeException("执行阻塞操作失败: " + operationName, e);
        }
    }
    /**
     * 执行并监控
     */
    private static <T> T executeWithMonitoring(String operationName, Supplier<T> supplier, boolean fromEventLoop) {
        long startTime = System.currentTimeMillis();
        String threadName = Thread.currentThread().getName();
        
        try {
            T result = supplier.get();
            long duration = System.currentTimeMillis() - startTime;
            
            // 检查是否超过阈值
            if (duration > ERROR_THRESHOLD_MS) {
                logger.error("阻塞操作耗时过长！operation={}, duration={}ms, thread={}, fromEventLoop={}", 
                    operationName, duration, threadName, fromEventLoop);
            } else if (duration > WARN_THRESHOLD_MS) {
                logger.warn("阻塞操作耗时较长: operation={}, duration={}ms, thread={}, fromEventLoop={}", 
                    operationName, duration, threadName, fromEventLoop);
            }
            return result;
        } catch (Exception e) {
//            long duration = System.currentTimeMillis() - startTime;
            throw new RuntimeException("阻塞操作异常: " + operationName, e);
        }
    }

}