package cn.game.core.cache;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.redisson.api.RBatch;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import cn.game.core.cache.CacheDataType.CacheBackend;
import cn.game.core.util.AsyncUtils;
import cn.game.util.RedisUtil;

/**
 * 统一的本地缓存管理器（基于 Caffeine 同步 Cache + JDK 25 虚拟线程）。
 * <ul>
 *   <li>每个 {@link CacheDataType} 维护独立的同步 {@link Cache}，单 key 回源通过 {@code cache.get(key, loader)} 天然具备并发合并（SingleFlight）能力；</li>
 *   <li>统一提供同步读取、批量读取、写回与删除接口，彻底移除 {@code AsyncCache} 与 {@code ForkJoinPool.commonPool()} 异步包装；</li>
 *   <li>所有可能触发远端回源或写回的入口均通过 {@link AsyncUtils#checkEventLoop()} 拦截 EventLoop 线程误调。</li>
 * </ul>
 */
public class SimpleCacheManager {
	private static final Logger log = LoggerFactory.getLogger(SimpleCacheManager.class);

	private static volatile SimpleCacheManager instance;
	private static final Object INIT_LOCK = new Object();

	/** 每个数据类型对应的 Caffeine 同步缓存。 */
	private final EnumMap<CacheDataType, Cache<String, Object>> syncCaches = new EnumMap<>(CacheDataType.class);
	/** 默认单 key 同步回源加载器。 */
	private final EnumMap<CacheDataType, Function<String, Object>> loaders = new EnumMap<>(CacheDataType.class);
	/** 默认批量同步回源加载器。 */
	private final EnumMap<CacheDataType, Function<Set<String>, Map<String, Object>>> bulkLoaders = new EnumMap<>(CacheDataType.class);

	/** 缓存空值的哨兵对象，防止缓存穿透。 */
	private enum NullValue implements Serializable {
		INSTANCE
	}

	private SimpleCacheManager() {
		for (CacheDataType type : CacheDataType.values()) {
			Cache<String, Object> cache = Caffeine.newBuilder()
					.expireAfterWrite(Duration.ofSeconds(type.getTtlSeconds()))
					.maximumSize(type.getMaximumSize())
					.recordStats()
					.build();
			syncCaches.put(type, cache);
		}
		registerRedisDefaults();
		log.info("SimpleCacheManager initialized with {} synchronous cache types", CacheDataType.values().length);
	}

	public static SimpleCacheManager getInstance() {
		if (instance == null) {
			synchronized (INIT_LOCK) {
				if (instance == null) {
					instance = new SimpleCacheManager();
				}
			}
		}
		return instance;
	}

	/**
	 * 注册指定缓存类型的默认同步加载器。
	 *
	 * @param type 缓存类型
	 * @param singleLoader 单 key 同步加载器
	 * @param bulkLoader 批量 key 同步加载器（可选）
	 */
	public void registerLoader(
			CacheDataType type,
			Function<String, Object> singleLoader,
			Function<Set<String>, Map<String, Object>> bulkLoader) {
		Objects.requireNonNull(type);
		if (singleLoader != null) {
			loaders.put(type, singleLoader);
		}
		if (bulkLoader != null) {
			bulkLoaders.put(type, bulkLoader);
		}
		log.info("Registered synchronous loaders for type={}, single={}, bulk={}",
				type.getPrefix(), singleLoader != null, bulkLoader != null);
	}

	private void registerRedisDefaults() {
		loaders.put(CacheDataType.REDIS_CACHE, key -> {
			RedissonClient redisson = RedisUtil.getRedis();
			if (redisson == null) {
				return null;
			}
			RBucket<Object> bucket = redisson.getBucket(key);
			return bucket.get();
		});
		bulkLoaders.put(CacheDataType.REDIS_CACHE, keys -> {
			if (keys == null || keys.isEmpty()) {
				return Collections.emptyMap();
			}
			RedissonClient redisson = RedisUtil.getRedis();
			if (redisson == null) {
				return Collections.emptyMap();
			}
			RBatch batch = redisson.createBatch();
			Map<String, RFuture<Object>> rfutures = new LinkedHashMap<>();
			for (String key : keys) {
				rfutures.put(key, batch.getBucket(key).getAsync());
			}
			batch.execute();
			Map<String, Object> map = new LinkedHashMap<>();
			for (Map.Entry<String, RFuture<Object>> entry : rfutures.entrySet()) {
				map.put(entry.getKey(), entry.getValue().getNow());
			}
			return map;
		});
	}

