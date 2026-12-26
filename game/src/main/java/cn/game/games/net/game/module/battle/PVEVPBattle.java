package cn.game.games.net.game.module.battle;

import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.games.core.ResultObject;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.rank.PlayerRank;
import cn.game.games.net.game.module.rank.RankEntry;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.protocol.generated.config.BattleConfig;
import cn.game.protocol.generated.config.DaShengExtraPointsConfig;
import cn.game.protocol.generated.config.DaShengPointsConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.generated.manager.BattleManager;
import cn.game.protocol.generated.manager.DaShengExtraPointsManager;
import cn.game.protocol.generated.manager.DaShengPointsManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg;
import cn.game.protocol.protobuf.BattleMsg;
import cn.game.protocol.protobuf.BattleMsg.BattleFieldEndRequest_13000003;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.RedisUtil;
import cn.game.util.Rnd;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * PVEVP  大圣擂台
 * 2025年8月4日 15:35:04
 *
 * @author QYK
 */
public class PVEVPBattle extends XiYouBattleHandler {

    private static final Logger log = LoggerFactory.getLogger(PVEVPBattle.class);
    /**
     * 界面上显示的那4个人
     *
     * @param rankType
     * @return
     */
    private transient Map<Integer, PlayerRank> mainShowRank = new ConcurrentHashMap<>();
   // private  Map<Integer, Long> mainShowRank2 = new ConcurrentHashMap<>();
    private transient  PlayerRank inBattleRank;
    private   long   inBattleRankPlayerId;
    private transient RankEntry myRank;
    private transient int refreshTime = 0;
    private int ticketCount = 0;
    private int buyCount = 0;
    private int endTime = 0;
    public transient List<PVEVPRecordData> recordDataList = new ArrayList<>();
    private transient  volatile boolean refreshFlag = false;

    public PVEVPBattle() {
    }


    @Override
    void newDay() {
        reset();
    }
   public  void initPvevpBattle() {
        newWeek();
    }
    @Override
    public void onLogin() {
        if (inBattleRankPlayerId > 0) {
            long targetPid = inBattleRankPlayerId;
            inBattleRankPlayerId = 0L;
            mainShowRank.clear();
            String rediskeyTarget = CacheType.PVEVP_RECORD_ID.key(targetPid);
            String rediskeyMy = CacheType.PVEVP_RECORD_ID.key(player.getData().getPlayerId());
            boolean isRobot = PlayerHelper.isRobot(targetPid);
            // 生成战报（缺失对手快照时安全降级，防止 NPE 阻断登录流程）
            SimplePlayer simplePlayer = PlayerHelper.getSimplePlayer(targetPid);
            if (isRobot) {
                createBattleRecord_Robot(simplePlayer, targetPid, 0, false, rediskeyMy, 1);
            } else {
                createBattleRecord_Target(0, true, rediskeyTarget);
                createBattleRecord_My(simplePlayer, targetPid, 0, false, rediskeyMy);
            }
            PlayerHelper.addReward(player, 1010001, OpType.BattleEnd);
            GameLogger.pvpfight(player, false, simplePlayer, false);
        }
    }

    @Override
    public void reLogin() {
        if (inBattleRankPlayerId > 0) {
            long targetPid = inBattleRankPlayerId;
            inBattleRankPlayerId = 0L;
            mainShowRank.clear();
            String rediskeyTarget = CacheType.PVEVP_RECORD_ID.key(targetPid);
            String rediskeyMy = CacheType.PVEVP_RECORD_ID.key(player.getData().getPlayerId());
            boolean isRobot = PlayerHelper.isRobot(targetPid);
            SimplePlayer simplePlayer = PlayerHelper.getSimplePlayer(targetPid);
            if (isRobot) {
                createBattleRecord_Robot(simplePlayer, targetPid, 0, false, rediskeyMy, 1);
            } else {
                createBattleRecord_Target(0, true, rediskeyTarget);
                createBattleRecord_My(simplePlayer, targetPid, 0, false, rediskeyMy);
            }
            GameLogger.pvpfight(player, false, simplePlayer, false);
            PlayerHelper.addReward(player, 1010001, OpType.BattleEnd);
        }
    }
    void newWeek() {
        // 获取下周一凌晨的时间戳（毫秒）
        long nextMondayMillis = DateUtil.addWeekBeginTimer(1);
        // 转换为秒级时间戳
        endTime= (int)(nextMondayMillis / 1000);
        reset();
    }
    /**
     * 每天重置数据
     */
    public void reset() {
        ticketCount=0;
        buyCount=GlobalConst.DaShengBuyTicket;
    }
    @Override
    public int checkCustom(int id, int subId, long... args) {

        if (getTicketCount()<=0) {
            return ErrorMsgEnum.PVEVP_No_Ticket.getId();
        }
        if (!mainShowRank.containsKey(subId)) {
            return ErrorMsgEnum.PVEVP_No_Player.getId();
        }
//        if (endTime <= DateUtil.currentTimeSeconds()) {
//            return ErrorMsgEnum.PVEVP_Season_Over.getId();
//        }
        inBattleRank = mainShowRank.get(subId);
        inBattleRankPlayerId=inBattleRank.getRankEntry().getId();
        var simplePlayer =  PlayerHelper.getSimplePlayer(inBattleRank.getRankEntry().getId());
        GameLogger.pvpfight(player,true,simplePlayer,false);
        ticketCount++;
        return 0;
    }

