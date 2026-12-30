package cn.game.games.net.game.module.guild;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;

import cn.game.games.cache.entity.GuildJoin;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.cache.GameCacheService;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.cross.guild.service.GuildServiceInterface;
import cn.game.games.net.data.mapper.GuildJoinMapper;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.module.quest.QuestModule;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.GuildDonateConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.QuestTypeEnum;
import cn.game.protocol.generated.manager.GuildDonateManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.GuildMsg;
import cn.game.protocol.protobuf.GuildMsg.GuildPersonalInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildShowInfo;
import cn.game.protocol.protobuf.PlayerMsg;
import cn.game.util.DateUtil;
import cn.game.util.IntMapWrapper;
import io.vertx.core.Future;

public class GuildModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] {EventTypeEnum.PLAYER_CREATE,EventTypeEnum.GetItem, EventTypeEnum.NewDay, EventTypeEnum.LoginFinish,
			EventTypeEnum.GuildDonate };
	/** 上一个公会的id */
	private long lastId;
	/** 公会反复加入次数 * */
	int disbandCount;

	/**
	 * 下次加入公会的时间 第二次及后续解散时，宗主需要1小时才可加入其它公会（GuildSuzerainCD）
	 * 第二次及后续退出时，需要1小时才可加入其它公会（GuildMemberCD）*
	 */
	long nextJoinTimer;
	/** 加入时间 */
	long joinTime;
	/** 申请过加入公会列表 */
	List<Long> applyJoinList = new ArrayList<>();
	private boolean inited = false;

	/** 每日捐献次数记录 */
	private IntMapWrapper donateMap = new IntMapWrapper();
	/** 当日砍价次数 */
	private int bargainCount;
	/** 砍价后是否购买 */
	private boolean isBargainBuy;
	private transient GuildJoin guildJoin;

	public int getDisbandCount() {
		return disbandCount;
	}

	public void setDisbandCount(int disbandCount) {
		this.disbandCount = disbandCount;
	}

	public long getNextJoinTimer() {
		return nextJoinTimer;
	}

	public void setNextJoinTimer(long nextJoinTimer) {
		this.nextJoinTimer = nextJoinTimer;
	}

	public long getJoinTime() {
		return joinTime;
	}

	@Override
	public void buildPlayerAllInfo(PlayerMsg.PlayerAllInfo.Builder builder) {
		// 公会信息
		builder.setGuildId(player.getGuildId());
		builder.addAllApplyGuildIds(applyJoinList);
		builder.setGuildQuitCount(disbandCount);
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	protected Class<?>[] defaultDbMapperClass() {
		return new Class<?>[] { GuildJoinMapper.class };
	};

	@Override
	protected String[] defaultSelectMethodName() {
		return new String[] { MapperConstant.selectByPrimaryKey };
	}

	@Override
	protected void initFromDb(ListIterator<?> iterator) {
		GuildJoin guildJoin = (GuildJoin) iterator.next();
		this.guildJoin = guildJoin;
	}

	@Override
	public void onLogin() {
		checkGuild();
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case PLAYER_CREATE -> { 
			// 砍价默认为1次
			player.getCurrencyModule().setCount(Asset.GuildBargain.ID, 1);
		}
		case NewDay -> { // 跨天刷新公会任务
			initGuildTask();
			donateMap.clear();
			// 砍价重置为1次
			player.getCurrencyModule().setCount(Asset.GuildBargain.ID, 1);
			player.getCurrencyModule().setCount(Asset.GuildQuestPoint.ID, 0);
			bargainCount = 0;
			isBargainBuy = false;
		}
		case GetItem -> {
			// 可能更新公会资源
			if (player.getGuildId() > 0) {
				int id = event.get(0);
				int count = event.get(1);
				if (id == Asset.GuildExp.ID || id == Asset.GuildPoint.ID || id == Asset.GuildContribute.ID) {
					try {
						GuildServiceInterface guildProxy = ServerHelper.getGuildProxy(player.getGuildId());
						int newLevel = guildProxy.addGuildAsset(player.getGuildId(), playerId, id, count);
						if (newLevel > 0) {
							// 公会升级了
							GameLogger.guildUpgrade(player, count, newLevel);
						}
					} catch (Exception e) {
						log.error("addGuildAsset failed! guildId={}, playerId={}, assetId={}, value={}, cause={}",
								player.getGuildId(), playerId, id, count, e.getMessage());
					}
				}
			}
		}
		case GuildDonate -> {
			try {
				GuildServiceInterface guildProxy = ServerHelper.getGuildProxy(player.getGuildId());
				guildProxy.donate(player.getGuildId(), playerId, event.get(0));
			} catch (Exception e) {
				log.error("sync donate to cross guild failed, guildId: {}, playerId: {}", player.getGuildId(), playerId, e);
			}
		}
		}
	}

	public void initGuildTask() {
		QuestModule questModule = player.getQuestModule();
		questModule.refreshQuest(QuestTypeEnum.Guild,true);
	}

	private void checkGuild() {
		// 现在没有公会
		if (guildJoin == null) {
			// 离线期间被退出了
			if (lastId > 0) {
				quit(1);
			} else {
				// 一直没有,忽略
			}
		} else {
			// 有公会
			if (guildJoin.getGuildId() != lastId) {
				join(player.getGuildId());
			} else {
				// 已经有公会了,并且没有变化
			}
		}
	}

	/** 
	 * 初次新加入一个工会
	 */
	private void initFirstTime() {

		initGuildTask();
		player.getShopModule().refreshShopByShopType(17);
	}

	/** 
	 * 由一个工会退出后，  加入到另外一个工会时
	 */
	private void change() {
//        refreshGuildTask();
//        player.getShopModule().refreshGuildShop(17);
	}

	public void kickGuild(GuildMsg.GuildQuitPush_40000024 quitGuildMsg) {
		quit(quitGuildMsg.getQuitType());
		player.getGameClient().sendProtocol(quitGuildMsg);
	}

	public void joinGuild(GuildMsg.GuildJoinPush_40000044 req) {
		join(req.getGuild().getId());
	}

	public void joinAndPush(GuildMsg.GuildJoinPush_40000044 req) {
		joinGuild(req);
		player.getGameClient().sendProtocol(req);
	}

	/** 
	 * 退出一个公会
	 * 	 * @param quitType 0 自己退出 1 会长踢出 2 会长主动解散 3 公会活跃度低强制解散

	 */
	public void quit(int quitType) {
		if (guildJoin == null && lastId <= 0) { // 不在公会（幂等忽略重复退会推送）
			return;
		}
		long oldGuildId = guildJoin != null ? guildJoin.getGuildId() : lastId;
		GameLogger.guildJoin(player, oldGuildId, 2);

		if (guildJoin != null) {
			guildJoin.delete();
			guildJoin = null;
		}
		lastId = 0;
		player.getData().setUnionId(0);
		player.getCurrencyModule().setCount(Asset.GuildContribute.ID, 0);
		this.disbandCount++;
		// 第二次及后续主动退出/单人解散时，需要冷却才可加入其它公会（GuildMemberCD）
		if (this.disbandCount > 1 && (quitType == 0 || quitType == 4)) {
			setNextJoinTimer(DateUtil.currentTimeMillis() + GlobalConst.GuildMemberCD * 1000L);
		}
	}

	public void join(long guildId) {
		boolean isFirstJoin = true;
		// 之前已加入过公会（inited 持久标记）时不再重复触发首次入会刷新
		if (inited || lastId > 0) {
			change();
			isFirstJoin = false;
		} else {
			initFirstTime();
		}

		long now = DateUtil.currentTimeMillis();
		lastId = guildId;
		this.joinTime = now;
		applyJoinList.clear();
		inited = true;

		if (guildJoin == null) {
			guildJoin = new GuildJoin();
			guildJoin.setPlayerId(playerId);
			guildJoin.setGuildId(guildId);
			guildJoin.setCreateTime(now);
		}
		// 离线审批通过路径下 guildJoin 已由 DB 加载，仍需同步 PlayerData.unionId
		player.getData().setUnionId(guildId);
		GameLogger.guildJoin(player, guildId, 1);
		player.fireAndHandleEvent(EventTypeEnum.GuildJoin, guildId, isFirstJoin);
	}

	public List<Long> getApplyJoinList() {
		return applyJoinList;
	}

	public void setApplyJoinList(List<Long> applyJoinList) {
		this.applyJoinList = applyJoinList;
	}

	public void removeApplyJoinList(Long guildId) {
		applyJoinList.remove(guildId);
	}

	public IntMapWrapper getDonateMap() {
		return donateMap;
	}

	public GuildPersonalInfo toPersonalInfo() {
		GuildPersonalInfo.Builder builder = GuildPersonalInfo.newBuilder();
		builder.setIsBargainBuy(isBargainBuy);
		builder.setBargainCount(bargainCount);
		builder.putAllDonate(donateMap.getMap());

		return builder.build();
	}
	
	public void checkJoinCd() {
        long nextJoinTimer = getNextJoinTimer();
        if (nextJoinTimer != 0 && DateUtil.currentTimeMillis() < nextJoinTimer) {
        	player.fail(ErrorMsgEnum.zong_men_apply_join_timer);
        }
	}

	public boolean isInited() {
		return inited;
	}

	public int getBargainCount() {
		return bargainCount;
	}

	public boolean isBargainBuy() {
		return isBargainBuy;
	}

	public void setBargainCount(int bargainCount) {
		this.bargainCount = bargainCount;
	}

	public void setBargainBuy(boolean isBargainBuy) {
		this.isBargainBuy = isBargainBuy;
	}

	public long getGuildId() {
		if (guildJoin == null) {
			return 0;
		}
		return guildJoin.getGuildId();
	}

	public boolean hasGuild() {
		return guildJoin != null;
	}
	
	public boolean hasRed() {
		if (!hasGuild()) {
			return false ; 
		}
        Collection<GuildDonateConfig> guildDonateConfigs = GuildDonateManager.instance().list();
        for (GuildDonateConfig guildDonateConfig : guildDonateConfigs) {
			if (guildDonateConfig.Price.length == 0 && donateMap.getValue(guildDonateConfig.ID) < guildDonateConfig.DayCount) {
				return true;
			}
		}
        int playerGuildLevel = GameCacheService.getInstance().getPlayerGuildLevel(playerId); 
		if (playerGuildLevel >= GlobalConst.GuildBargainLevel &&  player.getCurrencyModule().getCount(Asset.GuildBargain.ID) > 0) {
			return true;
		}
		GuildServiceInterface guildProxy = ServerHelper.getGuildProxy(getGuildId()); 
		boolean hasPendingApplication =  guildProxy.hasPendingApplication(player.getGuildId(), playerId); 
		if (hasPendingApplication) {
			return true; 
		}
		return false; 
	}

	/**
	 * 只读内生不变量校验：校验公会成员归属映射、冷却计数、申请列表与每日捐献记录一致性。
	 */
	@Override
	public void checkModuleInvariants() {
		if (applyJoinList == null) {
			throw new IllegalStateException("GuildModule.applyJoinList must not be null");
		}
		if (donateMap == null || donateMap.getMap() == null) {
			throw new IllegalStateException("GuildModule.donateMap must not be null");
		}
		if (disbandCount < 0) {
			throw new IllegalStateException("GuildModule.disbandCount must be >= 0, actual=" + disbandCount);
		}
		if (nextJoinTimer < 0) {
			throw new IllegalStateException("GuildModule.nextJoinTimer must be >= 0, actual=" + nextJoinTimer);
		}
		if (joinTime < 0) {
			throw new IllegalStateException("GuildModule.joinTime must be >= 0, actual=" + joinTime);
		}
		if (bargainCount < 0) {
			throw new IllegalStateException("GuildModule.bargainCount must be >= 0, actual=" + bargainCount);
		}
		Set<Long> seenApply = new HashSet<>(applyJoinList.size());
		for (Long applyGuildId : applyJoinList) {
			if (applyGuildId == null || applyGuildId <= 0) {
				throw new IllegalStateException("GuildModule.applyJoinList contains non-positive guildId=" + applyGuildId);
			}
			if (!seenApply.add(applyGuildId)) {
				throw new IllegalStateException("GuildModule.applyJoinList contains duplicate guildId=" + applyGuildId);
			}
		}
		for (Map.Entry<Integer, Integer> entry : donateMap.getMap().entrySet()) {
			Integer donateId = entry.getKey();
			Integer usedCount = entry.getValue();
			if (donateId == null || donateId <= 0 || usedCount == null || usedCount < 0) {
				throw new IllegalStateException(
						"GuildModule.donateMap invalid entry id=" + donateId + ", count=" + usedCount);
			}
			if (GuildDonateManager.instance() != null) {
				GuildDonateConfig cfg = GuildDonateManager.instance().getNullable(donateId);
				if (cfg == null) {
					throw new IllegalStateException("GuildModule.donateMap unknown config id=" + donateId);
				}
				if (usedCount > cfg.DayCount) {
					throw new IllegalStateException("GuildModule.donateMap count exceeds DayCount id=" + donateId
							+ ", count=" + usedCount + ", dayCount=" + cfg.DayCount);
				}
			}
		}
		if (guildJoin != null) {
			if (guildJoin.getGuildId() <= 0) {
				throw new IllegalStateException("GuildModule.guildJoin guildId must be > 0, actual=" + guildJoin.getGuildId());
			}
			if (guildJoin.getPlayerId() != playerId) {
				throw new IllegalStateException("GuildModule.guildJoin owner mismatch playerId=" + playerId
						+ ", guildJoinPlayerId=" + guildJoin.getPlayerId());
			}
			if (player != null && player.getData() != null && player.getData().getUnionId() != guildJoin.getGuildId()) {
				throw new IllegalStateException("GuildModule unionId mismatch playerData.unionId="
						+ player.getData().getUnionId() + ", guildJoin.guildId=" + guildJoin.getGuildId());
			}
		} else {
			if (player != null && player.getData() != null && player.getData().getUnionId() != 0) {
				throw new IllegalStateException(
						"GuildModule without guildJoin must have unionId=0, actual=" + player.getData().getUnionId());
			}
		}
	}
}
