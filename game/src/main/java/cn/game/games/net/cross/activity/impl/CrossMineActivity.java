package cn.game.games.net.cross.activity.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import cn.game.core.base.ServerContext;
import cn.game.games.net.common.module.activity.DefaultActivityScopeResolver;
import cn.game.games.net.cross.activity.CrossActivityBase;
import cn.game.games.net.cross.activity.dto.CrossActivityActionResult;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.AcceptanceResetRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.AcceptanceResetResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.BattleLogPayload;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ClaimRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ClaimResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ConfirmBuyCountRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ConfirmBuyCountResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.MineNodePayload;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryBattleLogRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryBattleLogResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryDetailRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryDetailResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryRankRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.QueryRankResponse;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.RankEntryPayload;
import cn.game.games.net.cross.activity.service.CrossActivityService;
import cn.game.games.net.game.helper.ItemHelper;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.award.Goods;
import cn.game.protocol.generated.config.ActivityCrossMineConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.ActivityMsg.ActivityState;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;

/**
 * 跨服矿脉争夺 Cross 权威领域实体。
 * <p>
 * 职责边界：按战区 {@code scopeKey} 在 {@code activityUid} 单邮箱内串行维护全战区矿脉占领态、保护期、
 * 单人单矿约束、线性产出与惰性过期结算、最近 50 条战报、采集积分榜以及 {@code onEnd()} 幂等待发保留与异步发邮；
 * 严禁在此向 Game 发起任何同步阻塞 {@code await} 调用，也不在 {@code afterLoadFromDb()} 中越过邮箱触发主动结算。
 * </p>
 *
 * @author shuyongqiang
 */
@ActivityType(type = ActivityTypeEnum.CrossMine)
@JsonIgnoreProperties(ignoreUnknown = true)
public class CrossMineActivity extends CrossActivityBase {

	/** 跨服矿脉争夺实体日志器 */
	private static final Logger log = LoggerFactory.getLogger(CrossMineActivity.class);

	/** 动作常量：查询矿脉地图详情与本人战区进度 */
	public static final String ACTION_QUERY_DETAIL = "query_detail";
	/** 动作常量：发起挑战/抢占矿脉 */
	public static final String ACTION_CHALLENGE = "challenge";
	/** 动作常量：主动收获当前矿脉产出或撤离矿脉 */
	public static final String ACTION_CLAIM = "claim";
	/** 动作常量：购买挑战次数前向 Cross 二次确认处于 START 期 */
	public static final String ACTION_CONFIRM_BUY_COUNT = "confirm_buy_count";
	/** 动作常量：查询战区最近战报 */
	public static final String ACTION_QUERY_BATTLE_LOG = "query_battle_log";
	/** 动作常量：分页查询战区采集积分榜 */
	public static final String ACTION_QUERY_RANK = "query_rank";
	/** 动作常量：非生产环境沙盒战区受控验收重置 */
	public static final String ACTION_ACCEPTANCE_RESET = "acceptance_reset";

	/** 收获/撤离动作类型：收获当前产出 */
	public static final int CLAIM_ACTION_HARVEST = 1;
	/** 收获/撤离动作类型：结算并主动撤离 */
	public static final int CLAIM_ACTION_ABANDON = 2;

	/** 验收重置模式：重置沙盒战区全部矿脉与榜单状态 */
	public static final String RESET_MODE_MINE = "reset_sandbox_mine";
	/** 验收重置模式：清理指定沙盒玩家的占领与积分数据 */
	public static final String RESET_MODE_CLEAR_PLAYER = "clear_player";
	/** 验收重置模式：立即清除目标矿脉或全部矿脉保护期 */
	public static final String RESET_MODE_EXPIRE_PROTECT = "expire_protect";
	/** 验收重置模式：向前拨动占领/结算时间戳以便快速验收整分钟产出与满期释放 */
	public static final String RESET_MODE_ADVANCE_NODE_TIME = "advance_node_time";
	/** 验收重置模式：受控设定沙盒玩家积分以便验收排行分页与终榜结算 */
	public static final String RESET_MODE_SET_SCORE = "set_score_for_test";

	/** 每分钟毫秒数 */
	private static final long MILLIS_PER_MINUTE = 60_000L;
	/** 保护期每秒毫秒数 */
	private static final long MILLIS_PER_SECOND = 1_000L;
	/** 被抢占时掠夺比例计算分母（万分比） */
	private static final long PLUNDER_DENOMINATOR = 10_000L;
	/** 最近战报最大保留条数 */
	private static final int MAX_BATTLE_LOGS = 50;
	/** 排行榜单页最大条数 */
	private static final int MAX_RANK_PAGE_SIZE = 100;
	/** 默认每页条数 */
	private static final int DEFAULT_RANK_PAGE_SIZE = 20;
	/** 终榜落盘失败后在线补偿重试冷却时间（30 秒） */
	private static final long SETTLE_RETRY_COOLDOWN_MS = 30_000L;

	/** 采集积分榜排序比较器：累计积分降序，同分先达成时间升序，再按 playerId 升序 */
	private static final Comparator<MineScoreRecord> SCORE_RANK_COMPARATOR = (a, b) -> {
		int cmp = Long.compare(b.getTotalScore(), a.getTotalScore());
		if (cmp != 0) {
			return cmp;
		}
		cmp = Long.compare(a.getUpdateTime(), b.getUpdateTime());
		if (cmp != 0) {
			return cmp;
		}
		return Long.compare(a.getPlayerId(), b.getPlayerId());
	};

	/** 战区矿脉节点实时状态映射（key: mineId） */
	protected Map<Integer, MineNodeState> nodes = new HashMap<>();
	/** 玩家累计采集积分记录映射（key: playerId） */
	protected Map<Long, MineScoreRecord> scoreRecords = new HashMap<>();
	/** 战区最近战报列表（按时间倒序，最多 50 条） */
	protected List<MineBattleLog> battleLogs = new ArrayList<>();
	/** 活动结束时冻结的终榜快照 */
	protected List<MineRankSnapshotEntry> finalRankList = new ArrayList<>();
	/** 结束结算时待发送的在占矿脉保底收益映射（key: playerId -> 待发产出数量），强刷落盘前保留以便失败重试复用 */
	protected Map<Long, Long> pendingEndNodeRewards = new HashMap<>();
	/** 活动结束结算落盘幂等标记（volatile 保障周期调度无锁预检可见性） */
	protected volatile boolean finalSettled;

	/** 瞬态缓存：当前有序排行榜条目 */
	@JsonIgnore
	private transient List<MineRankSnapshotEntry> sortedRankCache = new ArrayList<>();
	/** 瞬态缓存：playerId -> 1-based 名次索引 */
	@JsonIgnore
	private transient Map<Long, Integer> playerRankIndexCache = new HashMap<>();
	/** 瞬态缓存：排行榜是否需要重建 */
	@JsonIgnore
	private transient boolean rankCacheDirty = true;
	/** 瞬态冷却：终场持久化失败后下次允许在线补偿重试的时间戳（毫秒） */
	@JsonIgnore
	private transient volatile long nextSettleRetryTime;
	/** 实例级可注入异步发邮 SPI，默认绑定 MailHelper::sendMail */
	@JsonIgnore
	private transient CrossMineMailSender mailSender = MailHelper::sendMail;

	/**
	 * 无参构造，兼容反射实例化与 Jackson 多态反序列化
	 */
	public CrossMineActivity() {
	}

	/**
	 * 注入自定义异步发邮器（供单元测试拦截断言发邮次数与附件明细）
	 *
	 * @param customMailSender 自定义发邮器；传入 null 时回退默认 {@link MailHelper#sendMail}
	 */
	public void setMailSender(CrossMineMailSender customMailSender) {
		this.mailSender = customMailSender != null ? customMailSender : MailHelper::sendMail;
	}

	/**
	 * 恢复默认生产异步发邮器为 {@link MailHelper#sendMail}
	 */
	public void resetMailSender() {
		this.mailSender = MailHelper::sendMail;
	}

	/**
	 * 获取活动结束结算是否已完成强刷落盘锁定
	 *
	 * @return true 表示已完成结束结算落盘
	 */
	public boolean isFinalSettled() {
		return finalSettled;
	}

	/**
	 * 设置结束结算落盘幂等标记（供反序列化恢复使用）
	 *
	 * @param finalSettled true 表示已完成结束结算落盘
	 */
	public void setFinalSettled(boolean finalSettled) {
		this.finalSettled = finalSettled;
	}