    @Override
    public int battleStart(int id, int subId) {
        return 0;
    }

    @Override
    public ResultObject<List<RewardInfo>> battleEnd(BattleFieldEndRequest_13000003 request,  BattleMsg.BattleFieldEndResponse_13000004.Builder response) {
        if (inBattleRank == null || inBattleRank.getRankEntry() == null) {
            return ResultObject.fail(ErrorMsgEnum.PVEVP_No_Player.getId());
        }
        BattleModule battleModule = player.getModule(BattleModule.class);
        long targetPlayerId = inBattleRank.getRankEntry().getId();
        String rediskeyTarget = CacheType.PVEVP_RECORD_ID.key(targetPlayerId);
        String rediskeyMy = CacheType.PVEVP_RECORD_ID.key(player.getData().getPlayerId());
        boolean isRobot = PlayerHelper.isRobot(targetPlayerId);
        var simplePlayer = PlayerHelper.getSimplePlayer(targetPlayerId);
        if (request.getWin()) {
            BattleConfig battleConfig = BattleManager.instance().get(battleModule.getAttackingId());
            List<RewardInfo> allRewards = new ArrayList<>();
            // 当前积分（新玩家尚未入榜时默认底分为 1000）
            long targetScore = inBattleRank.getRankEntry().getScore();
            if (myRank == null) {
                myRank = RankService.getInstance().getRankEntry(player.getServerId(), RankType.DaShengLeiTaiSeason, player.getPlayerId());
            }
            long myScore = (myRank == null || myRank.getRank() == -1 && myRank.getScore() == 0L) ? 1000L : myRank.getScore();
            // 计算积分增量并采用 Lua 批量原子结算：新玩家缺失时按 1000 底分起算、对手扣分下限钳位 >= 0，并保留时间小数位权重
            long myAddScore = calScore(myScore, Math.abs(targetScore - myScore), true, myScore > targetScore);
            long targetDelScore = calScore(targetScore, Math.abs(targetScore - myScore), false, myScore < targetScore);

            long updatedMyScore = myScore + myAddScore;
            String serverId = player.getServerId();
            List<RankService.ScoreAdjustment> adjustments = new ArrayList<>(4);
            adjustments.add(new RankService.ScoreAdjustment(serverId, RankType.DaShengLeiTaiSeason, player.getPlayerId(), myAddScore, 1000L, 0L));
            adjustments.add(new RankService.ScoreAdjustment(serverId, RankType.DaShengLeiTaiDay, player.getPlayerId(), myAddScore, 1000L, 0L));
            adjustments.add(new RankService.ScoreAdjustment(serverId, RankType.DaShengLeiTaiSeason, targetPlayerId, targetDelScore, 1000L, 0L));
            adjustments.add(new RankService.ScoreAdjustment(serverId, RankType.DaShengLeiTaiDay, targetPlayerId, targetDelScore, 1000L, 0L));
            long[] updatedScores = RankService.getInstance().adjustScoresBatch(adjustments);
            if (updatedScores.length > 0 && updatedScores[0] > 0L) {
                updatedMyScore = updatedScores[0];
            }
            myRank = new RankEntry(-1, player.getPlayerId(), updatedMyScore);
            try {
                // 生成战报（缺失对手快照时安全降级，确保 resetCache 与回包不被 NPE 中断）
                if (isRobot) {
                    createBattleRecord_Robot(simplePlayer, targetPlayerId, (int) myAddScore, true, rediskeyMy, 1);
                } else {
                    createBattleRecord_Target(targetDelScore, false, rediskeyTarget);
                    createBattleRecord_My(simplePlayer, targetPlayerId, myAddScore, true, rediskeyMy);
                }
                GameLogger.pvpfight(player, false, simplePlayer, true);
            } finally {
                resetCache();
            }
            response.addParams((int) updatedMyScore);
            response.addParams((int) myAddScore);
            player.fireAndHandleEvent(EventTypeEnum.DaShengPointsAdd, myScore, myAddScore);
        } else { // 失败了，最终结算
            try {
                if (isRobot) {
                    createBattleRecord_Robot(simplePlayer, targetPlayerId, 0, false, rediskeyMy, 1);
                } else {
                    createBattleRecord_Target(0, true, rediskeyTarget);
                    createBattleRecord_My(simplePlayer, targetPlayerId, 0, false, rediskeyMy);
                }
                GameLogger.pvpfight(player, false, simplePlayer, false);
            } finally {
                inBattleRank = null;
                inBattleRankPlayerId = 0L;
            }
        }

        return ResultObject.success();
    }
    void createBattleRecord_Target( long change, boolean iswin,String rediskey) {
        var recordData = new PVEVPRecordData(iswin ? 1 : 0,
                player.getPlayerName(),
                player.getData().getLevel(),
                (int)player.getAttrModule().getPower(),
                (int)change,
                player.getData().getHead(),
                player.getData().getHeadFrame(),
                DateUtil.currentTimeSeconds(),
                2,
                player.getPlayerId()
        );
        GameLogger.DaShengChallenge(player,rediskey, recordData);
        // 沙盒玩家或静音线程严禁向真实 Redis 写入战报记录
        if (!cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
                && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
                && RedisUtil.getRedis() != null) {
            // 使用 List 保持插入顺序
            RedisUtil.getRedis().getList(rediskey).add(recordData);
            RedisUtil.getRedis().getList(rediskey).trim(0, GlobalConst.DaShengReport - 1);
        }
    }
    void createBattleRecord_My(SimplePlayer simplePlayer, long targetPlayerId, long change, boolean iswin, String rediskey) {
        var recordData = new PVEVPRecordData(iswin ? 1 : 0,
                simplePlayer != null && simplePlayer.getName() != null ? simplePlayer.getName() : "",
                simplePlayer != null ? simplePlayer.getLevel() : 0,
                simplePlayer != null ? simplePlayer.getCombatEffectiveness() : 0,
                (int) change,
                simplePlayer != null ? simplePlayer.getHead() : 0,
                simplePlayer != null ? simplePlayer.getHeadFrame() : 0,
                DateUtil.currentTimeSeconds(),
                1,
                simplePlayer != null ? simplePlayer.getId() : targetPlayerId
        );
        GameLogger.DaShengChallenge(player, rediskey, recordData);
        if (!cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
                && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
                && RedisUtil.getRedis() != null) {
            // 使用 List 保持插入顺序
            RedisUtil.getRedis().getList(rediskey).add(recordData);
            RedisUtil.getRedis().getList(rediskey).trim(0, GlobalConst.DaShengReport - 1);
        }

    }
    void createBattleRecord_Robot(SimplePlayer simplePlayer, long targetPlayerId, long change, boolean iswin, String rediskey, int type) {
        var recordData = new PVEVPRecordData(iswin ? 1 : 0,
                simplePlayer != null && simplePlayer.getName() != null ? simplePlayer.getName() : "",
                simplePlayer != null ? simplePlayer.getLevel() : 0,
                simplePlayer != null ? simplePlayer.getCombatEffectiveness() : 0,
                (int) change,
                simplePlayer != null ? simplePlayer.getHead() : 0,
                simplePlayer != null ? simplePlayer.getHeadFrame() : 0,
                DateUtil.currentTimeSeconds(),
                type,
                simplePlayer != null ? simplePlayer.getId() : targetPlayerId
        );
        GameLogger.DaShengChallenge(player, rediskey, recordData);
        if (!cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
                && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
                && RedisUtil.getRedis() != null) {
            // 使用 List 保持插入顺序
            RedisUtil.getRedis().getList(rediskey).add(recordData);
            RedisUtil.getRedis().getList(rediskey).trim(0, GlobalConst.DaShengReport - 1);
        }
    }

