package cn.game.games.core.vertx;

import java.nio.ByteBuffer;

import org.apache.commons.lang3.tuple.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.TextFormat;

import cn.game.core.base.ServerContext;
import cn.game.core.net.process.Processor;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.vertx.VxHolder;
import cn.game.games.core.GameServerStatus;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.util.HexUtil;
import cn.game.util.SpringContextLoader;
import cn.game.util.log.LoggerType;
import io.netty.buffer.ByteBuf;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.buffer.impl.BufferImpl;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.internal.ContextInternal;

public class WebSocketVerticle extends AbstractVerticle {

	private static final Logger log = LoggerFactory.getLogger(WebSocketVerticle.class);
	protected Logger gamerecvLog = LoggerFactory.getLogger("gamerecvLog");

	private int port = GameServerStatus.getInstance().getServerInfo().getPort();
//	private static int count = 0;

	public WebSocketVerticle() {
	}

	@Override
	public void start() throws Exception {
		log.debug("Starting WebSocketVerticle on thread: " + Thread.currentThread().getName());

		Processor processor = (Processor) SpringContextLoader.getContext().getBean("processor");
		HttpServerOptions serverOptions = new HttpServerOptions().setReusePort(true).setRegisterWebSocketWriteHandlers(true);
		vertx.createHttpServer(serverOptions).webSocketHandler(ws -> {
//			System.out.println("client connected: " + ws.textHandlerID());
//			System.out.println("client connected: " + ws.binaryHandlerID());
			ws.binaryMessageHandler(buffer -> {
				try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
						null, null, ServerContext.getInstance().getServerId(), cn.game.util.log.LogContext.newTraceId(), null, null)) {
					try {
						ContextInternal context = (ContextInternal) VxHolder.vertx.getOrCreateContext();

						int length = buffer.getInt(0);
						int seq = buffer.getInt(4);
						int msgID = buffer.getInt(8);
						Message message = parseMessage(buffer, msgID);
						String msgName = message != null ? message.getClass().getSimpleName() : "null";
						cn.game.util.log.LogContext.updateMessage(HexUtil.toHexString(msgID),
								message != null ? msgName : null);

						String connectionId = ws.binaryHandlerID();
						GameClient client = GameClientManager.getInstance().getGameClientByConnection(connectionId);
						if (client == null) {
							client = new GameClient(ws);
							if (msgID == PbProtocol.PlayerLoginRequest_01000001) {
//							log.debug("客户端创建新session，id ：{}", client.getSessionId());
								GameClientManager.getInstance().addGameClientConnection(ws.binaryHandlerID(), client);

							} else {
								client.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), ErrorMsgEnum.need_login.getId());
								log.warn("session[{}]新连接，但是没有先发登录请求，msgID[{}]", ws, msgID);
								return;
							}
							client.setIp(ws.remoteAddress().host());
						}
						if (client.getPlayerId() > 0) {
							cn.game.util.log.LogContext.updatePlayer(client.getPlayerId(), null, null);
						}
						if (ServerContext.getInstance().getRunMode().isPressure() && ServerContext.getInstance().isPressureDev()) {
							client.sendMessages.putIfAbsent(seq, Pair.of(msgName, System.nanoTime()));
						}

						if (msgID != PbProtocol.PlayerHeartbeatRequest_01000005) {
							if (LoggerType.Net.logger.isInfoEnabled()) {
								Object msgLogValue = message instanceof MessageOrBuilder
										? TextFormat.shortDebugString((MessageOrBuilder) message)
										: message;
								if ((msgID == PbProtocol.PlayerLoginRequest_01000001
										|| msgID == PbProtocol.PlayerReconnecRequest_01000065)
										&& msgLogValue != null) {
									msgLogValue = cn.game.util.log.LogContext.maskSensitiveText(String.valueOf(msgLogValue));
								}
								LoggerType.Net.logger.info("opType[recv]{}msgId[{}]msgName[{}]msgValue[{}]seq[{}]", client,
										HexUtil.toHexString(msgID), msgName, msgLogValue, seq);
							}
						}

						ProtobufProtocol protocol = new ProtobufProtocol(msgID, message, seq);
						client.setLastRecvPacketTime(System.currentTimeMillis());
						processor.process(client, protocol);
					} catch (Exception e) {
						log.warn(ws.binaryHandlerID() + " message parse failed ", e);
//						ws.close();
					}
				}
//				handlerState.addTotalPacketReceived();

			}).textMessageHandler(r -> {
				try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
						null, null, ServerContext.getInstance().getServerId(), cn.game.util.log.LogContext.newTraceId(), null, null)) {
					String preview;
					if (r == null) {
						preview = "null";
					} else {
						int inputEnd = Math.min(r.length(), 32768);
						if (inputEnd < r.length() && Character.isHighSurrogate(r.charAt(inputEnd - 1))) {
							inputEnd--;
						}
						String input = inputEnd < r.length() ? r.substring(0, inputEnd) : r;
						String masked = cn.game.util.log.LogContext.maskSensitiveText(input);
						if (masked.length() > 256) {
							int cut = 256;
							if (Character.isHighSurrogate(masked.charAt(cut - 1))) {
								cut--;
							}
							preview = cn.game.util.log.LogContext.maskTrailingTruncatedUrlUserinfo(masked.substring(0, cut)) + "...";
						} else if (inputEnd < r.length()) {
							preview = cn.game.util.log.LogContext.maskTrailingTruncatedUrlUserinfo(masked) + "...";
						} else {
							preview = masked;
						}
					}
					log.error("not support ws text message len={} preview={}", r != null ? r.length() : 0, preview);
				}
			}).closeHandler(v -> {
				try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
						null, null, ServerContext.getInstance().getServerId(), cn.game.util.log.LogContext.newTraceId(), null, null)) {
					GameClient removed = GameClientManager.getInstance().removeGameClientConnection(ws.binaryHandlerID());
					if (removed != null && removed.getPlayerId() > 0) {
						cn.game.util.log.LogContext.updatePlayer(removed.getPlayerId(), null, null);
						log.info("websocket closed connectionId={}", ws.binaryHandlerID());
					}
				}
			}).exceptionHandler(r -> {
				try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
						null, null, ServerContext.getInstance().getServerId(), cn.game.util.log.LogContext.newTraceId(), null, null)) {
					if (ws != null) {
						GameClient client = GameClientManager.getInstance().getGameClientByConnection(ws.binaryHandlerID());
						if (client != null && client.getPlayerId() > 0) {
							cn.game.util.log.LogContext.updatePlayer(client.getPlayerId(), null, null);
						}
						ws.close();
					}
					if (r instanceof java.net.SocketException && r.getMessage() != null && r.getMessage().contains("Connection reset")) {
						return;
					}
					log.info("ws error", r);
				}
			});
		}).connectionHandler(r -> {
			if (log.isDebugEnabled()) {
				try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
						null, null, ServerContext.getInstance().getServerId(), cn.game.util.log.LogContext.newTraceId(), null, null)) {
					log.debug("websocket connection create success , remoteAddress[{}] threadName[{}] ", r.remoteAddress(),
							Thread.currentThread().getName());
				}
			}
		}).listen(port).onSuccess(r -> {
			log.debug("websocket listen on {} success ", port);
		}).onFailure(e -> {
			log.error("websocket start error : port  " + port, e);
			ServerContext.getInstance().handleStartFail(e);
//			throw new RuntimeException("websocket start error");
		});
	}

	private Message parseMessage(Buffer buffer, int msgID) {
		Buffer protobufSlice = buffer.slice(12, buffer.length());
		if (protobufSlice instanceof BufferImpl) {
			// 获取内部 ByteBuf 实现零拷贝反序列化
			ByteBuf nettyByteBuf = ((BufferImpl) protobufSlice).getByteBuf();
			ByteBuffer nioByteBuffer = nettyByteBuf.nioBuffer();
			return PbProtocol.getInstance().parseFrom(msgID, nioByteBuffer);

		}
		byte[] data = buffer.getBytes(12, buffer.length());
		return PbProtocol.getInstance().parseFrom(msgID, data);

	}

}
