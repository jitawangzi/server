package cn.game.games.net.game.module.invite;

import static cn.game.games.core.event.EventTypeEnum.PLAYER_CREATE;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import cn.game.core.net.vertx.VxHolder;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.config.InviteConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.manager.InviteManager;
import cn.game.protocol.protobuf.QuestMsg;
import cn.game.protocol.protobuf.ServerMsg;
import cn.game.util.ServerType;
import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.games.cache.entity.Invite;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.data.mapper.InviteMapper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.DAO;
import cn.game.protocol.protobuf.PlayerMsg;
import io.vertx.core.Future;
import org.apache.commons.lang3.StringUtils;

/**
 * @ClassName InviteModule
 *
 * @description: 邀请模块
 * @author: ly
 * @create: 2024-12-24 16:54 @Version 1.0
 */
public class InviteModule extends BasePlayerModule {



    /**我邀请的人的等级 key  我邀请的人角色id，val 等级*/
    Map<Long, Integer> targetLvMap = new ConcurrentHashMap<>();

    /**
     * 领取过奖励的任务下标
     */
    List<Integer> rewardIndexList = new ArrayList<>();

    /**
     * 邀请我的人
     */
    long invitePid;
    @Override
    public void buildPlayerAllInfo(PlayerMsg.PlayerAllInfo.Builder builder) {

    }

    public void saveInviteData(long invitePid){
        this.invitePid = invitePid;
        Invite invite = new Invite();
        invite.setPlayerId(invitePid);
        invite.setDstPid(playerId);
        cn.game.core.util.AsyncUtils.await(DAO.insert(invite));
        GameLogger.invite(player, invitePid);
        notifyLvUpToInvitePlayer(new PlayerEvent(EventTypeEnum.LevelUp, Asset.playerExp.ID, 0));
    }

    private void notifyLvUpToInvitePlayer(PlayerEvent event) {
        if (this.invitePid == 0){
            return;
        }
        // 在切入异步阻塞线程前先完成沙盒隔离校验，防止丢失 ThreadLocal 静音上下文后向远端节点误发邀请升级 RPC
        if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
                || cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
                || cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(this.invitePid)) {
            return;
        }
        int exp = event.getIntParameter(0);
        if (exp != Asset.playerExp.ID) {
            return;
        }
        String inviteServerId = PlayerManager.getInstance().getServerId(invitePid);
        if (!StringUtils.isEmpty(inviteServerId)){
            ServerMsg.NotifyInviteBindAndLvUpRequest_7d000041.Builder req = ServerMsg.NotifyInviteBindAndLvUpRequest_7d000041.newBuilder();
            req.setPid(invitePid);
            req.setTargetPid(playerId);
            req.setLv(player.getLevel());
            log.info("notifyLvUpToInvitePlayer req:{}", req);
            VxHolder.sendRemoteServer(inviteServerId, req.build());
        }
    }

    public void updateTargetLv(long targetPid, int lv){
        int curLv = targetLvMap.getOrDefault(targetPid,1);
        if (curLv > lv){
            return;
        }
        targetLvMap.put(targetPid,lv);
    }

    public void checkRedHot() {
        boolean hasRedhot = false;
    for (InviteConfig config : InviteManager.instance().list()){
        if (rewardIndexList.contains(config.ID)){
            continue;
        }
        int needNum = config.Condition[0];
        int needLv = config.Condition[1];
        if (getFinishLvCount(needLv) >= needNum){
            hasRedhot = true;
            break;
        }
    }
      if (hasRedhot) {
            notifyInviteTaskList();
        }

    }

    @Override
    public EventTypeEnum[] getEventTypes() {
        return new EventTypeEnum[]{PLAYER_CREATE, EventTypeEnum.LoginSuccess,EventTypeEnum.LevelUp};
    }

    @Override
    public void handleEvent(PlayerEvent event) {
        switch (event.getType()){
            case PLAYER_CREATE -> {
                long invitePid = player.getAccount().getInvitePid();
                if (invitePid <= 0){
                    return;
                }
                if (invitePid == playerId){
                    return;
                }
                saveInviteData(invitePid);
                break;
            }

            case LevelUp -> notifyLvUpToInvitePlayer(event);
        }
    }

    @Override
    protected void initFromDb(ListIterator<?> iterator) {
        List<Invite> inviteList = (List<Invite>) iterator.next();
        if (inviteList == null || inviteList.isEmpty()) {
            return;
        }
        List<Long> targetPids = new ArrayList<>(inviteList.size());
        for (Invite invite : inviteList) {
            targetPids.add(invite.getDstPid());
        }
        try {
            Map<Long, Integer> lvMap = getTargetLvMap(targetPids);
            lvMap.forEach(this::updateTargetLv);
            checkRedHot();
        } catch (Exception e) {
            log.error("initFromDb getTargetLvMap failed: playerId={}", playerId, e);
        }
    }

    @Override
    public boolean alwaysStoreDataInStandaloneTable() {
        return true;
    }

	/**
	 * 同步获取被邀请目标玩家的等级映射。
	 *
	 * @param targetPlayers 被邀请玩家 ID 列表
	 * @return 目标玩家 ID -> 等级映射
	 */
	private Map<Long, Integer> getTargetLvMap(List<Long> targetPlayers) {
		List<cn.game.games.core.SimplePlayer> list = PlayerManager.getInstance()
				.batchGetSimplePlayerListFromRedis(targetPlayers);
		Map<Long, Integer> result = new HashMap<>(list.size());
		for (cn.game.games.core.SimplePlayer sp : list) {
			if (sp != null) {
				result.put(sp.id, sp.level);
			}
		}
		return result;
	}

    public Map<Long, Integer> getTargetLvMap() {
        return targetLvMap;
    }

    @Override
    public Class<?>[] defaultDbMapperClass() {
        return new Class<?>[] { InviteMapper.class };
    }

    public void notifyInviteTaskList() {
        QuestMsg.InviteTaskListResponse_20000042.Builder res = QuestMsg.InviteTaskListResponse_20000042.newBuilder();
        InviteManager.instance().list().forEach(inviteConfig -> {
            QuestMsg.InviteTask.Builder taskBuilder = QuestMsg.InviteTask.newBuilder().setIndex(inviteConfig.ID);
            int needNum = inviteConfig.Condition[0];
            int needLv = inviteConfig.Condition[1];
            int num = (int) targetLvMap.values().stream().filter(lv -> lv >= needLv).count();
            taskBuilder.setNum(num >= needNum ? needNum : num);
            res.addTaskList(taskBuilder);
        });
        res.addAllRewardIndexList(rewardIndexList);
        player.getGameClient().sendProtocol(res.build());
    }

    public int getFinishLvCount(int needLv) {
        return (int)targetLvMap.values().stream().filter(lv -> lv >= needLv).count();
    }

    @Override
    public Object inspectState() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("invitePid", invitePid);
        snapshot.put("targetCount", targetLvMap != null ? targetLvMap.size() : 0);
        snapshotBoundedMap(targetLvMap, k -> k, v -> v, snapshot, "targetLvMap", "targetLvMapTruncated");
        snapshotBoundedList(rewardIndexList, v -> v, snapshot, "rewardIndexList", "rewardIndexListTruncated");
        return snapshot;
    }
}
