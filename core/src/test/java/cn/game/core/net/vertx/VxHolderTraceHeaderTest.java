package cn.game.core.net.vertx;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import cn.game.util.log.LogContext;
import io.vertx.core.eventbus.DeliveryOptions;

/**
 * 验证 {@link VxHolder#withTraceHeaders(DeliveryOptions)} 正确注入追踪头且不污染共享静态选项。
 */
public class VxHolderTraceHeaderTest {

	@Test
	public void testWithTraceHeadersDoesNotMutateSharedOptions() {
		DeliveryOptions base = VxHolder.universalOptions;
		Assertions.assertNull(base.getHeaders());

		try (LogContext.Scope scope = LogContext.push("10086", "acc_1", "s1", "abcd1234abcd1234", "0x01000001", "TestMsg")) {
			DeliveryOptions enriched = VxHolder.withTraceHeaders(base);
			Assertions.assertNotSame(base, enriched);
			Assertions.assertEquals("abcd1234abcd1234", enriched.getHeaders().get(LogContext.HDR_TRACE_ID));
			Assertions.assertEquals("10086", enriched.getHeaders().get(LogContext.HDR_PLAYER_ID));
			Assertions.assertEquals("acc_1", enriched.getHeaders().get(LogContext.HDR_ACCOUNT_ID));
			Assertions.assertEquals("s1", enriched.getHeaders().get(LogContext.HDR_SERVER_ID));
		}

		Assertions.assertNull(base.getHeaders());
	}

	@Test
	public void testExecuteBlockingWithTimeoutPropagatesLogContext() throws Exception {
		io.vertx.core.Vertx prevVertx = VxHolder.vertx;
		io.vertx.core.Vertx tempVertx = io.vertx.core.Vertx.vertx();
		VxHolder.vertx = tempVertx;
		try {
			String result;
			try (LogContext.Scope scope = LogContext.push("20001", "acc_db", "s2", "trace_db_0001", "0x02000001", "DbOp")) {
				result = VxHolder.executeBlockingWithTimeout(() -> String.join("|",
						String.valueOf(LogContext.currentTraceId()),
						String.valueOf(LogContext.currentPlayerId()),
						String.valueOf(LogContext.currentAccountId()),
						String.valueOf(LogContext.currentServerId())))
						.toCompletionStage()
						.toCompletableFuture()
						.get(5, java.util.concurrent.TimeUnit.SECONDS);
			}
			Assertions.assertEquals("trace_db_0001|20001|acc_db|s2", result);
			Assertions.assertNull(LogContext.currentTraceId());
			Assertions.assertNull(LogContext.currentPlayerId());
		} finally {
			VxHolder.vertx = prevVertx;
			tempVertx.close().toCompletionStage().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
		}
	}
}
