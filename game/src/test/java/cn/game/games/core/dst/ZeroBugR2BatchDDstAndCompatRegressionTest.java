package cn.game.games.core.dst;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.dst.concurrency.ConcurrencyModelCheckHarness;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.util.DAO;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.Config;
import cn.game.util.LockUtil;
import cn.game.util.ServerType;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * Round 2 Batch D（Domain 4：DST 确定性仿真、并发模型检查与跨版本快照兼容）12 项审计缺陷专项回归测试套件。
 */
@Isolated
public class ZeroBugR2BatchDDstAndCompatRegressionTest {

	public interface R2ProbeRpc {
		Future<Long> observeActorAsync();

		String slowSync() throws TimeoutException;

		void notifyBroadcast(String msg);

		int mutateProtocolWrapper(ProtobufProtocol protocol);
	}

	public interface DummyMapper {
	}

	public static class TestDbEntity implements DbEntity {
		public Object pk;
		public long playerId;

		public TestDbEntity() {
		}

		public TestDbEntity(Object pk, long playerId) {
			this.pk = pk;
			this.playerId = playerId;
		}

		@Override
		public Object primaryKey() {
			return pk;
		}

		@Override
		public Class<?> getMapperClass() {
			return DummyMapper.class;
		}

		@SuppressWarnings("unused")
		public long getPlayerId() {
			return playerId;
		}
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
	void testSchedulerStepRpcSaveTimerContextIsolationAndNoRecursiveChaos() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(50001L).withDefaultTopology()) {
			AtomicLong remoteObservedActor = new AtomicLong(-1L);
			sim.node("CrossServer-1").registerService(R2ProbeRpc.class, new R2ProbeRpc() {
				@Override
				public Future<Long> observeActorAsync() {
					long actor = DeterministicScheduler.currentActorId();
					remoteObservedActor.set(actor);
					return Future.succeededFuture(actor);
				}

				@Override
				public String slowSync() {
					return "ok";
				}

				@Override
				public void notifyBroadcast(String msg) {
				}

				@Override
				public int mutateProtocolWrapper(ProtobufProtocol protocol) {
					protocol.setSeq(999);
					protocol.setErrorCode(77);
					return protocol.getSeq();
				}
			});

			// H1.1 + H1.2: Actor 101 sends RPC, Actor 202 awaits another future driving stepOne -> CrossServer-1 must see DEFAULT_ACTOR_ID=1
			sim.runAsNode("GameServer-1", () -> DeterministicScheduler.runAsActor(101L, () -> {
				R2ProbeRpc proxy = RpcFactory.getImpl(R2ProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				proxy.observeActorAsync();
			}));
			Promise<String> driverPromise = Promise.promise();
			sim.scheduler().scheduleAfter(50L, "driver.done", () -> driverPromise.tryComplete("done"));
			sim.runAsNode("GameServer-2", () -> DeterministicScheduler.runAsActor(202L, () -> {
				try {
					AsyncUtils.awaitWithException(driverPromise.future(), 1_000L, TimeUnit.MILLISECONDS);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}));
			Assertions.assertEquals(DeterministicScheduler.DEFAULT_ACTOR_ID, remoteObservedActor.get(),
					"远端 RPC 执行绝不能继承外层 await 栈帧的 CURRENT_ACTOR_ID");

			// H1.3: runInNodeContext with unregistered node must detach outer CURRENT_NODE
			AtomicReference<String> unregisteredObservedNode = new AtomicReference<>();
			sim.runAsNode("GameServer-2", () ->
					sim.rpcTransport().runInNodeContext("UnregisteredNode-99", () ->
							unregisteredObservedNode.set(sim.rpcTransport().currentCallerServerId())));
			Assertions.assertNotEquals("GameServer-2", unregisteredObservedNode.get(),
					"未注册节点上下文必须解绑外层 CURRENT_NODE，不得沿用 GameServer-2");

			// H1.4: PlayerSaveSimulationBridge save.timeout fired during another node/actor's await preserves submitter context
			sim.saveBridge().setWriteDelayMs(60_000L);
			AtomicReference<String> timeoutCallbackNode = new AtomicReference<>();
			AtomicLong timeoutCallbackActor = new AtomicLong(-1L);
			PlayerData pd = new PlayerData();
			pd.setPlayerId(100_001L);
			sim.runAsNode("GameServer-1", () -> DeterministicScheduler.runAsActor(42L, () ->
					PlayerSaveCoordinator.shared().submit(new Object(), pd, false).result()
							.onComplete(ar -> {
								timeoutCallbackNode.set(sim.rpcTransport().currentCallerServerId());
								timeoutCallbackActor.set(DeterministicScheduler.currentActorId());
							})));
			Promise<String> longDriver = Promise.promise();
			sim.scheduler().scheduleAfter(35_000L, "driver.afterTimeout", () -> longDriver.tryComplete("done"));
			sim.runAsNode("GameServer-2", () -> DeterministicScheduler.runAsActor(99L, () -> {
				try {
					AsyncUtils.awaitWithException(longDriver.future(), 40_000L, TimeUnit.MILLISECONDS);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}));
			Assertions.assertEquals("GameServer-1", timeoutCallbackNode.get(), "保存超时回调必须绑定提交节点 GameServer-1");
			Assertions.assertEquals(42L, timeoutCallbackActor.get(), "保存超时回调必须绑定提交 Actor 42，而非外层驱动 Actor 99");

			// H2: async chaos event performing nested await must NOT recursively re-trigger onAwaitSuspend
			AtomicInteger chaosInvocations = new AtomicInteger(0);
			sim.scheduler().setAwaitChaosInjector((sched, ctx, timeoutMs) -> {
				chaosInvocations.incrementAndGet();
				sched.scheduleAfter(1L, "chaos.nestedAwait", () -> {
					Promise<String> inner = Promise.promise();
					sched.scheduleAfter(2L, "chaos.innerDone", () -> inner.tryComplete("inner-ok"));
					try {
						AsyncUtils.awaitWithException(inner.future(), 100L, TimeUnit.MILLISECONDS);
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				});
			});
			Promise<String> outer = Promise.promise();
			sim.scheduler().scheduleAfter(20L, "outer.done", () -> outer.tryComplete("outer-ok"));
			Assertions.assertEquals("outer-ok", AsyncUtils.awaitWithException(outer.future(), 1_000L, TimeUnit.MILLISECONDS));
			Assertions.assertEquals(1, chaosInvocations.get(), "异步混沌事件内部的嵌套 await 绝不能递归再次触发 onAwaitSuspend");
		}
	}

	@Test
	void testWatchdogLockEpochIsolationRFutureOverloadsAndActorScopedRelease() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(50002L).withDefaultTopology()) {
			// H3: releaseLocksOnNodeCrash=false -> rebooted node (epoch+1) must NOT reenter or unlock pre-crash Watchdog lock
			sim.lockManager().setReleaseLocksOnNodeCrash(false);
			AtomicReference<RLock> preCrashLock = new AtomicReference<>();
			sim.runAsNode("GameServer-1", () -> {
				RLock lock = LockUtil.tryLockNoExpiredNoWaitSync("r2:watchdog:key");
				Assertions.assertNotNull(lock);
				preCrashLock.set(lock);
			});
			sim.crashAndColdBoot("GameServer-1");
			sim.runAsNode("GameServer-1", () -> {
				Assertions.assertNull(LockUtil.tryLockNoWait(10, "r2:watchdog:key"),
						"冷启新代次节点在 30s Watchdog 残留期内严禁重入崩溃前旧进程的锁");
				Assertions.assertThrows(IllegalMonitorStateException.class, () -> preCrashLock.get().unlock(),
						"冷启新代次节点严禁直接解锁崩溃前旧进程持有的 Watchdog 锁");
			});
			sim.advanceVirtualMillis(30_001L);
			sim.runAsNode("GameServer-1", () -> {
				RLock reacquired = LockUtil.tryLockNoWait(10, "r2:watchdog:key");
				Assertions.assertNotNull(reacquired, "Watchdog 30s 租约过期后新代次节点应可正常重新加锁");
				LockUtil.unlock(reacquired);
			});

			// H4.1: RFuture.await(timeout, unit) returns boolean (false on timeout, true on completion)
			sim.lockManager().acquireForExternalOwner("r2:await:overload", 888L, 2_000L);
			RLock rlock = LockUtil.initLock("r2:await:overload");
			RFuture<Boolean> slowTry = rlock.tryLockAsync(5_000L, TimeUnit.MILLISECONDS);
			Assertions.assertFalse(slowTry.await(100L, TimeUnit.MILLISECONDS),
					"RFuture.await(timeout, unit) 超时必须返回 boolean false，不得抛 ClassCastException 或假死锁");
			Assertions.assertTrue(slowTry.await(5_000L, TimeUnit.MILLISECONDS),
					"外锁过期并获锁后 RFuture.await(timeout, unit) 必须返回 boolean true");
			Assertions.assertEquals(Boolean.TRUE, slowTry.getNow());
			rlock.forceUnlock();

			// H4.2: RLock.tryLockAsync(long waitTime, TimeUnit unit, long threadId) 3-arg overload
			sim.lockManager().acquireForExternalOwner("r2:trylock3arg", 999L, 50L);
			RLock rlock3 = LockUtil.initLock("r2:trylock3arg");
			RFuture<Boolean> f3 = rlock3.tryLockAsync(500L, -1L, TimeUnit.MILLISECONDS, 777L);
			sim.drainAll();
			Assertions.assertEquals(Boolean.TRUE, f3.getNow(), "3 参 tryLockAsync(waitTime, unit, threadId) 必须生效等待并获锁");
			Assertions.assertTrue(rlock3.isHeldByThread(777L), "3 参 tryLockAsync 必须归属显式传入的 threadId=777");
			rlock3.forceUnlock();

			// M3: releaseAllLocksForActor only releases locks on currentNodeId
			sim.runAsNode("GameServer-1", () -> Assertions.assertNotNull(LockUtil.tryLockNoWait(30, "r2:gs1:lock")));
			sim.runAsNode("GameServer-2", () -> Assertions.assertNotNull(LockUtil.tryLockNoWait(30, "r2:gs2:lock")));
			sim.runAsNode("GameServer-1", () -> sim.lockManager().releaseAllLocksForActor(DeterministicScheduler.DEFAULT_ACTOR_ID));
			Assertions.assertFalse(sim.lockManager().isKeyLocked("r2:gs1:lock"));
			Assertions.assertTrue(sim.lockManager().isKeyLocked("r2:gs2:lock"),
					"GameServer-1 释放同 actorId 锁时严禁误释 GameServer-2 持有的锁");
		}
	}

	@Test
	void testTwoPhaseCrashInvariantRethrowAwaitPriorityAndStepOneOrder() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(50003L).withDefaultTopology()) {
			// H5: crashAndColdBoot drains all 4 components & restores online even if lock callback throws ArchitectureInvariantError
			AtomicBoolean daoFailed = new AtomicBoolean(false);
			sim.runAsNode("GameServer-1", () -> {
				LockUtil.acquireAsync("r2:crash:inv", 30, TimeUnit.SECONDS).onComplete((ok, err) -> {
					if (err != null) {
						throw new ArchitectureInvariantError("R2_CRASH_LOCK_INVARIANT", 1L, "lock crash invariant");
					}
				});
				sim.daoBackend().executeCallableAsync(101L, () -> "pending").onFailure(err -> daoFailed.set(true));
			});
			ArchitectureInvariantError crashErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> sim.crashAndColdBoot("GameServer-1"));
			Assertions.assertEquals("R2_CRASH_LOCK_INVARIANT", crashErr.getInvariantCode());
			Assertions.assertTrue(daoFailed.get(), "即使前序锁崩溃回调抛异常，后续 DAO 崩溃排空仍必须执行");
			Assertions.assertTrue(sim.node("GameServer-1").isOnline(), "即使崩溃回调抛异常，目标节点仍必须在 finally 恢复在线");

