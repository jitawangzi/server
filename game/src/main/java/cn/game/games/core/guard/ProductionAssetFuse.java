package cn.game.games.core.guard;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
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
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.OpType;
import cn.game.util.DateUtil;
import cn.game.util.dst.DstNonProdGuard;

/**
 * 生产运行期纳米级「单账号资产异常熔断器（Production Nano-Asset Fuse）」。
 * <p>
 * 挂载于 {@code PlayerHelper#addResources} 真实入账前，采用纯原生数值数组双桶加权近似滑动窗口（零装箱分配、零反射、零序列化开销，单次检查耗时约数十纳秒）：
 * <ul>
 *   <li>对单次请求发奖上限（防整型下溢/乘法溢出暴刷）与 60 秒双桶近似滑动窗口累计入账上限（防 {@code 59.9s + 60.1s} 边界双倍突发与高频脚本刷漏洞）实施双重阈值监控；</li>
 *   <li>对核心高价值货币（元宝、代金券）与自定义阈值资源实施槽位钉选保护，杜绝刷 64 种低价值杂物驱逐核心货币统计槽位；</li>
 *   <li>默认采用 {@link FuseMode#FREEZE_AND_ALERT} 模式：一旦越界，在入账落入内存前立即阻断本次发放、固化包含当前触发帧在内的最近 32 包飞行记录现场、
 *       输出 {@code ERROR} 级熔断告警，并调用 {@link PlayerSaveCoordinator#freezeAnomaly} 将该单一异常玩家置入写保护隔离态，同进程其他正常玩家零感知；</li>
 *   <li>支持通过系统属性 {@code -Dgame.asset.fuse.mode=ALERT_ONLY|OFF} 或线上 {@code guard.fusemode} / {@code guard.fusethreshold} GM 指令平滑降级与动态调参。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class ProductionAssetFuse {

	private static final Logger log = LoggerFactory.getLogger(ProductionAssetFuse.class);

	/** 系统属性键：控制生产资产熔断模式（FREEZE_AND_ALERT / ALERT_ONLY / OFF） */
	public static final String PROP_FUSE_MODE = "game.asset.fuse.mode";
	/** 累计入账统计滑动窗口时长（毫秒） */
	public static final long WINDOW_DURATION_MS = 60_000L;
	/** 同时驻留内存的玩家窗口最大数量上限（触顶时优先回收已下线或过期窗口） */
	public static final int MAX_TRACKED_PLAYERS = 20_000;
	/** 单玩家窗口内跟踪的不同资源 ID 槽位上限 */
	public static final int MAX_RESOURCE_SLOTS_PER_PLAYER = 64;
	/** 允许同时配置的自定义监控资源上限（预留足够非钉选槽位防占满 64 槽导致其他资源失去分钟累计保护） */
	public static final int MAX_CUSTOM_THRESHOLDS = 32;
	/** 玩家窗口池满载时单次批量淘汰目标数，防止每包 O(N) 扫描抖动雪崩 */
	private static final int EVICT_BATCH_TARGET = 256;
	/** 玩家窗口池满载全表清扫最小冷却间隔（毫秒） */
	private static final long EVICT_SWEEP_COOLDOWN_NS = 1_000_000_000L;

	/** 高价值核心货币（元宝、代金券）默认阈值：单笔 50 万、每分钟 200 万 */
	public static final ThresholdRule DEFAULT_PREMIUM_CURRENCY_RULE = new ThresholdRule(500_000L, 2_000_000L);
	/** 普通数值型资产（金币、银币、经验等 100000~199999 号段）默认阈值：单笔 5 亿、每分钟 20 亿 */
	public static final ThresholdRule DEFAULT_GENERAL_ASSET_RULE = new ThresholdRule(500_000_000L, 2_000_000_000L);
	/** 实体道具/装备/神将（200000 及以上号段）默认阈值：单笔 10 万、每分钟 50 万 */
	public static final ThresholdRule DEFAULT_ITEM_RULE = new ThresholdRule(100_000L, 500_000L);
	/** 在线 GM 自定义熔断单笔硬上限（1000 亿），防止即使 ADMIN 也误配 Long.MAX_VALUE 变相静默关闭熔断 */
	public static final long MAX_CUSTOM_SINGLE_ADD = 100_000_000_000L;
	/** 在线 GM 自定义熔断分钟窗口硬上限（1 万亿），需关闭熔断请显式走 guard.fusemode mode=OFF */
	public static final long MAX_CUSTOM_PER_MINUTE = 1_000_000_000_000L;

	private static final AtomicReference<FuseMode> CURRENT_MODE =
			new AtomicReference<>(parseInitialMode(System.getProperty(PROP_FUSE_MODE)));
	private static final AtomicBoolean ENFORCE_ON_SANDBOX_FOR_TEST = new AtomicBoolean(false);
	private static final AtomicLong TOTAL_TRIP_COUNT = new AtomicLong(0L);
	private static final ConcurrentHashMap<Integer, ThresholdRule> CUSTOM_THRESHOLDS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Long, PlayerAssetWindow> PLAYER_WINDOWS = new ConcurrentHashMap<>();
	private static final AtomicLong LAST_EVICT_SWEEP_NS = new AtomicLong(Long.MIN_VALUE);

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
	 * @param maxPerMinute 60 秒滑动窗口内累计允许入账的最大数量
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

	/**
	 * 判断指定资源是否属于禁止被杂物槽位轮询驱逐的核心货币或自定义监控资产。
	 *
	 * @param resourceId 资源或道具配置 ID
	 * @return true 表示核心受保护资源槽位
	 */
	public static boolean isPinnedCoreResource(int resourceId) {
		return resourceId == Asset.diamond.ID
				|| resourceId == Asset.Vouchers.ID
				|| CUSTOM_THRESHOLDS.containsKey(resourceId);
	}

	/**
	 * 单玩家原生数组双桶加权近似滑动窗口（结合上桶末次入账精确年龄截断，彻底消除跨分钟边界 2 倍突发漏洞与满 60 秒后的加权残余误判）。
	 */
	private static final class PlayerAssetWindow {
		private int[] resourceIds = new int[8];
		private long[] bucketIndices = new long[8];
		private long[] prevCounts = new long[8];
		private long[] prevLastAddMs = new long[8];
		private long[] currCounts = new long[8];
		private long[] currLastAddMs = new long[8];
		private int size = 0;
		private volatile long lastWindowTouchMs;

		private PlayerAssetWindow(long nowMs) {
			this.lastWindowTouchMs = nowMs;
		}

		private synchronized long checkAndRecordWindow(
				int resourceId,
				long addAmount,
				long nowMs,
				long maxPerMinute,
				boolean commitOnBreach) {
			long safeNow = Math.max(0L, nowMs);
			this.lastWindowTouchMs = Math.max(this.lastWindowTouchMs, safeNow);
			int idx = findOrAllocateSlot(resourceId, safeNow);
			if (idx < 0) {
				// 极端场景：全部 64 槽均被活跃核心受保护资产占满且当前为非核心杂物，仅对单次超出分钟上限执行裁决
				return addAmount > maxPerMinute ? addAmount : -1L;
			}

			long effectiveNow = Math.max(currLastAddMs[idx], safeNow);
			long curBucket = effectiveNow / WINDOW_DURATION_MS;
			long slotBucket = bucketIndices[idx];
			if (slotBucket < 0L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = 0L;
				prevLastAddMs[idx] = 0L;
				currCounts[idx] = 0L;
				currLastAddMs[idx] = effectiveNow;
			} else if (curBucket == slotBucket + 1L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = currCounts[idx];
				prevLastAddMs[idx] = currLastAddMs[idx];
				currCounts[idx] = 0L;
			} else if (curBucket > slotBucket + 1L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = 0L;
				prevLastAddMs[idx] = 0L;
				currCounts[idx] = 0L;
			}

			long weightedPrev = computeWeightedPrev(idx, effectiveNow);
			long current = currCounts[idx];
			long existingWindow = saturatedAdd(weightedPrev, current);
			long candidateWindow = saturatedAdd(existingWindow, addAmount);
			if (candidateWindow > maxPerMinute) {
				if (commitOnBreach) {
					currCounts[idx] = saturatedAdd(current, addAmount);
					currLastAddMs[idx] = effectiveNow;
				}
				return candidateWindow;
			}
			currCounts[idx] = saturatedAdd(current, addAmount);
			currLastAddMs[idx] = effectiveNow;
			return -1L;
		}

		private synchronized void recordCommittedAmountOnly(int resourceId, long addAmount, long nowMs) {
			long safeNow = Math.max(0L, nowMs);
			this.lastWindowTouchMs = Math.max(this.lastWindowTouchMs, safeNow);
			int idx = findOrAllocateSlot(resourceId, safeNow);
			if (idx < 0) {
				return;
			}
			long effectiveNow = Math.max(currLastAddMs[idx], safeNow);
			long curBucket = effectiveNow / WINDOW_DURATION_MS;
			long slotBucket = bucketIndices[idx];
			if (slotBucket < 0L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = 0L;
				prevLastAddMs[idx] = 0L;
				currCounts[idx] = 0L;
			} else if (curBucket == slotBucket + 1L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = currCounts[idx];
				prevLastAddMs[idx] = currLastAddMs[idx];
				currCounts[idx] = 0L;
			} else if (curBucket > slotBucket + 1L) {
				bucketIndices[idx] = curBucket;
				prevCounts[idx] = 0L;
				prevLastAddMs[idx] = 0L;
				currCounts[idx] = 0L;
			}
			currCounts[idx] = saturatedAdd(currCounts[idx], addAmount);
			currLastAddMs[idx] = effectiveNow;
		}

		private long computeWeightedPrev(int idx, long effectiveNow) {
			long prev = prevCounts[idx];
			if (prev <= 0L) {
				return 0L;
			}
			// 若距离上一分钟桶最后一次真实入账已满 60 秒，则上桶全部记录均已滑出 60 秒窗口，直接归零防残余误杀
			if (effectiveNow - prevLastAddMs[idx] >= WINDOW_DURATION_MS) {
				return 0L;
			}
			long elapsedInBucket = effectiveNow % WINDOW_DURATION_MS;
			long remainingWeightMs = WINDOW_DURATION_MS - elapsedInBucket;
			if (prev > Long.MAX_VALUE / WINDOW_DURATION_MS) {
				return (prev / WINDOW_DURATION_MS) * remainingWeightMs;
			}
			return (prev * remainingWeightMs) / WINDOW_DURATION_MS;
		}

		private int findOrAllocateSlot(int resourceId, long safeNow) {
			for (int i = 0; i < size; i++) {
				if (resourceIds[i] == resourceId) {
					return i;
				}
			}
			if (size < MAX_RESOURCE_SLOTS_PER_PLAYER) {
				if (size == resourceIds.length) {
					int newCap = Math.min(MAX_RESOURCE_SLOTS_PER_PLAYER, resourceIds.length * 2);
					resourceIds = Arrays.copyOf(resourceIds, newCap);
					bucketIndices = Arrays.copyOf(bucketIndices, newCap);
					prevCounts = Arrays.copyOf(prevCounts, newCap);
					prevLastAddMs = Arrays.copyOf(prevLastAddMs, newCap);
					currCounts = Arrays.copyOf(currCounts, newCap);
					currLastAddMs = Arrays.copyOf(currLastAddMs, newCap);
				}
				int idx = size++;
				initFreshSlot(idx, resourceId);
				return idx;
			}

			// 64 槽满时：优先回收已滑出 60 秒窗口的非钉选槽位，其次回收最老的非钉选槽位，严禁杂物顶出核心货币统计
			int expiredNonPinnedIdx = -1;
			int oldestNonPinnedIdx = -1;
			long oldestNonPinnedMs = Long.MAX_VALUE;
			int oldestAnyIdx = -1;
			long oldestAnyMs = Long.MAX_VALUE;

			for (int i = 0; i < size; i++) {
				long lastTouch = Math.max(currLastAddMs[i], prevLastAddMs[i]);
				if (lastTouch < oldestAnyMs) {
					oldestAnyMs = lastTouch;
					oldestAnyIdx = i;
				}
				if (!isPinnedCoreResource(resourceIds[i])) {
					if (safeNow - lastTouch >= WINDOW_DURATION_MS && expiredNonPinnedIdx < 0) {
						expiredNonPinnedIdx = i;
					}
					if (lastTouch < oldestNonPinnedMs) {
						oldestNonPinnedMs = lastTouch;
						oldestNonPinnedIdx = i;
					}
				}
			}

			int targetIdx = expiredNonPinnedIdx >= 0 ? expiredNonPinnedIdx : oldestNonPinnedIdx;
			if (targetIdx < 0) {
				if (!isPinnedCoreResource(resourceId)) {
					return -1;
				}
				targetIdx = oldestAnyIdx;
			}
			initFreshSlot(targetIdx, resourceId);
			return targetIdx;
		}

		private void initFreshSlot(int idx, int resourceId) {
			resourceIds[idx] = resourceId;
			bucketIndices[idx] = -1L;
			prevCounts[idx] = 0L;
			prevLastAddMs[idx] = 0L;
			currCounts[idx] = 0L;
			currLastAddMs[idx] = 0L;
		}

		private static long saturatedAdd(long a, long b) {
			if (b <= 0L) {
				return a;
			}
			return (Long.MAX_VALUE - a < b) ? Long.MAX_VALUE : (a + b);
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

	public static FuseMode getMode() {
		return CURRENT_MODE.get();
	}

	public static void setMode(FuseMode mode) {
		CURRENT_MODE.set(Objects.requireNonNull(mode, "fuse mode must not be null"));
	}

	static void setEnforceOnSandboxForTest(boolean enforce) {
		DstNonProdGuard.requireNonProduction("ProductionAssetFuse#setEnforceOnSandboxForTest");
		ENFORCE_ON_SANDBOX_FOR_TEST.set(enforce);
	}

	public static void configureThreshold(int resourceId, long maxSingleAdd, long maxPerMinute) {
		ThresholdRule rule = new ThresholdRule(maxSingleAdd, maxPerMinute);
		if (!CUSTOM_THRESHOLDS.containsKey(resourceId) && CUSTOM_THRESHOLDS.size() >= MAX_CUSTOM_THRESHOLDS) {
			throw new IllegalStateException("自定义资产熔断阈值数量已达上限 " + MAX_CUSTOM_THRESHOLDS + "，请先清除不再需要的自定义规则");
		}
		CUSTOM_THRESHOLDS.put(resourceId, rule);
	}

	public static boolean removeCustomThreshold(int resourceId) {
		return CUSTOM_THRESHOLDS.remove(resourceId) != null;
	}

	public static Map<Integer, ThresholdRule> snapshotCustomThresholds() {
		return Map.copyOf(CUSTOM_THRESHOLDS);
	}

	public static void clearCustomThresholds() {
		CUSTOM_THRESHOLDS.clear();
	}

	public static long getTotalTripCount() {
		return TOTAL_TRIP_COUNT.get();
	}

	public static int getTrackedPlayerWindowCount() {
		return PLAYER_WINDOWS.size();
	}

	public static ThresholdRule resolveDefaultThreshold(int resourceId) {
		if (resourceId == Asset.diamond.ID || resourceId == Asset.Vouchers.ID) {
			return DEFAULT_PREMIUM_CURRENCY_RULE;
		}
		if (resourceId >= 100_000 && resourceId < 200_000) {
			return DEFAULT_GENERAL_ASSET_RULE;
		}
		return DEFAULT_ITEM_RULE;
	}

	public static ThresholdRule resolveThreshold(int resourceId) {
		ThresholdRule custom = CUSTOM_THRESHOLDS.get(resourceId);
		if (custom != null) {
			return custom;
		}
		return resolveDefaultThreshold(resourceId);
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

		long nowMs = DateUtil.currentTimeMillis();
		ThresholdRule rule = resolveThreshold(resourceId);
		PlayerAssetWindow window = ensurePlayerWindow(playerId, nowMs);
		if (addValue > rule.maxSingleAdd()) {
			if (mode == FuseMode.ALERT_ONLY && window != null) {
				// ALERT_ONLY 模式下单笔越界实际放行了该笔入账，同步累加进滑动分钟窗以便后续累计监控精确生效
				window.recordCommittedAmountOnly(resourceId, addValue, nowMs);
			}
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

		if (window == null) {
			return;
		}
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

	private static PlayerAssetWindow ensurePlayerWindow(long playerId, long nowMs) {
		PlayerAssetWindow existing = PLAYER_WINDOWS.get(playerId);
		if (existing != null) {
			return existing;
		}
		int currentSize = PLAYER_WINDOWS.size();
		if (currentSize >= MAX_TRACKED_PLAYERS) {
			boolean hardOverflow = currentSize >= (MAX_TRACKED_PLAYERS + EVICT_BATCH_TARGET);
			evictBatchWithCooldown(nowMs, hardOverflow);
		}
		// 严禁因窗口表触顶返回 null 而静默绕过 60 秒累计熔断检查，必返回有效统计窗口
		return PLAYER_WINDOWS.computeIfAbsent(playerId, k -> new PlayerAssetWindow(nowMs));
	}

	private static void evictBatchWithCooldown(long nowMs, boolean bypassCooldownOnOverflow) {
		long nowNs = System.nanoTime();
		long lastSweep = LAST_EVICT_SWEEP_NS.get();
		if (!bypassCooldownOnOverflow && lastSweep != Long.MIN_VALUE && (nowNs - lastSweep) < EVICT_SWEEP_COOLDOWN_NS) {
			return;
		}
		if (!LAST_EVICT_SWEEP_NS.compareAndSet(lastSweep, nowNs)) {
			return;
		}
		int evicted = 0;
		// 第一遍优先回收离线或已过期的窗口
		for (Map.Entry<Long, PlayerAssetWindow> entry : PLAYER_WINDOWS.entrySet()) {
			Long pid = entry.getKey();
			PlayerAssetWindow win = entry.getValue();
			if (pid == null || win == null) {
				continue;
			}
			boolean expired = (nowMs - win.lastWindowTouchMs) >= WINDOW_DURATION_MS;
			if (expired || PlayerManager.getInstance().getPlayer(pid) == null) {
				if (PLAYER_WINDOWS.remove(pid, win)) {
					evicted++;
				}
			}
		}
		int remainingSize = PLAYER_WINDOWS.size();
		if (remainingSize < MAX_TRACKED_PLAYERS) {
			return;
		}
		// 若全员在线活跃仍超 MAX_TRACKED_PLAYERS，按实际超额量一次性收敛至安全水位，防止 >256 人/秒突增时无界膨胀 OOM；
		// 采用原始数组二叉大顶堆 O(N log K) 选出最老 K 个窗口，避免 O(N * K) 线性扫描毛刺
		int need = Math.max(EVICT_BATCH_TARGET - evicted, remainingSize - MAX_TRACKED_PLAYERS + EVICT_BATCH_TARGET);
		if (need <= 0) {
			return;
		}
		int limit = Math.min(need, remainingSize);
		long[] heapTimes = new long[limit];
		long[] heapPids = new long[limit];
		int filled = 0;
		for (Map.Entry<Long, PlayerAssetWindow> entry : PLAYER_WINDOWS.entrySet()) {
			Long pid = entry.getKey();
			PlayerAssetWindow win = entry.getValue();
			if (pid == null || win == null) {
				continue;
			}
			long t = win.lastWindowTouchMs;
			if (filled < limit) {
				int idx = filled++;
				heapTimes[idx] = t;
				heapPids[idx] = pid;
				while (idx > 0) {
					int parent = (idx - 1) >>> 1;
					if (heapTimes[parent] >= heapTimes[idx]) {
						break;
					}
					long tmpT = heapTimes[parent];
					long tmpP = heapPids[parent];
					heapTimes[parent] = heapTimes[idx];
					heapPids[parent] = heapPids[idx];
					heapTimes[idx] = tmpT;
					heapPids[idx] = tmpP;
					idx = parent;
				}
			} else if (t < heapTimes[0]) {
				heapTimes[0] = t;
				heapPids[0] = pid;
				int idx = 0;
				while (true) {
					int left = (idx << 1) + 1;
					if (left >= limit) {
						break;
					}
					int largest = left;
					int right = left + 1;
					if (right < limit && heapTimes[right] > heapTimes[left]) {
						largest = right;
					}
					if (heapTimes[idx] >= heapTimes[largest]) {
						break;
					}
					long tmpT = heapTimes[idx];
					long tmpP = heapPids[idx];
					heapTimes[idx] = heapTimes[largest];
					heapPids[idx] = heapPids[largest];
					heapTimes[largest] = tmpT;
					heapPids[largest] = tmpP;
					idx = largest;
				}
			}
		}
		for (int i = 0; i < filled; i++) {
			PLAYER_WINDOWS.remove(heapPids[i]);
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

	public static void removePlayerWindow(long playerId) {
		PLAYER_WINDOWS.remove(playerId);
	}

	static void resetForTest(long playerId) {
		DstNonProdGuard.requireNonProduction("ProductionAssetFuse#resetForTest");
		if (playerId > 0L) {
			PLAYER_WINDOWS.remove(playerId);
		}
		CUSTOM_THRESHOLDS.clear();
		ENFORCE_ON_SANDBOX_FOR_TEST.set(false);
		LAST_EVICT_SWEEP_NS.set(Long.MIN_VALUE);
		CURRENT_MODE.set(parseInitialMode(System.getProperty(PROP_FUSE_MODE)));
	}
}