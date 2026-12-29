package cn.game.games.net.game.module.quest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.google.common.primitives.Ints;

import cn.game.core.net.client.NetClient;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.ResultObject;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.QuestHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.invite.InviteHandler;
import cn.game.games.net.game.module.player.pointreward.PointRewardModule;
import cn.game.games.net.game.module.player.pointreward.PointRewardType;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.QuestConfig;
import cn.game.protocol.generated.enume.QuestTypeEnum;
import cn.game.protocol.generated.manager.QuestManager;
import cn.game.protocol.generated.manager.QuestPointRewardManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.QuestMsg.QuestAcceptRequest_20000026;
import cn.game.protocol.protobuf.QuestMsg.QuestAcceptResponse_20000027;
import cn.game.protocol.protobuf.QuestMsg.QuestBranchPriorityRequest_20000028;
import cn.game.protocol.protobuf.QuestMsg.QuestBranchPriorityResponse_20000029;
import cn.game.protocol.protobuf.QuestMsg.QuestChallengeGroupDetailRequest_20000022;
import cn.game.protocol.protobuf.QuestMsg.QuestChallengeGroupDetailResponse_20000023;
import cn.game.protocol.protobuf.QuestMsg.QuestChallengeGroupRequest_20000020;
import cn.game.protocol.protobuf.QuestMsg.QuestChallengeGroupResponse_20000021;
import cn.game.protocol.protobuf.QuestMsg.QuestChooseRewardRequest_20000033;
import cn.game.protocol.protobuf.QuestMsg.QuestChooseRewardResponse_20000034;
import cn.game.protocol.protobuf.QuestMsg.QuestListAllResponse_20000052;
import cn.game.protocol.protobuf.QuestMsg.QuestListRequest_20000001;
import cn.game.protocol.protobuf.QuestMsg.QuestListResponse_20000002;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveActivePointRequest_20000008;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveActivePointResponse_20000009;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveRequest_20000004;
import cn.game.protocol.protobuf.QuestMsg.QuestReceiveResponse_20000005;
import cn.game.protocol.protobuf.QuestMsg.QuestUpdateResponse_20000031;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;

@Component
public class QuestHandler extends GameBaseHandler {

	@Override
	protected int getModule() {
		return 0x20;
	}

	@Override
	protected void inititialize() {

		putInvoker(PbProtocol.QuestListRequest_20000001, this::list);
		putInvoker(PbProtocol.QuestListAllRequest_20000051, this::listAll);
		putInvoker(PbProtocol.QuestReceiveRequest_20000004, this::receive);
		putInvoker(PbProtocol.QuestChooseRewardRequest_20000033, this::chooseReward);
		putInvoker(PbProtocol.QuestReceiveActivePointRequest_20000008, this::activeReceive);
		putInvoker(PbProtocol.QuestChallengeGroupRequest_20000020, this::group);
		putInvoker(PbProtocol.QuestChallengeGroupDetailRequest_20000022, this::groupDetail);
		putInvoker(PbProtocol.QuestAcceptRequest_20000026, this::accept);
		putInvoker(PbProtocol.QuestBranchPriorityRequest_20000028, this::branchPriority);
		putInvoker(PbProtocol.QuestUpdateRequest_20000030, this::update);

		putInvoker(PbProtocol.InviteTaskListRequest_20000041, InviteHandler::list);
		putInvoker(PbProtocol.RewardInviteTaskRequest_20000043, InviteHandler::rewardInviteTask);
	}

	protected void update(NetClient client, Object message) {
		// QuestUpdateRequest_20000030 在 QuestMsg.proto 中已标记 @NotUse 且当前无客户端可信上报任务，
		// 统一拒绝以杜绝外挂通过该入口凭空推进任意服务端任务进度
		QuestUpdateResponse_20000031.Builder resp = QuestUpdateResponse_20000031.newBuilder();
		client.sendProtocol(resp, ErrorMsgEnum.illegal_request.getId());
	}

	protected void branchPriority(NetClient client, Object message) {
		QuestBranchPriorityRequest_20000028 req = (QuestBranchPriorityRequest_20000028) message;
		QuestBranchPriorityResponse_20000029.Builder resp = QuestBranchPriorityResponse_20000029.newBuilder();
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		int group = req.getGroup();
		QuestModule questModule = player.getModule(QuestModule.class);
		boolean hasBranchGroup = questModule.hasBranchGroup(group);
		if (!hasBranchGroup) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		client.sendProtocol(resp);
	}

