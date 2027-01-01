package cn.game.games.core.dst;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.util.AsyncUtils;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.dst.concurrency.ConcurrencyModelCheckHarness;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.util.DAO;
import cn.game.util.Config;
import cn.game.util.LockUtil;
import cn.game.util.ServerType;
import io.agentsop.zerobug.dst.SimEventScheduler;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * Batch D（领域 4：DST 确定性仿真、并发模型检查与跨版本快照兼容）专项回归测试套件。
 * 逐一锁死跨节点异步上下文传播、同 Actor 跨节点锁竞争唤醒、RPC 异步句柄/广播/超时/可变 Number 隔离、
 * 时钟跳跃不绕过 await 截止时间、两阶段崩溃清理、SimEventScheduler 语义、快照 Fail-Closed 与 JVM 死锁检测。
 */
@Isolated
public class ZeroBugBatchDDstAndCompatRegressionTest {

	public interface ContextProbeRpc {
		Future<String> echoAsync(String msg);

		Future<String> hangAsync();

		String mutateNumber(AtomicInteger counter, BigInteger big);
	}

	public interface BroadcastProbeRpc {
		void notifyAllNodes(String payload);

		String invalidSyncReturn();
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
	void ensureTestMode() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
	}

	@Test
	void testAsyncCallbackContextPropagationAcrossRpcLockDaoAndSave() {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(40001L).withDefaultTopology()) {
			sim.node("CrossServer-1").registerService(ContextProbeRpc.class, new ContextProbeRpc() {
				@Override
				public Future<String> echoAsync(String msg) {
					Promise<String> p = Promise.promise();
					sim.scheduler().scheduleAfter(5L, "remote.echo", () -> p.complete("echo:" + msg));
					return p.future();
				}

				@Override
				public Future<String> hangAsync() {
					return Promise.<String>promise().future();
				}

				@Override
				public String mutateNumber(AtomicInteger counter, BigInteger big) {
					counter.addAndGet(100);
					return counter.get() + ":" + big;
				}
			});

			AtomicReference<String> rpcCallbackNode = new AtomicReference<>();
			AtomicLong rpcCallbackActor = new AtomicLong(-1L);
			AtomicReference<String> lockCallbackNode = new AtomicReference<>();
			AtomicLong lockCallbackActor = new AtomicLong(-1L);
			AtomicReference<String> daoCallbackNode = new AtomicReference<>();
			AtomicLong daoCallbackActor = new AtomicLong(-1L);
			AtomicReference<String> flushCallbackNode = new AtomicReference<>();
			AtomicLong flushCallbackActor = new AtomicLong(-1L);

			sim.runAsNode("GameServer-2", () -> DeterministicScheduler.runAsActor(42L, () -> {
				ContextProbeRpc proxy = RpcFactory.getImpl(ContextProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				proxy.echoAsync("ping").onSuccess(res -> {
					rpcCallbackNode.set(sim.rpcTransport().currentCallerServerId());
					rpcCallbackActor.set(DeterministicScheduler.currentActorId());
				});

				LockUtil.lockAndRunAsync(ok -> {
					Assertions.assertTrue(ok);
					lockCallbackNode.set(sim.rpcTransport().currentCallerServerId());
					lockCallbackActor.set(DeterministicScheduler.currentActorId());
				}, "batchD:ctx:lock");

				sim.daoBackend().executeCallableAsync(42L, () -> "dao-ok").onSuccess(v -> {
					daoCallbackNode.set(sim.rpcTransport().currentCallerServerId());
					daoCallbackActor.set(DeterministicScheduler.currentActorId());
				});
				DAO.flushAsync(42L).onSuccess(v -> {
					flushCallbackNode.set(sim.rpcTransport().currentCallerServerId());
					flushCallbackActor.set(DeterministicScheduler.currentActorId());
				});
			}));

			sim.drainAll();

			Assertions.assertEquals("GameServer-2", rpcCallbackNode.get(), "RPC 异步回调必须恢复调用方 CURRENT_NODE");
			Assertions.assertEquals(42L, rpcCallbackActor.get(), "RPC 异步回调必须恢复调用方 CURRENT_ACTOR_ID");
			Assertions.assertEquals("GameServer-2", lockCallbackNode.get(), "锁异步回调必须恢复调用方 CURRENT_NODE");
			Assertions.assertEquals(42L, lockCallbackActor.get(), "锁异步回调必须恢复调用方 CURRENT_ACTOR_ID");
			Assertions.assertEquals("GameServer-2", daoCallbackNode.get(), "DAO 异步回调必须恢复调用方 CURRENT_NODE");
			Assertions.assertEquals(42L, daoCallbackActor.get(), "DAO 异步回调必须恢复调用方 CURRENT_ACTOR_ID");
			Assertions.assertEquals("GameServer-2", flushCallbackNode.get(), "DAO flush 栅栏回调必须恢复调用方 CURRENT_NODE");
			Assertions.assertEquals(42L, flushCallbackActor.get(), "DAO flush 栅栏回调必须恢复调用方 CURRENT_ACTOR_ID");
		}
	}

