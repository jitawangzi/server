package cn.game.games.net.common.module.activity;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.ActivityCrossMineConfig;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.manual.GoodsTypeEnum;

/**
 * 跨服矿脉争夺静态配置启动期与热重载合法性校验器。
 * <p>
 * 职责边界：在配置全量加载或 XML 热重载后执行全表长度对齐、产出整型溢出边界、自动开箱道具与消耗资产类型拦截、
 * 跨服公会资产阻断及跨表存在性校验，并按 {@link ActivityCrossMineManager#currentVersion()} 维护线程安全的不可变
 * {@code zoneOverrides} 解析缓存；不向生成类 {@code ActivityCrossMineConfig} 或 {@code ActivityCrossMineManager} 注入任何业务状态。
 * </p>
 *
 * @author shuyongqiang
 */
public final class CrossMineConfigValidator {

	/** 校验器日志器 */
	private static final Logger log = LoggerFactory.getLogger(CrossMineConfigValidator.class);

	/** 目标配置表名（用于构造统一异常上下文） */
	private static final String TABLE_NAME = "ActivityCrossMine";

	/** 掠夺比例万分比最大值（50.00%） */
	private static final int MAX_PLUNDER_PERMILLE = 5000;

	/** 物品 ID 提取商品类型编号的除数（对齐 ItemHelper.getGoodsType） */
	private static final int GOODS_TYPE_DIVISOR = 100000;

	/** 自动开箱道具类型：随机道具 */
	private static final int ITEM_TYPE_RANDOM_CHEST = 7;

	/** 自动开箱道具类型：掉落规则道具 */
	private static final int ITEM_TYPE_DROP_CHEST = 8;

	/** 消耗品资产类型：普通货币 */
	private static final int ASSET_TYPE_CURRENCY = 1;

	/** 静态战区覆盖缓存写入互斥锁 */
	private static final Object CACHE_LOCK = new Object();

	/** 按配置管理器版本号隔离的战区覆盖只读缓存 */
	private static volatile ZoneOverrideSnapshot zoneOverrideSnapshot = new ZoneOverrideSnapshot(-1L);

	/**
	 * 私有构造，禁止实例化工具校验器
	 */
	private CrossMineConfigValidator() {
	}

	/**
	 * 执行跨服矿脉争夺全表结构、数值边界、奖励/消耗资源与跨表引用校验，并刷新当前版本的战区覆盖缓存。
	 * <p>
	 * 调用前提：{@link ActivityManager}、{@link ActivityCrossMineManager}、{@link MailManager} 与各资源表已完成加载。
	 * </p>
	 *
	 * @throws IllegalStateException 任一配置项违反结构、数值范围、高危资产阻断或跨表引用约束时抛出
	 */
	public static void validateAll() {
		// 校验 Activity 表中已启用的跨服矿脉争夺活动是否在业务表中有对应配置行
		for (ActivityConfig actCfg : ActivityManager.instance().list()) {
			if (actCfg != null && actCfg.type == ActivityTypeEnum.CrossMine.ID && !actCfg.disable) {
				if (ActivityCrossMineManager.instance().getNullable(actCfg.ID) == null) {
					throw illegalConfig(actCfg.ID, "ID", actCfg.ID,
							"Activity表中已启用跨服矿脉争夺活动但缺少对应配置行");
				}
			}
		}

		// 逐行校验业务配置合法性并预先构建本版本的战区覆盖映射
		long currentVersion = ActivityCrossMineManager.instance().currentVersion();
		ZoneOverrideSnapshot nextSnapshot = new ZoneOverrideSnapshot(currentVersion);
		for (ActivityCrossMineConfig cfg : ActivityCrossMineManager.instance().list()) {
			if (cfg == null) {
				continue;
			}
			validateConfigRow(cfg);
			Map<String, Integer> parsedOverrides = parseZoneOverrides(cfg);
			nextSnapshot.entries.put(cfg.ID, new ZoneOverrideEntry(cfg.zoneOverrides, parsedOverrides));
		}

		synchronized (CACHE_LOCK) {
			zoneOverrideSnapshot = nextSnapshot;
		}
		log.info("跨服矿脉争夺静态配置校验通过, configCount={}, version={}",
				ActivityCrossMineManager.instance().list().size(), currentVersion);
	}

