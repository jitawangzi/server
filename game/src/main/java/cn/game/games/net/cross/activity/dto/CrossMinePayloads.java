package cn.game.games.net.cross.activity.dto;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 跨服矿脉争夺跨服邮箱动作请求与响应 JSON DTO 集合。
 * <p>
 * 所有载荷类显式声明为 {@code non-final} 并保留无参构造，兼容 Jackson 序列化与跨进程透传。
 * </p>
 *
 * @author shuyongqiang
 */
public final class CrossMinePayloads {

	/**
	 * 私有构造，禁止实例化工具容器
	 */
	private CrossMinePayloads() {
	}

	/**
	 * 矿脉节点实时动态状态载荷（静态属性由客户端按 mineId 查 ActivityCrossMine 表）
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class MineNodePayload {
		/** 矿脉节点 ID */
		private int mineId;
		/** 当前占领者玩家 ID（0 表示无主） */
		private long ownerPlayerId;
		/** 当前占领者昵称 */
		private String ownerName = "";
		/** 当前占领者逻辑区服 ID */
		private String ownerServerId = "";
		/** 当前占领者战力快照（无主时为 0） */
		private long ownerPower;
		/** 占领开始时间戳（毫秒） */
		private long occupyTime;
		/** 上次结算时间戳（毫秒） */
		private long lastSettleTime;
		/** 保护期截止时间戳（毫秒，无主或已过期为 0） */
		private long protectEndTime;
		/** 当前尚未收获的已累积产出数量（仅展示参考） */
		private long pendingOutput;

		/** 无参构造 */
		public MineNodePayload() {
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public long getOwnerPlayerId() {
			return ownerPlayerId;
		}

		public void setOwnerPlayerId(long ownerPlayerId) {
			this.ownerPlayerId = ownerPlayerId;
		}

		public String getOwnerName() {
			return ownerName;
		}

		public void setOwnerName(String ownerName) {
			this.ownerName = ownerName != null ? ownerName : "";
		}

		public String getOwnerServerId() {
			return ownerServerId;
		}

		public void setOwnerServerId(String ownerServerId) {
			this.ownerServerId = ownerServerId != null ? ownerServerId : "";
		}

		public long getOwnerPower() {
			return ownerPower;
		}

		public void setOwnerPower(long ownerPower) {
			this.ownerPower = ownerPower;
		}

		public long getOccupyTime() {
			return occupyTime;
		}

		public void setOccupyTime(long occupyTime) {
			this.occupyTime = occupyTime;
		}

		public long getLastSettleTime() {
			return lastSettleTime;
		}

		public void setLastSettleTime(long lastSettleTime) {
			this.lastSettleTime = lastSettleTime;
		}

		public long getProtectEndTime() {
			return protectEndTime;
		}

		public void setProtectEndTime(long protectEndTime) {
			this.protectEndTime = protectEndTime;
		}

		public long getPendingOutput() {
			return pendingOutput;
		}

		public void setPendingOutput(long pendingOutput) {
			this.pendingOutput = pendingOutput;
		}
	}

	/**
	 * 矿脉战报条目载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class BattleLogPayload {
		/** 战斗时间戳（毫秒） */
		private long time;
		/** 矿脉节点 ID */
		private int mineId;
		/** 攻方玩家 ID */
		private long attackerId;
		/** 攻方昵称 */
		private String attackerName = "";
		/** 守方玩家 ID（0 表示 NPC 守军） */
		private long defenderId;
		/** 守方昵称 */
		private String defenderName = "";
		/** 攻方是否抢占成功 */
		private boolean success;
		/** 攻方本次掠夺数量 */
		private long plunderAmount;

		/** 无参构造 */
		public BattleLogPayload() {
		}

		public long getTime() {
			return time;
		}

		public void setTime(long time) {
			this.time = time;
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public long getAttackerId() {
			return attackerId;
		}

		public void setAttackerId(long attackerId) {
			this.attackerId = attackerId;
		}

		public String getAttackerName() {
			return attackerName;
		}

		public void setAttackerName(String attackerName) {
			this.attackerName = attackerName != null ? attackerName : "";
		}

		public long getDefenderId() {
			return defenderId;
		}

		public void setDefenderId(long defenderId) {
			this.defenderId = defenderId;
		}

		public String getDefenderName() {
			return defenderName;
		}

		public void setDefenderName(String defenderName) {
			this.defenderName = defenderName != null ? defenderName : "";
		}

		public boolean isSuccess() {
			return success;
		}

		public void setSuccess(boolean success) {
			this.success = success;
		}

		public long getPlunderAmount() {
			return plunderAmount;
		}

		public void setPlunderAmount(long plunderAmount) {
			this.plunderAmount = plunderAmount;
		}
	}

