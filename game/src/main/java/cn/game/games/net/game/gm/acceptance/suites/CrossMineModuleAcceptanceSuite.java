package cn.game.games.net.game.gm.acceptance.suites;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.id.IdUtil;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.common.module.activity.CrossMineConfigValidator;
import cn.game.games.net.common.module.activity.DefaultActivityScopeResolver;
import cn.game.games.net.cross.activity.CrossActivityRouteMissingException;
import cn.game.games.net.cross.activity.RedisCrossActivityDirectory;
import cn.game.games.net.cross.activity.dto.CrossActivityActionResult;
import cn.game.games.net.cross.activity.dto.CrossActivityCreateResult;
import cn.game.games.net.cross.activity.dto.CrossActivitySnapshot;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.AcceptanceResetRequest;
import cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeRequest;
import cn.game.games.net.cross.activity.impl.CrossMineActivity;
import cn.game.games.net.cross.activity.service.CrossActivityService;
import cn.game.games.net.cross.activity.service.CrossActivityServiceInterface;
import cn.game.games.net.game.gm.acceptance.AcceptanceContext;
import cn.game.games.net.game.gm.acceptance.AcceptanceFixtureException;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.CostProvisioner;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceSuite;
import cn.game.games.net.game.gm.acceptance.SandboxResetter;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.module.activity.ActivityBase;
import cn.game.games.net.game.module.activity.ActivityHandler;
import cn.game.games.net.game.module.activity.impl.player.CrossMinePlayerActivity;
import cn.game.games.net.game.module.develop.attr.AttrCalcType;
import cn.game.games.net.game.module.develop.attr.PlayerAttrCalc;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.ActivityCrossMineConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.ActivityMsg.ActivityState;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;

/**
 * 跨服矿脉争夺模块双轨自动化验收套件 (0x1153)。
 * <p>
 * 职责边界：在非生产环境下将沙盒玩家映射至物理隔离战区 {@code group_9997}（与线上 {@code group_1}、
 * {@code CrossWorldBoss} {@code group_9999} 及 {@code CrossGuildWar} {@code group_9998} 彻底隔离），
 * 依次验证功能契约与全量 {@code ActivityCrossMineConfig} 配表矩阵扫描，零污染真实战区数据。
 * </p>
 *
 * @author shuyongqiang
 */
public class CrossMineModuleAcceptanceSuite implements ModuleAcceptanceSuite {

	/** 套件日志器 */
	private static final Logger log = LoggerFactory.getLogger(CrossMineModuleAcceptanceSuite.class);

	/** 所属独立验收模块号（避开 0x11 与 0x1152） */
	public static final int MODULE_ID = 0x1153;
	/** 所属协议 Handler 模块号 */
	private static final int PROTOCOL_HANDLER_MODULE_ID = 0x11;
	/** 套件唯一英文键 */
	public static final String MODULE_KEY = "crossMine";
	/** 套件展示名称 */
	public static final String TITLE = "跨服矿脉争夺详情、抢占、收获/撤离与阶梯买次验收";
	/** 默认验收目标活动配置 ID */
	private static final int DEFAULT_ACTIVITY_ID = 53;
	/** 第二沙盒对手玩家 ID（用于验证保护期拦截与抢占掠夺） */
	private static final long SECOND_SANDBOX_PLAYER_ID = PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + 82001L;

	/** 声明覆盖的多态业务分支 */
	private static final List<String> DECLARED_BRANCHES = Collections.unmodifiableList(Arrays.asList(
			"CM_INFO_QUERY",
			"CM_OCCUPY_AND_PROTECT",
			"CM_PLUNDER_AND_CLAIM",
			"CM_BUY_COUNT_STEP",
			"CM_BATTLE_LOG_AND_RANK"));

	/** 关联核心静态配置表列表 */
	private static final List<String> RELATED_TABLES = Collections.unmodifiableList(Arrays.asList(
			"ActivityConfig",
			"ActivityCrossMineConfig",
			"MailConfig"));

	@Override
	public int getModuleId() {
		return MODULE_ID;
	}

	@Override
	public String getModuleKey() {
		return MODULE_KEY;
	}

	@Override
	public String getTitle() {
		return TITLE;
	}

	@Override
	public List<String> getDeclaredBranches() {
		return DECLARED_BRANCHES;
	}

	@Override
	public List<String> getRelatedTables() {
		return RELATED_TABLES;
	}

