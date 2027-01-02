package cn.game.games.net.game.gm.repair;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.exception.LogicException;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.process.Processor;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.GoodsModule;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.GmAction;
import cn.game.games.net.game.gm.GmDispatcher;
import cn.game.games.net.game.gm.GmExecContext;
import cn.game.games.net.game.gm.GmGroup;
import cn.game.games.net.game.gm.GmParam;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmScope;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.GmSecurityTier;
import cn.game.games.net.game.gm.GmStateDiffUtil;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle.PatchOperatorEntry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.web.ConfigHealthService;
import cn.game.games.net.game.helper.OfflinePlayerInitializationFailure;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.helper.QuestHelper;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.DataFixManager;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.battle.BattleModule;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.develop.DevelopModule;
import cn.game.games.net.game.module.func.FuncModule;
import cn.game.games.net.game.module.quest.Quest;
import cn.game.games.net.game.module.quest.QuestModule;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.generated.config.QuestConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.enume.QuestTypeEnum;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.QuestManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.ObjUtil;
import cn.game.util.RedisUtil;

/**
 * 生产受控具名修数服务、热补丁隔离调度、跨服点对点在线转发、可控踢重连与审计日志系统 (DC-17, BR-16, EX-12, AC-15)
 *
 * @author shuyongqiang
 */
@Component
@GmGroup(name = "repair", description = "生产受控具名数据修复与热更重扫")
public class OpsRepairService {

	private static final Logger log = LoggerFactory.getLogger(OpsRepairService.class);

	public static final String PROP_AUDIT_FILE = "gm.repair.auditFile";
	public static final String DEFAULT_AUDIT_FILE = "logs/ops-repair-audit.jsonl";
	public static final String SANDBOX_NOTICE = "沙箱演练仅隔离 Player 内存模块与标量快照，不自动隔离独立分表（DbEntity）、Redis 或 CrossServer 外部 IO 副作用";

	private static final Set<String> BUILT_IN_REPAIR_IDS_LOWER = Set.of(
			"tdlv",
			"queststate", "fixqueststate",
			"battlehighest", "unlockstuckstage", "stuck_battle",
			"recalcpower",
			"deductduplicateitem",
			"datafix",
			"adjustresourceoritem",
			"fixqueststategeneric",
			"fixunlockorprogress");

	private static final int MAX_IN_MEMORY_AUDIT_LOGS = 200;
	private static final ThreadLocal<String> AUTHENTICATED_OPERATOR = new ThreadLocal<>();
	private static final ThreadLocal<GmRole> AUTHENTICATED_ROLE = new ThreadLocal<>();
	private static final ThreadLocal<String> CURRENT_BATCH_ID = new ThreadLocal<>();

	private static volatile OpsRepairService instance;

	/**
	 * 判断 repairId 是否属于一期 6 个内置算子及历史别名（忽略大小写）
	 *
	 * @param repairId 算子 ID
	 * @return true 表示为内置算子或其历史别名
	 */
	public static boolean isBuiltInRepairId(String repairId) {
		return repairId != null && BUILT_IN_REPAIR_IDS_LOWER.contains(repairId.trim().toLowerCase(Locale.ROOT));
	}

	public static void setAuthenticatedOperator(String operator) {
		if (operator != null && !operator.isBlank()) {
			AUTHENTICATED_OPERATOR.set(operator.trim());
		} else {
			AUTHENTICATED_OPERATOR.remove();
		}
	}

	public static void clearAuthenticatedOperator() {
		AUTHENTICATED_OPERATOR.remove();
	}

	public static void setAuthenticatedRole(GmRole role) {
		if (role != null) {
			AUTHENTICATED_ROLE.set(role);
		} else {
			AUTHENTICATED_ROLE.remove();
		}
	}

	public static void clearAuthenticatedRole() {
		AUTHENTICATED_ROLE.remove();
	}

	public static GmRole getAuthenticatedRole() {
		return AUTHENTICATED_ROLE.get();
	}

	public static void setCurrentBatchId(String batchId) {
		if (batchId != null && !batchId.isBlank()) {
			CURRENT_BATCH_ID.set(batchId.trim());
		} else {
			CURRENT_BATCH_ID.remove();
		}
	}

	public static void clearCurrentBatchId() {
		CURRENT_BATCH_ID.remove();
	}

	private String resolveEffectiveOperator(String paramOperator) {
		String authOp = AUTHENTICATED_OPERATOR.get();
		if (authOp != null && !authOp.isBlank()) {
			return authOp;
		}
		if (paramOperator != null && !paramOperator.isBlank()) {
			return paramOperator.trim();
		}
		return "system";
	}

	private final ConcurrentLinkedDeque<Map<String, Object>> inMemoryAuditLogs = new ConcurrentLinkedDeque<>();
	private final ConcurrentHashMap<Long, ReentrantLock> processLocks = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, RLock> redissonLocks = new ConcurrentHashMap<>();
	private final ReentrantLock auditFileLock = new ReentrantLock();
	private final Map<String, RepairOperator> operators = Collections.synchronizedMap(new LinkedHashMap<>());

	public OpsRepairService() {
		// 防止测试子类匿名实例化污染静态全局单例
		if (getClass() == OpsRepairService.class && instance == null) {
			synchronized (OpsRepairService.class) {
				if (instance == null) {
					instance = this;
				}
			}
		}
		registerDefaultOperators();
		initAuditLogger();
	}

	public static OpsRepairService getInstance() {
		if (instance == null) {
			synchronized (OpsRepairService.class) {
				if (instance == null) {
					instance = new OpsRepairService();
				}
			}
		}
		return instance;
	}

	public void initAuditLogger() {
		Path auditPath = resolveAuditFilePath();
		try {
			if (auditPath.getParent() != null && !Files.exists(auditPath.getParent())) {
				Files.createDirectories(auditPath.getParent());
			}
			if (!Files.exists(auditPath)) {
				Files.createFile(auditPath);
			}
		} catch (IOException e) {
			log.warn("初始化修数审计日志文件目录失败 path={}", auditPath, e);
		}
	}

	public Path resolveAuditFilePath() {
		String prop = System.getProperty(PROP_AUDIT_FILE);
		if (prop != null && !prop.isBlank()) {
			return Paths.get(prop.trim());
		}
		if (System.getProperty("surefire.test.class.path") != null
				|| System.getProperty("surefire.real.class.path") != null) {
			return Paths.get(System.getProperty("java.io.tmpdir"), "ops-repair-audit-surefire.jsonl");
		}
		return Paths.get(DEFAULT_AUDIT_FILE);
	}