	/**
	 * 矿脉采集积分排行条目载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class RankEntryPayload {
		/** 排名（1-based，未上榜为 0） */
		private int rank;
		/** 玩家 ID */
		private long playerId;
		/** 玩家昵称 */
		private String playerName = "";
		/** 所属逻辑区服 ID */
		private String serverId = "";
		/** 本期累计采集积分 */
		private long score;

		/** 无参构造 */
		public RankEntryPayload() {
		}

		public int getRank() {
			return rank;
		}

		public void setRank(int rank) {
			this.rank = rank;
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}

		public String getPlayerName() {
			return playerName;
		}

		public void setPlayerName(String playerName) {
			this.playerName = playerName != null ? playerName : "";
		}

		public String getServerId() {
			return serverId;
		}

		public void setServerId(String serverId) {
			this.serverId = serverId != null ? serverId : "";
		}

		public long getScore() {
			return score;
		}

		public void setScore(long score) {
			this.score = score;
		}
	}

	/**
	 * 查询矿脉争夺详情请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryDetailRequest {
		/** 玩家 ID */
		private long playerId;

		/** 无参构造 */
		public QueryDetailRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}
	}

	/**
	 * 查询矿脉争夺详情响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryDetailResponse {
		/** 活动状态 */
		private int state;
		/** 本人当前占领矿脉 ID（0 表示未占领） */
		private int myMineId;
		/** 本人本期累计采集积分 */
		private long myTotalScore;
		/** 本人当前战区排名（0 表示未上榜） */
		private int myRank;
		/** 争夺期结束时间戳（毫秒） */
		private long endTime;
		/** 活动彻底销毁时间戳（毫秒） */
		private long destroyTime;
		/** 战区全量矿脉动态状态列表 */
		private List<MineNodePayload> nodes = new ArrayList<>();

		/** 无参构造 */
		public QueryDetailResponse() {
		}

		public int getState() {
			return state;
		}

		public void setState(int state) {
			this.state = state;
		}

		public int getMyMineId() {
			return myMineId;
		}

		public void setMyMineId(int myMineId) {
			this.myMineId = myMineId;
		}

		public long getMyTotalScore() {
			return myTotalScore;
		}

		public void setMyTotalScore(long myTotalScore) {
			this.myTotalScore = myTotalScore;
		}

		public int getMyRank() {
			return myRank;
		}

		public void setMyRank(int myRank) {
			this.myRank = myRank;
		}

		public long getEndTime() {
			return endTime;
		}

		public void setEndTime(long endTime) {
			this.endTime = endTime;
		}

		public long getDestroyTime() {
			return destroyTime;
		}

		public void setDestroyTime(long destroyTime) {
			this.destroyTime = destroyTime;
		}

		public List<MineNodePayload> getNodes() {
			return nodes;
		}

		public void setNodes(List<MineNodePayload> nodes) {
			this.nodes = nodes != null ? nodes : new ArrayList<>();
		}
	}

	/**
	 * 发起挑战/抢占矿脉请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ChallengeRequest {
		/** 玩家 ID */
		private long playerId;
		/** 玩家昵称 */
		private String playerName = "";
		/** 玩家逻辑区服 ID */
		private String serverId = "";
		/** 目标矿脉 ID */
		private int mineId;
		/** 攻方实时战力快照 */
		private long attackerPower;

		/** 无参构造 */
		public ChallengeRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}

		public String getPlayerName() {
			return playerName;
		}

		public void setPlayerName(String playerName) {
			this.playerName = playerName != null ? playerName : "";
		}

		public String getServerId() {
			return serverId;
		}

		public void setServerId(String serverId) {
			this.serverId = serverId != null ? serverId : "";
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public long getAttackerPower() {
			return attackerPower;
		}

		public void setAttackerPower(long attackerPower) {
			this.attackerPower = attackerPower;
		}
	}

	/**
	 * 发起挑战/抢占矿脉响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ChallengeResponse {
		/** 目标矿脉 ID */
		private int mineId;
		/** 是否抢占成功 */
		private boolean success;
		/** 本人最新累计采集积分 */
		private long myTotalScore;
		/** 挑战后本人当前占领矿脉 ID */
		private int myMineId;
		/** 本次抢占成功掠夺到的产出数量 */
		private long plunderAmount;
		/** 矿脉产出资源 ID */
		private int outputItemId;
		/** 挑战后目标矿脉最新状态 */
		private MineNodePayload node;

		/** 无参构造 */
		public ChallengeResponse() {
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public boolean isSuccess() {
			return success;
		}

		public void setSuccess(boolean success) {
			this.success = success;
		}

		public long getMyTotalScore() {
			return myTotalScore;
		}

		public void setMyTotalScore(long myTotalScore) {
			this.myTotalScore = myTotalScore;
		}

		public int getMyMineId() {
			return myMineId;
		}

		public void setMyMineId(int myMineId) {
			this.myMineId = myMineId;
		}

		public long getPlunderAmount() {
			return plunderAmount;
		}

		public void setPlunderAmount(long plunderAmount) {
			this.plunderAmount = plunderAmount;
		}

		public int getOutputItemId() {
			return outputItemId;
		}

		public void setOutputItemId(int outputItemId) {
			this.outputItemId = outputItemId;
		}

		public MineNodePayload getNode() {
			return node;
		}

		public void setNode(MineNodePayload node) {
			this.node = node;
		}
	}

	/**
	 * 主动收获或撤离矿脉请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ClaimRequest {
		/** 玩家 ID */
		private long playerId;
		/** 执行动作类型（1=收获当前产出, 2=结算并主动撤离） */
		private int actionType;

		/** 无参构造 */
		public ClaimRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}

		public int getActionType() {
			return actionType;
		}

		public void setActionType(int actionType) {
			this.actionType = actionType;
		}
	}

	/**
	 * 主动收获或撤离矿脉响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ClaimResponse {
		/** 执行动作类型 */
		private int actionType;
		/** 操作后本人当前占领矿脉 ID（撤离或期满释放后为 0） */
		private int currentMineId;
		/** 本人最新累计采集积分 */
		private long myTotalScore;
		/** 本次结算待 Game 侧发奖的产出数量 */
		private long rewardAmount;
		/** 矿脉产出资源 ID */
		private int outputItemId;

		/** 无参构造 */
		public ClaimResponse() {
		}

		public int getActionType() {
			return actionType;
		}

		public void setActionType(int actionType) {
			this.actionType = actionType;
		}

		public int getCurrentMineId() {
			return currentMineId;
		}

		public void setCurrentMineId(int currentMineId) {
			this.currentMineId = currentMineId;
		}

		public long getMyTotalScore() {
			return myTotalScore;
		}

		public void setMyTotalScore(long myTotalScore) {
			this.myTotalScore = myTotalScore;
		}

		public long getRewardAmount() {
			return rewardAmount;
		}

		public void setRewardAmount(long rewardAmount) {
			this.rewardAmount = rewardAmount;
		}

		public int getOutputItemId() {
			return outputItemId;
		}

		public void setOutputItemId(int outputItemId) {
			this.outputItemId = outputItemId;
		}
	}

	/**
	 * 购买挑战次数前向 Cross 确认处于 START 期的请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ConfirmBuyCountRequest {
		/** 玩家 ID */
		private long playerId;

		/** 无参构造 */
		public ConfirmBuyCountRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}
	}

	/**
	 * 购买挑战次数确认响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ConfirmBuyCountResponse {
		/** 当前活动状态 */
		private int state;
		/** 本人当前占领矿脉 ID */
		private int myMineId;
		/** 本人当前累计采集积分 */
		private long myTotalScore;

		/** 无参构造 */
		public ConfirmBuyCountResponse() {
		}

		public int getState() {
			return state;
		}

		public void setState(int state) {
			this.state = state;
		}

		public int getMyMineId() {
			return myMineId;
		}

		public void setMyMineId(int myMineId) {
			this.myMineId = myMineId;
		}

		public long getMyTotalScore() {
			return myTotalScore;
		}

		public void setMyTotalScore(long myTotalScore) {
			this.myTotalScore = myTotalScore;
		}
	}

	/**
	 * 查询战区最近战报请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryBattleLogRequest {
		/** 玩家 ID */
		private long playerId;

		/** 无参构造 */
		public QueryBattleLogRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}
	}

	/**
	 * 查询战区最近战报响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryBattleLogResponse {
		/** 最近战报列表（按时间倒序） */
		private List<BattleLogPayload> logs = new ArrayList<>();

		/** 无参构造 */
		public QueryBattleLogResponse() {
		}

		public List<BattleLogPayload> getLogs() {
			return logs;
		}

		public void setLogs(List<BattleLogPayload> logs) {
			this.logs = logs != null ? logs : new ArrayList<>();
		}
	}

	/**
	 * 分页查询战区采集积分榜请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryRankRequest {
		/** 玩家 ID */
		private long playerId;
		/** 页码（1-based） */
		private int page;
		/** 每页条数（1~100） */
		private int pageSize;

		/** 无参构造 */
		public QueryRankRequest() {
		}

		public long getPlayerId() {
			return playerId;
		}

		public void setPlayerId(long playerId) {
			this.playerId = playerId;
		}

		public int getPage() {
			return page;
		}

		public void setPage(int page) {
			this.page = page;
		}

		public int getPageSize() {
			return pageSize;
		}

		public void setPageSize(int pageSize) {
			this.pageSize = pageSize;
		}
	}

	/**
	 * 分页查询战区采集积分榜响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class QueryRankResponse {
		/** 上榜总人数 */
		private int totalCount;
		/** 当前页码 */
		private int page;
		/** 每页条数 */
		private int pageSize;
		/** 分页条目列表 */
		private List<RankEntryPayload> entries = new ArrayList<>();
		/** 本人排行条目 */
		private RankEntryPayload myEntry;

		/** 无参构造 */
		public QueryRankResponse() {
		}

		public int getTotalCount() {
			return totalCount;
		}

		public void setTotalCount(int totalCount) {
			this.totalCount = totalCount;
		}

		public int getPage() {
			return page;
		}

		public void setPage(int page) {
			this.page = page;
		}

		public int getPageSize() {
			return pageSize;
		}

		public void setPageSize(int pageSize) {
			this.pageSize = pageSize;
		}

		public List<RankEntryPayload> getEntries() {
			return entries;
		}

		public void setEntries(List<RankEntryPayload> entries) {
			this.entries = entries != null ? entries : new ArrayList<>();
		}

		public RankEntryPayload getMyEntry() {
			return myEntry;
		}

		public void setMyEntry(RankEntryPayload myEntry) {
			this.myEntry = myEntry;
		}
	}

	/**
	 * 非生产环境受控验收重置请求载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class AcceptanceResetRequest {
		/** 重置模式（reset_sandbox_mine / clear_player / expire_protect / advance_node_time / set_score_for_test） */
		private String mode;
		/** 目标玩家 ID */
		private long targetPlayerId;
		/** 目标矿脉 ID */
		private int mineId;
		/** 向前推进的时间毫秒数（advance_node_time 使用） */
		private long advanceMillis;
		/** 设定积分值（set_score_for_test 使用） */
		private long score;

		/** 无参构造 */
		public AcceptanceResetRequest() {
		}

		public String getMode() {
			return mode;
		}

		public void setMode(String mode) {
			this.mode = mode;
		}

		public long getTargetPlayerId() {
			return targetPlayerId;
		}

		public void setTargetPlayerId(long targetPlayerId) {
			this.targetPlayerId = targetPlayerId;
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public long getAdvanceMillis() {
			return advanceMillis;
		}

		public void setAdvanceMillis(long advanceMillis) {
			this.advanceMillis = advanceMillis;
		}

		public long getScore() {
			return score;
		}

		public void setScore(long score) {
			this.score = score;
		}
	}

	/**
	 * 非生产环境受控验收重置响应载荷
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class AcceptanceResetResponse {
		/** 执行的重置模式 */
		private String mode;
		/** 重置后活动状态 */
		private int state;
		/** 当前矿脉节点总数 */
		private int nodeCount;
		/** 当前参与玩家数量 */
		private int participantCount;
		/** 当前战报条数 */
		private int battleLogCount;

		/** 无参构造 */
		public AcceptanceResetResponse() {
		}

		public String getMode() {
			return mode;
		}

		public void setMode(String mode) {
			this.mode = mode;
		}

		public int getState() {
			return state;
		}

		public void setState(int state) {
			this.state = state;
		}

		public int getNodeCount() {
			return nodeCount;
		}

		public void setNodeCount(int nodeCount) {
			this.nodeCount = nodeCount;
		}

		public int getParticipantCount() {
			return participantCount;
		}

		public void setParticipantCount(int participantCount) {
			this.participantCount = participantCount;
		}

		public int getBattleLogCount() {
			return battleLogCount;
		}

		public void setBattleLogCount(int battleLogCount) {
			this.battleLogCount = battleLogCount;
		}
	}
}
