package cn.game.games.net.game.gm.command;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import cn.game.core.base.ServerContext;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.process.Processor;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.guard.PlayerFlightRecorder;
import cn.game.games.core.guard.PlayerFlightRecorder.AnomalyFlightDump;
import cn.game.games.core.guard.PlayerFlightRecorder.FlightFrame;
import cn.game.games.core.guard.ProductionAssetFuse;
import cn.game.games.core.guard.ProductionAssetFuse.FuseMode;
import cn.game.games.core.guard.ProductionAssetFuse.ThresholdRule;
import cn.game.games.net.game.gm.AbstractGm;
import cn.game.games.net.game.gm.GmAction;
import cn.game.games.net.game.gm.GmGroup;
import cn.game.games.net.game.gm.GmParam;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmScope;
import cn.game.games.net.game.gm.GmSecurityTier;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerHelper.DirtyExceptionSelfHealMode;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.DAO;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.CborSnappyUtil;
import cn.game.util.SpringContextLoader;
import io.vertx.core.Future;

/**
 * 生产运行期安全守卫、飞行记录仪导出、资产熔断调参与脏内存冻结自愈 GM 运维控制面。
 * <p>
 * 全部动作统一采用 {@link GmScope#GLOBAL} 作用域，避免被目标玩家已激活的 {@code WRITE_PROTECTED}（{@code ANOMALY_FROZEN}）门禁反锁，
 * 且不会因只读排查误触发离线玩家加载；涉及在线驻留玩家内存恢复的操作自动通过 {@link PlayerHelper#submitRecovery} 切入目标玩家串行邮箱执行。
 * </p>
 *
 * @author shuyongqiang
 */
@Component
@GmGroup(name = "guard", description = "运行期资产熔断、飞行记录导出与异常冻结自愈运维指令")
public class GuardOpsGm extends AbstractGm {

	private static final Logger log = LoggerFactory.getLogger(GuardOpsGm.class);

	@GmAction(
			name = "status",
			description = "查询运行期飞行记录仪、资产异常熔断器、脏实例自愈模式及可选目标玩家隔离状态",
			security = GmSecurityTier.OPS_SAFE,
			scope = GmScope.GLOBAL,
			idempotent = true,
			readOnly = true,
			example = "guard.status targetPlayerId=0")
	public GmResult status(
			@GmParam(description = "可选目标玩家ID(大于0时附带该玩家保存通道与飞行记录摘要)", required = false, defaultValue = "0") long targetPlayerId) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("flightRecorderEnabled", PlayerFlightRecorder.isEnabled());
		data.put("activeFlightBuffers", PlayerFlightRecorder.getActiveBufferCount());
		data.put("preservedAnomalyDumps", PlayerFlightRecorder.getPreservedAnomalyDumpCount());
		data.put("assetFuseMode", ProductionAssetFuse.getMode().name());
		data.put("assetFuseTotalTrips", ProductionAssetFuse.getTotalTripCount());
		data.put("trackedAssetWindows", ProductionAssetFuse.getTrackedPlayerWindowCount());
		data.put("customAssetThresholds", formatCustomThresholds(ProductionAssetFuse.snapshotCustomThresholds()));
		data.put("dirtySelfHealMode", PlayerHelper.getDirtySelfHealMode().name());

