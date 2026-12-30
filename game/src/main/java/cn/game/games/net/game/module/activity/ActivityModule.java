package cn.game.games.net.game.module.activity;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonProperty;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.module.activity.impl.player.ActivityWestLucky;
import cn.game.games.net.game.module.activity.impl.player.CrossGuildWarPlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.CrossMinePlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.CrossWorldBossPlayerActivity;
import cn.game.games.net.game.module.activity.impl.player.FundPassSignActivity;
import cn.game.games.net.game.module.activity.impl.player.SevenDaysSignin;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.SevenDaysSigninConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.SevenDaysSigninManager;
import cn.game.protocol.protobuf.ActivityMsg.ActivityInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;

public class ActivityModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.PLAYER_CREATE, EventTypeEnum.NewDay, EventTypeEnum.NewWeek,
			EventTypeEnum.NewMonth, EventTypeEnum.LevelUp };
	/** 已经开始的活动，只是展示的不在这里。  */
	@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
	@Deprecated
	private Map<Integer, ActivityBase> activities = new HashMap<Integer, ActivityBase>();

	/** 开启过的一次性的活动 */
	@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
	@Deprecated
	private Set<Integer> disposableIds = new HashSet<>();

	/** 活动数据 */
	private PlayerActivityManager playerActivityManager;

	public Map<Integer, ActivityInfo> getShowState() {
		return playerActivityManager.getShowState();
	}

	@Override
	protected void initAfter() {
		if (playerActivityManager == null) {
			playerActivityManager = new PlayerActivityManager();
			playerActivityManager.setServerId(player.getServerId());
		}
		if (playerActivityManager.getPlayer() == null) {
			playerActivityManager.setPlayer(player);
		}
		// 老数据兼容处理
		if (!activities.isEmpty()) {
			playerActivityManager.setActivities(activities);
		}
		if (!disposableIds.isEmpty()) {
            playerActivityManager.setDisposableIds(disposableIds);
		}
	};

	private void initNewActivity() {
		List<ActivityConfig> openTypeList = ActivityManager.instance().getOpenTypeList(ActivityHelper.OPENTYPE_PLAYER_CREATE);
		if (openTypeList != null) {
			for (ActivityConfig activityConfig : openTypeList) {
				open(activityConfig.ID, false);
			}
		}
	}

	@Override
	public void initFromDbAfter() {
		// 冷重载先剔除废弃实例并回填 transient player 引用，再执行过期清理，避免 afterEnd/afterDestroy 触发 player 空指针
		Iterator<ActivityBase> preIterator = playerActivityManager.list().iterator();
		while (preIterator.hasNext()) {
			ActivityBase activityBase = preIterator.next();
			if (activityBase == null) {
				preIterator.remove();
				continue;
			}
			ActivityConfig activityConfig = ActivityManager.instance().getNullable(activityBase.getId());
			if (activityConfig == null
					|| !cn.game.games.core.clazz.ClassManager.getInstance().hasPlayerActivityClass(activityConfig.type)) {
				log.warn("检测并剔除历史废弃或未注册的玩家活动实例: playerId={}, activityId={}, type={}",
						playerId, activityBase.getId(), activityConfig == null ? "null" : activityConfig.type);
				preIterator.remove();
				continue;
			}
			if (activityBase instanceof PlayerActivityBase playerAct) {
				playerAct.bindPlayer(player);
			}
		}
		checkExpired();
		for (ActivityBase activityBase : playerActivityManager.list()) {
			activityBase.init(activityBase.getId(), player, false);
		}
//		if (disposableIds.isEmpty()) {// 兼容老数据
//			for (ActivityBase activityBase : activities.values()) {
//				ActivityConfig activityConfig = ActivityManager.instance().getNullable(activityBase.getId());
//				if (activityConfig == null) {
//					continue;
//				}
//				if (activityConfig.resetType == 0) {
//					disposableIds.add(activityBase.getId());
//				}
//			}
//		}
//		checkExpired();
	};


	@Override
	public void onLogin() {
		// 可能符合开启条件的新任务。
		playerActivityManager.checkAndOpenActivitys(player);
		playerActivityManager.endTimeTask();
		playerActivityManager.destroyTimeTask();
	}

	/** 
	 * 关闭过期的活动
	 */
	private void checkExpired() {
		playerActivityManager.checkExpired();
//		playerActivityManager.endTimeTask();
	}
	/**
	 * 关闭活动，依然保留活动数据
	 * @param id
	 */
	public void end(int id) {
		playerActivityManager.end(id,true);
	}
	/** 
	 * 彻底销毁活动，删除数据， 不再展示。 
	 * @param id
	 */
	public void destroy(int id) {
		playerActivityManager.destroy(id, true);
	}

	public void destroy(int id, boolean notify) {
		playerActivityManager.destroy(id, notify);
	}
	/** 
	 * 重置某个活动
	 * @param id
	 */
	public void reset(int id) {
		playerActivityManager.reset(id);
	}

	public void open(int id, boolean notify) {
		playerActivityManager.open(id, player, notify);
	}

	@SuppressWarnings("unchecked")
	public <T extends ActivityBase> T get(int id) {
		return (T) playerActivityManager.get(id);
	}

	/** 
	 * 重置活动
	 */
	public void refreshByType(int resetType) {
		Collection<ActivityConfig> list = ActivityManager.instance().list();
		for (ActivityConfig activityConfig : list) {
			if (activityConfig.resetType == resetType) {
				reset(activityConfig.ID);
			}
		}
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case PLAYER_CREATE: {
			initNewActivity();
			break;
		}
		case NewDay: {
//			checkExpired();
			refreshByType(1);
			playerActivityManager.newDay();
			checkResetCycleActivity();
			break;
		}
		case NewWeek: {
			refreshByType(2);
			break;
		}
		case NewMonth: {
			refreshByType(3);
			break;
		}
		case LevelUp: {
			int type = event.getIntParameter(0);
			int level = event.getIntParameter(1);
			int openType = 0 ; 
			if (type == Asset.playerExp.ID ) {
				openType = ActivityHelper.OPENTYPE_PLAYER_LEVEL;
			}else if (type == Asset.VIPExp.ID) {
				openType = ActivityHelper.OPENTYPE_PLAYER_VIP_LEVEL;
			}
			if (openType> 0) {
				List<ActivityConfig> openTypeList = ActivityManager.instance().getOpenTypeList(openType);
				for (ActivityConfig activityConfig : openTypeList) {
					if (activityConfig.openParam == level) {
						open(activityConfig.ID, true);
					}
				}
			}
			break;
		}
		}
	}
	//检查 并重置 类型 4 周期的活动
	private void checkResetCycleActivity() {
		List<ActivityConfig> cycleList = ActivityManager.instance().list().stream().filter(activityConfig -> activityConfig.resetType == 4).collect(Collectors.toList());
		cycleList.forEach(activityConfig -> {
			playerActivityManager.open(activityConfig.ID, player, true);
		});
	}

