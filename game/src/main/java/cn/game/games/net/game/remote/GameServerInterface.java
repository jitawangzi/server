package cn.game.games.net.game.remote;

import java.util.List;

import cn.game.core.net.remote.RemoteGameServerInterface;
import cn.game.games.cache.entity.EquiptowerHelp;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.game.module.award.Goods;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;

/**
 * GameServer提供给其他服务器（Game、Cross）调用的接口
 * 2020年11月30日 上午10:35:37
 * @author SYQ
 */
public interface GameServerInterface extends RemoteGameServerInterface {

	public boolean addFriend(long playerId, long friendId, String serverId);

	/** 
	 * 发邮件
	 * @param receiverId
	 * @param mailId
	 * @param contentArguments
	 * @param sender
	 * @param title
	 * @param content
	 * @param type
	 * @param attachmentList
	 * @param notify
	 * @return
	 */
	public Future<@Nullable Object> addMail(long receiverId, int mailId, Object[] contentArguments, String sender, String title, String content, int type, List<Goods> attachmentList,
			boolean notify);

	public void notifyAddForbidAccount(List<Long> pids, String reason, String timer );
	public void notifyDelForbidAccount(List<Long> pids );
	public void addGlobalGmMail(int mailId);

	void delGlobalGmMail(int mailId);

	/** 
	 * 改名
	 * @param playerId
	 * @param name
	 * @return
	 */
	public Future<?> rename(long playerId, String name);

	public Future<Void> addEquipTowerHelp(long playerId, EquiptowerHelp help);
	
	public Future<SimplePlayer> getSimplePlayer(long playerId);

	/**
	 * 跨服点对点转发在线玩家受控具名修数（返回 GmResult 序列化 JSON 规避跨节点集合序列化兼容问题）
	 *
	 * @param repairId 具名修数算子 ID
	 * @param playerId 目标玩家 ID
	 * @param paramsJson 修数入参 JSON
	 * @param reason 修数原因
	 * @param dryRun 是否演练模式
	 * @param operator 认证操作人标识
	 * @param kickAfterRepair 在线真实修数落盘后是否安全踢下线促重登
	 * @param traceId 链路追踪 ID
	 * @return 序列化后的 GmResult JSON 字符串
	 */
	public Future<String> executeOpsRepair(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId);

	/**
	 * 跨服点对点转发在线玩家热补丁修数算子（携带并强制校验 expectedPatchSha256）
	 *
	 * @param repairId 补丁算子 ID
	 * @param playerId 目标玩家 ID
	 * @param paramsJson 修数入参 JSON
	 * @param reason 修数原因
	 * @param dryRun 是否演练模式
	 * @param operator 认证操作人标识
	 * @param kickAfterRepair 在线真实修数落盘后是否安全踢下线促重登
	 * @param traceId 链路追踪 ID
	 * @param expectedPatchSha256 预期热补丁 SHA-256 摘要
	 * @return 序列化后的 GmResult JSON 字符串
	 */
	public Future<String> executeOpsRepairWithPatch(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId, String expectedPatchSha256);

	/**
	 * 集群点对点下发：目标节点在虚拟线程异步校验并加载本地受控目录中的预编译热补丁 JAR（绝不阻塞 0 号邮箱）
	 *
	 * @param jarFileName JAR 文件名
	 * @param expectedSha256 预期 64 位小写 SHA-256
	 * @param operator 操作人标识
	 * @param traceId 链路追踪 ID
	 * @return 节点加载结果 JSON 字符串
	 */
	public Future<String> loadOpsRepairPatch(String jarFileName, String expectedSha256, String operator, String traceId);

	/**
	 * 集群点对点下发：目标节点原子切换补丁至 DRAINING 并触发异步排空关闭（毫秒级非阻塞返回）
	 *
	 * @param patchIdOrSha256 patchId 或完整 SHA-256
	 * @param operator 操作人标识
	 * @param traceId 链路追踪 ID
	 * @return 节点排空结果 JSON 字符串
	 */
	public Future<String> unloadOpsRepairPatch(String patchIdOrSha256, String operator, String traceId);

	/**
	 * 集群点对点查询：返回本节点内存中的热补丁状态快照 JSON
	 *
	 * @return 节点补丁状态快照 JSON 字符串
	 */
	public Future<String> listOpsRepairPatches();

}
