package cn.game.games.net.game.module.pvp;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.net.client.NetClient;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.NPCConfig;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.generated.manager.NPCManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BattleMsg;
import cn.game.protocol.protobuf.RewardMsg;
import cn.game.util.GameUtil;

/**
 * 大道争锋离线 PVP 玩法处理器（玩家虚拟线程内全同步执行）。
 */
public class OfflineBattleHandler {
	private static final Logger log = LoggerFactory.getLogger(OfflineBattleHandler.class);

	/** 每次挑战花费 1 张挑战券（ItemID=205023）。 */
	static final int DA_DAO_TICK_ITEM_ID = 205023;

	/** 目标列表刷新请求。 */
	public static void searchTargetList(NetClient client, Object o) {
		BattleMsg.BattlePvPTargetListResponse_13000112.Builder res = BattleMsg.BattlePvPTargetListResponse_13000112.newBuilder();
		BattleMsg.BattlePvPTargetListRequest_13000111 req = (BattleMsg.BattlePvPTargetListRequest_13000111) o;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		OfflineBattleModule module = player.getOfflineBattleModule();
		if (!player.isFuncOpen(InitialUI.AvenueBattle)) {
			client.sendProtocol(res, ErrorMsgEnum.func_not_open.ID);
			return;
		}
		if (!module.isPlay()) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_play.ID);
			return;
		}

		int totalRefreshNum = module.freeRefreshNum + module.costRefreshNUm;
		if (totalRefreshNum >= GlobalConst.DaDaoFreeCnt1 + GlobalConst.DaDaoPayCnt.length) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_refresh_is_max.ID);
			return;
		}
		boolean usePaidRefresh = module.freeRefreshNum >= GlobalConst.DaDaoFreeCnt1;
		int[] paidCost = null;
		if (usePaidRefresh) {
			if (!req.getUseCost()) {
				client.sendProtocol(res, ErrorMsgEnum.da_dao_free_refresh_is_max.ID);
				return;
			}
			paidCost = GlobalConst.DaDaoPayCnt[module.costRefreshNUm];
			if (!PlayerHelper.isEnough(player, paidCost[0], paidCost[1])) {
				client.sendProtocol(res, ErrorMsgEnum.resource_not_enough.ID);
				return;
			}
		}
		List<Integer> scoreList = new ArrayList<>();
		try {
			List<SimplePlayer> result = module.searchTargetList(req.getRefreshFlag(), scoreList);
			if (usePaidRefresh) {
				PlayerHelper.delResources(player, paidCost[0], paidCost[1], OpType.DA_DAO_Buy, true);
				module.costRefreshNUm++;
			} else {
				module.freeRefreshNum++;
			}
			for (SimplePlayer simplePlayer : result) {
				res.addTargetList(simplePlayer.toSimplePlayerInfo());
			}
			res.addAllScoreList(scoreList);
			res.setRefreshNum(module.costRefreshNUm);
			res.setFreeRefreshNum(module.freeRefreshNum);
			client.sendProtocol(res);
		} catch (Exception err) {
			log.error("OfflineBattle searchTargetList failed: playerId={}", player.getPlayerId(), err);
			client.sendProtocol(res, ErrorMsgEnum.unknown.ID);
		}
	}

	/** 开始战斗请求。 */
	public static void startBattle(NetClient client, Object o) {
		BattleMsg.BattlePvPStartResponse_13000114.Builder res = BattleMsg.BattlePvPStartResponse_13000114.newBuilder();
		BattleMsg.BattlePvPStartRequest_13000113 req = (BattleMsg.BattlePvPStartRequest_13000113) o;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		OfflineBattleModule module = player.getOfflineBattleModule();
		if (!player.isFuncOpen(InitialUI.AvenueBattle)) {
			client.sendProtocol(res, ErrorMsgEnum.func_not_open.ID);
			return;
		}
		if (!module.isPlay()) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_play.ID);
			return;
		}
		if (!PlayerHelper.isEnough(player, DA_DAO_TICK_ITEM_ID, 1)) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_play_num_not_enough.ID);
			return;
		}
		if (module.getInBattlePlayer() != null || module.getInBattleTargetId() > 0L) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_in_battle.ID);
			return;
		}
		long targetPid;
		try {
			targetPid = Long.parseLong(req.getTargetId());
		} catch (NumberFormatException e) {
			client.sendProtocol(res, ErrorMsgEnum.request_parameter_error.ID);
			return;
		}
		boolean match = module.matchRefreshTargetList.stream().anyMatch(matchPid -> matchPid == targetPid);
		if (!match) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_found_target_Player.ID);
			return;
		}
		res.setSelfAttrs(player.getAttrModule().buildBattleAttrs());
		boolean isNpc = OfflineBattleModule.findNpcConfig(targetPid) != null;
		SimplePlayer targetPlayer = module.getTargetPlayer(targetPid);
		if (!isNpc && targetPlayer == null) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_found_target_Player.ID);
			return;
		}
		module.setInBattleTargetId(targetPid);
		if (targetPlayer != null) {
			try {
				res.setTargetAttrs(targetPlayer.getPlayerBattleAttrs());
				BattleMsg.BattleLineupInfo.Builder targetLineup = BattleMsg.BattleLineupInfo.newBuilder();
				targetLineup.setBattleType(DungeonTypeEnum.CHAPTER_TYPE_DA_DAO.getId());
				var lineupMap = targetPlayer.getLineupMaps().get(DungeonTypeEnum.CHAPTER_TYPE_DA_DAO.getId());
				if (lineupMap != null) {
					lineupMap.forEach((k, v) -> {
						targetLineup.addLineups(
								BattleMsg.LineupInfo.newBuilder()
										.setSeq(k)
										.addAllHeroUid(v.stream().map(h -> h.getId() + "").collect(Collectors.toList()))
										.addAllHeroId(v.stream().map(h -> h.getConfigId()).collect(Collectors.toList()))
										.build());
						res.setTargetLineupInfo(targetLineup.build());
					});
				}
				res.setTargetSecretscriptInfo(targetPlayer.toSecretscriptPbInfo(DungeonTypeEnum.CHAPTER_TYPE_DA_DAO));
			} catch (Exception e) {
				log.error("OfflineBattle startBattle build lineup failed: playerId={}, targetId={}",
						player.getPlayerId(), targetPid, e);
				module.setInBattlePlayer(null);
				module.setInBattleTargetId(0L);
				throw e;
			}
		}
		client.sendProtocol(res);
	}

	/** 结算战斗请求。 */
	public static void endBattle(NetClient client, Object o) {
		BattleMsg.BattlePvPEndResponse_13000116.Builder res = BattleMsg.BattlePvPEndResponse_13000116.newBuilder();
		BattleMsg.BattlePvPEndRequest_13000115 req = (BattleMsg.BattlePvPEndRequest_13000115) o;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		if (!player.isFuncOpen(InitialUI.AvenueBattle)) {
			client.sendProtocol(res, ErrorMsgEnum.func_not_open.ID);
			return;
		}
		OfflineBattleModule module = player.getOfflineBattleModule();
		if (!module.isPlay()) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_play.ID);
			return;
		}
		if (!PlayerHelper.isEnough(player, DA_DAO_TICK_ITEM_ID, 1)) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_play_num_not_enough.ID);
			return;
		}
		long targetPid;
		try {
			targetPid = Long.parseLong(req.getTargetId());
		} catch (NumberFormatException e) {
			client.sendProtocol(res, ErrorMsgEnum.request_parameter_error.ID);
			return;
		}
		// 强制校验 targetPid 与当前合法开战目标及刷新名单一致，杜绝跳过 startBattle 伪造任意 targetId 刷分/扣分
		if (targetPid <= 0L || module.getInBattleTargetId() != targetPid
				|| !module.matchRefreshTargetList.contains(targetPid)) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_found_target_Player.ID);
			return;
		}
		try {
			// 先完成可能失败的远端 Redis 积分更新，成功后再扣门票、递增挑战次数与派发事件，避免失败白扣资源
			module.updateScore(req.getWin(), targetPid, res);
			PlayerHelper.delResources(player, DA_DAO_TICK_ITEM_ID, 1, OpType.DA_DAO_JOIN, true);
			module.playNum++;
			player.fireAndHandleEvent(EventTypeEnum.ParticipatePVPStart);
			if (req.getWin()) {
				res.addAllRewards(
						PlayerHelper.addResources(
								player,
								GameUtil.arrayAddition(
										GlobalConst.DaDaoChallengeCoin,
										player.getWelfareValue(WelfareTypeEnum.DadaoFriendAddition)),
								OpType.DA_DAO_WIN));
			}
			if (module.playNum <= GlobalConst.DaDaoBrawlPoint.length) {
				res.addAllRewards(
						PlayerHelper.addResources(
								player,
								GameUtil.arrayAddition(
										GlobalConst.DaDaoBrawlPoint[module.playNum - 1],
										player.getWelfareValue(WelfareTypeEnum.DadaoFriendAddition)),
								OpType.DA_DAO_JOIN));
			}
			client.sendProtocol(res);
		} catch (Throwable failure) {
			player.handleFail(failure);
		} finally {
			module.setInBattlePlayer(null);
			module.setInBattleTargetId(0L);
		}
	}

	/** 获取大道争锋信息。 */
	public static void getInfo(NetClient client, Object o) {
		BattleMsg.BattlePvPInfoResponse_13000118.Builder res = BattleMsg.BattlePvPInfoResponse_13000118.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		if (!player.isFuncOpen(InitialUI.AvenueBattle)) {
			client.sendProtocol(res, ErrorMsgEnum.func_not_open.ID);
			return;
		}
		OfflineBattleModule module = player.getOfflineBattleModule();
		module.checkAndInit();

		res.setNum(module.playNum);
		res.setNextSeasonTimer((int) (module.nextSeasonTimer / 1000L));
		res.setSettlementDayTimer((int) (module.getDaySettlementTimer() / 1000L));
		res.setSettlementSeasonTimer((int) (module.getSeasonSettlementTimer() / 1000L));
		res.setBuyNum(module.buyNum);
		res.putAllSecretscriptMap(player.getSecretscriptModule().getPvPSecretscriptMap());
		res.setFreeRefreshNum(module.freeRefreshNum);
		res.setRefreshNum(module.costRefreshNUm);

		List<Integer> scoreList = new ArrayList<>();
		if (!module.tempRefreshList.isEmpty()) {
			for (SimplePlayer simplePlayer : module.tempRefreshList) {
				res.addTargetList(simplePlayer.toSimplePlayerInfo());
			}
			module.fillSearchTargetScoreList(module.tempRefreshList, scoreList);
			res.addAllScoreList(scoreList);
			client.sendProtocol(res);
		} else if (!module.matchRefreshTargetList.isEmpty()) {
			try {
				List<SimplePlayer> findList = PlayerManager.getInstance()
						.batchGetSimplePlayerListFromRedis(module.matchRefreshTargetList);
				List<SimplePlayer> simplePlayerList = new ArrayList<>(findList.size());
				for (int i = 0; i < findList.size(); i++) {
					SimplePlayer simplePlayer = findList.get(i);
					if (simplePlayer == null) {
						NPCConfig npcConfig = OfflineBattleModule.findNpcConfig(module.matchRefreshTargetList.get(i));
						if (npcConfig == null) {
							continue;
						}
						simplePlayer = SimplePlayer.makeByNpcConfig(npcConfig);
					}
					res.addTargetList(simplePlayer.toSimplePlayerInfo());
					simplePlayerList.add(simplePlayer);
				}
				module.fillSearchTargetScoreList(simplePlayerList, scoreList);
				res.addAllScoreList(scoreList);
			} catch (Exception e) {
				log.error("OfflineBattle getInfo load target list failed: playerId={}", player.getPlayerId(), e);
			}
			client.sendProtocol(res);
		} else {
			client.sendProtocol(res);
		}
	}

	/** 购买挑战券请求。 */
	public static void buyTime(NetClient client, Object o) {
		BattleMsg.BattleBuyPvPTimeResponse_13000122.Builder res = BattleMsg.BattleBuyPvPTimeResponse_13000122.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		if (!player.isFuncOpen(InitialUI.AvenueBattle)) {
			client.sendProtocol(res, ErrorMsgEnum.func_not_open.ID);
			return;
		}
		OfflineBattleModule module = player.getOfflineBattleModule();
		if (!module.isPlay()) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_not_play.ID);
			return;
		}
		if (module.buyNum >= GlobalConst.DaDaoChallengeTicketCost.length) {
			client.sendProtocol(res, ErrorMsgEnum.da_dao_play_num_not_enough.ID);
			return;
		}
		int[] costs = GlobalConst.DaDaoChallengeTicketCost[module.buyNum];
		PlayerHelper.delResources(player, costs, OpType.DA_DAO_Buy);
		module.buyNum++;

		List<RewardMsg.RewardInfo> drops = PlayerHelper.addResources(player, DA_DAO_TICK_ITEM_ID, 1, OpType.DA_DAO_Buy, true);
		res.setBuyNum(module.buyNum);
		res.addAllRewards(drops);
		client.sendProtocol(res);
	}
}
