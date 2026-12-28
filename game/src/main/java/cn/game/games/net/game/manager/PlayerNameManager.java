package cn.game.games.net.game.manager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RMap;
import org.redisson.api.RSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.commons.lang3.StringUtils;

import cn.game.core.cache.CacheType;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.PlayerData;
import cn.game.protocol.generated.config.RandomNameConfig;
import cn.game.protocol.generated.manager.RandomNameManager;
import cn.game.util.RedisUtil;
import cn.game.util.Rnd;

/**
 * 分布式环境下借助 Redis 实现角色名唯一性校验、注册与随机查找（同步虚拟线程模型）。
 */
public class PlayerNameManager {
	private static final Logger log = LoggerFactory.getLogger(PlayerNameManager.class);

	private static final int SHARD_COUNT = 16;
	private static final PlayerNameManager INSTANCE = new PlayerNameManager();

	private PlayerNameManager() {
	}

	public static PlayerNameManager getInstance() {
		return INSTANCE;
	}

	public boolean isUsernameTaken(String username) {
		AsyncUtils.checkEventLoop();
		String key = getUsernameKey(username);
		RSet<String> set = RedisUtil.getRedis().getSet(key);
		return set.contains(username);
	}

	public boolean tryCreateUser(String username) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return true;
		}
		AsyncUtils.checkEventLoop();
		String key = getUsernameKey(username);
		RSet<String> set = RedisUtil.getRedis().getSet(key);
		return set.add(username);
	}

	private String getUsernameKey(String username) {
		int shard = getShardIndex(username);
		return CacheType.SET_ALL_NAME.key(shard);
	}

	private String getUsernameIdKey(String username) {
		int shard = getShardIndex(username);
		return CacheType.MAP_PLAYER_NAME_ID.key(shard);
	}

	public boolean addExistingUsername(String username) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return true;
		}
		AsyncUtils.checkEventLoop();
		String key = getUsernameKey(username);
		RSet<String> set = RedisUtil.getRedis().getSet(key);
		return set.add(username);
	}

	/**
	 * 批量导入已有用户名（启动或数据迁移使用）。
	 *
	 * @param usernames 角色名集合
	 */
	public void addExistingUsernames(Collection<String> usernames) {
		if (usernames == null || usernames.isEmpty()
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		AsyncUtils.checkEventLoop();
		Map<String, List<String>> shardedUsernames = usernames.stream().collect(Collectors.groupingBy(this::getUsernameKey));
		RBatch batch = RedisUtil.getRedis().createBatch();
		for (Map.Entry<String, List<String>> entry : shardedUsernames.entrySet()) {
			batch.getSet(entry.getKey()).addAllAsync(entry.getValue());
		}
		batch.execute();
	}

	/**
	 * 同步创建一个唯一角色名；若重复则最多重试 3 次追加随机数字后缀。
	 *
	 * @param username 期望的基础角色名
	 * @return 创建成功的唯一角色名
	 */
	public String createUserName(String username) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return username;
		}
		AsyncUtils.checkEventLoop();
		for (int attempts = 0; attempts < 3; attempts++) {
			String attemptUsername = attempts == 0 ? username : username + Rnd.nextInt(10000);
			String key = getUsernameKey(attemptUsername);
			RSet<String> set = RedisUtil.getRedis().getSet(key);
			if (set.add(attemptUsername)) {
				return attemptUsername;
			}
		}
		throw new IllegalStateException("Failed to create unique username: " + username);
	}

	/**
	 * 随机生成并抢占一个唯一角色名。
	 *
	 * @return 创建成功的唯一角色名
	 */
	public String createUserName() {
		return createUserName(randomName());
	}

	/**
	 * 同步保存角色名与 playerId 映射并返回原 {@link PlayerData}。
	 *
	 * @param player 角色数据
	 * @return 原角色数据
	 */
	public PlayerData saveName2Id(PlayerData player) {
		if (player == null
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return player;
		}
		saveName2IdSync(player.getName(), player.getPlayerId());
		return player;
	}

	/**
	 * 同步保存角色名与 playerId 映射。
	 *
	 * @param name 角色名
	 * @param playerId 角色 ID
	 * @return 旧映射的角色 ID（若不存在则为 null）
	 */
	public Long saveName2Id(String name, long playerId) {
		return saveName2IdSync(name, playerId);
	}

	public Long saveName2IdSync(String name, long playerId) {
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return null;
		}
		AsyncUtils.checkEventLoop();
		String key = getUsernameIdKey(name);
		RMap<String, Long> map = RedisUtil.getRedis().getMap(key);
		return map.put(name, playerId);
	}

	/**
	 * 同步删除已存在的角色名与映射关系：通过单次 {@link RBatch} 管道先删 {@code MAP_PLAYER_NAME_ID} 再删 {@code SET_ALL_NAME}，
	 * 兼容 Redis Cluster 跨槽且杜绝名称先释放、映射残留导致的脑裂。
	 *
	 * @param name 待回收角色名
	 * @return 被移除的角色 ID（若不存在或异常则返回 0L）
	 */
	public Long removeName(String name) {
		if (StringUtils.isEmpty(name) || RedisUtil.getRedis() == null
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return 0L;
		}
		AsyncUtils.checkEventLoop();
		String key = getUsernameKey(name);
		String keyId = getUsernameIdKey(name);
		try {
			RBatch batch = RedisUtil.getRedis().createBatch();
			RFuture<Long> mapRemovedFuture = batch.<String, Long>getMap(keyId).removeAsync(name);
			batch.getSet(key).removeAsync(name);
			batch.execute();
			Long removed = mapRemovedFuture.getNow();
			return removed == null ? 0L : removed;
		} catch (Exception t) {
			log.error("removeName error: name={}", name, t);
			return 0L;
		}
	}

	public long getPlayerId(String name) {
		if (StringUtils.isEmpty(name)) {
			return 0L;
		}
		AsyncUtils.checkEventLoop();
		String key = getUsernameIdKey(name);
		RMap<String, Long> map = RedisUtil.getRedis().getMap(key);
		Long id = map.get(name);
		return id == null ? 0L : id;
	}

	/**
	 * 按分片使用 {@link RBatch} 单次往返批量查询角色名对应的 playerId 映射。
	 *
	 * @param names 角色名集合
	 * @return 角色名 -> playerId 映射
	 */
	public Map<String, Long> getPlayerIds(Set<String> names) {
		if (names == null || names.isEmpty()) {
			return Collections.emptyMap();
		}
		AsyncUtils.checkEventLoop();
		log.info("getPlayerIds names:{}", names);
		Map<Integer, List<String>> shardToNames = names.stream().collect(Collectors.groupingBy(this::getShardIndex));

		RBatch batch = RedisUtil.getRedis().createBatch();
		List<RFuture<Map<String, Long>>> futures = new ArrayList<>(shardToNames.size());
		for (Map.Entry<Integer, List<String>> entry : shardToNames.entrySet()) {
			String key = CacheType.MAP_PLAYER_NAME_ID.key(entry.getKey());
			futures.add(batch.<String, Long>getMap(key).getAllAsync(new HashSet<>(entry.getValue())));
		}
		batch.execute();

		Map<String, Long> result = new HashMap<>();
		for (RFuture<Map<String, Long>> future : futures) {
			Map<String, Long> part = future.getNow();
			if (part != null) {
				part.forEach(result::putIfAbsent);
			}
		}
		return result;
	}

	private int getShardIndex(String username) {
		int hash = username.hashCode();
		return (hash == Integer.MIN_VALUE ? 0 : Math.abs(hash)) % SHARD_COUNT;
	}

	private String randomName() {
		List<RandomNameConfig> list = RandomNameManager.instance().list();
		RandomNameConfig randomOne = Rnd.randomElement(list);
		String xing = randomOne.Familyname;
		String name1 = Rnd.randomElement(list).Name;
		return xing + name1;
	}

	/**
	 * 从随机单个分片中同步抽取若干角色名。
	 *
	 * @param count 期望数量
	 * @return 角色名集合
	 */
	public Set<String> getRandomUsername(int count) {
		AsyncUtils.checkEventLoop();
		int randomShard = Rnd.nextInt(SHARD_COUNT);
		String key = CacheType.SET_ALL_NAME.key(randomShard);
		RSet<String> set = RedisUtil.getRedis().getSet(key);
		return set.random(count);
	}

	/**
	 * 跨分片随机抽取指定数量的角色名。
	 *
	 * @param count 期望数量
	 * @return 角色名集合
	 */
	public Set<String> getRandomUsernameFromAll(int count) {
		if (count <= 0) {
			return Collections.emptySet();
		}
		AsyncUtils.checkEventLoop();
		Set<String> result = new HashSet<>();
		List<Integer> shards = IntStream.range(0, SHARD_COUNT).boxed().collect(Collectors.toList());
		Collections.shuffle(shards);

		for (int shard : shards) {
			if (result.size() >= count) {
				break;
			}
			String key = CacheType.SET_ALL_NAME.key(shard);
			try {
				RSet<String> set = RedisUtil.getRedis().getSet(key);
				Set<String> randomElements = set.random(count - result.size());
				if (randomElements != null) {
					result.addAll(randomElements);
				}
			} catch (Exception e) {
				log.error("Error fetching random usernames from shard {}", shard, e);
			}
		}
		return result.stream().limit(count).collect(Collectors.toSet());
	}

	public Set<String> testGetAllName() {
		Set<String> result = new HashSet<>();
		for (int i = 0; i < SHARD_COUNT; i++) {
			String key = CacheType.SET_ALL_NAME.key(i);
			RSet<String> set = RedisUtil.getRedis().getSet(key);
			Set<String> all = set.readAll();
			result.addAll(all);
		}
		return result;
	}

	public Set<Long> testGetAllPlayerId() {
		Set<Long> result = new HashSet<>();
		for (int i = 0; i < SHARD_COUNT; i++) {
			String key = CacheType.MAP_PLAYER_NAME_ID.key(i);
			RMap<String, Long> map = RedisUtil.getRedis().getMap(key);
			Map<String, Long> allMap = map.readAllMap();
			result.addAll(allMap.values());
		}
		return result;
	}

	public Map<String, Long> testGetAllPlayerIdMap() {
		Map<String, Long> ret = new HashMap<>();
		for (int i = 0; i < SHARD_COUNT; i++) {
			String key = CacheType.MAP_PLAYER_NAME_ID.key(i);
			RMap<String, Long> map = RedisUtil.getRedis().getMap(key);
			Map<String, Long> allMap = map.readAllMap();
			ret.putAll(allMap);
		}
		return ret;
	}
}
