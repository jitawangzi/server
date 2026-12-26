package cn.game.core.cache;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.redisson.api.RBatch;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import cn.game.core.util.AsyncUtils;
import cn.game.util.RedisUtil;

/**
 * Redis 二级本地缓存（基于有界 Caffeine 同步缓存 + 虚拟线程阻塞回源），用于缓存玩家/公会简要展示信息等弱一致数据。
 * <ul>
 *   <li>通过 {@code cache.get(key, loader)} 实现同 key 并发回源合并（SingleFlight），并结合 256 分片单调变更版本戳与键级 {@code compute}/{@code computeIfAbsent} 防止批量回源旧读覆盖并发写或复活已删除键，避免高并发无关写入导致本地缓存填充饥饿；</li>
 *   <li>内置本地容量上限（默认 100,000，可通过 {@code -Dgame.cache.redisLocal.maxSize} 覆写），防止高基数查询导致堆内存无界膨胀；</li>
 *   <li>所有对外同步数据读写入口在查询本地缓存前均无条件执行 {@link AsyncUtils#checkEventLoop()}，确保热缓存与离线单测均能在第一时间暴露 EventLoop 误调。</li>
 * </ul>
 */
public class RedisLocalCache {
	private static final Logger log = LoggerFactory.getLogger(RedisLocalCache.class);

	private static final long EXPIRATION_MINUTES = 10L;
	private static final long DEFAULT_MAXIMUM_SIZE = 100_000L;
	private static final int MUTATION_STRIPE_COUNT = 256;
	private static final int MUTATION_STRIPE_MASK = MUTATION_STRIPE_COUNT - 1;
	private static final RedisLocalCache INSTANCE = new RedisLocalCache();

	private final Cache<String, Object> cache = Caffeine.newBuilder()
			.expireAfterWrite(Duration.ofMinutes(EXPIRATION_MINUTES))
			.maximumSize(Math.max(1L, Long.getLong("game.cache.redisLocal.maxSize", DEFAULT_MAXIMUM_SIZE)))
			.build();
	private final AtomicLong[] mutationStripes = initStripes();

	private static AtomicLong[] initStripes() {
		AtomicLong[] stripes = new AtomicLong[MUTATION_STRIPE_COUNT];
		for (int i = 0; i < MUTATION_STRIPE_COUNT; i++) {
			stripes[i] = new AtomicLong();
		}
		return stripes;
	}

	private RedisLocalCache() {
	}

	public static RedisLocalCache getInstance() {
		return INSTANCE;
	}

	private RedissonClient redisson() {
		return RedisUtil.getRedis();
	}

	private AtomicLong stripeFor(String key) {
		return mutationStripes[key.hashCode() & MUTATION_STRIPE_MASK];
	}

	/**
	 * 同步读取缓存，未命中时从 Redis 加载（非空值写入本地缓存）。
	 *
	 * @param key Redis 键
	 * @param <T> 值类型
	 * @return 缓存或远端值，不存在时返回 null
	 */
	public <T> T get(String key) {
		return getOrDefault(key, null);
	}

	/**
	 * 同步读取缓存，未命中时从 Redis 加载；仍为空时返回单次默认值（不将调用方默认值污染写入全局缓存）。
	 *
	 * @param key Redis 键
	 * @param defaultValue 默认回退值
	 * @param <T> 值类型
	 * @return 缓存值或默认值
	 */
	@SuppressWarnings("unchecked")
	public <T> T getOrDefault(String key, T defaultValue) {
		if (key == null) {
			return defaultValue;
		}
		AsyncUtils.checkEventLoop();
		Object cached = cache.getIfPresent(key);
		if (cached != null) {
			return (T) cached;
		}
		try {
			Object loaded = cache.get(key, this::getFromRedis);
			if (loaded != null) {
				return (T) loaded;
			}
			return defaultValue;
		} catch (Exception e) {
			throw new RuntimeException("Failed to get value for key: " + key, e);
		}
	}

	private <T> T getFromRedis(String key) {
		RedissonClient client = redisson();
		if (client == null) {
			return null;
		}
		return RedisUtil.get(key);
	}

	/**
	 * 同步写回 Redis（统一走 {@link RedisUtil#set} 接入 PerfTelemetry 监控埋点）并按分片版本戳条件更新本地缓存：
	 * 若远端写入期间同分片发生并发写/删则主动失效本地条目，避免旧写乱序覆盖新写或复活已删除键。
	 *
	 * @param key Redis 键
	 * @param value 缓存值
	 * @param <T> 值类型
	 */
	public <T> void put(String key, T value) {
		if (key == null) {
			return;
		}
		AsyncUtils.checkEventLoop();
		AtomicLong stripe = stripeFor(key);
		long seqBefore = stripe.get();
		RedissonClient client = redisson();
		if (client != null) {
			try {
				RedisUtil.set(key, value);
			} catch (Exception e) {
				invalidate(key);
				log.warn("put to Redis failed for key: {}", key, e);
				return;
			}
		}
		if (value != null) {
			cache.asMap().compute(key, (k, existing) -> {
				boolean unchanged = stripe.get() == seqBefore;
				stripe.incrementAndGet();
				return unchanged ? value : null;
			});
		} else {
			invalidate(key);
		}
	}

