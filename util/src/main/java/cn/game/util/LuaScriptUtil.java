package cn.game.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RScript;
import org.redisson.api.RScriptAsync;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**    
 * redis lua脚本工具类
 * 2024年9月12日 20:00:45
 * @author SYQ
 */
public class LuaScriptUtil {
	private static final Logger logger = LoggerFactory.getLogger(LuaScriptUtil.class);
	// 慢脚本阈值（毫秒）
	private static volatile long SLOW_THRESHOLD_MS = 50L;
	
	public enum LuaScript {
		UPDATE_SET_SCORE_IF_GREATER("update_set_score_if_greater.lua", "更新值set分数如果新值更大", true),
		SUBTRACT_HASH_IF_NON_NEGATIVE("subtract_hash_if_non_negative.lua", "减少hash表中指定字段的数值，确保结果不为负数", true),
		UPDATE_HASH_CONDITIONAL("update_hash_conditional.lua", "只有当hash表中当前值等于期望值时才进行加减操作", true),
		INCREMENT_WITH_MAX("increment_with_max.lua", "增加值但不超过最大值", true),
		ADD_SET_WITH_LIMIT("add_set_with_limit.lua", "向集合添加元素，但限制集合大小不超过指定值", true),
		ADD_SET_BATCH_WITH_LIMIT("add_set_batch_with_limit.lua", "批量向集合添加元素，但限制集合大小不超过指定值", true),
		ADD_LIST_WITH_FIFO_LIMIT("add_list_with_fifo_limit.lua", "向列表添加元素，如果超过大小限制则移除最老的元素", true),
		ADD_LIST_BATCH_WITH_FIFO_LIMIT("add_list_batch_with_fifo_limit.lua", "向列表批量添加元素，如果超过大小限制则移除最老的元素", true),
		TRY_SET_WITH_EXPECT("try_set_with_expect.lua", "条件设置键值对并指定过期时间，仅当键不存在或当前值与预期值相同时才设置", true),
        ZSET_COPY_TOPN("zset_copy_topN.lua", "将源ZSET的前N名复制到目标ZSET，默认不清空目标,支持按member值筛选", true),
		DELETE_IF_MATCH("delete_if_match.lua", "匹配指定值时安全删除键", true),
		ZSET_ADJUST_SCORE("zset_adjust_score.lua", "原子增减ZSET分数（支持缺失初始化底分、下限钳位与时间小数位）", true),
        ; 

		private final String filename;
		private final String description;
		private String content;
		private final boolean useSha1;
		private volatile String sha1;

		LuaScript(String filename, String description, boolean useSha1) {
			this.filename = filename;
			this.description = description;
			this.useSha1 = useSha1;
		}

		public String getFilename() {
			return filename;
		}

		public String getDescription() {
			return description;
		}

		public String getContent() {
			LuaScriptUtil.ensureInitialized();
			return content;
		}

		public String getSha1() {
			LuaScriptUtil.ensureInitialized();
			return sha1;
		}

	}

	private static void ensureInitialized() {
		// 访问外部类静态方法以触发 LuaScriptUtil 静态块完成脚本加载
	}

	static {
		for (LuaScript script : LuaScript.values()) {
			try (InputStream inputStream = LuaScriptUtil.class.getResourceAsStream("/lua/" + script.getFilename())) {
				if (inputStream != null) {
					script.content = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
					if (script.useSha1) {
						script.sha1 = loadScript(script);
					}
				} else {
					logger.error("Cannot find Lua script file: {}", script.getFilename());
				}
			} catch (IOException e) {
				logger.error("Error reading Lua script file: {}", script.getFilename(), e);
			}
		}
	}


	// 可运行时调整阈值
	public static void setSlowThresholdMs(long thresholdMs) {
		if (thresholdMs < 0) {
			logger.warn("Slow threshold must be >= 0, got {}. Keep previous: {}", thresholdMs, SLOW_THRESHOLD_MS);
			return;
		}
		SLOW_THRESHOLD_MS = thresholdMs;
	}

