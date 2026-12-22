package cn.game.core.net.vertx;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import cn.game.core.execute.TaskExecutorService;
import cn.game.core.execute.TaskNotExecutedException;
import cn.game.core.net.process.DirectProcessor;
import cn.game.core.net.process.IdVirtualThreadProcessor;
import cn.game.core.net.process.Processor;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcClient;
import cn.game.core.net.rpc.vertx.VertxRPCService;
import cn.game.core.net.transport.Command;
import cn.game.util.ServerType;
import cn.game.util.log.LogContext;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.Message;

/**
 * 验证 {@link VxHolder#withTraceHeaders(DeliveryOptions)} 正确注入追踪头且不污染共享静态选项。
 */
public class VxHolderTraceHeaderTest {

	@Test
	public void testWithTraceHeadersDoesNotMutateSharedOptions() {
		DeliveryOptions base = VxHolder.universalOptions;
		Assertions.assertNull(base.getHeaders());
		// 空 MDC 热路径零分配直接返回原对象
		Assertions.assertSame(base, VxHolder.withTraceHeaders(base));
		Assertions.assertSame(base, VxHolder.withTraceHeaders(null));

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

	@Test
	public void testIdVirtualThreadProcessorPropagatesAndIsolatesLogContext() throws Exception {
		TaskExecutorService executor = new TaskExecutorService();
		IdVirtualThreadProcessor processor = new IdVirtualThreadProcessor(executor);
		try {
			AtomicReference<String> sameEntity = new AtomicReference<>();
			AtomicReference<String> crossEntity = new AtomicReference<>();
			AtomicReference<String> callableCtx = new AtomicReference<>();
			try (LogContext.Scope scope = LogContext.push("1001", "acc_1001", "s1", "tr_vt_1", "0x01", "OriginMsg")) {
				processor.processAsync(1001L, () -> sameEntity.set(snapshotString()), false)
						.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
				processor.processAsync(2002L, () -> crossEntity.set(snapshotString()), false)
						.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
				String res = processor.process(1001L, () -> {
					callableCtx.set(snapshotString());
					return "ok";
				});
				Assertions.assertEquals("ok", res);
			}
			Assertions.assertEquals("tr_vt_1|1001|acc_1001|s1|OriginMsg", sameEntity.get());
			Assertions.assertEquals("tr_vt_1|2002|null|s1|OriginMsg", crossEntity.get());
			Assertions.assertEquals("tr_vt_1|1001|acc_1001|s1|OriginMsg", callableCtx.get());

			// 验证空 MDC 提交时不会反向清空邮箱自带的 player_id
			Assertions.assertNull(LogContext.currentTraceId());
			AtomicReference<String> emptyCallerPlayer = new AtomicReference<>();
			processor.processAsync(3003L, () -> emptyCallerPlayer.set(LogContext.currentPlayerId()), false)
					.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			Assertions.assertEquals("3003", emptyCallerPlayer.get());

			// 验证空 MDC 调用 process(objectId, supplier, mapper) 时 mapper 回调同样挂上 player_id=objectId
			AtomicReference<String> emptyCallerMapperPlayer = new AtomicReference<>();
			String mappedVal = processor.process(3004L, () -> "sup:" + LogContext.currentPlayerId(), res -> {
				emptyCallerMapperPlayer.set(LogContext.currentPlayerId());
				return Future.succeededFuture(res + "|map:" + LogContext.currentPlayerId());
			}).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			Assertions.assertEquals("3004", emptyCallerMapperPlayer.get());
			Assertions.assertEquals("sup:3004|map:3004", mappedVal);

			// 验证任务失败回调日志包含 player_id 与 trace_id（同时覆盖 MailboxProcessor.processTask 内部 WARN 告警）
			Logger procLogger = (Logger) LogManager.getLogger(processor.getClass());
			String mailboxLoggerName = cn.game.core.execute.MailboxProcessor.class.getName();
			Logger mailboxLogger = (Logger) LogManager.getLogger(mailboxLoggerName);
			org.apache.logging.log4j.Level prevMailboxLevel = mailboxLogger.getLevel();
			org.apache.logging.log4j.core.config.Configurator.setLevel(mailboxLoggerName, org.apache.logging.log4j.Level.WARN);
			List<String> captured = new CopyOnWriteArrayList<>();
			List<String> mailboxCaptured = new CopyOnWriteArrayList<>();
			AbstractAppender appender = captureAppender("vt-fail-capture", captured);
			AbstractAppender mailboxAppender = captureAppender("mb-fail-capture", mailboxCaptured);
			procLogger.addAppender(appender);
			mailboxLogger.addAppender(mailboxAppender);
			try {
				try (LogContext.Scope scope = LogContext.push(null, "acc_cb", "s9", "tr_vt_fail", "0x09", "BgTask")) {
					processor.process(4004L, () -> {
						throw new IllegalStateException("vt boom");
					}, false);
				}
				long deadline = System.currentTimeMillis() + 5000;
				while ((captured.isEmpty() || mailboxCaptured.isEmpty()) && System.currentTimeMillis() < deadline) {
					Thread.sleep(20);
				}
			} finally {
				procLogger.removeAppender(appender);
				mailboxLogger.removeAppender(mailboxAppender);
				org.apache.logging.log4j.core.config.Configurator.setLevel(mailboxLoggerName, prevMailboxLevel);
				appender.stop();
				mailboxAppender.stop();
			}
			Assertions.assertFalse(captured.isEmpty(), "expected failure log to be captured");
			Assertions.assertTrue(captured.get(0).contains("tr_vt_fail|4004|acc_cb|s9|BgTask"), captured.get(0));
			Assertions.assertFalse(mailboxCaptured.isEmpty(), "expected MailboxProcessor failure log to be captured");
			Assertions.assertTrue(mailboxCaptured.get(0).contains("tr_vt_fail|4004|acc_cb|s9|BgTask"), mailboxCaptured.get(0));
		} finally {
			executor.close();
		}
	}

	private interface AsyncRpcStubContract {
		Future<Object> callAsync();
	}

	@Test
	public void testRpcClientAsyncFailureRetainsLogContext() throws Exception {
		Promise<Message<Object>> response = Promise.promise();
		RpcClient client = new RpcClient() {
			@Override
			public <T> Future<Message<T>> request(String addr, T message) {
				return request(addr, message, new DeliveryOptions());
			}
			@Override
			@SuppressWarnings({"unchecked", "rawtypes"})
			public <T> Future<Message<T>> request(String addr, T message, DeliveryOptions options) {
				return (Future) response.future();
			}
			@Override
			public <T> void broadcast(String addr, T message) {}
			@Override
			public <T> void broadcast(String addr, T message, DeliveryOptions options) {}
			@Override
			public <T> void send(String addr, T message) {}
			@Override
			public <T> void send(T message) {}
			@Override
			public <T> void fireAndForget(String addr, T message, DeliveryOptions options) {}
			@Override
			public boolean checkAllowSync() { return true; }
		};

		Logger rpcLogger = (Logger) LogManager.getLogger(RpcClient.class);
		List<String> captured = new CopyOnWriteArrayList<>();
		AbstractAppender appender = captureAppender("rpc-client-fail-capture", captured);
		rpcLogger.addAppender(appender);
		try {
			Method method = AsyncRpcStubContract.class.getDeclaredMethod("callAsync");
			Future<?> future;
			try (LogContext.Scope scope = LogContext.push("5005", "acc_rpc", "s5", "tr_rpc_client_1", "0x05", "CallRemote")) {
				future = (Future<?>) client.invoke(CallType.PointToPoint, method, new Object[0], "target.addr", 5005L);
			}
			Assertions.assertNull(LogContext.currentTraceId());
			response.fail(new RuntimeException("rpc timeout"));
			Assertions.assertTrue(future.failed());
		} finally {
			rpcLogger.removeAppender(appender);
			appender.stop();
		}
		Assertions.assertFalse(captured.isEmpty(), "expected RpcClient failure log");
		Assertions.assertTrue(captured.get(0).contains("tr_rpc_client_1|5005|acc_rpc|s5|CallRemote"), captured.get(0));
	}

	@Test
	public void testVertxRpcServiceAsyncAndRejectionLogsIncludeLogContext() {
		Logger svcLogger = (Logger) LogManager.getRootLogger();
		List<String> captured = new CopyOnWriteArrayList<>();
		AbstractAppender appender = captureAppender("rpc-svc-fail-capture", captured);
		svcLogger.addAppender(appender);
		try {
			// 1. 异步业务 Future 在 handleMessage 返回后才失败
			Promise<Object> business = Promise.promise();
			VertxRPCService<Object> asyncSvc = new VertxRPCService<>(null, "s_rpc", ServerType.Cross, new DirectProcessor()) {
				@Override
				protected Object invokeCommand(Command command) {
					return business.future();
				}
			};
			MultiMap headers = MultiMap.caseInsensitiveMultiMap()
					.add(LogContext.HDR_TRACE_ID, "tr_rpc_async")
					.add(LogContext.HDR_PLAYER_ID, "6006")
					.add(LogContext.HDR_ACCOUNT_ID, "acc_6006")
					.add(LogContext.HDR_SERVER_ID, "s6");
			List<Integer> errors = new ArrayList<>();
			Message<Object> msg = mockRpcMessage(headers, errors);
			asyncSvc.handleMessage(msg);
			Assertions.assertTrue(captured.isEmpty());
			business.fail(new RuntimeException("async business boom"));
			Assertions.assertEquals(1, errors.size());
			Assertions.assertEquals(1, captured.size());
			Assertions.assertEquals("tr_rpc_async|6006|acc_6006|s6|example.Service.run", captured.get(0));

			// 2. 外层提交拒绝（TaskNotExecutedException）
			captured.clear();
			errors.clear();
			Processor rejecting = new DirectProcessor() {
				@Override
				public Future<Void> processAsync(long id, Runnable task, boolean fast) {
					return Future.failedFuture(new TaskNotExecutedException(new RejectedExecutionException("full")));
				}
			};
			VertxRPCService<Object> rejectSvc = new VertxRPCService<>(null, "s_rpc", ServerType.Cross, rejecting) {
				@Override
				protected Object invokeCommand(Command command) {
					return Future.succeededFuture("unused");
				}
			};
			rejectSvc.handleMessage(mockRpcMessage(headers, errors));
			Assertions.assertEquals(1, errors.size());
			Assertions.assertEquals(1, captured.size());
			Assertions.assertEquals("tr_rpc_async|6006|acc_6006|s6|example.Service.run", captured.get(0));
		} finally {
			svcLogger.removeAppender(appender);
			appender.stop();
		}
	}

	@Test
	public void testVertxRpcServiceCrossPlayerUsesTargetEntityAndClearsSourceAccount() {
		Logger svcLogger = (Logger) LogManager.getRootLogger();
		List<String> captured = new CopyOnWriteArrayList<>();
		AbstractAppender appender = captureAppender("rpc-cross-player-capture", captured);
		svcLogger.addAppender(appender);
		try {
			AtomicReference<String> insideBusiness = new AtomicReference<>();
			Promise<Object> business = Promise.promise();
			VertxRPCService<Object> crossSvc = new VertxRPCService<>(null, "s_rpc", ServerType.Cross, new DirectProcessor()) {
				@Override
				protected Object invokeCommand(Command command) {
					insideBusiness.set(snapshotString());
					return business.future();
				}
			};
			MultiMap headers = MultiMap.caseInsensitiveMultiMap()
					.add(LogContext.HDR_TRACE_ID, "tr_cross_1")
					.add(LogContext.HDR_PLAYER_ID, "1001")
					.add(LogContext.HDR_ACCOUNT_ID, "acc_1001")
					.add(LogContext.HDR_SERVER_ID, "s1");
			List<Integer> errors = new ArrayList<>();
			// objectId=6006 (mockRpcMessage), headerPlayerId=1001 -> 归属必须为 6006 且清除 acc_1001
			crossSvc.handleMessage(mockRpcMessage(headers, errors));
			Assertions.assertEquals("tr_cross_1|6006|null|s1|example.Service.run", insideBusiness.get());
			business.fail(new RuntimeException("cross player boom"));
			Assertions.assertEquals(1, errors.size());
			Assertions.assertEquals(1, captured.size());
			Assertions.assertEquals("tr_cross_1|6006|null|s1|example.Service.run", captured.get(0));
		} finally {
			svcLogger.removeAppender(appender);
			appender.stop();
		}
	}

	@Test
	public void testVertxRpcServiceReplyPropagatesGeneratedTraceId() {
		AtomicReference<String> insideTraceId = new AtomicReference<>();
		VertxRPCService<Object> svc = new VertxRPCService<>(null, "s_rpc", ServerType.Cross, new DirectProcessor()) {
			@Override
			protected Object invokeCommand(Command command) {
				insideTraceId.set(LogContext.currentTraceId());
				return Future.succeededFuture("ok");
			}
		};
		MultiMap headers = MultiMap.caseInsensitiveMultiMap();
		AtomicReference<DeliveryOptions> replyOptions = new AtomicReference<>();
		@SuppressWarnings("unchecked")
		Message<Object> msg = (Message<Object>) Proxy.newProxyInstance(Message.class.getClassLoader(), new Class<?>[] {Message.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "body" -> new Command("example.Service", "run", new Class<?>[0], new Object[0], 6006L);
					case "headers" -> headers;
					case "replyAddress" -> "test.reply";
					case "reply" -> {
						if (args != null && args.length == 2 && args[1] instanceof DeliveryOptions opts) {
							replyOptions.set(opts);
						}
						yield null;
					}
					case "fail" -> null;
					default -> throw new UnsupportedOperationException(method.getName());
				});

		svc.handleMessage(msg);
		Assertions.assertNotNull(insideTraceId.get());
		Assertions.assertEquals(16, insideTraceId.get().length());
		Assertions.assertNotNull(replyOptions.get());
		Assertions.assertNotNull(replyOptions.get().getHeaders());
		Assertions.assertEquals(insideTraceId.get(), replyOptions.get().getHeaders().get(LogContext.HDR_TRACE_ID));
	}

	@Test
	public void testVertxRpcServiceLogicExceptionReplyPropagatesTraceId() {
		VertxRPCService<Object> svc = new VertxRPCService<>(null, "s_rpc", ServerType.Cross, new DirectProcessor()) {
			@Override
			protected Object invokeCommand(Command command) {
				return Future.failedFuture(new cn.game.core.exception.LogicException(1001));
			}
		};
		MultiMap headers = MultiMap.caseInsensitiveMultiMap().add(LogContext.HDR_TRACE_ID, "tr_logic_err_001");
		AtomicReference<Object> replyBody = new AtomicReference<>();
		AtomicReference<DeliveryOptions> replyOptions = new AtomicReference<>();
		@SuppressWarnings("unchecked")
		Message<Object> msg = (Message<Object>) Proxy.newProxyInstance(Message.class.getClassLoader(), new Class<?>[] {Message.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "body" -> new Command("example.Service", "run", new Class<?>[0], new Object[0], 6006L);
					case "headers" -> headers;
					case "replyAddress" -> "test.reply";
					case "reply" -> {
						replyBody.set(args[0]);
						if (args.length == 2 && args[1] instanceof DeliveryOptions opts) {
							replyOptions.set(opts);
						}
						yield null;
					}
					case "fail" -> null;
					default -> throw new UnsupportedOperationException(method.getName());
				});

		svc.handleMessage(msg);
		Assertions.assertInstanceOf(cn.game.core.exception.LogicException.class, replyBody.get());
		Assertions.assertNotNull(replyOptions.get());
		Assertions.assertNotSame(VxHolder.universalOptions, replyOptions.get());
		Assertions.assertNotNull(replyOptions.get().getHeaders());
		Assertions.assertEquals("tr_logic_err_001", replyOptions.get().getHeaders().get(LogContext.HDR_TRACE_ID));
		Assertions.assertNull(VxHolder.universalOptions.getHeaders());
	}

	@Test
	public void testSanitizeRequestUriStripsQueryFragmentAndCredentials() {
		Assertions.assertNull(VxHolder.sanitizeRequestUri(null));
		Assertions.assertEquals("", VxHolder.sanitizeRequestUri(""));
		Assertions.assertEquals(
				"https://api.weixin.qq.com/sns/jscode2session",
				VxHolder.sanitizeRequestUri("https://api.weixin.qq.com/sns/jscode2session?appid=wx1&secret=sec123&js_code=abc"));
		Assertions.assertEquals(
				"https://example.com/callback",
				VxHolder.sanitizeRequestUri("https://example.com/callback#token=xyz"));
		Assertions.assertEquals(
				"https://***@example.com:8443/api/v1",
				VxHolder.sanitizeRequestUri("https://user:pass123@example.com:8443/api/v1?access_token=tok"));
		Assertions.assertEquals(
				"https://***@api.example.com/v1",
				VxHolder.sanitizeRequestUri("https://user:p@ssw@rd@api.example.com/v1?secret=xyz"));
		Assertions.assertEquals(
				"http://127.0.0.1:8080/health",
				VxHolder.sanitizeRequestUri("http://127.0.0.1:8080/health"));
		Assertions.assertEquals(
				"https://example.com/cb/token=***",
				VxHolder.sanitizeRequestUri("https://example.com/cb/token=secretPathTok123?a=1"));
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testBaseHandlerDispatchMasksSensitiveProtocolDataOnException() {
		cn.game.core.net.socket.handler.BaseHandler handler = new cn.game.core.net.socket.handler.BaseHandler() {
			@Override
			protected void inititialize() {}
			@Override
			protected int getModule() { return 0x01; }
		};
		handler.putInvoker(0x01000001, (client, message) -> {
			throw new IllegalStateException("login dispatch boom");
		});

		cn.game.core.net.client.NetClient client = (cn.game.core.net.client.NetClient) Proxy.newProxyInstance(
				cn.game.core.net.client.NetClient.class.getClassLoader(),
				new Class<?>[] {cn.game.core.net.client.NetClient.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "needProcess" -> true;
					case "sendProtocol" -> null;
					case "toString" -> "TestNetClient";
					default -> null;
				});

		cn.game.core.net.protocol.IProtocol<Object> protocol = (cn.game.core.net.protocol.IProtocol<Object>) Proxy.newProxyInstance(
				cn.game.core.net.protocol.IProtocol.class.getClassLoader(),
				new Class<?>[] {cn.game.core.net.protocol.IProtocol.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "getMsgID" -> 0x01000001;
					case "getSeq" -> 1;
					case "getData" -> new Object() {
						@Override
						public String toString() {
							return "sessionId: \"my secret sid 999\"\naccessToken: \"wx_tok_secret\"\nitemId: 10086";
						}
					};
					default -> null;
				});

		Logger handlerLogger = (Logger) LogManager.getLogger(handler.getClass());
		List<String> messages = new CopyOnWriteArrayList<>();
		AbstractAppender msgAppender = new AbstractAppender("base-handler-mask-capture", null, null, false, Property.EMPTY_ARRAY) {
			@Override
			public void append(LogEvent event) {
				messages.add(event.getMessage().getFormattedMessage());
			}
		};
		msgAppender.start();
		handlerLogger.addAppender(msgAppender);
		try {
			handler.dispatch(client, protocol);
		} finally {
			handlerLogger.removeAppender(msgAppender);
			msgAppender.stop();
		}
		Assertions.assertEquals(1, messages.size());
		String logged = messages.get(0);
		Assertions.assertFalse(logged.contains("my secret sid 999"), logged);
		Assertions.assertFalse(logged.contains("wx_tok_secret"), logged);
		Assertions.assertTrue(logged.contains("sessionId: \"***\""), logged);
		Assertions.assertTrue(logged.contains("accessToken: \"***\""), logged);
		Assertions.assertTrue(logged.contains("itemId: 10086"), logged);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testRunAfterRedisAsyncOperationPropagatesLogContext() throws Exception {
		io.vertx.core.Vertx prevVertx = VxHolder.vertx;
		io.vertx.core.Vertx tempVertx = io.vertx.core.Vertx.vertx();
		VxHolder.vertx = tempVertx;
		try {
			java.util.concurrent.CompletableFuture<String> backing = new java.util.concurrent.CompletableFuture<>();
			org.redisson.api.RFuture<String> redisFuture = (org.redisson.api.RFuture<String>) Proxy.newProxyInstance(
					org.redisson.api.RFuture.class.getClassLoader(),
					new Class<?>[] {org.redisson.api.RFuture.class},
					(proxy, method, args) -> {
						try {
							return method.invoke(backing, args);
						} catch (java.lang.reflect.InvocationTargetException ite) {
							throw ite.getCause();
						}
					});

			Future<String> chained;
			try (LogContext.Scope scope = LogContext.push("7007", "acc_7007", "s7", "tr_redis_async_1", "0x07", "RedisOp")) {
				chained = VxHolder.runAfterRedisAsyncOperation(val -> Future.succeededFuture(
						val + "|" + LogContext.currentTraceId() + "|" + LogContext.currentPlayerId() + "|" + LogContext.currentAccountId()),
						redisFuture);
			}
			Assertions.assertNull(LogContext.currentTraceId());

			Thread bg = new Thread(() -> backing.complete("val"));
			bg.start();
			bg.join();

			String result = chained.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			Assertions.assertEquals("val|tr_redis_async_1|7007|acc_7007", result);
			Assertions.assertNull(LogContext.currentTraceId());
			Assertions.assertNull(LogContext.currentPlayerId());
		} finally {
			VxHolder.vertx = prevVertx;
			tempVertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
	}

	private static String snapshotString() {
		return String.join("|",
				String.valueOf(LogContext.currentTraceId()),
				String.valueOf(LogContext.currentPlayerId()),
				String.valueOf(LogContext.currentAccountId()),
				String.valueOf(LogContext.currentServerId()),
				String.valueOf(LogContext.currentMsgName()));
	}

	private static AbstractAppender captureAppender(String name, List<String> sink) {
		AbstractAppender appender = new AbstractAppender(name, null, null, false, Property.EMPTY_ARRAY) {
			@Override
			public void append(LogEvent event) {
				var ctx = event.getContextData();
				sink.add(String.join("|",
						java.util.Objects.toString(ctx.getValue(LogContext.KEY_TRACE_ID), "null"),
						java.util.Objects.toString(ctx.getValue(LogContext.KEY_PLAYER_ID), "null"),
						java.util.Objects.toString(ctx.getValue(LogContext.KEY_ACCOUNT_ID), "null"),
						java.util.Objects.toString(ctx.getValue(LogContext.KEY_SERVER_ID), "null"),
						java.util.Objects.toString(ctx.getValue(LogContext.KEY_MSG_NAME), "null")));
			}
		};
		appender.start();
		return appender;
	}

	@SuppressWarnings("unchecked")
	private static Message<Object> mockRpcMessage(MultiMap headers, List<Integer> errors) {
		return (Message<Object>) Proxy.newProxyInstance(Message.class.getClassLoader(), new Class<?>[] {Message.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "body" -> new Command("example.Service", "run", new Class<?>[0], new Object[0], 6006L);
					case "headers" -> headers;
					case "replyAddress" -> "test.reply";
					case "fail" -> { errors.add((Integer) args[0]); yield null; }
					case "reply" -> null;
					default -> throw new UnsupportedOperationException(method.getName());
				});
	}
}
