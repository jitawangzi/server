package cn.game.games.core.dst;

/**
 * 确定性仿真混沌故障类别枚举。
 */
public enum ChaosFaultKind {
	/** 异步等待挂起窗口插入同玩家并发重入请求 */
	AWAIT_REENTRANT_REQUEST,
	/** 异步等待挂起窗口推进虚拟时钟跨 00:00 自然日并触发 NewDay */
	AWAIT_MIDNIGHT_NEW_DAY,
	/** 异步等待挂起窗口推进虚拟时钟跨 05:00 业务日并触发 NewDay5 */
	AWAIT_BUSINESS_NEW_DAY5,
	/** 异步等待挂起窗口触发后台保存快照捕获 */
	AWAIT_BACKGROUND_SAVE,
	/** 异步等待挂起窗口触发断线重登 */
	AWAIT_DISCONNECT_RELOGIN,
	/** 跨服 RPC 可控虚拟网络延迟 */
	RPC_DELAY,
	/** 跨服 RPC 乱序到达 */
	RPC_REORDER,
	/** 跨服 RPC 网络分区丢包 */
	RPC_DROP_PARTITION,
	/** 跨服 RPC 远端真实提交落盘但调用方收到 TimeoutException */
	RPC_COMMITTED_BUT_TIMEOUT,
	/** 分布式锁竞争延迟或争抢失败 */
	LOCK_CONTENTION,
	/** 分布式锁因虚拟时间推进触发租约过期 */
	LOCK_LEASE_EXPIRY,
	/** 副作用切点强制节点断电崩溃 */
	POWER_LOSS_CUTPOINT
}
