package cn.game.games.net.game.module.draw;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.guarantee.Guarantee;
import cn.game.games.net.game.module.guarantee.GuaranteeModule;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.GuaranteeConfig;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.RandomGroupConfig;
import cn.game.protocol.generated.enume.GuaranteeTypeEnum;
import cn.game.protocol.generated.manager.GuaranteeManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.RandomGroupManager;
import cn.game.protocol.protobuf.DrawMsg.DrawHeroInfo;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

public class HeroRecruit {
	private static final Logger log = LoggerFactory.getLogger(HeroRecruit.class);
	/** 随机出来的3英雄 */
	private List<DrawHeroInPool> drawHeroInPoolList = new ArrayList<DrawHeroInPool>();
	/** 英雄刷新时间 */
	private int heroRefreshTime;
	/** 招募次数 */
	private int recruitCount;
	/** 没有招募到高品质的次数 */
	private int noHighQualityRecruitCount;
	private int multiple = 1; // 招募时选择的倍数
	private int luckyValue; // 当前保底幸运值
	private int luckyValueMax; // 最大保底幸运值
	private int luckyValueQuality; // 当前保底品质--幸运值颜色
	// 玩家抽卡时记录玩家的神将偏好数据，玩家抽中高品神将后，该神将的抽卡权重增加X，最高增加Y，key: itemID，value: 次数
	private HashMap<Integer, Integer> drawHeroCountMap = new HashMap<Integer, Integer>();
	/** 回流增益次数 */
	@Deprecated
	private int huiLiuCount;
	@JsonIgnore
	private transient Player player;

	public HeroRecruit() {
	}

	public void setPlayer(Player player) {
		this.player = player;
	}

	/**
	 * 不需要刷新的情况
	 * @return
	 */
	public boolean notRefresh() {
		return heroRefreshTime == 0;
	}

	public boolean checkRefresh() {
		if (notRefresh()) {
			return false;
		}
		int t = GlobalConst.GachaRefreshTime - (DateUtil.currentTimeSeconds() - this.getHeroRefreshTime());
		return t <= 0;
	}

	public void refresh() {
		drawHeroInPoolList.clear();
		int baodi = -1;
		GuaranteeModule guaranteeModule = player.getGuaranteeModule();
		Guarantee guarantee = guaranteeModule.get(GuaranteeTypeEnum.DrawRefresh);
		int guaranteeIndex = -1;
		int guaranteeRandomId = -1;
		if (guarantee.isInGuarantee()) {
			GuaranteeConfig guaranteeConfig = GuaranteeManager.instance().get(guarantee.getId());
			guarantee.reset();
			guaranteeIndex = Rnd.nextInt(3);
			guaranteeRandomId = guaranteeConfig.effectiveParam;
			RandomGivenConfig randomGivenConfig = RandomGivenManager.instance().get(guaranteeRandomId);
			baodi = randomGivenConfig.RandomParameterGroupId[0];
		}
		for (int i = 0; i < 3; i++) {
			if (baodi > -1 && guaranteeIndex == i) {
				int group = baodi;
				List<RandomGroupConfig> randomGroupIDList = RandomGroupManager.instance().getRandomGroupIDList(group);
				RandomGroupConfig groupConfig = Rnd.randomWeighableElement(randomGroupIDList);
				Goods goods = new Goods(groupConfig.AssetID, Rnd.randomInRange(groupConfig.Several));
				drawHeroInPoolList.add(new DrawHeroInPool(goods.getId(), goods.getCount(), i, noHighQualityRecruitCount));
			} else {
				commonDrop(i);
			}
		}
		heroRefreshTime = DateUtil.currentTimeSeconds();
	}

