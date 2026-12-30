package cn.game.games.net.game.module.rank;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.cross.guild.SimpleGuild;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.protobuf.BaseMsg.PlayerRankInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildRankInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildRankList;
import cn.game.protocol.protobuf.RankMsg.RankInfo;
import cn.game.util.LuaScriptUtil;
import cn.game.util.LuaScriptUtil.CopyResult;

/**
 * 排行榜协议拼装与复制工具（玩家协议侧统一使用同步虚拟线程接口，底层并发扇出与批量查询以消除 N+1 串行 RTT）。
 */
public class RankHelper {
	private static final Logger LOGGER = LoggerFactory.getLogger(RankHelper.class);

	/**
	 * 同步查询并组装玩家排行榜页面及自身排名信息（并发获取自身排名与分页列表，并合并单次批量回源玩家简要信息）。
	 *
	 * @param player 当前请求玩家
	 * @param rankType 排行榜类型
	 * @param page 页码（1-based）
	 * @param pageSize 每页条数
	 * @return 排行榜协议结构
	 */
	public static RankInfo getRankInfo(Player player, RankType rankType, int page, int pageSize) {
		RankService rankService = RankService.getInstance();
		String rankKey = rankService.getKey(player.getServerId(), rankType);
		long playerId = player.getPlayerId();

		CompletableFuture<RankEntry> myRankFuture = rankService.getRankEntryAsync(rankKey, playerId).toCompletableFuture();
		CompletableFuture<List<RankEntry>> pageFuture = rankService.getPageAsync(rankKey, page, pageSize).toCompletableFuture();
		CompletableFuture.allOf(myRankFuture, pageFuture).join();

		RankEntry myRankEntry = myRankFuture.join();
		List<RankEntry> pageEntries = pageFuture.join();

		List<String> keys = new ArrayList<>((pageEntries != null ? pageEntries.size() : 0) + (myRankEntry != null ? 1 : 0));
		if (myRankEntry != null) {
			keys.add(String.valueOf(myRankEntry.getId()));
		}
		if (pageEntries != null) {
			for (RankEntry entry : pageEntries) {
				keys.add(String.valueOf(entry.getId()));
			}
		}
		List<SimplePlayer> simplePlayers = keys.isEmpty()
				? List.of()
				: RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, keys.toArray(new String[0]));

		int offset = 0;
		PlayerRank myPlayerRank = null;
		if (myRankEntry != null) {
			SimplePlayer mySp = offset < simplePlayers.size() ? simplePlayers.get(offset) : null;
			myPlayerRank = new PlayerRank(myRankEntry, mySp);
			offset++;
		}

		RankInfo.Builder rankInfo = RankInfo.newBuilder();
		if (pageEntries != null) {
			for (int i = 0; i < pageEntries.size(); i++) {
				SimplePlayer sp = (offset + i) < simplePlayers.size() ? simplePlayers.get(offset + i) : null;
				rankInfo.addPlayers(toRankInfo(new PlayerRank(pageEntries.get(i), sp)));
			}
		}
		if (myPlayerRank != null) {
			rankInfo.setMyRankInfo(toMyRankInfo(player, rankType, myPlayerRank));
		}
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
		SimplePlayer selfSimple = entry.getPlayer();
		if (selfSimple == null && player != null) {
			selfSimple = new SimplePlayer(player);
		}
		if (selfSimple == null) {
			LOGGER.warn("排行榜玩家信息为空, rankEntry={}", entry.getRankEntry());
		} else {
			rb.setPlayer(selfSimple.toSimplePlayerInfo());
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
	 * 同步查询并组装公会排行榜页面及所属公会排名信息（并发获取自身排名与分页列表，并合并单次批量回源公会简要信息）。
	 *
	 * @param player 当前请求玩家
	 * @param page 页码（1-based）
	 * @param pageSize 每页条数
	 * @return 公会排行榜协议结构
	 */
	public static GuildRankList getGuildRankList(Player player, int page, int pageSize) {
		RankService rankService = RankService.getInstance();
		String serverId = player.getServerId();
		long guildId = player.getGuildId();
		RankType rankType = RankType.Guild;

		boolean hasGuild = guildId > 0L;
		CompletableFuture<RankEntry> myRankFuture = hasGuild
				? rankService.getRankEntryAsync(serverId, rankType, guildId).toCompletableFuture()
				: CompletableFuture.completedFuture(new RankEntry(-1, 0L, 0L));
		CompletableFuture<List<RankEntry>> pageFuture = rankService.getPageAsync(serverId, rankType, page, pageSize).toCompletableFuture();
		CompletableFuture.allOf(myRankFuture, pageFuture).join();

		RankEntry myRankEntry = myRankFuture.join();
		List<RankEntry> pageEntries = pageFuture.join();

		List<String> keys = new ArrayList<>((pageEntries != null ? pageEntries.size() : 0) + (hasGuild && myRankEntry != null ? 1 : 0));
		if (hasGuild && myRankEntry != null) {
			keys.add(String.valueOf(myRankEntry.getId()));
		}
		if (pageEntries != null) {
			for (RankEntry entry : pageEntries) {
				keys.add(String.valueOf(entry.getId()));
			}
		}
		List<SimpleGuild> simpleGuilds = keys.isEmpty()
				? List.of()
				: RedisLocalCache.getInstance().multiGet(CacheType.ZONG_MEN_SIMPLE_DATA, keys.toArray(new String[0]));

		int offset = 0;
		GuildRank myGuildRank = null;
		if (myRankEntry != null) {
			SimpleGuild mySg = null;
			if (hasGuild) {
				mySg = offset < simpleGuilds.size() ? simpleGuilds.get(offset) : null;
				offset++;
			}
			myGuildRank = new GuildRank(myRankEntry, mySg);
		}

		GuildRankList.Builder rankList = GuildRankList.newBuilder();
		if (pageEntries != null) {
			for (int i = 0; i < pageEntries.size(); i++) {
				SimpleGuild sg = (offset + i) < simpleGuilds.size() ? simpleGuilds.get(offset + i) : null;
				rankList.addGuildRanks(toGuildRankInfo(new GuildRank(pageEntries.get(i), sg)));
			}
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
