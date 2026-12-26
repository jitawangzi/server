package cn.game.games.core.cache;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.CacheDataType;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.SimpleCacheManager;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.cross.guild.service.GuildServiceInterface;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.protobuf.GuildMsg.GuildShowInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildSimpleInfo;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;

/**
 * 游戏侧同步本地缓存门面：集中注册各 {@link CacheDataType} 的同步回源加载器，
 * 在虚拟线程内直接调用，依赖底层 Caffeine SingleFlight 合并并发未命中回源；
 * 后端基础设施瞬态不可用时通过 {@link SimpleCacheManager#transientUnavailable(String)} 跳过负缓存。
 */
public class GameCacheService {
	private static final Logger log = LoggerFactory.getLogger(GameCacheService.class);

	private static final GameCacheService INSTANCE = new GameCacheService();
	private final SimpleCacheManager cache = SimpleCacheManager.getInstance();

	private GameCacheService() {
		registerLoaders();
	}

	public static GameCacheService getInstance() {
		return INSTANCE;
	}

	private static <T> T loadRedisBucket(String key) {
		var redisson = RedisUtil.getRedis();
		if (redisson == null) {
			throw SimpleCacheManager.transientUnavailable("Redis client unavailable for key=" + key);
		}
		return RedisUtil.get(key);
	}

	private void registerLoaders() {
		cache.registerLoader(CacheDataType.GUILD_SIMPLE_INFO,
				key -> fetchGuildSimpleInfo(Long.parseLong(key)), null);
		cache.registerLoader(CacheDataType.GUILD_NAME,
				key -> fetchGuildName(Long.parseLong(key)), null);

		cache.registerLoader(CacheDataType.SERVER_OPEN_LIST,
				key -> ServerContext.getInstance().getValidGameService().getValidServers(), null);
		cache.registerLoader(CacheDataType.SERVER_OPEN_LATEST,
				key -> {
					VirtualServerView retServerView = null;
					Map<String, VirtualServerView> validServers = ServerContext.getInstance().getValidGameService().getValidServers();
					if (validServers != null && !validServers.isEmpty()) {
						List<VirtualServerView> list = validServers.values()
								.stream()
								.sorted((a, b) -> b.getOpenTime().compareTo(a.getOpenTime()))
								.collect(Collectors.toList());
						retServerView = list.get(0);
					}
					return retServerView;
				}, null);

		cache.registerLoader(CacheDataType.RANKING_DATA, GameCacheService::loadRedisBucket, keys -> {
			if (keys == null || keys.isEmpty()) {
				return Collections.emptyMap();
			}
			var redisson = RedisUtil.getRedis();
			if (redisson == null) {
				throw SimpleCacheManager.transientUnavailable("Redis client unavailable for RANKING_DATA bulk load");
			}
			RBatch batch = redisson.createBatch();
			Map<String, RFuture<Object>> rf = new LinkedHashMap<>();
			for (String k : keys) {
				rf.put(k, batch.getBucket(k).getAsync());
			}
			batch.execute();
			Map<String, Object> m = new LinkedHashMap<>();
			rf.forEach((k, f) -> m.put(k, f.getNow()));
			return m;
		});
	}

