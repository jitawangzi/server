package cn.game.games.net.game.module.shop;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Multimap;

import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.ShopItem;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.config.FixItemStoreConfig;
import cn.game.protocol.generated.config.FundPassConfig;
import cn.game.protocol.generated.config.FundPassRewardsConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.HeishiConfig;
import cn.game.protocol.generated.config.HunhuoConfig;
import cn.game.protocol.generated.config.RSGTreeShopConfig;
import cn.game.protocol.generated.config.RechargeStoreConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.config.ShopItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.DragonStoreManager;
import cn.game.protocol.generated.manager.FixItemStoreManager;
import cn.game.protocol.generated.manager.FundPassManager;
import cn.game.protocol.generated.manager.FundPassRewardsManager;
import cn.game.protocol.generated.manager.HeishiManager;
import cn.game.protocol.generated.manager.HunhuoManager;
import cn.game.protocol.generated.manager.RSGTreeShopManager;
import cn.game.protocol.generated.manager.RechargeStoreManager;
import cn.game.protocol.generated.manager.ResidentPackManager;
import cn.game.protocol.generated.manager.ShopItemManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.protocol.protobuf.ShopMsg.FundPassInfo;
import cn.game.protocol.protobuf.ShopMsg.ShopGroupItemInfo;
import cn.game.util.DateUtil;
import cn.game.util.IntMapWrapper;
import cn.game.util.Rnd;

public class ShopModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.PLAYER_CREATE, EventTypeEnum.LoginFinish,
			EventTypeEnum.NewDay, EventTypeEnum.NewWeek, EventTypeEnum.NewMonth, EventTypeEnum.LevelUp, EventTypeEnum.FuncOpen,
			EventTypeEnum.CostItem };

//	private Map<Long, ShopItem> itemsMap = new HashMap<Long, ShopItem>();
	/** key：shopId，value 商品 */
	private Multimap<Integer, ShopItem> shopItemsMap = ArrayListMultimap.create();
	/** 通行证里领完的奖励,key: 通行证id，购买过的 */
	private Map<Integer, List<Integer>> fundPassRewardsMap = new HashMap<Integer, List<Integer>>();

	private IntMapWrapper heishiRefreshTimesMap = new IntMapWrapper();

	/** 上次免费看广告开宝箱时间 */
	private int lastFreeOpenBoxTime;
	/** 每天免费开取次数 */
	private int freeOpenBoxCount;