    void getBattleRecordFromRedis() {
        recordDataList.clear();
        String rediskey = CacheType.PVEVP_RECORD_ID.key(player.getPlayerId());
        RedisUtil.getRedis().getList(rediskey).forEach(recordData -> {
            recordDataList.add((PVEVPRecordData) recordData);
        });
    }
    @Override
    public ResultObject<List<RewardInfo>> quickEnd(int id, int subId, boolean isWin) {
        OpType opType = OpType.PVEVPBattleQuickEnd;
        BattleModule battleModule = player.getModule(BattleModule.class);
        BattleConfig battleConfig = BattleManager.instance().get(id);


        if (getTicketCount() <=0) {
            return ResultObject.fail(ErrorMsgEnum.PVEVP_No_Ticket.ID);
        }
        ticketCount++;
        List<RewardInfo> allRewards = PlayerHelper.addReward(player, battleConfig.SweepReward, opType);
        return ResultObject.success(allRewards);
    }

    @Override
    public int getType() {
        return DungeonTypeEnum.PVEVPBattle.getId();
    }
    /**
     * 重置缓存数据 用于战斗胜利后
     */
    private void resetCache() {
        mainShowRank.clear();
        inBattleRank = null;
        inBattleRankPlayerId = 0L;
    }

    /**
     * 获取随机的4个玩家  战斗胜利后  或者登录没数据
     *
     * @param myscore
     */
    private List<Integer> radomPlayer(int myscore) {
        List<Integer> rankIds = new ArrayList<>();
        if (myscore <= 5) {
            for (int i = 1; i <=5; i++) {
                if(i!=myscore)
                {
                    rankIds.add(i);
                }
            }
        }else {
            int before = (int) (myscore * GlobalConst.DaShengRankingRatio[0]/ 10000.0f);
            if (before >= myscore - 3) {
                before = myscore - 3;
            }
            if(before<=1) {
                before=1;
            }
            rankIds.addAll(Rnd.generateRandomNumbers(before, myscore - 1, 3));
            int end = (int) (myscore * GlobalConst.DaShengRankingRatio[1]/ 10000.0f);
            if (end <= myscore + 1) {
                end = myscore + 1;
            }
            if (end >1000) {
                end = 1000;
            }
            rankIds.add(Rnd.get(myscore + 1, end));
        }
        return rankIds;
    }

