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

	/**
	 * 验证后端基础设施瞬态不可用时（{@link SimpleCacheManager#transientUnavailable(String)} 或 Redis 未初始化）绝不写入负缓存，
	 * 恢复后下一次读取必须立即回源拿到真实值。
	 */
	@Test
	void transientUnavailableSkipsNegativeCachingForSingleAndBulkLoads() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String singleKey = "transient-single-" + UUID.randomUUID();
		String bulkKey = "transient-bulk-" + UUID.randomUUID();
		String redisKey = "transient-redis-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(singleKey, bulkKey));

		AtomicInteger singleCalls = new AtomicInteger();
		String first = manager.get(CacheDataType.GUILD_SIMPLE_INFO, singleKey, k -> {
			if (singleCalls.incrementAndGet() == 1) {
				throw SimpleCacheManager.transientUnavailable("cross node empty");
			}
			return "recovered-guild";
		});
		Assertions.assertNull(first);
		String second = manager.get(CacheDataType.GUILD_SIMPLE_INFO, singleKey, k -> {
			singleCalls.incrementAndGet();
			return "recovered-guild";
		});
		Assertions.assertEquals("recovered-guild", second);
		Assertions.assertEquals(2, singleCalls.get(), "瞬态不可用不得被负缓存，恢复后必须重新回源");

		AtomicInteger bulkCalls = new AtomicInteger();
		List<String> bulkFirst = manager.multiGetList(CacheDataType.GUILD_SIMPLE_INFO, List.of(bulkKey), missing -> {
			if (bulkCalls.incrementAndGet() == 1) {
				throw SimpleCacheManager.transientUnavailable("redis down");
			}
			return List.of("recovered-bulk");
		}, null);
		Assertions.assertEquals(1, bulkFirst.size());
		Assertions.assertNull(bulkFirst.get(0));
		List<String> bulkSecond = manager.multiGetList(CacheDataType.GUILD_SIMPLE_INFO, List.of(bulkKey), missing -> {
			bulkCalls.incrementAndGet();
			return List.of("recovered-bulk");
		}, null);
		Assertions.assertEquals("recovered-bulk", bulkSecond.get(0));
		Assertions.assertEquals(2, bulkCalls.get(), "批量瞬态不可用不得负缓存缺失键");

		// 离线单测环境 RedisUtil.getRedis() == null，REDIS_CACHE 默认加载器不得写入 NullValue 负缓存
		Assertions.assertNull(manager.get(CacheDataType.REDIS_CACHE, redisKey));
		Assertions.assertNull(manager.getSyncCache(CacheDataType.REDIS_CACHE).getIfPresent(redisKey),
				"Redis 客户端未就绪时绝不能将 NullValue 写入 REDIS_CACHE 本地缓存");
	}

	/**
	 * 验证 {@code multiGet} / {@code multiGetList} 回源期间发生并发 {@code put} 或 {@code evict} 时，
	 * 旧值不会覆盖新写，也不会复活已删除键。
	 */
	@Test
	void multiGetDoesNotOverwriteConcurrentPutOrResurrectEvictedKey() throws Exception {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String putRaceKey = "race-put-" + UUID.randomUUID();
		String evictRaceKey = "race-evict-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(putRaceKey, evictRaceKey));

		CountDownLatch loaderEntered = new CountDownLatch(1);
		CountDownLatch allowLoaderFinish = new CountDownLatch(1);

		CompletableFuture<List<String>> bulkFuture = CompletableFuture.supplyAsync(() -> manager.multiGetList(
				CacheDataType.GUILD_SIMPLE_INFO,
				List.of(putRaceKey, evictRaceKey),
				missing -> {
					loaderEntered.countDown();
					try {
						Assertions.assertTrue(allowLoaderFinish.await(5, TimeUnit.SECONDS));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
					return List.of("stale-v1", "stale-deleted");
				},
				null));

		Assertions.assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
		manager.put(CacheDataType.GUILD_SIMPLE_INFO, putRaceKey, "fresh-v2");
		manager.evict(CacheDataType.GUILD_SIMPLE_INFO, evictRaceKey);
		allowLoaderFinish.countDown();

		bulkFuture.get(5, TimeUnit.SECONDS);

		Assertions.assertEquals("fresh-v2",
				manager.get(CacheDataType.GUILD_SIMPLE_INFO, putRaceKey, k -> "unexpected-reload"),
				"批量回源旧值绝不能覆盖并发写入的新值");
		Assertions.assertNull(manager.getSyncCache(CacheDataType.GUILD_SIMPLE_INFO).getIfPresent(evictRaceKey),
				"批量回源旧值绝不能复活并发 evict 删除的键");
	}

	/**
	 * 验证非玩家级缓存类型（{@code playerScoped == false}）在 {@code evictPlayerData}/{@code evictAllPlayerCache} 时直接短路，
	 * 避免全量克隆 keySet 与误驱逐同 ID 公会缓存。
	 */
	@Test
	void evictPlayerDataShortCircuitsNonPlayerScopedCacheTypes() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		long id = 987654321L;
		String exactKey = String.valueOf(id);
		String suffixedKey = "guild:" + id;
		touchedKeys.addAll(List.of(exactKey, suffixedKey));

		manager.put(CacheDataType.GUILD_SIMPLE_INFO, exactKey, "guild-exact");
		manager.put(CacheDataType.GUILD_SIMPLE_INFO, suffixedKey, "guild-suffixed");

		manager.evictAllPlayerCache(id);
		manager.evictPlayerData(CacheDataType.GUILD_SIMPLE_INFO, id);

		Assertions.assertEquals("guild-exact", manager.get(CacheDataType.GUILD_SIMPLE_INFO, exactKey, k -> "miss"));
		Assertions.assertEquals("guild-suffixed", manager.get(CacheDataType.GUILD_SIMPLE_INFO, suffixedKey, k -> "miss"));
	}

	/**
	 * 验证 256 分片版本戳机制：批量回源期间并发修改不同分片的无关 key 不会导致当前批次放弃回填本地缓存（防填充饥饿）；
	 * 同时验证 {@code SimpleCacheManager.put(REDIS_CACHE, ...)} 在无 Redis 环境下不抛 NPE，且 {@code RedisLocalCache.delete} 必然失效本地缓存。
	 */
	@Test
	void stripedMutationSeqPreventsUnrelatedWriteStarvationAndHandlesOfflineRedisPutDelete() throws Exception {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String targetKey = "stripe-target-" + UUID.randomUUID();
		int targetStripe = targetKey.hashCode() & 255;
		String unrelatedKey = "stripe-other-0";
		for (int i = 1; i < 1000; i++) {
			String candidate = "stripe-other-" + i + "-" + UUID.randomUUID();
			if ((candidate.hashCode() & 255) != targetStripe) {
				unrelatedKey = candidate;
				break;
			}
		}
		touchedKeys.addAll(List.of(targetKey, unrelatedKey));

		CountDownLatch loaderEntered = new CountDownLatch(1);
		CountDownLatch allowLoaderFinish = new CountDownLatch(1);

		CompletableFuture<List<String>> bulkFuture = CompletableFuture.supplyAsync(() -> manager.multiGetList(
				CacheDataType.GUILD_SIMPLE_INFO,
				List.of(targetKey),
				missing -> {
					loaderEntered.countDown();
					try {
						Assertions.assertTrue(allowLoaderFinish.await(5, TimeUnit.SECONDS));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
					return List.of("populated-value");
				},
				null));

		Assertions.assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
		manager.put(CacheDataType.GUILD_SIMPLE_INFO, unrelatedKey, "unrelated-write");
		allowLoaderFinish.countDown();

		Assertions.assertEquals(List.of("populated-value"), bulkFuture.get(5, TimeUnit.SECONDS));
		Assertions.assertEquals("populated-value",
				manager.get(CacheDataType.GUILD_SIMPLE_INFO, targetKey, k -> "should-not-reload"),
				"不同分片的无关写入不得阻止当前 multiGet 结果回填本地缓存");

		String redisCacheKey = "offline-redis-put-" + UUID.randomUUID();
		try {
			manager.put(CacheDataType.REDIS_CACHE, redisCacheKey, "local-val");
			Assertions.assertEquals("local-val", manager.get(CacheDataType.REDIS_CACHE, redisCacheKey));
		} finally {
			manager.evict(CacheDataType.REDIS_CACHE, redisCacheKey);
		}

		RedisLocalCache localCache = RedisLocalCache.getInstance();
		String rlcKey = "offline-rlc-del-" + UUID.randomUUID();
		localCache.put(rlcKey, "v1");
		Assertions.assertEquals("v1", localCache.get(rlcKey));
		Assertions.assertFalse(localCache.delete(rlcKey));
		Assertions.assertNull(localCache.get(rlcKey), "RedisLocalCache.delete 必须在 finally 中确保本地缓存失效");
	}

	/**
	 * 验证 {@code multiGetList} 在批量加载器返回截断列表时，不得将尾部缺失索引写入 {@code NullValue} 负缓存。
	 */
	@Test
	void multiGetListDoesNotNegativeCacheTruncatedTailEntries() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String k1 = "trunc-1-" + UUID.randomUUID();
		String k2 = "trunc-2-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(k1, k2));

		List<String> first = manager.multiGetList(
				CacheDataType.GUILD_SIMPLE_INFO,
				List.of(k1, k2),
				missing -> List.of("v1-only"),
				null);
		Assertions.assertEquals("v1-only", first.get(0));
		Assertions.assertNull(first.get(1));

		Assertions.assertNotNull(manager.getSyncCache(CacheDataType.GUILD_SIMPLE_INFO).getIfPresent(k1));
		Assertions.assertNull(manager.getSyncCache(CacheDataType.GUILD_SIMPLE_INFO).getIfPresent(k2),
				"bulkLoader 返回长度不足时不得对截断尾部 key 写入负缓存");
	}

	/**
	 * 验证 {@link cn.game.util.LuaScriptUtil} 新增 {@code ZSET_ADJUST_SCORE} 脚本类路径可正常加载，
	 * 且 {@code executeLuaScriptBatchAsync} 对空批早退、对键值长度不匹配快速抛参错。
	 */
	@Test
	void luaAdjustScoreScriptLoadsAndBatchValidatesArguments() {
		String content = cn.game.util.LuaScriptUtil.LuaScript.ZSET_ADJUST_SCORE.getContent();
		Assertions.assertNotNull(content, "zset_adjust_score.lua 必须存在于 classpath /lua/ 目录");
		Assertions.assertTrue(content.contains("ZSCORE") && content.contains("ZADD"));

		List<Object> emptyRes = cn.game.util.LuaScriptUtil.executeLuaScriptBatchAsync(
				cn.game.util.LuaScriptUtil.LuaScript.ZSET_ADJUST_SCORE,
				org.redisson.client.codec.StringCodec.INSTANCE,
				List.of(),
				List.of()).toCompletableFuture().join();
		Assertions.assertTrue(emptyRes.isEmpty());

		Assertions.assertThrows(IllegalArgumentException.class, () -> cn.game.util.LuaScriptUtil.executeLuaScriptBatchAsync(
				cn.game.util.LuaScriptUtil.LuaScript.ZSET_ADJUST_SCORE,
				org.redisson.client.codec.StringCodec.INSTANCE,
				List.of(List.of("k1")),
				List.of()));
	}

	/**
	 * 验证 Map 版 {@code multiGet} 在 {@code bulkLoader} 返回 {@code null} 时不得将缺失键写入负缓存。
	 */
	@Test
	void multiGetMapDoesNotNegativeCacheWhenBulkLoaderReturnsNull() {
		SimpleCacheManager manager = SimpleCacheManager.getInstance();
		String k1 = "map-null-1-" + UUID.randomUUID();
		String k2 = "map-null-2-" + UUID.randomUUID();
		touchedKeys.addAll(List.of(k1, k2));

		List<String> res = manager.multiGet(
				CacheDataType.GUILD_SIMPLE_INFO,
				List.of(k1, k2),
				missing -> null,
				null);
		Assertions.assertEquals(2, res.size());
		Assertions.assertNull(res.get(0));
		Assertions.assertNull(res.get(1));
		Assertions.assertNull(manager.getSyncCache(CacheDataType.GUILD_SIMPLE_INFO).getIfPresent(k1),
				"Map 版 bulkLoader 返回 null 时不得写入 NullValue 负缓存");
		Assertions.assertNull(manager.getSyncCache(CacheDataType.GUILD_SIMPLE_INFO).getIfPresent(k2),
				"Map 版 bulkLoader 返回 null 时不得写入 NullValue 负缓存");
	}
}
