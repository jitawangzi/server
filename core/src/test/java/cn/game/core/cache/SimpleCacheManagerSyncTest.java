package cn.game.core.cache;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link SimpleCacheManager} 纯同步化后的并发回源合并（SingleFlight）、空值防穿透与批量加载行为。
 */
class SimpleCacheManagerSyncTest {

	private final List<String> touchedKeys = new ArrayList<>();

	@AfterEach
	void cleanupKeys() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		for (String key : touchedKeys) {
			manager.evict(CacheDataType.GUILD_SIMPLE_INFO, key);
		}
		touchedKeys.clear();
	}

	/**
	 * 多个虚拟线程并发读取同一未命中键时，底层 Caffeine 同步 Cache 必须只触发一次回源加载并共享同一实例。
	 */
	@Test
	void singleFlightCoalescesConcurrentVirtualThreadLoads() throws Exception {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String key = "sf-guild-" + UUID.randomUUID();
		touchedKeys.add(key);

		AtomicInteger loadCount = new AtomicInteger();
		CountDownLatch startGun = new CountDownLatch(1);
		Object expectedValue = new Object();

		int threads = 20;
		List<CompletableFuture<Object>> tasks = new ArrayList<>(threads);
		for (int i = 0; i < threads; i++) {
			CompletableFuture<Object> cf = new CompletableFuture<>();
			tasks.add(cf);
			Thread.ofVirtual().start(() -> {
				try {
					startGun.await(5, TimeUnit.SECONDS);
					Object val = manager.get(CacheDataType.GUILD_SIMPLE_INFO, key, k -> {
						loadCount.incrementAndGet();
						try {
							Thread.sleep(40L);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
						return expectedValue;
					});
					cf.complete(val);
				} catch (Throwable t) {
					cf.completeExceptionally(t);
				}
			});
		}

		startGun.countDown();
		for (CompletableFuture<Object> cf : tasks) {
			Assertions.assertSame(expectedValue, cf.get(5, TimeUnit.SECONDS));
		}
		Assertions.assertEquals(1, loadCount.get(), "并发未命中回源应通过 SingleFlight 合并为单次调用");
	}

	/**
	 * 回源返回 null 时应缓存空值哨兵防止缓存穿透，显式 evict 后允许重新回源。
	 */
	@Test
	void nullValueCachingPreventsRepeatedPenetrationAndEvictAllowsReload() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String key = "null-guild-" + UUID.randomUUID();
		touchedKeys.add(key);

		AtomicInteger loadCount = new AtomicInteger();
		AtomicReference<String> backingStore = new AtomicReference<>(null);

		String first = manager.get(CacheDataType.GUILD_SIMPLE_INFO, key, k -> {
			loadCount.incrementAndGet();
			return backingStore.get();
		});
		String second = manager.get(CacheDataType.GUILD_SIMPLE_INFO, key, k -> {
			loadCount.incrementAndGet();
			return backingStore.get();
		});

		Assertions.assertNull(first);
		Assertions.assertNull(second);
		Assertions.assertEquals(1, loadCount.get(), "空值结果应命中本地哨兵缓存而不重复回源");

		backingStore.set("reloaded-guild");
		manager.evict(CacheDataType.GUILD_SIMPLE_INFO, key);

		String third = manager.get(CacheDataType.GUILD_SIMPLE_INFO, key, k -> {
			loadCount.incrementAndGet();
			return backingStore.get();
		});
		Assertions.assertEquals("reloaded-guild", third);
		Assertions.assertEquals(2, loadCount.get());
	}

	/**
	 * 批量读取应复用本地已命中条目，仅将未命中键集合交由批量加载器回源并写回本地缓存。
	 */
	@Test
	void multiGetReusesCachedHitsAndBulkLoadsOnlyMisses() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String k1 = "bulk-1-" + UUID.randomUUID();
		String k2 = "bulk-2-" + UUID.randomUUID();
		String k3 = "bulk-3-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(k1, k2, k3));

		manager.put(CacheDataType.GUILD_SIMPLE_INFO, k1, "cached-v1");
		List<Set<String>> bulkCalls = new ArrayList<>();

		List<String> result = manager.multiGet(
				CacheDataType.GUILD_SIMPLE_INFO,
				List.of(k1, k2, k3),
				missing -> {
					bulkCalls.add(Set.copyOf(missing));
					Map<String, String> loaded = new LinkedHashMap<>();
					loaded.put(k2, "loaded-v2");
					loaded.put(k3, null);
					return loaded;
				},
				null);

		Assertions.assertEquals(1, bulkCalls.size());
		Assertions.assertEquals(Set.of(k2, k3), bulkCalls.getFirst());
		Assertions.assertEquals("cached-v1", result.get(0));
		Assertions.assertEquals("loaded-v2", result.get(1));
		Assertions.assertNull(result.get(2));

		AtomicInteger fallbackCount = new AtomicInteger();
		Assertions.assertEquals("loaded-v2", manager.get(CacheDataType.GUILD_SIMPLE_INFO, k2, k -> {
			fallbackCount.incrementAndGet();
			return "unexpected";
		}));
		Assertions.assertEquals(0, fallbackCount.get(), "批量回源结果应已写入本地缓存");
	}

	/**
	 * 验证 {@code multiGetList} 对重复缺失键自动去重、安全跳过空键且直接按原索引回填。
	 */
	@Test
	void multiGetListDeduplicatesMissingKeysAndHandlesNullElementsSafely() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String k1 = "list-hit-" + UUID.randomUUID();
		String k2 = "list-dup-" + UUID.randomUUID();
		String k3 = "list-miss-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(k1, k2, k3));

		manager.put(CacheDataType.GUILD_SIMPLE_INFO, k1, "hit-v1");
		List<List<String>> bulkArgs = new ArrayList<>();

		List<String> keysWithNullAndDup = new ArrayList<>();
		keysWithNullAndDup.add(k1);
		keysWithNullAndDup.add(null);
		keysWithNullAndDup.add(k2);
		keysWithNullAndDup.add(k2);
		keysWithNullAndDup.add(k3);

		List<String> res = manager.multiGetList(
				CacheDataType.GUILD_SIMPLE_INFO,
				keysWithNullAndDup,
				missing -> {
					bulkArgs.add(List.copyOf(missing));
					return List.of("loaded-v2", "loaded-v3");
				},
				null);

		Assertions.assertEquals(1, bulkArgs.size());
		Assertions.assertEquals(List.of(k2, k3), bulkArgs.getFirst(), "重复缺失键必须去重后再交由批量加载器");
		Assertions.assertEquals(5, res.size());
		Assertions.assertEquals("hit-v1", res.get(0));
		Assertions.assertNull(res.get(1));
		Assertions.assertEquals("loaded-v2", res.get(2));
		Assertions.assertEquals("loaded-v2", res.get(3));
		Assertions.assertEquals("loaded-v3", res.get(4));
	}

	/**
	 * 验证 {@link RedisLocalCache} 在热缓存命中与无 Redis 环境下依然无条件拦截 EventLoop 线程，且 {@code getOrDefault} 不会将默认值污染写入全局缓存。
	 */
	@Test
	void redisLocalCacheRejectsEventLoopEvenOnWarmCacheAndDoesNotCacheDefaultValue() throws Exception {
		RedisLocalCache localCache = RedisLocalCache.getInstance();
		String warmKey = "rlc-warm-" + UUID.randomUUID();
		String missKey = "rlc-miss-" + UUID.randomUUID();
		try {
			localCache.put(warmKey, "warm-val");
			Assertions.assertEquals("warm-val", localCache.get(warmKey));

			Assertions.assertEquals("fallback-val", localCache.getOrDefault(missKey, "fallback-val"));
			Assertions.assertNull(localCache.get(missKey), "getOrDefault 未命中时不得将调用方默认值污染写入本地缓存");

			io.vertx.core.Vertx vertx = io.vertx.core.Vertx.vertx();
			try {
				CompletableFuture<Throwable> getErr = new CompletableFuture<>();
				CompletableFuture<Throwable> multiGetErr = new CompletableFuture<>();
				CompletableFuture<Throwable> putErr = new CompletableFuture<>();
				vertx.runOnContext(v -> {
					try {
						localCache.get(warmKey);
						getErr.complete(null);
					} catch (Throwable t) {
						getErr.complete(t);
					}
					try {
						localCache.multiGet(warmKey);
						multiGetErr.complete(null);
					} catch (Throwable t) {
						multiGetErr.complete(t);
					}
					try {
						localCache.put(warmKey, "bad");
						putErr.complete(null);
					} catch (Throwable t) {
						putErr.complete(t);
					}
				});
				Assertions.assertInstanceOf(IllegalStateException.class, getErr.get(5, TimeUnit.SECONDS));
				Assertions.assertInstanceOf(IllegalStateException.class, multiGetErr.get(5, TimeUnit.SECONDS));
				Assertions.assertInstanceOf(IllegalStateException.class, putErr.get(5, TimeUnit.SECONDS));
			} finally {
				vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			}
		} finally {
			localCache.invalidate(warmKey);
			localCache.invalidate(missKey);
		}
	}
}
