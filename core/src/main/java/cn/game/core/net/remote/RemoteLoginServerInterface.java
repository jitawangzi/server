package cn.game.core.net.remote;

/**
 * Login 服务器提供给其他服务器（如 Game）调用的远程同步接口。
 */
public interface RemoteLoginServerInterface extends RemoteProxy {

	boolean isAvailable();

	/**
	 * 检查 sessionId 是否有效。
	 *
	 * @param passportSessionId 登录会话标识
	 * @return 有效的 uid
	 */
	long getUid(String passportSessionId);

	/**
	 * 测试使用，获取 uid，没有则添加。
	 *
	 * @param name 账号名
	 * @return 账号 uid
	 */
	long getUidByName(String name);

	/**
	 * 同步更新玩家最近登录区服角色摘要。
	 *
	 * @param serverId 逻辑区服 ID
	 * @param userId 账号 UID
	 * @param playerId 角色 ID
	 * @param name 角色名
	 * @param level 角色等级
	 * @return true 表示更新成功
	 */
	boolean updateUserServer(String serverId, long userId, long playerId, String name, int level);
}