	public int getPlayerGuildLevel(long playerId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null || player.getGuildId() <= 0) {
			return 0;
		}
		String key = String.valueOf(player.getGuildId());
		GuildSimpleInfo guildSimpleInfo = cache.get(CacheDataType.GUILD_SIMPLE_INFO, key);
		return guildSimpleInfo == null ? 0 : guildSimpleInfo.getLevel();
	}

	public String getGuildName(long guildId) {
		if (guildId <= 0) {
			return "";
		}
		String key = String.valueOf(guildId);
		String name = cache.get(CacheDataType.GUILD_NAME, key);
		return name == null ? "" : name;
	}

	public GuildSimpleInfo getGuildSimpleInfo(long guildId) {
		if (guildId <= 0) {
			return null;
		}
		String key = String.valueOf(guildId);
		return cache.get(CacheDataType.GUILD_SIMPLE_INFO, key);
	}

	public Map<String, VirtualServerView> getOpenServerMap() {
		return cache.get(CacheDataType.SERVER_OPEN_LIST, CacheDataType.SERVER_OPEN_LIST.name());
	}

	public VirtualServerView getOpenServerLatest() {
		return cache.get(CacheDataType.SERVER_OPEN_LATEST, CacheDataType.SERVER_OPEN_LATEST.name());
	}

	public Object getRankingData(RankType rankingType) {
		String redisKey = rankingType.Name;
		return cache.get(CacheDataType.RANKING_DATA, redisKey, GameCacheService::loadRedisBucket);
	}

	public String getRedisData(String redisKey) {
		return cache.get(CacheDataType.REDIS_CACHE, redisKey, GameCacheService::loadRedisBucket);
	}

	public <T> void putRedisData(String redisKey, T value) {
		cache.put(CacheDataType.REDIS_CACHE, redisKey, value);
	}

	public boolean deleteRedisKey(String redisKey) {
		return cache.deleteRemote(CacheDataType.REDIS_CACHE, redisKey);
	}

	public boolean existsRedisKey(String redisKey) {
		return cache.existsRemote(CacheDataType.REDIS_CACHE, redisKey);
	}

	public <T> List<T> multiGetRedis(List<String> redisKeys) {
		return cache.multiGetList(CacheDataType.REDIS_CACHE, redisKeys, keys -> {
			var redisson = RedisUtil.getRedis();
			if (redisson == null) {
				throw SimpleCacheManager.transientUnavailable("Redis client unavailable for multiGetRedis");
			}
			RBatch batch = redisson.createBatch();
			List<RFuture<Object>> rf = new ArrayList<>(keys.size());
			for (String k : keys) {
				rf.add(batch.getBucket(k).getAsync());
			}
			batch.execute();
			List<T> out = new ArrayList<>(keys.size());
			for (RFuture<Object> f : rf) {
				@SuppressWarnings("unchecked")
				T v = (T) f.getNow();
				out.add(v);
			}
			return out;
		}, GameCacheService::loadRedisBucket);
	}

	/**
	 * 可变参数的同步批量获取方法。
	 *
	 * @param cacheType 缓存键前缀类型
	 * @param keys 业务子键
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	public <T> List<T> multiGetRedis(CacheType cacheType, String... keys) {
		if (keys == null || keys.length == 0) {
			return Collections.emptyList();
		}
		List<String> list = new ArrayList<>(keys.length);
		for (String key : keys) {
			list.add(cacheType.key(key));
		}
		return multiGetRedis(list);
	}

	public void onPlayerDataUpdated(long playerId, CacheDataType... dataTypes) {
		if (dataTypes == null || dataTypes.length == 0) {
			cache.evictAllPlayerCache(playerId);
			log.debug("Player data updated -> checked player-scoped caches for playerId={}", playerId);
		} else {
			boolean anyPlayerScoped = false;
			for (CacheDataType type : dataTypes) {
				if (type != null && type.isPlayerScoped()) {
					anyPlayerScoped = true;
					cache.evictPlayerData(type, playerId);
				}
			}
			if (anyPlayerScoped) {
				log.debug("Player data updated -> evicted player-scoped types={} for playerId={}", Arrays.toString(dataTypes), playerId);
			}
		}
	}

	public void onPlayerLogout(long playerId) {
		cache.evictAllPlayerCache(playerId);
	}

	public void clearAll() {
		cache.clearAll();
	}

	public void printStats() {
		cache.printStats();
	}

	private GuildSimpleInfo fetchGuildSimpleInfo(long guildId) {
		if (guildId <= 0) {
			return null;
		}
		Set<String> serverSet = ActiveServerListManager.getInstance().getServerSet(ServerType.Cross);
		if (serverSet.isEmpty()) {
			throw SimpleCacheManager.transientUnavailable("No active Cross server available for guildSimpleInfo=" + guildId);
		}
		GuildServiceInterface guildProxy = ServerHelper.getGuildProxy(guildId);
		GuildShowInfo info = guildProxy.getGuildShowInfo(guildId);
		if (info == null || !info.hasSimpleInfo()) {
			return null;
		}
		return info.getSimpleInfo();
	}

	private String fetchGuildName(long guildId) {
		if (guildId <= 0) {
			return null;
		}
		Set<String> serverSet = ActiveServerListManager.getInstance().getServerSet(ServerType.Cross);
		if (serverSet.isEmpty()) {
			throw SimpleCacheManager.transientUnavailable("No active Cross server available for guildName=" + guildId);
		}
		GuildServiceInterface guildProxy = ServerHelper.getGuildProxy(guildId);
		return guildProxy.getGuildName(guildId);
	}
}
