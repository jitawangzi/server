package cn.game.games.net.game.module.item;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.Item;
import cn.game.games.core.GoodsModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.net.data.mapper.ItemMapper;
import cn.game.games.net.game.helper.BattleHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.currency.Currency;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.Rnd;

public class ItemModule extends AbstractItemModule<Item> {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.PLAYER_CREATE, EventTypeEnum.NewDay };

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		}
	}

//	@Override
//	public Class<?>[] defaultDbMapperClass() {
//		return new Class<?>[] { ItemMapper.class };
//	}

	/**
	 * 增加一个道具数量
	 */
	@Override
	public Object add(int itemId, int count, OpType opType) {
		if (count <= 0) {
			return null;
		}
		ItemConfig itemConfig = ItemManager.instance().get(itemId);
		if (itemConfig.ItemType == 6) {
			// 给挂机金币（使用 long 乘法防 int32 溢出变负吞奖励）
			itemId = Asset.gold.ID;
			int gold = BattleHelper.calcPatrolGoldAdd(player, itemConfig.Para[0] * 60, false);
			int totalGold = safeClampPositiveIntMultiply(count, gold);
			player.fireAndHandleEvent(EventTypeEnum.GetItem, itemId, totalGold);
			return player.getCurrencyModule().add(itemId, totalGold, opType);
		} else if (itemConfig.ItemType == 5) {
			// 给经验（使用 long 乘法防 int32 溢出变负吞奖励）
			int exp = BattleHelper.calcPatrolExpAdd(player, itemConfig.Para[0] * 60, false);
			itemId = Asset.playerExp.ID;
			int totalExp = safeClampPositiveIntMultiply(count, exp);
			return player.getCurrencyModule().add(itemId, totalExp, opType);
		} else if (itemConfig.ItemType == 7) {
			// 7类型先自动开
			List<Object> ret = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				int item = Rnd.randomInt(itemConfig.Para);
				GoodsModule<? extends Item> goodsModule = player.getGoodsModule(item);
				Object object = goodsModule.add(item, 1, opType);
				player.fireAndHandleEvent(EventTypeEnum.GetItem, item, 1);
				ret.add(object);
			}
			return ret;
		} else if (itemConfig.ItemType == 8) {
			List<Object> ret = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				for (int randomId : itemConfig.Para) {
					List<Goods> randomReward = PlayerHelper.randomReward(randomId);
					for (Goods goods : randomReward) {
						GoodsModule<? extends Item> goodsModule = player.getGoodsModule(goods.getId());
						Object object = goodsModule.add(goods.getId(), goods.getCount(), opType);
						ret.add(object);
						player.fireAndHandleEvent(EventTypeEnum.GetItem, goods.getId(), goods.getCount());
					}
				}
			}
			return ret;
		}
		return super.add(itemId, count, opType);
	}

	private static int safeClampPositiveIntMultiply(int count, int unit) {
		if (count <= 0 || unit <= 0) {
			return 0;
		}
		long product = (long) count * (long) unit;
		return product >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) product;
	}

//	@Override
//	protected void initFromDb(ListIterator<?> iterator) {
//		List<Item> list = (List<Item>) iterator.next();
//		for (Item item : list) {
//			initAddCache(item);
//		}
//	}
	@Override
	public GoodsTypeEnum getGoodsTypeEnum() {
		return GoodsTypeEnum.Item;
	}

	@Override
	public Item newInstance() {
		return new Item();
	}

	@Override
	public RewardInfo toRewardInfo(Item item) {
		if (item instanceof Currency) {
			return RewardInfo.newBuilder().setAsset(AssetInfo.newBuilder().setId(item.getConfigId()).setCount(item.getCount())).build();
		}
		return RewardInfo.newBuilder()
				.setItem(ItemInfo.newBuilder().setId(item.getConfigId()).setCount((int) item.getCount()))
				.build();
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
		for (Item item : list()) {
			builder.addItems(item.toItemInfo());
		}
	}

	@Override
	public void checkConfig(int id) {
		ItemManager.instance().get(id);
	}
	@Override
	protected void afterResetForTest() {
		if (id_items == null) {
			id_items = new java.util.HashMap<>();
		}
	}

	/**
	 * 只读自检道具背包内生业务不变量，拦截负数量、归零残留僵尸条目、int 截断溢出、键值不一致、跨玩家串号与非道具表幽灵 ID。
	 */
	@Override
	public void checkModuleInvariants() {
		if (this.id_items == null) {
			failItemInvariant("id_items 容器为 null");
		}
		ItemManager itemManager = ItemManager.instance();
		for (Map.Entry<Integer, Item> entry : this.id_items.entrySet()) {
			Integer configId = entry.getKey();
			Item item = entry.getValue();
			if (configId == null || item == null) {
				failItemInvariant("存在空键值条目 configId=" + configId + ", item=" + item);
			}
			if (item.getConfigId() != configId) {
				failItemInvariant("道具索引键与实体 configId 不一致 key=" + configId
						+ ", entityConfigId=" + item.getConfigId());
			}
			long count = item.getCount();
			if (count <= 0L) {
				failItemInvariant("道具数量必须严格大于 0（禁止负数或归零僵尸条目） configId=" + configId
						+ ", count=" + count);
			}
			if (count > Integer.MAX_VALUE) {
				failItemInvariant("道具数量超出协议 int32 上限，将导致客户端视图截断失真 configId=" + configId
						+ ", count=" + count);
			}
			if (this.playerId != 0L && item.getPlayerId() != 0L && item.getPlayerId() != this.playerId) {
				failItemInvariant("道具归属 playerId 与当前模块不一致 configId=" + configId
						+ ", owner=" + this.playerId + ", itemPlayerId=" + item.getPlayerId());
			}
			if (itemManager != null && itemManager.getNullable(configId) == null) {
				failItemInvariant("背包混入非 ItemConfig 配置表 ID configId=" + configId + ", count=" + count);
			}
		}
	}

	private void failItemInvariant(String detail) {
		throw new ArchitectureInvariantError(
				RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
				this.playerId,
				"ItemModule: " + detail);
	}
}