	@Test
	void testCrossNodeSameActorLockContentionWakesUpOnRelease() {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(40002L).withDefaultTopology()) {
			AtomicReference<RLock> gs1Lock = new AtomicReference<>();
			// GameServer-1 (DEFAULT_ACTOR_ID=1) 先抢锁
			sim.runAsNode("GameServer-1", () -> {
				RLock lock = LockUtil.tryLockSync(0L, 30L, TimeUnit.SECONDS, "batchD:crossNodeContend");
				Assertions.assertNotNull(lock);
				gs1Lock.set(lock);
			});

			// GameServer-2 以相同 DEFAULT_ACTOR_ID=1 异步抢同一把锁
			AtomicBoolean gs2Acquired = new AtomicBoolean(false);
			AtomicLong acquiredAtMs = new AtomicLong(-1L);
			long startMs = sim.clock().nowMillis();
			sim.runAsNode("GameServer-2", () -> {
				RFuture<Boolean> f = LockUtil.lockAsync("batchD:crossNodeContend");
				f.onComplete((ok, err) -> {
					if (err == null && Boolean.TRUE.equals(ok)) {
						gs2Acquired.set(true);
						acquiredAtMs.set(sim.clock().nowMillis());
					}
				});
			});

			// 15ms 后 GameServer-1 释放锁，GameServer-2 的 ContentionWaiter 必须被立即唤醒而非耗尽 5s 超时
			sim.scheduler().scheduleAfter(15L, "gs1.unlock", () ->
					sim.runAsNode("GameServer-1", () -> LockUtil.unlock(gs1Lock.get())));

			sim.drainAll();

			Assertions.assertTrue(gs2Acquired.get(), "同 actorId 跨节点锁竞争在原持有节点释放后必须立即唤醒获锁");
			Assertions.assertTrue(acquiredAtMs.get() - startMs < 1_000L,
					"唤醒耗时应远小于 5s 等待超时，实际 deltaMs=" + (acquiredAtMs.get() - startMs));
		}
	}

	@Test
	void testRpcAsyncRemoteFutureCrashBroadcastSyncTimeoutAndMutableNumberIsolation() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(40003L).withDefaultTopology()) {
			AtomicInteger gs1Broadcasts = new AtomicInteger();
			AtomicInteger gs2Broadcasts = new AtomicInteger();
			sim.node("GameServer-1").registerService(BroadcastProbeRpc.class, new BroadcastProbeRpc() {
				@Override
				public void notifyAllNodes(String payload) {
					gs1Broadcasts.incrementAndGet();
				}

				@Override
				public String invalidSyncReturn() {
					return "bad";
				}
			});
			sim.node("GameServer-2").registerService(BroadcastProbeRpc.class, new BroadcastProbeRpc() {
				@Override
				public void notifyAllNodes(String payload) {
					gs2Broadcasts.incrementAndGet();
				}

				@Override
				public String invalidSyncReturn() {
					return "bad";
				}
			});
			sim.node("CrossServer-1").registerService(ContextProbeRpc.class, new ContextProbeRpc() {
				@Override
				public Future<String> echoAsync(String msg) {
					return Future.succeededFuture(msg);
				}

				@Override
				public Future<String> hangAsync() {
					return Promise.<String>promise().future();
				}

				@Override
				public String mutateNumber(AtomicInteger counter, BigInteger big) {
					counter.addAndGet(50);
					return counter.get() + ":" + big;
				}
			});

			// 1. CallType.Broadcast 必须投递到所有在线同类型节点，且拒绝非 void/Future 同步返回值
			sim.runAsNode("CrossServer-1", () -> {
				BroadcastProbeRpc broadcastProxy = RpcFactory.getImpl(BroadcastProbeRpc.class, null, CallType.Broadcast, null, ServerType.Game);
				broadcastProxy.notifyAllNodes("season-open");
				Assertions.assertThrows(IllegalArgumentException.class, broadcastProxy::invalidSyncReturn,
						"Broadcast RPC 不允许非 void/Future 同步返回值");
			});
			sim.drainAll();
			Assertions.assertEquals(1, gs1Broadcasts.get(), "GameServer-1 必须收到广播");
			Assertions.assertEquals(1, gs2Broadcasts.get(), "GameServer-2 必须收到广播");

			// 2. 远端返回未完成 async Future 时，pendingByTargetNode 必须持续跟踪直至完成；目标崩溃须立即失败化调用方 Future
			AtomicReference<Throwable> crashFailure = new AtomicReference<>();
			sim.runAsNode("GameServer-1", () -> {
				ContextProbeRpc proxy = RpcFactory.getImpl(ContextProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				proxy.hangAsync().onFailure(crashFailure::set);
			});
			// 推进 100ms 让 rpc.deliver 已执行完毕并挂载 remoteFuture.onComplete
			sim.advanceVirtualMillis(100L);
			Assertions.assertNull(crashFailure.get(), "崩溃前挂起的远端异步 RPC 尚未失败");
			sim.crashAndColdBoot("CrossServer-1");
			sim.drainAll();
			Assertions.assertInstanceOf(TimeoutException.class, crashFailure.get(),
					"远端返回未完成 Future 期间目标节点崩溃，调用方必须立即收到 DST_RPC_TARGET_CRASHED");
			Assertions.assertTrue(crashFailure.get().getMessage().contains("DST_RPC_TARGET_CRASHED"));

			// 3. 同步 RPC 超时后必须主动 fail Promise 清理在途句柄（后续崩溃不应再看到泄漏的 pending RPC）
			sim.node("CrossServer-1").registerService(SyncHangRpc.class, () -> {
				// 用一个同步代理配合极长延迟触发同步超时
				return "never";
			});
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder().rpcDelayMs(40_000, 40_000).build());
			Assertions.assertThrows(TimeoutException.class, () -> sim.callAsNode("GameServer-1", () -> {
				SyncHangRpc proxy = RpcFactory.getImpl(SyncHangRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				return proxy.slowSync();
			}));
			Assertions.assertEquals(0, sim.rpcTransport().discardPendingForNode("CrossServer-1"),
					"同步 RPC 超时后在途映射必须已清理干净，不得泄漏");

			// 4. 可变 Number 子类（AtomicInteger）跨节点必须深拷贝隔离，不可变 BigInteger 透传
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());
			AtomicInteger callerCounter = new AtomicInteger(7);
			String rpcRes = sim.callAsNode("GameServer-1", () -> {
				ContextProbeRpc proxy = RpcFactory.getImpl(ContextProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				return proxy.mutateNumber(callerCounter, BigInteger.valueOf(999L));
			});
			Assertions.assertEquals("57:999", rpcRes);
			Assertions.assertEquals(7, callerCounter.get(), "跨节点传递可变 AtomicInteger 必须经深拷贝隔离，不得被远端原地篡改");
		}
	}

	public interface SyncHangRpc {
		String slowSync() throws TimeoutException;
	}

	@Test
	void testAwaitDeadlineAgainstClockJumpCrashTwoPhaseLockDrainAndSimSchedulerBridge() {
		long beforeMidnight = LocalDateTime.of(2026, 4, 1, 23, 59, 55)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		// 1. 默认跨日混沌注入器在有界短超时 await 下必须跳过超 deadline 跳跃；且自定义时钟跳跃超过 deadline 后完成必须仍抛 TimeoutException
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(
				40004L,
				beforeMidnight,
				SimChaosPolicy.builder().awaitMidnightProbability(1.0).build()).withDefaultTopology()) {
			Promise<String> shortPending = Promise.promise();
			sim.scheduler().scheduleAfter(100L, "short.ok", () -> shortPending.tryComplete("fast"));
			Assertions.assertDoesNotThrow(() ->
					Assertions.assertEquals("fast", AsyncUtils.awaitWithException(shortPending.future(), 500L, TimeUnit.MILLISECONDS)));
			Assertions.assertTrue(
					sim.trace().snapshot().stream().anyMatch(e -> "SKIP_DEFAULT_CHAOS_MIDNIGHT_DEADLINE".equals(e.category())),
					"有界短超时 await 下默认跨日注入器必须跳过超 deadline 跳跃");

			// 自定义混沌注入器强行在 await 中途跨日跳跃，晚于 deadline(500ms) 在 2000ms 完成的 Future 仍必须抛 TimeoutException
			sim.scheduler().setAwaitChaosInjector((sched, ctx, timeoutMs) ->
					sched.scheduleAfter(10L, "custom.midnightJump", sim::advanceAcrossMidnight));
			Promise<String> lateFuture = Promise.promise();
			sim.scheduler().scheduleAfter(2_000L, "late.complete", () -> lateFuture.tryComplete("too-late"));
			Assertions.assertThrows(TimeoutException.class, () ->
					AsyncUtils.awaitWithException(lateFuture.future(), 500L, TimeUnit.MILLISECONDS),
					"时钟跳跃导致 Future 在超过 deadline 后完成时，awaitWithException 仍必须抛出 TimeoutException");
			sim.scheduler().setAwaitChaosInjector(null);

			// 2. 两阶段崩溃清理：锁取消失败回调触发时，PlayerSaveCoordinator 旧实例必须已在第一阶段销毁重建
			AtomicReference<PlayerSaveCoordinator> preCrashCoord = new AtomicReference<>();
			AtomicReference<PlayerSaveCoordinator> observedDuringLockCrash = new AtomicReference<>();
			sim.runAsNode("GameServer-1", () -> {
				preCrashCoord.set(PlayerSaveCoordinator.shared());
				RFuture<Boolean> f = LockUtil.acquireAsync("batchD:twoPhaseCrash", 30, TimeUnit.SECONDS);
				f.onComplete((ok, err) -> {
					if (err != null) {
						observedDuringLockCrash.set(PlayerSaveCoordinator.shared());
					}
				});
			});
			sim.crashAndColdBoot("GameServer-1");
			Assertions.assertNotNull(observedDuringLockCrash.get(), "节点崩溃应触发在途锁取消回调");
			Assertions.assertNotSame(preCrashCoord.get(), observedDuringLockCrash.get(),
					"阶段二锁崩溃回调触发时必须已销毁旧保存协调器，绝不观测到崩溃前旧协调器实例");

			// 3. asSimEventScheduler() 返回真实正序号与实际排空步数
			SimEventScheduler bridge = sim.asSimEventScheduler();
			AtomicInteger executed = new AtomicInteger();
			long seq1 = bridge.scheduleAfter(5L, "bridge.e1", executed::incrementAndGet);
			long seq2 = bridge.scheduleAfter(10L, "bridge.e2", executed::incrementAndGet);
			Assertions.assertTrue(seq1 > 0L && seq2 > seq1, "scheduleAfter 必须返回严格递增的正整数事件序号");
			int drained = bridge.drainAll();
			Assertions.assertEquals(2, executed.get());
			Assertions.assertTrue(drained >= 2, "drainAll 必须返回真实执行的事件步数，实际=" + drained);
		}
	}

	@Test
	void testSnapshotCompatVerifierFailClosedOnMissingSemanticsAndSupportsMultiModuleCheck(@TempDir Path tempDir) throws Exception {
		HostPersistenceAndFaultAdapter persistenceSpi = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(persistenceSpi);

		Path realCorpusDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		Path fullSample = realCorpusDir.resolve("v1_full_baseline_player.cbor.snappy");
		byte[] bytes = Files.readAllBytes(fullSample);
		String sha = SnapshotCompatCorpusVerifier.sha256Hex(bytes);
		Files.write(tempDir.resolve("sample.cbor.snappy"), bytes);

		// 1. 缺失 expectedSemantics 或空对象 {} 必须 Fail-Closed 抛出 CORPUS_EXPECTED_SEMANTICS_MISSING
		for (String manifestJson : List.of(
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\"" + sha + "\"}]}",
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\"" + sha + "\",\"expectedSemantics\":{}}]}")) {
			Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME), manifestJson, StandardCharsets.UTF_8);
			ArchitectureInvariantError err = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> verifier.verifyCorpus(tempDir, 900_000_088_000L));
			Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, err.getInvariantCode());
			Assertions.assertTrue(err.getContextSummary().contains("CORPUS_EXPECTED_SEMANTICS_MISSING"),
					"缺失或空 expectedSemantics 必须触发 CORPUS_EXPECTED_SEMANTICS_MISSING: " + err.getContextSummary());
		}

		// 2. 多模块 expectedRequiredModules 正反例
		Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\""
						+ sha + "\",\"expectedSemantics\":{\"expectedRequiredModules\":[\"PlayerModule\",\"CurrencyModule\",\"ShopModule\",\"ItemModule\"]}}]}",
				StandardCharsets.UTF_8);
		List<SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry> okEntries = verifier.verifyCorpus(tempDir, 900_000_088_100L);
		Assertions.assertEquals(1, okEntries.size());

		Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\""
						+ sha + "\",\"expectedSemantics\":{\"expectedRequiredModules\":[\"CurrencyModule\",\"NonExistentFutureModule\"]}}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError missingModErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, 900_000_088_200L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, missingModErr.getInvariantCode());
		Assertions.assertTrue(missingModErr.getContextSummary().contains("NonExistentFutureModule"));
	}

	@Test
	void testConcurrencyHarnessNoLeakInvariantPriorityAndRealJvmDeadlockDetection() {
		// 1. 参数非法在创建线程池前即拒绝，绝不泄漏线程池
		Assertions.assertThrows(NullPointerException.class,
				() -> ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("nullFactory", 1, 2, null));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("zeroRounds", 0, 2, r -> null));

		// 2. ArchitectureInvariantError 享有最高重抛优先级，绝不被其他 worker 的普通 RuntimeException 掩盖
		ArchitectureInvariantError priorityErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("invariantPriority", 1, 2, round ->
						new ConcurrencyModelCheckHarness.ConcurrentRound(
								List.of(
										() -> {
											throw new RuntimeException("ordinary worker failure");
										},
										() -> {
											throw new ArchitectureInvariantError("BATCH_D_INVARIANT_PRIORITY", 1L, "must win");
										}),
								() -> null)));
		Assertions.assertEquals("BATCH_D_INVARIANT_PRIORITY", priorityErr.getInvariantCode());

		// 3. 真实 JVM 显式锁 AB-BA 死锁必须在超时后由 ThreadMXBean.findDeadlockedThreads 精准诊断为 JVM_DEADLOCK_DETECTED
		ConcurrencyModelCheckHarness.CheckReport deadlockReport = ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck(
				"realJvmDeadlockProbe", 1, 2, 400L, round -> {
					ReentrantLock lockA = new ReentrantLock();
					ReentrantLock lockB = new ReentrantLock();
					CountDownLatch bothHoldFirst = new CountDownLatch(2);
					return new ConcurrencyModelCheckHarness.ConcurrentRound(
							List.of(
									() -> {
										lockA.lockInterruptibly();
										try {
											bothHoldFirst.countDown();
											bothHoldFirst.await();
											lockB.lockInterruptibly();
											try {
												return null;
											} finally {
												lockB.unlock();
											}
										} finally {
											lockA.unlock();
										}
									},
									() -> {
										lockB.lockInterruptibly();
										try {
											bothHoldFirst.countDown();
											bothHoldFirst.await();
											lockA.lockInterruptibly();
											try {
												return null;
											} finally {
												lockA.unlock();
											}
										} finally {
											lockB.unlock();
										}
									}),
							() -> null);
				});
		Assertions.assertFalse(deadlockReport.passed(), "真实 AB-BA 死锁必须判失败");
		Assertions.assertTrue(deadlockReport.diagnosticSummary().contains("JVM_DEADLOCK_DETECTED"),
				"超时诊断必须明确输出 JVM_DEADLOCK_DETECTED，实际=" + deadlockReport.diagnosticSummary());
	}
}