	@Override
	public List<ServerType> getRequiredServerTypes() {
		return List.of(ServerType.Game, ServerType.Cross);
	}

	/**
	 * 执行跨服矿脉争夺功能契约验收用例
	 *
	 * @param ctx 验收执行上下文
	 * @throws Exception 验收执行异常时抛出
	 */
	@Override
	public void runContractCases(AcceptanceContext ctx) throws Exception {
		InProcessAcceptanceKit.ensureHandlerRegistered(PROTOCOL_HANDLER_MODULE_ID, ActivityHandler::new);
		Player player = ctx.getSandboxPlayer();
		ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);

		ActivityCrossMineConfig defaultMineCfg = resolveTargetConfig();
		if (defaultMineCfg == null) {
			throw new AcceptanceFixtureException("未找到可用的 ActivityCrossMineConfig 配置", false);
		}
		int activityId = defaultMineCfg.ID;
		int primaryMineId = (defaultMineCfg.mineIds != null && defaultMineCfg.mineIds.length > 0)
				? defaultMineCfg.mineIds[0] : 1;
		String originServerId = player.getData().getServerId();
		boolean forcedStartState = ensureActivityStartStateIfNone(activityId);
		PlayerAttrCalc originBookCalc = installSandboxPowerBoost(player, 1_000_000f);

		try {
			// 验证等级门槛不足时直接被入口守卫拦截
			ctx.executeContractCase("CONTRACT:cm_level_limit_blocked", "玩家等级低于活动开启门槛时查询详情应返回等级不足拦截", () -> {
				ActivityConfig actCfg = ActivityManager.instance().getNullable(activityId);
				if (actCfg != null && actCfg.levelLimit > 1 && player.getPlayerModule() != null) {
					ensureSandboxCrossMine(player, activityId);
					int originLv = player.getPlayerModule().getExpLevelMap().getValue(Asset.playerExp.ID);
					try {
						player.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, 1);
						Map<String, Object> res = InProcessAcceptanceKit.invokeProto(
								player.getPlayerId(), PbProtocol.ActivityCrossMineInfoRequest_11000601,
								Map.of("activityId", activityId));
						InProcessAcceptanceKit.assertErrorCode(res, ErrorMsgEnum.level_not_enough.ID);
					} finally {
						player.getPlayerModule().getExpLevelMap().setValue(Asset.playerExp.ID, originLv);
					}
				}
			});

