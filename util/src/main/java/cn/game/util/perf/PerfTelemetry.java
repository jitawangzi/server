package cn.game.util.perf;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

import cn.game.util.DateUtil;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * 进程内零第三方依赖的轻量级 I/O 性能遥测与自定义 JFR 事件中心。
 * <p>
 * 设计目标（面向云托管 MySQL / Redis 无宿主机 SSH 权限场景及压测热点归因）：
 * <ul>
 *   <li>默认关闭内存窗口聚合（可通过 {@code -Dgame.perf.telemetry.enabled=true} 或非生产 GM 接口动态开启/重置窗口）；</li>
 *   <li>关闭态且未开启 JFR 录制时零对象分配、零锁竞争；</li>
 *   <li>开启态采用无锁 {@link LongAdder} + 严格有界（每类最多 64 项，超出归入 {@code __OTHER__}）聚合桶，杜绝高基数 Key 导致内存泄漏；</li>
 *   <li>内置 JDK 原生 JFR 事件（{@code cn.game.perf.SqlOp} / {@code RedisOp} / {@code RpcOp}），供 {@code profile.sh} 采样同轴对齐。</li>
 * </ul>
 *
 * @author shuyongqiang
 */
public final class PerfTelemetry {

	/** 单分类有界明细上限，超出部分统一折叠至 OTHER_KEY，保证内存占用严格 O(1)。 */
	private static final int MAX_BUCKETS_PER_CATEGORY = 64;
	private static final String OTHER_KEY = "__OTHER__";
	/** 慢操作统计阈值：严格大于 10ms (10,000,000 ns)。 */
	private static final long SLOW_THRESHOLD_NANOS = 10_000_000L;
	/** 无锁环形身份去重槽，避免 RedisUtil 包装后的 RFuture 在 AsyncUtils.toVertxFuture 中被重复计数。 */
	private static final int DEDUP_RING_MASK = 255;
	private static final AtomicReferenceArray<Object> OBSERVED_FUTURES = new AtomicReferenceArray<>(DEDUP_RING_MASK + 1);

	private static final AtomicReference<Window> CURRENT = new AtomicReference<>(
			new Window(Boolean.getBoolean("game.perf.telemetry.enabled")));

	private PerfTelemetry() {
	}

	// ================= 自定义 JDK JFR 事件（未开启 JFR 时由 HotSpot JIT 内联为空操作） =================

	@Name("cn.game.perf.SqlOp")
	@Label("Game SQL Operation")
	@Category({ "GameServer", "Performance" })
	@Description("MyBatis / JDBC SQL execution observed on GameServer client side")
	@StackTrace(false)
	public static final class SqlOpEvent extends Event {
		@Label("Statement ID")
		public String statementId;
		@Label("Command Type")
		public String commandType;
		@Label("Success")
		public boolean success;
	}

	@Name("cn.game.perf.RedisOp")
	@Label("Game Redis Operation")
	@Category({ "GameServer", "Performance" })
	@Description("Redisson / Redis client operation observed on GameServer client side")
	@StackTrace(false)
	public static final class RedisOpEvent extends Event {
		@Label("Operation")
		public String operation;
		@Label("Key Prefix")
		public String keyPrefix;
		@Label("Success")
		public boolean success;
	}

	@Name("cn.game.perf.RpcOp")
	@Label("Game Cross/Login RPC Operation")
	@Category({ "GameServer", "Performance" })
	@Description("Vert.x EventBus cross-process RPC wait observed on caller side")
	@StackTrace(false)
	public static final class RpcOpEvent extends Event {
		@Label("Target")
		public String target;
		@Label("Call Type")
		public String callType;
		@Label("Success")
		public boolean success;
		@Label("Timeout")
		public boolean timeout;
	}

	/**
	 * 当前内存遥测窗口是否开启。
	 *
	 * @return true 表示内存聚合已启用
	 */
	public static boolean isEnabled() {
		return CURRENT.get().enabled;
	}