	/**
	 * 仅失效当前节点本地缓存（纯内存操作）。
	 *
	 * @param key Redis 键
	 */
	public void invalidate(String key) {
		if (key != null) {
			AtomicLong stripe = stripeFor(key);
			stripe.incrementAndGet();
			cache.asMap().compute(key, (k, existing) -> {
				stripe.incrementAndGet();
				return null;
			});
		}
	}

	/**
	 * 同步删除远端 Redis 键并在 {@code finally} 中确保本地缓存必定失效（避免远端超时但实际已删时残留脏缓存）。
	 *
	 * @param key Redis 键
	 * @return true 表示远端键被成功删除
	 */
	public boolean delete(String key) {
		if (key == null) {
			return false;
		}
		AsyncUtils.checkEventLoop();
		try {
			RedissonClient client = redisson();
			if (client == null) {
				return false;
			}
			return RedisUtil.delete(key);
		} finally {
			invalidate(key);
		}
	}

	/**
	 * 可变参数同步批量获取。
	 *
	 * @param keys 完整 Redis 键数组
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	public <T> List<T> multiGet(String... keys) {
		if (keys == null || keys.length == 0) {
			return Collections.emptyList();
		}
		return multiGet(Arrays.asList(keys));
	}

	/**
	 * 指定缓存类型的可变参数同步批量获取。
	 *
	 * @param cacheType 缓存前缀类型
	 * @param keys 业务子键数组
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	public <T> List<T> multiGet(CacheType cacheType, String... keys) {
		if (keys == null || keys.length == 0) {
			return Collections.emptyList();
		}
		List<String> list = new ArrayList<>(keys.length);
		for (String key : keys) {
			list.add(cacheType.key(key));
		}
		return multiGet(list);
	}

	/**
	 * 指定缓存类型的对象子键可变参数同步批量获取。
	 *
	 * @param cacheType 缓存前缀类型
	 * @param keys 业务子键数组（如 Long[]）
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	public <T> List<T> multiGet(CacheType cacheType, Object... keys) {
		if (keys == null || keys.length == 0) {
			return Collections.emptyList();
		}
		List<String> list = new ArrayList<>(keys.length);
		for (Object key : keys) {
			list.add(cacheType.key(key));
		}
		return multiGet(list);
	}

	/**
	 * 指定缓存类型的集合子键同步批量获取。
	 *
	 * @param cacheType 缓存前缀类型
	 * @param keys 业务子键列表
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	public <T> List<T> multiGet(CacheType cacheType, List<?> keys) {
		if (keys == null || keys.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> list = new ArrayList<>(keys.size());
		for (Object key : keys) {
			list.add(cacheType.key(key));
		}
		return multiGet(list);
	}

	/**
	 * 同步批量获取（优先命中本地缓存，缺失键通过 Redisson {@link RBatch} 单次往返批量加载，并结合 256 分片变更版本戳防旧读覆盖新写或复活已删除键）。
	 *
	 * @param keys 完整 Redis 键列表
	 * @param <T> 值类型
	 * @return 与入参顺序一致的结果列表
	 */
	@SuppressWarnings("unchecked")
	public <T> List<T> multiGet(List<String> keys) {
		if (keys == null || keys.isEmpty()) {
			return Collections.emptyList();
		}
		AsyncUtils.checkEventLoop();
		List<T> result = new ArrayList<>(Collections.nCopies(keys.size(), null));
		Map<String, List<Integer>> missingKeyIndices = new LinkedHashMap<>();

		for (int i = 0; i < keys.size(); i++) {
			String key = keys.get(i);
			if (key == null) {
				continue;
			}
			T value = (T) cache.getIfPresent(key);
			if (value != null) {
				result.set(i, value);
			} else {
				missingKeyIndices.computeIfAbsent(key, k -> new ArrayList<>(1)).add(i);
			}
		}

		if (missingKeyIndices.isEmpty()) {
			return result;
		}

		RedissonClient client = redisson();
		if (client == null) {
			return result;
		}

		List<String> missingOrder = new ArrayList<>(missingKeyIndices.keySet());
		long[] seqBefore = new long[missingOrder.size()];
		RBatch batch = client.createBatch();
		List<RFuture<T>> futures = new ArrayList<>(missingOrder.size());
		for (int i = 0; i < missingOrder.size(); i++) {
			String key = missingOrder.get(i);
			seqBefore[i] = stripeFor(key).get();
			futures.add(batch.<T>getBucket(key).getAsync());
		}
		batch.execute();

		for (int i = 0; i < missingOrder.size(); i++) {
			String key = missingOrder.get(i);
			try {
				T value = futures.get(i).getNow();
				if (value != null) {
					AtomicLong stripe = stripeFor(key);
					long expectedSeq = seqBefore[i];
					cache.asMap().computeIfAbsent(key, k -> stripe.get() == expectedSeq ? value : null);
				}
				for (int idx : missingKeyIndices.get(key)) {
					result.set(idx, value);
				}
			} catch (Exception e) {
				throw new RuntimeException("Failed to get value for key: " + key, e);
			}
		}
		return result;
	}

	/**
	 * 检查远端 Redis 键是否存在。
	 *
	 * @param key Redis 键
	 * @return true 表示存在
	 */
	public boolean exists(String key) {
		if (key == null) {
			return false;
		}
		AsyncUtils.checkEventLoop();
		RedissonClient client = redisson();
		if (client == null) {
			return false;
		}
		try {
			RBucket<Object> bucket = client.getBucket(key);
			return bucket.isExists();
		} catch (Exception e) {
			log.warn("exists check failed for key: {}", key, e);
			return false;
		}
	}
}