    public void fillMainShowRank(List<Integer> rankIds) {
        if (rankIds == null || rankIds.isEmpty()) {
            return;
        }

        RankService rankService = RankService.getInstance();
        String serverId = player.getServerId();
        List<java.util.concurrent.CompletableFuture<RankEntry>> entryFutures = new ArrayList<>(rankIds.size());
        for (Integer rankId : rankIds) {
            if (rankId == null || rankId < 1) {
                continue;
            }
            entryFutures.add(rankService.getRankEntryAsync(serverId, RankType.DaShengLeiTaiSeason, rankId).toCompletableFuture());
        }
        if (entryFutures.isEmpty()) {
            return;
        }
        java.util.concurrent.CompletableFuture.allOf(
                entryFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();

        List<Long> playerIds = new ArrayList<>(entryFutures.size());
        List<RankEntry> rankEntries = new ArrayList<>(entryFutures.size());
        for (java.util.concurrent.CompletableFuture<RankEntry> cf : entryFutures) {
            RankEntry entry = cf.join();
            if (entry != null && entry.getId() > 0) {
                playerIds.add(entry.getId());
                rankEntries.add(entry);
            }
        }
        if (playerIds.isEmpty()) {
            return;
        }

        String[] playerIdStrings = playerIds.stream().map(String::valueOf).toArray(String[]::new);
        List<SimplePlayer> simplePlayers = RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, playerIdStrings);
        for (int i = 0; i < rankEntries.size() && i < simplePlayers.size(); i++) {
            RankEntry rankEntry = rankEntries.get(i);
            SimplePlayer simplePlayer = simplePlayers.get(i);
            if (simplePlayer != null) {
                PlayerRank playerRank = new PlayerRank(rankEntry, simplePlayer);
                mainShowRank.put(rankEntry.getRank(), playerRank);
            }
        }
    }