	/**
	 * 重置并切换遥测窗口状态（原子替换，正在飞行中的旧操作不会污染新窗口）。
	 *
	 * @param enabled 新窗口是否开启内存统计
	 */
	public static void reset(boolean enabled) {
		CURRENT.set(new Window(enabled));
	}

	/**
	 * 记录一次 SQL 客户端执行完成。
	 *
	 * @param statementId MyBatis MappedStatement ID（如 {@code PlayerDataMapper.updateByPrimaryKey}）
	 * @param commandType SQL 类型（SELECT / INSERT / UPDATE / DELETE）
	 * @param durationNanos 执行耗时（纳秒）
	 * @param success 是否成功
	 */
	public static void recordSql(String statementId, String commandType, long durationNanos, boolean success) {
		Window w = CURRENT.get();
		if (w.enabled) {
			String key = (statementId == null || statementId.isEmpty()) ? "UNKNOWN_SQL" : statementId;
			w.sql.record(key, Math.max(0L, durationNanos), success, false);
		}
	}

	/**
	 * 开启一个可选的 SQL JFR 事件（仅当 JFR 正在录制该事件时分配对象）。
	 *
	 * @return 活跃事件或 null
	 */
	public static SqlOpEvent beginSqlJfr() {
		SqlOpEvent ev = new SqlOpEvent();
		if (!ev.isEnabled()) {
			return null;
		}
		ev.begin();
		return ev;
	}

	/**
	 * 提交已完成的 SQL JFR 事件。
	 */
	public static void commitSqlJfr(SqlOpEvent ev, String statementId, String commandType, boolean success) {
		if (ev == null) {
			return;
		}
		ev.end();
		if (ev.shouldCommit()) {
			ev.statementId = statementId;
			ev.commandType = commandType;
			ev.success = success;
			ev.commit();
		}
	}

	/**
	 * 追踪异步 Redis {@link CompletionStage}（如 Redisson {@code RFuture}），不替换原返回值、不改变线程或异常语义。
	 *
	 * @param operation 操作名（如 GET / SET / BATCH_GET / RFUTURE）
	 * @param rawKey 原始 Redis Key（自动归一化为低基数前缀）
	 * @param future 原始异步 Future
	 * @param <F> Future 具体子类型（如 {@code RFuture<V>}）
	 * @return 原样返回入参 future
	 */
	public static <F extends CompletionStage<?>> F observeRedisFuture(String operation, String rawKey, F future) {
		if (future == null) {
			return null;
		}
		Window w = CURRENT.get();
		RedisOpEvent jfr = beginRedisJfr();
		if (!w.enabled && jfr == null) {
			return future;
		}
		// 登记到无锁环形去重槽，避免后续传入 AsyncUtils.toVertxFuture 时重复统计
		markObservedFuture(future);
		final long startNs = System.nanoTime();
		final String prefix = normalizeKeyPrefix(rawKey);
		final String opName = (operation == null || operation.isEmpty()) ? "REDIS" : operation;
		future.whenComplete((res, err) -> {
			boolean ok = (err == null);
			if (w.enabled) {
				w.redis.record(opName + ":" + prefix, Math.max(0L, System.nanoTime() - startNs), ok, false);
			}
			commitRedisJfr(jfr, opName, prefix, ok);
		});
		return future;
	}

	/**
	 * 在 {@code AsyncUtils.toVertxFuture} 处兜底观测直接通过 {@code RedisUtil.getRedis()} 发起的 {@code RFuture}。
	 * 若该 Future 已被 {@link #observeRedisFuture} 标记，则自动跳过避免双计。
	 *
	 * @param stage 待检查的 CompletionStage
	 */
	public static void observeDirectRedisStageIfUnseen(CompletionStage<?> stage) {
		if (stage == null) {
			return;
		}
		Window w = CURRENT.get();
		RedisOpEvent candidateJfr = new RedisOpEvent();
		boolean jfrEnabled = candidateJfr.isEnabled();
		if (!w.enabled && !jfrEnabled) {
			return;
		}
		if (isAlreadyObservedFuture(stage)) {
			return;
		}
		RedisOpEvent jfr = null;
		if (jfrEnabled) {
			candidateJfr.begin();
			jfr = candidateJfr;
		}
		markObservedFuture(stage);
		final long startNs = System.nanoTime();
		final RedisOpEvent activeJfr = jfr;
		stage.whenComplete((res, err) -> {
			boolean ok = (err == null);
			if (w.enabled) {
				w.redis.record("DIRECT_RFUTURE", Math.max(0L, System.nanoTime() - startNs), ok, false);
			}
			commitRedisJfr(activeJfr, "DIRECT_RFUTURE", "*", ok);
		});
	}

