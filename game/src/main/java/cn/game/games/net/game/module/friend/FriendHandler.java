package cn.game.games.net.game.module.friend;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.google.protobuf.ProtocolStringList;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.socket.handler.BaseHandler;
import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.entity.Friend;
import cn.game.games.cache.entity.FriendApplication;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.data.mapper.FriendMapper;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.FriendHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.friend.FriendModule;
import cn.game.games.util.DAO;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.FriendMsg.FriendAddPush_30000023;
import cn.game.protocol.protobuf.FriendMsg.FriendApplicationRequest_30000007;
import cn.game.protocol.protobuf.FriendMsg.FriendApplicationResponse_30000008;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyListResponse_30000054;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyPush_30000022;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyRequest_30000005;
import cn.game.protocol.protobuf.FriendMsg.FriendApplyResponse_30000006;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackListResponse_30000052;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackRequest_30000010;
import cn.game.protocol.protobuf.FriendMsg.FriendBlackResponse_30000011;
import cn.game.protocol.protobuf.FriendMsg.FriendDelPush_30000024;
import cn.game.protocol.protobuf.FriendMsg.FriendDeleteRequest_30000009;
import cn.game.protocol.protobuf.FriendMsg.FriendDeleteResponse_3000000a;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftPush_30000028;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftReceiveRequest_30000014;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftReceiveResponse_30000015;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftRequest_30000012;
import cn.game.protocol.protobuf.FriendMsg.FriendGiftResponse_30000013;
import cn.game.protocol.protobuf.FriendMsg.FriendInfo;
import cn.game.protocol.protobuf.FriendMsg.FriendListRequest_30000001;
import cn.game.protocol.protobuf.FriendMsg.FriendListResponse_30000002;
import cn.game.protocol.protobuf.FriendMsg.FriendRecommendRequest_30000003;
import cn.game.protocol.protobuf.FriendMsg.FriendRecommendResponse_30000004;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.SpringContextLoader;
import io.vertx.core.Future;

@Component
public class FriendHandler extends GameBaseHandler {

	@Override
	protected int getModule() {
		return 0x30;
	}

	@Override
	protected void inititialize() {

		putInvoker(PbProtocol.FriendListRequest_30000001, this::list);
		putInvoker(PbProtocol.FriendBlackListRequest_30000051, this::blackList);
		putInvoker(PbProtocol.FriendApplyListRequest_30000053, this::applyList);
		putInvoker(PbProtocol.FriendRecommendRequest_30000003, this::recommend);
//		putInvoker(PbProtocol.FriendSearchRequest_30000020, this::search);
		putInvoker(PbProtocol.FriendApplyRequest_30000005, this::apply);
		putInvoker(PbProtocol.FriendApplicationRequest_30000007, this::application);
		putInvoker(PbProtocol.FriendDeleteRequest_30000009, this::delete);
		putInvoker(PbProtocol.FriendBlackRequest_30000010, this::black);
		putInvoker(PbProtocol.FriendGiftRequest_30000012, this::gift);
		putInvoker(PbProtocol.FriendGiftReceiveRequest_30000014, this::giftReceive);
		putInvoker(PbProtocol.FriendApplyPush_30000022, this::remoteApply);
		putInvoker(PbProtocol.FriendAddPush_30000023, this::remoteAdd);
		putInvoker(PbProtocol.FriendDelPush_30000024, this::remoteDelete);
		putInvoker(PbProtocol.FriendGiftPush_30000028, this::remoteGift);

	}

	protected void list(NetClient client, Object message) {
		FriendListResponse_30000002.Builder response = FriendListResponse_30000002.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FriendModule friendModule = player.getModule(FriendModule.class);
		List<Friend> allFriends = friendModule.getAllFriends();
		List<String> ids = allFriends.stream().map(Friend::getFriendId).map(CacheType.PLAYER_SIMPLE::key).collect(Collectors.toList());
		List<SimplePlayer> result = RedisLocalCache.getInstance().multiGet(ids);
		for (int i = 0; i < result.size(); i++) {
			SimplePlayer simplePlayer = result.get(i);
			if (simplePlayer == null) {
				continue;
			}
			FriendInfo.Builder friendBuilder = FriendInfo.newBuilder();
			Friend friend = allFriends.get(i);
			friendBuilder.setGift(friend.toFriendGiftInfo());
			friendBuilder.setPlayer(simplePlayer.toSimplePlayerInfo());
			response.addFriends(friendBuilder);
		}
		client.sendProtocol(response.build());
	}

