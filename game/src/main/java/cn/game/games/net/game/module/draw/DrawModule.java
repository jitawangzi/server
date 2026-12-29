package cn.game.games.net.game.module.draw;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.ItemHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.chat.ChatHelper;
import cn.game.games.net.game.module.develop.hero.HeroHelper;
import cn.game.protocol.generated.config.DrawConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.GuidanceRandomGroupConfig;
import cn.game.protocol.generated.config.HeroConfig;
import cn.game.protocol.generated.config.MarqueeConfig;
import cn.game.protocol.generated.config.SupremeRandomGroupConfig;
import cn.game.protocol.generated.manager.DrawManager;
import cn.game.protocol.generated.manager.GuidanceRandomGroupManager;
import cn.game.protocol.generated.manager.HeroManager;
import cn.game.protocol.generated.manager.MarqueeManager;
import cn.game.protocol.generated.manager.SupremeRandomGroupManager;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.DrawMsg.DrawInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.IntMapWrapper;
import cn.game.util.Rnd;

public class DrawModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] {EventTypeEnum.PLAYER_CREATE, EventTypeEnum.NewDay, EventTypeEnum.LoginSuccess };
	/** 当前第几档必送神将,key：GiftCardConfig 表id */
	@Deprecated
	private IntMapWrapper giftIndex = new IntMapWrapper();
	/** 当前档d位的抽卡次数,key：GiftCardConfig 表id */
	@Deprecated
	private IntMapWrapper drawTimes = new IntMapWrapper();
	/** 免费单抽的时间 key：DrawConfig 表id */
	private IntMapWrapper freeDrawTime = new IntMapWrapper();
	/** 免费单抽的次数 key：DrawConfig 表id */
	private IntMapWrapper freeDrawCount = new IntMapWrapper();
	private boolean isFirstTen = true;
	/** 新手期抽卡次数 */
	private int guidanceDrawCount;
	/** 至尊抽卡,新手卡池，已经抽过的组  */
	private List<Integer> guidanceGroupList = new ArrayList<Integer>();
	/** 至尊抽卡,新手卡池，当前没有抽完的组 */
	private int curGuidanceGroup;
	/** 至尊抽卡,新手卡池，当前没有抽完的组,抽到哪个位置了 */
	private int curGuidanceGroupIndex = -1;

	/** 至尊抽卡，已经抽过的索引、下标 SupremeRandomGroupConfig */