	public void commonDrop(int i) {
		int vipLevel = player.getVipLevel();
		int[][] randomGivenConfig = GlobalConst.UltimateCardDraw;
		int lanweight = randomGivenConfig[3][1];
		int lanDrop = randomGivenConfig[3][0];

		int ziweight = randomGivenConfig[2][1];
		int ziDrop = randomGivenConfig[2][0];

		int jinweight = randomGivenConfig[1][1];
		int jinDrop = randomGivenConfig[1][0];

		int hongweight = randomGivenConfig[0][1];
		int hongDrop = randomGivenConfig[0][0];

		int[][] vipWeights = GlobalConst.UltimateCardDrawVIPWeight;
		if (vipLevel >= 3 && vipWeights != null && vipWeights.length > 0) {
			// 高 VIP 超出配置表最大行时夹紧到最高档，防止数组越界；5列格式首列为 VIP 等级
			int rowIdx = Math.min(vipLevel - 3, vipWeights.length - 1);
			int[] row = vipWeights[rowIdx];
			if (row != null && row.length >= 5) {
				hongweight += row[1];
				jinweight += row[2];
				ziweight += row[3];
				lanweight += row[4];
			} else if (row != null && row.length >= 4) {
				hongweight += row[0];
				jinweight += row[1];
				ziweight += row[2];
				lanweight += row[3];
			}
		}
		List<Integer> weightList = new ArrayList<>();
		weightList.add(Math.max(0, lanweight));
		weightList.add(Math.max(0, ziweight));
		weightList.add(Math.max(0, jinweight));
		weightList.add(Math.max(0, hongweight));
		List<Integer> dropList = new ArrayList<>();
		dropList.add(lanDrop);
		dropList.add(ziDrop);
		dropList.add(jinDrop);
		dropList.add(hongDrop);
		int randomIndex = Rnd.randomIndex(weightList);
		int group = dropList.get(randomIndex);

		List<RandomGroupConfig> randomGroupIDList = RandomGroupManager.instance().getRandomGroupIDList(group);
		List<Integer> radomWeight = new ArrayList<>();
		for (int j = 0; j < randomGroupIDList.size(); j++) {
			int itemId = randomGroupIDList.get(j).AssetID;
			ItemConfig itemConfig = ItemManager.instance().get(itemId);
			int itemQuality = itemConfig.Quality;
			int addWeight = 0;
			for (int k = 0; k < GlobalConst.HeroCreateWeightReflux.length; k++) {
				if (GlobalConst.HeroCreateWeightReflux[k][0] == itemQuality) {
					addWeight = GlobalConst.HeroCreateWeightReflux[k][1];
					break;
				}
			}
			int weight = drawHeroCountMap.getOrDefault(itemId, 0) * addWeight
					+ randomGroupIDList.get(j).Weight;
			radomWeight.add(weight);
		}
		int index = Rnd.randomIndex(radomWeight);
		RandomGroupConfig groupConfig = randomGroupIDList.get(index);
		Goods goods = new Goods(groupConfig.AssetID, Rnd.randomInRange(groupConfig.Several));
		drawHeroInPoolList.add(new DrawHeroInPool(goods.getId(), goods.getCount(), i, noHighQualityRecruitCount));
	}

	public void initHeros() {
		if (!drawHeroInPoolList.isEmpty()) {
			return;
		}
		int[][] gachaFirstTime = GlobalConst.GachaFirstTime;
		for (int i = 0; i < gachaFirstTime.length; i++) {
			int itemId = gachaFirstTime[i][0];
			int itemCount = gachaFirstTime[i][1];
			drawHeroInPoolList.add(new DrawHeroInPool(itemId, itemCount, i, noHighQualityRecruitCount));
		}
	}

	public DrawHeroInfo buildDrawHeroInfo() {
		DrawHeroInfo.Builder resp = DrawHeroInfo.newBuilder();
		drawHeroInPoolList.forEach(
				drawHeroInPool -> {
					resp.addItemId(drawHeroInPool.getItemId());
					resp.addItemCount(drawHeroInPool.getItemCount());
					if (drawHeroInPool.getIsDraw() == 1) {
						resp.addRecruitedPos(drawHeroInPool.getPosition());
					}
				});

		resp.setCanMultiple(recruitCount >= GlobalConst.GachaTripleTime);
		if (notRefresh()) {
			resp.setFreeRefreshRemaningSeconds(-1);
		} else {
			int t = GlobalConst.GachaRefreshTime - (DateUtil.currentTimeSeconds() - this.getHeroRefreshTime());
			resp.setFreeRefreshRemaningSeconds(t > 0 ? t : 0);
		}

		GuaranteeModule guaranteeModule = player.getGuaranteeModule();
		Guarantee guarantee = guaranteeModule.get(GuaranteeTypeEnum.DrawRefresh);
		GuaranteeConfig guaranteeConfig = GuaranteeManager.instance().get(guarantee.getId());

		resp.setLuckyValue(guarantee.getCount());
		resp.setLuckyValueMax(guaranteeConfig.count);
		resp.setLuckyValueQuality(guaranteeConfig.displayParam);

		resp.setMultiple(this.getMultiple());
		return resp.build();
	}

	public int getHeroRefreshTime() {
		return heroRefreshTime;
	}

	public int getRecruitCount() {
		return recruitCount;
	}

	public void setRecruitCount(int recruitCount) {
		this.recruitCount = recruitCount;
	}

	public int getMultiple() {
		return multiple;
	}

	public void setMultiple(int multiple) {
		this.multiple = multiple;
	}

	public int getLuckyValue() {
		return luckyValue;
	}

	public void setLuckyValue(int luckyValue) {
		this.luckyValue = luckyValue;
	}

	public int getLuckyValueMax() {
		return luckyValueMax;
	}

	public void setLuckyValueMax(int luckyValueMax) {
		this.luckyValueMax = luckyValueMax;
	}

	public int getLuckyValueQuality() {
		return luckyValueQuality;
	}

	public void setLuckyValueQuality(int luckyValueQuality) {
		this.luckyValueQuality = luckyValueQuality;
	}

