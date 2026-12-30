package cn.game.games.net.game.manager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.redisson.api.RFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.net.client.LogoutType;
import cn.game.games.cache.entity.ForbidAccount;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.data.mapper.ForbidAccountMapper;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.module.friend.FriendModule;
import cn.game.games.net.game.module.player.OfflineScheduleTask;
import cn.game.games.util.DAO;
import cn.game.util.DateUtil;
import cn.game.util.ai.annotation.AiExport;
import io.vertx.core.Future;

public class PlayerManager {
	private static final Logger log = LoggerFactory.getLogger(PlayerManager.class);

	private final ConcurrentHashMap<Long, Player> id_players = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, ForbidAccount> forbidAccounts = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, List<OfflineScheduleTask>> runOfflineTaskMap = new ConcurrentHashMap<>();

	private static final PlayerManager instance = new PlayerManager();

	public static PlayerManager getInstance() {
		return instance;
	}

	/** 初始化封禁数据。 */
	public void init2() {
		initForbidAccount();
	}

	public void online(long playerId, String serverId) {
		IdCache.getManager(DistributedObjectType.PLAYER).setServerId(playerId, serverId);
	}

	public void offline(long playerId) {
		IdCache.getManager(DistributedObjectType.PLAYER).setServerId(playerId, "");
	}

	/**
	 * 仅当本地路由缓存指向 {@code expectedServerId} 时失效该玩家节点映射，防止切服后旧节点延迟下线广播覆盖新节点路由。
	 *
	 * @param playerId 玩家 ID
	 * @param expectedServerId 发出下线广播的源节点 ID
	 */
	public void offline(long playerId, String expectedServerId) {
		IdCache.getManager(DistributedObjectType.PLAYER).clearServerIdIfMatches(playerId, expectedServerId);
	}

	public void resetOnline(long playerId) {
		IdCache.getManager(DistributedObjectType.PLAYER).invalidateServerId(playerId);
	}

	public boolean isOnline(long playerId) {
		if (isOnlineInCurrentServer(playerId)) {
			return true;
		}
		String serverId = getServerId(playerId);
		return !StringUtils.isEmpty(serverId);
	}

	public boolean isOnlineOtherServer(long playerId) {
		if (isOnlineInCurrentServer(playerId)) {
			return false;
		}
		String serverId = getServerId(playerId);
		return !StringUtils.isEmpty(serverId);
	}

	public boolean isOnlineInCurrentServer(long playerId) {
		return getPlayer(playerId) != null;
	}

	public String getServerId(long playerId) {
		return IdCache.getPlayerServerId(playerId);
	}

	/**
	 * 同步从二级缓存 / Redis 读取玩家简要信息。
	 *
	 * @param playerId 玩家 ID
	 * @return 简要信息（不存在时为 null）
	 */
	public SimplePlayer getSimplePlayerFromRedis(long playerId) {
		return RedisLocalCache.getInstance().get(CacheType.PLAYER_SIMPLE.key(playerId));
	}