	private static Object wrapNull(Object v) {
		return v == null ? NullValue.INSTANCE : v;
	}

	@SuppressWarnings("unchecked")
	private static <T> T unwrapNull(Object v) {
		return v == NullValue.INSTANCE ? null : (T) v;
	}

	/**
	 * 按次传入加载器的同步单 key 获取（未命中时在虚拟线程内走 Caffeine SingleFlight 合并回源）。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @param loader 同步回源函数
	 * @param <T> 值类型
	 * @return 缓存或回源结果
	 */
	public <T> T get(CacheDataType type, String key, Function<String, T> loader) {
		Objects.requireNonNull(type);
		Objects.requireNonNull(key);
		Objects.requireNonNull(loader);
		AsyncUtils.checkEventLoop();

		Cache<String, Object> cache = syncCaches.get(type);
		Object ret = cache.get(key, k -> wrapNull(loader.apply(k)));
		return unwrapNull(ret);
	}

	/**
	 * 使用已注册默认加载器的同步单 key 获取。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @param <T> 值类型
	 * @return 缓存或回源结果
	 */
	public <T> T get(CacheDataType type, String key) {
		Objects.requireNonNull(type);
		Objects.requireNonNull(key);
		AsyncUtils.checkEventLoop();

		Function<String, Object> loader = loaders.get(type);
		if (loader == null) {
			throw new IllegalStateException("No default loader registered for type=" + type.getPrefix());
		}
		Cache<String, Object> cache = syncCaches.get(type);
		Object ret = cache.get(key, k -> wrapNull(loader.apply(k)));
		return unwrapNull(ret);
	}