	/**
	 * 解析并获取指定配置行的静态战区覆盖映射（serverId -> groupId）。
	 * <p>
	 * 按 {@link ActivityCrossMineManager#currentVersion()} 复用线程安全不可变映射；
	 * 若版本发生热重载变化或配置原文不一致，则按当前配置重新解析并刷新缓存。
	 * </p>
	 *
	 * @param cfg 跨服矿脉争夺配置行，允许为 null
	 * @return 不可变 {@code Map<String, Integer>}，入参为 null 或未配置覆盖时返回空 Map
	 * @throws IllegalStateException {@code zoneOverrides} 格式非法、区服重复或战区号不大于 0 时抛出
	 */
	public static Map<String, Integer> resolveZoneOverrides(ActivityCrossMineConfig cfg) {
		if (cfg == null) {
			return Collections.emptyMap();
		}
		long currentVersion = ActivityCrossMineManager.instance().currentVersion();
		ZoneOverrideSnapshot snapshot = zoneOverrideSnapshot;
		if (snapshot.version == currentVersion) {
			ZoneOverrideEntry cached = snapshot.entries.get(cfg.ID);
			if (cached != null && Objects.equals(cached.rawZoneOverrides, cfg.zoneOverrides)) {
				return cached.parsedMap;
			}
		}

		// 缓存未命中或版本切换时在同步块内双重检查后构建并写入不可变映射
		Map<String, Integer> parsed = parseZoneOverrides(cfg);
		synchronized (CACHE_LOCK) {
			ZoneOverrideSnapshot latest = zoneOverrideSnapshot;
			if (latest.version != currentVersion) {
				latest = new ZoneOverrideSnapshot(currentVersion);
				zoneOverrideSnapshot = latest;
			}
			ZoneOverrideEntry existing = latest.entries.get(cfg.ID);
			if (existing != null && Objects.equals(existing.rawZoneOverrides, cfg.zoneOverrides)) {
				return existing.parsedMap;
			}
			latest.entries.put(cfg.ID, new ZoneOverrideEntry(cfg.zoneOverrides, parsed));
		}
		return parsed;
	}

	/**
	 * 校验奖励或消耗物品 ID 是否在宿主已支持的资源表中真实存在（复用 {@link CrossWorldBossConfigValidator#isValidRewardId}）。
	 *
	 * @param itemId 物品或资产 ID
	 * @return ID 大于 0 且在对应配置表中存在时返回 true，否则返回 false
	 */
	public static boolean isValidRewardId(int itemId) {
		return CrossWorldBossConfigValidator.isValidRewardId(itemId);
	}

	/**
	 * 判断物品 ID 是否直接或间接包含跨服公会资产（100701~100703），防止触发 Cross Guild RPC。
	 *
	 * @param itemId 物品或资产 ID
	 * @return 命中直接或间接公会资产时返回 true
	 */
	public static boolean isCrossGuildUnsafeAsset(int itemId) {
		return CrossGuildWarConfigValidator.isCrossGuildUnsafeAsset(itemId);
	}

	/**
	 * 判断物品 ID 是否为自动开箱道具（ItemType == 7 或 ItemType == 8）
	 *
	 * @param itemId 物品 ID
	 * @return 属于自动开箱道具返回 true，否则返回 false
	 */
	public static boolean isAutoOpenChestItem(int itemId) {
		if (itemId <= 0) {
			return false;
		}
		GoodsTypeEnum goodsType = GoodsTypeEnum.getNullable(itemId / GOODS_TYPE_DIVISOR);
		if (goodsType != GoodsTypeEnum.Item) {
			return false;
		}
		ItemConfig itemCfg = ItemManager.instance().getNullable(itemId);
		return itemCfg != null
				&& (itemCfg.ItemType == ITEM_TYPE_RANDOM_CHEST || itemCfg.ItemType == ITEM_TYPE_DROP_CHEST);
	}

