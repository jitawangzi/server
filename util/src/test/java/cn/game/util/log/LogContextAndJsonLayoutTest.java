package cn.game.util.log;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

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

	@Test
	public void testUpdatePlayerAndAccountCleanedOnScopeClose() {
		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());

		// 登录服场景：push 传入 accountId=null，作用域内通过 updateAccount 写入，离开后必须被清除
		try (LogContext.Scope scope = LogContext.push(null, null, "login_test", "trace_login_1", null, "POST /account/register")) {
			Assertions.assertNull(LogContext.currentAccountId());
			LogContext.updateAccount("acc_leak");
			Assertions.assertEquals("acc_leak", LogContext.currentAccountId());
		}
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());
		Assertions.assertNull(LogContext.currentTraceId());
		Assertions.assertNull(LogContext.currentMsgName());

		// 游戏服登录场景：push 传入 playerId=null/accountId=null，作用域内 updatePlayer 后离开必须全部恢复
		try (LogContext.Scope scope = LogContext.push(null, null, "game_test", "trace_game_1", "0x01000001", "PlayerLoginRequest")) {
			LogContext.updatePlayer(8888L, "acc_8888", "s2");
			Assertions.assertEquals("8888", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_8888", LogContext.currentAccountId());
			Assertions.assertEquals("s2", LogContext.currentServerId());
		}
		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());
		Assertions.assertNull(LogContext.currentTraceId());
		Assertions.assertNull(LogContext.currentMsgId());
		Assertions.assertNull(LogContext.currentMsgName());

		// MailboxProcessor 场景：pushPlayer(0L) 与 pushPlayer(1001L) 内 updatePlayer 后离开也必须清理
		try (LogContext.Scope scope = LogContext.pushPlayer(0L)) {
			LogContext.updatePlayer(1001L, "acc_x", "s_x");
			Assertions.assertEquals("1001", LogContext.currentPlayerId());
		}
		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());

		try (LogContext.Scope scope = LogContext.pushPlayer(1001L)) {
			LogContext.updatePlayer(1001L, "acc_y", "s_y");
			Assertions.assertEquals("acc_y", LogContext.currentAccountId());
		}
		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
		Assertions.assertNull(LogContext.currentServerId());
	}

	@Test
	public void testSnapshotCaptureAndAsyncWrap() throws Exception {
		LogContext.Snapshot snap;
		try (LogContext.Scope scope = LogContext.push("9527", "acc_9527", "s9", "0123456789abcdef", "0x01000002", "POST /login")) {
			snap = LogContext.capture();
		}
		Assertions.assertNull(LogContext.currentTraceId());

		// 在已有其他上下文的线程中执行 wrap 任务，执行期间为快照值，结束后精确恢复原线程上下文
		try (LogContext.Scope other = LogContext.push("1111", "acc_other", "s1", "fedcba9876543210", "0x02000001", "OtherMsg")) {
			snap.wrap(() -> {
				Assertions.assertEquals("9527", LogContext.currentPlayerId());
				Assertions.assertEquals("acc_9527", LogContext.currentAccountId());
				Assertions.assertEquals("s9", LogContext.currentServerId());
				Assertions.assertEquals("0123456789abcdef", LogContext.currentTraceId());
				Assertions.assertEquals("0x01000002", LogContext.currentMsgId());
				Assertions.assertEquals("POST /login", LogContext.currentMsgName());
			}).run();
			Assertions.assertEquals("1111", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_other", LogContext.currentAccountId());
			Assertions.assertEquals("s1", LogContext.currentServerId());
			Assertions.assertEquals("fedcba9876543210", LogContext.currentTraceId());
			Assertions.assertEquals("0x02000001", LogContext.currentMsgId());
			Assertions.assertEquals("OtherMsg", LogContext.currentMsgName());
		}

		// 验证 wrapConsumer / wrapBiConsumer / wrapCallable 跨线程透传
		AtomicReference<String> captured = new AtomicReference<>();
		Thread t = new Thread(() -> {
			snap.wrapConsumer(v -> captured.set(LogContext.currentTraceId() + "|" + LogContext.currentAccountId() + "|" + v)).accept("ok");
			Assertions.assertNull(LogContext.currentTraceId());
			Assertions.assertNull(LogContext.currentAccountId());
		});
		t.start();
		t.join();
		Assertions.assertEquals("0123456789abcdef|acc_9527|ok", captured.get());

		String callResult = snap.wrapCallable(() -> LogContext.currentMsgName() + ":" + LogContext.currentPlayerId()).call();
		Assertions.assertEquals("POST /login:9527", callResult);
		Assertions.assertNull(LogContext.currentTraceId());

		AtomicReference<String> biCaptured = new AtomicReference<>();
		snap.wrapBiConsumer((a, b) -> biCaptured.set(LogContext.currentServerId() + ":" + a + ":" + b)).accept("x", "y");
		Assertions.assertEquals("s9:x:y", biCaptured.get());
		Assertions.assertNull(LogContext.currentServerId());

		String fnResult = snap.wrapFunction((String in) -> in + "|" + LogContext.currentTraceId() + "|" + LogContext.currentPlayerId()).apply("go");
		Assertions.assertEquals("go|0123456789abcdef|9527", fnResult);
		Assertions.assertNull(LogContext.currentTraceId());
	}

	@Test
	public void testLoggerManagerDefaultServiceMapping() {
		Assertions.assertEquals("gameserver", LoggerManager.resolveDefaultService(cn.game.util.ServerType.Game));
		Assertions.assertEquals("crossserver", LoggerManager.resolveDefaultService(cn.game.util.ServerType.Cross));
		Assertions.assertEquals("loginserver", LoggerManager.resolveDefaultService(cn.game.util.ServerType.Login));
		Assertions.assertEquals("app", LoggerManager.resolveDefaultService(null));
	}

	@Test
	public void testMaskSecretAndBiLogFlag() {
		Assertions.assertNull(LogContext.maskSecret(null));
		Assertions.assertEquals("", LogContext.maskSecret(""));
		Assertions.assertEquals("***", LogContext.maskSecret("12345678"));
		Assertions.assertEquals("12***89", LogContext.maskSecret("123456789"));
		Assertions.assertEquals("ab***no", LogContext.maskSecret("abcdefghijklmno"));
		Assertions.assertEquals("abcd***wxyz", LogContext.maskSecret("abcdef123456wxyz"));

		Assertions.assertFalse(LoggerType.System.isBiLog());
		Assertions.assertFalse(LoggerType.Stdout.isBiLog());
		Assertions.assertFalse(LoggerType.Warn.isBiLog());
		Assertions.assertFalse(LoggerType.Error.isBiLog());
		Assertions.assertFalse(LoggerType.Monitor.isBiLog());
		Assertions.assertTrue(LoggerType.login.isBiLog());
		Assertions.assertTrue(LoggerType.recharge.isBiLog());
		Assertions.assertTrue(LoggerType.rank.isBiLog());
	}

	@Test
	public void testNormalizeNonPositiveAndSnapshotAttachForEntity() {
		// 非正数字符串不得写入 player_id；正数与非纯数字标识保留
		try (LogContext.Scope scope = LogContext.push("0", null, null, null, null, null)) {
			Assertions.assertNull(LogContext.currentPlayerId());
		}
		try (LogContext.Scope scope = LogContext.push("-1", null, null, null, null, null)) {
			Assertions.assertNull(LogContext.currentPlayerId());
		}
		try (LogContext.Scope scope = LogContext.push("-99", null, null, null, null, null)) {
			Assertions.assertNull(LogContext.currentPlayerId());
		}
		try (LogContext.Scope scope = LogContext.push("00", null, null, null, null, null)) {
			Assertions.assertNull(LogContext.currentPlayerId());
		}
		try (LogContext.Scope scope = LogContext.push("10086", null, null, null, null, null)) {
			Assertions.assertEquals("10086", LogContext.currentPlayerId());
		}
		try (LogContext.Scope scope = LogContext.push("npc_alpha", null, null, null, null, null)) {
			Assertions.assertEquals("npc_alpha", LogContext.currentPlayerId());
		}

		// Snapshot.isEmpty() 与 attachForEntity 防串号语义
		Assertions.assertTrue(LogContext.capture().isEmpty());
		LogContext.Snapshot snap;
		try (LogContext.Scope scope = LogContext.push("1001", "acc_1001", "s1", "tr_1001", "0x01", "MsgA")) {
			snap = LogContext.capture();
		}
		Assertions.assertFalse(snap.isEmpty());

		// 同玩家保留 account_id 与 trace_id
		try (LogContext.Scope attached = snap.attachForEntity(1001L)) {
			Assertions.assertEquals("1001", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_1001", LogContext.currentAccountId());
			Assertions.assertEquals("tr_1001", LogContext.currentTraceId());
			Assertions.assertEquals("s1", LogContext.currentServerId());
			Assertions.assertEquals("MsgA", LogContext.currentMsgName());
		}
		Assertions.assertNull(LogContext.currentTraceId());

		// 跨玩家投递时更新 player_id 并清除源玩家 account_id 防止串号
		try (LogContext.Scope attached = snap.attachForEntity(2002L)) {
			Assertions.assertEquals("2002", LogContext.currentPlayerId());
			Assertions.assertNull(LogContext.currentAccountId());
			Assertions.assertEquals("tr_1001", LogContext.currentTraceId());
			Assertions.assertEquals("s1", LogContext.currentServerId());
		}
		Assertions.assertNull(LogContext.currentPlayerId());

		// 调用方无 player_id 时，attachForEntity 写入目标实体 ID 且保留 account_id
		LogContext.Snapshot noPlayerSnap;
		try (LogContext.Scope scope = LogContext.push(null, "acc_login", "s2", "tr_login", null, "LoginReq")) {
			noPlayerSnap = LogContext.capture();
		}
		try (LogContext.Scope attached = noPlayerSnap.attachForEntity(3003L)) {
			Assertions.assertEquals("3003", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_login", LogContext.currentAccountId());
			Assertions.assertEquals("tr_login", LogContext.currentTraceId());
		}
		Assertions.assertNull(LogContext.currentPlayerId());
		Assertions.assertNull(LogContext.currentAccountId());
	}

	@Test
	public void testApolloLoaderShouldFlushBiLogs() {
		Assertions.assertTrue(Log4j2ApolloLoader.shouldFlushBiLogs(null));
		Assertions.assertTrue(Log4j2ApolloLoader.shouldFlushBiLogs(""));
		Assertions.assertTrue(Log4j2ApolloLoader.shouldFlushBiLogs("gameserver"));
		Assertions.assertTrue(Log4j2ApolloLoader.shouldFlushBiLogs("app"));
		Assertions.assertFalse(Log4j2ApolloLoader.shouldFlushBiLogs("loginserver"));
		Assertions.assertFalse(Log4j2ApolloLoader.shouldFlushBiLogs("crossserver"));
		Assertions.assertFalse(Log4j2ApolloLoader.shouldFlushBiLogs("centerserver"));
	}

	@Test
	public void testMaskSensitiveTextCoversProtobufJsonEscapedJsonAndKv() throws Exception {
		Assertions.assertNull(LogContext.maskSensitiveText(null));
		Assertions.assertEquals("", LogContext.maskSensitiveText(""));
		String protoDump = "sessionId: \"sid secret 123\"\npassportSessionId: \"ps_999\"\naccessToken: \"at_888\"\nitemId: 42\nuserId: 1001";
		String maskedProto = LogContext.maskSensitiveText(protoDump);
		Assertions.assertEquals("sessionId: \"***\"\npassportSessionId: \"***\"\naccessToken: \"***\"\nitemId: 42\nuserId: 1001", maskedProto);

		Assertions.assertEquals(
				"{\\\"access_token\\\":\\\"***\\\",\\\"openid\\\":\\\"o1\\\"}",
				LogContext.maskSensitiveText("{\\\"access_token\\\":\\\"sec123456\\\",\\\"openid\\\":\\\"o1\\\"}"));
		Assertions.assertEquals(
				"{\"password\": \"***\", \"user\": \"alice\"}",
				LogContext.maskSensitiveText("{\"password\": \"my secret pass\", \"user\": \"alice\"}"));
		Assertions.assertEquals(
				"token=***&other=1 session_id[***]",
				LogContext.maskSensitiveText("token=abc123&other=1 session_id[xyz]"));

		// 单引号、JSON 内部转义引号、URL 编码 %3A/%26、连字符 Header、微信支付/Cookie 字段与裸 signature 豁免
		Assertions.assertEquals(
				"password='***' {'token': '***'}",
				LogContext.maskSensitiveText("password='secret123' {'token': 'abc 123'}"));
		Assertions.assertEquals(
				"{\"password\":\"***\",\"u\":\"a\"}",
				LogContext.maskSensitiveText("{\"password\":\"foo\\\"bar\",\"u\":\"a\"}"));
		Assertions.assertEquals(
				"{\"password\":\"***\"}",
				LogContext.maskSensitiveText("{\"password\":\"\\\"secret\\\"\"}"));
		Assertions.assertEquals(
				"token%3A***%26u%3D1 Authorization%3ABearer%20***%26x=1 X-Api-Key: ***",
				LogContext.maskSensitiveText("token%3Asecret123%26u%3D1 Authorization%3ABearer%20jwt123%26x=1 X-Api-Key: sk-123456"));
		Assertions.assertEquals(
				"pay_sig=\"***\" api_v3_key=\"***\" encodingAesKey=\"***\" Set-Cookie: ***; HttpOnly signature: \"我是菜鸟\"",
				LogContext.maskSensitiveText("pay_sig=\"ps123\" api_v3_key=\"v3k\" encodingAesKey=\"aes1\" Set-Cookie: sid=abc; HttpOnly signature: \"我是菜鸟\""));

		// 第14轮新增：多值 Cookie、裸 JWT、裸 Bearer、URL userinfo、多行 PEM、裸 Redis session、双重转义/双重 URL 编码、方括号 authorization/cookie 与 \] 转义、无误伤校验
		Assertions.assertEquals(
				"Cookie: ***, ip=1.2.3.4",
				LogContext.maskSensitiveText("Cookie: session_id=abc123; sid=xyz789; user=bob, ip=1.2.3.4"));
		Assertions.assertEquals(
				"jwt=***",
				LogContext.maskSensitiveText("jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3OCJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals(
				"Bearer *** and Bearer token expired and Basic authentication failed",
				LogContext.maskSensitiveText("Bearer abcdef1234567890 and Bearer token expired and Basic authentication failed"));
		Assertions.assertEquals(
				"https://admin:***@api.internal/v1/login redis://:***@10.0.0.5:6379/0",
				LogContext.maskSensitiveText("https://admin:hunter2@api.internal/v1/login redis://:supersecretpass@10.0.0.5:6379/0"));
		Assertions.assertEquals(
				"{\"private_key\": \"***\"}",
				LogContext.maskSensitiveText("{\"private_key\": \"-----BEGIN PRIVATE KEY-----\\nMIIEvQIBADAN\\n-----END PRIVATE KEY-----\"}"));
		Assertions.assertEquals(
				"-----BEGIN RSA PRIVATE KEY-----***-----END RSA PRIVATE KEY-----",
				LogContext.maskSensitiveText("-----BEGIN RSA PRIVATE KEY-----\nMIIEvQIBADAN\n-----END RSA PRIVATE KEY-----"));
		Assertions.assertEquals(
				"HGET session:*** player session: closed",
				LogContext.maskSensitiveText("HGET session:abcdef1234567890 player session: closed"));
		Assertions.assertEquals(
				"{\\\\\"token\\\\\":\\\\\"***\\\\\",\\\\\"u\\\\\":\\\\\"a\\\\\"} {\\\"password\\\":\\\"***\\\",\\\"u\\\":\\\"a\\\"}",
				LogContext.maskSensitiveText("{\\\\\"token\\\\\":\\\\\"secret123\\\\\",\\\\\"u\\\\\":\\\\\"a\\\\\"} {\\\"password\\\":\\\"foo\\\\\\\"bar\\\",\\\"u\\\":\\\"a\\\"}"));
		Assertions.assertEquals(
				"token%253D***%2526u%253D1 token%20%3D%20*** %22token%22%3A%22***%22",
				LogContext.maskSensitiveText("token%253Dsecret123%2526u%253D1 token%20%3D%20secret123 %22token%22%3A%22secret123%22"));
		Assertions.assertEquals(
				"authorization[***] token[***] receipt=\"***\" credential=\"***\"",
				LogContext.maskSensitiveText("authorization[Bearer secret123] token[abc\\]def] receipt=\"rcpt1\" credential=\"cred1\""));

		// 第15轮新增：截断 PEM、含 @ 的 URL 密码、带引号/HttpOnly 中断 Cookie、转义单引号、双层 %2522、反斜杠密码、数组下标键、Negotiate 方案与 ReDoS 线性耗时断言
		Assertions.assertEquals(
				"-----BEGIN PRIVATE KEY-----***",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC"));
		Assertions.assertEquals(
				"redis://admin:***@10.0.0.5:6379/0 https://admin:***@host?email=bob@x.com",
				LogContext.maskSensitiveText("redis://admin:p@ssw0rd@10.0.0.5:6379/0 https://admin:pass@host?email=bob@x.com"));
		Assertions.assertEquals(
				"Cookie: ***",
				LogContext.maskSensitiveText("Cookie: a=\"b;c\"; sid=SECRET999"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; HttpOnly; token2=SECRET999"));
		Assertions.assertEquals(
				"\\\\'password\\\\':\\\\'***\\\\' \\'password\\':\\'***\\'",
				LogContext.maskSensitiveText("\\\\'password\\\\':\\\\'MyPass123\\\\' \\'password\\':\\'MyPass456\\'"));
		Assertions.assertEquals(
				"token=***%2522next_field %2522token%2522%253A%2522***%2522",
				LogContext.maskSensitiveText("token=secret%2522next_field %2522token%2522%253A%2522secret123%2522"));
		Assertions.assertEquals(
				"password=*** token%5B0%5D=*** Authorization: Negotiate ***",
				LogContext.maskSensitiveText("password=abc\\def token%5B0%5D=secret123 Authorization: Negotiate YIIsecret123"));

		// 第16轮新增：Set-Cookie Expires HTTP-date、中文紧邻 JWT/Bearer/session、相邻 JWT、转义 JSON 尾反斜杠、PGP 私钥块、config[token]、小写 _lock 与 emptySnapshot 清残留
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc123; Expires=Wed, 21 Oct 2015 07:28:00 GMT; Path=/; tok2=REAL_SECRET"));
		Assertions.assertEquals(
				"Set-Cookie: ***; HttpOnly",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc123; Expires=Wed, 21 Oct 2015 07:28:00 GMT; HttpOnly"));
		Assertions.assertEquals(
				"令牌Bearer *** 用户***,*** 日志passport_session_*** 会话session:***",
				LogContext.maskSensitiveText("令牌Bearer abcdef1234567890 用户eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3OCJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c,eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiI4NzY1NDMyMSJ9.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5- 日志passport_session_12345678 会话session:abcdef1234"));
		Assertions.assertEquals(
				"{\\\"password\\\":\\\"***\\\",\\\"token\\\":\\\"***\\\"} {\\'password\\':\\'***\\',\\'token\\':\\'***\\'}",
				LogContext.maskSensitiveText("{\\\"password\\\":\\\"foo\\\\\\\\\\\",\\\"token\\\":\\\"SECRET_TOK\\\"} {\\'password\\':\\'foo\\\\\\\\\\',\\'token\\':\\'SECRET_TOK\\'}"));
		Assertions.assertEquals(
				"config[token]=***&ok=1 config%5Btoken%5D=***&ok=1 config[\"token\"]=\"***\" -----BEGIN PGP PRIVATE KEY BLOCK-----***-----END PGP PRIVATE KEY BLOCK-----",
				LogContext.maskSensitiveText("config[token]=mysecret123&ok=1 config%5Btoken%5D=mysecret123&ok=1 config[\"token\"]=\"mysecret123\" -----BEGIN PGP PRIVATE KEY BLOCK-----\nlQOYBG...\n-----END PGP PRIVATE KEY BLOCK-----"));
		// R17：数字时区 Expires、多重转义值内 \\ 与 \"、AWS4/WECHATPAY2 授权头、secret_access_key/mch_key、Cookie 空格等号、NBSP 与 100 字符用户名
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=topsecret123; Expires=Wed, 21 Oct 2026 07:28:00 +0000; HttpOnly; token2=leak456"));
		Assertions.assertEquals(
				"\\\\\"token\\\\\":\\\\\"***\\\\\",\\\\\"other\\\\\":\\\\\"ok\\\\\" \\\\\"token\\\\\":\\\\\"***\\\\\" \\\\'token\\\\':\\\\'***\\\\',\\\\'other\\\\':\\\\'ok\\\\'",
				LogContext.maskSensitiveText("\\\\\"token\\\\\":\\\\\"part1\\\\\\\\part2\\\\\",\\\\\"other\\\\\":\\\\\"ok\\\\\" \\\\\"token\\\\\":\\\\\"part1\\\\\\\"part2\\\\\" \\\\'token\\\\':\\\\'part1\\\\\\\\part2\\\\',\\\\'other\\\\':\\\\'ok\\\\'"));
		Assertions.assertEquals(
				"Authorization: AWS4-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA1234567890/20261222/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abcdef123456"));
		Assertions.assertEquals(
				"Authorization: WECHATPAY2-SHA256-RSA2048 ***; ok=1",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\"123456\",nonce_str=\"abc\",signature=\"sigsecret999\"; ok=1"));
		Assertions.assertEquals(
				"signature=normal_non_auth_sig",
				LogContext.maskSensitiveText("signature=normal_non_auth_sig"));
		Assertions.assertEquals(
				"{\"secret_access_key\":\"***\",\"mch_key\":\"***\",\"partner_key\":\"***\"}",
				LogContext.maskSensitiveText("{\"secret_access_key\":\"AWSSECRET123456\",\"mch_key\":\"WeChatMchKey123456\",\"partner_key\":\"PKEY999\"}"));
		Assertions.assertEquals(
				"Cookie: ***",
				LogContext.maskSensitiveText("Cookie: sid = secretSid999; foo = bar"));
		Assertions.assertEquals(
				"token=***",
				LogContext.maskSensitiveText("token=abc\u00a0tail"));
		String longUser = "u".repeat(100);
		Assertions.assertEquals(
				"https://" + longUser + ":***@example.com/v1",
				LogContext.maskSensitiveText("https://" + longUser + ":mysecret@example.com/v1"));
		// R18：AWS4 SignedHeaders 多头、引号下标、%2527、Authorization 空格等号、Set-Cookie 冒号时区/多布尔属性、三重转义边界
		Assertions.assertEquals(
				"Authorization: AWS4-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA123/20261222/us-east-1/s3/aws4_request, SignedHeaders=content-type;host;x-amz-date, Signature=fe5f80f77d5fa3"));
		Assertions.assertEquals(
				"Authorization: WECHATPAY2-SHA256-RSA2048 ***",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid = \"123456\", signature = \"sigsecret999\""));
		Assertions.assertEquals(
				"token[***]=*** token[***]=\"***\"",
				LogContext.maskSensitiveText("token['mykey']=SECRET999 token[\"mykey\"]=\"SECRET999\""));
		Assertions.assertEquals(
				"%2527token%2527%253D%2527***%2527 %27token%27%3D%27***%27",
				LogContext.maskSensitiveText("%2527token%2527%253D%2527mysecret123%2527 %27token%27%3D%27mysecret456%27"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=topsecret123; Expires=Wed, 21 Oct 2026 07:28:00 +00:00; HttpOnly; token2=leak456"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=s1; HttpOnly; Secure; Partitioned; HttpOnly; sid2=LEAK2"));
		Assertions.assertEquals(
				"Set-Cookie: ***, ip=1.2.3.4, playerId=10086",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Path=/, ip=1.2.3.4, playerId=10086"));
		Assertions.assertEquals(
				"{\\\\\\\"password\\\\\\\":\\\\\\\"***\\\\\\\",\\\\\\\"user\\\\\\\":\\\\\\\"bob\\\\\\\",\\\\\\\"order_id\\\\\\\":999}",
				LogContext.maskSensitiveText("{\\\\\\\"password\\\\\\\":\\\\\\\"secret123\\\\\\\",\\\\\\\"user\\\\\\\":\\\\\\\"bob\\\\\\\",\\\\\\\"order_id\\\\\\\":999}"));
		Assertions.assertEquals(
				"{\\\\\\\'password\\\\\\\':\\\\\\\'***\\\\\\\',\\\\\\\'user\\\\\\\':\\\\\\\'bob\\\\\\\'}",
				LogContext.maskSensitiveText("{\\\\\\\'password\\\\\\\':\\\\\\\'secret123\\\\\\\',\\\\\\\'user\\\\\\\':\\\\\\\'bob\\\\\\\'}"));
		// R19：Authorization Digest、Set-Cookie 空属性/双分号/无空格时区、Bearer URL编码/+、%09/passphrase/小写PEM/JSON斜杠URL/多节点URI/连字符session
		Assertions.assertEquals(
				"Authorization: Digest ***",
				LogContext.maskSensitiveText("Authorization: Digest username=\"alice\", response=\"REAL_DIGEST_HASH\""));
		Assertions.assertEquals("Set-Cookie: ***", LogContext.maskSensitiveText("Set-Cookie: sid=abc; foo=; tok2=SECRET"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: a=1;; sid=REAL_SESSION_SECRET_999"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc123; Expires=Wed, 21 Oct 2026 07:28:00GMT; tok2=SECRET"));
		Assertions.assertEquals(
				"Bearer *** Bearer *** Bearer+***",
				LogContext.maskSensitiveText("Bearer ab%2Bcdefghijkl Bearer abcdefghijkl%2Bmnop Bearer+REAL_BEARER_TOKEN_12345"));
		Assertions.assertEquals("token%09=%09*** passphrase=***", LogContext.maskSensitiveText("token%09=%09SECRET123 passphrase=MY_SECRET"));
		Assertions.assertEquals(
				"-----begin private key-----***-----end private key-----",
				LogContext.maskSensitiveText("-----begin private key-----\nSECRET\n-----end private key-----"));
		Assertions.assertEquals(
				"http:\\/\\/admin:***@example.com\\/api",
				LogContext.maskSensitiveText("http:\\/\\/admin:SECRET@example.com\\/api"));
		Assertions.assertEquals(
				"redis://u:***@h1:6379,redis://u:***@h2:6379",
				LogContext.maskSensitiveText("redis://u:p1@h1:6379,redis://u:p2@h2:6379"));
		Assertions.assertEquals("error passport-session-***", LogContext.maskSensitiveText("error passport-session-abcdef123456"));
		String maskedStack = LogContext.formatMaskedThrowable(new RuntimeException("boom https://api.wx.com/tok?secret=REAL_WX_SECRET_999"));
		Assertions.assertFalse(maskedStack.contains("REAL_WX_SECRET_999"));
		Assertions.assertTrue(maskedStack.contains("secret=***"));

		// R20：Cookie 未知无值属性、百分号编码 URL userinfo（单/双重编码及非 userinfo 豁免）、热路径预筛与 replace 清残留
		Assertions.assertEquals("Set-Cookie: ***", LogContext.maskSensitiveText("Set-Cookie: sid=abc; foo; sid2=REAL_SECRET"));
		Assertions.assertEquals(
				"url=https%3A%2F%2Fadmin%3A***%40db.internal%3A5432%2Fgame",
				LogContext.maskSensitiveText("url=https%3A%2F%2Fadmin%3Asuperpass%40db.internal%3A5432%2Fgame"));
		Assertions.assertEquals(
				"https%253A%252F%252Fadmin%253A***%2540db.internal redis%3A%2F%2F%3A***%4010.0.0.1",
				LogContext.maskSensitiveText("https%253A%252F%252Fadmin%253Ap%252Bss%2540db.internal redis%3A%2F%2F%3Asuperpass%4010.0.0.1"));
		Assertions.assertEquals(
				"https%3A%2F%2Fexample.com%2Ffoo%3Abar%40baz",
				LogContext.maskSensitiveText("https%3A%2F%2Fexample.com%2Ffoo%3Abar%40baz"));
		// R21：单/双层编码 URL 拆分（含 %2540/%2523/%20 用户名及带端口+邮箱非密码 URL 豁免）、二次 JSON 转义 URL、7 反斜杠嵌套引号、Set-Cookie 单位数小时与 10 flag、Authorization 编码分隔符、转义方括号键
		Assertions.assertEquals(
				"https%3A%2F%2Fadmin%3A***%40example.com%2Fpath",
				LogContext.maskSensitiveText("https%3A%2F%2Fadmin%3Ap%2540ss%40example.com%2Fpath"));
		Assertions.assertEquals(
				"https%3A%2F%2Fmy%20user%3A***%40host https%3A%2F%2Fuser%3A***%40host",
				LogContext.maskSensitiveText("https%3A%2F%2Fmy%20user%3As3cr3t%40host https%3A%2F%2Fuser%3Ap%2523ss%252F1%253F2%40host"));
		Assertions.assertEquals(
				"https%3A%2F%2Fexample.com%3A8080%2Fapi%3Femail%3Dbob%40x.com",
				LogContext.maskSensitiveText("https%3A%2F%2Fexample.com%3A8080%2Fapi%3Femail%3Dbob%40x.com"));
		Assertions.assertEquals(
				"http:\\\\/\\\\/admin:***@example.com\\\\/api",
				LogContext.maskSensitiveText("http:\\\\/\\\\/admin:SECRET123@example.com\\\\/api"));
		Assertions.assertEquals(
				"{\\\\\\\"password\\\\\\\":\\\\\\\"***\\\\\\\",\\\\\\\"user\\\\\\\":\\\\\\\"bob\\\\\\\"}",
				LogContext.maskSensitiveText("{\\\\\\\"password\\\\\\\":\\\\\\\"part1\\\\\\\\\\\\\\\"part2\\\\\\\",\\\\\\\"user\\\\\\\":\\\\\\\"bob\\\\\\\"}"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Expires=Wed, 21 Oct 2026 7:28:00 GMT; tok2=REAL_SECRET"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; f1; f2; f3; f4; f5; f6; f7; f8; f9; f10; tok2=REAL_SECRET"));
		Assertions.assertEquals(
				"Authorization: Digest%20***",
				LogContext.maskSensitiveText("Authorization: Digest%20username=\"alice\",%20response=\"DIGEST_SECRET\""));
		Assertions.assertEquals(
				"token[***]=\\\"***\\\"",
				LogContext.maskSensitiveText("token[\\\"mykey\\\"]=\\\"SECRET999\\\""));
		// R22：7/15 反斜杠闭合保留、3 反斜杠内嵌 5 反斜杠引号、Set-Cookie 扩展、Bearer %2B、转义方括号键、PEM 连字符、200 字符用户名
		String bs7 = "\\".repeat(7);
		String bs15 = "\\".repeat(15);
		String bs3 = "\\".repeat(3);
		String bs5 = "\\".repeat(5);
		Assertions.assertEquals(
				"{" + bs7 + "\"password" + bs7 + "\":" + bs7 + "\"***" + bs7 + "\"," + bs7 + "\"userId" + bs7 + "\":12345," + bs7 + "\"status" + bs7 + "\":" + bs7 + "\"ok" + bs7 + "\"}",
				LogContext.maskSensitiveText("{" + bs7 + "\"password" + bs7 + "\":" + bs7 + "\"topsecret" + bs7 + "\"," + bs7 + "\"userId" + bs7 + "\":12345," + bs7 + "\"status" + bs7 + "\":" + bs7 + "\"ok" + bs7 + "\"}"));
		Assertions.assertEquals(
				"{" + bs15 + "\"password" + bs15 + "\":" + bs15 + "\"***" + bs15 + "\"," + bs15 + "\"ok" + bs15 + "\":1}",
				LogContext.maskSensitiveText("{" + bs15 + "\"password" + bs15 + "\":" + bs15 + "\"supersecret" + bs15 + "\"," + bs15 + "\"ok" + bs15 + "\":1}"));
		Assertions.assertEquals(
				"{" + bs7 + "'token" + bs7 + "':" + bs7 + "'***" + bs7 + "'," + bs7 + "'ok" + bs7 + "':1}",
				LogContext.maskSensitiveText("{" + bs7 + "'token" + bs7 + "':" + bs7 + "'topsecret" + bs7 + "'," + bs7 + "'ok" + bs7 + "':1}"));
		Assertions.assertEquals(
				bs3 + "\"token" + bs3 + "\": " + bs3 + "\"***" + bs3 + "\"",
				LogContext.maskSensitiveText(bs3 + "\"token" + bs3 + "\": " + bs3 + "\"abc" + bs5 + "\"defSecret99" + bs3 + "\""));
		Assertions.assertEquals(
				bs3 + "'token" + bs3 + "': " + bs3 + "'***" + bs3 + "'",
				LogContext.maskSensitiveText(bs3 + "'token" + bs3 + "': " + bs3 + "'abc" + bs5 + "'defSecret99" + bs3 + "'"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Expires=Wed,21 Oct 2026 07:28:00 GMT; sid2=REAL_SECRET"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Expires=Wed, 21 Oct 2026 07:28:00 Z; sid2=REAL_SECRET"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=mySidVal123; CustomAttr=foo bar; sid2=secondSecret456"));
		Assertions.assertEquals(
				"Set-Cookie: *** user=alice status=ok",
				LogContext.maskSensitiveText("Set-Cookie: sid=mySidVal123; Path=/ user=alice status=ok"));
		Assertions.assertEquals(
				"Bearer%2B*** Bearer%252B***",
				LogContext.maskSensitiveText("Bearer%2BREAL_TOKEN_12345 Bearer%252BREAL_TOKEN_67890"));
		Assertions.assertEquals(
				"headers\\[token\\]=*** token\\[mykey\\]=***",
				LogContext.maskSensitiveText("headers\\[token\\]=SECRET123 token\\[mykey\\]=SECRET456"));
		Assertions.assertEquals(
				"-----BEGIN ED25519-SK PRIVATE KEY-----***-----END ED25519-SK PRIVATE KEY-----",
				LogContext.maskSensitiveText("-----BEGIN ED25519-SK PRIVATE KEY-----\nSECRET_KEY_DATA\n-----END ED25519-SK PRIVATE KEY-----"));
		String longUser200 = "u".repeat(200);
		Assertions.assertEquals(
				"https://" + longUser200 + ":***@example.com/api",
				LogContext.maskSensitiveText("https://" + longUser200 + ":SECRET_PASS@example.com/api"));
		// Round 23：URL 编码/二次编码结构化 Authorization 头 + 3/7 反斜杠转义 URL userinfo
		Assertions.assertEquals(
				"Authorization%3A%20WECHATPAY2-SHA256-RSA2048%20***&other=1",
				LogContext.maskSensitiveText("Authorization%3A%20WECHATPAY2-SHA256-RSA2048%20mchid%3D%221900%22%2Csignature%3D%22SECRET_SIG%22&other=1"));
		Assertions.assertEquals(
				"Authorization%253A%2520WECHATPAY2-SHA256-RSA2048%2520***",
				LogContext.maskSensitiveText("Authorization%253A%2520WECHATPAY2-SHA256-RSA2048%2520mchid%253D%25221900%2522%252Csignature%253D%2522SECRET_SIG%2522"));
		Assertions.assertEquals(
				"Authorization%3A%20Digest%20***",
				LogContext.maskSensitiveText("Authorization%3A%20Digest%20username%3D%22alice%22%2Cresponse%3D%22SECRETMD5HASH%22"));
		Assertions.assertEquals(
				"Authorization%3A%20AWS4-HMAC-SHA256%20***%26next%3D1",
				LogContext.maskSensitiveText("Authorization%3A%20AWS4-HMAC-SHA256%20Credential%3DAKIA123%2Faws4_request%2CSignedHeaders%3Dcontent-type%3Bhost%2CSignature%3DSECRET_AWS_SIG%26next%3D1"));
		Assertions.assertEquals(
				"https:" + bs3 + "/" + bs3 + "/user:***@example.com/path",
				LogContext.maskSensitiveText("https:" + bs3 + "/" + bs3 + "/user:s3cr3t@example.com/path"));
		Assertions.assertEquals(
				"https:" + bs7 + "/" + bs7 + "/user:***@example.com/path",
				LogContext.maskSensitiveText("https:" + bs7 + "/" + bs7 + "/user:s3cr3t@example.com/path"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("https:" + bs3 + "/" + bs3 + "/user:s3cr3t@example.com/path"));
		// Round 24：结构化 Auth 单层转义双引号与单引号、编码引号 KV 含空格、多段 session: 与 Apple receipt-data
		Assertions.assertEquals(
				"{\"headers\":\"Authorization: WECHATPAY2-SHA256-RSA2048 ***\"}",
				LogContext.maskSensitiveText("{\"headers\":\"Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\\\"1900\\\",serial_no=\\\"ABC\\\",signature=\\\"REAL_SIG_999\\\"\"}"));
		Assertions.assertEquals(
				"Authorization: Digest ***",
				LogContext.maskSensitiveText("Authorization: Digest username=\\\"alice\\\", response=\\\"REAL_DIGEST_999\\\""));
		Assertions.assertEquals(
				"Authorization: WECHATPAY2-SHA256-RSA2048 ***",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid='1900', signature='REAL_SIG_999'"));
		Assertions.assertEquals(
				"token=%22***%22&user=alice",
				LogContext.maskSensitiveText("token=%22my secret val%22&user=alice"));
		Assertions.assertEquals(
				"token=%27***%27&user=alice",
				LogContext.maskSensitiveText("token=%27my secret val%27&user=alice"));
		Assertions.assertEquals(
				"token=%2522***%2522&user=alice",
				LogContext.maskSensitiveText("token=%2522my secret val%2522&user=alice"));
		Assertions.assertEquals(
				"token=%2527***%2527&user=alice",
				LogContext.maskSensitiveText("token=%2527my secret val%2527&user=alice"));
		Assertions.assertEquals(
				"redis key session:*** ok",
				LogContext.maskSensitiveText("redis key session:game:10086:REAL_SESSION_TOKEN ok"));
		Assertions.assertEquals(
				"session: closed by peer",
				LogContext.maskSensitiveText("session: closed by peer"));
		Assertions.assertEquals(
				"receipt-data=*** receipt_data=\"***\"",
				LogContext.maskSensitiveText("receipt-data=MIITXgYJKoZIhvcNAQcCoIIT receipt_data=\"MIIT_BASE64_DATA\""));
		String hugeErrMsg = "err=" + "x".repeat(20000);
		String maskedHugeStack = LogContext.formatMaskedThrowable(new RuntimeException(hugeErrMsg));
		Assertions.assertTrue(maskedHugeStack.endsWith("... (truncated)"));
		Assertions.assertTrue(maskedHugeStack.length() <= 16500);
		// R25：有界堆栈缓冲（超 2MB 异常消息不触发内存/正则尖峰，仍完整脱敏前部密钥并截断）、%09/%2509 空白与混合斜杠 URL userinfo
		String megaErrMsg = "token=SECRET_HEAD_999&pad=" + "a".repeat(2 * 1024 * 1024);
		long megaStart = System.nanoTime();
		String maskedMegaStack = LogContext.formatMaskedThrowable(new RuntimeException(megaErrMsg));
		long megaElapsedMs = (System.nanoTime() - megaStart) / 1_000_000L;
		Assertions.assertTrue(maskedMegaStack.contains("token=***"));
		Assertions.assertFalse(maskedMegaStack.contains("SECRET_HEAD_999"));
		Assertions.assertTrue(maskedMegaStack.endsWith("... (truncated)"));
		Assertions.assertTrue(maskedMegaStack.length() <= 16500);
		Assertions.assertTrue(megaElapsedMs < 500, "Bounded formatMaskedThrowable too slow: " + megaElapsedMs + "ms");
		Assertions.assertEquals(
				"Authorization%3A%20WECHATPAY2-SHA256-RSA2048%09***",
				LogContext.maskSensitiveText("Authorization%3A%20WECHATPAY2-SHA256-RSA2048%09mchid%3D%221900%22%2Csignature%3D%22secret123%22"));
		Assertions.assertEquals(
				"Authorization%3A%20Digest%20***",
				LogContext.maskSensitiveText("Authorization%3A%20Digest%20username%3D%22a%22%2C%09response%3D%22secret123%22"));
		Assertions.assertEquals(
				"Authorization%253A%2520Digest%2520***",
				LogContext.maskSensitiveText("Authorization%253A%2520Digest%2520username%253D%2522a%2522%252C%2509response%253D%2522secret123%2522"));
		Assertions.assertEquals(
				"Authorization: Bearer%09***",
				LogContext.maskSensitiveText("Authorization: Bearer%09topSecretToken1234"));
		Assertions.assertEquals(
				"Bearer%09*** Bearer%2509***",
				LogContext.maskSensitiveText("Bearer%09abcdef123456 Bearer%2509abcdef123456"));
		Assertions.assertEquals(
				"http:/\\/user:***@example.com/ http:\\//user:***@example.com/",
				LogContext.maskSensitiveText("http:/\\/user:s3cr3t@example.com/ http:\\//user:s3cr3t@example.com/"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http:/\\/user:s3cr3t@example.com/"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http:\\//user:s3cr3t@example.com/"));
		// R26 + R27：[...] 列表与 JSON 数组凭据（含单/多元素、美化多行、%5B/%255B 编码）、正文内含 [ 无引号值、字面 \n/\t 边界、带换行 JWT Payload 与混合编码 URL userinfo
		Assertions.assertEquals(
				"headers={Authorization=[***]}",
				LogContext.maskSensitiveText("headers={Authorization=[Bearer mySecretToken123456]}"));
		Assertions.assertEquals(
				"headers={Authorization=[***]}",
				LogContext.maskSensitiveText("headers={Authorization=[Basic dXNlcjpwYXNzMTIzNDU=]}"));
		Assertions.assertEquals(
				"headers={Authorization=[***]}",
				LogContext.maskSensitiveText("headers={Authorization=[WECHATPAY2-SHA256-RSA2048 mchid=\"1900\",signature=\"SecretSig12345==\"]}"));
		Assertions.assertEquals(
				"{\"Authorization\": [\"***\"]}",
				LogContext.maskSensitiveText("{\"Authorization\": [\"Basic dXNlcjpwYXNzMTIzNDU=\"]}"));
		Assertions.assertEquals(
				"{\"Authorization\": [\"***\"]}",
				LogContext.maskSensitiveText("{\"Authorization\": [\"Basic dXNlcjpwYXNzMTIzNDU=\", \"Basic b3RoZXI6c2VjcmV0OTk=\"]}"));
		Assertions.assertEquals(
				"{\"token\": [\"***\"]}",
				LogContext.maskSensitiveText("{\"token\": [\"secret1\", \"secret2\"]}"));
		Assertions.assertEquals(
				"{\"password\": [\n\"***\"\n]}",
				LogContext.maskSensitiveText("{\"password\": [\n\"secret1\"\n]}"));
		Assertions.assertEquals(
				"{\"Cookie\": [\"***\"]}",
				LogContext.maskSensitiveText("{\"Cookie\": [\"sid=secret123; other=secret456\"]}"));
		Assertions.assertEquals(
				"headers={Cookie=[***]}",
				LogContext.maskSensitiveText("headers={Cookie=[sid=secret123; other=secret456]}"));
		Assertions.assertEquals(
				"headers={Cookie=[***]}",
				LogContext.maskSensitiveText("headers={Cookie=[sid=secret123, other=secret456]}"));
		Assertions.assertEquals(
				"{\"Authorization\": %5B***%5D}",
				LogContext.maskSensitiveText("{\"Authorization\": %5B\"Basic dXNlcjpwYXNzMTIzNDU=\"%5D}"));
		Assertions.assertEquals(
				"token=%5B***%5D token=%255B***%255D token=%5B%5D",
				LogContext.maskSensitiveText("token=%5B%22secret1%22%2C%22secret2%22%5D token=%255B%2522secret1%2522%255D token=%5B%5D"));
		Assertions.assertEquals(
				"{\"Authorization\": []}",
				LogContext.maskSensitiveText("{\"Authorization\": []}"));
		Assertions.assertEquals(
				"token=***",
				LogContext.maskSensitiveText("token=abc[def"));
		Assertions.assertEquals(
				"msg:\\n*** header:\\tBearer ***",
				LogContext.maskSensitiveText("msg:\\neyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.abc123def456 header:\\tBearer abcdef1234567890"));
		Assertions.assertEquals(
				"tok=***",
				LogContext.maskSensitiveText("tok=eyJhbGciOiJIUzI1NiJ9.eyJpZCI6MX0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals(
				"***",
				LogContext.maskSensitiveText("eyJhbGciOiJIUzI1NiJ9.ewogICJzdWIiOiIxMjM0In0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"));
		Assertions.assertEquals(
				"raw *** end",
				LogContext.maskSensitiveText("raw eyJhbGciOiJIUzI1NiJ9%2EeyJzdWIiOiIxMjM0NTY3ODkwIn0%2ESflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c end"));
		Assertions.assertEquals(
				"jwt=***",
				LogContext.maskSensitiveText("jwt=opaque_jwt_token_value_12345"));
		Assertions.assertEquals(
				"http%253A%252F%252Fuser%2B1%253A***%2540host",
				LogContext.maskSensitiveText("http%253A%252F%252Fuser%2B1%253AMySecret99%2540host"));
		Assertions.assertEquals(
				"https://user%3A***%40example.com/path http:%2f%2fuser:***@example.com/path http%3a//user:***@example.com/path",
				LogContext.maskSensitiveText("https://user%3Apass%40example.com/path http:%2f%2fuser:pass@example.com/path http%3a//user:pass@example.com/path"));
		Assertions.assertEquals(
				"https://example.com:8080/api?email=bob@x.com",
				LogContext.maskSensitiveText("https://example.com:8080/api?email=bob@x.com"));
		Assertions.assertFalse(LogContext.mayContainSensitiveData("playerId=10086, host=10.0.0.1:8080, items=[1,2,3]"));
		for (String rawKeyword : LogContext.SECRET_KEY_NAMES.split("\\|")) {
			String sample = rawKeyword
					.replace("[-_]?", "_")
					.replace("(?:n)?", "")
					.replace("(?:set[-_]?)?", "set_");
			Assertions.assertTrue(LogContext.mayContainSensitiveData(sample + "=secret123"),
					"mayContainSensitiveData 漏放行敏感词: " + sample);
		}
		try (LogContext.Scope outer = LogContext.push("1001", "acc_stale", "s1", "tr_stale", "0x01", "StaleMsg")) {
			try (LogContext.Scope replaced = LogContext.replace(null, null, "login_1", "tr_new", null, "GET /health")) {
				Assertions.assertNull(LogContext.currentPlayerId());
				Assertions.assertNull(LogContext.currentAccountId());
				Assertions.assertNull(LogContext.currentMsgId());
				Assertions.assertEquals("login_1", LogContext.currentServerId());
				Assertions.assertEquals("tr_new", LogContext.currentTraceId());
				Assertions.assertEquals("GET /health", LogContext.currentMsgName());
			}
			Assertions.assertEquals("1001", LogContext.currentPlayerId());
			Assertions.assertEquals("acc_stale", LogContext.currentAccountId());
			Assertions.assertEquals("0x01", LogContext.currentMsgId());
			try (LogContext.Scope replacedHdr = LogContext.replaceFromHeaders(null, "2002", null, "game_1", "0x02", "Ping")) {
				Assertions.assertEquals("2002", LogContext.currentPlayerId());
				Assertions.assertNull(LogContext.currentAccountId());
				Assertions.assertNotEquals("tr_stale", LogContext.currentTraceId());
			}
			Assertions.assertEquals("tr_stale", LogContext.currentTraceId());
		}

		// ReDoS 线性耗时保护：4000 个反斜杠、长 Bearer、多编码 Bearer、编码 URL userinfo、重复分号/无值属性 Cookie、长 AWS4 头均须快速返回且无 StackOverflowError
		long redosStart = System.nanoTime();
		LogContext.maskSensitiveText("\\".repeat(4000) + ":x");
		LogContext.maskSensitiveText("{\\\"password\\\":\\\"" + "\\".repeat(4000));
		LogContext.maskSensitiveText("\\\\\"password\\\\\":\\\\\"" + "\\".repeat(4000));
		LogContext.maskSensitiveText("\\\\\\\"password\\\\\\\":\\\\\\\"" + "\\".repeat(4000));
		LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 " + "a=b,".repeat(1000));
		LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 " + "SignedHeaders=a;b,".repeat(100));
		LogContext.maskSensitiveText("Authorization%3A%20WECHATPAY2-SHA256-RSA2048%20mchid%3D%22" + "a".repeat(4000));
		LogContext.maskSensitiveText("Authorization%253A%2520Digest%2520username%253D%2522" + "%20".repeat(2000));
		LogContext.maskSensitiveText("Authorization%3A%20AWS4-HMAC-SHA256%20" + "SignedHeaders%3Da%3Bb%2C".repeat(200));
		LogContext.maskSensitiveText("token=" + "a".repeat(4000));
		LogContext.maskSensitiveText("token=" + "%2B".repeat(4000));
		LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\"" + "a".repeat(4000));
		LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\\\"" + "a".repeat(4000));
		LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid='" + "a".repeat(4000));
		LogContext.maskSensitiveText("token=%22" + "a".repeat(4000));
		LogContext.maskSensitiveText("token=%22" + "%20".repeat(2000));
		LogContext.maskSensitiveText("token=%2522" + "%20".repeat(2000));
		LogContext.maskSensitiveText("Bearer " + "a".repeat(4000));
		LogContext.maskSensitiveText("Bearer " + "%2B".repeat(4000));
		LogContext.maskSensitiveText("https%3A%2F%2Fadmin%3A" + "a".repeat(4000));
		LogContext.maskSensitiveText("https%3A%2F%2Fadmin%3A" + "%2B".repeat(4000));
		LogContext.maskSensitiveText("Set-Cookie: a=1" + ";;;;".repeat(500));
		LogContext.maskSensitiveText("Set-Cookie: a=1" + ";foo".repeat(500));
		LogContext.maskSensitiveText("Set-Cookie: a=1" + "; k=v w".repeat(500));
		LogContext.maskSensitiveText("INFO: " + "a".repeat(4000));
		LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----".repeat(80));
		long redosElapsedMs = (System.nanoTime() - redosStart) / 1_000_000L;
		// 26 条 4000+ 字符对抗样本 × 31 条规则在冷 JIT 下总耗时应保持线性（< 1200ms；任何回溯爆炸均会超过数秒）
		Assertions.assertTrue(redosElapsedMs < 1200, "ReDoS guard failed, elapsed=" + redosElapsedMs + "ms");

		// RedisUtil.maskKey 扩展支持 - 分隔符、大小写不敏感 LOCK 后缀、(?is) 多行、复合前缀优先以及无歧义安全键族（保留裸 ticket/sign）
		Assertions.assertEquals("SECRET_KEY_***", cn.game.util.RedisUtil.maskKey("SECRET_KEY_12345"));
		Assertions.assertEquals("SECRET_KEY_ab***89", cn.game.util.RedisUtil.maskKey("SECRET_KEY_abcdefgh89"));
		Assertions.assertEquals("SECRET_KEY_REFRESH_LOCK", cn.game.util.RedisUtil.maskKey("SECRET_KEY_REFRESH_LOCK"));
		Assertions.assertEquals("SESSION_ID_***", cn.game.util.RedisUtil.maskKey("SESSION_ID_12345"));
		Assertions.assertEquals("SESSION_ID_ab***89", cn.game.util.RedisUtil.maskKey("SESSION_ID_abcdefgh89"));
		Assertions.assertEquals("SESSION_ID_REFRESH_LOCK", cn.game.util.RedisUtil.maskKey("SESSION_ID_REFRESH_LOCK"));
		Assertions.assertEquals("session-ab***89", cn.game.util.RedisUtil.maskKey("session-abcdefgh89"));
		Assertions.assertEquals("api_key:ab***89-LOCK", cn.game.util.RedisUtil.maskKey("api_key:abcdefgh89-LOCK"));
		Assertions.assertEquals("PASSPORT_SESSION_ab***89_lock", cn.game.util.RedisUtil.maskKey("PASSPORT_SESSION_abcdefgh89_lock"));
		Assertions.assertEquals("mch_key_ab***89", cn.game.util.RedisUtil.maskKey("mch_key_abcdefgh89"));
		Assertions.assertEquals("jsapi_ticket:ab***89", cn.game.util.RedisUtil.maskKey("jsapi_ticket:abcdefgh89"));
		Assertions.assertEquals("API_V3_KEY_ab***89", cn.game.util.RedisUtil.maskKey("API_V3_KEY_abcdefgh89"));
		Assertions.assertEquals("JS_CODE_ab***89", cn.game.util.RedisUtil.maskKey("JS_CODE_abcdefgh89"));
		Assertions.assertEquals("PAY_SIGN_ab***89", cn.game.util.RedisUtil.maskKey("PAY_SIGN_abcdefgh89"));
		Assertions.assertEquals("SESSION_ab***oo", cn.game.util.RedisUtil.maskKey("SESSION_abc123\nfoo"));
		Assertions.assertEquals("TICKET_BOSS_1001", cn.game.util.RedisUtil.maskKey("TICKET_BOSS_1001"));
		Assertions.assertEquals("SECRETSCRIPT_1001", cn.game.util.RedisUtil.maskKey("SECRETSCRIPT_1001"));

		// XmlUtils XXE 防护：拒绝包含 DOCTYPE 的恶意 XML，同时 blankDocument + document2String 正常工作
		Assertions.assertThrows(Exception.class, () -> cn.game.util.XmlUtils.loadString(
				"<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root>&xxe;</root>"));
		org.w3c.dom.Document blankDoc = cn.game.util.XmlUtils.blankDocument("ping");
		String blankXml = cn.game.util.XmlUtils.document2String(blankDoc);
		Assertions.assertNotNull(blankXml);
		Assertions.assertTrue(blankXml.contains("<ping/>") || blankXml.contains("<ping></ping>"));

		// emptySnapshot 精确清除工作线程残留 MDC 并在退出时还原
		try (LogContext.Scope outer = LogContext.push("1001", "acc_1", "s1", "tr_outer", "0x01", "OuterReq")) {
			try (LogContext.Scope clean = LogContext.emptySnapshot().attach()) {
				Assertions.assertNull(LogContext.currentPlayerId());
				Assertions.assertNull(LogContext.currentTraceId());
			}
			Assertions.assertEquals("1001", LogContext.currentPlayerId());
			Assertions.assertEquals("tr_outer", LogContext.currentTraceId());
		}

		// LogContext 控制字符清洗与长度上限、maskSecret 去控制符
		Assertions.assertEquals("ab***89", LogContext.maskSecret("ab\r\ncdefgh89"));
		try (LogContext.Scope scope = LogContext.push("1001", "acc\r\n_1", "s1\t", "tr\0_1", "0x01", "A".repeat(300))) {
			Assertions.assertEquals("acc_1", LogContext.currentAccountId());
			Assertions.assertEquals("s1", LogContext.currentServerId());
			Assertions.assertEquals("tr_1", LogContext.currentTraceId());
			Assertions.assertEquals(256, LogContext.currentMsgName().length());
		}

		// RedisUtil.maskKey 保护 PASSPORT_SESSION/SESSION/TOKEN 前缀后缀（含动态 _LOCK 锁键），豁免普通键与静态 *_REFRESH_LOCK
		Assertions.assertEquals("PASSPORT_SESSION_ab***89", cn.game.util.RedisUtil.maskKey("PASSPORT_SESSION_abc_def_6789"));
		Assertions.assertEquals("PASSPORT_SESSION_ab***89_LOCK", cn.game.util.RedisUtil.maskKey("PASSPORT_SESSION_abc_def_6789_LOCK"));
		Assertions.assertEquals("PASSPORT_SESSION_***", cn.game.util.RedisUtil.maskKey("PASSPORT_SESSION_short"));
		Assertions.assertEquals("PLAYER_SERVER_ID_10086", cn.game.util.RedisUtil.maskKey("PLAYER_SERVER_ID_10086"));
		Assertions.assertEquals("IOS_WE_CHAT_ACCESS_TOKEN_REFRESH_LOCK",
				cn.game.util.RedisUtil.maskKey("IOS_WE_CHAT_ACCESS_TOKEN_REFRESH_LOCK"));
		Assertions.assertEquals("[PASSPORT_SESSION_***, PLAYER_SERVER_ID_1]",
				cn.game.util.RedisUtil.maskKeys("PASSPORT_SESSION_1234", "PLAYER_SERVER_ID_1"));
	}

	@Test
	public void testApolloLoaderBuildValidatedConfigurationGuardsBadAndEmptyXml() throws Exception {
		org.apache.logging.log4j.core.LoggerContext isolatedCtx = new org.apache.logging.log4j.core.LoggerContext("apollo-validation-test");
		try {
			// 1. 损坏 XML 必须抛异常拒绝，不覆盖现网上下文
			Assertions.assertThrows(Exception.class, () ->
					Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx, "<Configuration><Appenders>"));

			// 2. 非 Configuration 根节点拒绝返回 null
			Assertions.assertNull(Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx, "<Other/>"));

			// 3. 无 Appender / 无 Loggers / 仅含非法插件的 Configuration 拒绝返回 null
			Assertions.assertNull(Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx, "<Configuration status=\"WARN\"></Configuration>"));
			Assertions.assertNull(Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx,
					"<Configuration status=\"WARN\"><Appenders></Appenders><Loggers><Root level=\"INFO\"/></Loggers></Configuration>"));
			Assertions.assertNull(Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx,
					"<Configuration status=\"WARN\"><Appenders><NonExistentAppender name=\"Bad\"/></Appenders><Loggers><Root level=\"INFO\"/></Loggers></Configuration>"));

			// 4. 合法且含 Appender 的 XML 可预初始化并正常启动到 LoggerContext
			String validXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
					+ "<Configuration status=\"WARN\">"
					+ "<Appenders><Console name=\"TestOut\" target=\"SYSTEM_OUT\"><PatternLayout pattern=\"%m%n\"/></Console></Appenders>"
					+ "<Loggers><Root level=\"INFO\"><AppenderRef ref=\"TestOut\"/></Root></Loggers>"
					+ "</Configuration>";
			org.apache.logging.log4j.core.config.Configuration validCfg =
					Log4j2ApolloLoader.buildValidatedConfiguration(isolatedCtx, validXml);
			Assertions.assertNotNull(validCfg);
			Assertions.assertTrue(validCfg.getAppenders().containsKey("TestOut"));
			isolatedCtx.start(validCfg);
			Assertions.assertSame(validCfg, isolatedCtx.getConfiguration());
			Assertions.assertTrue(validCfg.isStarted());
		} finally {
			isolatedCtx.stop();
		}
	}

	@Test
	public void testRound28RedactionAndBoundedThrowable() {
		// 1. 预过滤覆盖 %3a%2f 混合编码 URL 凭据
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http%3a%2f%2fuser%3as3cr3t@example.com/path"));
		Assertions.assertEquals(
				"http%3a%2f%2fuser%3a***@example.com/path",
				LogContext.maskSensitiveText("http%3a%2f%2fuser%3as3cr3t@example.com/path"));

		// 2. JWT / 裸 Bearer / 裸 session: 编码前缀边界与 JWE / alg:none
		Assertions.assertEquals(
				"raw%20***",
				LogContext.maskSensitiveText("raw%20eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals(
				"param%3D***",
				LogContext.maskSensitiveText("param%3DeyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals("hdr%20Bearer%20***", LogContext.maskSensitiveText("hdr%20Bearer%20abcdef1234567890"));
		Assertions.assertEquals("key%20session:***", LogContext.maskSensitiveText("key%20session:abcdef1234567890"));
		Assertions.assertEquals("***", LogContext.maskSensitiveText("eyJhbGciOiJub25lIn0.eyJzdWIiOiIxMjM0NTY3ODkwIn0."));
		Assertions.assertEquals("***", LogContext.maskSensitiveText("eyJhbGciOiJkaXIiLCJlbmMiOiJBMjU2R0NNIn0..iv123456.cipher123456.tag123456"));
		Assertions.assertEquals("cn.game.util.log.LogContext", LogContext.maskSensitiveText("cn.game.util.log.LogContext"));

		// 3. 单层转义数组、混合引号数组、混合编码括号与 >33 元素数组
		Assertions.assertEquals(
				"{\\\"token\\\":[\\\"***\\\"]},\\\"ok\\\":1",
				LogContext.maskSensitiveText("{\\\"token\\\":[\\\"secret1\\\",\\\"secret2\\\"]},\\\"ok\\\":1"));
		Assertions.assertEquals(
				"{\\'password\\': [\\'***\\']}",
				LogContext.maskSensitiveText("{\\'password\\': [\\'s1\\', \\'s2\\']}"));
		Assertions.assertEquals("token=[***]", LogContext.maskSensitiveText("token=[\"secret1\", 'secret2']"));
		Assertions.assertEquals("token=%5B\"***\"]", LogContext.maskSensitiveText("token=%5B\"secret1\",\"secret2\"]"));
		Assertions.assertEquals("token=[\"***\"%5D", LogContext.maskSensitiveText("token=[\"secret1\",\"secret2\"%5D"));
		StringBuilder bigList = new StringBuilder("token=[");
		for (int i = 0; i < 40; i++) {
			if (i > 0) {
				bigList.append(',');
			}
			bigList.append("\"s").append(i).append('"');
		}
		bigList.append(']');
		Assertions.assertEquals("token=[\"***\"]", LogContext.maskSensitiveText(bigList.toString()));

		// 4. Cookie 首项双引号规则顺序（不破坏单字段 JSON）
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: \"a=1\"; sid=REAL_SECRET_999"));
		Assertions.assertEquals(
				"{\"Cookie\": \"***\", \"ok\": 1}",
				LogContext.maskSensitiveText("{\"Cookie\": \"a=1; sid=REAL_SECRET_999\", \"ok\": 1}"));

		// 5. 混合编码 URL 凭据
		Assertions.assertEquals(
				"https%3A%2F%2Fadmin%3A***@10.0.0.5:6379/0",
				LogContext.maskSensitiveText("https%3A%2F%2Fadmin%3Ap@ssw0rd@10.0.0.5:6379/0"));
		Assertions.assertEquals(
				"https%253A%252F%252Fadmin:***%2540db.internal",
				LogContext.maskSensitiveText("https%253A%252F%252Fadmin:superpass%2540db.internal"));

		// 6. BoundedStringWriter 截断边界与敏感词脱敏
		String hugeSecretMsg = "token=TOP_SECRET_R28 " + "x".repeat(40000);
		String maskedStack = LogContext.formatMaskedThrowable(new RuntimeException(hugeSecretMsg));
		Assertions.assertFalse(maskedStack.contains("TOP_SECRET_R28"));
		Assertions.assertTrue(maskedStack.contains("token=***"));
		Assertions.assertTrue(maskedStack.endsWith("\n... (truncated)"));
		Assertions.assertTrue(maskedStack.length() <= 16384 + 32);

		// 7. DataServer 服务类型不误刷 BI 流水
		Assertions.assertFalse(Log4j2ApolloLoader.shouldFlushBiLogs("data"));
	}

	@Test
	public void testRound29RedactionAndRedisAccessKey() {
		// 1. StructuredAuth 前移与 OAuth 支持
		Assertions.assertEquals(
				"\\\"Authorization\\\": \\\"Digest ***\\\"",
				LogContext.maskSensitiveText("\\\"Authorization\\\": \\\"Digest username=\\\"Mufasa\\\", response=\\\"Sup3rS3cret1\\\"\\\""));
		Assertions.assertEquals(
				"\"Authorization\": \"Digest ***\"",
				LogContext.maskSensitiveText("\"Authorization\": \"Digest username=\"Mufasa\", response=\"Sup3rS3cret1\"\""));
		Assertions.assertEquals(
				"Authorization: OAuth ***",
				LogContext.maskSensitiveText("Authorization: OAuth oauth_consumer_key=\"abc\", oauth_signature=\"Sup3rS3cret1\""));

		// 2. 双重编码 URL 兼容 @ / %40 与 Java 预过滤 %253a%252f
		Assertions.assertTrue(LogContext.mayContainSensitiveData("https%253a%252f%252fadmin%253aSup3rS3cret!@example.com"));
		Assertions.assertEquals(
				"https%253a%252f%252fadmin%253a***%40example.com",
				LogContext.maskSensitiveText("https%253a%252f%252fadmin%253aSup3rS3cret!%40example.com"));
		Assertions.assertEquals(
				"https%253a%252f%252fadmin%253a***@example.com",
				LogContext.maskSensitiveText("https%253a%252f%252fadmin%253aSup3rS3cret!@example.com"));

		// 3. 混合转义数组与 150 项数组
		Assertions.assertEquals("token=[***]", LogContext.maskSensitiveText("token=[\\\"Sup3rS3cret1\\\", Sup3rS3cret2]"));
		StringBuilder bigList = new StringBuilder("token=[");
		for (int i = 0; i < 150; i++) {
			if (i > 0) {
				bigList.append(',');
			}
			bigList.append("\"sec").append(i).append('"');
		}
		bigList.append(']');
		Assertions.assertEquals("token=[\"***\"]", LogContext.maskSensitiveText(bigList.toString()));

		// 4. %2F 边界、e30 JWT、\f/\x0b 空白、access_key/access_key_id 与长编码 Bearer
		Assertions.assertEquals(
				"x%2F***",
				LogContext.maskSensitiveText("x%2FeyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals("path%2FBearer%20***", LogContext.maskSensitiveText("path%2FBearer%20Sup3rS3cretToken123456"));
		Assertions.assertEquals("key%2Fsession:***", LogContext.maskSensitiveText("key%2Fsession:abcdef123456"));
		Assertions.assertEquals("***", LogContext.maskSensitiveText("eyJhbGciOiJIUzI1NiJ9.e30.Et9HFtf9R3GEMA0IICOfFMVXY7kkTX1wr4qCyhIf58U"));
		Assertions.assertEquals("token:\f***", LogContext.maskSensitiveText("token:\fSup3rS3cret1"));
		Assertions.assertEquals("token:\u000b***", LogContext.maskSensitiveText("token:\u000bSup3rS3cret1"));
		Assertions.assertEquals("access_key=***", LogContext.maskSensitiveText("access_key=AKIAIOSFODNN7EXAMPLE"));
		Assertions.assertEquals("access_key_id=***", LogContext.maskSensitiveText("access_key_id=AKIAIOSFODNN7EXAMPLE"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer " + "a%2Fb".repeat(50) + "Sup3rS3cret"));

		// 5. RedisUtil.maskKey 覆盖 access_key / access_key_id
		Assertions.assertEquals("access_key:AKIA***MPLE", cn.game.util.RedisUtil.maskKey("access_key:AKIAIOSFODNN7EXAMPLE"));
		Assertions.assertEquals("ACCESS_KEY_ID_AKIA***MPLE", cn.game.util.RedisUtil.maskKey("ACCESS_KEY_ID_AKIAIOSFODNN7EXAMPLE"));
	}

	@Test
	public void testRound30RedactionAndLazyRedisMaskKey() {
		// 1. RedisUtil 懒惰前缀：从首个敏感词开始脱敏整段尾部
		Assertions.assertEquals("TOKEN:abc1***7654", cn.game.util.RedisUtil.maskKey("TOKEN:abc123456:SESSION:xyz987654"));
		Assertions.assertEquals("SESSION_ID_secr***r456", cn.game.util.RedisUtil.maskKey("SESSION_ID_secretValue123_TOKEN_other456"));
		Assertions.assertEquals("PASSPORT_SESSION_tok1***_abc", cn.game.util.RedisUtil.maskKey("PASSPORT_SESSION_tok1234567890_session_abc"));

		// 2. 空格下标、2/3 层转义 Auth 与数组
		Assertions.assertEquals("token[***]=***", LogContext.maskSensitiveText("token[foo bar]=mysecret123"));
		Assertions.assertEquals(
				"authorization=\\\\\"OAuth ***\\\\\"",
				LogContext.maskSensitiveText("authorization=\\\\\"OAuth oauth_token=\\\\\"dblTok\\\\\"\\\\\""));
		Assertions.assertEquals(
				"authorization=\\\\\\\"OAuth ***\\\\\\\"",
				LogContext.maskSensitiveText("authorization=\\\\\\\"OAuth oauth_token=\\\\\\\"triTok\\\\\\\"\\\\\\\""));
		Assertions.assertEquals("token=[\\\\\"***\\\\\"]", LogContext.maskSensitiveText("token=[\\\\\"tok1\\\\\",\\\\\"tok2\\\\\"]"));
		Assertions.assertEquals("token=[\\\\\\\"***\\\\\\\"]", LogContext.maskSensitiveText("token=[\\\\\\\"tok1\\\\\\\",\\\\\\\"tok2\\\\\\\"]"));

		// 3. 515 项数组与超长/短编码 Bearer
		StringBuilder bigList = new StringBuilder("token=[");
		for (int i = 0; i < 515; i++) {
			if (i > 0) {
				bigList.append(',');
			}
			bigList.append("\"t").append(i).append('"');
		}
		bigList.append(']');
		Assertions.assertEquals("token=[\"***\"]", LogContext.maskSensitiveText(bigList.toString()));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer " + "a%2B".repeat(600)));
		Assertions.assertEquals("Bearer%20***", LogContext.maskSensitiveText("Bearer%20ab%2Bcd%2Bef%2Bgh"));
		Assertions.assertEquals("Bearer short", LogContext.maskSensitiveText("Bearer short"));

		// 4. 边界符、混合键引号、plain list 转义/嵌套、OAuth 分号、%3a%252f 预过滤与复数键名
		Assertions.assertEquals("a%2BBearer%20***", LogContext.maskSensitiveText("a%2BBearer%20abcdefghijklmno123"));
		Assertions.assertEquals(
				"t%3F***",
				LogContext.maskSensitiveText("t%3FeyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals("%22token%22=\"***\"", LogContext.maskSensitiveText("%22token%22=\"mysecret123\""));
		Assertions.assertEquals("token=[***]", LogContext.maskSensitiveText("token=[tok1\\]more, tok2]"));
		Assertions.assertEquals("token=[***]", LogContext.maskSensitiveText("token=[sec[1], sec2]"));
		Assertions.assertEquals(
				"Authorization: OAuth ***",
				LogContext.maskSensitiveText("Authorization: OAuth oauth_token=\"tokSemi\"; oauth_signature=\"sigSemi\""));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http%3a%252f%252fuser%3apass@host"));
		Assertions.assertEquals("http%3a%252f%252fuser%3a***@host", LogContext.maskSensitiveText("http%3a%252f%252fuser%3apass@host"));
		Assertions.assertEquals("tokens=[\"***\"]", LogContext.maskSensitiveText("tokens=[\"tok1\",\"tok2\"]"));
		Assertions.assertEquals("cookies=\"***\"", LogContext.maskSensitiveText("cookies=\"sid=abc123\""));
	}

	@Test
	public void testRound31RedactionPrefilterAndRedisMaskKey() {
		// 1. 单引号 Cookie 与分号前空白
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid='SECRET1'; tok=SECRET2"));
		Assertions.assertEquals("Set-Cookie: ***", LogContext.maskSensitiveText("Set-Cookie: sid='SECRET1'; Path=/; tok='SECRET2'"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: a=1; b=2\t; c=SECRET1"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: a=1 ; b=2  ; c=SECRET1"));

		// 2. 引号数组尾逗号
		Assertions.assertEquals("tokens=[\"***\",]", LogContext.maskSensitiveText("tokens=[\"tok_secret_1\", \"tok_secret_2\",]"));
		Assertions.assertEquals("tokens=[\\\"***\\\",]", LogContext.maskSensitiveText("tokens=[\\\"tok_secret_1\\\", \\\"tok_secret_2\\\",]"));
		Assertions.assertEquals("tokens=[\\'***\\',]", LogContext.maskSensitiveText("tokens=[\\'tok_secret_1\\', \\'tok_secret_2\\',]"));

		// 3. 通用 Auth scheme 兜底
		Assertions.assertEquals("Authorization: ***", LogContext.maskSensitiveText("Authorization: CustomScheme MY_SECRET_TOKEN"));
		Assertions.assertEquals("Authorization: MAC ***", LogContext.maskSensitiveText("Authorization: MAC abc123def456"));
		Assertions.assertEquals("Authorization: HOBA ***", LogContext.maskSensitiveText("Authorization: HOBA a1b2c3d4e5f6=="));
		Assertions.assertEquals("Authorization: ***", LogContext.maskSensitiveText("Authorization: CustomScheme dXNlcjpwYXNz=="));
		Assertions.assertEquals("Authorization: *** ok=1", LogContext.maskSensitiveText("Authorization: CustomScheme dXNlcjpwYXNz= ok=1"));
		Assertions.assertEquals("Authorization: Bearer ***", LogContext.maskSensitiveText("Authorization: Bearer mySecretToken123"));
		Assertions.assertEquals("Authorization: Basic ***", LogContext.maskSensitiveText("Authorization: Basic dXNlcjpwYXNz"));
		Assertions.assertEquals("Authorization: ***", LogContext.maskSensitiveText("Authorization: failed"));
		Assertions.assertEquals("Authorization: *** token", LogContext.maskSensitiveText("Authorization: invalid token"));
		Assertions.assertEquals("Authorization: *** trace_id=abc123", LogContext.maskSensitiveText("Authorization: failed trace_id=abc123"));
		Assertions.assertEquals("Authorization: *** 401", LogContext.maskSensitiveText("Authorization: failed 401"));

		// 4. 混合编码 URL userinfo、预过滤与 R21 负面保护
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http:%252f%252fuser:MySecretPass@example.com"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http%253a%2f%2fuser:MySecretPass@example.com"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("http%253a//user:SECRET@host"));
		Assertions.assertEquals("http:%252f%252fuser:***@example.com", LogContext.maskSensitiveText("http:%252f%252fuser:MySecretPass@example.com"));
		Assertions.assertEquals("http%253a%2f%2fuser:***@example.com", LogContext.maskSensitiveText("http%253a%2f%2fuser:MySecretPass@example.com"));
		Assertions.assertEquals("http%3a%2f%2fuser%253a***%2540host", LogContext.maskSensitiveText("http%3a%2f%2fuser%253aSECRET%2540host"));
		Assertions.assertEquals("http%253a//user:***@host", LogContext.maskSensitiveText("http%253a//user:SECRET@host"));
		Assertions.assertEquals(
				"https%3A%2F%2Fexample.com%3A8080%2Fapi%3Femail%3Dbob%40x.com",
				LogContext.maskSensitiveText("https%3A%2F%2Fexample.com%3A8080%2Fapi%3Femail%3Dbob%40x.com"));

		// 5. 嵌套引号括号、e30* JWT、%5C 边界、GMT+08:00/UTC-0500 时区、新键名与长下标
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText("tokens=[a[k=\"]\"], secret_val_2]"));
		Assertions.assertEquals(
				"hdr%5C***",
				LogContext.maskSensitiveText("hdr%5CeyJhbGciOiJIUzI1NiJ9.e30.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals(
				"***",
				LogContext.maskSensitiveText("eyJhbGciOiJIUzI1NiJ9.e30abc12.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
		Assertions.assertEquals("x%5CBearer%20***", LogContext.maskSensitiveText("x%5CBearer%20abcdef1234567890"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Expires=Wed, 21 Oct 2026 07:28:00 GMT+08:00; tok=SECRET"));
		Assertions.assertEquals(
				"Set-Cookie: ***",
				LogContext.maskSensitiveText("Set-Cookie: sid=abc; Expires=Wed, 21 Oct 2026 07:28:00 UTC-0500; tok=SECRET"));
		Assertions.assertEquals(
				"{\"aes_key\": \"***\", \"rsaKey\": \"***\", \"master_key\": \"***\", \"encryption-key\": \"***\"}",
				LogContext.maskSensitiveText("{\"aes_key\": \"1234567890abcdef\", \"rsaKey\": \"privval\", \"master_key\": \"mk\", \"encryption-key\": \"ek\"}"));
		Assertions.assertEquals(
				"token[***]=***",
				LogContext.maskSensitiveText("token[very_long_index_name_over_thirty_two_characters_1234567890]=SECRET"));

		// 6. RedisUtil.maskKey 新键族覆盖（仍豁免裸 ticket 与非敏感键）
		Assertions.assertEquals("AES_KEY_1234***cdef", cn.game.util.RedisUtil.maskKey("AES_KEY_1234567890abcdef"));
		Assertions.assertEquals("rsa_key:ab***12", cn.game.util.RedisUtil.maskKey("rsa_key:abcdefgh9012"));
		Assertions.assertEquals("master_key_ab***12", cn.game.util.RedisUtil.maskKey("master_key_abcdefgh9012"));
		Assertions.assertEquals("encryption-key:ab***12", cn.game.util.RedisUtil.maskKey("encryption-key:abcdefgh9012"));
		Assertions.assertEquals("RECEIPT_DATA_ab***12", cn.game.util.RedisUtil.maskKey("RECEIPT_DATA_abcdefgh9012"));
		Assertions.assertEquals("jwt:ab***12", cn.game.util.RedisUtil.maskKey("jwt:abcdefgh9012"));
		Assertions.assertEquals("tokens_ab***12", cn.game.util.RedisUtil.maskKey("tokens_abcdefgh9012"));
		Assertions.assertEquals("set_cookie:ab***12", cn.game.util.RedisUtil.maskKey("set_cookie:abcdefgh9012"));
		Assertions.assertEquals("authorization_ab***12", cn.game.util.RedisUtil.maskKey("authorization_abcdefgh9012"));
		Assertions.assertEquals("pwd_ab***12", cn.game.util.RedisUtil.maskKey("pwd_abcdefgh9012"));
		Assertions.assertEquals("TICKET_BOSS_1001", cn.game.util.RedisUtil.maskKey("TICKET_BOSS_1001"));
	}

	@Test
	public void testRound32NestedListsMacHawkAndNormalizePositive() {
		// 1. 嵌套数组脱敏
		Assertions.assertEquals("{\"tokens\":[***]}", LogContext.maskSensitiveText("{\"tokens\":[[\"secret1\"],[\"secret2\"]]}"));
		Assertions.assertEquals("{\"tokens\": [***]}", LogContext.maskSensitiveText("{\"tokens\": [ [ \"secret1\" ], [ \"secret2\" ] ]}"));
		Assertions.assertEquals("{\\\"tokens\\\":[***]}", LogContext.maskSensitiveText("{\\\"tokens\\\":[[\\\"secret1\\\"],[\\\"secret2\\\"]]}"));
		Assertions.assertEquals("{\"tokens\":[***], \"ok\": 1}", LogContext.maskSensitiveText("{\"tokens\":[[\"a\", \"b\"], [\"c\", \"d\"]], \"ok\": 1}"));
		Assertions.assertEquals("{\"tokens\":[***]}", LogContext.maskSensitiveText("{\"tokens\":[[\"a]b\"], [\"c\"]]}"));
		Assertions.assertEquals("{\"tokens\":[***]}", LogContext.maskSensitiveText("{\"tokens\":[[\"secret1\"], \"scalarSecret2\"]}"));
		Assertions.assertEquals("{\"other\":[[\"public1\"],[\"public2\"]]}", LogContext.maskSensitiveText("{\"other\":[[\"public1\"],[\"public2\"]]}"));

		// 2. 结构化 Authorization: MAC / Hawk
		Assertions.assertEquals(
				"Authorization: MAC ***",
				LogContext.maskSensitiveText("Authorization: MAC id=\"h480djs93hd8\", ts=\"1336363200\", nonce=\"dj83hs9s\", mac=\"bYT5mE\""));
		Assertions.assertEquals(
				"Authorization: Hawk ***",
				LogContext.maskSensitiveText("Authorization: Hawk id=\"dh37fgj492je\", ts=\"1353832234\", nonce=\"j4h3g2\", mac=\"aSe1g\""));
		Assertions.assertEquals(
				"Authorization: MAC ***; ok=1",
				LogContext.maskSensitiveText("Authorization: MAC id=\"h480\", nonce=\"dj83\", mac=\"bYT5\"; ok=1"));
		Assertions.assertEquals(
				"Authorization: MAC ***",
				LogContext.maskSensitiveText("Authorization: MAC abc123def456"));

		// 3. normalizePositiveOrText 拦截 playerId="+0"/"+"000（account_id/server_id 为自由文本，按 normalizeText 保留）
		try (LogContext.Scope scope = LogContext.replace("+0", "+000", "+000", null, null, null)) {
			Assertions.assertNull(org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_PLAYER_ID));
			Assertions.assertEquals("+000", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_ACCOUNT_ID));
			Assertions.assertEquals("+000", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_SERVER_ID));
		}
		try (LogContext.Scope scope = LogContext.replace("+000", null, null, null, null, null)) {
			Assertions.assertNull(org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_PLAYER_ID));
		}
		try (LogContext.Scope scope = LogContext.replace("+12345", "acc_ok", "1", null, null, null)) {
			Assertions.assertEquals("+12345", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_PLAYER_ID));
			Assertions.assertEquals("acc_ok", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_ACCOUNT_ID));
			Assertions.assertEquals("1", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_SERVER_ID));
		}

		// 4. 嵌套数组长输入线性耗时且无 StackOverflowError
		StringBuilder adv1 = new StringBuilder("{\"tokens\":[");
		for (int i = 0; i < 800; i++) {
			adv1.append("[\"a\"],");
		}
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(adv1.toString());
		LogContext.maskSensitiveText("{\"tokens\":[[" + "a".repeat(8000));
		long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		Assertions.assertTrue(elapsedMs < 1200L, "Round32 redaction too slow: " + elapsedMs + "ms");
	}

	@Test
	public void testRound33EscapedBrackets3DUnclosedAuthAndEncodedSession() {
		// 1. 转义外括号 + 未转义内引号数组
		Assertions.assertEquals("tokens=\\[\\\"***\\\"\\]",
				LogContext.maskSensitiveText("tokens=\\[\\\"SECRET_EB1\\\",\\\"SECRET_EB2\\\"\\]"));
		Assertions.assertEquals("tokens=\\[\"***\"\\]",
				LogContext.maskSensitiveText("tokens=\\[\"SECRET_EB1\",\"SECRET_EB2\"\\]"));

		// 2. 三层嵌套数组与混合深层数组
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText("tokens=[[[\"SECRET_DEEP_12345\"]]]"));
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText("tokens=[[\"a\", [\"SECRET_L3_999\"]]]"));
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText("tokens=[1, [[\"SECRET_3L\"]]]"));

		// 3. 截断未闭合单行数组
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[\"SECRET_1\",\"SECRET_2\""));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"SECRET_OK\"],[\"SECRET_UNCLOSED"));
		Assertions.assertEquals("{\"tokens\": [\"***\"], \"other\": [1, 2",
				LogContext.maskSensitiveText("{\"tokens\": [\"***\"], \"other\": [1, 2"));

		// 4. 结构化 Auth：逗号前空白、空 SignedHeaders=、OAuth 分号常规参数及 R17 保护
		Assertions.assertEquals("Authorization: AWS4-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA123 , Signature=SPACE_BEFORE_COMMA_SEC"));
		Assertions.assertEquals("Authorization: MAC ***",
				LogContext.maskSensitiveText("Authorization: MAC id=123 , mac=SECRET_MAC"));
		Assertions.assertEquals("Authorization: AWS4-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA1, SignedHeaders=, Signature=SECRET_EMPTY_SH"));
		Assertions.assertEquals("Authorization: OAuth ***",
				LogContext.maskSensitiveText("Authorization: OAuth oauth_token=\"t1\"; realm=\"x\"; mac=\"SECRET_MAC\""));
		Assertions.assertEquals("Authorization: WECHATPAY2-SHA256-RSA2048 ***; ok=1",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\"1900\",signature=\"SecretSig12345==\"; ok=1"));

		// 5. 编码冒号 session%3A / session%253A
		Assertions.assertEquals("session%3A***", LogContext.maskSensitiveText("session%3Aabcd1234efgh"));
		Assertions.assertEquals("session%253A***", LogContext.maskSensitiveText("session%253Aabcd1234efgh"));
		Assertions.assertEquals("passport-session%3A***", LogContext.maskSensitiveText("passport-session%3Aabcd1234efgh"));

		// 6. 3D/未闭合数组长输入线性耗时且无 StackOverflowError
		StringBuilder adv = new StringBuilder("tokens=[");
		for (int i = 0; i < 600; i++) {
			adv.append("[[\"a\"]],");
		}
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(adv.toString());
		LogContext.maskSensitiveText("tokens=[[[" + "a".repeat(8000));
		long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		Assertions.assertTrue(elapsedMs < 1200L, "Round33 redaction too slow: " + elapsedMs + "ms");
	}

	@Test
	public void testRound34MultilineUnclosedAuthPluralAndStackCap() {
		// 1. 多行未闭合列表 & 嵌套未闭合
		Assertions.assertEquals("tokens=[***\nnext_line=ok",
				LogContext.maskSensitiveText("tokens=[\"sec1\", \"sec2\"\nnext_line=ok"));
		Assertions.assertEquals("tokens=[***\r\nnext_line=ok",
				LogContext.maskSensitiveText("tokens=[\"sec1\", \"sec2\"\r\nnext_line=ok"));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"sec1\"], [[\"sec2\""));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[sec1, [sec2], [sec3"));

		// 2. 自定义 Authorization 方案 URL 编码尾值（不吞 %20）
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: CustomScheme sec%2Bret%3D1234"));
		Assertions.assertEquals("Authorization%3A%20***",
				LogContext.maskSensitiveText("Authorization%3A%20CustomScheme%20sec%2Bret%3D1234%20ok=1"));
		Assertions.assertEquals("Authorization: *** ok=1",
				LogContext.maskSensitiveText("Authorization: CustomScheme sec%2Bret%3D1234 ok=1"));

		// 3. Auth 分号敏感词根（保留 ; ok=1 / ; user=alice / ; req_id=42）
		Assertions.assertEquals("Authorization: OAuth ***",
				LogContext.maskSensitiveText("Authorization: OAuth oauth_token=\"sec123\"; custom_tok=\"leaked_secret\""));
		Assertions.assertEquals("Authorization: OAuth ***; ok=1; user=alice; req_id=42",
				LogContext.maskSensitiveText("Authorization: OAuth oauth_token=\"sec123\"; auth_sig=\"leaked2\"; ok=1; user=alice; req_id=42"));

		// 4. 复数键名
		Assertions.assertEquals("secrets=[\"***\"]", LogContext.maskSensitiveText("secrets=[\"s1\",\"s2\"]"));
		Assertions.assertEquals("passwords=[\"***\"]", LogContext.maskSensitiveText("passwords=[\"p1\",\"p2\"]"));
		Assertions.assertEquals("api_keys=[\"***\"]", LogContext.maskSensitiveText("api_keys=[\"k1\",\"k2\"]"));
		Assertions.assertEquals("session_ids=[\"***\"]", LogContext.maskSensitiveText("session_ids=[\"id1\",\"id2\"]"));

		// 5. 未闭合 PEM 末尾含换行保持三端一致
		Assertions.assertEquals("-----BEGIN PRIVATE KEY-----***\n",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----\nMIIEvQIBADAN\n"));

		// 6. formatMaskedThrowable 完整落在 Log4j2 JsonTemplateLayout 默认 maxStringLength(16384) 内
		RuntimeException huge = new RuntimeException("X".repeat(30000));
		String formatted = LogContext.formatMaskedThrowable(huge);
		Assertions.assertTrue(formatted.endsWith("\n... (truncated)"));
		Assertions.assertTrue(formatted.length() <= 16384, "formatted length=" + formatted.length());
	}

	@Test
	public void testRound35PemLazyCookiesBearerMultilineNestedAndSplice() {
		// 1. 短单行 PEM 私钥惰性匹配（掩码私钥体并保留后续日志）
		Assertions.assertEquals(
				"-----BEGIN PRIVATE KEY-----***-----END PRIVATE KEY----- after=ok",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----MIIEvgIBADANBgkqhkiG9w0BAQ-----END PRIVATE KEY----- after=ok"));
		Assertions.assertEquals(
				"-----BEGIN RSA PRIVATE KEY-----***-----END RSA PRIVATE KEY-----\nnext=1",
				LogContext.maskSensitiveText("-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----\nnext=1"));

		// 2. 复数 cookies / set-cookies 与 Cookie auth=Bearer SECRET
		Assertions.assertEquals("cookies=***", LogContext.maskSensitiveText("cookies=a=SECRET1; b=SECRET2"));
		Assertions.assertEquals("set-cookies: ***", LogContext.maskSensitiveText("set-cookies: sid=SECRET1; tok=SECRET2"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: auth=Bearer SECRET1; sid=SECRET2"));

		// 3. 多行引号未闭合数组
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[\"s1\",\n\"s2\""));
		Assertions.assertEquals("tokens=[***\nnext=ok", LogContext.maskSensitiveText("tokens=[\"s1\",\n\"s2\"\nnext=ok"));

		// 4. 2D 嵌套数组内含单层转义引号
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText("tokens=[[\"a\\\"b\", \"c\"]]"));

		// 5. 复数敏感键名
		for (String k : new String[] { "credentials", "secret_keys", "private_keys", "access_keys", "master_keys",
				"encryption_keys", "session_keys", "jsapi_tickets" }) {
			Assertions.assertEquals(k + "=[\"***\"]", LogContext.maskSensitiveText(k + "=[\"s1\",\"s2\"]"), k);
		}

		// 6. LoggerType.splice 展平嵌套 Object[] 前缀并清洗叶子字段中的 \x01 / \r / \n，防止 BI 列偏移注入
		Object[] prefix = new Object[] { "2026-12-25", "game", "v1\u0001injected" };
		String full = LoggerType.splice(new Object[] { prefix, "nick\r\nline2\u0001col" });
		Assertions.assertEquals("2026-12-25\u0001game\u0001v1 injected\u0001nick  line2 col", full);
	}

	@Test
	public void testRound36ColonBearerMultilineEscapedSasBotAndJsonContract() throws Exception {
		// 1. 裸 Bearer 含冒号（key_id:secret）
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer user:SECRET123456"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer key_id:sec.ret_1234"));
		Assertions.assertEquals("Bearer error: invalid", LogContext.maskSensitiveText("Bearer error: invalid"));
		Assertions.assertEquals("error: invalid", LogContext.maskSensitiveText("error: invalid"));
		Assertions.assertEquals("failed: timeout", LogContext.maskSensitiveText("failed: timeout"));

		// 2. 未闭合多行 / 编码 / 无引号续行 / 转义字面量 \n 数组
		Assertions.assertEquals("{\n  \"tokens\": [***", LogContext.maskSensitiveText("{\n  \"tokens\": [\n  \"SECRET1\",\n  \"SECRET2\""));
		Assertions.assertEquals("{\n  \"tokens\": [***\nnext=ok", LogContext.maskSensitiveText("{\n  \"tokens\": [\n  \"SECRET1\",\n  \"SECRET2\"\nnext=ok"));
		Assertions.assertEquals("tokens=%5B***", LogContext.maskSensitiveText("tokens=%5B\n  \"SECRET1\""));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[a,\nSECRET2"));
		Assertions.assertEquals("tokens=[***\nnext=ok", LogContext.maskSensitiveText("tokens=[\"s1\",\nnext=ok"));
		String esc = LogContext.maskSensitiveText("{\\\"tokens\\\": [\\n\\\"SECRET1\\\",\\n\\\"SECRET2\\\"\\n]}");
		Assertions.assertFalse(esc.contains("SECRET1"), esc);
		Assertions.assertFalse(esc.contains("SECRET2"), esc);
		Assertions.assertEquals("{\"password\": [\n\"***\"\n]}", LogContext.maskSensitiveText("{\"password\": [\n\"secret1\"\n]}"));
		Assertions.assertEquals("token=[\\\"\n ***\\\"]", LogContext.maskSensitiveText("token=[\\\"\n tok1\\\", \\\"tok2\\\"]"));

		// 3. SharedAccessSignature & Bot & R17 保留
		Assertions.assertEquals("Authorization: SharedAccessSignature ***",
				LogContext.maskSensitiveText("Authorization: SharedAccessSignature sr=foo&sig=SECRET_SAS&se=123"));
		Assertions.assertEquals("Authorization: SharedAccessSignature ***",
				LogContext.maskSensitiveText("Authorization: SharedAccessSignature sr=foo%26sig=SECRET_SAS%26se=123"));
		Assertions.assertEquals("Authorization: WECHATPAY2-SHA256-RSA2048 ***; ok=1",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\"1900\"; ok=1"));
		Assertions.assertEquals("Authorization: Bot ***",
				LogContext.maskSensitiveText("Authorization: Bot MTIzNDU2Nzg5MDEyMzQ1Njc4OTAxMjM0"));

		// 4. JsonTemplateLayout 跨边界契约：空 MDC 省略、ts 非空、多行 msg 单行 JSONL、超长文本合法 JSON
		org.apache.logging.log4j.layout.template.json.JsonTemplateLayout layout =
				org.apache.logging.log4j.layout.template.json.JsonTemplateLayout.newBuilder()
						.setConfiguration(new org.apache.logging.log4j.core.config.DefaultConfiguration())
						.setEventTemplateUri("classpath:log4j2-json-template.json")
						.build();
		org.apache.logging.log4j.ThreadContext.clearMap();
		String line = layout.toSerializable(org.apache.logging.log4j.core.impl.Log4jLogEvent.newBuilder()
				.setLoggerName("cn.game.test.Contract")
				.setLevel(org.apache.logging.log4j.Level.INFO)
				.setMessage(new org.apache.logging.log4j.message.SimpleMessage("line1\nline2\n" + "A".repeat(20000)))
				.build());
		String trimmed = line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
		Assertions.assertFalse(trimmed.contains("\n"), "JSONL must be single-line");
		com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(trimmed);
		Assertions.assertTrue(node.has("ts") && !node.get("ts").asText().isBlank());
		Assertions.assertFalse(node.has(LogContext.KEY_PLAYER_ID), "empty MDC player_id must be omitted");
		Assertions.assertFalse(node.has(LogContext.KEY_ACCOUNT_ID), "empty MDC account_id must be omitted");
		Assertions.assertFalse(node.has(LogContext.KEY_TRACE_ID), "empty MDC trace_id must be omitted");
		int msgLen = node.get("msg").asText().length();
		Assertions.assertTrue(msgLen <= 16384 + 16, "unexpected msgLen=" + msgLen);
	}

	@Test
	public void testRound37PossessiveNoStackOverflowAndRule12NoRedos() {
		// 1. P0 #1: 32KB 超长敏感载荷无 StackOverflowError 且全部脱敏（无 regex-overflow 降级）
		String a32k = "A".repeat(32768);
		String[] bigCases = new String[] {
				"receipt_data=\"" + a32k + "\"",
				"\\\"token\\\":\\\"" + a32k + "\\\"",
				"\\\\\"token\\\\\":\\\\\"" + a32k + "\\\\\"",
				"token[" + a32k + "]",
				"Cookie: sid=" + a32k + "; tok=SECRET2",
				"Cookie: sid=\"" + a32k + "\"",
				"tokens=[\"" + "A".repeat(16000) + "\",\"" + "B".repeat(16000) + "\"]",
				"tokens=[\\\"" + "A".repeat(16000) + "\\\",\\\"" + "B".repeat(16000) + "\\\"]",
				"receipt_data=\"" + "\\\"".repeat(4096) + "\"",
				"receipt_data=\"" + a32k,
		};
		for (String input : bigCases) {
			String out = LogContext.maskSensitiveText(input);
			Assertions.assertNotEquals("<redacted:regex-overflow>", out, "unexpected SOE fallback for len=" + input.length());
			Assertions.assertTrue(out.contains("***"), "expected masking for prefix=" + input.substring(0, Math.min(32, input.length())));
		}

		// 2. P0 #2: 96 字节 / 89 字节 Rule #12 灾难性 ReDoS 必须瞬间返回
		StringBuilder r1 = new StringBuilder("token=[");
		for (int i = 0; i < 15; i++) {
			if (i > 0) r1.append(", ");
			r1.append("A, B");
		}
		r1.append("]");
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(r1.toString());
		LogContext.maskSensitiveText("tokens=" + "[" + "A , ".repeat(20) + "]");
		long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		Assertions.assertTrue(elapsedMs < 200L, "Rule #12 ReDoS too slow: " + elapsedMs + "ms");

		// 3. P2 A1-A6 回归
		Assertions.assertEquals("Bearer: ***", LogContext.maskSensitiveText("Bearer: abcdef1234567890"));
		Assertions.assertEquals("{\"msg\":\"Authorization: Bearer ***\\nHost: example.com\"}",
				LogContext.maskSensitiveText("{\"msg\":\"Authorization: Bearer abc123456789\\nHost: example.com\"}"));
		Assertions.assertEquals("Authorization: SharedAccessSignature ***",
				LogContext.maskSensitiveText("Authorization: SharedAccessSignature sr=foo;sig=SECRET;se=12345;skn=RootKey"));
		Assertions.assertEquals("Authorization: SharedAccessSignature ***",
				LogContext.maskSensitiveText("Authorization: SharedAccessSignature sr=foo sig=SECRET"));
		Assertions.assertEquals("Authorization: AWS4-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA123 Signature=SECRET"));
		Assertions.assertEquals("***",
				LogContext.maskSensitiveText("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123456"));
		Assertions.assertFalse(LogContext.maskSensitiveText("Authorization: Bearer Bearer SECRETTOK1").contains("SECRETTOK1"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid=abc; \"SECRETVAL123\""));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid=abc; tok=\\\"SECRETVAL123\\\""));

		// 4. P2 #12: C1 控制字符与 Unicode 行分隔符清洗
		try (LogContext.Scope scope = LogContext.replace(null, "acc\u0085\u2028\u2029id", "s1", null, null, null)) {
			Assertions.assertEquals("accid", org.apache.logging.log4j.ThreadContext.get(LogContext.KEY_ACCOUNT_ID));
		}
	}

	@Test
	public void testRound38PlainListNoSoECookieObjAws4EncQuotesApiKeyJwtUnicode() {
		// 1. P1 #1: SECRET_PLAIN_LIST_VALUE_PATTERN 大数组无 StackOverflowError 且不降级
		StringBuilder esc700 = new StringBuilder("password=[");
		for (int i = 0; i < 700; i++) {
			if (i > 0) esc700.append(",");
			esc700.append("\\\"a\\\"");
		}
		esc700.append("]");
		String out700 = LogContext.maskSensitiveText(esc700.toString());
		Assertions.assertNotEquals("<redacted:regex-overflow>", out700);
		Assertions.assertTrue(out700.contains("***"));
		Assertions.assertFalse(out700.contains("\\\"a\\\""), "expected all escaped elements masked");

		StringBuilder plain1200 = new StringBuilder("password=[");
		for (int i = 0; i < 1200; i++) {
			if (i > 0) plain1200.append(",");
			plain1200.append("\"a\"");
		}
		plain1200.append("]");
		String out1200 = LogContext.maskSensitiveText(plain1200.toString());
		Assertions.assertNotEquals("<redacted:regex-overflow>", out1200);
		Assertions.assertTrue(out1200.contains("***"));
		Assertions.assertFalse(out1200.contains("\"a\""), "expected all plain elements masked");

		// 2. P1 #2-#7 & P2 #3 回归
		Assertions.assertEquals("cookies: ***", LogContext.maskSensitiveText("cookies: {\"a\": \"SECRET_A\", \"b\": \"SECRET_B\"}"));
		Assertions.assertEquals("Set-Cookie: ***", LogContext.maskSensitiveText("Set-Cookie: {\\\"sid=SECRET_1; auth=SECRET_2\\\"}"));
		Assertions.assertEquals("Authorization: AWS4-HMAC-SHA256-PAYLOAD ***",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256-PAYLOAD Credential=AKIA123, SignedHeaders=host, Signature=DEADBEEF123456"));
		Assertions.assertEquals("%7B%22secret%22%3A%22***%22%7D",
				LogContext.maskSensitiveText("%7B%22secret%22%3A%22ab%5C%22cdSECRET123%22%7D"));
		Assertions.assertEquals("passwords=%5B***%5D",
				LogContext.maskSensitiveText("passwords=%5B%22a%5D%22%2C%22SECRET123%22%5D"));
		Assertions.assertEquals("Authorization: Api-Key ***", LogContext.maskSensitiveText("Authorization: Api-Key supersecretkey"));
		Assertions.assertEquals("Authorization: JWT ***", LogContext.maskSensitiveText("Authorization: JWT mysecrettokenvalue"));
		Assertions.assertEquals("password\\u003d***", LogContext.maskSensitiveText("password\\u003dSECRET123"));
		Assertions.assertEquals("{\"password\"\\u003a\"***\"}", LogContext.maskSensitiveText("{\"password\"\\u003a\"SECRET123\"}"));
		Assertions.assertEquals("https://api.example.com/v1?auth=Bearer%20***&ok=1",
				LogContext.maskSensitiveText("https://api.example.com/v1?auth=Bearer%20SECRET123&ok=1"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer abc12345678"));
		Assertions.assertEquals("Bearer expired", LogContext.maskSensitiveText("Bearer expired"));
		Assertions.assertEquals("https://ghp_***@github.com/org/repo.git",
				LogContext.maskSensitiveText("https://ghp_1234567890abcdef@github.com/org/repo.git"));
		Assertions.assertEquals("https://user@example.com/path",
				LogContext.maskSensitiveText("https://user@example.com/path"));
		Assertions.assertEquals("signing_key=***", LogContext.maskSensitiveText("signing_key=SECRET123"));
		Assertions.assertEquals("authorized_keys=***", LogContext.maskSensitiveText("authorized_keys=SECRET123"));
		Assertions.assertFalse(LogContext.maskSensitiveText("Authorization: Bearer *** abcd1234").contains("abcd1234"));
	}

	@Test
	public void testRound39EscListDivergenceCookieNestedEncodedListsUnicodeShortBearer() {
		// P1 #5: Java 与 Python 对 password=[\"a\\\", \"b\\\"] 必须一致且不泄露 b
		String escOut = LogContext.maskSensitiveText("password=[\\\"a\\\\\\\", \\\"b\\\\\\\"]");
		Assertions.assertFalse(escOut.contains("b"), "leaked b in: " + escOut);
		// P1 #7: Cookie 嵌套 / 引号含 } / 多行 / 未闭合
		Assertions.assertEquals("cookies: ***", LogContext.maskSensitiveText("cookies: {\"a\": {\"b\": \"SECRET_B\"}, \"c\": \"SECRET_C\"}"));
		Assertions.assertEquals("cookies: ***", LogContext.maskSensitiveText("cookies: {\"a\": \"x}y\", \"b\": \"SECRET\"}"));
		Assertions.assertEquals("cookies: ***", LogContext.maskSensitiveText("cookies: {\n  \"a\": \"SECRET\"\n}"));
		Assertions.assertEquals("cookies: ***", LogContext.maskSensitiveText("cookies: {\"a\": \"SECRET_TRUNC"));
		// P1 #8: %27 / %2522 / %2527 编码列表含 %5D / %255D
		Assertions.assertEquals("passwords=%5B***%5D", LogContext.maskSensitiveText("passwords=%5B%27a%5D%27%2C%27SECRET123%27%5D"));
		Assertions.assertEquals("passwords=%255B***%255D", LogContext.maskSensitiveText("passwords=%255B%2522a%255D%2522%252C%2522SECRET123%2522%255D"));
		Assertions.assertEquals("passwords=%255B***%255D", LogContext.maskSensitiveText("passwords=%255B%2527a%255D%2527%252C%2527SECRET123%2527%255D"));
		// P2 #1: \u0022 & \\u003d
		Assertions.assertEquals("{\\u0022password\\u0022:***}", LogContext.maskSensitiveText("{\\u0022password\\u0022:\\u0022SECRET123\\u0022}"));
		Assertions.assertEquals("password\\\\u003d***", LogContext.maskSensitiveText("password\\\\u003dSECRET123"));
		// P2 #2: 短裸 Bearer 防误伤 & 检出
		Assertions.assertEquals("Bearer auth-failed", LogContext.maskSensitiveText("Bearer auth-failed"));
		Assertions.assertEquals("Bearer not-found", LogContext.maskSensitiveText("Bearer not-found"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer abc123"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer a1b2c3d4"));
		Assertions.assertEquals("Bearer ***", LogContext.maskSensitiveText("Bearer ab123456"));
		// P2 #6: GHP_ / %40 / SK- / WX / AWS4 tail
		Assertions.assertEquals("https://GHP_***@github.com/org/repo.git", LogContext.maskSensitiveText("https://GHP_1234567890abcdef@github.com/org/repo.git"));
		Assertions.assertEquals("https://ghp_***%40github.com/org/repo.git", LogContext.maskSensitiveText("https://ghp_1234567890abcdef%40github.com/org/repo.git"));
		Assertions.assertEquals("https://SK-***@api.example.com/v1", LogContext.maskSensitiveText("https://SK-1234567890abcdef@api.example.com/v1"));
		Assertions.assertEquals("Authorization: ***", LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 *** secret123"));
		Assertions.assertEquals("Authorization: ***", LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256-PAYLOAD *** deadbeef12"));
	}

	@Test
	public void testRound40WechatpaySpaceUrlPct40Cookie3UnicodeListAndTruncatedUrl() {
		// P1 #1: 空格分隔 WECHATPAY2
		Assertions.assertEquals(
				"Authorization: WECHATPAY2-SHA256-RSA2048 ***",
				LogContext.maskSensitiveText("Authorization: WECHATPAY2-SHA256-RSA2048 mchid=\"1900000109\" nonce_str=\"abc\" signature=\"abcdef1234567890\""));
		// P1 #2: URL 密码含 %40 与末尾 %4@
		Assertions.assertEquals("https://user:***@host.com/api", LogContext.maskSensitiveText("https://user:sec%40ret@host.com/api"));
		Assertions.assertEquals("https://user:***@host.com/api", LogContext.maskSensitiveText("https://user:a%40b%40c@host.com/api"));
		Assertions.assertEquals("https://user:***@host.com/api", LogContext.maskSensitiveText("https://user:abc%4@host.com/api"));
		Assertions.assertEquals("https://ghp_***%40github.com/org/repo.git", LogContext.maskSensitiveText("https://ghp_1234567890abcdef%40github.com/org/repo.git"));
		// P2 #1: Cookie JSON 3 层嵌套
		Assertions.assertEquals("Cookie: ***, \"ok\":1", LogContext.maskSensitiveText("Cookie: {\"a\":{\"b\":{\"c\":\"SEC1\"}}}, \"ok\":1"));
		// P2 #2: \u005b 与未闭合 %5b/%255b
		Assertions.assertFalse(LogContext.maskSensitiveText("\"tokens\"\\u003a\\u005b\\u0022SECRET1\\u0022,\\u0022SECRET2\\u0022\\u005d").contains("SECRET"));
		Assertions.assertFalse(LogContext.maskSensitiveText("tokens=%5b%22SEC1%22%2c%22SEC2").contains("SEC2"));
		Assertions.assertFalse(LogContext.maskSensitiveText("tokens=%255b%2522SEC1%2522%252c%2522SEC2").contains("SEC2"));
		// P2 #3: 多行未闭合数组首元素已为 "***"
		Assertions.assertEquals("tokens=[***\n", LogContext.maskSensitiveText("tokens=[\n  \"***\",\n  \"SECRET2\"\n"));
		Assertions.assertEquals("{\"password\": [\n\"***\"\n]}", LogContext.maskSensitiveText("{\"password\": [\n\"***\"\n]}"));
		// P2 #5: 截断堆栈尾部未闭合 URL userinfo 兜底脱敏（恰好跨越 MAX_MASKED_STACK_CHARS=15872 边界）
		String pad = "x".repeat(15820);
		String longMsg = pad + " https://admin:SUPERSECRET1234567890@example.com/api";
		String maskedStack = LogContext.formatMaskedThrowable(new RuntimeException(longMsg));
		Assertions.assertTrue(maskedStack.contains("https://admin:***"), "expected truncated URL userinfo masked");
		Assertions.assertFalse(maskedStack.contains("SUPERSECRET"), "leaked truncated URL password");
	}

	@Test
	public void testRound41UrlMultiPct40AndTruncatedUrlHostPortGuard() {
		// P1 #1: Rule 2 无字面量 @ 的多 %40 / %40+%2540 / 多 %2540 贪婪截断到最后分隔符
		Assertions.assertEquals("https://user:***%40host.com/api", LogContext.maskSensitiveText("https://user:a%40b%40c%40host.com/api"));
		Assertions.assertEquals("https://user:***%2540host.com/api", LogContext.maskSensitiveText("https://user:abc%40def%2540host.com/api"));
		Assertions.assertEquals("https://user:***%2540host.com/api", LogContext.maskSensitiveText("https://user:a%2540b%2540host.com/api"));
		Assertions.assertEquals("https://user:***@host.com/api", LogContext.maskSensitiveText("https://user:pass%40word@host.com/api"));
		Assertions.assertEquals("https://example.com:8080/api?email=a%40b.com", LogContext.maskSensitiveText("https://example.com:8080/api?email=a%40b.com"));

		// P2 #4: 截断堆栈尾部无路径 host:port 保留不误伤，编码态截断 URL userinfo 正确脱敏
		String padPort = "x".repeat(15819);
		String hostPortStack = LogContext.formatMaskedThrowable(new RuntimeException(padPort + " https://example.com:8080\nmore"));
		Assertions.assertTrue(hostPortStack.endsWith("https://example.com:8080\n... (truncated)"),
				"host:port should not be redacted: " + hostPortStack.substring(Math.max(0, hostPortStack.length() - 80)));

		String padIpPort = "x".repeat(15822);
		String ipPortStack = LogContext.formatMaskedThrowable(new RuntimeException(padIpPort + " http://127.0.0.1:9428\nmore"));
		Assertions.assertTrue(ipPortStack.endsWith("http://127.0.0.1:9428\n... (truncated)"),
				"ip:port should not be redacted: " + ipPortStack.substring(Math.max(0, ipPortStack.length() - 80)));

		String padEnc = "x".repeat(15820);
		String encStack = LogContext.formatMaskedThrowable(
				new RuntimeException(padEnc + " redis%3A%2F%2Fuser%3ASUPERSECRETPASS" + "Z".repeat(20000) + "%40redis.internal/0"));
		Assertions.assertTrue(encStack.endsWith("redis%3A%2F%2Fuser%3A***\n... (truncated)"),
				"expected truncated encoded URL userinfo masked: " + encStack.substring(Math.max(0, encStack.length() - 80)));
		Assertions.assertFalse(encStack.contains("SUPERSECRET"), "leaked truncated encoded URL password");
	}

	@Test
	public void testRound42SoeRegexAndEncodedUrlFixes() {
		// P1 #1: Cookie JSON 超长转义字符串（8KB）在 Java 端不触发 StackOverflowError 且正确脱敏
		String bigCookieEsc = "Cookie: {\\\"sid\\\":\\\"" + "a".repeat(8000) + "\\\"}";
		String cookieOut = LogContext.maskSensitiveText(bigCookieEsc);
		Assertions.assertEquals("Cookie: ***", cookieOut);

		// P1 #2: 嵌套列表 250 项不触发 StackOverflowError 且正确脱敏
		StringBuilder nested250 = new StringBuilder("tokens=[");
		for (int i = 0; i < 250; i++) {
			if (i > 0) {
				nested250.append(",");
			}
			nested250.append("[\"a\"]");
		}
		nested250.append("]");
		Assertions.assertEquals("tokens=[***]", LogContext.maskSensitiveText(nested250.toString()));

		// P1 #3 + P2 #2: Rule #3/#4 单双层编码 URL 多 %40/%2540 与 token-only 前缀
		Assertions.assertEquals("https%3A%2F%2Fuser%3A***%40host.com",
				LogContext.maskSensitiveText("https%3A%2F%2Fuser%3AA%40B%40host.com"));
		Assertions.assertEquals("https%253A%252F%252Fuser%253A***%2540host.com",
				LogContext.maskSensitiveText("https%253A%252F%252Fuser%253AA%2540B%2540host.com"));
		Assertions.assertEquals("https%3A%2F%2Fghp_***%40github.com%2Forg",
				LogContext.maskSensitiveText("https%3A%2F%2Fghp_SUPERSECRET12345%40github.com%2Forg"));
		Assertions.assertEquals("https%253A%252F%252Fsk-***%2540api.example.com",
				LogContext.maskSensitiveText("https%253A%252F%252Fsk-SUPERSECRET12345%2540api.example.com"));

		// P2 #1: Rule #33 Bearer%3A%20
		Assertions.assertEquals("Bearer%3A%20***", LogContext.maskSensitiveText("Bearer%3A%20SUPERSECRET123"));

		// P1 #6: 编码态截断 URL token-only 前缀兜底
		Assertions.assertEquals("https%3A%2F%2Fghp_***",
				LogContext.maskTrailingTruncatedUrlUserinfo("https%3A%2F%2Fghp_SUPERSECRET123456"));
		Assertions.assertEquals("https://user:***",
				LogContext.maskTrailingTruncatedUrlUserinfo("https://user:SECRET"));
		Assertions.assertEquals("https://example.com:8080",
				LogContext.maskTrailingTruncatedUrlUserinfo("https://example.com:8080"));

		// P2 #3: RedisUtil.maskKey 覆盖 signing_key / authorized_key
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("signing_key:TOPSECRET123456").contains("TOPSECRET"));
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("authorized_keys_TOPSECRET123456").contains("TOPSECRET"));
	}

	@Test
	public void testRound43JavaSoeSeparatorsBearerRule5AndNestedCookie() {
		// P1 #2: 5000 空格 / 3000 %20 / 2000 %2520 / 2500 Bearer %20 在 Java 端不触发 SOE 且不返回 <redacted:regex-overflow>
		String spaces5k = "token" + " ".repeat(5000) + "=SUPERSECRET123";
		String outSpaces = LogContext.maskSensitiveText(spaces5k);
		Assertions.assertFalse(outSpaces.contains("regex-overflow"), "SOE on 5000 spaces");
		Assertions.assertFalse(outSpaces.contains("SUPERSECRET123"), "leaked secret after 5000 spaces");

		String pct20_3k = "token" + "%20".repeat(3000) + "=SUPERSECRET123";
		String outPct20 = LogContext.maskSensitiveText(pct20_3k);
		Assertions.assertFalse(outPct20.contains("regex-overflow"), "SOE on 3000 %20");
		Assertions.assertFalse(outPct20.contains("SUPERSECRET123"), "leaked secret after 3000 %20");

		String pct2520_2k = "token" + "%2520".repeat(2000) + "=SUPERSECRET123";
		String outPct2520 = LogContext.maskSensitiveText(pct2520_2k);
		Assertions.assertFalse(outPct2520.contains("regex-overflow"), "SOE on 2000 %2520");
		Assertions.assertFalse(outPct2520.contains("SUPERSECRET123"), "leaked secret after 2000 %2520");

		String bearerPct20 = "Bearer" + "%20".repeat(2500) + "%3ASUPERSECRET123";
		String outBearer = LogContext.maskSensitiveText(bearerPct20);
		Assertions.assertFalse(outBearer.contains("regex-overflow"), "SOE on Bearer 2500 %20");
		Assertions.assertFalse(outBearer.contains("SUPERSECRET123"), "leaked Bearer secret");

		// P1 #3: 裸 Bearer 冒号/等号/编码无空格
		Assertions.assertEquals("Bearer:***", LogContext.maskSensitiveText("Bearer:SECRET_TOKEN_12345"));
		Assertions.assertEquals("Bearer%3A***", LogContext.maskSensitiveText("Bearer%3ASECRET_TOKEN_12345"));
		Assertions.assertEquals("Bearer%253A***", LogContext.maskSensitiveText("Bearer%253ASECRET_TOKEN_12345"));
		Assertions.assertEquals("Bearer=***", LogContext.maskSensitiveText("Bearer=SECRET_TOKEN_12345"));
		Assertions.assertEquals("Bearer%3D***", LogContext.maskSensitiveText("Bearer%3DSECRET_TOKEN_12345"));
		Assertions.assertEquals("Bearer: expired", LogContext.maskSensitiveText("Bearer: expired"));

		// P1 #4: Rule #5 字面引号数组内含 \u0022 不再泄露后续元素
		Assertions.assertEquals("{\"tokens\":[\"***\"]}", LogContext.maskSensitiveText("{\"tokens\":[\"sec1\\u0022\",\"sec2\"]}"));
		Assertions.assertFalse(LogContext.maskSensitiveText("\"tokens\"\\u003a\\u005b\\u0027SECRET1\\u0027,\\u0027SECRET2\\u0027\\u005d").contains("SECRET"));

		// P1 #5: 未闭合深度 >= 2 嵌套 Cookie JSON 完整脱敏，闭合态保留后续字段
		Assertions.assertEquals("cookie: ***", LogContext.maskSensitiveText("cookie: {\"a\":{\"sid\":\"SECRET_D2\""));
		Assertions.assertEquals("set-cookie: ***", LogContext.maskSensitiveText("set-cookie: {\"a\":{\"b\":{\"sid\":\"SECRET_SC3\""));
		Assertions.assertEquals("Cookie: ***, \"ok\":1", LogContext.maskSensitiveText("Cookie: {\"a\":{\"b\":{\"c\":\"SEC1\"}}}, \"ok\":1"));

		// P2 #12: RedisUtil.maskKey 复数敏感键名
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("credentials:TOPSECRET123456").contains("TOPSECRET"));
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("secrets:TOPSECRET123456").contains("TOPSECRET"));
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("api_keys:TOPSECRET123456").contains("TOPSECRET"));
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("private_keys:TOPSECRET123456").contains("TOPSECRET"));
		Assertions.assertFalse(cn.game.util.RedisUtil.maskKey("session_ids:TOPSECRET123456").contains("TOPSECRET"));
	}

	@Test
	public void testRound44CloudHmacUnicodeKvObjUrlAndUnclosedFastPath() {
		// P1-1: TC3 / ACS3 / HMAC / SigV4
		Assertions.assertEquals("Authorization: TC3-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: TC3-HMAC-SHA256 Credential=AKID123/2026-12-25/cvm/tc3_request, SignedHeaders=content-type;host, Signature=SECRET_TC3_SIG"));
		Assertions.assertEquals("Authorization: ACS3-HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: ACS3-HMAC-SHA256 Credential=LTAI123,SignedHeaders=host,Signature=SECRET_ACS3_SIG"));
		Assertions.assertEquals("Authorization: HMAC-SHA256 ***",
				LogContext.maskSensitiveText("Authorization: HMAC-SHA256 Credential=id1, Signature=SECRET_HMAC_SIG"));
		Assertions.assertEquals("Authorization: SigV4 ***",
				LogContext.maskSensitiveText("Authorization: SigV4 Credential=id1, Signature=SECRET_SIGV4"));

		// P1-2: 字面引号内 \u0022 与 Unicode 引号 Authorization 不双打码
		Assertions.assertEquals("password=\"***\"", LogContext.maskSensitiveText("password=\"\\u0022secret123\\u0022\""));
		Assertions.assertEquals("{\"token\":\"***\"}", LogContext.maskSensitiveText("{\"token\":\"abc\\u0022def\"}"));
		Assertions.assertEquals("{\\u0022authorization\\u0022:***}",
				LogContext.maskSensitiveText("{\\u0022authorization\\u0022:\\u0022Bearer secret12345\\u0022}"));

		// P1-3 & P1-4: 混排 Unicode 引号数组 + 敏感 JSON 嵌套对象整段脱敏
		Assertions.assertEquals("tokens: [***]", LogContext.maskSensitiveText("tokens: [\\u0022tok1\\u0022, \"tok2\"]"));
		Assertions.assertEquals("{\"password\":***}", LogContext.maskSensitiveText("{\"password\":{\"hash\":\"abc\",\"salt\":\"def\"}}"));
		Assertions.assertEquals("password=***", LogContext.maskSensitiveText("password={mySecret}"));

		// P1-5 & P2-6: URL \u003a/\u002f 与短冒号 Bearer
		Assertions.assertEquals("https\\u003a//user:***@example.com",
				LogContext.maskSensitiveText("https\\u003a//user:PASS123@example.com"));
		Assertions.assertEquals("https\\u003a\\u002f\\u002fuser\\u003a***@example.com",
				LogContext.maskSensitiveText("https\\u003a\\u002f\\u002fuser\\u003aPASS123@example.com"));
		Assertions.assertEquals("Bearer: ***", LogContext.maskSensitiveText("Bearer: ab:12345"));

		// P2-4: 'token=[' * 800 + ']' O(n) 快路径无 O(n^2) 退化
		String adversarial = "token=[".repeat(800) + "]";
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(adversarial);
		long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		Assertions.assertTrue(elapsedMs < 150L, "unclosed list fast path too slow: " + elapsedMs + "ms");

		// P2-3: LogContext.updateMessage 原地更新 msg_id / msg_name
		try (LogContext.Scope scope = LogContext.replace(null, null, "game_1", "tr_1", null, null)) {
			LogContext.updateMessage("0x01000001", "PlayerLoginRequest_01000001");
			Assertions.assertEquals("0x01000001", LogContext.currentMsgId());
			Assertions.assertEquals("PlayerLoginRequest_01000001", LogContext.currentMsgName());
		}
	}

	@Test
	public void testRound45ZeroLookaheadAuthCommaPemIpv6AndSanitizeUrl() {
		// P1-1: 零前瞻三端严格对齐（Unicode 引号数组/KV、3 反斜杠转义引号数组不吞后续字段）
		Assertions.assertEquals("tokens=[***], other=[\\\\u0022v1\\\\u0022] playerId=1",
				LogContext.maskSensitiveText("tokens=[\\\\u0022s1\\\\u0022], other=[\\\\u0022v1\\\\u0022] playerId=1"));
		Assertions.assertEquals("tokens=[\\\\\\\"***\\\\\\\"], other=[\\\\\\\"v1\\\\\\\"] playerId=1",
				LogContext.maskSensitiveText("tokens=[\\\\\\\"s1\\\\\\\"], other=[\\\\\\\"v1\\\\\\\"] playerId=1"));
		Assertions.assertEquals("token:***, playerId=123",
				LogContext.maskSensitiveText("token:\\\\u0022secret123\\\\u0022, playerId=123"));

		// P2-1: Rule #14 逗号续接白名单不吞业务字段
		Assertions.assertEquals("Authorization: Digest ***, playerId=10086, trace_id=tr123",
				LogContext.maskSensitiveText("Authorization: Digest username=\"u\", response=\"r\", playerId=10086, trace_id=tr123"));
		Assertions.assertEquals("Authorization: AWS4-HMAC-SHA256 ***, playerId=42",
				LogContext.maskSensitiveText("Authorization: AWS4-HMAC-SHA256 Credential=AKIA/2026/s3, SignedHeaders=host;x-amz-date, Signature=abcdef1234, playerId=42"));

		// P2-2: maskTrailingTruncatedUrlUserinfo 不误改写 IPv6 URL
		Assertions.assertEquals("http://[::1]:8080", LogContext.maskTrailingTruncatedUrlUserinfo("http://[::1]:8080"));
		Assertions.assertEquals("http://[2001:db8::1]:8080", LogContext.maskTrailingTruncatedUrlUserinfo("http://[2001:db8::1]:8080"));
		Assertions.assertEquals("http://user:***", LogContext.maskTrailingTruncatedUrlUserinfo("http://user:s3cr3tPass"));

		// P2-3: 未闭合 PEM 不吞掉后续排障字段，闭合态保持原口径
		Assertions.assertEquals("-----BEGIN PRIVATE KEY-----***\nplayerId=10086",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----\nMIIEvQIBADAN\nplayerId=10086"));
		Assertions.assertEquals("-----BEGIN PRIVATE KEY-----*** playerId=10086",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY----- MIIEvQIBADAN playerId=10086"));
		Assertions.assertEquals("-----BEGIN PRIVATE KEY-----***-----END PRIVATE KEY-----\nplayerId=10086",
				LogContext.maskSensitiveText("-----BEGIN PRIVATE KEY-----\nMIIEvQIBADAN\n-----END PRIVATE KEY-----\nplayerId=10086"));

		// P2-8: LogContext.sanitizeUrlForLog 剥离 query/fragment 与明文/编码型 @ / %40 / %2540 userinfo
		Assertions.assertEquals("https://***@example.com/api",
				LogContext.sanitizeUrlForLog("https://user:pass@example.com/api?access_token=SECRET123"));
		Assertions.assertEquals("https://***%40example.com/api",
				LogContext.sanitizeUrlForLog("https://user:p%40ss%40example.com/api?js_code=ABC"));
		Assertions.assertEquals("https://***%2540example.com/api",
				LogContext.sanitizeUrlForLog("https://user:pass%2540example.com/api#frag"));
		Assertions.assertEquals("http://[::1]:8080/health",
				LogContext.sanitizeUrlForLog("http://[::1]:8080/health?token=SECRET"));

		// P2-4: Java 占有量词 16KB 压力验证不触发 StackOverflowError
		String bigAuth = "Authorization: Digest username=\"u\", response=\"" + "a".repeat(16000) + "\"";
		String maskedBigAuth = LogContext.maskSensitiveText(bigAuth);
		Assertions.assertFalse(maskedBigAuth.contains("<redacted:regex-overflow>"));
		Assertions.assertEquals("Authorization: Digest ***", maskedBigAuth);
	}

	@Test
	public void testRound46RedosPipeCookiePemUnicodeAndTruncateSafely() {
		// P1-1: 跨行与同行 '][' 均保持线性耗时，无 O(n²) 退化
		String crossLine = "token=[".repeat(800) + "]\n[";
		String sameLine = "token=[".repeat(800) + "][";
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(crossLine);
		LogContext.maskSensitiveText(sameLine);
		long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
		Assertions.assertTrue(elapsedMs < 500L, "Expected linear runtime, got " + elapsedMs + "ms");
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText("token=[a, [b], [c"));
		Assertions.assertEquals("tokens=[***\r\nnext_line=ok", LogContext.maskSensitiveText("tokens=[\"sec1\", \"sec2\"\r\nnext_line=ok"));

		// P1-2: 管道符 '|' 边界防跨规则吃键
		Assertions.assertEquals("token=***|Authorization: Basic ***",
				LogContext.maskSensitiveText("token=TOK_SEC2|Authorization: Basic BASIC_SEC1"));
		Assertions.assertEquals("Cookie: ***|Set-Cookie: ***",
				LogContext.maskSensitiveText("Cookie: sid=COOKIE_SEC1|Set-Cookie: sid=SETCOOKIE_SEC1; Path=/"));
		Assertions.assertEquals("Cookie: ***|cookies=***",
				LogContext.maskSensitiveText("Cookie: sid=COOKIE_SEC1|cookies={\"a\":\"COBJ_SEC2\"}"));

		// P1-3 / P1-4 / P1-5: Cookie 未闭合引号与分号续接交互
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid=\"SECRET1"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid='SECRET1"));
		Assertions.assertEquals("Set-Cookie: ***", LogContext.maskSensitiveText("Set-Cookie: sid=\"SECRET1"));
		Assertions.assertEquals("Cookie: ***\nplayerId=10086", LogContext.maskSensitiveText("Cookie: sid=\"SECRET1\nplayerId=10086"));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid=COOKIE1; \"token\": \"SECRET2\""));
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText("Cookie: sid=COOKIE1; \"password\"=\"SECRET2\""));
		Assertions.assertEquals("Cookie: ***",
				LogContext.maskSensitiveText("Cookie: sid=COOKIE_SEC1; cookies={\"a\":\"COBJ_SEC2\"}"));

		// P1-6: 未闭合 PEM 支持 >256 行、JSON \n 与裸 \r
		Assertions.assertEquals("-----BEGIN RSA PRIVATE KEY-----***",
				LogContext.maskSensitiveText("-----BEGIN RSA PRIVATE KEY-----\rAAAA\rBBBB\rCCCC"));
		StringBuilder pemEsc = new StringBuilder("-----BEGIN RSA PRIVATE KEY-----");
		StringBuilder pem400 = new StringBuilder("-----BEGIN RSA PRIVATE KEY-----\n");
		String line64 = "A".repeat(64);
		for (int i = 0; i < 260; i++) {
			pemEsc.append("\\n").append(line64);
		}
		pemEsc.append("\\nplayerId=10086");
		for (int i = 0; i < 400; i++) {
			pem400.append(line64).append('\n');
		}
		pem400.append("playerId=10086");
		Assertions.assertEquals("-----BEGIN RSA PRIVATE KEY-----***\\nplayerId=10086",
				LogContext.maskSensitiveText(pemEsc.toString()));
		Assertions.assertEquals("-----BEGIN RSA PRIVATE KEY-----***\nplayerId=10086",
				LogContext.maskSensitiveText(pem400.toString()));

		// P2-1 / P2-4 / P2-5 / A-R4-02: Unicode URL \u0040、截断 \u003a\u002f\u002f、JWT \u002e 与无 ?/# 截断 URL
		Assertions.assertEquals("https\\u003a\\u002f\\u002fuser\\u003a***\\u0040example.com/api",
				LogContext.maskSensitiveText("https\\u003a\\u002f\\u002fuser\\u003aSECRET123\\u0040example.com/api"));
		Assertions.assertEquals("https\\u003a\\u002f\\u002fadmin\\u003a***",
				LogContext.maskTrailingTruncatedUrlUserinfo("https\\u003a\\u002f\\u002fadmin\\u003aTRUNC_SECRET"));
		Assertions.assertEquals("http://user:***",
				LogContext.sanitizeUrlForLog("http://user:TRUNC_SECRET"));
		Assertions.assertEquals("***",
				LogContext.maskSensitiveText("eyJhbGciOiJIUzI1NiJ9\\u002eeyJzdWIiOiIxMjM0NTY3ODkwIn0\\u002eabc123456789"));

		// 共享安全截断：不拆分 UTF-16 代理对且补脱敏尾部 URL
		String emoji = "\uD83D\uDE00";
		Assertions.assertEquals("a...", LogContext.truncateSafely("a" + emoji + "b", 2, "...", false));
		Assertions.assertEquals("http://u:***...", LogContext.truncateSafely("http://u:SECRET123@host", 15, "...", true));
	}

	@Test
	public void testRound47PemRedosUnclosedNestedArraysAndJwtUnderscore() {
		// P1-1: 重复未闭合 PEM 头跳过 Rule[00] 保持线性耗时
		String pem400 = "-----BEGIN PRIVATE KEY-----\n".repeat(400);
		String pem800 = "-----BEGIN PRIVATE KEY-----\n".repeat(800);
		long t0 = System.nanoTime();
		LogContext.maskSensitiveText(pem400);
		long d400 = (System.nanoTime() - t0) / 1_000_000L;
		long t1 = System.nanoTime();
		LogContext.maskSensitiveText(pem800);
		long d800 = (System.nanoTime() - t1) / 1_000_000L;
		Assertions.assertTrue(d800 < Math.max(d400 * 3L, 200L), "d400=" + d400 + "ms d800=" + d800 + "ms");

		// P1-2: 闭合子数组后紧跟未闭合元素
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText("token=[[1,2],\"s3cr3tVal"));
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText("token=[a, [1,2], \"s3cr3tVal"));

		// P2-5: 引号内含 ']'、>64 项与跨行嵌套未闭合数组
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText("token=[\"a]b\",\"s3cr3tVal"));
		StringBuilder arr70 = new StringBuilder("token=[");
		for (int i = 0; i < 70; i++) {
			if (i > 0) {
				arr70.append(',');
			}
			arr70.append("\"v").append(i).append('"');
		}
		arr70.append(",\"s3cr3tVal");
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText(arr70.toString()));
		Assertions.assertEquals("token=[***", LogContext.maskSensitiveText("token=[\"a\",\n[\"s3cr3t"));
		Assertions.assertEquals("token=[***\nnext=ok", LogContext.maskSensitiveText("token=[\"a\",\n[\"s3cr3t\nnext=ok"));
		Assertions.assertEquals("tokens=[***\nnext=ok", LogContext.maskSensitiveText("tokens=[\"s1\",\nnext=ok"));
		Assertions.assertEquals("token=[***], playerId=10086", LogContext.maskSensitiveText("token=[1,2], playerId=10086"));

		// P2-7: JWT 下划线前缀
		Assertions.assertEquals("tok_***",
				LogContext.maskSensitiveText("tok_eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N"));
		Assertions.assertEquals("jwt_***",
				LogContext.maskSensitiveText("jwt_eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N"));
	}

	@Test
	public void testRound48UnclosedInnerArrayAndMultiChallengeAuth() {
		// P1-1: 外层未闭合但末尾元素为已闭合内层数组或尾逗号
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"SECRET987654\"]"));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"a\",\"SECRET987654\"]"));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"a\"],[\"SECRET987654\"]"));
		Assertions.assertEquals("tokens=[***", LogContext.maskSensitiveText("tokens=[[\"a\",\"SECRET987654\"],"));
		Assertions.assertEquals("{\"tokens\":[***", LogContext.maskSensitiveText("{\"tokens\":[[\"a\",\"SECRET987654\"]}"));
		Assertions.assertEquals("authorization=[***",
				LogContext.maskSensitiveText("authorization=[[\"Bearer SECRET987654\"],[\"Basic OTHER\"]"));
		Assertions.assertEquals("tokens=[***], playerId=10086",
				LogContext.maskSensitiveText("tokens=[[\"a\"]], playerId=10086"));

		// P2-3: Authorization 头内逗号分隔多 challenge 凭据且保留非 scheme 业务字段
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: Bearer SUPERSECRET987654, Basic OTHERSECRET12345"));
		Assertions.assertEquals("Authorization: ***, playerId=10086",
				LogContext.maskSensitiveText("Authorization: Bearer SUPERSECRET987654, Digest username=\"u\", response=\"SECRET2\", playerId=10086"));
		Assertions.assertEquals("Authorization: Bearer ***, playerId=10086",
				LogContext.maskSensitiveText("Authorization: Bearer SUPERSECRET987654, playerId=10086"));
	}

	@Test
	public void testRound49UnicodeAtPrefilterSanitizeUrlAndAuthChallenges() {
		// P1-1: \\u0040 / \\\\u0040 预过滤、maskSensitiveText 与 sanitizeUrlForLog
		Assertions.assertTrue(LogContext.mayContainSensitiveData("https://admin:s3cr3t99\\u0040example.com"));
		Assertions.assertTrue(LogContext.mayContainSensitiveData("https://admin:s3cr3t99\\U0040example.com"));
		Assertions.assertEquals("https://admin:***\\u0040example.com",
				LogContext.maskSensitiveText("https://admin:s3cr3t99\\u0040example.com"));
		Assertions.assertEquals("redis://:***\\u0040redis.local:6379",
				LogContext.maskSensitiveText("redis://:s3cr3t99\\u0040redis.local:6379"));
		Assertions.assertEquals("https:\\u002f\\u002fadmin:***\\u0040example.com",
				LogContext.maskSensitiveText("https:\\u002f\\u002fadmin:s3cr3t99\\u0040example.com"));
		Assertions.assertEquals("https://admin:***\\\\u0040example.com",
				LogContext.maskSensitiveText("https://admin:s3cr3t99\\\\u0040example.com"));
		Assertions.assertEquals("https://***\\u0040example.com/api",
				LogContext.sanitizeUrlForLog("https://admin:s3cr3t99\\u0040example.com/api?token=abc"));
		Assertions.assertEquals("https://***\\\\u0040example.com/api",
				LogContext.sanitizeUrlForLog("https://admin:s3cr3t99\\\\u0040example.com/api?token=abc"));

		// P2-2: HOBA / SCRAM-SHA-* 与多 Challenge 自定义 Scheme（防误伤）
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: Bearer tok123456, CustomScheme tok999999"));
		Assertions.assertEquals("Authorization: SCRAM-SHA-256 ***",
				LogContext.maskSensitiveText("Authorization: SCRAM-SHA-256 sid=abc, data=tok999999"));
		Assertions.assertEquals("Authorization: SCRAM-SHA-1 ***",
				LogContext.maskSensitiveText("Authorization: SCRAM-SHA-1 sid=abc, data=tok999999"));
		Assertions.assertEquals("Authorization: HOBA ***",
				LogContext.maskSensitiveText("Authorization: HOBA result=\"tok999999\""));
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: CustomA tok123456, CustomB tok999999"));
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: CustomA tok123456, Bearer tok999999"));
		Assertions.assertEquals("Authorization: ***, traceId=req123456",
				LogContext.maskSensitiveText("Authorization: CustomA tok123456, traceId=req123456"));
		Assertions.assertEquals("Authorization: Bearer ***, userId 10086",
				LogContext.maskSensitiveText("Authorization: Bearer tok123456, userId 10086"));
		Assertions.assertEquals("Authorization: SCRAM-SHA-256 ***, playerId=10086",
				LogContext.maskSensitiveText("Authorization: SCRAM-SHA-256 sid=abc, playerId=10086"));
	}

	@Test
	public void testRound50ScramPlusVapidSignatureAndMultilineQuotedBracket() {
		// P1-2: SCRAM-SHA-*-PLUS / Vapid / Signature 与防误伤
		Assertions.assertEquals("Authorization: SCRAM-SHA-256-PLUS ***",
				LogContext.maskSensitiveText("Authorization: SCRAM-SHA-256-PLUS data=c2VjcmV0MTIz, sid=abc999"));
		Assertions.assertEquals("Authorization: SCRAM-SHA-1-PLUS ***",
				LogContext.maskSensitiveText("Authorization: SCRAM-SHA-1-PLUS data=c2VjcmV0MTIz, sid=abc999"));
		Assertions.assertEquals("Authorization: ***",
				LogContext.maskSensitiveText("Authorization: Bearer tok111, SCRAM-SHA-256-PLUS data=c2VjcmV0MTIz, sid=abc999"));
		Assertions.assertEquals("Authorization: Vapid ***",
				LogContext.maskSensitiveText("Authorization: Vapid t=zzz999888, k=BEl62iUYgSECRET999"));
		Assertions.assertEquals("Authorization: Signature ***",
				LogContext.maskSensitiveText("Authorization: Signature keyId=\"rsa-1\", algorithm=\"rsa-sha256\", signature=\"SECRET_LEAK_999\""));
		Assertions.assertEquals("Authorization: Vapid ***, playerId=10086",
				LogContext.maskSensitiveText("Authorization: Vapid t=zzz999888, playerId=10086"));
		Assertions.assertEquals("Authorization: Signature ***, traceId=req999",
				LogContext.maskSensitiveText("Authorization: Signature keyId=\"rsa-1\", traceId=req999"));

		// P1-3: 多行未闭合列表含引号内 ']' 完整脱敏且不误伤闭合数组
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[\n  \"aaa\",\n  \"x]y\",\n  \"SECRET_LEAK_999"));
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[\n  \"aaa\",\n  \"x\\\"]y\",\n  \"SECRET_LEAK_999"));
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[\n  \"x]y\",\n  \"SECRET_LEAK_999"));
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[\"x]y\",\n  \"SECRET_LEAK_999"));
		Assertions.assertEquals("tokens=[***\nnext=ok",
				LogContext.maskSensitiveText("tokens=[\n  \"aaa\",\n  \"x]y\",\n  \"SECRET_LEAK_999\nnext=ok"));
		Assertions.assertEquals("[INFO] tokens=[***",
				LogContext.maskSensitiveText("[INFO] tokens=[\"x]y\",\n  \"SECRET_LEAK_999"));
		Assertions.assertEquals("tokens=[\n  \"***\"\n]",
				LogContext.maskSensitiveText("tokens=[\n  \"x]y\",\n  \"SECRET_LEAK_999\"\n]"));
	}

	@Test
	public void testRound51QuotedAuthJsonCookieNestedBracketU0040BlankLinesAndPemU000a() {
		// P1-1: 引号包裹 Auth 凭据
		Assertions.assertEquals("Authorization: Bearer ***",
				LogContext.maskSensitiveText("Authorization: Bearer \"mySecretTok123\""));
		Assertions.assertEquals("Authorization: Basic ***",
				LogContext.maskSensitiveText("Authorization: Basic \"dXNlcjpwYXNzMTIz\""));
		Assertions.assertEquals("Authorization: Token ***",
				LogContext.maskSensitiveText("Authorization: Token \"mySecretTok123\""));
		Assertions.assertEquals("Authorization: Bearer ***, playerId=10086",
				LogContext.maskSensitiveText("Authorization: Bearer \"mySecretTok123\", playerId=10086"));
		Assertions.assertEquals("{\"Authorization\": \"Bearer ***\"}",
				LogContext.maskSensitiveText("{\"Authorization\": \"Bearer mySecretTok123\"}"));

		// P1-2: 键值型 JSON Cookie（含 4KB 大对象防 JDK StackOverflowError 验证）
		Assertions.assertEquals("Cookie: ***",
				LogContext.maskSensitiveText("Cookie: data={\"k\":\"mySecretObj1\"}"));
		Assertions.assertEquals("Cookie: ***",
				LogContext.maskSensitiveText("Cookie: data={\"k\":[\"mySecretCookieArr\"]}"));
		Assertions.assertEquals("Cookie: ***",
				LogContext.maskSensitiveText("Cookie: a={\"x\":\"mySecretC1\"; b=mySecretC2"));
		String largeJsonCookie = "Cookie: data={\"k\":\"" + "a".repeat(4096) + "\"}";
		Assertions.assertEquals("Cookie: ***", LogContext.maskSensitiveText(largeJsonCookie));

		// P1-3: 未闭合嵌套列表含引号内 ']'
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[[\"a]b\"], \"mySecret1\""));
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[[\"a]b\"], \"mySecret1\",\n \"mySecret2\""));
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[['a]b'], 'mySecret1',\n 'mySecret2'"));
		Assertions.assertEquals("tokens=[***\nnext=ok",
				LogContext.maskSensitiveText("tokens=[[\"a]b\"], \"mySecret1\",\n \"mySecret2\"\nnext=ok"));

		// P1-4: 双层编码 URL \u0040 / \\u0040
		Assertions.assertEquals("https%253a%252f%252fuser%253a***\\u0040example.com",
				LogContext.maskSensitiveText("https%253a%252f%252fuser%253amySecretPass\\u0040example.com"));
		Assertions.assertEquals("https%253a%252f%252fuser%253a***\\\\u0040example.com",
				LogContext.maskSensitiveText("https%253a%252f%252fuser%253amySecretPass\\\\u0040example.com"));

		// P2-6: 空行续行 & PEM \u000a
		Assertions.assertEquals("tokens=[***",
				LogContext.maskSensitiveText("tokens=[\"mySecret1\",\n\n \"mySecret2\""));
		Assertions.assertEquals("tokens=[***\nnext=ok",
				LogContext.maskSensitiveText("tokens=[\n\n \"mySecret1\",\n\n \"mySecret2\"\nnext=ok"));
		Assertions.assertEquals("-----BEGIN RSA PRIVATE KEY-----***",
				LogContext.maskSensitiveText("-----BEGIN RSA PRIVATE KEY-----\\u000aMIIEpAIBAAKCAQEAmySecretPemU000a"));
		Assertions.assertEquals("-----BEGIN RSA PRIVATE KEY-----***\\u000anext=ok",
				LogContext.maskSensitiveText("-----BEGIN RSA PRIVATE KEY-----\\u000aMIIEpAIBAAKCAQEAmySecret\\u000anext=ok"));
	}
}
