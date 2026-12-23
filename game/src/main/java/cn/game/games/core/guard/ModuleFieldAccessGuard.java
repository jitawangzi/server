package cn.game.games.core.guard;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.BasePlayerModule;

/**
 * 玩家模块字段串行域访问守卫。
 * 作为字节码织入目标钩子拦截跨线程/跨玩家字段读写，并在无字节码代理降级模式下保护显式写入口。
 */
public final class ModuleFieldAccessGuard {

	private static final Logger log = LoggerFactory.getLogger(ModuleFieldAccessGuard.class);

	/** 开发模式读越界错误日志最小输出间隔（纳秒），避免高频路径刷屏 */
	private static final long DEV_LOG_INTERVAL_NANOS = 1_000_000_000L;
	/** 开发模式按字段分桶限频的最大桶容量，防止异常动态类导致内存膨胀 */
	private static final int MAX_DEV_READ_LOG_BUCKETS = 1024;
	/** 桶数达到上限后使用的兜底汇总桶键 */
	private static final String OVERFLOW_BUCKET_KEY = "__OVERFLOW__";
	/** 按 ownerClass#fieldName 分桶的开发模式读越界限频状态 */
	private static final ConcurrentHashMap<String, ReadLogBucket> DEV_READ_LOG_BUCKETS = new ConcurrentHashMap<>();

	/** 跨串行域越界写入不变量码 */
	public static final String CODE_MAILBOX_WRITE_VIOLATION = "MAILBOX_WRITE_VIOLATION";
	/** 跨串行域越界读取不变量码 */
	public static final String CODE_MAILBOX_READ_VIOLATION = "MAILBOX_READ_VIOLATION";

	/** 单个字段限频桶状态 */
	private static final class ReadLogBucket {
		/** 上次输出日志的单调时间戳（预减一个间隔，兼容负数原点并保证首次告警必出） */
		private final AtomicLong lastLogNanos;
		/** 上次输出后被限频抑制的累计次数 */
		private final AtomicLong suppressedCount = new AtomicLong(0L);

		private ReadLogBucket(long initialNowNanos) {
			this.lastLogNanos = new AtomicLong(initialNowNanos - DEV_LOG_INTERVAL_NANOS);
		}
	}

	private ModuleFieldAccessGuard() {
	}