	/**
	 * 校验单行 {@link ActivityCrossMineConfig} 的全部字段、数组对齐与跨表引用
	 *
	 * @param cfg 配置行对象
	 */
	private static void validateConfigRow(ActivityCrossMineConfig cfg) {
		if (cfg.ID <= 0) {
			throw illegalConfig(cfg.ID, "ID", cfg.ID, "活动ID必须大于0");
		}
		if (cfg.groupSize <= 0) {
			throw illegalConfig(cfg.ID, "groupSize", cfg.groupSize, "每战区默认区服数必须大于0");
		}
		if (cfg.dailyFreeTimes < 0) {
			throw illegalConfig(cfg.ID, "dailyFreeTimes", cfg.dailyFreeTimes, "每日免费挑战次数不能为负");
		}
		if (cfg.dailyBuyLimit < 0) {
			throw illegalConfig(cfg.ID, "dailyBuyLimit", cfg.dailyBuyLimit, "每日最大可购次数不能为负");
		}
		if (cfg.dailyFreeTimes + cfg.dailyBuyLimit <= 0) {
			throw illegalConfig(cfg.ID, "dailyFreeTimes+dailyBuyLimit",
					cfg.dailyFreeTimes + "+" + cfg.dailyBuyLimit, "每日免费次数与可购次数之和必须大于0");
		}
		if (cfg.maxHoldMinutes <= 0) {
			throw illegalConfig(cfg.ID, "maxHoldMinutes", cfg.maxHoldMinutes, "单次占领最大累计分钟数必须大于0");
		}
		if (cfg.protectSeconds < 0) {
			throw illegalConfig(cfg.ID, "protectSeconds", cfg.protectSeconds, "占领保护期秒数不能为负");
		}
		if (cfg.plunderPermille < 0 || cfg.plunderPermille > MAX_PLUNDER_PERMILLE) {
			throw illegalConfig(cfg.ID, "plunderPermille", cfg.plunderPermille, "掠夺万分比必须位于 [0, 5000]");
		}
		if (cfg.minParticipateScore < 1) {
			throw illegalConfig(cfg.ID, "minParticipateScore", cfg.minParticipateScore, "最低参与积分门槛必须大于等于1");
		}

		// 校验阶梯购买消耗数组长度与消耗物合法性（拦截自动开箱道具、非货币资产与公会资产）
		if (cfg.dailyBuyLimit > 0 && (cfg.buyCosts == null || cfg.buyCosts.length < cfg.dailyBuyLimit)) {
			throw illegalConfig(cfg.ID, "buyCosts",
					cfg.buyCosts == null ? "null" : "len=" + cfg.buyCosts.length,
					"允许购买次数(dailyBuyLimit=" + cfg.dailyBuyLimit + ")时buyCosts长度必须>=dailyBuyLimit");
		}
		if (cfg.buyCosts != null) {
			for (int i = 0; i < cfg.buyCosts.length; i++) {
				validateRewardPairs(cfg.ID, "buyCosts[" + i + "]", cfg.buyCosts[i], true, true);
			}
		}

		// 校验矿脉产出道具合法性（拦截自动开箱道具与公会资产）
		validateItemId(cfg.ID, "outputItemId", cfg.outputItemId, true, false);

		// 校验矿脉节点数组长度对齐、ID 唯一正数、战力/产出边界以及单次上限整型不溢出
		validateMineNodes(cfg);

		// 校验积分排行区间连续性、对应奖励及结算邮件模板存在性
		validateRankConfig(cfg);
	}

