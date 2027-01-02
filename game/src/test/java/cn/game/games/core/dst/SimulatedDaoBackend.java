package cn.game.games.core.dst;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.net.game.db.DbTask;
import cn.game.games.util.DAO;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 确定性独立表 {@link DAO} 仿真后端（零 MySQL/Spring 容器、零逃逸虚拟线程）。
 * 实现 {@link DaoSimulationHook}，按 {@code (nodeId, ownerId)} 隔离维护严格 FIFO 虚拟写通道，
 * 由 {@link DeterministicScheduler} 确定性驱动；支持按单节点精准取消在途调度与失败化挂起栅栏，
 * 根除节点断电后旧写事件复活以及多节点误清他节点队列缺陷。
 */
public final class SimulatedDaoBackend implements DaoSimulationHook {

	private static final Logger log = LoggerFactory.getLogger(SimulatedDaoBackend.class);

	/** 单条已入队任务与关联回调句柄 */
	private static final class PendingLaneEntry {
		/** 待执行的任务体 */
		private final Runnable action;
		/** 任务结果对应的 Promise（断电取消时用于失败通知避免永久挂死） */
		private final Promise<?> promise;
		/** 发起任务时的逻辑 Actor ID（用于崩溃失败回调恢复上下文） */
		private final long actorId;

		private PendingLaneEntry(Runnable action, Promise<?> promise, long actorId) {
			this.action = action;
			this.promise = promise;
			this.actorId = actorId;
		}
	}

	/** 单实体归属有序虚拟写队列 */
	private static final class VirtualOwnerLane {
		/** 严格 FIFO 待执行条目队列 */
		private final Deque<PendingLaneEntry> queue = new ArrayDeque<>();
		/** 当前通道是否已有排期中的下一步执行事件 */
		private boolean scheduled = false;
		/** 当前排期事件的取消句柄（断电时精准撤回） */
		private Runnable cancelHandle;
	}

	/** 无归属（ownerId <= 0）挂起任务跟踪记录 */
	private static final class PendingUnkeyedTask {
		/** 任务异步凭证 */
		private final Future<?> future;
		/** 任务对应的 Promise */
		private final Promise<?> promise;
		/** 调度器取消句柄 */
		private final Runnable cancelHandle;
		/** 发起任务时的逻辑 Actor ID */
		private final long actorId;

		private PendingUnkeyedTask(Future<?> future, Promise<?> promise, Runnable cancelHandle, long actorId) {
			this.future = future;
			this.promise = promise;
			this.cancelHandle = cancelHandle;
			this.actorId = actorId;
		}
	}

	/** 关联确定性调度器 */
	private final DeterministicScheduler scheduler;
	/** 关联仿真数据库 */
	private final SimulatedDB db;
	/** DAO 专属确定性随机流 */
	private final DeterministicRandomStream random;
	/** 轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 按节点 ID 与归属实体 ID 双层隔离的虚拟 FIFO 通道 */
	private final Map<String, Map<Long, VirtualOwnerLane>> lanesByNode = new LinkedHashMap<>();
	/** 按节点 ID 隔离的无归属在途异步任务列表 */
	private final Map<String, List<PendingUnkeyedTask>> unkeyedByNode = new LinkedHashMap<>();
	/** 按节点 ID 递增的崩溃代次令牌（防止旧排期回调复活） */
	private final Map<String, Integer> nodeEpochs = new LinkedHashMap<>();
	/** 当前节点 ID 解析器（用于归属通道与检查断电切点） */
	private final Supplier<String> currentNodeIdSupplier;
	/** 异步回调节点身份恢复执行器（恢复 CURRENT_NODE 上下文） */
	private final BiConsumer<String, Runnable> nodeContextRunner;

