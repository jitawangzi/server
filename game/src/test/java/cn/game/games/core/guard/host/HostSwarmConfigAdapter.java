package cn.game.games.core.guard.host;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.xml.parsers.DocumentBuilderFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import io.agentsop.zerobug.spi.SwarmConfigSpi;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.util.DeepImmutables;

/**
 * Swarm 配置极小化变异的本服薄适配实现（实现 {@link SwarmConfigSpi}）。
 * <p>
 * 按确定性 {@code seed} 将内存配表限购次数、广告开箱上限、黑市免费刷新次数与冷却窗口等阈值动态压缩至 {@code [1, 3]}：
 * <ul>
 *   <li>进程级互斥与原始基线保护：同一时刻仅允许单一线程持有活跃变异作用域，防止跨线程静态配表竞态；</li>
 *   <li>支持同线程嵌套或任意关闭顺序（含非 LIFO 关闭），统一基于进入首层作用域时捕获的原始正式配表基线重建或无损回滚；</li>
 *   <li>严格白名单校验 {@code overrides} 键，拒绝未知或拼错键导致的静默假绿；</li>
 *   <li>入口强制执行 {@link HostGuardPreconditions#requireNonProdNonPressure} Fail-Closed 门禁。</li>
 * </ul>
 */
public final class HostSwarmConfigAdapter implements SwarmConfigSpi {

	private static final Logger log = LoggerFactory.getLogger(HostSwarmConfigAdapter.class);

	/** 商店商品正数限购上限键（覆盖 ShopItemConfig.ShopItemQuota） */
	public static final String KEY_SHOP_QUOTA = "shop.quota";
	/** 商店看广告免费开箱每日次数上限键（覆盖 GlobalConst.BoxAdvertNum） */
	public static final String KEY_BOX_ADVERT_NUM = "shop.boxAdvertNum";
	/** 黑市每日免费刷新次数上限键（覆盖 GlobalConst.HeishiFreeRefresh） */
	public static final String KEY_HEISHI_FREE_REFRESH = "shop.heishiFreeRefresh";
	/** 广告开箱冷却小时数键（覆盖 GlobalConst.BoxAdvertTime） */
	public static final String KEY_BOX_ADVERT_TIME = "shop.boxAdvertTime";

	/** 支持的显式覆写键白名单 */
	private static final Set<String> SUPPORTED_KEYS = Set.of(
			KEY_SHOP_QUOTA, KEY_BOX_ADVERT_NUM, KEY_HEISHI_FREE_REFRESH, KEY_BOX_ADVERT_TIME);

	/** 默认 Swarm 极小化随机区间下界 */
	public static final int DEFAULT_MIN_LIMIT = 1;
	/** 默认 Swarm 极小化随机区间上界（闭区间） */
	public static final int DEFAULT_MAX_LIMIT = 3;

	/** 进程级静态配表变异互斥锁与活跃作用域栈 */
	private static final Object SWARM_LOCK = new Object();
	private static final List<SwarmScopeFrame> ACTIVE_FRAMES = new ArrayList<>();
	private static Thread activeOwnerThread;
	private static PristineBaseline pristineBaseline;

	/** 当前生效的覆盖项快照（用于观测本次 seed 实际施加的极小化值） */
	private volatile Map<String, Integer> lastAppliedLimits = Map.of();

	/**
	 * 返回最近一次 {@link #applyMinimalLimits} 实际施加的各配置键极小化数值快照。
	 *
	 * @return 只读映射快照
	 */
	public Map<String, Integer> lastAppliedLimits() {
		return lastAppliedLimits;
	}