	/**
	 * 判断当前时刻是否允许执行终场结算在线补偿重试
	 *
	 * @param now 当前毫秒时间戳
	 * @return 未结算且已过 30 秒冷却期返回 true
	 */
	@JsonIgnore
	public boolean canRetryEndSettlement(long now) {
		return !finalSettled && now >= nextSettleRetryTime;
	}

	/**
	 * 获取当前矿脉节点总数（供监控快照使用）
	 *
	 * @return 矿脉节点数量
	 */
	@JsonIgnore
	public int getNodeCount() {
		return nodes != null ? nodes.size() : 0;
	}

	/**
	 * 获取当前已被占领的矿脉数量（供监控快照使用）
	 *
	 * @return 占领中矿脉数量
	 */
	@JsonIgnore
	public int getOccupiedNodeCount() {
		if (nodes == null || nodes.isEmpty()) {
			return 0;
		}
		int count = 0;
		for (MineNodeState node : nodes.values()) {
			if (node != null && node.getOwnerPlayerId() > 0L) {
				count++;
			}
		}
		return count;
	}

	/**
	 * 获取当前参与采集积分记录的玩家数（供监控快照使用）
	 *
	 * @return 参与玩家数量
	 */
	@JsonIgnore
	public int getParticipantCount() {
		return scoreRecords != null ? scoreRecords.size() : 0;
	}

	/**
	 * 获取当前保留的战报条数（供监控快照使用）
	 *
	 * @return 战报数量
	 */
	@JsonIgnore
	public int getBattleLogCount() {
		return battleLogs != null ? battleLogs.size() : 0;
	}

	/**
	 * 获取终榜快照条数（供监控快照使用）
	 *
	 * @return 终榜人数
	 */
	@JsonIgnore
	public int getFinalRankCount() {
		return finalRankList != null ? finalRankList.size() : 0;
	}

	/**
	 * 活动开启初始化：校验静态配置并按矿脉列表初始化全部无主矿脉节点
	 *
	 * @throws IllegalStateException 缺失对应 {@link ActivityCrossMineConfig} 配置时抛出
	 */
	@Override
	protected void onStart() {
		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg == null) {
			log.error("CrossMine 启动初始化缺少配置: configId={}, uid={}, scopeKey={}", id, uid, scopeKey);
			throw new IllegalStateException("CrossMine 启动初始化缺少配置: configId=" + id);
		}
		ensureCollectionsInitialized();
		this.nodes.clear();
		this.scoreRecords.clear();
		this.battleLogs.clear();
		this.finalRankList.clear();
		this.pendingEndNodeRewards.clear();
		this.finalSettled = false;
		this.nextSettleRetryTime = 0L;
		resetTransientCaches();