	// 统一耗时日志打印
	private static void logDuration(String phase, LuaScript script, List<Object> keys, Object[] values, long elapsedMs, boolean retried,
			Throwable ex) {
		String base = String.format("LuaScript[%s] phase=%s keys=%d args=%d elapsed=%dms retried=%s", script.getFilename(), phase,
				(keys == null ? 0 : keys.size()), (values == null ? 0 : values.length), elapsedMs, retried);
		if (ex != null) {
			// 异常统一打 warn，附带异常
			logger.warn(base + " failed: " + ex.getMessage(), ex);
			return;
		}
		if (elapsedMs >= SLOW_THRESHOLD_MS) {
			logger.warn(base + " SLOW");
		} else {
			logger.debug(base);
		}
	}

	/** 
	 * 预加载Lua脚本，并返回脚本的SHA1哈希值
	 * @param script
	 * @return
	 */
	public static String loadScript(LuaScript script) {
		if (RedisUtil.getRedis() == null) {
			logger.warn("Redis client not initialized yet, skipping static loadScript for: {}", script.getFilename());
			return null;
		}
		RScript rScript = RedisUtil.getRedis().getScript();
		logger.debug("Script content: {}", script.getContent());
		return rScript.scriptLoad(script.getContent());
	}

	/**
	 * 异步执行 Lua 脚本
	 *
	 * 遇到 NOSCRIPT 时自动加载脚本，集群主从切换、节点重启时更为健壮。 
	 * @param script 要执行的脚本
	 * @param codec Redis 编解码器
	 * @param keys Redis 键列表
	 * @param values 脚本参数列表
	 * @param <T> 返回值类型
	 * @return 脚本执行结果
	 */
	public static <T> CompletionStage<T> executeLuaScriptAsync(LuaScript script, Codec codec, List<Object> keys, Object... values) {
		if (RedisUtil.getRedis() == null) {
			return CompletableFuture.completedFuture(null);
		}
		final RScript rScript = (codec == null) ? RedisUtil.getRedis().getScript() : RedisUtil.getRedis().getScript(codec);
		final long startNanos = System.nanoTime();

		// 如果不使用 sha1，直接 eval
		if (!script.useSha1) {
			CompletableFuture<T> cf = new CompletableFuture<>();
			rScript.evalAsync(RScript.Mode.READ_WRITE, script.getContent(), RScript.ReturnType.VALUE, keys, values)
					.whenComplete((val, ex) -> {
						long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
						if (ex != null) {
							logDuration("evalAsync(no-sha1)", script, keys, values, elapsedMs, false, ex);
							cf.completeExceptionally(ex);
						} else {
							logDuration("evalAsync(no-sha1)", script, keys, values, elapsedMs, false, null);
							@SuppressWarnings("unchecked")
							T casted = (T) val;
							cf.complete(casted);
						}
					});
			return cf;
		}

		if (script.getSha1() == null) {
			CompletableFuture<T> result = new CompletableFuture<>();
			rScript.scriptLoadAsync(script.getContent()).whenComplete((newSha, loadEx) -> {
				long reloadElapsed = (System.nanoTime() - startNanos) / 1_000_000L;
				logDuration("scriptLoadAsync(lazy)", script, keys, values, reloadElapsed, true, loadEx);
				if (loadEx != null) {
					result.completeExceptionally(loadEx);
					return;
				}
				updateScriptSha(script, newSha);
				rScript.evalShaAsync(RScript.Mode.READ_WRITE, newSha, RScript.ReturnType.VALUE, keys, values)
						.whenComplete((val2, ex2) -> {
							long evalElapsed = (System.nanoTime() - startNanos) / 1_000_000L;
							logDuration("evalShaAsync(after-lazy-load)", script, keys, values, evalElapsed, true, ex2);
							if (ex2 != null) {
								result.completeExceptionally(ex2);
							} else {
								@SuppressWarnings("unchecked")
								T casted2 = (T) val2;
								result.complete(casted2);
							}
						});
			});
			return result;
		}

		// 使用 EVALSHA，若遇到 NOSCRIPT 则自动 LOAD 并重试一次
		CompletableFuture<T> result = new CompletableFuture<>();

		rScript.evalShaAsync(RScript.Mode.READ_WRITE, script.getSha1(), RScript.ReturnType.VALUE, keys, values).whenComplete((val, ex) -> {
			long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

			if (ex == null) {
				logDuration("evalShaAsync", script, keys, values, elapsedMs, false, null);
				@SuppressWarnings("unchecked")
				T casted = (T) val;
				result.complete(casted);
				return;
			}

			// 非 NOSCRIPT，直接失败
			if (!isNoScript(ex)) {
				logDuration("evalShaAsync", script, keys, values, elapsedMs, false, ex);
				result.completeExceptionally(ex);
				return;
			}

			// NOSCRIPT：reload 脚本并重试一次
			final long reloadStart = System.nanoTime();
			rScript.scriptLoadAsync(script.getContent()).whenComplete((newSha, loadEx) -> {
				long reloadElapsed = (System.nanoTime() - reloadStart) / 1_000_000L;
				// 先记录 load 的耗时
				logDuration("scriptLoadAsync", script, keys, values, reloadElapsed, true, loadEx);
				if (loadEx != null) {
					result.completeExceptionally(loadEx);
					return;
				}

				// 更新脚本 sha1
				updateScriptSha(script, newSha);

				final long retryStart = System.nanoTime();
				rScript.evalShaAsync(RScript.Mode.READ_WRITE, newSha, RScript.ReturnType.VALUE, keys, values).whenComplete((val2, ex2) -> {
					long retryElapsed = (System.nanoTime() - retryStart) / 1_000_000L;
					// 记录重试的耗时
					logDuration("evalShaAsync(retry)", script, keys, values, retryElapsed, true, ex2);
					if (ex2 != null) {
						result.completeExceptionally(ex2);
					} else {
						@SuppressWarnings("unchecked")
						T casted2 = (T) val2;
						result.complete(casted2);
					}
				});
			});
		});

		return result;
	}

