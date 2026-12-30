package cn.game.games.net.game.module.activity.impl.player;

import java.util.ArrayList;
import java.util.List;

import com.google.protobuf.Message;

import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.PlayerActivityBase;
import cn.game.games.net.game.module.award.Goods;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.SevenDaysSigninConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.SevenDaysSigninManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ActivityMsg.ActivitySevenDaysSigninInfoResponse_11000025;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.GameUtil;

@ActivityType(type = ActivityTypeEnum.SevenDaysSignin)
public class SevenDaysSignin extends PlayerActivityBase {
	private static transient EventTypeEnum[] events = new EventTypeEnum[] {EventTypeEnum.LoginSuccess };
	/** 今天登陆是否签到了 */
	private boolean isSignin;
	/** 最近一次签到的自然日标识，用于跨 00:00 后 NewDay 事件尚未到达时的惰性重置 */
	private int lastSigninDay;
	/** 已经签到的天数   1 - 7 */
	private int day;
	/** 领取过的额外奖励 */
	private List<Integer> rewardExtra = new ArrayList<>();

	/**
	 * 防卫性跨天惰性重置：若已跨自然日且上次签到记录明确属于前一日，则即时释放当日签到锁
	 */
	public void ensureDailyReset() {
		if (isSignin && lastSigninDay > 0 && lastSigninDay != DateUtil.getDay()) {
			isSignin = false;
		}
	}

	@Override
	public Message buildActivityShowInfo() {
		ensureDailyReset();
		ActivitySevenDaysSigninInfoResponse_11000025.Builder builder = ActivitySevenDaysSigninInfoResponse_11000025.newBuilder();
		builder.setActivityId(id);
		builder.setDay(day);
		builder.setCanSignin(!isSignin);
		builder.addAllExtRewardIds(rewardExtra);
		return builder.build();
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()){
			case LoginSuccess -> checkIsOver();
		}
	}

	private void checkIsOver() {
		ActivityConfig activityConfig = ActivityManager.instance().get(getId());
		if (day == getSevenDaysSigninConfigList(id).size() && activityConfig.resetType != 4) {//7日签到结束就销毁
			player.getActivityModule().destroy(super.id, true);
		}
	}

	@Override
	public boolean newDay() {
		// 若今日已通过惰性跨天完成签到，延迟到达的 NewDay 事件绝不可二次解锁今日签到
		if (isSignin && lastSigninDay == DateUtil.getDay()) {
			return false;
		}
		isSignin = false;
		lastSigninDay = 0;
		return true;
	}

	List<SevenDaysSigninConfig> getSevenDaysSigninConfigList(int activityId) {
		return SevenDaysSigninManager.instance().list().stream().filter(config -> config.ActivityID == activityId).toList();
	}

	public SevenDaysSigninConfig getSevenDaysSigninConfig(int day) {
		for (SevenDaysSigninConfig config : getSevenDaysSigninConfigList(id)) {
			if (config.Days == day + 1) {
				return config;
			}
		}
		return null;
	}

	public SevenDaysSigninConfig  getSevenDaysSigninConfig(){
		return getSevenDaysSigninConfig(day);
	}

	@Override
	public List<RewardInfo> receive(int taskId) {
		ensureDailyReset();
		if (isSignin) {
			return null;
		}
		SevenDaysSigninConfig config = getSevenDaysSigninConfig(day);
		if (config == null) {
			return null;
		}
		int addRadio = 0;
		if (getSevenDaysSigninConfigList(this.getId()).size() > 7 ){//月卡才有加成，7日的 没有加成
			addRadio = player.getWelfareValue(WelfareTypeEnum.MonthClock);
		}
		//月卡加成额外掉落
		int[][] drops =  GameUtil.arrayZoomBy10k(config.Item, addRadio);
		List<RewardInfo> resources = PlayerHelper.addResources(player, drops, OpType.SevenDaysSignin);
		day++;
		isSignin = true;
		lastSigninDay = DateUtil.getDay();
		GameLogger.activity(player, super.id, day);
		checkIsOver();
		return resources;
	}

	@Override
	public long calcEndTime() {
		ActivityConfig activityConfig = ActivityManager.instance().get(getId());
		if (activityConfig.resetType == 4){
			int endDay = getSevenDaysSigninConfigList(getId()).size() - day;
			return DateUtil.nextDayStartTime(endDay);
		} else {
			return super.calcEndTime();
		}
	}

	public List<RewardInfo> rewardExtra(SevenDaysSigninConfig config) {
		if (config == null || config.ActivityID != this.id || config.Reward1 == null || config.Reward1.length == 0
				|| this.day < config.Days || rewardExtra.contains(config.ID)) {
			return null;
		}
		rewardExtra.add(config.ID);
		GameLogger.activity(player, super.id, day);
		return PlayerHelper.addResources(player, config.Reward1, OpType.SevenDaysSignin);
	}

	public List<Integer> getRewardExtra() {
		return rewardExtra;
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	public boolean isSignin() {
		ensureDailyReset();
		return isSignin;
	}

	@Override
	public void afterDestroy() {
		List<Goods> drops = new ArrayList<>();
    	getSevenDaysSigninConfigList(id).forEach(
            config -> {
              if (config.Reward1.length > 0 && !rewardExtra.contains(config.ID)) {
                drops.addAll(Goods.valueOf(config.Reward1));
              }
            });
//		MailHelper.sendMail(player.getPlayerId(), 20, drops, true);
	}

	public int getSigninDay() {
		return day;
	}
}
