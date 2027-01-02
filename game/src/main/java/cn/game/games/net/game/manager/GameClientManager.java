package cn.game.games.net.game.manager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.lang3.time.StopWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.base.ServerContext;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLogoutPush_01100030;
import cn.game.protocol.protobuf.ServerMsg.GamePlayerOnlinePush_7d000010;
import cn.game.util.Config;
import cn.game.util.ServerType;
import io.vertx.core.Future;
import io.vertx.core.Promise;

public class GameClientManager {
	private static Logger log = LoggerFactory.getLogger(GameClientManager.class);
	/* 客户端管理唯一实例 */
	private static GameClientManager instance = new GameClientManager();

	/** sessionId */
	private ConcurrentMap<String, GameClient> clients = new ConcurrentHashMap<>();
	/** playerId */
	private ConcurrentMap<Long, GameClient> players = new ConcurrentHashMap<>();

	private ConcurrentMap<String, GameClient> connections = new ConcurrentHashMap<>();

	public static GameClientManager getInstance() {
		return instance;
	}

	public GameClient getGameClient(String sessionId) {
		return this.clients.get(sessionId);
	}

	public GameClient getGameClientByPlayer(long playerId) {
		return this.players.get(playerId);
	}

	public GameClient getGameClientByConnection(String connectionId) {
		return this.connections.get(connectionId);
	}

	public void addGameClientSession(GameClient gameClient) {
		clients.put(gameClient.getSessionId(), gameClient);
		log.info("addGameClientSession " + gameClient.toDetailString());
	}

	/** 
	 * 删除一个 GameClient，推送服务端主动下线通知 {@code PlayerLogoutPush_01100030} 并立即关闭底层连接（用于停服、超时、GM 踢人、异地顶号等服务端主动断连场景）。
	 * @param gameClient 客户端连接
	 * @param logoutType 退出原因
	 */
	public void removeGameClient(GameClient gameClient, LogoutType logoutType) {
		detachGameClient(gameClient, logoutType);
		gameClient.sendProtocol(PlayerLogoutPush_01100030.getDefaultInstance());
		gameClient.close();
	}

	/**
	 * 仅从路由表（session / player / connection）摘除会话引用，不推踢人包且不立即关闭底层连接；
	 * 供玩家主动退出在落盘完成后发送 {@code PlayerLogoutResponse_01000004} 再关闭通道。
	 */
	private void detachGameClient(GameClient gameClient, LogoutType logoutType) {
		log.info("removeGameClient LogoutType:" + logoutType + " " + gameClient.toDetailString());
		if (gameClient.getSessionId() != null) {
			GameClient gameClient2 = clients.get(gameClient.getSessionId());
			if (gameClient2 != null && gameClient2 == gameClient) {
				clients.remove(gameClient.getSessionId());
			}
		} else {
			log.warn("clients(size={}) remove client[{}] unusual, gameClient.getSessionId() is null ", clients.size(), gameClient.toDetailString());
		}
		if (gameClient.getPlayerId() > 0) {
			GameClient gameClient2 = players.get(gameClient.getPlayerId());
			if (gameClient2 != null && gameClient2 == gameClient) {
				players.remove(gameClient.getPlayerId());
			}
		}
		if (gameClient.getChannel() != null) {
			connections.remove(gameClient.getChannel().binaryHandlerID(), gameClient);
		}
	}

	public void addGameClientPlayer(GameClient gameClient) {
		if (gameClient.getPlayerId() > 0) {
			players.put(gameClient.getPlayerId(), gameClient);
			log.info("addGameClientPlayer " + gameClient.toDetailString());
		} else {
			log.warn("addGameClientPlayer playerId is 0, gameClient: " + gameClient.toDetailString());
		}
	}

	public void addGameClientConnection(String id, GameClient gameClient) {
		connections.put(id, gameClient);
		log.info("addGameClientConnection " + gameClient.toDetailString());
	}

	public GameClient removeGameClientConnection(String id) {
		log.info("removeGameClientConnection id: " + id);
		if (id == null) {
			return null;
		}
		return connections.remove(id);
	}