			// H5.2: DAO crash callback ArchitectureInvariantError must propagate
			sim.runAsNode("GameServer-2", () ->
					sim.daoBackend().executeCallableAsync(202L, () -> "pending").onFailure(err -> {
						throw new ArchitectureInvariantError("R2_DAO_CRASH_INVARIANT", 202L, "dao crash invariant");
					}));
			ArchitectureInvariantError daoCrashErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> sim.crashAndColdBoot("GameServer-2"));
			Assertions.assertEquals("R2_DAO_CRASH_INVARIANT", daoCrashErr.getInvariantCode());
			Assertions.assertTrue(sim.node("GameServer-2").isOnline());

			// H6.1: Future failing with ArchitectureInvariantError after deadline must rethrow invariant, NOT TimeoutException
			sim.scheduler().setAwaitChaosInjector((sched, ctx, timeoutMs) ->
					sched.scheduleAfter(10L, "jump.pastDeadline", () -> sched.drainUntil(sched.clock().nowMillis() + 2_000L)));
			Promise<String> lateInv = Promise.promise();
			sim.scheduler().scheduleAfter(1_500L, "late.inv", () ->
					lateInv.tryFail(new ArchitectureInvariantError("R2_LATE_INVARIANT", 1L, "late invariant")));
			ArchitectureInvariantError lateErr = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> AsyncUtils.awaitWithException(lateInv.future(), 500L, TimeUnit.MILLISECONDS));
			Assertions.assertEquals("R2_LATE_INVARIANT", lateErr.getInvariantCode());
			sim.scheduler().setAwaitChaosInjector(null);

			// H6.2: Pre-registered onComplete jumping clock AFTER timely completion must NOT trigger false TimeoutException
			Promise<String> timely = Promise.promise();
			timely.future().onComplete(ar -> sim.clock().advanceBy(5_000L));
			sim.scheduler().scheduleAfter(100L, "timely.ok", () -> timely.tryComplete("on-time"));
			Assertions.assertEquals("on-time",
					AsyncUtils.awaitWithException(timely.future(), 500L, TimeUnit.MILLISECONDS),
					"按时完成的 Future 即使前置回调推进了时钟，也不应误报 TimeoutException");
		}

		// H6.3: stepOne MAX_VIRTUAL_TIME_EXCEEDED preserves offending event in nextEvents diagnostic
		try (DeterministicClusterSim shortSim = DeterministicClusterSim.open(
				50004L, DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, SimChaosPolicy.clean(), 100, 1_000L)) {
			shortSim.scheduler().scheduleAfter(5_000L, "offending.farEvent", () -> {
			});
			DeterministicDeadlockException dle = Assertions.assertThrows(
					DeterministicDeadlockException.class,
					() -> shortSim.scheduler().stepOne());
			Assertions.assertEquals("MAX_VIRTUAL_TIME_EXCEEDED", dle.getReasonCode());
			Assertions.assertTrue(dle.getMessage().contains("offending.farEvent"),
					"时间超限异常诊断必须保留未被弹出的队首罪魁祸首事件: " + dle.getMessage());
		}
	}

	@Test
	void testRpcBroadcastForcedFaultSyncTimeoutTrackingAndProtocolDeepCopy() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(50005L).withDefaultTopology()) {
			AtomicInteger broadcastHits = new AtomicInteger();
			AtomicInteger remoteCommitHits = new AtomicInteger();
			sim.node("GameServer-1").registerService(R2ProbeRpc.class, new R2ProbeRpc() {
				@Override
				public Future<Long> observeActorAsync() {
					return Future.succeededFuture(1L);
				}

				@Override
				public String slowSync() {
					return "gs1";
				}

				@Override
				public void notifyBroadcast(String msg) {
					broadcastHits.incrementAndGet();
				}

				@Override
				public int mutateProtocolWrapper(ProtobufProtocol protocol) {
					return 0;
				}
			});
			sim.node("CrossServer-1").registerService(R2ProbeRpc.class, new R2ProbeRpc() {
				@Override
				public Future<Long> observeActorAsync() {
					remoteCommitHits.incrementAndGet();
					return Future.succeededFuture(1L);
				}

				@Override
				public String slowSync() {
					remoteCommitHits.incrementAndGet();
					return "committed";
				}

				@Override
				public void notifyBroadcast(String msg) {
				}

				@Override
				public int mutateProtocolWrapper(ProtobufProtocol protocol) {
					protocol.setSeq(999);
					protocol.setErrorCode(88);
					return protocol.getSeq();
				}
			});

			// M1.1: Broadcast must NOT consume RPC_COMMITTED_BUT_TIMEOUT from forcedFaultQueue
			sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT);
			sim.runAsNode("CrossServer-1", () -> {
				R2ProbeRpc bc = RpcFactory.getImpl(R2ProbeRpc.class, null, CallType.Broadcast, null, ServerType.Game);
				bc.notifyBroadcast("hello");
			});
			AtomicReference<Throwable> p2pErr = new AtomicReference<>();
			sim.runAsNode("GameServer-1", () -> {
				R2ProbeRpc p2p = RpcFactory.getImpl(R2ProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				p2p.observeActorAsync().onFailure(p2pErr::set);
			});
			sim.drainAll();
			Assertions.assertEquals(1, broadcastHits.get());
			Assertions.assertEquals(1, remoteCommitHits.get());
			Assertions.assertInstanceOf(TimeoutException.class, p2pErr.get(),
					"Broadcast 不应消费 RPC_COMMITTED_BUT_TIMEOUT，后续 P2P 调用必须命中该定点故障");

			// M1.2: Sync RPC with RPC_COMMITTED_BUT_TIMEOUT and delay > 30s must remain tracked in pendingByTargetNode
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder().rpcDelayMs(40_000, 40_000).build());
			sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT);
			Assertions.assertThrows(TimeoutException.class, () -> sim.callAsNode("GameServer-1", () -> {
				R2ProbeRpc p2p = RpcFactory.getImpl(R2ProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				return p2p.slowSync();
			}));
			Assertions.assertEquals(1, sim.rpcTransport().discardPendingForNode("CrossServer-1"),
					"保留远端提交的超时同步 RPC 必须继续留在 pendingByTargetNode 供目标崩溃精准取消");

			// M1.3: BaseProtocol/ProtobufProtocol mutable wrapper must be deep-copied across nodes
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());
			ProtobufProtocol callerProto = new ProtobufProtocol(1000005, ShopBoxOpenRequest_15000040.getDefaultInstance(), 7);
			int remoteSeq = sim.callAsNode("GameServer-1", () -> {
				R2ProbeRpc p2p = RpcFactory.getImpl(R2ProbeRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross);
				return p2p.mutateProtocolWrapper(callerProto);
			});
			Assertions.assertEquals(999, remoteSeq);
			Assertions.assertEquals(7, callerProto.getSeq(), "跨节点传递 ProtobufProtocol 必须深拷贝隔离可变 seq");
			Assertions.assertEquals(0, callerProto.getErrorCode(), "跨节点传递 ProtobufProtocol 必须深拷贝隔离可变 errorCode");
		}
	}

	@Test
	void testDaoBackendKeysFlushAllRecoveryAndSimulatedDbCrossAccountSync() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(50006L).withDefaultTopology()) {
			// M2.1 + M2.3: primitive array PK, single-element Object[]{id} PK, and null PK (ownerId fallback) match insert & delete
			TestDbEntity arrEntity = new TestDbEntity(new int[] { 10, 20 }, 1001L);
			TestDbEntity singleArrEntity = new TestDbEntity(new Object[] { 555L }, 1002L);
			TestDbEntity nullPkEntity = new TestDbEntity(null, 1003L);

			DAO.insert(arrEntity);
			DAO.insert(singleArrEntity);
			DAO.insert(nullPkEntity);
			sim.drainAll();

			Assertions.assertEquals(3, sim.db().listStandaloneRows(DummyMapper.class.getName()).size());
			Future<Object> d1 = DAO.delete(arrEntity);
			Future<Object> d2 = DAO.delete(singleArrEntity);
			Future<Object> d3 = DAO.delete(nullPkEntity);
			sim.drainAll();
			Assertions.assertEquals(1, d1.result());
			Assertions.assertEquals(1, d2.result());
			Assertions.assertEquals(1, d3.result());
			Assertions.assertEquals(0, sim.db().listStandaloneRows(DummyMapper.class.getName()).size(),
					"基本类型数组/单元素 Object[]/null 主键实体经 DAO.delete 必须精准匹配并删除");

			// M2.2: flushAllAsync must recover failed unkeyed task (matching production DAO.flushAllAsync)
			sim.daoBackend().executeCallableAsync(0L, () -> {
				throw new IllegalStateException("unkeyed-fail");
			});
			Future<Void> flushAll = DAO.flushAllAsync();
			sim.drainAll();
			Assertions.assertTrue(flushAll.succeeded(), "无归属任务失败不应令 DAO.flushAllAsync 短路失败");

			// M4: SimulatedDB cross-account synchronized access sanity
			sim.db().initCrossAccount(1L, 100L);
			sim.db().commitCrossTxNonIdempotent("tx-1", 1L, 50L);
			Assertions.assertEquals(150L, sim.db().getCrossAccountBalance(1L));
			Assertions.assertEquals(1, sim.db().getCrossTxCommitCount("tx-1"));
			Assertions.assertEquals(150L, sim.db().totalCrossAccountBalance());
		}
	}

	@Test
	void testConcurrencyHarnessHardeningAndSnapshotManifestStrictness(@TempDir Path tempDir) throws Exception {
		// H7.3: setup / invalid worker count / postRoundVerifier exceptions propagate (never masked as CheckReport passed=false)
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("badWorkers", 1, 1, r ->
						new ConcurrencyModelCheckHarness.ConcurrentRound(List.of(() -> null, () -> null), () -> null)));
		Assertions.assertThrows(IllegalStateException.class, () ->
				ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("badFactory", 1, 1, r -> {
					throw new IllegalStateException("factory-boom");
				}));
		Assertions.assertThrows(IllegalStateException.class, () ->
				ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("badVerifier", 1, 1, r ->
						new ConcurrencyModelCheckHarness.ConcurrentRound(List.of(() -> null), () -> {
							throw new IllegalStateException("verifier-boom");
						})));

		// H7.4: worker VirtualMachineError propagates directly
		Assertions.assertThrows(StackOverflowError.class, () ->
				ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck("vmError", 1, 1, r ->
						new ConcurrencyModelCheckHarness.ConcurrentRound(List.of(() -> {
							throw new StackOverflowError("synthetic-so");
						}), () -> null)));

		// H7.2: virtual-thread timeout diagnostic explicitly flags VIRTUAL_THREAD_TIMEOUT_POSSIBLE_DEADLOCK
		CountDownLatch hangLatch = new CountDownLatch(1);
		ConcurrencyModelCheckHarness.CheckReport vtReport = ConcurrencyModelCheckHarness.runVirtualThreadBarrierCheck(
				"vtTimeoutDiag", 1, 120L, r ->
						new ConcurrencyModelCheckHarness.ConcurrentRound(List.of(() -> {
							hangLatch.await();
							return null;
						}), () -> null));
		hangLatch.countDown();
		Assertions.assertFalse(vtReport.passed());
		Assertions.assertTrue(vtReport.diagnosticSummary().contains("VIRTUAL_THREAD_TIMEOUT_POSSIBLE_DEADLOCK"),
				"虚拟线程超时必须明确标注 ThreadMXBean 盲区诊断，实际=" + vtReport.diagnosticSummary());

		// H8: real corpus manifest validates expectedRequiredModules; null numeric / malformed entries fail-closed as SNAPSHOT_BACKWARD_COMPAT_BROKEN
		HostPersistenceAndFaultAdapter persistenceSpi = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(persistenceSpi);
		Path realCorpusDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		List<SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry> realVerified = verifier.verifyCorpus(realCorpusDir, 900_000_089_000L);
		Assertions.assertEquals(3, realVerified.size());

		Path sample = realCorpusDir.resolve("v1_full_baseline_player.cbor.snappy");
		byte[] bytes = Files.readAllBytes(sample);
		String sha = SnapshotCompatCorpusVerifier.sha256Hex(bytes);
		Files.write(tempDir.resolve("sample.cbor.snappy"), bytes);

		for (String badManifest : List.of(
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[null]}",
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"sha256\":\"" + sha + "\",\"expectedSemantics\":\"not-an-object\"}]}",
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"sample.cbor.snappy\",\"sha256\":\"" + sha + "\",\"expectedSemantics\":{\"expectedMinGold\":null}}]}")) {
			Files.writeString(tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME), badManifest, StandardCharsets.UTF_8);
			ArchitectureInvariantError err = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> verifier.verifyCorpus(tempDir, 900_000_089_100L),
					"畸形清单或 null 数值字段必须统一 Fail-Closed 抛出 SNAPSHOT_BACKWARD_COMPAT_BROKEN: " + badManifest);
			Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, err.getInvariantCode());
		}
	}
}