	/**
	 * 按 List 语义批量加载器的同步批量获取（自动跳过空键、去重缺失键并直接按原索引回填，消除二次反查竞态）。
	 *
	 * @param type 缓存类型
	 * @param keys 键列表
	 * @param bulkLoader 批量加载函数（顺序与去重后的入参缺失列表一致）
	 * @param singleLoader 单键回退加载函数
	 * @param <T> 值类型
	 * @return 与 keys 顺序一致的结果列表
	 */
	public <T> List<T> multiGetList(
			CacheDataType type,
			List<String> keys,
			Function<List<String>, List<T>> bulkLoader,
			Function<String, T> singleLoader) {
		Objects.requireNonNull(type);
		if (keys == null || keys.isEmpty()) {
			return Collections.emptyList();
		}
		AsyncUtils.checkEventLoop();

		Cache<String, Object> cache = syncCaches.get(type);
		Map<String, Object> map = cache.asMap();

		List<T> result = new ArrayList<>(Collections.nCopies(keys.size(), null));
		Map<String, List<Integer>> missingKeyIndices = new LinkedHashMap<>();
		for (int i = 0; i < keys.size(); i++) {
			String k = keys.get(i);
			if (k == null) {
				continue;
			}
			Object v = map.get(k);
			if (v != null) {
				result.set(i, SimpleCacheManager.<T>unwrapNull(v));
			} else {
				missingKeyIndices.computeIfAbsent(k, ignored -> new ArrayList<>(1)).add(i);
			}
		}
		if (missingKeyIndices.isEmpty()) {
			return result;
		}

		List<String> missingList = new ArrayList<>(missingKeyIndices.keySet());
		if (bulkLoader != null) {
			List<T> loaded = bulkLoader.apply(missingList);
			for (int i = 0; i < missingList.size(); i++) {
				String mk = missingList.get(i);
				T mv = (loaded != null && i < loaded.size()) ? loaded.get(i) : null;
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		} else {
			Objects.requireNonNull(singleLoader, "singleLoader must not be null when bulkLoader is null");
			for (String mk : missingList) {
				T mv = singleLoader.apply(mk);
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		}
		return result;
	}

	/**
	 * 按 Map 语义批量加载器的同步批量获取（自动跳过空键、去重缺失键并按原索引回填）。
	 *
	 * @param type 缓存类型
	 * @param keys 键列表
	 * @param bulkLoaderSync 批量加载函数
	 * @param singleLoader 单键回退加载函数
	 * @param <T> 值类型
	 * @return 与 keys 顺序一致的结果列表
	 */
	public <T> List<T> multiGet(
			CacheDataType type,
			List<String> keys,
			Function<Set<String>, Map<String, T>> bulkLoaderSync,
			Function<String, T> singleLoader) {
		Objects.requireNonNull(type);
		if (keys == null || keys.isEmpty()) {
			return Collections.emptyList();
		}
		AsyncUtils.checkEventLoop();

		Cache<String, Object> cache = syncCaches.get(type);
		Map<String, Object> map = cache.asMap();

		List<T> result = new ArrayList<>(Collections.nCopies(keys.size(), null));
		Map<String, List<Integer>> missingKeyIndices = new LinkedHashMap<>();
		for (int i = 0; i < keys.size(); i++) {
			String k = keys.get(i);
			if (k == null) {
				continue;
			}
			Object v = map.get(k);
			if (v != null) {
				result.set(i, SimpleCacheManager.<T>unwrapNull(v));
			} else {
				missingKeyIndices.computeIfAbsent(k, ignored -> new ArrayList<>(1)).add(i);
			}
		}
		if (missingKeyIndices.isEmpty()) {
			return result;
		}

		Set<String> missing = missingKeyIndices.keySet();
		if (bulkLoaderSync != null) {
			Map<String, T> loaded = bulkLoaderSync.apply(Collections.unmodifiableSet(missing));
			for (String mk : missing) {
				T mv = loaded != null ? loaded.get(mk) : null;
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		} else {
			Objects.requireNonNull(singleLoader, "singleLoader must not be null when bulkLoaderSync is null");
			for (String mk : missing) {
				T mv = singleLoader.apply(mk);
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		}
		return result;
	}

	/**
	 * 使用已注册默认加载器的同步批量获取（自动跳过空键、去重缺失键并按原索引回填）。
	 *
	 * @param type 缓存类型
	 * @param keys 键列表
	 * @param <T> 值类型
	 * @return 与 keys 顺序一致的结果列表
	 */
	@SuppressWarnings("unchecked")
	public <T> List<T> multiGet(CacheDataType type, List<String> keys) {
		Objects.requireNonNull(type);
		if (keys == null || keys.isEmpty()) {
			return Collections.emptyList();
		}
		AsyncUtils.checkEventLoop();

		Cache<String, Object> cache = syncCaches.get(type);
		Map<String, Object> map = cache.asMap();

		Function<Set<String>, Map<String, Object>> bulk = bulkLoaders.get(type);
		Function<String, Object> single = loaders.get(type);

		List<T> result = new ArrayList<>(Collections.nCopies(keys.size(), null));
		Map<String, List<Integer>> missingKeyIndices = new LinkedHashMap<>();
		for (int i = 0; i < keys.size(); i++) {
			String k = keys.get(i);
			if (k == null) {
				continue;
			}
			Object v = map.get(k);
			if (v != null) {
				result.set(i, SimpleCacheManager.<T>unwrapNull(v));
			} else {
				missingKeyIndices.computeIfAbsent(k, ignored -> new ArrayList<>(1)).add(i);
			}
		}
		if (missingKeyIndices.isEmpty()) {
			return result;
		}

		Set<String> missing = missingKeyIndices.keySet();
		if (bulk != null) {
			Map<String, Object> loaded = bulk.apply(Collections.unmodifiableSet(missing));
			for (String mk : missing) {
				Object mv = loaded != null ? loaded.get(mk) : null;
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, (T) mv);
				}
			}
		} else if (single != null) {
			for (String mk : missing) {
				Object mv = single.apply(mk);
				cache.put(mk, wrapNull(mv));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, (T) mv);
				}
			}
		} else {
			throw new IllegalStateException("No loader registered for type=" + type.getPrefix());
		}
		return result;
	}