	/**
	 * 校验矿脉节点各平行数组对齐与单矿数值边界
	 *
	 * @param cfg 配置行对象
	 */
	private static void validateMineNodes(ActivityCrossMineConfig cfg) {
		if (cfg.mineIds == null || cfg.mineIds.length == 0) {
			throw illegalConfig(cfg.ID, "mineIds", "empty", "矿脉节点ID列表不能为空");
		}
		int mineCount = cfg.mineIds.length;
		if (cfg.mineQualities == null || cfg.mineQualities.length != mineCount) {
			throw illegalConfig(cfg.ID, "mineQualities",
					cfg.mineQualities == null ? 0 : cfg.mineQualities.length,
					"矿脉品质数量必须与mineIds长度(" + mineCount + ")一致");
		}
		if (cfg.mineNames == null || cfg.mineNames.length != mineCount) {
			throw illegalConfig(cfg.ID, "mineNames",
					cfg.mineNames == null ? 0 : cfg.mineNames.length,
					"矿脉名称数量必须与mineIds长度(" + mineCount + ")一致");
		}
		if (cfg.guardPowers == null || cfg.guardPowers.length != mineCount) {
			throw illegalConfig(cfg.ID, "guardPowers",
					cfg.guardPowers == null ? 0 : cfg.guardPowers.length,
					"守军战力数量必须与mineIds长度(" + mineCount + ")一致");
		}
		if (cfg.outputPerMinutes == null || cfg.outputPerMinutes.length != mineCount) {
			throw illegalConfig(cfg.ID, "outputPerMinutes",
					cfg.outputPerMinutes == null ? 0 : cfg.outputPerMinutes.length,
					"每分钟产出数量必须与mineIds长度(" + mineCount + ")一致");
		}

		Set<Integer> seenMineIds = new HashSet<>();
		for (int i = 0; i < mineCount; i++) {
			int mineId = cfg.mineIds[i];
			if (mineId <= 0) {
				throw illegalConfig(cfg.ID, "mineIds[" + i + "]", mineId, "矿脉ID必须大于0");
			}
			if (!seenMineIds.add(mineId)) {
				throw illegalConfig(cfg.ID, "mineIds[" + i + "]", mineId, "矿脉ID存在重复配置");
			}
			String mineName = cfg.mineNames[i];
			if (mineName == null || mineName.trim().isEmpty()) {
				throw illegalConfig(cfg.ID, "mineNames[" + i + "]", mineName, "矿脉名称不能为空白");
			}
			if (cfg.guardPowers[i] < 0L) {
				throw illegalConfig(cfg.ID, "guardPowers[" + i + "]", cfg.guardPowers[i], "矿脉守军战力不能为负");
			}
			int outputPerMinute = cfg.outputPerMinutes[i];
			if (outputPerMinute <= 0) {
				throw illegalConfig(cfg.ID, "outputPerMinutes[" + i + "]", outputPerMinute, "矿脉每分钟产出必须大于0");
			}
			// 防止高产矿脉满期累积产出超过 Goods.count 的 int 上限导致溢出变负或截断丢失
			long maxSingleOutput = (long) outputPerMinute * cfg.maxHoldMinutes;
			if (maxSingleOutput > Integer.MAX_VALUE) {
				throw illegalConfig(cfg.ID, "outputPerMinutes[" + i + "]*maxHoldMinutes", maxSingleOutput,
						"单次最大产出超过Integer.MAX_VALUE");
			}
		}
	}

	/**
	 * 校验积分排行区间连续性、排行奖励物品与结算邮件存在性
	 *
	 * @param cfg 配置行对象
	 */
	private static void validateRankConfig(ActivityCrossMineConfig cfg) {
		if (cfg.rankRanges == null || cfg.rankRanges.length == 0) {
			throw illegalConfig(cfg.ID, "rankRanges", "empty", "排行分段配置不能为空");
		}
		if (cfg.rankRewards == null || cfg.rankRanges.length != cfg.rankRewards.length) {
			throw illegalConfig(cfg.ID, "rankRewards",
					cfg.rankRewards == null ? 0 : cfg.rankRewards.length,
					"排行奖励档位数量必须与rankRanges长度(" + cfg.rankRanges.length + ")一致");
		}
		for (int i = 0; i < cfg.rankRanges.length; i++) {
			int[] range = cfg.rankRanges[i];
			if (range == null || range.length != 2) {
				throw illegalConfig(cfg.ID, "rankRanges[" + i + "]",
						range == null ? "null" : "len=" + range.length, "每个排行区间必须恰好包含[minRank, maxRank]");
			}
			int minRank = range[0];
			int maxRank = range[1];
			if (minRank < 1 || minRank > maxRank) {
				throw illegalConfig(cfg.ID, "rankRanges[" + i + "]", minRank + ";" + maxRank,
						"排行区间必须满足 1 <= minRank <= maxRank");
			}
			if (i == 0 && minRank != 1) {
				throw illegalConfig(cfg.ID, "rankRanges[0]", minRank + ";" + maxRank, "首个排行区间必须从第1名开始");
			}
			if (i > 0 && cfg.rankRanges[i - 1][1] + 1 != minRank) {
				throw illegalConfig(cfg.ID, "rankRanges[" + i + "]", minRank + ";" + maxRank,
						"相邻排行区间必须连续不重叠不留缝，期望起始名次=" + (cfg.rankRanges[i - 1][1] + 1));
			}
			validateRewardPairs(cfg.ID, "rankRewards[" + i + "]", cfg.rankRewards[i], false, false);
		}
		if (cfg.settleMailId <= 0 || MailManager.instance().getNullable(cfg.settleMailId) == null) {
			throw illegalConfig(cfg.ID, "settleMailId", cfg.settleMailId, "结算邮件ID在Mail表中不存在");
		}
	}