	/**
	 * 记录同步 Redis 操作耗时。
	 *
	 * @param operation 操作名
	 * @param rawKey 原始 Redis Key
	 * @param startNanos 起始 {@code System.nanoTime()}
	 * @param success 是否成功
	 */
	public static void recordRedisSync(String operation, String rawKey, long startNanos, RedisOpEvent jfr, boolean success) {
		Window w = CURRENT.get();
		String prefix = null;
		String opName = (operation == null || operation.isEmpty()) ? "REDIS_SYNC" : operation;
		if (w.enabled) {
			prefix = normalizeKeyPrefix(rawKey);
			w.redis.record(opName + ":" + prefix, Math.max(0L, System.nanoTime() - startNanos), success, false);
		}
		if (jfr != null) {
			if (prefix == null) {
				prefix = normalizeKeyPrefix(rawKey);
			}
			commitRedisJfr(jfr, opName, prefix, success);
		}
	}

	public static RedisOpEvent beginRedisJfr() {
		RedisOpEvent ev = new RedisOpEvent();
		if (!ev.isEnabled()) {
			return null;
		}
		ev.begin();
		return ev;
	}

	private static void commitRedisJfr(RedisOpEvent ev, String op, String keyPrefix, boolean success) {
		if (ev == null) {
			return;
		}
		ev.end();
		if (ev.shouldCommit()) {
			ev.operation = op;
			ev.keyPrefix = keyPrefix;
			ev.success = success;
			ev.commit();
		}
	}

	/**
	 * 记录跨服 / 登录服 RPC 调用耗时。
	 *
	 * @param target 目标服务地址或接口标识
	 * @param callType 调用模式
	 * @param durationNanos 耗时（纳秒）
	 * @param success 是否成功
	 * @param timeout 是否超时
	 */
	public static void recordRpc(String target, String callType, long durationNanos, boolean success, boolean timeout) {
		Window w = CURRENT.get();
		if (w.enabled) {
			String key = normalizeRpcTarget(target);
			w.rpc.record(key, Math.max(0L, durationNanos), success, timeout);
		}
	}

	public static RpcOpEvent beginRpcJfr() {
		RpcOpEvent ev = new RpcOpEvent();
		if (!ev.isEnabled()) {
			return null;
		}
		ev.begin();
		return ev;
	}

	public static void commitRpcJfr(RpcOpEvent ev, String target, String callType, boolean success, boolean timeout) {
		if (ev == null) {
			return;
		}
		ev.end();
		if (ev.shouldCommit()) {
			ev.target = target;
			ev.callType = callType;
			ev.success = success;
			ev.timeout = timeout;
			ev.commit();
		}
	}

	/**
	 * 导出当前窗口的结构化只读快照。
	 *
	 * @param topLimit 每个分类返回的热点明细条数上限
	 * @return JSON 友好的有序 Map
	 */
	public static Map<String, Object> snapshot(int topLimit) {
		int limit = Math.max(1, Math.min(50, topLimit));
		Window w = CURRENT.get();
		long nowMs = DateUtil.currentTimeMillis();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("enabled", w.enabled);
		out.put("windowStartedAtMs", w.startedAtWallMs);
		out.put("windowDurationMs", Math.max(0L, (System.nanoTime() - w.startedAtNanos) / 1_000_000L));
		out.put("capturedAtMs", nowMs);
		out.put("sql", w.sql.toMap(limit));
		out.put("redis", w.redis.toMap(limit));
		out.put("rpc", w.rpc.toMap(limit));
		return out;
	}

