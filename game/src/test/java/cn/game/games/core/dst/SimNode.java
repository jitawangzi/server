package cn.game.games.core.dst;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import cn.game.util.ServerType;

/**
 * 单 JVM 确定性仿真集群中的逻辑服务节点（Login / Game / Cross）。
 * 隔离持有节点自身在线状态、启动代次、本地易失内存状态及注册的 RPC 服务实现；
 * 触发断电崩溃时节点易失内存整体销毁，仅允许从 {@link SimulatedDB} 已提交持久层冷重载。
 */
public final class SimNode {

	/** 节点唯一标识（对应 serverId） */
	private final String nodeId;
	/** 节点服务类型 */
	private final ServerType serverType;
	/** 节点当前是否在线 */
	private boolean online = true;
	/** 节点重启代次（每次断电冷启单调递增） */
	private int bootEpoch = 1;
	/** 节点本地易失状态（断电崩溃时全部清空） */
	private final Map<String, Object> volatileMemory = new LinkedHashMap<>();
	/** 节点对外暴露的 RPC 服务实现注册表 */
	private final Map<Class<?>, Object> rpcServices = new HashMap<>();

	/**
	 * 构造仿真逻辑节点。
	 *
	 * @param nodeId 节点唯一标识
	 * @param serverType 节点服务类型
	 */
	public SimNode(String nodeId, ServerType serverType) {
		if (nodeId == null || nodeId.isBlank()) {
			throw new IllegalArgumentException("nodeId must not be blank");
		}
		this.nodeId = nodeId;
		this.serverType = Objects.requireNonNull(serverType, "serverType must not be null");
	}

	/** @return 节点唯一标识 */
	public String nodeId() {
		return nodeId;
	}

	/** @return 节点服务类型 */
	public ServerType serverType() {
		return serverType;
	}

	/** @return 是否在线 */
	public boolean isOnline() {
		return online;
	}

	/** @return 当前冷启动代次 */
	public int bootEpoch() {
		return bootEpoch;
	}

	/**
	 * 设置节点在线状态。
	 *
	 * @param online {@code true} 表示在线，{@code false} 表示离线/崩溃
	 */
	public void setOnline(boolean online) {
		this.online = online;
	}

	/**
	 * 注册该节点托管的 RPC 服务实现实例。
	 *
	 * @param serviceType 服务接口或类型
	 * @param implementation 服务实现对象
	 * @param <T> 服务类型
	 */
	public <T> void registerService(Class<T> serviceType, T implementation) {
		Objects.requireNonNull(serviceType, "serviceType must not be null");
		Objects.requireNonNull(implementation, "implementation must not be null");
		rpcServices.put(serviceType, implementation);
	}

	/**
	 * 获取该节点托管的指定 RPC 服务实现。
	 *
	 * @param serviceType 服务接口或类型
	 * @param <T> 服务类型
	 * @return 服务实现对象或 {@code null}
	 */
	@SuppressWarnings("unchecked")
	public <T> T getService(Class<T> serviceType) {
		return (T) rpcServices.get(serviceType);
	}

	/**
	 * 写入节点易失内存键值（仅存活至下次崩溃前）。
	 *
	 * @param key 键
	 * @param value 值
	 */
	public void putMemory(String key, Object value) {
		volatileMemory.put(key, value);
	}

	/**
	 * 读取节点易失内存键值。
	 *
	 * @param key 键
	 * @param <T> 值类型
	 * @return 值或 {@code null}
	 */
	@SuppressWarnings("unchecked")
	public <T> T getMemory(String key) {
		return (T) volatileMemory.get(key);
	}

	/**
	 * 仅销毁节点全部易失内存并递增启动代次（保持离线态，待失败回调派发完成后再显式恢复在线）。
	 */
	public void wipeMemoryAndAdvanceEpoch() {
		volatileMemory.clear();
		bootEpoch++;
	}

	/**
	 * 执行断电清空并冷启动：销毁节点全部易失内存，递增启动代次并恢复在线。
	 */
	public void wipeMemoryAndColdBoot() {
		wipeMemoryAndAdvanceEpoch();
		online = true;
	}
}