	/**
	 * 字节码织入前置写入钩子（PUTFIELD 之前调用）。
	 * 非生产环境下写越界无条件硬阻断，不受 {@code game.guard.enforcement=WARN_ONLY} 降级影响。
	 *
	 * @param target 写入目标实例
	 * @param ownerClass 字段访问目标类内部名或全名
	 * @param fieldName 被写入字段名
	 */
	public static void beforeWrite(Object target, String ownerClass, String fieldName) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (GuardEnforcementMode.resolveWriteMode(runMode) == GuardEnforcementMode.DISABLED) {
			return;
		}
		if (!(target instanceof BasePlayerModule module) || !module.isInitializedForGuard()) {
			return;
		}
		long ownerPlayerId = module.getOwnerPlayerId();
		if (ownerPlayerId <= 0L) {
			return;
		}
		Long currentEntityId = MailboxExecutionScope.currentEntityId();
		// INIT_AND_LOAD 仅放行目标玩家自身模块（若当前作用域未绑定实体则兼容早期冷加载装配路径）
		if (MailboxExecutionScope.currentExemption() == ExemptionReason.INIT_AND_LOAD
				&& (currentEntityId == null || currentEntityId.longValue() == ownerPlayerId)) {
			return;
		}
		if (currentEntityId != null && currentEntityId.longValue() == ownerPlayerId) {
			return;
		}
		String summary = "target=" + ownerClass + "#" + fieldName
				+ ", ownerPlayerId=" + ownerPlayerId
				+ ", currentEntityId=" + currentEntityId
				+ ", thread=" + Thread.currentThread().getName()
				+ ", exemption=" + MailboxExecutionScope.currentExemption();
		throw new ArchitectureInvariantError(CODE_MAILBOX_WRITE_VIOLATION, ownerPlayerId, summary);
	}

	/**
	 * 字节码织入前置读取钩子（GETFIELD 之前调用）。
	 * 生产/压测态硬短路；非生产态命中任意受控框架豁免域时放行，其余按解析强度抛出或限频记 ERROR。
	 *
	 * @param target 读取目标实例
	 * @param ownerClass 字段访问目标类内部名或全名
	 * @param fieldName 被读取字段名
	 */
	public static void beforeRead(Object target, String ownerClass, String fieldName) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == null || runMode.isProduction() || runMode.isPressure()) {
			return;
		}
		if (!(target instanceof BasePlayerModule module) || !module.isInitializedForGuard()) {
			return;
		}
		if (MailboxExecutionScope.currentExemption() != null) {
			return;
		}
		long ownerPlayerId = module.getOwnerPlayerId();
		if (ownerPlayerId <= 0L) {
			return;
		}
		Long currentEntityId = MailboxExecutionScope.currentEntityId();
		if (currentEntityId != null && currentEntityId.longValue() == ownerPlayerId) {
			return;
		}
		// 仅在真正判定跨串行域越界后才解析系统属性，避免合法读热路径产生属性查找与字符串分配开销
		GuardEnforcementMode mode = GuardEnforcementMode.resolveReadMode(runMode);
		if (mode == GuardEnforcementMode.DISABLED) {
			return;
		}
		if (mode == GuardEnforcementMode.FAIL_FAST) {
			String summary = "target=" + ownerClass + "#" + fieldName
					+ ", ownerPlayerId=" + ownerPlayerId
					+ ", currentEntityId=" + currentEntityId
					+ ", thread=" + Thread.currentThread().getName();
			throw new ArchitectureInvariantError(CODE_MAILBOX_READ_VIOLATION, ownerPlayerId, summary);
		}
		logRateLimitedReadViolation(ownerPlayerId, ownerClass, fieldName, currentEntityId);
	}

	/**
	 * 显式业务写入口串行域归属校验（作为无字节码代理场景下的降级保护防线）。
	 *
	 * @param player 目标玩家实例，为 null 时直接返回
	 * @param entryName 显式写入口标识（如 {@code PlayerWriteGuard#begin}）
	 */
	public static void verifyExplicitMutationOwnership(Player player, String entryName) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (GuardEnforcementMode.resolveWriteMode(runMode) == GuardEnforcementMode.DISABLED) {
			return;
		}
		if (player == null) {
			return;
		}
		long ownerPlayerId = player.getPlayerId();
		if (ownerPlayerId <= 0L) {
			return;
		}
		Long currentEntityId = MailboxExecutionScope.currentEntityId();
		if (MailboxExecutionScope.currentExemption() == ExemptionReason.INIT_AND_LOAD
				&& (currentEntityId == null || currentEntityId.longValue() == ownerPlayerId)) {
			return;
		}
		if (currentEntityId != null && currentEntityId.longValue() == ownerPlayerId) {
			return;
		}
		String summary = "entry=" + entryName
				+ ", ownerPlayerId=" + ownerPlayerId
				+ ", currentEntityId=" + currentEntityId
				+ ", thread=" + Thread.currentThread().getName();
		throw new ArchitectureInvariantError(CODE_MAILBOX_WRITE_VIOLATION, ownerPlayerId, summary);
	}

	private static void logRateLimitedReadViolation(
			long ownerPlayerId,
			String ownerClass,
			String fieldName,
			Long currentEntityId) {
		long nowNanos = System.nanoTime();
		String bucketKey = ownerClass + "#" + fieldName;
		ReadLogBucket bucket = DEV_READ_LOG_BUCKETS.get(bucketKey);
		if (bucket == null) {
			String effectiveKey = DEV_READ_LOG_BUCKETS.size() >= MAX_DEV_READ_LOG_BUCKETS
					? OVERFLOW_BUCKET_KEY
					: bucketKey;
			bucket = DEV_READ_LOG_BUCKETS.computeIfAbsent(effectiveKey, ignored -> new ReadLogBucket(nowNanos));
		}
		long lastNanos = bucket.lastLogNanos.get();
		if (nowNanos - lastNanos < DEV_LOG_INTERVAL_NANOS) {
			bucket.suppressedCount.incrementAndGet();
			return;
		}
		if (!bucket.lastLogNanos.compareAndSet(lastNanos, nowNanos)) {
			bucket.suppressedCount.incrementAndGet();
			return;
		}
		long suppressed = bucket.suppressedCount.getAndSet(0L);
		// 仅在 CAS 胜出后拼接上下文字符串，消除限频抑制期间的无谓分配
		String summary = "target=" + bucketKey
				+ ", ownerPlayerId=" + ownerPlayerId
				+ ", currentEntityId=" + currentEntityId
				+ ", thread=" + Thread.currentThread().getName();
		log.error("[ARCHITECTURE_INVARIANT_VIOLATION] code={}, playerId={}, suppressedSinceLast={}, context={}",
				CODE_MAILBOX_READ_VIOLATION, ownerPlayerId, suppressed, summary);
	}
}
