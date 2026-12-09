package cn.game.games.net.game.gm.repair;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.DateUtil;

/**
 * 受控异步批量修数管理器：支持去重、硬上限、节流、熔断、主动取消、热补丁 SHA-256 透传与逐人 Diff 汇总。
 * 不占用 HTTP / Vert.x Worker 同步等待，每个玩家独立复用 OpsRepairService 完整链路。
 *
 * @author shuyongqiang
 */
public class OpsRepairBatchManager {

	private static final Logger log = LoggerFactory.getLogger(OpsRepairBatchManager.class);

	public static final String PROP_BATCH_MAX_SIZE = "gm.repair.batchMaxSize";
	public static final int HARD_MAX_BATCH_SIZE = 200;
	public static final int DEFAULT_THROTTLE_MS = 100;
	public static final int MAX_THROTTLE_MS = 5000;
	public static final int DEFAULT_FAIL_FAST_THRESHOLD = 5;
	private static final int MAX_RETAINED_BATCHES = 100;

	private static volatile OpsRepairBatchManager instance;

	private final OpsRepairService customRepairService;
	private final ConcurrentHashMap<String, BatchTask> tasks = new ConcurrentHashMap<>();
	private final ConcurrentLinkedDeque<String> taskOrder = new ConcurrentLinkedDeque<>();

	public OpsRepairBatchManager() {
		this(null);
	}

	public OpsRepairBatchManager(OpsRepairService repairService) {
		this.customRepairService = repairService;
	}

	public static OpsRepairBatchManager getInstance() {
		OpsRepairBatchManager current = instance;
		if (current == null) {
			synchronized (OpsRepairBatchManager.class) {
				current = instance;
				if (current == null) {
					current = new OpsRepairBatchManager();
					instance = current;
				}
			}
		}
		return current;
	}

	private OpsRepairService resolveRepairService() {
		return customRepairService != null ? customRepairService : OpsRepairService.getInstance();
	}

	/**
	 * 解析当前有效批量人数上限（可经 -Dgm.repair.batchMaxSize 调低，但绝不可突破 200 硬上限）
	 *
	 * @return 有效批量上限 [1, 200]
	 */
	public static int resolveEffectiveMaxBatchSize() {
		String configured = System.getProperty(PROP_BATCH_MAX_SIZE);
		if (configured != null && !configured.isBlank()) {
			try {
				int val = Integer.parseInt(configured.trim());
				if (val > 0) {
					return Math.min(val, HARD_MAX_BATCH_SIZE);
				}
			} catch (NumberFormatException ignored) {
				log.warn("忽略非法批量修数上限配置 {}={}", PROP_BATCH_MAX_SIZE, configured);
			}
		}
		return HARD_MAX_BATCH_SIZE;
	}

	/**
	 * 异步提交批量修数任务（兼容一期 10 参签名）
	 */
	public GmResult submitBatch(
			String repairId,
			List<Long> rawPlayerIds,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			int throttleMs,
			boolean failFast,
			int failFastThreshold) {
		return submitBatch(repairId, rawPlayerIds, paramsJson, reason, dryRun, operator,
				kickAfterRepair, throttleMs, failFast, failFastThreshold, "");
	}

	/**
	 * 异步提交批量修数任务（支持透传热补丁 expectedPatchSha256 与提交者角色捕获）
	 *
	 * @param repairId 修数算子 ID（显式禁止 dataFix）
	 * @param rawPlayerIds 目标玩家 ID 列表（自动去重保序）
	 * @param paramsJson 修数入参 JSON
	 * @param reason 修数原因（必填）
	 * @param dryRun 是否演练模式
	 * @param operator 操作人标识
	 * @param kickAfterRepair 在线真实修数落盘后是否安全踢下线
	 * @param throttleMs 逐人节流间隔毫秒 [0, 5000]
	 * @param failFast 是否首错即熔断（true 时阈值强制为 1）
	 * @param failFastThreshold 连续失败熔断阈值（默认 5）
	 * @param expectedPatchSha256 预期热补丁 SHA-256 摘要（补丁算子必填）
	 * @return 包含 batchId 与初始状态快照的 GmResult
	 */
	public GmResult submitBatch(
			String repairId,
			List<Long> rawPlayerIds,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			int throttleMs,
			boolean failFast,
			int failFastThreshold,
			String expectedPatchSha256) {
		return submitBatchInternal(
				repairId,
				rawPlayerIds,
				paramsJson,
				reason,
				dryRun,
				operator,
				OpsRepairService.getAuthenticatedRole(),
				kickAfterRepair,
				throttleMs,
				failFast,
				failFastThreshold,
				expectedPatchSha256,
				false,
				null);
	}

