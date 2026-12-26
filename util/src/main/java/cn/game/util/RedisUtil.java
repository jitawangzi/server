package cn.game.util;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.redisson.Redisson;
import org.redisson.api.BatchResult;
import org.redisson.api.RBatch;
import org.redisson.api.RBucket;
import org.redisson.api.RFuture;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.Config;
import com.ctrip.framework.apollo.ConfigService;

import cn.game.util.ai.annotation.AiExport;
import cn.game.util.log.LogContext;
import cn.game.util.perf.PerfTelemetry;


/**
 * Redisson操作工具类，封装常用方法
 * 
 * 后续看看增加Vert.x的Redis客户端，回调线程更自然。 
 * 2021年3月11日 下午3:07:23
 * @author SYQ
 */
public class RedisUtil {

	private static Logger logger = LoggerFactory.getLogger(RedisUtil.class);

	static final String configFile = System.getProperty("redisson", "redisson.yaml");

	private static volatile RedissonClient redis;

	private RedisUtil() {

	}

	/**
	 * 使用高级功能如集合等等，可以获取redis实例进行操作，一般的存储读取使用封装好的方法
	 * @return
	 */
	@AiExport
	public static RedissonClient getRedis() {
		return redis;
	}

	public static void init() throws IOException {

		Config redisConfig = ConfigService.getConfig("redisson");
		String content = redisConfig.getProperty("redisson", "");
		org.redisson.config.Config config = org.redisson.config.Config.fromYAML(content);
		redis = Redisson.create(config);

		logger.info("=== Redisson Connection Test ===\\n");
		// 1. 配置信息
		printConfig(config);

		// 2. 基本操作测试
		testBasicOps(redis);
		// 定期打印连接池状态
//	    ClusterServersConfig clusterConfig = redis.getConfig().useClusterServers();
//	    logger.info("Master pool size: {}, min idle: {}", 
//	        clusterConfig.getMasterConnectionPoolSize(),
//	        clusterConfig.getMasterConnectionMinimumIdleSize());

	}

	// 仅纳入无业务歧义的凭据前缀词（长复合词置于短词之前，防止 SECRET_KEY_*/SESSION_ID_* 被短前缀抢先切分），
	// 刻意不包含裸 ticket/sign（避免误伤游戏内副本门票/活动入场券或签到等业务缓存 Key）
	private static final java.util.regex.Pattern SENSITIVE_KEY_PATTERN = java.util.regex.Pattern.compile(
			"(?is)^((?:.*?[_:-])??(?:passport[_:-]?session[_:-]?ids?|passport[_:-]?session|session[_-]?ids?|session[_-]?keys?|secret[_-]?access[_-]?keys?|secret[_-]?keys?|app[_-]?secrets?|access[_-]?tokens?|refresh[_-]?tokens?|access[-_]?keys?(?:[-_]?id)?|api[_-]?v3[_-]?key|api[_-]?keys?|mch[_-]?key|partner[_-]?key|encoding[_-]?aes[_-]?key|aes[_-]?key|rsa[_-]?key|signing[_-]?keys?|authorized[_-]?keys?|master[_-]?keys?|encryption[_-]?keys?|js[_-]?code|jsapi[_-]?tickets?|pay[_-]?sig(?:n)?|private[_-]?keys?|receipt[_-]?data|passwords?|passwd|passphrase|pwd|jwt|tokens?|(?:set[_-]?)?cookies?|authorization|session|secrets?|receipt|credentials?)[_:-])(.+)$");
	private static final java.util.regex.Pattern STATIC_LOCK_KEY_SUFFIX = java.util.regex.Pattern.compile(
			"(?i)^(?:refresh|init|sync|update|load|clean|expire)$");

