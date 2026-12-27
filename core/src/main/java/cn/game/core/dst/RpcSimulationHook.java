package cn.game.core.dst;

import java.util.List;

import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.net.rpc.CallType;
import cn.game.util.ServerType;

/**
 * 跨服与跨节点 RPC 代理的非生产确定性仿真 SPI。
 * 统一接管单 JVM 多节点仿真下的调用方节点身份、对象路由查询与代理构造，
 * 避免测试环境下误走本地单例回退或依赖真实 Vert.x 集群。
 */
public interface RpcSimulationHook {

	/**
	 * 获取当前线程（经 {@link ScopedValue} 绑定）所处仿真节点的 serverId。
	 *
	 * @return 当前调用方节点 serverId，未显式绑定时可返回默认仿真节点或 {@code null}
	 */
	String currentCallerServerId();

	/**
	 * 在仿真路由表中解析分布式对象所属的目标节点 serverId（替代 {@code IdCache.getServerId}）。
	 *
	 * @param type 分布式对象类型
	 * @param targetId 对象唯一标识
	 * @return 目标节点 serverId，不存在路由时返回 {@code null}
	 */
	String resolveObjectServerId(DistributedObjectType type, long targetId);

	/**
	 * 构造指向单 JVM 仿真传输层的远程服务代理（支持接口代理与具体类代理）。
	 *
	 * @param clazz 服务接口或类
	 * @param callType 调用类型
	 * @param serverId 目标节点 ID（负载均衡时可为空）
	 * @param serverType 目标服务类型
	 * @param objectId 远端路由实体 ID
	 * @param <T> 代理类型
	 * @return 仿真代理实例；{@code ServerHelper} 调用链直接返回该结果（严禁返回 {@code null} 静默回退本地单例），仅 {@code RpcFactory#getImpl} 在返回 {@code null} 时回退默认代理构造
	 */
	<T> T resolveProxy(Class<T> clazz, CallType callType, String serverId, ServerType serverType, long objectId);

	/**
	 * 获取指定服务类型下全部仿真节点的点对点代理列表（替代 {@code ActiveServerListManager}）。
	 *
	 * @param serverType 目标服务类型
	 * @param clazz 服务接口或类
	 * @param <T> 代理类型
	 * @return 所有在线仿真节点代理列表
	 */
	<T> List<T> resolveAllProxies(ServerType serverType, Class<T> clazz);
}
