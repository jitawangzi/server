package cn.game.games.net.game.gm.repair.patch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.util.AsyncUtils;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;
import io.vertx.core.Future;

/**
 * 多台 GameServer 热补丁集群同步协调器：
 * 安全发现活跃 GameServer 列表、集群单飞互斥锁（防并发 load/deploy/unload 交错，冲突抛 {@link HotRepairPatchConflictException} 映射 HTTP 409）、
 * 虚拟线程并行点对点扇出（本服直调绝不走代理自调用）、Redis 短 TTL 制品槽免拷集群分发、可选双人复核（默认关闭）、
 * 集群加载部分失败/超时自动 Fail-Closed 回滚卸载（含对超时节点补发兜底卸载）与一致性矩阵聚合。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchClusterCoordinator {

	private static final Logger log = LoggerFactory.getLogger(HotRepairPatchClusterCoordinator.class);

	public static final long DEFAULT_LOAD_TIMEOUT_MS = 10_000L;
	public static final long DEFAULT_CONTROL_TIMEOUT_MS = 5_000L;
	public static final String CLUSTER_LOCK_KEY = "ops:repair:patch:cluster:lock";
	public static final String ARTIFACT_KEY_PREFIX = "ops:repair:patch:artifact:";
	public static final String DRAFT_KEY_PREFIX = "ops:repair:patch:draft:";

	private static volatile HotRepairPatchClusterCoordinator instance;

	private final HotRepairPatchRegistry customRegistry;
	private final OpsRepairService customRepairService;
	private final HotRepairSourceCompiler customCompiler;
	private final ReentrantLock singleFlightLock = new ReentrantLock();
	private final Map<String, PatchDraftRecord> localDrafts = new ConcurrentHashMap<>();

	public HotRepairPatchClusterCoordinator() {
		this(null, null, null);
	}

	public HotRepairPatchClusterCoordinator(HotRepairPatchRegistry registry, OpsRepairService repairService) {
		this(registry, repairService, null);
	}

	public HotRepairPatchClusterCoordinator(
			HotRepairPatchRegistry registry,
			OpsRepairService repairService,
			HotRepairSourceCompiler compiler) {
		this.customRegistry = registry;
		this.customRepairService = repairService;
		this.customCompiler = compiler;
	}

	public static HotRepairPatchClusterCoordinator getInstance() {
		HotRepairPatchClusterCoordinator current = instance;
		if (current == null) {
			synchronized (HotRepairPatchClusterCoordinator.class) {
				current = instance;
				if (current == null) {
					current = new HotRepairPatchClusterCoordinator();
					instance = current;
				}
			}
		}
		return current;
	}

	protected HotRepairPatchRegistry getPatchRegistry() {
		return customRegistry != null ? customRegistry : HotRepairPatchRegistry.getInstance();
	}

	protected HotRepairSourceCompiler getSourceCompiler() {
		return customCompiler != null ? customCompiler : HotRepairSourceCompiler.getInstance();
	}

	protected OpsRepairService getRepairService() {
		return customRepairService != null ? customRepairService : OpsRepairService.getInstance();
	}

	protected String getCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return sid != null ? sid : "";
		} catch (Throwable t) {
			return "";
		}
	}

	protected long getLoadTimeoutMs() {
		return DEFAULT_LOAD_TIMEOUT_MS;
	}

	protected long getControlTimeoutMs() {
		return DEFAULT_CONTROL_TIMEOUT_MS;
	}

	/**
	 * 安全快照获取活跃 GameServer 节点列表（对非同步 HashSet 做最多 3 次 CME 重试并显式并入本服）
	 *
	 * @return 排序后的目标 serverId 列表
	 */
	protected List<String> resolveActiveGameServerIds() {
		Set<String> snapshot = new LinkedHashSet<>();
		for (int attempt = 0; attempt < 3; attempt++) {
			snapshot.clear();
			try {
				Set<String> raw = ActiveServerListManager.getInstance().getServerSet(ServerType.Game);
				if (raw != null) {
					for (String sid : raw) {
						if (sid != null && !sid.isBlank()) {
							snapshot.add(sid.trim());
						}
					}
				}
				break;
			} catch (ConcurrentModificationException cme) {
				log.warn("读取 ActiveServerListManager Game 活跃节点集并发修改，第 {} 次重试", attempt + 1);
			} catch (Throwable t) {
				log.warn("读取 ActiveServerListManager 失败，降级仅包含本服节点", t);
				break;
			}
		}
		String selfId = getCurrentServerId();
		if (selfId != null && !selfId.isBlank()) {
			snapshot.add(selfId.trim());
		} else if (snapshot.isEmpty()) {
			snapshot.add("local");
		}
		List<String> sorted = new ArrayList<>(snapshot);
		Collections.sort(sorted);
		return sorted;
	}

	protected GameServerInterface getRemoteGameServerProxy(String serverId) {
		return ServerHelper.getGameServerProxy(serverId);
	}

	private boolean isLocalServer(String serverId, String currentServerId) {
		if (currentServerId == null || currentServerId.isBlank()) {
			return "local".equals(serverId) || serverId == null || serverId.isBlank();
		}
		return currentServerId.equals(serverId);
	}

	/**
	 * 集群同步加载补丁（支持 syncCluster=true 扇出所有活跃 GameServer，并在任一节点失败或超时时自动 Fail-Closed 回滚卸载）
	 *
	 * @param jarFileName JAR 文件名
	 * @param expectedSha256 预期 64 位小写 SHA-256
	 * @param syncCluster 是否同步至集群全部活跃 GameServer 节点
	 * @param operator 操作人
	 * @param reason 操作原因
	 * @param traceId 链路追踪 ID
	 * @return 集群加载明细与一致性/回滚结果 Map
	 */
	public Map<String, Object> loadPatchCluster(
			String jarFileName,
			String expectedSha256,
			boolean syncCluster,
			String operator,
			String reason,
			String traceId) {

		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String currentServerId = getCurrentServerId();
		List<String> targetServers = syncCluster
				? resolveActiveGameServerIds()
				: List.of(!currentServerId.isBlank() ? currentServerId : "local");

		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			String err = "热补丁修数开关未启用 (gm.repair.patchEnabled=false)";
			Map<String, Object> denied = new LinkedHashMap<>();
			denied.put("ok", false);
			denied.put("consistent", true);
			denied.put("rolledBack", false);
			denied.put("jarFileName", jarFileName != null ? jarFileName : "");
			denied.put("sha256", expectedSha256 != null ? expectedSha256 : "");
			denied.put("syncCluster", syncCluster);
			denied.put("targetServerIds", targetServers);
			denied.put("nodeCount", targetServers.size());
			denied.put("nodes", Collections.emptyList());
			denied.put("summary", err);
			denied.put("traceId", effectiveTrace);
			getRepairService().recordPatchLifecycleAudit(effectiveTrace, operator, "patch.load", reason,
					null, expectedSha256, jarFileName, Map.of("syncCluster", syncCluster), false, err);
			return denied;
		}

		// 单飞互斥锁（防并发 load/deploy/unload 交错，冲突抛 HotRepairPatchConflictException -> HTTP 409）
		RLock distLock = acquireClusterSingleFlightOrThrow("已有进行中的集群热补丁加载/分发/卸载操作，请等待完成后重试");
		try {
			return loadPatchClusterLocked(jarFileName, expectedSha256, syncCluster, operator, reason, effectiveTrace, currentServerId, targetServers);
		} finally {
			releaseClusterSingleFlight(distLock);
		}
	}

	private Map<String, Object> loadPatchClusterLocked(
			String jarFileName,
			String expectedSha256,
			boolean syncCluster,
			String operator,
			String reason,
			String effectiveTrace,
			String currentServerId,
			List<String> targetServers) {

		// 并行虚拟线程扇出加载
		Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
		for (String serverId : targetServers) {
			boolean local = isLocalServer(serverId, currentServerId);
			CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
			futures.put(serverId, cf);
			Thread.ofVirtual()
					.name("ops-patch-cluster-load-" + serverId)
					.start(() -> {
						if (local) {
							cf.complete(executeLocalLoad(serverId, jarFileName, expectedSha256, operator));
						} else {
							cf.complete(executeRemoteLoad(serverId, jarFileName, expectedSha256, operator, effectiveTrace));
						}
					});
		}

		List<Map<String, Object>> nodeResults = new ArrayList<>(targetServers.size());
		Map<String, Map<String, Object>> resultByServer = new LinkedHashMap<>();
		List<String> succeededServers = new ArrayList<>();
		List<String> failedServers = new ArrayList<>();
		List<String> timedOutServers = new ArrayList<>();
		String resolvedPatchId = computeCandidatePatchId(jarFileName, expectedSha256);

		for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
			String serverId = entry.getKey();
			Map<String, Object> nodeRes = entry.getValue().join();
			nodeResults.add(nodeRes);
			resultByServer.put(serverId, nodeRes);
			if (Boolean.TRUE.equals(nodeRes.get("ok"))) {
				succeededServers.add(serverId);
				Object pidObj = nodeRes.get("patchId");
				if (pidObj != null && !String.valueOf(pidObj).isBlank()) {
					resolvedPatchId = String.valueOf(pidObj);
				}
			} else {
				failedServers.add(serverId);
				if (Boolean.TRUE.equals(nodeRes.get("timedOut"))) {
					timedOutServers.add(serverId);
				}
			}
		}

		boolean allSucceeded = failedServers.isEmpty();
		boolean rolledBack = false;
		boolean rollbackAllClean = true;

		// Fail-Closed 自动回滚：任一节点失败或超时时，对已成功节点 + 超时节点并发补发兜底排空卸载
		if (syncCluster && !allSucceeded) {
			Set<String> rollbackTargets = new LinkedHashSet<>();
			rollbackTargets.addAll(succeededServers);
			rollbackTargets.addAll(timedOutServers);
			if (!rollbackTargets.isEmpty()) {
				rolledBack = true;
				final String rollbackKey = (resolvedPatchId != null && !resolvedPatchId.isBlank())
						? resolvedPatchId
						: (expectedSha256 != null ? expectedSha256.trim() : "");
				Map<String, CompletableFuture<Map<String, Object>>> rbFutures = new LinkedHashMap<>();
				for (String rbServer : rollbackTargets) {
					boolean local = isLocalServer(rbServer, currentServerId);
					CompletableFuture<Map<String, Object>> rbCf = new CompletableFuture<>();
					rbFutures.put(rbServer, rbCf);
					Thread.ofVirtual()
							.name("ops-patch-cluster-rollback-" + rbServer)
							.start(() -> {
								if (local) {
									rbCf.complete(executeLocalUnload(rbServer, rollbackKey, operator));
								} else {
									rbCf.complete(executeRemoteUnload(rbServer, rollbackKey, operator, effectiveTrace));
								}
							});
				}
				for (Map.Entry<String, CompletableFuture<Map<String, Object>>> rbEntry : rbFutures.entrySet()) {
					String rbServer = rbEntry.getKey();
					Map<String, Object> rbRes = rbEntry.getValue().join();
					Map<String, Object> originalNode = resultByServer.get(rbServer);
					if (originalNode != null) {
						originalNode.put("rollback", rbRes);
					}
					boolean rbOk = Boolean.TRUE.equals(rbRes.get("ok")) || Boolean.TRUE.equals(rbRes.get("notFound"));
					if (!rbOk) {
						rollbackAllClean = false;
					}
				}
			}
		}

		boolean consistent = allSucceeded || (rolledBack ? rollbackAllClean : succeededServers.isEmpty());
		String summary;
		if (allSucceeded) {
			summary = "热补丁集群加载成功: patchId=" + resolvedPatchId + ", nodes=" + targetServers.size();
		} else if (rolledBack) {
			summary = "热补丁集群加载部分失败(failed=" + failedServers + ")，已自动触发 Fail-Closed 回滚卸载(rollbackClean=" + rollbackAllClean + ")";
		} else {
			summary = "热补丁加载失败: failed=" + failedServers;
		}

		Map<String, Object> auditParams = new LinkedHashMap<>();
		auditParams.put("syncCluster", syncCluster);
		auditParams.put("targetServerIds", targetServers);
		auditParams.put("rolledBack", rolledBack);
		auditParams.put("consistent", consistent);
		getRepairService().recordPatchLifecycleAudit(effectiveTrace, operator, "patch.load", reason,
				resolvedPatchId, expectedSha256, jarFileName, auditParams, allSucceeded, summary);

		Map<String, Object> report = new LinkedHashMap<>();
		report.put("ok", allSucceeded);
		report.put("consistent", consistent);
		report.put("rolledBack", rolledBack);
		report.put("patchId", resolvedPatchId);
		report.put("jarFileName", jarFileName != null ? jarFileName : "");
		report.put("sha256", expectedSha256 != null ? expectedSha256 : "");
		report.put("syncCluster", syncCluster);
		report.put("targetServerIds", targetServers);
		report.put("nodeCount", targetServers.size());
		report.put("nodes", nodeResults);
		report.put("summary", summary);
		report.put("traceId", effectiveTrace);
		return report;
	}

	/**
	 * 集群同步非阻塞排空卸载补丁
	 *
	 * @param patchIdOrSha256 patchId 或完整 SHA-256
	 * @param syncCluster 是否同步卸载集群全部活跃 GameServer 节点
	 * @param operator 操作人
	 * @param reason 操作原因
	 * @param traceId 链路追踪 ID
	 * @return 集群卸载明细 Map
	 */
	public Map<String, Object> unloadPatchCluster(
			String patchIdOrSha256,
			boolean syncCluster,
			String operator,
			String reason,
			String traceId) {

		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String currentServerId = getCurrentServerId();
		List<String> targetServers = syncCluster
				? resolveActiveGameServerIds()
				: List.of(!currentServerId.isBlank() ? currentServerId : "local");

		RLock distLock = acquireClusterSingleFlightOrThrow("已有进行中的集群热补丁加载/分发/卸载操作，请等待完成后重试");
		try {
			return unloadPatchClusterLocked(patchIdOrSha256, syncCluster, operator, reason, effectiveTrace, currentServerId, targetServers);
		} finally {
			releaseClusterSingleFlight(distLock);
		}
	}

	private Map<String, Object> unloadPatchClusterLocked(
			String patchIdOrSha256,
			boolean syncCluster,
			String operator,
			String reason,
			String effectiveTrace,
			String currentServerId,
			List<String> targetServers) {

		Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
		for (String serverId : targetServers) {
			boolean local = isLocalServer(serverId, currentServerId);
			CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
			futures.put(serverId, cf);
			Thread.ofVirtual()
					.name("ops-patch-cluster-unload-" + serverId)
					.start(() -> {
						if (local) {
							cf.complete(executeLocalUnload(serverId, patchIdOrSha256, operator));
						} else {
							cf.complete(executeRemoteUnload(serverId, patchIdOrSha256, operator, effectiveTrace));
						}
					});
		}

		List<Map<String, Object>> nodeResults = new ArrayList<>(targetServers.size());
		int unloadedOrDrainingCount = 0;
		int errorCount = 0;
		String resolvedPatchId = patchIdOrSha256 != null ? patchIdOrSha256.trim() : "";
		String resolvedSha = "";
		String resolvedJar = "";

		for (CompletableFuture<Map<String, Object>> cf : futures.values()) {
			Map<String, Object> nodeRes = cf.join();
			nodeResults.add(nodeRes);
			if (Boolean.TRUE.equals(nodeRes.get("ok"))) {
				unloadedOrDrainingCount++;
				if (nodeRes.get("patchId") != null) {
					resolvedPatchId = String.valueOf(nodeRes.get("patchId"));
				}
				if (nodeRes.get("sha256") != null) {
					resolvedSha = String.valueOf(nodeRes.get("sha256"));
				}
				if (nodeRes.get("jarFileName") != null) {
					resolvedJar = String.valueOf(nodeRes.get("jarFileName"));
				}
			} else if (!Boolean.TRUE.equals(nodeRes.get("notFound"))) {
				errorCount++;
			}
		}

		boolean ok = errorCount == 0 && unloadedOrDrainingCount > 0;
		boolean consistent = errorCount == 0;
		String summary;
		if (ok) {
			summary = "热补丁排空卸载已触发: patchId=" + resolvedPatchId + ", nodes=" + targetServers.size();
		} else if (errorCount == 0) {
			summary = "集群节点均未找到匹配的活跃热补丁: " + patchIdOrSha256;
		} else {
			summary = "热补丁集群卸载部分节点异常: errors=" + errorCount + "/" + targetServers.size();
		}

		Map<String, Object> auditParams = new LinkedHashMap<>();
		auditParams.put("syncCluster", syncCluster);
		auditParams.put("targetServerIds", targetServers);
		auditParams.put("consistent", consistent);
		getRepairService().recordPatchLifecycleAudit(effectiveTrace, operator, "patch.unload", reason,
				resolvedPatchId, resolvedSha, resolvedJar, auditParams, ok, summary);

		Map<String, Object> report = new LinkedHashMap<>();
		report.put("ok", ok);
		report.put("consistent", consistent);
		report.put("patchId", resolvedPatchId);
		report.put("sha256", resolvedSha);
		report.put("jarFileName", resolvedJar);
		report.put("syncCluster", syncCluster);
		report.put("targetServerIds", targetServers);
		report.put("nodeCount", targetServers.size());
		report.put("nodes", nodeResults);
		report.put("summary", summary);
		report.put("traceId", effectiveTrace);
		return report;
	}

	/**
	 * 聚合本服或全集群热补丁状态并计算集群一致性（不暴露物理 patchDir 路径）
	 *
	 * @param cluster true 时扇出查询全部活跃 GameServer，false 时仅查本服
	 * @return 集群状态与一致性矩阵 Map
	 */
	public Map<String, Object> queryClusterPatchStatus(boolean cluster) {
		String currentServerId = getCurrentServerId();
		List<String> targetServers = cluster
				? resolveActiveGameServerIds()
				: List.of(!currentServerId.isBlank() ? currentServerId : "local");

		Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
		for (String serverId : targetServers) {
			boolean local = isLocalServer(serverId, currentServerId);
			CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
			futures.put(serverId, cf);
			Thread.ofVirtual()
					.name("ops-patch-cluster-status-" + serverId)
					.start(() -> {
						if (local) {
							Map<String, Object> snap = getPatchRegistry().buildLocalStatusSnapshot(serverId);
							snap.put("local", true);
							cf.complete(snap);
						} else {
							cf.complete(executeRemoteList(serverId));
						}
					});
		}

		List<Map<String, Object>> nodeSnapshots = new ArrayList<>(targetServers.size());
		List<Map<String, Object>> localPatches = Collections.emptyList();
		boolean allQueryOk = true;
		Map<String, String> baselineActiveSignature = null;
		boolean consistent = true;

		for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
			Map<String, Object> snap = entry.getValue().join();
			nodeSnapshots.add(snap);
			if (Boolean.TRUE.equals(snap.get("local")) && snap.get("patches") instanceof List<?> list) {
				@SuppressWarnings("unchecked")
				List<Map<String, Object>> casted = (List<Map<String, Object>>) list;
				localPatches = casted;
			}
			if (!Boolean.TRUE.equals(snap.get("ok"))) {
				allQueryOk = false;
				consistent = false;
				continue;
			}
			Map<String, String> activeSig = extractActiveSignature(snap);
			if (baselineActiveSignature == null) {
				baselineActiveSignature = activeSig;
			} else if (!baselineActiveSignature.equals(activeSig)) {
				consistent = false;
			}
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("patchEnabled", GmSecurityPolicy.isRepairPatchEnabled());
		result.put("serverId", currentServerId);
		result.put("cluster", cluster);
		result.put("consistent", allQueryOk && consistent);
		result.put("targetServerIds", targetServers);
		result.put("nodeCount", targetServers.size());
		result.put("patches", localPatches);
		result.put("nodes", nodeSnapshots);
		return result;
	}

	private Map<String, String> extractActiveSignature(Map<String, Object> snap) {
		Map<String, String> sig = new TreeMap<>();
		Object patchesObj = snap.get("patches");
		if (patchesObj instanceof List<?> list) {
			for (Object item : list) {
				if (item instanceof Map<?, ?> pm) {
					String state = String.valueOf(pm.get("state"));
					if ("ACTIVE".equals(state)) {
						String pid = String.valueOf(pm.get("patchId"));
						String sha = String.valueOf(pm.get("sha256"));
						sig.put(pid, sha);
					}
				}
			}
		}
		return sig;
	}

	private Map<String, Object> executeLocalLoad(String serverId, String jarFileName, String expectedSha256, String operator) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", true);
		res.put("timedOut", false);
		try {
			HotRepairPatchBundle bundle = getPatchRegistry().loadLocalPatch(jarFileName, expectedSha256, operator);
			res.put("ok", true);
			res.put("patchId", bundle.getPatchId());
			res.put("jarFileName", bundle.getJarFileName());
			res.put("sha256", bundle.getSha256());
			res.put("state", bundle.getState().name());
			res.put("repairIds", bundle.getRepairIds());
		} catch (Throwable t) {
			res.put("ok", false);
			res.put("error", HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private Map<String, Object> executeRemoteLoad(String serverId, String jarFileName, String expectedSha256, String operator, String traceId) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", false);
		res.put("timedOut", false);
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = proxy.loadOpsRepairPatch(jarFileName, expectedSha256, operator, traceId);
			String json = AsyncUtils.await(fut, getLoadTimeoutMs(), TimeUnit.MILLISECONDS);
			if (json == null || json.isBlank()) {
				res.put("ok", false);
				res.put("error", "远端节点返回空响应");
				return res;
			}
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", "远端节点响应解析失败");
				return res;
			}
			res.putAll(parsed);
			res.put("serverId", serverId);
			res.put("local", false);
			res.putIfAbsent("timedOut", false);
		} catch (Throwable t) {
			boolean timedOut = isTimeoutCause(t);
			res.put("ok", false);
			res.put("timedOut", timedOut);
			res.put("error", (timedOut ? "RPC加载超时: " : "RPC加载失败: ") + HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private Map<String, Object> executeLocalUnload(String serverId, String patchIdOrSha256, String operator) {
		HotRepairPatchRegistry.UnloadResult ur = getPatchRegistry().unloadLocalPatch(patchIdOrSha256, operator);
		Map<String, Object> map = ur.toResultMap(serverId);
		map.put("local", true);
		map.put("timedOut", false);
		return map;
	}

	private Map<String, Object> executeRemoteUnload(String serverId, String patchIdOrSha256, String operator, String traceId) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", false);
		res.put("timedOut", false);
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = proxy.unloadOpsRepairPatch(patchIdOrSha256, operator, traceId);
			String json = AsyncUtils.await(fut, getControlTimeoutMs(), TimeUnit.MILLISECONDS);
			if (json == null || json.isBlank()) {
				res.put("ok", false);
				res.put("error", "远端卸载返回空响应");
				return res;
			}
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", "远端卸载响应解析失败");
				return res;
			}
			res.putAll(parsed);
			res.put("serverId", serverId);
			res.put("local", false);
			res.putIfAbsent("timedOut", false);
		} catch (Throwable t) {
			boolean timedOut = isTimeoutCause(t);
			res.put("ok", false);
			res.put("timedOut", timedOut);
			res.put("error", (timedOut ? "RPC卸载超时: " : "RPC卸载失败: ") + HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private Map<String, Object> executeRemoteList(String serverId) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", false);
		res.put("timedOut", false);
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = proxy.listOpsRepairPatches();
			String json = AsyncUtils.await(fut, getControlTimeoutMs(), TimeUnit.MILLISECONDS);
			if (json == null || json.isBlank()) {
				res.put("ok", false);
				res.put("error", "远端查询返回空响应");
				return res;
			}
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", "远端查询响应解析失败");
				return res;
			}
			res.putAll(parsed);
			res.put("serverId", serverId);
			res.put("local", false);
			res.putIfAbsent("timedOut", false);
		} catch (Throwable t) {
			boolean timedOut = isTimeoutCause(t);
			res.put("ok", false);
			res.put("timedOut", timedOut);
			res.put("error", (timedOut ? "RPC查询超时: " : "RPC查询失败: ") + HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private boolean isTimeoutCause(Throwable t) {
		Throwable cur = t;
		for (int i = 0; i < 12 && cur != null; i++) {
			if (cur instanceof TimeoutException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	// ==================== M2：在线编译 / 上传 JAR 免拷集群分发 + 可选双人复核 ====================

	/**
	 * 在线 JDK 21 内存编译并集群免拷分发（当 gm.repair.dualApprovalRequired=true 时仅落草稿槽等待异人 ADMIN 审批）。
	 */
	public Map<String, Object> compileAndDeployCluster(
			String artifactName,
			List<String> sources,
			Map<String, String> customPanels,
			boolean syncCluster,
			String operator,
			String reason,
			String traceId) {

		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String cleanOp = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			return buildDeniedDeployReport("PATCH_DISABLED", "热补丁修数开关未启用 (gm.repair.patchEnabled=false)",
					artifactName, "", syncCluster, effectiveTrace, cleanOp, "patch.compile", reason);
		}
		if (!GmSecurityPolicy.isRepairSourceCompileEnabled()) {
			return buildDeniedDeployReport("SOURCE_COMPILE_DISABLED",
					"JDK 21 在线源码编译开关未启用 (gm.repair.sourceCompileEnabled=false)",
					artifactName, "", syncCluster, effectiveTrace, cleanOp, "patch.compile", reason);
		}
		if (reason == null || reason.isBlank()) {
			return buildDeniedDeployReport("INVALID_PARAMS", "reason 不能为空",
					artifactName, "", syncCluster, effectiveTrace, cleanOp, "patch.compile", reason);
		}

		HotRepairSourceCompiler compiler = getSourceCompiler();
		HotRepairSourceCompiler.CompileResult compiled = compiler.compileToMemoryJar(artifactName, sources, customPanels);
		if (!compiled.ok()) {
			Map<String, Object> fail = new LinkedHashMap<>();
			fail.put("ok", false);
			fail.put("errorCode", compiled.errorCode());
			fail.put("compilerAvailable", compiler.isJdkCompilerAvailable());
			fail.put("diagnostics", compiled.diagnostics());
			fail.put("summary", compiled.message());
			fail.put("traceId", effectiveTrace);
			getRepairService().recordPatchLifecycleAudit(effectiveTrace, cleanOp, "patch.compile.fail", reason,
					null, "", artifactName, Map.of("errorCode", compiled.errorCode(), "diagnostics", compiled.diagnostics()),
					false, compiled.message());
			return fail;
		}

		String sourceSnapshot = String.join("\n// --- NEXT FILE ---\n", sources != null ? sources : Collections.emptyList());
		Map<String, Object> deployRes = deployPatchBytesCluster(
				compiled.artifactName(),
				compiled.jarBytes(),
				compiled.sha256(),
				HotRepairPatchBundle.SOURCE_COMPILE,
				sourceSnapshot,
				syncCluster,
				cleanOp,
				reason,
				effectiveTrace);
		deployRes.put("compiledClasses", compiled.compiledClasses());
		deployRes.put("spiClasses", compiled.spiClasses());
		deployRes.put("panelEntries", compiled.panelEntries());
		return deployRes;
	}

	/**
	 * 上传预编译 JAR 或在线编译内存 JAR 的统一集群免拷分发入口（支持可选双人复核开关 gm.repair.dualApprovalRequired，默认 false）。
	 */
	public Map<String, Object> deployPatchBytesCluster(
			String artifactName,
			byte[] jarBytes,
			String expectedSha256,
			String sourceType,
			String sourceSnapshot,
			boolean syncCluster,
			String operator,
			String reason,
			String traceId) {

		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String cleanOp = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
		String effectiveSourceType = (sourceType != null && !sourceType.isBlank())
				? sourceType.trim() : HotRepairPatchBundle.SOURCE_UPLOAD_JAR;

		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			return buildDeniedDeployReport("PATCH_DISABLED", "热补丁修数开关未启用 (gm.repair.patchEnabled=false)",
					artifactName, expectedSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}
		if (artifactName == null || artifactName.isBlank() || !HotRepairPatchRegistry.JAR_NAME_PATTERN.matcher(artifactName.trim()).matches()) {
			return buildDeniedDeployReport("INVALID_ARTIFACT_NAME", "非法补丁制品名: " + artifactName,
					artifactName, expectedSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}
		if (jarBytes == null || jarBytes.length == 0) {
			return buildDeniedDeployReport("EMPTY_ARTIFACT", "补丁 JAR 字节流不能为空",
					artifactName, expectedSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}
		if (reason == null || reason.isBlank()) {
			return buildDeniedDeployReport("INVALID_PARAMS", "reason 不能为空",
					artifactName, expectedSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}

		long maxArtifactBytes = GmSecurityPolicy.resolveRepairArtifactMaxBytes();
		if (jarBytes.length > maxArtifactBytes) {
			return buildDeniedDeployReport("ARTIFACT_TOO_LARGE",
					"补丁 JAR 体积超出上限: size=" + jarBytes.length + ", max=" + maxArtifactBytes,
					artifactName, expectedSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}

		String actualSha256 = HotRepairSourceCompiler.computeSha256Hex(jarBytes);
		String effectiveSha256 = (expectedSha256 != null && !expectedSha256.isBlank())
				? expectedSha256.trim().toLowerCase(Locale.ROOT)
				: actualSha256;
		if (!MessageDigest.isEqual(
				actualSha256.getBytes(StandardCharsets.UTF_8),
				effectiveSha256.getBytes(StandardCharsets.UTF_8))) {
			return buildDeniedDeployReport("SHA256_MISMATCH",
					"上传 JAR SHA-256 校验失败: expected=" + effectiveSha256 + ", actual=" + actualSha256,
					artifactName, effectiveSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}

		// 全路径零旁路：上传 JAR 与在线编译产物分发前必须先通过 ASM9 静态安全扫描
		try {
			HotRepairStaticSecurityScanner.scanJarBytes(jarBytes).throwIfFailed(artifactName.trim());
		} catch (Throwable t) {
			return buildDeniedDeployReport("STATIC_SECURITY_REJECTED",
					HotRepairPatchRegistry.describeThrowable(t),
					artifactName, actualSha256, syncCluster, effectiveTrace, cleanOp, "patch.deploy", reason);
		}

		String cleanArtifactName = artifactName.trim();
		// 可选双人复核开关（PRODUCTION 默认 false；为 true 时落入短 TTL 草稿槽等待另一名 ADMIN 审批）
		if (GmSecurityPolicy.isRepairDualApprovalRequired()) {
			return createPendingApprovalDraft(cleanArtifactName, jarBytes, actualSha256, effectiveSourceType,
					sourceSnapshot, syncCluster, cleanOp, reason.trim(), effectiveTrace);
		}

		return deployPatchBytesDirectCluster(cleanArtifactName, jarBytes, actualSha256, effectiveSourceType,
				sourceSnapshot, syncCluster, cleanOp, null, reason.trim(), effectiveTrace);
	}

	private Map<String, Object> createPendingApprovalDraft(
			String artifactName,
			byte[] jarBytes,
			String sha256,
			String sourceType,
			String sourceSnapshot,
			boolean syncCluster,
			String submitter,
			String reason,
			String traceId) {

		pruneExpiredDrafts();
		String draftId = "draft-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		int ttlMinutes = GmSecurityPolicy.resolveRepairArtifactRedisTtlMinutes();
		long nowMs = System.currentTimeMillis();
		long expiresAtMs = nowMs + TimeUnit.MINUTES.toMillis(ttlMinutes);
		String createdAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		String jarBase64 = Base64.getEncoder().encodeToString(jarBytes);

		PatchDraftRecord record = new PatchDraftRecord(
				draftId,
				artifactName,
				sha256,
				sourceType,
				jarBase64,
				sourceSnapshot != null ? truncateSourceSnapshot(sourceSnapshot) : "",
				syncCluster,
				submitter,
				reason,
				createdAt,
				expiresAtMs);

		localDrafts.put(draftId, record);
		if (isRedisInitialized()) {
			try {
				writeRedisValue(DRAFT_KEY_PREFIX + draftId, JsonUtil.toJsonString(record.toStorageMap()), ttlMinutes);
			} catch (Throwable t) {
				log.warn("写入热补丁审批草稿到 Redis 失败 draftId={}", draftId, t);
			}
		}

		Map<String, Object> auditParams = new LinkedHashMap<>();
		auditParams.put("draftId", draftId);
		auditParams.put("sourceType", sourceType);
		auditParams.put("syncCluster", syncCluster);
		auditParams.put("dualApprovalRequired", true);
		if (!record.sourceSnapshot().isEmpty()) {
			auditParams.put("sourceSnapshot", record.sourceSnapshot());
		}
		String summary = "已创建双人复核待审草稿 " + draftId + "（等待另一名 ADMIN 审批后集群分发）";
		getRepairService().recordPatchLifecycleAudit(traceId, submitter, "patch.draft.create", reason,
				computeCandidatePatchId(artifactName, sha256), sha256, artifactName, auditParams, true, summary);

		Map<String, Object> report = new LinkedHashMap<>();
		report.put("ok", true);
		report.put("status", "PENDING_APPROVAL");
		report.put("dualApprovalRequired", true);
		report.put("draftId", draftId);
		report.put("artifactName", artifactName);
		report.put("sha256", sha256);
		report.put("sourceType", sourceType);
		report.put("syncCluster", syncCluster);
		report.put("submitter", submitter);
		report.put("createdAt", createdAt);
		report.put("expiresAtEpochMs", expiresAtMs);
		report.put("summary", summary);
		report.put("traceId", traceId);
		return report;
	}

	/**
	 * 列出当前未过期的待双人复核热补丁草稿列表（脱敏，不含原始字节码 Base64）。
	 */
	public List<Map<String, Object>> listPendingDrafts() {
		pruneExpiredDrafts();
		List<Map<String, Object>> list = new ArrayList<>();
		for (PatchDraftRecord rec : localDrafts.values()) {
			if (rec.expiresAtEpochMs() > System.currentTimeMillis()) {
				list.add(rec.toSummaryMap());
			}
		}
		list.sort((a, b) -> String.valueOf(b.getOrDefault("createdAt", "")).compareTo(String.valueOf(a.getOrDefault("createdAt", ""))));
		return list;
	}

	/**
	 * 审批待复核热补丁草稿并执行集群免拷分发：严格校验 {@code approver != submitter}（同人自审抛出 LogicException(gm_not) -> HTTP 403）。
	 */
	public Map<String, Object> approveDraft(String draftId, String approver, String approvalReason, String traceId) {
		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String cleanApprover = (approver != null && !approver.isBlank()) ? approver.trim() : "";
		if (draftId == null || draftId.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "draftId 不能为空");
		}
		if (cleanApprover.isBlank()) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "审批人身份不能为空");
		}
		String cleanDraftId = draftId.trim();
		PatchDraftRecord record = loadDraftRecord(cleanDraftId);
		if (record == null || record.expiresAtEpochMs() <= System.currentTimeMillis()) {
			localDrafts.remove(cleanDraftId);
			deleteRedisValueQuietly(DRAFT_KEY_PREFIX + cleanDraftId);
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "热补丁草稿不存在或已过期: " + cleanDraftId);
		}
		if (record.submitter().equalsIgnoreCase(cleanApprover)) {
			getRepairService().recordPatchLifecycleAudit(effectiveTrace, cleanApprover, "patch.draft.approve.deny",
					approvalReason != null ? approvalReason : "self-approval",
					computeCandidatePatchId(record.artifactName(), record.sha256()), record.sha256(), record.artifactName(),
					Map.of("draftId", cleanDraftId, "submitter", record.submitter()), false,
					"双人复核拒绝同操作员自审自批");
			throw new LogicException(ErrorMsgEnum.gm_not.getId(),
					"双人复核模式严禁提交人自审自批: submitter=" + record.submitter() + ", approver=" + cleanApprover);
		}

		// 消费草稿（防止重复审批部署）
		localDrafts.remove(cleanDraftId);
		deleteRedisValueQuietly(DRAFT_KEY_PREFIX + cleanDraftId);

		byte[] jarBytes = Base64.getDecoder().decode(record.jarBase64());
		String combinedReason = record.reason()
				+ (approvalReason != null && !approvalReason.isBlank() ? (" | 复核意见(" + cleanApprover + "): " + approvalReason.trim()) : "");
		Map<String, Object> report = deployPatchBytesDirectCluster(
				record.artifactName(),
				jarBytes,
				record.sha256(),
				record.sourceType(),
				record.sourceSnapshot(),
				record.syncCluster(),
				record.submitter(),
				cleanApprover,
				combinedReason,
				effectiveTrace);
		report.put("draftId", cleanDraftId);
		report.put("submitter", record.submitter());
		report.put("approver", cleanApprover);
		return report;
	}

	private Map<String, Object> deployPatchBytesDirectCluster(
			String artifactName,
			byte[] jarBytes,
			String expectedSha256,
			String sourceType,
			String sourceSnapshot,
			boolean syncCluster,
			String submitter,
			String approver,
			String reason,
			String effectiveTrace) {

		RLock distLock = acquireClusterSingleFlightOrThrow("已有进行中的集群热补丁加载/分发/卸载操作，请等待完成后重试");
		try {
			String currentServerId = getCurrentServerId();
			List<String> targetServers = syncCluster
					? resolveActiveGameServerIds()
					: List.of(!currentServerId.isBlank() ? currentServerId : "local");

			String artifactKey = ARTIFACT_KEY_PREFIX + expectedSha256;
			boolean hasRemoteNodes = false;
			for (String sid : targetServers) {
				if (!isLocalServer(sid, currentServerId)) {
					hasRemoteNodes = true;
					break;
				}
			}

			// 将校验通过的 JAR 字节流写入 Redis 短 TTL 制品槽（供远端节点按 artifactKey 免拷拉取）
			int ttlMinutes = GmSecurityPolicy.resolveRepairArtifactRedisTtlMinutes();
			if (hasRemoteNodes || isRedisInitialized()) {
				Map<String, Object> envelope = new LinkedHashMap<>();
				envelope.put("artifactName", artifactName);
				envelope.put("sha256", expectedSha256);
				envelope.put("sourceType", sourceType);
				envelope.put("jarBase64", Base64.getEncoder().encodeToString(jarBytes));
				envelope.put("uploadedBy", submitter);
				envelope.put("uploadedAt", DateUtil.nowDateTime().format(DateUtil.formatter));
				writeRedisArtifact(artifactKey, JsonUtil.toJsonString(envelope), ttlMinutes);
			}

			// 并行虚拟线程扇出加载（本服直接内存加载，远端经 PointToPoint RPC 从 Redis 制品槽拉取）
			Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
			for (String serverId : targetServers) {
				boolean local = isLocalServer(serverId, currentServerId);
				CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
				futures.put(serverId, cf);
				Thread.ofVirtual()
						.name("ops-patch-cluster-deploy-" + serverId)
						.start(() -> {
							if (local) {
								cf.complete(executeLocalBytesLoad(serverId, artifactName, jarBytes, expectedSha256, submitter, sourceType));
							} else {
								cf.complete(executeRemoteArtifactLoad(serverId, artifactKey, artifactName, expectedSha256, submitter, effectiveTrace));
							}
						});
			}

			List<Map<String, Object>> nodeResults = new ArrayList<>(targetServers.size());
			Map<String, Map<String, Object>> resultByServer = new LinkedHashMap<>();
			List<String> succeededServers = new ArrayList<>();
			List<String> failedServers = new ArrayList<>();
			List<String> timedOutServers = new ArrayList<>();
			String resolvedPatchId = computeCandidatePatchId(artifactName, expectedSha256);

			for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
				String serverId = entry.getKey();
				Map<String, Object> nodeRes = entry.getValue().join();
				nodeResults.add(nodeRes);
				resultByServer.put(serverId, nodeRes);
				if (Boolean.TRUE.equals(nodeRes.get("ok"))) {
					succeededServers.add(serverId);
					Object pidObj = nodeRes.get("patchId");
					if (pidObj != null && !String.valueOf(pidObj).isBlank()) {
						resolvedPatchId = String.valueOf(pidObj);
					}
				} else {
					failedServers.add(serverId);
					if (Boolean.TRUE.equals(nodeRes.get("timedOut"))) {
						timedOutServers.add(serverId);
					}
				}
			}

			boolean allSucceeded = failedServers.isEmpty();
			boolean rolledBack = false;
			boolean rollbackAllClean = true;

			// Fail-Closed 自动回滚：任一节点失败或超时，立即对已成功节点 + 超时节点并发补发排空卸载
			if (syncCluster && !allSucceeded) {
				Set<String> rollbackTargets = new LinkedHashSet<>();
				rollbackTargets.addAll(succeededServers);
				rollbackTargets.addAll(timedOutServers);
				if (!rollbackTargets.isEmpty()) {
					rolledBack = true;
					final String rollbackKey = (resolvedPatchId != null && !resolvedPatchId.isBlank())
							? resolvedPatchId
							: expectedSha256;
					Map<String, CompletableFuture<Map<String, Object>>> rbFutures = new LinkedHashMap<>();
					for (String rbServer : rollbackTargets) {
						boolean local = isLocalServer(rbServer, currentServerId);
						CompletableFuture<Map<String, Object>> rbCf = new CompletableFuture<>();
						rbFutures.put(rbServer, rbCf);
						Thread.ofVirtual()
								.name("ops-patch-cluster-deploy-rb-" + rbServer)
								.start(() -> {
									if (local) {
										rbCf.complete(executeLocalUnload(rbServer, rollbackKey, submitter));
									} else {
										rbCf.complete(executeRemoteUnload(rbServer, rollbackKey, submitter, effectiveTrace));
									}
								});
					}
					for (Map.Entry<String, CompletableFuture<Map<String, Object>>> rbEntry : rbFutures.entrySet()) {
						String rbServer = rbEntry.getKey();
						Map<String, Object> rbRes = rbEntry.getValue().join();
						Map<String, Object> originalNode = resultByServer.get(rbServer);
						if (originalNode != null) {
							originalNode.put("rollback", rbRes);
						}
						boolean rbOk = Boolean.TRUE.equals(rbRes.get("ok")) || Boolean.TRUE.equals(rbRes.get("notFound"));
						if (!rbOk) {
							rollbackAllClean = false;
						}
					}
				}
			}

			boolean consistent = allSucceeded || (rolledBack ? rollbackAllClean : succeededServers.isEmpty());
			String summary;
			if (allSucceeded) {
				summary = "热补丁集群免拷分发成功: patchId=" + resolvedPatchId + ", sourceType=" + sourceType
						+ ", nodes=" + targetServers.size();
			} else if (rolledBack) {
				summary = "热补丁集群免拷分发部分失败(failed=" + failedServers + ")，已自动触发 Fail-Closed 回滚卸载(rollbackClean=" + rollbackAllClean + ")";
			} else {
				summary = "热补丁免拷分发失败: failed=" + failedServers;
			}

			Map<String, Object> auditParams = new LinkedHashMap<>();
			auditParams.put("sourceType", sourceType);
			auditParams.put("syncCluster", syncCluster);
			auditParams.put("targetServerIds", targetServers);
			auditParams.put("rolledBack", rolledBack);
			auditParams.put("consistent", consistent);
			auditParams.put("artifactKey", artifactKey);
			if (approver != null && !approver.isBlank()) {
				auditParams.put("approver", approver);
			}
			if (sourceSnapshot != null && !sourceSnapshot.isBlank()) {
				auditParams.put("sourceSnapshot", truncateSourceSnapshot(sourceSnapshot));
			}
			String auditAction = (approver != null && !approver.isBlank()) ? "patch.draft.approve" : "patch.deploy";
			getRepairService().recordPatchLifecycleAudit(effectiveTrace, submitter, auditAction, reason,
					resolvedPatchId, expectedSha256, artifactName, auditParams, allSucceeded, summary);

			Map<String, Object> report = new LinkedHashMap<>();
			report.put("ok", allSucceeded);
			report.put("status", allSucceeded ? "DEPLOYED" : (rolledBack ? "FAILED_AND_ROLLED_BACK" : "DEPLOY_FAILED"));
			report.put("consistent", consistent);
			report.put("rolledBack", rolledBack);
			report.put("patchId", resolvedPatchId);
			report.put("jarFileName", artifactName);
			report.put("sha256", expectedSha256);
			report.put("sourceType", sourceType);
			report.put("artifactKey", artifactKey);
			report.put("syncCluster", syncCluster);
			report.put("targetServerIds", targetServers);
			report.put("nodeCount", targetServers.size());
			report.put("nodes", nodeResults);
			report.put("summary", summary);
			report.put("traceId", effectiveTrace);
			return report;
		} finally {
			releaseClusterSingleFlight(distLock);
		}
	}

	/**
	 * 远端目标节点入口：从 Redis 短 TTL 制品槽读取 JAR 字节流、常量时间校验 SHA-256 并以内存隔离类加载器加载。
	 * （由 {@code GameServerImpl.loadOpsRepairPatchFromArtifact} 在虚拟线程内调用）
	 */
	public Map<String, Object> loadFromArtifactSlot(
			String artifactKey,
			String artifactName,
			String expectedSha256,
			String operator,
			String traceId) {
		String serverId = getCurrentServerId();
		Map<String, Object> nodeResult = new LinkedHashMap<>();
		nodeResult.put("serverId", serverId);
		nodeResult.put("traceId", traceId != null ? traceId : "");
		try {
			if (artifactKey == null || !artifactKey.startsWith(ARTIFACT_KEY_PREFIX)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法 Redis 制品槽键: " + artifactKey);
			}
			String rawJson = readRedisArtifact(artifactKey);
			if (rawJson == null || rawJson.isBlank()) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"Redis 制品槽不存在或已过期: " + artifactKey);
			}
			Map<String, Object> envelope = JsonUtil.parseObject(rawJson, new TypeReference<Map<String, Object>>() {});
			if (envelope == null || envelope.get("jarBase64") == null) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "Redis 制品槽载荷损坏");
			}
			byte[] jarBytes = Base64.getDecoder().decode(String.valueOf(envelope.get("jarBase64")));
			String sourceType = envelope.get("sourceType") != null
					? String.valueOf(envelope.get("sourceType"))
					: HotRepairPatchBundle.SOURCE_UPLOAD_JAR;
			HotRepairPatchBundle bundle = getPatchRegistry()
					.loadPatchFromBytes(artifactName, jarBytes, expectedSha256, operator, sourceType);
			nodeResult.put("ok", true);
			nodeResult.put("patchId", bundle.getPatchId());
			nodeResult.put("jarFileName", bundle.getJarFileName());
			nodeResult.put("sha256", bundle.getSha256());
			nodeResult.put("sourceType", bundle.getSourceType());
			nodeResult.put("state", bundle.getState().name());
			nodeResult.put("repairIds", bundle.getRepairIds());
			nodeResult.put("panelIds", bundle.getPanelIds());
			nodeResult.put("message", "ok");
		} catch (Throwable t) {
			nodeResult.put("ok", false);
			nodeResult.put("error", HotRepairPatchRegistry.describeThrowable(t));
		}
		return nodeResult;
	}

	public void clearDraftsForTest() {
		localDrafts.clear();
	}

	private Map<String, Object> executeLocalBytesLoad(
			String serverId,
			String artifactName,
			byte[] jarBytes,
			String expectedSha256,
			String operator,
			String sourceType) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", true);
		res.put("timedOut", false);
		try {
			HotRepairPatchBundle bundle = getPatchRegistry()
					.loadPatchFromBytes(artifactName, jarBytes, expectedSha256, operator, sourceType);
			res.put("ok", true);
			res.put("patchId", bundle.getPatchId());
			res.put("jarFileName", bundle.getJarFileName());
			res.put("sha256", bundle.getSha256());
			res.put("sourceType", bundle.getSourceType());
			res.put("state", bundle.getState().name());
			res.put("repairIds", bundle.getRepairIds());
			res.put("panelIds", bundle.getPanelIds());
		} catch (Throwable t) {
			res.put("ok", false);
			res.put("error", HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private Map<String, Object> executeRemoteArtifactLoad(
			String serverId,
			String artifactKey,
			String artifactName,
			String expectedSha256,
			String operator,
			String traceId) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", false);
		res.put("timedOut", false);
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = proxy.loadOpsRepairPatchFromArtifact(artifactKey, artifactName, expectedSha256, operator, traceId);
			String json = AsyncUtils.await(fut, getLoadTimeoutMs(), TimeUnit.MILLISECONDS);
			if (json == null || json.isBlank()) {
				res.put("ok", false);
				res.put("error", "远端节点免拷加载返回空响应");
				return res;
			}
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", "远端节点免拷加载响应解析失败");
				return res;
			}
			res.putAll(parsed);
			res.put("serverId", serverId);
			res.put("local", false);
			res.putIfAbsent("timedOut", false);
		} catch (Throwable t) {
			boolean timedOut = isTimeoutCause(t);
			res.put("ok", false);
			res.put("timedOut", timedOut);
			res.put("error", (timedOut ? "RPC免拷加载超时: " : "RPC免拷加载失败: ") + HotRepairPatchRegistry.describeThrowable(t));
		}
		return res;
	}

	private Map<String, Object> buildDeniedDeployReport(
			String errorCode,
			String summary,
			String artifactName,
			String sha256,
			boolean syncCluster,
			String traceId,
			String operator,
			String auditAction,
			String reason) {
		getRepairService().recordPatchLifecycleAudit(traceId, operator, auditAction, reason,
				null, sha256, artifactName, Map.of("syncCluster", syncCluster, "errorCode", errorCode), false, summary);
		Map<String, Object> denied = new LinkedHashMap<>();
		denied.put("ok", false);
		denied.put("errorCode", errorCode);
		denied.put("consistent", true);
		denied.put("rolledBack", false);
		denied.put("jarFileName", artifactName != null ? artifactName : "");
		denied.put("sha256", sha256 != null ? sha256 : "");
		denied.put("syncCluster", syncCluster);
		denied.put("summary", summary);
		denied.put("traceId", traceId);
		return denied;
	}

	private RLock acquireClusterSingleFlightOrThrow(String conflictMsg) {
		if (!singleFlightLock.tryLock()) {
			throw new HotRepairPatchConflictException(conflictMsg);
		}
		if (!isRedisInitialized()) {
			return null;
		}
		try {
			RLock rlock = tryAcquireDistributedClusterLock(60);
			if (rlock == null) {
				singleFlightLock.unlock();
				throw new HotRepairPatchConflictException(conflictMsg + "（集群分布式单飞锁冲突）");
			}
			return rlock;
		} catch (HotRepairPatchConflictException e) {
			throw e;
		} catch (Throwable t) {
			singleFlightLock.unlock();
			throw new HotRepairPatchConflictException("获取集群热补丁单飞分布式锁异常: " + t.getMessage());
		}
	}

	private void releaseClusterSingleFlight(RLock distLock) {
		try {
			releaseDistributedClusterLock(distLock);
		} finally {
			if (singleFlightLock.isHeldByCurrentThread()) {
				singleFlightLock.unlock();
			}
		}
	}

	private PatchDraftRecord loadDraftRecord(String draftId) {
		PatchDraftRecord local = localDrafts.get(draftId);
		if (local != null) {
			return local;
		}
		if (isRedisInitialized()) {
			try {
				String raw = readRedisValue(DRAFT_KEY_PREFIX + draftId);
				if (raw != null && !raw.isBlank()) {
					Map<String, Object> m = JsonUtil.parseObject(raw, new TypeReference<Map<String, Object>>() {});
					if (m != null) {
						return PatchDraftRecord.fromStorageMap(m);
					}
				}
			} catch (Throwable t) {
				log.warn("从 Redis 读取热补丁审批草稿失败 draftId={}", draftId, t);
			}
		}
		return null;
	}

	private void pruneExpiredDrafts() {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<String, PatchDraftRecord>> it = localDrafts.entrySet().iterator();
		while (it.hasNext()) {
			if (it.next().getValue().expiresAtEpochMs() <= now) {
				it.remove();
			}
		}
	}

	private static String truncateSourceSnapshot(String src) {
		if (src == null) {
			return "";
		}
		return src.length() > 32768 ? src.substring(0, 32768) + "\n/* ...truncated... */" : src;
	}

	// ==================== 受保护 Redis/锁 测试接缝 ====================

	protected boolean isRedisInitialized() {
		try {
			return RedisUtil.getRedis() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	protected RLock tryAcquireDistributedClusterLock(int leaseSeconds) {
		return LockUtil.tryLockNoWait(leaseSeconds, CLUSTER_LOCK_KEY);
	}

	protected void releaseDistributedClusterLock(RLock lock) {
		if (lock == null) {
			return;
		}
		try {
			if (lock.isHeldByCurrentThread()) {
				LockUtil.unlock(lock);
			} else {
				lock.forceUnlock();
			}
		} catch (Throwable t) {
			log.warn("释放热补丁集群分布式单飞锁异常", t);
		}
	}

	protected void writeRedisArtifact(String key, String jsonValue, int ttlMinutes) {
		writeRedisValue(key, jsonValue, ttlMinutes);
	}

	protected String readRedisArtifact(String key) {
		return readRedisValue(key);
	}

	protected void writeRedisValue(String key, String jsonValue, int ttlMinutes) {
		RedisUtil.set(key, jsonValue, ttlMinutes, TimeUnit.MINUTES);
	}

	protected String readRedisValue(String key) {
		Object raw = RedisUtil.get(key);
		return raw != null ? String.valueOf(raw) : null;
	}

	protected void deleteRedisValueQuietly(String key) {
		if (!isRedisInitialized()) {
			return;
		}
		try {
			RedisUtil.delete(key);
		} catch (Throwable ignored) {
		}
	}

	private record PatchDraftRecord(
			String draftId,
			String artifactName,
			String sha256,
			String sourceType,
			String jarBase64,
			String sourceSnapshot,
			boolean syncCluster,
			String submitter,
			String reason,
			String createdAt,
			long expiresAtEpochMs) {

		Map<String, Object> toStorageMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("draftId", draftId);
			m.put("artifactName", artifactName);
			m.put("sha256", sha256);
			m.put("sourceType", sourceType);
			m.put("jarBase64", jarBase64);
			m.put("sourceSnapshot", sourceSnapshot);
			m.put("syncCluster", syncCluster);
			m.put("submitter", submitter);
			m.put("reason", reason);
			m.put("createdAt", createdAt);
			m.put("expiresAtEpochMs", expiresAtEpochMs);
			return m;
		}

		Map<String, Object> toSummaryMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("draftId", draftId);
			m.put("artifactName", artifactName);
			m.put("sha256", sha256);
			m.put("sourceType", sourceType);
			m.put("syncCluster", syncCluster);
			m.put("submitter", submitter);
			m.put("reason", reason);
			m.put("createdAt", createdAt);
			m.put("expiresAtEpochMs", expiresAtEpochMs);
			return m;
		}

		static PatchDraftRecord fromStorageMap(Map<String, Object> m) {
			long exp = m.get("expiresAtEpochMs") instanceof Number n ? n.longValue() : 0L;
			return new PatchDraftRecord(
					String.valueOf(m.getOrDefault("draftId", "")),
					String.valueOf(m.getOrDefault("artifactName", "")),
					String.valueOf(m.getOrDefault("sha256", "")),
					String.valueOf(m.getOrDefault("sourceType", HotRepairPatchBundle.SOURCE_UPLOAD_JAR)),
					String.valueOf(m.getOrDefault("jarBase64", "")),
					String.valueOf(m.getOrDefault("sourceSnapshot", "")),
					Boolean.TRUE.equals(m.get("syncCluster")),
					String.valueOf(m.getOrDefault("submitter", "")),
					String.valueOf(m.getOrDefault("reason", "")),
					String.valueOf(m.getOrDefault("createdAt", "")),
					exp);
		}
	}

	private String computeCandidatePatchId(String jarFileName, String expectedSha256) {
		if (jarFileName == null || jarFileName.isBlank() || expectedSha256 == null || expectedSha256.trim().length() < 12) {
			return "";
		}
		return jarFileName.trim() + "@" + expectedSha256.trim().toLowerCase().substring(0, 12);
	}
}