	/**
	 * 对包含敏感凭据后缀的 Redis Key（如 PASSPORT_SESSION_xxx、session-xxx 或 PASSPORT_SESSION_xxx_LOCK）
	 * 保留前缀与静态锁后缀并脱敏凭据段，豁免不含动态凭据的静态锁名（如 *_REFRESH_LOCK）。
	 *
	 * @param key 原始 Redis Key
	 * @return 脱敏后的 Key
	 */
	public static String maskKey(String key) {
		if (key == null || key.isEmpty()) {
			return key;
		}
		String lockSuffix = "";
		String baseKey = key;
		if (key.length() > 5) {
			String tail = key.substring(key.length() - 5);
			char sep = tail.charAt(0);
			if ((sep == '_' || sep == ':' || sep == '-') && "lock".equalsIgnoreCase(tail.substring(1))) {
				lockSuffix = tail;
				baseKey = key.substring(0, key.length() - 5);
			}
		}
		java.util.regex.Matcher matcher = SENSITIVE_KEY_PATTERN.matcher(baseKey);
		if (matcher.matches()) {
			String secretPart = matcher.group(2);
			if (!lockSuffix.isEmpty() && STATIC_LOCK_KEY_SUFFIX.matcher(secretPart).matches()) {
				return key;
			}
			return matcher.group(1) + LogContext.maskSecret(secretPart) + lockSuffix;
		}
		return key;
	}

	public static String maskKeys(String... keys) {
		if (keys == null) {
			return "null";
		}
		String[] masked = new String[keys.length];
		for (int i = 0; i < keys.length; i++) {
			masked[i] = maskKey(keys[i]);
		}
		return java.util.Arrays.toString(masked);
	}

	public static String maskKeys(List<String> keys) {
		if (keys == null) {
			return "null";
		}
		List<String> masked = new ArrayList<>(keys.size());
		for (String key : keys) {
			masked.add(maskKey(key));
		}
		return masked.toString();
	}

