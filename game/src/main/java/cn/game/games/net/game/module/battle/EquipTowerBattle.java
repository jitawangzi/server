package cn.game.games.net.game.module.battle;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.id.IdUtil;
import cn.game.games.cache.entity.EquiptowerHelp;
import cn.game.games.cache.entity.Friend;
import cn.game.games.core.ResultObject;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.GameServer;
import cn.game.games.net.game.helper.BattleHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.activity.GlobalActivityManager;
import cn.game.games.net.game.module.develop.fairyfriend.FairyFriendModule;
import cn.game.games.net.game.module.friend.FriendModule;
import cn.game.games.net.game.module.player.VarConstant;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.generated.config.BattleConfig;
import cn.game.protocol.generated.config.EquipTowerConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.RankConfig;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.generated.manager.BattleManager;
import cn.game.protocol.generated.manager.EquipTowerManager;
import cn.game.protocol.generated.manager.RankManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BattleMsg;
import cn.game.protocol.protobuf.BattleMsg.BattleFieldEndRequest_13000003;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import cn.game.util.RedisUtil;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import org.redisson.api.RFuture;

import javax.xml.crypto.Data;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 装备塔 踏碎凌霄
 * 2025年7月28日 15:35:04
 *
 * @author QYK
 */
public class EquipTowerBattle extends XiYouBattleHandler {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EquipTowerBattle.class);
    /**
     * 当前层数  助战战斗ID  奖励状态
     */
    private Map<Integer, Map<Long, Integer>> helpRewardMap = new HashMap<>();

    /**
     * 当前层数  助战列表  可以帮自己大的人
     */
    private transient Map<Integer, List<Long>> simplePlayerMap = new HashMap<>();     //
    /**
     * 战报
     */
    private Map<Integer, String> battleRecord = new HashMap<>();
    /**
     * 剩余门票奖励次数
     */
    private int ticketCount;

    /**
     * 下次门票刷新时间戳
     */
    private long nextGetTicketTime;
    private transient long cacheHelpPlayerId;
    //
    transient final int MAXFLOOR = 10;
    private Map<Integer, Boolean> floorData = new HashMap<>();
    private  int cacheBattleId;
    public EquipTowerBattle() {
    }

    public void initEquipBattle() {

        helpRewardMap.clear();
        ticketCount =0;
        nextGetTicketTime = DateUtil.currentTimeSeconds();
        floorData.clear();
         EquipTowerManager.instance().list().forEach(equipTowerConfig -> {
             floorData.put(equipTowerConfig.ID,false);
        });
    }

    @Override
    public void onLogin() {
        var helpdata = player.getBattleModule().getHelpData();
        helpRewardMap.forEach((floorId, helpMap) -> {
            Iterator<Map.Entry<Long, Integer>> iterator = helpMap.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Long, Integer> entry = iterator.next();
                // 检查 helpdata 是否包含该助战场次
                if (!helpdata.containsKey(entry.getKey())) {
                    iterator.remove(); // 从当前楼层的助战映射中移除
                }
            }
        });
        player.getBattleModule().getHelpData().forEach((k, v) -> {
            int floor = v.getFloor();
            long helpId = v.getId();
            if (!helpRewardMap.containsKey(floor)) {
                helpRewardMap.put(floor, new HashMap<>());
            }
            var helpMap = helpRewardMap.get(floor);
            if (!helpMap.containsKey(helpId)) {
                helpMap.put(helpId, 0);
            }
        });
        if (cacheBattleId > 0) {
            int settledBattleId = cacheBattleId;
            cacheBattleId = 0;
            BattleConfig battleConfig = BattleManager.instance().getNullable(settledBattleId);
            if (battleConfig != null) {
                PlayerHelper.addReward(player, battleConfig.FailRandom, OpType.BattleEnd);
            }
        }
    }

    @Override
    public void reLogin() {
        if (cacheBattleId > 0) {
            int settledBattleId = cacheBattleId;
            cacheBattleId = 0;
            BattleConfig battleConfig = BattleManager.instance().getNullable(settledBattleId);
            if (battleConfig != null) {
                PlayerHelper.addReward(player, battleConfig.FailRandom, OpType.BattleEnd);
            }
        }
    }

    @Override
    void newDay() {
        reset();
    }

    /**
     * 每天重置数据
     */
    public void reset() {
        helpRewardMap.clear();
        ticketCount = 0;//
    }
    boolean isPass(int floor)
    {
        if (!floorData.containsKey( floor)) {
            return false;
        }
        return floorData.get(floor);
    }

    public void getHelpPlayerInfo(int floor) {

        String rediskey = CacheType.EQUIP_TOWER_FLOOR_ID.key(floor);
        Set<Object> future = RedisUtil.getRedis().getSet(rediskey).random(11);
        List<Long> players = new ArrayList<>();
        for (Object element : future) {
            // 处理每个随机元素
            if ((Long) element != player.getPlayerId()) {
                players.add((Long) element);
            }
            if (players.size() == 10) {
                break;
            }
        }
        simplePlayerMap.put(floor, players);
    }

    public void addHelpRewards(long help, int floor) {
        EquiptowerHelp equiptowerHelp = new EquiptowerHelp();
        equiptowerHelp.setId(IdUtil.getId());
        equiptowerHelp.setPlayerId(help);// 奖励发给谁
        equiptowerHelp.setFloor(floor);
        equiptowerHelp.setHelpPlayerId(player.getPlayerId());
        int deltime = (int) (DateUtil.nextDayStartTime(DateUtil.currentTimeMillis(), 1) / 1000);
        equiptowerHelp.setExpiredTime(deltime);
        try {
            // 等待助战奖励记录确切落库后再打 BI 日志并通知在线好友，杜绝落库失败却仍发放内存可领奖励
            cn.game.core.util.AsyncUtils.await(equiptowerHelp.insert());
        } catch (Throwable err) {
            log.error("EquipTowerBattle addHelpRewards insert failed: playerId={}, helpPlayerId={}, floor={}",
                    player.getPlayerId(), help, floor, err);
            return;
        }
        GameLogger.equiptowerassist(player, floor, help);
        // 通知在线玩家（跨节点通过 objectId=0 节点代理单向入队目标玩家邮箱，避免跨玩家互锁；DB 记录已落盘，RPC 瞬态异常降级告警不阻断战斗结算）
        if (PlayerManager.getInstance().isOnline(help)) {
            try {
                GameServerInterface gameServerInterface = cn.game.games.net.game.helper.ServerHelper.getPlayerNodeProxy(help);
                gameServerInterface.addEquipTowerHelp(help, equiptowerHelp);
            } catch (Throwable rpcErr) {
                log.warn("EquipTowerBattle addEquipTowerHelp online notify failed (DB persisted): playerId={}, helpPlayerId={}, floor={}",
                        player.getPlayerId(), help, floor, rpcErr);
            }
        }
    }

    // 在线接收
    public void addHelpReward_onLine(EquiptowerHelp equiptowerHelp) {
        int floorId = equiptowerHelp.getFloor();
        long helpId = equiptowerHelp.getId();
        if (!helpRewardMap.containsKey(floorId)) {
            Map<Long, Integer> v = new HashMap<>();
            helpRewardMap.put(floorId, v);
        }
        helpRewardMap.get(floorId).put(helpId, 0);
    }

    public List<RewardInfo> getTicket() {
        if (DateUtil.currentTimeSeconds() < nextGetTicketTime) {
            return null;
        }
        if (ticketCount > GlobalConst.TicketRefreshMax + player.getWelfareValue(WelfareTypeEnum.TaSuiLingXiaoAddTimes)) {
            return null;
        }
        ticketCount++;
        nextGetTicketTime = DateUtil.currentTimeSeconds() + GlobalConst.TicketRefreshTime * 3600;
        return PlayerHelper.addResources(player, GlobalConst.TicketItemId, 1, OpType.EquipTowerTicket);
    }

    public List<RewardInfo> getHelpReward(List<Long> helpIds, List<Integer> floors) {
        List<RewardInfo> allReward = new ArrayList<>();
        if (helpIds == null || floors == null || helpIds.isEmpty() || helpIds.size() != floors.size()) {
            return allReward;
        }
        for (int i = 0; i < helpIds.size(); i++) {
            getHelpRewardOne(allReward, floors.get(i), helpIds.get(i));
        }
        return allReward;
    }

    public void getHelpRewardOne(List<RewardInfo> allReward, int floor, long helpId) {

        if (!helpRewardMap.containsKey(floor)) {
            return;
        }
        if (!helpRewardMap.get(floor).containsKey(helpId)) {
            return;
        }
        //已领取
        if (helpRewardMap.get(floor).get(helpId) != 0) {
            return;
        }
        helpRewardMap.get(floor).put(helpId, 1);
        int battleId = DungeonTypeEnum.EquipTower.getId() * 10000 + floor;
        BattleConfig battleConfig = BattleManager.instance().get(battleId);
        var tmp = PlayerHelper.addReward(player, battleConfig.SweepReward, OpType.EquipTowerHelp);
        allReward.addAll(tmp);
        GameLogger.equiptowerassistbox(player,floor);
    }

    @Override
    public int checkCustom(int id, int subId, long... args) {
        BattleConfig battleConfig = BattleManager.instance().getNullable(id);
        if (battleConfig == null) {
            return ErrorMsgEnum.pre_condition_check_error.ID;
        }
        int floor = id % 10;
        BattleModule battleModule= player.getBattleModule();
        int unlock =EquipTowerManager.instance().get(floor).mainBattleId ;
        if(!battleModule.isBattlePass( unlock))
        {
            return ErrorMsgEnum.BattleLevel_pre.ID;
        }
        if (args.length > 0) {
            long helpPlayerId = args[0];
            if(helpPlayerId>0)
            {
                if (!simplePlayerMap.containsKey(floor)) {
                    return ErrorMsgEnum.pre_condition_check_error.ID;
                }
                if (!simplePlayerMap.get(floor).contains(helpPlayerId)) {
                    FriendModule friendModule = player.getModule(FriendModule.class);
                    if (!friendModule.isFriend(helpPlayerId)) {
                        return ErrorMsgEnum.pre_condition_check_error.ID;
                    }
                }
                cacheHelpPlayerId = helpPlayerId;
            }
        }
        for (int[] ints : GlobalConst.BattleConsume) {
            PlayerHelper.delResources(player, ints[0], ints[1], OpType.EquipTowerStart);
        }
        return 0;
    }

    @Override
    public int battleStart(int id, int subId) {
        cacheBattleId=id;
        return 0;
    }

    @Override
    public ResultObject<List<RewardInfo>> battleEnd(BattleFieldEndRequest_13000003 request,  BattleMsg.BattleFieldEndResponse_13000004.Builder response) {
        BattleModule battleModule = player.getModule(BattleModule.class);

        int battlefloor = battleModule.getAttackingId() % 10;
        boolean newRecord = !isPass(battlefloor);
        cacheBattleId=0;
        if (request.getWin()) {
            if (cacheHelpPlayerId > 0) {
                addHelpRewards(cacheHelpPlayerId, battlefloor);
                cacheHelpPlayerId = 0;
            }
            if (newRecord) {
                floorData.put(battlefloor, true);
                if (!cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
                        && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId())
                        && RedisUtil.getRedis() != null) {
                    String rediskey = CacheType.EQUIP_TOWER_FLOOR_ID.key(battlefloor);
                    RedisUtil.getRedis().getSet(rediskey).add(player.getPlayerId());
                }
            }
            return ResultObject.success();
        } else { // 失败了，最终结算
            return ResultObject.success();
        }
    }

    public void setRecord(int floor, String request) {
        battleRecord.put(floor, request);
        GameLogger.equiptowerassistvideo(player, floor, DateUtil.currentTimeSeconds());

    }

    public void addRank(int addPoint) {
        RankService.getInstance().updateScoreAsync(player.getServerId(), RankType.EquipTower, player.getPlayerId(), addPoint);
    }
    public void setRank(long totalPoint) {
    	RankService.getInstance().setScoreAsync(player.getServerId(), RankType.EquipTower, player.getPlayerId(), totalPoint);
    }

    @Override
    public ResultObject<List<RewardInfo>> quickEnd(int id, int subId, boolean isWin) {

        return ResultObject.success();
    }
    public boolean hasRed() {
        boolean hasRed1 = false;
        boolean hasRed2 = false;
        boolean hasRed3 = false;
        if (DateUtil.currentTimeSeconds() >= nextGetTicketTime) {
            hasRed1 =true;
        }
        if (ticketCount <= GlobalConst.TicketRefreshMax + player.getWelfareValue(WelfareTypeEnum.TaSuiLingXiaoAddTimes)) {
            hasRed2 =true;
        }
        int received=0;
        int canReceive=0;
        for(var k : helpRewardMap.values() )
        {
            for(var j : k.values() )
            {
                if (j == 1) {
                    received++;
                }else {
                    canReceive++;
                }
            }
        }
        if(canReceive>0) {
            hasRed3= true;
        }
        if(received>=5) {
            hasRed3= false;
        }
        return hasRed1||hasRed2||hasRed3;
    }
    @Override
    public int getType() {
        return DungeonTypeEnum.EquipTower.getId();
    }


    public Map<Integer, List<Long>> getSimplePlayerMap() {
        return simplePlayerMap;
    }

    public int getTicketCount() {
        return  GlobalConst.TicketRefreshMax + player.getWelfareValue(WelfareTypeEnum.TaSuiLingXiaoAddTimes)-ticketCount;
    }

    public long getNextGetTicketTime() {
        return nextGetTicketTime;
    }

    public Map<Integer, Map<Long, Integer>> getHelpRewardMap() {
        return helpRewardMap;
    }

    public Map<Integer, String> getBattleRecord() {
        return battleRecord;
    }
    public void setBattleRecord(Map<Integer, String> battleRecord) {
        this.battleRecord = battleRecord;
    }

    public Map<Integer, Boolean> getFloorData() {
        return floorData;
    }
}
