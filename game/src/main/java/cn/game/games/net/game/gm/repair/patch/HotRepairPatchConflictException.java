package cn.game.games.net.game.gm.repair.patch;

/**
 * 热补丁集群协调器单飞互斥冲突异常（HTTP 层映射 409 Conflict）。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchConflictException extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public HotRepairPatchConflictException(String message) {
		super(message);
	}
}
