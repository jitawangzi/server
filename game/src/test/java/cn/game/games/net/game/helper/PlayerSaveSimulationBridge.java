package cn.game.games.net.game.helper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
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
 * {@link PlayerSaveCoordinator} 同包确定性仿真桥接器。
 * 位于 {@code cn.game.games.net.game.helper} 包内直接访问 8 参包私有构造重载、{@code Writer}、{@code Timer}
 * 与 {@code WriteResult}，实现零反射生产 API、零虚拟线程逃逸与零 {@code PaymentCapacityMonitor} 噪音；
 * 按节点隔离跟踪在途保存句柄、排队排空闸门与归属玩家集合，彻底杜绝断电后排队快照级联复活以及多节点 {@code Lane} 串扰。
 */
public final class PlayerSaveSimulationBridge {

	private static final Logger log = LoggerFactory.getLogger(PlayerSaveSimulationBridge.class);

	/** 单条在途主表保存任务的取消与代次跟踪载体 */
	private static final class PendingSaveTask {
		/** 发起保存时的玩家 ID */
		private final long playerId;
		/** 发起保存时的节点代次 */
		private final int epoch;
		/** 调度器取消句柄 */
		private final Runnable cancelHandle;
		/** 对应的写入结果 Promise */
		private final Promise<PlayerSaveCoordinator.WriteResult> promise;

		private PendingSaveTask(long playerId, int epoch, Runnable cancelHandle, Promise<PlayerSaveCoordinator.WriteResult> promise) {
			this.playerId = playerId;
			this.epoch = epoch;
			this.cancelHandle = cancelHandle;
			this.promise = promise;
		}
	}

	/** 桥接构造的确定性仿真保存协调器实例 */
	private PlayerSaveCoordinator coordinator;
	/** 关联确定性虚拟时钟 */
	private final DeterministicSimClock clock;
	/** 仿真数据库 */
	private final SimulatedDB db;
	/** 确定性调度器 */
	private final DeterministicScheduler scheduler;
	/** 当前执行节点 ID 提供者 */
	private final Supplier<String> currentNodeIdSupplier;
	/** 按节点 ID 隔离的在途保存任务列表 */
	private final Map<String, List<PendingSaveTask>> pendingByNode = new LinkedHashMap<>();
	/** 按节点 ID 登记归属玩家集合（用于多节点并存时精准清退崩溃节点玩家的易失 Lane） */
	private final Map<String, Set<Long>> playersByNode = new LinkedHashMap<>();
	/** 按节点 ID 递增的冷启动代次 */
	private final Map<String, Integer> nodeEpochs = new LinkedHashMap<>();
	/** 当前正处于断电排空重置阶段的节点 ID（阻断 finish 同步级联启动排队任务复活提交） */
	private String activeResettingNode;
	/** 可选的同步写入期一次性注入异常（用于测试 start 同步路径透传 ArchitectureInvariantError） */
	private final AtomicReference<Throwable> nextSyncThrow = new AtomicReference<>();
	/** 可选的异步写入期一次性注入失败异常（用于测试 onComplete 异步路径透传 ArchitectureInvariantError） */
	private final AtomicReference<Throwable> nextAsyncFailure = new AtomicReference<>();
	/** 可选的写入延迟（毫秒） */
	private volatile long writeDelayMs = 2L;
	/** 是否已安装至 PlayerSaveCoordinator 仿真覆写槽 */
	private boolean installed = false;

