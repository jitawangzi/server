package cn.game.games.core.dst;

/**
 * 节点“拔电源”断电崩溃仿真副作用切点枚举。
 */
public enum PowerLossCutPoint {
	/** 扣费完成后、尚未发奖与落库 */
	AFTER_DEDUCT,
	/** 发奖完成后、尚未保存主表 */
	AFTER_REWARD,
	/** 主表快照已写入暂存区、尚未提交确认 */
	BEFORE_MAIN_SAVE,
	/** 主表已提交确认、独立表 DAO 写入尚未落盘 */
	BEFORE_STANDALONE_DAO,
	/** 主表与独立表均已提交确认、协议回包尚未发出 */
	AFTER_COMMIT_BEFORE_RESPONSE
}
