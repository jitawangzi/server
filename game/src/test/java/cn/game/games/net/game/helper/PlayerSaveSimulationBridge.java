package cn.game.games.net.game.helper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.dst.DeterministicScheduler;
import cn.game.games.core.dst.DeterministicSimClock;
import cn.game.games.core.dst.PowerLossCutPoint;
import cn.game.games.core.dst.SimulatedDB;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * {@link PlayerSaveCoordinator} 同包确定性仿真桥接器（零反射、物理按节点隔离协调器实例）。
 * <ul>
 *   <li>通过同包 {@link PlayerSaveCoordinator#installSimulationOverrideProvider(Supplier)} 按当前逻辑节点
 *       分流独立的 {@link PlayerSaveCoordinator} 实例，还原生产多 JVM 物理隔离语义；</li>
 *   <li>即使玩家在旧节点存在在途保存的同时迁往新节点并提交保存，旧节点断电冷启也只销毁旧节点的协调器、
 *       在途与排队任务，绝不误伤存活节点同一玩家或其余玩家的任何保存与 {@code Lane}；</li>
 *   <li>注入确定性虚拟计时器、无后台平台线程逃逸的 {@code capacityObserver} 及 {@code scheduler::enqueueImmediate} 通知器。</li>
 * </ul>
 */
public final class PlayerSaveSimulationBridge {

	private static final Logger log = LoggerFactory.getLogger(PlayerSaveSimulationBridge.class);

	/** 单笔在途主表保存句柄（用于单节点断电冷启时精准取消排期并排空等待者） */
	private static final class PendingSaveTask {
		private final long playerId;
		private final long actorId;
		private final Runnable cancelHandle;
		private final Promise<PlayerSaveCoordinator.WriteResult> promise;

		private PendingSaveTask(
				long playerId,
				long actorId,
				Runnable cancelHandle,
				Promise<PlayerSaveCoordinator.WriteResult> promise) {
			this.playerId = playerId;
			this.actorId = actorId;
			this.cancelHandle = cancelHandle;
			this.promise = promise;
		}
	}

	private final DeterministicScheduler scheduler;
	private final DeterministicSimClock clock;
	private final SimulatedDB db;
	private final Supplier<String> currentNodeIdSupplier;
	private final BiConsumer<String, Runnable> nodeContextRunner;

	/** 按逻辑节点隔离的仿真协调器实例（精确还原多 JVM 物理隔离） */
	private final ConcurrentHashMap<String, PlayerSaveCoordinator> coordinatorsByNode = new ConcurrentHashMap<>();
	/** 注册至 PlayerSaveCoordinator 的提供者引用（用于精准 CAS 卸载） */
	private final Supplier<PlayerSaveCoordinator> overrideProvider = this::coordinatorForCurrentNode;
	/** 是否已安装至 PlayerSaveCoordinator.SIMULATION_OVERRIDE */
	private boolean installed;
	/** 虚拟落盘延迟毫秒数（用于拉长异步写窗口覆盖在途断电场景） */
	private long writeDelayMs;
	/** 按节点递增的启动代次（线程安全，防止多节点并发/异步回调下读写竞态） */
	private final Map<String, Integer> nodeEpochs = new ConcurrentHashMap<>();
	/** 按节点追踪尚未落盘完成的在途主表保存任务句柄（线程安全） */
	private final Map<String, java.util.concurrent.CopyOnWriteArrayList<PendingSaveTask>> pendingByNode = new ConcurrentHashMap<>();
	/** 按节点追踪该节点协调器注册的全部确定性定时/通知取消句柄，断电冷启时一并取消防幽灵时钟与跨代次执行 */
	private final Map<String, java.util.concurrent.CopyOnWriteArrayList<Runnable>> nodeScheduledHandles = new ConcurrentHashMap<>();
	/** 下一次同步写入口注入的一次性异常（用于测试同步架构不变量透传） */
	private final AtomicReference<Throwable> nextSyncThrow = new AtomicReference<>();
	/** 下一次异步写结果注入的一次性失败原因（用于测试异步架构不变量透传） */
	private final AtomicReference<Throwable> nextAsyncFailure = new AtomicReference<>();

	/**
	 * 构造 {@link PlayerSaveCoordinator} 同包确定性仿真桥接器。
	 *
	 * @param scheduler 确定性事件调度器
	 * @param clock 确定性虚拟时钟
	 * @param db 仿真内存数据库
	 * @param currentNodeIdSupplier 当前执行节点 ID 提供者
	 */
	public PlayerSaveSimulationBridge(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			SimulatedDB db,
			Supplier<String> currentNodeIdSupplier) {
		this(scheduler, clock, db, currentNodeIdSupplier, (nodeId, action) -> action.run());
	}

	public PlayerSaveSimulationBridge(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			SimulatedDB db,
			Supplier<String> currentNodeIdSupplier,
			BiConsumer<String, Runnable> nodeContextRunner) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.db = Objects.requireNonNull(db, "db must not be null");
		this.currentNodeIdSupplier = Objects.requireNonNull(currentNodeIdSupplier, "currentNodeIdSupplier must not be null");
		this.nodeContextRunner = nodeContextRunner == null ? (nodeId, action) -> action.run() : nodeContextRunner;
	}

	private void runInNodeAndActorContext(String nodeId, long actorId, Runnable action) {
		nodeContextRunner.accept(nodeId, () -> DeterministicScheduler.runAsActor(actorId, action));
	}

	private void trackNodeScheduledHandle(String nodeId, Runnable cancelHandle) {
		nodeScheduledHandles.computeIfAbsent(nodeId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(cancelHandle);
	}

	private void untrackNodeScheduledHandle(String nodeId, Runnable cancelHandle) {
		java.util.concurrent.CopyOnWriteArrayList<Runnable> current = nodeScheduledHandles.get(nodeId);
		if (current != null) {
			current.remove(cancelHandle);
			if (current.isEmpty()) {
				nodeScheduledHandles.remove(nodeId, current);
			}
		}
	}

	private PlayerSaveCoordinator coordinatorForCurrentNode() {
		String nodeId = normalizeNode(currentNodeIdSupplier.get());
		return coordinatorsByNode.computeIfAbsent(nodeId, this::createCoordinatorForNode);
	}

	private PlayerSaveCoordinator createCoordinatorForNode(String boundNodeId) {
		final int boundEpoch = nodeEpochs.getOrDefault(boundNodeId, 1);
		return new PlayerSaveCoordinator(
				16,
				30_000L,
				(data, insert) -> writeToSimulatedDb(boundNodeId, boundEpoch, data, insert),
				(action, delayMillis) -> {
					long capturedActorId = DeterministicScheduler.currentActorId();
					Runnable[] cancelRef = new Runnable[1];
					Runnable trackedCancel = () -> {
						if (cancelRef[0] != null) {
							cancelRef[0].run();
						}
					};
					cancelRef[0] = scheduler.scheduleAfter(delayMillis, "save.timeout:" + boundNodeId, () -> {
						untrackNodeScheduledHandle(boundNodeId, trackedCancel);
						if (nodeEpochs.getOrDefault(boundNodeId, 1) != boundEpoch) {
							return;
						}
						runInNodeAndActorContext(boundNodeId, capturedActorId, action);
					});
					trackNodeScheduledHandle(boundNodeId, trackedCancel);
					return () -> {
						untrackNodeScheduledHandle(boundNodeId, trackedCancel);
						trackedCancel.run();
					};
				},
				clock::nowMillis,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
					// 仿真态不发布至 PaymentCapacityMonitor 后台守护平台线程
				},
				action -> {
					long capturedActorId = DeterministicScheduler.currentActorId();
					// 按入队当下代次绑定：冷启前排队的旧代次 save.notify 会在 prepareColdBoot 时被取消并受代次拦截，
					// 而 drainPreparedColdBoot 阶段以 NOT_WRITTEN 排空在途保存时发出的失败通知仍可正常送达调用方 Future
					int notifyEpoch = nodeEpochs.getOrDefault(boundNodeId, 1);
					Runnable[] cancelRef = new Runnable[1];
					Runnable trackedCancel = () -> {
						if (cancelRef[0] != null) {
							cancelRef[0].run();
						}
					};
					cancelRef[0] = scheduler.scheduleAfter(0L, "save.notify:" + boundNodeId, () -> {
						untrackNodeScheduledHandle(boundNodeId, trackedCancel);
						if (nodeEpochs.getOrDefault(boundNodeId, 1) != notifyEpoch) {
							return;
						}
						runInNodeAndActorContext(boundNodeId, capturedActorId, action);
					});
					trackNodeScheduledHandle(boundNodeId, trackedCancel);
				});
	}

	/**
	 * 模拟指定节点断电冷启动（纯状态销毁阶段，不触发同步失败回调）：
	 * 递增目标节点代次、立即移除旧节点专属 {@link PlayerSaveCoordinator} 实例、取消该节点全部残留定时/通知句柄，并取出待排空的在途主表保存句柄。
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 * @return 待在回调阶段统一以 {@code NOT_WRITTEN} 排空的在途保存任务列表
	 */
	public List<PendingSaveTask> prepareColdBoot(String nodeId) {
		String normalizedNode = normalizeNode(nodeId);
		int nextEpoch = nodeEpochs.getOrDefault(normalizedNode, 1) + 1;
		nodeEpochs.put(normalizedNode, nextEpoch);
		// 立即移除崩溃节点旧协调器，冷启后首次访问将重建全新零残留协调器
		coordinatorsByNode.remove(normalizedNode);
		// 立即取消旧协调器尚未触发的 save.timeout / save.notify 排期（仅置位 cancelled，不触发业务回调），杜绝冷启后幽灵时钟跳转与过时代次回调
		List<Runnable> scheduledCancels = nodeScheduledHandles.remove(normalizedNode);
		if (scheduledCancels != null) {
			for (Runnable cancel : scheduledCancels) {
				try {
					cancel.run();
				} catch (Throwable ignored) {
					// 取消排期句柄仅置位 cancelled 标志
				}
			}
		}
		List<PendingSaveTask> cancelled = pendingByNode.remove(normalizedNode);
		return cancelled == null ? List.of() : cancelled;
	}

	/**
	 * 派发由 {@link #prepareColdBoot(String)} 取出的崩溃节点在途主表保存失败通知（取消排期句柄并以 {@code NOT_WRITTEN} 完结）。
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 * @param cancelled 待排空的在途主表保存任务列表
	 */
	public void drainPreparedColdBoot(String nodeId, List<PendingSaveTask> cancelled) {
		if (cancelled == null || cancelled.isEmpty()) {
			return;
		}
		String normalizedNode = normalizeNode(nodeId);
		ArchitectureInvariantError highestInvariant = null;
		for (PendingSaveTask task : cancelled) {
			if (task.cancelHandle != null) {
				try {
					task.cancelHandle.run();
				} catch (Throwable t) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("取消崩溃节点主表保存调度句柄透传架构不变量违背 node={} playerId={} code={}",
								normalizedNode, task.playerId, invariant.getInvariantCode(), invariant);
						if (highestInvariant == null) {
							highestInvariant = invariant;
						} else if (highestInvariant != invariant) {
							highestInvariant.addSuppressed(invariant);
						}
					} else {
						log.warn("取消崩溃节点主表保存调度句柄异常 node={} playerId={}", normalizedNode, task.playerId, t);
					}
				}
			}
			try {
				runInNodeAndActorContext(normalizedNode, task.actorId, () ->
						task.promise.tryComplete(new PlayerSaveCoordinator.WriteResult(
								PlayerSaveCoordinator.Outcome.NOT_WRITTEN,
								new SimulatedDB.SimulatedPowerLossException(normalizedNode, PowerLossCutPoint.BEFORE_MAIN_SAVE))));
			} catch (Throwable t) {
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("排空崩溃节点在途主表保存通知透传架构不变量违背 node={} playerId={} code={}",
							normalizedNode, task.playerId, invariant.getInvariantCode(), invariant);
					if (highestInvariant == null) {
						highestInvariant = invariant;
					} else if (highestInvariant != invariant) {
						highestInvariant.addSuppressed(invariant);
					}
				} else {
					log.warn("排空崩溃节点在途主表保存通知异常 node={} playerId={}", normalizedNode, task.playerId, t);
				}
			}
		}
		if (highestInvariant != null) {
			throw highestInvariant;
		}
	}

	/**
	 * 模拟指定节点断电冷启动（一步执行状态销毁与在途回调排空）：
	 * <ul>
	 *   <li>递增目标节点代次并立即移除旧节点专属的 {@link PlayerSaveCoordinator} 实例（冷启后按需创建全新干净实例）；</li>
	 *   <li>取消旧节点全部在途排期句柄并以 {@code NOT_WRITTEN} 排空在途与级联排队任务（由于每个协调器绑定其出生代次，旧节点任何排队任务均瞬间被拒）；</li>
	 *   <li>集群其余存活节点的 {@link PlayerSaveCoordinator} 实例及其在途/排队保存（即使涉及同一迁移玩家）100% 物理隔离不受影响。</li>
	 * </ul>
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 */
	public void resetNodeOnColdBoot(String nodeId) {
		List<PendingSaveTask> cancelled = prepareColdBoot(nodeId);
		drainPreparedColdBoot(nodeId, cancelled);
	}

	/**
	 * 将本桥接器管理的按节点分流仿真提供者安装至 {@link PlayerSaveCoordinator#shared()}。
	 */
	public void install() {
		PlayerSaveCoordinator.installSimulationOverrideProvider(overrideProvider);
		installed = true;
	}

	/**
	 * 精准卸载本桥接器安装的仿真保存协调器覆写提供者。
	 */
	public void uninstall() {
		if (installed) {
			PlayerSaveCoordinator.uninstallSimulationOverrideProvider(overrideProvider);
			installed = false;
		}
	}

	/**
	 * 返回当前执行节点对应的仿真保存协调器实例。
	 *
	 * @return 当前节点仿真保存协调器实例
	 */
	public PlayerSaveCoordinator coordinator() {
		return coordinatorForCurrentNode();
	}

	/**
	 * 返回指定逻辑节点对应的仿真保存协调器实例。
	 *
	 * @param nodeId 逻辑节点 ID
	 * @return 指定节点仿真保存协调器实例
	 */
	public PlayerSaveCoordinator coordinatorForNode(String nodeId) {
		return coordinatorsByNode.computeIfAbsent(normalizeNode(nodeId), this::createCoordinatorForNode);
	}

	/**
	 * 设置虚拟落盘延迟（毫秒）。
	 *
	 * @param delayMs 延迟毫秒数（必须 {@code >= 0}）
	 */
	public void setWriteDelayMs(long delayMs) {
		this.writeDelayMs = Math.max(0L, delayMs);
	}

	/**
	 * 武装下一次 {@code Writer#write} 调用在同步入口抛出指定异常（一次性）。
	 *
	 * @param throwable 待抛出异常
	 */
	public void armNextSyncThrow(Throwable throwable) {
		nextSyncThrow.set(throwable);
	}

	/**
	 * 武装下一次 {@code Writer#write} 调用在异步完成阶段返回失败 Future（一次性）。
	 *
	 * @param throwable 待注入失败原因
	 */
	public void armNextAsyncFailure(Throwable throwable) {
		nextAsyncFailure.set(throwable);
	}

	private Future<PlayerSaveCoordinator.WriteResult> writeToSimulatedDb(
			String boundNodeId,
			int boundEpoch,
			PlayerData data,
			boolean insert) {
		long playerId = data.getPlayerId();
		// 旧节点实例在断电代次推进后若经级联拉起任何排队保存，一律按 NOT_WRITTEN 立即阻断，绝不复活写盘
		if (nodeEpochs.getOrDefault(boundNodeId, 1) != boundEpoch) {
			return Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
					PlayerSaveCoordinator.Outcome.NOT_WRITTEN,
					new SimulatedDB.SimulatedPowerLossException(boundNodeId, PowerLossCutPoint.BEFORE_MAIN_SAVE)));
		}

		Throwable syncErr = nextSyncThrow.getAndSet(null);
		if (syncErr != null) {
			if (syncErr instanceof Error err) {
				throw err;
			}
			if (syncErr instanceof RuntimeException re) {
				throw re;
			}
			throw new RuntimeException(syncErr);
		}

		long capturedActorId = DeterministicScheduler.currentActorId();
		Throwable asyncErr = nextAsyncFailure.getAndSet(null);
		if (asyncErr != null) {
			Promise<PlayerSaveCoordinator.WriteResult> failedPromise = Promise.promise();
			Runnable cancel = scheduler.scheduleAfter(writeDelayMs, "save.asyncFail:" + playerId, () -> {
				if (nodeEpochs.getOrDefault(boundNodeId, 1) != boundEpoch) {
					return;
				}
				runInNodeAndActorContext(boundNodeId, capturedActorId, () -> failedPromise.tryFail(asyncErr));
			});
			trackPending(boundNodeId, playerId, capturedActorId, cancel, failedPromise);
			return failedPromise.future();
		}

		// 在同步入口先压缩封存快照字节并分配唯一 stageToken，避免延迟落盘窗口内可变引用篡改或同字节 ABA 覆盖；随后检查 BEFORE_MAIN_SAVE 切点
		SimulatedDB.StagedMainSnapshot staged = db.stageMainSnapshotWithToken(boundNodeId, data);
		db.checkCutPoint(boundNodeId, PowerLossCutPoint.BEFORE_MAIN_SAVE);

		Promise<PlayerSaveCoordinator.WriteResult> promise = Promise.promise();
		Runnable cancel = scheduler.scheduleAfter(writeDelayMs, "save.commit:" + playerId, () -> {
			if (nodeEpochs.getOrDefault(boundNodeId, 1) != boundEpoch) {
				// 节点已在落盘窗口内断电重启，严禁将已销毁节点的未提交快照复活提交
				return;
			}
			try {
				db.commitStagedMainBytes(boundNodeId, playerId, staged.stageToken(), staged.bytes());
				runInNodeAndActorContext(boundNodeId, capturedActorId, () ->
						promise.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.COMMITTED, null)));
			} catch (Throwable t) {
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("仿真主表提交透传架构不变量违背 playerId={} code={}", playerId, invariant.getInvariantCode(), invariant);
					runInNodeAndActorContext(boundNodeId, capturedActorId, () -> promise.tryFail(invariant));
					throw invariant;
				}
				log.warn("仿真主表提交失败 playerId={}", playerId, t);
				runInNodeAndActorContext(boundNodeId, capturedActorId, () ->
						promise.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.UNKNOWN, t)));
			}
		});
		trackPending(boundNodeId, playerId, capturedActorId, cancel, promise);
		return promise.future();
	}

	private void trackPending(
			String nodeId,
			long playerId,
			long actorId,
			Runnable cancelHandle,
			Promise<PlayerSaveCoordinator.WriteResult> promise) {
		PendingSaveTask task = new PendingSaveTask(playerId, actorId, cancelHandle, promise);
		pendingByNode.computeIfAbsent(nodeId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(task);
		promise.future().onComplete(ar -> {
			java.util.concurrent.CopyOnWriteArrayList<PendingSaveTask> current = pendingByNode.get(nodeId);
			if (current != null) {
				current.remove(task);
				if (current.isEmpty()) {
					pendingByNode.remove(nodeId, current);
				}
			}
		});
	}

	private static String normalizeNode(String nodeId) {
		return (nodeId == null || nodeId.isBlank()) ? "DEFAULT" : nodeId;
	}
}