		initOrSyncNodesFromConfig(cfg);
		this.rankCacheDirty = true;
	}

	/**
	 * 从数据库反序列化恢复后的集合 null 安全补齐、配置增删兼容与瞬态缓存重建。
	 * <p>
	 * 安全边界：禁止在此方法内越过锁与邮箱触发主动结算或强刷 DB；若检测到 {@code CLOSE && !finalSettled}，
	 * 仅记录 {@code warn} 日志，等待持锁入邮箱后的调度链路执行 {@link #compensateEndSettlement()}。
	 * </p>
	 */
	@Override
	public void afterLoadFromDb() {
		ensureCollectionsInitialized();
		resetTransientCaches();
		this.nextSettleRetryTime = 0L;
		if (this.mailSender == null) {
			this.mailSender = MailHelper::sendMail;
		}
		sanitizeLoadedStrings();

		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg != null) {
			syncNodesWithConfigAfterLoad(cfg);
		}

		if (this.state == ActivityState.CLOSE_VALUE || this.finalSettled || !this.finalRankList.isEmpty()) {
			rebuildRankCacheFromFinalList();
		} else {
			this.rankCacheDirty = true;
			ensureRankCacheUpToDate();
		}

		if (this.state == ActivityState.CLOSE_VALUE && !this.finalSettled) {
			log.warn("跨服矿脉争夺重启恢复检测到 CLOSE 期尚未完成结算落盘: configId={}, uid={}, scopeKey={}",
					id, uid, scopeKey);
		}
	}

	/**
	 * 玩家参与准入防御检查（纯只读接口，绝不触发无意义的脏标）
	 *
	 * @param playerId  玩家 ID
	 * @param serverId  玩家逻辑区服 ID
	 * @param extraData 附加参数
	 * @return 活动处于 START 或 CLOSE 且基础准入允许时返回 true，否则返回 false
	 */
	@Override
	public boolean join(long playerId, String serverId, Map<String, Object> extraData) {
		return super.canJoin(playerId)
				&& (this.state == ActivityState.START_VALUE || this.state == ActivityState.CLOSE_VALUE);
	}

	/**
	 * 活动彻底销毁前清理内存瞬态缓存
	 */
	@Override
	protected void onDestroy() {
		resetTransientCaches();
	}

	/**
	 * 活动结束结算：幂等收敛所有在占矿脉至 {@code endTime} 并存入 {@code pendingEndNodeRewards}、冻结终榜、
	 * 强制同步落盘（失败回滚并设置 30 秒冷却，中止发邮），落盘成功后异步发送矿脉收益与排行结算邮件 {@code ID=46}。
	 */
	@Override
	protected void onEnd() {
		ensureCollectionsInitialized();
		if (this.finalSettled) {
			return;
		}

		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg == null) {
			log.error("跨服矿脉争夺结算缺少配置: configId={}, uid={}, scopeKey={}", id, uid, scopeKey);
			return;
		}

		// 若上次落盘失败重试，pendingEndNodeRewards 与 finalRankList 已保留，禁止重复计算矿脉收益或重复叠加积分
		long now = DateUtil.currentTimeMillis();
		long settleTargetTime = this.endTime > 0L ? Math.min(now, this.endTime) : now;
		if (this.pendingEndNodeRewards.isEmpty()) {
			for (MineNodeState node : this.nodes.values()) {
				if (node == null || node.getOwnerPlayerId() <= 0L) {
					continue;
				}
				long ownerId = node.getOwnerPlayerId();
				long produced = settleNodeUpTo(node, settleTargetTime, cfg);
				if (produced > 0L) {
					addPlayerScore(ownerId, node.getOwnerName(), node.getOwnerServerId(), produced, settleTargetTime);
					this.pendingEndNodeRewards.merge(ownerId, produced, Long::sum);
				}
				clearNodeOwner(node);
			}
			removeUnconfiguredEmptyNodes(cfg);
			if (this.finalRankList.isEmpty()) {
				this.finalRankList = buildSortedRankEntries(cfg.minParticipateScore);
			}
			rebuildRankCacheFromFinalList();
		} else if (this.finalRankList.isEmpty()) {
			this.finalRankList = buildSortedRankEntries(cfg.minParticipateScore);
			rebuildRankCacheFromFinalList();
		}

		// 先置幂等标记并强制同步落盘，落盘失败则回滚标志、设置 30 秒冷却并中止发邮
		try {
			this.finalSettled = true;
			markDirty();
			CrossActivityService.getInstance().flushActivityInMailbox(this);
			this.nextSettleRetryTime = 0L;
		} catch (Exception e) {
			this.finalSettled = false;
			this.nextSettleRetryTime = DateUtil.currentTimeMillis() + SETTLE_RETRY_COOLDOWN_MS;
			markDirty();
			log.error("跨服矿脉争夺终榜结算落盘失败，已回滚 finalSettled 并设置30秒补偿重试冷却，中止发邮: uid={}, scopeKey={}",
					uid, scopeKey, e);
			return;
		}

		// 落盘锁定成功后单向异步发送矿脉结束保底收益邮件与终榜排行结算邮件（严禁在邮箱内 await）
		CrossMineMailSender sender = resolveMailSender();
		sendPendingEndNodeMails(cfg, sender);
		sendFinalRankMails(cfg, sender);
		this.pendingEndNodeRewards.clear();
		markDirty();
	}

	/**
	 * 补偿触发结束结算：供持锁入邮箱后的加载恢复、定时保存护栏与跨天巡检调用
	 */
	public void compensateEndSettlement() {
		if (this.state == ActivityState.CLOSE_VALUE && !this.finalSettled) {
			onEnd();
		}
	}

	/**
	 * 在活动邮箱内单线程串行执行玩家业务动作
	 *
	 * @param playerId    玩家 ID
	 * @param actionType  动作类型（见 {@code ACTION_*} 常量）
	 * @param payloadJson 动作 JSON 请求载荷
	 * @return 执行结果 DTO（含错误码或结果 JSON 载荷）
	 */
	@Override
	public CrossActivityActionResult executePlayerAction(long playerId, String actionType, String payloadJson) {
		if (StringUtils.isBlank(actionType)) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "动作类型不能为空");
		}
		ensureCollectionsInitialized();
		switch (actionType) {
		case ACTION_QUERY_DETAIL:
			return handleQueryDetail(playerId, payloadJson);
		case ACTION_CHALLENGE:
			return handleChallenge(playerId, payloadJson);
		case ACTION_CLAIM:
			return handleClaim(playerId, payloadJson);
		case ACTION_CONFIRM_BUY_COUNT:
			return handleConfirmBuyCount(playerId, payloadJson);
		case ACTION_QUERY_BATTLE_LOG:
			return handleQueryBattleLog(playerId, payloadJson);
		case ACTION_QUERY_RANK:
			return handleQueryRank(playerId, payloadJson);
		case ACTION_ACCEPTANCE_RESET:
			return handleAcceptanceReset(playerId, payloadJson);
		default:
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID,
					"不支持的跨服矿脉争夺动作: " + actionType);
		}
	}

	/**
	 * 处理查询矿脉地图详情动作（允许 START 与 CLOSE 期；仅 START 期触发惰性过期结算，CLOSE 期纯只读）
	 */
	private CrossActivityActionResult handleQueryDetail(long playerId, String payloadJson) {
		if (!isReadableState()) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "活动未处于可查询状态");
		}
		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.config_data_not_found.ID, "跨服矿脉争夺配置缺失");
		}
		QueryDetailRequest req = parsePayload(playerId, ACTION_QUERY_DETAIL, payloadJson, QueryDetailRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "查询详情参数非法");
		}
		long effectivePlayerId = playerId > 0L ? playerId : req.getPlayerId();
		long now = DateUtil.currentTimeMillis();

		if (this.state == ActivityState.START_VALUE) {
			settleExpiredNodesLocked(now, cfg, 0L);
		}
		ensureRankCacheUpToDate();

		long displayNow = (this.state == ActivityState.CLOSE_VALUE && this.endTime > 0L)
				? Math.min(now, this.endTime) : now;
		MineNodeState myNode = effectivePlayerId > 0L ? findPlayerMineNode(effectivePlayerId) : null;
		MineScoreRecord myScoreRec = effectivePlayerId > 0L ? this.scoreRecords.get(effectivePlayerId) : null;

		List<MineNodePayload> nodePayloads = new ArrayList<>(cfg.mineIds != null ? cfg.mineIds.length : 0);
		if (cfg.mineIds != null) {
			for (int mineId : cfg.mineIds) {
				MineNodeState node = this.nodes.get(mineId);
				if (node != null) {
					nodePayloads.add(toMineNodePayload(node, displayNow, cfg));
				}
			}
		}

		QueryDetailResponse resp = new QueryDetailResponse();
		resp.setState(this.state);
		resp.setMyMineId(myNode != null ? myNode.getMineId() : 0);
		resp.setMyTotalScore(myScoreRec != null ? myScoreRec.getTotalScore() : 0L);
		resp.setMyRank(effectivePlayerId > 0L ? this.playerRankIndexCache.getOrDefault(effectivePlayerId, 0) : 0);
		resp.setEndTime(this.endTime);
		resp.setDestroyTime(this.destroyTime);
		resp.setNodes(nodePayloads);
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理发起挑战/抢占矿脉动作（仅允许 START 期；包含惰性期满清理、自占/保护期拦截、单人单矿切换、掠夺与异步保底发邮）
	 */
	private CrossActivityActionResult handleChallenge(long playerId, String payloadJson) {
		if (this.state != ActivityState.START_VALUE) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "当前非争夺期，不可发起挑战");
		}
		if (this.endTime > 0L && DateUtil.currentTimeMillis() >= this.endTime) {
			end();
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "矿脉争夺期已结束");
		}
		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.config_data_not_found.ID, "跨服矿脉争夺配置缺失");
		}
		ChallengeRequest req = parsePayload(playerId, ACTION_CHALLENGE, payloadJson, ChallengeRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "挑战矿脉参数非法");
		}
		long effectivePlayerId = playerId > 0L ? playerId : req.getPlayerId();
		if (effectivePlayerId <= 0L) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "玩家ID非法");
		}

		long now = DateUtil.currentTimeMillis();
		settleExpiredNodesLocked(now, cfg, 0L);

		int mineIndex = findMineConfigIndex(cfg, req.getMineId());
		MineNodeState targetNode = this.nodes.get(req.getMineId());
		if (mineIndex < 0 || targetNode == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.cross_mine_node_invalid.ID, "非法的跨服矿脉节点ID");
		}
		if (targetNode.getOwnerPlayerId() == effectivePlayerId) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.cross_mine_already_owner.ID, "当前已是该矿脉的占领者");
		}
		if (targetNode.getOwnerPlayerId() > 0L && now < targetNode.getProtectEndTime()) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.cross_mine_protected.ID, "矿脉处于保护期内，暂不可争夺");
		}

		long attackerPower = Math.max(0L, req.getAttackerPower());
		long oldOwnerId = targetNode.getOwnerPlayerId();
		String oldOwnerName = oldOwnerId > 0L ? safeString(targetNode.getOwnerName()) : "";
		long targetPower = oldOwnerId == 0L ? cfg.guardPowers[mineIndex] : targetNode.getOwnerPower();
		boolean success = attackerPower >= targetPower;

		String safePlayerName = StringUtils.isNotBlank(req.getPlayerName())
				? req.getPlayerName() : "玩家#" + effectivePlayerId;
		String safeServerId = safeString(req.getServerId());

		long plunder = 0L;
		if (success) {
			// 先结算原占领者待领产出并按掠夺万分比拆分，剩余部分异步发邮保底
			if (oldOwnerId > 0L) {
				long produced = settleNodeUpTo(targetNode, now, cfg);
				if (produced > 0L) {
					plunder = produced * cfg.plunderPermille / PLUNDER_DENOMINATOR;
					long remain = produced - plunder;
					if (remain > 0L) {
						addPlayerScore(oldOwnerId, targetNode.getOwnerName(),
								targetNode.getOwnerServerId(), remain, now);
						sendRewardMail(oldOwnerId, cfg.settleMailId, cfg.outputItemId, remain);
					}
					if (plunder > 0L) {
						addPlayerScore(effectivePlayerId, safePlayerName, safeServerId, plunder, now);
					}
				}
			}

			// 强制单人单矿：若攻方已占领其他矿脉，先结算并异步发邮释放旧矿脉
			releasePreviousOwnedMinesLocked(effectivePlayerId, req.getMineId(), safePlayerName, safeServerId, now, cfg);

			targetNode.setOwnerPlayerId(effectivePlayerId);
			targetNode.setOwnerName(safePlayerName);
			targetNode.setOwnerServerId(safeServerId);
			targetNode.setOwnerPower(attackerPower);
			targetNode.setOccupyTime(now);
			targetNode.setLastSettleTime(now);
			targetNode.setProtectEndTime(cfg.protectSeconds > 0
					? now + (long) cfg.protectSeconds * MILLIS_PER_SECOND : 0L);
			targetNode.setOutputPerMinute(cfg.outputPerMinutes[mineIndex]);
		}

		appendBattleLog(now, req.getMineId(), effectivePlayerId, safePlayerName,
				oldOwnerId, oldOwnerName, success, plunder);
		ensureRankCacheUpToDate();
		markDirty();

		MineNodeState currentMyNode = findPlayerMineNode(effectivePlayerId);
		ChallengeResponse resp = new ChallengeResponse();
		resp.setMineId(req.getMineId());
		resp.setSuccess(success);
		resp.setMyTotalScore(getPlayerScore(effectivePlayerId));
		resp.setMyMineId(currentMyNode != null ? currentMyNode.getMineId() : 0);
		resp.setPlunderAmount(plunder);
		resp.setOutputItemId(cfg.outputItemId);
		resp.setNode(toMineNodePayload(targetNode, now, cfg));
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理主动收获或撤离矿脉动作（仅允许 START 期；校验 actionType 1/2、未占矿 464 与收获零产出 465）
	 */
	private CrossActivityActionResult handleClaim(long playerId, String payloadJson) {
		if (this.state != ActivityState.START_VALUE) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "当前非争夺期，不可收获或撤离");
		}
		if (this.endTime > 0L && DateUtil.currentTimeMillis() >= this.endTime) {
			end();
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "矿脉争夺期已结束");
		}
		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		if (cfg == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.config_data_not_found.ID, "跨服矿脉争夺配置缺失");
		}
		ClaimRequest req = parsePayload(playerId, ACTION_CLAIM, payloadJson, ClaimRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "收获撤离参数非法");
		}
		int actionType = req.getActionType();
		if (actionType != CLAIM_ACTION_HARVEST && actionType != CLAIM_ACTION_ABANDON) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID,
					"非法的收获撤离动作类型: " + actionType);
		}
		long effectivePlayerId = playerId > 0L ? playerId : req.getPlayerId();
		if (effectivePlayerId <= 0L) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "玩家ID非法");
		}

		// 惰性清理其他玩家已超期矿脉，但跳过本人占领矿脉，确保本人可直接收获/撤离入响应
		long now = DateUtil.currentTimeMillis();
		settleExpiredNodesLocked(now, cfg, effectivePlayerId);

		MineNodeState myNode = findPlayerMineNode(effectivePlayerId);
		if (myNode == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.cross_mine_not_owner.ID, "当前未占领任何矿脉");
		}

		long maxEndTime = myNode.getOccupyTime() + (long) cfg.maxHoldMinutes * MILLIS_PER_MINUTE;
		boolean reachedMaxHold = now >= maxEndTime;
		long produced = settleNodeUpTo(myNode, now, cfg);
		if (actionType == CLAIM_ACTION_HARVEST && produced <= 0L) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.cross_mine_no_pending_reward.ID, "暂无可领取的矿脉收益");
		}

		if (produced > 0L) {
			addPlayerScore(effectivePlayerId, myNode.getOwnerName(), myNode.getOwnerServerId(), produced, now);
		}

		int currentMineId = myNode.getMineId();
		if (actionType == CLAIM_ACTION_ABANDON || reachedMaxHold) {
			clearNodeOwner(myNode);
			if (findMineConfigIndex(cfg, currentMineId) < 0) {
				this.nodes.remove(currentMineId);
			}
			currentMineId = 0;
		}
		ensureRankCacheUpToDate();
		markDirty();

		ClaimResponse resp = new ClaimResponse();
		resp.setActionType(actionType);
		resp.setCurrentMineId(currentMineId);
		resp.setMyTotalScore(getPlayerScore(effectivePlayerId));
		resp.setRewardAmount(produced);
		resp.setOutputItemId(cfg.outputItemId);
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理购买额外挑战次数前的 START 状态二次确认动作（仅允许 START 期）
	 */
	private CrossActivityActionResult handleConfirmBuyCount(long playerId, String payloadJson) {
		if (this.state != ActivityState.START_VALUE) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "当前非争夺期，不可购买挑战次数");
		}
		if (this.endTime > 0L && DateUtil.currentTimeMillis() >= this.endTime) {
			end();
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "矿脉争夺期已结束");
		}
		ConfirmBuyCountRequest req = parsePayload(playerId, ACTION_CONFIRM_BUY_COUNT, payloadJson,
				ConfirmBuyCountRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "购买次数确认参数非法");
		}
		long effectivePlayerId = playerId > 0L ? playerId : req.getPlayerId();
		MineNodeState myNode = effectivePlayerId > 0L ? findPlayerMineNode(effectivePlayerId) : null;

		ConfirmBuyCountResponse resp = new ConfirmBuyCountResponse();
		resp.setState(this.state);
		resp.setMyMineId(myNode != null ? myNode.getMineId() : 0);
		resp.setMyTotalScore(effectivePlayerId > 0L ? getPlayerScore(effectivePlayerId) : 0L);
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理查询战区最近战报动作（允许 START 与 CLOSE 期，纯只读不标脏）
	 */
	private CrossActivityActionResult handleQueryBattleLog(long playerId, String payloadJson) {
		if (!isReadableState()) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "活动未处于可查询状态");
		}
		QueryBattleLogRequest req = parsePayload(playerId, ACTION_QUERY_BATTLE_LOG, payloadJson,
				QueryBattleLogRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "查询战报参数非法");
		}

		List<BattleLogPayload> payloadLogs = new ArrayList<>(this.battleLogs.size());
		for (MineBattleLog entry : this.battleLogs) {
			if (entry == null) {
				continue;
			}
			BattleLogPayload payload = new BattleLogPayload();
			payload.setTime(entry.getTime());
			payload.setMineId(entry.getMineId());
			payload.setAttackerId(entry.getAttackerId());
			payload.setAttackerName(safeString(entry.getAttackerName()));
			payload.setDefenderId(entry.getDefenderId());
			payload.setDefenderName(safeString(entry.getDefenderName()));
			payload.setSuccess(entry.isSuccess());
			payload.setPlunderAmount(entry.getPlunderAmount());
			payloadLogs.add(payload);
		}

		QueryBattleLogResponse resp = new QueryBattleLogResponse();
		resp.setLogs(payloadLogs);
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理分页查询战区采集积分榜动作（允许 START 与 CLOSE 期，纯只读不标脏；page 钳位 >=1，pageSize 钳位 [1, 100]）
	 */
	private CrossActivityActionResult handleQueryRank(long playerId, String payloadJson) {
		if (!isReadableState()) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.not_open.ID, "活动未处于可查询状态");
		}
		QueryRankRequest req = parsePayload(playerId, ACTION_QUERY_RANK, payloadJson, QueryRankRequest.class);
		if (req == null) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "查询排行参数非法");
		}
		int page = Math.max(1, req.getPage());
		int rawPageSize = req.getPageSize() <= 0 ? DEFAULT_RANK_PAGE_SIZE : req.getPageSize();
		if (StringUtils.isNotBlank(payloadJson) && req.getPageSize() < 1) {
			// 对显式传入小于 1 的 pageSize 按设计契约钳位至 [1, 100] 区间下限 1
			rawPageSize = 1;
		}
		int pageSize = Math.max(1, Math.min(MAX_RANK_PAGE_SIZE, rawPageSize));
		long effectivePlayerId = playerId > 0L ? playerId : req.getPlayerId();

		ensureRankCacheUpToDate();

		int totalCount = this.sortedRankCache.size();
		long fromIndexLong = (long) (page - 1) * pageSize;
		List<RankEntryPayload> pageEntries = new ArrayList<>();
		if (fromIndexLong >= 0L && fromIndexLong < totalCount) {
			int fromIndex = (int) fromIndexLong;
			int toIndex = (int) Math.min((long) totalCount, fromIndexLong + pageSize);
			for (int i = fromIndex; i < toIndex; i++) {
				pageEntries.add(toRankPayload(this.sortedRankCache.get(i)));
			}
		}

		RankEntryPayload myEntry = buildMyRankPayload(effectivePlayerId);
		QueryRankResponse resp = new QueryRankResponse();
		resp.setTotalCount(totalCount);
		resp.setPage(page);
		resp.setPageSize(pageSize);
		resp.setEntries(pageEntries);
		resp.setMyEntry(myEntry);
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 处理非生产环境沙盒战区受控验收重置动作（强制校验非生产环境且 scopeKey == group_9997）
	 */
	private CrossActivityActionResult handleAcceptanceReset(long playerId, String payloadJson) {
		if (ServerContext.getInstance().getRunMode() == null
				|| ServerContext.getInstance().getRunMode().isProduction()) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.production_gm_not_allow.ID, "生产环境禁止验收重置");
		}
		if (!DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY.equals(this.scopeKey)) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID,
					"acceptance_reset 仅允许在沙盒战区 group_9997 执行");
		}
		AcceptanceResetRequest req = parsePayload(playerId, ACTION_ACCEPTANCE_RESET, payloadJson,
				AcceptanceResetRequest.class);
		if (req == null || StringUtils.isBlank(req.getMode())) {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "重置模式不能为空");
		}

		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(this.id);
		String mode = req.getMode().trim();
		if (RESET_MODE_MINE.equals(mode)) {
			this.nodes.clear();
			this.scoreRecords.clear();
			this.battleLogs.clear();
			this.finalRankList.clear();
			this.pendingEndNodeRewards.clear();
			this.finalSettled = false;
			this.nextSettleRetryTime = 0L;
			this.state = ActivityState.START_VALUE;
			resetTransientCaches();
			if (cfg != null) {
				initOrSyncNodesFromConfig(cfg);
			}
			this.rankCacheDirty = true;
			markDirty();
		} else if (RESET_MODE_CLEAR_PLAYER.equals(mode)) {
			long targetId = req.getTargetPlayerId() > 0L ? req.getTargetPlayerId() : playerId;
			if (!PlayerSaveCoordinator.isSandboxPlayerId(targetId)) {
				return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID,
						"clear_player 目标玩家必须为沙盒玩家ID");
			}
			for (MineNodeState node : this.nodes.values()) {
				if (node != null && node.getOwnerPlayerId() == targetId) {
					clearNodeOwner(node);
				}
			}
			this.scoreRecords.remove(targetId);
			this.pendingEndNodeRewards.remove(targetId);
			this.rankCacheDirty = true;
			ensureRankCacheUpToDate();
			markDirty();
		} else if (RESET_MODE_EXPIRE_PROTECT.equals(mode)) {
			applyExpireProtectReset(req.getMineId());
		} else if (RESET_MODE_ADVANCE_NODE_TIME.equals(mode)) {
			long targetId = req.getTargetPlayerId() > 0L ? req.getTargetPlayerId() : playerId;
			applyAdvanceNodeTimeReset(req.getMineId(), targetId, req.getAdvanceMillis());
		} else if (RESET_MODE_SET_SCORE.equals(mode)) {
			long targetId = req.getTargetPlayerId() > 0L ? req.getTargetPlayerId() : playerId;
			if (targetId <= 0L) {
				return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID, "目标玩家ID非法");
			}
			long now = DateUtil.currentTimeMillis();
			long scoreVal = Math.max(0L, req.getScore());
			if (scoreVal == 0L) {
				this.scoreRecords.remove(targetId);
			} else {
				MineScoreRecord rec = this.scoreRecords.computeIfAbsent(targetId, idKey -> {
					MineScoreRecord created = new MineScoreRecord();
					created.setPlayerId(idKey);
					created.setPlayerName("Sandbox#" + idKey);
					created.setServerId(DefaultActivityScopeResolver.SANDBOX_CM_SERVER_ID);
					return created;
				});
				rec.setTotalScore(scoreVal);
				rec.setUpdateTime(now);
			}
			this.rankCacheDirty = true;
			ensureRankCacheUpToDate();
			markDirty();
		} else {
			return CrossActivityActionResult.fail(ErrorMsgEnum.request_parameter_error.ID,
					"不支持的验收重置模式: " + mode);
		}

		AcceptanceResetResponse resp = new AcceptanceResetResponse();
		resp.setMode(mode);
		resp.setState(this.state);
		resp.setNodeCount(this.nodes.size());
		resp.setParticipantCount(this.scoreRecords.size());
		resp.setBattleLogCount(this.battleLogs.size());
		return CrossActivityActionResult.success(JsonUtil.toJsonString(resp));
	}

	/**
	 * 沙盒验收辅助：清除指定矿脉或全图矿脉的保护期时间戳
	 */
	private void applyExpireProtectReset(int mineId) {
		if (mineId > 0) {
			MineNodeState node = this.nodes.get(mineId);
			if (node != null) {
				node.setProtectEndTime(0L);
			}
		} else {
			for (MineNodeState node : this.nodes.values()) {
				if (node != null) {
					node.setProtectEndTime(0L);
				}
			}
		}
		markDirty();
	}

	/**
	 * 沙盒验收辅助：将目标矿脉（或指定玩家所占矿脉）的占领/结算时间向前拨动指定毫秒数
	 */
	private void applyAdvanceNodeTimeReset(int mineId, long targetPlayerId, long advanceMillis) {
		long delta = Math.max(MILLIS_PER_MINUTE, advanceMillis);
		MineNodeState target = mineId > 0 ? this.nodes.get(mineId) : findPlayerMineNode(targetPlayerId);
		if (target != null && target.getOwnerPlayerId() > 0L) {
			target.setOccupyTime(Math.max(1L, target.getOccupyTime() - delta));
			target.setLastSettleTime(Math.max(1L, target.getLastSettleTime() - delta));
			if (target.getProtectEndTime() > 0L) {
				target.setProtectEndTime(Math.max(0L, target.getProtectEndTime() - delta));
			}
			markDirty();
		}
	}

	/**
	 * 惰性扫描并结算所有已达 {@code maxHoldMinutes} 的过期矿脉占领（跳过 {@code excludePlayerId}），
	 * 仅在 START 期写操作与查询操作中调用。
	 *
	 * @param now             当前毫秒时间戳
	 * @param cfg             矿脉静态配置
	 * @param excludePlayerId 需要跳过的玩家 ID（0 表示不跳过任何人）
	 */
	private void settleExpiredNodesLocked(long now, ActivityCrossMineConfig cfg, long excludePlayerId) {
		if (cfg == null || cfg.maxHoldMinutes <= 0 || this.nodes.isEmpty()) {
			return;
		}
		long maxHoldMs = (long) cfg.maxHoldMinutes * MILLIS_PER_MINUTE;
		boolean changed = false;
		Iterator<Map.Entry<Integer, MineNodeState>> it = this.nodes.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<Integer, MineNodeState> entry = it.next();
			MineNodeState node = entry.getValue();
			if (node == null || node.getOwnerPlayerId() <= 0L) {
				continue;
			}
			long ownerId = node.getOwnerPlayerId();
			if (excludePlayerId > 0L && ownerId == excludePlayerId) {
				continue;
			}
			if (now < node.getOccupyTime() + maxHoldMs) {
				continue;
			}

			long produced = settleNodeUpTo(node, now, cfg);
			if (produced > 0L) {
				addPlayerScore(ownerId, node.getOwnerName(), node.getOwnerServerId(), produced, now);
				sendRewardMail(ownerId, cfg.settleMailId, cfg.outputItemId, produced);
			}
			clearNodeOwner(node);
			if (findMineConfigIndex(cfg, node.getMineId()) < 0) {
				it.remove();
			}
			changed = true;
		}
		if (changed) {
			markDirty();
		}
	}

	/**
	 * 释放指定玩家当前占领的其他矿脉（保障单人单矿不变式）：结算未领产出、累加积分、异步发邮并清空占领态
	 */
	private void releasePreviousOwnedMinesLocked(long playerId, int keepMineId, String playerName,
			String serverId, long now, ActivityCrossMineConfig cfg) {
		Iterator<Map.Entry<Integer, MineNodeState>> it = this.nodes.entrySet().iterator();
		while (it.hasNext()) {
			MineNodeState node = it.next().getValue();
			if (node == null || node.getMineId() == keepMineId || node.getOwnerPlayerId() != playerId) {
				continue;
			}
			long produced = settleNodeUpTo(node, now, cfg);
			if (produced > 0L) {
				addPlayerScore(playerId, playerName, serverId, produced, now);
				sendRewardMail(playerId, cfg.settleMailId, cfg.outputItemId, produced);
			}
			clearNodeOwner(node);
			if (findMineConfigIndex(cfg, node.getMineId()) < 0) {
				it.remove();
			}
		}
	}

	/**
	 * 计算并推进指定矿脉节点截止到 {@code targetTime}（封顶 {@code maxHoldMinutes}）的完整分钟产出，
	 * 推进 {@code lastSettleTime} 保留不足 1 分钟的时间余数。
	 *
	 * @param node       矿脉状态节点
	 * @param targetTime 结算截止时间戳（毫秒）
	 * @param cfg        静态配置
	 * @return 本次结算的产出数量（大于等于 0）
	 */
	private long settleNodeUpTo(MineNodeState node, long targetTime, ActivityCrossMineConfig cfg) {
		long cappedTarget = this.endTime > 0L ? Math.min(targetTime, this.endTime) : targetTime;
		long elapsedMinutes = calcElapsedMinutes(node, cappedTarget, cfg);
		if (elapsedMinutes <= 0L) {
			return 0L;
		}
		int outputPerMinute = resolveNodeOutputPerMinute(cfg, node);
		if (outputPerMinute <= 0) {
			return 0L;
		}
		node.setLastSettleTime(node.getLastSettleTime() + elapsedMinutes * MILLIS_PER_MINUTE);
		return elapsedMinutes * (long) outputPerMinute;
	}

	/**
	 * 只读估算指定矿脉节点当前尚未领取的完整分钟产出数量
	 */
	private long calcPendingOutput(MineNodeState node, long targetTime, ActivityCrossMineConfig cfg) {
		long elapsedMinutes = calcElapsedMinutes(node, targetTime, cfg);
		if (elapsedMinutes <= 0L) {
			return 0L;
		}
		int outputPerMinute = resolveNodeOutputPerMinute(cfg, node);
		return outputPerMinute > 0 ? elapsedMinutes * (long) outputPerMinute : 0L;
	}

	/**
	 * 计算矿脉节点自 {@code lastSettleTime} 起至 {@code min(targetTime, occupyTime + maxHoldMinutes)} 的完整分钟数
	 */
	private static long calcElapsedMinutes(MineNodeState node, long targetTime, ActivityCrossMineConfig cfg) {
		if (node == null || node.getOwnerPlayerId() <= 0L || cfg == null || cfg.maxHoldMinutes <= 0) {
			return 0L;
		}
		long maxEndTime = node.getOccupyTime() + (long) cfg.maxHoldMinutes * MILLIS_PER_MINUTE;
		long effectiveEnd = Math.min(targetTime, maxEndTime);
		if (effectiveEnd <= node.getLastSettleTime()) {
			return 0L;
		}
		return (effectiveEnd - node.getLastSettleTime()) / MILLIS_PER_MINUTE;
	}

	/**
	 * 获取矿脉节点的每分钟产出速率，优先读取最新静态配置，移除旧矿脉回退节点内保存的快照值
	 */
	private static int resolveNodeOutputPerMinute(ActivityCrossMineConfig cfg, MineNodeState node) {
		if (cfg != null && cfg.mineIds != null && cfg.outputPerMinutes != null) {
			int idx = findMineConfigIndex(cfg, node.getMineId());
			if (idx >= 0 && idx < cfg.outputPerMinutes.length) {
				return cfg.outputPerMinutes[idx];
			}
		}
		return Math.max(0, node.getOutputPerMinute());
	}

	/**
	 * 累加玩家采集积分并刷新最近更新时间（仅当增量大于 0 时更新排序时间戳）
	 */
	private void addPlayerScore(long playerId, String playerName, String serverId, long delta, long now) {
		if (playerId <= 0L || delta <= 0L) {
			return;
		}
		MineScoreRecord rec = this.scoreRecords.computeIfAbsent(playerId, idKey -> {
			MineScoreRecord created = new MineScoreRecord();
			created.setPlayerId(idKey);
			return created;
		});
		if (StringUtils.isNotBlank(playerName)) {
			rec.setPlayerName(playerName);
		}
		if (StringUtils.isNotBlank(serverId)) {
			rec.setServerId(serverId);
		}
		rec.setTotalScore(rec.getTotalScore() + delta);
		rec.setUpdateTime(now);
		this.rankCacheDirty = true;
	}

	/**
	 * 记录一条战报并按时间倒序保存在队列头部，超出 {@value #MAX_BATTLE_LOGS} 条时裁剪最旧记录
	 */
	private void appendBattleLog(long time, int mineId, long attackerId, String attackerName,
			long defenderId, String defenderName, boolean success, long plunderAmount) {
		MineBattleLog entry = new MineBattleLog();
		entry.setTime(time);
		entry.setMineId(mineId);
		entry.setAttackerId(attackerId);
		entry.setAttackerName(attackerName);
		entry.setDefenderId(defenderId);
		entry.setDefenderName(defenderName);
		entry.setSuccess(success);
		entry.setPlunderAmount(plunderAmount);
		this.battleLogs.add(0, entry);
		while (this.battleLogs.size() > MAX_BATTLE_LOGS) {
			this.battleLogs.remove(this.battleLogs.size() - 1);
		}
	}

	/**
	 * 异步发送结算/结束保留矿脉邮件（安全封顶 {@link Integer#MAX_VALUE}，零产出不发空邮）
	 */
	private void sendRewardMail(long receiverId, int mailId, int itemId, long amount) {
		if (receiverId <= 0L || mailId <= 0 || itemId <= 0 || amount <= 0L) {
			return;
		}
		int safeCount = (int) Math.min(Integer.MAX_VALUE, amount);
		if (safeCount <= 0) {
			return;
		}
		List<Goods> goodsList = Collections.singletonList(new Goods(itemId, safeCount));
		CrossMineMailSender sender = resolveMailSender();
		try {
			sender.sendMail(receiverId, mailId, goodsList, true);
		} catch (Exception e) {
			log.error("跨服矿脉争夺异步发邮异常: uid={}, receiverId={}, mailId={}, itemId={}, count={}",
					uid, receiverId, mailId, itemId, safeCount, e);
		}
	}

	/**
	 * 向活动结束时仍在占矿的玩家异步发放保留在 {@code pendingEndNodeRewards} 的矿脉产出邮件
	 */
	private void sendPendingEndNodeMails(ActivityCrossMineConfig cfg, CrossMineMailSender sender) {
		if (this.pendingEndNodeRewards.isEmpty()) {
			return;
		}
		for (Map.Entry<Long, Long> entry : this.pendingEndNodeRewards.entrySet()) {
			Long receiverId = entry.getKey();
			Long amount = entry.getValue();
			if (receiverId == null || receiverId <= 0L || amount == null || amount <= 0L) {
				continue;
			}
			int safeCount = (int) Math.min(Integer.MAX_VALUE, amount);
			if (safeCount <= 0) {
				continue;
			}
			try {
				sender.sendMail(receiverId, cfg.settleMailId,
						Collections.singletonList(new Goods(cfg.outputItemId, safeCount)), true);
			} catch (Exception e) {
				log.error("跨服矿脉争夺结束矿脉结算邮件发送异常: uid={}, playerId={}, amount={}",
						uid, receiverId, safeCount, e);
			}
		}
	}

	/**
	 * 向达标终榜玩家异步发放排名奖励邮件
	 */
	private void sendFinalRankMails(ActivityCrossMineConfig cfg, CrossMineMailSender sender) {
		if (this.finalRankList.isEmpty()) {
			return;
		}
		for (MineRankSnapshotEntry entry : this.finalRankList) {
			if (entry == null || entry.getScore() < cfg.minParticipateScore) {
				continue;
			}
			int rangeIdx = findRankRangeIndex(cfg.rankRanges, entry.getRank());
			if (rangeIdx < 0 || cfg.rankRewards == null || rangeIdx >= cfg.rankRewards.length) {
				continue;
			}
			List<Goods> goodsList = buildGoodsList(cfg.rankRewards[rangeIdx]);
			if (goodsList.isEmpty()) {
				continue;
			}
			try {
				sender.sendMail(entry.getPlayerId(), cfg.settleMailId, ItemHelper.copy(goodsList), true);
			} catch (Exception e) {
				log.error("跨服矿脉争夺终榜排名邮件发送异常: uid={}, playerId={}, rank={}",
						uid, entry.getPlayerId(), entry.getRank(), e);
			}
		}
	}

	/**
	 * 解析实例级发邮器，为空时回退默认 {@link MailHelper#sendMail}
	 */
	private CrossMineMailSender resolveMailSender() {
		return this.mailSender != null ? this.mailSender : MailHelper::sendMail;
	}

	/**
	 * 根据最新配置初始化或同步矿脉节点元数据（不重置已有占领者状态）
	 */
	private void initOrSyncNodesFromConfig(ActivityCrossMineConfig cfg) {
		if (cfg.mineIds == null) {
			return;
		}
		for (int i = 0; i < cfg.mineIds.length; i++) {
			int mineId = cfg.mineIds[i];
			MineNodeState node = this.nodes.get(mineId);
			if (node == null) {
				node = new MineNodeState();
				node.setMineId(mineId);
				this.nodes.put(mineId, node);
			}
			if (cfg.mineQualities != null && i < cfg.mineQualities.length) {
				node.setQuality(cfg.mineQualities[i]);
			}
			String name = (cfg.mineNames != null && i < cfg.mineNames.length)
					? cfg.mineNames[i] : "矿脉#" + mineId;
			node.setName(name);
			if (cfg.outputPerMinutes != null && i < cfg.outputPerMinutes.length) {
				node.setOutputPerMinute(cfg.outputPerMinutes[i]);
			}
		}
	}

	/**
	 * 反序列化恢复后兼容最新配置增删矿脉：补齐新增矿脉，清理已从配置移除且无主的矿脉，有主旧矿脉保留至结算释放
	 */
	private void syncNodesWithConfigAfterLoad(ActivityCrossMineConfig cfg) {
		removeUnconfiguredEmptyNodes(cfg);
		initOrSyncNodesFromConfig(cfg);
	}

	/**
	 * 移除已从配置表删除且当前无人占领的矿脉节点
	 */
	private void removeUnconfiguredEmptyNodes(ActivityCrossMineConfig cfg) {
		if (cfg == null || cfg.mineIds == null) {
			return;
		}
		Set<Integer> validIds = new HashSet<>(cfg.mineIds.length * 2);
		for (int mineId : cfg.mineIds) {
			validIds.add(mineId);
		}
		Iterator<Map.Entry<Integer, MineNodeState>> it = this.nodes.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<Integer, MineNodeState> entry = it.next();
			MineNodeState node = entry.getValue();
			if (!validIds.contains(entry.getKey()) && (node == null || node.getOwnerPlayerId() <= 0L)) {
				it.remove();
			}
		}
	}

	/**
	 * 清空矿脉节点的占领者与计时状态（保留矿脉 ID 与静态展示元数据）
	 */
	private static void clearNodeOwner(MineNodeState node) {
		if (node == null) {
			return;
		}
		node.setOwnerPlayerId(0L);
		node.setOwnerName("");
		node.setOwnerServerId("");
		node.setOwnerPower(0L);
		node.setOccupyTime(0L);
		node.setLastSettleTime(0L);
		node.setProtectEndTime(0L);
	}

	/**
	 * 查找玩家当前占领的矿脉节点（不存在返回 null）
	 */
	private MineNodeState findPlayerMineNode(long playerId) {
		if (playerId <= 0L || this.nodes.isEmpty()) {
			return null;
		}
		for (MineNodeState node : this.nodes.values()) {
			if (node != null && node.getOwnerPlayerId() == playerId) {
				return node;
			}
		}
		return null;
	}

	/**
	 * 获取玩家当前累计采集积分
	 */
	private long getPlayerScore(long playerId) {
		MineScoreRecord rec = this.scoreRecords.get(playerId);
		return rec != null ? rec.getTotalScore() : 0L;
	}

	/**
	 * 将矿脉状态实体转换为响应载荷（无主时战力与保护期均返回 0）
	 */
	private MineNodePayload toMineNodePayload(MineNodeState node, long now, ActivityCrossMineConfig cfg) {
		MineNodePayload payload = new MineNodePayload();
		payload.setMineId(node.getMineId());
		if (node.getOwnerPlayerId() > 0L) {
			payload.setOwnerPlayerId(node.getOwnerPlayerId());
			payload.setOwnerName(safeString(node.getOwnerName()));
			payload.setOwnerServerId(safeString(node.getOwnerServerId()));
			payload.setOwnerPower(node.getOwnerPower());
			payload.setOccupyTime(node.getOccupyTime());
			payload.setLastSettleTime(node.getLastSettleTime());
			payload.setProtectEndTime(node.getProtectEndTime() > now ? node.getProtectEndTime() : 0L);
			payload.setPendingOutput(calcPendingOutput(node, now, cfg));
		}
		return payload;
	}

	/**
	 * 确保瞬态排行榜缓存最新；处于 CLOSE 或已结算锁榜状态时严格复用 {@code finalRankList}
	 */
	private void ensureRankCacheUpToDate() {
		ensureCollectionsInitialized();
		if (this.state == ActivityState.CLOSE_VALUE || this.finalSettled || !this.finalRankList.isEmpty()) {
			if (this.rankCacheDirty || (this.sortedRankCache.isEmpty() && !this.finalRankList.isEmpty())) {
				rebuildRankCacheFromFinalList();
			}
			return;
		}
		if (!this.rankCacheDirty) {
			return;
		}
		List<MineRankSnapshotEntry> sorted = buildSortedRankEntries(1L);
		this.sortedRankCache = sorted;
		this.playerRankIndexCache = new HashMap<>(sorted.size() * 2);
		for (MineRankSnapshotEntry entry : sorted) {
			this.playerRankIndexCache.put(entry.getPlayerId(), entry.getRank());
		}
		this.rankCacheDirty = false;
	}

	/**
	 * 从已冻结的 {@code finalRankList} 重建瞬态排序缓存与玩家名次索引
	 */
	private void rebuildRankCacheFromFinalList() {
		this.sortedRankCache = new ArrayList<>(this.finalRankList);
		this.playerRankIndexCache = new HashMap<>(this.finalRankList.size() * 2);
		for (MineRankSnapshotEntry entry : this.finalRankList) {
			if (entry != null) {
				this.playerRankIndexCache.put(entry.getPlayerId(), entry.getRank());
			}
		}
		this.rankCacheDirty = false;
	}

	/**
	 * 构建满足最低积分门槛的有序 1-based 排行榜快照列表
	 */
	private List<MineRankSnapshotEntry> buildSortedRankEntries(long minScore) {
		List<MineScoreRecord> qualified = new ArrayList<>();
		for (MineScoreRecord rec : this.scoreRecords.values()) {
			if (rec != null && rec.getTotalScore() >= minScore) {
				qualified.add(rec);
			}
		}
		qualified.sort(SCORE_RANK_COMPARATOR);
		List<MineRankSnapshotEntry> result = new ArrayList<>(qualified.size());
		for (int i = 0; i < qualified.size(); i++) {
			MineScoreRecord rec = qualified.get(i);
			MineRankSnapshotEntry entry = new MineRankSnapshotEntry();
			entry.setRank(i + 1);
			entry.setPlayerId(rec.getPlayerId());
			entry.setPlayerName(safeString(rec.getPlayerName()));
			entry.setServerId(safeString(rec.getServerId()));
			entry.setScore(rec.getTotalScore());
			result.add(entry);
		}
		return result;
	}

	/**
	 * 构造本人排行条目载荷；未上榜时 {@code rank = 0}
	 */
	private RankEntryPayload buildMyRankPayload(long playerId) {
		if (playerId > 0L) {
			Integer rank = this.playerRankIndexCache.get(playerId);
			if (rank != null && rank >= 1 && rank <= this.sortedRankCache.size()) {
				return toRankPayload(this.sortedRankCache.get(rank - 1));
			}
			MineScoreRecord rec = this.scoreRecords.get(playerId);
			if (rec != null) {
				RankEntryPayload unranked = new RankEntryPayload();
				unranked.setRank(0);
				unranked.setPlayerId(playerId);
				unranked.setPlayerName(safeString(rec.getPlayerName()));
				unranked.setServerId(safeString(rec.getServerId()));
				unranked.setScore(rec.getTotalScore());
				return unranked;
			}
		}
		RankEntryPayload empty = new RankEntryPayload();
		empty.setRank(0);
		empty.setPlayerId(Math.max(0L, playerId));
		return empty;
	}

	/**
	 * 将排行快照条目转换为协议载荷
	 */
	private static RankEntryPayload toRankPayload(MineRankSnapshotEntry src) {
		RankEntryPayload payload = new RankEntryPayload();
		payload.setRank(src.getRank());
		payload.setPlayerId(src.getPlayerId());
		payload.setPlayerName(safeString(src.getPlayerName()));
		payload.setServerId(safeString(src.getServerId()));
		payload.setScore(src.getScore());
		return payload;
	}

	/**
	 * 在配置矿脉数组中定位指定 {@code mineId} 的下标（不存在返回 -1）
	 */
	private static int findMineConfigIndex(ActivityCrossMineConfig cfg, int mineId) {
		if (cfg == null || cfg.mineIds == null || mineId <= 0) {
			return -1;
		}
		for (int i = 0; i < cfg.mineIds.length; i++) {
			if (cfg.mineIds[i] == mineId) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * 匹配名次所在的配置排行区间下标
	 */
	private static int findRankRangeIndex(int[][] rankRanges, int rank) {
		if (rankRanges == null || rank <= 0) {
			return -1;
		}
		for (int i = 0; i < rankRanges.length; i++) {
			int[] range = rankRanges[i];
			if (range != null && range.length >= 2 && rank >= range[0] && rank <= range[1]) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * 将扁平偶数数组 {@code [itemId, count, ...]} 逐对构造为 {@link Goods} 列表
	 */
	private static List<Goods> buildGoodsList(int[] pairs) {
		if (pairs == null || pairs.length < 2) {
			return Collections.emptyList();
		}
		List<Goods> list = new ArrayList<>(pairs.length / 2);
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			int itemId = pairs[i];
			int count = pairs[i + 1];
			if (itemId > 0 && count > 0) {
				list.add(new Goods(itemId, count));
			}
		}
		return list;
	}

	/**
	 * 判断活动当前是否处于允许查询的状态（START 或 CLOSE）
	 */
	private boolean isReadableState() {
		if (this.destroyTime > 0L && DateUtil.currentTimeMillis() >= this.destroyTime) {
			return false;
		}
		return this.state == ActivityState.START_VALUE || this.state == ActivityState.CLOSE_VALUE;
	}

	/**
	 * 兜底初始化所有持久化与瞬态集合字段，防止历史/缺省反序列化空指针
	 */
	private void ensureCollectionsInitialized() {
		if (this.nodes == null) {
			this.nodes = new HashMap<>();
		}
		if (this.scoreRecords == null) {
			this.scoreRecords = new HashMap<>();
		}
		if (this.battleLogs == null) {
			this.battleLogs = new ArrayList<>();
		}
		if (this.finalRankList == null) {
			this.finalRankList = new ArrayList<>();
		}
		if (this.pendingEndNodeRewards == null) {
			this.pendingEndNodeRewards = new HashMap<>();
		}
		if (this.sortedRankCache == null) {
			this.sortedRankCache = new ArrayList<>();
		}
		if (this.playerRankIndexCache == null) {
			this.playerRankIndexCache = new HashMap<>();
		}
	}

	/**
	 * 清理反序列化后可能为 null 的字符串字段
	 */
	private void sanitizeLoadedStrings() {
		for (MineNodeState node : this.nodes.values()) {
			if (node != null) {
				node.setName(safeString(node.getName()));
				node.setOwnerName(safeString(node.getOwnerName()));
				node.setOwnerServerId(safeString(node.getOwnerServerId()));
			}
		}
		for (MineScoreRecord rec : this.scoreRecords.values()) {
			if (rec != null) {
				rec.setPlayerName(safeString(rec.getPlayerName()));
				rec.setServerId(safeString(rec.getServerId()));
			}
		}
		for (MineBattleLog logEntry : this.battleLogs) {
			if (logEntry != null) {
				logEntry.setAttackerName(safeString(logEntry.getAttackerName()));
				logEntry.setDefenderName(safeString(logEntry.getDefenderName()));
			}
		}
		for (MineRankSnapshotEntry rankEntry : this.finalRankList) {
			if (rankEntry != null) {
				rankEntry.setPlayerName(safeString(rankEntry.getPlayerName()));
				rankEntry.setServerId(safeString(rankEntry.getServerId()));
			}
		}
	}

	/**
	 * 重置瞬态排行榜索引缓存
	 */
	private void resetTransientCaches() {
		this.sortedRankCache = new ArrayList<>();
		this.playerRankIndexCache = new HashMap<>();
		this.rankCacheDirty = true;
	}

	/**
	 * 反序列化动作 JSON 载荷；空载荷返回默认实例，格式错误时记录 warn 日志并返回 null
	 */
	private <T> T parsePayload(long playerId, String actionType, String payloadJson, Class<T> clazz) {
		if (StringUtils.isBlank(payloadJson)) {
			try {
				return clazz.getDeclaredConstructor().newInstance();
			} catch (Exception e) {
				log.warn("跨服矿脉争夺创建默认动作载荷失败: uid={}, playerId={}, actionType={}",
						uid, playerId, actionType, e);
				return null;
			}
		}
		try {
			return JsonUtil.parseObject(payloadJson, clazz);
		} catch (Exception e) {
			log.warn("跨服矿脉争夺解析动作载荷失败: uid={}, playerId={}, actionType={}",
					uid, playerId, actionType, e);
			return null;
		}
	}

	/**
	 * 将 null 字符串规范化为空串
	 */
	private static String safeString(String value) {
		return value != null ? value : "";
	}

	public Map<Integer, MineNodeState> getNodes() {
		return nodes;
	}

	public void setNodes(Map<Integer, MineNodeState> nodes) {
		this.nodes = nodes != null ? nodes : new HashMap<>();
	}

	public Map<Long, MineScoreRecord> getScoreRecords() {
		return scoreRecords;
	}

	public void setScoreRecords(Map<Long, MineScoreRecord> scoreRecords) {
		this.scoreRecords = scoreRecords != null ? scoreRecords : new HashMap<>();
		this.rankCacheDirty = true;
	}

	public List<MineBattleLog> getBattleLogs() {
		return battleLogs;
	}

	public void setBattleLogs(List<MineBattleLog> battleLogs) {
		this.battleLogs = battleLogs != null ? battleLogs : new ArrayList<>();
	}

	public List<MineRankSnapshotEntry> getFinalRankList() {
		return finalRankList;
	}

	public void setFinalRankList(List<MineRankSnapshotEntry> finalRankList) {
		this.finalRankList = finalRankList != null ? finalRankList : new ArrayList<>();
	}

	public Map<Long, Long> getPendingEndNodeRewards() {
		return pendingEndNodeRewards;
	}

	public void setPendingEndNodeRewards(Map<Long, Long> pendingEndNodeRewards) {
		this.pendingEndNodeRewards = pendingEndNodeRewards != null ? pendingEndNodeRewards : new HashMap<>();
	}

	/**
	 * 矿脉节点持久化状态（non-final 嵌入式 POJO，兼容 Jackson 多态类型序列化）
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class MineNodeState {
		/** 矿脉节点 ID */
		private int mineId;
		/** 矿脉品质（静态快照参考） */
		private int quality;
		/** 矿脉名称（静态快照参考） */
		private String name = "";
		/** 每分钟产出速率快照（用于配置移除旧矿脉结算兜底） */
		private int outputPerMinute;
		/** 当前占领者玩家 ID（0 表示无主） */
		private long ownerPlayerId;
		/** 当前占领者昵称 */
		private String ownerName = "";
		/** 当前占领者所属逻辑区服 ID */
		private String ownerServerId = "";
		/** 当前占领者战力快照 */
		private long ownerPower;
		/** 占领开始时间戳（毫秒） */
		private long occupyTime;
		/** 上次产出结算时间戳（毫秒） */
		private long lastSettleTime;
		/** 占领保护期截止时间戳（毫秒） */
		private long protectEndTime;

		/** 无参构造 */
		public MineNodeState() {
		}

		public int getMineId() {
			return mineId;
		}

		public void setMineId(int mineId) {
			this.mineId = mineId;
		}

		public int getQuality() {
			return quality;
		}

		public void setQuality(int quality) {
			this.quality = quality;
		}

		public String getName() {
			return name;
		}

		public void setName(String name) {
			this.name = name != null ? name : "";
		}

		public int getOutputPerMinute() {
			return outputPerMinute;
		}

		public void setOutputPerMinute(int outputPerMinute) {
			this.outputPerMinute = outputPerMinute;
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
	}

	/**
	 * 玩家采集积分档案（non-final 嵌入式 POJO，兼容 Jackson 多态类型序列化）
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class MineScoreRecord {
		/** 玩家 ID */
		private long playerId;
		/** 玩家昵称 */
		private String playerName = "";
		/** 玩家所属逻辑区服 ID */
		private String serverId = "";
		/** 本期累计采集积分 */
		private long totalScore;
		/** 最近一次有效增分时间戳（毫秒，同分排序基准） */
		private long updateTime;

		/** 无参构造 */
		public MineScoreRecord() {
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

		public long getTotalScore() {
			return totalScore;
		}

		public void setTotalScore(long totalScore) {
			this.totalScore = totalScore;
		}

		public long getUpdateTime() {
			return updateTime;
		}

		public void setUpdateTime(long updateTime) {
			this.updateTime = updateTime;
		}
	}

	/**
	 * 矿脉战报持久化条目（non-final 嵌入式 POJO，兼容 Jackson 多态类型序列化）
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class MineBattleLog {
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
		public MineBattleLog() {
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
	 * 跨服矿脉争夺终榜快照条目（non-final 嵌入式 POJO，兼容 Jackson 多态类型序列化）
	 */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class MineRankSnapshotEntry {
		/** 名次（1-based） */
		private int rank;
		/** 玩家 ID */
		private long playerId;
		/** 玩家昵称 */
		private String playerName = "";
		/** 玩家所属逻辑区服 ID */
		private String serverId = "";
		/** 本期累计采集积分 */
		private long score;

		/** 无参构造 */
		public MineRankSnapshotEntry() {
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
}
