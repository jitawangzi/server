package cn.game.games.net.game.module.friend;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.core.base.ServerContext;
import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.entity.Friend;
import cn.game.games.cache.entity.FriendApplication;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.data.mapper.FriendApplicationMapper;
import cn.game.games.net.data.mapper.FriendMapper;
import cn.game.games.net.game.GameServer;
import cn.game.games.net.game.helper.FriendHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.protobuf.FriendMsg.FriendAddPush_30000023;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;

public class FriendModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.PLAYER_CREATE, EventTypeEnum.NewDay };

	/** 好友数据 */
	@JsonIgnore
	private Map<Long, Friend> friends;

	/** 收到的好友申请数据 key:申请人 */
	@JsonIgnore
	private Map<Long, FriendApplication> applications;
	
	/** 我申请的玩家id，推荐好友时不能包含我申请过的玩家id */
	@JsonIgnore
	private Set<Long> myApplications;

	/** 上次推荐好友换一批时间 */
	private long lastRefreshTime;

	/** 每天给好友送礼次数 */
	private int sendGiftCount;
	/** 每天申请好友次数 */
	private int applicationCount;
	/** 每天领取送礼的次数 */
	private int giftReceiveCount;
	/** 每天推荐好友的刷新次数次数 */
	private int refreshCount;
	private List<Long> lastRefreshPlayers;

	@Override
	public void init() {
		if (friends != null) {
			return;
		}
		friends = new HashMap<Long, Friend>();
		applications = new HashMap<>();
		myApplications = new HashSet<>();
		lastRefreshPlayers = new ArrayList<Long>();
	}

	public boolean addFriend(long id, String serverId, byte relation) {
		if (id <= 0L || id == playerId) {
			return false;
		}
		if (relation != Friend.FRIEND && relation != Friend.ATTENTION && relation != Friend.BLACK) {
			return false;
		}
		Friend existing = this.friends.get(id);
		if (existing != null) {
			if (existing.getRelation() == relation) {
				return false;
			}
			if ((relation == Friend.FRIEND || relation == Friend.ATTENTION) && !isFriend(existing) && isFriendMax()) {
				return false;
			}
			existing.setRelation(relation);
			if (relation == Friend.BLACK) {
				existing.setGift(false);
				existing.setGifted(false);
				existing.setReceive(false);
			}
			DAO.update(existing);
			return true;
		}
		if ((relation == Friend.FRIEND || relation == Friend.ATTENTION) && isFriendMax()) {
			return false;
		}

		Friend friend = Friend.valueOf(playerId, id, serverId, relation);
		this.friends.put(id, friend);

		DAO.insert(friend);
		return true;
	}

	/** 
	 * 获取好友（含普通好友与特别关注，口径与 isFriend/isFriendMax 一致）
	 * @return
	 */
	public List<Friend> getAllFriends() {
		return this.friends.values().stream().filter(this::isFriend).collect(Collectors.toList());
	}

	/** 
	 * 获取黑名单列表
	 * @return
	 */
	public List<Friend> getAllBlack() {
		return this.friends.values().stream().filter(f -> f.getRelation() == Friend.BLACK).collect(Collectors.toList());
	}

	public Map<Long, FriendApplication> getAllApplications() {

		return this.applications;
	}

	public boolean addApplication(FriendApplication friendApplication) {

		this.applications.put(friendApplication.getApplyPlayerId(), friendApplication);
		return true;
	}

	/** 
	 * 
	 * @param id  申请人
	 * @param result
	 * @return
	 */
	public boolean applicationDeal(long id, boolean result) {
		FriendApplication existingApp = this.applications.get(id);
		if (existingApp == null) {
			return false;
		}
		// 同意申请但好友已满时，保留申请记录不吞没，待腾出好友位后可重新同意
		if (result && !isFriend(id) && isFriendMax()) {
			return false;
		}
		FriendApplication delApplication = this.applications.remove(id);
		DAO.delete(delApplication);
		if (result) {
			if (isFriend(id)) {
				return false;
			}
			boolean sandboxBlocked = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
					|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
					|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(id);
			if (!sandboxBlocked && PlayerManager.getInstance().isOnline(id)) {
				String serverId = PlayerManager.getInstance().getServerId(id);
				FriendAddPush_30000023 build = FriendAddPush_30000023
						.newBuilder()
						.setPlayerId(id)
						.setFriendId(playerId)
						.setFriendServer(ServerContext.getInstance().getServerId())
						.build();
				VxHolder.requestRemoteServer(serverId, build);
			}
			/*			if (!GameServer.getInstance().isLocalServer(delApplication.getApplyPlayerServer())) {
			//				FriendAddPush_30000023 build = FriendAddPush_30000023.newBuilder().setPlayerId(id).setFriendId(playerId)
			//						.setFriendServer(ServerContext.getInstance().getServerId()).build();
			//				GameClientManager.getInstance().sendToGameServer(delApplication.getApplyPlayerServer(), build);
							boolean addFriend = GameServer.getInstance().getCrossGameServerInterface().addFriend(id, playerId,
									ServerContext.getInstance().getServerId());
							if (!addFriend) {
								return false;
							}
			
						} else {
			
							FriendHelper.removeMyApplication(id, playerId);
							FriendHelper.removeApplication(id, playerId);
			
							FriendHelper.addFriend(id, playerId, ServerContext.getInstance().getServerId(), Friend.FRIEND);
						}*/
			
			FriendHelper.removeMyApplication(playerId, id);
			FriendHelper.removeApplication(playerId, id);

			return addFriend(id, delApplication.getApplyPlayerServer(), Friend.FRIEND);
		}
		return false;
	}

	public boolean isFriend(long playerId) {

		Friend friend = this.friends.get(playerId);
		return isFriend(friend);
	}
	public boolean isFriend(Friend friend) {

		return friend != null && (friend.getRelation() == Friend.FRIEND || friend.getRelation() == Friend.ATTENTION);
	}
	
	public boolean isApplicationLimit() {
		return this.applications.size() >= 50;
	}

	public boolean isFriendMax() {
		int friendSize = 0;

		for (Friend f : this.friends.values()) {
			if (isFriend(f)) {
				friendSize++;
			}
		}
		return friendSize >= GlobalConst.FriendMax;
	}

	public boolean hasRelation(long playerId) {
		Friend friend = this.friends.get(playerId);
		return friend != null;
	}

	public boolean isBlack(long playerId) {

		Friend friend = this.friends.get(playerId);
		return friend != null && friend.getRelation() == Friend.BLACK;
	}

	public void delete(long friendId) {
		Friend friend = this.friends.remove(friendId);
		if (friend != null) {
			DAO.delete(friend);
		}
	}

	public Friend getFriend(long id) {
		return this.friends.get(id);
	}

	public void refreshDay() {

		for (Friend friend : this.friends.values()) {
			if (friend.getRelation() == Friend.FRIEND) {
				if (friend.getGifted() && friend.getReceive()) {
					friend.setGifted(false);
					friend.setReceive(false);
					DAO.update(friend);
				}
			}
		}

	}
	public long getLastRefreshTime() {
		return lastRefreshTime;
	}
	public void setLastRefreshTime(long lastRefreshTime) {
		this.lastRefreshTime = lastRefreshTime;
	}

	public List<Long> getLastRefreshPlayers() {
		return lastRefreshPlayers;
	}

	public void setLastRefreshPlayers(List<Long> lastRefreshPlayers) {
		this.lastRefreshPlayers = lastRefreshPlayers;
	}

	public boolean addMyApplication(long targetPlayerId) {
		if (targetPlayerId <= 0L || targetPlayerId == this.playerId) {
			return false;
		}
		return this.myApplications.add(targetPlayerId);
	}

	public Set<Long> getMyApplications() {
		return myApplications;
	}

	public Set<Long> excludeIds() {
		Set<Long> ret = new HashSet<Long>();
		ret.addAll(this.friends.keySet());
		ret.addAll(myApplications);
		for (Long playerId : lastRefreshPlayers) {
			ret.add(playerId);
		}
		ret.add(playerId);
		return ret;
	}

	public boolean removeMyApplications(long playerId) {
		return this.myApplications.remove(playerId);
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {

		case PLAYER_CREATE: {
			break;
		}
		case NewDay: {
			newDay();
			break;
		}
		}
	}

	private void newDay() {
		this.sendGiftCount = 0;
		this.applicationCount = 0;
		this.giftReceiveCount = 0;
		this.refreshCount = 0;

		for (Friend friend : friends.values()) {
			friend.setGift(false);
			friend.setGifted(false);
			friend.setReceive(false);
			DAO.update(friend);
		}
	}

	@Override
	public Class<?>[] defaultDbMapperClass() {
		return new Class[] { FriendMapper.class, FriendApplicationMapper.class };
	}

	@Override
	protected void initFromDb(ListIterator<?> iterator) {

		List<Friend> friends = (List<Friend>) iterator.next();
		List<FriendApplication> applications = (List<FriendApplication>) iterator.next();

		if (friends != null) {
			for (Friend friend : friends) {
				if (friend != null && friend.getFriendId() > 0L) {
					this.friends.put(friend.getFriendId(), friend);
				}
			}
		}

		if (applications != null) {
			for (FriendApplication friendApplication : applications) {
			if (friendApplication.getApplyPlayerId() == playerId) {
				this.myApplications.add(friendApplication.getPlayerId());
			} else {
				this.applications.put(friendApplication.getApplyPlayerId(), friendApplication);
			}
			}
		}
		// 把我黑名单里边的申请删除掉,可能是离线申请的
		for (Friend friend : this.friends.values()) {

			if (friend.getRelation() == Friend.BLACK) {
				FriendHelper.removeApplication(playerId, friend.getFriendId());
			} else if (friend.getRelation() == Friend.FRIEND) {
				FriendHelper.removeMyApplication(playerId, friend.getFriendId());
				FriendHelper.removeApplication(playerId, friend.getFriendId());
			}
		}
//		if (applications!=null)
//		{
//			for (FriendApplication friendApplication : applications)
//			{

//				if((System.currentTimeMillis()-friendApplication.getApplyTime())>24*60*60*1000*3){
//					DAO.execute(FriendApplicationMapper.class, MapperConstant.deleteByPrimaryKey, friendApplication) ; 
//					continue ; 
//				}
//				this.applications.add(friendApplication.getApplyPlayerId()) ; 
//			}

//		}
		return;
	}
	@Override
	public void buildPlayerAllInfo(Builder builder) {
		// TODO Auto-generated method stub

	}

	public int getSendGiftCount() {
		return sendGiftCount;
	}

	public void setSendGiftCount(int sendGiftCount) {
		this.sendGiftCount = sendGiftCount;
	}

	public int getApplicationCount() {
		return applicationCount;
	}

	public void setApplicationCount(int applicationCount) {
		this.applicationCount = applicationCount;
	}

	public int getGiftReceiveCount() {
		return giftReceiveCount;
	}

	public void setGiftReceiveCount(int giftReceiveCount) {
		this.giftReceiveCount = giftReceiveCount;
	}

	public int getRefreshCount() {
		return refreshCount;
	}

	public void setRefreshCount(int refreshCount) {
		this.refreshCount = refreshCount;
	}

	@Override
	public boolean alwaysStoreDataInStandaloneTable() {
		return true;
	}

	@Override
	public Object inspectState() {
		Map<String, Object> snapshot = new LinkedHashMap<>();
		snapshot.put("lastRefreshTime", lastRefreshTime);
		snapshot.put("sendGiftCount", sendGiftCount);
		snapshot.put("applicationCount", applicationCount);
		snapshot.put("giftReceiveCount", giftReceiveCount);
		snapshot.put("refreshCount", refreshCount);
		snapshot.put("friendCount", friends != null ? friends.size() : 0);
		snapshot.put("applicationCountInCache", applications != null ? applications.size() : 0);
		snapshot.put("myApplicationCount", myApplications != null ? myApplications.size() : 0);
		snapshot.put("lastRefreshPlayersCount", lastRefreshPlayers != null ? lastRefreshPlayers.size() : 0);

		snapshotBoundedList(friends != null ? friends.values() : null, friend -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("friendId", friend.getFriendId());
			item.put("relation", friend.getRelation());
			item.put("gift", friend.getGift());
			item.put("gifted", friend.getGifted());
			item.put("receive", friend.getReceive());
			item.put("intimate", friend.getIntimate());
			return item;
		}, snapshot, "friends", "friendsTruncated");

		snapshotBoundedList(applications != null ? applications.values() : null, app -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("applyPlayerId", app.getApplyPlayerId());
			item.put("applyPlayerServer", app.getApplyPlayerServer());
			item.put("applyTime", app.getApplyTime());
			return item;
		}, snapshot, "applications", "applicationsTruncated");

		snapshotBoundedList(myApplications, v -> v, snapshot, "myApplications", "myApplicationsTruncated");
		return snapshot;
	}

	/**
	 * 只读内生不变量校验：校验好友/黑名单/申请表容器、每日计数上下界、好友上限与赠礼状态一致性。
	 */
	@Override
	public void checkModuleInvariants() {
		if (friends == null || applications == null || myApplications == null || lastRefreshPlayers == null) {
			throw new IllegalStateException("FriendModule containers must not be null");
		}
		if (lastRefreshTime < 0) {
			throw new IllegalStateException("FriendModule.lastRefreshTime must be >= 0, actual=" + lastRefreshTime);
		}
		if (sendGiftCount < 0 || (GlobalConst.FriendValueGive > 0 && sendGiftCount > GlobalConst.FriendValueGive)) {
			throw new IllegalStateException("FriendModule.sendGiftCount out of bounds: " + sendGiftCount
					+ ", max=" + GlobalConst.FriendValueGive);
		}
		if (applicationCount < 0 || (GlobalConst.FriendApplicationMax > 0 && applicationCount > GlobalConst.FriendApplicationMax)) {
			throw new IllegalStateException("FriendModule.applicationCount out of bounds: " + applicationCount
					+ ", max=" + GlobalConst.FriendApplicationMax);
		}
		if (giftReceiveCount < 0 || (GlobalConst.FriendValueReceive > 0 && giftReceiveCount > GlobalConst.FriendValueReceive)) {
			throw new IllegalStateException("FriendModule.giftReceiveCount out of bounds: " + giftReceiveCount
					+ ", max=" + GlobalConst.FriendValueReceive);
		}
		if (refreshCount < 0 || (GlobalConst.FriendFresh > 0 && refreshCount > GlobalConst.FriendFresh)) {
			throw new IllegalStateException("FriendModule.refreshCount out of bounds: " + refreshCount
					+ ", max=" + GlobalConst.FriendFresh);
		}
		int friendCount = 0;
		for (Map.Entry<Long, Friend> entry : friends.entrySet()) {
			Long key = entry.getKey();
			Friend f = entry.getValue();
			if (key == null || key <= 0L || f == null) {
				throw new IllegalStateException("FriendModule.friends contains invalid entry key=" + key);
			}
			if (f.getFriendId() != key || f.getPlayerId() != playerId || f.getFriendId() == playerId) {
				throw new IllegalStateException("FriendModule.friends owner/key mismatch key=" + key
						+ ", friendId=" + f.getFriendId() + ", owner=" + f.getPlayerId() + ", self=" + playerId);
			}
			byte rel = f.getRelation();
			if (rel != Friend.FRIEND && rel != Friend.ATTENTION && rel != Friend.BLACK) {
				throw new IllegalStateException("FriendModule.friends illegal relation=" + rel + " for friendId=" + key);
			}
			if (f.getReceive() && !f.getGifted()) {
				throw new IllegalStateException("FriendModule.friends received gift without gifted=true, friendId=" + key);
			}
			if (f.getIntimate() < 0) {
				throw new IllegalStateException("FriendModule.friends negative intimate=" + f.getIntimate());
			}
			if (isFriend(f)) {
				friendCount++;
			}
		}
		if (GlobalConst.FriendMax > 0 && friendCount > GlobalConst.FriendMax) {
			throw new IllegalStateException("FriendModule friendCount exceeds FriendMax: " + friendCount
					+ ", max=" + GlobalConst.FriendMax);
		}
		for (Map.Entry<Long, FriendApplication> entry : applications.entrySet()) {
			Long applyPid = entry.getKey();
			FriendApplication app = entry.getValue();
			if (applyPid == null || applyPid <= 0L || app == null
					|| app.getApplyPlayerId() != applyPid || app.getPlayerId() != playerId || applyPid == playerId) {
				throw new IllegalStateException("FriendModule.applications invalid entry applyPid=" + applyPid);
			}
		}
		for (Long targetId : myApplications) {
			if (targetId == null || targetId <= 0L || targetId == playerId) {
				throw new IllegalStateException("FriendModule.myApplications invalid targetId=" + targetId);
			}
		}
	}
}