	protected void blackList(NetClient client, Object message) {
		FriendBlackListResponse_30000052.Builder resp = FriendBlackListResponse_30000052.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FriendModule friendModule = player.getModule(FriendModule.class);
		List<Friend> allFriends = friendModule.getAllBlack();
		List<String> ids = allFriends.stream().map(Friend::getFriendId).map(CacheType.PLAYER_SIMPLE::key).collect(Collectors.toList());
		List<SimplePlayer> result = RedisLocalCache.getInstance().multiGet(ids);
		for (SimplePlayer simplePlayer : result) {
			if (simplePlayer != null) {
				resp.addPlayers(simplePlayer.toSimplePlayerInfo());
			}
		}
		client.sendProtocol(resp.build());
	}

	protected void applyList(NetClient client, Object message) {
		FriendApplyListResponse_30000054.Builder resp = FriendApplyListResponse_30000054.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FriendModule friendModule = player.getModule(FriendModule.class);
		List<String> ids = friendModule
				.getAllApplications()
				.values()
				.stream()
				.map(FriendApplication::getApplyPlayerId)
				.map(CacheType.PLAYER_SIMPLE::key)
				.collect(Collectors.toList());
		List<SimplePlayer> result = RedisLocalCache.getInstance().multiGet(ids);
		resp.addAllPlayers(PbBuilder.buildSimplePlayerInfos(result));
		client.sendProtocol(resp.build());
	}

