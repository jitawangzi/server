package cn.game.core.net.vertx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.MessageLite.Builder;

import cn.game.core.base.ServerContext;
import cn.game.core.net.client.AbstractNetClient;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.Message;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.spi.cluster.ClusterManager;
import io.vertx.serviceproxy.HelperUtils;
import io.vertx.serviceproxy.ServiceException;

/**
 * 服务器之间的连接客户端
 * 2021年4月9日 下午5:08:02
 * @author SYQ
 */
public class ServerClient extends AbstractNetClient {
	private static final Logger logger = LoggerFactory.getLogger(ServerClient.class);

	private Message<?> message;

	public ServerClient(Message<?> message) {
		this.message = message;
	}

	/**
	 * 读取原始 EventBus 消息的指定 Header 值，供异步执行线程恢复 {@link cn.game.util.log.LogContext}。
	 *
	 * @param name Header 名称
	 * @return 对应值，无消息或不存在时返回 null
	 */
	public String getHeader(String name) {
		return this.message != null && this.message.headers() != null ? this.message.headers().get(name) : null;
	}

	private static String sanitizeTraceId(String raw) {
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
	public void sendProtocol(Object message) {
		String headerTraceId = getHeader(cn.game.util.log.LogContext.HDR_TRACE_ID);
		String rawTraceId = (headerTraceId != null && !headerTraceId.isBlank())
				? headerTraceId.trim()
				: cn.game.util.log.LogContext.currentTraceId();
		String traceId = sanitizeTraceId(rawTraceId);
		String replyAddress = this.message != null ? this.message.replyAddress() : null;

		DeliveryOptions deliveryOptions = (traceId != null && !traceId.isBlank())
				? new DeliveryOptions(VxHolder.universalOptions).addHeader(cn.game.util.log.LogContext.HDR_TRACE_ID, traceId)
				: VxHolder.universalOptions;

		if (message instanceof Builder) {
			message = ((Builder) message).build();
		}

		if (ServerContext.getInstance().getRunMode().isTest()) {
			// 添加发送前日志
			logger.debug("ServerClient准备发送回复: replyAddress={}, traceId={}, messageType={}, thread={}", replyAddress, traceId,
					message != null ? message.getClass().getName() : "null", Thread.currentThread().getName());
		}

		try {
			if (this.message == null) {
				logger.warn("ServerClient.sendProtocol skipped because message is null: traceId={}, messageType={}", traceId,
						message != null ? message.getClass().getName() : "null");
				return;
			}
			if (message instanceof Throwable) {
				String safeDebugInfo = cn.game.util.log.LogContext.maskSensitiveText(
						HelperUtils.generateDebugInfo((Throwable) message).toString());
				this.message.reply(new ServiceException(500, safeDebugInfo), deliveryOptions);
			} else {
				this.message.reply(message, deliveryOptions);
			}

			if (ServerContext.getInstance().getRunMode().isTest()) {
				// 发送成功后的确认
				logger.debug("ServerClient回复发送成功: replyAddress={}, traceId={}", replyAddress, traceId);

				// 验证发送状态
				final cn.game.util.log.LogContext.Snapshot timerSnap = cn.game.util.log.LogContext.capture();
				VxHolder.vertx.setTimer(500, id -> {
					try (cn.game.util.log.LogContext.Scope logScope = timerSnap.attach()) {
						logger.debug("ServerClient回复发送后验证(500ms): replyAddress={}, traceId={}, 集群节点数={}", replyAddress, traceId, VxHolder.getClusterNodeCount());
					}
				});
			}
		} catch (Exception e) {
			logger.error("回复发送失败: replyAddress={}, traceId={}, error={}", replyAddress, traceId,
					cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()), e);
		}
	}

	@Override
	public boolean isActive() {
		return true;
	}

	@Override
	public void sendProtocol(Object message, int errorCode) {
		if (this.message == null) {
			logger.warn("ServerClient.sendProtocol(fail) skipped because message is null: errorCode={}", errorCode);
			return;
		}
		this.message.fail(errorCode, "");
//		throw new UnsupportedOperationException();
	}

	@Override
	public void close() {
		// TODO Auto-generated method stub
		
	}

}
