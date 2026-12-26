package cn.game.games.net.game.module.pvp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang.math.RandomUtils;

import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.rank.RankEntry;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.NPCConfig;
import cn.game.protocol.generated.config.RankConfig;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.NPCManager;
import cn.game.protocol.generated.manager.RankManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BattleMsg;
import cn.game.protocol.protobuf.PlayerMsg;
import cn.game.util.DateUtil;

/**
 * 大道争锋离线 PVP 模块（单玩家虚拟线程内全同步执行）。
 */
public class OfflineBattleModule extends BasePlayerModule {
	/** 本次刷新已经刷出来过的用户 ID 集合。 */
	@JsonIgnore
	final List<Long> usedPidList = new ArrayList<>();

	/** 今天挑战次数。 */
	int playNum;

	/** 购买的次数。 */
	int buyNum;

	long nextSeasonTimer;

	/** 领取免费挑战券的时间戳。 */
	long lastRewardTickerTimer;

	/** 免费刷新次数。 */
	int freeRefreshNum;

	/** 付费刷新次数。 */
	int costRefreshNUm;

	/** 本次挑战刷新出来的 5 个对手 PId。 */
	List<Long> matchRefreshTargetList = new ArrayList<>();

	/** 本次挑战刷新出来的 5 个对手快照。 */
	@JsonIgnore
	List<SimplePlayer> tempRefreshList = new ArrayList<>();

	/** 正在挑战中的对手快照，断线重连则重置。 */
	@JsonIgnore
	SimplePlayer inBattlePlayer;

	@Override
	public void buildPlayerAllInfo(PlayerMsg.PlayerAllInfo.Builder builder) {
	}

