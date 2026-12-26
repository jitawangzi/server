package cn.game.games.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.execute.SaveMailboxFixture;
import cn.game.core.net.process.IdVirtualThreadProcessor;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Equip;
import cn.game.games.cache.entity.GameActivity;
import cn.game.games.cache.entity.GuildData;
import cn.game.games.cache.entity.Item;
import cn.game.games.cache.entity.Mail;
import cn.game.games.net.game.module.quest.Quest;
import io.vertx.core.Future;

/**
 * 验证 {@link DAO} 按实体归属 ID 路由的严格 FIFO 有序异步写通道、排空栅栏、异常隔离、可重入并发限流及归属 ID 解析契约。
 */
@Isolated
class DAOOrderedWriteTest {

	@AfterEach
	void resetLimiterAndDrain() {
		DAO.resetConcurrencyLimitForTest(64);
		DAO.flushAll(5, TimeUnit.SECONDS);
	}

	/**
	 * 同一归属实体的慢任务与快任务必须严格按提交顺序串行执行，而不同归属实体之间保持并发推进互不阻塞。
	 */
	@Test
	void perOwnerStrictFifoWhileDifferentOwnersRunConcurrently() throws Exception {
		List<String> owner1Order = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch owner1FirstEntered = new CountDownLatch(1);
		CountDownLatch releaseOwner1First = new CountDownLatch(1);
		AtomicBoolean owner2FinishedWhileOwner1Blocked = new AtomicBoolean(false);

		Future<String> f1Insert = DAO.execute(10001L, () -> {
			owner1FirstEntered.countDown();
			Assertions.assertTrue(releaseOwner1First.await(5, TimeUnit.SECONDS));
			owner1Order.add("insert");
			return "insert";
		});
		Future<String> f1Update = DAO.execute(10001L, () -> {
			owner1Order.add("update");
			return "update";
		});
		Future<String> f1Delete = DAO.execute(10001L, () -> {
			owner1Order.add("delete");
			return "delete";
		});

		Assertions.assertTrue(owner1FirstEntered.await(5, TimeUnit.SECONDS));

		Future<String> f2Task = DAO.execute(10002L, () -> {
			owner2FinishedWhileOwner1Blocked.set(owner1Order.isEmpty());
			return "owner2-ok";
		});
		Assertions.assertEquals("owner2-ok", AsyncUtils.await(f2Task, 5, TimeUnit.SECONDS));
		Assertions.assertTrue(owner2FinishedWhileOwner1Blocked.get(), "不同玩家的异步写通道不应被慢玩家阻塞");

		releaseOwner1First.countDown();
		DAO.flushSync(10001L, 5, TimeUnit.SECONDS);

		Assertions.assertTrue(f1Insert.succeeded());
		Assertions.assertTrue(f1Update.succeeded());
		Assertions.assertTrue(f1Delete.succeeded());
		Assertions.assertEquals(List.of("insert", "update", "delete"), owner1Order);
	}

	/**
	 * 排空栅栏完成时，调用前已提交的所有“发后即忘”异步写任务必须 100% 执行完毕，且通道排空后自动回收不泄漏内存。
	 */
	@Test
	void flushBarrierWaitsForAllPriorFireAndForgetTasksAndRetiresIdleLanes() {
		Future<Void> idleFlush = DAO.flushAsync(999999L);
		Assertions.assertTrue(idleFlush.isComplete(), "空闲归属 ID 排空应立即返回已完成凭证");
		Assertions.assertEquals(0, DAO.activeLaneCount(), "空闲排空不应创建残留通道");

		AtomicInteger completed = new AtomicInteger();
		for (int i = 0; i < 6; i++) {
			final int step = i;
			DAO.execute(20001L, () -> {
				Thread.sleep(10L);
				Assertions.assertEquals(step, completed.getAndIncrement());
				return step;
			});
		}

		DAO.flushSync(20001L, 5, TimeUnit.SECONDS);
		Assertions.assertEquals(6, completed.get(), "flushSync 返回时所有前序异步写必须已确切完成");

		DAO.flushAll(5, TimeUnit.SECONDS);
		Assertions.assertEquals(0, DAO.activeLaneCount(), "全部任务排空后活跃通道数必须归零");
	}

