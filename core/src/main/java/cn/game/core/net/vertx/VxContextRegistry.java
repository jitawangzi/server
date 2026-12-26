package cn.game.core.net.vertx;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.util.AsyncUtils;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;

/**
 * 对象ID → EventLoop Context 的映射管理器
 */
public class VxContextRegistry {

	private static final Logger log = LoggerFactory.getLogger(VxContextRegistry.class);

	private static final VxContextRegistry INSTANCE = new VxContextRegistry();

	public static VxContextRegistry getInstance() {
		return INSTANCE;
	}

	// 存放所有已分配的 event loop Context
	private volatile Context[] contexts;
	// eventLoop数量
	private volatile int contextCount;

	private VxContextRegistry() {
	}

	/**
	 * 初始化 registry，用于保存 contexts
	 * @param capacity 需要多少个context(与部署的Verticle数量一致)
	 */
	public synchronized void init(int capacity) {
		// 如果已经初始化，直接返回
		if (contexts != null && contexts.length == capacity) {
			return;
		}
		contexts = new Context[capacity];
		contextCount = capacity;
	}

	/**
	 * 注册某个 context 到指定 index 上
	 * @param index  对应的数组下标
	 * @param context 该Verticle的event loop context
	 */
	public void registerContext(int index, Context context) {
		Context[] arr = this.contexts;
		if (arr == null) {
			throw new IllegalStateException("VxContextRegistry not initialized before registerContext");
		}
		if (context == null) {
			throw new IllegalArgumentException("context must not be null");
		}
		if (index < 0 || index >= arr.length) {
			throw new IndexOutOfBoundsException("Context index out of range: " + index + ", capacity=" + arr.length);
		}
		arr[index] = context;
		log.debug("Registered context for index={}, thread={}", index, Thread.currentThread().getName());
	}

	/**
	 * 获取已注册 EventLoop Context 数组的只读快照（未初始化时返回 {@code null}）。
	 */
	public Context[] getContextsSnapshot() {
		Context[] snapshot = this.contexts;
		return snapshot != null ? snapshot.clone() : null;
	}

	/**
	 * 根据对象id，获取它应该对应的 context
	 */
	public Context getContext(long objectId) {
		Context[] arr = this.contexts;
		if (objectId == 0 || arr == null || arr.length == 0) {
			return null;
		}
		int index = Math.floorMod(objectId, arr.length);
		return arr[index];
	}

	/**
	 * 将任务投递到 (objectId) 对应 context
	 */
	public void submitTask(long objectId, Runnable task) {
		// 当 objectId == 0 时，直接在“当前线程”执行。
		// 需要注意， 如果是服务器之间的消息通讯产生的任务，可能导致分配到一个context中。
		if (objectId == 0) {
			try {
				task.run();
			} catch (Throwable e) {
				log.error("Context task failed for objectId=0: {}\n{}",
						cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
						cn.game.util.log.LogContext.formatMaskedThrowable(e));
			}
			return;
		}
		// 否则，正常走 (id % n) → Context 逻辑
		Context ctx = getContext(objectId);
		if (ctx == null) {
			log.warn("No context found for objectId={}, skipping task", objectId);
			return;
		}
		// 异步投递到对应的 event loop 上并透传 MDC 快照
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		ctx.runOnContext(v -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				task.run();
			} catch (Throwable e) {
				log.error("Context task failed for objectId={}: {}\n{}", objectId,
						cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
						cn.game.util.log.LogContext.formatMaskedThrowable(e));
			}
		});
	}

	/** 
	 * 将任务投递到 (objectId) 对应 context，执行supplier逻辑并返回结果
	 * @param <T>
	 * @param objectId
	 * @param supplier
	 * @return
	 */
	public <T> Future<T> submitTaskWithResult(long objectId, Callable<T> supplier) {
		return submitTaskWithResult(objectId, supplier, null);
	}

	/** 
	 * 将任务投递到 (objectId) 对应 context，执行supplier逻辑并返回结果
	 * @param <T>
	 * @param objectId
	 * @param supplier
	 * @return
	 */
	public <T, R> Future<T> submitTaskWithResult(long objectId, Callable<R> supplier, Function<R, Future<T>> mapper) {
		// 当 objectId == 0 时，直接在“当前线程”执行。
		Context ctx = null;
		if (objectId == 0) {
			ctx = VxHolder.vertx != null ? VxHolder.vertx.getOrCreateContext() : null;
		} else {
			ctx = getContext(objectId);
		}
		if (ctx == null) {
			log.warn("No context found for objectId={}, skipping task", objectId);
			return Future.failedFuture("No context found for objectId=" + objectId);
		}
		return AsyncUtils.runOnContext(ctx, supplier, mapper);
	}

	/**
	 * 将任务投递到 (objectId) 对应 context
	 */
	public void submitTask(long objectId, Handler<Void> action) {
		submitTask(objectId, () -> action.handle(null));
	}

	/** 
	 * 关闭（默认最长等待 10 秒）。
	 */
	public void shutdown() {
		waitAllTaskFinish(10L);
	}

	/**
	 * 在指定时间预算内关闭并等待 EventLoop 任务排空，配合停机共享 deadline 使用。
	 *
	 * @param timeoutSeconds 最大等待秒数
	 */
	public void shutdown(long timeoutSeconds) {
		waitAllTaskFinish(timeoutSeconds);
	}

	/** 
	 * 等待eventloop线程中的所有任务完成
	 */
	public void waitAllTaskFinish() {
		waitAllTaskFinish(10L);
	}

	/**
	 * 带超时等待 eventloop 线程中的所有任务完成
	 */
	public void waitAllTaskFinish(long timeoutSeconds) {
		final Context[] snapshot = this.contexts;
		if (snapshot == null || snapshot.length == 0 || timeoutSeconds <= 0L) {
			return;
		}
		long startNs = System.nanoTime();

		CountDownLatch latch = new CountDownLatch(snapshot.length);

		for (Context ctx : snapshot) {
			if (ctx != null) {
				try {
					ctx.runOnContext(v -> {
						latch.countDown();
					});
				} catch (Throwable e) {
					log.warn("Failed to submit drain barrier to eventloop context: {}",
							cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()));
					latch.countDown();
				}
			} else {
				latch.countDown();
			}
		}
		try {
			latch.await(timeoutSeconds, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.error("Interrupted while waiting for tasks to finish", e);
		}
		log.info("All tasks finished, remaining contexts: {} use time: {} ms", latch.getCount(),
				TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
	}
}