	/**
	 * 玩家主动发起 {@code PlayerLogoutRequest_01000003} 退出：
	 * 先标记登出态并从路由表摘除连接，随后执行完整落盘与清理；底层通道留待调用方在落盘完成后发送 {@code PlayerLogoutResponse_01000004} 再关闭。
	 *
	 * @param gameClient 发起主动退出的客户端连接
	 * @return 落库清理终态凭证
	 */
	public Future<?> logoutClientRequest(GameClient gameClient) {
		long playerId = gameClient.getPlayerId();
		log.info("GameClient[{}]start client-requested logout", gameClient.toDetailString());
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player != null && player.getGameClient() != null && player.getGameClient() != gameClient) {
			log.info("Skip stale client-requested logout: playerId={} already rebound to newer GameClient", playerId);
			detachGameClient(gameClient, LogoutType.ClientRequest);
			return Future.succeededFuture();
		}
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(playerId)) {
			log.warn("Frozen player client-requested logout deferred: disconnect only without setting isIslogouting or persisting playerId={}",
					playerId);
			if (player != null) {
				player.setOnline(false);
			}
			detachGameClient(gameClient, LogoutType.ClientRequest);
			return Future.succeededFuture();
		}
		if (player != null) {
			player.setIslogouting(true);
		}
		detachGameClient(gameClient, LogoutType.ClientRequest);
		broadcastOnlineToOtherServer(playerId, false, null);
		return PlayerHelper.logout(playerId, 0L, null);
	}

	/**
	 * 玩家退出，清除缓存，保存数据
	 * @param gameClient 客户端连接
	 * @param logoutType 登出原因
	 * @return 落库清理终态凭证
	 */
	public Future<?> logout(GameClient gameClient, LogoutType logoutType) {
		return logout(gameClient, logoutType, 0L, null);
	}

	public Future<?> logout(GameClient gameClient, LogoutType logoutType, long saveTimeout, TimeUnit timeoutUnit) {
		long playerId = gameClient.getPlayerId();
		log.info("GameClient[{}]start logout", gameClient.toDetailString());
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player != null && player.getGameClient() != null && player.getGameClient() != gameClient) {
			log.info("Skip stale GameClient logout (type={}): playerId={} already rebound to newer GameClient",
					logoutType, playerId);
			detachGameClient(gameClient, logoutType);
			gameClient.close();
			return Future.succeededFuture();
		}
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(playerId)) {
			log.warn("Frozen player logout (type={}) deferred: disconnect only without setting isIslogouting or persisting playerId={}",
					logoutType, playerId);
			if (player != null) {
				player.setOnline(false);
			}
			removeGameClient(gameClient, logoutType);
			if (isStrictEvictionLogout(logoutType)) {
				return Future.failedFuture(buildFrozenLogoutFailure(playerId));
			}
			return Future.succeededFuture();
		}
		if (player != null) {
			player.setIslogouting(true);
		}
		removeGameClient(gameClient, logoutType);
		broadcastOnlineToOtherServer(playerId, false, null);
		return PlayerHelper.logout(playerId, saveTimeout, timeoutUnit, isStrictEvictionLogout(logoutType));
	}

	/**
	 * 玩家退出（即使网络连接已先一步断开移除，只要玩家实例仍驻留内存，仍须走完整落盘与独立表排空清理，防止跨节点迁移读旧库）。
	 * @param playerId 玩家 ID
	 * @return 落盘与清理完成凭证
	 */
	public Future<?> logout(long playerId, LogoutType logoutType) {
		return logout(playerId, logoutType, 0L, null);
	}

	public Future<?> logout(long playerId, LogoutType logoutType, long saveTimeout, TimeUnit timeoutUnit) {
		GameClient gameClient = getGameClientByPlayer(playerId);
		if (gameClient != null) {
			return logout(gameClient, logoutType, saveTimeout, timeoutUnit);
		}
		Player resident = PlayerManager.getInstance().getPlayer(playerId);
		if (resident != null) {
			if (cn.game.games.net.game.helper.PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(playerId)) {
				log.warn("Frozen resident logout (type={}) deferred: keep resident without setting isIslogouting or persisting playerId={}",
						logoutType, playerId);
				resident.setOnline(false);
				if (isStrictEvictionLogout(logoutType)) {
					return Future.failedFuture(buildFrozenLogoutFailure(playerId));
				}
				return Future.succeededFuture();
			}
			resident.setIslogouting(true);
			broadcastOnlineToOtherServer(playerId, false, null);
			return PlayerHelper.logout(playerId, saveTimeout, timeoutUnit, isStrictEvictionLogout(logoutType));
		}
		return Future.succeededFuture();
	}

	public void checkClient() {
//			log.info("client session size : " + clients.size());
//			log.info("client players size : " + players.size());
//			log.info("client connections size : " + connections.size());
		if (clients.size() != players.size() || clients.size() != connections.size()) {
			log.warn("客户端连接管理异常,clients[{}]players[{}]connections[{}]", clients.size(), players.size(), connections.size());
		}
		List<GameClient> idletimeouts = new ArrayList<>();

		Iterator<GameClient> it = clients.values().iterator();
		GameClient gameClient;
		while (it.hasNext()) {
			gameClient = it.next();
//			idletimeouts.add(gameClient);
			if (gameClient.isIdleTimeOut(Config.lastRecvPacketTime)) {
				idletimeouts.add(gameClient);
			}
		}

		for (GameClient gc : idletimeouts) {
			try {
				log.warn("{}start logout by timeout", gc);
				ServerContext.getInstance().getProcessor().process(gc.getPlayerId(), () -> {
					logout(gc, LogoutType.Timeout);
//					log.info("{}logout by timeout", gc);
				});

			} catch (Exception e) {
				log.error("GameClient : " + gc + "logout failed", e);
			}
		}
//			idletimeouts.clear();
	}

	/**
	 * 同步持久化所有活跃及断线驻留玩家的数据，一般用在服务器关闭时。
	 */
	public void storeAllPlayers() {
		storeAllPlayers(Config.shutdownWaitTimeSeconds);
	}

	/**
	 * 在指定总时间预算内同步持久化所有活跃及断线驻留玩家的数据，保证停服流程受共享截止线约束。
	 *
	 * @param maxWaitSeconds 最大总等待秒数
	 */
	public void storeAllPlayers(long maxWaitSeconds) {
		final long overallTimeoutSec = Math.max(1L, maxWaitSeconds);
		final long perLogoutTimeoutSec = Math.max(1L, Math.min(10L, Math.max(1L, overallTimeoutSec / 3L)));
		final long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(overallTimeoutSec);

		java.util.LinkedHashSet<Long> targetPlayerIds = new java.util.LinkedHashSet<>();
		for (Long pid : players.keySet()) {
			if (pid != null && pid > 0L && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(pid)) {
				targetPlayerIds.add(pid);
			}
		}
		for (Long pid : PlayerManager.getInstance().getAllPlayer().keySet()) {
			if (pid != null && pid > 0L && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(pid)) {
				targetPlayerIds.add(pid);
			}
		}
		final List<Long> snapshot = new ArrayList<>(targetPlayerIds);
		final int total = snapshot.size();

		StopWatch watch = new StopWatch();
		watch.start();

		if (total == 0) {
			log.info("Store GameClient Total Size : [0] usedTime[0]ms, finished=0/0");
			return;
		}

		final int maxConcurrent = 8;
		final Semaphore semaphore = new Semaphore(maxConcurrent);

		AtomicInteger finished = new AtomicInteger(0);
		AtomicInteger succeeded = new AtomicInteger(0);
		AtomicInteger timeouts = new AtomicInteger(0);
		AtomicInteger failed = new AtomicInteger(0);

		Promise<Void> allDone = Promise.promise();
		boolean budgetExhausted = false;

		for (int idx = 0; idx < total; idx++) {
			long pid = snapshot.get(idx);
			long remNs = deadlineNs - System.nanoTime();
			if (remNs <= 0L) {
				budgetExhausted = true;
				log.warn("storeAllPlayers: overall budget ({}s) exhausted before scheduling player {} (remaining={})",
						overallTimeoutSec, pid, total - idx);
				break;
			}
			boolean acquired = false;
			final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);
			try {
				acquired = semaphore.tryAcquire(remNs, TimeUnit.NANOSECONDS);
				if (!acquired) {
					budgetExhausted = true;
					log.warn("storeAllPlayers: semaphore acquire timed out within overall budget ({}s) for player {} (remaining={})",
							overallTimeoutSec, pid, total - idx);
					break;
				}
				long playerBudgetSec = Math.max(1L, Math.min(perLogoutTimeoutSec,
						Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(deadlineNs - System.nanoTime()))));
				Future<?> f = PlayerHelper.submitRecovery(
						pid,
						() -> logout(pid, LogoutType.ServerClose, playerBudgetSec, TimeUnit.SECONDS))
						.timeout(playerBudgetSec + 2L, TimeUnit.SECONDS);

				f.onComplete(ar -> {
					if (!completed.compareAndSet(false, true)) {
						return;
					}
					semaphore.release();

					int done = finished.incrementAndGet();
					if (ar.succeeded()) {
						succeeded.incrementAndGet();
					} else if (ar.cause() instanceof java.util.concurrent.TimeoutException) {
						timeouts.incrementAndGet();
						log.warn("storeAllPlayers: logout timeout for player {}", pid);
					} else {
						failed.incrementAndGet();
						log.warn("storeAllPlayers: logout failed for player {}", pid, ar.cause());
					}

					if (done % 50 == 0 || done == total) {
						log.info("storeAllPlayers progress {}/{}", done, total);
					}

					if (done == total && !allDone.future().isComplete()) {
						allDone.tryComplete();
					}
				});
			} catch (Throwable t) {
				if (t instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
				if (completed.compareAndSet(false, true)) {
					if (acquired) {
						semaphore.release();
					}
					int done = finished.incrementAndGet();
					failed.incrementAndGet();
					log.warn("storeAllPlayers: schedule logout failed for player {}", pid, t);
					if (done == total && !allDone.future().isComplete()) {
						allDone.tryComplete();
					}
				}
				if (t instanceof InterruptedException) {
					int unscheduled = total - idx - 1;
					if (unscheduled > 0) {
						log.warn("storeAllPlayers: interrupted while scheduling, stopping early with {} remaining players unscheduled",
								unscheduled);
					}
					break;
				}
			}
		}

		long finalRemMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
		if (!budgetExhausted && finalRemMs > 0L && !allDone.future().isComplete()) {
			try {
				AsyncUtils.await(allDone.future().timeout(finalRemMs, TimeUnit.MILLISECONDS),
						finalRemMs + 1000L, TimeUnit.MILLISECONDS);
			} catch (Exception e) {
				log.warn("storeAllPlayers overall wait ended with {}: finished={}/{} (ok={}, timeout={}, fail={})",
						e.getClass().getSimpleName(), finished.get(), total, succeeded.get(), timeouts.get(), failed.get());
			}
		} else if (!allDone.future().isComplete()) {
			log.warn("storeAllPlayers stopped early due to shutdown budget ({}s): finished={}/{} (ok={}, timeout={}, fail={})",
					overallTimeoutSec, finished.get(), total, succeeded.get(), timeouts.get(), failed.get());
		}
		watch.stop();
		log.info("Store GameClient Total Size : [{}] usedTime[{}]ms, finished={}/{}, ok={}, timeout={}, fail={}", total, watch.getTime(),
				finished.get(), total, succeeded.get(), timeouts.get(), failed.get());
	}

	public void notifyLogoutAllClients() {
		for (GameClient gameClient : clients.values()) {
			try {
				gameClient.sendProtocol(PlayerLogoutPush_01100030.getDefaultInstance());
			} catch (Throwable e) {
				log.warn("notifyLogoutAllClients failed for player {}", gameClient != null ? gameClient.getPlayerId() : 0L, e);
			}
		}
	}

	/** 
	 * 退出所有玩家，一般测试使用。
	 * @param logoutType
	 */
	public void logoutAll(LogoutType logoutType) {
		log.info("All GameClient[{}] start logout, type={}", clients.size(), logoutType);
		cn.game.core.net.process.Processor processor = null;
		if (cn.game.util.SpringContextLoader.getContext() != null) {
			try {
				processor = ServerContext.getInstance().getProcessor();
			} catch (Throwable ignored) {
				processor = null;
			}
		}
		for (GameClient gameClient : clients.values()) {
			if (gameClient == null) {
				continue;
			}
			long pid = gameClient.getPlayerId();
			if (processor != null && pid > 0L) {
				PlayerHelper.submitRecovery(pid, () -> logout(gameClient, logoutType));
			} else {
				logout(gameClient, logoutType);
			}
		}
	}

	private static boolean isStrictEvictionLogout(LogoutType logoutType) {
		return logoutType == LogoutType.LoginOtherServer
				|| logoutType == LogoutType.GMKick
				|| logoutType == LogoutType.ServerClose;
	}

	private static cn.game.games.net.game.helper.PlayerSaveCoordinator.SaveFailure buildFrozenLogoutFailure(long playerId) {
		return cn.game.games.net.game.helper.PlayerSaveCoordinator.shared().createFrozenLogoutFailure(playerId);
	}

	/**
	 * 将消息广播给其他GameServer服务器
	 * @param message
	 *            待广播消息
	 * @param serverIds
	 *            接收消息的服务器id，如果是null，广播给所有的服务器
	 */
	public void broadcastGameServers(Message message, List<String> serverIds) {
//		int msgId = PbProtocol.getInstance().getMsgId(message.getClass().getSimpleName());
		if (serverIds == null || serverIds.isEmpty()) {
			VxHolder.broadcastRemoteServer(ServerType.Game, message);
		} else {
			for (String string : serverIds) {
				VxHolder.sendRemoteServer(string, message);
			}
		}
	}

	/**
	 * 将消息广播给其他CrossServer服务器
	 * @param message
	 *            待广播消息
	 * @param serverIds
	 *            接收消息的服务器id，如果是null，广播给所有的服务器
	 */
	public void broadcastCrossServers(Message message, List<String> serverIds) {
		if (serverIds == null || serverIds.isEmpty()) {
			VxHolder.broadcastRemoteServer(ServerType.Cross, message);
		} else {
			for (String string : serverIds) {
				VxHolder.sendRemoteServer(string, message);
			}
		}
	}

	/**
	 * 将玩家的在线状态广播给其他服务器，暂时广播给所有服务器，以后根据系统，广播给指定服务器
	 * @param playerId
	 * @param online
	 * @param serverIds
	 */
	public void broadcastOnlineToOtherServer(long playerId, boolean online, List<String> serverIds) {
		if (playerId <= 0L) {
			return;
		}
		GamePlayerOnlinePush_7d000010 message = GamePlayerOnlinePush_7d000010.newBuilder()
				.setPlayerId(playerId)
				.setOnline(online)
				.setServerId(ServerContext.getInstance().getServerId())
				.build();
		broadcastGameServers(message, serverIds);
//		broadcastCrossServers(message, serverIds);
//		if (!online) {
//			PlayerManager.getInstance().offline(playerId);
//		}
	}

	public void noticeOne(Object message, Long pId) {
		GameClient gameClient = players.get(pId);
		if (gameClient != null) {
			gameClient.sendProtocol(message);
		}
	}

	public void noticeOne(Object message, Long pId, int errorNum) {
		GameClient gameClient = players.get(pId);
		if (gameClient != null) {
			gameClient.sendProtocol(message, errorNum);
		}
	}

	public boolean isOnline(long playerId) {

		return this.players.get(playerId) != null;
	}

	public int getOnlineCount() {
		return this.players.size();
	}

	public Collection<GameClient> getGameClients() {
		return this.players.values();
	}

	public String sizeStr() {
		int[] sizes = new int[] { clients.size(), players.size(), connections.size() };
		return String.format("GameClientManager: clients[%d], players[%d], connections[%d] ", sizes[0], sizes[1], sizes[2]);
	}

}