	/**
	 * 当通道内最后一条任务已被工作虚拟线程取出并处于执行中（此时等待队列为空）时调用 {@code flushAsync}，
	 * 排空栅栏仍必须准确命中该活跃通道并等待正在执行的这条任务彻底落盘后才完成。
	 */
	@Test
	void flushBarrierWaitsForCurrentlyExecutingLastJobBeforeLaneRetires() throws Exception {
		CountDownLatch jobEntered = new CountDownLatch(1);
		CountDownLatch allowJobFinish = new CountDownLatch(1);
		AtomicBoolean jobCompleted = new AtomicBoolean(false);

		DAO.execute(20002L, () -> {
			jobEntered.countDown();
			Assertions.assertTrue(allowJobFinish.await(5, TimeUnit.SECONDS));
			jobCompleted.set(true);
			return "in-flight-done";
		});

		Assertions.assertTrue(jobEntered.await(5, TimeUnit.SECONDS));
		Future<Void> flushFuture = DAO.flushAsync(20002L);
		Assertions.assertFalse(flushFuture.isComplete(), "最后一条在途任务尚未结束时 flushAsync 绝不能提前报完成");

		allowJobFinish.countDown();
		AsyncUtils.await(flushFuture, 5, TimeUnit.SECONDS);
		Assertions.assertTrue(jobCompleted.get(), "flushAsync 完成时正在执行的最后一条任务必须已落盘结束");
	}

	/**
	 * 单笔异步写抛异常仅使该笔 Future 失败，不得打死后续同玩家队列任务，也不得挂死排空栅栏。
	 */
	@Test
	void failingWriteDoesNotPoisonOwnerLaneOrHangFlushBarrier() {
		List<String> executed = Collections.synchronizedList(new ArrayList<>());

		Future<String> okBefore = DAO.execute(30001L, () -> {
			executed.add("before");
			return "before";
		});
		Future<String> failing = DAO.execute(30001L, () -> {
			executed.add("fail");
			throw new IllegalStateException("simulated sql error");
		});
		Future<String> okAfter = DAO.execute(30001L, () -> {
			executed.add("after");
			return "after";
		});

		DAO.flushSync(30001L, 5, TimeUnit.SECONDS);

		Assertions.assertTrue(okBefore.succeeded());
		Assertions.assertTrue(failing.failed());
		Assertions.assertInstanceOf(IllegalStateException.class, failing.cause());
		Assertions.assertTrue(okAfter.succeeded());
		Assertions.assertEquals(List.of("before", "fail", "after"), executed);
	}

	/**
	 * 可重入并发信号量既能限制跨通道最大并发连接占用，又允许同一虚拟线程内嵌套同步调用而不自死锁。
	 */
	@Test
	void reentrantSemaphoreLimitsConcurrencyWithoutNestedDeadlock() throws Exception {
		DAO.resetConcurrencyLimitForTest(2);
		AtomicInteger currentActive = new AtomicInteger();
		AtomicInteger maxObserved = new AtomicInteger();
		CountDownLatch twoEntered = new CountDownLatch(2);
		CountDownLatch releaseGate = new CountDownLatch(1);

		List<Future<Integer>> futures = new ArrayList<>();
		for (int i = 1; i <= 4; i++) {
			final long ownerId = 40000L + i;
			final int val = i;
			futures.add(DAO.execute(ownerId, () -> {
				int active = currentActive.incrementAndGet();
				maxObserved.accumulateAndGet(active, Math::max);
				twoEntered.countDown();
				if (val <= 2) {
					Assertions.assertTrue(releaseGate.await(5, TimeUnit.SECONDS));
				}
				try {
					// 在已持有许可的异步通道线程内重入调用 executeSync，验证不会因信号量耗尽而自死锁
					return DAO.executeSync(() -> val * 10);
				} finally {
					currentActive.decrementAndGet();
				}
			}));
		}

		Assertions.assertTrue(twoEntered.await(5, TimeUnit.SECONDS));
		Thread.sleep(40L);
		Assertions.assertTrue(maxObserved.get() <= 2, "并发许可上限为 2 时活跃任务不得超过 2");
		releaseGate.countDown();

		List<Integer> results = new ArrayList<>();
		for (Future<Integer> future : futures) {
			results.add(AsyncUtils.await(future, 5, TimeUnit.SECONDS));
		}
		Assertions.assertEquals(List.of(10, 20, 30, 40), results);
		Assertions.assertTrue(maxObserved.get() <= 2);
	}

