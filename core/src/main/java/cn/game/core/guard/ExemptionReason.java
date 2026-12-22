package cn.game.core.guard;

/**
 * 邮箱串行域访问守卫的受控豁免场景枚举。
 * 仅覆盖框架自身必需的跨线程初始化、保存快照与管理探查生命周期，业务代码不得借用豁免绕过串行域约束。
 */
public enum ExemptionReason {
	/** 玩家模块初始化与从数据库反序列化装载阶段 */
	INIT_AND_LOAD,
	/** 异步落库保存快照与只读概要对象采集阶段 */
	SAVE_SNAPSHOT,
	/** GM 控制台与运行时状态只读探查阶段 */
	GM_AND_INSPECT
}
