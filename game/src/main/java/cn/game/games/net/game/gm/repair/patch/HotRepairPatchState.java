package cn.game.games.net.game.gm.repair.patch;

/**
 * 热补丁包生命周期状态机：ACTIVE -&gt; DRAINING -&gt; UNLOADED
 *
 * @author shuyongqiang
 */
public enum HotRepairPatchState {

	/** 活跃可调度状态 */
	ACTIVE,

	/** 排空卸载中：已摘除路由拒绝新执行与同名重载，等待在途执行归零后异步关闭 ClassLoader */
	DRAINING,

	/** 已彻底关闭 ClassLoader 并清理暂存 JAR */
	UNLOADED
}