	@Override
	public AutoCloseable applyMinimalLimits(long seed, Map<String, Integer> overrides) {
		HostGuardPreconditions.requireNonProdNonPressure("HostSwarmConfigAdapter#applyMinimalLimits");

		Map<String, Integer> explicit = overrides != null ? overrides : Map.of();
		validateOverrideKeys(explicit);

		SplittableRandom rng = new SplittableRandom(seed);
		int targetShopQuota = resolveLimit(KEY_SHOP_QUOTA, explicit, rng);
		int targetBoxAdvertNum = resolveLimit(KEY_BOX_ADVERT_NUM, explicit, rng);
		int targetHeishiFreeRefresh = resolveLimit(KEY_HEISHI_FREE_REFRESH, explicit, rng);
		Integer targetBoxAdvertTime = explicit.containsKey(KEY_BOX_ADVERT_TIME)
				? requirePositiveOverride(KEY_BOX_ADVERT_TIME, explicit.get(KEY_BOX_ADVERT_TIME))
				: null;

		synchronized (SWARM_LOCK) {
			Thread current = Thread.currentThread();
			if (!ACTIVE_FRAMES.isEmpty() && activeOwnerThread != current) {
				throw new IllegalStateException(
						"SWARM_CONCURRENT_SCOPE_FORBIDDEN: 进程内已有其他线程持有活跃 Swarm 配表作用域 owner="
								+ (activeOwnerThread != null ? activeOwnerThread.getName() : "unknown"));
			}

			boolean capturedPristine = false;
			if (ACTIVE_FRAMES.isEmpty()) {
				pristineBaseline = capturePristineBaseline();
				activeOwnerThread = current;
				capturedPristine = true;
			}

			Map<String, Integer> applied = new LinkedHashMap<>();
			if (pristineBaseline.shopItemManager != null && pristineBaseline.originalShopItems != null
					&& !pristineBaseline.originalShopItems.isEmpty()) {
				applied.put(KEY_SHOP_QUOTA, targetShopQuota);
			}
			applied.put(KEY_BOX_ADVERT_NUM, targetBoxAdvertNum);
			applied.put(KEY_HEISHI_FREE_REFRESH, targetHeishiFreeRefresh);
			if (targetBoxAdvertTime != null) {
				applied.put(KEY_BOX_ADVERT_TIME, targetBoxAdvertTime);
			}

			SwarmScopeFrame frame = new SwarmScopeFrame(
					this,
					Map.copyOf(applied),
					targetShopQuota,
					targetBoxAdvertNum,
					targetHeishiFreeRefresh,
					targetBoxAdvertTime);

			try {
				applyFrameFromPristine(pristineBaseline, frame);
				ACTIVE_FRAMES.add(frame);
				this.lastAppliedLimits = frame.appliedLimits;
				return new RestoreHandle(frame);
			} catch (Throwable t) {
				log.error("Swarm 配置极小化变异途中发生异常，立即恢复基线或上层作用域 seed={}", seed, t);
				try {
					if (capturedPristine) {
						restorePristineBaseline(pristineBaseline);
						pristineBaseline = null;
						activeOwnerThread = null;
					} else if (!ACTIVE_FRAMES.isEmpty()) {
						applyFrameFromPristine(pristineBaseline, ACTIVE_FRAMES.get(ACTIVE_FRAMES.size() - 1));
					}
				} catch (Throwable rbErr) {
					log.error("Swarm 异常回滚失败 seed={}", seed, rbErr);
					t.addSuppressed(rbErr);
				}
				throw t;
			}
		}
	}

