package cn.game.core.net.vertx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.vertx.core.Context;
import io.vertx.core.Vertx;

public class EventLoopHealthChecker {
	private static final Logger LOGGER = LoggerFactory.getLogger(EventLoopHealthChecker.class);

	public static void startChecking(Vertx vertx) {
		// 每秒检查一次各已注册 EventLoop 的响应性（未初始化 VxContextRegistry 时回退单次探测当前 EventLoop）
		vertx.setPeriodic(1000, id -> {
			Context[] contexts = VxContextRegistry.getInstance().getContextsSnapshot();
			boolean dispatched = false;
			if (contexts != null) {
				for (int i = 0; i < contexts.length; i++) {
					Context ctx = contexts[i];
					if (ctx == null) {
						continue;
					}
					dispatched = true;
					final int index = i;
					final long startNs = System.nanoTime();
					ctx.runOnContext(v -> checkDelay(index, startNs));
				}
			}
			if (!dispatched) {
				final long startNs = System.nanoTime();
				vertx.runOnContext(v -> checkDelay(0, startNs));
			}
		});
	}

	private static void checkDelay(int index, long startNs) {
		try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.emptySnapshot().attach()) {
			long delay = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
			if (delay > 100) {
				LOGGER.warn("EventLoop-{} 响应延迟: {}ms", index, delay);
				String currentThreadName = Thread.currentThread().getName();
				Thread.getAllStackTraces().forEach((thread, stack) -> {
					if (thread.getName().equals(currentThreadName) || thread.getName().contains("eventloop-thread-" + index)) {
						for (StackTraceElement element : stack) {
							if (element.getClassName().contains("RpcClient")
									&& element.getMethodName().contains("handleSyncCall")) {
								LOGGER.error("发现 EventLoop 上的同步 RPC 调用！");
							}
						}
					}
				});
			}
		}
	}
}