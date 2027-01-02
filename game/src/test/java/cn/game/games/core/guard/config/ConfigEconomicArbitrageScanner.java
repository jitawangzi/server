package cn.game.games.core.guard.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.protocol.generated.config.ConsumeConfig;
import cn.game.protocol.generated.config.FixItemStoreConfig;
import cn.game.protocol.generated.config.GuildBargainConfig;
import cn.game.protocol.generated.config.GuildDonateConfig;
import cn.game.protocol.generated.config.HeishiConfig;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.ResidentPackConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.manager.ConsumeManager;
import cn.game.protocol.generated.manager.FixItemStoreManager;
import cn.game.protocol.generated.manager.GuildBargainManager;
import cn.game.protocol.generated.manager.GuildDonateManager;
import cn.game.protocol.generated.manager.HeishiManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.ResidentPackManager;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;

/**
 * 跨模块/跨配表经济套利与无限刷正收益环静态图扫描器（Cross-Table Economic Arbitrage Scanner）。
 * <p>
 * 针对策划配表（{@code ShopItem.xml} / {@code Item.xml} / {@code Consume.xml} / {@code RandomGiven.xml}）中代码完全无 Bug、
 * 但数值组合构成跨表套利闭环的高危经济风险，构建显式分类有向资源汇率图并执行两层静态扫描：
 * <ul>
 *   <li>单表与两跳直接套利核验：统一拦截奇数残缺列、非正货币定价、无条件不限购（或周期重置）免费领、非正奖励/消耗数量、
 *       同币种购买直出超成本收益（含带解锁/购买条件商品，支持对纯一次性终身福利商品显式白名单豁免）、购买道具经互斥动作（分解/任选箱/保底掉落）回收超成本原货币；</li>
 *   <li>多跳闭环正收益图检测：将所有可重复兑换边（{@code quota == 0 || resetType > 0}）、道具分解边、任选宝箱分支边与保底必掉边转化为对数权重 {@code -ln(rate)}，
 *       利用 Bellman-Ford 负权环与单包多产出回收检测识别无限套利；当前边界不引入线性规划（LP）求解跨多店异构分路回收超图，该类高阶多资产组合套利需结合业务经济审查。</li>
 *       利用 Bellman-Ford 对数负权环检测算法检出跨模块正收益套利环（{@code ∏ rate > 1.0}，提取环时克隆局部前驱链防多环覆盖）。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class ConfigEconomicArbitrageScanner {

	private static final double PROFIT_EPSILON = 1e-9;

	private ConfigEconomicArbitrageScanner() {
	}

	/**
	 * 经济配表套利违规类别。
	 */
	public enum ViolationCode {
		/** 货币购买商品配置了 0 或负数价格 */
		NON_POSITIVE_CURRENCY_PRICE,
		/** 无前置条件且不限购（或带周期重置）的商品配置为免费 */
		UNLIMITED_FREE_SHOP_ITEM,
		/** 商品产出、宝箱选项、随机保底或分解产出配置了 0/负数数量或奇数残缺列 */
		NON_POSITIVE_REWARD_QUANTITY,
		/** Consume 消耗表配置了 0 或负数消耗量或奇数残缺列 */
		NON_POSITIVE_CONSUME_COST,
		/** 花费货币 C 购买商品后直接获得的货币 C 数量超过支付成本 */
		DIRECT_CURRENCY_AMPLIFICATION,
		/** 花费货币 C 购买的商品组合经确定性分解/开箱后可回收的货币 C 超过支付成本 */
		BUY_DECOMPOSE_ARBITRAGE_LOOP,
		/** 跨多个可重复兑换/开箱/分解节点构成的闭合多跳正收益乘法套利环 */
		MULTI_HOP_ARBITRAGE_CYCLE
	}

	/**
	 * 资源有向转换边的显式业务动作分类（消除字符串前缀耦合，并在收益求值时严格区分互斥消耗动作）。
	 */
	public enum EdgeKind {
		/** 商店花费货币购买产出 */
		SHOP_BUY,
		/** 消耗 1 单位道具执行分解，同时获得全部 Decompose 组成项 */
		ITEM_DECOMPOSE,
		/** 消耗 1 单位任选宝箱道具，从多个候选项中任选其一 */
		ITEM_SELECT_CHEST,
		/** 消耗 1 单位掉落包道具，同时获得全部 MustGiven 保底项 */
		ITEM_MUST_DROP
	}

	/**
	 * 单条有向资源兑换边定义（输入 {@code inputCount} 单位 {@code fromResourceId} 可兑换 {@code outputCount} 单位 {@code toResourceId}）。
	 *
	 * @param edgeId 边唯一来源标识
	 * @param kind 转换动作显式分类
	 * @param fromResourceId 消耗资源或道具 ID
	 * @param inputCount 消耗数量（正数）
	 * @param toResourceId 产出资源或道具 ID
	 * @param outputCount 产出数量（正数）
	 * @param unlimitedRepeatable 是否可不限次或跨周期重复执行
	 */
	public record ConversionEdge(
			String edgeId,
			EdgeKind kind,
			int fromResourceId,
			long inputCount,
			int toResourceId,
			long outputCount,
			boolean unlimitedRepeatable,
			double exactUnitRate) {

		public ConversionEdge {
			Objects.requireNonNull(edgeId, "edgeId must not be null");
			kind = (kind != null) ? kind : inferKindFromEdgeId(edgeId);
		}

		public ConversionEdge(
				String edgeId,
				EdgeKind kind,
				int fromResourceId,
				long inputCount,
				int toResourceId,
				long outputCount,
				boolean unlimitedRepeatable) {
			this(edgeId, kind, fromResourceId, inputCount, toResourceId, outputCount, unlimitedRepeatable, 0.0);
		}

		public ConversionEdge(
				String edgeId,
				int fromResourceId,
				long inputCount,
				int toResourceId,
				long outputCount,
				boolean unlimitedRepeatable) {
			this(edgeId, inferKindFromEdgeId(edgeId), fromResourceId, inputCount, toResourceId, outputCount, unlimitedRepeatable, 0.0);
		}

		private static EdgeKind inferKindFromEdgeId(String edgeId) {
			if (edgeId != null) {
				if (edgeId.startsWith("ItemSelectChest#")) {
					return EdgeKind.ITEM_SELECT_CHEST;
				}
				if (edgeId.startsWith("ItemMustDrop#")) {
					return EdgeKind.ITEM_MUST_DROP;
				}
				if (edgeId.startsWith("ItemDecompose#")) {
					return EdgeKind.ITEM_DECOMPOSE;
				}
			}
			return EdgeKind.SHOP_BUY;
		}

		public double unitRate() {
			return exactUnitRate > 0.0 ? exactUnitRate : ((double) outputCount / (double) inputCount);
		}
	}

	/**
	 * 单条商店商品抽象规则（既支持正式 {@link ShopItemConfig} 转换，也支持单测注入合成套利样本）。
	 *
	 * @param sourceId 来源标识（如 {@code ShopItem#305}）
	 * @param currencyPurchase 是否属于游戏内货币购买（{@code PurchaseParameter[0] == 1}）
	 * @param freeUnconditionalPurchase 是否属于无任何价格配置的免费领取
	 * @param currencyId 消耗货币 ID
	 * @param currencyPrice 消耗货币价格
	 * @param quota 单周期限购次数（0 表示不限购）
	 * @param resetType 限购重置类型（0 表示终身不重置；1/2/3 表示按天/周/月周期重置）
	 * @param unconditional 是否无前置解锁/购买条件（{@code BuyCondition == 0 && UnlockCondition == 0}）
	 * @param rewards 商品包含的产出列表（每项为 {@code [resourceId, count]}）
	 */
	public record ShopRuleInput(
			String sourceId,
			boolean currencyPurchase,
			boolean freeUnconditionalPurchase,
			int currencyId,
			long currencyPrice,
			int quota,
			int resetType,
			boolean unconditional,
			List<int[]> rewards) {

		public ShopRuleInput(
				String sourceId,
				boolean currencyPurchase,
				boolean freeUnconditionalPurchase,
				int currencyId,
				long currencyPrice,
				int quota,
				boolean unconditional,
				List<int[]> rewards) {
			this(sourceId, currencyPurchase, freeUnconditionalPurchase, currencyId, currencyPrice, quota, 0, unconditional, rewards);
		}

		/**
		 * 判断该商品是否可无限购买或按天/周/月周期重置持续重复购买。
		 *
		 * @return true 表示不限购或周期重置可重复获取
		 */
		public boolean isRepeatableAcrossTime() {
			return quota <= 0 || resetType > 0;
		}
	}

	/**
	 * 检出的单条经济套利或非法数值违规项。
	 *
	 * @param code 违规编码
	 * @param sourceId 触发配表行或边标识
	 * @param cyclePath 闭合套利环路径（如 {@code [100002, 204001, 205001, 100002]}），非环类违规为空列表
	 * @param cycleMultiplier 闭合环单轮收益倍率（{@code > 1.0} 表示净赚增殖）
	 * @param detail 详细诊断信息
	 */
	public record ArbitrageViolation(
			ViolationCode code,
			String sourceId,
			List<Integer> cyclePath,
			double cycleMultiplier,
			String detail) {
	}

	/**
	 * 全表经济套利扫描汇总报告。
	 *
	 * @param scannedShopItems 已扫描商品条数
	 * @param scannedItems 已扫描道具条数
	 * @param scannedConsumes 已扫描消耗表条数
	 * @param repeatableGraphEdges 纳入可重复套利图的有向边数
	 * @param violations 检出的全部违规项列表
	 */
	public record ScanReport(
			int scannedShopItems,
			int scannedItems,
			int scannedConsumes,
			int repeatableGraphEdges,
			List<ArbitrageViolation> violations) {

		public boolean isClean() {
			return violations.isEmpty();
		}
	}

	/**
	 * 对当前工程全部正式 XML 配表（{@code ShopItem} + {@code Item} + {@code Consume} + {@code RandomGiven}）执行全量经济套利扫描。
	 *
	 * @return 扫描报告
	 */
	public static ScanReport scanLiveConfigs() {
		return scanLiveConfigs(Set.of());
	}

	/**
	 * 对当前工程全部正式 XML 配表执行全量经济套利扫描（支持传入经策划确认的终身限购福利商品豁免集合）。
	 *
	 * @param exemptFiniteWelfareShopIds 允许豁免一次性折扣溢价的终身限购商品 sourceId 集合（仅对 {@code quota > 0 && resetType == 0} 生效）
	 * @return 扫描报告
	 */
	public static ScanReport scanLiveConfigs(Set<String> exemptFiniteWelfareShopIds) {
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		List<ArbitrageViolation> directViolations = new ArrayList<>();
		List<ConversionEdge> itemEdges = new ArrayList<>();

		Collection<ConsumeConfig> consumes = ConsumeManager.instance().list();
		for (ConsumeConfig consume : consumes) {
			if (consume == null || consume.cost == null) {
				continue;
			}
			for (int[] row : consume.cost) {
				if (row == null || row.length == 0) {
					continue;
				}
				if ((row.length & 1) != 0) {
					directViolations.add(new ArbitrageViolation(
							ViolationCode.NON_POSITIVE_CONSUME_COST,
							"Consume#" + consume.ID,
							List.of(),
							0.0,
							"Consume.cost 出现奇数残缺列长度=" + row.length));
					continue;
				}
				for (int j = 0; j < row.length; j += 2) {
					if (row[j + 1] <= 0) {
						directViolations.add(new ArbitrageViolation(
								ViolationCode.NON_POSITIVE_CONSUME_COST,
								"Consume#" + consume.ID,
								List.of(),
								0.0,
								"Consume.cost 配置了非正消耗数量 itemId=" + row[j] + ", count=" + row[j + 1]));
					}
				}
			}
		}

		Collection<ItemConfig> items = ItemManager.instance().list();
		for (ItemConfig item : items) {
			if (item == null) {
				continue;
			}
			if (item.Decompose != null && item.Decompose.length > 0) {
				if ((item.Decompose.length & 1) != 0) {
					directViolations.add(new ArbitrageViolation(
							ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
							"ItemDecompose#" + item.ID,
							List.of(),
							0.0,
							"Item.Decompose 出现奇数残缺列长度=" + item.Decompose.length));
				} else {
					Map<Integer, Long> decomposeTotals = new LinkedHashMap<>();
					for (int j = 0; j < item.Decompose.length; j += 2) {
						int outId = item.Decompose[j];
						int outQty = item.Decompose[j + 1];
						if (outQty <= 0) {
							directViolations.add(new ArbitrageViolation(
									ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
									"ItemDecompose#" + item.ID,
									List.of(),
									0.0,
									"Item.Decompose 配置了非正分解产出 outId=" + outId + ", qty=" + outQty));
						} else {
							decomposeTotals.merge(outId, (long) outQty, Long::sum);
						}
					}
					for (Map.Entry<Integer, Long> entry : decomposeTotals.entrySet()) {
						itemEdges.add(new ConversionEdge(
								"ItemDecompose#" + item.ID + "->" + entry.getKey(),
								EdgeKind.ITEM_DECOMPOSE,
								item.ID,
								1L,
								entry.getKey(),
								entry.getValue(),
								true));
					}
				}
			}
			if (item.ItemType == 4 && item.Para1 != null) {
				for (int[] choice : item.Para1) {
					if (choice == null || choice.length == 0) {
						continue;
					}
					if ((choice.length & 1) != 0) {
						directViolations.add(new ArbitrageViolation(
								ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
								"ItemSelectChest#" + item.ID,
								List.of(),
								0.0,
								"任选宝箱 Para1 出现奇数残缺列长度=" + choice.length));
						continue;
					}
					for (int j = 0; j < choice.length; j += 2) {
						int choiceId = choice[j];
						int choiceQty = choice[j + 1];
						if (choiceQty <= 0) {
							directViolations.add(new ArbitrageViolation(
									ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
									"ItemSelectChest#" + item.ID,
									List.of(),
									0.0,
									"任选宝箱 Para1 配置了非正数量 choiceId=" + choiceId + ", qty=" + choiceQty));
						} else {
							itemEdges.add(new ConversionEdge(
									"ItemSelectChest#" + item.ID + "->" + choiceId,
									EdgeKind.ITEM_SELECT_CHEST,
									item.ID,
									1L,
									choiceId,
									choiceQty,
									true));
						}
					}
				}
			}
			if (item.ItemType == 8 && item.Para != null && item.Para.length >= 1 && item.Para[0] > 0) {
				RandomGivenConfig rg = RandomGivenManager.instance().getNullable(item.Para[0]);
				if (rg != null && rg.MustGiven != null) {
					Map<Integer, Long> mustTotals = new LinkedHashMap<>();
					for (int[] row : rg.MustGiven) {
						if (row == null || row.length == 0) {
							continue;
						}
						if ((row.length & 1) != 0) {
							directViolations.add(new ArbitrageViolation(
									ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
									"ItemMustDrop#" + item.ID,
									List.of(),
									0.0,
									"RandomGiven#" + rg.ID + ".MustGiven 出现奇数残缺列长度=" + row.length));
							continue;
						}
						for (int j = 0; j < row.length; j += 2) {
							if (row[j + 1] <= 0) {
								directViolations.add(new ArbitrageViolation(
										ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
										"ItemMustDrop#" + item.ID,
										List.of(),
										0.0,
										"RandomGiven#" + rg.ID + ".MustGiven 配置了非正保底产出 itemId=" + row[j] + ", qty=" + row[j + 1]));
							} else {
								mustTotals.merge(row[j], (long) row[j + 1], Long::sum);
							}
						}
					}
					for (Map.Entry<Integer, Long> entry : mustTotals.entrySet()) {
						itemEdges.add(new ConversionEdge(
								"ItemMustDrop#" + item.ID + "->" + entry.getKey(),
								EdgeKind.ITEM_MUST_DROP,
								item.ID,
								1L,
								entry.getKey(),
								entry.getValue(),
								true));
					}
				}
			}
		}

		Map<Integer, Integer> inheritedShopRefreshByItemId = buildInheritedShopRefreshMap();
		Collection<ShopItemConfig> shopItems = ShopItemManager.instance().list();
		List<ShopRuleInput> shopInputs = new ArrayList<>(shopItems.size() + 32);
		for (ShopItemConfig shop : shopItems) {
			if (shop == null) {
				continue;
			}
			List<int[]> rewardPairs = new ArrayList<>();
			if (shop.Item != null) {
				for (int[] row : shop.Item) {
					if (row == null || row.length == 0) {
						continue;
					}
					if ((row.length & 1) != 0) {
						directViolations.add(new ArbitrageViolation(
								ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
								"ShopItem#" + shop.ID,
								List.of(),
								0.0,
								"ShopItem.Item 出现奇数残缺列长度=" + row.length));
						continue;
					}
					for (int j = 0; j < row.length; j += 2) {
						rewardPairs.add(new int[] { row[j], row[j + 1] });
					}
				}
			}
			int[] pp = shop.PurchaseParameter;
			boolean isCurrency = pp != null && pp.length >= 1 && pp[0] == 1;
			boolean isFreeEmpty = pp == null || pp.length == 0 || (pp.length == 1 && pp[0] == 0);
			int currencyId = (isCurrency && pp.length >= 2) ? pp[1] : 0;
			long price = (isCurrency && pp.length >= 3) ? pp[2] : 0L;
			boolean unconditional = (shop.BuyCondition == 0 && shop.UnlockCondition == 0);
			int effectiveResetType = shop.ResetType > 0
					? shop.ResetType
					: inheritedShopRefreshByItemId.getOrDefault(shop.ID, 0);
			shopInputs.add(new ShopRuleInput(
					"ShopItem#" + shop.ID,
					isCurrency,
					isFreeEmpty,
					currencyId,
					price,
					shop.ShopItemQuota,
					effectiveResetType,
					unconditional,
					rewardPairs));
		}
		appendGuildDonateAndBargainRules(shopInputs, directViolations);

		ScanReport ruleReport = analyzeShopAndItemGraph(shopInputs, itemEdges, exemptFiniteWelfareShopIds);
		List<ArbitrageViolation> merged = new ArrayList<>(directViolations.size() + ruleReport.violations().size());
		merged.addAll(directViolations);
		merged.addAll(ruleReport.violations());
		return new ScanReport(
				shopItems.size(),
				items.size(),
				consumes.size(),
				ruleReport.repeatableGraphEdges(),
				Collections.unmodifiableList(merged));
	}

	/**
	 * 对给定的商品规则集合与道具兑换边集合执行跨表经济套利与多跳正收益环分析。
	 *
	 * @param shopRules 商店兑换规则集合
	 * @param itemConversionEdges 道具分解/开箱有向边集合
	 * @return 扫描报告
	 */
	public static ScanReport analyzeShopAndItemGraph(
			Collection<ShopRuleInput> shopRules,
			Collection<ConversionEdge> itemConversionEdges) {
		return analyzeShopAndItemGraph(shopRules, itemConversionEdges, Set.of());
	}

	/**
	 * 对给定的商品规则集合与道具兑换边集合执行跨表经济套利分析（支持显式声明终身限购一次性福利豁免清单）。
	 *
	 * @param shopRules 商店兑换规则集合
	 * @param itemConversionEdges 道具分解/开箱有向边集合
	 * @param exemptFiniteWelfareShopIds 仅对终身不重置（{@code quota > 0 && resetType == 0}）福利商品生效的豁免 sourceId 集合
	 * @return 扫描报告
	 */
	public static ScanReport analyzeShopAndItemGraph(
			Collection<ShopRuleInput> shopRules,
			Collection<ConversionEdge> itemConversionEdges,
			Set<String> exemptFiniteWelfareShopIds) {
		Objects.requireNonNull(shopRules, "shopRules must not be null");
		Objects.requireNonNull(itemConversionEdges, "itemConversionEdges must not be null");
		Set<String> safeExemptIds = exemptFiniteWelfareShopIds != null ? exemptFiniteWelfareShopIds : Set.of();

		List<ArbitrageViolation> violations = new ArrayList<>();
		List<ConversionEdge> repeatableEdges = new ArrayList<>();
		Map<Integer, List<ConversionEdge>> outgoingItemEdges = new HashMap<>();
		Map<Integer, List<ConversionEdge>> repeatableOutgoingItemEdges = new HashMap<>();

		for (ConversionEdge edge : itemConversionEdges) {
			if (edge == null) {
				continue;
			}
			if (edge.inputCount() <= 0L || edge.outputCount() <= 0L) {
				violations.add(new ArbitrageViolation(
						ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
						edge.edgeId(),
						List.of(),
						0.0,
						"兑换边包含非正输入或输出数量 edge=" + edge));
				continue;
			}
			outgoingItemEdges.computeIfAbsent(edge.fromResourceId(), k -> new ArrayList<>()).add(edge);
			if (edge.unlimitedRepeatable()) {
				repeatableOutgoingItemEdges.computeIfAbsent(edge.fromResourceId(), k -> new ArrayList<>()).add(edge);
				repeatableEdges.add(edge);
			}
		}

		for (ShopRuleInput shop : shopRules) {
			if (shop == null) {
				continue;
			}
			Map<Integer, Long> aggregatedRewards = new LinkedHashMap<>();
			for (int[] pair : shop.rewards()) {
				if (pair == null || pair.length < 2) {
					continue;
				}
				if (pair[1] <= 0) {
					violations.add(new ArbitrageViolation(
							ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
							shop.sourceId(),
							List.of(),
							0.0,
							"商品奖励配置了非正数量 itemId=" + pair[0] + ", count=" + pair[1]));
					continue;
				}
				aggregatedRewards.merge(pair[0], (long) pair[1], Long::sum);
			}

			boolean unlimited = shop.quota() <= 0;
			boolean repeatable = shop.isRepeatableAcrossTime();
			if (shop.freeUnconditionalPurchase() && unlimited && shop.unconditional() && !aggregatedRewards.isEmpty()) {
				violations.add(new ArbitrageViolation(
						ViolationCode.UNLIMITED_FREE_SHOP_ITEM,
						shop.sourceId(),
						List.of(),
						Double.POSITIVE_INFINITY,
						"无条件且不限购商品配置为免费，可被无限刷取 rewards=" + aggregatedRewards));
				continue;
			}

			if (!shop.currencyPurchase()) {
				continue;
			}
			if (shop.currencyId() <= 0 || shop.currencyPrice() <= 0L) {
				violations.add(new ArbitrageViolation(
						ViolationCode.NON_POSITIVE_CURRENCY_PRICE,
						shop.sourceId(),
						List.of(),
						Double.POSITIVE_INFINITY,
						"货币商品配置了非法货币或非正价格 currencyId=" + shop.currencyId() + ", price=" + shop.currencyPrice()));
				continue;
			}

			int currencyId = shop.currencyId();
			long price = shop.currencyPrice();
			boolean exemptedFiniteWelfare = !repeatable && safeExemptIds.contains(shop.sourceId());

			// 对所有未纳入终身一次性福利白名单的货币商品（无论是否带 BuyCondition/UnlockCondition 解锁条件）均严格核验同币直出增值与买后分解套利
			if (!exemptedFiniteWelfare) {
				long directSameCurrency = aggregatedRewards.getOrDefault(currencyId, 0L);
				if (directSameCurrency > price) {
					double mult = (double) directSameCurrency / (double) price;
					violations.add(new ArbitrageViolation(
							ViolationCode.DIRECT_CURRENCY_AMPLIFICATION,
							shop.sourceId(),
							List.of(currencyId, currencyId),
							mult,
							"花费 " + price + " 单位货币 " + currencyId + " 直接买出 " + directSameCurrency + " 单位同种货币"));
				}

				double recoveredCurrency = 0.0;
				for (Map.Entry<Integer, Long> entry : aggregatedRewards.entrySet()) {
					int rewardId = entry.getKey();
					long rewardQty = entry.getValue();
					if (rewardId == currencyId) {
						recoveredCurrency += rewardQty;
					} else {
						recoveredCurrency += rewardQty * bestDeterministicYieldToTarget(rewardId, currencyId, outgoingItemEdges, 6);
					}
				}
				if (recoveredCurrency > price + PROFIT_EPSILON && directSameCurrency <= price) {
					double mult = recoveredCurrency / (double) price;
					violations.add(new ArbitrageViolation(
							ViolationCode.BUY_DECOMPOSE_ARBITRAGE_LOOP,
							shop.sourceId(),
							List.of(currencyId, currencyId),
							mult,
							"花费 " + price + " 单位货币 " + currencyId + " 购买商品组合并分解/开箱后可净回收 " + recoveredCurrency + " 单位同种货币"));
				}
			}

			if (repeatable) {
				for (Map.Entry<Integer, Long> entry : aggregatedRewards.entrySet()) {
					repeatableEdges.add(new ConversionEdge(
							shop.sourceId() + "->" + entry.getKey(),
							EdgeKind.SHOP_BUY,
							currencyId,
							price,
							entry.getKey(),
							entry.getValue(),
							true));
				}
				// 多产出礼包/单件确定性分裂礼盒跨店组合套利超边：聚合各产出项经确定性分解/开箱可共同兑换出的任意目标资源，防单件多输出或多件分摊掩盖跨店正收益环
				// 当商店仅单产出项时，仅在存在真正多路分裂汇合（combinedYield 严格大于任意单链路径乘积收率）时才添加超边，避免为单链路径构造冗余捷径改变原环跳数
				if (!aggregatedRewards.isEmpty()) {
					Set<Integer> reachableTargets = collectReachableTargets(aggregatedRewards.keySet(), repeatableOutgoingItemEdges, 6);
					for (Integer targetId : reachableTargets) {
						if (targetId == null || targetId == currencyId) {
							continue;
						}
						double combinedYield = 0.0;
						double singlePathMaxYield = 0.0;
						for (Map.Entry<Integer, Long> entry : aggregatedRewards.entrySet()) {
							int rId = entry.getKey();
							long rQty = entry.getValue();
							if (rId == targetId) {
								combinedYield += rQty;
								singlePathMaxYield = Math.max(singlePathMaxYield, rQty);
							} else {
								combinedYield += rQty * bestDeterministicYieldToTarget(rId, targetId, repeatableOutgoingItemEdges, 6);
								if (aggregatedRewards.size() == 1) {
									singlePathMaxYield = Math.max(singlePathMaxYield,
											rQty * bestSinglePathYieldToTarget(rId, targetId, repeatableOutgoingItemEdges, 6));
								}
							}
						}
						boolean addsStrictSplitValue = (aggregatedRewards.size() > 1)
								|| (combinedYield > singlePathMaxYield + PROFIT_EPSILON);
						if (addsStrictSplitValue && combinedYield > PROFIT_EPSILON) {
							double exactRate = combinedYield / (double) price;
							repeatableEdges.add(new ConversionEdge(
									shop.sourceId() + "#bundle->" + targetId,
									EdgeKind.SHOP_BUY,
									currencyId,
									price,
									targetId,
									Math.max(1L, Math.round(combinedYield)),
									true,
									exactRate));
						}
					}
				}
			}
		}

		violations.addAll(detectMultiHopPositiveCycles(repeatableEdges));
		return new ScanReport(
				shopRules.size(),
				itemConversionEdges.size(),
				0,
				repeatableEdges.size(),
				Collections.unmodifiableList(violations));
	}

	/**
	 * 计算 1 单位 {@code currentId} 在最多 {@code maxDepth} 步确定性道具处理内可转化为 {@code targetCurrencyId} 的最大确定性收率。
	 * <p>
	 * 同一道具上的分解（{@link EdgeKind#ITEM_DECOMPOSE}）、开启任选箱（{@link EdgeKind#ITEM_SELECT_CHEST}）与开启掉落包保底（{@link EdgeKind#ITEM_MUST_DROP}）
	 * 属于消耗同一物品实体的互斥动作，严格按动作类别分别聚合后取 {@code max}，杜绝分解与必掉被双重累加虚高。
	 * </p>
	 */
	private static double bestDeterministicYieldToTarget(
			int currentId,
			int targetCurrencyId,
			Map<Integer, List<ConversionEdge>> outgoingItemEdges,
			int remainingDepth) {
		if (currentId == targetCurrencyId) {
			return 1.0;
		}
		if (remainingDepth <= 0) {
			return 0.0;
		}
		List<ConversionEdge> edges = outgoingItemEdges.get(currentId);
		if (edges == null || edges.isEmpty()) {
			return 0.0;
		}
		double decomposeSum = 0.0;
		double mustDropSum = 0.0;
		double bestSelectChoice = 0.0;
		double bestOther = 0.0;
		for (ConversionEdge edge : edges) {
			double subYield = edge.unitRate()
					* bestDeterministicYieldToTarget(edge.toResourceId(), targetCurrencyId, outgoingItemEdges, remainingDepth - 1);
			EdgeKind kind = edge.kind();
			if (kind == EdgeKind.ITEM_DECOMPOSE) {
				decomposeSum += subYield;
			} else if (kind == EdgeKind.ITEM_MUST_DROP) {
				mustDropSum += subYield;
			} else if (kind == EdgeKind.ITEM_SELECT_CHEST) {
				if (subYield > bestSelectChoice) {
					bestSelectChoice = subYield;
				}
			} else if (subYield > bestOther) {
				bestOther = subYield;
			}
		}
		return Math.max(Math.max(decomposeSum, mustDropSum), Math.max(bestSelectChoice, bestOther));
	}

	/**
	 * 计算沿单一路径（不做多输出分支求和）从 {@code currentId} 到 {@code targetCurrencyId} 的最大乘积收率，
	 * 用于判定单产出商店是否存在真正的多路分裂汇合。
	 */
	private static double bestSinglePathYieldToTarget(
			int currentId,
			int targetCurrencyId,
			Map<Integer, List<ConversionEdge>> outgoingItemEdges,
			int remainingDepth) {
		if (currentId == targetCurrencyId) {
			return 1.0;
		}
		if (remainingDepth <= 0) {
			return 0.0;
		}
		List<ConversionEdge> edges = outgoingItemEdges.get(currentId);
		if (edges == null || edges.isEmpty()) {
			return 0.0;
		}
		double best = 0.0;
		for (ConversionEdge edge : edges) {
			double cand = edge.unitRate()
					* bestSinglePathYieldToTarget(edge.toResourceId(), targetCurrencyId, outgoingItemEdges, remainingDepth - 1);
			if (cand > best) {
				best = cand;
			}
		}
		return best;
	}

	/**
	 * 基于对数权重 {@code weight = -ln(rate)} 的 Bellman-Ford 负权环检测，检出跨表多跳正收益乘法套利闭环（克隆局部前驱链防多环并存时原地覆写破坏路径）。
	 */
	private static List<ArbitrageViolation> detectMultiHopPositiveCycles(List<ConversionEdge> repeatableEdges) {
		if (repeatableEdges.isEmpty()) {
			return List.of();
		}
		Set<Integer> nodeSet = new LinkedHashSet<>();
		List<ConversionEdge> validEdges = new ArrayList<>(repeatableEdges.size());
		for (ConversionEdge e : repeatableEdges) {
			if (e.unlimitedRepeatable() && e.inputCount() > 0L && e.outputCount() > 0L && e.unitRate() > 0.0) {
				nodeSet.add(e.fromResourceId());
				nodeSet.add(e.toResourceId());
				validEdges.add(e);
			}
		}
		int n = nodeSet.size();
		if (n == 0 || validEdges.isEmpty()) {
			return List.of();
		}

		List<Integer> nodes = new ArrayList<>(nodeSet);
		Map<Integer, Integer> nodeToIdx = new HashMap<>(n * 2);
		for (int i = 0; i < n; i++) {
			nodeToIdx.put(nodes.get(i), i);
		}

		double[] dist = new double[n];
		int[] predNode = new int[n];
		ConversionEdge[] predEdge = new ConversionEdge[n];
		java.util.Arrays.fill(predNode, -1);

		double[] edgeWeights = new double[validEdges.size()];
		int[] uIdxArr = new int[validEdges.size()];
		int[] vIdxArr = new int[validEdges.size()];
		for (int i = 0; i < validEdges.size(); i++) {
			ConversionEdge e = validEdges.get(i);
			uIdxArr[i] = nodeToIdx.get(e.fromResourceId());
			vIdxArr[i] = nodeToIdx.get(e.toResourceId());
			edgeWeights[i] = -Math.log(e.unitRate());
		}

		for (int iter = 0; iter < n - 1; iter++) {
			boolean updated = false;
			for (int i = 0; i < validEdges.size(); i++) {
				int u = uIdxArr[i];
				int v = vIdxArr[i];
				double cand = dist[u] + edgeWeights[i];
				if (cand < dist[v] - PROFIT_EPSILON) {
					dist[v] = cand;
					predNode[v] = u;
					predEdge[v] = validEdges.get(i);
					updated = true;
				}
			}
			if (!updated) {
				return List.of();
			}
		}

		List<ArbitrageViolation> found = new ArrayList<>();
		Set<String> seenCanonicalCycles = new LinkedHashSet<>();

		for (int i = 0; i < validEdges.size(); i++) {
			int u = uIdxArr[i];
			int v = vIdxArr[i];
			if (dist[u] + edgeWeights[i] < dist[v] - PROFIT_EPSILON) {
				int[] localPredNode = predNode.clone();
				ConversionEdge[] localPredEdge = predEdge.clone();
				localPredNode[v] = u;
				localPredEdge[v] = validEdges.get(i);

				int cursor = v;
				for (int step = 0; step < n; step++) {
					cursor = localPredNode[cursor];
					if (cursor < 0) {
						break;
					}
				}
				if (cursor < 0) {
					continue;
				}

				List<Integer> reversedNodes = new ArrayList<>();
				List<ConversionEdge> reversedEdges = new ArrayList<>();
				int walk = cursor;
				do {
					reversedNodes.add(nodes.get(walk));
					ConversionEdge pe = localPredEdge[walk];
					if (pe == null) {
						break;
					}
					reversedEdges.add(pe);
					walk = localPredNode[walk];
				} while (walk >= 0 && walk != cursor && reversedNodes.size() <= n + 1);

				if (walk != cursor || reversedEdges.isEmpty()) {
					continue;
				}
				Collections.reverse(reversedNodes);
				Collections.reverse(reversedEdges);

				double multiplier = 1.0;
				List<String> edgeTrace = new ArrayList<>(reversedEdges.size());
				for (ConversionEdge ce : reversedEdges) {
					multiplier *= ce.unitRate();
					edgeTrace.add(ce.edgeId());
				}
				if (multiplier <= 1.0 + PROFIT_EPSILON) {
					continue;
				}

				String canonicalKey = canonicalCycleKey(reversedNodes);
				if (!seenCanonicalCycles.add(canonicalKey)) {
					continue;
				}

				List<Integer> closedPath = new ArrayList<>(reversedNodes.size() + 1);
				closedPath.addAll(reversedNodes);
				closedPath.add(reversedNodes.get(0));

				found.add(new ArbitrageViolation(
						ViolationCode.MULTI_HOP_ARBITRAGE_CYCLE,
						String.join(" -> ", edgeTrace),
						Collections.unmodifiableList(closedPath),
						multiplier,
						"检出跨表无限正收益套利闭环 path=" + closedPath
								+ ", 单轮倍率=" + String.format(Locale.ROOT, "%.4f", multiplier)
								+ ", edges=" + edgeTrace));
			}
		}
		return found;
	}

	private static Map<Integer, Integer> buildInheritedShopRefreshMap() {
		Map<Integer, Integer> shopRefreshByShopId = new HashMap<>();
		Collection<ShopConfig> shops = ShopManager.instance().list();
		if (shops != null) {
			for (ShopConfig sc : shops) {
				if (sc != null && sc.Refresh >= 1 && sc.Refresh <= 3) {
					shopRefreshByShopId.put(sc.ID, sc.Refresh);
				}
			}
		}
		Map<Integer, Integer> byItemId = new HashMap<>();
		if (shops != null) {
			for (ShopConfig sc : shops) {
				if (sc == null || sc.Refresh < 1 || sc.Refresh > 3) {
					continue;
				}
				if (sc.ItemRefreshType == 2 && sc.ItemRefreshParam != null) {
					for (int i = 0; i + 1 < sc.ItemRefreshParam.length; i += 2) {
						List<HeishiConfig> heishiList = HeishiManager.instance().getShopIDTypeList(sc.ID, sc.ItemRefreshParam[i]);
						if (heishiList != null) {
							for (HeishiConfig hc : heishiList) {
								if (hc != null && hc.Item > 0) {
									byItemId.putIfAbsent(hc.Item, sc.Refresh);
								}
							}
						}
					}
				}
			}
		}
		Collection<List<FixItemStoreConfig>> fixBuckets = FixItemStoreManager.instance().list();
		if (fixBuckets != null) {
			for (List<FixItemStoreConfig> bucket : fixBuckets) {
				if (bucket == null) {
					continue;
				}
				for (FixItemStoreConfig fc : bucket) {
					if (fc != null && fc.Item > 0) {
						Integer refresh = shopRefreshByShopId.get(fc.ShopID);
						if (refresh != null) {
							byItemId.putIfAbsent(fc.Item, refresh);
						}
					}
				}
			}
		}
		Collection<ResidentPackConfig> packList = ResidentPackManager.instance().list();
		if (packList != null) {
			for (ResidentPackConfig pc : packList) {
				if (pc != null && pc.ShopItemId > 0) {
					Integer refresh = shopRefreshByShopId.get(pc.ShopID);
					if (refresh != null) {
						byItemId.putIfAbsent(pc.ShopItemId, refresh);
					}
				}
			}
		}
		return byItemId;
	}

	private static void appendGuildDonateAndBargainRules(
			List<ShopRuleInput> shopInputs,
			List<ArbitrageViolation> directViolations) {
		Collection<GuildDonateConfig> donates = GuildDonateManager.instance().list();
		if (donates != null) {
			for (GuildDonateConfig gd : donates) {
				if (gd == null) {
					continue;
				}
				List<int[]> rewards = new ArrayList<>();
				if (gd.Reward != null) {
					for (int[] row : gd.Reward) {
						if (row == null || row.length == 0) {
							continue;
						}
						if ((row.length & 1) != 0) {
							directViolations.add(new ArbitrageViolation(
									ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
									"GuildDonate#" + gd.ID, List.of(), 0.0,
									"GuildDonate.Reward 出现奇数残缺列长度=" + row.length));
							continue;
						}
						for (int j = 0; j < row.length; j += 2) {
							rewards.add(new int[] { row[j], row[j + 1] });
						}
					}
				}
				int[] p = gd.Price;
				boolean isCurrency = p != null && p.length >= 1 && p[0] == 1;
				boolean isFreeEmpty = p == null || p.length == 0 || (p.length == 1 && p[0] == 0);
				int currencyId = (isCurrency && p.length >= 2) ? p[1] : 0;
				long price = (isCurrency && p.length >= 3) ? p[2] : 0L;
				shopInputs.add(new ShopRuleInput(
						"GuildDonate#" + gd.ID,
						isCurrency,
						isFreeEmpty,
						currencyId,
						price,
						Math.max(0, gd.DayCount),
						1,
						false,
						rewards));
			}
		}
		Collection<GuildBargainConfig> bargains = GuildBargainManager.instance().list();
		if (bargains != null) {
			for (GuildBargainConfig gb : bargains) {
				if (gb == null) {
					continue;
				}
				List<int[]> rewards = new ArrayList<>();
				if (gb.Item != null) {
					for (int[] row : gb.Item) {
						if (row == null || row.length == 0) {
							continue;
						}
						if ((row.length & 1) != 0) {
							directViolations.add(new ArbitrageViolation(
									ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
									"GuildBargain#" + gb.ID, List.of(), 0.0,
									"GuildBargain.Item 出现奇数残缺列长度=" + row.length));
							continue;
						}
						for (int j = 0; j < row.length; j += 2) {
							rewards.add(new int[] { row[j], row[j + 1] });
						}
					}
				}
				if (gb.BargainReward != null && gb.BargainReward.length > 0) {
					if ((gb.BargainReward.length & 1) != 0) {
						directViolations.add(new ArbitrageViolation(
								ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
								"GuildBargain#" + gb.ID, List.of(), 0.0,
								"GuildBargain.BargainReward 出现奇数残缺列长度=" + gb.BargainReward.length));
					} else {
						for (int j = 0; j < gb.BargainReward.length; j += 2) {
							if (gb.BargainReward[j + 1] <= 0) {
								directViolations.add(new ArbitrageViolation(
										ViolationCode.NON_POSITIVE_REWARD_QUANTITY,
										"GuildBargain#" + gb.ID, List.of(), 0.0,
										"GuildBargain.BargainReward 奖励数量 <= 0: id=" + gb.BargainReward[j] + ", count=" + gb.BargainReward[j + 1]));
							}
						}
					}
				}
				if ((gb.PriceLow != null && gb.PriceLow.length == 1) || (gb.Price != null && gb.Price.length == 1)) {
					directViolations.add(new ArbitrageViolation(
							ViolationCode.NON_POSITIVE_CURRENCY_PRICE,
							"GuildBargain#" + gb.ID, List.of(), 0.0,
							"GuildBargain 价格数组残缺(length=1)"));
				}
				int[] low = gb.PriceLow != null && gb.PriceLow.length >= 2 ? gb.PriceLow : gb.Price;
				if (low != null && low.length >= 2) {
					shopInputs.add(new ShopRuleInput(
							"GuildBargain#" + gb.ID,
							true,
							false,
							low[0],
							low[1],
							1,
							1,
							false,
							rewards));
				} else if (!rewards.isEmpty()) {
					directViolations.add(new ArbitrageViolation(
							ViolationCode.NON_POSITIVE_CURRENCY_PRICE,
							"GuildBargain#" + gb.ID, List.of(), 0.0,
							"GuildBargain 存在产出奖励但缺失有效 PriceLow/Price 配置"));
				}
			}
		}
	}

	private static Set<Integer> collectReachableTargets(
			Set<Integer> seeds,
			Map<Integer, List<ConversionEdge>> outgoingItemEdges,
			int maxDepth) {
		Set<Integer> visited = new LinkedHashSet<>();
		List<Integer> frontier = new ArrayList<>(seeds);
		for (int depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
			List<Integer> next = new ArrayList<>();
			for (Integer id : frontier) {
				List<ConversionEdge> edges = outgoingItemEdges.get(id);
				if (edges == null) {
					continue;
				}
				for (ConversionEdge e : edges) {
					if (visited.add(e.toResourceId())) {
						next.add(e.toResourceId());
					}
				}
			}
			frontier = next;
		}
		return visited;
	}

	private static String canonicalCycleKey(List<Integer> cycleNodes) {
		int m = cycleNodes.size();
		int minPos = 0;
		for (int i = 1; i < m; i++) {
			if (cycleNodes.get(i) < cycleNodes.get(minPos)) {
				minPos = i;
			}
		}
		StringBuilder sb = new StringBuilder(m * 8);
		for (int i = 0; i < m; i++) {
			if (i > 0) {
				sb.append("->");
			}
			sb.append(cycleNodes.get((minPos + i) % m));
		}
		return sb.toString();
	}
}