	/**
	 * 异步设置值
	 * @param key
	 * @param value
	 * @return 
	 */
	public static <V> RFuture<Void> setAsync(String key, V value) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RBucket<V> bucket = redis.getBucket(key);
		RFuture<Void> futrue = bucket.setAsync(value);
		futrue.onComplete((k, v) -> {
			if (v != null) {
				try (LogContext.Scope logScope = logSnap.attach()) {
					logger.error("redisson set error key={}, valueType={}", maskKey(key), value == null ? "null" : value.getClass().getSimpleName(), v);
				}
			}
		});
		return PerfTelemetry.observeRedisFuture("SET", key, futrue);
	}

	/**
	 * 异步设置，带过期时间
	 * @param key
	 * @param value
	 * @param expire
	 * @param timeUnit
	 * @return 
	 * @return 
	 */
	public static <V> RFuture<Void> setAsync(String key, V value, int expire, TimeUnit timeUnit) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RBucket<V> bucket = redis.getBucket(key);
		RFuture<Void> futrue = bucket.setAsync(value, expire, timeUnit);
		futrue.onComplete((k, v) -> {
			if (v != null) {
				try (LogContext.Scope logScope = logSnap.attach()) {
					logger.error("redisson set error key={}, valueType={}", maskKey(key), value == null ? "null" : value.getClass().getSimpleName(), v);
				}
			}
		});
		return PerfTelemetry.observeRedisFuture("SET", key, futrue);
	}
	
	/**
	 * 异步设置，带过期时间,key不存在才设置
	 * @param key
	 * @param value
	 * @param expire
	 * @param timeUnit
	 * @return 
	 */
	public static <V> RFuture<Boolean> trySetAsync(String key, V value, int expire, TimeUnit timeUnit) {
		RBucket<V> bucket = redis.getBucket(key);
		return PerfTelemetry.observeRedisFuture("TRY_SET", key, bucket.trySetAsync(value, expire, timeUnit));
	}

	/**
	 * 同步设置，带过期时间,key不存在才设置
	 * @param key
	 * @param value
	 * @param expire
	 * @param timeUnit
	 * @return 
	 */
	public static <V> boolean trySet(String key, V value, int expire, TimeUnit timeUnit) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			boolean res = bucket.trySet(value, expire, timeUnit);
			ok = true;
			return res;
		} finally {
			PerfTelemetry.recordRedisSync("TRY_SET_SYNC", key, startNs, jfr, ok);
		}
	}
	/** 
	 * 同步设置，key不存在才设置
	 * @param <V>
	 * @param key
	 * @param value
	 * @return
	 */
	public static <V> boolean trySet(String key, V value) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			boolean res = bucket.trySet(value);
			ok = true;
			return res;
		} finally {
			PerfTelemetry.recordRedisSync("TRY_SET_SYNC", key, startNs, jfr, ok);
		}
	}

	public static <V> RFuture<Boolean> compareAndSetAsync(String key, V expect, V update) {
		RBucket<V> bucket = redis.getBucket(key);
		return PerfTelemetry.observeRedisFuture("CAS", key, bucket.compareAndSetAsync(expect, update));
	}

	/**
	 * 设置成功后在 Redisson Netty 线程执行回调（仅限非实体邮箱的遗留 EventLoop 链路，玩家虚拟线程业务请统一使用同步 {@link #set(String, Object)}）。
	 *
	 * @deprecated 玩家与跨服业务已在 JDK 25 虚拟线程内全面同步化，请使用 {@link #set(String, Object)}。
	 */
	@Deprecated
	public static <V> void setAsyncAndRun(String key, V value, Consumer<Boolean> consumer) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RBucket<V> bucket = redis.getBucket(key);
		RFuture<Void> futrue = PerfTelemetry.observeRedisFuture("SET", key, bucket.setAsync(value));
		futrue.onComplete((k, v) -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (v != null) {
					logger.error("redisson set error key={}, valueType={}", maskKey(key), value == null ? "null" : value.getClass().getSimpleName(), v);
				}
				consumer.accept(futrue.isSuccess());
			}
		});
	}

	/**
	 * 同步设置值（虚拟线程业务首选）。
	 *
	 * @param key 缓存键
	 * @param value 缓存值
	 */
	public static <V> void set(String key, V value) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			bucket.set(value);
			ok = true;
		} finally {
			PerfTelemetry.recordRedisSync("SET_SYNC", key, startNs, jfr, ok);
		}
	}
	/**
	 * 同步设置值，带过期时间（虚拟线程业务首选）。
	 *
	 * @param <V> 值类型
	 * @param key 缓存键
	 * @param value 缓存值
	 * @param expire 过期数值
	 * @param timeUnit 时间单位
	 */
	public static <V> void set(String key, V value, int expire, TimeUnit timeUnit) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			bucket.set(value, expire, timeUnit);
			ok = true;
		} finally {
			PerfTelemetry.recordRedisSync("SET_SYNC", key, startNs, jfr, ok);
		}
	}

	/**
	 * 异步获取所有 key 后在 Netty 回调线程执行逻辑（至少传入两个 key）。
	 *
	 * @deprecated 玩家与跨服业务请改用同步 {@link #createBatch()} 或 {@link #get(String)}。
	 */
	@Deprecated
	public static void getAndRunAsyncBatch(Consumer<List<?>> consumer, String... keys) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RFuture<BatchResult<?>> future = getAsyncFutureBatch(keys);
		future.onComplete((r, e) -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (e != null) {
					logger.error("get keys[{}] error", maskKeys(keys), e);
				}
				try {
					consumer.accept(r == null || r.getResponses() == null ? new ArrayList<>() : r.getResponses());
				} catch (Exception ee) {
					logger.error(" getAndRunAsyncBatch err , key[{}]  ", maskKeys(keys), ee);
				}
			}
		});
	}
	/**
	 * 异步获取 key 后在 Netty 回调线程执行逻辑。
	 *
	 * @deprecated 玩家与跨服业务请改用同步 {@link #get(String)}。
	 */
	@Deprecated
	public static <V> void getAndRunAsync(String key, Consumer<V> consumer) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RFuture<V> future = getAsync(key);
		future.onComplete((r, e) -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (e != null) {
					logger.error("get key[{}] error", maskKey(key), e);
				}
				try {
					consumer.accept(r);
				} catch (Exception ee) {
					logger.error(" getAndRunAsync err , key[{}] ", maskKey(key), ee);
				}
			}
		});
	}
	/**
	 * 异步批量设置key
	 * @param keys
	 * @param values
	 */
	public static void setAsyncBatch(List<String> keys, List<?> values) {
		if (keys == null || values == null || keys.size() != values.size()) {
			throw new IllegalArgumentException("setAsyncBatch keys and values must be non-null and have equal size");
		}
		if (keys.isEmpty()) {
			return;
		}
		final LogContext.Snapshot logSnap = LogContext.capture();
		RBatch batch = redis.createBatch();

		for (int i = 0; i < keys.size(); i++) {
			batch.getBucket(keys.get(i)).setAsync(values.get(i));
		}
		String sampleKey = keys.get(0);
		RFuture<BatchResult<?>> executeAsync = PerfTelemetry.observeRedisFuture("BATCH_SET", sampleKey, batch.executeAsync());
		executeAsync.onComplete((r, e) -> {
			if (e != null) {
				try (LogContext.Scope logScope = logSnap.attach()) {
					logger.error("set keys[{}]  error", maskKeys(keys), e);
				}
			}
		});

	}
	/**
	 * 异步批量设置key，返回Futrue
	 * @param keys
	 * @param values
	 * @return
	 */
	public static RFuture<BatchResult<?>> setAsyncBatch2(List<String> keys, List<?> values) {
		if (keys == null || values == null || keys.size() != values.size()) {
			throw new IllegalArgumentException("setAsyncBatch2 keys and values must be non-null and have equal size");
		}
		RBatch batch = redis.createBatch();

		for (int i = 0; i < keys.size(); i++) {
			batch.getBucket(keys.get(i)).setAsync(values.get(i));
		}
		String sampleKey = keys.isEmpty() ? "*" : keys.get(0);
		return PerfTelemetry.observeRedisFuture("BATCH_SET", sampleKey, batch.executeAsync());

	}
	
	public static <V> RFuture<Boolean> deleteAsync(String key) {
		RBucket<V> bucket = redis.getBucket(key);
		return PerfTelemetry.observeRedisFuture("DEL", key, bucket.deleteAsync());
	}

	public static <V> boolean delete(String key) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			boolean res = bucket.delete();
			ok = true;
			return res;
		} finally {
			PerfTelemetry.recordRedisSync("DEL_SYNC", key, startNs, jfr, ok);
		}
	}

	/**
	 * 获取keys的异步查询结果
	 * @param keys
	 * @return
	 */
	private static RFuture<BatchResult<?>> getAsyncFutureBatch(String... keys) {

		if (keys == null || keys.length == 0) { 
			throw new IllegalArgumentException(" keys is null"); 
		}
		RBatch batch = redis.createBatch();
		for (int i = 0; i < keys.length; i++) {
			batch.getBucket(keys[i]).getAsync();
		}
		return PerfTelemetry.observeRedisFuture("BATCH_GET", keys[0], batch.executeAsync());
	}
	/**
	 * 异步获取key
	 * @param <V>
	 * @param key
	 * @return
	 */
	public static <V> RFuture<V> getAsync(String key) {
		RBucket<V> bucket = redis.getBucket(key);
		return PerfTelemetry.observeRedisFuture("GET", key, bucket.getAsync());
	}

	/**
	 * 同步方法，等待异步查询结果并消费，如果没有数据，结果是空的ArrayList
	 * @param action
	 * @param keys
	 * @throws InterruptedException
	 * @throws ExecutionException
	 * @throws TimeoutException
	 */
	public static void getAndWaitAsyncBatch(Consumer<List<?>> action, String... keys) throws InterruptedException,
			ExecutionException, TimeoutException {
		action.accept(getAndWaitAsyncResult(keys));
	}
	/**
	 * 等待异步批量查询结果
	 * @param keys
	 * @return 非空
	 * @throws InterruptedException
	 * @throws ExecutionException
	 * @throws TimeoutException
	 */
	public static List<?> getAndWaitAsyncResult(String... keys) throws InterruptedException, ExecutionException, TimeoutException {
		
		RFuture<BatchResult<?>> batcchFuture = getAsyncFutureBatch(keys);
		BatchResult<?> batchResult = batcchFuture.get(LockUtil.waitTime, TimeUnit.SECONDS);
		return batchResult == null || batchResult.getResponses() == null ? new ArrayList<>() : batchResult.getResponses();
	}

	/**
	 * 同步获取key的值
	 * @param <V>
	 * @param key
	 * @return
	 */
	public static <V> V get(String key) {
		long startNs = System.nanoTime();
		PerfTelemetry.RedisOpEvent jfr = PerfTelemetry.beginRedisJfr();
		boolean ok = false;
		try {
			RBucket<V> bucket = redis.getBucket(key);
			V val = bucket.get();
			ok = true;
			return val;
		} finally {
			PerfTelemetry.recordRedisSync("GET_SYNC", key, startNs, jfr, ok);
		}
	}
	
	private static void printConfig(org.redisson.config.Config config) {
        logger.info("--- Configuration ---");
        if (config.isClusterConfig()) {
            logger.info("Mode: CLUSTER");
            logger.info("Nodes: {}", LogContext.maskSensitiveText(String.valueOf(config.useClusterServers().getNodeAddresses())));
            logger.info("Master pool: " + config.useClusterServers().getMasterConnectionPoolSize());
            logger.info("Slave pool: " + config.useClusterServers().getSlaveConnectionPoolSize());
            logger.info("Read mode: " + config.useClusterServers().getReadMode());
        } else {
            logger.info("Mode: SINGLE");
            logger.info("Address: {}", LogContext.maskSensitiveText(String.valueOf(config.useSingleServer().getAddress())));
            logger.info("Pool size: " + config.useSingleServer().getConnectionPoolSize());
        }
    }
    
    private static void testBasicOps(RedissonClient redisson) {
        logger.info("--- Basic Operations ---");
        
        String testKey = "test_" + System.currentTimeMillis();
        RBucket<String> bucket = redisson.getBucket(testKey);
        
        // 写入
        bucket.set("Hello Redisson 3.52.0");
        logger.info("✓ Write successful");
        
        // 读取
        String value = bucket.get();
        logger.info("✓ Read successful: " + value);
        
        // 删除
        bucket.delete();
        logger.info("✓ Delete successful\n");
    }
    
    private static void stressTest(RedissonClient redisson, int usersPerSecond, int opsPerUser) 
            throws InterruptedException {
        
        logger.info("--- Stress Test ---");
        logger.info("Simulating: " + usersPerSecond + " users/sec × " + opsPerUser + " ops/user");
        
        ExecutorService executor = Executors.newFixedThreadPool(50);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);
        
        int totalUsers = usersPerSecond * 5; // 测试5秒
        long startTime = System.currentTimeMillis();
        
        for (int i = 0; i < totalUsers; i++) {
            final int userId = i;
            
            executor.submit(() -> {
                try {
                    // 模拟每个用户的多次操作
                    for (int op = 0; op < opsPerUser; op++) {
                        String key = "PLAYER_SERVER_ID_" + userId;
                        RBucket<String> bucket = redisson.getBucket(key);
                        bucket.set("server_xy_game_1");
                        bucket.get();
                    }
                    successCount.incrementAndGet();
                } catch (Exception e) {
                    errorCount.incrementAndGet();
                    System.err.println("Error for user " + userId + ": " + e.getMessage());
                }
            });
            
            // 控制速率：每秒 usersPerSecond 个用户
            if ((i + 1) % usersPerSecond == 0) {
                Thread.sleep(1000);
            }
        }
        
        executor.shutdown();
        executor.awaitTermination(60, TimeUnit.SECONDS);
        
        long duration = System.currentTimeMillis() - startTime;
        int totalOps = totalUsers * opsPerUser;
        
        logger.info("\nResults:");
        logger.info("  Total users: " + totalUsers);
        logger.info("  Total operations: " + totalOps);
        logger.info("  Success: " + successCount.get());
        logger.info("  Errors: " + errorCount.get());
        logger.info("  Duration: " + duration + "ms");
        logger.info("  QPS: " + (totalOps * 1000 / duration));
        
        if (errorCount.get() > 0) {
            System.err.println("\n✗ Test failed with " + errorCount.get() + " errors!");
        } else {
            logger.info("\n✓ Stress test passed!");
        }
    }
}
