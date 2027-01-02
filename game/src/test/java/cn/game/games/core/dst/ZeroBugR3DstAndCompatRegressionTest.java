package cn.game.games.core.dst;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerSaveSimulationBridge;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.util.CborSnappyUtil;
import cn.game.util.Config;
import cn.game.util.LockUtil;
import io.agentsop.zerobug.spi.PersistenceAndFaultSpi;

/**
 * Round 3 Batch C（Domain 4：DST 确定性仿真、两阶段崩溃排空与跨版本快照兼容）专项回归测试套件。
 */
@Isolated
public class ZeroBugR3DstAndCompatRegressionTest {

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
	void ensureTestMode() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@Test
	void testD4High02ColdBootCancelsSaveTimeoutAndFencesStaleNotify() {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(60001L).withDefaultTopology()) {
			// 1. 断电冷启必须取消已注册的 30s save.timeout，避免 drainAll() 幽灵推进 30 秒虚拟时钟
			sim.saveBridge().setWriteDelayMs(60_000L);
			PlayerData pd1 = new PlayerData();
			pd1.setPlayerId(200_001L);
			sim.runAsNode("GameServer-1", () ->
					PlayerSaveCoordinator.shared().submit(new Object(), pd1, false));
			sim.crashAndColdBoot("GameServer-1");
			long clockAfterCrash = sim.clock().nowMillis();
			sim.scheduler().drainAll();
			Assertions.assertEquals(clockAfterCrash, sim.clock().nowMillis(),
					"断电冷启必须取消旧节点 save.timeout 定时器，drainAll() 绝不得幽灵推进 +30s 时钟");

			// 2. 在 save.commit 刚完成并入队 save.notify 但尚未派发前发生断电冷启，旧代次 save.notify 回调必须被取消/拦截
			sim.saveBridge().setWriteDelayMs(5L);
			AtomicBoolean staleNotifyFired = new AtomicBoolean(false);
			PlayerData pd2 = new PlayerData();
			pd2.setPlayerId(200_002L);
			sim.runAsNode("GameServer-1", () ->
					PlayerSaveCoordinator.shared().submit(new Object(), pd2, false).result()
							.onComplete(ar -> staleNotifyFired.set(true)));
			// 精确单步推进到 save.commit 执行完毕（save.notify 刚入队 t+0），立刻触发冷启
			boolean stepped = sim.scheduler().stepOne();
			Assertions.assertTrue(stepped, "预期至少存在 save.commit 调度事件");
			sim.crashAndColdBoot("GameServer-1");
			sim.scheduler().drainAll();
			Assertions.assertFalse(staleNotifyFired.get(),
					"冷启前入队的旧代次 save.notify 回调在断电冷启后必须被取消并阻断执行");
		}
	}

	@Test
	void testD4High03TwoPhaseDrainCompletesRemainingTasksBeforeThrowingInvariant() {
		// 1. PlayerSaveSimulationBridge.drainPreparedColdBoot 遇到首笔 ArchitectureInvariantError 后，仍须排空剩余待保存任务并最终抛出
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(60002L).withDefaultTopology()) {
			AtomicBoolean draining = new AtomicBoolean(false);
			AtomicInteger drainCallbacks = new AtomicInteger(0);
			PlayerSaveSimulationBridge customBridge = new PlayerSaveSimulationBridge(
					sim.scheduler(),
					sim.clock(),
					sim.db(),
					() -> "GameServer-1",
					(nodeId, action) -> {
						if (draining.get()) {
							int idx = drainCallbacks.incrementAndGet();
							if (idx == 1) {
								throw new ArchitectureInvariantError("R3_SAVE_DRAIN_INV", 200_101L, "synthetic save drain invariant");
							}
						}
						action.run();
					});
			customBridge.setWriteDelayMs(60_000L);
			PlayerData pd1 = new PlayerData();
			pd1.setPlayerId(200_101L);
			PlayerData pd2 = new PlayerData();
			pd2.setPlayerId(200_102L);
			customBridge.coordinator().submit(new Object(), pd1, false);
			customBridge.coordinator().submit(new Object(), pd2, false);

			var prepared = customBridge.prepareColdBoot("GameServer-1");
			Assertions.assertEquals(2, prepared.size(), "预期存在 2 笔待排空在途主表保存");
			draining.set(true);
			ArchitectureInvariantError caughtSaveInv = Assertions.assertThrows(ArchitectureInvariantError.class, () ->
					customBridge.drainPreparedColdBoot("GameServer-1", prepared));
			Assertions.assertEquals("R3_SAVE_DRAIN_INV", caughtSaveInv.getInvariantCode());
			Assertions.assertEquals(2, drainCallbacks.get(),
					"drainPreparedColdBoot 首笔抛不变量后仍须继续排空第 2 笔在途主表保存");
		}

		// 2. SimulatedLockManager.drainPreparedNodeCrash 首笔回调抛不变量后，仍须取消后续锁任务并入队等待者唤醒
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(60003L).withDefaultTopology()) {
			String lockKey = "r3:drain:shared:lock";
			sim.runAsNode("GameServer-1", () -> {
				RLock held = LockUtil.tryLockNoExpiredNoWaitSync(lockKey);
				Assertions.assertNotNull(held);
			});
			AtomicBoolean secondOpCancelled = new AtomicBoolean(false);
			sim.runAsNode("GameServer-1", () -> {
				RFuture<Boolean> f1 = sim.lockManager().acquireAsync("r3:drain:op1", 5_000L, TimeUnit.MILLISECONDS);
				f1.onComplete((v, err) -> {
					if (err != null) {
						throw new ArchitectureInvariantError("R3_LOCK_DRAIN_INV", 1L, "synthetic lock drain invariant");
					}
				});
				RFuture<Boolean> f2 = sim.lockManager().acquireAsync("r3:drain:op2", 5_000L, TimeUnit.MILLISECONDS);
				f2.onComplete((v, err) -> {
					if (err instanceof CancellationException) {
						secondOpCancelled.set(true);
					}
				});
			});
			AtomicBoolean waiterAcquired = new AtomicBoolean(false);
			sim.runAsNode("GameServer-2", () -> {
				RLock contender = sim.lockManager().initLock(lockKey);
				contender.tryLockAsync(5_000L, 5_000L, TimeUnit.MILLISECONDS).whenComplete((ok, err) -> {
					if (Boolean.TRUE.equals(ok)) {
						waiterAcquired.set(true);
					}
				});
			});

			ArchitectureInvariantError caughtLockInv = Assertions.assertThrows(ArchitectureInvariantError.class, () ->
					sim.crashAndColdBoot("GameServer-1"));
			Assertions.assertEquals("R3_LOCK_DRAIN_INV", caughtLockInv.getInvariantCode());
			Assertions.assertTrue(secondOpCancelled.get(),
					"drainPreparedNodeCrash 首笔任务抛不变量后必须继续取消并完结后续锁操作");
			sim.scheduler().drainAll();
			Assertions.assertTrue(waiterAcquired.get(),
					"drainPreparedNodeCrash 抛不变量前必须已入队 orderedWakeups，使对端节点等待者成功接管锁");
		}
	}

	@Test
	void testD4Medium01UnregisteredNodeContextPreservesExplicitNodeIdWithoutDefaultFallback() {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(60004L).withDefaultTopology()) {
			AtomicReference<String> explicitUnregistered = new AtomicReference<>();
			AtomicReference<String> blankUnregistered = new AtomicReference<>();
			AtomicReference<String> detached = new AtomicReference<>();

			sim.runAsNode("GameServer-2", () -> {
				sim.rpcTransport().runInNodeContext("ShadowNode-42", () ->
						explicitUnregistered.set(sim.rpcTransport().currentCallerServerId()));
				sim.rpcTransport().runInNodeContext("   ", () ->
						blankUnregistered.set(sim.rpcTransport().currentCallerServerId()));
				sim.rpcTransport().runInDetachedNodeContext(() ->
						detached.set(sim.rpcTransport().currentCallerServerId()));
			});

			Assertions.assertEquals("ShadowNode-42", explicitUnregistered.get(),
					"显式传入非空未注册节点 ID 时必须保留该节点 ID，不得静默回退伪装为 defaultCallerNodeId");
			Assertions.assertNotEquals("GameServer-2", blankUnregistered.get(),
					"空白节点 ID 必须解绑外层节点身份");
			Assertions.assertNotEquals("GameServer-2", detached.get(),
					"detached 上下文必须解绑外层节点身份");
		}
	}

	@Test
	void testD4Low01TimedRFutureGetRethrowsCancellationExceptionDirectly() {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(60005L).withDefaultTopology()) {
			String lockKey = "r3:timedget:cancel";
			// 先由 GameServer-2 占住锁，保证 GameServer-1 的 tryLockAsync 必然挂起等待直至被取消
			sim.runAsNode("GameServer-2", () -> {
				RLock held = LockUtil.tryLockNoExpiredNoWaitSync(lockKey);
				Assertions.assertNotNull(held);
			});
			sim.runAsNode("GameServer-1", () -> {
				RLock contender = sim.lockManager().initLock(lockKey);
				RFuture<Boolean> future = contender.tryLockAsync(5_000L, 5_000L, TimeUnit.MILLISECONDS);
				sim.scheduler().scheduleAfter(5L, "r3.cancelFuture", () -> future.cancel(true));
				Assertions.assertThrows(CancellationException.class,
						() -> future.get(500L, TimeUnit.MILLISECONDS),
						"RFuture.get(timeout, unit) 遇取消时必须直接抛出 CancellationException 而非包裹为 ExecutionException");
			});
		}
	}

	@Test
	void testD4Low02SnapshotCompatFallbackPathRejectsEmptyMapAndMismatchedModuleKeys() throws Exception {
		// 使用非 HostPersistenceAndFaultAdapter 的最小 SPI 夹具，专门验证 SnapshotCompatCorpusVerifier.rebuildIsolatedPlayerWithKeys 回退路径
		AtomicInteger decodeCalls = new AtomicInteger(0);
		PersistenceAndFaultSpi stubSpi = new PersistenceAndFaultSpi() {
			@Override
			public byte[] encodeSnapshot(long entityId) {
				return new byte[0];
			}

			@Override
			public void decodeAndVerifySnapshot(long entityId, byte[] rawBytes) {
				decodeCalls.incrementAndGet();
			}

			@Override
			public int recordFaultCutPoints(Runnable scenario) {
				return 0;
			}

			@Override
			public void runWithFaultAt(int cutPointIndex, String faultKind, Runnable scenario) {
			}
		};
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(stubSpi);

		// 1. 空根 Map 必须被回退路径严格拒绝
		byte[] emptyMapBytes = CborSnappyUtil.compress(new LinkedHashMap<>());
		ArchitectureInvariantError emptyErr = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("empty-map", 900_910_000L, emptyMapBytes));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, emptyErr.getInvariantCode());
		Assertions.assertTrue(emptyErr.getMessage().contains("非空模块 Map"),
				"空根 Map 必须由回退路径精准拦截: " + emptyErr.getMessage());

		// 2. 模块键与实际类全限定名不匹配必须被回退路径严格拒绝
		Map<String, Object> badMap = new LinkedHashMap<>();
		badMap.put("cn.game.wrong.RenamedShopModule", new ShopModule());
		byte[] mismatchBytes = CborSnappyUtil.compress(badMap);
		ArchitectureInvariantError mismatchErr = Assertions.assertThrows(ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("mismatch-key", 900_920_000L, mismatchBytes));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, mismatchErr.getInvariantCode());
		Assertions.assertTrue(mismatchErr.getMessage().contains("SNAPSHOT_MODULE_KEY_MISMATCH"),
				"键名不匹配必须由回退路径精准拦截: " + mismatchErr.getMessage());
		Assertions.assertEquals(2, decodeCalls.get(), "预期通过自定义 SPI 触发 2 次回退路径校验");
	}
}