	/**
	 * 解析并校验 {@code zoneOverrides} 字段格式
	 *
	 * @param cfg 配置行对象
	 * @return 解析后的不可变映射
	 */
	private static Map<String, Integer> parseZoneOverrides(ActivityCrossMineConfig cfg) {
		if (cfg.zoneOverrides == null || cfg.zoneOverrides.trim().isEmpty()) {
			return Collections.emptyMap();
		}
		String[] segments = cfg.zoneOverrides.split(";", -1);
		Map<String, Integer> map = new LinkedHashMap<>();
		for (String rawSegment : segments) {
			String segment = rawSegment.trim();
			if (segment.isEmpty()) {
				throw illegalConfig(cfg.ID, "zoneOverrides", cfg.zoneOverrides, "静态战区覆盖包含空分段");
			}
			String[] pair = segment.split(":", -1);
			if (pair.length != 2) {
				throw illegalConfig(cfg.ID, "zoneOverrides", segment, "静态战区覆盖项必须符合 serverId:groupId 格式");
			}
			String serverId = pair[0].trim();
			if (serverId.isEmpty()) {
				throw illegalConfig(cfg.ID, "zoneOverrides", segment, "静态战区覆盖项的 serverId 不能为空");
			}
			int groupId;
			try {
				groupId = Integer.parseInt(pair[1].trim());
			} catch (NumberFormatException e) {
				log.warn("解析跨服矿脉争夺静态战区覆盖失败: id={}, segment={}", cfg.ID, segment, e);
				throw illegalConfig(cfg.ID, "zoneOverrides", segment, "groupId 必须为合法整数", e);
			}
			if (groupId <= 0) {
				throw illegalConfig(cfg.ID, "zoneOverrides", segment, "groupId 必须大于0");
			}
			if (map.put(serverId, groupId) != null) {
				throw illegalConfig(cfg.ID, "zoneOverrides", serverId, "静态战区覆盖存在重复的 serverId");
			}
		}
		return Collections.unmodifiableMap(map);
	}

	/**
	 * 校验扁平偶数长度 {@code [itemId, count, ...]} 物品对数组
	 *
	 * @param configId               配置行 ID
	 * @param fieldName              字段名（含下标）
	 * @param pairs                  物品与数量扁平数组
	 * @param forbidAutoOpenChest    是否禁止自动开箱道具（ItemType=7/8）
	 * @param requireConsumableAsset 是否强制资产类型为普通货币（Asset.Type=1）
	 */
	private static void validateRewardPairs(int configId, String fieldName, int[] pairs,
			boolean forbidAutoOpenChest, boolean requireConsumableAsset) {
		if (pairs == null || pairs.length < 2 || pairs.length % 2 != 0) {
			throw illegalConfig(configId, fieldName, pairs == null ? "null" : "len=" + pairs.length,
					"物品配置组必须为长度大于等于2的偶数数组");
		}
		for (int i = 0; i < pairs.length; i += 2) {
			int itemId = pairs[i];
			int count = pairs[i + 1];
			validateItemId(configId, fieldName, itemId, forbidAutoOpenChest, requireConsumableAsset);
			if (count <= 0) {
				throw illegalConfig(configId, fieldName, count, "物品数量必须大于0");
			}
		}
	}

