package cn.game.games.core.dst;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;

/**
 * Orleans / Skynet 式虚拟 Actor 离线驱逐与在途异步回调对撞验证器（{@code EVIL_EVICT_PLAYER_DURING_INFLIGHT}）。
 * <p>
 * 复现并检验最致命的多节点生命周期竞态窗口：
 * <ol>
 *   <li>玩家在源节点（如 {@code GameServer-1}，激活代次 {@code epoch=1}）发起跨服 RPC 或异步落库，在挂起窗口进入在途态；</li>
 *   <li>在途回调尚未返回时，精准触发断线清理/离线驱逐（{@code evict}），并立刻在目标节点（如 {@code GameServer-2}，{@code epoch=2}）重新加载上线并推进新写操作；</li>
 *   <li>调度器推进并放行源节点滞后抵达的旧回调，严格校验绝不发生幽灵实例落盘覆写、版本回退或新节点状态污染；</li>
 *   <li>一旦检出幽灵写入或新节点状态受损，统一抛出握手锁定的标准不变量码 {@link #CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION}。</li>
 * </ol>
 */
public final class ActorEvictionCollisionHarness {

	private static final Logger log = LoggerFactory.getLogger(ActorEvictionCollisionHarness.class);

	/** 第七章双轨握手约定的标准虚拟 Actor 驱逐对撞不变量码 */
	public static final String CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION = "ACTOR_EVICTION_INFLIGHT_CORRUPTION";

	/**
	 * 虚拟 Actor 激活实例模型（模拟跨节点单玩家内存态与共享持久化存储的交互）。
	 */
	public static final class SimulatedActorStore {
		private long persistedGold;
		private long persistedVersion;
		private int persistedWrites;
		private String activeNodeId;
		private long activeEpoch;
		private ActorActivation activeActivation;
		private long activeMemoryGold;
		private boolean ghostWriteDetected;

		public SimulatedActorStore(long initialGold) {
			this.persistedGold = initialGold;
			this.persistedVersion = 1L;
			this.persistedWrites = 0;
		}

		/**
		 * 在指定节点激活玩家并返回新激活句柄（自动将旧活跃句柄标记为已驱逐并递增全局激活代次）。
		 *
		 * @param nodeId 目标节点 ID
		 * @return 激活句柄
		 */
		public ActorActivation activateOnNode(String nodeId) {
			Objects.requireNonNull(nodeId, "nodeId 不允许为 null");
			if (this.activeActivation != null) {
				this.activeActivation.evicted = true;
			}
			this.activeEpoch++;
			this.activeNodeId = nodeId;
			this.activeMemoryGold = this.persistedGold;
			ActorActivation next = new ActorActivation(nodeId, this.activeEpoch, this.persistedGold, this.persistedVersion);
			this.activeActivation = next;
			return next;
		}

		/**
		 * 从指定节点驱逐玩家内存实例（先将合法在线内存落盘后卸载路由）。
		 *
		 * @param activation 被驱逐的激活句柄
		 */
		public void evict(ActorActivation activation) {
			Objects.requireNonNull(activation, "activation 不允许为 null");
			if (activation.epoch == this.activeEpoch && activation.nodeId.equals(this.activeNodeId)) {
				this.persistedGold = activation.memoryGold;
				this.persistedVersion++;
				this.persistedWrites++;
				activation.evicted = true;
				this.activeNodeId = null;
				this.activeActivation = null;
			}
		}

		/**
		 * 在当前活跃激活句柄上执行一次合法业务写并提交落盘；
		 * 若句柄已驱逐或代次过期则标记幽灵写入并强制拒绝，堵死代次围栏绕过窗口。
		 *
		 * @param activation 目标激活句柄
		 * @param deltaGold 金币增量
		 */
		public void applyAndPersist(ActorActivation activation, long deltaGold) {
			Objects.requireNonNull(activation, "activation 不允许为 null");
			if (activation.evicted || activation.epoch != this.activeEpoch
					|| !activation.nodeId.equals(this.activeNodeId)) {
				this.ghostWriteDetected = true;
				throw new IllegalStateException(
						"STALE_ACTIVATION_WRITE_REJECTED: evicted=" + activation.evicted
								+ ", staleEpoch=" + activation.epoch + ", activeEpoch=" + this.activeEpoch
								+ ", staleNode=" + activation.nodeId + ", activeNode=" + this.activeNodeId);
			}
			activation.memoryGold += deltaGold;
			this.persistedGold = activation.memoryGold;
			this.persistedVersion++;
			this.persistedWrites++;
			this.activeMemoryGold = activation.memoryGold;
		}

