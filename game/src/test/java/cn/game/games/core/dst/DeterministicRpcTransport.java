package cn.game.games.core.dst;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.dst.RpcSimulationHook;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.rpc.CallType;
import cn.game.util.CborSnappyUtil;
import cn.game.util.ServerType;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FieldAccessor;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.FieldValue;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.This;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * 单 JVM 多节点确定性 RPC 仿真传输层。
 * 实现 {@link RpcSimulationHook}，使用 JDK 25 {@link ScopedValue} 绑定当前执行节点的逻辑身份，
 * 支持接口（JDK Proxy）与缓存具体类（ByteBuddy）动态代理，按目标节点跟踪在途句柄与 {@code bootEpoch}
 * 防止节点断电冷启后旧代次僵尸 RPC 复活，并可在虚拟时间轴上确定性注入延迟（{@code RPC_DELAY}）、
 * 乱序（{@code RPC_REORDER}）、网络分区/丢包（{@code RPC_DROP_PARTITION}）以及远端已提交但调用方超时
 * （{@code RPC_COMMITTED_BUT_TIMEOUT}）混沌故障。
 */
public final class DeterministicRpcTransport implements RpcSimulationHook {

	private static final Logger log = LoggerFactory.getLogger(DeterministicRpcTransport.class);

	/** 单 JVM 仿真节点逻辑身份载体 */
	public record SimNodeIdentity(String nodeId, ServerType serverType) {
	}

	/** ByteBuddy 具体类代理的处理器注入接口 */
	public interface DstProxyHandlerHolder {
		/**
		 * 绑定当前代理实例对应的调用分发处理器。
		 *
		 * @param handler 调用分发处理器
		 */
		void setDstProxyHandler(InvocationHandler handler);
	}

	/** 按目标节点追踪的在途 RPC 取消句柄与承诺记录 */
	private static final class PendingRpcCall {
		/** 调用方节点 ID */
		private final String callerId;
		/** 调用方逻辑节点身份（用于异步回调恢复 CURRENT_NODE 上下文） */
		private final SimNodeIdentity callerIdentity;
		/** 调用方确定性 Actor ID（用于异步回调恢复 CURRENT_ACTOR_ID 上下文） */
		private final long callerActorId;
		/** 目标节点 ID */
		private final String targetNodeId;
		/** 目标方法名 */
		private final String methodName;
		/** 调度器取消句柄 */
		private final Runnable cancelHandle;
		/** 调用结果 Promise */
		private final Promise<Object> promise;
		/** 是否有在途远端投递（区分网络丢包与已入网待目标执行的 RPC） */
		private final boolean hasRemoteDelivery;
		/** 调用方是否已因单侧崩溃被提前失败化（用于保留目标侧索引以便后续目标崩溃时精准取消） */
		private boolean callerFailed;

		private PendingRpcCall(
				String callerId,
				SimNodeIdentity callerIdentity,
				long callerActorId,
				String targetNodeId,
				String methodName,
				Runnable cancelHandle,
				Promise<Object> promise,
				boolean hasRemoteDelivery) {
			this.callerId = callerId;
			this.callerIdentity = callerIdentity;
			this.callerActorId = callerActorId;
			this.targetNodeId = targetNodeId;
			this.methodName = methodName;
			this.cancelHandle = cancelHandle;
			this.promise = promise;
			this.hasRemoteDelivery = hasRemoteDelivery;
		}
	}

	/** ByteBuddy 具体类代理子类缓存（按原始服务类缓存，避免反复生成子类推高 Metaspace） */
	private static final Map<Class<?>, Class<?>> BYTEBUDDY_SUBCLASS_CACHE = new ConcurrentHashMap<>();

	/** 未绑定节点哨兵（用于 stepOne 与未注册节点显式清除外层栈遗留的 CURRENT_NODE） */
	private static final SimNodeIdentity DETACHED_NODE = new SimNodeIdentity(null, null);

	/** 两阶段节点崩溃 RPC 清理句柄：阶段一仅摘除映射并取消排期句柄，阶段二统一派发失败通知 */
	public static final class PreparedRpcNodeCrash {
		private final String nodeId;
		private final List<PendingRpcCall> targetCalls;
		private final List<PendingRpcCall> callerCalls;

		private PreparedRpcNodeCrash(String nodeId, List<PendingRpcCall> targetCalls, List<PendingRpcCall> callerCalls) {
			this.nodeId = nodeId;
			this.targetCalls = targetCalls;
			this.callerCalls = callerCalls;
		}
	}

	/** 当前调用线程所处仿真节点的 ScopedValue 身份上下文 */
	private static final ScopedValue<SimNodeIdentity> CURRENT_NODE = ScopedValue.newInstance();

	/** 关联确定性调度器 */
	private final DeterministicScheduler scheduler;
	/** RPC 专属确定性随机流 */
	private final DeterministicRandomStream random;
	/** 轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 节点注册表（保持注册顺序以确保负载均衡选择确定性） */
	private final Map<String, SimNode> nodes = new LinkedHashMap<>();
	/** 分布式对象路由表（DistributedObjectType -> (objectId -> nodeId)） */
	private final Map<DistributedObjectType, Map<Long, String>> objectRoutes = new EnumMap<>(DistributedObjectType.class);
	/** 按目标节点隔离的在途 RPC 列表（目标节点崩溃冷启时精准取消全部旧代次投递） */
	private final Map<String, List<PendingRpcCall>> pendingByTargetNode = new LinkedHashMap<>();
	/** 按调用方节点隔离的在途 RPC 列表（调用方节点崩溃冷启时立即失败化旧承诺，阻断僵尸回调） */
	private final Map<String, List<PendingRpcCall>> pendingByCallerNode = new LinkedHashMap<>();
	/** 当前混沌注入策略 */
	private SimChaosPolicy chaosPolicy;
	/** 可选的定点单次故障注入队列（优先于概率故障消费） */
	private final Deque<ChaosFaultKind> forcedFaultQueue = new ArrayDeque<>();
	/** 默认回退节点 ID（仅当外部未显式进入 runAsNode 时使用） */
	private String defaultCallerNodeId;
	/** 累计注入 COMMITTED_BUT_TIMEOUT 故障次数 */
	private int committedButTimeoutCount = 0;
	/** 累计注入分区/丢包故障次数 */
	private int droppedOrPartitionedCount = 0;
	/** 累计注入乱序抖动次数 */
	private int reorderedCount = 0;

