package cn.game.games.net.game.gm.repair;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.DateUtil;

/**
 * 上层超大规模（10,000 ~ 50,000 玩家）自动分批串行修数调度器：
 * <ul>
 *   <li>严格尊重底层 {@link OpsRepairBatchManager#HARD_MAX_BATCH_SIZE} (=200) 硬上限不变，自动去重保序并压缩存储为原始 {@code long[]} 数组；</li>
 *   <li>在独立虚拟线程中按每批 &lt;= 200 人自动切片串行提交至 {@link OpsRepairBatchManager#submitBatchInternal}，
 *       通过终态回调驱动，批与批之间自动休眠 {@code batchIntervalMs}（可被 {@link #cancelJob} 立即中断）；</li>
 *   <li>作业层仅汇总轻量 {@code ChunkSummary} 与有界失败样本（每批最多 20 条、整串最多 500 条），绝不在内存中保留万级全量逐人明细防止 OOM；</li>
 *   <li>支持作业级熔断策略（子批熔断即停 / 累计失败阈值 / 补丁排空卸载无条件中止）与一键级联中止当前在途子批；</li>
 *   <li>与热补丁同 SHA-256 DryRun 凭证门禁协同：万级 DryRun 时抑制子批提前签发凭证，仅整串 0 失败全成功时统一签发。</li>
 * </ul>
 *
 * @author shuyongqiang
 */
public class OpsRepairMegaJobManager {

	private static final Logger log = LoggerFactory.getLogger(OpsRepairMegaJobManager.class);

	public static final int DEFAULT_SLICE_SIZE = OpsRepairBatchManager.HARD_MAX_BATCH_SIZE;
	public static final int DEFAULT_BATCH_INTERVAL_MS = 500;
	public static final int MIN_BATCH_INTERVAL_MS = 50;
	public static final int MAX_BATCH_INTERVAL_MS = 10_000;
	public static final int MAX_FAILED_SAMPLES_PER_CHUNK = 20;
	public static final int MAX_FAILED_SAMPLES_PER_JOB = 500;
	private static final int MAX_RETAINED_JOBS = 64;

	private static volatile OpsRepairMegaJobManager instance;

	private final OpsRepairService customRepairService;
	private final OpsRepairBatchManager customBatchManager;
	private final OpsPlayerScreeningService customScreeningService;
	private final ConcurrentHashMap<String, MegaJob> jobs = new ConcurrentHashMap<>();
	private final ConcurrentLinkedDeque<String> jobOrder = new ConcurrentLinkedDeque<>();

	public OpsRepairMegaJobManager() {
		this(null, null, null);
	}

	public OpsRepairMegaJobManager(
			OpsRepairService repairService,
			OpsRepairBatchManager batchManager,
			OpsPlayerScreeningService screeningService) {
		this.customRepairService = repairService;
		this.customBatchManager = batchManager;
		this.customScreeningService = screeningService;
	}

	public static OpsRepairMegaJobManager getInstance() {
		OpsRepairMegaJobManager current = instance;
		if (current == null) {
			synchronized (OpsRepairMegaJobManager.class) {
				current = instance;
				if (current == null) {
					current = new OpsRepairMegaJobManager();
					instance = current;
				}
			}
		}
		return current;
	}

	private OpsRepairService resolveRepairService() {
		return customRepairService != null ? customRepairService : OpsRepairService.getInstance();
	}

	private OpsRepairBatchManager resolveBatchManager() {
		if (customBatchManager != null) {
			return customBatchManager;
		}
		if (customRepairService != null) {
			return new OpsRepairBatchManager(customRepairService);
		}
		return OpsRepairBatchManager.getInstance();
	}

	private OpsPlayerScreeningService resolveScreeningService() {
		return customScreeningService != null ? customScreeningService : OpsPlayerScreeningService.getInstance();
	}