//	@Deprecated
//	@JsonIgnore
	private List<Integer> supremeRandomGroupList = new ArrayList<Integer>();

	/** key：draw表id，value : 已经抽过的索引、下标 SupremeRandomGroupConfig */
	private Map<Integer, List<Integer>> supremeRandomGroupMap = new HashMap<>();

	private int wishHeroId;
	private int wishHeroTimes = GlobalConst.OrientationFrequency;

	// 新的抽卡

	private HeroRecruit heroRecruit = new HeroRecruit();

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {

		case PLAYER_CREATE: {
			heroRecruit.setPlayer(player);
			heroRecruit.initHeros();
			break;
		}
		case NewDay: {
			freeDrawCount.clear();
			break;
		}
		case LoginSuccess: {
			break;
		}
		}
	}

	@Override
	public void initFromDbAfter() {
		if (heroRecruit == null) {
			heroRecruit = new HeroRecruit();
		}
		// 冷重载与反序列化后立即回绑 transient player 引用，防止未触发 onLogin 时访问保底模块空指针
		heroRecruit.setPlayer(player);
		if (wishHeroTimes < 1) {
			wishHeroTimes = Math.max(1, GlobalConst.OrientationFrequency);
		}
	}

	@Override
	public void onLogin() {
		if (heroRecruit == null) {
			heroRecruit = new HeroRecruit();
		}
		heroRecruit.setPlayer(player);
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
		// 抽卡详情由客户端打开卡池界面按需请求 DrawList / DrawHeroInfo
	}

	public int getNextFreeTime(int id) {
		int freeTime = freeDrawTime.getValue(id);
		if (freeTime == 0) {
			return 0;
		}
		long nextTime = (long) freeTime + DateUtil.DAY_SECONDS - DateUtil.currentTimeSeconds();
		if (nextTime <= 0L) {
			return 0;
		}
		return nextTime > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) nextTime;
	}

	public DrawInfo buildDrawInfo(int id) {
		cn.game.protocol.protobuf.DrawMsg.DrawInfo.Builder newBuilder = DrawInfo.newBuilder();
		newBuilder.setNextFreeTime(getNextFreeTime(id));
		newBuilder.setWishHeroId(wishHeroId);
		newBuilder.setWishHeroTimes(wishHeroTimes);
		newBuilder.setFreeDrawCount(freeDrawCount.getValue(id));
		return newBuilder.build();
	}

	/** 
	 * 抽卡 
	 * @param id
	 * @param count
	 * @return  英雄奖励
	 */
	public List<List<RewardInfo>> draw(int id, int count, boolean freeOnce) {
		List<List<RewardInfo>> allRewards = new ArrayList<>();

		List<RewardInfo> ret = new ArrayList<>();
		List<RewardInfo> giftList = new ArrayList<>();

		allRewards.add(ret);
		allRewards.add(giftList);
		MarqueeConfig marqueeConfig = MarqueeManager.instance().get(HeroHelper.getMarqueeId(count));
		int quality = marqueeConfig.Para;
		List<String> heroNames = new ArrayList<>();

		DrawConfig drawConfig = DrawManager.instance().get(id);
		if (id == 2) { // 至尊抽卡走特殊逻辑。首次十连给指定的卡，接下来走特殊卡池
			Map<Integer, List<GuidanceRandomGroupConfig>> randomParameterGroupIds = GuidanceRandomGroupManager.instance().getRandomParameterGroupIds();
			int guidanceDrawMax = 0;
			Iterator<Entry<Integer, List<GuidanceRandomGroupConfig>>> iterator = randomParameterGroupIds.entrySet().iterator();
			while (iterator.hasNext()) {
				Entry<Integer, List<GuidanceRandomGroupConfig>> entry = iterator.next();
				guidanceDrawMax += entry.getValue().size();
			}

			Set<Integer> guidanceKeySet = randomParameterGroupIds.keySet();
			if (count == 10 && isFirstTen) {
				for (int i = 0; i < count; i++) {
					List<Goods> reward = drawRewards(GlobalConst.FirstMandatoryDraw[i]);
					heroNames.addAll(getMarqueeHeroNames(reward, quality));
					ret.addAll(PlayerHelper.addResources(player, reward, OpType.Draw));
				}
				isFirstTen = false;
			} else {
				for (int i = 0; i < count; i++) {
					// 新手期
					if (guidanceDrawCount < guidanceDrawMax) {
						GuidanceRandomGroupConfig guidanceRandomGroupConfig = null;
						if (curGuidanceGroup == 0) {
							int group = Rnd.randomElementExcluded(guidanceKeySet, guidanceGroupList);
							curGuidanceGroup = group;
							curGuidanceGroupIndex = 0;
							List<GuidanceRandomGroupConfig> curList = randomParameterGroupIds.get(curGuidanceGroup);
							guidanceRandomGroupConfig = curList.get(curGuidanceGroupIndex);
							if (curGuidanceGroupIndex >= curList.size() - 1) {
								guidanceGroupList.add(curGuidanceGroup);
								curGuidanceGroup = 0;
								curGuidanceGroupIndex = -1;
							}
						} else {
							curGuidanceGroupIndex++;
							List<GuidanceRandomGroupConfig> curList = randomParameterGroupIds.get(curGuidanceGroup);
							guidanceRandomGroupConfig = curList.get(curGuidanceGroupIndex);
							if (curGuidanceGroupIndex >= curList.size() - 1) {
								guidanceGroupList.add(curGuidanceGroup);
								curGuidanceGroup = 0;
								curGuidanceGroupIndex = -1;
							}
						}
						List<Goods> reward = drawRewards(guidanceRandomGroupConfig.GivenID);
						heroNames.addAll(getMarqueeHeroNames(reward, quality));
						ret.addAll(PlayerHelper.addResources(player, reward, OpType.Draw));
						guidanceDrawCount++;
					} else {
						List<Goods> reward = supremeDraw(id);
						heroNames.addAll(getMarqueeHeroNames(reward, quality));
						ret.addAll(PlayerHelper.addResources(player, reward, OpType.Draw));
					}

				}
			}
		} else if (id == 201 || id == 301) {
			for (int i = 0; i < count; i++) {
				List<Goods> reward = supremeDraw(id);
				heroNames.addAll(getMarqueeHeroNames(reward, quality));
				ret.addAll(PlayerHelper.addResources(player, reward, OpType.Draw));
			}
		} else {
			for (int i = 0; i < count; i++) {
				List<Goods> drawRewards = drawRewards(drawConfig.DrawRandomId);
				heroNames.addAll(getMarqueeHeroNames(drawRewards, quality));
				ret.addAll(PlayerHelper.addResources(player, drawRewards, OpType.Draw));
			}
		}

		// 附赠货币/积分通过 RewardPush 显式通知客户端，既不混入抽卡卡面展示也确保客户端钱包增量同步
		for (int[] money : drawConfig.DrawMoney) {
			if (money != null && money.length >= 2 && money[1] > 0) {
				int totalBonus = Math.multiplyExact(money[1], count);
				PlayerHelper.addResources(player, money[0], totalBonus, OpType.Draw, true);
			}
		}
		if (freeOnce) {
			freeDrawTime.setValue(id, DateUtil.currentTimeSeconds());
			freeDrawCount.add(id, 1);
		}
		if (!heroNames.isEmpty()) {
			String marqueeText = ChatHelper.getHeroMarqueeText(player.getData().getName(), heroNames, count);
			ChatHelper.marquee(marqueeText, player.getServerId());
		}

		return allRewards;
	}

	private List<String> getMarqueeHeroNames(List<Goods> reward, int quality) {
		List<String> heroNames = new ArrayList<>();
		for (Goods goods : reward) {
			int hid = goods.getId();
			if (ItemHelper.getGoodsType(hid) == GoodsTypeEnum.Hero.getId()) {
				HeroConfig heroConfig = HeroManager.instance().get(hid);
				if (heroConfig.InitialQuality >= quality) {
					heroNames.add(heroConfig.name);
				}
			}
		}
		return heroNames;
	}

	private List<Goods> wishHeroRewards(int randomDropId) {

		List<Goods> randomReward = PlayerHelper.randomReward(randomDropId);
		if (wishHeroId == 0) {
			return randomReward;
		}

		int orientationFreq = Math.max(1, GlobalConst.OrientationFrequency);
		// 检查里面有几个非心愿红卡
		int redHeroCount = 0;
		for (Goods goods : randomReward) {
			int hid = goods.getId();
			if (ItemHelper.getGoodsType(hid) == GoodsTypeEnum.Hero.getId()) {
				if (hid == wishHeroId) {
					wishHeroTimes = orientationFreq;
				} else {
					HeroConfig heroConfig = HeroManager.instance().get(hid);
					if (heroConfig.InitialQuality == 6) {
						redHeroCount++;
					}
				}
			}
		}
		if (wishHeroTimes - redHeroCount <= 0) {
			int overflow = Math.abs(wishHeroTimes - redHeroCount);
			int nextTimes = orientationFreq - (overflow % orientationFreq);
			wishHeroTimes = Math.max(1, nextTimes);
			// 仅替换非心愿红卡英雄，禁止将掉落包中的非英雄道具改写为心愿英雄
			for (Goods goods : randomReward) {
				int hid = goods.getId();
				if (hid != wishHeroId && ItemHelper.getGoodsType(hid) == GoodsTypeEnum.Hero.getId()) {
					HeroConfig heroConfig = HeroManager.instance().get(hid);
					if (heroConfig != null && heroConfig.InitialQuality == 6) {
						goods.setId(wishHeroId);
						break;
					}
				}
			}
		} else {
			wishHeroTimes -= redHeroCount;
		}
		return randomReward;
	}

	private List<Goods> drawRewards(int randomDropId) {
		List<Goods> wishHeroRewards = wishHeroRewards(randomDropId);
		return wishHeroRewards;
	}

	/** 
	 * 保底抽卡掉落方式
	 * @param id  draw表id
	 * @return
	 */
	private List<Goods> supremeDraw(int id) {
		List<SupremeRandomGroupConfig> list = SupremeRandomGroupManager.instance().getDrawIdList(id);

		List<Integer> supremeRandomGroupList = supremeRandomGroupMap.computeIfAbsent(id, k -> new ArrayList<>());

		int randomWeighableIndex = Rnd.randomWeighableIndexExcludeIndex(list, supremeRandomGroupList);
		SupremeRandomGroupConfig supremeRandomGroupConfig = list.get(randomWeighableIndex);
		if (supremeRandomGroupConfig.SupremeRandomParameterTarget) {
			supremeRandomGroupList.clear();
		} else {
			supremeRandomGroupList.add(randomWeighableIndex);
			if (supremeRandomGroupList.size() >= list.size()) {
				supremeRandomGroupList.clear();
			}
		}
		return drawRewards(supremeRandomGroupConfig.GivenID);
	}

	public int getWishHeroId() {
		return wishHeroId;
	}

	public void setWishHeroId(int wishHeroId) {
		this.wishHeroId = wishHeroId;
	}

	public static EventTypeEnum[] getEvents() {
		return events;
	}

	public IntMapWrapper getGiftIndex() {
		return giftIndex;
	}

	public IntMapWrapper getDrawTimes() {
		return drawTimes;
	}

	public IntMapWrapper getFreeDrawTime() {
		return freeDrawTime;
	}

	public IntMapWrapper getFreeDrawCount() {
		return freeDrawCount;
	}

	public boolean isFirstTen() {
		return isFirstTen;
	}

	public int getGuidanceDrawCount() {
		return guidanceDrawCount;
	}

	public List<Integer> getGuidanceGroupList() {
		return guidanceGroupList;
	}

	public int getCurGuidanceGroup() {
		return curGuidanceGroup;
	}

	public int getCurGuidanceGroupIndex() {
		return curGuidanceGroupIndex;
	}

	public List<Integer> getSupremeRandomGroupList() {
		return supremeRandomGroupList;
	}

	public Map<Integer, List<Integer>> getSupremeRandomGroupMap() {
		return supremeRandomGroupMap;
	}

	public int getWishHeroTimes() {
		return wishHeroTimes;
	}

	public HeroRecruit getHeroRecruit() {
		return heroRecruit;
	}

	/**
	 * 只读校验抽卡模块及英雄招募子状态的内生不变量，供架构守卫在三大检查点自动调用。
	 */
	@Override
	public void checkModuleInvariants() {
		if (freeDrawTime == null || freeDrawCount == null || guidanceGroupList == null
				|| supremeRandomGroupMap == null || heroRecruit == null) {
			throw new IllegalStateException("DrawModule 内部容器不允许为 null");
		}
		for (Entry<Integer, Integer> entry : freeDrawTime.getMap().entrySet()) {
			if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0) {
				throw new IllegalStateException("DrawModule.freeDrawTime 存在非法键值: " + entry);
			}
		}
		for (Entry<Integer, Integer> entry : freeDrawCount.getMap().entrySet()) {
			if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0) {
				throw new IllegalStateException("DrawModule.freeDrawCount 存在非法键值: " + entry);
			}
		}
		if (guidanceDrawCount < 0) {
			throw new IllegalStateException("DrawModule.guidanceDrawCount 不能为负数: " + guidanceDrawCount);
		}
		if (curGuidanceGroup < 0 || curGuidanceGroupIndex < -1) {
			throw new IllegalStateException("DrawModule 新手卡池游标非法: group=" + curGuidanceGroup
					+ ", index=" + curGuidanceGroupIndex);
		}
		if (wishHeroTimes < 1) {
			throw new IllegalStateException("DrawModule.wishHeroTimes 最小应为 1: " + wishHeroTimes);
		}
		if (wishHeroId != 0 && HeroManager.instance().getNullable(wishHeroId) == null) {
			throw new IllegalStateException("DrawModule.wishHeroId 指向不存在的配置英雄: " + wishHeroId);
		}
		if (heroRecruit.getRecruitCount() < 0 || heroRecruit.getNoHighQualityRecruitCount() < 0
				|| heroRecruit.getHeroRefreshTime() < 0) {
			throw new IllegalStateException("HeroRecruit 计数或刷新时间不能为负数: recruitCount="
					+ heroRecruit.getRecruitCount() + ", noHigh=" + heroRecruit.getNoHighQualityRecruitCount()
					+ ", refreshTime=" + heroRecruit.getHeroRefreshTime());
		}
		if (heroRecruit.getMultiple() < 1 || heroRecruit.getMultiple() > 3) {
			throw new IllegalStateException("HeroRecruit.multiple 超出合法范围[1,3]: " + heroRecruit.getMultiple());
		}
		List<DrawHeroInPool> poolList = heroRecruit.getDrawHeroInPoolList();
		if (poolList == null) {
			throw new IllegalStateException("HeroRecruit.drawHeroInPoolList 不允许为 null");
		}
		for (int i = 0; i < poolList.size(); i++) {
			DrawHeroInPool slot = poolList.get(i);
			if (slot == null) {
				throw new IllegalStateException("HeroRecruit.drawHeroInPoolList 存在 null 槽位: index=" + i);
			}
			if (slot.getPosition() != i) {
				throw new IllegalStateException("HeroRecruit 槽位 position 与列表下标不一致: expected=" + i
						+ ", actual=" + slot.getPosition());
			}
			if (slot.getItemId() <= 0 || slot.getItemCount() <= 0 || slot.getItemWeight() <= 0) {
				throw new IllegalStateException("HeroRecruit 槽位数值非法: pos=" + i + ", itemId=" + slot.getItemId()
						+ ", count=" + slot.getItemCount() + ", weight=" + slot.getItemWeight());
			}
			if (slot.getIsDraw() != 0 && slot.getIsDraw() != 1) {
				throw new IllegalStateException("HeroRecruit 槽位 isDraw 非法: pos=" + i + ", isDraw=" + slot.getIsDraw());
			}
		}
	}

}
