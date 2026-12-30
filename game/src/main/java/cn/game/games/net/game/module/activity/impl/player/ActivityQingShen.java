package cn.game.games.net.game.module.activity.impl.player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.protobuf.Message;

import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.QuestHelper;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.PlayerActivityBase;
import cn.game.games.net.game.module.quest.Quest;
import cn.game.games.net.game.module.quest.QuestModule;
import cn.game.protocol.generated.config.ActivityQingShenConfig;
import cn.game.protocol.generated.config.QuestConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.manager.ActivityQingShenManager;
import cn.game.protocol.generated.manager.QuestManager;
import cn.game.protocol.protobuf.ActivityMsg;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;

@ActivityType(type = ActivityTypeEnum.ActivityQingShen)
public class ActivityQingShen extends PlayerActivityBase {
	int round;
	List<Integer> rewardIdList = new ArrayList<>();

	private static transient EventTypeEnum[] events = new EventTypeEnum[] {EventTypeEnum.QuestReward,EventTypeEnum.QuestFinish,EventTypeEnum.LoginSuccess};

	@Override
	public Message buildActivityShowInfo() {
		ActivityMsg.ActivityQingShenInfoResponse_11000072.Builder res = ActivityMsg.ActivityQingShenInfoResponse_11000072.newBuilder()
				.setActivityId(getId())
				.setRound(round);
		List<ActivityQingShenConfig> configList = getRoundConfigList(this.round);
		if (!configList.isEmpty()){
			res.setRoundTaskId(configList.get(Math.max(0,configList.size() - 1)).taskID);
		}
		for(int i = 0; i < configList.size() - 1; i++) {
			res.addTaskIds(configList.get(i).taskID);
		}
		return res.build();
	}

	List<ActivityQingShenConfig> getConfigList() {
		return ActivityQingShenManager.instance().getActivityiDList(id);
	}
	public List<ActivityQingShenConfig> getRoundConfigList(int round){
		return getConfigList().stream().filter(activityQingShenConfig -> activityQingShenConfig.Round == round).toList();
	}
	int getMaxRound(){
		int maxRound = 0;
		for (ActivityQingShenConfig config : getConfigList()) {
		    if (config.Round > maxRound){
				maxRound = config.Round;
			}
		}
		return maxRound;
	}

	@Override
	public boolean newDay() {
		return true;
	}

	@Override
	public List<RewardInfo> receive(int id) {
		QuestModule questModule = player.getQuestModule();
		List<RewardInfo> rewards = questModule.receive(id);
		if (rewards == null) {
			return null;
		}
		if (!rewardIdList.contains(id)) {
			rewardIdList.add(id);
		}
		return rewards;
	}

	@Override
	public int canReceive(List<Integer> ids) {
		Set<Integer> owned = new HashSet<>();
		for (ActivityQingShenConfig cfg : getRoundConfigList(this.round)) {
			owned.add(cfg.taskID);
		}
		return canReceive(ids, rewardIdList, owned);
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void afterStart() {
		round = 0;
		refreshActivity();
		initActivityTask();
	}

	private void refreshActivity() {
		round++;
		int maxRound = getMaxRound();
		if (round > maxRound){
			round = maxRound;
			return;
		}
		GameLogger.activity(player, id, round);
	}

	private void initActivityTask() {
		openRoundTaskList(this.round);
	}

	private void openRoundTaskList(int round) {
		List<ActivityQingShenConfig> newTaskIdList = getRoundConfigList(round);
		QuestModule questModule = player.getQuestModule();
		newTaskIdList.forEach(activityQingShenConfig -> {
			questModule.remove(activityQingShenConfig.taskID);
			if (rewardIdList.contains(activityQingShenConfig.taskID)) rewardIdList.remove(Integer.valueOf(activityQingShenConfig.taskID));
			questModule.open(activityQingShenConfig.taskID,true);
				log.info(String.format("create new taskId:%d, activityId:%d, round:%d  pid:%d,",activityQingShenConfig.taskID,id,round,player.getPlayerId()));
		});
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		if (event.getType() == EventTypeEnum.QuestReward){
			int taskId = event.getIntParameter(0);
			List<ActivityQingShenConfig> roundConfigList = getRoundConfigList(this.round);
			if (!roundConfigList.isEmpty()) {
				int roundTaskId = roundConfigList.get(Math.max(0, roundConfigList.size() - 1)).taskID;
				if (taskId == roundTaskId) {
					log.info(String.format("open next round:%d, pid:%d, activityId:%d", round, player.getPlayerId(), id));
					refreshActivity();
					player.getGameClient().sendProtocol(buildActivityShowInfo());
				}
			}
		} else if (event.getType() == EventTypeEnum.QuestFinish){
			int taskId = event.getIntParameter(0);
			for (int i = round; i <= getMaxRound(); i++) {
				List<ActivityQingShenConfig> roundConfigList = getRoundConfigList(i);
				if (roundConfigList.size() >= 2) {
					int maxRoundId = roundConfigList.get(roundConfigList.size() - 2).taskID;
					if (taskId == maxRoundId) {
						openRoundTaskList(i + 1);
					}
				}
			}
		} else if (event.getType() == EventTypeEnum.LoginSuccess) {//修复 线上 少数玩家 请神的活动任务 未注册到 QuestModule 模块 导致数据错误问题
			List<ActivityQingShenConfig> roundConfigList = getRoundConfigList(round);
			if (!roundConfigList.isEmpty()) {
				QuestModule questModule = player.getQuestModule();
				if (questModule.get(roundConfigList.get(0).taskID) == null) {
					openRoundTaskList(round);
				}
			}
		}
	}

	@Override
	public void afterEnd() {
		if (player == null) {
			return;
		}
		QuestModule questModule = player.getQuestModule();
		getConfigList().forEach(activityQingShenConfig -> {
			if (!rewardIdList.contains(activityQingShenConfig.taskID)) {
				Quest quest = questModule.get(activityQingShenConfig.taskID);
				if (quest != null && quest.getState() == QuestHelper.CAN_GIVEWARD) {
					QuestConfig questConfig = QuestManager.instance().getNullable(quest.getId());
					if (questConfig != null) {
						MailHelper.sendMail(player.getPlayerId(), 10, PlayerHelper.randomReward(questConfig.Reward), true);
					}
				}
			}
			//活动结束  删除活动相关的任务
			questModule.remove(activityQingShenConfig.taskID);
		});
	}

	public int getRound() {
		return this.round;
	}
}