	/**
	 * 构造确定性独立表仿真后端。
	 *
	 * @param scheduler 确定性调度器
	 * @param db 仿真数据库
	 * @param random 确定性随机流
	 * @param trace 轨迹记录器
	 * @param currentNodeIdSupplier 当前节点 ID 提供者
	 */
	public SimulatedDaoBackend(
			DeterministicScheduler scheduler,
			SimulatedDB db,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			Supplier<String> currentNodeIdSupplier) {
		this(scheduler, db, random, trace, currentNodeIdSupplier, (nodeId, action) -> action.run());
	}

	/**
	 * 构造支持异步回调节点上下文传播的确定性独立表仿真后端。
	 *
	 * @param scheduler 确定性调度器
	 * @param db 仿真数据库
	 * @param random 确定性随机流
	 * @param trace 轨迹记录器
	 * @param currentNodeIdSupplier 当前节点 ID 提供者
	 * @param nodeContextRunner 异步回调节点身份恢复执行器
	 */
	public SimulatedDaoBackend(
			DeterministicScheduler scheduler,
			SimulatedDB db,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			Supplier<String> currentNodeIdSupplier,
			BiConsumer<String, Runnable> nodeContextRunner) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.db = Objects.requireNonNull(db, "db must not be null");
		this.random = Objects.requireNonNull(random, "random must not be null");
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
		this.currentNodeIdSupplier = currentNodeIdSupplier == null ? () -> "DEFAULT" : currentNodeIdSupplier;
		this.nodeContextRunner = nodeContextRunner == null ? (nodeId, action) -> action.run() : nodeContextRunner;
	}

	private void runInNodeAndActorContext(String nodeId, long actorId, Runnable action) {
		nodeContextRunner.accept(nodeId, () -> DeterministicScheduler.runAsActor(actorId, action));
	}

	/**
	 * 仅精准取消并丢弃指定崩溃节点尚未执行的全部独立表在途写队列与调度句柄，不影响其他存活节点。
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 */
	/** 两阶段节点崩溃独立表清理句柄：阶段一仅推进代次并取消在途句柄，阶段二统一派发失败通知 */
	public static final class PreparedDaoNodeCrash {
		private final String normalizedNode;
		private final int nextEpoch;
		private final int cancelledLanes;
		private final List<PendingLaneEntry> cancelledEntries;
		private final List<PendingUnkeyedTask> cancelledUnkeyed;

		private PreparedDaoNodeCrash(
				String normalizedNode,
				int nextEpoch,
				int cancelledLanes,
				List<PendingLaneEntry> cancelledEntries,
				List<PendingUnkeyedTask> cancelledUnkeyed) {
			this.normalizedNode = normalizedNode;
			this.nextEpoch = nextEpoch;
			this.cancelledLanes = cancelledLanes;
			this.cancelledEntries = cancelledEntries;
			this.cancelledUnkeyed = cancelledUnkeyed;
		}
	}

	public void discardPendingForNode(String nodeId) {
		drainPreparedNodeCrash(prepareNodeCrash(nodeId));
	}

	/**
	 * 节点崩溃独立表清理阶段一（纯状态销毁，不触发任何同步用户 Promise 回调）。
	 */
	public PreparedDaoNodeCrash prepareNodeCrash(String nodeId) {
		String normalizedNode = normalizeNode(nodeId);
		int nextEpoch = nodeEpochs.getOrDefault(normalizedNode, 1) + 1;
		nodeEpochs.put(normalizedNode, nextEpoch);

		int cancelledLanes = 0;
		List<PendingLaneEntry> cancelledEntries = new ArrayList<>();
		Map<Long, VirtualOwnerLane> nodeLanes = lanesByNode.remove(normalizedNode);
		if (nodeLanes != null) {
			for (VirtualOwnerLane lane : nodeLanes.values()) {
				cancelledLanes++;
				if (lane.cancelHandle != null) {
					lane.cancelHandle.run();
					lane.cancelHandle = null;
				}
				lane.scheduled = false;
				while (!lane.queue.isEmpty()) {
					cancelledEntries.add(lane.queue.pollFirst());
				}
			}
		}

		List<PendingUnkeyedTask> cancelledUnkeyed = new ArrayList<>();
		List<PendingUnkeyedTask> unkeyed = unkeyedByNode.remove(normalizedNode);
		if (unkeyed != null) {
			for (PendingUnkeyedTask task : unkeyed) {
				if (task.cancelHandle != null) {
					task.cancelHandle.run();
				}
				cancelledUnkeyed.add(task);
			}
		}
		return new PreparedDaoNodeCrash(normalizedNode, nextEpoch, cancelledLanes, cancelledEntries, cancelledUnkeyed);
	}

	/**
	 * 节点崩溃独立表清理阶段二（失败回调派发，透传 {@link ArchitectureInvariantError}）。
	 */
	public void drainPreparedNodeCrash(PreparedDaoNodeCrash prepared) {
		if (prepared == null) {
			return;
		}
		VirtualMachineError fatalVme = null;
		ArchitectureInvariantError highestInvariant = null;
		for (PendingLaneEntry entry : prepared.cancelledEntries) {
			if (entry.promise != null) {
				try {
					runInNodeAndActorContext(prepared.normalizedNode, entry.actorId, () ->
							entry.promise.tryFail(new SimulatedDB.SimulatedPowerLossException(
									prepared.normalizedNode, PowerLossCutPoint.BEFORE_STANDALONE_DAO)));
				} catch (Throwable t) {
					if (t instanceof VirtualMachineError vme) {
						if (fatalVme == null) {
							fatalVme = vme;
						} else if (fatalVme != vme) {
							fatalVme.addSuppressed(vme);
						}
					} else {
						ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(t);
						if (inv != null) {
							if (highestInvariant == null) {
								highestInvariant = inv;
							} else if (highestInvariant != inv) {
								highestInvariant.addSuppressed(inv);
							}
						} else {
							log.warn("崩溃取消独立表通道 Promise 回调异常 node={}", prepared.normalizedNode, t);
						}
					}
				}
			}
		}
		for (PendingUnkeyedTask task : prepared.cancelledUnkeyed) {
			if (task.promise != null) {
				try {
					runInNodeAndActorContext(prepared.normalizedNode, task.actorId, () ->
							task.promise.tryFail(new SimulatedDB.SimulatedPowerLossException(
									prepared.normalizedNode, PowerLossCutPoint.BEFORE_STANDALONE_DAO)));
				} catch (Throwable t) {
					if (t instanceof VirtualMachineError vme) {
						if (fatalVme == null) {
							fatalVme = vme;
						} else if (fatalVme != vme) {
							fatalVme.addSuppressed(vme);
						}
					} else {
						ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(t);
						if (inv != null) {
							if (highestInvariant == null) {
								highestInvariant = inv;
							} else if (highestInvariant != inv) {
								highestInvariant.addSuppressed(inv);
							}
						} else {
							log.warn("崩溃取消无归属独立表 Promise 回调异常 node={}", prepared.normalizedNode, t);
						}
					}
				}
			}
		}
		trace.record(prepared.normalizedNode, "DAO_DISCARD_PENDING",
				"epoch=" + prepared.nextEpoch + ",lanes=" + prepared.cancelledLanes
						+ ",entries=" + prepared.cancelledEntries.size()
						+ ",unkeyed=" + prepared.cancelledUnkeyed.size());
		if (fatalVme != null) {
			if (highestInvariant != null) {
				fatalVme.addSuppressed(highestInvariant);
			}
			throw fatalVme;
		}
		if (highestInvariant != null) {
			throw highestInvariant;
		}
	}

	@Override
	public <T> Future<T> executeAsync(long ownerId, Class<?> mapperClass, String method, Object... args) {
		String capturedNode = currentNodeId();
		long capturedActorId = DeterministicScheduler.currentActorId();
		Promise<T> promise = Promise.promise();
		enqueueTask(capturedNode, ownerId, capturedActorId, "dao." + (mapperClass == null ? "null" : mapperClass.getSimpleName()) + "." + method, promise, () ->
				runInNodeAndActorContext(capturedNode, capturedActorId, () -> {
					try {
						T result = invokeMapperInternal(capturedNode, ownerId, mapperClass, method, args);
						promise.tryComplete(result);
					} catch (Throwable t) {
						ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
						if (invariant != null) {
							log.error("DST DAO 异步执行透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
							promise.tryFail(invariant);
							throw invariant;
						}
						log.warn("DST DAO 异步执行失败 mapper={} method={}", mapperClass, method, t);
						promise.tryFail(t);
					}
				}));
		return promise.future();
	}

	@Override
	public <T> T invokeSync(Class<?> mapperClass, String method, Object... args) {
		return invokeMapperInternal(currentNodeId(), 0L, mapperClass, method, args);
	}

	@Override
	public <T> Future<T> executeCallableAsync(long ownerId, Callable<T> blockingCode) {
		String capturedNode = currentNodeId();
		long capturedActorId = DeterministicScheduler.currentActorId();
		Promise<T> promise = Promise.promise();
		enqueueTask(capturedNode, ownerId, capturedActorId, "dao.callable", promise, () ->
				runInNodeAndActorContext(capturedNode, capturedActorId, () -> {
					try {
						T result = blockingCode == null ? null : blockingCode.call();
						promise.tryComplete(result);
					} catch (Throwable t) {
						ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
						if (invariant != null) {
							log.error("DST DAO Callable 异步透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
							promise.tryFail(invariant);
							throw invariant;
						}
						log.warn("DST DAO Callable 异步失败", t);
						promise.tryFail(t);
					}
				}));
		return promise.future();
	}

	@Override
	public <T> T executeCallableSync(Callable<T> blockingCode) {
		if (blockingCode == null) {
			return null;
		}
		try {
			return blockingCode.call();
		} catch (Throwable t) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
			if (invariant != null) {
				log.error("DST DAO Callable 同步透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST DAO Callable 同步失败", t);
			if (t instanceof RuntimeException re) {
				throw re;
			}
			throw new RuntimeException("DST DAO executeCallableSync failed", t);
		}
	}

	@Override
	public Future<List<Object>> executeDbTaskListAsync(List<DbTask> tasks) {
		String capturedNode = currentNodeId();
		long capturedActorId = DeterministicScheduler.currentActorId();
		Promise<List<Object>> promise = Promise.promise();
		enqueueTask(capturedNode, 0L, capturedActorId, "dao.taskList", promise, () -> runInNodeAndActorContext(capturedNode, capturedActorId, () -> {
			try {
				promise.tryComplete(executeDbTaskListSyncForNode(capturedNode, tasks));
			} catch (Throwable t) {
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("DST DAO executeDbTaskListAsync 透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
					promise.tryFail(invariant);
					throw invariant;
				}
				log.warn("DST DAO executeDbTaskListAsync 失败", t);
				promise.tryFail(t);
			}
		}));
		return promise.future();
	}

	@Override
	public List<Object> executeDbTaskListSync(List<DbTask> tasks) {
		return executeDbTaskListSyncForNode(currentNodeId(), tasks);
	}

	private List<Object> executeDbTaskListSyncForNode(String nodeId, List<DbTask> tasks) {
		List<Object> results = new ArrayList<>();
		if (tasks == null || tasks.isEmpty()) {
			return results;
		}
		for (DbTask task : tasks) {
			if (task == null) {
				continue;
			}
			Object[] args = new Object[] { task.getArg() };
			results.add(invokeMapperInternal(nodeId, 0L, task.getMapper(), task.getMethod(), args));
		}
		return results;
	}

	@Override
	public Future<Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list) {
		return executeBatchInternal(mapper, "insertBatch", list);
	}

	@Override
	public Future<Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list) {
		return executeBatchInternal(mapper, "deleteBatch", list);
	}

	private Future<Object> executeBatchInternal(Class<?> mapper, String methodName, List<? extends DbEntity> list) {
		if (list == null || list.isEmpty()) {
			return Future.succeededFuture(null);
		}
		Map<Long, List<DbEntity>> grouped = new LinkedHashMap<>();
		for (DbEntity entity : list) {
			if (entity == null) {
				continue;
			}
			long ownerId = DAO.resolveOwnerId(entity);
			grouped.computeIfAbsent(ownerId, k -> new ArrayList<>()).add(entity);
		}
		if (grouped.isEmpty()) {
			return Future.succeededFuture(null);
		}
		if (grouped.size() == 1) {
			Map.Entry<Long, List<DbEntity>> only = grouped.entrySet().iterator().next();
			return executeAsync(only.getKey(), mapper, methodName, only.getValue());
		}
		List<Future<Object>> futures = new ArrayList<>(grouped.size());
		for (Map.Entry<Long, List<DbEntity>> entry : grouped.entrySet()) {
			futures.add(executeAsync(entry.getKey(), mapper, methodName, entry.getValue()));
		}
		return Future.all(futures).map(composite -> {
			int totalRows = 0;
			boolean allNumeric = true;
			for (int i = 0; i < composite.size(); i++) {
				Object val = composite.resultAt(i);
				if (val instanceof Number num) {
					totalRows += num.intValue();
				} else {
					allNumeric = false;
				}
			}
			return allNumeric ? totalRows : null;
		});
	}

	@Override
	public Future<Void> flushAsync(long ownerId) {
		if (ownerId <= 0L) {
			return Future.succeededFuture();
		}
		String nodeId = currentNodeId();
		Map<Long, VirtualOwnerLane> nodeLanes = lanesByNode.get(nodeId);
		VirtualOwnerLane lane = nodeLanes == null ? null : nodeLanes.get(ownerId);
		if (lane == null || (lane.queue.isEmpty() && !lane.scheduled)) {
			return Future.succeededFuture();
		}
		long capturedActorId = DeterministicScheduler.currentActorId();
		Promise<Void> barrier = Promise.promise();
		enqueueTask(nodeId, ownerId, capturedActorId, "dao.flushBarrier:" + ownerId, barrier,
				() -> runInNodeAndActorContext(nodeId, capturedActorId, barrier::tryComplete));
		return barrier.future();
	}

	@Override
	public void flushSync(long ownerId, long timeout, TimeUnit unit) {
		if (ownerId <= 0L) {
			return;
		}
		awaitBarrier(flushAsync(ownerId), timeout, unit, "DAO.flushSync(" + ownerId + ")");
	}

	@Override
	public Future<Void> flushAllAsync() {
		String nodeId = currentNodeId();
		List<Future<Void>> barriers = new ArrayList<>();
		Map<Long, VirtualOwnerLane> nodeLanes = lanesByNode.get(nodeId);
		if (nodeLanes != null) {
			for (Long ownerId : new ArrayList<>(nodeLanes.keySet())) {
				barriers.add(flushAsync(ownerId));
			}
		}
		List<PendingUnkeyedTask> unkeyed = unkeyedByNode.get(nodeId);
		if (unkeyed != null) {
			for (PendingUnkeyedTask task : new ArrayList<>(unkeyed)) {
				if (!task.future.isComplete()) {
					barriers.add(task.future.<Void>mapEmpty().recover(err -> Future.succeededFuture()));
				}
			}
		}
		if (barriers.isEmpty()) {
			return Future.succeededFuture();
		}
		return Future.all(barriers).mapEmpty();
	}

	@Override
	public void flushAll(long timeout, TimeUnit unit) {
		awaitBarrier(flushAllAsync(), timeout, unit, "DAO.flushAll");
	}

	private void awaitBarrier(Future<Void> future, long timeout, TimeUnit unit, String label) {
		try {
			scheduler.awaitWithException(future, timeout, unit);
		} catch (TimeoutException e) {
			log.warn("DST {} 虚拟超时", label, e);
			throw new RuntimeException(label + " timed out in DST virtual clock", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.warn("DST {} 被中断", label, e);
			throw new RuntimeException(label + " interrupted", e);
		} catch (ExecutionException e) {
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DST {} 透传架构不变量违背 code={}", label, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST {} 失败", label, e);
			throw new RuntimeException(label + " failed", e.getCause());
		}
	}

	private void enqueueTask(String nodeId, long ownerId, long actorId, String label, Promise<?> promise, Runnable action) {
		String normalizedNode = normalizeNode(nodeId);
		int capturedEpoch = nodeEpochs.getOrDefault(normalizedNode, 1);

		if (ownerId <= 0L) {
			int delay = random.nextIntBetween(0, 2);
			List<PendingUnkeyedTask> list = unkeyedByNode.computeIfAbsent(normalizedNode, k -> new ArrayList<>());
			Runnable cancel = scheduler.scheduleAfter(delay, label, () -> {
				if (nodeEpochs.getOrDefault(normalizedNode, 1) != capturedEpoch) {
					return;
				}
				action.run();
			});
			PendingUnkeyedTask record = new PendingUnkeyedTask(promise.future(), promise, cancel, actorId);
			list.add(record);
			promise.future().onComplete(ar -> {
				List<PendingUnkeyedTask> cur = unkeyedByNode.get(normalizedNode);
				if (cur != null) {
					cur.remove(record);
					if (cur.isEmpty()) {
						unkeyedByNode.remove(normalizedNode, cur);
					}
				}
			});
			return;
		}

		Map<Long, VirtualOwnerLane> nodeLanes = lanesByNode.computeIfAbsent(normalizedNode, k -> new LinkedHashMap<>());
		VirtualOwnerLane lane = nodeLanes.computeIfAbsent(ownerId, k -> new VirtualOwnerLane());
		lane.queue.offerLast(new PendingLaneEntry(action, promise, actorId));
		if (!lane.scheduled) {
			lane.scheduled = true;
			scheduleNextForLane(normalizedNode, capturedEpoch, ownerId, lane, label);
		}
	}

	private void scheduleNextForLane(String nodeId, int capturedEpoch, long ownerId, VirtualOwnerLane lane, String label) {
		int delay = random.nextIntBetween(0, 2);
		lane.cancelHandle = scheduler.scheduleAfter(delay, label, () -> {
			lane.cancelHandle = null;
			if (nodeEpochs.getOrDefault(nodeId, 1) != capturedEpoch) {
				return;
			}
			PendingLaneEntry entry = lane.queue.pollFirst();
			if (entry == null) {
				lane.scheduled = false;
				removeLaneIfMatch(nodeId, ownerId, lane);
				return;
			}
			try {
				entry.action.run();
			} finally {
				if (nodeEpochs.getOrDefault(nodeId, 1) != capturedEpoch) {
					lane.scheduled = false;
				} else if (lane.queue.isEmpty()) {
					lane.scheduled = false;
					removeLaneIfMatch(nodeId, ownerId, lane);
				} else {
					scheduleNextForLane(nodeId, capturedEpoch, ownerId, lane, "dao.laneNext:" + ownerId);
				}
			}
		});
	}

	private void removeLaneIfMatch(String nodeId, long ownerId, VirtualOwnerLane lane) {
		Map<Long, VirtualOwnerLane> nodeLanes = lanesByNode.get(nodeId);
		if (nodeLanes != null) {
			nodeLanes.remove(ownerId, lane);
			if (nodeLanes.isEmpty()) {
				lanesByNode.remove(nodeId, nodeLanes);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private <T> T invokeMapperInternal(String nodeId, long ownerId, Class<?> mapperClass, String method, Object[] args) {
		String normalizedNode = normalizeNode(nodeId);
		boolean isWriteOp = method != null && RequestInvariantAuditor.isKnownWriteDaoMethod(method);
		String stagedOpKey = (mapperClass == null ? "null" : mapperClass.getSimpleName()) + "." + method;
		if (isWriteOp) {
			db.stageStandaloneOp(normalizedNode, stagedOpKey);
			db.checkCutPoint(normalizedNode, PowerLossCutPoint.BEFORE_STANDALONE_DAO);
		}
		try {
			SimulatedDB.SimulatedMapperHandler customHandler = mapperClass == null ? null : db.getMapperHandler(mapperClass);
			if (customHandler != null) {
				return (T) customHandler.invoke(db, method, args);
			}
			String tableKey = mapperClass == null ? "UNKNOWN_MAPPER" : mapperClass.getName();
			if (args == null || args.length == 0) {
				if (method != null && method.startsWith("select")) {
					return (T) db.listStandaloneRows(tableKey);
				}
				return null;
			}
			if ("insertBatch".equals(method) && args[0] instanceof List<?> batch) {
				// 两阶段原子校验：先校验批内主键冲突与库中已存在主键，全通过后再统一落盘，杜绝异常时部分写入残留
				List<Map.Entry<String, DbEntity>> stagedRows = new ArrayList<>(batch.size());
				java.util.Set<String> seenKeys = new java.util.HashSet<>();
				for (Object item : batch) {
					if (item == null) {
						continue;
					}
					if (!(item instanceof DbEntity entity)) {
						throw new IllegalArgumentException("DST_DAO_INVALID_BATCH_ELEMENT expected DbEntity, actual=" + item.getClass().getName());
					}
					String key = resolveRowKey(entity);
					if (!seenKeys.add(key) || db.getStandaloneRow(tableKey, key) != null) {
						throw new IllegalStateException("DST_DAO_DUPLICATE_PRIMARY_KEY table=" + tableKey + " key=" + key);
					}
					stagedRows.add(Map.entry(key, entity));
				}
				for (Map.Entry<String, DbEntity> entry : stagedRows) {
					db.putStandaloneRow(tableKey, entry.getKey(), entry.getValue());
				}
				return (T) Integer.valueOf(stagedRows.size());
			}
			if ("deleteBatch".equals(method) && args[0] instanceof List<?> batch) {
				int count = 0;
				for (Object item : batch) {
					if (item == null) {
						continue;
					}
					if (!(item instanceof DbEntity entity)) {
						throw new IllegalArgumentException("DST_DAO_INVALID_BATCH_ELEMENT expected DbEntity, actual=" + item.getClass().getName());
					}
					if (db.deleteStandaloneRow(tableKey, resolveRowKey(entity))) {
						count++;
					}
				}
				return (T) Integer.valueOf(count);
			}
			if (args[0] instanceof DbEntity entity) {
				String rowKey = resolveRowKey(entity);
				if (method != null && RequestInvariantAuditor.isKnownReadDaoMethod(method)) {
					return db.getStandaloneRow(tableKey, rowKey);
				}
				if (isDeleteMethod(method)) {
					return (T) Integer.valueOf(db.deleteStandaloneRow(tableKey, rowKey) ? 1 : 0);
				}
				if (isPureInsertMethod(method)) {
					if (db.getStandaloneRow(tableKey, rowKey) != null) {
						throw new IllegalStateException("DST_DAO_DUPLICATE_PRIMARY_KEY table=" + tableKey + " key=" + rowKey);
					}
					db.putStandaloneRow(tableKey, rowKey, entity);
					return (T) Integer.valueOf(1);
				}
				if (isUpdateMethod(method)) {
					if (db.getStandaloneRow(tableKey, rowKey) == null) {
						return (T) Integer.valueOf(0);
					}
					db.putStandaloneRow(tableKey, rowKey, entity);
					return (T) Integer.valueOf(1);
				}
				db.putStandaloneRow(tableKey, rowKey, entity);
				return (T) Integer.valueOf(1);
			}
			String compositeKey = formatKeyArgs(args, ownerId);
			if (method != null && RequestInvariantAuditor.isKnownReadDaoMethod(method)) {
				return db.getStandaloneRow(tableKey, compositeKey);
			}
			if (isDeleteMethod(method)) {
				return (T) Integer.valueOf(db.deleteStandaloneRow(tableKey, compositeKey) ? 1 : 0);
			}
			if (isWriteOp) {
				throw new UnsupportedOperationException(
						"DST_DAO_UNSUPPORTED_NON_ENTITY_WRITE mapper=" + tableKey + " method=" + method
								+ " (register custom SimulatedMapperHandler via SimulatedDB#registerMapperHandler)");
			}
			return null;
		} finally {
			if (isWriteOp) {
				db.completeStagedStandaloneOp(normalizedNode, stagedOpKey);
			}
		}
	}

	private static boolean isPureInsertMethod(String method) {
		if (method == null) {
			return false;
		}
		String lower = method.toLowerCase(java.util.Locale.ROOT);
		return lower.startsWith("insert")
				&& !lower.contains("orupdate")
				&& !lower.contains("upsert")
				&& !lower.contains("duplicate");
	}

	private static boolean isUpdateMethod(String method) {
		if (method == null) {
			return false;
		}
		String lower = method.toLowerCase(java.util.Locale.ROOT);
		return lower.startsWith("update");
	}

	private static boolean isDeleteMethod(String method) {
		if (method == null) {
			return false;
		}
		String lower = method.toLowerCase(java.util.Locale.ROOT);
		return lower.startsWith("delete") || lower.startsWith("del")
				|| lower.startsWith("remove") || lower.startsWith("discard");
	}

	private String resolveRowKey(DbEntity entity) {
		Object pk = entity.primaryKey();
		if (pk instanceof Object[] arr) {
			if (arr.length == 1) {
				return formatKeyComponent(arr[0]);
			}
			return formatKeyArray(arr);
		}
		if (pk != null) {
			return formatKeyComponent(pk);
		}
		long ownerId = DAO.resolveOwnerId(entity);
		if (ownerId == 0L) {
			throw new IllegalArgumentException(
					"DST_DAO_MISSING_ROW_KEY: DbEntity primaryKey() is null and ownerId is 0 for " + entity.getClass().getName());
		}
		return String.valueOf(ownerId);
	}

	private String formatKeyArgs(Object[] args, long ownerId) {
		if (args.length == 1) {
			Object single = args[0];
			if (single == null && ownerId > 0L) {
				return String.valueOf(ownerId);
			}
			if (single instanceof Object[] arr) {
				return arr.length == 1 ? formatKeyComponent(arr[0]) : formatKeyArray(arr);
			}
			return formatKeyComponent(single);
		}
		return formatKeyArray(args);
	}

	private static String formatKeyArray(Object[] arr) {
		StringBuilder sb = new StringBuilder("[");
		for (int i = 0; i < arr.length; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(formatKeyComponent(arr[i]));
		}
		return sb.append(']').toString();
	}

	private static String formatKeyComponent(Object value) {
		if (value == null) {
			return "null";
		}
		if (value instanceof Object[] arr) {
			return formatKeyArray(arr);
		}
		if (value instanceof byte[] b) {
			return Arrays.toString(b);
		}
		if (value instanceof short[] s) {
			return Arrays.toString(s);
		}
		if (value instanceof int[] a) {
			return Arrays.toString(a);
		}
		if (value instanceof long[] l) {
			return Arrays.toString(l);
		}
		if (value instanceof float[] f) {
			return Arrays.toString(f);
		}
		if (value instanceof double[] d) {
			return Arrays.toString(d);
		}
		if (value instanceof boolean[] z) {
			return Arrays.toString(z);
		}
		if (value instanceof char[] c) {
			return Arrays.toString(c);
		}
		return String.valueOf(value);
	}

	private String currentNodeId() {
		return normalizeNode(currentNodeIdSupplier.get());
	}

	private static String normalizeNode(String nodeId) {
		return (nodeId == null || nodeId.isBlank()) ? "DEFAULT" : nodeId;
	}
}