	/**
	 * 验证核心独立表实体的显式 {@code ownerId()} 覆写、{@code getPlayerId()} 反射兜底及全局表默认 0 路由。
	 */
	@Test
	void resolveOwnerIdCoversExplicitOverridesAndReflectedPlayerIdFallback() {
		Mail mail = new Mail();
		mail.setPlayerId(50001L);
		Assertions.assertEquals(50001L, DAO.resolveOwnerId(mail));

		Item item = new Item();
		item.setPlayerId(50002L);
		Assertions.assertEquals(50002L, DAO.resolveOwnerId(item));

		Equip equip = new Equip();
		equip.setPlayerId(50003L);
		Assertions.assertEquals(50003L, DAO.resolveOwnerId(equip));

		Quest quest = new Quest();
		quest.setPlayerId(50004L);
		Assertions.assertEquals(50004L, DAO.resolveOwnerId(quest));

		GuildData guild = new GuildData();
		guild.setId(60001L);
		Assertions.assertEquals(60001L, DAO.resolveOwnerId(guild));

		GameActivity activity = new GameActivity();
		activity.setId(70001L);
		Assertions.assertEquals(70001L, DAO.resolveOwnerId(activity));

		DbEntity reflectedEntity = new ReflectedPlayerEntity(80001L);
		Assertions.assertEquals(80001L, DAO.resolveOwnerId(reflectedEntity));

		DbEntity globalEntity = new GlobalUnkeyedEntity();
		Assertions.assertEquals(0L, DAO.resolveOwnerId(globalEntity));
	}