    private long calScore(long myscore, long diffscore, boolean iswin, boolean isHight) {
        int basescore = 0;
        List<DaShengPointsConfig> list = DaShengPointsManager.instance().list();
        for (int i = 0; i < list.size(); i++) {
            DaShengPointsConfig config = list.get(i);
            if (myscore >= config.PointStart && myscore <= config.PointEnd) {
                if (iswin) {
                    basescore = config.Victory;
                } else {
                    basescore = -config.Faild;
                }
                break;
            }
        }
        int extraScore = 0;
        List<DaShengExtraPointsConfig> list2 = DaShengExtraPointsManager.instance().list();
        for (int i = 0; i < list2.size(); i++) {
            DaShengExtraPointsConfig config = list2.get(i);
            if (diffscore >= config.PointGapStart && diffscore <= config.PointGapEnd) {
                if (isHight) {
                    extraScore = -config.HighPointMinus;
                } else {
                    extraScore = config.LowPointAdd;
                }
                break;
            }
        }
        basescore += extraScore;
        if (iswin) {
            //胜利 最小是0分
            basescore = basescore < 0 ? 0 : basescore;
        } else {
            //失败 最大是0分
            basescore = basescore > 0 ? 0 : basescore;
        }
        return basescore;
    }
    public Map<Integer, PlayerRank> getRadomPlayer(int type) {
        refreshFlag = true;
        mainShowRank.clear();
        if (type == 1) {
            myRank = RankService.getInstance().getRankEntry(player.getServerId(), RankType.DaShengLeiTaiSeason, player.getPlayerId());
            if (myRank.getScore() == 0) {
                myRank = new RankEntry(-1, player.getPlayerId(), 1000);
                fillLastNRankPlayers(4);
                return mainShowRank;
            } else {
                List<Integer> targetRankIds = radomPlayer(myRank.getRank());
                fillMainShowRank(targetRankIds);
                return mainShowRank;
            }
        } else {
            if (refreshTime >= DateUtil.currentTimeSeconds()) {
                throw new RuntimeException("刷新时间未到");
            }
            refreshTime = DateUtil.currentTimeSeconds() + 2;
            myRank = RankService.getInstance().getRankEntry(player.getServerId(), RankType.DaShengLeiTaiSeason, player.getPlayerId());
            if (myRank != null) {
                if (myRank.getRank() == -1) {
                    myRank = new RankEntry(-1, player.getPlayerId(), 1000);
                    fillLastNRankPlayers(4);
                    return mainShowRank;
                } else {
                    List<Integer> ids = radomPlayer(myRank.getRank());
                    fillMainShowRank(ids);
                    return mainShowRank;
                }
            }
            throw new RuntimeException("排行榜数据不存在");
        }
    }

    private void fillLastNRankPlayers(int count) {
        List<RankEntry> rankEntries = RankService.getInstance().getLastN(player.getServerId(), RankType.DaShengLeiTaiSeason, count);
        if (rankEntries.isEmpty()) {
            return;
        }
        String[] playerIds = rankEntries.stream().map(RankEntry::getId).map(String::valueOf).toArray(String[]::new);
        List<SimplePlayer> simplePlayers = RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, playerIds);
        for (RankEntry rankEntry : rankEntries) {
            SimplePlayer simplePlayer = simplePlayers.stream()
                    .filter(p -> p != null && p.getId() == rankEntry.getId())
                    .findFirst()
                    .orElse(null);
            PlayerRank playerRank = new PlayerRank(rankEntry, simplePlayer);
            mainShowRank.put(rankEntry.getRank(), playerRank);
        }
    }


    public void  buyCount()
    {
        if(buyCount<=0) {
            return;
        }
        int id = GlobalConst.DaShengTicketPrice[0];
        int num = GlobalConst.DaShengTicketPrice[1];
        if (  PlayerHelper.isEnough(player, id,num)){
            PlayerHelper.delResources(player, id,num, OpType.PVEVPBattleBuyTicket);
        }else {
            return ;
        }
        buyCount--;
        //  ticketCount++;
        GameLogger.DaShengPurchase(player,GlobalConst.DaShengBuyTicket-buyCount, num);
    }
    public boolean hasRed() {
        return getTicketCount()>0;
    }
    public int getTicketCount() {
        return GlobalConst.DaShengFreeTicket +player.getWelfareValue(WelfareTypeEnum.DaShengAddTimes)-ticketCount
                +GlobalConst.DaShengBuyTicket-buyCount;
    }

    public int getEndTime() {
        return    (int)(DateUtil.addWeekBeginTimer(1)/ 1000);
    }

    public Map<Integer, PlayerRank> getMainShowRank() {
        return mainShowRank;
    }

    public int getBuyCount() {
        return buyCount;
    }

	public RankEntry getMyRank() {
		return myRank;
	}
    
}
