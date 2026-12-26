package cn.game.core.cache;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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
 *   <li>每个 {@link CacheDataType} 维护独立的同步 {@link Cache} 与 256 分片单调写/驱逐版本戳：单 key 回源通过 {@code cache.get(key, loader)} 具备并发合并（SingleFlight），批量回源按 key 所属分片版本戳配合 {@code computeIfAbsent} 杜绝旧读覆盖新写或复活已删除键，同时避免无关 key 并发写入导致批量回填饥饿；</li>
 *   <li>支持通过 {@link #transientUnavailable(String)} 标记基础设施瞬态不可用（如 Redis 未就绪、Cross 节点空集），直接返回 null 且不写入负缓存；</li>
 *   <li>所有可能触发远端回源或写回的入口均通过 {@link AsyncUtils#checkEventLoop()} 拦截 EventLoop 线程误调。</li>
 * </ul>
 */
public class SimpleCacheManager {
	private static final Logger log = LoggerFactory.getLogger(SimpleCacheManager.class);

	private static final int MUTATION_STRIPE_COUNT = 256;
	private static final int MUTATION_STRIPE_MASK = MUTATION_STRIPE_COUNT - 1;

	private static volatile SimpleCacheManager instance;
	private static final Object INIT_LOCK = new Object();

	/** 每个数据类型对应的 Caffeine 同步缓存（使用 ConcurrentHashMap 满足单例线程安全规范）。 */
	private final Map<CacheDataType, Cache<String, Object>> syncCaches = new ConcurrentHashMap<>();
	/** 每个数据类型对应的 256 分片单调变更版本戳，降低无关 key 并发写对批量回源回填的误伤。 */
	private final Map<CacheDataType, AtomicLong[]> mutationStripes = new ConcurrentHashMap<>();
	/** 默认单 key 同步回源加载器（registerLoader 可在运行期并发调用）。 */
	private final Map<CacheDataType, Function<String, Object>> loaders = new ConcurrentHashMap<>();
	/** 默认批量同步回源加载器。 */
	private final Map<CacheDataType, Function<Set<String>, Map<String, Object>>> bulkLoaders = new ConcurrentHashMap<>();

	/** 缓存空值的哨兵对象，防止缓存穿透。 */
	private enum NullValue implements Serializable {
		INSTANCE
	}

	/**
	 * 瞬态后端不可用异常（无堆栈开销），供加载器在 Redis/Cross 临时不可用时抛出；
	 * {@link SimpleCacheManager} 会捕获该异常并返回空结果，同时跳过负缓存写入，防止抖动被放大。
	 */
	public static final class TransientLoadException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public TransientLoadException(String message) {
			super(message, null, false, false);
		}
	}

	/**
	 * 构造瞬态不可用异常供回源加载器抛出以跳过负缓存。
	 *
	 * @param reason 瞬态不可用原因说明
	 * @return 无堆栈开销的瞬态异常实例
	 */
	public static TransientLoadException transientUnavailable(String reason) {
		return new TransientLoadException(reason);
	}

	private SimpleCacheManager() {
		for (CacheDataType type : CacheDataType.values()) {
			Cache<String, Object> cache = Caffeine.newBuilder()
					.expireAfterWrite(Duration.ofSeconds(type.getTtlSeconds()))
					.maximumSize(type.getMaximumSize())
					.recordStats()
					.build();
			syncCaches.put(type, cache);
			AtomicLong[] stripes = new AtomicLong[MUTATION_STRIPE_COUNT];
			for (int i = 0; i < MUTATION_STRIPE_COUNT; i++) {
				stripes[i] = new AtomicLong();
			}
			mutationStripes.put(type, stripes);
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

	private static AtomicLong stripeFor(AtomicLong[] stripes, String key) {
		return stripes[key.hashCode() & MUTATION_STRIPE_MASK];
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
				throw transientUnavailable("Redis client is not initialized for key=" + key);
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
				throw transientUnavailable("Redis client is not initialized for bulk keys=" + keys.size());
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
		return (v == null || v == NullValue.INSTANCE) ? null : (T) v;
	}

	private static <T> Object loadSingleWithTransientGuard(String key, Function<String, T> loader) {
		try {
			return wrapNull(loader.apply(key));
		} catch (TransientLoadException e) {
			log.debug("Skip negative cache due to transient load failure: key={}, reason={}", key, e.getMessage());
			return null;
		}
	}

	private static void putBulkEntryIfUnchanged(
			Cache<String, Object> cache,
			AtomicLong stripe,
			long seqBefore,
			String key,
			Object rawValue) {
		cache.asMap().computeIfAbsent(key, k -> stripe.get() == seqBefore ? wrapNull(rawValue) : null);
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
		Object ret = cache.get(key, k -> loadSingleWithTransientGuard(k, loader));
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
		Object ret = cache.get(key, k -> loadSingleWithTransientGuard(k, loader));
		return unwrapNull(ret);
	}

	/**
	 * 按 List 语义批量加载器的同步批量获取（自动跳过空键、去重缺失键并结合分片变更版本戳防旧读覆盖新写或复活已删除键）。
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
		AtomicLong[] stripes = mutationStripes.get(type);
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
			long[] seqBefore = new long[missingList.size()];
			for (int i = 0; i < missingList.size(); i++) {
				seqBefore[i] = stripeFor(stripes, missingList.get(i)).get();
			}
			List<T> loaded;
			try {
				loaded = bulkLoader.apply(missingList);
			} catch (TransientLoadException e) {
				log.debug("Skip bulk negative cache due to transient load failure: type={}, reason={}",
						type.getPrefix(), e.getMessage());
				return result;
			}
			boolean truncated = loaded == null || loaded.size() < missingList.size();
			if (truncated) {
				log.warn("SimpleCacheManager.multiGetList bulkLoader returned truncated result: type={}, expected={}, actual={}",
						type.getPrefix(), missingList.size(), loaded == null ? -1 : loaded.size());
			}
			for (int i = 0; i < missingList.size(); i++) {
				String mk = missingList.get(i);
				boolean hasEntry = loaded != null && i < loaded.size();
				T mv = hasEntry ? loaded.get(i) : null;
				if (hasEntry) {
					putBulkEntryIfUnchanged(cache, stripeFor(stripes, mk), seqBefore[i], mk, mv);
				}
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		} else {
			Objects.requireNonNull(singleLoader, "singleLoader must not be null when bulkLoader is null");
			for (String mk : missingList) {
				T mv = unwrapNull(cache.get(mk, k -> loadSingleWithTransientGuard(k, singleLoader)));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		}
		return result;
	}

	/**
	 * 按 Map 语义批量加载器的同步批量获取（自动跳过空键、去重缺失键并结合分片变更版本戳防旧读覆盖新写或复活已删除键）。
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
		AtomicLong[] stripes = mutationStripes.get(type);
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
			List<String> missingOrder = new ArrayList<>(missing);
			long[] seqBefore = new long[missingOrder.size()];
			for (int i = 0; i < missingOrder.size(); i++) {
				seqBefore[i] = stripeFor(stripes, missingOrder.get(i)).get();
			}
			Map<String, T> loaded;
			try {
				loaded = bulkLoaderSync.apply(Collections.unmodifiableSet(missing));
			} catch (TransientLoadException e) {
				log.debug("Skip bulk negative cache due to transient load failure: type={}, reason={}",
						type.getPrefix(), e.getMessage());
				return result;
			}
			if (loaded == null) {
				log.warn("Skip bulk negative cache due to null map from bulkLoader: type={}, missingCount={}",
						type.getPrefix(), missingOrder.size());
				return result;
			}
			for (int i = 0; i < missingOrder.size(); i++) {
				String mk = missingOrder.get(i);
				T mv = loaded.get(mk);
				putBulkEntryIfUnchanged(cache, stripeFor(stripes, mk), seqBefore[i], mk, mv);
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		} else {
			Objects.requireNonNull(singleLoader, "singleLoader must not be null when bulkLoaderSync is null");
			for (String mk : missing) {
				T mv = unwrapNull(cache.get(mk, k -> loadSingleWithTransientGuard(k, singleLoader)));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		}
		return result;
	}

	/**
	 * 使用已注册默认加载器的同步批量获取（自动跳过空键、去重缺失键并结合分片变更版本戳防旧读覆盖新写或复活已删除键）。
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
		AtomicLong[] stripes = mutationStripes.get(type);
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
			List<String> missingOrder = new ArrayList<>(missing);
			long[] seqBefore = new long[missingOrder.size()];
			for (int i = 0; i < missingOrder.size(); i++) {
				seqBefore[i] = stripeFor(stripes, missingOrder.get(i)).get();
			}
			Map<String, Object> loaded;
			try {
				loaded = bulk.apply(Collections.unmodifiableSet(missing));
			} catch (TransientLoadException e) {
				log.debug("Skip bulk negative cache due to transient load failure: type={}, reason={}",
						type.getPrefix(), e.getMessage());
				return result;
			}
			if (loaded == null) {
				log.warn("Skip bulk negative cache due to null map from default bulkLoader: type={}, missingCount={}",
						type.getPrefix(), missingOrder.size());
				return result;
			}
			for (int i = 0; i < missingOrder.size(); i++) {
				String mk = missingOrder.get(i);
				Object mv = loaded.get(mk);
				putBulkEntryIfUnchanged(cache, stripeFor(stripes, mk), seqBefore[i], mk, mv);
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, (T) mv);
				}
			}
		} else if (single != null) {
			for (String mk : missing) {
				T mv = unwrapNull(cache.get(mk, k -> loadSingleWithTransientGuard(k, single)));
				for (int idx : missingKeyIndices.get(mk)) {
					result.set(idx, mv);
				}
			}
		} else {
			throw new IllegalStateException("No loader registered for type=" + type.getPrefix());
		}
		return result;
	}

	/**
	 * 同步写入本地缓存，若后端为 REDIS 则同步写回 Redis（远端写入失败时立即失效本地旧值防止脏缓存）；在键临界区内递增对应分片版本戳防止并发批量回源旧值回滚。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 * @param value 缓存值
	 * @param <T> 值类型
	 */
	public <T> void put(CacheDataType type, String key, T value) {
		Objects.requireNonNull(type);
		Objects.requireNonNull(key);
		AtomicLong stripe = stripeFor(mutationStripes.get(type), key);
		long seqBefore = stripe.get();
		if (type.getBackend() == CacheBackend.REDIS) {
			AsyncUtils.checkEventLoop();
			if (RedisUtil.getRedis() != null) {
				try {
					RedisUtil.set(key, value);
				} catch (Exception e) {
					evict(type, key);
					log.warn("put to Redis failed for type={}, key={}", type.getPrefix(), key, e);
					return;
				}
			}
		}
		// 仅当远端写入期间未发生同分片并发写/删时才回填本地缓存，否则主动失效本地条目避免旧写乱序覆盖新写或复活已删除键
		syncCaches.get(type).asMap().compute(key, (k, existing) -> {
			boolean unchanged = stripe.get() == seqBefore;
			stripe.incrementAndGet();
			return unchanged ? wrapNull(value) : null;
		});
	}

	/**
	 * 失效本地单个缓存键；在键临界区内递增对应分片版本戳防止并发批量回源复活已删除键。
	 *
	 * @param type 缓存类型
	 * @param key 缓存键
	 */
	public void evict(CacheDataType type, String key) {
		Objects.requireNonNull(type);
		if (key == null) {
			return;
		}
		AtomicLong stripe = stripeFor(mutationStripes.get(type), key);
		stripe.incrementAndGet();
		syncCaches.get(type).asMap().compute(key, (k, existing) -> {
			stripe.incrementAndGet();
			return null;
		});
	}

	/**
	 * 失效指定类型的全部本地缓存（递增全部分片版本戳，阻断在途批量回源回填）。
	 *
	 * @param type 缓存类型
	 */
	public void evictByType(CacheDataType type) {
		AtomicLong[] stripes = mutationStripes.get(type);
		for (AtomicLong stripe : stripes) {
			stripe.incrementAndGet();
		}
		syncCaches.get(type).invalidateAll();
		for (AtomicLong stripe : stripes) {
			stripe.incrementAndGet();
		}
		log.info("Evicted all cache entries for type={}", type.getPrefix());
	}

	/**
	 * 失效与指定玩家相关的本地缓存条目；非玩家级缓存类型直接短路，避免全量克隆 keySet 与跨业务后缀误驱逐。
	 *
	 * @param type 缓存类型
	 * @param playerId 玩家 ID
	 */
	public void evictPlayerData(CacheDataType type, long playerId) {
		if (type == null || !type.isPlayerScoped()) {
			return;
		}
		String pid = String.valueOf(playerId);
		Cache<String, Object> cache = syncCaches.get(type);
		Set<String> keys = new HashSet<>(cache.asMap().keySet());
		int before = keys.size();
		for (String k : keys) {
			if (k.equals(pid) || k.endsWith(":" + pid)) {
				evict(type, k);
			}
		}
		int after = cache.asMap().size();
		log.info("Evict player cache for type={}, playerId={}, before={}, after={}", type.getPrefix(), playerId, before, after);
	}

	/**
	 * 失效指定玩家在所有玩家级缓存类型下的本地缓存条目。
	 *
	 * @param playerId 玩家 ID
	 */
	public void evictAllPlayerCache(long playerId) {
		for (CacheDataType type : CacheDataType.values()) {
			if (type.isPlayerScoped()) {
				evictPlayerData(type, playerId);
			}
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
			boolean deleted = RedisUtil.getRedis() != null && RedisUtil.delete(key);
			return deleted;
		} catch (Exception e) {
			log.warn("deleteRemote failed type={}, key={}", type.getPrefix(), key, e);
			return false;
		} finally {
			evict(type, key);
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
