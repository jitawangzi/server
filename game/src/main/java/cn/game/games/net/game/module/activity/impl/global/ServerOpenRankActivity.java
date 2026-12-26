package cn.game.games.net.game.module.activity.impl.global;



import cn.game.core.base.ServerContext;
import cn.game.core.event.ServerEventTypeEnum;
import cn.game.games.core.event.server.ServerEvent;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.GameConstants;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.GameActivityBase;
import cn.game.games.net.game.module.rank.RankHelper;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.protocol.generated.config.ActivityServerOpenRankConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.ActivityServerOpenRankManager;

@ActivityType(type = ActivityTypeEnum.ServerOpenRank)
public class ServerOpenRankActivity extends GameActivityBase {
	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ServerOpenRankActivity.class);
	private static final ServerEventTypeEnum[] eventTypes = new ServerEventTypeEnum[] { ServerEventTypeEnum.NewDay };
	private transient int lastRefreshedDay = -1;

	@Override
	public ServerEventTypeEnum[] getEventTypes() {
		return eventTypes;
	}

	@Override
	protected void afterStart() {
		refresh();
	}

	@Override
	public boolean newDay() {
		refresh();
		return super.newDay();
	}

	@Override
	public void handleEvent(ServerEvent event) {

		switch (event.getType()) {
		case NewDay:
			refresh();
			break;
		default:
			break;
		}

	}

	private synchronized void refresh() {
		if (ServerContext.getInstance().isLeader() == false) {
			return;
		}
		int serverOpenDay = ServerHelper.getServerOpenDay(serverId);
		if (lastRefreshedDay == serverOpenDay) {
			return;
		}
		lastRefreshedDay = serverOpenDay;
		ActivityServerOpenRankConfig yestodayConfig = ActivityServerOpenRankManager.instance().getNullable(serverOpenDay -1);
		ActivityServerOpenRankConfig todayConfig = ActivityServerOpenRankManager.instance().getNullable(serverOpenDay);
		if (todayConfig != null && todayConfig.RewardRankId == RankType.DaShengLeiTaiServerOpenActivity.ID) {
			// 大圣擂台榜，等待日榜数据复制完成作为初始数据
			try {
				cn.game.util.LuaScriptUtil.CopyResult copyRes = RankHelper.copyRank(
						serverId, RankType.DaShengLeiTaiDay, RankType.DaShengLeiTaiServerOpenActivity,
						todayConfig.PlayerCount * 2, GameConstants.BOT_MAX_ID)
						.toCompletableFuture().join();
				if (copyRes == null) {
					log.error("ServerOpenRankActivity copy DaShengLeiTaiDay returned null: serverId={}, day={}", serverId, serverOpenDay);
				}
			} catch (Exception e) {
				log.error("ServerOpenRankActivity copy DaShengLeiTaiDay failed: serverId={}, day={}", serverId, serverOpenDay, e);
			}
		}
		// 复制前一天的排行榜，作为历史数据显示；必须等待复制确切完成后再触发结算，杜绝 DEL dest 空窗期漏发奖励
		if (yestodayConfig != null) {
			RankType sourceRankType = RankType.get(yestodayConfig.RankID);
			RankType targetRankType = RankType.get(yestodayConfig.RewardRankId);
			if (targetRankType != RankType.DaShengLeiTaiServerOpenActivity) {
				try {
					cn.game.util.LuaScriptUtil.CopyResult copyRes = RankHelper.copyRank(
							serverId, sourceRankType, targetRankType, yestodayConfig.PlayerCount)
							.toCompletableFuture().join();
					if (copyRes == null) {
						log.error("ServerOpenRankActivity copyRank returned null, aborting reward: serverId={}, src={}, dest={}",
								serverId, sourceRankType, targetRankType);
						return;
					}
				} catch (Exception e) {
					log.error("ServerOpenRankActivity copyRank failed, aborting reward: serverId={}, src={}, dest={}",
							serverId, sourceRankType, targetRankType, e);
					return;
				}
			}
			// 结算前一天的排行榜奖励
			RankService.getInstance().serverOpenActivityReward(new String[] { serverId }, yestodayConfig.RewardRankId);
			// 结算总榜
			if (serverOpenDay - 1 == ActivityServerOpenRankManager.instance().list().size()) {
				RankService.getInstance().reward(new String[] { serverId }, RankType.TotalServerOpenActivity.ID);
			}
		}
	}



}