	public List<DrawHeroInPool> getDrawHeroInPoolList() {
		return drawHeroInPoolList;
	}

	/**
	 * 是否已招募
	 * @return
	 */
	public boolean isRecruited() {
		for (int i = 0; i < drawHeroInPoolList.size(); i++) {
			if (drawHeroInPoolList.get(i).getIsDraw() == 1) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 获取已招募的英雄位置
	 * @return
	 */
	public List<Integer> getRecruitedPosList() {
		List<Integer> resp = new ArrayList<>();
		drawHeroInPoolList.forEach(
				drawHeroInPool -> {
					if (drawHeroInPool.getIsDraw() == 1) {
						resp.add(drawHeroInPool.getPosition());
					}
				});
		return resp;
	}

	public List<Integer> setIsDraw(int pos) {
		List<Integer> resp = new ArrayList<>();
		drawHeroInPoolList.forEach(
				drawHeroInPool -> {
					if (drawHeroInPool.getPosition() == pos) {
						drawHeroInPool.setIsDraw(1);
					}
				});
		return resp;
	}

	/**
	 * 只读从池内未抽槽位按权重挑出一个槽位，不产生状态副作用（供先扣费后落账流程使用）。
	 */
	public DrawHeroInPool pickRandomUndrawn() {
		List<Integer> radomWeight = new ArrayList<>();
		List<DrawHeroInPool> value = new ArrayList<>();
		for (int j = 0; j < drawHeroInPoolList.size(); j++) {
			DrawHeroInPool drawHeroInPool = drawHeroInPoolList.get(j);
			if (drawHeroInPool.getIsDraw() == 0) {
				radomWeight.add(drawHeroInPool.getItemWeight());
				value.add(drawHeroInPool);
			}
		}
		int index = Rnd.randomIndex(radomWeight);
		return value.get(index);
	}

	// 从权重3里挑一个
	public DrawHeroInPool radom31() {
		DrawHeroInPool picked = pickRandomUndrawn();
		int itemId = picked.getItemId();
		ItemConfig itemConfig = ItemManager.instance().get(itemId);
		addDrawHeroCount(itemId);
		log.info("抽卡日志 当前3随1命中英雄 ID:{}  品质:{}  该英雄已抽次数:{}", itemId, itemConfig.Quality, drawHeroCountMap.get(itemId));
		return picked;
	}

	public int radom31test() {
		List<Integer> radomWeight = new ArrayList<>();
		List<DrawHeroInPool> value = new ArrayList<>();
		for (int j = 0; j < drawHeroInPoolList.size(); j++) {
			DrawHeroInPool drawHeroInPool = drawHeroInPoolList.get(j);
			if (drawHeroInPool.getIsDraw() == 0) {
				radomWeight.add(drawHeroInPool.getItemWeight());
				value.add(drawHeroInPool);
				log.info("抽卡日志 当前可随机英雄  pos:{}   Id:{}  quailty:{}  radomWeight:{}", drawHeroInPool.getPosition(), drawHeroInPool.getItemId(), drawHeroInPool.quality, drawHeroInPool.getItemWeight());
			}
		}
		int index = Rnd.randomIndex(radomWeight);
		DrawHeroInPool drawHeroInPool = value.get(index);
		addDrawHeroCount(drawHeroInPool.getItemId());
		setRecruitCount(getRecruitCount() + 1);
		ItemConfig itemConfig = ItemManager.instance().get(drawHeroInPool.getItemId());
		if (itemConfig.Quality >= GlobalConst.HeroRecruitQualityReflux) {
			setNoHighQualityRecruitCount(0);
		} else {
			setNoHighQualityRecruitCount(getNoHighQualityRecruitCount() + 1);
		}
		log.info("抽卡日志 当前3随1命中英雄 ID:{}  品质:{}  该英雄已抽次数:{}", drawHeroInPool.getItemId(), drawHeroInPool.quality, drawHeroCountMap.get(drawHeroInPool.getItemId()));
		return drawHeroInPool.quality;
	}

	public int getNoHighQualityRecruitCount() {
		return noHighQualityRecruitCount;
	}

	public void setNoHighQualityRecruitCount(int noHighQualityRecruitCount) {
		log.info("抽卡日志 未随机到高品质  概率累计:{}", noHighQualityRecruitCount);
		this.noHighQualityRecruitCount = noHighQualityRecruitCount;
	}

	public HashMap<Integer, Integer> getDrawHeroCountMap() {
		return drawHeroCountMap;
	}

	public void addDrawHeroCount(int itemId) {
		if (drawHeroCountMap.containsKey(itemId)) {
			int count = drawHeroCountMap.get(itemId) + 1;
			int max = 100;
			if (count >= max) {
				count = max;
			}
			drawHeroCountMap.put(itemId, count);
		} else {
			drawHeroCountMap.put(itemId, 1);
		}
	}
}
