package cn.game.core.net.process;



import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.game.core.base.ServerContext;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.vertx.ServerClient;
import cn.game.util.HexUtil;
import cn.game.util.log.LogContext;

public class MultiThreadProcessor extends AbstractProcessor {

	private static ExecutorService executorService = Executors.newFixedThreadPool(64);


	public MultiThreadProcessor() {
	}

	@Override
	public void process(final NetClient netClient, final IProtocol<?> protocol) {
		final String headerTraceId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_TRACE_ID) : null;
		final String effectiveTraceId = (headerTraceId != null && !headerTraceId.isBlank())
				? headerTraceId.trim()
				: (LogContext.currentTraceId() != null ? LogContext.currentTraceId() : LogContext.newTraceId());
		final String headerPlayerId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_PLAYER_ID) : null;
		final String effectivePlayerId = (headerPlayerId != null && !headerPlayerId.isBlank())
				? headerPlayerId
				: (netClient != null && netClient.getPlayerId() > 0 ? Long.toString(netClient.getPlayerId()) : null);
		final String headerAccountId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_ACCOUNT_ID) : null;
		final String headerServerId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_SERVER_ID) : null;
		final String effectiveServerId = (headerServerId != null && !headerServerId.isBlank())
				? headerServerId
				: ServerContext.getInstance().getServerId();
		final String msgIdHex = protocol != null && protocol.getMsgID() != 0 ? HexUtil.toHexString(protocol.getMsgID()) : null;
		final String msgName = protocol != null && protocol.getData() != null
				? protocol.getData().getClass().getSimpleName()
				: (protocol != null ? protocol.getClass().getSimpleName() : null);
		executorService.execute(() -> {
			try (LogContext.Scope cleanScope = LogContext.emptySnapshot().attach();
					LogContext.Scope logScope = LogContext.pushFromHeaders(
							effectiveTraceId, effectivePlayerId, headerAccountId, effectiveServerId, msgIdHex, msgName)) {
				super.process(netClient, protocol);
			}
		});
	}

	@Override
	public void process(Runnable task) {
		final LogContext.Snapshot callerSnap = LogContext.capture();
		executorService.execute(() -> {
			try (LogContext.Scope logScope = callerSnap.attach()) {
				task.run();
			}
		});
	}

}
