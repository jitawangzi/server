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
}
