package cn.game.util.log;

import java.nio.charset.StandardCharsets;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.DefaultConfiguration;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.layout.template.json.JsonTemplateLayout;
import org.apache.logging.log4j.message.SimpleMessage;
import org.apache.logging.log4j.util.SortedArrayStringMap;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 验证 {@link LogContext} 嵌套作用域恢复与 Log4j2 JSONL 模板渲染契约。
 */
public class LogContextAndJsonLayoutTest {

	@Test
	public void testScopeNestingAndCleanup() {
		Assertions.assertNull(LogContext.currentTraceId());
		String outerTrace = LogContext.newTraceId();
		Assertions.assertEquals(16, outerTrace.length());

		try (LogContext.Scope outer = LogContext.push("1001", "acc_1", "s1", outerTrace, "0x01000001", "PlayerLoginRequest")) {
			Assertions.assertEquals("1001", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_1", LogContext.currentAccountId());
			Assertions.assertEquals("s1", LogContext.currentServerId());
			Assertions.assertEquals(outerTrace, LogContext.currentTraceId());

			try (LogContext.Scope inner = LogContext.pushPlayer(2002L)) {
				Assertions.assertEquals("2002", LogContext.currentPlayerId());
				Assertions.assertEquals(outerTrace, LogContext.currentTraceId());
			}

			Assertions.assertEquals("1001", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_1", LogContext.currentAccountId());
		}

		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());
		Assertions.assertNull(LogContext.currentTraceId());
	}

	@Test
	public void testJsonTemplateLayoutOutputsFlatJson() throws Exception {
		System.setProperty("LOG_ENV", "test");
		System.setProperty("LOG_SERVICE", "gameserver");
		System.setProperty("LOG_NODE_ID", "game_test");

		JsonTemplateLayout layout = JsonTemplateLayout.newBuilder()
				.setConfiguration(new DefaultConfiguration())
				.setCharset(StandardCharsets.UTF_8)
				.setEventTemplateUri("classpath:log4j2-json-template.json")
				.build();

		SortedArrayStringMap contextData = new SortedArrayStringMap();
		contextData.putValue(LogContext.KEY_PLAYER_ID, "10086");
		contextData.putValue(LogContext.KEY_ACCOUNT_ID, "acc_9527");
		contextData.putValue(LogContext.KEY_SERVER_ID, "s1001");
		contextData.putValue(LogContext.KEY_TRACE_ID, "0123456789abcdef");
		contextData.putValue(LogContext.KEY_MSG_ID, "0x01000005");
		contextData.putValue(LogContext.KEY_MSG_NAME, "PlayerHeartbeatRequest");

		LogEvent event = Log4jLogEvent.newBuilder()
				.setLoggerName("cn.game.games.net.game.handler.PlayerHandler")
				.setLevel(Level.ERROR)
				.setMessage(new SimpleMessage("heartbeat failed"))
				.setThrown(new IllegalStateException("boom"))
				.setContextData(contextData)
				.setTimeMillis(1734680000000L)
				.build();

		String jsonLine = layout.toSerializable(event).trim();
		ObjectMapper mapper = new ObjectMapper();
		JsonNode node = mapper.readTree(jsonLine);

		Assertions.assertEquals("test", node.get("env").asText());
		Assertions.assertEquals("gameserver", node.get("service").asText());
		Assertions.assertEquals("game_test", node.get("node_id").asText());
		Assertions.assertEquals("s1001", node.get("server_id").asText());
		Assertions.assertEquals("ERROR", node.get("level").asText());
		Assertions.assertEquals("10086", node.get("player_id").asText());
		Assertions.assertEquals("acc_9527", node.get("account_id").asText());
		Assertions.assertEquals("0123456789abcdef", node.get("trace_id").asText());
		Assertions.assertEquals("0x01000005", node.get("msg_id").asText());
		Assertions.assertEquals("PlayerHeartbeatRequest", node.get("msg_name").asText());
		Assertions.assertEquals("app", node.get("log_type").asText());
		Assertions.assertEquals("java.lang.IllegalStateException", node.get("err_class").asText());
		Assertions.assertEquals("heartbeat failed", node.get("msg").asText());
		Assertions.assertTrue(node.get("stack").asText().contains("IllegalStateException: boom"));
		Assertions.assertTrue(node.get("stack").asText().contains("at cn.game.util.log.LogContextAndJsonLayoutTest"),
				"stack 必须保留完整栈帧而不是在首行换行处被截断");
	}
}
