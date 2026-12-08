package cn.game.games.net.game.gm.hotupdate;

import java.util.ArrayList;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.util.AsyncUtils;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.util.JsonUtil;
import cn.game.util.ServerType;
import io.vertx.core.Future;

/**
 * GameServer 集群受控 JVM 字节码热更新两阶段 Fail-Closed 协调器。
 * <p>
 * <ul>
 *   <li><strong>单飞互斥</strong>：协调器级 {@link ReentrantLock} 通过 {@code tryLock()} 拒绝并发热更/回滚提交（抛出 {@link HotUpdateConflictException} 映射 HTTP 409）；</li>
 *   <li><strong>Phase 1 (Cluster DryRun)</strong>：并发扇出全部活跃 GameServer（本服直调，远端经 PointToPoint RPC），仅 100% 节点通过且类列表一致时签发一次性 {@code dryRunToken}（默认 5 分钟 TTL，强制绑定 {@code artifactName + expectedSha256 + sortedTargetServerIds + perNodeBaselineDigestMap}）；</li>
 *   <li><strong>Phase 2 (Cluster Apply)</strong>：原子消费 {@code dryRunToken} 并复核活跃拓扑未变化，分配唯一 {@code txId} 全集群并发应用；一旦任意节点失败或 RPC 超时，立即向全部已成功节点及超时不确定节点并发补发 {@code rollbackCodeHotUpdate(mode=TX, txId)}，依托节点侧 {@code abortedTxIds} 墓碑彻底防止迟到应用导致的静默集群分裂；</li>
 *   <li><strong>适用范围</strong>：显式聚焦 {@code GAME_CLUSTER}（GameServer 集群）。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public class HotUpdateClusterCoordinator {

	private static final Logger log = LoggerFactory.getLogger(HotUpdateClusterCoordinator.class);

	public static final String SCOPE_GAME_CLUSTER = "GAME_CLUSTER";
	public static final long DEFAULT_APPLY_TIMEOUT_MS = 10_000L;
	public static final long DEFAULT_CONTROL_TIMEOUT_MS = 5_000L;
	public static final long DEFAULT_DRYRUN_TOKEN_TTL_MS = 5L * 60L * 1000L;
	private static final int MAX_CACHED_DRYRUN_TOKENS = 64;

	private static volatile HotUpdateClusterCoordinator instance;

	private final CodeHotUpdateManager customLocalManager;
	private final ReentrantLock singleFlightLock = new ReentrantLock();
	private final Map<String, DryRunTokenRecord> dryRunTokens = new LinkedHashMap<>();

	/**
	 * 协调器级并发提交冲突异常（由 HTTP 层映射为 409 Conflict）。
	 */
	public static final class HotUpdateConflictException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public HotUpdateConflictException(String message) {
			super(message);
		}
	}

	private record DryRunTokenRecord(
			String token,
			String artifactName,
			String expectedSha256,
			List<String> sortedTargetServerIds,
			List<String> classNames,
			Map<String, Map<String, String>> perNodeBaselineDigestMap,
			long expiresAtEpochMs) {
	}

	public HotUpdateClusterCoordinator() {
		this(null);
	}

	public HotUpdateClusterCoordinator(CodeHotUpdateManager customLocalManager) {
		this.customLocalManager = customLocalManager;
	}

	public static HotUpdateClusterCoordinator getInstance() {
		HotUpdateClusterCoordinator current = instance;
		if (current == null) {
			synchronized (HotUpdateClusterCoordinator.class) {
				current = instance;
				if (current == null) {
					current = new HotUpdateClusterCoordinator();
					instance = current;
				}
			}
		}
		return current;
	}

	protected CodeHotUpdateManager getLocalManager() {
		return customLocalManager != null ? customLocalManager : CodeHotUpdateManager.getInstance();
	}

	protected String getCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return sid != null ? sid : "";
		} catch (Throwable t) {
			return "";
		}
	}

	protected long getApplyTimeoutMs() {
		return DEFAULT_APPLY_TIMEOUT_MS;
	}

	protected long getControlTimeoutMs() {
		return DEFAULT_CONTROL_TIMEOUT_MS;
	}

	protected long getDryRunTokenTtlMs() {
		return DEFAULT_DRYRUN_TOKEN_TTL_MS;
	}

	/**
	 * 安全快照获取活跃 GameServer 节点列表（3 次 CME 重试并显式并入本服，按字典序排序）。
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
	 * Phase 1：全集群受控字节码热更新 DryRun 预检。
	 */
	public Map<String, Object> dryRunCluster(
			String artifactName,
			String expectedSha256,
			String operator,
			String reason,
			String traceId) {
		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		if (!GmSecurityPolicy.isCodeHotUpdateEnabled()) {
			return deniedReport("HOTUPDATE_DISABLED", "代码热更新开关未启用 (gm.hotupdate.enabled=false)",
					artifactName, expectedSha256, effectiveTrace);
		}
		if (artifactName == null || artifactName.isBlank()
				|| expectedSha256 == null || expectedSha256.isBlank()
				|| reason == null || reason.isBlank()) {
			return deniedReport("INVALID_PARAMS", "artifactName、expectedSha256 与 reason 均不能为空",
					artifactName, expectedSha256, effectiveTrace);
		}

		acquireSingleFlightOrThrow("已有进行中的集群代码热更新或回滚操作，请等待完成后重试");
		try {
			String cleanArtifact = artifactName.trim();
			String cleanSha = expectedSha256.trim().toLowerCase(Locale.ROOT);
			String currentServerId = getCurrentServerId();
			List<String> targetServers = resolveActiveGameServerIds();

			Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
			for (String serverId : targetServers) {
				boolean local = isLocalServer(serverId, currentServerId);
				CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
				futures.put(serverId, cf);
				Thread.ofVirtual()
						.name("gm-hotupdate-cluster-dryrun-" + serverId)
						.start(() -> {
							if (local) {
								Map<String, Object> localRes = getLocalManager()
										.dryRun(cleanArtifact, cleanSha, operator, reason);
								localRes.put("serverId", serverId);
								localRes.put("local", true);
								localRes.put("timedOut", false);
								cf.complete(localRes);
							} else {
								cf.complete(executeRemoteDryRun(serverId, cleanArtifact, cleanSha, operator, reason, effectiveTrace));
							}
						});
			}

			List<Map<String, Object>> nodeResults = new ArrayList<>(targetServers.size());
			Map<String, Map<String, String>> perNodeBaselines = new LinkedHashMap<>();
			List<String> expectedClassNames = null;
			List<String> failedServers = new ArrayList<>();
			List<String> clusterErrors = new ArrayList<>();
			Set<String> clusterWarnings = new LinkedHashSet<>();

			for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
				String serverId = entry.getKey();
				Map<String, Object> nodeRes = entry.getValue().join();
				nodeResults.add(nodeRes);

				if (nodeRes.get("warnings") instanceof List<?> ws) {
					for (Object w : ws) {
						if (w != null) {
							clusterWarnings.add(String.valueOf(w));
						}
					}
				}

				if (!Boolean.TRUE.equals(nodeRes.get("ok"))) {
					failedServers.add(serverId);
					clusterErrors.add("[" + serverId + "] " + nodeRes.getOrDefault("error", nodeRes.getOrDefault("summary", "DryRun failed")));
					continue;
				}

				List<String> nodeClassNames = extractStringList(nodeRes.get("classNames"));
				Map<String, String> nodeBaselines = extractStringMap(nodeRes.get("classCurrentSha256Map"));
				if (nodeClassNames.isEmpty() || nodeBaselines.size() != nodeClassNames.size()) {
					failedServers.add(serverId);
					clusterErrors.add("[" + serverId + "] 节点 DryRun 缺少完整的目标类基线摘要");
					continue;
				}
				if (expectedClassNames == null) {
					expectedClassNames = nodeClassNames;
				} else if (!expectedClassNames.equals(nodeClassNames)) {
					failedServers.add(serverId);
					clusterErrors.add("[" + serverId + "] 节点解析的类集合与首节点不一致: expected="
							+ expectedClassNames + ", actual=" + nodeClassNames);
					continue;
				}
				perNodeBaselines.put(serverId, nodeBaselines);
			}

			boolean allPassed = failedServers.isEmpty() && expectedClassNames != null && perNodeBaselines.size() == targetServers.size();
			String issuedToken = "";
			long expiresAt = 0L;
			if (allPassed) {
				issuedToken = "drt-" + UUID.randomUUID().toString().replace("-", "");
				expiresAt = System.currentTimeMillis() + getDryRunTokenTtlMs();
				storeDryRunTokenLocked(new DryRunTokenRecord(
						issuedToken,
						cleanArtifact,
						cleanSha,
						Collections.unmodifiableList(new ArrayList<>(targetServers)),
						Collections.unmodifiableList(new ArrayList<>(expectedClassNames)),
						perNodeBaselines,
						expiresAt));
			}

			String summary = allPassed
					? "全集群 DryRun 预检 100% 通过 (nodes=" + targetServers.size() + ", classes=" + expectedClassNames.size() + ")，已签发一次性 dryRunToken"
					: "全集群 DryRun 预检未通过 (failed=" + failedServers + "): " + (clusterErrors.isEmpty() ? "" : clusterErrors.get(0));

			Map<String, Object> report = new LinkedHashMap<>();
			report.put("ok", allPassed);
			report.put("status", allPassed ? "DRYRUN_PASSED" : "DRYRUN_REJECTED");
			report.put("scope", SCOPE_GAME_CLUSTER);
			report.put("dryRunToken", issuedToken);
			report.put("expiresAtEpochMs", expiresAt);
			report.put("artifactName", cleanArtifact);
			report.put("expectedSha256", cleanSha);
			report.put("targetServerIds", targetServers);
			report.put("nodeCount", targetServers.size());
			report.put("classNames", expectedClassNames != null ? expectedClassNames : Collections.emptyList());
			report.put("warnings", new ArrayList<>(clusterWarnings));
			report.put("errors", clusterErrors);
			report.put("nodes", nodeResults);
			report.put("summary", summary);
			report.put("traceId", effectiveTrace);
			return report;
		} finally {
			singleFlightLock.unlock();
		}
	}

	/**
	 * Phase 2：凭一次性 {@code dryRunToken} 执行全集群原子热更新，任一节点失败或超时自动并发补偿回滚。
	 */
	public Map<String, Object> applyCluster(
			String artifactName,
			String expectedSha256,
			String dryRunToken,
			String operator,
			String reason,
			String traceId) {
		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		if (!GmSecurityPolicy.isCodeHotUpdateEnabled()) {
			return deniedReport("HOTUPDATE_DISABLED", "代码热更新开关未启用 (gm.hotupdate.enabled=false)",
					artifactName, expectedSha256, effectiveTrace);
		}
		if (artifactName == null || artifactName.isBlank()
				|| expectedSha256 == null || expectedSha256.isBlank()
				|| dryRunToken == null || dryRunToken.isBlank()
				|| reason == null || reason.isBlank()) {
			return deniedReport("INVALID_PARAMS", "artifactName、expectedSha256、dryRunToken 与 reason 均不能为空（禁止跳过 DryRun 直接应用）",
					artifactName, expectedSha256, effectiveTrace);
		}

		acquireSingleFlightOrThrow("已有进行中的集群代码热更新或回滚操作，请等待完成后重试");
		try {
			String cleanArtifact = artifactName.trim();
			String cleanSha = expectedSha256.trim().toLowerCase(Locale.ROOT);
			String cleanToken = dryRunToken.trim();

			// 原子消费一次性 dryRunToken（防重放）
			pruneExpiredTokensLocked();
			DryRunTokenRecord tokenRecord = dryRunTokens.remove(cleanToken);
			if (tokenRecord == null || tokenRecord.expiresAtEpochMs() <= System.currentTimeMillis()) {
				return deniedReport("INVALID_OR_EXPIRED_DRYRUN_TOKEN",
						"dryRunToken 无效、已被消费或已过期，请重新执行全集群 DryRun 预检",
						cleanArtifact, cleanSha, effectiveTrace);
			}
			if (!tokenRecord.artifactName().equals(cleanArtifact) || !tokenRecord.expectedSha256().equals(cleanSha)) {
				return deniedReport("DRYRUN_TOKEN_MISMATCH",
						"dryRunToken 绑定的制品或 SHA-256 与本次请求不匹配，已作废该令牌",
						cleanArtifact, cleanSha, effectiveTrace);
			}

			String currentServerId = getCurrentServerId();
			List<String> activeServers = resolveActiveGameServerIds();
			if (!activeServers.equals(tokenRecord.sortedTargetServerIds())) {
				return deniedReport("CLUSTER_TOPOLOGY_CHANGED",
						"集群活跃 GameServer 拓扑已发生变化（DryRun=" + tokenRecord.sortedTargetServerIds()
								+ ", 当前=" + activeServers + "），拒绝应用，请重新执行全集群 DryRun",
						cleanArtifact, cleanSha, effectiveTrace);
			}

			String txId = "hu-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
			Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
			for (String serverId : activeServers) {
				boolean local = isLocalServer(serverId, currentServerId);
				Map<String, String> nodeBaselines = tokenRecord.perNodeBaselineDigestMap().get(serverId);
				CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
				futures.put(serverId, cf);
				Thread.ofVirtual()
						.name("gm-hotupdate-cluster-apply-" + serverId)
						.start(() -> {
							if (local) {
								Map<String, Object> localRes = getLocalManager()
										.apply(txId, cleanArtifact, cleanSha, nodeBaselines, operator, reason);
								localRes.put("serverId", serverId);
								localRes.put("local", true);
								localRes.put("timedOut", false);
								cf.complete(localRes);
							} else {
								cf.complete(executeRemoteApply(serverId, txId, cleanArtifact, cleanSha,
										nodeBaselines, operator, reason, effectiveTrace));
							}
						});
			}

			List<Map<String, Object>> nodeResults = new ArrayList<>(activeServers.size());
			Map<String, Map<String, Object>> resultByServer = new LinkedHashMap<>();
			List<String> succeededServers = new ArrayList<>();
			List<String> failedServers = new ArrayList<>();
			List<String> timedOutServers = new ArrayList<>();

			for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
				String serverId = entry.getKey();
				Map<String, Object> nodeRes = entry.getValue().join();
				nodeResults.add(nodeRes);
				resultByServer.put(serverId, nodeRes);
				if (Boolean.TRUE.equals(nodeRes.get("ok"))) {
					succeededServers.add(serverId);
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

			// Fail-Closed 自动补偿回滚：任一节点失败或超时，向全部已成功节点 + 超时不确定节点并发补发 rollback(TX, txId)
			if (!allSucceeded) {
				Set<String> rollbackTargets = new LinkedHashSet<>();
				rollbackTargets.addAll(succeededServers);
				rollbackTargets.addAll(timedOutServers);
				if (!rollbackTargets.isEmpty()) {
					rolledBack = true;
					String rbReason = "集群热更新部分失败自动补偿回滚(txId=" + txId + "): " + reason;
					Map<String, CompletableFuture<Map<String, Object>>> rbFutures = new LinkedHashMap<>();
					for (String rbServer : rollbackTargets) {
						boolean local = isLocalServer(rbServer, currentServerId);
						CompletableFuture<Map<String, Object>> rbCf = new CompletableFuture<>();
						rbFutures.put(rbServer, rbCf);
						Thread.ofVirtual()
								.name("gm-hotupdate-cluster-compensate-" + rbServer)
								.start(() -> {
									if (local) {
										Map<String, Object> rbRes = getLocalManager()
												.rollback("TX", txId, operator, rbReason);
										rbRes.put("serverId", rbServer);
										rbRes.put("local", true);
										rbRes.put("timedOut", false);
										rbCf.complete(rbRes);
									} else {
										rbCf.complete(executeRemoteRollback(rbServer, "TX", txId, operator, rbReason, effectiveTrace));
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
						if (!Boolean.TRUE.equals(rbRes.get("ok"))) {
							rollbackAllClean = false;
						}
					}
				}
			}

			boolean consistent = allSucceeded || (rolledBack ? rollbackAllClean : succeededServers.isEmpty());
			String summary;
			if (allSucceeded) {
				summary = "全集群代码热更新应用成功: txId=" + txId + ", nodes=" + activeServers.size()
						+ ", classes=" + tokenRecord.classNames().size();
			} else if (rolledBack) {
				summary = "集群代码热更新部分失败(failed=" + failedServers + ")，已自动触发 Fail-Closed 补偿回滚(rollbackAllClean="
						+ rollbackAllClean + ", consistent=" + consistent + ")";
			} else {
				summary = "集群代码热更新失败(failed=" + failedServers + ")，无节点进入生效状态";
			}

			Map<String, Object> report = new LinkedHashMap<>();
			report.put("ok", allSucceeded);
			report.put("status", allSucceeded ? "APPLIED" : (rolledBack ? "FAILED_AND_ROLLED_BACK" : "APPLY_FAILED"));
			report.put("consistent", consistent);
			report.put("rolledBack", rolledBack);
			report.put("rollbackAllClean", rollbackAllClean);
			report.put("txId", txId);
			report.put("scope", SCOPE_GAME_CLUSTER);
			report.put("artifactName", cleanArtifact);
			report.put("expectedSha256", cleanSha);
			report.put("classNames", tokenRecord.classNames());
			report.put("targetServerIds", activeServers);
			report.put("nodeCount", activeServers.size());
			report.put("nodes", nodeResults);
			report.put("summary", summary);
			report.put("traceId", effectiveTrace);
			return report;
		} finally {
			singleFlightLock.unlock();
		}
	}

	/**
	 * 全集群受控回滚（支持 {@code TX} / {@code PREVIOUS} / {@code BASELINE}）。
	 */
	public Map<String, Object> rollbackCluster(
			String mode,
			String txId,
			String operator,
			String reason,
			String traceId) {
		String effectiveTrace = (traceId != null && !traceId.isBlank()) ? traceId : UUID.randomUUID().toString();
		String normalizedMode = (mode != null && !mode.isBlank()) ? mode.trim().toUpperCase(Locale.ROOT) : "PREVIOUS";
		if (!"TX".equals(normalizedMode) && !"PREVIOUS".equals(normalizedMode) && !"BASELINE".equals(normalizedMode)) {
			return deniedReport("INVALID_ROLLBACK_MODE", "不支持的回滚模式: " + normalizedMode + " (仅支持 TX/PREVIOUS/BASELINE)",
					"", "", effectiveTrace);
		}
		if ("TX".equals(normalizedMode) && (txId == null || txId.isBlank())) {
			return deniedReport("INVALID_TX_ID", "mode=TX 回滚必须指定 txId", "", "", effectiveTrace);
		}
		if (reason == null || reason.isBlank()) {
			return deniedReport("INVALID_PARAMS", "回滚原因 reason 不能为空", "", "", effectiveTrace);
		}

		acquireSingleFlightOrThrow("已有进行中的集群代码热更新或回滚操作，请等待完成后重试");
		try {
			String cleanTxId = txId != null ? txId.trim() : "";
			String currentServerId = getCurrentServerId();
			List<String> targetServers = resolveActiveGameServerIds();

			Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
			for (String serverId : targetServers) {
				boolean local = isLocalServer(serverId, currentServerId);
				CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
				futures.put(serverId, cf);
				Thread.ofVirtual()
						.name("gm-hotupdate-cluster-rollback-" + serverId)
						.start(() -> {
							if (local) {
								Map<String, Object> localRes = getLocalManager()
										.rollback(normalizedMode, cleanTxId, operator, reason);
								localRes.put("serverId", serverId);
								localRes.put("local", true);
								localRes.put("timedOut", false);
								cf.complete(localRes);
							} else {
								cf.complete(executeRemoteRollback(serverId, normalizedMode, cleanTxId, operator, reason, effectiveTrace));
							}
						});
			}

			List<Map<String, Object>> nodeResults = new ArrayList<>(targetServers.size());
			int rolledBackCount = 0;
			int alreadyAtBaselineCount = 0;
			int errorCount = 0;

			for (CompletableFuture<Map<String, Object>> cf : futures.values()) {
				Map<String, Object> nodeRes = cf.join();
				nodeResults.add(nodeRes);
				if (Boolean.TRUE.equals(nodeRes.get("ok"))) {
					if ("ALREADY_AT_BASELINE".equals(nodeRes.get("status"))) {
						alreadyAtBaselineCount++;
					} else {
						rolledBackCount++;
					}
				} else {
					errorCount++;
				}
			}

			boolean ok = errorCount == 0;
			boolean consistent = errorCount == 0;
			String summary;
			if (ok) {
				summary = "全集群代码热更新回滚完成 (mode=" + normalizedMode + ", rolledBack=" + rolledBackCount
						+ ", alreadyAtBaseline=" + alreadyAtBaselineCount + ", nodes=" + targetServers.size() + ")";
			} else {
				summary = "集群代码热更新回滚部分节点异常 (mode=" + normalizedMode + ", errors=" + errorCount + "/" + targetServers.size() + ")";
			}

			Map<String, Object> report = new LinkedHashMap<>();
			report.put("ok", ok);
			report.put("status", ok ? "ROLLED_BACK" : "ROLLBACK_PARTIAL_FAILED");
			report.put("consistent", consistent);
			report.put("mode", normalizedMode);
			report.put("txId", cleanTxId);
			report.put("scope", SCOPE_GAME_CLUSTER);
			report.put("targetServerIds", targetServers);
			report.put("nodeCount", targetServers.size());
			report.put("rolledBackCount", rolledBackCount);
			report.put("alreadyAtBaselineCount", alreadyAtBaselineCount);
			report.put("errorCount", errorCount);
			report.put("nodes", nodeResults);
			report.put("summary", summary);
			report.put("traceId", effectiveTrace);
			return report;
		} finally {
			singleFlightLock.unlock();
		}
	}

	/**
	 * 查询本服或全集群脱敏热更新状态与一致性矩阵（不泄露物理目录路径与原始字节码）。
	 */
	public Map<String, Object> queryClusterStatus(boolean cluster) {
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
					.name("gm-hotupdate-cluster-status-" + serverId)
					.start(() -> {
						if (local) {
							Map<String, Object> snap = getLocalManager().buildLocalStatusSnapshot(serverId);
							snap.put("local", true);
							snap.put("timedOut", false);
							cf.complete(snap);
						} else {
							cf.complete(executeRemoteStatus(serverId));
						}
					});
		}

		List<Map<String, Object>> nodeSnapshots = new ArrayList<>(targetServers.size());
		List<Map<String, Object>> localBatches = Collections.emptyList();
		Map<String, Object> localModifiedClasses = Collections.emptyMap();
		boolean allQueryOk = true;
		boolean consistent = true;
		Map<String, String> baselineActiveSig = null;

		for (CompletableFuture<Map<String, Object>> cf : futures.values()) {
			Map<String, Object> snap = cf.join();
			nodeSnapshots.add(snap);
			if (Boolean.TRUE.equals(snap.get("local"))) {
				if (snap.get("batches") instanceof List<?> list) {
					@SuppressWarnings("unchecked")
					List<Map<String, Object>> casted = (List<Map<String, Object>>) list;
					localBatches = casted;
				}
				if (snap.get("modifiedClasses") instanceof Map<?, ?> map) {
					@SuppressWarnings("unchecked")
					Map<String, Object> casted = (Map<String, Object>) map;
					localModifiedClasses = casted;
				}
			}
			if (!Boolean.TRUE.equals(snap.get("ok"))) {
				allQueryOk = false;
				consistent = false;
				continue;
			}
			Map<String, String> activeSig = extractModifiedSignature(snap);
			if (baselineActiveSig == null) {
				baselineActiveSig = activeSig;
			} else if (!baselineActiveSig.equals(activeSig)) {
				consistent = false;
			}
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("scope", SCOPE_GAME_CLUSTER);
		result.put("scopeDescription", "三期代码热更新适用范围为 GameServer 集群 (PointToPoint RPC)；LoginServer 与 CrossServer 保持启动无损降级保护。");
		result.put("enabled", GmSecurityPolicy.isCodeHotUpdateEnabled());
		result.put("serverId", currentServerId);
		result.put("cluster", cluster);
		result.put("consistent", allQueryOk && consistent);
		result.put("targetServerIds", targetServers);
		result.put("nodeCount", targetServers.size());
		result.put("batches", localBatches);
		result.put("modifiedClasses", localModifiedClasses);
		result.put("nodes", nodeSnapshots);
		return result;
	}

	public void clearTokensForTest() {
		singleFlightLock.lock();
		try {
			dryRunTokens.clear();
		} finally {
			singleFlightLock.unlock();
		}
	}

	private void acquireSingleFlightOrThrow(String msg) {
		if (!singleFlightLock.tryLock()) {
			throw new HotUpdateConflictException(msg);
		}
	}

	private void storeDryRunTokenLocked(DryRunTokenRecord record) {
		pruneExpiredTokensLocked();
		dryRunTokens.put(record.token(), record);
		while (dryRunTokens.size() > MAX_CACHED_DRYRUN_TOKENS) {
			Iterator<String> it = dryRunTokens.keySet().iterator();
			if (it.hasNext()) {
				it.next();
				it.remove();
			} else {
				break;
			}
		}
	}

	private void pruneExpiredTokensLocked() {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<String, DryRunTokenRecord>> it = dryRunTokens.entrySet().iterator();
		while (it.hasNext()) {
			if (it.next().getValue().expiresAtEpochMs() <= now) {
				it.remove();
			}
		}
	}

	private Map<String, Object> executeRemoteDryRun(
			String serverId, String artifactName, String expectedSha256, String operator, String reason, String traceId) {
		Map<String, Object> req = new LinkedHashMap<>();
		req.put("artifactName", artifactName);
		req.put("expectedSha256", expectedSha256);
		req.put("operator", operator);
		req.put("reason", reason);
		req.put("traceId", traceId);
		return invokeRemote(serverId, getApplyTimeoutMs(), "RPC DryRun",
				proxy -> proxy.dryRunCodeHotUpdate(JsonUtil.toJsonString(req)));
	}

	private Map<String, Object> executeRemoteApply(
			String serverId, String txId, String artifactName, String expectedSha256,
			Map<String, String> expectedBaselines, String operator, String reason, String traceId) {
		Map<String, Object> req = new LinkedHashMap<>();
		req.put("txId", txId);
		req.put("artifactName", artifactName);
		req.put("expectedSha256", expectedSha256);
		req.put("expectedClassCurrentSha256Map", expectedBaselines != null ? expectedBaselines : Collections.emptyMap());
		req.put("operator", operator);
		req.put("reason", reason);
		req.put("traceId", traceId);
		return invokeRemote(serverId, getApplyTimeoutMs(), "RPC Apply",
				proxy -> proxy.applyCodeHotUpdate(JsonUtil.toJsonString(req)));
	}

	private Map<String, Object> executeRemoteRollback(
			String serverId, String mode, String txId, String operator, String reason, String traceId) {
		Map<String, Object> req = new LinkedHashMap<>();
		req.put("mode", mode);
		req.put("txId", txId);
		req.put("operator", operator);
		req.put("reason", reason);
		req.put("traceId", traceId);
		return invokeRemote(serverId, getControlTimeoutMs(), "RPC Rollback",
				proxy -> proxy.rollbackCodeHotUpdate(JsonUtil.toJsonString(req)));
	}

	private Map<String, Object> executeRemoteStatus(String serverId) {
		return invokeRemote(serverId, getControlTimeoutMs(), "RPC Status", GameServerInterface::queryCodeHotUpdateStatus);
	}

	@FunctionalInterface
	private interface RemoteCall {
		Future<String> call(GameServerInterface proxy);
	}

	private Map<String, Object> invokeRemote(String serverId, long timeoutMs, String opLabel, RemoteCall call) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		res.put("local", false);
		res.put("timedOut", false);
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = call.call(proxy);
			String json = AsyncUtils.await(fut, timeoutMs, TimeUnit.MILLISECONDS);
			if (json == null || json.isBlank()) {
				res.put("ok", false);
				res.put("error", opLabel + " 返回空响应");
				return res;
			}
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", opLabel + " 响应解析失败");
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
			res.put("error", (timedOut ? opLabel + " 超时: " : opLabel + " 失败: ") + CodeHotUpdateManager.describeThrowable(t));
		}
		return res;
	}

	private static boolean isTimeoutCause(Throwable t) {
		Throwable cur = t;
		for (int i = 0; i < 12 && cur != null; i++) {
			if (cur instanceof TimeoutException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	private static List<String> extractStringList(Object raw) {
		if (!(raw instanceof List<?> list)) {
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<>(list.size());
		for (Object item : list) {
			if (item != null) {
				out.add(String.valueOf(item));
			}
		}
		return out;
	}

	private static Map<String, String> extractStringMap(Object raw) {
		Map<String, String> out = new TreeMap<>();
		if (raw instanceof Map<?, ?> map) {
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				if (entry.getKey() != null && entry.getValue() != null) {
					out.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
				}
			}
		}
		return out;
	}

	private static Map<String, String> extractModifiedSignature(Map<String, Object> snap) {
		Map<String, String> sig = new TreeMap<>();
		Object obj = snap.get("modifiedClasses");
		if (obj instanceof Map<?, ?> map) {
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				String cls = String.valueOf(entry.getKey());
				if (entry.getValue() instanceof Map<?, ?> info && info.get("currentSha256") != null) {
					sig.put(cls, String.valueOf(info.get("currentSha256")));
				}
			}
		}
		return sig;
	}

	private static Map<String, Object> deniedReport(
			String status, String summary, String artifactName, String expectedSha256, String traceId) {
		Map<String, Object> denied = new LinkedHashMap<>();
		denied.put("ok", false);
		denied.put("status", status);
		denied.put("consistent", true);
		denied.put("rolledBack", false);
		denied.put("rollbackAllClean", true);
		denied.put("scope", SCOPE_GAME_CLUSTER);
		denied.put("artifactName", artifactName != null ? artifactName : "");
		denied.put("expectedSha256", expectedSha256 != null ? expectedSha256 : "");
		denied.put("nodes", Collections.emptyList());
		denied.put("summary", summary);
		denied.put("traceId", traceId);
		return denied;
	}
}