	private void registerDefaultOperators() {
		// 1. tdlv
		operators.put("tdlv", new RepairOperator(
				"tdlv",
				"天道修为等级与关联奖励状态一致性修复",
				List.of(),
				List.of("level"),
				true,
				List.of("DevelopModule"),
				buildUiSchema("天道修为等级校准", List.of(
						uiField("level", "目标天道等级", "number", false, null, 1, 99999, null, "留空则按当前等级重新校准"))),
				(player, params) -> {
					DevelopModule dev = player.getDevelopModule();
					int oldLevel = dev.getHeavenlyDaoLevel();
					int targetLevel = parseIntParam(params, "level", oldLevel, false);
					if (targetLevel <= 0) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "天道等级必须大于0: " + targetLevel);
					}
					GmDispatcher.updateHeavenlyDaoLevel(player, targetLevel);
					try {
						player.getAttrModule().calcAllAttr();
						player.getAttrModule().calcPower();
					} catch (Throwable t) {
						log.warn("校准天道等级后重算战力异常 playerId={}", player.getPlayerId(), t);
					}
					return "天道等级校准: " + oldLevel + " -> " + targetLevel;
				}));

		// 2. questState (兼容 fixQuestState)
		RepairOperator questOp = new RepairOperator(
				"questState",
				"扫描任务模块修复进度已满足但未流转至可领奖状态的卡死任务",
				List.of(),
				List.of("questId"),
				true,
				List.of("QuestModule"),
				buildUiSchema("任务卡死扫描修复", List.of(
						uiField("questId", "任务ID(可选)", "number", false, null, 1, null, null, "留空则扫描全部任务组"))),
				(player, params) -> {
					QuestModule qm = player.getQuestModule();
					int targetQuestId = parseIntParam(params, "questId", 0, false);
					int fixCount = 0;
					if (targetQuestId > 0) {
						Quest q = findQuestSafely(qm, targetQuestId);
						if (q != null && q.getState() == (byte) QuestHelper.ACCEPTED) {
							q.checkFinish();
							if (q.getState() == (byte) QuestHelper.CAN_GIVEWARD) {
								fixCount++;
							}
						}
					} else {
						for (QuestTypeEnum type : QuestTypeEnum.values()) {
							Map<Integer, Quest> group = qm.getGroup(type);
							if (group != null) {
								for (Quest q : group.values()) {
									if (q.getState() == (byte) QuestHelper.ACCEPTED) {
										q.checkFinish();
										if (q.getState() == (byte) QuestHelper.CAN_GIVEWARD) {
											fixCount++;
										}
									}
								}
							}
						}
					}
					return "修复流转卡死任务数: " + fixCount;
				});
		operators.put("questState", questOp);
		operators.put("fixQuestState", questOp);

		// 3. battleHighest (兼容 unlockStuckStage / stuck_battle)
		RepairOperator battleOp = new RepairOperator(
				"battleHighest",
				"主线关卡最高进度校正与异常残留战斗状态清理",
				List.of(),
				List.of("highestBattleId", "dungeonType"),
				true,
				List.of("BattleModule"),
				buildUiSchema("主线进度与卡死战斗清理", List.of(
						uiField("highestBattleId", "最高主线关卡ID", "number", false, null, 1, null, null, "可选，填写后重设主线最高关卡"),
						uiField("dungeonType", "副本类型(预留)", "number", false, null, 0, null, null, "可选"))),
				(player, params) -> {
					BattleModule bm = player.getBattleModule();
					int fixed = 0;
					if (params.containsKey("highestBattleId") && params.get("highestBattleId") != null) {
						int newHighest = parseIntParam(params, "highestBattleId", 0, true);
						bm.setMainBattleHighest(newHighest);
						fixed++;
					}
					bm.setAttackingData(0, 0, 0, 0, 0L, 0L);
					return "战斗状态校准与清理完成, 关卡重设项数: " + fixed;
				});
		operators.put("battleHighest", battleOp);
		operators.put("unlockStuckStage", battleOp);
		operators.put("stuck_battle", battleOp);

		// 4. recalcPower
		operators.put("recalcPower", new RepairOperator(
				"recalcPower",
				"重算玩家全部模块属性与总战力",
				List.of(),
				List.of(),
				true,
				List.of("AttrModule", "PlayerData"),
				buildUiSchema("全模块属性与战力重算", List.of()),
				(player, params) -> {
					try {
						player.getAttrModule().calcAllAttr();
						player.getAttrModule().calcPower();
					} catch (Throwable t) {
						log.warn("重算战力过程中触发降级计算 playerId={}", player.getPlayerId(), t);
					}
					return "属性与战力重算完成: score=" + player.getData().getFightPower();
				}));

		// 5. deductDuplicateItem
		operators.put("deductDuplicateItem", new RepairOperator(
				"deductDuplicateItem",
				"安全扣回异常多发的道具或货币（下限保护绝不扣为负数）",
				List.of("configId", "count"),
				List.of(),
				true,
				List.of("ItemModule", "CurrencyModule"),
				buildUiSchema("安全扣回多发道具/货币", List.of(
						uiField("configId", "物品/货币配置ID", "number", true, null, 1, null, null, "例如 100001(金币)"),
						uiField("count", "扣除数量", "number", true, null, 1, null, null, "不足时最多扣至0"))),
				(player, params) -> {
					int configId = parseIntParam(params, "configId", 0, true);
					long count = parseLongParam(params, "count", 0L, true);
					if (count <= 0) {
						return "扣除数量非正数，跳过扣除";
					}
					GoodsModule gm = player.getGoodsModule(configId);
					long currentCount = gm != null ? gm.getCount(configId) : 0;
					long actualDeduct = Math.min(count, currentCount);
					if (actualDeduct > 0) {
						PlayerHelper.delResources(player, configId, actualDeduct, OpType.GM, false);
					}
					return "安全扣除完成: configId=" + configId + ", 申请=" + count + ", 实际扣除=" + actualDeduct + ", 剩余=" + (currentCount - actualDeduct);
				}));

		// 6. dataFix
		operators.put("dataFix", new RepairOperator(
				"dataFix",
				"兼容调用 DataFixManager 中指定的具名修数项",
				List.of("methodName"),
				List.of(),
				false,
				List.of(),
				buildUiSchema("调用 DataFixManager 具名方法", List.of(
						uiField("methodName", "DataFix 方法名", "text", true, null, null, null, null, "必须声明未废弃的 @DataFix 注解"))),
				(player, params) -> {
					String methodName = parseStringParam(params, "methodName", true);
					DataFixManager dfm = DataFixManager.getInstance();
					try {
						Method method = DataFixManager.class.getMethod(methodName);
						java.lang.annotation.Annotation anno = null;
						for (java.lang.annotation.Annotation a : method.getAnnotations()) {
							if (a.annotationType().getSimpleName().equals("DataFix")) {
								anno = a;
								break;
							}
						}
						if (anno == null) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "目标方法未声明 @DataFix 注解: " + methodName);
						}
						Method depMethod = anno.annotationType().getMethod("deprecated");
						boolean isDeprecated = (Boolean) depMethod.invoke(anno);
						if (isDeprecated) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "目标修数方法已标记为废弃: " + methodName);
						}
						method.invoke(dfm);
						return "DataFixManager." + methodName + " 执行成功";
					} catch (LogicException le) {
						throw le;
					} catch (Exception e) {
						throw new LogicException(ErrorMsgEnum.unknown.ID, "调用 DataFixManager 方法失败: " + e.getMessage());
					}
				}));

		// 7. adjustResourceOrItem (M1 新增高频通用算子)
		operators.put("adjustResourceOrItem", new RepairOperator(
				"adjustResourceOrItem",
				"通用受控补发/扣回货币或道具（强校验配表合法性、单次绝对值硬上限与非负钳制）",
				List.of("configId", "delta"),
				List.of("allowClampToZero"),
				true,
				List.of("ItemModule", "CurrencyModule"),
				buildUiSchema("通用资源/道具增减修正", List.of(
						uiField("configId", "资源/道具配置ID", "number", true, null, 1, null, null, "例如 100001(金币) / 100002(钻石) / 道具ID"),
						uiField("delta", "变更数量(+补发/-扣回)", "number", true, null, null, null, null, "非0，绝对值受 gm.repair.resourceMaxDelta 限制"),
						uiField("allowClampToZero", "扣减不足时钳制至0", "boolean", false, Boolean.TRUE, null, null, null, "false 时余额不足直接失败"))),
				(player, params) -> {
					int configId = parseIntParam(params, "configId", 0, true);
					long delta = parseLongParam(params, "delta", 0L, true);
					boolean allowClampToZero = parseBooleanParam(params, "allowClampToZero", true);
					if (configId <= 0) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "configId 必须为正整数: " + configId);
					}
					long maxDelta = Math.min(GmSecurityPolicy.resolveRepairResourceMaxDelta(), Integer.MAX_VALUE);
					if (delta == 0L) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "delta 不能为 0");
					}
					if (delta == Long.MIN_VALUE || Math.abs(delta) > maxDelta) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
								"delta 绝对值超出单次安全上限: delta=" + delta + ", maxDelta=" + maxDelta);
					}
					validateGoodsConfigId(player, configId);
					if (delta > 0L) {
						PlayerHelper.addResources(player, configId, (int) delta, OpType.GM, false);
						GoodsModule<?> gmAfter = safeGetGoodsModule(player, configId);
						long afterCount = gmAfter != null ? gmAfter.getCount(configId) : -1L;
						return "补发资源/道具成功: configId=" + configId + ", delta=+" + delta
								+ (afterCount >= 0 ? (", 当前数量=" + afterCount) : "");
					} else {
						if (!isStackableResourceOrItem(configId)) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
									"负向扣减仅允许货币或可堆叠道具，拒绝针对非堆叠实体扣减: configId=" + configId);
						}
						GoodsModule<?> gm = safeGetGoodsModule(player, configId);
						if (gm == null) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
									"无法定位 configId 对应的货币/道具模块: " + configId);
						}
						long currentCount = Math.max(0L, gm.getCount(configId));
						long requestedDeduct = -delta;
						if (currentCount < requestedDeduct && !allowClampToZero) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
									"玩家持有量不足且 allowClampToZero=false: configId=" + configId
											+ ", current=" + currentCount + ", requestedDeduct=" + requestedDeduct);
						}
						long actualDeduct = Math.min(currentCount, requestedDeduct);
						if (actualDeduct > 0L) {
							PlayerHelper.delResources(player, configId, actualDeduct, OpType.GM, false);
						}
						long remain = Math.max(0L, currentCount - actualDeduct);
						return "安全扣回资源/道具完成: configId=" + configId + ", 申请扣减=" + requestedDeduct
								+ ", 实际扣减=" + actualDeduct + ", 剩余=" + remain
								+ (actualDeduct < requestedDeduct ? " (已钳制至0)" : "");
					}
				}));

		// 8. fixQuestStateGeneric (M1 新增高频通用算子)
		operators.put("fixQuestStateGeneric", new RepairOperator(
				"fixQuestStateGeneric",
				"通用任务状态精确修正（白名单动作：CHECK_FINISH / RESET / SET_CAN_REWARD / REMOVE）",
				List.of("questId", "action"),
				List.of("progress"),
				true,
				List.of("QuestModule"),
				buildUiSchema("通用任务状态修正", List.of(
						uiField("questId", "任务配置ID", "number", true, null, 1, null, null, "目标任务 ID"),
						uiField("action", "执行动作", "enum", true, "CHECK_FINISH", null, null,
								List.of("CHECK_FINISH", "RESET", "SET_CAN_REWARD", "REMOVE"), "严格白名单动作"),
						uiField("progress", "目标进度值(可选)", "number", false, null, 0, null, null, "可选，用于 CHECK_FINISH/RESET 时校准条件计数"))),
				(player, params) -> {
					int questId = parseIntParam(params, "questId", 0, true);
					if (questId <= 0) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "questId 必须大于 0: " + questId);
					}
					String action = parseStringParam(params, "action", true).toUpperCase(Locale.ROOT);
					if (!Set.of("CHECK_FINISH", "RESET", "SET_CAN_REWARD", "REMOVE").contains(action)) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
								"不支持的 action（允许 CHECK_FINISH / RESET / SET_CAN_REWARD / REMOVE）: " + action);
					}
					Integer progress = params.containsKey("progress") && params.get("progress") != null
							? parseIntParam(params, "progress", 0, false)
							: null;
					if (progress != null && progress < 0) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "progress 不能为负数: " + progress);
					}
					QuestModule qm = player.getQuestModule();
					if (qm == null) {
						throw new LogicException(ErrorMsgEnum.unknown.ID, "玩家缺少 QuestModule");
					}
					QuestConfig cfg = null;
					boolean questTableLoaded = false;
					try {
						if (QuestManager.instance() != null && QuestManager.instance().list() != null
								&& !QuestManager.instance().list().isEmpty()) {
							questTableLoaded = true;
							cfg = QuestManager.instance().getNullable(questId);
						}
					} catch (Throwable ignored) {
					}
					if (questTableLoaded && cfg == null) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "任务配置不存在: questId=" + questId);
					}

					Quest quest = findQuestSafely(qm, questId);
					byte oldState = quest != null && quest.getState() != null ? quest.getState() : -1;
					switch (action) {
					case "CHECK_FINISH": {
						if (quest == null) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "玩家当前未持有任务: questId=" + questId);
						}
						if (progress != null && quest.getConditionContainer() != null) {
							quest.setConditionValue(progress);
						} else {
							quest.checkFinish();
						}
						return "任务 CHECK_FINISH 完成: questId=" + questId + ", state=" + oldState + " -> " + quest.getState();
					}
					case "RESET": {
						if (quest == null) {
							if (cfg != null) {
								Map<Integer, Quest> grp = qm.getGroup(cfg.Type);
								if (grp != null) {
									Quest created = new Quest(player.getPlayerId(), questId);
									created.setState(QuestHelper.ACCEPTED);
									grp.put(questId, created);
									quest = created;
								}
							}
							if (quest == null) {
								throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
										"玩家当前未持有任务且无法按任务组创建: questId=" + questId);
							}
						} else {
							quest.close();
							quest.setParams(null);
							quest.setFinishedTimes(0);
							quest.setEndTime(0L);
							quest.setStartTime(DateUtil.currentTimeMillis());
							quest.setState(QuestHelper.ACCEPTED);
						}
						if (progress != null && quest.getConditionContainer() != null) {
							quest.setConditionValue(progress);
						}
						return "任务 RESET 完成: questId=" + questId + ", state=" + oldState + " -> " + quest.getState();
					}
					case "SET_CAN_REWARD": {
						if (quest == null) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "玩家当前未持有任务: questId=" + questId);
						}
						quest.unregEvent();
						quest.setState(QuestHelper.CAN_GIVEWARD);
						return "任务 SET_CAN_REWARD 完成: questId=" + questId + ", state=" + oldState + " -> " + quest.getState();
					}
					case "REMOVE": {
						Quest removed = removeQuestSafely(qm, questId, cfg);
						if (removed == null) {
							return "任务不存在，无需移除: questId=" + questId;
						}
						removed.close();
						return "任务 REMOVE 完成: questId=" + questId + ", oldState=" + oldState;
					}
					default:
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "未知 action: " + action);
					}
				}));

		// 9. fixUnlockOrProgress (M1 新增高频通用算子)
		operators.put("fixUnlockOrProgress", new RepairOperator(
				"fixUnlockOrProgress",
				"功能精确解锁、重刷开放状态与主线最高关卡进度校准",
				List.of("mode"),
				List.of("funcId", "highestBattleId", "clearAttacking"),
				true,
				List.of("FuncModule", "BattleModule"),
				buildUiSchema("功能解锁与主线进度校准", List.of(
						uiField("mode", "操作模式", "enum", true, "REFRESH_FUNC", null, null,
								List.of("REFRESH_FUNC", "UNLOCK_FUNC", "SET_BATTLE_HIGHEST"), "选择功能重刷/精确单解锁/主线校准"),
						uiField("funcId", "功能枚举ID (InitialUI.ID)", "number", false, null, 1, null, null, "mode=UNLOCK_FUNC 时必填，如 1001"),
						uiField("highestBattleId", "主线最高关卡ID", "number", false, null, 1, null, null, "mode=SET_BATTLE_HIGHEST 时必填"),
						uiField("clearAttacking", "同步清理卡死战斗态", "boolean", false, Boolean.FALSE, null, null, null, "mode=SET_BATTLE_HIGHEST 时可选"))),
				(player, params) -> {
					String mode = parseStringParam(params, "mode", true).toUpperCase(Locale.ROOT);
					switch (mode) {
					case "REFRESH_FUNC": {
						FuncModule fm = player.getFuncModule();
						if (fm == null) {
							throw new LogicException(ErrorMsgEnum.unknown.ID, "玩家缺少 FuncModule");
						}
						fm.refreshFuncOpen();
						return "已执行 FuncModule.refreshFuncOpen()";
					}
					case "UNLOCK_FUNC": {
						FuncModule fm = player.getFuncModule();
						if (fm == null) {
							throw new LogicException(ErrorMsgEnum.unknown.ID, "玩家缺少 FuncModule");
						}
						int funcId = parseIntParam(params, "funcId", 0, true);
						InitialUI ui = InitialUI.getNullable(funcId);
						if (ui == null) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
									"非法功能枚举 InitialUI funcId=" + funcId);
						}
						boolean newlyUnlocked = fm.unlockFunc(ui);
						return "精确功能解锁完成: funcId=" + funcId + " (" + ui.name() + "), newlyUnlocked=" + newlyUnlocked;
					}
					case "SET_BATTLE_HIGHEST": {
						BattleModule bm = player.getBattleModule();
						if (bm == null) {
							throw new LogicException(ErrorMsgEnum.unknown.ID, "玩家缺少 BattleModule");
						}
						int highestBattleId = parseIntParam(params, "highestBattleId", 0, true);
						if (highestBattleId <= 0) {
							throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
									"highestBattleId 必须为正整数: " + highestBattleId);
						}
						boolean clearAttacking = parseBooleanParam(params, "clearAttacking", false);
						int oldHighest = bm.getMainBattleHighest();
						bm.setMainBattleHighest(highestBattleId);
						if (clearAttacking) {
							bm.setAttackingData(0, 0, 0, 0, 0L, 0L);
						}
						return "主线最高进度校准完成: " + oldHighest + " -> " + highestBattleId + ", clearAttacking=" + clearAttacking;
					}
					default:
						throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
								"不支持的 mode（允许 REFRESH_FUNC / UNLOCK_FUNC / SET_BATTLE_HIGHEST）: " + mode);
					}
				}));
	}

	private static Map<String, Object> buildUiSchema(String title, List<Map<String, Object>> fields) {
		Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("title", title);
		schema.put("fields", Collections.unmodifiableList(new ArrayList<>(fields)));
		return Collections.unmodifiableMap(schema);
	}

	private static Map<String, Object> uiField(
			String name,
			String label,
			String type,
			boolean required,
			Object defaultValue,
			Number min,
			Number max,
			List<String> options,
			String hint) {
		Map<String, Object> f = new LinkedHashMap<>();
		f.put("name", name);
		f.put("label", label);
		f.put("type", type);
		f.put("required", required);
		if (defaultValue != null) {
			f.put("default", defaultValue);
		}
		if (min != null) {
			f.put("min", min);
		}
		if (max != null) {
			f.put("max", max);
		}
		if (options != null && !options.isEmpty()) {
			f.put("options", Collections.unmodifiableList(new ArrayList<>(options)));
		}
		if (hint != null && !hint.isBlank()) {
			f.put("hint", hint);
		}
		return Collections.unmodifiableMap(f);
	}

	private void validateGoodsConfigId(Player player, int configId) {
		if (Asset.getNullable(configId) != null) {
			return;
		}
		GoodsTypeEnum goodsType = GoodsTypeEnum.getNullable(configId / 100000);
		if (goodsType == null) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "非法资源/道具 configId: " + configId);
		}
		boolean itemTableLoaded = false;
		try {
			itemTableLoaded = ItemManager.instance() != null
					&& ItemManager.instance().list() != null
					&& !ItemManager.instance().list().isEmpty();
		} catch (Throwable ignored) {
		}
		if (itemTableLoaded) {
			if (!new ConfigHealthService().existsGoodsId(configId)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
						"配表中不存在的物品/资源 configId: " + configId);
			}
		} else {
			if (safeGetGoodsModule(player, configId) == null) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID,
						"未加载全量配表且玩家缺少对应物品模块: configId=" + configId);
			}
			log.warn("未加载全量静态配表，adjustResourceOrItem 对 configId={} 执行模块兜底校验", configId);
		}
	}

	private boolean isStackableResourceOrItem(int configId) {
		if (Asset.getNullable(configId) != null) {
			return true;
		}
		GoodsTypeEnum type = GoodsTypeEnum.getNullable(configId / 100000);
		return type == GoodsTypeEnum.Resource || type == GoodsTypeEnum.Item;
	}

	private GoodsModule<?> safeGetGoodsModule(Player player, int configId) {
		if (player == null) {
			return null;
		}
		try {
			GoodsModule<?> gm = player.getGoodsModule(configId);
			if (gm != null) {
				return gm;
			}
		} catch (Throwable ignored) {
		}
		if (Asset.getNullable(configId) != null) {
			return player.getCurrencyModule();
		}
		GoodsTypeEnum type = GoodsTypeEnum.getNullable(configId / 100000);
		if (type == GoodsTypeEnum.Item) {
			return player.getItemModule();
		}
		return null;
	}

	private Quest findQuestSafely(QuestModule qm, int questId) {
		if (qm == null) {
			return null;
		}
		try {
			QuestConfig cfg = QuestManager.instance() != null ? QuestManager.instance().getNullable(questId) : null;
			if (cfg != null) {
				Map<Integer, Quest> grp = qm.getGroup(cfg.Type);
				if (grp != null) {
					return grp.get(questId);
				}
			}
		} catch (Throwable ignored) {
		}
		for (QuestTypeEnum type : QuestTypeEnum.values()) {
			Map<Integer, Quest> grp = qm.getGroup(type);
			if (grp != null && grp.containsKey(questId)) {
				return grp.get(questId);
			}
		}
		return null;
	}

	private Quest removeQuestSafely(QuestModule qm, int questId, QuestConfig cfg) {
		if (qm == null) {
			return null;
		}
		if (cfg != null) {
			Map<Integer, Quest> grp = qm.getGroup(cfg.Type);
			if (grp != null) {
				Quest removed = grp.remove(questId);
				if (removed != null) {
					return removed;
				}
			}
		}
		for (QuestTypeEnum type : QuestTypeEnum.values()) {
			Map<Integer, Quest> grp = qm.getGroup(type);
			if (grp != null && grp.containsKey(questId)) {
				return grp.remove(questId);
			}
		}
		return null;
	}

	private boolean parseBooleanParam(Map<String, Object> params, String key, boolean defaultValue) {
		Object raw = params != null ? params.get(key) : null;
		if (raw == null) {
			return defaultValue;
		}
		if (raw instanceof Boolean b) {
			return b;
		}
		String str = String.valueOf(raw).trim();
		if (str.isEmpty()) {
			return defaultValue;
		}
		if ("true".equalsIgnoreCase(str)) {
			return true;
		}
		if ("false".equalsIgnoreCase(str)) {
			return false;
		}
		throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "参数 " + key + " 必须为布尔值: " + raw);
	}

	/**
	 * 供批量管理器等调用方预检算子与入参 JSON 合法性（兼容旧签名）
	 *
	 * @param repairId 算子 ID
	 * @param paramsJson 入参 JSON
	 * @param dryRun 是否演练
	 * @return null 表示校验通过，否则返回失败 GmResult
	 */
	public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun) {
		return validateOperatorAndParams(repairId, paramsJson, dryRun, null);
	}

	/**
	 * 供批量管理器等调用方预检算子、补丁权限/SHA-256/DryRun 门禁与入参 JSON 合法性
	 *
	 * @param repairId 算子 ID
	 * @param paramsJson 入参 JSON
	 * @param dryRun 是否演练
	 * @param expectedPatchSha256 预期补丁 SHA-256（补丁算子必填）
	 * @return null 表示校验通过，否则返回失败 GmResult
	 */
	public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun, String expectedPatchSha256) {
		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空");
		}
		String trimmedId = repairId.trim();
		RepairOperator builtIn = operators.get(trimmedId);
		if (builtIn != null) {
			if (dryRun && !builtIn.supportsDryRun) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "算子 " + repairId + " 不支持 dryRun 演练模式");
			}
			return validateParsedParams(paramsJson, builtIn.requiredParams);
		}

		// 非内置算子：强制执行补丁开关 + 生产 ADMIN 硬鉴权 + 活跃补丁/SHA-256/DryRun 门禁
		GmResult gateFail = checkPatchExternalGate(trimmedId);
		if (gateFail != null) {
			return gateFail;
		}
		HotRepairPatchRegistry registry = getPatchRegistry();
		HotRepairPatchBundle bundle = registry.findActiveBundleByRepairId(trimmedId);
		if (bundle == null) {
			if (registry.isRepairIdDraining(trimmedId)) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error,
						"补丁算子正在排空卸载中 (DRAINING)，拒绝新执行: " + trimmedId);
			}
			return GmResult.fail(ErrorMsgEnum.gm_cmd_not_exist, "未知具名修数算子: " + repairId);
		}
		if (expectedPatchSha256 == null || expectedPatchSha256.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					"执行热补丁算子必须提供 expectedPatchSha256: " + trimmedId);
		}
		String normalizedSha = expectedPatchSha256.trim().toLowerCase(Locale.ROOT);
		if (!MessageDigest.isEqual(
				normalizedSha.getBytes(StandardCharsets.UTF_8),
				bundle.getSha256().getBytes(StandardCharsets.UTF_8))) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					"热补丁 SHA-256 版本不一致: repairId=" + trimmedId
							+ ", expected=" + normalizedSha + ", actual=" + bundle.getSha256());
		}
		if (!dryRun && !registry.isDryRunVerified(trimmedId, bundle.getSha256())) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					"热补丁算子尚未通过同 SHA-256 的 DryRun 演练门禁，禁止真实执行: repairId=" + trimmedId
							+ ", sha256=" + bundle.getSha256());
		}
		PatchOperatorEntry entry = bundle.getOperator(trimmedId);
		if (entry == null) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_not_exist, "补丁算子元数据不存在: " + trimmedId);
		}
		return validateParsedParams(paramsJson, entry.getRequiredParams());
	}

	private GmResult checkPatchExternalGate(String trimmedRepairId) {
		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			return GmResult.fail(ErrorMsgEnum.production_gm_not_allow,
					"热补丁修数开关未启用 (gm.repair.patchEnabled=false)，拒绝执行非内置算子: " + trimmedRepairId);
		}
		if (GmSecurityPolicy.currentRunMode().isProduction()) {
			GmRole role = AUTHENTICATED_ROLE.get();
			if (role != GmRole.ADMIN) {
				String roleLabel = role != null ? role.name() : "NONE";
				return GmResult.fail(ErrorMsgEnum.gm_not,
						"生产环境执行热补丁修数算子强制要求 ADMIN 角色权限，当前角色=" + roleLabel + ", repairId=" + trimmedRepairId);
			}
		}
		return null;
	}

	private GmResult validateParsedParams(String paramsJson, List<String> requiredParams) {
		Map<String, Object> parsedParams;
		try {
			parsedParams = parseParams(paramsJson);
		} catch (LogicException le) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage());
		}
		if (requiredParams != null) {
			for (String req : requiredParams) {
				if (!parsedParams.containsKey(req)) {
					return GmResult.fail(ErrorMsgEnum.request_parameter_error, "缺少必填参数: " + req);
				}
			}
		}
		return null;
	}

	@GmAction(name = "list", description = "列出所有受控具名修数任务元数据", security = GmSecurityTier.OPS_SAFE, scope = GmScope.GLOBAL, idempotent = true, readOnly = true, example = "repair.list")
	public List<Map<String, Object>> list() {
		List<Map<String, Object>> results = new ArrayList<>();
		synchronized (operators) {
			for (RepairOperator op : operators.values()) {
				// 去除别名引起的重复
				if (results.stream().anyMatch(m -> op.repairId.equals(m.get("repairId")))) {
					continue;
				}
				Map<String, Object> map = new LinkedHashMap<>();
				map.put("repairId", op.repairId);
				map.put("description", op.description);
				map.put("requiredParams", op.requiredParams);
				map.put("optionalParams", op.optionalParams);
				map.put("supportsDryRun", op.supportsDryRun);
				map.put("affectedModules", op.affectedModules);
				map.put("globalScope", isGlobalOperator(op));
				map.put("uiSchema", op.uiSchema);
				results.add(map);
			}
		}
		results.addAll(getPatchRegistry().listActiveOperators());
		return results;
	}

	public GmResult execute(
			String repairId,
			long playerId,
			String params,
			String reason,
			boolean dryRun,
			String operator) {
		return execute(repairId, playerId, params, reason, dryRun, operator, false, "", null);
	}

	public GmResult execute(
			String repairId,
			long playerId,
			String params,
			String reason,
			boolean dryRun,
			String operator,
			GmExecContext context) {
		return execute(repairId, playerId, params, reason, dryRun, operator, false, "", context);
	}

	public GmResult execute(
			String repairId,
			long playerId,
			String params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair) {
		return execute(repairId, playerId, params, reason, dryRun, operator, kickAfterRepair, "", null);
	}

	public GmResult execute(
			String repairId,
			long playerId,
			String params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			GmExecContext context) {
		return execute(repairId, playerId, params, reason, dryRun, operator, kickAfterRepair, "", context);
	}

	@GmAction(name = "execute", description = "执行受控具名修数任务（支持 dryRun 零副作用验证、热补丁 SHA-256 校验、跨服路由与可选修后踢重连）", security = GmSecurityTier.OPS_REPAIR, scope = GmScope.GLOBAL, dryRunSupported = true, example = "repair.execute repairId=tdlv playerId=1001 reason='一致性修复' dryRun=true kickAfterRepair=false")
	public GmResult execute(
			@GmParam(name = "repairId", description = "具名修数算子ID", required = true) String repairId,
			@GmParam(name = "playerId", description = "目标玩家ID（dataFix 允许传 0）", required = true) long playerId,
			@GmParam(name = "params", description = "修数入参JSON", defaultValue = "{}") String params,
			@GmParam(name = "reason", description = "修数原因（必填）", required = true) String reason,
			@GmParam(name = "dryRun", description = "是否演练模式（仅生成Diff不持久化）", defaultValue = "false") boolean dryRun,
			@GmParam(name = "operator", description = "操作人标识", defaultValue = "system") String operator,
			@GmParam(name = "kickAfterRepair", description = "在线真实修数落盘成功后是否安全踢下线促重登", required = false, defaultValue = "false") boolean kickAfterRepair,
			@GmParam(name = "expectedPatchSha256", description = "热补丁预期SHA-256摘要（补丁算子必填）", required = false, defaultValue = "") String expectedPatchSha256,
			GmExecContext context) {

		boolean effectiveDryRun = dryRun || (context != null && context.isDryRun());

		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空");
		}
		String trimmedId = repairId.trim();
		String effectiveOperator = resolveEffectiveOperator(operator);
		String traceId = (context != null && context.getTraceId() != null && !context.getTraceId().isBlank())
				? context.getTraceId()
				: UUID.randomUUID().toString();

		RepairOperator builtInOp = operators.get(trimmedId);
		if (builtInOp != null) {
			return executeBuiltInOperator(builtInOp, playerId, params, reason, effectiveDryRun, effectiveOperator, kickAfterRepair, traceId);
		}

		// ==================== 热补丁算子受控执行路径（必须在切换玩家邮箱线程之前完成鉴权与租约获取） ====================
		GmResult gateFail = checkPatchExternalGate(trimmedId);
		if (gateFail != null) {
			return gateFail.withTraceId(traceId).withDryRun(effectiveDryRun);
		}

		HotRepairPatchRegistry registry = getPatchRegistry();
		HotRepairPatchRegistry.AcquireResult acq = registry.tryAcquire(trimmedId, expectedPatchSha256);
		if (!acq.isOk()) {
			return GmResult.fail(acq.getError(), acq.getMessage()).withTraceId(traceId).withDryRun(effectiveDryRun);
		}

		HotRepairPatchBundle bundle = acq.getBundle();
		PatchOperatorEntry entry = acq.getEntry();
		try {
			if (reason == null || reason.isBlank()) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空")
						.withTraceId(traceId).withDryRun(effectiveDryRun);
			}
			Map<String, Object> parsedParams;
			try {
				parsedParams = parseParams(params);
			} catch (LogicException le) {
				String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, msg).withTraceId(traceId).withDryRun(effectiveDryRun);
			}
			for (String req : entry.getRequiredParams()) {
				if (!parsedParams.containsKey(req)) {
					return GmResult.fail(ErrorMsgEnum.request_parameter_error, "缺少必填参数: " + req)
							.withTraceId(traceId).withDryRun(effectiveDryRun);
				}
			}
			if (playerId <= 0) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "热补丁算子仅支持单玩家作用域，playerId 必须大于 0: " + playerId)
						.withTraceId(traceId).withDryRun(effectiveDryRun);
			}
			if (!effectiveDryRun && !registry.isDryRunVerified(trimmedId, bundle.getSha256())) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error,
						"热补丁算子尚未通过同 SHA-256 的 DryRun 演练门禁，禁止真实执行: repairId=" + trimmedId
								+ ", sha256=" + bundle.getSha256())
						.withTraceId(traceId).withDryRun(false);
			}

			RepairOperator patchOp = wrapPatchOperator(entry);
			GmResult result;
			if (isOnlineInCurrentServer(playerId)) {
				result = executeOnlineLocal(patchOp, playerId, parsedParams, reason, effectiveDryRun,
						effectiveOperator, kickAfterRepair, traceId, bundle);
			} else {
				String remoteServerId = resolveRemoteOnlineServerId(playerId);
				if (remoteServerId != null) {
					result = executeOnlineRemoteForward(remoteServerId, patchOp, playerId, parsedParams, reason,
							effectiveDryRun, effectiveOperator, kickAfterRepair, traceId, bundle);
				} else {
					result = executeOffline(patchOp, playerId, parsedParams, reason, effectiveDryRun,
							effectiveOperator, kickAfterRepair, traceId, bundle);
				}
			}

			// 单人 DryRun 成功时在发起节点记账凭证；批量任务由 OpsRepairBatchManager 在 COMPLETED && failCount==0 时统一判定
			if (effectiveDryRun && result != null && result.isOk() && CURRENT_BATCH_ID.get() == null) {
				String executedServerId = getCurrentServerId();
				if (result.getData() instanceof Map<?, ?> dataMap && dataMap.get("executedServerId") != null) {
					executedServerId = String.valueOf(dataMap.get("executedServerId"));
				}
				boolean recorded = registry.recordDryRunVerified(bundle, trimmedId, effectiveOperator, playerId, executedServerId);
				if (result.getData() instanceof Map<?, ?> rawMap) {
					@SuppressWarnings("unchecked")
					Map<String, Object> dataMap = (Map<String, Object>) rawMap;
					dataMap.put("dryRunVerifiedRecorded", recorded);
				}
			}
			return result;
		} finally {
			registry.release(bundle);
		}
	}

	private GmResult executeBuiltInOperator(
			RepairOperator op,
			long playerId,
			String params,
			String reason,
			boolean effectiveDryRun,
			String effectiveOperator,
			boolean kickAfterRepair,
			String traceId) {

		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空");
		}
		if (effectiveDryRun && !op.supportsDryRun) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "算子 " + op.repairId + " 不支持 dryRun 演练模式");
		}

		Map<String, Object> parsedParams;
		try {
			parsedParams = parseParams(params);
		} catch (LogicException le) {
			String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, msg);
		}

		for (String req : op.requiredParams) {
			if (!parsedParams.containsKey(req)) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "缺少必填参数: " + req);
			}
		}

		// dataFix 为全局 DataFixManager 算子：允许 playerId=0，不触发单玩家离线加载或踢人
		if (isGlobalOperator(op)) {
			if (playerId < 0) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 不能为负数: " + playerId);
			}
			return executeGlobalOperator(op, playerId, parsedParams, reason, effectiveOperator, traceId);
		}

		if (playerId <= 0) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 必须大于 0: " + playerId);
		}

		if (isOnlineInCurrentServer(playerId)) {
			return executeOnlineLocal(op, playerId, parsedParams, reason, effectiveDryRun, effectiveOperator, kickAfterRepair, traceId, null);
		}

		String remoteServerId = resolveRemoteOnlineServerId(playerId);
		if (remoteServerId != null) {
			return executeOnlineRemoteForward(remoteServerId, op, playerId, parsedParams, reason, effectiveDryRun, effectiveOperator, kickAfterRepair, traceId, null);
		}

		return executeOffline(op, playerId, parsedParams, reason, effectiveDryRun, effectiveOperator, kickAfterRepair, traceId, null);
	}

	private RepairOperator wrapPatchOperator(PatchOperatorEntry entry) {
		return new RepairOperator(
				entry.getRepairId(),
				entry.getDescription(),
				entry.getRequiredParams(),
				entry.getOptionalParams(),
				true,
				entry.getAffectedModules(),
				(player, params) -> entry.getInstance().apply(player, params));
	}

	/**
	 * 跨服 RPC 宿主节点入口（内置算子专用）：仅查找内置 operators，拒绝任何热补丁 repairId；
	 * 仅查本服在线缓存执行，若玩家刚下线直接返回 player_not_online，绝不二次转发或盲转离线
	 *
	 * @param repairId 内置算子 ID
	 * @param playerId 玩家 ID
	 * @param paramsJson 入参 JSON
	 * @param reason 原因
	 * @param dryRun 是否演练
	 * @param operator 操作人
	 * @param kickAfterRepair 是否修后踢重连
	 * @param traceId 链路追踪 ID
	 * @return GmResult
	 */
	public GmResult executeOnlineRemote(
			String repairId,
			long playerId,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId) {

		String effectiveTraceId = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空").withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		RepairOperator op = operators.get(repairId.trim());
		if (op == null) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_not_exist, "未知内置具名修数算子（热补丁算子须走 executeOpsRepairWithPatch）: " + repairId)
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空").withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		if (dryRun && !op.supportsDryRun) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "算子 " + repairId + " 不支持 dryRun 演练模式").withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		Map<String, Object> parsedParams;
		try {
			parsedParams = parseParams(paramsJson);
		} catch (LogicException le) {
			String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, msg).withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		for (String req : op.requiredParams) {
			if (!parsedParams.containsKey(req)) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "缺少必填参数: " + req).withTraceId(effectiveTraceId).withDryRun(dryRun);
			}
		}

		Player onlinePlayer = getLocalOnlinePlayer(playerId);
		if (onlinePlayer == null) {
			GmResult fail = GmResult.fail(ErrorMsgEnum.player_not_online, "远端宿主节点玩家已下线: " + playerId);
			fail.withTraceId(effectiveTraceId).withDryRun(dryRun);
			return fail;
		}
		String effectiveOperator = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
		return executeOnlineLocal(op, playerId, parsedParams, reason, dryRun, effectiveOperator, kickAfterRepair, effectiveTraceId, null);
	}

	/**
	 * 跨服 RPC 宿主节点热补丁专用入口（内部 EventBus 点对点调用，不依赖 AUTHENTICATED_ROLE ThreadLocal，
	 * 强制校验 patchEnabled + tryAcquire(repairId, expectedPatchSha256) + 本服在线玩家）
	 *
	 * @param repairId 补丁算子 ID
	 * @param playerId 玩家 ID
	 * @param paramsJson 入参 JSON
	 * @param reason 修数原因
	 * @param dryRun 是否演练
	 * @param operator 操作人
	 * @param kickAfterRepair 是否修后踢重连
	 * @param traceId 链路追踪 ID
	 * @param expectedPatchSha256 预期补丁 SHA-256
	 * @return GmResult
	 */
	public GmResult executeOnlineRemoteWithPatch(
			String repairId,
			long playerId,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId,
			String expectedPatchSha256) {

		String effectiveTraceId = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			return GmResult.fail(ErrorMsgEnum.production_gm_not_allow,
					"远端节点热补丁修数开关未启用 (gm.repair.patchEnabled=false)")
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空")
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		String trimmedId = repairId.trim();
		if (isBuiltInRepairId(trimmedId)) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					"executeOpsRepairWithPatch 仅接受热补丁算子，内置算子请走 executeOpsRepair: " + trimmedId)
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空")
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}
		if (playerId <= 0) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 必须大于 0: " + playerId)
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}

		HotRepairPatchRegistry registry = getPatchRegistry();
		HotRepairPatchRegistry.AcquireResult acq = registry.tryAcquire(trimmedId, expectedPatchSha256);
		if (!acq.isOk()) {
			return GmResult.fail(acq.getError(), acq.getMessage())
					.withTraceId(effectiveTraceId).withDryRun(dryRun);
		}

		HotRepairPatchBundle bundle = acq.getBundle();
		PatchOperatorEntry entry = acq.getEntry();
		try {
			Map<String, Object> parsedParams;
			try {
				parsedParams = parseParams(paramsJson);
			} catch (LogicException le) {
				String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, msg)
						.withTraceId(effectiveTraceId).withDryRun(dryRun);
			}
			for (String req : entry.getRequiredParams()) {
				if (!parsedParams.containsKey(req)) {
					return GmResult.fail(ErrorMsgEnum.request_parameter_error, "缺少必填参数: " + req)
							.withTraceId(effectiveTraceId).withDryRun(dryRun);
				}
			}

			Player onlinePlayer = getLocalOnlinePlayer(playerId);
			if (onlinePlayer == null) {
				GmResult fail = GmResult.fail(ErrorMsgEnum.player_not_online, "远端宿主节点玩家已下线: " + playerId);
				fail.withTraceId(effectiveTraceId).withDryRun(dryRun);
				return fail;
			}
			String effectiveOperator = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
			RepairOperator patchOp = wrapPatchOperator(entry);
			return executeOnlineLocal(patchOp, playerId, parsedParams, reason, dryRun, effectiveOperator,
					kickAfterRepair, effectiveTraceId, bundle);
		} finally {
			registry.release(bundle);
		}
	}

	public GmResult submitBatch(
			String repairId,
			String playerIds,
			String params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			int throttleMs,
			boolean failFast,
			int failFastThreshold,
			GmExecContext context) {
		return submitBatch(repairId, playerIds, params, reason, dryRun, operator, kickAfterRepair,
				throttleMs, failFast, failFastThreshold, "", context);
	}

	@GmAction(name = "submitBatch", description = "异步提交受控批量修数任务（支持去重、节流与失败熔断）", security = GmSecurityTier.OPS_REPAIR, scope = GmScope.GLOBAL, dryRunSupported = true, example = "repair.submitBatch repairId=tdlv playerIds='1001,1002' params='{\"level\":10}' reason='批量修正' dryRun=true")
	public GmResult submitBatch(
			@GmParam(name = "repairId", description = "具名修数算子ID（禁止dataFix）", required = true) String repairId,
			@GmParam(name = "playerIds", description = "逗号或空白分隔的目标玩家ID列表", required = true) String playerIds,
			@GmParam(name = "params", description = "修数入参JSON", required = false, defaultValue = "{}") String params,
			@GmParam(name = "reason", description = "修数原因（必填）", required = true) String reason,
			@GmParam(name = "dryRun", description = "是否演练模式", required = false, defaultValue = "false") boolean dryRun,
			@GmParam(name = "operator", description = "操作人标识", required = false, defaultValue = "system") String operator,
			@GmParam(name = "kickAfterRepair", description = "在线真实修数落盘后是否安全踢下线", required = false, defaultValue = "false") boolean kickAfterRepair,
			@GmParam(name = "throttleMs", description = "逐人节流间隔毫秒(0-5000)", required = false, defaultValue = "100") int throttleMs,
			@GmParam(name = "failFast", description = "是否首次失败即熔断", required = false, defaultValue = "false") boolean failFast,
			@GmParam(name = "failFastThreshold", description = "连续失败熔断阈值", required = false, defaultValue = "5") int failFastThreshold,
			@GmParam(name = "expectedPatchSha256", description = "热补丁预期SHA-256摘要（补丁算子必填）", required = false, defaultValue = "") String expectedPatchSha256,
			GmExecContext context) {

		boolean effectiveDryRun = dryRun || (context != null && context.isDryRun());
		List<Long> parsedIds;
		try {
			parsedIds = OpsRepairBatchManager.parsePlayerIdsText(playerIds);
		} catch (IllegalArgumentException e) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, e.getMessage());
		}
		return OpsRepairBatchManager.getInstance().submitBatch(
				repairId,
				parsedIds,
				params,
				reason,
				effectiveDryRun,
				resolveEffectiveOperator(operator),
				kickAfterRepair,
				throttleMs,
				failFast,
				failFastThreshold,
				expectedPatchSha256);
	}

	@GmAction(name = "batchStatus", description = "查询批量修数任务执行进度与逐人结果", security = GmSecurityTier.OPS_SAFE, scope = GmScope.GLOBAL, idempotent = true, readOnly = true, example = "repair.batchStatus batchId=batch-xxxx")
	public GmResult batchStatus(
			@GmParam(name = "batchId", description = "批量任务ID", required = true) String batchId) {
		Map<String, Object> status = OpsRepairBatchManager.getInstance().getBatchStatus(batchId);
		if (status == null) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "批量修数任务不存在: " + batchId);
		}
		return GmResult.success("ok", status);
	}

	@GmAction(name = "cancelBatch", description = "主动中止在途批量修数任务", security = GmSecurityTier.OPS_REPAIR, scope = GmScope.GLOBAL, example = "repair.cancelBatch batchId=batch-xxxx")
	public GmResult cancelBatch(
			@GmParam(name = "batchId", description = "批量任务ID", required = true) String batchId,
			@GmParam(name = "operator", description = "操作人标识", required = false, defaultValue = "system") String operator) {
		Map<String, Object> status = OpsRepairBatchManager.getInstance().cancelBatch(batchId, resolveEffectiveOperator(operator));
		if (status == null) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "批量修数任务不存在: " + batchId);
		}
		return GmResult.success("已请求中止批量修数任务", status);
	}

	/**
	 * 供 OpsRepairBatchManager 在批量 DryRun 全成功结束时按当前服务的补丁注册表签发演练凭证
	 */
	boolean recordBatchPatchDryRunVerified(
			String repairId,
			String expectedPatchSha256,
			String operator,
			long samplePlayerId,
			String executedServerId) {
		if (repairId == null || repairId.isBlank() || expectedPatchSha256 == null || expectedPatchSha256.isBlank()) {
			return false;
		}
		HotRepairPatchRegistry registry = getPatchRegistry();
		HotRepairPatchBundle bundle = registry.findActiveBundleByRepairId(repairId.trim());
		if (bundle == null) {
			return false;
		}
		if (!MessageDigest.isEqual(
				expectedPatchSha256.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
				bundle.getSha256().getBytes(StandardCharsets.UTF_8))) {
			return false;
		}
		String serverId = (executedServerId != null && !executedServerId.isBlank()) ? executedServerId : getCurrentServerId();
		return registry.recordDryRunVerified(bundle, repairId.trim(), operator, samplePlayerId, serverId);
	}

	/**
	 * 写入热补丁生命周期审计记录（patch.load / patch.unload）至内存队列与 ops-repair-audit.jsonl
	 *
	 * @param traceId 链路追踪 ID
	 * @param operator 操作人
	 * @param lifecycleAction patch.load 或 patch.unload
	 * @param reason 操作原因
	 * @param patchId 补丁包 ID
	 * @param patchSha256 补丁 SHA-256
	 * @param jarFileName JAR 文件名
	 * @param params 附加参数
	 * @param ok 是否成功
	 * @param summary 摘要
	 */
	public void recordPatchLifecycleAudit(
			String traceId,
			String operator,
			String lifecycleAction,
			String reason,
			String patchId,
			String patchSha256,
			String jarFileName,
			Map<String, Object> params,
			boolean ok,
			String summary) {
		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String action = (lifecycleAction != null && !lifecycleAction.isBlank()) ? lifecycleAction.trim() : "patch.lifecycle";
		writeAudit(effectiveTrace, resolveEffectiveOperator(operator), reason, action, 0L, false, false,
				params != null ? params : Collections.emptyMap(), ok, summary, Collections.emptyList(),
				getCurrentServerId(), false, false, false, patchId, patchSha256, jarFileName);
	}

	private boolean isGlobalOperator(RepairOperator op) {
		return op != null && "dataFix".equals(op.repairId);
	}

	private GmResult executeGlobalOperator(
			RepairOperator op,
			long playerId,
			Map<String, Object> params,
			String reason,
			String operator,
			String traceId) {
		String executedServerId = getCurrentServerId();
		String summary;
		try {
			summary = op.handler.apply(null, params);
		} catch (LogicException le) {
			int code = le.getErrorCode();
			String errorName = resolveErrorName(code);
			String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
			log.warn("全局修数算子参数或业务校验失败 repairId={}, code={}, msg={}", op.repairId, code, msg);
			writeAudit(traceId, operator, reason, op.repairId, playerId, false, false, params, false, "参数/业务错误: " + msg,
					Collections.emptyList(), executedServerId, false, false, false);
			return GmResult.fail(code, errorName, "修数算子执行失败: " + msg).withTraceId(traceId).withDryRun(false);
		} catch (Throwable t) {
			log.error("全局修数算子执行异常 repairId={}", op.repairId, t);
			writeAudit(traceId, operator, reason, op.repairId, playerId, false, false, params, false, "异常: " + t.getMessage(),
					Collections.emptyList(), executedServerId, false, false, false);
			return GmResult.fail(ErrorMsgEnum.unknown, "修数算子执行失败: " + t.getMessage()).withTraceId(traceId).withDryRun(false);
		}

		writeAudit(traceId, operator, reason, op.repairId, playerId, false, false, params, true, summary,
				Collections.emptyList(), executedServerId, false, false, false);

		Map<String, Object> data = new LinkedHashMap<>();
		data.put("repairId", op.repairId);
		data.put("playerId", playerId);
		data.put("dryRun", false);
		data.put("online", false);
		data.put("globalScope", true);
		data.put("summary", summary);
		data.put("executedServerId", executedServerId);
		data.put("sandboxNotice", SANDBOX_NOTICE);
		data.put("kickAfterRepair", false);
		data.put("kickTriggered", false);
		data.put("kickOk", false);

		GmResult result = GmResult.success(summary, data);
		result.withDiff(Collections.emptyList()).withDryRun(false).withTraceId(traceId);
		return result;
	}

	private int parseIntParam(Map<String, Object> params, String key, int defaultValue, boolean required) {
		Object raw = params != null ? params.get(key) : null;
		if (raw == null) {
			if (required) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "缺少必填整数参数: " + key);
			}
			return defaultValue;
		}
		if (raw instanceof Number n) {
			return n.intValue();
		}
		String str = String.valueOf(raw).trim();
		if (str.isEmpty()) {
			if (required) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "整数参数不能为空: " + key);
			}
			return defaultValue;
		}
		try {
			return Integer.parseInt(str);
		} catch (NumberFormatException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "参数 " + key + " 必须为合法整数: " + raw);
		}
	}

	private long parseLongParam(Map<String, Object> params, String key, long defaultValue, boolean required) {
		Object raw = params != null ? params.get(key) : null;
		if (raw == null) {
			if (required) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "缺少必填长整数参数: " + key);
			}
			return defaultValue;
		}
		if (raw instanceof Number n) {
			return n.longValue();
		}
		String str = String.valueOf(raw).trim();
		if (str.isEmpty()) {
			if (required) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "长整数参数不能为空: " + key);
			}
			return defaultValue;
		}
		try {
			return Long.parseLong(str);
		} catch (NumberFormatException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "参数 " + key + " 必须为合法长整数: " + raw);
		}
	}

	private String parseStringParam(Map<String, Object> params, String key, boolean required) {
		Object raw = params != null ? params.get(key) : null;
		String val = raw != null ? String.valueOf(raw).trim() : "";
		if (required && val.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, key + " 不能为空");
		}
		return val;
	}

	private GmResult executeOnlineLocal(
			RepairOperator op,
			long playerId,
			Map<String, Object> params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId,
			HotRepairPatchBundle patchBundle) {

		Player onlinePlayer = getLocalOnlinePlayer(playerId);
		if (onlinePlayer == null) {
			return GmResult.fail(ErrorMsgEnum.player_not_online, "玩家已下线").withTraceId(traceId).withDryRun(dryRun);
		}

		Processor processor = resolveProcessor();
		if (processor != null && !GmDispatcher.isCurrentMailboxPlayer(playerId)) {
			try {
				return processor.process(playerId, () -> doExecutePlayer(
						onlinePlayer, op, params, reason, dryRun, operator, kickAfterRepair, traceId, true,
						new AtomicBoolean(false), new AtomicBoolean(false), patchBundle));
			} catch (Throwable t) {
				cn.game.core.guard.ArchitectureInvariantError invariant =
						cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("玩家虚拟线程修数触发架构不变量违背 playerId={}, repairId={}, code={}",
							playerId, op.repairId, invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.error("玩家虚拟线程修数执行异常 playerId={}, repairId={}", playerId, op.repairId, t);
				return GmResult.fail(ErrorMsgEnum.unknown, "在线修数执行异常: " + t.getMessage()).withTraceId(traceId).withDryRun(dryRun);
			}
		} else {
			return doExecutePlayer(
					onlinePlayer, op, params, reason, dryRun, operator, kickAfterRepair, traceId, true,
					new AtomicBoolean(false), new AtomicBoolean(false), patchBundle);
		}
	}

	@SuppressWarnings("unchecked")
	private GmResult executeOnlineRemoteForward(
			String remoteServerId,
			RepairOperator op,
			long playerId,
			Map<String, Object> params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId,
			HotRepairPatchBundle patchBundle) {

		String patchId = patchBundle != null ? patchBundle.getPatchId() : null;
		String patchSha256 = patchBundle != null ? patchBundle.getSha256() : null;
		String jarFileName = patchBundle != null ? patchBundle.getJarFileName() : null;
		String paramsJson = JsonUtil.toJsonString(params != null ? params : Collections.emptyMap());
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(remoteServerId);
			String json;
			if (patchBundle != null) {
				json = AsyncUtils.await(proxy.executeOpsRepairWithPatch(
						op.repairId, playerId, paramsJson, reason, dryRun, operator, kickAfterRepair, traceId, patchSha256));
			} else {
				json = AsyncUtils.await(proxy.executeOpsRepair(
						op.repairId, playerId, paramsJson, reason, dryRun, operator, kickAfterRepair, traceId));
			}
			if (json == null || json.isBlank()) {
				String errMsg = "跨服在线修数远端返回为空 remoteServerId=" + remoteServerId;
				writeAudit(traceId, operator, reason, op.repairId, playerId, true, dryRun, params, false, errMsg,
						Collections.emptyList(), remoteServerId, kickAfterRepair, false, false,
						patchId, patchSha256, jarFileName);
				return GmResult.fail(ErrorMsgEnum.unknown, errMsg).withTraceId(traceId).withDryRun(dryRun);
			}
			GmResult remoteResult = JsonUtil.parseObject(json, GmResult.class);
			if (remoteResult == null) {
				String errMsg = "跨服在线修数反序列化结果失败 remoteServerId=" + remoteServerId;
				writeAudit(traceId, operator, reason, op.repairId, playerId, true, dryRun, params, false, errMsg,
						Collections.emptyList(), remoteServerId, kickAfterRepair, false, false,
						patchId, patchSha256, jarFileName);
				return GmResult.fail(ErrorMsgEnum.unknown, errMsg).withTraceId(traceId).withDryRun(dryRun);
			}

			Map<String, Object> mergedData = new LinkedHashMap<>();
			if (remoteResult.getData() instanceof Map<?, ?> existing) {
				for (Map.Entry<?, ?> entry : existing.entrySet()) {
					mergedData.put(String.valueOf(entry.getKey()), entry.getValue());
				}
			}
			mergedData.putIfAbsent("repairId", op.repairId);
			mergedData.putIfAbsent("playerId", playerId);
			mergedData.putIfAbsent("dryRun", dryRun);
			mergedData.put("executedServerId", remoteServerId);
			mergedData.put("forwardedFromServerId", getCurrentServerId());
			mergedData.putIfAbsent("sandboxNotice", SANDBOX_NOTICE);
			if (patchBundle != null) {
				mergedData.put("patchId", patchId);
				mergedData.put("patchSha256", patchSha256);
				mergedData.put("jarFileName", jarFileName);
			}
			remoteResult.setData(mergedData);
			if (remoteResult.getTraceId() == null || remoteResult.getTraceId().isBlank()) {
				remoteResult.withTraceId(traceId);
			}
			remoteResult.withDryRun(dryRun);

			List<Map<String, Object>> diffList = remoteResult.getDiff() instanceof List<?> rawList
					? (List<Map<String, Object>>) rawList
					: Collections.emptyList();
			boolean kickTriggered = Boolean.TRUE.equals(mergedData.get("kickTriggered"));
			boolean kickOk = Boolean.TRUE.equals(mergedData.get("kickOk"));

			// 在发起方/控制台节点合并写入跨服审计摘要，避免多节点 JSONL 审计割裂
			writeAudit(remoteResult.getTraceId(), operator, reason, op.repairId, playerId, true, dryRun, params,
					remoteResult.isOk(), "[forwarded->" + remoteServerId + "] " + remoteResult.getSummary(),
					diffList, remoteServerId, kickAfterRepair, kickTriggered, kickOk,
					patchId, patchSha256, jarFileName);
			return remoteResult;
		} catch (Throwable t) {
			if (t instanceof VirtualMachineError vme) {
				throw vme;
			}
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("跨服点对点转发在线修数触发架构不变量违背 remoteServerId={}, playerId={}, repairId={}, code={}",
						remoteServerId, playerId, op.repairId, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("跨服点对点转发在线修数异常 remoteServerId={}, playerId={}, repairId={}", remoteServerId, playerId, op.repairId, t);
			String errMsg = "跨服在线修数转发失败(" + remoteServerId + "): " + t.getMessage();
			writeAudit(traceId, operator, reason, op.repairId, playerId, true, dryRun, params, false, errMsg,
					Collections.emptyList(), remoteServerId, kickAfterRepair, false, false,
					patchId, patchSha256, jarFileName);
			return GmResult.fail(ErrorMsgEnum.unknown, errMsg).withTraceId(traceId).withDryRun(dryRun);
		}
	}

	private GmResult executeOffline(
			RepairOperator op,
			long playerId,
			Map<String, Object> params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId,
			HotRepairPatchBundle patchBundle) {

		boolean locked = acquireOfflineLock(playerId);
		if (!locked) {
			return GmResult.fail(ErrorMsgEnum.unknown, "获取离线玩家并发锁冲突失败，请稍后重试: " + playerId)
					.withTraceId(traceId).withDryRun(dryRun);
		}

		boolean lockHeld = true;
		try {
			// 二次在线检查：避免在等待锁期间玩家刚好上线（本服或跨服）
			if (isOnlineInCurrentServer(playerId)) {
				releaseOfflineLock(playerId);
				lockHeld = false;
				return executeOnlineLocal(op, playerId, params, reason, dryRun, operator, kickAfterRepair, traceId, patchBundle);
			}
			String remoteServerId = resolveRemoteOnlineServerId(playerId);
			if (remoteServerId != null) {
				releaseOfflineLock(playerId);
				lockHeld = false;
				return executeOnlineRemoteForward(remoteServerId, op, playerId, params, reason, dryRun, operator, kickAfterRepair, traceId, patchBundle);
			}

			Player tempPlayer = null;
			try {
				tempPlayer = loadOfflinePlayer(playerId);
			} catch (Throwable t) {
				if (t instanceof VirtualMachineError vme) {
					throw vme;
				}
				cn.game.core.guard.ArchitectureInvariantError invariant =
						cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					throw invariant;
				}
				log.warn("离线加载玩家失败 playerId={}", playerId, t);
				OfflinePlayerInitializationFailure initFailure = findOfflineInitFailure(t);
				if (initFailure != null && initFailure.player() != null) {
					Player failedTemp = initFailure.player();
					cleanupFailedOrDryRunOfflinePlayer(playerId, failedTemp, true);
				} else if (!isPlayerLockError(t) && getLocalOnlinePlayer(playerId) == null) {
					deletePlayerServerIdRouteIfOwnedBySelf(playerId);
				}
				ErrorMsgEnum errEnum = isPlayerLockError(t) ? ErrorMsgEnum.player_lock : ErrorMsgEnum.player_not_exist;
				return GmResult.fail(errEnum, "加载离线玩家数据失败: " + t.getMessage())
						.withTraceId(traceId).withDryRun(dryRun);
			}

			if (tempPlayer == null) {
				deletePlayerServerIdRouteIfOwnedBySelf(playerId);
				return GmResult.fail(ErrorMsgEnum.player_not_exist, "离线玩家不存在: " + playerId)
						.withTraceId(traceId).withDryRun(dryRun);
			}

			final Player finalTempPlayer = tempPlayer;
			AtomicBoolean saveAttempted = new AtomicBoolean(false);
			AtomicBoolean saveSucceeded = new AtomicBoolean(false);
			try {
				Processor processor = resolveProcessor();
				if (processor != null && !GmDispatcher.isCurrentMailboxPlayer(playerId)) {
					return processor.process(playerId, () -> doExecutePlayer(
							finalTempPlayer, op, params, reason, dryRun, operator, false, traceId, false,
							saveAttempted, saveSucceeded, patchBundle));
				} else {
					return doExecutePlayer(
							finalTempPlayer, op, params, reason, dryRun, operator, false, traceId, false,
							saveAttempted, saveSucceeded, patchBundle);
				}
			} catch (Throwable t) {
				if (t instanceof VirtualMachineError vme) {
					throw vme;
				}
				cn.game.core.guard.ArchitectureInvariantError invariant =
						cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("离线修数邮箱执行触发架构不变量违背 playerId={}, repairId={}, code={}",
							playerId, op.repairId, invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.error("离线修数邮箱执行异常 playerId={}, repairId={}", playerId, op.repairId, t);
				return GmResult.fail(ErrorMsgEnum.unknown, "离线修数执行异常: " + t.getMessage())
						.withTraceId(traceId).withDryRun(dryRun);
			} finally {
				boolean canDiscardUnpersisted = dryRun || !saveSucceeded.get();
				cleanupFailedOrDryRunOfflinePlayer(playerId, finalTempPlayer, canDiscardUnpersisted);
			}
		} finally {
			if (lockHeld) {
				releaseOfflineLock(playerId);
				lockHeld = false;
			}
		}
	}

	private void cleanupFailedOrDryRunOfflinePlayer(long playerId, Player tempPlayer, boolean canDiscardUnpersisted) {
		try {
			if (canDiscardUnpersisted) {
				clearUnpersistedOfflineTempDirty(playerId, tempPlayer);
			}
			boolean cleared = clearOfflinePlayer(tempPlayer);
			if (cleared) {
				deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			} else {
				log.error("离线修数清理临时玩家实例返回 false（存在未决保存或对象身份变化），保留内存对象与 PLAYER_SERVER_ID 路由键 playerId={}", playerId);
			}
		} catch (Throwable t) {
			log.error("离线玩家临时实例清理异常 playerId={}", playerId, t);
		}
	}

	private GmResult doExecutePlayer(
			Player player,
			RepairOperator op,
			Map<String, Object> params,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			String traceId,
			boolean isOnline,
			AtomicBoolean saveAttemptedOut,
			AtomicBoolean saveSucceededOut,
			HotRepairPatchBundle patchBundle) {

		long playerId = player.getPlayerId();
		String executedServerId = getCurrentServerId();
		String patchId = patchBundle != null ? patchBundle.getPatchId() : null;
		String patchSha256 = patchBundle != null ? patchBundle.getSha256() : null;
		String jarFileName = patchBundle != null ? patchBundle.getJarFileName() : null;
		Player target = player;

		// 采集前状态快照
		Map<String, Object> beforeState = captureStateSnapshot(player, op.affectedModules);

		if (dryRun && isOnline) {
			// 在线演练：构造沙箱隔离克隆
			target = cloneSandboxPlayer(player);
		}

		String summary;
		List<Map<String, Object>> diff;
		try {
			final Player finalTarget = target;
			if (dryRun) {
				boolean prevMuted = SandboxExecutionGuard.isSandboxThreadMuted();
				SandboxExecutionGuard.setSandboxThreadMuted(true);
				try {
					summary = op.handler.apply(finalTarget, params);
				} finally {
					SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
				}
			} else {
				summary = PlayerWriteGuard.call(finalTarget, () -> {
					try {
						return op.handler.apply(finalTarget, params);
					} catch (Exception e) {
						if (e instanceof RuntimeException re) {
							throw re;
						}
						throw new RuntimeException(e);
					}
				});
			}
		} catch (LogicException le) {
			int code = le.getErrorCode();
			String errorName = resolveErrorName(code);
			String msg = le.getErrorMessage() != null && !le.getErrorMessage().isEmpty() ? le.getErrorMessage() : le.getMessage();
			log.warn("修数算子参数或业务校验失败 repairId={}, playerId={}, code={}, msg={}", op.repairId, playerId, code, msg);
			writeAudit(traceId, operator, reason, op.repairId, playerId, isOnline, dryRun, params, false, "参数/业务错误: " + msg,
					Collections.emptyList(), executedServerId, kickAfterRepair, false, false,
					patchId, patchSha256, jarFileName);
			return GmResult.fail(code, errorName, "修数算子执行失败: " + msg).withTraceId(traceId).withDryRun(dryRun);
		} catch (Throwable t) {
			if (t instanceof VirtualMachineError vme) {
				throw vme;
			}
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("修数算子执行触发架构不变量违背 repairId={}, playerId={}, code={}",
						op.repairId, playerId, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("修数算子执行业务异常 repairId={}, playerId={}", op.repairId, playerId, t);
			writeAudit(traceId, operator, reason, op.repairId, playerId, isOnline, dryRun, params, false, "异常: " + t.getMessage(),
					Collections.emptyList(), executedServerId, kickAfterRepair, false, false,
					patchId, patchSha256, jarFileName);
			return GmResult.fail(ErrorMsgEnum.unknown, "修数算子执行失败: " + t.getMessage()).withTraceId(traceId).withDryRun(dryRun);
		}

		// 采集后状态快照
		Map<String, Object> afterState = captureStateSnapshot(target, op.affectedModules);
		diff = computeStateDiff(beforeState, afterState);

		boolean saveSucceeded = false;
		if (!dryRun) {
			saveAttemptedOut.set(true);
			try {
				persistPlayerCache(playerId);
				persistSimplePlayer(target);
				saveSucceeded = true;
				saveSucceededOut.set(true);
			} catch (Throwable t) {
				if (GmSecurityPolicy.currentRunMode().isProduction()) {
					log.error("生产修数完成落盘持久化失败 playerId={}, repairId={}", playerId, op.repairId, t);
					writeAudit(traceId, operator, reason, op.repairId, playerId, isOnline, dryRun, params, false,
							"落盘失败: " + t.getMessage(), diff, executedServerId, kickAfterRepair, false, false,
							patchId, patchSha256, jarFileName);
					return GmResult.fail(ErrorMsgEnum.unknown, "修数落盘持久化失败: " + t.getMessage())
							.withDiff(diff).withDryRun(dryRun).withTraceId(traceId);
				} else {
					log.warn("非生产环境持久化保存降级忽略（不触发修后踢人） playerId={}, repairId={}", playerId, op.repairId, t);
				}
			}
		}

		boolean kickTriggered = false;
		boolean kickOk = false;
		String kickError = null;
		if (!dryRun && isOnline && kickAfterRepair && saveSucceeded) {
			kickTriggered = true;
			try {
				performPostRepairKick(playerId);
				kickOk = true;
			} catch (Throwable t) {
				kickOk = false;
				kickError = t.getMessage();
				log.error("修数落盘成功但修后安全踢下线失败 playerId={}, repairId={}", playerId, op.repairId, t);
			}
		}

		writeAudit(traceId, operator, reason, op.repairId, playerId, isOnline, dryRun, params, true, summary, diff,
				executedServerId, kickAfterRepair, kickTriggered, kickOk,
				patchId, patchSha256, jarFileName);

		Map<String, Object> data = new LinkedHashMap<>();
		data.put("repairId", op.repairId);
		data.put("playerId", playerId);
		data.put("dryRun", dryRun);
		data.put("online", isOnline);
		data.put("summary", summary);
		data.put("executedServerId", executedServerId);
		data.put("sandboxNotice", SANDBOX_NOTICE);
		data.put("kickAfterRepair", kickAfterRepair);
		data.put("kickTriggered", kickTriggered);
		data.put("kickOk", kickOk);
		if (kickError != null) {
			data.put("kickError", kickError);
		}
		if (patchBundle != null) {
			data.put("patchId", patchId);
			data.put("patchSha256", patchSha256);
			data.put("jarFileName", jarFileName);
		}

		GmResult result = GmResult.success(summary, data);
		result.withDiff(diff).withDryRun(dryRun).withTraceId(traceId);
		return result;
	}

	private Map<String, Object> captureStateSnapshot(Player player, List<String> affectedModules) {
		Map<String, Object> snapshot = new LinkedHashMap<>();
		if (player == null) {
			return snapshot;
		}
		PlayerData data = player.getData();
		if (data != null) {
			snapshot.put("PlayerData.level", data.getLevel());
			snapshot.put("PlayerData.fightPower", data.getFightPower());
		}
		CurrencyModule curMod = player.getCurrencyModule();
		if (curMod != null) {
			snapshot.put("CurrencyModule.gold", curMod.getCount(Asset.gold.ID));
			snapshot.put("CurrencyModule.diamond", curMod.getCount(Asset.diamond.ID));
		}
		DevelopModule dev = player.getDevelopModule();
		if (dev != null) {
			snapshot.put("DevelopModule.heavenlyDaoLevel", dev.getHeavenlyDaoLevel());
		}
		if (player.getModules() != null) {
			for (Map.Entry<String, BasePlayerModule> entry : player.getModules().entrySet()) {
				BasePlayerModule module = entry.getValue();
				if (module != null && (affectedModules.isEmpty() || affectedModules.contains(module.getClass().getSimpleName()))) {
					try {
						Object inspected = module.inspectState();
						snapshot.put(module.getClass().getSimpleName(), inspected);
					} catch (Throwable ignored) {
					}
				}
			}
		}
		return snapshot;
	}

	public List<Map<String, Object>> computeStateDiff(Map<String, Object> before, Map<String, Object> after) {
		return GmStateDiffUtil.computeFlatDiff(before, after);
	}

	private Player cloneSandboxPlayer(Player original) {
		try {
			PlayerData copyData = new PlayerData();
			ObjUtil.setDefaultValue(copyData);
			PlayerData src = original.getData();
			if (src != null) {
				copyData.setPlayerId(src.getPlayerId());
				copyData.setUid(src.getUid());
				copyData.setChannelId(src.getChannelId());
				copyData.setDeviceId(src.getDeviceId());
				copyData.setAccountId(src.getAccountId());
				copyData.setIsGm(src.getIsGm());
				copyData.setServerId(src.getServerId());
				copyData.setGender(src.getGender());
				copyData.setName(src.getName());
				copyData.setRegion(src.getRegion());
				copyData.setExp(src.getExp());
				copyData.setLevel(src.getLevel());
				copyData.setVipExpTotal(src.getVipExpTotal());
				copyData.setVipLevel(src.getVipLevel());
				copyData.setFightPower(src.getFightPower());
				copyData.setHead(src.getHead());
				copyData.setHeadFrame(src.getHeadFrame());
				copyData.setImage(src.getImage());
				copyData.setChatBox(src.getChatBox());
				copyData.setCreateDate(src.getCreateDate());
				copyData.setLoginDate(src.getLoginDate());
				copyData.setOfflineTime(src.getOfflineTime());
				copyData.setRefreshMonth(src.getRefreshMonth());
				copyData.setRefreshWeek(src.getRefreshWeek());
				copyData.setRefreshDay(src.getRefreshDay());
				copyData.setRefreshFiveDay(src.getRefreshFiveDay());
				copyData.setTitle(src.getTitle());
				copyData.setUnionId(src.getUnionId());
				copyData.setUnionName(src.getUnionName());
				copyData.setCombat(src.getCombat());
				copyData.setDay(src.getDay());
				copyData.setGameTime(src.getGameTime());
			}
			Player sandbox = new Player(copyData);
			sandbox.setOnline(false);

			if (original.getModules() != null) {
				byte[] compressed = CborSnappyUtil.compress(original.getModules());
				Map<String, BasePlayerModule> restored = CborSnappyUtil.decompress(compressed, new TypeReference<Map<String, BasePlayerModule>>() {});
				if (restored != null) {
					for (BasePlayerModule module : restored.values()) {
						if (module != null) {
							module.initDefault(sandbox);
						}
					}
					sandbox.getModules().putAll(restored);
					sandbox.initModule(new HashMap<>(restored));
				}
			}
			return sandbox;
		} catch (Throwable t) {
			log.error("构建沙箱内存克隆失败，终止修数演练 playerId={}", original.getPlayerId(), t);
			throw new LogicException(ErrorMsgEnum.unknown.getId(), "构建沙箱内存克隆失败，终止修数演练: " + t.getMessage());
		}
	}

	@GmAction(name = "auditLog", description = "查询修数审计日志", security = GmSecurityTier.OPS_SAFE, scope = GmScope.GLOBAL, idempotent = true, readOnly = true, example = "repair.auditLog playerId=1001 limit=20")
	public List<Map<String, Object>> auditLog(
			@GmParam(name = "playerId", description = "玩家ID过滤（0表示不过滤）", defaultValue = "0") long playerId,
			@GmParam(name = "limit", description = "返回条数限制", defaultValue = "50") int limit) {

		int max = Math.min(Math.max(limit, 1), 200);
		List<Map<String, Object>> result = new ArrayList<>();
		for (Map<String, Object> logEntry : inMemoryAuditLogs) {
			if (playerId > 0) {
				Object pidObj = logEntry.get("playerId");
				if (pidObj instanceof Number num && num.longValue() != playerId) {
					continue;
				}
			}
			result.add(logEntry);
			if (result.size() >= max) {
				break;
			}
		}
		return result;
	}

	@GmAction(name = "rescan", description = "热更重扫并更新动作注册表与Schema", security = GmSecurityTier.OPS_REPAIR, scope = GmScope.GLOBAL, aliases = {"gm.hotReloadScan"}, example = "repair.rescan")
	public GmResult rescan() {
		long startNs = System.nanoTime();
		GmDispatcher.getInstance().rescan();
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
		int actionCount = GmDispatcher.getInstance().getSchemaCatalog(GmSecurityPolicy.currentRunMode()).getActions().size();
		int groupCount = GmDispatcher.getInstance().getSchemaCatalog(GmSecurityPolicy.currentRunMode()).getGroups().size();

		Map<String, Object> data = new LinkedHashMap<>();
		data.put("actionCount", actionCount);
		data.put("groupCount", groupCount);
		data.put("elapsedMs", elapsedMs);

		writeAudit(UUID.randomUUID().toString(), resolveEffectiveOperator(null), "热更重扫", "rescan", 0, false, false,
				Collections.emptyMap(), true, "重扫动作数: " + actionCount, Collections.emptyList(),
				getCurrentServerId(), false, false, false);

		return GmResult.success("热更重扫完成", data);
	}

	private void writeAudit(
			String traceId,
			String operator,
			String reason,
			String repairId,
			long playerId,
			boolean online,
			boolean dryRun,
			Map<String, Object> params,
			boolean ok,
			String summary,
			List<Map<String, Object>> diff,
			String executedServerId,
			boolean kickAfterRepair,
			boolean kickTriggered,
			boolean kickOk) {
		writeAudit(traceId, operator, reason, repairId, playerId, online, dryRun, params, ok, summary, diff,
				executedServerId, kickAfterRepair, kickTriggered, kickOk, null, null, null);
	}

	private void writeAudit(
			String traceId,
			String operator,
			String reason,
			String repairId,
			long playerId,
			boolean online,
			boolean dryRun,
			Map<String, Object> params,
			boolean ok,
			String summary,
			List<Map<String, Object>> diff,
			String executedServerId,
			boolean kickAfterRepair,
			boolean kickTriggered,
			boolean kickOk,
			String patchId,
			String patchSha256,
			String jarFileName) {

		Map<String, Object> entry = new LinkedHashMap<>();
		entry.put("timestamp", DateUtil.nowDateTime().format(DateUtil.formatter));
		entry.put("traceId", traceId);
		String batchId = CURRENT_BATCH_ID.get();
		if (batchId != null && !batchId.isBlank()) {
			entry.put("batchId", batchId);
		}
		entry.put("runMode", GmSecurityPolicy.currentRunMode().name());
		entry.put("executedServerId", executedServerId != null ? executedServerId : "");
		entry.put("operator", operator != null ? operator : "system");
		entry.put("reason", reason != null ? reason : "");
		entry.put("actionName", "repair." + repairId);
		entry.put("repairId", repairId);
		if (patchId != null && !patchId.isBlank()) {
			entry.put("patchId", patchId);
		}
		if (patchSha256 != null && !patchSha256.isBlank()) {
			entry.put("patchSha256", patchSha256);
		}
		if (jarFileName != null && !jarFileName.isBlank()) {
			entry.put("jarFileName", jarFileName);
		}
		entry.put("playerId", playerId);
		entry.put("online", online);
		entry.put("dryRun", dryRun);
		entry.put("kickAfterRepair", kickAfterRepair);
		entry.put("kickTriggered", kickTriggered);
		entry.put("kickOk", kickOk);
		entry.put("params", params != null ? params : Collections.emptyMap());
		entry.put("ok", ok);
		entry.put("summary", summary != null ? summary : "");
		entry.put("diff", diff != null ? diff : Collections.emptyList());

		inMemoryAuditLogs.addFirst(entry);
		while (inMemoryAuditLogs.size() > MAX_IN_MEMORY_AUDIT_LOGS) {
			inMemoryAuditLogs.pollLast();
		}

		auditFileLock.lock();
		try {
			Path auditPath = resolveAuditFilePath();
			String line = JsonUtil.toJsonString(entry) + System.lineSeparator();
			Files.writeString(auditPath, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (Throwable t) {
			log.error("写入修数审计日志文件失败 path={}", resolveAuditFilePath(), t);
		} finally {
			auditFileLock.unlock();
		}
	}

	public boolean acquireOfflineLock(long playerId) {
		ReentrantLock memLock = processLocks.computeIfAbsent(playerId, k -> new ReentrantLock());
		boolean memAcquired = false;
		try {
			memAcquired = memLock.tryLock(5, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
		if (!memAcquired) {
			return false;
		}
		try {
			RLock lock = acquireDistributedOfflineLock(playerId, true);
			if (lock != null) {
				redissonLocks.put(playerId, lock);
				return true;
			} else {
				memLock.unlock();
				return false;
			}
		} catch (Throwable t) {
			if (GmSecurityPolicy.currentRunMode().isProduction() || isRedisInitialized()) {
				log.error("获取修数分布式锁异常，生产/Redis可用环境拒绝降级单机锁(Fail-Closed) playerId={}", playerId, t);
				memLock.unlock();
				return false;
			}
			log.warn("非生产无 Redis 本地环境获取修数分布式锁异常，回退使用进程锁 playerId={}", playerId, t);
			return true;
		}
	}

	public boolean tryAcquireOfflineLockOnly(long playerId) {
		ReentrantLock memLock = processLocks.computeIfAbsent(playerId, k -> new ReentrantLock());
		if (!memLock.tryLock()) {
			return false;
		}
		try {
			RLock lock = acquireDistributedOfflineLock(playerId, false);
			if (lock != null) {
				redissonLocks.put(playerId, lock);
				return true;
			} else {
				memLock.unlock();
				return false;
			}
		} catch (Throwable t) {
			if (GmSecurityPolicy.currentRunMode().isProduction() || isRedisInitialized()) {
				log.error("尝试获取修数分布式锁异常，生产/Redis可用环境拒绝降级单机锁(Fail-Closed) playerId={}", playerId, t);
				memLock.unlock();
				return false;
			}
			log.warn("非生产无 Redis 本地环境尝试获取修数分布式锁异常，回退使用进程锁 playerId={}", playerId, t);
			return true;
		}
	}

	public void releaseOfflineLock(long playerId) {
		redissonLocks.computeIfPresent(playerId, (k, lock) -> {
			try {
				if (lock.isHeldByCurrentThread()) {
					LockUtil.unlock(lock);
					return null;
				}
			} catch (Throwable t) {
				log.warn("释放修数分布式锁异常 playerId={}", playerId, t);
				return null;
			}
			return lock;
		});
		ReentrantLock memLock = processLocks.get(playerId);
		if (memLock != null && memLock.isHeldByCurrentThread()) {
			memLock.unlock();
		}
	}

	private Map<String, Object> parseParams(String paramsJson) {
		if (paramsJson == null || paramsJson.isBlank()) {
			return new HashMap<>();
		}
		try {
			Map<String, Object> parsed = JsonUtil.parseObject(paramsJson, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "params JSON 格式错误: 解析结果为 null");
			}
			return parsed;
		} catch (LogicException le) {
			throw le;
		} catch (Throwable t) {
			log.warn("修数入参解析JSON异常 raw={}", paramsJson, t);
			throw new LogicException(ErrorMsgEnum.request_parameter_error.ID, "params JSON 格式错误: " + t.getMessage());
		}
	}

	private String resolveErrorName(int code) {
		for (ErrorMsgEnum item : ErrorMsgEnum.values()) {
			if (item.getId() == code) {
				return item.name();
			}
		}
		return String.valueOf(code);
	}

	private OfflinePlayerInitializationFailure findOfflineInitFailure(Throwable t) {
		Throwable cur = t;
		for (int i = 0; i < 16 && cur != null; i++) {
			if (cur instanceof OfflinePlayerInitializationFailure fail) {
				return fail;
			}
			cur = cur.getCause();
		}
		return null;
	}

	private boolean isPlayerLockError(Throwable t) {
		String lockCode = String.valueOf(ErrorMsgEnum.player_lock.getId());
		Throwable cur = t;
		for (int i = 0; i < 16 && cur != null; i++) {
			if (cur instanceof LogicException le && le.getErrorCode() == ErrorMsgEnum.player_lock.getId()) {
				return true;
			}
			if (cur.getMessage() != null && cur.getMessage().trim().equals(lockCode)) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	// ==================== 受保护测试接缝（避免单测强依赖外部 Redis/DB/RPC） ====================

	protected HotRepairPatchRegistry getPatchRegistry() {
		return HotRepairPatchRegistry.getInstance();
	}

	protected String getCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return sid != null ? sid : "";
		} catch (Throwable t) {
			return "";
		}
	}

	protected boolean isOnlineInCurrentServer(long playerId) {
		return PlayerManager.getInstance().isOnlineInCurrentServer(playerId);
	}

	protected Player getLocalOnlinePlayer(long playerId) {
		return PlayerManager.getInstance().getPlayer(playerId);
	}

	protected String getPlayerServerId(long playerId) {
		try {
			return PlayerManager.getInstance().getServerId(playerId);
		} catch (Throwable t) {
			if (!GmSecurityPolicy.currentRunMode().isProduction()) {
				log.debug("非生产环境读取跨服路由 serverId 降级为空 playerId={}", playerId, t);
				return "";
			}
			throw t;
		}
	}

	protected String resolveRemoteOnlineServerId(long playerId) {
		String serverId = getPlayerServerId(playerId);
		if (serverId == null || serverId.isBlank()) {
			return null;
		}
		String trimmed = serverId.trim();
		String current = getCurrentServerId();
		if (current != null && !current.isBlank() && trimmed.equals(current)) {
			return null;
		}
		return trimmed;
	}

	protected GameServerInterface getRemoteGameServerProxy(String serverId) {
		return ServerHelper.getGameServerProxy(serverId);
	}

	protected Processor resolveProcessor() {
		try {
			if (cn.game.util.SpringContextLoader.getContext() != null) {
				return ServerContext.getInstance().getProcessor();
			}
		} catch (Throwable ignored) {
		}
		return null;
	}

	protected boolean isRedisInitialized() {
		try {
			return RedisUtil.getRedis() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	protected RLock acquireDistributedOfflineLock(long playerId, boolean wait) throws Exception {
		if (wait) {
			return LockUtil.tryLockSync("lock:repair:" + playerId);
		}
		return LockUtil.tryLockNoWait(30, "lock:repair:" + playerId);
	}

	protected Player loadOfflinePlayer(long playerId) throws Exception {
		return AsyncUtils.await(PlayerHelper.loadPlayerFromDb(playerId));
	}

	protected boolean clearUnpersistedOfflineTempDirty(long playerId, Player tempPlayer) {
		return PlayerSaveCoordinator.shared().clearUnpersistedOfflineTempDirty(playerId, tempPlayer);
	}

	protected boolean clearOfflinePlayer(Player tempPlayer) {
		return PlayerHelper.clearPlayer(tempPlayer);
	}

	protected void deletePlayerServerIdRoute(long playerId) {
		if (!isRedisInitialized()) {
			return;
		}
		try {
			RedisUtil.delete(CacheType.PLAYER_SERVER_ID.key(playerId));
		} catch (Throwable t) {
			log.warn("清理离线玩家 Redis 路由键 PLAYER_SERVER_ID 异常 playerId={}", playerId, t);
		}
	}

	protected void deletePlayerServerIdRouteIfOwnedBySelf(long playerId) {
		if (!isRedisInitialized()) {
			return;
		}
		try {
			String currentServerId = getCurrentServerId();
			if (currentServerId == null || currentServerId.isBlank()) {
				return;
			}
			cn.game.util.LuaScriptUtil.deleteIfMatchDefaultCodec(CacheType.PLAYER_SERVER_ID.key(playerId), currentServerId);
		} catch (Throwable t) {
			log.warn("按本服归属原子清理离线玩家 Redis 路由键异常 playerId={}", playerId, t);
		}
	}

	protected void persistPlayerCache(long playerId) {
		AsyncUtils.await(io.vertx.core.Future.all(PlayerHelper.saveClientCache(playerId), cn.game.games.util.DAO.flushAsync(playerId)));
	}

	protected void persistSimplePlayer(Player player) {
		AsyncUtils.await(PlayerHelper.saveSimplePlayerToRedis(player));
	}

	protected void performPostRepairKick(long playerId) {
		GameClient client = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (client != null) {
			AsyncUtils.await(GameClientManager.getInstance().logout(client, LogoutType.GMKick));
		} else if (PlayerManager.getInstance().getPlayer(playerId) != null) {
			AsyncUtils.await(GameClientManager.getInstance().logout(playerId, LogoutType.GMKick));
		}
	}

	@FunctionalInterface
	public interface RepairHandler {
		String apply(Player player, Map<String, Object> params) throws Exception;
	}

	public static class RepairOperator {
		public final String repairId;
		public final String description;
		public final List<String> requiredParams;
		public final List<String> optionalParams;
		public final boolean supportsDryRun;
		public final List<String> affectedModules;
		public final Map<String, Object> uiSchema;
		public final RepairHandler handler;

		public RepairOperator(String repairId, String description, List<String> requiredParams, List<String> optionalParams, boolean supportsDryRun, List<String> affectedModules, RepairHandler handler) {
			this(repairId, description, requiredParams, optionalParams, supportsDryRun, affectedModules, Collections.emptyMap(), handler);
		}

		public RepairOperator(String repairId, String description, List<String> requiredParams, List<String> optionalParams, boolean supportsDryRun, List<String> affectedModules, Map<String, Object> uiSchema, RepairHandler handler) {
			this.repairId = repairId;
			this.description = description;
			this.requiredParams = requiredParams;
			this.optionalParams = optionalParams;
			this.supportsDryRun = supportsDryRun;
			this.affectedModules = affectedModules;
			this.uiSchema = uiSchema != null ? uiSchema : Collections.emptyMap();
			this.handler = handler;
		}
	}
}