//	@Override
//	public Class<?>[] defaultDbMapperClass() {
//		return new Class<?>[] { ShopItemMapper.class };
//	}

	public List<ShopItem> getShopItems(int shop) {
		return (List<ShopItem>) shopItemsMap.get(shop);
	}

	public ShopItem getShopItem(int shop, int itemId) {
		Collection<ShopItem> collection = shopItemsMap.get(shop);
		for (ShopItem shopItem : collection) {
			if (shopItem.getItemId() == itemId) {
				return shopItem;
			}
		}
		return null;
	}

	public int getLastFreeOpenBoxTime() {
		return lastFreeOpenBoxTime;
	}

	public IntMapWrapper getHeishiRefreshTimesMap() {
		return heishiRefreshTimesMap;
	}

	public void setLastFreeOpenBoxTime(int lastFreeOpenBoxTime) {
		this.lastFreeOpenBoxTime = lastFreeOpenBoxTime;
	}

	public int getFreeOpenBoxCount() {
		return freeOpenBoxCount;
	}

	public void setFreeOpenBoxCount(int freeOpenBoxCount) {
		this.freeOpenBoxCount = freeOpenBoxCount;
	}

	private void initFundPass() {
		Collection<FundPassConfig> list = FundPassManager.instance().list();
		for (FundPassConfig fundPassConfig : list) {
			// ActivityiD == 6 为 30 天活动登录通行证专属，由 FundPassSignActivity 独立管控，不混入常驻商店通行证
			if (fundPassConfig.Price.length == 0 && fundPassConfig.ActivityiD != 6) {
				if (!this.fundPassRewardsMap.containsKey(fundPassConfig.ID)) {
					this.fundPassRewardsMap.put(fundPassConfig.ID, new ArrayList<Integer>());
				}
			}
		}
	}

	public Map<Integer, List<Integer>> getFundPassRewardsMap() {
		return fundPassRewardsMap;
	}

	/** 
	 * 初始化所有的商店
	 */
	private void initShop() {
		Collection<ShopConfig> list = ShopManager.instance().list();
		for (ShopConfig shopConfig : list) {
			refreshShop(shopConfig.ID);
		}
	}

	/** 
	 * 初始化或者重新初始化商店
	 * @param shopId
	 */
	private void refreshShop(int shopId) {
		ShopConfig shopConfig = ShopManager.instance().get(shopId);
		// 优先使用通用的刷新方法
		if (shopConfig.ItemRefreshType == 1) {
			refreshFixItems(shopId);
			return ; 
		}
		// 随机刷新
		if (shopConfig.ItemRefreshType == 2) {
			refreshHeishiItems(shopId);
			return ; 
		}
		// 特殊规则自定义刷新方法
		switch (shopConfig.Type) {
		case 1: {
			break;
		}
		case 2: {
			// 刷新黑市
//			refreshHeishiItems(shopId);
			break;
		}
		case 3:
		case 4: {
			// 刷新金币、钻石商店
			shopItemsMap.removeAll(shopId);
			Collection<RechargeStoreConfig> rechargeStore = RechargeStoreManager.instance().list();
			for (RechargeStoreConfig rechargeStoreConfig : rechargeStore) {
				if (rechargeStoreConfig.Type != shopId) {
					continue;
				}
				shopItemsMap.put(rechargeStoreConfig.Type, new ShopItem(rechargeStoreConfig.Item));
			}
			break;
		}
		case 5: {
			// 体力购买商店
			refreshStaminaItems(shopId);
			break;
		}
		case 10: {
			refreshHunhuoItems(shopId);
			break;
		}
		case 11: {
			break;
		}
		case 12:
		case 13:
		case 14: {
			refreshGift(shopId);
			break;
		}
		case 15: {
			// 大道争锋商店
			refreshHunhuoItems(shopId);
			break;
		}
		case 16: {
			// 神通商店？
			break;
		}
		case 17: {
//			refreshGuildShop(shopId);
			break;
		}
		case 18: {
			// 刷新人参果树商店
//			refreshGinsengTreeItems(shopId);
			refreshGinsengTreeItems(shopId);
			break;
		}
		case 19: {
			refreshGemTowerItems(shopId);
			break;
		}
		default:
			throw new IllegalArgumentException("Unexpected  shop type: " + shopConfig.Type);
		}

	}

	/** 
	 * 按照商店的刷新类型  刷新整个商店的商品
	 * @param refreshType 日、月、周
	 */
	private void refreshShopByRefreshType(int refreshType) {
		List<ShopConfig> refreshList = ShopManager.instance().getRefreshList(refreshType);
		for (ShopConfig shopConfig : refreshList) {
			refreshShop(shopConfig.ID);
		}
	}
	/** 
	 * 不刷新整个商店，只重置商店中的商品购买次数
	 * 只对Shop的Refresh=4的商店有效
	 * @param refreshType 1天  2周  3月
	 */
	private void refreshShopItemBuyCount(int refreshType) {
		List<ShopConfig> refreshList = ShopManager.instance().getRefreshList(4);
		for (ShopConfig shopConfig : refreshList) {
			List<ShopItem> shopItems = getShopItems(shopConfig.ID); 
			for (ShopItem shopItem : shopItems) {
				ShopItemConfig shopItemConfig = ShopItemManager.instance().get(shopItem.getItemId()); 
				if (shopItemConfig!=null&&shopItemConfig.ResetType == refreshType) {
					shopItem.setItemBuyTimes(0);
				}
			}
		}
	}

	/** 
	 * 根据商店类型来进行刷新
	 * @param shopType
	 */
	public void refreshShopByShopType(int shopType) {
		Collection<ShopConfig> list = ShopManager.instance().list();
		for (ShopConfig shopConfig : list) {
			if (shopConfig.Type == shopType) {
				refreshShop(shopConfig.ID);
			}
		}
	}

	/** 
	 * 根据类型获取配置，一般是获取商店表id
	 * @param shopType
	 * @return
	 */
	public List<ShopConfig> getShopConfigListByType(int shopType) {
		List<ShopConfig> list = new ArrayList<>();
		Collection<ShopConfig> shopConfigs = ShopManager.instance().list();
		for (ShopConfig shopConfig : shopConfigs) {
			if (shopConfig.Type == shopType) {
				list.add(shopConfig);
			}
		}
		return list;
	}

	/** 
	 * 刷新指定id的黑市，如果不指定id，则刷新所有
	 * @param shopId 
	 * @param 刷新类型 
	 */
	public void refreshHeishiItems(int shop) {

		// 刷新黑市
		shopItemsMap.removeAll(shop);
		ShopConfig shopConfig = ShopManager.instance().get(shop); 
		for (int i = 0; i < shopConfig.ItemRefreshParam.length; i += 2) {
			List<HeishiConfig> typeList = HeishiManager.instance().getShopIDTypeList(shop, shopConfig.ItemRefreshParam[i]);
			int count = shopConfig.ItemRefreshParam[i + 1]; 
			List<HeishiConfig> randomWeighableElementsNonRepeating = Rnd.randomWeighableElementsNonRepeating(typeList,
					count);
			for (HeishiConfig heishiConfig2 : randomWeighableElementsNonRepeating) {
				shopItemsMap.put(shop, new ShopItem(heishiConfig2.Item));
			}
		}
	}

	public void refreshStaminaItems(int shop) {
		shopItemsMap.removeAll(shop);

		// 刷新体力购买，写死id 5、6
		ShopItemConfig shopItemConfig = ShopItemManager.instance().getNullable(5);
		if (shopItemConfig != null) {
			shopItemsMap.put(shop, new ShopItem(shopItemConfig.ID));
		}
		shopItemConfig = ShopItemManager.instance().getNullable(6);
		if (shopItemConfig != null) {
			shopItemsMap.put(shop, new ShopItem(shopItemConfig.ID));
		}

	}

	public void refreshGinsengTreeItems(int shop) {
		if (!player.isFuncOpen(InitialUI.RSGTree)) {
			return;
		}
		shopItemsMap.removeAll(shop);
		List<RSGTreeShopConfig> list = RSGTreeShopManager.instance().list();
		for (RSGTreeShopConfig rsgTreeShopConfig : list) {
			ShopItemConfig shopItemConfig = ShopItemManager.instance().getNullable(rsgTreeShopConfig.Item);
			if (shopItemConfig != null) {
				shopItemsMap.put(shop, new ShopItem(shopItemConfig.ID));
			}
		}
	}
	public void refreshGemTowerItems(int shop) {
		// 刷新爬塔商店
		shopItemsMap.removeAll(shop);
		int level = player.getLevel();
		DragonStoreManager.instance().list().forEach(shopConfig -> {
			if (level >= shopConfig.LevelUnlock) {
				shopItemsMap.put(shop, new ShopItem(shopConfig.Item));
			}
		});
	}

	public void refreshGemTowerItems_LevelUp(int shop) {
		// 刷新爬塔商店
		int level = player.getLevel();
		DragonStoreManager.instance().list().forEach(shopConfig -> {
			if (level >= shopConfig.LevelUnlock) {
				List<ShopItem> tmp = (List<ShopItem>) shopItemsMap.get(shop);
				for (int i = 0; i < tmp.size(); i++) {
					ShopItem item = tmp.get(i);
					if (item.getItemId() == shopConfig.Item) {
						return;
					}
				}
				shopItemsMap.put(shop, new ShopItem(shopConfig.Item));
			}
		});
	}

	public void refreshHunhuoItems(int shop) {
		// 刷新魂火商店
		shopItemsMap.removeAll(shop);
		List<HunhuoConfig> configs = HunhuoManager.instance().getShopIDList(shop);
		if (configs != null) {
			for (HunhuoConfig hunhuoConfig : configs) {
				shopItemsMap.put(shop, new ShopItem(hunhuoConfig.Item));
			}
		}
	}
	
	/** 
	 * 刷新固定商品的商店
	 * @param shop
	 */
	public void refreshFixItems(int shop) {
		shopItemsMap.removeAll(shop);
		List<FixItemStoreConfig> itemList = FixItemStoreManager.instance().getShopIDList(shop);
		for (FixItemStoreConfig config : itemList) {
			shopItemsMap.put(shop, new ShopItem(config.Item));
		}
	}

	private void refreshGift(int shop) {
		shopItemsMap.removeAll(shop);
		ResidentPackManager.instance()
				.list()
				.stream()
				.filter(residentPackConfig -> residentPackConfig.ShopID == shop)
				.forEach(residentPackConfig -> {
					shopItemsMap.put(shop, new ShopItem(residentPackConfig.ShopItemId));
				});
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
		this.fundPassRewardsMap.forEach((k, v) -> {
			FundPassInfo.Builder fb = FundPassInfo.newBuilder();
			fb.setId(k);
			fb.addAllRewardIds(v);
			builder.addFundPass(fb.build());
		});
		builder.putAllHeishiFreshTimes(heishiRefreshTimesMap.getMap());
//		builder.setHeishiFreshTimes(heishiRefreshTimes);
		int remaining = lastFreeOpenBoxTime + GlobalConst.BoxAdvertTime * 60 * 60 - DateUtil.currentTimeSeconds();
		if (remaining < 0) {
			remaining = 0;
		}
		builder.setNextFreeOpenBoxTime(remaining);
		// 合并游戏使用。
		Collection<ShopConfig> list = ShopManager.instance().list();
		for (ShopConfig shopConfig : list) {
			cn.game.protocol.protobuf.ShopMsg.ShopGroupItemInfo.Builder groupBuilder = ShopGroupItemInfo.newBuilder();
			groupBuilder.setShopId(shopConfig.ID);
			Collection<ShopItem> shopItems = getShopItems(shopConfig.ID);
			for (ShopItem shopItem : shopItems) {
				groupBuilder.addItems(shopItem.toProto());
			}
		}

	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}
	/** 
	 * 判断某个商店，是否有免费的商品没有购买
	 * @param shop
	 * @return
	 */
	public boolean hasFreeShopItem(int ... shops) {
		for (int shop : shops) {
			Collection<ShopItem> collection = shopItemsMap.get(shop);
			for (ShopItem shopItem : collection) {
				ShopItemConfig shopItemConfig = ShopItemManager.instance().get(shopItem.getItemId());
				if (shopItemConfig.PurchaseParameter.length ==0 && shopItem.getItemBuyTimes() < shopItemConfig.ShopItemQuota) {
					return true; 
				}
			}
		}
		return false ; 
	}
	
	public boolean hasHeishiRed() {
		return hasFreeShopItem(2,3,4) ; 
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case FuncOpen: {
			InitialUI func = event.getParameter(0);
			if (func == InitialUI.Shop) {
				initShop();
			} else if (func == InitialUI.Passport) {
				initFundPass();
			} else if (func == InitialUI.RSGTree) {
				refreshShopByShopType(18);
			}
			break;
		}
		case LoginFinish: {
			initFundPass();
			break;
		}
		case NewDay: {
			freeOpenBoxCount = 0;
			heishiRefreshTimesMap.clear();
			refreshShopByRefreshType(1);
			refreshShopItemBuyCount(1);
			break;
		}
		case NewWeek: {
			refreshShopByRefreshType(2);
			refreshShopItemBuyCount(2);
			break;
		}
		case NewMonth: {
			refreshShopByRefreshType(3);
			refreshShopItemBuyCount(3);
			break;
		}
		case LevelUp: {
			int exp = event.getIntParameter(0);
			if (exp == Asset.playerExp.ID) {
				List<ShopConfig> shopConfigListByType = getShopConfigListByType(19);
				for (ShopConfig shopConfig : shopConfigListByType) {
					refreshGemTowerItems_LevelUp(shopConfig.ID);
				}
			} 
			break;
		}
		case CostItem: {
			int id = event.getIntParameter(0);
			int count = event.getIntParameter(1);
			if (id == Asset.playerEnergy.ID) {
				boolean addExp = false;
				Set<Integer> keySet = fundPassRewardsMap.keySet();
				for (Integer pass : keySet) {
					FundPassConfig fundPassConfig = FundPassManager.instance().get(pass);
					if (fundPassConfig.Exp && fundPassConfig.ExpType == Asset.FundPass.ID) {
						addExp = true;
						break;
					}
				}
				if (addExp) {
					PlayerHelper.addResources(player, Asset.FundPass.ID, count, OpType.None);
				}
			}
			break;
		}
		}
	}

	@Override
	protected void afterResetForTest() {
		if (this.shopItemsMap == null) {
			this.shopItemsMap = com.google.common.collect.ArrayListMultimap.create();
		}
		if (this.fundPassRewardsMap == null) {
			this.fundPassRewardsMap = new java.util.HashMap<>();
		}
		if (this.heishiRefreshTimesMap == null) {
			this.heishiRefreshTimesMap = new cn.game.util.IntMapWrapper();
		}
		initShop();
		initFundPass();
	}

	/**
	 * 只读自检商店模块四项内生业务不变量，防止限购计数、开箱次数、黑市刷新次数或通行证已领记录出现非法状态。
	 */
	@Override
	public void checkModuleInvariants() {
		// 校验各商店商品条目非空、购买次数非负且不超出配表限购上限
		if (this.shopItemsMap != null) {
			ShopItemManager shopItemManager = ShopItemManager.instance();
			for (Map.Entry<Integer, ShopItem> entry : this.shopItemsMap.entries()) {
				ShopItem shopItem = entry.getValue();
				if (shopItem == null) {
					failShopInvariant("shopItemsMap 存在空商品条目 shopId=" + entry.getKey());
				}
				int buyTimes = shopItem.getItemBuyTimes();
				if (buyTimes < 0) {
					failShopInvariant("商品购买次数为负数 shopId=" + entry.getKey()
							+ ", itemId=" + shopItem.getItemId() + ", buyTimes=" + buyTimes);
				}
				if (shopItemManager != null) {
					ShopItemConfig config = shopItemManager.getNullable(shopItem.getItemId());
					if (config != null && config.ShopItemQuota > 0 && buyTimes > config.ShopItemQuota) {
						failShopInvariant("商品购买次数超出配表限购上限 shopId=" + entry.getKey()
								+ ", itemId=" + shopItem.getItemId()
								+ ", buyTimes=" + buyTimes + ", quota=" + config.ShopItemQuota);
					}
				}
			}
		}

		// 校验每日免费看广告开箱次数非负不超上限及上次开箱时间戳非负
		if (this.freeOpenBoxCount < 0) {
			failShopInvariant("免费看广告开箱次数为负数 freeOpenBoxCount=" + this.freeOpenBoxCount);
		}
		if (GlobalConst.BoxAdvertNum > 0 && this.freeOpenBoxCount > GlobalConst.BoxAdvertNum) {
			failShopInvariant("免费看广告开箱次数超出上限 freeOpenBoxCount=" + this.freeOpenBoxCount
					+ ", limit=" + GlobalConst.BoxAdvertNum);
		}
		if (this.lastFreeOpenBoxTime < 0) {
			failShopInvariant("上次免费看广告开箱时间为负数 lastFreeOpenBoxTime=" + this.lastFreeOpenBoxTime);
		}

		// 校验黑市刷新次数映射值非空且非负
		if (this.heishiRefreshTimesMap != null && this.heishiRefreshTimesMap.getMap() != null) {
			for (Map.Entry<Integer, Integer> entry : this.heishiRefreshTimesMap.getMap().entrySet()) {
				Integer times = entry.getValue();
				if (times == null || times < 0) {
					failShopInvariant("黑市刷新次数非法 shopId=" + entry.getKey() + ", refreshTimes=" + times);
				}
			}
		}

		// 校验通行证已领奖励表列表引用非空、元素非空且无重复已领 ID（允许合法空列表）
		if (this.fundPassRewardsMap != null) {
			for (Map.Entry<Integer, List<Integer>> entry : this.fundPassRewardsMap.entrySet()) {
				if (entry.getKey() == null || FundPassManager.instance().getNullable(entry.getKey()) == null) {
					failShopInvariant("通行证记录指向不存在的 FundPass 配置 passId=" + entry.getKey());
				}
				List<Integer> rewardIds = entry.getValue();
				if (rewardIds == null) {
					failShopInvariant("通行证已领奖励列表为 null passId=" + entry.getKey());
				}
				Set<Integer> seenRewardIds = HashSet.newHashSet(rewardIds.size());
				for (Integer rewardId : rewardIds) {
					if (rewardId == null) {
						failShopInvariant("通行证已领奖励包含 null 元素 passId=" + entry.getKey());
					}
					if (!seenRewardIds.add(rewardId)) {
						failShopInvariant("通行证已领奖励存在重复 ID passId=" + entry.getKey()
								+ ", rewardId=" + rewardId);
					}
					FundPassRewardsConfig rewardCfg = FundPassRewardsManager.instance().getNullable(rewardId);
					if (rewardCfg == null) {
						failShopInvariant("通行证已领奖励指向不存在配置 passId=" + entry.getKey() + ", rewardId=" + rewardId);
					}
					if (rewardCfg.Index != entry.getKey().intValue()) {
						failShopInvariant("通行证已领奖励归属档位错位 passId=" + entry.getKey() + ", rewardId=" + rewardId + ", configIndex=" + rewardCfg.Index);
					}
				}
			}
		}
	}

	private void failShopInvariant(String detail) {
		throw new ArchitectureInvariantError(
				RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
				this.playerId,
				"ShopModule: " + detail);
	}

}
