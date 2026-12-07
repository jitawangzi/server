package cn.game.games.net.game.gm.repair.patch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.util.AsyncUtils;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.util.JsonUtil;
import cn.game.util.ServerType;
import io.vertx.core.Future;

/**
 * 多台 GameServer 热补丁集群同步协调器：
 * 安全发现活跃 GameServer 列表、虚拟线程并行点对点扇出（本服直调绝不走代理自调用）、
 * 集群加载部分失败/超时自动 Fail-Closed 回滚卸载（含对超时节点补发兜底卸载）与一致性矩阵聚合。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchClusterCoordinator {

	private static final Logger log = LoggerFactory.getLogger(HotRepairPatchClusterCoordinator.class);

	public static final long DEFAULT_LOAD_TIMEOUT_MS = 10_000L;
	public static final long DEFAULT_CONTROL_TIMEOUT_MS = 5_000L;

	private static volatile HotRepairPatchClusterCoordinator instance;

	private final HotRepairPatchRegistry customRegistry;
	private final OpsRepairService customRepairService;

	public HotRepairPatchClusterCoordinator() {
		this(null, null);
	}

	public HotRepairPatchClusterCoordinator(HotRepairPatchRegistry registry, OpsRepairService repairService) {
		this.customRegistry = registry;
		this.customRepairService = repairService;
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

	private String computeCandidatePatchId(String jarFileName, String expectedSha256) {
		if (jarFileName == null || jarFileName.isBlank() || expectedSha256 == null || expectedSha256.trim().length() < 12) {
			return "";
		}
		return jarFileName.trim() + "@" + expectedSha256.trim().toLowerCase().substring(0, 12);
	}
}
