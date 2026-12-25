package cn.game.core.net.rpc.vertx;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.execute.TaskNotExecutedException;
import cn.game.core.net.message.AbstractMessageHandlerService;
import cn.game.core.net.process.Processor;
import cn.game.core.net.rpc.RPCService;
import cn.game.core.net.rpc.RPCServiceImpl;
import cn.game.core.net.transport.Command;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.util.ExceptionHelper;
import cn.game.util.GameUtil;
import cn.game.util.ServerType;
import cn.game.util.log.LogContext;
import cn.game.protocol.manual.ErrorMsgEnum;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.ReplyFailure;

/**    
 * 注意不要处理阻塞逻辑
 * 2025年1月23日 16:39:11
 * @author SYQ
 * @param <T>
 */
public class VertxRPCService<T> extends AbstractMessageHandlerService implements RPCService<T> {
	private static final Logger LOGGER = LoggerFactory.getLogger(VertxRPCService.class);
	private RPCServiceImpl<T> rpcService;

	public VertxRPCService(T wrappedService, String serverId, ServerType serverType, Processor processor) {
		super(serverId, serverType, processor);
		this.rpcService = new RPCServiceImpl<>(wrappedService, serverId, serverType);
	}

	private static String sanitizeTraceHeader(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		StringBuilder sb = new StringBuilder(Math.min(raw.length(), 128));
		for (int i = 0; i < raw.length() && sb.length() < 128; i++) {
			char c = raw.charAt(i);
			if (c >= 0x20 && c != 0x7F) {
				sb.append(c);
			}
		}
		String clean = sb.toString().trim();
		return clean.isEmpty() ? null : clean;
	}

	@Override
	public void handleMessage(Message<Object> message) {
		Object body = message != null ? message.body() : null;
		if (!(body instanceof Command command)) {
			log.error("Invalid RPC payload type: {}", body != null ? body.getClass().getName() : "null");
			if (message != null) {
				message.fail(ReplyFailure.ERROR.toInt(), "Invalid RPC payload");
			}
			return;
		}
		long objectId = command.getObjectId();
		String traceId = message.headers().get(LogContext.HDR_TRACE_ID);
		String cleanedTraceId = sanitizeTraceHeader(traceId);
		String effectiveTraceId = cleanedTraceId != null ? cleanedTraceId : LogContext.newTraceId();
		String headerPlayerId = message.headers().get(LogContext.HDR_PLAYER_ID);
		String headerAccountId = message.headers().get(LogContext.HDR_ACCOUNT_ID);
		String headerServerId = message.headers().get(LogContext.HDR_SERVER_ID);
		String normHeaderPlayerId = (headerPlayerId != null && !headerPlayerId.isBlank()) ? headerPlayerId.trim() : null;
		String effectivePlayerId = objectId > 0 ? Long.toString(objectId) : normHeaderPlayerId;
		String effectiveAccountId = (objectId > 0 && normHeaderPlayerId != null && !normHeaderPlayerId.equals(effectivePlayerId))
				? null : headerAccountId;
		String effectiveServerId = (headerServerId != null && !headerServerId.isBlank())
				? headerServerId
				: ServerContext.getInstance().getServerId();
		String rpcMsgName = command.getClassName() + "." + command.getMethodName();
		String replyAddress = message.replyAddress();

		if (log.isDebugEnabled()) {
			try (LogContext.Scope debugScope = LogContext.replaceFromHeaders(
					effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, null, rpcMsgName)) {
				log.debug("Received RPC command: {}, objectId: {}, replyAddress: {}, traceId: {}", rpcMsgName, objectId, replyAddress,
						effectiveTraceId);
			}
		}
		// 回复 Promise 在入队之前建立，未执行拒绝与实际业务结果共用一个终态出口。
		Promise<Object> promise = Promise.promise();
		// 业务 Future 的失败也进入同一出口，须以本次调用的开始事实判定拒绝归属。
		AtomicBoolean invocationStarted = new AtomicBoolean();
		promise.future().onComplete(r -> {
			try (LogContext.Scope logScope = LogContext.replaceFromHeaders(effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, null, rpcMsgName)) {
				if (r.failed() || r.cause() != null || r.result() instanceof Exception) {
					if (r.cause() != null) {
						LogicException cause = ExceptionHelper.findCause(r.cause(), LogicException.class);
						if (cause != null) {
							DeliveryOptions replyOptions = new DeliveryOptions(VxHolder.universalOptions)
									.addHeader(LogContext.HDR_TRACE_ID, effectiveTraceId);
							message.reply(cause, replyOptions);
						} else {
							log.error("Error invoking RPC method: object={}, command={}\n{}", objectId, rpcMsgName,
									LogContext.formatMaskedThrowable(r.cause()));
							int code = !invocationStarted.get() && r.cause() instanceof TaskNotExecutedException
									? ErrorMsgEnum.system_overload.getId() : ReplyFailure.ERROR.toInt();
							String causeMsg = r.cause().getMessage();
							message.fail(code, causeMsg != null ? LogContext.maskSensitiveText(causeMsg) : "");
						}
					} else {
						String errString = "";
						if (r.result() instanceof Exception ex) {
							log.warn("Error invoking RPC method: object={}, command={}\n{}", objectId, rpcMsgName,
									LogContext.formatMaskedThrowable(ex));
							errString = ex.getMessage() != null ? LogContext.maskSensitiveText(ex.getMessage()) : "";
						}
						message.fail(ReplyFailure.ERROR.toInt(), errString);
					}
				} else {
				    DeliveryOptions deliveryOptions = new DeliveryOptions(VxHolder.universalOptions).addHeader(LogContext.HDR_TRACE_ID, effectiveTraceId);
					message.reply(r.result(), deliveryOptions);
					if (ServerContext.getInstance().getRunMode().isTest()) {
						// 发送成功后的确认
						LOGGER.debug("VertxRPCService回复发送成功: replyAddress={}, traceId={}", replyAddress, effectiveTraceId);
						// 验证发送状态
						final LogContext.Snapshot timerSnap = LogContext.capture();
						vertx.setTimer(500, id -> {
							try (LogContext.Scope timerScope = timerSnap.attach()) {
								LOGGER.debug("VertxRPCService回复发送后验证(500ms): replyAddress={}, traceId={}, 集群节点数={}", replyAddress, effectiveTraceId, VxHolder.getClusterNodeCount());
							}
						});
					}
				}
			}
		});
		processor.processAsync(objectId, () -> {
			invocationStarted.set(true);
			Object result;
			try (LogContext.Scope logScope = LogContext.replaceFromHeaders(effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, null, rpcMsgName)) {
				try {
					result = invokeCommand(command);
				} catch (Throwable e) {
					result = new RPCServiceImpl.RPCException("Error invoking RPC method", e);
				}
				rpcService.handleResult(result, promise);
			}
		}, true).onFailure(promise::tryFail);
	}

	/**
	 * 调用已解析的业务命令，默认沿用既有服务查找与反射入口。
	 * @param command 请求中的业务方法与参数
	 * @return 业务结果或异步结果
	 * @throws Exception 业务查找或执行失败
	 */
	protected Object invokeCommand(Command command) throws Exception {
		return rpcService.invokeWithCache(command);
	}

	@Override
	public void initConsumer(Handler<Message<Object>> handler) {
		vertx.eventBus().consumer(VxHolder.rpcServiceAddr(rpcService.serverId), handler);
		if (serverType != null) {
			vertx.eventBus().consumer(VxHolder.rpcServiceAddr(rpcService.serverType), handler);
		}
	}
}