	protected void recommend(NetClient client, Object message) {
		FriendRecommendResponse_30000004.Builder resp = FriendRecommendResponse_30000004.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FriendModule friendModule = player.getModule(FriendModule.class);
		List<SimplePlayer> players;
		if (friendModule.getRefreshCount() >= GlobalConst.FriendFresh) {
			players = RedisLocalCache.getInstance().multiGet(
					CacheType.PLAYER_SIMPLE,
					friendModule.getLastRefreshPlayers().stream().map(String::valueOf).toArray(String[]::new));
		} else {
			players = PlayerManager.getInstance().searchPlayers(player);
			friendModule.setRefreshCount(friendModule.getRefreshCount() + 1);
		}
		resp.addAllPlayers(PbBuilder.buildSimplePlayerInfos(players));
		client.sendProtocol(resp.build());
	}
	protected void apply(NetClient client, Object message) {
		FriendApplyRequest_30000005 request = (FriendApplyRequest_30000005) message;
		FriendApplyResponse_30000006.Builder resp = FriendApplyResponse_30000006.newBuilder();

		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		FriendModule myFriendModule = player.getModule(FriendModule.class);

		List<String> friendIdList = request.getPlayerIdsList();
		if (friendIdList.isEmpty()) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		// 阶段一：全量解析、去重、黑名单与每日申请额度前置校验，杜绝中途失败造成部分写入与额度虚耗
		List<Long> validTargets = new java.util.ArrayList<>(friendIdList.size());
		java.util.Set<Long> seenIds = new java.util.HashSet<>(friendIdList.size());
		for (String rawId : friendIdList) {
			long id = parsePositiveLong(rawId);
			if (id <= 0L) {
				client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
				return;
			}
			if (!seenIds.add(id)) {
				client.sendProtocol(resp.build(), ErrorMsgEnum.repeat_request.getId());
				return;
			}
			if (id == playerId || myFriendModule.isFriend(id)) {
				continue;
			}
			if (myFriendModule.isBlack(id)) {
				client.sendProtocol(resp.build(), ErrorMsgEnum.black_friend_not_send.getId());
				return;
			}
			if (myFriendModule.getMyApplications().contains(id)) {
				continue;
			}
			validTargets.add(id);
		}
		if (myFriendModule.getApplicationCount() + validTargets.size() > GlobalConst.FriendApplicationMax) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.times_limit.getId());
			return;
		}

		// 阶段二：按实际有效申请人数原子提交
		myFriendModule.setApplicationCount(myFriendModule.getApplicationCount() + validTargets.size());
		for (Long id : validTargets) {
			if (PlayerManager.getInstance().isOnline(id)) {
				if (!isSandboxFriendRpcBlocked(playerId, id)) {
					String serverId = PlayerManager.getInstance().getServerId(id);
					FriendApplyPush_30000022 build = FriendApplyPush_30000022
							.newBuilder()
							.setApplyPlayerId(playerId)
							.setPlayerId(id)
							.setApplyPlayerServer(ServerContext.getInstance().getServerId())
							.build();
					VxHolder.requestRemoteServer(serverId, build);
				}
				continue;
			}
			myFriendModule.addMyApplication(id);
			if (!isSandboxFriendRpcBlocked(playerId, id)) {
				FriendApplication friendApplication = FriendApplication.valueOf(id, playerId, "");
				DAO.insert(friendApplication);
			}
		}
		client.sendProtocol(resp.build());

	}
	protected void remoteApply(NetClient client, Object message) {
		FriendApplyPush_30000022 request = (FriendApplyPush_30000022) message;
		long playerId = request.getPlayerId();
		long applyPlayerId = request.getApplyPlayerId();
		String applyPlayerServer = request.getApplyPlayerServer();
		if (isCrossServerSandboxParticipant(playerId, applyPlayerId)) {
			log.warn("拦截涉沙盒玩家的跨服好友申请推送 playerId={} applyPlayerId={}", playerId, applyPlayerId);
			return;
		}

        Player target = findPlayer(playerId);
        if (target != null) {
            final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
            submitPlayerMutation(target, () -> FriendHelper.receiveApplication(playerId, applyPlayerId, applyPlayerServer))
                    .onFailure(failure -> {
                        try (cn.game.util.log.LogContext.Scope ignored = logSnap.attachForEntity(playerId)) {
                            log.warn("跨服好友申请写入失败 playerId={}", playerId, failure);
                        }
                    });
        } else { FriendHelper.receiveApplication(playerId, applyPlayerId, applyPlayerServer); }
	}
	protected void remoteAdd(NetClient client, Object message) {
		FriendAddPush_30000023 request = (FriendAddPush_30000023) message;
		long playerId = request.getPlayerId();
		long friendId = request.getFriendId();
		String friendServer = request.getFriendServer();
		if (isCrossServerSandboxParticipant(playerId, friendId)) {
			log.warn("拦截涉沙盒玩家的跨服好友添加推送 playerId={} friendId={}", playerId, friendId);
			return;
		}
        Runnable apply = () -> {
		boolean ret = FriendHelper.addFriend(playerId, friendId, friendServer, Friend.FRIEND);
		if (ret) {
			FriendHelper.removeMyApplication(playerId, friendId);
			FriendHelper.removeApplication(playerId, friendId);
		}
        };
        Player target = findPlayer(playerId);
        if (target != null) {
            final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
            submitPlayerMutation(target, apply).onFailure(failure -> {
                try (cn.game.util.log.LogContext.Scope ignored = logSnap.attachForEntity(playerId)) {
                    log.warn("跨服添加好友写入失败 playerId={}", playerId, failure);
                }
            });
        } else { apply.run(); }

	}

	protected void application(NetClient client, Object message) {

		FriendApplicationRequest_30000007 request = (FriendApplicationRequest_30000007) message;
		FriendApplicationResponse_30000008.Builder builder = FriendApplicationResponse_30000008.newBuilder();

		List<String> friendIdList = request.getPlayerIdsList();
		boolean agree = request.getAgree();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FriendModule friendModule = player.getModule(FriendModule.class);

		if (friendIdList.isEmpty()) {
			client.sendProtocol(builder.build(), ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		List<Long> parsedIds = new java.util.ArrayList<>(friendIdList.size());
		java.util.Set<Long> seenIds = new java.util.HashSet<>(friendIdList.size());
		for (String idString : friendIdList) {
			long id = parsePositiveLong(idString);
			if (id <= 0L) {
				client.sendProtocol(builder.build(), ErrorMsgEnum.request_parameter_error.getId());
				return;
			}
			if (!seenIds.add(id)) {
				client.sendProtocol(builder.build(), ErrorMsgEnum.repeat_request.getId());
				return;
			}
			parsedIds.add(id);
		}
		for (int i = 0; i < parsedIds.size(); i++) {
			long id = parsedIds.get(i);
			boolean flag = friendModule.applicationDeal(id, agree);
			if (flag) {
				builder.addFriendIds(friendIdList.get(i));
			}
		}
		client.sendProtocol(builder.build());

	}

	protected void black(NetClient client, Object message) {

		FriendBlackRequest_30000010 request = (FriendBlackRequest_30000010) message;
		FriendBlackResponse_30000011.Builder resp = FriendBlackResponse_30000011.newBuilder();

		String idString = request.getId();
		long friendId = parsePositiveLong(idString);
		long playerId = client.getPlayerId();
		if (friendId <= 0L || friendId == playerId) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);

		FriendModule friendModule = player.getModule(FriendModule.class);
		if (!friendModule.isFriend(friendId)) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.player_check_error.getId());
			return;
		}

		Friend friend = friendModule.getFriend(friendId);
		if (friend != null) {
			friend.setRelation(Friend.BLACK);
			friend.setGift(false);
			friend.setGifted(false);
			friend.setReceive(false);
			DAO.update(friend);
		} else {
			friendModule.addFriend(friendId, "", Friend.BLACK);
		}

		// 从对方好友列表里删除
