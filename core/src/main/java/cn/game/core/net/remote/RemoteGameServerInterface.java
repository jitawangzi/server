package cn.game.core.net.remote;

/**
 * Game 服务器提供给其他服务器（如 Login、GMT）调用的基础远程接口。
 */
public interface RemoteGameServerInterface extends RemoteServerInterface {

	boolean addResources(long playerId, int id, int value);

	boolean delResources(long playerId, int id, int value);

	boolean alive();

	void shutdown();

	ServerStatus status();
}