	/**
	 * 异步提交超大规模自动分批串行修数作业（支持直接传 playerIds 或引用已完成 screenId + 可选 excludePlayerIds）。
	 */
	public GmResult submitMegaJob(
			String repairId,
			List<Long> rawPlayerIds,
			String screenId,
			Collection<Long> excludePlayerIds,
			String paramsJson,
			String reason,
			boolean dryRun,
			String operator,
			boolean kickAfterRepair,
			int sliceSize,
			int throttleMs,
			int batchIntervalMs,
			boolean failFast,
			int failFastThreshold,
			boolean abortOnBatchCircuitOpen,
			int maxTotalFailures,
			String expectedPatchSha256) {

		if (repairId == null || repairId.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空");
		}
		String trimmedRepairId = repairId.trim();
		if ("dataFix".equalsIgnoreCase(trimmedRepairId)) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "超大规模分批修数严禁调用全库扫描算子 dataFix");
		}
		if (reason == null || reason.isBlank()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "修数原因 reason 不能为空");
		}

		GmRole callerRole = OpsRepairService.getAuthenticatedRole();
		String trimmedExpectedSha = expectedPatchSha256 != null ? expectedPatchSha256.trim() : "";

		OpsRepairService repairService = resolveRepairService();
		GmResult precheck = repairService.validateOperatorAndParams(trimmedRepairId, paramsJson, dryRun, trimmedExpectedSha);
		if (precheck != null && !precheck.isOk()) {
			return precheck;
		}

		List<Long> sourceIds = rawPlayerIds;
		if ((sourceIds == null || sourceIds.isEmpty()) && screenId != null && !screenId.isBlank()) {
			List<Long> extracted = resolveScreeningService().extractMatchedPlayerIds(screenId, excludePlayerIds);
			if (extracted == null) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "指定的筛查任务 screenId 不存在: " + screenId);
			}
			sourceIds = extracted;
		}
		if (sourceIds == null || sourceIds.isEmpty()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "目标 playerIds 不能为空（可传 playerIds 或有效 screenId）");
		}

		Set<Long> excludeSet = (excludePlayerIds != null && !excludePlayerIds.isEmpty())
				? new LinkedHashSet<>(excludePlayerIds)
				: Collections.emptySet();

		int maxPlayers = GmSecurityPolicy.resolveRepairMegaJobMaxPlayers();
		LinkedHashSet<Long> uniqueSet = new LinkedHashSet<>(Math.min(sourceIds.size(), maxPlayers + 1));
		for (Long pid : sourceIds) {
			if (pid == null || pid <= 0) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerIds 包含非法玩家 ID: " + pid);
			}
			if (excludeSet.contains(pid)) {
				continue;
			}
			uniqueSet.add(pid);
			if (uniqueSet.size() > maxPlayers) {
				return GmResult.fail(ErrorMsgEnum.request_parameter_error,
						"超大规模分批作业去重后玩家数超出上限: 请求>" + maxPlayers + ", 上限=" + maxPlayers);
			}
		}
		if (uniqueSet.isEmpty()) {
			return GmResult.fail(ErrorMsgEnum.request_parameter_error, "过滤与去重后的目标玩家列表为空");
		}

		long[] compactIds = new long[uniqueSet.size()];
		int idx = 0;
		for (Long pid : uniqueSet) {
			compactIds[idx++] = pid;
		}
		int duplicateRemovedCount = Math.max(0, sourceIds.size() - compactIds.length);

		int maxSlice = OpsRepairBatchManager.resolveEffectiveMaxBatchSize();
		int effectiveSliceSize = sliceSize > 0
				? Math.min(sliceSize, maxSlice)
				: maxSlice;
		int effectiveThrottleMs = Math.min(Math.max(throttleMs, 0), OpsRepairBatchManager.MAX_THROTTLE_MS);
		int effectiveBatchIntervalMs = resolveEffectiveBatchIntervalMs(batchIntervalMs);
		int effectiveFailFastThreshold = failFast ? 1
				: (failFastThreshold > 0 ? failFastThreshold : OpsRepairBatchManager.DEFAULT_FAIL_FAST_THRESHOLD);
		String effectiveOperator = (operator != null && !operator.isBlank()) ? operator.trim() : "system";

		String jobId = "mega-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		MegaJob job = new MegaJob(
				jobId,
				trimmedRepairId,
				compactIds,
				duplicateRemovedCount,
				screenId != null ? screenId.trim() : "",
				paramsJson != null ? paramsJson : "{}",
				reason.trim(),
				dryRun,
				effectiveOperator,
				callerRole,
				trimmedExpectedSha,
				kickAfterRepair && !dryRun,
				effectiveSliceSize,
				effectiveThrottleMs,
				effectiveBatchIntervalMs,
				failFast,
				effectiveFailFastThreshold,
				abortOnBatchCircuitOpen,
				Math.max(0, maxTotalFailures));

		registerJob(job);
		OpsRepairBatchManager batchManager = resolveBatchManager();
		Thread worker = Thread.ofVirtual()
				.name("ops-repair-mega-" + jobId)
				.start(() -> executeMegaJob(job, batchManager, repairService));
		job.workerThread.set(worker);

		GmResult res = GmResult.success("超大规模自动分批修数作业已提交: " + jobId
				+ " (players=" + compactIds.length + ", batches=" + job.totalBatches + ", sliceSize=" + effectiveSliceSize + ")",
				job.toPagedSnapshot(1, 20));
		res.withDryRun(dryRun).withTraceId(jobId);
		return res;
	}

	/**
	 * 分页查询超大规模作业进度汇总、子批摘要与有界失败样本（绝不返回万级全量逐人明细）。
	 */
	public Map<String, Object> getJobStatus(String jobId, int batchPage, int batchPageSize) {
		if (jobId == null || jobId.isBlank()) {
			return null;
		}
		MegaJob job = jobs.get(jobId.trim());
		if (job == null) {
			return null;
		}
		int safePage = Math.max(1, batchPage);
		int safePageSize = batchPageSize > 0 ? Math.min(batchPageSize, 100) : 20;
		return job.toPagedSnapshot(safePage, safePageSize);
	}

	/**
	 * 紧急一键中止整串超大规模作业：原子置取消位、级联取消当前在途子批并立即中断批间休眠。
	 */
	public Map<String, Object> cancelJob(String jobId, String operator) {
		if (jobId == null || jobId.isBlank()) {
			return null;
		}
		MegaJob job = jobs.get(jobId.trim());
		if (job == null) {
			return null;
		}
		if (job.cancelled.compareAndSet(false, true)) {
			job.cancelledBy = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
			String activeBatch = job.currentBatchId.get();
			if (activeBatch != null && !activeBatch.isBlank()) {
				try {
					resolveBatchManager().cancelBatch(activeBatch, job.cancelledBy);
				} catch (Throwable t) {
					log.warn("级联取消当前在途子批异常 jobId={}, batchId={}", jobId, activeBatch, t);
				}
			}
			Thread w = job.workerThread.get();
			if (w != null && w.isAlive()) {
				w.interrupt();
			}
			log.info("超大规模修数作业收到中止指令 jobId={}, activeBatch={}, operator={}",
					jobId, activeBatch, job.cancelledBy);
		}
		return job.toPagedSnapshot(1, 20);
	}

	public void clearForTest() {
		jobs.clear();
		jobOrder.clear();
	}

	protected int resolveEffectiveBatchIntervalMs(int requestedIntervalMs) {
		int base = requestedIntervalMs > 0 ? requestedIntervalMs : DEFAULT_BATCH_INTERVAL_MS;
		return Math.min(Math.max(base, MIN_BATCH_INTERVAL_MS), MAX_BATCH_INTERVAL_MS);
	}

	protected void sleepBatchInterval(long ms) throws InterruptedException {
		if (ms > 0) {
			Thread.sleep(ms);
		}
	}

	private void executeMegaJob(MegaJob job, OpsRepairBatchManager batchManager, OpsRepairService repairService) {
		job.status = "RUNNING";
		job.startedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		String lastExecutedServerId = "";
		boolean abortedPatchUnloaded = false;
		boolean abortedCircuitOpen = false;
		boolean abortedMaxFailures = false;

		try {
			int totalPlayers = job.playerIds.length;
			for (int chunkIdx = 0; chunkIdx < job.totalBatches; chunkIdx++) {
				int start = chunkIdx * job.sliceSize;
				int end = Math.min(totalPlayers, start + job.sliceSize);
				int chunkCount = end - start;

				if (job.cancelled.get()) {
					markRemainingChunksSkipped(job, chunkIdx, "SKIPPED_CANCELLED", "作业已被手动中止");
					break;
				}

				List<Long> sliceIds = new ArrayList<>(chunkCount);
				for (int i = start; i < end; i++) {
					sliceIds.add(job.playerIds[i]);
				}

				CompletableFuture<OpsRepairBatchManager.ChunkCompletionSnapshot> doneFuture = new CompletableFuture<>();
				// 万级 DryRun 作业由上层统一在整串 0 失败全部跑完后签发凭证，子批 suppressDryRunCredentialGrant = job.dryRun
				GmResult submitRes = batchManager.submitBatchInternal(
						job.repairId,
						sliceIds,
						job.paramsJson,
						job.reason,
						job.dryRun,
						job.operator,
						job.operatorRole,
						job.kickAfterRepair,
						job.throttleMs,
						job.failFast,
						job.failFastThreshold,
						job.expectedPatchSha256,
						job.dryRun,
						doneFuture::complete);

				if (!submitRes.isOk()) {
					String errSummary = submitRes.getSummary() != null ? submitRes.getSummary() : "子批提交被拒绝";
					boolean patchUnloaded = OpsRepairBatchManager.isPatchUnavailableError(errSummary);
					ChunkSummary cs = new ChunkSummary(
							chunkIdx + 1, "", start, end, chunkCount,
							patchUnloaded ? "ABORTED_PATCH_UNLOADED" : "FAILED",
							0, 0, patchUnloaded ? 0 : chunkCount, patchUnloaded ? chunkCount : 0,
							false, false, errSummary);
					job.chunks.set(chunkIdx, cs);
					job.completedBatches.incrementAndGet();
					if (patchUnloaded) {
						job.skippedCount.addAndGet(chunkCount);
						abortedPatchUnloaded = true;
						job.abortReason = errSummary;
						markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_PATCH_UNLOADED", errSummary);
					} else {
						job.failCount.addAndGet(chunkCount);
						job.processedCount.addAndGet(chunkCount);
						job.abortReason = errSummary;
						markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_ABORTED", errSummary);
					}
					break;
				}

				String chunkBatchId = "";
				if (submitRes.getData() instanceof Map<?, ?> dataMap && dataMap.get("batchId") != null) {
					chunkBatchId = String.valueOf(dataMap.get("batchId"));
				}
				job.currentBatchId.set(chunkBatchId);
				job.chunks.set(chunkIdx, new ChunkSummary(
						chunkIdx + 1, chunkBatchId, start, end, chunkCount,
						"RUNNING", 0, 0, 0, 0, false, false, "执行中"));

				// 若在 submitBatchInternal 与设置 currentBatchId 之间刚好收到 cancelJob，立刻补发一次级联取消
				if (job.cancelled.get() && !chunkBatchId.isBlank()) {
					batchManager.cancelBatch(chunkBatchId, job.cancelledBy);
				}

				// 阻塞等待该子批终态回调（被中断时不盲退，先级联取消子批再等待子批安全结束）
				OpsRepairBatchManager.ChunkCompletionSnapshot snap = awaitChunkCompletion(job, batchManager, chunkBatchId, doneFuture);
				job.currentBatchId.set("");

				ChunkSummary completedChunk = new ChunkSummary(
						chunkIdx + 1,
						snap.batchId(),
						start,
						end,
						chunkCount,
						snap.status(),
						snap.processed(),
						snap.successCount(),
						snap.failCount(),
						snap.skippedCount(),
						snap.circuitOpen(),
						snap.cancelled(),
						snap.summary());
				job.chunks.set(chunkIdx, completedChunk);
				job.completedBatches.incrementAndGet();
				job.processedCount.addAndGet(snap.processed());
				job.successCount.addAndGet(snap.successCount());
				job.failCount.addAndGet(snap.failCount());
				job.skippedCount.addAndGet(snap.skippedCount());
				if (snap.lastExecutedServerId() != null && !snap.lastExecutedServerId().isBlank()) {
					lastExecutedServerId = snap.lastExecutedServerId();
				}
				appendBoundedFailedSamples(job, chunkIdx + 1, snap.batchId(), snap.failedSamples());

				if ("ABORTED_PATCH_UNLOADED".equals(snap.status())) {
					abortedPatchUnloaded = true;
					job.abortReason = "热补丁排空/卸载或版本不一致导致中止: " + snap.summary();
					markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_PATCH_UNLOADED", job.abortReason);
					break;
				}
				if (job.cancelled.get() || "CANCELLED".equals(snap.status())) {
					job.cancelled.set(true);
					markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_CANCELLED", "作业已被手动中止");
					break;
				}
				if (job.abortOnBatchCircuitOpen && snap.circuitOpen()) {
					abortedCircuitOpen = true;
					job.abortReason = "第 " + (chunkIdx + 1) + " 批 (" + snap.batchId() + ") 触发连续失败熔断，自动中止后续切片";
					markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_CIRCUIT_OPEN", job.abortReason);
					break;
				}
				if (job.maxTotalFailures > 0 && job.failCount.get() >= job.maxTotalFailures) {
					abortedMaxFailures = true;
					job.abortReason = "整串累计失败数(" + job.failCount.get() + ")达到阈值(" + job.maxTotalFailures + ")，自动中止后续切片";
					markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_MAX_FAILURES", job.abortReason);
					break;
				}

				if (chunkIdx + 1 < job.totalBatches && !job.cancelled.get()) {
					try {
						sleepBatchInterval(job.batchIntervalMs);
					} catch (InterruptedException ie) {
						if (job.cancelled.get()) {
							markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_CANCELLED", "作业已被手动中止");
							break;
						}
						Thread.currentThread().interrupt();
						job.cancelled.set(true);
						markRemainingChunksSkipped(job, chunkIdx + 1, "SKIPPED_CANCELLED", "作业调度线程被中断");
						break;
					}
				}
			}

			if (abortedPatchUnloaded) {
				job.status = "ABORTED_PATCH_UNLOADED";
			} else if (job.cancelled.get()) {
				job.status = "CANCELLED";
			} else if (abortedCircuitOpen || abortedMaxFailures) {
				job.status = "CIRCUIT_OPEN";
			} else if (job.failCount.get() == 0 && job.skippedCount.get() == 0) {
				job.status = "COMPLETED";
			} else if (job.successCount.get() == 0) {
				job.status = "FAILED";
			} else {
				job.status = "PARTIAL_FAILED";
			}

			// 万级 DryRun 热补丁演练门禁统一签发：仅当整串全部切片跑完且 COMPLETED && failCount == 0 && successCount > 0 时签发
			if (job.dryRun
					&& "COMPLETED".equals(job.status)
					&& job.failCount.get() == 0
					&& job.successCount.get() > 0
					&& !OpsRepairService.isBuiltInRepairId(job.repairId)
					&& !job.expectedPatchSha256.isBlank()) {
				long samplePid = job.playerIds.length > 0 ? job.playerIds[0] : 0L;
				boolean recorded = repairService.recordBatchPatchDryRunVerified(
						job.repairId,
						job.expectedPatchSha256,
						job.operator,
						samplePid,
						lastExecutedServerId);
				job.dryRunCredentialGranted = recorded;
			}
		} catch (Throwable t) {
			log.error("超大规模修数作业执行异常终止 jobId={}", job.jobId, t);
			job.status = "FAILED";
			job.abortReason = "异常终止: " + t.getMessage();
		} finally {
			job.currentBatchId.set("");
			job.finishedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		}
	}

	private OpsRepairBatchManager.ChunkCompletionSnapshot awaitChunkCompletion(
			MegaJob job,
			OpsRepairBatchManager batchManager,
			String chunkBatchId,
			CompletableFuture<OpsRepairBatchManager.ChunkCompletionSnapshot> doneFuture) {
		while (true) {
			try {
				return doneFuture.get(10, TimeUnit.SECONDS);
			} catch (java.util.concurrent.TimeoutException te) {
				if (job.cancelled.get() && chunkBatchId != null && !chunkBatchId.isBlank()) {
					batchManager.cancelBatch(chunkBatchId, job.cancelledBy);
				}
			} catch (InterruptedException ie) {
				if (job.cancelled.get() && chunkBatchId != null && !chunkBatchId.isBlank()) {
					batchManager.cancelBatch(chunkBatchId, job.cancelledBy);
				}
				// 清除中断标志继续等待子批终态回调，确保串行性不被破坏
				Thread.interrupted();
			} catch (Exception e) {
				return new OpsRepairBatchManager.ChunkCompletionSnapshot(
						chunkBatchId, "FAILED", 0, 0, 0, 0, false, job.cancelled.get(),
						"", Collections.emptyList(), "等待子批完成异常: " + e.getMessage());
			}
		}
	}

	private void appendBoundedFailedSamples(
			MegaJob job,
			int chunkNo,
			String batchId,
			List<Map<String, Object>> chunkFailedSamples) {
		if (chunkFailedSamples == null || chunkFailedSamples.isEmpty()) {
			return;
		}
		synchronized (job.failedSamples) {
			int addedFromChunk = 0;
			for (Map<String, Object> sample : chunkFailedSamples) {
				if (addedFromChunk >= MAX_FAILED_SAMPLES_PER_CHUNK
						|| job.failedSamples.size() >= MAX_FAILED_SAMPLES_PER_JOB) {
					job.failedSamplesTruncated = true;
					break;
				}
				Map<String, Object> copy = new LinkedHashMap<>(sample);
				copy.put("chunkNo", chunkNo);
				copy.put("batchId", batchId);
				job.failedSamples.add(copy);
				addedFromChunk++;
			}
		}
	}

	private void markRemainingChunksSkipped(MegaJob job, int startChunkIndex, String skipStatus, String reason) {
		int totalPlayers = job.playerIds.length;
		for (int idx = startChunkIndex; idx < job.totalBatches; idx++) {
			int start = idx * job.sliceSize;
			int end = Math.min(totalPlayers, start + job.sliceSize);
			int count = end - start;
			job.chunks.set(idx, new ChunkSummary(
					idx + 1, "", start, end, count,
					skipStatus, 0, 0, 0, count, false,
					"SKIPPED_CANCELLED".equals(skipStatus), reason));
			job.skippedCount.addAndGet(count);
		}
	}

	private void registerJob(MegaJob job) {
		jobs.put(job.jobId, job);
		jobOrder.addLast(job.jobId);
		int maxChecks = jobOrder.size();
		int checked = 0;
		while (jobOrder.size() > MAX_RETAINED_JOBS && checked < maxChecks) {
			checked++;
			String oldest = jobOrder.pollFirst();
			if (oldest == null) {
				break;
			}
			if (oldest.equals(job.jobId)) {
				jobOrder.addLast(oldest);
				continue;
			}
			MegaJob candidate = jobs.get(oldest);
			if (candidate == null || candidate.isTerminal()) {
				jobs.remove(oldest);
			} else {
				jobOrder.addLast(oldest);
			}
		}
	}

	private record ChunkSummary(
			int chunkNo,
			String batchId,
			int startIndex,
			int endIndex,
			int total,
			String status,
			int processed,
			int successCount,
			int failCount,
			int skippedCount,
			boolean circuitOpen,
			boolean cancelled,
			String summary) {

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("chunkNo", chunkNo);
			m.put("batchId", batchId);
			m.put("startIndex", startIndex);
			m.put("endIndex", endIndex);
			m.put("total", total);
			m.put("status", status);
			m.put("processed", processed);
			m.put("successCount", successCount);
			m.put("failCount", failCount);
			m.put("skippedCount", skippedCount);
			m.put("circuitOpen", circuitOpen);
			m.put("cancelled", cancelled);
			m.put("summary", summary != null ? summary : "");
			return m;
		}
	}

	private static final class MegaJob {
		final String jobId;
		final String repairId;
		final long[] playerIds;
		final int duplicateRemovedCount;
		final String screenId;
		final String paramsJson;
		final String reason;
		final boolean dryRun;
		final String operator;
		final GmRole operatorRole;
		final String expectedPatchSha256;
		final boolean kickAfterRepair;
		final int sliceSize;
		final int throttleMs;
		final int batchIntervalMs;
		final boolean failFast;
		final int failFastThreshold;
		final boolean abortOnBatchCircuitOpen;
		final int maxTotalFailures;
		final int totalBatches;
		final String createdAt;

		final List<ChunkSummary> chunks;
		final List<Map<String, Object>> failedSamples = new ArrayList<>();
		final AtomicInteger completedBatches = new AtomicInteger();
		final AtomicInteger processedCount = new AtomicInteger();
		final AtomicInteger successCount = new AtomicInteger();
		final AtomicInteger failCount = new AtomicInteger();
		final AtomicInteger skippedCount = new AtomicInteger();
		final AtomicBoolean cancelled = new AtomicBoolean(false);
		final AtomicReference<String> currentBatchId = new AtomicReference<>("");
		final AtomicReference<Thread> workerThread = new AtomicReference<>();

		volatile String status = "PENDING";
		volatile String startedAt = "";
		volatile String finishedAt = "";
		volatile String cancelledBy = "";
		volatile String abortReason = "";
		volatile boolean failedSamplesTruncated = false;
		volatile boolean dryRunCredentialGranted = false;

		MegaJob(
				String jobId,
				String repairId,
				long[] playerIds,
				int duplicateRemovedCount,
				String screenId,
				String paramsJson,
				String reason,
				boolean dryRun,
				String operator,
				GmRole operatorRole,
				String expectedPatchSha256,
				boolean kickAfterRepair,
				int sliceSize,
				int throttleMs,
				int batchIntervalMs,
				boolean failFast,
				int failFastThreshold,
				boolean abortOnBatchCircuitOpen,
				int maxTotalFailures) {
			this.jobId = jobId;
			this.repairId = repairId;
			this.playerIds = playerIds;
			this.duplicateRemovedCount = duplicateRemovedCount;
			this.screenId = screenId;
			this.paramsJson = paramsJson;
			this.reason = reason;
			this.dryRun = dryRun;
			this.operator = operator;
			this.operatorRole = operatorRole;
			this.expectedPatchSha256 = expectedPatchSha256 != null ? expectedPatchSha256 : "";
			this.kickAfterRepair = kickAfterRepair;
			this.sliceSize = sliceSize;
			this.throttleMs = throttleMs;
			this.batchIntervalMs = batchIntervalMs;
			this.failFast = failFast;
			this.failFastThreshold = failFastThreshold;
			this.abortOnBatchCircuitOpen = abortOnBatchCircuitOpen;
			this.maxTotalFailures = maxTotalFailures;
			this.totalBatches = (playerIds.length + sliceSize - 1) / sliceSize;
			this.createdAt = DateUtil.nowDateTime().format(DateUtil.formatter);
			List<ChunkSummary> initChunks = new ArrayList<>(this.totalBatches);
			for (int i = 0; i < this.totalBatches; i++) {
				int start = i * sliceSize;
				int end = Math.min(playerIds.length, start + sliceSize);
				initChunks.add(new ChunkSummary(i + 1, "", start, end, end - start, "PENDING",
						0, 0, 0, 0, false, false, "等待执行"));
			}
			this.chunks = Collections.synchronizedList(initChunks);
		}

		boolean isTerminal() {
			String s = this.status;
			return "COMPLETED".equals(s)
					|| "PARTIAL_FAILED".equals(s)
					|| "FAILED".equals(s)
					|| "CIRCUIT_OPEN".equals(s)
					|| "CANCELLED".equals(s)
					|| "ABORTED_PATCH_UNLOADED".equals(s);
		}

		Map<String, Object> toPagedSnapshot(int batchPage, int batchPageSize) {
			int from = (batchPage - 1) * batchPageSize;
			List<Map<String, Object>> pagedChunks = new ArrayList<>();
			synchronized (chunks) {
				if (from < chunks.size()) {
					int to = Math.min(chunks.size(), from + batchPageSize);
					for (int i = from; i < to; i++) {
						pagedChunks.add(chunks.get(i).toMap());
					}
				}
			}
			List<Map<String, Object>> failedSamplesCopy;
			synchronized (failedSamples) {
				failedSamplesCopy = new ArrayList<>(failedSamples);
			}

			Map<String, Object> map = new LinkedHashMap<>();
			map.put("jobId", jobId);
			map.put("status", status);
			map.put("terminal", isTerminal());
			map.put("repairId", repairId);
			if (!expectedPatchSha256.isBlank()) {
				map.put("expectedPatchSha256", expectedPatchSha256);
			}
			if (!screenId.isBlank()) {
				map.put("screenId", screenId);
			}
			map.put("reason", reason);
			map.put("operator", operator);
			map.put("dryRun", dryRun);
			map.put("kickAfterRepair", kickAfterRepair);
			map.put("totalPlayers", playerIds.length);
			map.put("duplicateRemovedCount", duplicateRemovedCount);
			map.put("sliceSize", sliceSize);
			map.put("throttleMs", throttleMs);
			map.put("batchIntervalMs", batchIntervalMs);
			map.put("abortOnBatchCircuitOpen", abortOnBatchCircuitOpen);
			map.put("maxTotalFailures", maxTotalFailures);
			map.put("totalBatches", totalBatches);
			map.put("completedBatches", completedBatches.get());
			map.put("currentBatchId", currentBatchId.get());
			map.put("processedCount", processedCount.get());
			map.put("successCount", successCount.get());
			map.put("failCount", failCount.get());
			map.put("skippedCount", skippedCount.get());
			map.put("cancelled", cancelled.get());
			map.put("cancelledBy", cancelledBy);
			map.put("abortReason", abortReason);
			map.put("dryRunCredentialGranted", dryRunCredentialGranted);
			map.put("createdAt", createdAt);
			map.put("startedAt", startedAt);
			map.put("finishedAt", finishedAt);
			map.put("batchPage", batchPage);
			map.put("batchPageSize", batchPageSize);
			map.put("batches", pagedChunks);
			map.put("failedSampleCount", failedSamplesCopy.size());
			map.put("failedSamplesTruncated", failedSamplesTruncated);
			map.put("failedSamples", failedSamplesCopy);
			map.put("detailRetentionNote", "近期子批明细可通过 GET /gm-console/api/ops/repair/batch/:batchId?offset=0&limit=50 分页查询；超出内存保留窗口的历史明细请查阅 JSONL 审计日志");
			return map;
		}
	}
}