	/**
	 * 将可能包含玩家 ID / 订单号 / Session Token / UUID 的高基数 Redis Key 归一化为稳定前缀（如 {@code PLAYER:1210001 -> PLAYER:*}）。
	 */
	static String normalizeKeyPrefix(String rawKey) {
		if (rawKey == null || rawKey.isEmpty()) {
			return "*";
		}
		String safeKey = cn.game.util.RedisUtil.maskKey(rawKey);
		int rawLen = safeKey.length();
		boolean truncated = rawLen > 64;
		int len = truncated ? 64 : rawLen;
		StringBuilder sb = new StringBuilder(len);
		int tokenStart = 0;
		boolean tokenAllDigits = false;
		boolean tokenAllHex = true;
		boolean tokenHasDigit = false;
		boolean tokenHasAlpha = false;
		boolean tokenHasMask = false;
		int tokenLen = 0;
		for (int i = 0; i < len; i++) {
			char c = safeKey.charAt(i);
			if (c == ':' || c == '_' || c == '-' || c == '/') {
				if (tokenLen > 0) {
					if (tokenHasMask || shouldMaskKeySegment(tokenAllDigits, tokenAllHex, tokenHasDigit, tokenHasAlpha, tokenLen, false)) {
						sb.append('*');
					} else {
						sb.append(safeKey, tokenStart, i);
					}
				}
				sb.append(c);
				tokenStart = i + 1;
				tokenLen = 0;
				tokenAllDigits = true;
				tokenAllHex = true;
				tokenHasDigit = false;
				tokenHasAlpha = false;
				tokenHasMask = false;
			} else {
				boolean isDigit = (c >= '0' && c <= '9');
				boolean isHexAlpha = (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
				boolean isAlpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
				if (c == '*') {
					tokenHasMask = true;
				}
				if (tokenLen == 0) {
					tokenAllDigits = isDigit;
					tokenAllHex = isDigit || isHexAlpha;
				} else {
					if (tokenAllDigits && !isDigit) {
						tokenAllDigits = false;
					}
					if (tokenAllHex && !(isDigit || isHexAlpha)) {
						tokenAllHex = false;
					}
				}
				if (isDigit) {
					tokenHasDigit = true;
				}
				if (isAlpha) {
					tokenHasAlpha = true;
				}
				tokenLen++;
			}
		}
		if (tokenLen > 0) {
			if (tokenHasMask || shouldMaskKeySegment(tokenAllDigits, tokenAllHex, tokenHasDigit, tokenHasAlpha, tokenLen, truncated)) {
				sb.append('*');
			} else {
				sb.append(safeKey, tokenStart, len);
			}
		}
		return sb.toString();
	}

	private static boolean shouldMaskKeySegment(boolean allDigits, boolean allHex, boolean hasDigit, boolean hasAlpha,
			int tokenLen, boolean trailingTruncated) {
		if (trailingTruncated || allDigits || tokenLen >= 16) {
			return true;
		}
		// 覆盖 UUID 片段（8/4/12 位纯十六进制）及 8~15 位字母数字混合短凭据，保留常见全字母业务词（如 USER/ORDER/SESSION）
		if (allHex && hasDigit && tokenLen >= 4) {
			return true;
		}
		return hasDigit && hasAlpha && tokenLen >= 8;
	}

	private static String normalizeRpcTarget(String target) {
		if (target == null || target.isEmpty()) {
			return "UNKNOWN_RPC";
		}
		return normalizeKeyPrefix(target);
	}

	private static void markObservedFuture(Object f) {
		int idx = System.identityHashCode(f) & DEDUP_RING_MASK;
		OBSERVED_FUTURES.lazySet(idx, f);
	}

	private static boolean isAlreadyObservedFuture(Object f) {
		int idx = System.identityHashCode(f) & DEDUP_RING_MASK;
		return OBSERVED_FUTURES.get(idx) == f;
	}

	private static final class Window {
		final boolean enabled;
		final long startedAtWallMs;
		final long startedAtNanos;
		final CategoryStats sql = new CategoryStats();
		final CategoryStats redis = new CategoryStats();
		final CategoryStats rpc = new CategoryStats();

		Window(boolean enabled) {
			this.enabled = enabled;
			this.startedAtWallMs = DateUtil.currentTimeMillis();
			this.startedAtNanos = System.nanoTime();
		}
	}

	private static final class CategoryStats {
		final LongAdder count = new LongAdder();
		final LongAdder errors = new LongAdder();
		final LongAdder timeouts = new LongAdder();
		final LongAdder over10ms = new LongAdder();
		final LongAdder totalNanos = new LongAdder();
		final AtomicLong maxNanos = new AtomicLong(0L);
		final ConcurrentHashMap<String, ItemBucket> buckets = new ConcurrentHashMap<>();

		void record(String key, long nanos, boolean success, boolean timeout) {
			count.increment();
			if (!success) {
				errors.increment();
			}
			if (timeout) {
				timeouts.increment();
			}
			if (nanos > SLOW_THRESHOLD_NANOS) {
				over10ms.increment();
			}
			totalNanos.add(nanos);
			updateMax(maxNanos, nanos);

			ItemBucket bucket = buckets.get(key);
			if (bucket == null) {
				if (buckets.size() < MAX_BUCKETS_PER_CATEGORY) {
					bucket = buckets.computeIfAbsent(key, k -> new ItemBucket());
				} else {
					bucket = buckets.computeIfAbsent(OTHER_KEY, k -> new ItemBucket());
				}
			}
			bucket.record(nanos, success);
		}

		Map<String, Object> toMap(int topLimit) {
			long c = count.sum();
			long totNs = totalNanos.sum();
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("count", c);
			m.put("errors", errors.sum());
			m.put("timeouts", timeouts.sum());
			m.put("over10ms", over10ms.sum());
			m.put("totalMs", round2(totNs / 1_000_000.0));
			m.put("avgMs", c > 0 ? round2((totNs / 1_000_000.0) / c) : 0.0);
			m.put("maxMs", round2(maxNanos.get() / 1_000_000.0));

			List<Map<String, Object>> topItems = new ArrayList<>();
			buckets.entrySet().stream()
					.sorted(Comparator.<Map.Entry<String, ItemBucket>>comparingLong(e -> e.getValue().totalNanos.sum()).reversed())
					.limit(topLimit)
					.forEach(e -> {
						ItemBucket b = e.getValue();
						long bc = b.count.sum();
						long bNs = b.totalNanos.sum();
						Map<String, Object> row = new LinkedHashMap<>();
						row.put("key", e.getKey());
						row.put("count", bc);
						row.put("errors", b.errors.sum());
						row.put("over10ms", b.over10ms.sum());
						row.put("totalMs", round2(bNs / 1_000_000.0));
						row.put("avgMs", bc > 0 ? round2((bNs / 1_000_000.0) / bc) : 0.0);
						row.put("maxMs", round2(b.maxNanos.get() / 1_000_000.0));
						topItems.add(row);
					});
			m.put("topItems", topItems);
			return m;
		}
	}

	private static final class ItemBucket {
		final LongAdder count = new LongAdder();
		final LongAdder errors = new LongAdder();
		final LongAdder over10ms = new LongAdder();
		final LongAdder totalNanos = new LongAdder();
		final AtomicLong maxNanos = new AtomicLong(0L);

		void record(long nanos, boolean success) {
			count.increment();
			if (!success) {
				errors.increment();
			}
			if (nanos > SLOW_THRESHOLD_NANOS) {
				over10ms.increment();
			}
			totalNanos.add(nanos);
			updateMax(maxNanos, nanos);
		}
	}

	private static void updateMax(AtomicLong holder, long candidate) {
		long prev = holder.get();
		while (candidate > prev) {
			if (holder.compareAndSet(prev, candidate)) {
				return;
			}
			prev = holder.get();
		}
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}
}
