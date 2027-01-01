package cn.game.games.core.guard.host;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import com.google.protobuf.Message;

import cn.game.games.net.game.helper.ItemHelper;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.protobuf.BaseMsg.GoodsInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerExpLevelPush_01100050;
import cn.game.protocol.protobuf.RewardMsg.GoodsUpdatePush_55003501;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardPush_55000501;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;

/**
 * 宿主货币与道具背包客户端视图提取与增量折叠助手。
 * <p>
 * 供各业务模块接入 {@code ClientViewEquivalenceOracle} 时复用，消除重复编写
 * {@code PlayerAllInfo -> (assets, items)} 提取及 {@code GoodsUpdatePush_55003501} /
 * {@code RewardPush_55000501} / {@code PlayerExpLevelPush_01100050} / {@code Response.reward}
 * 增量折叠的样板代码。
 */
public final class HostInventoryViewHelper {

	private HostInventoryViewHelper() {
	}

	/**
	 * 规范化货币与道具背包快照（按 ID 升序存放，0 数量道具自动清除，与 {@code ItemModule} 存储语义严格对齐）。
	 *
	 * @param assets 货币余额表（assetId -> count）
	 * @param items  道具背包表（itemId -> count，仅含 count > 0 条目）
	 */
	public record InventoryClientView(
			Map<Integer, Long> assets,
			Map<Integer, Long> items) {

		public InventoryClientView {
			assets = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(assets, "assets 不允许为 null")));
			TreeMap<Integer, Long> cleanItems = new TreeMap<>();
			for (Map.Entry<Integer, Long> entry : Objects.requireNonNull(items, "items 不允许为 null").entrySet()) {
				if (entry.getValue() != null && entry.getValue() > 0L) {
					cleanItems.put(entry.getKey(), entry.getValue());
				}
			}
			items = Collections.unmodifiableMap(cleanItems);
		}

		/**
		 * 查询指定货币余额（缺失按 0 计）。
		 *
		 * @param assetId 资产配置 ID
		 * @return 余额
		 */
		public long assetCount(int assetId) {
			return assets.getOrDefault(assetId, 0L);
		}

		/**
		 * 查询指定道具数量（缺失按 0 计）。
		 *
		 * @param itemId 道具配置 ID
		 * @return 数量
		 */
		public long itemCount(int itemId) {
			return items.getOrDefault(itemId, 0L);
		}
	}

	/**
	 * 从权威全量包 {@link PlayerAllInfo} 提取规范化货币与道具视图。
	 *
	 * @param allInfo 权威全量登录包
	 * @return 货币与道具视图
	 */
	public static InventoryClientView extractFromAllInfo(PlayerAllInfo allInfo) {
		Objects.requireNonNull(allInfo, "allInfo 不允许为 null");
		TreeMap<Integer, Long> assets = new TreeMap<>(allInfo.getAssetsMap());
		TreeMap<Integer, Long> items = new TreeMap<>();
		for (ItemInfo info : allInfo.getItemsList()) {
			if (info.getCount() > 0) {
				items.merge(info.getId(), (long) info.getCount(), Long::sum);
			}
		}
		return new InventoryClientView(assets, items);
	}

	/**
	 * 将单次协议分发产出的全量增量包（推送 + 回包显式奖励列表）折叠至当前视图，得到最新 View A。
	 * <p>
	 * 折叠顺序遵循真实客户端处理语义：
	 * 先应用 {@code GoodsUpdatePush_55003501}（绝对值覆盖）、{@code RewardPush_55000501}（增量累加）
	 * 与 {@code PlayerExpLevelPush_01100050}（经验绝对值覆盖），再应用回包附带的未推送 {@code responseRewards}。
	 *
	 * @param current         折叠前视图
	 * @param dispatchResult  协议分发结果
	 * @param responseRewards 回包正文携带的奖励列表（可为空）
	 * @return 折叠后的新视图
	 */
	public static InventoryClientView foldDispatchResult(
			InventoryClientView current,
			ProtocolDispatchResult dispatchResult,
			Collection<RewardInfo> responseRewards) {
		Objects.requireNonNull(current, "current 不允许为 null");
		Objects.requireNonNull(dispatchResult, "dispatchResult 不允许为 null");

		TreeMap<Integer, Long> assets = new TreeMap<>(current.assets());
		TreeMap<Integer, Long> items = new TreeMap<>(current.items());
		java.util.Set<Integer> absoluteExpIdsPushed = new java.util.HashSet<>();

		// 协议处理中发出的推送按到达顺序逐条折叠（先登记经验绝对值覆盖 ID，避免后续 RewardInfo 重复累加 Asset.Type==2 经验值）
		for (Message push : dispatchResult.pushes()) {
			if (push instanceof PlayerExpLevelPush_01100050 expPush && expPush.hasExpLevel()) {
				absoluteExpIdsPushed.add(expPush.getExpLevel().getId());
			}
		}
		for (Message push : dispatchResult.pushes()) {
			if (push instanceof GoodsUpdatePush_55003501 goodsPush) {
				applyGoodsUpdatePush(assets, items, goodsPush);
			} else if (push instanceof RewardPush_55000501 rewardPush) {
				applyRewardInfosExcluding(assets, items, rewardPush.getRewardsList(), absoluteExpIdsPushed);
			} else if (push instanceof PlayerExpLevelPush_01100050 expPush && expPush.hasExpLevel()) {
				assets.put(expPush.getExpLevel().getId(), (long) expPush.getExpLevel().getExp());
			}
		}

		// 仅在业务成功回包时折叠回包附带的直接奖励，避免对错误码回包错误累加及与 PlayerExpLevelPush 重复加经验
		if (dispatchResult.errorCode() == 0 && responseRewards != null && !responseRewards.isEmpty()) {
			applyRewardInfosExcluding(assets, items, responseRewards, absoluteExpIdsPushed);
		}
		return new InventoryClientView(assets, items);
	}

	/**
	 * 将自然日跨天重置的货币清零结果同步到 View A（对应 {@code CurrencyModule#handleEvent(NewDay)}）。
	 *
	 * @param current       跨天前视图
	 * @param resetAssetIds 被日切重置归零的资产 ID 列表
	 * @return 更新后的视图
	 */
	public static InventoryClientView applyDailyResetAssets(
			InventoryClientView current,
			List<Integer> resetAssetIds) {
		Objects.requireNonNull(current, "current 不允许为 null");
		TreeMap<Integer, Long> assets = new TreeMap<>(current.assets());
		if (resetAssetIds != null) {
			for (Integer assetId : resetAssetIds) {
				if (assetId != null) {
					assets.put(assetId, 0L);
				}
			}
		}
		return new InventoryClientView(assets, current.items());
	}

	/**
	 * 将跨天等外部事件触发的货币绝对值覆写同步到 View A（支持同时覆盖归零与非零日切重置项）。
	 *
	 * @param current        更新前视图
	 * @param assetOverrides 资产绝对值覆写表（assetId -> 新余额）
	 * @return 更新后的视图
	 */
	public static InventoryClientView applyAssetOverrides(
			InventoryClientView current,
			Map<Integer, Long> assetOverrides) {
		Objects.requireNonNull(current, "current 不允许为 null");
		TreeMap<Integer, Long> assets = new TreeMap<>(current.assets());
		if (assetOverrides != null) {
			for (Map.Entry<Integer, Long> entry : assetOverrides.entrySet()) {
				if (entry.getKey() != null && entry.getValue() != null) {
					assets.put(entry.getKey(), entry.getValue());
				}
			}
		}
		return new InventoryClientView(assets, current.items());
	}

	/**
	 * 应用 {@link GoodsUpdatePush_55003501} 中的绝对数量覆盖。
	 *
	 * @param assets 目标货币表
	 * @param items  目标道具表
	 * @param push   物品绝对值同步推送
	 */
	public static void applyGoodsUpdatePush(
			Map<Integer, Long> assets,
			Map<Integer, Long> items,
			GoodsUpdatePush_55003501 push) {
		for (GoodsInfo goods : push.getUpdateList()) {
			int id = goods.getId();
			long count = goods.getCount();
			int goodsType = ItemHelper.getGoodsType(id);
			if (goodsType == GoodsTypeEnum.Resource.getId()) {
				assets.put(id, count);
			} else if (goodsType == GoodsTypeEnum.Item.getId()) {
				if (count <= 0L) {
					items.remove(id);
				} else {
					items.put(id, count);
				}
			}
		}
	}

	/**
	 * 将 {@link RewardInfo} 列表增量累加至货币表与道具表。
	 *
	 * @param assets  目标货币表
	 * @param items   目标道具表
	 * @param rewards 奖励列表
	 */
	public static void applyRewardInfos(
			Map<Integer, Long> assets,
			Map<Integer, Long> items,
			Collection<RewardInfo> rewards) {
		applyRewardInfosExcluding(assets, items, rewards, Collections.emptySet());
	}

	private static void applyRewardInfosExcluding(
			Map<Integer, Long> assets,
			Map<Integer, Long> items,
			Collection<RewardInfo> rewards,
			java.util.Set<Integer> excludedAssetIds) {
		for (RewardInfo reward : rewards) {
			if (reward.hasAsset()) {
				int id = reward.getAsset().getId();
				cn.game.protocol.generated.enume.Asset assetEnum = cn.game.protocol.generated.enume.Asset.getNullable(id);
				boolean isExpAsset = assetEnum != null && assetEnum.Type == 2;
				if (!isExpAsset && !excludedAssetIds.contains(id)) {
					long delta = reward.getAsset().getCount();
					if (delta > 0L) {
						assets.merge(id, delta, Long::sum);
					}
				}
			}
			if (reward.hasItem()) {
				int id = reward.getItem().getId();
				long delta = reward.getItem().getCount();
				if (delta > 0L) {
					items.merge(id, delta, Long::sum);
				}
			}
		}
	}
}