	/* 辅助方法：沿完整 cause 链判断是否为 NOSCRIPT 错误（设深度上限防循环引用） */
	private static boolean isNoScript(Throwable t) {
		Throwable cur = t;
		int depth = 0;
		while (cur != null && depth++ < 12) {
			String msg = cur.getMessage();
			if (msg != null && msg.toUpperCase().contains("NOSCRIPT")) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	/* 辅助方法：直接更新 volatile sha1 字段（空值不覆盖有效缓存），避免反射失败与 JMM 可见性隐患 */
	private static void updateScriptSha(LuaScript script, String newSha) {
		if (newSha != null && !newSha.isEmpty()) {
			script.sha1 = newSha;
		}
	}

	public static <T> T executeLuaScript(LuaScript script, Codec codec, List<Object> keys, Object... values) {
		if (RedisUtil.getRedis() == null) {
			return null;
		}
		RScript rScript = codec == null ? RedisUtil.getRedis().getScript() : RedisUtil.getRedis().getScript(codec);
		final long startNanos = System.nanoTime();
		if (!script.useSha1) {
			try {
				T res = rScript.eval(RScript.Mode.READ_WRITE, script.getContent(), RScript.ReturnType.VALUE, keys, values);
				long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
				logDuration("eval(no-sha1)", script, keys, values, elapsedMs, false, null);
				return res;
			} catch (Exception ex) {
				long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
				logDuration("eval(no-sha1)", script, keys, values, elapsedMs, false, ex);
				throw ex;
			}
		}

		if (script.getSha1() == null) {
			final long loadStart = System.nanoTime();
			String newSha = rScript.scriptLoad(script.getContent());
			long loadElapsed = (System.nanoTime() - loadStart) / 1_000_000L;
			logDuration("scriptLoad(lazy)", script, keys, values, loadElapsed, true, null);
			updateScriptSha(script, newSha);
		}

		try {
			T res = rScript.evalSha(RScript.Mode.READ_WRITE, script.getSha1(), RScript.ReturnType.VALUE, keys, values);
			long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
			logDuration("evalSha", script, keys, values, elapsedMs, false, null);
			return res;
		} catch (Exception ex) {
			long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
			// 如果不是 NOSCRIPT，直接记录并抛出
			if (!isNoScript(ex)) {
				logDuration("evalSha", script, keys, values, elapsedMs, false, ex);
				throw ex;
			}

			// NOSCRIPT：load + retry
			final long loadStart = System.nanoTime();
			String newSha = rScript.scriptLoad(script.getContent());
			long loadElapsed = (System.nanoTime() - loadStart) / 1_000_000L;
			logDuration("scriptLoad", script, keys, values, loadElapsed, true, null);
			updateScriptSha(script, newSha);

			final long retryStart = System.nanoTime();
			T res2 = rScript.evalSha(RScript.Mode.READ_WRITE, newSha, RScript.ReturnType.VALUE, keys, values);
			long retryElapsed = (System.nanoTime() - retryStart) / 1_000_000L;
			logDuration("evalSha(retry)", script, keys, values, retryElapsed, true, null);
			return res2;
		}
	}

	// 批量：每个调用对应一组 keys 和 values，返回每个调用的结果 Object 列表（由调用方再做类型映射）
	public static CompletionStage<List<Object>> executeLuaScriptBatchAsync(LuaScript script, Codec codec, List<List<Object>> batchedKeys,
			List<Object[]> batchedValues) {
		if (batchedKeys == null || batchedValues == null || batchedKeys.size() != batchedValues.size()) {
			throw new IllegalArgumentException("executeLuaScriptBatchAsync keys and values must be non-null and equal size");
		}
		if (batchedKeys.isEmpty()) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		return executeLuaScriptBatchAsync(script, codec, batchedKeys, batchedValues, 1, false);
	}

	private static CompletionStage<List<Object>> executeLuaScriptBatchAsync(
			LuaScript script,
			Codec codec,
			List<List<Object>> batchedKeys,
			List<Object[]> batchedValues,
			int remainingRetries,
			boolean lazyLoaded) {
		RedissonClient client = clientProvider();
		if (client == null) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		final long startNanos = System.nanoTime();

		if (script.useSha1 && script.getSha1() == null) {
			if (lazyLoaded) {
				return CompletableFuture.failedFuture(new IllegalStateException(
						"Lua script sha1 unavailable after lazy load: " + script.getFilename()));
			}
			CompletableFuture<List<Object>> result = new CompletableFuture<>();
			RScript loadScript = (codec == null) ? client.getScript() : client.getScript(codec);
			loadScript.scriptLoadAsync(script.getContent()).whenComplete((newSha, loadEx) -> {
				if (loadEx != null) {
					result.completeExceptionally(loadEx);
					return;
				}
				if (newSha == null || newSha.isEmpty()) {
					result.completeExceptionally(new IllegalStateException(
							"Lua script lazy load returned empty sha1: " + script.getFilename()));
					return;
				}
				updateScriptSha(script, newSha);
				// 冷启动懒加载不消耗 NOSCRIPT 重试额度，确保集群单分片尚未缓存脚本时仍保有 1 次 NOSCRIPT 重试机会
				executeLuaScriptBatchAsync(script, codec, batchedKeys, batchedValues, remainingRetries, true).whenComplete((v2, ex2) -> {
					if (ex2 != null) {
						result.completeExceptionally(ex2);
					} else {
						result.complete(v2);
					}
				});
			});
			return result;
		}

		RBatch batch = client.createBatch();
		RScriptAsync batchScript = (codec == null) ? batch.getScript() : batch.getScript(codec);

		List<RFuture<Object>> futures = new ArrayList<>(batchedKeys.size());
		if (script.useSha1) {
			String sha1 = script.getSha1();
			for (int i = 0; i < batchedKeys.size(); i++) {
				futures.add(batchScript.evalShaAsync(RScript.Mode.READ_WRITE, sha1, RScript.ReturnType.VALUE,
						batchedKeys.get(i), batchedValues.get(i)));
			}
		} else {
			for (int i = 0; i < batchedKeys.size(); i++) {
				futures.add(batchScript.evalAsync(RScript.Mode.READ_WRITE, script.getContent(), RScript.ReturnType.VALUE,
						batchedKeys.get(i), batchedValues.get(i)));
			}
		}

		CompletableFuture<List<Object>> result = new CompletableFuture<>();
		batch.executeAsync().whenComplete((batchRes, batchEx) -> {
			long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

			if (batchEx != null) {
				// 如果 NOSCRIPT 且仍有剩余重试额度，仅筛选失败项中属于 NOSCRIPT 的子集重试，避免多槽位 RBatch 重放已成功的非幂等脚本
				if (script.useSha1 && isNoScript(batchEx) && remainingRetries > 0) {
					Object[] mergedResults = new Object[futures.size()];
					List<Integer> retryIndices = new ArrayList<>();
					List<List<Object>> retryKeys = new ArrayList<>();
					List<Object[]> retryValues = new ArrayList<>();
					boolean anySucceeded = false;
					boolean anyUnknownIncomplete = false;
					Throwable nonNoScriptErr = null;
					for (int i = 0; i < futures.size(); i++) {
						RFuture<Object> f = futures.get(i);
						if (f.isSuccess()) {
							anySucceeded = true;
							mergedResults[i] = f.getNow();
						} else if (f.isDone() && f.cause() != null && !isNoScript(f.cause())) {
							nonNoScriptErr = f.cause();
							break;
						} else if (f.isDone() && isNoScript(f.cause())) {
							retryIndices.add(i);
							retryKeys.add(batchedKeys.get(i));
							retryValues.add(batchedValues.get(i));
						} else {
							anyUnknownIncomplete = true;
						}
					}
					if (nonNoScriptErr != null) {
						logDuration("batch.executeAsync partial non-NOSCRIPT", script, null, null, elapsedMs, false, nonNoScriptErr);
						result.completeExceptionally(nonNoScriptErr);
						return;
					}
					if (anySucceeded && anyUnknownIncomplete) {
						// 部分分片已成功但其余子 future 状态未知/未完成，直接失败避免合并结果留下 null 空洞或重放已执行脚本
						logDuration("batch.executeAsync partial incomplete", script, null, null, elapsedMs, false, batchEx);
						result.completeExceptionally(batchEx);
						return;
					}
					// 若 Redisson 整批抛 NOSCRIPT 且未逐项标记单个 future（且无已成功项），则整批均未生效，安全全量重试
					if (retryIndices.isEmpty() && !anySucceeded) {
						for (int i = 0; i < batchedKeys.size(); i++) {
							retryIndices.add(i);
							retryKeys.add(batchedKeys.get(i));
							retryValues.add(batchedValues.get(i));
						}
					}
					if (retryIndices.isEmpty()) {
						logDuration("batch.executeAsync partial unknown", script, null, null, elapsedMs, false, batchEx);
						result.completeExceptionally(batchEx);
						return;
					}

					logDuration("batch.executeAsync NOSCRIPT", script, null, null, elapsedMs, true, null);

					RedissonClient c2 = clientProvider();
					if (c2 == null) {
						result.completeExceptionally(new IllegalStateException(
								"Redis client unavailable while reloading Lua script: " + script.getFilename(), batchEx));
						return;
					}
					RScript rScript = (codec == null) ? c2.getScript() : c2.getScript(codec);

					final long loadStart = System.nanoTime();
					rScript.scriptLoadAsync(script.getContent()).whenComplete((newSha, loadEx) -> {
						long loadElapsed = (System.nanoTime() - loadStart) / 1_000_000L;
						logDuration("batch.scriptLoadAsync", script, null, null, loadElapsed, true, loadEx);
						if (loadEx != null) {
							result.completeExceptionally(loadEx);
							return;
						}
						if (newSha == null || newSha.isEmpty()) {
							result.completeExceptionally(new IllegalStateException(
									"Lua script reload returned empty sha1: " + script.getFilename(), batchEx));
							return;
						}
						updateScriptSha(script, newSha);

						// 仅对 NOSCRIPT 子集重建 batch 重试一次，按原索引合并已成功结果
						final long retryStart = System.nanoTime();
						executeLuaScriptBatchAsync(script, codec, retryKeys, retryValues, remainingRetries - 1, true).whenComplete((v2, ex2) -> {
							long retryElapsed = (System.nanoTime() - retryStart) / 1_000_000L;
							logDuration("batch.retry", script, null, null, retryElapsed, true, ex2);
							if (ex2 != null) {
								result.completeExceptionally(ex2);
							} else {
								for (int idx = 0; idx < retryIndices.size() && idx < v2.size(); idx++) {
									mergedResults[retryIndices.get(idx)] = v2.get(idx);
								}
								result.complete(new ArrayList<>(Arrays.asList(mergedResults)));
							}
						});
					});
				} else {
					logDuration("batch.executeAsync", script, null, null, elapsedMs, false, batchEx);
					result.completeExceptionally(batchEx);
				}
				return;
			}
			try {
				List<Object> out = new ArrayList<>(futures.size());
				for (RFuture<Object> f : futures) {
					out.add(f.getNow());
				}
				logDuration("batch.executeAsync", script, null, null, elapsedMs, false, null);
				result.complete(out);
			} catch (Throwable t) {
				logDuration("batch.collect", script, null, null, elapsedMs, false, t);
				result.completeExceptionally(t);
			}
		});

		return result;
	}

	private static RedissonClient clientProvider() {
		return RedisUtil.getRedis();
	}

	/** 
	 * RScoredSortedSet中如果新值更大则更新值
	 * @param key
	 * @param member
	 * @param newScore
	 * @return
	 */
	public static CompletionStage<Double> updateScoreIfGreater(String key, long member, double newScore) {
		return executeLuaScriptAsync(LuaScript.UPDATE_SET_SCORE_IF_GREATER, LongCodec.INSTANCE, List.of(key), member, newScore)
				.thenApply(result -> {
					if (result == null) {
						return 0.0;
					}
					if (result instanceof Number) {
						return ((Number) result).doubleValue();
					}
					throw new IllegalStateException("Unexpected result type: " + result.getClass());
				});
	}

	/**
	 * 增加值但不超过最大值
	 *
	 * @param key Redis 键
	 * @param increment 增加的值
	 * @param maxValue 最大值
	 * @return 更新后的值
	 */
	public static CompletionStage<Long> incrementWithMax(String key, long increment, long maxValue) {
		return executeLuaScriptAsync(LuaScript.INCREMENT_WITH_MAX, LongCodec.INSTANCE, List.of(key), increment, maxValue);
	}

	/** 
	 * 只有当hash表中当前值等于期望值时才进行加减操作
	 * @param key
	 * @param expectedValue 预期值
	 * @param addValue  增加或减少的值
	 * @return 更新后的值
	 */
	public static CompletionStage<Long> updateHashConditional(String key, long expectedValue, long addValue) {
		return executeLuaScriptAsync(LuaScript.UPDATE_HASH_CONDITIONAL, LongCodec.INSTANCE, List.of(key), expectedValue, addValue);
	}

	/**
	 * 设置某个key的值，只有当key不存在，或者值等于预期值时设置  并指定过期时间
	 * @param key Redis键
	 * @param value 要设置的值
	 * @param expireSeconds 过期时间（秒）
	 * @return true表示设置成功，false表示失败（被其他值占用）
	 */
	public static boolean trySetWithExpect(String key, String value, int expireSeconds) {
		Long result = executeLuaScript(LuaScript.TRY_SET_WITH_EXPECT, null, List.of(key), value, expireSeconds);
		return result != null && result == 1;
	}

	/**
	 * 设置某个key的值，只有当key不存在，或者值等于预期值时设置  并指定过期时间（异步版本）
	 * @param key Redis键
	 * @param value 要设置的值
	 * @param expireSeconds 过期时间（秒）
	 * @return CompletionStage<Boolean>
	 */
	public static CompletionStage<Boolean> trySetWithExpectAsync(String key, String value, int expireSeconds) {
		return executeLuaScriptAsync(LuaScript.TRY_SET_WITH_EXPECT, null, List.of(key), value, expireSeconds).thenApply(result -> {
			if (result instanceof Number) {
				return ((Number) result).longValue() == 1;
			}
			return false;
		});
	}

    /**
     * 将源ZSET的前 topN 名复制到目标ZSET（异步）- 兼容旧版本
     * 不进行 member 筛选
     */
    public static CompletionStage<CopyResult> copyZSetTopNAsync(String sourceKey, String destKey, int topN, Boolean clearDest,
            int expireSeconds) {
        // 调用新的重载方法，传 null 表示不筛选
        return copyZSetTopNAsync(sourceKey, destKey, topN, clearDest, expireSeconds, null);
    }
    /**
     * 将源ZSET的前 topN 名复制到目标ZSET（异步）
     * @param sourceKey 源ZSET
     * @param destKey   目标ZSET
     * @param topN      前N名(>0)
     * @param clearDest 是否清空目标(默认清空)
     * @param expireSeconds 目标key过期秒数
     * @param minMember 最小member值(只有>=此值的member才会被复制)。传 null 则不筛选。
     * @return CompletionStage<CopyResult>
     */
    public static CompletionStage<CopyResult> copyZSetTopNAsync(String sourceKey, String destKey, int topN, Boolean clearDest,
                                                                int expireSeconds, Long minMember) {
        int clear = (clearDest == null ? 1 : (clearDest ? 1 : 0));
        
        // 构造参数数组
        Object[] args;
        if (minMember != null) {
            // 如果传了 minMember，则传递 4 个参数给 Lua
            args = new Object[] { topN, clear, expireSeconds, minMember };
        } else {
            // 如果没传，只传 3 个参数，Lua 脚本中 ARGV[4] 将为 nil，保持旧逻辑
            args = new Object[] { topN, clear, expireSeconds };
        }

        return executeLuaScriptAsync(LuaScript.ZSET_COPY_TOPN, StringCodec.INSTANCE, Arrays.asList(sourceKey, destKey), args)
                .thenApply(LuaScriptUtil::parseCopyResult);
    }

    /**
     * 将源ZSET的前 topN 名复制到目标ZSET（同步）- 兼容旧代码版本
     */
    public static CopyResult copyZSetTopN(String sourceKey, String destKey, int topN, Boolean clearDest, int expireSeconds) {
        return copyZSetTopN(sourceKey, destKey, topN, clearDest, expireSeconds, null);
    }

    /**
     * 将源ZSET的前 topN 名复制到目标ZSET（同步）- 新增支持 member 筛选
     * @param minMember 最小member值。传 null 则不筛选。
     */
    public static CopyResult copyZSetTopN(String sourceKey, String destKey, int topN, Boolean clearDest, int expireSeconds, Long minMember) {
        int clear = (clearDest == null ? 1 : (clearDest ? 1 : 0));
        
        Object[] args;
        if (minMember != null) {
            args = new Object[] { topN, clear, expireSeconds, minMember };
        } else {
            args = new Object[] { topN, clear, expireSeconds };
        }

        Object ret = executeLuaScript(LuaScript.ZSET_COPY_TOPN, StringCodec.INSTANCE, Arrays.asList(sourceKey, destKey), args);
        return parseCopyResult(ret);
    }

	/**
	 * 解析 {copiedCount, totalSourceSize} 返回
	 */
	@SuppressWarnings("unchecked")
	private static CopyResult parseCopyResult(Object ret) {
		if (ret == null) {
			throw new IllegalStateException("Null result from zset_copy_topN");
		}
		if (ret instanceof List) {
			List<Object> list = (List<Object>) ret;
			if (list.size() >= 2 && list.get(0) instanceof Number && list.get(1) instanceof Number) {
				long copied = ((Number) list.get(0)).longValue();
				long total = ((Number) list.get(1)).longValue();
				return new CopyResult(copied, total);
			}
		}
		throw new IllegalStateException("Unexpected result structure: " + ret);
	}

	/**
	 * 复制结果
	 */
	public static class CopyResult {
		public final long copiedCount;
		public final long totalSourceSize;

		public CopyResult(long copiedCount, long totalSourceSize) {
			this.copiedCount = copiedCount;
			this.totalSourceSize = totalSourceSize;
		}

		@Override
		public String toString() {
			return "CopyResult{copiedCount=" + copiedCount + ", totalSourceSize=" + totalSourceSize + '}';
		}
	}

	/**
	 * 当 key 的当前值等于 expectedValue 时删除 key（CAS 删除）
	 * 使用 StringCodec.INSTANCE 保证纯字符串匹配，杜绝 Redisson 默认 JSON 序列化加引号
	 * 
	 * @param key Redis 键
	 * @param expectedValue 预期值
	 * @return 是否成功删除
	 */
	public static boolean deleteIfMatch(String key, String expectedValue) {
		if (RedisUtil.getRedis() == null) {
			return false;
		}
		List<Object> keys = List.of(key);
		Object res = executeLuaScript(LuaScript.DELETE_IF_MATCH, StringCodec.INSTANCE, keys, expectedValue);
		if (res instanceof Number num) {
			return num.intValue() == 1;
		}
		return false;
	}

	/**
	 * 当使用 Redisson 默认编解码写入的 key（如 {@link #trySetWithExpect} / {@link RedisUtil#set} 写入的路由键）当前值等于 expectedValue 时，
	 * 原子执行 CAS 删除，彻底消除 {@code GET + DEL} 之间的 TOCTOU 窗口与编解码不匹配问题。
	 *
	 * @param key Redis 键
	 * @param expectedValue 预期字符串值
	 * @return true 表示匹配并成功删除
	 */
	public static boolean deleteIfMatchDefaultCodec(String key, String expectedValue) {
		if (RedisUtil.getRedis() == null) {
			return false;
		}
		Object res = executeLuaScript(LuaScript.DELETE_IF_MATCH, null, List.of(key), expectedValue);
		if (res instanceof Number num) {
			return num.intValue() == 1;
		}
		return false;
	}

	/**
	 * {@link #deleteIfMatchDefaultCodec(String, String)} 的异步版本，供无法阻塞的 EventLoop 兜底路径调用。
	 *
	 * @param key Redis 键
	 * @param expectedValue 预期字符串值
	 * @return 异步删除结果
	 */
	public static CompletionStage<Boolean> deleteIfMatchDefaultCodecAsync(String key, String expectedValue) {
		if (RedisUtil.getRedis() == null) {
			return CompletableFuture.completedFuture(false);
		}
		return executeLuaScriptAsync(LuaScript.DELETE_IF_MATCH, null, List.of(key), expectedValue).thenApply(res -> {
			if (res instanceof Number num) {
				return num.intValue() == 1;
			}
			return false;
		});
	}

}