	/**
	 * 构造确定性 RPC 传输层。
	 *
	 * @param scheduler 确定性调度器
	 * @param random RPC 专属随机流
	 * @param trace 轨迹记录器
	 * @param chaosPolicy 混沌策略
	 */
	public DeterministicRpcTransport(
			DeterministicScheduler scheduler,
			DeterministicRandomStream random,
			SimTraceRecorder trace,
			SimChaosPolicy chaosPolicy) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
		this.random = Objects.requireNonNull(random, "random must not be null");
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
		this.chaosPolicy = chaosPolicy == null ? SimChaosPolicy.clean() : chaosPolicy;
	}

	/**
	 * 注册仿真节点。
	 *
	 * @param node 逻辑服务节点
	 */
	public void registerNode(SimNode node) {
		Objects.requireNonNull(node, "node must not be null");
		nodes.put(node.nodeId(), node);
		if (defaultCallerNodeId == null && node.serverType() == ServerType.Game) {
			defaultCallerNodeId = node.nodeId();
		}
	}

	/**
	 * 根据节点 ID 查询已注册节点。
	 *
	 * @param nodeId 节点 ID
	 * @return 仿真节点或 {@code null}
	 */
	public SimNode getNode(String nodeId) {
		return nodes.get(nodeId);
	}

	/**
	 * 节点断电崩溃清理：
	 * <ul>
	 *   <li>目标侧：精准取消并失败化发往该崩溃节点的全部在途 RPC（杜绝旧代次僵尸 RPC 在冷启新节点复活执行）；</li>
	 *   <li>调用方侧：立即以 {@code DST_RPC_CALLER_CRASHED} 失败化该崩溃节点发出的全部在途 RPC 承诺
	 *       （不取消已入网的健康远端执行以真实还原“调用方崩溃但远端已提交”语义，但彻底阻断旧代次响应僵尸回调）。</li>
	 * </ul>
	 *
	 * @param nodeId 发生断电崩溃的节点 ID
	 * @return 目标侧与调用方侧合计被清理的在途 RPC 数量
	 */
	public int discardPendingForNode(String nodeId) {
		return drainPreparedNodeCrash(prepareNodeCrash(nodeId));
	}

	/**
	 * 节点崩溃 RPC 清理阶段一（纯状态销毁，不触发任何同步用户 Promise 回调）：
	 * 摘除目标侧与调用方侧在途 RPC 映射并取消待执行调度句柄。
	 */
	public PreparedRpcNodeCrash prepareNodeCrash(String nodeId) {
		if (nodeId == null || nodeId.isBlank()) {
			return new PreparedRpcNodeCrash(nodeId, List.of(), List.of());
		}
		List<PendingRpcCall> removedTarget = pendingByTargetNode.remove(nodeId);
		List<PendingRpcCall> targetSnapshot = removedTarget == null ? List.of() : new ArrayList<>(removedTarget);
		for (PendingRpcCall call : targetSnapshot) {
			removeFromCallerMap(call);
			if (call.cancelHandle != null) {
				call.cancelHandle.run();
			}
		}

		List<PendingRpcCall> removedCaller = pendingByCallerNode.remove(nodeId);
		List<PendingRpcCall> callerSnapshot = removedCaller == null ? List.of() : new ArrayList<>(removedCaller);
		for (PendingRpcCall call : callerSnapshot) {
			if (call.hasRemoteDelivery) {
				call.callerFailed = true;
			} else {
				removeFromTargetMap(call);
				if (call.cancelHandle != null) {
					call.cancelHandle.run();
				}
			}
		}
		return new PreparedRpcNodeCrash(nodeId, targetSnapshot, callerSnapshot);
	}

	/**
	 * 节点崩溃 RPC 清理阶段二（失败回调派发）：
	 * 在全组件状态销毁完毕后统一失败化在途 Promise，任何回调触发的 {@link ArchitectureInvariantError} 直接透传。
	 */
	public int drainPreparedNodeCrash(PreparedRpcNodeCrash prepared) {
		if (prepared == null || prepared.nodeId == null || prepared.nodeId.isBlank()) {
			return 0;
		}
		VirtualMachineError fatalVme = null;
		ArchitectureInvariantError highestInvariant = null;
		int targetCancelled = 0;
		for (PendingRpcCall call : prepared.targetCalls) {
			targetCancelled++;
			try {
				runInCallerContext(call.callerIdentity, call.callerActorId, () -> call.promise.tryFail(new TimeoutException(
						"DST_RPC_TARGET_CRASHED from=" + call.callerId + " to=" + call.targetNodeId
								+ " method=" + call.methodName)));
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
						log.warn("崩溃派发目标侧 RPC 失败回调异常 node={} method={}", prepared.nodeId, call.methodName, t);
					}
				}
			}
		}

		int callerCancelled = 0;
		for (PendingRpcCall call : prepared.callerCalls) {
			callerCancelled++;
			try {
				runInCallerContext(call.callerIdentity, call.callerActorId, () -> call.promise.tryFail(new TimeoutException(
						"DST_RPC_CALLER_CRASHED from=" + call.callerId + " to=" + call.targetNodeId
								+ " method=" + call.methodName)));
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
						log.warn("崩溃派发调用方侧 RPC 失败回调异常 node={} method={}", prepared.nodeId, call.methodName, t);
					}
				}
			}
		}

		int total = targetCancelled + callerCancelled;
		if (total > 0) {
			trace.record(prepared.nodeId, "RPC_DISCARD_PENDING",
					"targetCancelled=" + targetCancelled + ",callerCancelled=" + callerCancelled);
		}
		if (fatalVme != null) {
			if (highestInvariant != null) {
				fatalVme.addSuppressed(highestInvariant);
			}
			throw fatalVme;
		}
		if (highestInvariant != null) {
			throw highestInvariant;
		}
		return total;
	}

	private void removeFromTargetMap(PendingRpcCall record) {
		List<PendingRpcCall> current = pendingByTargetNode.get(record.targetNodeId);
		if (current != null) {
			current.remove(record);
			if (current.isEmpty()) {
				pendingByTargetNode.remove(record.targetNodeId, current);
			}
		}
	}

	private void removeFromCallerMap(PendingRpcCall record) {
		if (record.callerId == null) {
			return;
		}
		List<PendingRpcCall> current = pendingByCallerNode.get(record.callerId);
		if (current != null) {
			current.remove(record);
			if (current.isEmpty()) {
				pendingByCallerNode.remove(record.callerId, current);
			}
		}
	}

	private static boolean isCallerAlive(SimNode callerNode, int expectedCallerEpoch) {
		return callerNode == null || (callerNode.isOnline() && callerNode.bootEpoch() == expectedCallerEpoch);
	}

	/**
	 * 绑定分布式对象到目标节点路由表。
	 *
	 * @param type 分布式对象类型
	 * @param objectId 对象 ID
	 * @param nodeId 宿主节点 ID
	 */
	public void bindObjectRoute(DistributedObjectType type, long objectId, String nodeId) {
		Objects.requireNonNull(type, "type must not be null");
		Objects.requireNonNull(nodeId, "nodeId must not be null");
		objectRoutes.computeIfAbsent(type, k -> new LinkedHashMap<>()).put(objectId, nodeId);
	}

	/**
	 * 移除分布式对象路由映射。
	 *
	 * @param type 分布式对象类型
	 * @param objectId 对象 ID
	 */
	public void unbindObjectRoute(DistributedObjectType type, long objectId) {
		Map<Long, String> map = objectRoutes.get(type);
		if (map != null) {
			map.remove(objectId);
		}
	}

	/**
	 * 更新运行期混沌策略。
	 *
	 * @param policy 新混沌策略
	 */
	public void setChaosPolicy(SimChaosPolicy policy) {
		this.chaosPolicy = policy == null ? SimChaosPolicy.clean() : policy;
	}

	/**
	 * 压入一次定点故障（下一次跨节点 RPC 必然触发该故障）。
	 *
	 * @param faultKind 故障类型（仅支持 {@code RPC_COMMITTED_BUT_TIMEOUT} / {@code RPC_DROP_PARTITION} / {@code RPC_REORDER}）
	 * @throws IllegalArgumentException 当传入非 RPC 类别故障枚举时抛出
	 */
	public void enqueueForcedFault(ChaosFaultKind faultKind) {
		if (faultKind == null) {
			return;
		}
		if (faultKind != ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT
				&& faultKind != ChaosFaultKind.RPC_DROP_PARTITION
				&& faultKind != ChaosFaultKind.RPC_REORDER) {
			throw new IllegalArgumentException("DeterministicRpcTransport only supports RPC fault kinds, actual=" + faultKind);
		}
		forcedFaultQueue.offerLast(faultKind);
	}

	/**
	 * 以指定仿真节点身份执行无返回值任务（通过 JDK 25 {@link ScopedValue} 绑定）。
	 *
	 * @param node 目标执行节点
	 * @param action 待执行动作
	 */
	public void runAsNode(SimNode node, Runnable action) {
		Objects.requireNonNull(node, "node must not be null");
		Objects.requireNonNull(action, "action must not be null");
		ScopedValue.where(CURRENT_NODE, new SimNodeIdentity(node.nodeId(), node.serverType())).run(action);
	}

	/**
	 * 以指定仿真节点身份执行带返回值任务（通过 JDK 25 {@link ScopedValue} 绑定）。
	 *
	 * @param node 目标执行节点
	 * @param callable 待执行任务
	 * @param <V> 返回值类型
	 * @return 执行结果
	 * @throws Exception 任务执行抛出的异常
	 */
	public <V> V callAsNode(SimNode node, Callable<V> callable) throws Exception {
		Objects.requireNonNull(node, "node must not be null");
		Objects.requireNonNull(callable, "callable must not be null");
		return ScopedValue.where(CURRENT_NODE, new SimNodeIdentity(node.nodeId(), node.serverType())).call(callable::call);
	}

	/**
	 * 在指定节点 ID 对应的逻辑身份上下文中执行回调（供锁/DAO/保存仿真异步回调恢复 {@link #CURRENT_NODE}）。
	 * 若目标节点已注册则绑定其 {@link SimNodeIdentity}；否则若已有外层绑定则沿用，未注册且无外层绑定时直接执行。
	 *
	 * @param nodeId 逻辑节点 ID
	 * @param action 待执行回调
	 */
	/**
	 * 在脱离任意逻辑节点的洁净上下文中执行动作（清除外层 await/join 栈帧残留的 {@link #CURRENT_NODE}）。
	 *
	 * @param action 待执行动作
	 */
	public void runInDetachedNodeContext(Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		ScopedValue.where(CURRENT_NODE, DETACHED_NODE).run(action);
	}

	public void runInNodeContext(String nodeId, Runnable action) {
		Objects.requireNonNull(action, "action must not be null");
		SimNode node = nodeId == null ? null : nodes.get(nodeId);
		if (node != null) {
			ScopedValue.where(CURRENT_NODE, new SimNodeIdentity(node.nodeId(), node.serverType())).run(action);
			return;
		}
		if (nodeId != null && !nodeId.isBlank()) {
			// 未注册的显式非空节点 ID 绑定其自身逻辑身份，既不继承外层其他节点身份，也不静默回退伪装为 defaultCallerNodeId
			ScopedValue.where(CURRENT_NODE, new SimNodeIdentity(nodeId, null)).run(action);
			return;
		}
		// 空节点显式解绑 CURRENT_NODE，严禁静默继承外层栈帧的其他节点身份
		ScopedValue.where(CURRENT_NODE, DETACHED_NODE).run(action);
	}

	private void runInCallerContext(SimNodeIdentity callerIdentity, long callerActorId, Runnable action) {
		SimNodeIdentity effectiveIdentity = (callerIdentity != null && callerIdentity.nodeId() != null)
				? callerIdentity
				: DETACHED_NODE;
		ScopedValue.where(CURRENT_NODE, effectiveIdentity).run(() -> DeterministicScheduler.runAsActor(callerActorId, action));
	}

	private SimNodeIdentity resolveCallerIdentity(String callerId, SimNode callerNode) {
		if (CURRENT_NODE.isBound()) {
			SimNodeIdentity current = CURRENT_NODE.get();
			if (current != null && current.nodeId() != null) {
				return current;
			}
		}
		if (callerNode != null) {
			return new SimNodeIdentity(callerNode.nodeId(), callerNode.serverType());
		}
		return null;
	}

	/**
	 * 返回累计注入 {@code COMMITTED_BUT_TIMEOUT} 故障次数。
	 *
	 * @return 故障次数
	 */
	public int committedButTimeoutCount() {
		return committedButTimeoutCount;
	}

	/**
	 * 返回累计注入分区或丢包故障次数。
	 *
	 * @return 故障次数
	 */
	public int droppedOrPartitionedCount() {
		return droppedOrPartitionedCount;
	}

	/**
	 * 返回累计注入乱序抖动次数。
	 *
	 * @return 乱序次数
	 */
	public int reorderedCount() {
		return reorderedCount;
	}

	@Override
	public String currentCallerServerId() {
		if (CURRENT_NODE.isBound()) {
			SimNodeIdentity id = CURRENT_NODE.get();
			if (id != null && id.nodeId() != null) {
				return id.nodeId();
			}
		}
		return defaultCallerNodeId;
	}

	@Override
	public String resolveObjectServerId(DistributedObjectType type, long targetId) {
		if (type == null) {
			return null;
		}
		Map<Long, String> map = objectRoutes.get(type);
		return map == null ? null : map.get(targetId);
	}

	@Override
	public <T> T resolveProxy(Class<T> clazz, CallType callType, String serverId, ServerType serverType, long objectId) {
		Objects.requireNonNull(clazz, "clazz must not be null");
		final int deterministicHash = Objects.hash(clazz.getName(), callType, serverId, serverType, objectId);
		InvocationHandler handler = (proxy, method, args) -> {
			String mname = method.getName();
			if ("toString".equals(mname) && method.getParameterCount() == 0) {
				return "SimRpcProxy[" + clazz.getSimpleName() + "->" + (serverId == null ? serverType : serverId) + "]";
			}
			if ("hashCode".equals(mname) && method.getParameterCount() == 0) {
				return deterministicHash;
			}
			if ("equals".equals(mname) && method.getParameterCount() == 1) {
				return args != null && args.length >= 1 && proxy == args[0];
			}
			return dispatchRpcCall(clazz, callType, serverId, serverType, objectId, method, args);
		};
		return instantiateProxy(clazz, handler);
	}

	@Override
	public <T> List<T> resolveAllProxies(ServerType serverType, Class<T> clazz) {
		List<T> result = new ArrayList<>();
		for (SimNode node : nodes.values()) {
			if (node.serverType() == serverType && node.isOnline()) {
				result.add(resolveProxy(clazz, CallType.PointToPoint, node.nodeId(), serverType, 0L));
			}
		}
		return result;
	}

	private Object dispatchRpcCall(
			Class<?> serviceType,
			CallType callType,
			String explicitServerId,
			ServerType serverType,
			long objectId,
			Method method,
			Object[] args) throws Throwable {
		if (callType == CallType.Broadcast) {
			return dispatchBroadcastRpc(serviceType, serverType, objectId, method, args);
		}
		SimNode target = resolveTargetNode(callType, explicitServerId, serverType, serviceType);
		if (target == null) {
			throw new IllegalStateException("No online SimNode for callType=" + callType + ", serverId=" + explicitServerId + ", serverType=" + serverType);
		}
		return dispatchSingleTargetRpc(serviceType, target, objectId, method, args, false);
	}

	private Object dispatchBroadcastRpc(
			Class<?> serviceType,
			ServerType serverType,
			long objectId,
			Method method,
			Object[] args) throws Throwable {
		Class<?> returnType = method.getReturnType();
		if (java.util.concurrent.CompletionStage.class.isAssignableFrom(returnType)) {
			throw new UnsupportedOperationException(
					"DST_RPC_UNSUPPORTED_COMPLETION_STAGE: DeterministicRpcTransport 暂不支持 JDK CompletionStage/CompletableFuture 返回类型，method="
							+ serviceType.getName() + "#" + method.getName());
		}
		boolean returnsFuture = Future.class.isAssignableFrom(returnType);
		boolean isVoid = returnType == void.class || returnType == Void.class;
		if (!returnsFuture && !isVoid) {
			throw new IllegalArgumentException(
					"Broadcast RPC only supports void or Future return types, actual: " + returnType.getName());
		}
		List<SimNode> targets = new ArrayList<>();
		for (SimNode node : nodes.values()) {
			if (node.serverType() == serverType && node.isOnline() && node.getService(serviceType) != null) {
				targets.add(node);
			}
		}
		if (targets.isEmpty()) {
			throw new IllegalStateException(
					"No online SimNode with service " + serviceType.getName() + " for callType=Broadcast, serverType=" + serverType);
		}
		String callerId = currentCallerServerId();
		List<String> targetIds = new ArrayList<>(targets.size());
		for (SimNode target : targets) {
			targetIds.add(target.nodeId());
		}
		trace.record(callerId, "RPC_BROADCAST",
				"targets=" + targetIds + ",method=" + method.getName() + ",objectId=" + objectId);
		for (SimNode target : targets) {
			dispatchSingleTargetRpc(serviceType, target, objectId, method, args, true);
		}
		return returnsFuture ? Future.succeededFuture() : null;
	}

	private Object dispatchSingleTargetRpc(
			Class<?> serviceType,
			SimNode target,
			long objectId,
			Method method,
			Object[] args,
			boolean fireAndForgetBroadcast) throws Throwable {
		if (java.util.concurrent.CompletionStage.class.isAssignableFrom(method.getReturnType())) {
			throw new UnsupportedOperationException(
					"DST_RPC_UNSUPPORTED_COMPLETION_STAGE: DeterministicRpcTransport 暂不支持 JDK CompletionStage/CompletableFuture 返回类型，method="
							+ serviceType.getName() + "#" + method.getName());
		}
		String callerId = currentCallerServerId();
		Object serviceImpl = target.getService(serviceType);
		if (serviceImpl == null) {
			throw new IllegalStateException("Service " + serviceType.getName() + " not registered on SimNode " + target.nodeId());
		}

		boolean returnsFuture = Future.class.isAssignableFrom(method.getReturnType());
		Promise<Object> promise = Promise.promise();
		int expectedBootEpoch = target.bootEpoch();
		SimNode callerNode = callerId == null ? null : nodes.get(callerId);
		int expectedCallerEpoch = callerNode == null ? -1 : callerNode.bootEpoch();
		SimNodeIdentity callerIdentity = resolveCallerIdentity(callerId, callerNode);
		long callerActorId = DeterministicScheduler.currentActorId();

		// 先判定物理分区/离线，避免在已不可达链路上提前深拷贝入参、错误消费定点故障队列或污染乱序指标
		boolean hardPartitionOrOffline = chaosPolicy.isPartitioned(callerId, target.nodeId()) || !target.isOnline();
		// Broadcast fire-and-forget 不支持 COMMITTED_BUT_TIMEOUT，避免从队列误消费该定点故障
		ChaosFaultKind forced = null;
		if (!hardPartitionOrOffline) {
			ChaosFaultKind headFault = forcedFaultQueue.peekFirst();
			if (!(fireAndForgetBroadcast && headFault == ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT)) {
				forced = forcedFaultQueue.pollFirst();
			}
		}
		boolean partitioned = hardPartitionOrOffline
				|| forced == ChaosFaultKind.RPC_DROP_PARTITION
				|| (forced == null && random.chance(chaosPolicy.rpcDropProbability()));

		int baseDelay = random.nextIntBetween(chaosPolicy.minRpcDelayMs(), chaosPolicy.maxRpcDelayMs());
		if (partitioned) {
			droppedOrPartitionedCount++;
			int dropDelay = chaosPolicy.rpcDropTimeoutMs() > 0
					? chaosPolicy.rpcDropTimeoutMs()
					: Math.max(1, baseDelay);
			trace.record(callerId, "RPC_DROP_PARTITION",
					"target=" + target.nodeId() + ",method=" + method.getName() + ",delayMs=" + dropDelay);
			Runnable cancel = scheduler.scheduleAfter(dropDelay, "rpc.drop:" + target.nodeId() + "#" + method.getName(), () ->
					runInCallerContext(callerIdentity, callerActorId, () ->
							promise.tryFail(new TimeoutException("DST_RPC_DROP_PARTITION from=" + callerId + " to=" + target.nodeId()
									+ " method=" + method.getName()))));
			trackPendingRpc(callerId, callerIdentity, callerActorId, target.nodeId(), method.getName(), cancel, promise, false);
			if (fireAndForgetBroadcast) {
				return null;
			}
			return finishReturn(returnsFuture, promise, callerId, target.nodeId(), method, cancel, null, null);
		}
		Object[] isolatedArgs = deepCopyArgs(args);

		boolean reorder = forced == ChaosFaultKind.RPC_REORDER
				|| (forced == null && random.chance(chaosPolicy.rpcReorderProbability()));
		long delayLong = baseDelay;
		if (reorder) {
			int extraJitter = random.nextIntBetween(5, 45);
			delayLong = Math.min(Integer.MAX_VALUE, delayLong + extraJitter);
			reorderedCount++;
			trace.record(callerId, "RPC_REORDER",
					"target=" + target.nodeId() + ",method=" + method.getName() + ",delayMs=" + delayLong);
		}
		int effectiveDelay = (int) delayLong;

		boolean committedButTimeout = !fireAndForgetBroadcast
				&& (forced == ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT
				|| (forced == null && random.chance(chaosPolicy.rpcCommittedButTimeoutProbability())));

		if (committedButTimeout) {
			trace.record(callerId, "RPC_COMMITTED_BUT_TIMEOUT",
					"target=" + target.nodeId() + ",method=" + method.getName() + ",delayMs=" + effectiveDelay);
			PendingRpcCall[] recordRef = new PendingRpcCall[1];
			Runnable cancel = scheduler.scheduleAfter(effectiveDelay, "rpc.commitThenTimeout:" + target.nodeId() + "#" + method.getName(), () -> {
				boolean asyncRemotePending = false;
				try {
					if (!target.isOnline() || target.bootEpoch() != expectedBootEpoch) {
						if (isCallerAlive(callerNode, expectedCallerEpoch)) {
							runInCallerContext(callerIdentity, callerActorId, () ->
									promise.tryFail(new TimeoutException("DST_RPC_TARGET_EPOCH_MISMATCH from=" + callerId
											+ " to=" + target.nodeId() + " method=" + method.getName())));
						}
						return;
					}
					Object remoteResult;
					try {
						remoteResult = invokeOnTargetNode(target, serviceImpl, method, isolatedArgs);
					} catch (Throwable t) {
						ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
						if (invariant != null) {
							log.error("DST RPC COMMITTED_BUT_TIMEOUT 远端同步触发架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
							runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(invariant));
							throw invariant;
						}
						log.warn("DST RPC COMMITTED_BUT_TIMEOUT 远端执行失败（未提交），以超时掩码返回调用方 target={} method={}",
								target.nodeId(), method.getName(), t);
						if (isCallerAlive(callerNode, expectedCallerEpoch)) {
							runInCallerContext(callerIdentity, callerActorId, () ->
									promise.tryFail(new TimeoutException("DST_RPC_REMOTE_FAILED_MASKED_AS_TIMEOUT from=" + callerId
											+ " to=" + target.nodeId() + " method=" + method.getName())));
						}
						return;
					}
					if (remoteResult instanceof java.util.concurrent.CompletionStage<?>) {
						UnsupportedOperationException unsupported = new UnsupportedOperationException(
								"DST_RPC_UNSUPPORTED_COMPLETION_STAGE: DeterministicRpcTransport 暂不支持 JDK CompletionStage/CompletableFuture 返回对象，method="
										+ serviceType.getName() + "#" + method.getName());
						runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(unsupported));
						return;
					}
					if (remoteResult instanceof Future<?> remoteFuture) {
						asyncRemotePending = true;
						// 必须等待远端异步提交完成，并在期间保留 pendingByTargetNode 索引以便目标节点崩溃时精准取消失败化
						remoteFuture.onComplete(ar -> {
							try {
								if (!target.isOnline() || target.bootEpoch() != expectedBootEpoch) {
									if (isCallerAlive(callerNode, expectedCallerEpoch)) {
										runInCallerContext(callerIdentity, callerActorId, () ->
												promise.tryFail(new TimeoutException("DST_RPC_TARGET_EPOCH_MISMATCH from=" + callerId
														+ " to=" + target.nodeId() + " method=" + method.getName())));
									}
									return;
								}
								if (ar.failed()) {
									Throwable cause = ar.cause();
									ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
									if (invariant != null) {
										log.error("DST RPC COMMITTED_BUT_TIMEOUT 远端异步透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
										runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(invariant));
										throw invariant;
									}
									log.warn("DST RPC COMMITTED_BUT_TIMEOUT 远端异步执行失败（未提交），以超时掩码返回 target={} method={}",
											target.nodeId(), method.getName(), cause);
									if (isCallerAlive(callerNode, expectedCallerEpoch)) {
										runInCallerContext(callerIdentity, callerActorId, () ->
												promise.tryFail(new TimeoutException("DST_RPC_REMOTE_FAILED_MASKED_AS_TIMEOUT from=" + callerId
														+ " to=" + target.nodeId() + " method=" + method.getName())));
									}
									return;
								}
								committedButTimeoutCount++;
								if (isCallerAlive(callerNode, expectedCallerEpoch)) {
									runInCallerContext(callerIdentity, callerActorId, () ->
											promise.tryFail(new TimeoutException("DST_RPC_COMMITTED_BUT_TIMEOUT from=" + callerId
													+ " to=" + target.nodeId() + " method=" + method.getName())));
								}
							} finally {
								if (recordRef[0] != null) {
									removeFromTargetMap(recordRef[0]);
								}
							}
						});
						return;
					}
					// 同步返回：远端已经真实执行并落库，但调用方收到 TimeoutException
					committedButTimeoutCount++;
					if (isCallerAlive(callerNode, expectedCallerEpoch)) {
						runInCallerContext(callerIdentity, callerActorId, () ->
								promise.tryFail(new TimeoutException("DST_RPC_COMMITTED_BUT_TIMEOUT from=" + callerId + " to=" + target.nodeId()
										+ " method=" + method.getName())));
					}
				} finally {
					if (!asyncRemotePending && recordRef[0] != null) {
						removeFromTargetMap(recordRef[0]);
					}
				}
			});
			recordRef[0] = trackPendingRpc(callerId, callerIdentity, callerActorId, target.nodeId(), method.getName(), cancel, promise, true);
			// COMMITTED_BUT_TIMEOUT 刻意保留远端提交，故不在调用方超时分支取消远端事件，同时保留目标侧索引以便后续目标崩溃精准取消
			return finishReturn(returnsFuture, promise, callerId, target.nodeId(), method, null, null, recordRef[0]);
		}

		trace.record(callerId, "RPC_SEND",
				"target=" + target.nodeId() + ",method=" + method.getName() + ",objectId=" + objectId + ",delayMs=" + effectiveDelay);
		java.util.concurrent.atomic.AtomicBoolean delivered = new java.util.concurrent.atomic.AtomicBoolean(false);
		PendingRpcCall[] deliverRecordRef = new PendingRpcCall[1];
		Runnable cancel = scheduler.scheduleAfter(effectiveDelay, "rpc.deliver:" + target.nodeId() + "#" + method.getName(), () -> {
			boolean asyncRemotePending = false;
			try {
				if (!target.isOnline() || target.bootEpoch() != expectedBootEpoch) {
					if (isCallerAlive(callerNode, expectedCallerEpoch)) {
						runInCallerContext(callerIdentity, callerActorId, () ->
								promise.tryFail(new TimeoutException("DST_RPC_TARGET_EPOCH_MISMATCH from=" + callerId
										+ " to=" + target.nodeId() + " method=" + method.getName())));
					}
					return;
				}
				delivered.set(true);
				try {
					Object result = invokeOnTargetNode(target, serviceImpl, method, isolatedArgs);
					if (result instanceof java.util.concurrent.CompletionStage<?>) {
						UnsupportedOperationException unsupported = new UnsupportedOperationException(
								"DST_RPC_UNSUPPORTED_COMPLETION_STAGE: DeterministicRpcTransport 暂不支持 JDK CompletionStage/CompletableFuture 返回对象，method="
										+ serviceType.getName() + "#" + method.getName());
						runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(unsupported));
						return;
					}
					if (result instanceof Future<?> remoteFuture) {
						asyncRemotePending = true;
						remoteFuture.onComplete(ar -> {
							try {
								if (!target.isOnline() || target.bootEpoch() != expectedBootEpoch) {
									if (isCallerAlive(callerNode, expectedCallerEpoch)) {
										runInCallerContext(callerIdentity, callerActorId, () ->
												promise.tryFail(new TimeoutException("DST_RPC_TARGET_EPOCH_MISMATCH from=" + callerId
														+ " to=" + target.nodeId() + " method=" + method.getName())));
									}
									return;
								}
								if (ar.succeeded()) {
									if (!isCallerAlive(callerNode, expectedCallerEpoch)) {
										trace.record(target.nodeId(), "RPC_RESPONSE_DROPPED_CALLER_CRASHED",
												"caller=" + callerId + ",method=" + method.getName());
										return;
									}
									// 校验非对称网络分区回程方向：远端已执行成功，但 target -> caller 回包被单向分区丢弃
									if (chaosPolicy.isPartitioned(target.nodeId(), callerId)) {
										droppedOrPartitionedCount++;
										trace.record(target.nodeId(), "RPC_RESPONSE_PARTITIONED",
												"caller=" + callerId + ",method=" + method.getName());
										runInCallerContext(callerIdentity, callerActorId, () ->
												promise.tryFail(new TimeoutException("DST_RPC_RESPONSE_PARTITIONED from=" + target.nodeId()
														+ " to=" + callerId + " method=" + method.getName())));
										return;
									}
									try {
										Object copied = deepCopyValue(ar.result());
										runInCallerContext(callerIdentity, callerActorId, () -> promise.tryComplete(copied));
									} catch (Throwable copyErr) {
										ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(copyErr);
										if (invariant != null) {
											log.error("DST RPC 异步响应深拷贝透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
											runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(invariant));
											throw invariant;
										}
										log.warn("DST RPC 异步响应深拷贝失败 target={} method={}", target.nodeId(), method.getName(), copyErr);
										runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(copyErr));
									}
								} else {
									Throwable cause = ar.cause();
									ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
									if (invariant != null) {
										log.error("DST RPC 异步响应透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
										runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(invariant));
										throw invariant;
									}
									if (isCallerAlive(callerNode, expectedCallerEpoch)) {
										runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(cause));
									}
								}
							} finally {
								if (deliverRecordRef[0] != null) {
									removeFromTargetMap(deliverRecordRef[0]);
								}
							}
						});
					} else {
						if (!isCallerAlive(callerNode, expectedCallerEpoch)) {
							trace.record(target.nodeId(), "RPC_RESPONSE_DROPPED_CALLER_CRASHED",
									"caller=" + callerId + ",method=" + method.getName());
							return;
						}
						if (chaosPolicy.isPartitioned(target.nodeId(), callerId)) {
							droppedOrPartitionedCount++;
							trace.record(target.nodeId(), "RPC_RESPONSE_PARTITIONED",
									"caller=" + callerId + ",method=" + method.getName());
							runInCallerContext(callerIdentity, callerActorId, () ->
									promise.tryFail(new TimeoutException("DST_RPC_RESPONSE_PARTITIONED from=" + target.nodeId()
											+ " to=" + callerId + " method=" + method.getName())));
							return;
						}
						Object copied = deepCopyValue(result);
						runInCallerContext(callerIdentity, callerActorId, () -> promise.tryComplete(copied));
					}
				} catch (Throwable t) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("DST RPC 远端调用透传架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
						runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(invariant));
						throw invariant;
					}
					log.warn("DST RPC 远端调用失败 target={} method={}", target.nodeId(), method.getName(), t);
					if (isCallerAlive(callerNode, expectedCallerEpoch)) {
						runInCallerContext(callerIdentity, callerActorId, () -> promise.tryFail(t));
					}
				}
			} finally {
				if (!asyncRemotePending && deliverRecordRef[0] != null) {
					removeFromTargetMap(deliverRecordRef[0]);
				}
			}
		});
		deliverRecordRef[0] = trackPendingRpc(callerId, callerIdentity, callerActorId, target.nodeId(), method.getName(), cancel, promise, true);
		if (fireAndForgetBroadcast) {
			return null;
		}
		return finishReturn(returnsFuture, promise, callerId, target.nodeId(), method, cancel, delivered, deliverRecordRef[0]);
	}

	private PendingRpcCall trackPendingRpc(
			String callerId,
			SimNodeIdentity callerIdentity,
			long callerActorId,
			String targetNodeId,
			String methodName,
			Runnable cancelHandle,
			Promise<Object> promise,
			boolean hasRemoteDelivery) {
		PendingRpcCall record = new PendingRpcCall(
				callerId, callerIdentity, callerActorId, targetNodeId, methodName, cancelHandle, promise, hasRemoteDelivery);
		if (hasRemoteDelivery) {
			pendingByTargetNode.computeIfAbsent(targetNodeId, k -> new ArrayList<>()).add(record);
		}
		if (callerId != null) {
			pendingByCallerNode.computeIfAbsent(callerId, k -> new ArrayList<>()).add(record);
		}
		promise.future().onComplete(ar -> {
			removeFromCallerMap(record);
			if (!record.callerFailed) {
				removeFromTargetMap(record);
			}
		});
		return record;
	}

	private Object finishReturn(
			boolean returnsFuture,
			Promise<Object> promise,
			String callerId,
			String targetNodeId,
			Method method,
			Runnable cancelOnSyncTimeout,
			java.util.concurrent.atomic.AtomicBoolean delivered,
			PendingRpcCall record)
			throws Throwable {
		if (returnsFuture) {
			return promise.future();
		}
		try {
			return scheduler.awaitWithException(promise.future(), 30_000L, TimeUnit.MILLISECONDS);
		} catch (TimeoutException te) {
			if (delivered != null && delivered.get()) {
				trace.record(callerId, "RPC_SYNC_TIMEOUT_AFTER_DELIVERY",
						"target=" + targetNodeId + ",method=" + method.getName());
			}
			if (cancelOnSyncTimeout != null) {
				cancelOnSyncTimeout.run();
			} else if (record != null) {
				// 保留远端在途事件时标记 callerFailed=true，阻止 promise.onComplete 过早把记录从 pendingByTargetNode 摘除
				record.callerFailed = true;
			}
			promise.tryFail(te);
			log.warn("DST 同步 RPC 等待超时 method={} delivered={}", method.getName(), delivered != null && delivered.get(), te);
			throw te;
		} catch (ExecutionException e) {
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
			if (invariant != null) {
				log.error("DST 同步 RPC 透传架构不变量违背 method={} code={}", method.getName(), invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.warn("DST 同步 RPC 调用异常 method={}", method.getName(), cause);
			throw cause;
		}
	}

	private static Object[] deepCopyArgs(Object[] args) {
		if (args == null || args.length == 0) {
			return args;
		}
		Object[] copied = new Object[args.length];
		for (int i = 0; i < args.length; i++) {
			copied[i] = deepCopyValue(args[i]);
		}
		return copied;
	}

	/**
	 * 对跨节点 RPC 传递的可变对象做边界深拷贝隔离（防止单 JVM 共享可变入参或返回值引用）：
	 * <ul>
	 *   <li>不可变值类型（原始包装、String、Enum、Protobuf {@link Message}）、{@link IProtocol}、{@link Future} 及动态代理直接透传；</li>
	 *   <li>Vert.x {@link JsonObject}/{@link JsonArray} 使用内置深拷贝；</li>
	 *   <li>{@link Serializable} 对象经 Java 序列化隔离（损坏载荷 Fail-Closed 抛出 {@link IllegalStateException}）；</li>
	 *   <li>其余非 {@link Serializable} 普通 POJO/DTO 经免 {@code --add-opens} 的 {@link CborSnappyUtil} 深拷贝隔离，
	 *       拷贝失败同样 Fail-Closed 抛出 {@link IllegalStateException} 杜绝单 JVM 静默共享可变引用。</li>
	 * </ul>
	 */
	private static boolean isImmutableNumber(Object value) {
		if (value instanceof Byte
				|| value instanceof Short
				|| value instanceof Integer
				|| value instanceof Long
				|| value instanceof Float
				|| value instanceof Double) {
			return true;
		}
		Class<?> cls = value.getClass();
		return cls == java.math.BigInteger.class || cls == java.math.BigDecimal.class;
	}

	private static Object deepCopyValue(Object value) {
		if (value == null
				|| value instanceof String
				|| isImmutableNumber(value)
				|| value instanceof Boolean
				|| value instanceof Character
				|| value instanceof Enum<?>
				|| value instanceof Future<?>
				|| value instanceof Message
				|| Proxy.isProxyClass(value.getClass())) {
			return value;
		}
		if (value instanceof cn.game.core.net.protocol.BaseProtocol<?> proto) {
			return deepCopyProtocol(proto);
		}
		if (value instanceof JsonObject jsonObject) {
			return jsonObject.copy();
		}
		if (value instanceof JsonArray jsonArray) {
			return jsonArray.copy();
		}
		if (value instanceof Serializable) {
			try {
				ByteArrayOutputStream bos = new ByteArrayOutputStream();
				try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
					oos.writeObject(value);
				}
				try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
					return ois.readObject();
				}
			} catch (Exception e) {
				log.error("DST 跨节点 RPC 序列化深拷贝失败（Fail-Closed 拒绝共享可变引用） type={}", value.getClass().getName(), e);
				throw new IllegalStateException("DST_RPC_DEEP_COPY_FAILED type=" + value.getClass().getName(), e);
			}
		}
		try {
			byte[] cborBytes = CborSnappyUtil.compress(value);
			return CborSnappyUtil.decompress(cborBytes, value.getClass());
		} catch (Throwable t) {
			log.error("DST 跨节点 RPC CBOR+Snappy 深拷贝失败（Fail-Closed 拒绝共享非 Serializable 可变引用） type={}",
					value.getClass().getName(), t);
			throw new IllegalStateException("DST_RPC_DEEP_COPY_FAILED type=" + value.getClass().getName(), t);
		}
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	private static Object deepCopyProtocol(cn.game.core.net.protocol.BaseProtocol<?> proto) {
		try {
			if (proto instanceof cn.game.core.net.protocol.object.ProtobufProtocol pb) {
				cn.game.core.net.protocol.object.ProtobufProtocol copy =
						new cn.game.core.net.protocol.object.ProtobufProtocol(pb.getMsgID(), pb.getData(), pb.getSeq());
				copy.setErrorCode(pb.getErrorCode());
				return copy;
			}
			if (proto instanceof cn.game.core.net.protocol.bytes.ByteArrayProtocol ba) {
				byte[] raw = ba.getData();
				cn.game.core.net.protocol.bytes.ByteArrayProtocol copy =
						new cn.game.core.net.protocol.bytes.ByteArrayProtocol(
								ba.getMsgID(), raw == null ? null : raw.clone(), ba.getSeq(), ba.getErrorCode());
				return copy;
			}
			cn.game.core.net.protocol.BaseProtocol copy = proto.getClass().getDeclaredConstructor().newInstance();
			copy.setMsgID(proto.getMsgID());
			copy.setSeq(proto.getSeq());
			copy.setErrorCode(proto.getErrorCode());
			Object data = proto.getData();
			if (data != null) {
				if (data instanceof byte[] b) {
					copy.setData(b.clone());
				} else {
					copy.setData(deepCopyValue(data));
				}
			}
			return copy;
		} catch (Throwable t) {
			log.error("DST 跨节点 RPC IProtocol 深拷贝失败（Fail-Closed 拒绝共享可变协议包装） type={}",
					proto.getClass().getName(), t);
			throw new IllegalStateException("DST_RPC_DEEP_COPY_FAILED type=" + proto.getClass().getName(), t);
		}
	}

	private Object invokeOnTargetNode(SimNode target, Object serviceImpl, Method method, Object[] args) throws Throwable {
		SimNodeIdentity targetIdentity = new SimNodeIdentity(target.nodeId(), target.serverType());
		return ScopedValue.where(CURRENT_NODE, targetIdentity).call(() ->
				DeterministicScheduler.callAsActor(DeterministicScheduler.DEFAULT_ACTOR_ID, () -> {
					try {
						Method targetMethod = serviceImpl.getClass().getMethod(method.getName(), method.getParameterTypes());
						targetMethod.setAccessible(true);
						return targetMethod.invoke(serviceImpl, args);
					} catch (InvocationTargetException ite) {
				Throwable targetEx = ite.getTargetException();
				ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(targetEx);
				if (invariant != null) {
					log.error("DST 远端反射调用透传架构不变量违背 target={} method={} code={}",
							target.nodeId(), method.getName(), invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.warn("DST 远端反射调用抛出异常 target={} method={}", target.nodeId(), method.getName(), targetEx);
				if (targetEx instanceof Error err) {
					throw err;
				}
						if (targetEx instanceof Exception ex) {
							throw ex;
						}
						throw new RuntimeException(targetEx);
					}
				}));
	}

	private SimNode resolveTargetNode(CallType callType, String explicitServerId, ServerType serverType, Class<?> serviceType) {
		if (callType == CallType.PointToPoint && explicitServerId != null && !explicitServerId.isBlank()) {
			return nodes.get(explicitServerId.trim());
		}
		List<SimNode> registeredCandidates = new ArrayList<>();
		List<SimNode> onlineFallback = new ArrayList<>();
		for (SimNode node : nodes.values()) {
			if (node.serverType() == serverType && node.isOnline()) {
				onlineFallback.add(node);
				if (serviceType == null || node.getService(serviceType) != null) {
					registeredCandidates.add(node);
				}
			}
		}
		List<SimNode> effective = !registeredCandidates.isEmpty() ? registeredCandidates : onlineFallback;
		if (effective.isEmpty()) {
			return null;
		}
		return random.pick(effective);
	}

	/** ByteBuddy 具体类代理静态委托拦截器（支持缓存代理类并向 handler 传递真实代理实例 {@code self}） */
	public static final class ByteBuddyRpcBridge {

		private ByteBuddyRpcBridge() {
		}

		/**
		 * 拦截非 Object 公开方法并转发至对应代理实例绑定的仿真 RPC 处理器。
		 *
		 * @param self 当前具体类代理实例
		 * @param handler 代理实例绑定的调用分发器
		 * @param method 被拦截方法
		 * @param args 方法实参
		 * @return 仿真代理返回值
		 * @throws Throwable 远端或仿真异常
		 */
		@RuntimeType
		public static Object intercept(
				@This Object self,
				@FieldValue("dstProxyHandler") InvocationHandler handler,
				@Origin Method method,
				@AllArguments Object[] args) throws Throwable {
			return handler.invoke(self, method, args);
		}
	}

	@SuppressWarnings("unchecked")
	private <T> T instantiateProxy(Class<T> clazz, InvocationHandler handler) {
		if (clazz.isInterface()) {
			return (T) Proxy.newProxyInstance(clazz.getClassLoader(), new Class<?>[] { clazz }, handler);
		}
		try {
			Class<?> proxyClass = BYTEBUDDY_SUBCLASS_CACHE.computeIfAbsent(clazz, this::buildByteBuddySubclass);
			Object instance = proxyClass.getDeclaredConstructor().newInstance();
			((DstProxyHandlerHolder) instance).setDstProxyHandler(handler);
			return (T) instance;
		} catch (Exception e) {
			log.error("DST 构造 ByteBuddy 类代理失败 class={}", clazz.getName(), e);
			throw new IllegalStateException("Failed to create DST ByteBuddy proxy for " + clazz.getName(), e);
		}
	}

	private Class<?> buildByteBuddySubclass(Class<?> clazz) {
		return new ByteBuddy()
				.subclass(clazz)
				.defineField("dstProxyHandler", InvocationHandler.class, Visibility.PRIVATE)
				.implement(DstProxyHandlerHolder.class)
				.method(ElementMatchers.named("setDstProxyHandler"))
				.intercept(FieldAccessor.ofField("dstProxyHandler"))
				.method(ElementMatchers.isPublic()
						.and(ElementMatchers.not(ElementMatchers.isStatic()))
						.and(ElementMatchers.not(ElementMatchers.isFinal()))
						.and(ElementMatchers.not(ElementMatchers.isDeclaredBy(Object.class))
								.or(ElementMatchers.named("hashCode").and(ElementMatchers.takesArguments(0)))
								.or(ElementMatchers.named("equals").and(ElementMatchers.takesArguments(Object.class)))
								.or(ElementMatchers.named("toString").and(ElementMatchers.takesArguments(0))))
						.and(ElementMatchers.not(ElementMatchers.isDeclaredBy(DstProxyHandlerHolder.class)))
						.and(ElementMatchers.not(ElementMatchers.isSynthetic()))
						.and(ElementMatchers.not(ElementMatchers.isBridge())))
				.intercept(MethodDelegation.to(ByteBuddyRpcBridge.class))
				.make()
				.load(clazz.getClassLoader(), ClassLoadingStrategy.Default.INJECTION)
				.getLoaded();
	}
}
