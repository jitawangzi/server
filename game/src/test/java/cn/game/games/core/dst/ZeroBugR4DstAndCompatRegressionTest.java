package cn.game.games.core.dst;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.redisson.api.RFuture;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerSaveSimulationBridge;
import cn.game.util.Config;
import cn.game.util.ServerType;
import io.vertx.core.Future;

/**
 * Round 4 Batch 4（Domain 4 DST 两阶段崩溃排空、RPC 跟踪隔离、快照语料严校验、VME 优先级与 RFuture 快速路径）专项回归测试。
 */
@Isolated
public class ZeroBugR4DstAndCompatRegressionTest {

	public interface DummyDstRpc {
		Future<String> ping(String payload);
	}

	@BeforeAll
	static void bootstrap() {
		if (Config.disableIosPayClientVersion == null) {
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
	}

	@AfterEach
	void resetRunMode() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@Test
	void testD4High01TwoPhaseCrashCancelsSaveAndLockTimersInPhase1BeforeCallbacks() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(20260401L).withDefaultTopology()) {
			// 1. SimulatedLockManager.prepareNodeCrash 必须在阶段一即取消异步抢锁定时排期，且不提前触发用户失败回调
			AtomicBoolean lockCallbackRan = new AtomicBoolean(false);
			RFuture<Boolean> acquireFuture = sim.callAsNode("GameServer-1", () ->
					sim.lockManager().acquireAsync("r4:phase1:bucket", 10, TimeUnit.SECONDS));
			acquireFuture.whenComplete((res, err) -> lockCallbackRan.set(true));

			SimulatedLockManager.PreparedNodeCrash preparedLock = sim.lockManager().prepareNodeCrash("GameServer-1");
			Assertions.assertFalse(lockCallbackRan.get(), "阶段一 prepareNodeCrash 不得提前触发用户失败回调");

			// 推进调度器后，旧定时任务已被阶段一取消，绝不可让崩溃节点 GameServer-1 幽灵拿锁
			sim.advanceVirtualMillis(10_000L);
			Assertions.assertFalse(lockCallbackRan.get(), "阶段一取消后未调用阶段二前不应触发回调");
			boolean game2Acquired = sim.callAsNode("GameServer-2", () ->
					sim.lockManager().acquire("r4:phase1:bucket", 10, TimeUnit.SECONDS));
			Assertions.assertTrue(game2Acquired, "崩溃节点 GameServer-1 阶段一已取消异步抢锁排期，GameServer-2 必须能正常拿锁");

			// 阶段二才统一派发失败回调
			sim.lockManager().drainPreparedNodeCrash(preparedLock);
			Assertions.assertTrue(lockCallbackRan.get(), "阶段二 drainPreparedNodeCrash 必须派发失败回调");

			// 2. PlayerSaveSimulationBridge.prepareColdBoot 必须在阶段一即取消主表保存排期句柄
			PlayerSaveSimulationBridge bridge = sim.saveBridge();
			bridge.setWriteDelayMs(100L);
			AtomicBoolean saveCompleted = new AtomicBoolean(false);
			long pid = 940401L;
			PlayerData pd = new PlayerData();
			pd.setPlayerId(pid);
			sim.runAsNode("GameServer-1", () ->
					PlayerSaveCoordinator.shared().submit(new Object(), pd, false).result()
							.onComplete(ar -> saveCompleted.set(true)));

			var pendingSaves = bridge.prepareColdBoot("GameServer-1");
			Assertions.assertFalse(pendingSaves.isEmpty(), "应存在待排空的在途主表保存任务");
			Assertions.assertFalse(saveCompleted.get(), "阶段一 prepareColdBoot 不得提前触发保存完成回调");
			// 推进虚拟时钟后，因阶段一已取消 cancelHandle，DB 不得被幽灵写入
			sim.advanceVirtualMillis(5_000L);
			Assertions.assertFalse(sim.db().hasCommittedMainSnapshot(pid),
					"阶段一取消主表保存排期句柄后，推进时钟不得发生幽灵落盘");
			bridge.drainPreparedColdBoot("GameServer-1", pendingSaves);
			sim.drainAll();
			Assertions.assertTrue(saveCompleted.get(), "阶段二排空后保存 Future 必须完结");
		}
	}

	@Test
	void testD4Med01RpcLocalRejectNotTrackedInPendingByTargetNode() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(20260402L).withDefaultTopology()) {
			sim.node("CrossServer-1").registerService(DummyDstRpc.class,
					(DummyDstRpc) payload -> Future.succeededFuture("pong:" + payload));

			// 强制注入分区丢包故障，令远端调用从未投递至对端（hasRemoteDelivery=false）
			sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_DROP_PARTITION);
			Future<String> dropped = sim.callAsNode("GameServer-1", () -> {
				DummyDstRpc proxy = RpcFactory.getImpl(DummyDstRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				return proxy.ping("hello");
			});

			// 目标节点 CrossServer-1 崩溃时，pendingByTargetNode 不应包含 hasRemoteDelivery=false 调用
			DeterministicRpcTransport.PreparedRpcNodeCrash prepared = sim.rpcTransport().prepareNodeCrash("CrossServer-1");
			int cancelled = sim.rpcTransport().drainPreparedNodeCrash(prepared);
			Assertions.assertEquals(0, cancelled,
					"hasRemoteDelivery=false 的分区丢弃 RPC 不得写入 pendingByTargetNode 被目标节点崩溃误计取消");
			sim.advanceVirtualMillis(60_000L);
			Assertions.assertTrue(dropped.failed(), "分区丢弃的 RPC 最终应超时/失败");
		}
	}

	@Test
	void testD4Med02SnapshotCompatRejectsDuplicateTraversalByteLengthAndFractionalSemantics(@TempDir Path tempDir) throws Exception {
		HostPersistenceAndFaultAdapter adapter = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(adapter);

		// 1. 路径穿越与子目录路径拦截（CORPUS_INVALID_FILE_PATH）
		JSONObject traversalSpec = new JSONObject();
		traversalSpec.put("file", "../escape.cbor.snappy");
		traversalSpec.put("schemaVersion", "v1");
		traversalSpec.put("sha256", "deadbeef");
		JSONObject traversalManifest = new JSONObject();
		traversalManifest.put("snapshots", new JSONArray(List.of(traversalSpec)));
		Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				traversalManifest.toJSONString(), StandardCharsets.UTF_8);
		ArchitectureInvariantError traversalErr = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, 940410L));
		Assertions.assertTrue(traversalErr.getContextSummary().contains("CORPUS_INVALID_FILE_PATH"),
				"必须拦截含 ../ 的快照路径穿越，实际=" + traversalErr.getContextSummary());

		// 2. byteLength 不一致拦截（CORPUS_BYTE_LENGTH_MISMATCH）
		Path sampleFile = tempDir.resolve("sample.cbor.snappy");
		Files.write(sampleFile, new byte[] { 1, 2, 3, 4 });
		JSONObject badLenSpec = new JSONObject();
		badLenSpec.put("file", "sample.cbor.snappy");
		badLenSpec.put("schemaVersion", "v1");
		badLenSpec.put("byteLength", 999);
		badLenSpec.put("sha256", "deadbeef");
		JSONObject badLenManifest = new JSONObject();
		badLenManifest.put("snapshots", new JSONArray(List.of(badLenSpec)));
		Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				badLenManifest.toJSONString(), StandardCharsets.UTF_8);
		ArchitectureInvariantError lenErr = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, 940411L));
		Assertions.assertTrue(lenErr.getContextSummary().contains("CORPUS_BYTE_LENGTH_MISMATCH"),
				"声明 byteLength 与实际文件长度不符必须触发 CORPUS_BYTE_LENGTH_MISMATCH，实际=" + lenErr.getContextSummary());

		// 3. requireIntSemantic / requireLongSemantic 拒绝小数与越界大数
		Method reqInt = SnapshotCompatCorpusVerifier.class.getDeclaredMethod("requireIntSemantic", JSONObject.class, String.class);
		reqInt.setAccessible(true);
		Method reqLong = SnapshotCompatCorpusVerifier.class.getDeclaredMethod("requireLongSemantic", JSONObject.class, String.class);
		reqLong.setAccessible(true);

		JSONObject fractional = new JSONObject();
		fractional.put("gold", 12.5d);
		Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
				() -> reqInt.invoke(null, fractional, "gold"), "小数 12.5 必须被 requireIntSemantic 拒绝");
		Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
				() -> reqLong.invoke(null, fractional, "gold"), "小数 12.5 必须被 requireLongSemantic 拒绝");

		JSONObject intOverflow = new JSONObject();
		intOverflow.put("level", 3_000_000_000L);
		Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
				() -> reqInt.invoke(null, intOverflow, "level"), "超出 int 范围的 3000000000L 必须被 requireIntSemantic 拒绝");

		// 4. 重复清单条目拦截（使用真实语料副本制造 duplicate manifest）
		Path realCorpusDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		Path realManifestPath = realCorpusDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME);
		Assertions.assertTrue(Files.isRegularFile(realManifestPath));
		Path dupDir = tempDir.resolve("dup-corpus");
		Files.createDirectories(dupDir);
		JSONObject realManifest = JSONObject.parseObject(Files.readString(realManifestPath, StandardCharsets.UTF_8));
		JSONArray realEntries = realManifest.getJSONArray("snapshots");
		Assertions.assertNotNull(realEntries);
		Assertions.assertFalse(realEntries.isEmpty());
		JSONObject firstEntry = realEntries.getJSONObject(0);
		String firstFile = firstEntry.getString("file");
		Files.copy(realCorpusDir.resolve(firstFile), dupDir.resolve(firstFile));
		JSONObject dupManifest = new JSONObject();
		dupManifest.put("snapshots", new JSONArray(List.of(firstEntry, firstEntry.clone())));
		Files.writeString(dupDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				dupManifest.toJSONString(), StandardCharsets.UTF_8);
		ArchitectureInvariantError dupErr = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(dupDir, 940420L));
		Assertions.assertTrue(dupErr.getContextSummary().contains("CORPUS_DUPLICATE_ENTRY"),
				"重复样本条目必须触发 CORPUS_DUPLICATE_ENTRY，实际=" + dupErr.getContextSummary());
	}

	@Test
	void testD4Med03TwoPhaseCrashDrainPrioritizesVmeOverInvariantAndPreservesSuppressed() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(20260403L).withDefaultTopology()) {
			AtomicInteger callbackOrder = new AtomicInteger(0);

			// 注册两条挂起锁回调：第一条抛 ArchitectureInvariantError，第二条抛 StackOverflowError（VirtualMachineError）
			RFuture<Boolean> f1 = sim.callAsNode("GameServer-1", () ->
					sim.lockManager().acquireAsync("r4:vme:1", 10, TimeUnit.SECONDS));
			RFuture<Boolean> f2 = sim.callAsNode("GameServer-1", () ->
					sim.lockManager().acquireAsync("r4:vme:2", 10, TimeUnit.SECONDS));
			f1.onComplete((r, e) -> {
				callbackOrder.incrementAndGet();
				throw new ArchitectureInvariantError("R4_SECONDARY_INVARIANT", 940403L, "inv");
			});
			f2.onComplete((r, e) -> {
				callbackOrder.incrementAndGet();
				throw new StackOverflowError("R4_FATAL_VME");
			});

			StackOverflowError thrown = Assertions.assertThrows(StackOverflowError.class,
					() -> sim.crashAndColdBoot("GameServer-1"),
					"两阶段排空同时遇到 ArchitectureInvariantError 与 VirtualMachineError 时必须优先重抛 VirtualMachineError");
			Assertions.assertEquals(2, callbackOrder.get(), "两个回调均须完成排空");
			boolean hasSuppressedInv = false;
			for (Throwable sup : thrown.getSuppressed()) {
				if (ArchitectureInvariantError.findInChain(sup) != null) {
					hasSuppressedInv = true;
					break;
				}
			}
			Assertions.assertTrue(hasSuppressedInv,
					"被 VME 抢占主抛位置的 ArchitectureInvariantError 必须通过 addSuppressed 完整保留");
		}
	}

	@Test
	void testD4Low01TimedRFutureAwaitFastPathRethrowsInvariantError() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(20260404L).withDefaultTopology()) {
			// 通过内部 SimulatedRFutureState 构造已以 ArchitectureInvariantError 失败完结的 RFuture，测试定时 await 快速路径
			Class<?> stateClass = Class.forName("cn.game.games.core.dst.SimulatedLockManager$SimulatedRFutureState");
			var ctor = stateClass.getDeclaredConstructor(long.class);
			ctor.setAccessible(true);
			Object state = ctor.newInstance(999L);

			Method completeEx = stateClass.getDeclaredMethod("completeExceptionally", Throwable.class);
			completeEx.setAccessible(true);
			completeEx.invoke(state, new ArchitectureInvariantError("R4_FAST_PATH_INV", 940404L, "done invariant"));

			Method wrapMethod = SimulatedLockManager.class.getDeclaredMethod("wrapRFuture", stateClass);
			wrapMethod.setAccessible(true);
			@SuppressWarnings("unchecked")
			RFuture<Boolean> doneFailedFuture = (RFuture<Boolean>) wrapMethod.invoke(sim.lockManager(), state);

			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> doneFailedFuture.await(100L, TimeUnit.MILLISECONDS),
					"已完结失败的 RFuture 调用限时 await(timeout, unit) 快速路径必须重抛 ArchitectureInvariantError");
			Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> doneFailedFuture.awaitUninterruptibly(100L, TimeUnit.MILLISECONDS),
					"已完结失败的 RFuture 调用限时 awaitUninterruptibly(timeout, unit) 快速路径必须重抛 ArchitectureInvariantError");
		}
	}
}