	@Override
	public void initFromDbAfter() {
		clear();
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return new EventTypeEnum[] { EventTypeEnum.NewDay, EventTypeEnum.LoginSuccess, EventTypeEnum.FuncOpen };
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case NewDay -> {
			clear();
			clearRefreshNum();
			matchRefreshTargetList.clear();
			if (isJoin()) {
				checkAndAddTicker();
				tryResetSeasonData();
			}
		}
		case LoginSuccess -> {
			clearTempTarget();
			checkAndAddTicker();
		}
		case FuncOpen -> {
			InitialUI openFunction = (InitialUI) event.getParameter(0);
			if (openFunction == InitialUI.AvenueBattle) {
				checkAndInit();
			}
		}
		default -> {
		}
		}
	}

	private void checkAndAddTicker() {
		if (!isJoin()) {
			return;
		}
		long now = DateUtil.currentTimeMillis();
		if (!DateUtil.isSameDay(now, lastRewardTickerTimer)) {
			PlayerHelper.addResources(player, OfflineBattleHandler.DA_DAO_TICK_ITEM_ID, GlobalConst.DaDaoFreeCnt, OpType.DA_DAO_FREE_ADD, true);
			lastRewardTickerTimer = now;
		}
	}

	public int getPlayNum() {
		return playNum;
	}

	public void setPlayNum(int playNum) {
		this.playNum = playNum;
	}

	public long getDaySettlementTimer() {
		RankConfig config = RankManager.instance().get(9);
		int hour = 23;
		int minute = 40;
		if (config != null && config.RewardTime1.length > 2) {
			hour = config.RewardTime1[0];
			minute = config.RewardTime1[1];
		}
		return DateUtil.getDayTimeBySet(hour, minute, 0);
	}

	public long getSeasonSettlementTimer() {
		long weekEndTimer = nextSeasonTimer - 1000L;
		return DateUtil.getTimeBySet(weekEndTimer, 22, 0, 0);
	}

	public double addDayRankScore(long pid, String serverId, int score) {
		return RankService.getInstance().updateScore(serverId, RankType.DaDaoZhengFengDay, pid, score);
	}

	public double addSeasonRankScore(long pid, String serverId, int score) {
		return RankService.getInstance().updateScore(serverId, RankType.DaDaoZhengFengSeason, pid, score);
	}

	public void joinPlay() {
		tryResetSeasonData();
	}

	private void tryResetSeasonData() {
		long now = DateUtil.currentTimeMillis();
		if (now > nextSeasonTimer) {
			// 先完成远端 Redis 赛季初始分写入，成功后再推进 nextSeasonTimer，避免写榜异常导致本赛季初始分永久跳过
			addDayRankScore(player.getPlayerId(), player.getServerId(), GlobalConst.DaDaoStartupPoint);
			addSeasonRankScore(player.getPlayerId(), player.getServerId(), GlobalConst.DaDaoStartupPoint);
			clear();
			nextSeasonTimer = DateUtil.addWeekBeginTimer(1);
			log.info("tryResetSeasonData pid:{}", player.getPlayerId());
		}
	}

	public boolean isJoin() {
		return DateUtil.currentTimeMillis() < nextSeasonTimer;
	}

	public void checkAndInit() {
		if (!isJoin()) {
			joinPlay();
			checkAndAddTicker();
		}
	}

	private void clear() {
		playNum = 0;
		buyNum = 0;
		clearTempTarget();
	}

	private void clearTempTarget() {
		tempRefreshList.clear();
		setInBattlePlayer(null);
	}

	public SimplePlayer getInBattlePlayer() {
		return inBattlePlayer;
	}

	public void setInBattlePlayer(SimplePlayer inBattlePlayer) {
		this.inBattlePlayer = inBattlePlayer;
	}

	public boolean isPlay() {
		long now = DateUtil.currentTimeMillis();
		long nextDay = DateUtil.nextDayStartTime(1);
		boolean settling = now >= getDaySettlementTimer() && now <= nextDay;
		return !settling;
	}

	/**
	 * 同步搜索刷新对手列表及其积分。
	 *
	 * @param refreshFlag 是否清空已匹配过的历史列表
	 * @param scoreList 输出与对手一一对应的当前积分
	 * @return 匹配出的对手列表
	 */
	public List<SimplePlayer> searchTargetList(boolean refreshFlag, List<Integer> scoreList) {
		if (refreshFlag) {
			usedPidList.clear();
		}
		tempRefreshList.clear();
		matchRefreshTargetList.clear();
		setInBattlePlayer(null);

		RankEntry rankEntry = getSelfRankInfo();
		int rank = 0;
		int score = GlobalConst.DaDaoStartupPoint;
		if (rankEntry != null) {
			rank = rankEntry.getRank();
			score = (int) rankEntry.getScore() == 0 ? GlobalConst.DaDaoStartupPoint : (int) rankEntry.getScore();
		}
		int[][] scoreRange = getScoreRange(rank);
		Map<Integer, SimplePlayer> mapResult = getMatchPidMap(scoreRange, score);

		List<SimplePlayer> resultList = new ArrayList<>();
		processMatchResults(mapResult, resultList);
		fillSearchTargetScoreList(resultList, scoreList);
		if (resultList.size() >= GlobalConst.DaDaoOpponentPicking.length) {
			tempRefreshList.addAll(resultList);
		}
		return resultList;
	}

	static NPCConfig findNpcConfig(long targetId) {
		if (targetId <= 0L || targetId > Integer.MAX_VALUE) {
			return null;
		}
		return NPCManager.instance().getNullable((int) targetId);
	}

	void fillSearchTargetScoreList(List<SimplePlayer> resultList, List<Integer> scoreList) {
		if (resultList == null || resultList.isEmpty()) {
			return;
		}
		RankService rankService = RankService.getInstance();
		String serverId = player.getServerId();
		NPCConfig[] npcConfigs = new NPCConfig[resultList.size()];
		List<java.util.concurrent.CompletableFuture<Long>> scoreFutures = new ArrayList<>();
		java.util.concurrent.CompletableFuture<Long>[] slotFutures = new java.util.concurrent.CompletableFuture[resultList.size()];
		for (int i = 0; i < resultList.size(); i++) {
			SimplePlayer targetPlayer = resultList.get(i);
			NPCConfig npcConfig = findNpcConfig(targetPlayer.getId());
			npcConfigs[i] = npcConfig;
			if (npcConfig == null) {
				java.util.concurrent.CompletableFuture<Long> cf = rankService
						.getScoreAsync(serverId, RankType.DaDaoZhengFengDay, targetPlayer.getId())
						.toCompletableFuture();
				slotFutures[i] = cf;
				scoreFutures.add(cf);
			}
		}
		if (!scoreFutures.isEmpty()) {
			java.util.concurrent.CompletableFuture.allOf(
					scoreFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
		}
		for (int i = 0; i < resultList.size(); i++) {
			if (npcConfigs[i] != null) {
				scoreList.add(npcConfigs[i].Integral);
			} else {
				Long targetScore = slotFutures[i].join();
				scoreList.add(targetScore == null ? 0 : targetScore.intValue());
			}
		}
	}

	private void processMatchResults(Map<Integer, SimplePlayer> mapResult, List<SimplePlayer> resultList) {
		for (int i = 0; i < GlobalConst.DaDaoOpponentPicking.length; i++) {
			SimplePlayer simplePlayer = mapResult.get(i);
			if (simplePlayer != null) {
				addFindPlayer(resultList, simplePlayer);
			} else {
				matchNpcPlayer(resultList);
			}
		}
	}

	private void matchNpcPlayer(List<SimplePlayer> resultList) {
		NPCManager.instance().list().stream()
				.filter(config -> !usedPidList.contains((long) config.ID))
				.findAny()
				.ifPresent(npcConfig -> {
					SimplePlayer npcPlayer = SimplePlayer.makeByNpcConfig(npcConfig);
					addFindPlayer(resultList, npcPlayer);
				});
	}

	private Map<Integer, SimplePlayer> getMatchPidMap(int[][] scoreRange, int finalScore) {
		RankService rankService = RankService.getInstance();
		String serverId = player.getServerId();
		List<java.util.concurrent.CompletableFuture<Collection<Long>>> futures = new ArrayList<>(scoreRange.length);
		for (int i = 0; i < scoreRange.length; i++) {
			int minScore = finalScore * scoreRange[i][0] / 10000;
			int maxScore = finalScore * scoreRange[i][1] / 10000;
			futures.add(rankService
					.searchRankEntryByScoreAsync(serverId, RankType.DaDaoZhengFengDay, minScore, maxScore, 10)
					.toCompletableFuture());
			log.info("getMatchPidMap selfScore:{}, minScore:{}, maxScore:{} scoreRange:[{}:{}]",
					finalScore, minScore, maxScore, scoreRange[i][0], scoreRange[i][1]);
		}
		java.util.concurrent.CompletableFuture.allOf(
				futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();

		List<List<Long>> matchList = new ArrayList<>(scoreRange.length);
		for (java.util.concurrent.CompletableFuture<Collection<Long>> cf : futures) {
			Collection<Long> rankPids = cf.join();
			List<Long> bucket = new ArrayList<>();
			if (rankPids != null && !rankPids.isEmpty()) {
				bucket.addAll(rankPids);
			}
			matchList.add(bucket);
		}
		return processMatchList(matchList);
	}

	private Map<Integer, SimplePlayer> processMatchList(List<List<Long>> matchList) {
		List<Long> validPidList = new ArrayList<>(matchList.size());
		List<Integer> validBucketIndices = new ArrayList<>(matchList.size());
		java.util.Set<Long> pickedPids = new java.util.HashSet<>(matchList.size());
		for (int i = 0; i < matchList.size(); i++) {
			List<Long> list = matchList.get(i);
			Optional<Long> findPid = list.stream()
					.filter(pid -> pid != null && pid > 0L && !usedPidList.contains(pid) && pid != playerId && !pickedPids.contains(pid))
					.findAny();
			if (findPid.isPresent()) {
				long chosen = findPid.get();
				pickedPids.add(chosen);
				validPidList.add(chosen);
				validBucketIndices.add(i);
			}
		}
		Map<Integer, SimplePlayer> map = new HashMap<>();
		for (int i = 0; i < matchList.size(); i++) {
			map.put(i, null);
		}
		if (!validPidList.isEmpty()) {
			List<SimplePlayer> loaded = PlayerManager.getInstance().batchGetSimplePlayerListFromRedis(validPidList);
			for (int i = 0; i < loaded.size() && i < validBucketIndices.size(); i++) {
				map.put(validBucketIndices.get(i), loaded.get(i));
			}
		}
		return map;
	}

	private RankEntry getSelfRankInfo() {
		return RankService.getInstance().getRankEntry(player.getServerId(), RankType.DaDaoZhengFengDay, playerId);
	}

	private void addFindPlayer(List<SimplePlayer> resultList, SimplePlayer simplePlayer) {
		resultList.add(simplePlayer);
		matchRefreshTargetList.add(simplePlayer.id);
		usedPidList.add(simplePlayer.id);
	}

	private int[][] getScoreRange(Integer rank) {
		if (rank > 5 || rank == -1) {
			return GlobalConst.DaDaoOpponentPicking;
		}
		int[][] outRangeScoreArr = new int[5][2];
		if (rank == 1) {
			for (int i = 0; i < outRangeScoreArr.length; i++) {
				int[] randomArr = RandomUtils.nextBoolean()
						? GlobalConst.DaDaoOpponentPicking[3]
						: GlobalConst.DaDaoOpponentPicking[4];
				outRangeScoreArr[i][0] = randomArr[0];
				outRangeScoreArr[i][1] = randomArr[1];
			}
		} else if (rank == 2) {
			outRangeScoreArr[0][0] = GlobalConst.DaDaoOpponentPicking[2][0];
			outRangeScoreArr[0][1] = GlobalConst.DaDaoOpponentPicking[0][1];
			for (int i = 1; i < outRangeScoreArr.length; i++) {
				int[] randomArr = RandomUtils.nextBoolean()
						? GlobalConst.DaDaoOpponentPicking[3]
						: GlobalConst.DaDaoOpponentPicking[4];
				outRangeScoreArr[i][0] = randomArr[0];
				outRangeScoreArr[i][1] = randomArr[1];
			}
		} else if (rank == 3) {
			outRangeScoreArr[0] = GlobalConst.DaDaoOpponentPicking[0];
			outRangeScoreArr[1] = GlobalConst.DaDaoOpponentPicking[1];
			for (int i = 2; i < outRangeScoreArr.length; i++) {
				int[] randomArr = RandomUtils.nextBoolean()
						? GlobalConst.DaDaoOpponentPicking[3]
						: GlobalConst.DaDaoOpponentPicking[4];
				outRangeScoreArr[i][0] = randomArr[0];
				outRangeScoreArr[i][1] = randomArr[1];
			}
		} else if (rank == 4 || rank == 5) {
			outRangeScoreArr[0] = GlobalConst.DaDaoOpponentPicking[0];
			outRangeScoreArr[1] = GlobalConst.DaDaoOpponentPicking[1];
			outRangeScoreArr[2] = GlobalConst.DaDaoOpponentPicking[2];
			for (int i = 3; i < outRangeScoreArr.length; i++) {
				int[] randomArr = RandomUtils.nextBoolean()
						? GlobalConst.DaDaoOpponentPicking[3]
						: GlobalConst.DaDaoOpponentPicking[4];
				outRangeScoreArr[i][0] = randomArr[0];
				outRangeScoreArr[i][1] = randomArr[1];
			}
		}
		return outRangeScoreArr;
	}

	public SimplePlayer getTargetPlayer(long targetId) {
		NPCConfig npcConfig = findNpcConfig(targetId);
		if (npcConfig != null) {
			return null;
		}
		SimplePlayer battleTargetPlayer = null;
		for (SimplePlayer simplePlayer : tempRefreshList) {
			if (simplePlayer.id == targetId) {
				battleTargetPlayer = simplePlayer;
				break;
			}
		}
		if (battleTargetPlayer == null) {
			battleTargetPlayer = PlayerManager.getInstance().getSimplePlayerFromRedis(targetId);
		}
		if (battleTargetPlayer != null) {
			setInBattlePlayer(battleTargetPlayer);
		}
		return battleTargetPlayer;
	}

	public SimplePlayer getTargetPlayer(String targetId) {
		if (inBattlePlayer != null) {
			return inBattlePlayer;
		}
		NPCConfig npcConfig = NPCManager.instance().get(Integer.parseInt(targetId));
		return SimplePlayer.makeByNpcConfig(npcConfig);
	}

	public void updateScore(boolean win, long targetId, BattleMsg.BattlePvPEndResponse_13000116.Builder res) {
		clearRefreshNum();
		int selfAddScore;
		int targetAddScore;
		int targetIndex = 4;
		NPCConfig npcConfig = findNpcConfig(targetId);
		for (int i = 0; i < tempRefreshList.size(); i++) {
			if (tempRefreshList.get(i).id == targetId) {
				targetIndex = i;
				break;
			}
		}
		if (win) {
			selfAddScore = GlobalConst.DaDaoActiveChallenge[targetIndex][0];
			targetAddScore = GlobalConst.DaDaoPassiveChallenge[targetIndex][1];
		} else {
			targetAddScore = GlobalConst.DaDaoPassiveChallenge[targetIndex][0];
			selfAddScore = GlobalConst.DaDaoActiveChallenge[targetIndex][1];
		}
		boolean skipSelf = cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
		boolean updateTarget = npcConfig == null && targetId > 0L
				&& !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(targetId)
				&& !cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
		double selfScore = 0.0;
		double targetScore = 0.0;
		if ((!skipSelf || updateTarget) && cn.game.util.RedisUtil.getRedis() != null) {
			// 通过单次 RBatch 管道批量提交己方与对手的日榜/赛季榜 ZINCRBY，减少 3 次 RTT 并收敛部分失败窗口
			RankService rankService = RankService.getInstance();
			String serverId = player.getServerId();
			String dayKey = rankService.getKey(serverId, RankType.DaDaoZhengFengDay);
			String seasonKey = rankService.getKey(serverId, RankType.DaDaoZhengFengSeason);
			org.redisson.api.RBatch batch = cn.game.util.RedisUtil.getRedis().createBatch();
			org.redisson.api.RScoredSortedSetAsync<Long> daySet = batch.getScoredSortedSet(dayKey, org.redisson.client.codec.LongCodec.INSTANCE);
			org.redisson.api.RScoredSortedSetAsync<Long> seasonSet = batch.getScoredSortedSet(seasonKey, org.redisson.client.codec.LongCodec.INSTANCE);
			org.redisson.api.RFuture<Double> selfDayFuture = null;
			org.redisson.api.RFuture<Double> targetDayFuture = null;
			if (!skipSelf) {
				seasonSet.addScoreAsync(player.getPlayerId(), selfAddScore);
				selfDayFuture = daySet.addScoreAsync(player.getPlayerId(), selfAddScore);
			}
			if (updateTarget) {
				targetDayFuture = daySet.addScoreAsync(targetId, targetAddScore);
				seasonSet.addScoreAsync(targetId, targetAddScore);
			}
			batch.execute();
			if (selfDayFuture != null && selfDayFuture.getNow() != null) {
				selfScore = selfDayFuture.getNow();
			}
			if (targetDayFuture != null && targetDayFuture.getNow() != null) {
				targetScore = targetDayFuture.getNow();
			}
		}
		res.setSelfScore((int) selfScore);
		res.setTargetScore((int) targetScore);
	}

	public List<Integer> getRankList(long selfPid, long targetPid) {
		int selfRank = RankService.getInstance().getRank(player.getServerId(), RankType.DaDaoZhengFengDay, selfPid);
		int targetRank = RankService.getInstance().getRank(player.getServerId(), RankType.DaDaoZhengFengDay, targetPid);
		List<Integer> rankList = new ArrayList<>(2);
		rankList.add(selfRank);
		rankList.add(targetRank);
		return rankList;
	}

	void clearRefreshNum() {
		freeRefreshNum = 0;
		costRefreshNUm = 0;
	}
}
