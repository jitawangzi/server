package cn.game.games.net.cross.guild;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.config.GuildBargainConfig;
import cn.game.protocol.generated.manager.GuildBargainManager;
import cn.game.protocol.protobuf.GuildMsg;
import cn.game.util.Rnd;
import io.vertx.core.Future;

/**    
 * 公会砍价
 * 2025年2月14日 12:02:19
 * @author SYQ
 */
public class GuildBargain implements GuildConstants.GuildEventHandler {
	private long guildId;
	/** 累计砍下来的数量 */
	private int bargainTotalNum;
	/** 累计砍价次数 */
	private int bargainTimes;
	/** 刷新出来的砍价物品id ： GuildBargain 表id */
	private int bargainItemId;
	/** 砍价数量记录 */
	private Map<String, Integer> bargainLogMap = new HashMap<>();

	void init() {
		initBargain();
	}

	private void refreshBargain() {
		bargainLogMap.clear();
		bargainTotalNum = 0;
		bargainTimes = 0;
		Guild guild = GuildManager.getInstance().getGuild(guildId); 
		List<GuildBargainConfig> levelList = GuildBargainManager.instance().getLevelList(guild.getLv()); 
		GuildBargainConfig guildBargainConfig = Rnd.randomElement(levelList); 
		bargainItemId = guildBargainConfig.ID;
	}
	public void initBargain() {
		List<GuildBargainConfig> levelList = GuildBargainManager.instance().getLevelList(1); 
		GuildBargainConfig guildBargainConfig = Rnd.randomElement(levelList); 
		bargainItemId = guildBargainConfig.ID;
	}

	/**
	 * 执行砍价操作
	 * @param member 砍价成员
	 * @return 砍价数量
	 */
	public int performBargain(long playerId,int level) {
		GuildBargainConfig guildBargainConfig = GuildBargainManager.instance().get(bargainItemId);
		int curMax = guildBargainConfig.Price[1] - bargainTotalNum;
		int[] range = bargainTimes >= guildBargainConfig.Bargain.length - 1
				? guildBargainConfig.Bargain[guildBargainConfig.Bargain.length - 1]
				: guildBargainConfig.Bargain[bargainTimes];
		float rangeLow = range[0] / 100f;
		float rangeHigh = range[1] / 100f;
		double nextDouble = Rnd.nextDouble(rangeLow, rangeHigh); 
		
		int reducible = Math.max(0, curMax - guildBargainConfig.PriceLow[1]);
		int count = Math.max(0, (int) (reducible * nextDouble));

		bargainTotalNum += count;
		bargainTimes++;

		// 记录砍价日志
		SimplePlayer simplePlayer = PlayerHelper.getSimplePlayer(playerId);
		if (simplePlayer != null) {
			addBargainLog(simplePlayer.getName(), count);
		}

		return count;
	}

	public GuildConstants.GuildEvenType[] getRegisterEvent() {
		return new GuildConstants.GuildEvenType[] { GuildConstants.GuildEvenType.CROSS_DAY };
	}

	@Override
	public void handleEventType(GuildConstants.GuildEvenType type, Guild info, Object... params) {
		switch (type) {
		case CROSS_DAY -> refreshBargain();
		}
	}

	public int getBargainTotalNum() {
		return bargainTotalNum;
	}

	public int getBargainItemId() {
		return bargainItemId;
	}

	public void setBargainTotalNum(int bargainTotalNum) {
		this.bargainTotalNum = bargainTotalNum;
	}

	public void setBargainItemId(int bargainItemId) {
		this.bargainItemId = bargainItemId;
	}

	public void addBargainLog(String playerName, int num) {
		bargainLogMap.compute(playerName, (k, v) -> v == null ? num : v + num);
	}

	public GuildMsg.GuildBargainSharedInfo toProto() {
		return GuildMsg.GuildBargainSharedInfo.newBuilder()
				.setTotalBargainCount(bargainTotalNum)
				.setTotalMemberCount(bargainLogMap.size())
				.setBargainItemId(bargainItemId)
				.putAllBargainLogMap(bargainLogMap)
				.build();
	}

	public void setGuildId(long guildId) {
		this.guildId = guildId;
	}

	public Map<String, Integer> getBargainLogMap() {
		return bargainLogMap;
	}
	
	
}