	/**
	 * 同步写入本地缓存，若后端为 REDIS 则同步写回 Redis。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @param value 缓存值
	 * @param <T> 值类型
	 */
	public <T> void put(CacheDataType type, String key, T value) {
		Objects.requireNonNull(type);
		Objects.requireNonNull(key);
		if (type.getBackend() == CacheBackend.REDIS) {
			AsyncUtils.checkEventLoop();
			RedisUtil.set(key, value);
		}
		syncCaches.get(type).put(key, wrapNull(value));
	}

	/**
	 * 失效本地单个缓存键。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 */
	public void evict(CacheDataType type, String key) {
		syncCaches.get(type).invalidate(key);
	}

	/**
	 * 失效指定类型的全部本地缓存。
	 *
	 * @param type 缓存类型
	 */
	public void evictByType(CacheDataType type) {
		syncCaches.get(type).invalidateAll();
		log.info("Evicted all cache entries for type={}", type.getPrefix());
	}

	/**
	 * 失效与指定玩家相关的本地缓存条目。
	 *
	 * @param type 缓存类型
	 * @param playerId 玩家 ID
	 */
	public void evictPlayerData(CacheDataType type, long playerId) {
		String pid = String.valueOf(playerId);
		Cache<String, Object> cache = syncCaches.get(type);
		Set<String> keys = new HashSet<>(cache.asMap().keySet());
		int before = keys.size();
		for (String k : keys) {
			if (k.equals(pid) || k.endsWith(":" + pid)) {
				cache.invalidate(k);
			}
		}
		int after = cache.asMap().size();
		log.info("Evict player cache for type={}, playerId={}, before={}, after={}", type.getPrefix(), playerId, before, after);
	}

	/**
	 * 失效指定玩家在所有缓存类型下的本地缓存条目。
	 *
	 * @param playerId 玩家 ID
	 */
	public void evictAllPlayerCache(long playerId) {
		for (CacheDataType type : CacheDataType.values()) {
			evictPlayerData(type, playerId);
		}
	}

	/**
	 * 检查远端 Redis 键是否存在。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @return true 表示存在
	 */
	public boolean existsRemote(CacheDataType type, String key) {
		if (type.getBackend() != CacheBackend.REDIS) {
			return false;
		}
		AsyncUtils.checkEventLoop();
		try {
			RedissonClient redisson = RedisUtil.getRedis();
			return redisson != null && redisson.getBucket(key).isExists();
		} catch (Exception e) {
			log.warn("existsRemote error type={}, key={}", type.getPrefix(), key, e);
			return false;
		}
	}

	/**
	 * 同步删除远端 Redis 键并失效本地缓存。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @return true 表示远端键被删除
	 */
	public boolean deleteRemote(CacheDataType type, String key) {
		if (type.getBackend() != CacheBackend.REDIS) {
			evict(type, key);
			return false;
		}
		AsyncUtils.checkEventLoop();
		try {
			boolean deleted = RedisUtil.delete(key);
			evict(type, key);
			return deleted;
		} catch (Exception e) {
			log.warn("deleteRemote failed type={}, key={}", type.getPrefix(), key, e);
			evict(type, key);
			return false;
		}
	}

	public void printStats() {
		for (CacheDataType type : CacheDataType.values()) {
			Cache<String, Object> sync = syncCaches.get(type);
			var stats = sync.stats();
			String hitRate = String.format("%.2f", stats.hitRate() * 100);
			String avgLoad = String.format("%.2f", stats.averageLoadPenalty() / 1_000_000.0);
			log.info("[CacheStats] type={}, size={}, hitRate={}%, hits={}, misses={}, avgLoad={}ms, evictions={}",
					type.getPrefix(),
					sync.estimatedSize(), hitRate, stats.hitCount(), stats.missCount(), avgLoad, stats.evictionCount());
		}
	}

	public void clearAll() {
		for (CacheDataType type : CacheDataType.values()) {
			evictByType(type);
		}
		log.info("Cleared all caches");
	}

	public Cache<String, Object> getSyncCache(CacheDataType type) {
		return syncCaches.get(type);
	}
}
