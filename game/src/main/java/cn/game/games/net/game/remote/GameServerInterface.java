package cn.game.games.net.game.remote;

import java.util.List;

import cn.game.core.net.remote.RemoteGameServerInterface;
import cn.game.games.cache.entity.EquiptowerHelp;
import cn.game.games.core.SimplePlayer;
import cn.game.games.net.game.module.award.Goods;
import io.vertx.core.Future;

/**
 * GameServer 提供给其他服务器（Game、Cross）调用的远程接口。
 * <ul>
 *   <li>常规玩家与业务调用统一采用同步方法签名（在虚拟线程中透明调用，跨玩家通知在目标节点内部单向投递进玩家邮箱以避免互锁）；</li>
 *   <li>集群多节点并发扇出（Fan-out）的 GM 热修/字节码热更管理接口保留 {@link Future} 以支持全服并行聚合。</li>
 * </ul>
 */
public interface GameServerInterface extends RemoteGameServerInterface {

	boolean addFriend(long playerId, long friendId, String serverId);

	/**
	 * 投递邮件至目标玩家（在线走玩家邮箱写内存并投入有序异步 DAO 队列，离线等待有序 DAO 落盘）。
	 *
	 * @param receiverId 接收者玩家 ID
	 * @param mailId 邮件配置 ID
	 * @param contentArguments 文本参数
	 * @param sender 发件人
	 * @param title 标题
	 * @param content 正文
	 * @param type 邮件类型
	 * @param attachmentList 附件列表
	 * @param notify 是否在线推送红点/新邮件通知
	 * @return true 表示投递成功
	 */
	boolean addMail(long receiverId, int mailId, Object[] contentArguments, String sender, String title, String content, int type,
			List<Goods> attachmentList, boolean notify);

	void notifyAddForbidAccount(List<Long> pids, String reason, String timer);

	void notifyDelForbidAccount(List<Long> pids);

	void addGlobalGmMail(int mailId);

	void delGlobalGmMail(int mailId);

	/**
	 * 同步校验并修改玩家角色名（失败抛出 {@code LogicException}）。
	 *
	 * @param playerId 玩家 ID
	 * @param name 新角色名
	 * @return true 表示改名成功
	 */
	boolean rename(long playerId, String name);

	/**
	 * 向在线玩家投递装备塔助战奖励通知（内部异步入队目标玩家邮箱，不跨玩家邮箱阻塞等待）。
	 *
	 * @param playerId 目标玩家 ID
	 * @param help 助战记录
	 */
	void addEquipTowerHelp(long playerId, EquiptowerHelp help);

	/**
	 * 同步获取目标在线玩家的简要信息快照。
	 *
	 * @param playerId 玩家 ID
	 * @return 玩家简要信息
	 */
	SimplePlayer getSimplePlayer(long playerId);

	Future<String> executeOpsRepair(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId);

	Future<String> executeOpsRepairWithPatch(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId, String expectedPatchSha256);

	Future<String> loadOpsRepairPatch(String jarFileName, String expectedSha256, String operator, String traceId);

	Future<String> unloadOpsRepairPatch(String patchIdOrSha256, String operator, String traceId);

	Future<String> listOpsRepairPatches();

	Future<String> screenOnlinePlayers(String filterJson, String traceId);

	Future<String> loadOpsRepairPatchFromArtifact(String artifactKey, String artifactName,
			String expectedSha256, String operator, String traceId);

	Future<String> dryRunCodeHotUpdate(String requestJson);

	Future<String> applyCodeHotUpdate(String requestJson);

	Future<String> rollbackCodeHotUpdate(String requestJson);

	Future<String> queryCodeHotUpdateStatus();
}