	/**
	 * 同步批量读取玩家简要信息列表（保持与入参 ID 顺序一一对应）。
	 *
	 * @param playerIdList 玩家 ID 列表
	 * @return 简要信息列表
	 */
	public List<SimplePlayer> batchGetSimplePlayerListFromRedis(List<Long> playerIdList) {
		if (playerIdList == null || playerIdList.isEmpty()) {
			return Collections.emptyList();
		}
		return RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, playerIdList);
	}

	/**
	 * 同步批量读取玩家简要信息映射。
	 *
	 * @param playerIdList 玩家 ID 列表
	 * @return playerId -> SimplePlayer 映射
	 */
	public Map<Long, SimplePlayer> batchGetSimplePlayerFromRedis(List<Long> playerIdList) {
		List<SimplePlayer> list = batchGetSimplePlayerListFromRedis(playerIdList);
		if (list.isEmpty()) {
			return Collections.emptyMap();
		}
		Map<Long, SimplePlayer> result = new HashMap<>(list.size());
		for (SimplePlayer simplePlayer : list) {
			if (simplePlayer != null) {
				result.put(simplePlayer.id, simplePlayer);
			}
		}
		return result;
	}

	/** @param p 权威玩家；旧对象仍驻留时不得以新对象覆盖未决保存状态 */
	public void initAdd(Player p) {
		PlayerSaveCoordinator.shared().register(p.getPlayerId(), p, () -> {
			Player previous = id_players.putIfAbsent(p.getPlayerId(), p);
			if (previous != null && previous != p) {
				throw new IllegalStateException("玩家对象已存在: " + p.getPlayerId());
			}
		});
		delOfflineScheduleTask(p.getPlayerId());
	}

	@AiExport
	public Player getPlayer(long playerId) {
		return id_players.get(playerId);
	}

	public Future<Player> getPlayerAsync(long playerId) {
		Player player = getPlayer(playerId);
		if (player != null) {
			return Future.succeededFuture(player);
		}
		return PlayerHelper.loadPlayerFromDb(playerId);
	}

	public boolean hasCache(long playerId) {
		return getPlayer(playerId) != null;
	}

	public int getOnlineCount() {
		return id_players.size();
	}

	/** @param id 玩家 ID，异步调用者必须改用带原对象身份的重载 @return 实际删除对象，保留时返回 null */
	public Player deletePlayer(long id) {
		return deletePlayer(id_players.get(id));
	}

	/** @param expected 原玩家身份 @return 仅无未决或已观察脏状态且身份一致时删除 */
	public Player deletePlayer(Player expected) {
		if (expected == null) {
			return null;
		}
		boolean removed = PlayerSaveCoordinator.shared().release(expected.getPlayerId(), expected,
				() -> id_players.remove(expected.getPlayerId(), expected));
		if (!removed) {
			log.warn("保留玩家缓存：保存未决、已观察未保存状态或身份已变化 playerId={}", expected.getPlayerId());
		}
		return removed ? expected : null;
	}

	/**
	 * 仅在保存协调器临界区已确认可安全回滚驱逐时按精确实例引用摘除在线缓存条目（严禁外部绕过保存协调器直接调用）。
	 *
	 * @param expected 待驱逐的原玩家对象引用
	 * @return true 表示命中并成功移除
	 */
	public boolean removeExactResidentInstance(Player expected) {
		return expected != null && id_players.remove(expected.getPlayerId(), expected);
	}

	/** @return 已断线但仍驻留、存在已观察保存风险的玩家，不依赖活跃连接列表 */
	public List<PlayerSaveCoordinator.Status> getDisconnectedSaveRisks() {
		return PlayerSaveCoordinator.shared().disconnectedDirtyPlayers(id -> {
			Player player = id_players.get(id);
			return player != null && (!player.isOnline() || player.getGameClient() == null
					|| player.getGameClient().getChannel() == null || player.getGameClient().getChannel().isClosed());
		});
	}

	@AiExport
	public ConcurrentHashMap<Long, Player> getAllPlayer() {
		return this.id_players;
	}

	/**
	 * 同步随机搜索推荐好友列表（在玩家虚拟线程中直接调用）。
	 *
	 * @param player 当前请求玩家
	 * @return 过滤黑名单/已有好友并按最近离线排序后的最多 8 名推荐玩家
	 */
	public List<SimplePlayer> searchPlayers(Player player) {
		FriendModule friendModule = player.getModule(FriendModule.class);
		Set<Long> excludeIds = friendModule.excludeIds();
		Set<String> names = PlayerNameManager.getInstance().getRandomUsernameFromAll(20);
		Map<String, Long> nameIdMap = PlayerNameManager.getInstance().getPlayerIds(names);
		String[] idKeys = nameIdMap.values().stream().map(String::valueOf).toArray(String[]::new);
		List<SimplePlayer> loaded = RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, idKeys);

		List<SimplePlayer> ret = new ArrayList<>();
		for (SimplePlayer simplePlayer : loaded) {
			if (simplePlayer == null) {
				continue;
			}
			if (excludeIds.contains(simplePlayer.getId())) {
				continue;
			}
			if (simplePlayer.getId() == player.getPlayerId()) {
				continue;
			}
			ret.add(simplePlayer);
		}
		ret.sort((a, b) -> Long.compare(b.offlineTime, a.offlineTime));
		List<SimplePlayer> subList = new ArrayList<>(ret.subList(0, Math.min(ret.size(), 8)));
		List<Long> idList = subList.stream().map(SimplePlayer::getId).collect(Collectors.toList());
		friendModule.setLastRefreshPlayers(idList);
		return subList;
	}

	public boolean isForbidAccount(long playerId) {
		ForbidAccount forbidAccount = forbidAccounts.get(playerId);
		return forbidAccount != null
				&& forbidAccount.getUnblockTime().getTime() > DateUtil.currentTimeMillis()
				&& ForbidAccount.isForbidLogin(forbidAccount.getType());
	}

	public boolean isForbidChat(long pid) {
		ForbidAccount forbidAccount = forbidAccounts.get(pid);
		return forbidAccount != null
				&& forbidAccount.getUnblockTime().getTime() > DateUtil.currentTimeMillis()
				&& ForbidAccount.isForbidChat(forbidAccount.getType());
	}

	@SuppressWarnings("unchecked")
	private void initForbidAccount() {
		List<ForbidAccount> list = (List<ForbidAccount>) DAO.executeSync(ForbidAccountMapper.class, MapperConstant.selectAll);
		if (list == null) {
			return;
		}
		for (ForbidAccount account : list) {
			this.forbidAccounts.put(account.getPlayerId(), account);
		}
	}

	public List<ForbidAccount> getForbidAccount() {
		List<ForbidAccount> res = new ArrayList<>();
		Date now = DateUtil.nowDateObj();
		Iterator<Map.Entry<Long, ForbidAccount>> it = this.forbidAccounts.entrySet().iterator();

		while (it.hasNext()) {
			Map.Entry<Long, ForbidAccount> entry = it.next();
			ForbidAccount account = entry.getValue();
			Date unblockTime = account.getUnblockTime();
			if (now.before(unblockTime)) {
				res.add(account);
				continue;
			}
			it.remove();
			DAO.delete(account);
		}
		return res;
	}

	public ForbidAccount forbidAccount(long playerId, String reason, String unblockTime, int type) {
		Date now = DateUtil.nowDateObj();
		Date unblock = new Date(Long.parseLong(unblockTime));
		if (unblock.before(now)) {
			return null;
		}
		ForbidAccount existing = forbidAccounts.get(playerId);
		if (existing != null && existing.getUnblockTime() != null && existing.getUnblockTime().after(now)) {
			existing.setReason(reason);
			existing.updateType(type);
			existing.setUnblockTime(unblock);
			existing.update();
			if (ForbidAccount.isForbidLogin(existing.getType()) && id_players.get(playerId) != null) {
				PlayerHelper.submitRecovery(playerId, () -> GameClientManager.getInstance().logout(playerId, LogoutType.ForbidAccount))
						.onFailure(failure -> log.warn("封号退出保存失败 playerId={}", playerId, failure));
			}
			return existing;
		}
		Player player = id_players.get(playerId);
		if (player != null) {
			if (ForbidAccount.isForbidLogin(type)) {
				PlayerHelper.submitRecovery(playerId, () -> GameClientManager.getInstance().logout(playerId, LogoutType.ForbidAccount))
						.onFailure(failure -> log.warn("封号退出保存失败 playerId={}", playerId, failure));
			}
			ForbidAccount insert = ForbidAccount.valueOf(player, reason, unblock);
			insert.updateType(type);
			DAO.insert(insert);
			this.forbidAccounts.put(playerId, insert);
			return insert;
		}

		try {
			SimplePlayer p = RedisLocalCache.getInstance().get(CacheType.PLAYER_SIMPLE.key(playerId));
			if (p == null) {
				return null;
			}
			ForbidAccount insert = ForbidAccount.valueOf(p, reason, unblock);
			insert.updateType(type);
			DAO.insert(insert);
			this.forbidAccounts.put(playerId, insert);
			return insert;
		} catch (Exception e) {
			log.error("forbidAccount offline load SimplePlayer error: playerId={}", playerId, e);
			return null;
		}
	}

	public int unblockAccount(long playerId) {
		ForbidAccount remove = this.forbidAccounts.remove(playerId);
		if (remove != null) {
			DAO.delete(remove);
		}
		return 0;
	}

	public boolean checkUnlock(long playerId) {
		return !isForbidAccount(playerId);
	}

	@Deprecated
	public void setPlayerServerId() {
		Collection<Player> values = this.id_players.values();
		for (Player player : values) {
			RFuture<Void> setServerId = PlayerHelper.setServerId(player.getPlayerId());
			setServerId.onComplete((v, throwable) -> {
				if (throwable != null) {
					log.error("{} setServerId error ", player.getPlayerId(), throwable);
				}
			});
		}
	}

	public void addOfflineScheduleTask(long pid, ScheduledFuture<?> task) {
		List<OfflineScheduleTask> list = runOfflineTaskMap.computeIfAbsent(pid, k -> new ArrayList<>());
		list.add(new OfflineScheduleTask(task));
	}

	public void delOfflineScheduleTask(long pid) {
		List<OfflineScheduleTask> taskList = runOfflineTaskMap.remove(pid);
		if (taskList != null) {
			taskList.forEach(OfflineScheduleTask::cancelTask);
		}
	}
}
