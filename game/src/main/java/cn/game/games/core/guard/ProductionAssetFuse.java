package cn.game.games.core.guard;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.OpType;
import cn.game.util.DateUtil;

/**
 * 生产运行期纳米级「单账号资产异常熔断器（Production Nano-Asset Fuse）」。
 * <p>
 * 挂载于 {@code PlayerHelper#addResources} 真实入账前，纯原生数值数组滑动窗口（无装箱分配、无反射、无序列化开销，单次检查耗时约数十纳秒）：
 * <ul>
 *   <li>对单次请求发奖上限（防整型下溢/乘法溢出暴刷）与 1 分钟滑动窗口累计入账上限（防高频脚本刷漏洞）实施双重阈值监控；</li>
 *   <li>默认采用 {@link FuseMode#FREEZE_AND_ALERT} 模式：一旦越界，在入账落入内存前立即阻断本次发放、固化该玩家最近 32 包飞行记录现场、
 *       输出 {@code ERROR} 级熔断告警，并调用 {@link PlayerSaveCoordinator#freezeAnomaly} 将该单一异常玩家置入写保护隔离态，同进程其他正常玩家零感知；</li>
 *   <li>支持通过系统属性 {@code -Dgame.asset.fuse.mode=ALERT_ONLY|OFF} 或运行时开关平滑降级为仅告警或关闭。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class ProductionAssetFuse {

	private static final Logger log = LoggerFactory.getLogger(ProductionAssetFuse.class);

	/** 系统属性键：控制生产资产熔断模式（FREEZE_AND_ALERT / ALERT_ONLY / OFF） */
	public static final String PROP_FUSE_MODE = "game.asset.fuse.mode";
	/** 累计入账统计窗口时长（毫秒） */
	public static final long WINDOW_DURATION_MS = 60_000L;
	/** 同时驻留内存的玩家窗口最大数量上限 */
	public static final int MAX_TRACKED_PLAYERS = 20_000;
	/** 单玩家窗口内跟踪的不同资源 ID 槽位上限 */
	private static final int MAX_RESOURCE_SLOTS_PER_PLAYER = 64;

	/** 高价值核心货币（元宝、代金券）默认阈值：单笔 50 万、每分钟 200 万 */
	public static final ThresholdRule DEFAULT_PREMIUM_CURRENCY_RULE = new ThresholdRule(500_000L, 2_000_000L);
	/** 普通数值型资产（金币、银币、经验等 100000~199999 号段）默认阈值：单笔 5 亿、每分钟 20 亿 */
	public static final ThresholdRule DEFAULT_GENERAL_ASSET_RULE = new ThresholdRule(500_000_000L, 2_000_000_000L);
	/** 实体道具/装备/神将（200000 及以上号段）默认阈值：单笔 10 万、每分钟 50 万 */
	public static final ThresholdRule DEFAULT_ITEM_RULE = new ThresholdRule(100_000L, 500_000L);

	private static final AtomicReference<FuseMode> CURRENT_MODE =
			new AtomicReference<>(parseInitialMode(System.getProperty(PROP_FUSE_MODE)));
	private static final AtomicBoolean ENFORCE_ON_SANDBOX_FOR_TEST = new AtomicBoolean(false);
	private static final AtomicLong TOTAL_TRIP_COUNT = new AtomicLong(0L);
	private static final ConcurrentHashMap<Integer, ThresholdRule> CUSTOM_THRESHOLDS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Long, PlayerAssetWindow> PLAYER_WINDOWS = new ConcurrentHashMap<>();

	private ProductionAssetFuse() {
	}

	/**
	 * 资产异常熔断处置模式。
	 */
	public enum FuseMode {
		/** 越界时立即阻断本次入账、固化飞行记录、冻结该单一玩家写保护并打印 ERROR 告警（默认推荐策略） */
		FREEZE_AND_ALERT,
		/** 越界时仅固化飞行记录并打印 ERROR 告警，不阻断入账亦不冻结写保护（灰度观测降级开关） */
		ALERT_ONLY,
		/** 完全关闭检查 */
		OFF
	}

	/**
	 * 单类资源的发奖熔断阈值定义。
	 *
	 * @param maxSingleAdd 单次调用允许入账的最大数量
	 * @param maxPerMinute 60 秒窗口内累计允许入账的最大数量
	 */
	public record ThresholdRule(long maxSingleAdd, long maxPerMinute) {
		public ThresholdRule {
			if (maxSingleAdd <= 0L || maxPerMinute < maxSingleAdd) {
				throw new IllegalArgumentException("资产熔断阈值必须满足 0 < maxSingleAdd <= maxPerMinute");
			}
		}
	}

	/**
	 * 资产熔断阻断异常（继承自 {@link RuntimeException}，在入账前中断当前异常协议链路）。
	 */
	public static final class AssetFuseTrippedException extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final long playerId;
		private final int resourceId;
		private final long attemptedAdd;
		private final long observedWindowTotal;
		private final String breachKind;

		public AssetFuseTrippedException(
				long playerId,
				int resourceId,
				long attemptedAdd,
				long observedWindowTotal,
				String breachKind,
				String message) {
			super(message);
			this.playerId = playerId;
			this.resourceId = resourceId;
			this.attemptedAdd = attemptedAdd;
			this.observedWindowTotal = observedWindowTotal;
			this.breachKind = breachKind;
		}

		public long getPlayerId() {
			return playerId;
		}

		public int getResourceId() {
			return resourceId;
		}

		public long getAttemptedAdd() {
			return attemptedAdd;
		}

		public long getObservedWindowTotal() {
			return observedWindowTotal;
		}

		public String getBreachKind() {
			return breachKind;
		}
	}

	private static final class PlayerAssetWindow {
		private int[] resourceIds = new int[8];
		private long[] windowStartMs = new long[8];
		private long[] accumulated = new long[8];
		private int size = 0;
		private int evictCursor = 0;

		/**
		 * 检查并尝试将本次入账计入 1 分钟窗口。
		 *
		 * @return 若未超限则计入窗口并返回 -1L；若超过窗口上限则返回包含本次尝试值在内的违规总额（自由调用方决定是否提交或阻断）
		 */
		private synchronized long checkAndRecordWindow(int resourceId, long addAmount, long nowMs, long maxPerMinute, boolean commitOnBreach) {
			int idx = -1;
			for (int i = 0; i < size; i++) {
				if (resourceIds[i] == resourceId) {
					idx = i;
					break;
				}
			}
			if (idx < 0) {
				if (size < MAX_RESOURCE_SLOTS_PER_PLAYER) {
					if (size == resourceIds.length) {
						int newCap = Math.min(MAX_RESOURCE_SLOTS_PER_PLAYER, resourceIds.length * 2);
						resourceIds = Arrays.copyOf(resourceIds, newCap);
						windowStartMs = Arrays.copyOf(windowStartMs, newCap);
						accumulated = Arrays.copyOf(accumulated, newCap);
					}
					idx = size++;
				} else {
					idx = evictCursor;
					evictCursor = (evictCursor + 1) % MAX_RESOURCE_SLOTS_PER_PLAYER;
				}
				resourceIds[idx] = resourceId;
				windowStartMs[idx] = nowMs;
				accumulated[idx] = 0L;
			} else if (nowMs - windowStartMs[idx] >= WINDOW_DURATION_MS || nowMs < windowStartMs[idx]) {
				windowStartMs[idx] = nowMs;
				accumulated[idx] = 0L;
			}

			long current = accumulated[idx];
			long candidate = (Long.MAX_VALUE - current < addAmount) ? Long.MAX_VALUE : (current + addAmount);
			if (candidate > maxPerMinute) {
				if (commitOnBreach) {
					accumulated[idx] = candidate;
				}
				return candidate;
			}
			accumulated[idx] = candidate;
			return -1L;
		}
	}

	private static FuseMode parseInitialMode(String raw) {
		if (raw == null || raw.isBlank()) {
			return FuseMode.FREEZE_AND_ALERT;
		}
		String upper = raw.trim().toUpperCase(Locale.ROOT);
		for (FuseMode candidate : FuseMode.values()) {
			if (candidate.name().equals(upper)) {
				return candidate;
			}
		}
		return FuseMode.FREEZE_AND_ALERT;
	}

	/**
	 * 获取当前生效的熔断模式。
	 *
	 * @return 当前熔断模式
	 */
	public static FuseMode getMode() {
		return CURRENT_MODE.get();
	}

	/**
	 * 动态切换熔断模式。
	 *
	 * @param mode 目标模式，非空
	 */
	public static void setMode(FuseMode mode) {
		CURRENT_MODE.set(Objects.requireNonNull(mode, "fuse mode must not be null"));
	}

	/**
	 * 设置是否在沙盒测试玩家号段上同样强制启用资产熔断（默认 false，仅供单元测试精确验证使用）。
	 *
	 * @param enforce 是否对沙盒玩家强制生效
	 */
	public static void setEnforceOnSandboxForTest(boolean enforce) {
		ENFORCE_ON_SANDBOX_FOR_TEST.set(enforce);
	}

	/**
	 * 为指定资源 ID 注册自定义熔断阈值。
	 *
	 * @param resourceId 资源或物品配置 ID
	 * @param maxSingleAdd 单次最大发放量
	 * @param maxPerMinute 每分钟累计最大发放量
	 */
	public static void configureThreshold(int resourceId, long maxSingleAdd, long maxPerMinute) {
		CUSTOM_THRESHOLDS.put(resourceId, new ThresholdRule(maxSingleAdd, maxPerMinute));
	}

	/**
	 * 清空全部自定义阈值覆写（恢复默认分级阈值）。
	 */
	public static void clearCustomThresholds() {
		CUSTOM_THRESHOLDS.clear();
	}

	/**
	 * 获取进程启动以来累计触发资产异常熔断的次数。
	 *
	 * @return 累计触发次数
	 */
	public static long getTotalTripCount() {
		return TOTAL_TRIP_COUNT.get();
	}

	/**
	 * 解析指定资源 ID 对应的生效阈值规则。
	 *
	 * @param resourceId 资源或物品 ID
	 * @return 生效阈值规则
	 */
	public static ThresholdRule resolveThreshold(int resourceId) {
		ThresholdRule custom = CUSTOM_THRESHOLDS.get(resourceId);
		if (custom != null) {
			return custom;
		}
		if (resourceId == Asset.diamond.ID || resourceId == Asset.Vouchers.ID) {
			return DEFAULT_PREMIUM_CURRENCY_RULE;
		}
		if (resourceId >= 100_000 && resourceId < 200_000) {
			return DEFAULT_GENERAL_ASSET_RULE;
		}
		return DEFAULT_ITEM_RULE;
	}

	/**
	 * 在 {@code PlayerHelper#addResources} 真实入账前执行纳米级阈值核验。
	 *
	 * @param player 目标玩家
	 * @param resourceId 待发放资源或道具 ID
	 * @param addValue 待发放正数数量
	 * @param opType 操作类型
	 */
	public static void checkBeforeAdd(Player player, int resourceId, int addValue, OpType opType) {
		if (addValue <= 0 || player == null) {
			return;
		}
		FuseMode mode = CURRENT_MODE.get();
		if (mode == FuseMode.OFF) {
			return;
		}
		if (opType == OpType.Init || opType == OpType.GM || opType == OpType.PressureTest) {
			return;
		}
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == RunMode.PRESSURE) {
			return;
		}
		long playerId = player.getPlayerId();
		if (playerId <= 0L) {
			return;
		}
		if (PlayerSaveCoordinator.isSandboxPlayerId(playerId) && !ENFORCE_ON_SANDBOX_FOR_TEST.get()) {
			return;
		}

		ThresholdRule rule = resolveThreshold(resourceId);
		if (addValue > rule.maxSingleAdd()) {
			onBreachDetected(
					mode,
					player,
					playerId,
					resourceId,
					addValue,
					addValue,
					rule,
					opType,
					"SINGLE_ADD_EXCEEDED");
			return;
		}

		if (!PLAYER_WINDOWS.containsKey(playerId) && PLAYER_WINDOWS.size() >= MAX_TRACKED_PLAYERS) {
			return;
		}
		PlayerAssetWindow window = PLAYER_WINDOWS.computeIfAbsent(playerId, k -> new PlayerAssetWindow());
		long nowMs = DateUtil.currentTimeMillis();
		long breachedWindowTotal = window.checkAndRecordWindow(
				resourceId,
				addValue,
				nowMs,
				rule.maxPerMinute(),
				mode == FuseMode.ALERT_ONLY);
		if (breachedWindowTotal > 0L) {
			onBreachDetected(
					mode,
					player,
					playerId,
					resourceId,
					addValue,
					breachedWindowTotal,
					rule,
					opType,
					"MINUTE_WINDOW_EXCEEDED");
		}
	}

	private static void onBreachDetected(
			FuseMode mode,
			Player player,
			long playerId,
			int resourceId,
			long attemptedAdd,
			long observedTotal,
			ThresholdRule rule,
			OpType opType,
			String breachKind) {
		long tripSeq = TOTAL_TRIP_COUNT.incrementAndGet();
		String fuseCode = "ASSET_FUSE_" + breachKind + ":res=" + resourceId + ",add=" + attemptedAdd + ",window=" + observedTotal;
		PlayerFlightRecorder.preserveAnomalySnapshot(playerId, fuseCode);
		log.error("[PRODUCTION_ASSET_FUSE_TRIPPED] tripSeq={} mode={} breach={} playerId={} resourceId={} attemptedAdd={} observedWindowTotal={} maxSingle={} maxPerMinute={} opType={}",
				tripSeq,
				mode,
				breachKind,
				playerId,
				resourceId,
				attemptedAdd,
				observedTotal,
				rule.maxSingleAdd(),
				rule.maxPerMinute(),
				opType);
		if (mode == FuseMode.FREEZE_AND_ALERT) {
			PlayerSaveCoordinator.shared().freezeAnomaly(playerId, player, fuseCode, null);
			throw new AssetFuseTrippedException(
					playerId,
					resourceId,
					attemptedAdd,
					observedTotal,
					breachKind,
					"[PRODUCTION_ASSET_FUSE_TRIPPED] " + fuseCode + " playerId=" + playerId);
		}
	}

	/**
	 * 玩家下线清理时移除其内存统计窗口。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void removePlayerWindow(long playerId) {
		PLAYER_WINDOWS.remove(playerId);
	}

	/**
	 * 重置指定玩家统计窗口与全局自定义覆写（供单测隔离清理使用）。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void resetForTest(long playerId) {
		if (playerId > 0L) {
			PLAYER_WINDOWS.remove(playerId);
		}
		CUSTOM_THRESHOLDS.clear();
		ENFORCE_ON_SANDBOX_FOR_TEST.set(false);
		CURRENT_MODE.set(parseInitialMode(System.getProperty(PROP_FUSE_MODE)));
	}
}