	/**
	 * 校验单个物品或资产 ID 的存在性、跨服公会资产阻断及用途限制
	 *
	 * @param configId               配置行 ID
	 * @param fieldName              字段名
	 * @param itemId                 物品或资产 ID
	 * @param forbidAutoOpenChest    是否禁止自动开箱道具（ItemType=7/8）
	 * @param requireConsumableAsset 是否强制资产类型为普通货币（Asset.Type=1）
	 */
	private static void validateItemId(int configId, String fieldName, int itemId,
			boolean forbidAutoOpenChest, boolean requireConsumableAsset) {
		if (itemId <= 0 || !isValidRewardId(itemId)) {
			throw illegalConfig(configId, fieldName, itemId, "物品ID不存在或不属于已支持的资源类型");
		}
		if (isCrossGuildUnsafeAsset(itemId)) {
			throw illegalConfig(configId, fieldName, itemId,
					"禁止配置跨服公会资产(100701~100703)，防止触发GuildModule跨服RPC");
		}
		if (forbidAutoOpenChest && isAutoOpenChestItem(itemId)) {
			throw illegalConfig(configId, fieldName, itemId,
					"禁止将自动开箱道具(ItemType=7/8)配置为消耗或矿脉线性产出资源");
		}
		if (requireConsumableAsset) {
			GoodsTypeEnum goodsType = GoodsTypeEnum.getNullable(itemId / GOODS_TYPE_DIVISOR);
			if (goodsType == GoodsTypeEnum.Resource) {
				Asset asset = Asset.getNullable(itemId);
				if (asset != null && asset.Type != ASSET_TYPE_CURRENCY) {
					throw illegalConfig(configId, fieldName, itemId,
							"禁止将非货币类资产(Asset.Type=" + asset.Type + ")配置为购买消耗");
				}
			}
		}
	}

	/**
	 * 构造统一格式的配置校验异常
	 *
	 * @param configId  配置行 ID
	 * @param fieldName 字段名
	 * @param value     非法值
	 * @param reason    失败说明
	 * @return IllegalStateException 实例
	 */
	private static IllegalStateException illegalConfig(int configId, String fieldName, Object value, String reason) {
		return new IllegalStateException(
				"配置表[" + TABLE_NAME + "]校验失败: ID=" + configId + ", 字段=" + fieldName + ", 非法值=" + value + " (" + reason + ")");
	}

	/**
	 * 构造携带根因异常的统一配置校验异常
	 *
	 * @param configId  配置行 ID
	 * @param fieldName 字段名
	 * @param value     非法值
	 * @param reason    失败说明
	 * @param cause     原始异常
	 * @return IllegalStateException 实例
	 */
	private static IllegalStateException illegalConfig(int configId, String fieldName, Object value, String reason,
			Throwable cause) {
		return new IllegalStateException(
				"配置表[" + TABLE_NAME + "]校验失败: ID=" + configId + ", 字段=" + fieldName + ", 非法值=" + value + " (" + reason + ")",
				cause);
	}

	/**
	 * 按配置版本隔离的缓存快照
	 */
	private static final class ZoneOverrideSnapshot {
		/** 关联的配置管理器版本号 */
		private final long version;
		/** 按活动配置 ID 索引的不可变战区覆盖映射 */
		private final ConcurrentHashMap<Integer, ZoneOverrideEntry> entries = new ConcurrentHashMap<>();

		private ZoneOverrideSnapshot(long version) {
			this.version = version;
		}
	}

	/**
	 * 单行配置解析缓存条目（保留原始串用于在单测无版本自增场景下防陈旧命中）
	 */
	private static final class ZoneOverrideEntry {
		/** 缓存构建时的原始配置串 */
		private final String rawZoneOverrides;
		/** 解析后的不可变战区覆盖映射 */
		private final Map<String, Integer> parsedMap;

		private ZoneOverrideEntry(String rawZoneOverrides, Map<String, Integer> parsedMap) {
			this.rawZoneOverrides = rawZoneOverrides;
			this.parsedMap = parsedMap;
		}
	}
}