	/**
	 * 构造 {@link PlayerSaveCoordinator} 确定性仿真桥接器。
	 *
	 * @param scheduler 确定性调度器
	 * @param clock 确定性虚拟时钟
	 * @param db 仿真数据库
	 * @param currentNodeIdSupplier 当前节点 ID 提供者
	 */
	public PlayerSaveSimulationBridge(
			DeterministicScheduler scheduler,
			DeterministicSimClock clock,
			SimulatedDB db,
			Supplier<String> currentNodeIdSupplier) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
		this.db = Objects.requireNonNull(db, "db must not be null");
		this.currentNodeIdSupplier = currentNodeIdSupplier == null ? () -> "DEFAULT" : currentNodeIdSupplier;
		this.coordinator = createCoordinator();
	}

	private PlayerSaveCoordinator createCoordinator() {
		PlayerSaveCoordinator.Writer simWriter = this::writeToSimulatedDb;
		PlayerSaveCoordinator.Timer simTimer = (action, delayMillis) ->
				scheduler.scheduleAfter(Math.max(0L, delayMillis), "save.timeout", action);

		return new PlayerSaveCoordinator(
				16,
				30_000L,
				simWriter,
				simTimer,
				clock::nowMillis,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
					// 仿真态不向 PaymentCapacityMonitor 推送真实容量告警样本
				},
				scheduler::enqueueImmediate);
	}

	/**
	 * 模拟指定节点断电冷启动：
	 * <ul>
	 *   <li>开启重置排空闸门并递增该节点代次，取消全部在途排期句柄并同步将排队中的后续任务以 {@code NOT_WRITTEN} 排空（零暂存、零重排、零复活）；</li>
	 *   <li>若集群中无其他存活节点在途主表保存，重建全新协调器实例；</li>
	 *   <li>若存在其他存活节点在途主表保存，仅精准清退崩溃节点归属玩家的易失 {@code Lane}，确保存活节点毫发无损且崩溃节点冷启后可凭新权威对象正常提交。</li>
	 * </ul>
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 */
	public void resetNodeOnColdBoot(String nodeId) {
		String normalizedNode = normalizeNode(nodeId);
		int nextEpoch = nodeEpochs.getOrDefault(normalizedNode, 1) + 1;
		nodeEpochs.put(normalizedNode, nextEpoch);

		Set<Long> crashedPlayers = playersByNode.remove(normalizedNode);
		List<PendingSaveTask> cancelled = pendingByNode.remove(normalizedNode);

		String previousResetting = this.activeResettingNode;
		this.activeResettingNode = normalizedNode;
		try {
			if (cancelled != null) {
				for (PendingSaveTask task : cancelled) {
					if (crashedPlayers == null) {
						crashedPlayers = new LinkedHashSet<>();
					}
					crashedPlayers.add(task.playerId);
					if (task.cancelHandle != null) {
						try {
							task.cancelHandle.run();
						} catch (Throwable t) {
							log.warn("取消崩溃节点主表保存调度句柄异常 node={} playerId={}", normalizedNode, task.playerId, t);
						}
					}
					try {
						task.promise.tryComplete(new PlayerSaveCoordinator.WriteResult(
								PlayerSaveCoordinator.Outcome.NOT_WRITTEN,
								new SimulatedDB.SimulatedPowerLossException(normalizedNode, PowerLossCutPoint.BEFORE_MAIN_SAVE)));
					} catch (Throwable t) {
						log.warn("排空崩溃节点在途主表保存通知异常 node={} playerId={}", normalizedNode, task.playerId, t);
					}
				}
			}
		} finally {
			this.activeResettingNode = previousResetting;
		}

		// 检查其余存活节点是否存在在途主表保存（显式跳过已崩溃的 normalizedNode）
		boolean hasOtherActiveNodes = false;
		for (Map.Entry<String, List<PendingSaveTask>> entry : pendingByNode.entrySet()) {
			if (!normalizedNode.equals(entry.getKey()) && !entry.getValue().isEmpty()) {
				hasOtherActiveNodes = true;
				break;
			}
		}
		if (!hasOtherActiveNodes) {
			boolean wasInstalled = installed;
			if (wasInstalled) {
				uninstall();
			}
			this.coordinator = createCoordinator();
			if (wasInstalled) {
				install();
			}
		} else if (crashedPlayers != null && !crashedPlayers.isEmpty()) {
			// 多节点并存场景：精准清退崩溃节点归属玩家的易失 Lane，保持存活节点的在途主表保存不受任何影响
			evictLanesForPlayers(this.coordinator, crashedPlayers);
		}
	}

	@SuppressWarnings("unchecked")
	private void evictLanesForPlayers(PlayerSaveCoordinator targetCoordinator, Set<Long> playerIds) {
		try {
			Field lanesField = PlayerSaveCoordinator.class.getDeclaredField("lanes");
			lanesField.setAccessible(true);
			ConcurrentHashMap<Long, ?> lanesMap = (ConcurrentHashMap<Long, ?>) lanesField.get(targetCoordinator);
			if (lanesMap != null) {
				for (Long pid : playerIds) {
					lanesMap.remove(pid);
				}
			}
		} catch (Exception e) {
			log.error("多节点冷启清退崩溃节点玩家 Lane 失败 playerIds={}", playerIds, e);
			throw new IllegalStateException("Failed to evict crashed node lanes in DST bridge", e);
		}
	}

	/**
	 * 将本桥接器管理的仿真保存协调器安装为 {@link PlayerSaveCoordinator#shared()} 的覆写实例。
	 */
	public void install() {
		PlayerSaveCoordinator.installSimulationOverride(coordinator);
		installed = true;
	}

	/**
	 * 精准卸载本桥接器安装的仿真保存协调器覆写。
	 */
	public void uninstall() {
		if (installed) {
			PlayerSaveCoordinator.uninstallSimulationOverride(coordinator);
			installed = false;
		}
	}

	/**
	 * 返回仿真保存协调器实例。
	 *
	 * @return 仿真保存协调器实例
	 */
	public PlayerSaveCoordinator coordinator() {
		return coordinator;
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

	private Future<PlayerSaveCoordinator.WriteResult> writeToSimulatedDb(PlayerData data, boolean insert) {
		// 若当前正处于节点断电排空阶段（finish 同步级联拉起 lane.queue 中的排队快照），立即按 NOT_WRITTEN 丢弃，绝不暂存或重排
		if (activeResettingNode != null) {
			return Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
					PlayerSaveCoordinator.Outcome.NOT_WRITTEN,
					new SimulatedDB.SimulatedPowerLossException(activeResettingNode, PowerLossCutPoint.BEFORE_MAIN_SAVE)));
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

		String nodeId = normalizeNode(currentNodeIdSupplier.get());
		long playerId = data.getPlayerId();
		int capturedEpoch = nodeEpochs.getOrDefault(nodeId, 1);
		playersByNode.computeIfAbsent(nodeId, k -> new LinkedHashSet<>()).add(playerId);

		Throwable asyncErr = nextAsyncFailure.getAndSet(null);
		if (asyncErr != null) {
			Promise<PlayerSaveCoordinator.WriteResult> failedPromise = Promise.promise();
			Runnable cancel = scheduler.scheduleAfter(writeDelayMs, "save.asyncFail:" + playerId, () -> {
				if (nodeEpochs.getOrDefault(nodeId, 1) != capturedEpoch) {
					return;
				}
				failedPromise.tryFail(asyncErr);
			});
			trackPending(nodeId, playerId, capturedEpoch, cancel, failedPromise);
			return failedPromise.future();
		}

		// 在同步入口先压缩封存快照字节，避免延迟落盘窗口内可变引用被篡改；随后检查 BEFORE_MAIN_SAVE 切点
		byte[] stagedBytes = db.stageMainSnapshot(nodeId, data);
		db.checkCutPoint(nodeId, PowerLossCutPoint.BEFORE_MAIN_SAVE);

		Promise<PlayerSaveCoordinator.WriteResult> promise = Promise.promise();
		Runnable cancel = scheduler.scheduleAfter(writeDelayMs, "save.commit:" + playerId, () -> {
			if (nodeEpochs.getOrDefault(nodeId, 1) != capturedEpoch) {
				// 节点已在落盘窗口内断电重启，严禁将已销毁节点的未提交快照复活提交
				return;
			}
			try {
				db.commitStagedMainBytes(nodeId, playerId, stagedBytes);
				promise.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.COMMITTED, null));
			} catch (Throwable t) {
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
				if (invariant != null) {
					log.error("DST 仿真主表写入透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
					promise.tryFail(invariant);
					throw invariant;
				}
				log.warn("DST 仿真主表写入异常 playerId={}", playerId, t);
				promise.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.UNKNOWN, t));
			}
		});
		trackPending(nodeId, playerId, capturedEpoch, cancel, promise);
		return promise.future();
	}

	private void trackPending(
			String nodeId,
			long playerId,
			int epoch,
			Runnable cancelHandle,
			Promise<PlayerSaveCoordinator.WriteResult> promise) {
		PendingSaveTask task = new PendingSaveTask(playerId, epoch, cancelHandle, promise);
		List<PendingSaveTask> list = pendingByNode.computeIfAbsent(nodeId, k -> new ArrayList<>());
		list.add(task);
		promise.future().onComplete(ar -> {
			List<PendingSaveTask> current = pendingByNode.get(nodeId);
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