//	@Override
//	public Class<?>[] defaultDbMapperClass() {
//		return new Class[] { ActivityMapper.class };
//	}

	public PlayerActivityManager getPlayerActivityManager() {
		return playerActivityManager;
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
	}

	@Override
	protected int getInitOrder() {
		return INIT_PRIORITY_LOW;
	}

	@Override
	protected void afterResetForTest() {
		if (playerActivityManager == null) {
			initAfter();
		}
	}

	@Override
	public void checkModuleInvariants() {
		if (playerActivityManager == null) {
			throw new IllegalStateException("ActivityModule.playerActivityManager 不允许为 null");
		}
		for (ActivityBase activityBase : playerActivityManager.list()) {
			if (activityBase == null) {
				throw new IllegalStateException("ActivityModule 存在 null 活动实例");
			}
			if (activityBase instanceof FundPassSignActivity signActivity) {
				signActivity.checkActivityInvariants();
			} else if (activityBase instanceof SevenDaysSignin signin) {
				checkSevenDaysSigninInvariants(signin);
			} else if (activityBase instanceof ActivityWestLucky lucky) {
				checkWestLuckyInvariants(lucky);
			} else if (activityBase instanceof CrossWorldBossPlayerActivity bossAct) {
				checkCrossWorldBossPlayerInvariants(bossAct);
			} else if (activityBase instanceof CrossGuildWarPlayerActivity warAct) {
				checkCrossGuildWarPlayerInvariants(warAct);
			} else if (activityBase instanceof CrossMinePlayerActivity mineAct) {
				checkCrossMinePlayerInvariants(mineAct);
			}
		}
	}

	private void checkSevenDaysSigninInvariants(SevenDaysSignin signin) {
		if (signin.getSigninDay() < 0) {
			throw new IllegalStateException("SevenDaysSignin 签到天数不允许为负: activityId="
					+ signin.getId() + ", day=" + signin.getSigninDay());
		}
		List<Integer> extras = signin.getRewardExtra();
		if (extras == null) {
			throw new IllegalStateException("SevenDaysSignin.rewardExtra 不允许为 null: activityId=" + signin.getId());
		}
		Set<Integer> seen = new HashSet<>();
		for (Integer extId : extras) {
			if (extId == null || !seen.add(extId)) {
				throw new IllegalStateException("SevenDaysSignin.rewardExtra 存在 null 或重复项: activityId="
						+ signin.getId() + ", extId=" + extId);
			}
			SevenDaysSigninConfig cfg = SevenDaysSigninManager.instance().getNullable(extId);
			if (cfg != null && (cfg.ActivityID != signin.getId() || signin.getSigninDay() < cfg.Days)) {
				throw new IllegalStateException("SevenDaysSignin.rewardExtra 存在跨活动或越级领奖记录: activityId="
						+ signin.getId() + ", extId=" + extId + ", day=" + signin.getSigninDay());
			}
		}
	}

	private void checkWestLuckyInvariants(ActivityWestLucky lucky) {
		if (lucky.getTotalNum() < 0 || lucky.getTodayCount() < 0) {
			throw new IllegalStateException("ActivityWestLucky 抽奖次数不允许为负: activityId=" + lucky.getId()
					+ ", totalNum=" + lucky.getTotalNum() + ", todayCount=" + lucky.getTodayCount());
		}
		List<Integer> rewardIdx = lucky.getRewardIndexList();
		if (rewardIdx == null) {
			throw new IllegalStateException("ActivityWestLucky.rewardIndexList 不允许为 null: activityId=" + lucky.getId());
		}
		Set<Integer> seen = new HashSet<>();
		for (Integer idx : rewardIdx) {
			if (idx == null || idx < 0 || !seen.add(idx)) {
				throw new IllegalStateException("ActivityWestLucky.rewardIndexList 存在非法或重复索引: activityId="
						+ lucky.getId() + ", idx=" + idx);
			}
		}
		Map<Integer, Integer> buyMap = lucky.getBuyIdMap();
		if (buyMap == null) {
			throw new IllegalStateException("ActivityWestLucky.buyIdMap 不允许为 null: activityId=" + lucky.getId());
		}
		for (Map.Entry<Integer, Integer> entry : buyMap.entrySet()) {
			if (entry.getValue() == null || entry.getValue() < 0) {
				throw new IllegalStateException("ActivityWestLucky.buyIdMap 存在非法购买次数: activityId="
						+ lucky.getId() + ", packId=" + entry.getKey() + ", count=" + entry.getValue());
			}
		}
	}

	private void checkCrossWorldBossPlayerInvariants(CrossWorldBossPlayerActivity act) {
		if (act.getDailyUsedCount() < 0 || act.getDailyBoughtCount() < 0
				|| act.getMyTotalDamage() < 0L || act.getMyRank() < 0) {
			throw new IllegalStateException("CrossWorldBossPlayerActivity 数值字段不允许为负: activityId=" + act.getId());
		}
		Set<Integer> claimed = act.getClaimedMilestoneIds();
		if (claimed == null) {
			throw new IllegalStateException("CrossWorldBossPlayerActivity.claimedMilestoneIds 不允许为 null");
		}
		for (Integer mid : claimed) {
			if (mid == null || mid < 1) {
				throw new IllegalStateException("CrossWorldBossPlayerActivity 存在非法里程碑ID: " + mid);
			}
		}
	}

	private void checkCrossGuildWarPlayerInvariants(CrossGuildWarPlayerActivity act) {
		if (act.getDailyUsedCount() < 0 || act.getDailyBoughtCount() < 0
				|| act.getLockedGuildId() < 0L || act.getMyScore() < 0L
				|| act.getMyGuildTotalScore() < 0L || act.getMyGuildRank() < 0) {
			throw new IllegalStateException("CrossGuildWarPlayerActivity 数值字段不允许为负: activityId=" + act.getId());
		}
		if (act.getClaimedPersonalMilestoneIds() == null || act.getClaimedGuildMilestoneIds() == null) {
			throw new IllegalStateException("CrossGuildWarPlayerActivity 里程碑领取集合不允许为 null");
		}
		for (Integer mid : act.getClaimedPersonalMilestoneIds()) {
			if (mid == null || mid < 1) {
				throw new IllegalStateException("CrossGuildWarPlayerActivity 存在非法个人里程碑ID: " + mid);
			}
		}
		for (Integer mid : act.getClaimedGuildMilestoneIds()) {
			if (mid == null || mid < 1) {
				throw new IllegalStateException("CrossGuildWarPlayerActivity 存在非法宗门里程碑ID: " + mid);
			}
		}
	}

	private void checkCrossMinePlayerInvariants(CrossMinePlayerActivity act) {
		if (act.getDailyUsedCount() < 0 || act.getDailyBoughtCount() < 0 || act.getMyTotalScore() < 0L) {
			throw new IllegalStateException("CrossMinePlayerActivity 数值字段不允许为负: activityId=" + act.getId());
		}
	}
}