		/**
		 * 在途异步回调滞后抵达时的落地处理：
		 * <ul>
		 *   <li>{@code fenced == true}（安全实现）：校验激活代次 {@code activation.epoch == activeEpoch} 且未驱逐，发现旧代次立即丢弃绝不落盘；</li>
		 *   <li>{@code fenced == false}（脆弱实现）：忽略驱逐与代次护栏，直接修改旧幽灵实例并强制覆盖持久化存储，复现幽灵覆写故障。</li>
		 * </ul>
		 *
		 * @param staleActivation 发起异步调用时捕获的旧激活句柄
		 * @param callbackDelta 滞后回调试图写入的金币增量
		 * @param fenced 是否启用代次围栏（Epoch Fencing）
		 * @return 若回调实际被执行并落盘返回 true，被围栏拦截丢弃返回 false
		 */
		public boolean onInFlightCallbackArrived(
				ActorActivation staleActivation,
				long callbackDelta,
				boolean fenced) {
			if (fenced) {
				boolean stillOwner = !staleActivation.evicted
						&& staleActivation.epoch == this.activeEpoch
						&& staleActivation.nodeId.equals(this.activeNodeId);
				if (!stillOwner) {
					log.debug("Actor 围栏拦截滞后回调 staleNode={} staleEpoch={} activeNode={} activeEpoch={}",
							staleActivation.nodeId, staleActivation.epoch, activeNodeId, activeEpoch);
					return false;
				}
				applyAndPersist(staleActivation, callbackDelta);
				return true;
			}
			// 脆弱实现：旧实例未校验驱逐标记与激活代次，直接基于旧内存镜像回写覆盖新节点数据
			staleActivation.memoryGold += callbackDelta;
			if (staleActivation.evicted || staleActivation.epoch != this.activeEpoch) {
				this.ghostWriteDetected = true;
			}
			this.persistedGold = staleActivation.memoryGold;
			this.persistedVersion++;
			this.persistedWrites++;
			return true;
		}

		public long persistedGold() {
			return persistedGold;
		}

		public long persistedVersion() {
			return persistedVersion;
		}

		public int persistedWrites() {
			return persistedWrites;
		}

		public String activeNodeId() {
			return activeNodeId;
		}

		public long activeEpoch() {
			return activeEpoch;
		}

		public long activeMemoryGold() {
			return activeMemoryGold;
		}

		public boolean ghostWriteDetected() {
			return ghostWriteDetected;
		}
	}

	/**
	 * 单次节点激活句柄，记录节点 ID、单调激活代次及该实例捕获的局部内存镜像。
	 */
	public static final class ActorActivation {
		private final String nodeId;
		private final long epoch;
		private long memoryGold;
		private final long loadedVersion;
		private boolean evicted;

		private ActorActivation(String nodeId, long epoch, long memoryGold, long loadedVersion) {
			this.nodeId = nodeId;
			this.epoch = epoch;
			this.memoryGold = memoryGold;
			this.loadedVersion = loadedVersion;
		}

		public String nodeId() {
			return nodeId;
		}

		public long epoch() {
			return epoch;
		}

		public long memoryGold() {
			return memoryGold;
		}

		public long loadedVersion() {
			return loadedVersion;
		}

		public boolean evicted() {
			return evicted;
		}
	}

	/**
	 * 对撞运行观测摘要。
	 *
	 * @param seed 确定性仿真根种子
	 * @param playerId 玩家 ID
	 * @param sourceNode 源节点
	 * @param targetNode 迁入目标节点
	 * @param expectedNodeBGold 目标节点预期最终余额
	 * @param actualPersistedGold 对撞后持久化存储实际余额
	 * @param staleCallbackApplied 滞后旧回调是否实际执行
	 */
	public record EvictionCollisionResult(
			long seed,
			long playerId,
			String sourceNode,
			String targetNode,
			long expectedNodeBGold,
			long actualPersistedGold,
			boolean staleCallbackApplied) {
	}