		if (targetPlayerId > 0L) {
			Map<String, Object> playerView = new LinkedHashMap<>();
			Player resident = PlayerManager.getInstance().getPlayer(targetPlayerId);
			PlayerSaveCoordinator.Status saveStatus = PlayerSaveCoordinator.shared().status(targetPlayerId);
			List<FlightFrame> frames = PlayerFlightRecorder.getRecentFrames(targetPlayerId);
			AnomalyFlightDump preserved = PlayerFlightRecorder.getPreservedAnomalySnapshot(targetPlayerId);
			playerView.put("targetPlayerId", targetPlayerId);
			playerView.put("onlineResident", resident != null);
			playerView.put("saveStatus", saveStatus);
			playerView.put("recentFlightFrameCount", frames.size());
			playerView.put("hasPreservedAnomalyDump", preserved != null);
			if (preserved != null) {
				playerView.put("preservedTriggerReason", preserved.triggerReason());
				playerView.put("preservedDumpedAtMs", preserved.dumpedAtMs());
				playerView.put("preservedFrameCount", preserved.frames() != null ? preserved.frames().size() : 0);
			}
			data.put("player", playerView);
		}
		return GmResult.success("运行期安全守卫状态查询成功", data);
	}

	private static boolean isRoleDenied(GmRole callerRole, GmRole required) {
		if (cn.game.games.net.game.gm.GmSecurityPolicy.currentRunMode().isProduction()) {
			return callerRole == null || !callerRole.atLeast(required);
		}
		return callerRole != null && !callerRole.atLeast(required);
	}

	@GmAction(
			name = "flightexport",
			description = "导出指定玩家最近32包飞行记录重放JSON包(支持已下线或已被驱逐玩家的固化案发现场；includeModules=true需REPAIR/ADMIN权限)",
			security = GmSecurityTier.OPS_SAFE,
			scope = GmScope.GLOBAL,
			idempotent = true,
			readOnly = true,
			example = "guard.flightexport targetPlayerId=10001 includeModules=false reason=OPS_DIAGNOSE")
	public GmResult flightexport(
			@GmParam(description = "目标玩家ID") long targetPlayerId,
			@GmParam(description = "是否一并抓取在线驻留玩家的CBOR模块快照(默认false，传true需REPAIR/ADMIN权限)", required = false, defaultValue = "false") boolean includeModules,
			@GmParam(description = "导出原因标识", required = false, defaultValue = "OPS_GM_EXPORT") String reason) {
		if (targetPlayerId <= 0L) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "targetPlayerId 必须大于 0");
		}
		if (includeModules) {
			GmRole callerRole = OpsRepairService.getAuthenticatedRole();
			if (isRoleDenied(callerRole, GmRole.REPAIR)) {
				return GmResult.fail(ErrorMsgEnum.gm_not,
						"guard.flightexport 传 includeModules=true 抓取玩家完整模块快照要求 REPAIR 或 ADMIN 角色权限，当前角色="
								+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
			}
		}
		byte[] baseCbor = null;
		if (includeModules) {
			Player resident = PlayerManager.getInstance().getPlayer(targetPlayerId);
			if (resident != null) {
				try {
					baseCbor = executeOnPlayerMailboxOrInline(targetPlayerId, () -> {
					Player current = PlayerManager.getInstance().getPlayer(targetPlayerId);
					if (current == null) {
						return null;
					}
					try {
						return MailboxExecutionScope.callWithExemption(
								ExemptionReason.SAVE_SNAPSHOT,
								() -> CborSnappyUtil.compress(current.getModules()));
					} catch (RuntimeException e) {
						throw e;
					} catch (Exception e) {
						log.warn("运维导出飞行记录时压缩在线玩家模块快照异常 playerId={}", targetPlayerId, e);
						throw new IllegalStateException("压缩在线玩家模块快照失败 playerId=" + targetPlayerId, e);
					}
					});
				} catch (GuardMailboxDispatchRejectedException rejected) {
					return GmResult.fail(ErrorMsgEnum.gm_cmd_param, rejected.getMessage());
				}
			}
		}
		// 单次原子采集帧快照与来源标识，确保返回的 frameCount / fromPreservedAnomalyDump 与 bundleJson 100% 一致
		PlayerFlightRecorder.RecentFramesSnapshot snap = PlayerFlightRecorder.snapshotRecentFrames(targetPlayerId);
		AnomalyFlightDump preserved = snap.preservedDump();
		String effectiveReason = (reason != null && !reason.isBlank())
				? reason.trim()
				: (preserved != null ? preserved.triggerReason() : "OPS_GM_EXPORT");
		String bundleJson = PlayerFlightRecorder.exportBundleJsonFromFrames(
				targetPlayerId, effectiveReason, null, baseCbor, snap.frames());
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("targetPlayerId", targetPlayerId);
		data.put("frameCount", snap.frames().size());
		data.put("fromPreservedAnomalyDump", snap.fromPreservedAnomalyDump());
		data.put("hasPreservedAnomalyDump", preserved != null);
		data.put("includedCborModuleBytes", baseCbor != null ? baseCbor.length : 0);
		data.put("bundleJson", bundleJson);
		return GmResult.success("导出玩家飞行记录重放包成功", data);
	}

	@GmAction(
			name = "fusemode",
			description = "在线切换生产纳米资产熔断器模式(FREEZE_AND_ALERT / ALERT_ONLY / OFF；仅限ADMIN角色)",
			security = GmSecurityTier.OPS_REPAIR,
			scope = GmScope.GLOBAL,
			idempotent = true,
			sideEffects = "即时修改当前进程资产熔断拦截策略",
			example = "guard.fusemode mode=ALERT_ONLY")
	public GmResult fusemode(
			@GmParam(description = "目标熔断模式: FREEZE_AND_ALERT / ALERT_ONLY / OFF") String mode) {
		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		if (isRoleDenied(callerRole, GmRole.ADMIN)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"guard.fusemode 为全局熔断总开关，仅限 ADMIN 角色执行，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		if (mode == null || mode.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "mode 不能为空");
		}
		FuseMode targetMode;
		try {
			targetMode = FuseMode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			log.warn("无效的资产熔断模式参数 mode={}", mode, e);
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "无效的熔断模式，可选值: FREEZE_AND_ALERT, ALERT_ONLY, OFF");
		}
		FuseMode previous = ProductionAssetFuse.getMode();
		ProductionAssetFuse.setMode(targetMode);
		log.warn("[OPS_GUARD_CONTROL] 运维在线切换资产异常熔断模式 previous={} current={}", previous, targetMode);
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("previousMode", previous.name());
		data.put("currentMode", targetMode.name());
		return GmResult.success("资产熔断模式已切换为 " + targetMode.name(), data);
	}

	@GmAction(
			name = "fusethreshold",
			description = "在线配置或清除单资源资产熔断阈值(maxSingleAdd与maxPerMinute同时传0表示清除自定义覆写恢复默认值)",
			security = GmSecurityTier.OPS_REPAIR,
			scope = GmScope.GLOBAL,
			idempotent = true,
			sideEffects = "即时更新当前进程指定资源的单笔与分钟滑动窗口熔断阈值",
			example = "guard.fusethreshold resourceId=100001 maxSingleAdd=1000000 maxPerMinute=5000000")
	public GmResult fusethreshold(
			@GmParam(description = "资源或道具配置ID") int resourceId,
			@GmParam(description = "单次最大入账数量(与maxPerMinute同为0时恢复默认阈值)") long maxSingleAdd,
			@GmParam(description = "60秒滑动窗口最大累计入账数量") long maxPerMinute) {
		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		if (isRoleDenied(callerRole, GmRole.REPAIR)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"guard.fusethreshold 至少要求 REPAIR 角色权限，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		if (resourceId <= 0) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "resourceId 必须大于 0");
		}
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("resourceId", resourceId);
		if (maxSingleAdd == 0L && maxPerMinute == 0L) {
			boolean removed = ProductionAssetFuse.removeCustomThreshold(resourceId);
			ThresholdRule fallback = ProductionAssetFuse.resolveThreshold(resourceId);
			log.warn("[OPS_GUARD_CONTROL] 运维清除资源自定义熔断阈值恢复默认规则 resourceId={} removed={} effective={}",
					resourceId, removed, fallback);
			data.put("customRemoved", removed);
			data.put("effectiveMaxSingleAdd", fallback.maxSingleAdd());
			data.put("effectiveMaxPerMinute", fallback.maxPerMinute());
			return GmResult.success("已恢复资源默认熔断阈值", data);
		}
		if (maxSingleAdd <= 0L || maxPerMinute < maxSingleAdd) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "阈值必须满足 0 < maxSingleAdd <= maxPerMinute");
		}
		if (maxSingleAdd > ProductionAssetFuse.MAX_CUSTOM_SINGLE_ADD
				|| maxPerMinute > ProductionAssetFuse.MAX_CUSTOM_PER_MINUTE) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param,
					"自定义熔断阈值超过系统硬上限 (maxSingleAdd<=" + ProductionAssetFuse.MAX_CUSTOM_SINGLE_ADD
							+ ", maxPerMinute<=" + ProductionAssetFuse.MAX_CUSTOM_PER_MINUTE
							+ ")；如需临时关闭熔断请由 ADMIN 显式使用 guard.fusemode mode=OFF");
		}
		ThresholdRule defaultRule = ProductionAssetFuse.resolveDefaultThreshold(resourceId);
		long repairSingleCap = Math.min(ProductionAssetFuse.MAX_CUSTOM_SINGLE_ADD, defaultRule.maxSingleAdd() * 2L);
		long repairMinuteCap = Math.min(ProductionAssetFuse.MAX_CUSTOM_PER_MINUTE, defaultRule.maxPerMinute() * 2L);
		if ((maxSingleAdd > repairSingleCap || maxPerMinute > repairMinuteCap) && isRoleDenied(callerRole, GmRole.ADMIN)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"超过资源默认阈值 2 倍的放宽调整仅限 ADMIN 角色执行 (REPAIR 上限: single<=" + repairSingleCap
							+ ", minute<=" + repairMinuteCap + ")，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		try {
			ProductionAssetFuse.configureThreshold(resourceId, maxSingleAdd, maxPerMinute);
		} catch (IllegalStateException e) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, e.getMessage());
		}
		log.warn("[OPS_GUARD_CONTROL] 运维在线更新资源自定义熔断阈值 resourceId={} maxSingleAdd={} maxPerMinute={}",
				resourceId, maxSingleAdd, maxPerMinute);
		data.put("effectiveMaxSingleAdd", maxSingleAdd);
		data.put("effectiveMaxPerMinute", maxPerMinute);
		return GmResult.success("资源熔断阈值更新成功", data);
	}

	@GmAction(
			name = "evictmode",
			description = "在线切换未知运行时异常触发脏内存自愈模式(ENFORCE / ALERT_ONLY / OFF；仅限ADMIN角色)",
			security = GmSecurityTier.OPS_REPAIR,
			scope = GmScope.GLOBAL,
			idempotent = true,
			sideEffects = "即时修改未知协议异常下的脏内存驱逐与写保护冻结灰度策略",
			example = "guard.evictmode mode=ALERT_ONLY")
	public GmResult evictmode(
			@GmParam(description = "目标自愈模式: ENFORCE / ALERT_ONLY / OFF") String mode) {
		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		if (isRoleDenied(callerRole, GmRole.ADMIN)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"guard.evictmode 为全局自愈总开关，仅限 ADMIN 角色执行，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		if (mode == null || mode.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "mode 不能为空");
		}
		DirtyExceptionSelfHealMode targetMode;
		try {
			targetMode = DirtyExceptionSelfHealMode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			log.warn("无效的脏内存自愈模式参数 mode={}", mode, e);
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "无效的自愈模式，可选值: ENFORCE, ALERT_ONLY, OFF");
		}
		DirtyExceptionSelfHealMode previous = PlayerHelper.getDirtySelfHealMode();
		PlayerHelper.setDirtySelfHealMode(targetMode);
		log.warn("[OPS_GUARD_CONTROL] 运维在线切换未知异常脏实例自愈模式 previous={} current={}", previous, targetMode);
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("previousMode", previous.name());
		data.put("currentMode", targetMode.name());
		return GmResult.success("脏内存自愈模式已切换为 " + targetMode.name(), data);
	}

	@GmAction(
			name = "unfreeze",
			description = "经运维核验玩家内存状态合法后解除单账号ANOMALY_FROZEN写保护冻结并可选立即落盘",
			security = GmSecurityTier.OPS_REPAIR,
			scope = GmScope.GLOBAL,
			sideEffects = "解除目标玩家异常冻结标记，若saveImmediately=true则立即触发主表与独立表持久化",
			example = "guard.unfreeze targetPlayerId=10001 saveImmediately=true reason=VERIFIED_VIP_FALSE_POSITIVE")
	public GmResult unfreeze(
			@GmParam(description = "目标玩家ID") long targetPlayerId,
			@GmParam(description = "解冻后是否立即触发一次在线存档持久化(默认true)", required = false, defaultValue = "true") boolean saveImmediately,
			@GmParam(description = "运维核验说明", required = false, defaultValue = "OPS_VERIFIED_UNFREEZE") String reason) {
		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		if (isRoleDenied(callerRole, GmRole.REPAIR)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"guard.unfreeze 要求 REPAIR 或 ADMIN 角色权限，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		if (targetPlayerId <= 0L) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "targetPlayerId 必须大于 0");
		}
		try {
			return executeOnPlayerMailboxOrInline(targetPlayerId, () -> {
				Player resident = PlayerManager.getInstance().getPlayer(targetPlayerId);
				boolean cleared = PlayerSaveCoordinator.shared().clearAnomalyFreeze(targetPlayerId, resident);
			if (!cleared) {
				PlayerSaveCoordinator.Status cur = PlayerSaveCoordinator.shared().status(targetPlayerId);
				return GmResult.fail(ErrorMsgEnum.gm_cmd_param,
						"目标玩家未处于 ANOMALY_FROZEN 冻结态，当前状态: " + (cur != null ? cur.state() : "NOT_REGISTERED"));
			}
			boolean wasLogouting = resident != null && resident.isIslogouting();
			if (wasLogouting) {
				// 保留 R2-A 兜底：若存在历史遗留的 isIslogouting=true，先复位防止解冻后阻塞 PlayerHelper.modifyPlayer
				resident.setIslogouting(false);
			}
			boolean disconnectedResident = resident != null
					&& !resident.isOnline()
					&& cn.game.games.net.game.manager.GameClientManager.getInstance().getGameClientByPlayer(targetPlayerId) == null;
			log.warn("[OPS_GUARD_CONTROL] 运维解除玩家 ANOMALY_FROZEN 写保护冻结 playerId={} saveImmediately={} wasLogouting={} disconnectedResident={} reason={}",
					targetPlayerId, saveImmediately, wasLogouting, disconnectedResident, reason);

			boolean saveSucceeded = false;
			boolean offlineResidentFinalized = false;
			String saveError = null;
			if (saveImmediately && resident != null && resident.isActive() && !PlayerSaveCoordinator.isSandboxPlayerId(targetPlayerId)) {
				try {
					if (disconnectedResident) {
						// 冻结期间登出/超时未改写 offlineTime/gameTime，解冻确认合法且无活跃连接时再补齐下线元数据并安全落盘
						PlayerHelper.accumulateDisconnectedLogoutMeta(resident);
					}
					AsyncUtils.await(Future.all(PlayerHelper.saveClientCache(targetPlayerId), DAO.flushAsync(targetPlayerId)));
					saveSucceeded = true;
					if ((wasLogouting || disconnectedResident)
							&& !resident.isOnline()
							&& cn.game.games.net.game.manager.GameClientManager.getInstance().getGameClientByPlayer(targetPlayerId) == null) {
						offlineResidentFinalized = PlayerHelper.finalizeDisconnectedResidentAfterUnfreezeSave(resident);
					}
				} catch (Throwable saveEx) {
					saveError = saveEx.getClass().getSimpleName() + ": " + String.valueOf(saveEx.getMessage());
					log.warn("运维解冻后立即触发在线保存未成功 playerId={}", targetPlayerId, saveEx);
				}
			}

			boolean disconnectedRetained = disconnectedResident
					&& !offlineResidentFinalized
					&& PlayerManager.getInstance().getPlayer(targetPlayerId) == resident;
			if (disconnectedRetained) {
				log.warn("[OPS_GUARD_CONTROL] 离线驻留玩家解冻后暂未完成下线清理（saveImmediately={}, saveError={}），请在确认DB健康后执行 player.logout 避免僵尸驻留 playerId={}",
						saveImmediately, saveError, targetPlayerId);
			}

			Map<String, Object> data = new LinkedHashMap<>();
			data.put("targetPlayerId", targetPlayerId);
			data.put("unfrozen", true);
			data.put("resetStaleLogoutingFlag", wasLogouting);
			data.put("saveImmediatelyRequested", saveImmediately);
			data.put("saveSucceeded", saveSucceeded);
			data.put("offlineResidentFinalized", offlineResidentFinalized);
			data.put("disconnectedResidentStillRetained", disconnectedRetained);
			if (disconnectedRetained) {
				data.put("recoveryHint", "已解除冻结但离线驻留实例尚未摘除，请在DB健康后执行下线保存(player.logout)以释放驻留内存与Redis路由锁");
			}
			if (saveError != null) {
				data.put("saveError", saveError);
			}
			data.put("postStatus", PlayerSaveCoordinator.shared().status(targetPlayerId));
			return GmResult.success("已解除玩家 ANOMALY_FROZEN 异常冻结", data);
			});
		} catch (GuardMailboxDispatchRejectedException rejected) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, rejected.getMessage());
		}
	}

	@GmAction(
			name = "forceevict",
			description = "经运维确认内存已污染不可落库时，强制安全驱逐ANOMALY_FROZEN玩家内存实例以使重连从数据库冷读干净存档(仅限ADMIN角色)",
			security = GmSecurityTier.OPS_REPAIR,
			scope = GmScope.GLOBAL,
			sideEffects = "丢弃目标玩家当前未落盘内存脏改、断开旧连接并释放本服在线路由锁(在途DB写入或支付冻结态硬拒绝)",
			example = "guard.forceevict targetPlayerId=10001 reason=ROLLBACK_CORRUPTED_MEMORY")
	public GmResult forceevict(
			@GmParam(description = "目标玩家ID") long targetPlayerId,
			@GmParam(description = "运维审批原因") String reason) {
		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		if (isRoleDenied(callerRole, GmRole.ADMIN)) {
			return GmResult.fail(ErrorMsgEnum.gm_not,
					"guard.forceevict 为高危强制驱逐回滚操作，仅限 ADMIN 角色执行，当前角色="
							+ (callerRole != null ? callerRole.name() : "UNAUTHENTICATED"));
		}
		if (targetPlayerId <= 0L) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "targetPlayerId 必须大于 0");
		}
		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "强制驱逐必须填写非空 reason 审计原因");
		}
		try {
			return executeOnPlayerMailboxOrInline(targetPlayerId, () -> {
				Player resident = PlayerManager.getInstance().getPlayer(targetPlayerId);
				if (resident == null) {
				return GmResult.fail(ErrorMsgEnum.gm_cmd_param, "目标玩家当前未驻留本服内存，无需驱逐");
			}
			PlayerSaveCoordinator.Status before = PlayerSaveCoordinator.shared().status(targetPlayerId);
			boolean evicted = PlayerHelper.forceEvictFrozenAnomalyPlayer(targetPlayerId, reason.trim());
			if (!evicted) {
				return GmResult.fail(ErrorMsgEnum.gm_cmd_param,
						"拒绝强制驱逐：仅允许驱逐无在途写入且非支付冻结/UNKNOWN 的 ANOMALY_FROZEN 实例，当前状态="
								+ (before != null ? before.state() : "NONE"));
			}
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("targetPlayerId", targetPlayerId);
			data.put("evicted", true);
			data.put("reason", reason.trim());
			data.put("residentAfter", PlayerManager.getInstance().getPlayer(targetPlayerId) != null);
			return GmResult.success("已安全驱逐 ANOMALY_FROZEN 脏内存实例，玩家重连将从数据库冷读恢复", data);
			});
		} catch (GuardMailboxDispatchRejectedException rejected) {
			return GmResult.fail(ErrorMsgEnum.gm_cmd_param, rejected.getMessage());
		}
	}

	private static Map<String, Map<String, Long>> formatCustomThresholds(Map<Integer, ThresholdRule> snapshot) {
		Map<String, Map<String, Long>> out = new LinkedHashMap<>();
		for (Map.Entry<Integer, ThresholdRule> entry : snapshot.entrySet()) {
			Map<String, Long> item = new LinkedHashMap<>();
			item.put("maxSingleAdd", entry.getValue().maxSingleAdd());
			item.put("maxPerMinute", entry.getValue().maxPerMinute());
			out.put(String.valueOf(entry.getKey()), item);
		}
		return out;
	}

	private static final class GuardMailboxDispatchRejectedException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		private GuardMailboxDispatchRejectedException(String message) {
			super(message);
		}
	}

	private static <T> T executeOnPlayerMailboxOrInline(long targetPlayerId, Supplier<T> action) {
		if (PlayerWriteGuard.isInPlayerMailbox(targetPlayerId)) {
			return action.get();
		}
		Processor processor = resolveOptionalProcessor();
		if (processor != null) {
			if (AsyncUtils.isEventLoopThread()) {
				throw new GuardMailboxDispatchRejectedException(
						"禁止在 Vert.x EventLoop 线程同步执行目标玩家邮箱恢复操作，请通过 HTTP 异步工作线程调用 targetPlayerId=" + targetPlayerId);
			}
			if (isInOtherPlayerMailboxContext(targetPlayerId)) {
				throw new GuardMailboxDispatchRejectedException(
						"禁止在另一玩家邮箱上下文内跨玩家操作目标实例，请通过 HTTP GM 控制台执行 guard.* 运维指令 targetPlayerId=" + targetPlayerId);
			}
			return AsyncUtils.await(PlayerHelper.submitRecovery(targetPlayerId, () -> {
				try {
					return Future.succeededFuture(action.get());
				} catch (Throwable t) {
					return Future.failedFuture(t);
				}
			}));
		}
		// 仅在未初始化 Processor 的离线单元测试环境中允许内联邮箱作用域执行
		if (isInOtherPlayerMailboxContext(targetPlayerId)) {
			throw new GuardMailboxDispatchRejectedException(
					"禁止在另一玩家邮箱作用域内伪造切入目标玩家邮箱 targetPlayerId=" + targetPlayerId);
		}
		try {
			return MailboxExecutionScope.callWithEntity(targetPlayerId, action::get);
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			log.warn("运维恢复指令在内联玩家邮箱作用域执行异常 playerId={}", targetPlayerId, e);
			throw new IllegalStateException("内联玩家邮箱作用域执行异常 playerId=" + targetPlayerId, e);
		}
	}

	private static boolean isInOtherPlayerMailboxContext(long targetPlayerId) {
		if (PlayerWriteGuard.isInOtherPlayerMailbox(targetPlayerId)) {
			return true;
		}
		Long scopedId = MailboxExecutionScope.currentEntityId();
		if (scopedId == null) {
			return false;
		}
		long id = scopedId.longValue();
		return id > 0L && id != targetPlayerId && !cn.game.core.execute.OneToOneMailboxManager.isAnonymousPoolMailboxId(id);
	}

	private static Processor resolveOptionalProcessor() {
		try {
			if (SpringContextLoader.getContext() == null) {
				return null;
			}
			return ServerContext.getInstance().getProcessor();
		} catch (RuntimeException e) {
			log.debug("当前环境未初始化 Processor，回退内联邮箱作用域执行运维恢复", e);
			return null;
		}
	}
}