	protected void accept(NetClient client, Object message) {
		QuestAcceptRequest_20000026 req = (QuestAcceptRequest_20000026) message;
		QuestAcceptResponse_20000027.Builder resp = QuestAcceptResponse_20000027.newBuilder();
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		int id = req.getId();
		if (QuestManager.instance().getNullable(id) == null) {
			client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		QuestModule questModule = player.getModule(QuestModule.class);
		Quest quest = questModule.get(id);
		if (quest == null) { // 接任务之前应该已经有了
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		if (!questModule.canAccept(id)) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}

		questModule.setState(quest, QuestHelper.ACCEPTED, true);

		resp.setQuest(quest.toQuestInfo());
		client.sendProtocol(resp);
	}

	protected void groupDetail(NetClient client, Object message) {
		QuestChallengeGroupDetailRequest_20000022 req = (QuestChallengeGroupDetailRequest_20000022) message;
		QuestChallengeGroupDetailResponse_20000023.Builder resp = QuestChallengeGroupDetailResponse_20000023.newBuilder();
		int id = req.getId();

		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		QuestModule questModule = player.getModule(QuestModule.class);

		Map<Integer, QuestChallenge> challenges = questModule.getChallenges();
		if (challenges != null) {
			challenges.get(id);
		}
		client.sendProtocol(resp);
	}

	protected void group(NetClient client, Object message) {
		QuestChallengeGroupResponse_20000021.Builder resp = QuestChallengeGroupResponse_20000021.newBuilder();
		client.sendProtocol(resp.build());
	}

	protected void activeReceive(NetClient client, Object message) {
		QuestReceiveActivePointRequest_20000008 req = (QuestReceiveActivePointRequest_20000008) message;
		QuestReceiveActivePointResponse_20000009.Builder resp = QuestReceiveActivePointResponse_20000009.newBuilder();
		List<Integer> index = req.getIndexList();
		QuestTypeEnum type = QuestTypeEnum.getNullable(req.getType());
		if (type == null || QuestPointRewardManager.instance().getNullable(type.ID) == null) {
			client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		PointRewardModule pointRewardModule = player.getPointRewardModule();

		ResultObject<List<RewardInfo>> resultObject = pointRewardModule.addReward(PointRewardType.QUEST, type.ID, Ints.toArray(index));
		if (!resultObject.isOK()) {
			client.sendProtocol(resp, resultObject.getErrorCode());
			return;
		}
		resp.addAllRewards(resultObject.getValue());
		client.sendProtocol(resp.build());
		if (type == QuestTypeEnum.SevenDaysCarniva) {
			for (Integer integer : index) {
				GameLogger.activity(player, 11, integer);
			}
		}
	}

	protected void listAll(NetClient client, Object message) {
		QuestListAllResponse_20000052.Builder resp = QuestListAllResponse_20000052.newBuilder();
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		resp.addAllQuestGroups(player.getQuestModule().buildAllGroup());
		client.sendProtocol(resp);
	}

	protected void list(NetClient client, Object message) {
		QuestListRequest_20000001 req = (QuestListRequest_20000001) message;
		QuestListResponse_20000002.Builder resp = QuestListResponse_20000002.newBuilder();
		QuestTypeEnum type = QuestTypeEnum.getNullable(req.getType());
		if (type == null) {
			client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		long playerId = client.getPlayerId();
		resp.addAllQuests(PbBuilder.buildQuestByGroup(playerId, type));
		client.sendProtocol(resp);
	}

	protected void chooseReward(NetClient client, Object message) {
		QuestChooseRewardRequest_20000033 req = (QuestChooseRewardRequest_20000033) message;
		QuestChooseRewardResponse_20000034.Builder resp = QuestChooseRewardResponse_20000034.newBuilder();

		int id = req.getId();
		int index = req.getIndex();
		QuestConfig questConfig = QuestManager.instance().getNullable(id);
		if (questConfig == null) {
			client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		if (questConfig.Type == QuestTypeEnum.Guild.ID && player.getGuildId() == 0) {
			client.sendProtocol(resp, ErrorMsgEnum.zong_men_not_exist.getId());
			return;
		}
		QuestModule questModule = player.getModule(QuestModule.class);
		List<RewardInfo> rewards = questModule.receive(id, index);
		if (rewards == null || rewards.isEmpty()) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		resp.addAllRewards(rewards);
		client.sendProtocol(resp);
	}

	protected void receive(NetClient client, Object message) {
		QuestReceiveRequest_20000004 req = (QuestReceiveRequest_20000004) message;
		QuestReceiveResponse_20000005.Builder resp = QuestReceiveResponse_20000005.newBuilder();

		List<Integer> ids = req.getIdsList();
		if (ids.isEmpty()) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		QuestModule questModule = player.getModule(QuestModule.class);

		// 前置校验所有任务 ID 存在性、重复键与公会资格，防止异常崩溃与重复键折叠攻击
		Set<Integer> seenIds = new HashSet<>(ids.size());
		for (int id : ids) {
			if (!seenIds.add(id)) {
				client.sendProtocol(resp, ErrorMsgEnum.repeat_request.getId());
				return;
			}
			QuestConfig questConfig = QuestManager.instance().getNullable(id);
			if (questConfig == null) {
				client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
				return;
			}
			if (questConfig.Type == QuestTypeEnum.Guild.ID && player.getGuildId() == 0) {
				client.sendProtocol(resp, ErrorMsgEnum.zong_men_not_exist.getId());
				return;
			}
		}

		List<RewardInfo> rewards = new ArrayList<>();
		List<Integer> claimedIds = new ArrayList<>(ids.size());
		for (Integer id : ids) {
			List<RewardInfo> singleRewards = questModule.receive(id);
			if (singleRewards != null) {
				rewards.addAll(singleRewards);
				claimedIds.add(id);
			}
		}
		if (rewards.isEmpty()) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		resp.addAllRewards(rewards);
		client.sendProtocol(resp);
		// 仅对真实完成领取的任务写入 BI 日志，避免混入未完成 ID 时误记完成日志
		for (Integer id : claimedIds) {
			QuestConfig questConfig = QuestManager.instance().get(id);
			if (questConfig.Type == QuestTypeEnum.Achievement.ID) {
				GameLogger.achievement(player, id);
			} else {
				GameLogger.task(player, id, true);
			}
		}
	}
}