	private static void validateOverrideKeys(Map<String, Integer> explicit) {
		for (String key : explicit.keySet()) {
			if (key == null || !SUPPORTED_KEYS.contains(key)) {
				throw new IllegalArgumentException(
						"SWARM_UNKNOWN_OVERRIDE_KEY: 不支持的 Swarm 配表键 '" + key
								+ "'，允许列表=" + SUPPORTED_KEYS);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static PristineBaseline capturePristineBaseline() {
		ShopItemManager manager = ShopItemManager.instance();
		Field mapField = null;
		Map<Integer, ShopItemConfig> originalMap = null;
		if (manager != null) {
			try {
				mapField = ShopItemManager.class.getDeclaredField("shopitems");
				mapField.setAccessible(true);
				originalMap = (Map<Integer, ShopItemConfig>) mapField.get(manager);
			} catch (Exception e) {
				log.error("捕获 ShopItemManager#shopitems 原始基线失败", e);
				throw new IllegalStateException("捕获 ShopItemManager#shopitems 原始基线失败", e);
			}
		}
		return new PristineBaseline(
				manager,
				mapField,
				originalMap,
				GlobalConst.BoxAdvertNum,
				GlobalConst.HeishiFreeRefresh,
				GlobalConst.BoxAdvertTime);
	}

	private static void applyFrameFromPristine(PristineBaseline baseline, SwarmScopeFrame frame) {
		if (baseline.shopItemManager != null && baseline.shopItemsField != null
				&& baseline.originalShopItems != null && !baseline.originalShopItems.isEmpty()) {
			try {
				Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
				Map<Integer, ShopItemConfig> mutatedMap = new HashMap<>(baseline.originalShopItems.size() * 2);
				for (Map.Entry<Integer, ShopItemConfig> entry : baseline.originalShopItems.entrySet()) {
					ShopItemConfig cfg = entry.getValue();
					if (cfg != null && cfg.ShopItemQuota > frame.targetShopQuota) {
						mutatedMap.put(entry.getKey(), cloneShopItemWithQuota(doc, cfg, frame.targetShopQuota));
					} else {
						mutatedMap.put(entry.getKey(), cfg);
					}
				}
				baseline.shopItemsField.set(baseline.shopItemManager, DeepImmutables.map(mutatedMap));
			} catch (RuntimeException re) {
				throw re;
			} catch (Exception e) {
				log.error("构建 Swarm 极小化 ShopItemConfig 映射失败 targetQuota={}", frame.targetShopQuota, e);
				throw new IllegalStateException("构建 Swarm 极小化 ShopItemConfig 映射失败", e);
			}
		}
		GlobalConst.BoxAdvertNum = frame.targetBoxAdvertNum;
		GlobalConst.HeishiFreeRefresh = frame.targetHeishiFreeRefresh;
		GlobalConst.BoxAdvertTime = frame.targetBoxAdvertTime != null
				? frame.targetBoxAdvertTime
				: baseline.originalBoxAdvertTime;
	}

	private static void restorePristineBaseline(PristineBaseline baseline) {
		if (baseline == null) {
			return;
		}
		Throwable firstError = null;
		try {
			GlobalConst.BoxAdvertTime = baseline.originalBoxAdvertTime;
			GlobalConst.HeishiFreeRefresh = baseline.originalHeishiFreeRefresh;
			GlobalConst.BoxAdvertNum = baseline.originalBoxAdvertNum;
		} catch (Throwable t) {
			firstError = t;
		}
		if (baseline.shopItemManager != null && baseline.shopItemsField != null && baseline.originalShopItems != null) {
			try {
				baseline.shopItemsField.set(baseline.shopItemManager, baseline.originalShopItems);
			} catch (Throwable t) {
				log.error("还原 ShopItemManager#shopitems 原始配表引用失败", t);
				if (firstError == null) {
					firstError = new IllegalStateException("还原 ShopItemManager#shopitems 失败", t);
				} else {
					firstError.addSuppressed(t);
				}
			}
		}
		if (firstError instanceof RuntimeException re) {
			throw re;
		}
		if (firstError instanceof Error err) {
			throw err;
		}
		if (firstError != null) {
			throw new IllegalStateException("还原 Swarm 原始配表基线失败", firstError);
		}
	}

	private static ShopItemConfig cloneShopItemWithQuota(Document doc, ShopItemConfig source, int newQuota) throws Exception {
		Element el = doc.createElement("ShopItem");
		el.setAttribute("ID", String.valueOf(source.ID));
		el.setAttribute("Item", encodeInt2D(source.Item));
		el.setAttribute("PurchaseParameter", encodeInt1D(source.PurchaseParameter));
		el.setAttribute("ShopItemQuota", String.valueOf(newQuota));
		el.setAttribute("UnlockCondition", String.valueOf(source.UnlockCondition));
		el.setAttribute("BuyCondition", String.valueOf(source.BuyCondition));
		el.setAttribute("ResetType", String.valueOf(source.ResetType));
		return new ShopItemConfig(el);
	}

	private static String encodeInt1D(int[] arr) {
		if (arr == null || arr.length == 0) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < arr.length; i++) {
			if (i > 0) {
				sb.append(';');
			}
			sb.append(arr[i]);
		}
		return sb.toString();
	}

	private static String encodeInt2D(int[][] arr) {
		if (arr == null || arr.length == 0) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < arr.length; i++) {
			if (i > 0) {
				sb.append('|');
			}
			sb.append(encodeInt1D(arr[i]));
		}
		return sb.toString();
	}

	private static int resolveLimit(String key, Map<String, Integer> explicit, SplittableRandom rng) {
		if (explicit.containsKey(key)) {
			return requirePositiveOverride(key, explicit.get(key));
		}
		return rng.nextInt(DEFAULT_MIN_LIMIT, DEFAULT_MAX_LIMIT + 1);
	}

	private static int requirePositiveOverride(String key, Integer value) {
		if (value == null || value <= 0) {
			throw new IllegalArgumentException(
					"SWARM_INVALID_LIMIT: 配置键 " + key + " 的极小化目标值必须大于 0，实际值=" + value);
		}
		return value;
	}

	private static final class PristineBaseline {
		private final ShopItemManager shopItemManager;
		private final Field shopItemsField;
		private final Map<Integer, ShopItemConfig> originalShopItems;
		private final int originalBoxAdvertNum;
		private final int originalHeishiFreeRefresh;
		private final int originalBoxAdvertTime;

		private PristineBaseline(
				ShopItemManager shopItemManager,
				Field shopItemsField,
				Map<Integer, ShopItemConfig> originalShopItems,
				int originalBoxAdvertNum,
				int originalHeishiFreeRefresh,
				int originalBoxAdvertTime) {
			this.shopItemManager = shopItemManager;
			this.shopItemsField = shopItemsField;
			this.originalShopItems = originalShopItems;
			this.originalBoxAdvertNum = originalBoxAdvertNum;
			this.originalHeishiFreeRefresh = originalHeishiFreeRefresh;
			this.originalBoxAdvertTime = originalBoxAdvertTime;
		}
	}

	private static final class SwarmScopeFrame {
		private final HostSwarmConfigAdapter ownerAdapter;
		private final Map<String, Integer> appliedLimits;
		private final int targetShopQuota;
		private final int targetBoxAdvertNum;
		private final int targetHeishiFreeRefresh;
		private final Integer targetBoxAdvertTime;

		private SwarmScopeFrame(
				HostSwarmConfigAdapter ownerAdapter,
				Map<String, Integer> appliedLimits,
				int targetShopQuota,
				int targetBoxAdvertNum,
				int targetHeishiFreeRefresh,
				Integer targetBoxAdvertTime) {
			this.ownerAdapter = ownerAdapter;
			this.appliedLimits = appliedLimits;
			this.targetShopQuota = targetShopQuota;
			this.targetBoxAdvertNum = targetBoxAdvertNum;
			this.targetHeishiFreeRefresh = targetHeishiFreeRefresh;
			this.targetBoxAdvertTime = targetBoxAdvertTime;
		}
	}

	private static final class RestoreHandle implements AutoCloseable {
		private final SwarmScopeFrame frame;
		private final AtomicBoolean closed = new AtomicBoolean(false);

		private RestoreHandle(SwarmScopeFrame frame) {
			this.frame = frame;
		}

		@Override
		public void close() {
			synchronized (SWARM_LOCK) {
				if (closed.get()) {
					return;
				}
				if (activeOwnerThread != null && activeOwnerThread != Thread.currentThread()) {
					throw new IllegalStateException(
							"SWARM_CROSS_THREAD_CLOSE_FORBIDDEN: 禁止非持有线程关闭 Swarm 配表作用域 owner="
									+ activeOwnerThread.getName() + ", current=" + Thread.currentThread().getName());
				}
				if (!closed.compareAndSet(false, true)) {
					return;
				}
				ACTIVE_FRAMES.remove(frame);
				if (ACTIVE_FRAMES.isEmpty()) {
					PristineBaseline baseline = pristineBaseline;
					pristineBaseline = null;
					activeOwnerThread = null;
					frame.ownerAdapter.lastAppliedLimits = Map.of();
					restorePristineBaseline(baseline);
				} else {
					SwarmScopeFrame top = ACTIVE_FRAMES.get(ACTIVE_FRAMES.size() - 1);
					Map<String, Integer> ownerRemaining = Map.of();
					for (int i = ACTIVE_FRAMES.size() - 1; i >= 0; i--) {
						SwarmScopeFrame active = ACTIVE_FRAMES.get(i);
						if (active.ownerAdapter == frame.ownerAdapter) {
							ownerRemaining = active.appliedLimits;
							break;
						}
					}
					frame.ownerAdapter.lastAppliedLimits = ownerRemaining;
					applyFrameFromPristine(pristineBaseline, top);
				}
			}
		}
	}
}
