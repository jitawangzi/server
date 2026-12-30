package cn.game.games.net.game.module.activity.impl.player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.Message;

import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.PlayerActivityBase;
import cn.game.protocol.generated.config.FirstChargeConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.manager.FirstChargeManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ActivityMsg.ActivityFirstChargeResponse_11000008;
import cn.game.protocol.protobuf.ActivityMsg.FirstChargeActivityInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.Pair;

/**    
 * 单充活动
 * 2024年4月30日 上午11:27:15
 * @author SYQ
 */
@ActivityType(type = ActivityTypeEnum.FirstCharge)
public class FirstChargeActivity extends PlayerActivityBase {
	private static transient EventTypeEnum[] events = new EventTypeEnum[] {};

	/** key  FirstCharge表id  */
	private Map<Integer, SingleCharge> chargeMap = new HashMap<Integer, SingleCharge>();

	@Override
	public boolean hasRed() {
		List<Pair<Integer, Integer>> status = getStatus();
		for (Pair<Integer, Integer> pair : status) {
			if (pair.second == 1) {
				return true;
			}
		}
		return false;
	}
	
	private List<Pair<Integer, Integer>> getStatus() {
		List<Pair<Integer, Integer>> retList = new ArrayList<>();
		int nowDay = DateUtil.getDay();
		Collection<FirstChargeConfig> list = FirstChargeManager.instance().list();
		for (FirstChargeConfig firstChargeConfig : list) {
			if (firstChargeConfig.ActivityiDIndex != id) {
				continue;
			}
			SingleCharge singleCharge = chargeMap.get(firstChargeConfig.ID);
			int status = getFirstChargeStatus(nowDay, firstChargeConfig, singleCharge);
			Pair<Integer, Integer> pair = new Pair<>(firstChargeConfig.ID, status);
			retList.add(pair);
		}
		return retList;
	}

	@Override
	public Message buildActivityShowInfo(int id) {
		ActivityFirstChargeResponse_11000008.Builder resp = ActivityFirstChargeResponse_11000008.newBuilder();
		List<Pair<Integer, Integer>> statusList = getStatus();
		for (Pair<Integer, Integer> pair : statusList) {
			cn.game.protocol.protobuf.ActivityMsg.FirstChargeActivityInfo.Builder builder = FirstChargeActivityInfo.newBuilder();
			builder.setId(pair.first);
			builder.setStatus(pair.second);
			resp.addSingleCharges(builder.build());
		}
		return resp.build();
	}


	private int getFirstChargeStatus(int nowDay, FirstChargeConfig firstChargeConfig, SingleCharge singleCharge) {
		int status = 0;
		if (singleCharge != null) {
			if (singleCharge.getSelectedIndex().contains(firstChargeConfig.ID)) {
				status = 2;
			} else {
				if (DateUtil.diffDays(singleCharge.getDay() * 1000L) >= firstChargeConfig.Order - 1) {
					status = 1;
				}
			}
		}
		return status;
	}

	public boolean check(int cid) {
		FirstChargeConfig firstChargeConfig = FirstChargeManager.instance().getNullable(cid);
		if (firstChargeConfig == null || firstChargeConfig.ActivityiDIndex != this.id
				|| firstChargeConfig.Price == null || firstChargeConfig.Price.length == 0) {
			return false;
		}
		if (firstChargeConfig.Preconditions > 0) {
			FirstChargeConfig preConfig = FirstChargeManager.instance().getNullable(firstChargeConfig.Preconditions);
			if (preConfig == null || !chargeMap.containsKey(preConfig.ID)) {
				return false;
			}
		}

		if (chargeMap.containsKey(firstChargeConfig.ID)) {
			return false;
		}
		return true;
	}

	public void buy(int cid) {
		FirstChargeConfig firstChargeConfig = FirstChargeManager.instance().getNullable(cid);
		if (firstChargeConfig == null || firstChargeConfig.ActivityiDIndex != this.id
				|| chargeMap.containsKey(firstChargeConfig.ID)) {
			return;
		}
		Collection<FirstChargeConfig> list = FirstChargeManager.instance().list();
		for (FirstChargeConfig config : list) {
			if (firstChargeConfig.ActivityiDIndex == config.ActivityiDIndex && firstChargeConfig.ActivityiD == config.ActivityiD) {
				if (config.ID == cid || (config.Preconditions == 0 && config.Price.length == 0)) {
					SingleCharge charge = new SingleCharge();
					charge.setDay(DateUtil.currentTimeSeconds());
					chargeMap.putIfAbsent(config.ID, charge);
				}
			}
		}

		GameLogger.activity(player, id, firstChargeConfig.ActivityiD);
	}

	public List<RewardInfo> reward(int cid) {
		FirstChargeConfig firstChargeConfig = FirstChargeManager.instance().getNullable(cid);
		if (firstChargeConfig == null || firstChargeConfig.ActivityiDIndex != this.id) {
			return null;
		}
		SingleCharge singleCharge = chargeMap.get(cid);
		if (singleCharge == null) {
			return null;
		}
		int nowDay = DateUtil.getDay();
		int status = getFirstChargeStatus(nowDay, firstChargeConfig, singleCharge);
		if (status != 1) {
			return null;
		}
		singleCharge.getSelectedIndex().add(cid);

		if (isAllReward()) {
			player.getActivityModule().destroy(id, true);
		}

		return PlayerHelper.addResources(player, firstChargeConfig.Item, OpType.FirstCharge);
	}

	/** 
	 * 首冲的奖励，是否已经都领取完毕了。 
	 * @return
	 */
	private boolean isAllReward() {
		List<FirstChargeConfig> activityiDIndexList = FirstChargeManager.instance().getActivityiDIndexList(id);
		if (activityiDIndexList == null || activityiDIndexList.isEmpty()) {
			return false;
		}
		for (FirstChargeConfig firstChargeConfig : activityiDIndexList) {
			SingleCharge singleCharge = chargeMap.get(firstChargeConfig.ID);
			if (singleCharge == null || singleCharge.getSelectedIndex().isEmpty()) {
				return false;
			}
		}
		return true;
	}

	@Override
	public List<RewardInfo> receive(int id) {
		return null;
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public Message buildActivityShowInfo() {
		return buildActivityShowInfo(this.id);
	}

	public Map<Integer, SingleCharge> getChargeMap() {
		return chargeMap;
	}

}

class SingleCharge {
	/** 购买 时间（秒时间戳） */
	private int day;
	/** 领过的id，后来修改了，这里只能有一个 */
	private List<Integer> selectedIndex = new ArrayList<>();

	public int getDay() {
		return day;
	}

	public void setDay(int day) {
		this.day = day;
	}

	public List<Integer> getSelectedIndex() {
		return selectedIndex;
	}

	public void setSelectedIndex(List<Integer> selectedIndex) {
		this.selectedIndex = selectedIndex;
	}


}
