package cn.game.games.net.game.helper;

import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;

/**
 * 面向测试层的 {@link PlayerDataSnapshot#capture(Player)} 受控包级桥接器。
 * 在零修改生产类可见性且避免反射的前提下，供三态视图与模块不变量测试套件触发真实快照封存前置门禁。
 */
public final class PlayerDataSnapshotTestBridge {

	private PlayerDataSnapshotTestBridge() {
	}

	/**
	 * 转发调用包级私有 {@link PlayerDataSnapshot#capture(Player)}。
	 *
	 * @param player 目标玩家实例
	 * @return 封存完成的快照 {@link PlayerData}
	 */
	public static PlayerData capture(Player player) {
		return PlayerDataSnapshot.capture(player);
	}
}