//		if (!GameServer.getInstance().isLocalServer(friend.getServerId())) {
//			FriendDelPush_30000024 build = FriendDelPush_30000024.newBuilder().setPlayerId(friend.getFriendId()).setFriendId(playerId)
//					.build();
//			GameClientManager.getInstance().sendToGameServer(friend.getServerId(), build);
//		} else {
//			FriendHelper.deleteFriend(friendId, playerId);
//		}
		if (PlayerManager.getInstance().isOnline(friendId)) {
			if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
				String serverId = PlayerManager.getInstance().getServerId(friendId);
				FriendDelPush_30000024 build = FriendDelPush_30000024.newBuilder().setPlayerId(friend.getFriendId()).setFriendId(playerId)
						.build();
				VxHolder.requestRemoteServer(serverId, build);
			}
		} else if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
			FriendHelper.deleteFriend(friendId, playerId);
		}

		client.sendProtocol(resp.build());
	}

	protected void gift(NetClient client, Object message) {

		FriendGiftRequest_30000012 request = (FriendGiftRequest_30000012) message;
		FriendGiftResponse_30000013 resp = FriendGiftResponse_30000013.getDefaultInstance();
		ProtocolStringList friendIdList = request.getFriendIdList();
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		FriendModule friendModule = player.getModule(FriendModule.class);

		if (friendIdList.isEmpty()) {
			client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		// 阶段一：解析、去重并筛选实际可赠送的好友，严禁无效/已赠/畸形载荷污染每日送礼次数
		List<Friend> eligibleFriends = new java.util.ArrayList<>(friendIdList.size());
		java.util.Set<Long> seenIds = new java.util.HashSet<>(friendIdList.size());
		for (String rawId : friendIdList) {
			long friendId = parsePositiveLong(rawId);
			if (friendId <= 0L) {
				client.sendProtocol(resp, ErrorMsgEnum.request_parameter_error.getId());
				return;
			}
			if (!seenIds.add(friendId)) {
				client.sendProtocol(resp, ErrorMsgEnum.repeat_request.getId());
				return;
			}
			Friend friend = friendModule.getFriend(friendId);
			if (!friendModule.isFriend(friend) || friend.getGift()) {
				continue;
			}
			eligibleFriends.add(friend);
		}
		if (friendModule.getSendGiftCount() + eligibleFriends.size() > GlobalConst.FriendValueGive) {
			client.sendProtocol(resp, ErrorMsgEnum.times_limit.getId());
			return;
		}

		// 阶段二：按实际赠送人数原子更新计数与落库
		friendModule.setSendGiftCount(friendModule.getSendGiftCount() + eligibleFriends.size());
		for (Friend friend : eligibleFriends) {
			long friendId = friend.getFriendId();
			if (PlayerManager.getInstance().isOnline(friendId)) {
				if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
					String serverId = PlayerManager.getInstance().getServerId(friendId);
					FriendGiftPush_30000028 build = FriendGiftPush_30000028.newBuilder().setRecvPlayerId(friendId).setSendPlayerId(playerId).build();
					VxHolder.requestRemoteServer(serverId, build);
				}
			} else if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
				// 统一经由带 ownerId 的 DAO.execute 派发：按接收方有序写通道落库，并确保沙盒旁路与双域持久化审计均生效
				DAO.execute(friendId, FriendMapper.class, "updateFriendGifted", friendId, playerId, true)
						.onFailure(err -> log.error("FriendHandler gift updateFriendGifted failed: senderId={}, recvFriendId={}",
								playerId, friendId, err));
			}

			friend.setGift(true);
			DAO.update(friend);
		}

		client.sendProtocol(FriendGiftResponse_30000013.getDefaultInstance());
	}

	protected void giftReceive(NetClient client, Object message) {
		FriendGiftReceiveRequest_30000014 request = (FriendGiftReceiveRequest_30000014) message;
		FriendGiftReceiveResponse_30000015.Builder resp = FriendGiftReceiveResponse_30000015.newBuilder();
		ProtocolStringList friendIdList = request.getFriendIdList();
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		FriendModule friendModule = player.getModule(FriendModule.class);
		if (friendIdList.isEmpty()) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		// 阶段一：解析、去重、校验好友身份（禁止黑名单领友情点）并核对每日领取次数上限
		List<Friend> eligibleFriends = new java.util.ArrayList<>(friendIdList.size());
		java.util.Set<Long> seenIds = new java.util.HashSet<>(friendIdList.size());
		for (String idString : friendIdList) {
			long id = parsePositiveLong(idString);
			if (id <= 0L) {
				client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
				return;
			}
			if (!seenIds.add(id)) {
				client.sendProtocol(resp.build(), ErrorMsgEnum.repeat_request.getId());
				return;
			}
			Friend friend = friendModule.getFriend(id);
			if (!friendModule.isFriend(friend) || friend.getReceive() || !friend.getGifted()) {
				continue;
			}
			eligibleFriends.add(friend);
		}
		if (friendModule.getGiftReceiveCount() + eligibleFriends.size() > GlobalConst.FriendValueReceive) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.times_limit.getId());
			return;
		}

		// 阶段二：按实际领取人数原子记账并发放友情点
		friendModule.setGiftReceiveCount(friendModule.getGiftReceiveCount() + eligibleFriends.size());
		int addCount = 0;
		for (Friend friend : eligibleFriends) {
			friend.setReceive(true);
			DAO.update(friend);
			addCount += GlobalConst.FriendValueEverytime;
		}
		if (addCount > 0) {
			List<RewardInfo> resources = PlayerHelper.addResources(player, Asset.FriendshipValue.ID, addCount, OpType.Friend);
			resp.addAllRewards(resources);
		}
		client.sendProtocol(resp.build());
	}

	protected void delete(NetClient client, Object message) {
		FriendDeleteRequest_30000009 request = (FriendDeleteRequest_30000009) message;
		long friendId = parsePositiveLong(request.getId());
		if (friendId <= 0L) {
			client.sendProtocol(FriendDeleteResponse_3000000a.getDefaultInstance(), ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		FriendModule friendModule = player.getModule(FriendModule.class);
		Friend friend = friendModule.getFriend(friendId);
		if (friend == null) {
			client.sendProtocol(FriendDeleteResponse_3000000a.getDefaultInstance(), ErrorMsgEnum.player_check_error.getId());
			return;
		}
		// 仅删除正常好友关系时通知对方解除双向关系；移除黑名单时不再操作对方记录
		if (friendModule.isFriend(friend)) {
			if (PlayerManager.getInstance().isOnline(friendId)) {
				if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
					String serverId = PlayerManager.getInstance().getServerId(friendId);
					FriendDelPush_30000024 build = FriendDelPush_30000024.newBuilder().setPlayerId(friend.getFriendId()).setFriendId(playerId).build();
					VxHolder.requestRemoteServer(serverId, build);
				}
			} else if (!isSandboxFriendRpcBlocked(playerId, friendId)) {
				FriendHelper.deleteFriend(friendId, playerId);
			}
		}
		FriendHelper.deleteFriend(playerId, friendId);

		client.sendProtocol(FriendDeleteResponse_3000000a.getDefaultInstance());
	}

	private static long parsePositiveLong(String raw) {
		if (raw == null || raw.isEmpty()) {
			return -1L;
		}
		try {
			long val = Long.parseLong(raw);
			return val > 0L ? val : -1L;
		} catch (NumberFormatException e) {
			return -1L;
		}
	}
	protected void remoteDelete(NetClient client, Object message) {
		FriendDelPush_30000024 request = (FriendDelPush_30000024) message;
		long playerId = request.getPlayerId();
		long friendId = request.getFriendId();
		if (isCrossServerSandboxParticipant(playerId, friendId)) {
			log.warn("拦截涉沙盒玩家的跨服删除好友推送 playerId={} friendId={}", playerId, friendId);
			return;
		}

		Player target = findPlayer(playerId);
		if (target != null) {
			submitPlayerMutation(target, () -> FriendHelper.deleteFriend(playerId, friendId))
					.onFailure(failure -> log.warn("跨服删除好友写入失败 playerId={}, friendId={}", playerId, friendId, failure));
		} else {
			FriendHelper.deleteFriend(playerId, friendId);
		}
	}

	protected void remoteGift(NetClient client, Object message) {
		FriendGiftPush_30000028 request = (FriendGiftPush_30000028) message;
		long sendPlayerId = request.getSendPlayerId();
		long recvPlayerId = request.getRecvPlayerId();
		if (isCrossServerSandboxParticipant(recvPlayerId, sendPlayerId)) {
			log.warn("拦截涉沙盒玩家的跨服好友赠礼推送 recvPlayerId={} sendPlayerId={}", recvPlayerId, sendPlayerId);
			return;
		}

		Runnable applyOffline = () -> DAO.execute(recvPlayerId, FriendMapper.class, "updateFriendGifted", recvPlayerId, sendPlayerId, true)
				.onFailure(err -> log.error("跨服好友赠礼离线回退更新失败 recvPlayerId={}, sendPlayerId={}",
						recvPlayerId, sendPlayerId, err));

		Player target = findPlayer(recvPlayerId);
		if (target != null) {
			submitPlayerMutation(target, () -> {
				Player current = PlayerManager.getInstance().getPlayer(recvPlayerId);
				if (current == null || current != target || current.isIslogouting()) {
					applyOffline.run();
					return;
				}
				FriendModule friendModule = current.getModule(FriendModule.class);
				Friend friend = friendModule.getFriend(sendPlayerId);
				if (friend != null) {
					friend.setGifted(true);
					DAO.update(friend);
				}
			}).onFailure(failure -> {
				log.warn("跨服好友赠礼入箱失败，回退按接收方有序写通道落库 recvPlayerId={}, sendPlayerId={}",
						recvPlayerId, sendPlayerId, failure);
				applyOffline.run();
			});
		} else {
			applyOffline.run();
		}
	}

	private static boolean isSandboxFriendRpcBlocked(long playerId, long targetPlayerId) {
		return cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
				|| isCrossServerSandboxParticipant(playerId, targetPlayerId);
	}

	private static boolean isCrossServerSandboxParticipant(long playerId, long otherPlayerId) {
		return cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(otherPlayerId);
	}

}
