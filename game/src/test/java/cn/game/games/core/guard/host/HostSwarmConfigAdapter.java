package cn.game.games.core.guard.host;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.xml.parsers.DocumentBuilderFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import cn.game.games.core.guard.spi.SwarmConfigSpi;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.util.DeepImmutables;

/**
 * Swarm 配置极小化变异的本服薄适配实现（实现 {@link SwarmConfigSpi}）。
 * 按确定性 {@code seed} 将内存配表限购次数、广告开箱上限、黑市免费刷新次数与冷却窗口等阈值动态压缩至 {@code [1, 3]}：
 * 对 {@link ShopItemConfig} 采用克隆新实例并原子替换 {@link ShopItemManager} 内部 {@code volatile Map} 引用，
 * 避免直接篡改 {@code final} 字段导致 JIT 常量折叠不一致；退出时在 {@code finally} 块中逆序无损还原全部原始配置引用。
 * 入口强制执行 {@link HostGuardPreconditions#requireNonProdNonPressure} Fail-Closed 门禁。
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

	/** 默认 Swarm 极小化随机区间下界 */
	public static final int DEFAULT_MIN_LIMIT = 1;
	/** 默认 Swarm 极小化随机区间上界（闭区间） */
	public static final int DEFAULT_MAX_LIMIT = 3;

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

		SplittableRandom rng = new SplittableRandom(seed);
		Map<String, Integer> explicit = overrides != null ? overrides : Map.of();
		Deque<Runnable> rollbackStack = new ArrayDeque<>();
		Map<String, Integer> applied = new LinkedHashMap<>();

		try {
			// 1. 商店商品限购极小化：构建新的 ShopItemConfig 映射并原子替换 ShopItemManager#shopitems，关闭时单次恢复原 Map 引用
			int targetShopQuota = resolveLimit(KEY_SHOP_QUOTA, explicit, rng);
			ShopItemManager shopItemManager = ShopItemManager.instance();
			if (shopItemManager != null) {
				replaceShopItemQuotasAtomically(shopItemManager, targetShopQuota, rollbackStack);
				applied.put(KEY_SHOP_QUOTA, targetShopQuota);
			}

			// 2. 广告开箱每日次数上限
			int originalBoxAdvertNum = GlobalConst.BoxAdvertNum;
			int targetBoxAdvertNum = resolveLimit(KEY_BOX_ADVERT_NUM, explicit, rng);
			rollbackStack.push(() -> GlobalConst.BoxAdvertNum = originalBoxAdvertNum);
			GlobalConst.BoxAdvertNum = targetBoxAdvertNum;
			applied.put(KEY_BOX_ADVERT_NUM, targetBoxAdvertNum);

			// 3. 黑市每日免费刷新次数上限
			int originalHeishiFreeRefresh = GlobalConst.HeishiFreeRefresh;
			int targetHeishiFreeRefresh = resolveLimit(KEY_HEISHI_FREE_REFRESH, explicit, rng);
			rollbackStack.push(() -> GlobalConst.HeishiFreeRefresh = originalHeishiFreeRefresh);
			GlobalConst.HeishiFreeRefresh = targetHeishiFreeRefresh;
			applied.put(KEY_HEISHI_FREE_REFRESH, targetHeishiFreeRefresh);

			// 4. 广告开箱冷却小时数（仅在显式指定时覆盖）
			if (explicit.containsKey(KEY_BOX_ADVERT_TIME)) {
				int originalBoxAdvertTime = GlobalConst.BoxAdvertTime;
				int targetBoxAdvertTime = requirePositiveOverride(KEY_BOX_ADVERT_TIME, explicit.get(KEY_BOX_ADVERT_TIME));
				rollbackStack.push(() -> GlobalConst.BoxAdvertTime = originalBoxAdvertTime);
				GlobalConst.BoxAdvertTime = targetBoxAdvertTime;
				applied.put(KEY_BOX_ADVERT_TIME, targetBoxAdvertTime);
			}

			this.lastAppliedLimits = Map.copyOf(applied);
			return new RestoreHandle(rollbackStack);
		} catch (Throwable t) {
			log.error("Swarm 配置极小化变异途中发生异常，立即回滚已修改的配表项 seed={}", seed, t);
			runRollbackStack(rollbackStack);
			throw t;
		}
	}

	@SuppressWarnings("unchecked")
	private static void replaceShopItemQuotasAtomically(
			ShopItemManager manager,
			int targetShopQuota,
			Deque<Runnable> rollbackStack) {
		try {
			Field mapField = ShopItemManager.class.getDeclaredField("shopitems");
			mapField.setAccessible(true);
			Map<Integer, ShopItemConfig> originalMap = (Map<Integer, ShopItemConfig>) mapField.get(manager);
			if (originalMap == null || originalMap.isEmpty()) {
				return;
			}
			Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
			Map<Integer, ShopItemConfig> mutatedMap = new HashMap<>(originalMap.size() * 2);
			for (Map.Entry<Integer, ShopItemConfig> entry : originalMap.entrySet()) {
				ShopItemConfig cfg = entry.getValue();
				if (cfg != null && cfg.ShopItemQuota > targetShopQuota) {
					mutatedMap.put(entry.getKey(), cloneShopItemWithQuota(doc, cfg, targetShopQuota));
				} else {
					mutatedMap.put(entry.getKey(), cfg);
				}
			}
			rollbackStack.push(() -> {
				try {
					mapField.set(manager, originalMap);
				} catch (IllegalAccessException iae) {
					log.error("还原 ShopItemManager#shopitems 原始配表引用失败", iae);
					throw new IllegalStateException("还原 ShopItemManager#shopitems 失败", iae);
				}
			});
			mapField.set(manager, DeepImmutables.map(mutatedMap));
		} catch (RuntimeException re) {
			throw re;
		} catch (Exception e) {
			log.error("构建 Swarm 极小化 ShopItemConfig 映射失败 targetQuota={}", targetShopQuota, e);
			throw new IllegalStateException("构建 Swarm 极小化 ShopItemConfig 映射失败", e);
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

	private static void runRollbackStack(Deque<Runnable> rollbackStack) {
		Throwable firstError = null;
		while (!rollbackStack.isEmpty()) {
			Runnable rollback = rollbackStack.pop();
			try {
				rollback.run();
			} catch (Throwable t) {
				log.error("Swarm 配置还原回调执行异常", t);
				if (firstError == null) {
					firstError = t;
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
			throw new IllegalStateException("Swarm 配置还原失败", firstError);
		}
	}

	private static final class RestoreHandle implements AutoCloseable {
		private final Deque<Runnable> rollbackStack;
		private final AtomicBoolean closed = new AtomicBoolean(false);

		private RestoreHandle(Deque<Runnable> rollbackStack) {
			this.rollbackStack = rollbackStack;
		}

		@Override
		public void close() {
			if (closed.compareAndSet(false, true)) {
				runRollbackStack(rollbackStack);
			}
		}
	}
}