	/**
	 * 包级/受控内部批量提交入口：显式接收调用方角色、是否抑制子批 DryRun 凭证签发与终态回调，
	 * 供上层 {@link OpsRepairMegaJobManager} 在虚拟线程内安全切片调度（零 ThreadLocal 丢失与零淘汰竞态）。
	 */
	GmResult submitBatchInternal(
			String repairId,
			List<Long> rawPlayerIds,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			GmRole explicitRole,
			boolean kickAfterRepair,
			int throttleMs,
			boolean failFast,
			int failFastThreshold,
			String expectedPatchSha256,
			boolean suppressDryRunCredentialGrant,
			Consumer<ChunkCompletionSnapshot> onTerminalCallback) {

		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空");
		}
		String trimmedRepairId = repairId.trim();
		if ("dataFix".equalsIgnoreCase(trimmedRepairId)) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "批量修数严禁调用全库扫描算子 dataFix");
		}
		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空");
		}

		GmRole callerRole = explicitRole != null ? explicitRole : OpsRepairService.getAuthenticatedRole();
		String trimmedExpectedSha = expectedPatchSha256 != null ? expectedPatchSha256.trim() : "";

		OpsRepairService repairService = resolveRepairService();
		GmRole prevRole = OpsRepairService.getAuthenticatedRole();
		OpsRepairService.setAuthenticatedRole(callerRole);
		GmResult precheck;
		try {
			precheck = repairService.validateOperatorAndParams(trimmedRepairId, paramsJson, dryRun, trimmedExpectedSha);
		} finally {
			OpsRepairService.setAuthenticatedRole(prevRole);
		}
		if (precheck != null && !precheck.isOk()) {
			return precheck;
		}

		if (rawPlayerIds == null || rawPlayerIds.isEmpty()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerIds 不能为空");
		}

		Set<Long> uniqueSet = new LinkedHashSet<>();
		for (Long pid : rawPlayerIds) {
			if (pid == null || pid <= 0) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerIds 包含非法玩家 ID: " + pid);
			}
			uniqueSet.add(pid);
		}
		if (uniqueSet.isEmpty()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "去重后的 playerIds 不能为空");
		}

		int maxBatchSize = resolveEffectiveMaxBatchSize();
		if (uniqueSet.size() > maxBatchSize) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error,
					"批量修数玩家数超出上限: 请求=" + uniqueSet.size() + ", 上限=" + maxBatchSize);
		}

		int effectiveThrottleMs = Math.min(Math.max(throttleMs, 0), MAX_THROTTLE_MS);
		int effectiveThreshold = failFast ? 1 : (failFastThreshold > 0 ? failFastThreshold : DEFAULT_FAIL_FAST_THRESHOLD);
		String effectiveOperator = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
		String batchId = "batch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		List<Long> deduplicatedIds = new ArrayList<>(uniqueSet);
		int duplicateRemovedCount = rawPlayerIds.size() - deduplicatedIds.size();

		BatchTask task = new BatchTask(
				batchId,
				trimmedRepairId,
				deduplicatedIds,
				duplicateRemovedCount,
				paramsJson != null ? paramsJson : "{}",
				reason.trim(),
				dryRun,
				effectiveOperator,
				callerRole,
				trimmedExpectedSha,
				kickAfterRepair && !dryRun,
				effectiveThrottleMs,
				failFast,
				effectiveThreshold,
				suppressDryRunCredentialGrant,
				onTerminalCallback);

		registerTask(task);
		Thread worker = Thread.ofVirtual()
				.name("ops-repair-" + batchId)
				.start(() -> executeBatchTask(task, repairService));
		task.workerThread.set(worker);

		GmResult result = GmResult.success("批量修数任务已提交: " + batchId, task.toSnapshotMap());
		result.withDryRun(dryRun).withTraceId(batchId);
		return result;
	}

	/**
	 * 查询批量任务状态与逐人明细（向后兼容无分页签名）
	 *
	 * @param batchId 批次 ID
	 * @return 状态快照，不存在返回 null
	 */
	public Map<String, Object> getBatchStatus(String batchId) {
		if (batchId == null || batchId.isBlank()) {
			return null;
		}
		BatchTask task = tasks.get(batchId.trim());
		return task != null ? task.toSnapshotMap() : null;
	}

	/**
	 * 分页查询批量任务状态与逐人明细（避免反复全量拷贝 items）
	 *
	 * @param batchId 批次 ID
	 * @param offset 起始偏移量（>= 0）
	 * @param limit 每页条数（1..HARD_MAX_BATCH_SIZE）
	 * @return 包含 offset/limit/totalItems 元信息的状态快照，不存在返回 null
	 */
	public Map<String, Object> getBatchStatus(String batchId, int offset, int limit) {
		if (batchId == null || batchId.isBlank()) {
			return null;
		}
		BatchTask task = tasks.get(batchId.trim());
		if (task == null) {
			return null;
		}
		int safeOffset = Math.max(0, offset);
		int safeLimit = limit > 0 ? Math.min(limit, HARD_MAX_BATCH_SIZE) : 50;
		return task.toPagedSnapshotMap(safeOffset, safeLimit);
	}

	/**
	 * 判断当前 retained 任务数（供测试校验内存淘汰边界）
	 */
	public int getRetainedBatchCount() {
		return tasks.size();
	}

	/**
	 * 判断单人失败摘要是否属于热补丁排空/卸载/版本漂移错误
	 */
	public static boolean isPatchUnavailableError(String summary) {
		if (summary == null || summary.isBlank()) {
			return false;
		}
		return summary.contains("DRAINING")
				|| summary.contains("未知具名修数算子")
				|| summary.contains("SHA-256 版本不一致")
				|| summary.contains("排空卸载")
				|| summary.contains("热补丁修数开关未启用")
				|| summary.contains("补丁算子实例不可用");
	}

	/**
	 * 主动中止在途批量任务
	 *
	 * @param batchId 批次 ID
	 * @param operator 操作人
	 * @return 更新后的状态快照，不存在返回 null
	 */
	public Map<String, Object> cancelBatch(String batchId, String operator) {
		if (batchId == null || batchId.isBlank()) {
			return null;
		}
		BatchTask task = tasks.get(batchId.trim());
		if (task == null) {
			return null;
		}
		if (task.cancelled.compareAndSet(false, true)) {
			task.cancelledBy = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
			Thread worker = task.workerThread.get();
			if (worker != null && worker.isAlive()) {
				worker.interrupt();
			}
			log.info("批量修数任务收到中止指令 batchId={}, operator={}", batchId, task.cancelledBy);
		}
		return task.toSnapshotMap();
	}

	/**
	 * 解析逗号/换行/空格分隔的玩家 ID 文本
	 *
	 * @param rawText 原始文本
	 * @return 解析出的玩家 ID 列表
	 */
	public static List<Long> parsePlayerIdsText(String rawText) {
		if (rawText == null || rawText.isBlank()) {
			return Collections.emptyList();
		}
		String[] tokens = rawText.trim().split("[,;\\s]+");
		List<Long> ids = new ArrayList<>(tokens.length);
		for (String token : tokens) {
			if (token == null || token.isBlank()) {
				continue;
			}
			try {
				ids.add(Long.parseLong(token.trim()));
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("playerIds 包含非整数值: " + token);
			}
		}
		return ids;
	}

	private void registerTask(BatchTask task) {
		tasks.put(task.batchId, task);
		taskOrder.addLast(task.batchId);
		int maxChecks = taskOrder.size();
		int checked = 0;
		while (taskOrder.size() > MAX_RETAINED_BATCHES && checked < maxChecks) {
			checked++;
			String oldest = taskOrder.pollFirst();
			if (oldest == null) {
				break;
			}
			if (oldest.equals(task.batchId)) {
				taskOrder.addLast(oldest);
				continue;
			}
			BatchTask candidate = tasks.get(oldest);
			if (candidate == null || candidate.isTerminal()) {
				tasks.remove(oldest);
			} else {
				taskOrder.addLast(oldest);
			}
		}
	}

	private void executeBatchTask(BatchTask task, OpsRepairService repairService) {
		task.status = "RUNNING";
		task.startedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		OpsRepairService.setAuthenticatedOperator(task.operator);
		OpsRepairService.setAuthenticatedRole(task.operatorRole);
		OpsRepairService.setCurrentBatchId(task.batchId);
		int consecutiveFailures = 0;
		String lastExecutedServerId = "";
		boolean isPatchTask = !OpsRepairService.isBuiltInRepairId(task.repairId);
		boolean abortedPatchUnloaded = false;
		String abortPatchReason = "";
		List<Map<String, Object>> failedSamples = new ArrayList<>();
		try {
			int total = task.playerIds.size();
			for (int i = 0; i < total; i++) {
				long pid = task.playerIds.get(i);
				if (task.cancelled.get()) {
					markRemainingSkipped(task, i, "SKIPPED_CANCELLED", "任务已被手动中止");
					break;
				}
				if (task.circuitOpen.get()) {
					markRemainingSkipped(task, i, "SKIPPED_CIRCUIT_OPEN",
							"连续失败达到熔断阈值(" + task.failFastThreshold + ")，自动跳过剩余玩家");
					break;
				}
				if (!task.processedPlayerIds.add(pid)) {
					continue;
				}

				long itemStartNs = System.nanoTime();
				GmResult itemResult;
				try {
					itemResult = repairService.execute(
							task.repairId,
							pid,
							task.paramsJson,
							task.reason,
							task.dryRun,
							task.operator,
							task.kickAfterRepair,
							task.expectedPatchSha256,
							null);
				} catch (Throwable t) {
					log.error("批量修数单人执行未捕获异常 batchId={}, playerId={}", task.batchId, pid, t);
					itemResult = GmResult.fail(ErrorMsgEnum.unknown, "单人执行异常: " + t.getMessage());
				}
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - itemStartNs);

				if (!itemResult.isOk() && isPatchTask && isPatchUnavailableError(itemResult.getSummary())) {
					abortedPatchUnloaded = true;
					abortPatchReason = itemResult.getSummary() != null ? itemResult.getSummary() : "补丁已排空卸载或版本不一致";
					Map<String, Object> abortedItem = new LinkedHashMap<>();
					abortedItem.put("playerId", pid);
					abortedItem.put("ok", false);
					abortedItem.put("status", "SKIPPED_PATCH_UNLOADED");
					abortedItem.put("errorCode", itemResult.getErrorCode());
					abortedItem.put("errorName", "SKIPPED_PATCH_UNLOADED");
					abortedItem.put("summary", abortPatchReason);
					abortedItem.put("traceId", itemResult.getTraceId());
					abortedItem.put("diff", Collections.emptyList());
					abortedItem.put("elapsedMs", elapsedMs);
					task.items.add(abortedItem);
					task.skippedCount.incrementAndGet();
					task.processedCount.incrementAndGet();
					markRemainingSkipped(task, i + 1, "SKIPPED_PATCH_UNLOADED", abortPatchReason);
					log.warn("批量热补丁任务检测到补丁排空/卸载/版本不一致，立即中止本批 batchId={}, repairId={}, reason={}",
							task.batchId, task.repairId, abortPatchReason);
					break;
				}

				Map<String, Object> itemMap = new LinkedHashMap<>();
				itemMap.put("playerId", pid);
				itemMap.put("ok", itemResult.isOk());
				itemMap.put("status", itemResult.isOk() ? "SUCCESS" : "FAILED");
				itemMap.put("errorCode", itemResult.getErrorCode());
				itemMap.put("errorName", itemResult.getErrorName());
				itemMap.put("summary", itemResult.getSummary());
				itemMap.put("traceId", itemResult.getTraceId());
				itemMap.put("diff", itemResult.getDiff() != null ? itemResult.getDiff() : Collections.emptyList());
				itemMap.put("elapsedMs", elapsedMs);
				if (itemResult.getData() instanceof Map<?, ?> dataMap) {
					if (dataMap.containsKey("executedServerId")) {
						Object sid = dataMap.get("executedServerId");
						itemMap.put("executedServerId", sid);
						if (sid != null && !String.valueOf(sid).isBlank()) {
							lastExecutedServerId = String.valueOf(sid);
						}
					}
					if (dataMap.containsKey("kickTriggered")) {
						itemMap.put("kickTriggered", dataMap.get("kickTriggered"));
					}
					if (dataMap.containsKey("kickOk")) {
						itemMap.put("kickOk", dataMap.get("kickOk"));
					}
				}
				task.items.add(itemMap);
				task.processedCount.incrementAndGet();

				if (itemResult.isOk()) {
					task.successCount.incrementAndGet();
					consecutiveFailures = 0;
				} else {
					task.failCount.incrementAndGet();
					if (failedSamples.size() < OpsRepairMegaJobManager.MAX_FAILED_SAMPLES_PER_CHUNK) {
						Map<String, Object> sample = new LinkedHashMap<>();
						sample.put("playerId", pid);
						sample.put("errorCode", itemResult.getErrorCode());
						sample.put("errorName", itemResult.getErrorName());
						sample.put("summary", itemResult.getSummary());
						failedSamples.add(sample);
					}
					consecutiveFailures++;
					if (consecutiveFailures >= task.failFastThreshold) {
						task.circuitOpen.set(true);
						log.warn("批量修数触发熔断 batchId={}, consecutiveFailures={}, threshold={}",
								task.batchId, consecutiveFailures, task.failFastThreshold);
					}
				}

				if (task.throttleMs > 0 && i + 1 < total && !task.cancelled.get() && !task.circuitOpen.get()) {
					try {
						Thread.sleep(task.throttleMs);
					} catch (InterruptedException ie) {
						if (task.cancelled.get()) {
							markRemainingSkipped(task, i + 1, "SKIPPED_CANCELLED", "任务已被手动中止");
							break;
						}
						Thread.currentThread().interrupt();
						markRemainingSkipped(task, i + 1, "SKIPPED_CANCELLED", "执行线程被中断");
						break;
					}
				}
			}

			if (abortedPatchUnloaded) {
				task.status = "ABORTED_PATCH_UNLOADED";
			} else if (task.cancelled.get()) {
				task.status = "CANCELLED";
			} else if (task.circuitOpen.get()) {
				task.status = "CIRCUIT_OPEN";
			} else if (task.failCount.get() == 0) {
				task.status = "COMPLETED";
			} else if (task.successCount.get() == 0) {
				task.status = "FAILED";
			} else {
				task.status = "PARTIAL_FAILED";
			}

			// 批量 DryRun 凭证门禁：仅当 COMPLETED 且 failCount==0 且 successCount>0 且未抑制签发时解锁，严禁 PARTIAL_FAILED/CIRCUIT_OPEN/CANCELLED/ABORTED 解锁
			if (task.dryRun
					&& !task.suppressDryRunCredentialGrant
					&& "COMPLETED".equals(task.status)
					&& task.failCount.get() == 0
					&& task.successCount.get() > 0
					&& isPatchTask
					&& !task.expectedPatchSha256.isBlank()) {
				long samplePid = task.playerIds.isEmpty() ? 0L : task.playerIds.get(0);
				repairService.recordBatchPatchDryRunVerified(
						task.repairId,
						task.expectedPatchSha256,
						task.operator,
						samplePid,
						lastExecutedServerId);
			}
		} catch (Throwable t) {
			log.error("批量修数执行异常终止 batchId={}", task.batchId, t);
			task.status = "FAILED";
		} finally {
			task.finishedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
			OpsRepairService.clearCurrentBatchId();
			OpsRepairService.clearAuthenticatedRole();
			OpsRepairService.clearAuthenticatedOperator();
			if (task.onTerminalCallback != null) {
				try {
					String chunkSummaryMsg = abortedPatchUnloaded
							? abortPatchReason
							: ("status=" + task.status + ", ok=" + task.successCount.get()
									+ ", fail=" + task.failCount.get() + ", skipped=" + task.skippedCount.get());
					task.onTerminalCallback.accept(new ChunkCompletionSnapshot(
							task.batchId,
							task.status,
							task.processedCount.get(),
							task.successCount.get(),
							task.failCount.get(),
							task.skippedCount.get(),
							task.circuitOpen.get(),
							task.cancelled.get(),
							lastExecutedServerId,
							Collections.unmodifiableList(failedSamples),
							chunkSummaryMsg));
				} catch (Throwable callbackErr) {
					log.error("触发批量任务终态回调异常 batchId={}", task.batchId, callbackErr);
				}
			}
		}
	}

	/**
	 * 供上层超大规模分批调度器消费的子批终态轻量摘要快照（不含全量逐人 items，防止 OOM）。
	 */
	public record ChunkCompletionSnapshot(
			String batchId,
			String status,
			int processed,
			int successCount,
			int failCount,
			int skippedCount,
			boolean circuitOpen,
			boolean cancelled,
			String lastExecutedServerId,
			List<Map<String, Object>> failedSamples,
			String summary) {
	}

	private void markRemainingSkipped(BatchTask task, int startIndex, String skipStatus, String reason) {
		for (int j = startIndex; j < task.playerIds.size(); j++) {
			long skippedPid = task.playerIds.get(j);
			if (!task.processedPlayerIds.add(skippedPid)) {
				continue;
			}
			Map<String, Object> itemMap = new LinkedHashMap<>();
			itemMap.put("playerId", skippedPid);
			itemMap.put("ok", false);
			itemMap.put("status", skipStatus);
			itemMap.put("errorCode", ErrorMsgEnum.unknown.getId());
			itemMap.put("errorName", skipStatus);
			itemMap.put("summary", reason);
			itemMap.put("traceId", task.batchId);
			itemMap.put("diff", Collections.emptyList());
			itemMap.put("elapsedMs", 0L);
			task.items.add(itemMap);
			task.skippedCount.incrementAndGet();
			task.processedCount.incrementAndGet();
		}
	}

	private static final class BatchTask {
		final String batchId;
		final String repairId;
		final List<Long> playerIds;
		final int duplicateRemovedCount;
		final String paramsJson;
		final String reason;
		final boolean dryRun;
		final String operator;
		final GmRole operatorRole;
		final String expectedPatchSha256;
		final boolean kickAfterRepair;
		final int throttleMs;
		final boolean failFast;
		final int failFastThreshold;
		final boolean suppressDryRunCredentialGrant;
		final Consumer<ChunkCompletionSnapshot> onTerminalCallback;
		final String createdAt;

		final Set<Long> processedPlayerIds = ConcurrentHashMap.newKeySet();
		final CopyOnWriteArrayList<Map<String, Object>> items = new CopyOnWriteArrayList<>();
		final AtomicInteger processedCount = new AtomicInteger();
		final AtomicInteger successCount = new AtomicInteger();
		final AtomicInteger failCount = new AtomicInteger();
		final AtomicInteger skippedCount = new AtomicInteger();
		final AtomicBoolean circuitOpen = new AtomicBoolean(false);
		final AtomicBoolean cancelled = new AtomicBoolean(false);
		final AtomicReference<Thread> workerThread = new AtomicReference<>();

		volatile String status = "PENDING";
		volatile String startedAt = "";
		volatile String finishedAt = "";
		volatile String cancelledBy = "";

		BatchTask(
				String batchId,
				String repairId,
				List<Long> playerIds,
				int duplicateRemovedCount,
				String paramsJson,
				String reason,
				boolean dryRun,
				String operator,
				GmRole operatorRole,
				String expectedPatchSha256,
				boolean kickAfterRepair,
				int throttleMs,
				boolean failFast,
				int failFastThreshold,
				boolean suppressDryRunCredentialGrant,
				Consumer<ChunkCompletionSnapshot> onTerminalCallback) {
			this.batchId = batchId;
			this.repairId = repairId;
			this.playerIds = Collections.unmodifiableList(playerIds);
			this.duplicateRemovedCount = duplicateRemovedCount;
			this.paramsJson = paramsJson;
			this.reason = reason;
			this.dryRun = dryRun;
			this.operator = operator;
			this.operatorRole = operatorRole;
			this.expectedPatchSha256 = expectedPatchSha256 != null ? expectedPatchSha256 : "";
			this.kickAfterRepair = kickAfterRepair;
			this.throttleMs = throttleMs;
			this.failFast = failFast;
			this.failFastThreshold = failFastThreshold;
			this.suppressDryRunCredentialGrant = suppressDryRunCredentialGrant;
			this.onTerminalCallback = onTerminalCallback;
			this.createdAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		}

		boolean isTerminal() {
			String s = this.status;
			return "COMPLETED".equals(s) || "PARTIAL_FAILED".equals(s)
					|| "FAILED".equals(s) || "CIRCUIT_OPEN".equals(s)
					|| "CANCELLED".equals(s) || "ABORTED_PATCH_UNLOADED".equals(s);
		}

		Map<String, Object> toSnapshotMap() {
			Map<String, Object> map = buildBaseSnapshotMap();
			List<Map<String, Object>> snapshotItems = new ArrayList<>(items);
			map.put("totalItems", snapshotItems.size());
			map.put("offset", 0);
			map.put("limit", snapshotItems.size());
			map.put("items", snapshotItems);
			return map;
		}

		Map<String, Object> toPagedSnapshotMap(int offset, int limit) {
			Map<String, Object> map = buildBaseSnapshotMap();
			List<Map<String, Object>> snapshotItems = new ArrayList<>(items);
			int totalItems = snapshotItems.size();
			List<Map<String, Object>> pageItems;
			if (offset >= totalItems) {
				pageItems = Collections.emptyList();
			} else {
				int end = Math.min(totalItems, offset + limit);
				pageItems = new ArrayList<>(snapshotItems.subList(offset, end));
			}
			map.put("totalItems", totalItems);
			map.put("offset", offset);
			map.put("limit", limit);
			map.put("items", pageItems);
			return map;
		}

		private Map<String, Object> buildBaseSnapshotMap() {
			Map<String, Object> map = new LinkedHashMap<>();
			map.put("batchId", batchId);
			map.put("status", status);
			map.put("terminal", isTerminal());
			map.put("repairId", repairId);
			if (!expectedPatchSha256.isBlank()) {
				map.put("expectedPatchSha256", expectedPatchSha256);
			}
			map.put("reason", reason);
			map.put("operator", operator);
			map.put("dryRun", dryRun);
			map.put("kickAfterRepair", kickAfterRepair);
			map.put("throttleMs", throttleMs);
			map.put("failFast", failFast);
			map.put("failFastThreshold", failFastThreshold);
			map.put("total", playerIds.size());
			map.put("duplicateRemovedCount", duplicateRemovedCount);
			map.put("processed", processedCount.get());
			map.put("successCount", successCount.get());
			map.put("failCount", failCount.get());
			map.put("skippedCount", skippedCount.get());
			map.put("circuitOpen", circuitOpen.get());
			map.put("cancelled", cancelled.get());
			map.put("cancelledBy", cancelledBy);
			map.put("createdAt", createdAt);
			map.put("startedAt", startedAt);
			map.put("finishedAt", finishedAt);
			return map;
		}
	}
}
