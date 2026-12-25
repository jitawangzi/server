package cn.game.games.net.game.module.rank;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.cache.entity.Player;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.protobuf.BaseMsg.PlayerRankInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildRankInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildRankList;
import cn.game.protocol.protobuf.RankMsg.RankInfo;
import cn.game.util.LuaScriptUtil;
import cn.game.util.LuaScriptUtil.CopyResult;

/**
 * 排行榜协议拼装与复制工具（玩家协议侧统一使用同步虚拟线程接口）。
 */
public class RankHelper {
	private static final Logger LOGGER = LoggerFactory.getLogger(RankHelper.class);

	/**
	 * 同步查询并组装玩家排行榜页面及自身排名信息。
	 *
	 * @param player 当前请求玩家
	 * @param rankType 排行榜类型
	 * @param page 页码（1-based）
	 * @param pageSize 每页条数
	 * @return 排行榜协议结构
	 */
	public static RankInfo getRankInfo(Player player, RankType rankType, int page, int pageSize) {
		String rankKey = RankService.getInstance().getKey(player.getServerId(), rankType);
		long playerId = player.getPlayerId();

		RankEntry myRankEntry = RankService.getInstance().getRankEntry(rankKey, playerId);
		PlayerRank myPlayerRank = RankService.getInstance().convertToPlayerRankEntry(myRankEntry);
		List<RankEntry> pageEntries = RankService.getInstance().getPage(rankKey, page, pageSize);
		List<PlayerRank> playerRanks = RankService.getInstance().convertToPlayerRankEntries(pageEntries);

		RankInfo.Builder rankInfo = RankInfo.newBuilder();
		for (PlayerRank playerRank : playerRanks) {
			rankInfo.addPlayers(toRankInfo(playerRank));
		}
		rankInfo.setMyRankInfo(toMyRankInfo(player, rankType, myPlayerRank));
		return rankInfo.build();
	}

	public static PlayerRankInfo toRankInfo(PlayerRank entry) {
		PlayerRankInfo.Builder rb = PlayerRankInfo.newBuilder();
		rb.setRank(entry.getRankEntry().getRank());
		if (entry.getPlayer() == null) {
			LOGGER.warn("排行榜玩家信息为空, rankEntry={}", entry.getRankEntry());
		} else {
			rb.setPlayer(entry.getPlayer().toSimplePlayerInfo());
		}
		long score = entry.getRankEntry().getScore();
		rb.setScore((score < 0 ? 0 : score) + "");
		return rb.build();
	}

	public static PlayerRankInfo toMyRankInfo(Player player, RankType rankType, PlayerRank entry) {
		PlayerRankInfo.Builder rb = PlayerRankInfo.newBuilder();
		rb.setRank(entry.getRankEntry().getRank());
		if (entry.getPlayer() == null) {
			LOGGER.warn("排行榜玩家信息为空, rankEntry={}", entry.getRankEntry());
		} else {
			rb.setPlayer(entry.getPlayer().toSimplePlayerInfo());
		}
		String scoreString;
		long score = entry.getRankEntry().getScore();
		if (score <= 0) {
			scoreString = player.getModule(RankModule.class).getScore(rankType);
		} else {
			scoreString = score + "";
		}
		rb.setScore(scoreString);
		return rb.build();
	}

	public static List<PlayerRankInfo> getRankPagePlayerInfos(String serverId, RankType rankType, int page, int pageSize) {
		List<RankEntry> pageEntries = RankService.getInstance().getPage(serverId, rankType, page, pageSize);
		List<PlayerRank> rankEntries = RankService.getInstance().convertToPlayerRankEntries(pageEntries);
		List<PlayerRankInfo> list = new ArrayList<>(rankEntries.size());
		for (PlayerRank entry : rankEntries) {
			PlayerRankInfo.Builder rb = PlayerRankInfo.newBuilder();
			rb.setRank(entry.getRankEntry().getRank());
			if (entry.getPlayer() != null) {
				rb.setPlayer(entry.getPlayer().toSimplePlayerInfo());
			}
			long score = entry.getRankEntry().getScore();
			rb.setScore((score < 0 ? 0 : score) + "");
			list.add(rb.build());
		}
		return list;
	}

	/**
	 * 同步查询并组装公会排行榜页面及所属公会排名信息。
	 *
	 * @param player 当前请求玩家
	 * @param page 页码（1-based）
	 * @param pageSize 每页条数
	 * @return 公会排行榜协议结构
	 */
	public static GuildRankList getGuildRankList(Player player, int page, int pageSize) {
		String serverId = player.getServerId();
		long guildId = player.getGuildId();
		RankType rankType = RankType.Guild;

		RankEntry myRankEntry = RankService.getInstance().getRankEntry(serverId, rankType, guildId);
		GuildRank myGuildRank = RankService.getInstance().convertToGuildRankEntry(myRankEntry);
		List<RankEntry> pageEntries = RankService.getInstance().getPage(serverId, rankType, page, pageSize);
		List<GuildRank> guildRanks = RankService.getInstance().convertToGuildRankEntries(pageEntries);

		GuildRankList.Builder rankList = GuildRankList.newBuilder();
		for (GuildRank guildRank : guildRanks) {
			rankList.addGuildRanks(toGuildRankInfo(guildRank));
		}
		if (myGuildRank != null) {
			rankList.setMyRankInfo(toGuildRankInfo(myGuildRank));
		}
		return rankList.build();
	}

	public static GuildRankInfo toGuildRankInfo(GuildRank entry) {
		GuildRankInfo.Builder builder = GuildRankInfo.newBuilder();
		if (entry.getGuild() != null) {
			builder.setGuild(entry.getGuild().toProto());
		}
		builder.setRank(entry.getRankEntry().getRank());
		long score = entry.getRankEntry().getScore();
		builder.setScore((score < 0 ? 0 : score) + "");
		return builder.build();
	}

	public static CompletionStage<CopyResult> copyRank(String serverId, RankType sourceRankType, RankType targetRankType, int topN) {
		return copyRank(serverId, sourceRankType, targetRankType, topN, null);
	}

	public static CompletionStage<CopyResult> copyRank(String serverId, RankType sourceRankType, RankType targetRankType, int topN, Long minMember) {
		String sourceKey = RankService.getInstance().getKey(serverId, sourceRankType);
		String targetKey = RankService.getInstance().getKey(serverId, targetRankType);
		return LuaScriptUtil.copyZSetTopNAsync(sourceKey, targetKey, topN, true, 0, minMember).exceptionally(ex -> {
			LOGGER.error("复制排行榜失败，serverId={}, sourceRankType={}, targetRankType={}, topN={}",
					serverId, sourceRankType, targetRankType, topN, ex);
			return null;
		});
	}
}
