package cn.game.games.net.game.gm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.games.net.game.gm.repair.OpsRepairBatchManager;
import cn.game.games.net.game.gm.repair.OpsRepairMegaJobManager;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * M1 底层 OpsRepairBatchManager 边界修复 + 上层 OpsRepairMegaJobManager 万级自动分批串行调度单元测试 (A-003, A-010)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsRepairMegaJobManagerTest 万级自动分批调度与底层200上限回归测试")
public class OpsRepairMegaJobManagerTest {

	@Test
	@DisplayName("1. 底层 201 人拒绝回归 + registerTask 1 RUNNING + 120 终态不膨胀无死循环 + ABORTED_PATCH_UNLOADED 终态")
	public void testUnderlyingBatchLimitsEvictionAndPatchUnloadedAbort() throws Exception {
		CountDownLatch releaseFirst = new CountDownLatch(1);
		CountDownLatch firstEntered = new CountDownLatch(1);
		OpsRepairService stubSvc = new OpsRepairService() {
			@Override
			public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun, String expectedPatchSha256) {
				return null;
			}

			@Override
			public GmResult execute(String repairId, long playerId, String params, String reason,
					boolean dryRun, String operator, boolean kickAfterRepair, String expectedPatchSha256, GmExecContext context) {
				if ("holdOne".equals(repairId)) {
					firstEntered.countDown();
					try {
						releaseFirst.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					return GmResult.success("held ok", Map.of("executedServerId", "game_1"));
				}
				if ("patchUnloadSim".equals(repairId) && playerId == 1002L) {
					return GmResult.fail(ErrorMsgEnum.request_parameter_error,
							"补丁算子正在排空卸载中 (DRAINING)，拒绝新执行: patchUnloadSim");
				}
				return GmResult.success("ok", Map.of("executedServerId", "game_1"));
			}
		};

		OpsRepairBatchManager batchMgr = new OpsRepairBatchManager(stubSvc);

		// 1a) 201 人严格被底层拒绝（保持 HARD_MAX_BATCH_SIZE=200）
		List<Long> over200 = new ArrayList<>();
		for (long i = 1; i <= 201; i++) {
			over200.add(i);
		}
		GmResult rejected = batchMgr.submitBatch("tdlv", over200, "{}", "over 200", true, "tester", false, 0, false, 5, "");
		Assertions.assertFalse(rejected.isOk());
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), rejected.getErrorCode());

		// 1b) 1 个常驻 RUNNING + 120 个终态任务：不阻塞淘汰、不无限膨胀、无死循环
		GmResult held = batchMgr.submitBatch("holdOne", List.of(1L), "{}", "hold running", true, "tester", false, 0, false, 5, "");
		Assertions.assertTrue(held.isOk());
		Assertions.assertTrue(firstEntered.await(3, TimeUnit.SECONDS));

		for (int i = 0; i < 120; i++) {
			GmResult fast = batchMgr.submitBatch("tdlv", List.of(100L + i), "{}", "fast-" + i, true, "tester", false, 0, false, 5, "");
			Assertions.assertTrue(fast.isOk());
			String bid = String.valueOf(((Map<?, ?>) fast.getData()).get("batchId"));
			waitForBatchTerminal(batchMgr, bid, 3000);
		}
		// 留存任务数应受 MAX_RETAINED_BATCHES(100) 控制（允许 1 个活跃 + <=100）
		Assertions.assertTrue(batchMgr.getRetainedBatchCount() <= 101,
				"队头 RUNNING 不应阻塞后续终态任务淘汰，当前留存=" + batchMgr.getRetainedBatchCount());
		releaseFirst.countDown();

		// 1c) 补丁排空/卸载导致本批立即中止，终态为 ABORTED_PATCH_UNLOADED 且 terminal=true，剩余玩家标记 SKIPPED_PATCH_UNLOADED
		GmResult unloadBatch = batchMgr.submitBatch("patchUnloadSim", List.of(1001L, 1002L, 1003L, 1004L),
				"{}", "patch unload mid-batch", true, "admin", false, 0, false, 5, "a".repeat(64));
		Assertions.assertTrue(unloadBatch.isOk());
		String ubId = String.valueOf(((Map<?, ?>) unloadBatch.getData()).get("batchId"));
		Map<String, Object> ubFinal = waitForBatchTerminal(batchMgr, ubId, 5000);
		Assertions.assertEquals("ABORTED_PATCH_UNLOADED", ubFinal.get("status"));
		Assertions.assertEquals(Boolean.TRUE, ubFinal.get("terminal"));
		Assertions.assertEquals(1, ubFinal.get("successCount"));
		Assertions.assertEquals(0, ubFinal.get("failCount"));
		Assertions.assertEquals(3, ubFinal.get("skippedCount"));
		Assertions.assertEquals(Boolean.FALSE, ubFinal.get("circuitOpen"), "补丁卸载中止不得误计入普通熔断");

		// 1d) 分页查询 getBatchStatus(batchId, offset, limit)
		Map<String, Object> paged = batchMgr.getBatchStatus(ubId, 1, 2);
		Assertions.assertEquals(4, paged.get("totalItems"));
		Assertions.assertEquals(1, paged.get("offset"));
		Assertions.assertEquals(2, paged.get("limit"));
		Assertions.assertEquals(2, ((List<?>) paged.get("items")).size());
	}

	@Test
	@DisplayName("2. 上层 10,005 含重复 ID 自动去重切 50 批串行跑完、分页有界防 OOM 与批间间隔生效")
	public void testMegaJobTenThousandPlayersAutoSlicedSerially() throws Exception {
		AtomicInteger executedCount = new AtomicInteger();
		AtomicInteger sleepCalls = new AtomicInteger();

		OpsRepairService fastSvc = new OpsRepairService() {
			@Override
			public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun, String expectedPatchSha256) {
				return null;
			}

			@Override
			public GmResult execute(String repairId, long playerId, String params, String reason,
					boolean dryRun, String operator, boolean kickAfterRepair, String expectedPatchSha256, GmExecContext context) {
				executedCount.incrementAndGet();
				return GmResult.success("ok", Map.of("executedServerId", "game_1"));
			}
		};
		OpsRepairBatchManager batchMgr = new OpsRepairBatchManager(fastSvc);
		OpsRepairMegaJobManager megaMgr = new OpsRepairMegaJobManager(fastSvc, batchMgr, null) {
			@Override
			protected int resolveEffectiveBatchIntervalMs(int requestedIntervalMs) {
				return 1; // 测试加速
			}

			@Override
			protected void sleepBatchInterval(long ms) throws InterruptedException {
				sleepCalls.incrementAndGet();
				Thread.sleep(1);
			}
		};

		// 构造 10,005 个含 5 个重复 ID 的目标清单 -> 去重后 10,000 人 -> 50 批 × 200 人
		List<Long> ids = new ArrayList<>(10_005);
		for (long i = 1; i <= 10_000; i++) {
			ids.add(i);
		}
		for (long i = 1; i <= 5; i++) {
			ids.add(i);
		}

		GmResult submitRes = megaMgr.submitMegaJob(
				"tdlv", ids, null, null, "{}", "10k auto slice", true, "carol",
				false, 200, 0, 50, false, 5, true, 0, "");
		Assertions.assertTrue(submitRes.isOk(), submitRes.getSummary());
		String jobId = String.valueOf(((Map<?, ?>) submitRes.getData()).get("jobId"));

		Map<String, Object> finalSnap = waitForMegaTerminal(megaMgr, jobId, 30_000);
		Assertions.assertEquals("COMPLETED", finalSnap.get("status"));
		Assertions.assertEquals(10_000, finalSnap.get("totalPlayers"));
		Assertions.assertEquals(5, finalSnap.get("duplicateRemovedCount"));
		Assertions.assertEquals(50, finalSnap.get("totalBatches"));
		Assertions.assertEquals(50, finalSnap.get("completedBatches"));
		Assertions.assertEquals(10_000, finalSnap.get("successCount"));
		Assertions.assertEquals(0, finalSnap.get("failCount"));
		Assertions.assertEquals(10_000, executedCount.get());
		Assertions.assertEquals(49, sleepCalls.get(), "50 批之间应触发 49 次批间间隔休眠");

		// 校验分页返回不包含万级全量明细且每页受 batchPageSize 严格约束
		Map<String, Object> page2 = megaMgr.getJobStatus(jobId, 2, 15);
		Assertions.assertEquals(15, ((List<?>) page2.get("batches")).size());
		Assertions.assertFalse(page2.containsKey("items"), "作业级快照绝不可聚合返回万级全量 items");
	}

	@Test
	@DisplayName("3. 万级作业熔断中止（maxTotalFailures / circuitOpen）与一键 cancelJob 级联中止")
	public void testMegaJobCircuitOpenAndCascadeCancel() throws Exception {
		// 3a) 熔断与有界失败样本测试
		OpsRepairService failSvc = new OpsRepairService() {
			@Override
			public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun, String expectedPatchSha256) {
				return null;
			}

			@Override
			public GmResult execute(String repairId, long playerId, String params, String reason,
					boolean dryRun, String operator, boolean kickAfterRepair, String expectedPatchSha256, GmExecContext context) {
				return GmResult.fail(ErrorMsgEnum.unknown, "simulated fail pid=" + playerId);
			}
		};
		OpsRepairBatchManager failBatchMgr = new OpsRepairBatchManager(failSvc);
		OpsRepairMegaJobManager failMegaMgr = new OpsRepairMegaJobManager(failSvc, failBatchMgr, null) {
			@Override
			protected int resolveEffectiveBatchIntervalMs(int requestedIntervalMs) {
				return 1;
			}
		};
		List<Long> ids500 = new ArrayList<>();
		for (long i = 1; i <= 500; i++) ids500.add(i);

		GmResult failSubmit = failMegaMgr.submitMegaJob(
				"tdlv", ids500, null, null, "{}", "circuit test", true, "carol",
				false, 100, 0, 50, false, 3, true, 0, "");
		String failJobId = String.valueOf(((Map<?, ?>) failSubmit.getData()).get("jobId"));
		Map<String, Object> failDone = waitForMegaTerminal(failMegaMgr, failJobId, 5000);
		Assertions.assertEquals("CIRCUIT_OPEN", failDone.get("status"));
		Assertions.assertEquals(1, failDone.get("completedBatches"), "首批触发熔断后剩余 4 批应直接跳过");
		Assertions.assertTrue(((Number) failDone.get("skippedCount")).intValue() >= 400);

		// 3b) 一键 cancelJob 级联中止当前在途子批并跳过剩余切片
		CountDownLatch enteredChunk2 = new CountDownLatch(1);
		OpsRepairService slowSvc = new OpsRepairService() {
			@Override
			public GmResult validateOperatorAndParams(String repairId, String paramsJson, boolean dryRun, String expectedPatchSha256) {
				return null;
			}

			@Override
			public GmResult execute(String repairId, long playerId, String params, String reason,
					boolean dryRun, String operator, boolean kickAfterRepair, String expectedPatchSha256, GmExecContext context) {
				if (playerId >= 21L) {
					enteredChunk2.countDown();
				}
				return GmResult.success("ok", Map.of("executedServerId", "game_1"));
			}
		};
		OpsRepairBatchManager slowBatchMgr = new OpsRepairBatchManager(slowSvc);
		OpsRepairMegaJobManager slowMegaMgr = new OpsRepairMegaJobManager(slowSvc, slowBatchMgr, null) {
			@Override
			protected int resolveEffectiveBatchIntervalMs(int requestedIntervalMs) {
				return 500;
			}
		};
		List<Long> ids100 = new ArrayList<>();
		for (long i = 1; i <= 100; i++) ids100.add(i);

		GmResult cancelSubmit = slowMegaMgr.submitMegaJob(
				"tdlv", ids100, null, null, "{}", "cancel test", true, "carol",
				false, 20, 5, 500, false, 5, true, 0, "");
		String cancelJobId = String.valueOf(((Map<?, ?>) cancelSubmit.getData()).get("jobId"));
		Assertions.assertTrue(enteredChunk2.await(5, TimeUnit.SECONDS));

		slowMegaMgr.cancelJob(cancelJobId, "dave");
		Map<String, Object> cancelDone = waitForMegaTerminal(slowMegaMgr, cancelJobId, 5000);
		Assertions.assertEquals("CANCELLED", cancelDone.get("status"));
		Assertions.assertEquals(Boolean.TRUE, cancelDone.get("cancelled"));
		Assertions.assertTrue(((Number) cancelDone.get("skippedCount")).intValue() > 0);
	}

	private Map<String, Object> waitForBatchTerminal(OpsRepairBatchManager mgr, String batchId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		Map<String, Object> snap = mgr.getBatchStatus(batchId);
		while (snap != null && !Boolean.TRUE.equals(snap.get("terminal")) && System.currentTimeMillis() < deadline) {
			Thread.sleep(10);
			snap = mgr.getBatchStatus(batchId);
		}
		Assertions.assertNotNull(snap);
		Assertions.assertEquals(Boolean.TRUE, snap.get("terminal"), "子批未在超时内进入终态: " + snap);
		return snap;
	}

	private Map<String, Object> waitForMegaTerminal(OpsRepairMegaJobManager mgr, String jobId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		Map<String, Object> snap = mgr.getJobStatus(jobId, 1, 20);
		while (snap != null && !Boolean.TRUE.equals(snap.get("terminal")) && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
			snap = mgr.getJobStatus(jobId, 1, 20);
		}
		Assertions.assertNotNull(snap);
		Assertions.assertEquals(Boolean.TRUE, snap.get("terminal"), "万级作业未在超时内进入终态: " + snap);
		return snap;
	}
}
