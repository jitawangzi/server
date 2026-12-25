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
	 * 删除一个GameClient
	 * @param gameClient
	 */
	public void removeGameClient(GameClient gameClient, LogoutType logoutType) {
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
			connections.remove(gameClient.getChannel().binaryHandlerID());
		}

		gameClient.sendProtocol(PlayerLogoutPush_01100030.getDefaultInstance());
		gameClient.close();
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
	 * 玩家退出，清除缓存，保存数据
	 * @param gameClient
	 * @return 
	 */
	public Future<?> logout(GameClient gameClient, LogoutType logoutType) {
		long playerId = gameClient.getPlayerId();
		log.info("GameClient[{}]start logout", gameClient.toDetailString());
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player != null) {
			player.setIslogouting(true);
		}
		removeGameClient(gameClient, logoutType);
		broadcastOnlineToOtherServer(playerId, false, null);
		return PlayerHelper.logout(playerId);
	}

	/**
	 * 玩家退出
	 * @param playerId
	 * @return 
	 */
	public Future<?> logout(long playerId, LogoutType logoutType) {
		GameClient gameClient = getGameClientByPlayer(playerId);
		if (gameClient != null) {
			return logout(gameClient, logoutType);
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
	 * 同步持久化所有玩家的数据，一般用在服务器关闭时
	 */
	public void storeAllPlayers() {
		storeAllPlayers(Config.shutdownWaitTimeSeconds);
	}

	/**
	 * 同步持久化所有玩家的数据，受外部停服预算约束。
	 *
	 * @param maxWaitSeconds 总等待预算（秒，至少 1 秒）
	 */
	public void storeAllPlayers(long maxWaitSeconds) {
		final long overallTimeoutSec = Math.max(1L, maxWaitSeconds);
		final long perLogoutTimeoutSec = Math.max(1L, Math.min(10L, overallTimeoutSec / 10L));
		final long overallDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(overallTimeoutSec);

		final List<GameClient> snapshot = new ArrayList<>(players.values());
		final int total = snapshot.size();

		StopWatch watch = new StopWatch();
		watch.start();

		if (total == 0) {
			log.info("Store GameClient Total Size : [0] usedTime[0]ms, finished=0/0");
			return;
		}

		// ===== 限制并发数 =====
		final int maxConcurrent = 8; //
		final Semaphore semaphore = new Semaphore(maxConcurrent);

		AtomicInteger finished = new AtomicInteger(0);
		AtomicInteger succeeded = new AtomicInteger(0);
		AtomicInteger timeouts = new AtomicInteger(0);
		AtomicInteger failed = new AtomicInteger(0);

		Promise<Void> allDone = Promise.promise();

		for (int idx = 0; idx < total; idx++) {
			GameClient gc = snapshot.get(idx);
			long pid = gc.getPlayerId();
			boolean acquired = false;
			final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);
			try {
				long remNs = overallDeadlineNs - System.nanoTime();
				if (remNs <= 0L) {
					log.warn("storeAllPlayers: overall budget ({}s) exhausted before scheduling player {} (remaining={})",
							overallTimeoutSec, pid, total - idx);
					break;
				}
				// 获取许可，受共享停服总预算约束，避免异常任务耗尽许可导致永久阻塞
				if (!semaphore.tryAcquire(remNs, TimeUnit.NANOSECONDS)) {
					log.warn("storeAllPlayers: semaphore acquire timed out within overall budget ({}s) for player {} (remaining={})",
							overallTimeoutSec, pid, total - idx);
					break;
				}
				acquired = true;

				ServerContext.getInstance().getProcessor().process(pid, () -> {
					try {
						Future<?> f = logout(gc, LogoutType.ServerClose).timeout(perLogoutTimeoutSec, TimeUnit.SECONDS);
						f.onComplete(ar -> {
							if (!completed.compareAndSet(false, true)) {
								return;
							}
							// ===== 完成后精确释放一次许可 =====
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
					} catch (Throwable syncErr) {
						if (completed.compareAndSet(false, true)) {
							semaphore.release();
							int done = finished.incrementAndGet();
							failed.incrementAndGet();
							log.warn("storeAllPlayers: synchronous logout failed for player {}", pid, syncErr);
							if (done % 50 == 0 || done == total) {
								log.info("storeAllPlayers progress {}/{}", done, total);
							}
							if (done == total && !allDone.future().isComplete()) {
								allDone.tryComplete();
							}
						}
					}
				});
			} catch (Throwable t) {
				if (t instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
				// 仅在已成功获取许可且尚未完成时释放一次，防止中断时超额释放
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

		long remainingMs = TimeUnit.NANOSECONDS.toMillis(overallDeadlineNs - System.nanoTime());
		if (remainingMs > 0L && !allDone.future().isComplete()) {
			try {
				AsyncUtils.await(allDone.future().timeout(remainingMs, TimeUnit.MILLISECONDS),
						remainingMs + 1000L, TimeUnit.MILLISECONDS);
			} catch (Exception e) {
				log.warn("storeAllPlayers overall wait ended with {}: finished={}/{} (ok={}, timeout={}, fail={})",
						e.getClass().getSimpleName(), finished.get(), total, succeeded.get(), timeouts.get(), failed.get());
			}
		} else if (!allDone.future().isComplete()) {
			log.warn("storeAllPlayers overall budget ({}s) reached before all tasks completed: finished={}/{} (ok={}, timeout={}, fail={})",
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
		for (GameClient gameClient : clients.values()) {
			logout(gameClient, logoutType);
		}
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