	/**
	 * 验证同一邮箱内重入与跨玩家双向异步投递在真实虚拟线程邮箱下不会互锁。
	 */
	@Test
	void mailboxProcessorSupportsSamePlayerReentrancyCheckAndCrossPlayerNonBlockingMutualDelivery() throws Exception {
		try (var service = SaveMailboxFixture.create()) {
			IdVirtualThreadProcessor processor = new IdVirtualThreadProcessor(service);
			CountDownLatch bothEntered = new CountDownLatch(2);
			CountDownLatch crossDelivered = new CountDownLatch(2);
			java.util.concurrent.atomic.AtomicLong observedPlayerA = new java.util.concurrent.atomic.AtomicLong();
			java.util.concurrent.atomic.AtomicLong observedPlayerB = new java.util.concurrent.atomic.AtomicLong();

			Future<Void> playerATask = processor.processAsync(101L, () -> {
				observedPlayerA.set(cn.game.core.execute.MailboxProcessor.currentEntityId());
				bothEntered.countDown();
				try {
					Assertions.assertTrue(bothEntered.await(5, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
				// 模拟跨玩家通知走异步入箱而非阻塞互等，打破 A <-> B 环路
				processor.processAsync(202L, crossDelivered::countDown, false);
			}, false);

			Future<Void> playerBTask = processor.processAsync(202L, () -> {
				observedPlayerB.set(cn.game.core.execute.MailboxProcessor.currentEntityId());
				bothEntered.countDown();
				try {
					Assertions.assertTrue(bothEntered.await(5, TimeUnit.SECONDS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
				processor.processAsync(101L, crossDelivered::countDown, false);
			}, false);

			AsyncUtils.await(playerATask, 5, TimeUnit.SECONDS);
			AsyncUtils.await(playerBTask, 5, TimeUnit.SECONDS);
			Assertions.assertEquals(101L, observedPlayerA.get());
			Assertions.assertEquals(202L, observedPlayerB.get());
			Assertions.assertTrue(crossDelivered.await(5, TimeUnit.SECONDS));
		}
	}

	/**
	 * 验证无归属（ownerId=0）异步写能被 {@link DAO#flushAll} 排空，且单许可上限下完成监听器已退出 {@code DbPermit}，不会在触发后续 DAO 任务时饥饿自死锁。
	 */
	@Test
	void unkeyedTasksDrainViaFlushAllAndCompletionListenerRunsOutsideDbPermit() throws Exception {
		AtomicBoolean unkeyedFinished = new AtomicBoolean(false);
		DAO.execute(0L, () -> {
			Thread.sleep(30L);
			unkeyedFinished.set(true);
			return "unkeyed-ok";
		});
		DAO.flushAll(5, TimeUnit.SECONDS);
		Assertions.assertTrue(unkeyedFinished.get(), "flushAll 返回时无归属异步任务必须已全部排空");

		DAO.resetConcurrencyLimitForTest(1);
		java.util.concurrent.CompletableFuture<String> chainedResult = new java.util.concurrent.CompletableFuture<>();
		Future<String> first = DAO.execute(41001L, () -> "first-done");
		first.onComplete(ar -> {
			if (ar.failed()) {
				chainedResult.completeExceptionally(ar.cause());
				return;
			}
			try {
				// 仅 1 个并发许可时，若完成回调仍占着 DbPermit，此处的嵌套跨通道 DAO 任务将卡死 30s 超时
				String second = AsyncUtils.await(DAO.execute(41002L, () -> "second-done"), 5, TimeUnit.SECONDS);
				chainedResult.complete(ar.result() + "->" + second);
			} catch (Throwable t) {
				chainedResult.completeExceptionally(t);
			}
		});
		Assertions.assertEquals("first-done->second-done", chainedResult.get(5, TimeUnit.SECONDS));
	}

	/**
	 * 验证 {@link cn.game.games.net.game.helper.PlayerWriteGuard#isInOtherPlayerMailbox(long)} 准确区分无实体匿名邮箱池与真实其他玩家邮箱。
	 */
	@Test
	void anonymousPoolMailboxIsNotMisclassifiedAsOtherPlayerMailbox() throws Exception {
		try (var service = SaveMailboxFixture.create()) {
			IdVirtualThreadProcessor processor = new IdVirtualThreadProcessor(service);
			AtomicBoolean inAnonymousPoolFlag = new AtomicBoolean(true);
			AtomicBoolean inOtherPlayerFlag = new AtomicBoolean(false);
			AtomicBoolean inSamePlayerFlag = new AtomicBoolean(true);

			AsyncUtils.await(processor.processAsync(0L, () -> {
				inAnonymousPoolFlag.set(cn.game.games.net.game.helper.PlayerWriteGuard.isInOtherPlayerMailbox(12345L));
			}, false), 5, TimeUnit.SECONDS);

			AsyncUtils.await(processor.processAsync(99999L, () -> {
				inOtherPlayerFlag.set(cn.game.games.net.game.helper.PlayerWriteGuard.isInOtherPlayerMailbox(12345L));
			}, false), 5, TimeUnit.SECONDS);

			AsyncUtils.await(processor.processAsync(12345L, () -> {
				inSamePlayerFlag.set(cn.game.games.net.game.helper.PlayerWriteGuard.isInOtherPlayerMailbox(12345L));
			}, false), 5, TimeUnit.SECONDS);

			Assertions.assertFalse(inAnonymousPoolFlag.get(), "entityId=0 匿名分片池不得被误判为其他真实玩家邮箱");
			Assertions.assertTrue(inOtherPlayerFlag.get(), "其他真实玩家邮箱必须被识别为跨玩家上下文");
			Assertions.assertFalse(inSamePlayerFlag.get(), "同一玩家自身邮箱不得被识别为其他玩家邮箱");
		}
	}

	/**
	 * 验证混合多 {@code ownerId}（含全局 0）批次会按归属 ID 拆分路由至各自有序通道，
	 * 与前序单行写入严格 FIFO 且对 {@link DAO#flushSync(long)} 可见。
	 */
	@Test
	void mixedOwnerBatchRoutesByOwnerLaneAndStaysVisibleToFlushBarrier() throws Exception {
		List<String> ownerAOrder = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch firstStarted = new CountDownLatch(1);
		CountDownLatch releaseFirst = new CountDownLatch(1);

		DAO.execute(60101L, () -> {
			firstStarted.countDown();
			Assertions.assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
			ownerAOrder.add("single-insert");
			return 1;
		});
		Assertions.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

		Mail mA1 = new Mail();
		mA1.setPlayerId(60101L);
		Mail mA2 = new Mail();
		mA2.setPlayerId(60101L);
		Mail mB1 = new Mail();
		mB1.setPlayerId(60102L);
		DbEntity global = new GlobalUnkeyedEntity();

		List<Long> dispatchedOwners = Collections.synchronizedList(new ArrayList<>());
		Future<Object> batchFuture = DAO.executeBatchByOwner(
				List.of(mA1, mB1, mA2, global),
				(ownerId, subList) -> DAO.execute(ownerId, () -> {
					dispatchedOwners.add(ownerId);
					if (ownerId == 60101L) {
						ownerAOrder.add("batch-" + subList.size());
					}
					return subList.size();
				}));

		releaseFirst.countDown();
		DAO.flushSync(60101L, 5, TimeUnit.SECONDS);
		Object totalRows = AsyncUtils.await(batchFuture, 5, TimeUnit.SECONDS);

		Assertions.assertEquals(4, totalRows);
		Assertions.assertEquals(List.of("single-insert", "batch-2"), ownerAOrder,
				"混合批次中属于同一玩家的实体必须按归属路由并排在同玩家前序写之后");
		Assertions.assertTrue(dispatchedOwners.containsAll(List.of(60101L, 60102L, 0L)));
	}

	/**
	 * 验证 {@link DAO#executeSyncAfterFlush(long, java.util.concurrent.Callable)} 必先排空对应归属通道再读，消除写后直读脏读。
	 */
	@Test
	void executeSyncAfterFlushWaitsForInFlightAsyncWrites() {
		AtomicInteger persistedState = new AtomicInteger(0);
		DAO.execute(60201L, () -> {
			Thread.sleep(30L);
			persistedState.set(42);
			return 42;
		});
		int observed = DAO.executeSyncAfterFlush(60201L, persistedState::get);
		Assertions.assertEquals(42, observed, "executeSyncAfterFlush 必须看到同归属通道所有在途异步写结果");
	}

	/**
	 * 验证在 {@code dao-lane-<ownerId>} 通道内部误调 {@code flushSync(sameOwnerId)} 或 {@code flushAll} 会立即快速失败，避免自死锁至超时。
	 */
	@Test
	void sameLaneFlushSyncAndFlushAllFailFastInsteadOfSelfDeadlock() {
		Future<Void> f1 = DAO.execute(60301L, () -> {
			Assertions.assertThrows(IllegalStateException.class, () -> DAO.flushSync(60301L, 2, TimeUnit.SECONDS));
			Assertions.assertThrows(IllegalStateException.class, () -> DAO.flushAll(2, TimeUnit.SECONDS));
			return null;
		});
		AsyncUtils.await(f1, 5, TimeUnit.SECONDS);
	}

	/**
	 * 验证 {@link cn.game.core.execute.OneToOneMailboxManager} 对 {@code entityId == 0} 的查询与移除直接返回 null/false，不误命中随机匿名池。
	 */
	@Test
	void oneToOneMailboxManagerRejectsEntityZeroGetAndRemove() {
		cn.game.core.execute.OneToOneMailboxManager manager = new cn.game.core.execute.OneToOneMailboxManager(64);
		manager.getOrCreateMailbox(0L);
		Assertions.assertNull(manager.getMailbox(0L));
		Assertions.assertFalse(manager.removeMailbox(0L));
	}

	/**
	 * 验证 {@link DAO#flushAllAsync()} 在单个归属通道任务失败时仍能等待其余健康通道全部排空，不中断停服刷盘。
	 */
	@Test
	void flushAllAsyncDrainsHealthyLanesEvenWhenAnotherLaneFails() {
		AtomicBoolean healthyDone = new AtomicBoolean(false);
		DAO.execute(60401L, () -> {
			throw new IllegalStateException("broken lane simulated error");
		});
		DAO.execute(60402L, () -> {
			Thread.sleep(30L);
			healthyDone.set(true);
			return "ok";
		});

		AsyncUtils.await(DAO.flushAllAsync(), 5, TimeUnit.SECONDS);
		Assertions.assertTrue(healthyDone.get(), "单个通道失败不得阻断 flushAllAsync 等待其余健康通道排空");
	}

	/**
	 * 验证同一 {@code dao-lane-<ownerId>} 通道内单条任务遗留线程中断标记后，通道在消费下一条排队任务前会清除中断标记，
	 * 杜绝后续同玩家写库任务在 {@code acquireDbPermit} 级联失败。
	 */
	@Test
	void interruptedJobDoesNotPoisonSubsequentQueuedJobsInSameOwnerLane() throws Exception {
		List<String> succeededJobs = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch firstEntered = new CountDownLatch(1);
		CountDownLatch allowFirstFinish = new CountDownLatch(1);

		Future<String> job0 = DAO.execute(60501L, () -> {
			firstEntered.countDown();
			Assertions.assertTrue(allowFirstFinish.await(5, TimeUnit.SECONDS));
			// 模拟任务内部或信号量等待期间遗留当前虚拟线程的中断标记
			Thread.currentThread().interrupt();
			throw new IllegalStateException("simulated interrupt failure");
		});
		Future<String> job1 = DAO.execute(60501L, () -> {
			Assertions.assertFalse(Thread.currentThread().isInterrupted(), "后续任务启动时不得携带前序残留中断标记");
			succeededJobs.add("job1");
			return "ok1";
		});
		Future<String> job2 = DAO.execute(60501L, () -> {
			Assertions.assertFalse(Thread.currentThread().isInterrupted(), "后续任务启动时不得携带前序残留中断标记");
			succeededJobs.add("job2");
			return "ok2";
		});

		Assertions.assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
		allowFirstFinish.countDown();
		DAO.flushSync(60501L, 5, TimeUnit.SECONDS);

		Assertions.assertTrue(job0.failed());
		Assertions.assertTrue(job1.succeeded());
		Assertions.assertTrue(job2.succeeded());
		Assertions.assertEquals(List.of("job1", "job2"), succeededJobs);
	}

	/**
	 * 验证在任意 DAO 有序写通道内部同步等待另一通道排空会被立即拒绝（防止持有 DbPermit 时跨通道 AB-BA 死锁），
	 * 且空实体或沙盒静音写入在调用 {@code beforeSave()} 之前即安全短路。
	 */
	@Test
	void crossLaneFlushSyncIsRejectedAndSandboxMutedWriteSkipsBeforeSave() throws Exception {
		Future<String> nested = DAO.execute(70101L, () -> {
			DAO.flushSync(70102L, 1, TimeUnit.SECONDS);
			return "unreachable";
		});
		Throwable failure = Assertions.assertThrows(Throwable.class, () -> AsyncUtils.await(nested, 5, TimeUnit.SECONDS));
		Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
		Assertions.assertTrue(cause instanceof IllegalStateException
				|| failure instanceof IllegalStateException, "跨通道嵌套 flushSync 必须快速失败");

		Assertions.assertTrue(DAO.insert(null).succeeded());
		Assertions.assertTrue(DAO.insertOrUpdate(null).succeeded());
		Assertions.assertTrue(DAO.update(null).succeeded());
		Assertions.assertTrue(DAO.delete(null).succeeded());

		AtomicInteger beforeSaveCalls = new AtomicInteger();
		DbEntity countingEntity = new DbEntity() {
			@Override
			public void beforeSave() {
				beforeSaveCalls.incrementAndGet();
			}

			@Override
			public Class<?> getMapperClass() {
				return Object.class;
			}

			@Override
			public Object primaryKey() {
				return 1L;
			}

			@Override
			public long ownerId() {
				return 70199L;
			}
		};

		boolean prevMuted = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
		try {
			cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.setSandboxThreadMuted(true);
			Assertions.assertTrue(DAO.insert(countingEntity).succeeded());
			Assertions.assertTrue(DAO.insertOrUpdate(countingEntity).succeeded());
			Assertions.assertTrue(DAO.update(countingEntity).succeeded());
			Assertions.assertTrue(DAO.insertBatch(Object.class, List.of(countingEntity)).succeeded());
			Assertions.assertEquals(0, beforeSaveCalls.get(), "沙盒静音时不得执行 DbEntity.beforeSave()");
		} finally {
			cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
		}
	}

	private static final class ReflectedPlayerEntity implements DbEntity {
		private final Long playerId;

		private ReflectedPlayerEntity(Long playerId) {
			this.playerId = playerId;
		}

		public Long getPlayerId() {
			return playerId;
		}

		@Override
		public Class<?> getMapperClass() {
			return Object.class;
		}

		@Override
		public Object primaryKey() {
			return 1L;
		}
	}

	private static final class GlobalUnkeyedEntity implements DbEntity {
		@Override
		public Class<?> getMapperClass() {
			return Object.class;
		}

		@Override
		public Object primaryKey() {
			return 1L;
		}
	}
}