			// 验证沙盒隔离战区 group_9997 详情查询成功
			ctx.executeContractCase("CONTRACT:cm_info_query_success", "沙盒玩家查询跨服矿脉详情应命中隔离战区 group_9997", () -> {
				ensureSandboxCrossMine(player, activityId);
				Map<String, Object> res = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineInfoRequest_11000601,
						Map.of("activityId", activityId));
				InProcessAcceptanceKit.assertProtocolSuccess(res);
				Map<String, Object> payload = extractResponsePayload(res);
				if (!DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY.equals(payload.get("scopeKey"))) {
					throw new AssertionError("沙盒玩家详情战区键应为 group_9997，实际为: " + payload.get("scopeKey"));
				}
			});

			// 验证占领无主矿、自身占领拦截(462)及非法矿脉拦截(461)
			ctx.executeContractCase("CONTRACT:cm_occupy_and_self_guard", "占领无主矿成功，再次挑战自身矿脉返回462，非法矿脉返回461", () -> {
				ensureSandboxCrossMine(player, activityId);
				Map<String, Object> badRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", 9999));
				InProcessAcceptanceKit.assertErrorCode(badRes, ErrorMsgEnum.cross_mine_node_invalid.ID);

				Map<String, Object> occRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertProtocolSuccess(occRes);

				Map<String, Object> selfRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertErrorCode(selfRes, ErrorMsgEnum.cross_mine_already_owner.ID);
			});

			// 验证保护期拦截(463)与过保护期后抢占掠夺发奖
			ctx.executeContractCase("CONTRACT:cm_protect_and_plunder_flow", "他人保护期内抢占返回463，过保护期且有产出时抢占掠夺成功并显式发奖", () -> {
				long uid = ensureSandboxCrossMine(player, activityId);
				long guardPower = (defaultMineCfg.guardPowers != null && defaultMineCfg.guardPowers.length > 0)
						? defaultMineCfg.guardPowers[0] : 500_000L;
				// 第二沙盒玩家需击败守军但低于主沙盒玩家战力，确保先成功占领触发保护期，且过保护期后可被主沙盒玩家抢占
				occupyBySecondPlayer(uid, primaryMineId, guardPower + 10_000L);

				Map<String, Object> protRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertErrorCode(protRes, ErrorMsgEnum.cross_mine_protected.ID);

				resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_EXPIRE_PROTECT, primaryMineId, 0L, 0L);
				resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_ADVANCE_NODE_TIME, primaryMineId, 300_000L, 0L);

				Map<String, Object> plunderRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertProtocolSuccess(plunderRes);
				if (defaultMineCfg.plunderPermille > 0) {
					InProcessAcceptanceKit.assertHasRewardEvent(plunderRes);
				}
			});

			// 验证收获/撤离、465/464/52 边界守卫
			ctx.executeContractCase("CONTRACT:cm_claim_and_abandon_guards", "零产出收获返回465，推进时间后收获与撤离成功，撤离后操作返回464", () -> {
				long uid = ensureSandboxCrossMine(player, activityId);
				Map<String, Object> occRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertProtocolSuccess(occRes);

				Map<String, Object> badActionRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
						Map.of("activityId", activityId, "actionType", 99));
				InProcessAcceptanceKit.assertErrorCode(badActionRes, ErrorMsgEnum.request_parameter_error.ID);

				Map<String, Object> zeroClaimRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
						Map.of("activityId", activityId, "actionType", CrossMineActivity.CLAIM_ACTION_HARVEST));
				InProcessAcceptanceKit.assertErrorCode(zeroClaimRes, ErrorMsgEnum.cross_mine_no_pending_reward.ID);

				resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_ADVANCE_NODE_TIME, primaryMineId, 180_000L, 0L);
				Map<String, Object> harvestRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
						Map.of("activityId", activityId, "actionType", CrossMineActivity.CLAIM_ACTION_HARVEST));
				InProcessAcceptanceKit.assertProtocolSuccess(harvestRes);
				InProcessAcceptanceKit.assertHasRewardEvent(harvestRes);

				Map<String, Object> abandonRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
						Map.of("activityId", activityId, "actionType", CrossMineActivity.CLAIM_ACTION_ABANDON));
				InProcessAcceptanceKit.assertProtocolSuccess(abandonRes);

				Map<String, Object> notOwnerRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
						Map.of("activityId", activityId, "actionType", CrossMineActivity.CLAIM_ACTION_HARVEST));
				InProcessAcceptanceKit.assertErrorCode(notOwnerRes, ErrorMsgEnum.cross_mine_not_owner.ID);
			});

			// 验证阶梯买次：余额不足 60、逐档购买成功、超限 108
			ctx.executeContractCase("CONTRACT:cm_buy_count_guards_and_step", "购买挑战次数应校验余额不足(60)、阶梯扣费与每日上限(108)", () -> {
				ensureSandboxCrossMine(player, activityId);
				if (defaultMineCfg.dailyBuyLimit > 0 && defaultMineCfg.buyCosts != null && defaultMineCfg.buyCosts.length > 0) {
					SandboxResetter.resetModules(player, "currency", "item");
					Map<String, Object> poorRes = InProcessAcceptanceKit.invokeProto(
							player.getPlayerId(), PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
							Map.of("activityId", activityId));
					InProcessAcceptanceKit.assertErrorCode(poorRes, ErrorMsgEnum.resource_not_enough.ID);

					for (int step = 0; step < defaultMineCfg.dailyBuyLimit; step++) {
						int[] costPair = defaultMineCfg.buyCosts[Math.min(step, defaultMineCfg.buyCosts.length - 1)];
						CostProvisioner.provisionCostArray(player, costPair, 1);
						Map<String, Object> buyRes = InProcessAcceptanceKit.invokeProto(
								player.getPlayerId(), PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
								Map.of("activityId", activityId));
						InProcessAcceptanceKit.assertProtocolSuccess(buyRes);
					}

					Map<String, Object> overRes = InProcessAcceptanceKit.invokeProto(
							player.getPlayerId(), PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
							Map.of("activityId", activityId));
					InProcessAcceptanceKit.assertErrorCode(overRes, ErrorMsgEnum.buy_over_limit.ID);
				}
			});

			// 验证战报与采集积分榜查询
			ctx.executeContractCase("CONTRACT:cm_battle_log_and_rank_query", "挑战并积累积分后应能查询战报与分页积分榜", () -> {
				long uid = ensureSandboxCrossMine(player, activityId);
				resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_SET_SCORE, 0, 0L, 500L);
				Map<String, Object> occRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
						Map.of("activityId", activityId, "mineId", primaryMineId));
				InProcessAcceptanceKit.assertProtocolSuccess(occRes);

				Map<String, Object> logRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineBattleLogRequest_11000609,
						Map.of("activityId", activityId));
				InProcessAcceptanceKit.assertProtocolSuccess(logRes);

				Map<String, Object> rankRes = InProcessAcceptanceKit.invokeProto(
						player.getPlayerId(), PbProtocol.ActivityCrossMineRankRequest_1100060b,
						Map.of("activityId", activityId, "page", 1, "pageSize", 20));
				InProcessAcceptanceKit.assertProtocolSuccess(rankRes);
				Map<String, Object> rankPayload = extractResponsePayload(rankRes);
				Number totalCount = (Number) rankPayload.get("totalCount");
				if (totalCount == null || totalCount.intValue() < 1) {
					throw new AssertionError("积分榜总人数应至少为 1，实际为: " + totalCount);
				}
			});
		} finally {
			restoreSandboxPowerBoost(player, originBookCalc);
			cleanupSandboxAfterSuite(player, activityId, originServerId, forcedStartState);
		}
	}

	/**
	 * 遍历 {@link ActivityCrossMineManager} 全量配置执行矿脉节点与阶梯买次矩阵扫描
	 *
	 * @param ctx 验收执行上下文
	 * @throws Exception 扫描执行异常时抛出
	 */
	@Override
	public void runMatrixScan(AcceptanceContext ctx) throws Exception {
		InProcessAcceptanceKit.ensureHandlerRegistered(PROTOCOL_HANDLER_MODULE_ID, ActivityHandler::new);
		Player player = ctx.getSandboxPlayer();
		ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);

		if (ActivityCrossMineManager.instance() == null) {
			log.warn("ActivityCrossMineManager 实例为空，跳过配表矩阵扫描");
			return;
		}
		Collection<ActivityCrossMineConfig> configs = ActivityCrossMineManager.instance().list();
		String originServerId = player.getData().getServerId();
		Map<Integer, Boolean> touchedActivities = new LinkedHashMap<>();
		PlayerAttrCalc originBookCalc = installSandboxPowerBoost(player, 1_000_000f);

		try {
			for (ActivityCrossMineConfig mineCfg : configs) {
				if (ctx.isCircuitBroken()) {
					break;
				}
				if (mineCfg == null) {
					continue;
				}
				ActivityConfig actCfg = ActivityManager.instance().getNullable(mineCfg.ID);
				if (actCfg == null || actCfg.disable) {
					continue;
				}

				boolean forcedStart = ensureActivityStartStateIfNone(mineCfg.ID);
				touchedActivities.putIfAbsent(mineCfg.ID, forcedStart);

				// 校验静态配置本身合法性
				String cfgKey = "MATRIX:CrossMineConfig#" + mineCfg.ID;
				ctx.executeMatrixRow(cfgKey, "ActivityCrossMineConfig", mineCfg.ID, "CM_INFO_QUERY",
						() -> {
							ensureSandboxCrossMine(player, mineCfg.ID);
							CrossMineConfigValidator.validateAll();
						},
						() -> InProcessAcceptanceKit.invokeProto(
								player.getPlayerId(), PbProtocol.ActivityCrossMineInfoRequest_11000601,
								Map.of("activityId", mineCfg.ID)),
						InProcessAcceptanceKit::assertProtocolSuccess);

				// 扫描全部矿脉节点可达性与占领/撤离闭环
				if (mineCfg.mineIds != null) {
					for (int idx = 0; idx < mineCfg.mineIds.length; idx++) {
						if (ctx.isCircuitBroken()) {
							break;
						}
						int mineId = mineCfg.mineIds[idx];
						String rowKey = "MATRIX:CrossMine#" + mineCfg.ID + ":mine=" + mineId;
						ctx.executeMatrixRow(rowKey, "ActivityCrossMineConfig", mineCfg.ID, "CM_OCCUPY_AND_PROTECT",
								() -> ensureSandboxCrossMine(player, mineCfg.ID),
								() -> InProcessAcceptanceKit.invokeProto(
										player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
										Map.of("activityId", mineCfg.ID, "mineId", mineId)),
								chalRes -> {
									InProcessAcceptanceKit.assertProtocolSuccess(chalRes);
									Map<String, Object> abandonRes = InProcessAcceptanceKit.invokeProto(
											player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
											Map.of("activityId", mineCfg.ID, "actionType", CrossMineActivity.CLAIM_ACTION_ABANDON));
									InProcessAcceptanceKit.assertProtocolSuccess(abandonRes);
								});
					}
				}

				// 扫描买次阶梯消耗配置
				if (mineCfg.dailyBuyLimit > 0 && mineCfg.buyCosts != null && mineCfg.buyCosts.length > 0) {
					for (int step = 0; step < mineCfg.dailyBuyLimit; step++) {
						if (ctx.isCircuitBroken()) {
							break;
						}
						final int stepIndex = step;
						String buyKey = "MATRIX:CrossMine#" + mineCfg.ID + ":buyStep=" + (stepIndex + 1);
						ctx.executeMatrixRow(buyKey, "ActivityCrossMineConfig", mineCfg.ID, "CM_BUY_COUNT_STEP",
								() -> {
									if (stepIndex == 0) {
										ensureSandboxCrossMine(player, mineCfg.ID);
										SandboxResetter.resetModules(player, "currency", "item");
									}
									int[] costPair = mineCfg.buyCosts[Math.min(stepIndex, mineCfg.buyCosts.length - 1)];
									CostProvisioner.provisionCostArray(player, costPair, 1);
								},
								() -> InProcessAcceptanceKit.invokeProto(
										player.getPlayerId(), PbProtocol.ActivityCrossMineBuyCountRequest_11000607,
										Map.of("activityId", mineCfg.ID)),
								InProcessAcceptanceKit::assertProtocolSuccess);
					}
				}

				// 扫描抢占收获产出闭环
				if (!ctx.isCircuitBroken() && mineCfg.mineIds != null && mineCfg.mineIds.length > 0) {
					int primaryMineId = mineCfg.mineIds[0];
					String claimKey = "MATRIX:CrossMine#" + mineCfg.ID + ":plunderAndClaim";
					ctx.executeMatrixRow(claimKey, "ActivityCrossMineConfig", mineCfg.ID, "CM_PLUNDER_AND_CLAIM",
							() -> {
								long uid = ensureSandboxCrossMine(player, mineCfg.ID);
								Map<String, Object> occRes = InProcessAcceptanceKit.invokeProto(
										player.getPlayerId(), PbProtocol.ActivityCrossMineChallengeRequest_11000603,
										Map.of("activityId", mineCfg.ID, "mineId", primaryMineId));
								InProcessAcceptanceKit.assertProtocolSuccess(occRes);
								resetSandboxMine(uid, player.getPlayerId(),
										CrossMineActivity.RESET_MODE_ADVANCE_NODE_TIME, primaryMineId, 300_000L, 0L);
							},
							() -> InProcessAcceptanceKit.invokeProto(
									player.getPlayerId(), PbProtocol.ActivityCrossMineClaimRequest_11000605,
									Map.of("activityId", mineCfg.ID, "actionType", CrossMineActivity.CLAIM_ACTION_HARVEST)),
							claimRes -> {
								InProcessAcceptanceKit.assertProtocolSuccess(claimRes);
								if (mineCfg.outputItemId > 0 && mineCfg.outputPerMinutes != null
										&& mineCfg.outputPerMinutes.length > 0 && mineCfg.outputPerMinutes[0] > 0) {
									InProcessAcceptanceKit.assertHasRewardEvent(claimRes);
								}
							});
				}

				// 扫描战报与积分榜查询
				if (!ctx.isCircuitBroken()) {
					String logRankKey = "MATRIX:CrossMine#" + mineCfg.ID + ":battleLogAndRank";
					ctx.executeMatrixRow(logRankKey, "ActivityCrossMineConfig", mineCfg.ID, "CM_BATTLE_LOG_AND_RANK",
							() -> ensureSandboxCrossMine(player, mineCfg.ID),
							() -> {
								Map<String, Object> logRes = InProcessAcceptanceKit.invokeProto(
										player.getPlayerId(), PbProtocol.ActivityCrossMineBattleLogRequest_11000609,
										Map.of("activityId", mineCfg.ID));
								InProcessAcceptanceKit.assertProtocolSuccess(logRes);
								return InProcessAcceptanceKit.invokeProto(
										player.getPlayerId(), PbProtocol.ActivityCrossMineRankRequest_1100060b,
										Map.of("activityId", mineCfg.ID, "page", 1, "pageSize", 20));
							},
							InProcessAcceptanceKit::assertProtocolSuccess);
				}
			}
		} finally {
			restoreSandboxPowerBoost(player, originBookCalc);
			for (Map.Entry<Integer, Boolean> entry : touchedActivities.entrySet()) {
				cleanupSandboxAfterSuite(player, entry.getKey(), originServerId, Boolean.TRUE.equals(entry.getValue()));
			}
		}
	}

	/**
	 * 确保沙盒玩家切入 {@code sandbox_cm}（{@code group_9997}），并在 Cross 创建或复用干净的沙盒矿脉实例
	 */
	private long ensureSandboxCrossMine(Player player, int activityId) {
		player.getData().setServerId(DefaultActivityScopeResolver.SANDBOX_CM_SERVER_ID);
		if (player.getAttrModule() != null) {
			player.getAttrModule().calcPower();
		}
		long uid = resolveOrCreateSandboxCrossMine(player, activityId);
		resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_MINE, 0, 0L, 0L);
		resetSandboxPlayerActivityState(player, activityId, uid);
		return uid;
	}

	/**
	 * 为沙盒玩家注入临时属性计算器以保证战力高于全量矿脉守军，返回原计算器以便套件结束后恢复
	 */
	private PlayerAttrCalc installSandboxPowerBoost(Player player, float attackPower) {
		if (player == null || player.getAttrModule() == null) {
			return null;
		}
		Map<AttrCalcType, PlayerAttrCalc> calcMap = player.getAttrModule().getPlayerAttrCalcMap();
		PlayerAttrCalc previous = calcMap.get(AttrCalcType.HeroBook);
		// AttrModule.calcPower() 每次会重建属性汇总并重算所有 PlayerAttrCalc，因此必须在计算器内写入攻击属性
		calcMap.put(AttrCalcType.HeroBook, new PlayerAttrCalc(player) {
			@Override
			public void calcAttr() {
				attrMap.setValue(4, attackPower);
			}

			@Override
			public InitialUI getFunction() {
				return InitialUI.CardBook;
			}

			@Override
			public AttrCalcType getAttrCalcType() {
				return AttrCalcType.HeroBook;
			}
		});
		player.getAttrModule().calcPower();
		return previous;
	}

	/**
	 * 恢复沙盒玩家原有的图鉴属性计算器并重算战力
	 */
	private void restoreSandboxPowerBoost(Player player, PlayerAttrCalc previousCalc) {
		if (player == null || player.getAttrModule() == null) {
			return;
		}
		Map<AttrCalcType, PlayerAttrCalc> calcMap = player.getAttrModule().getPlayerAttrCalcMap();
		if (previousCalc != null) {
			calcMap.put(AttrCalcType.HeroBook, previousCalc);
		} else {
			calcMap.remove(AttrCalcType.HeroBook);
		}
		player.getAttrModule().calcPower();
	}

	/**
	 * 解析或创建沙盒矿脉跨服实例，若发现失效死路由则按非静态 IdCache 签名清理后重建
	 */
	private long resolveOrCreateSandboxCrossMine(Player player, int activityId) {
		Optional<Long> existingOpt = RedisCrossActivityDirectory.getInstance()
				.getActiveUid(activityId, DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY);
		if (existingOpt.isPresent() && existingOpt.get() > 0L) {
			long uid = existingOpt.get();
			boolean healthy = true;
			if (ModuleAcceptanceEngine.getInstance().isLiveServerRuntime()) {
				String routeServerId = IdCache.getServerId(DistributedObjectType.CROSS_ACTIVITY, uid);
				if (StringUtils.isEmpty(routeServerId)) {
					healthy = false;
				}
			}
			if (healthy) {
				try {
					CrossActivityServiceInterface proxy = ServerHelper.getCrossActivityProxy(uid);
					CrossActivitySnapshot snap = proxy.queryActivitySnapshot(uid, player.getPlayerId());
					if (snap != null) {
						return uid;
					}
					healthy = false;
				} catch (CrossActivityRouteMissingException e) {
					log.warn("沙盒跨服矿脉路由已失效，清理旧目录与路由并重建: activityId={}, oldUid={}", activityId, uid, e);
					healthy = false;
				} catch (Exception e) {
					log.warn("沙盒跨服矿脉活性探测异常，清理旧目录与路由并重建: activityId={}, oldUid={}", activityId, uid, e);
					healthy = false;
				}
			}
			if (!healthy && uid > 0L) {
				cleanupDeadSandboxRoute(activityId, uid);
			}
		}

		CrossActivityCreateResult createRes = ServerHelper.getCrossActivityBalanceProxy()
				.createOrEnsureActivity(IdUtil.getId(), activityId,
						DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY,
						DefaultActivityScopeResolver.SANDBOX_CM_SERVER_ID);
		if (createRes == null || !createRes.isSuccess() || createRes.getActivityUid() <= 0L) {
			throw new AcceptanceFixtureException("创建沙盒跨服矿脉实例失败: activityId=" + activityId
					+ ", msg=" + (createRes != null ? createRes.getErrorMsg() : "null"), false);
		}
		return createRes.getActivityUid();
	}

	/**
	 * 清理失效沙盒目录与本地/Redis路由缓存
	 */
	private void cleanupDeadSandboxRoute(int activityId, long uid) {
		if (uid <= 0L) {
			return;
		}
		RedisCrossActivityDirectory.getInstance()
				.removeIfMatch(activityId, DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY, uid);
		var idManager = IdCache.getManager(DistributedObjectType.CROSS_ACTIVITY);
		if (idManager != null) {
			idManager.clearServerId(uid);
			idManager.invalidateServerId(uid);
		}
		if (RedisUtil.getRedis() != null) {
			RedisUtil.delete(IdCache.generateRedisKey(DistributedObjectType.CROSS_ACTIVITY, uid));
		}
	}

	/**
	 * 使用第二沙盒玩家直接向 Cross 实例占领目标矿脉，以便测试保护期拦截与掠夺流程
	 */
	private void occupyBySecondPlayer(long uid, int mineId, long power) {
		ChallengeRequest req = new ChallengeRequest();
		req.setPlayerId(SECOND_SANDBOX_PLAYER_ID);
		req.setPlayerName("SandboxMineDefender");
		req.setServerId(DefaultActivityScopeResolver.SANDBOX_CM_SERVER_ID);
		req.setMineId(mineId);
		req.setAttackerPower(power);
		CrossActivityActionResult res = ServerHelper.getCrossActivityProxy(uid).executePlayerAction(
				uid, SECOND_SANDBOX_PLAYER_ID, CrossMineActivity.ACTION_CHALLENGE, JsonUtil.toJsonString(req));
		if (res == null || !res.isSuccess()) {
			throw new AcceptanceFixtureException("第二沙盒玩家占领矿脉失败: uid=" + uid + ", mineId=" + mineId
					+ ", errCode=" + (res != null ? res.getErrorCode() : -1), false);
		}
		cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse chalResp = JsonUtil.parseObject(
				res.getResultPayloadJson(), cn.game.games.net.cross.activity.dto.CrossMinePayloads.ChallengeResponse.class);
		if (chalResp == null || !chalResp.isSuccess()) {
			throw new AcceptanceFixtureException("第二沙盒玩家战败未能占领矿脉: uid=" + uid + ", mineId=" + mineId
					+ ", power=" + power, false);
		}
	}

	/**
	 * 向 Cross 沙盒战区实例发送受控验收重置指令
	 */
	private void resetSandboxMine(long uid, long playerId, String mode, int mineId, long advanceMillis, long score) {
		AcceptanceResetRequest req = new AcceptanceResetRequest();
		req.setMode(mode);
		req.setTargetPlayerId(playerId);
		req.setMineId(mineId);
		req.setAdvanceMillis(advanceMillis);
		req.setScore(score);
		CrossActivityActionResult res = ServerHelper.getCrossActivityProxy(uid).executePlayerAction(
				uid, playerId, CrossMineActivity.ACTION_ACCEPTANCE_RESET, JsonUtil.toJsonString(req));
		if (res == null || !res.isSuccess()) {
			throw new AcceptanceFixtureException("执行沙盒跨服矿脉重置失败: uid=" + uid + ", mode=" + mode
					+ ", errCode=" + (res != null ? res.getErrorCode() : -1), false);
		}
	}

	/**
	 * 确保沙盒玩家本地已挂载 {@link CrossMinePlayerActivity}
	 */
	private CrossMinePlayerActivity ensurePlayerActivityBound(Player player, int activityId) {
		ActivityBase raw = player.getActivityModule().get(activityId);
		if (raw == null) {
			player.getActivityModule().open(activityId, false);
			raw = player.getActivityModule().get(activityId);
		}
		if (!(raw instanceof CrossMinePlayerActivity playerAct)) {
			throw new AcceptanceFixtureException("沙盒玩家未能开启 CrossMinePlayerActivity: activityId=" + activityId, false);
		}
		return playerAct;
	}

	/**
	 * 重置沙盒玩家本地的跨服矿脉争夺进度，保证每条用例互不串扰
	 */
	private void resetSandboxPlayerActivityState(Player player, int activityId, long uid) {
		CrossMinePlayerActivity playerAct = ensurePlayerActivityBound(player, activityId);
		playerAct.setCrossActivityUid(uid);
		playerAct.setState(ActivityState.START_VALUE);
		playerAct.setDailyUsedCount(0);
		playerAct.setDailyBoughtCount(0);
		playerAct.setLastResetDay(DateUtil.getDay());
		playerAct.setMyTotalScore(0L);
	}

	/**
	 * 若离线单测尚未初始化 {@link ActivityStateManager}，则临时置为 START 并在结束时恢复
	 */
	private boolean ensureActivityStartStateIfNone(int activityId) {
		if (ActivityStateManager.getInstance().getState(activityId) == ActivityState.NONE_VALUE) {
			ActivityStateManager.getInstance().setState(activityId, ActivityState.START_VALUE);
			return true;
		}
		return false;
	}

	/**
	 * 套件退出时清理沙盒战区与沙盒玩家本地活动状态，并还原原逻辑服 ID 与活动全局状态
	 */
	private void cleanupSandboxAfterSuite(Player player, int activityId, String originServerId, boolean forcedStartState) {
		try {
			Optional<Long> activeOpt = RedisCrossActivityDirectory.getInstance()
					.getActiveUid(activityId, DefaultActivityScopeResolver.SANDBOX_CM_SCOPE_KEY);
			if (activeOpt.isPresent()) {
				long uid = activeOpt.get();
				try {
					resetSandboxMine(uid, player.getPlayerId(), CrossMineActivity.RESET_MODE_MINE, 0, 0L, 0L);
				} catch (Exception e) {
					log.warn("清理沙盒跨服矿脉状态失败: activityId={}, uid={}", activityId, uid, e);
				}
			}
		} catch (Exception e) {
			log.warn("查询沙盒跨服矿脉目录清理失败: activityId={}", activityId, e);
		} finally {
			if (player.getActivityModule() != null) {
				player.getActivityModule().getPlayerActivityManager().getActivities().remove(activityId);
			}
			player.getData().setServerId(originServerId);
			if (forcedStartState) {
				ActivityStateManager.getInstance().removeState(activityId);
			}
		}
	}

	/**
	 * 解析默认目标活动配置，优先取 {@code ID=53}，否则取配置表首行
	 */
	private ActivityCrossMineConfig resolveTargetConfig() {
		ActivityCrossMineConfig cfg = ActivityCrossMineManager.instance().getNullable(DEFAULT_ACTIVITY_ID);
		if (cfg != null) {
			return cfg;
		}
		Collection<ActivityCrossMineConfig> list = ActivityCrossMineManager.instance().list();
		return list != null && !list.isEmpty() ? list.iterator().next() : null;
	}

	/**
	 * 从 {@link InProcessAcceptanceKit#invokeProto} 返回字典中安全提取响应 payload 映射
	 */
	@SuppressWarnings("unchecked")
	private Map<String, Object> extractResponsePayload(Map<String, Object> invokeRes) {
		if (invokeRes == null) {
			return Collections.emptyMap();
		}
		Object respObj = invokeRes.get("response");
		if (respObj instanceof Map<?, ?> respMap) {
			Object payloadObj = respMap.get("payload");
			if (payloadObj instanceof Map<?, ?> payloadMap) {
				return (Map<String, Object>) payloadMap;
			}
		}
		return Collections.emptyMap();
	}
}