	/**
	 * 在 {@link DeterministicClusterSim} 调度器上执行确定性 {@code EVIL_EVICT_PLAYER_DURING_INFLIGHT} 对撞验证。
	 *
	 * @param cluster 已打开的多节点确定性仿真集群
	 * @param playerId 玩家 ID
	 * @param initialGold 初始余额
	 * @param inFlightDelta 源节点在途异步回调携带的增量
	 * @param nodeBWriteDelta 玩家迁入新节点后执行的合法新写增量
	 * @param fenced 被测处理器是否开启代次围栏（false 用于反例验证必捕，true 用于正例验证零污染）
	 * @return 合法收敛结果；检出幽灵写入或新节点数据被旧实例覆写时抛出 {@link ArchitectureInvariantError}
	 */
	public EvictionCollisionResult runEvictionInFlightCollision(
			DeterministicClusterSim cluster,
			long playerId,
			long initialGold,
			long inFlightDelta,
			long nodeBWriteDelta,
			boolean fenced) {
		Objects.requireNonNull(cluster, "cluster 不允许为 null");
		String sourceNode = "GameServer-1";
		String targetNode = "GameServer-2";

		SimulatedActorStore store = new SimulatedActorStore(initialGold);
		ActorActivation nodeAActivation = store.activateOnNode(sourceNode);

		final boolean[] staleApplied = new boolean[] { false };
		// 1. 源节点发起跨服异步请求并在虚拟时钟 +50ms 后才返回回调（模拟在途挂起窗口）
		cluster.scheduler().scheduleAfter(50L, "EVIL_EVICT_STALE_CALLBACK", () -> {
			staleApplied[0] = store.onInFlightCallbackArrived(nodeAActivation, inFlightDelta, fenced);
		});

		// 2. 在 +10ms（远早于回调返回）精确触发源节点驱逐并立刻在目标节点激活上线与推进新写
		final ActorActivation[] nodeBHolder = new ActorActivation[1];
		cluster.scheduler().scheduleAfter(10L, "EVIL_EVICT_AND_RELOGIN_NODE_B", () -> {
			store.evict(nodeAActivation);
			ActorActivation nodeBActivation = store.activateOnNode(targetNode);
			store.applyAndPersist(nodeBActivation, nodeBWriteDelta);
			nodeBHolder[0] = nodeBActivation;
		});

		// 3. 推进确定性事件泵排空两阶段事件，触发滞后回调与新节点状态正面碰撞
		cluster.drainAll();

		long expectedNodeBGold = initialGold + nodeBWriteDelta;
		long actualPersistedGold = store.persistedGold();
		long activeMemoryGold = store.activeMemoryGold();

		if (store.ghostWriteDetected() || actualPersistedGold != expectedNodeBGold || activeMemoryGold != expectedNodeBGold) {
			String summary = "seed=" + cluster.seed()
					+ ", playerId=" + playerId
					+ ", sourceNode=" + sourceNode
					+ ", targetNode=" + targetNode
					+ ", ghostWriteDetected=" + store.ghostWriteDetected()
					+ ", staleCallbackApplied=" + staleApplied[0]
					+ ", expectedNodeBGold=" + expectedNodeBGold
					+ ", actualPersistedGold=" + actualPersistedGold
					+ ", activeMemoryGold=" + activeMemoryGold
					+ ", nodeBEpoch=" + (nodeBHolder[0] != null ? nodeBHolder[0].epoch() : -1L);
			log.error("EVIL_EVICT_PLAYER_DURING_INFLIGHT 检出幽灵写入或新节点污染: {}", summary);
			throw new ArchitectureInvariantError(CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION, playerId, summary);
		}

		return new EvictionCollisionResult(
				cluster.seed(),
				playerId,
				sourceNode,
				targetNode,
				expectedNodeBGold,
				actualPersistedGold,
				staleApplied[0]);
	}

	/**
	 * 纯离线驱逐（无新节点重登）在途回调对撞：校验已驱逐旧实例收到迟到回调时绝不唤醒落盘产生僵尸写。
	 *
	 * @param cluster 已打开的多节点确定性仿真集群
	 * @param playerId 玩家 ID
	 * @param initialGold 初始余额
	 * @param inFlightDelta 源节点迟到回调携带的增量
	 * @param fenced 是否启用代次围栏
	 * @return 合法收敛结果；若发生僵尸唤醒落盘则抛出 {@link ArchitectureInvariantError}
	 */
	public EvictionCollisionResult runPureOfflineEvictionInFlightCollision(
			DeterministicClusterSim cluster,
			long playerId,
			long initialGold,
			long inFlightDelta,
			boolean fenced) {
		Objects.requireNonNull(cluster, "cluster 不允许为 null");
		String sourceNode = "GameServer-1";
		SimulatedActorStore store = new SimulatedActorStore(initialGold);
		ActorActivation nodeAActivation = store.activateOnNode(sourceNode);
		int writesAfterEvictRef[] = new int[] { 0 };
		boolean staleApplied[] = new boolean[] { false };

		cluster.scheduler().scheduleAfter(10L, "EVIL_PURE_OFFLINE_EVICT", () -> {
			store.evict(nodeAActivation);
			writesAfterEvictRef[0] = store.persistedWrites();
		});
		cluster.scheduler().scheduleAfter(50L, "EVIL_PURE_OFFLINE_STALE_CALLBACK", () -> {
			staleApplied[0] = store.onInFlightCallbackArrived(nodeAActivation, inFlightDelta, fenced);
		});
		cluster.drainAll();

		if (store.ghostWriteDetected() || store.persistedGold() != initialGold
				|| store.persistedWrites() != writesAfterEvictRef[0]) {
			String summary = "seed=" + cluster.seed()
					+ ", playerId=" + playerId
					+ ", mode=PURE_OFFLINE_EVICT"
					+ ", ghostWriteDetected=" + store.ghostWriteDetected()
					+ ", staleCallbackApplied=" + staleApplied[0]
					+ ", expectedGold=" + initialGold
					+ ", actualPersistedGold=" + store.persistedGold();
			log.error("EVIL_PURE_OFFLINE_EVICT 检出僵尸唤醒落盘: {}", summary);
			throw new ArchitectureInvariantError(CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION, playerId, summary);
		}
		return new EvictionCollisionResult(
				cluster.seed(), playerId, sourceNode, "<OFFLINE>",
				initialGold, store.persistedGold(), staleApplied[0]);
	}
}
