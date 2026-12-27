package cn.game.games.core.dst;

/**
 * 确定性仿真调度器在检测到虚拟死锁、最大事件步数越界或最大虚拟时间越界时抛出的 Fail-Closed 异常。
 * 强制携带当前仿真种子、虚拟时间与挂起等待点摘要，杜绝测试线程永久挂死。
 */
public final class DeterministicDeadlockException extends RuntimeException {

	/** 序列化版本号 */
	private static final long serialVersionUID = 1L;

	/** 故障分类码（VIRTUAL_DEADLOCK / MAX_STEPS_EXCEEDED / MAX_VIRTUAL_TIME_EXCEEDED） */
	private final String reasonCode;
	/** 复现种子 */
	private final long seed;
	/** 中止时的虚拟毫秒时间 */
	private final long virtualTimeMs;
	/** 已执行的离散事件步数 */
	private final int stepsExecuted;

	/**
	 * 构造确定性死锁/越界异常。
	 *
	 * @param reasonCode 故障分类码
	 * @param seed 复现种子
	 * @param virtualTimeMs 当前虚拟时间
	 * @param stepsExecuted 已执行步数
	 * @param detail 挂起等待点与调度状态摘要
	 */
	public DeterministicDeadlockException(
			String reasonCode,
			long seed,
			long virtualTimeMs,
			int stepsExecuted,
			String detail) {
		super(reasonCode + " seed=" + seed + " virtualTimeMs=" + virtualTimeMs
				+ " steps=" + stepsExecuted + " detail=" + detail);
		this.reasonCode = reasonCode;
		this.seed = seed;
		this.virtualTimeMs = virtualTimeMs;
		this.stepsExecuted = stepsExecuted;
	}

	/**
	 * 获取故障分类码。
	 *
	 * @return 故障分类码
	 */
	public String getReasonCode() {
		return reasonCode;
	}

	/**
	 * 获取复现种子。
	 *
	 * @return 64 位种子
	 */
	public long getSeed() {
		return seed;
	}

	/**
	 * 获取中止时的虚拟毫秒时间。
	 *
	 * @return 虚拟毫秒时间
	 */
	public long getVirtualTimeMs() {
		return virtualTimeMs;
	}

	/**
	 * 获取已执行步数。
	 *
	 * @return 已执行步数
	 */
	public int getStepsExecuted() {
		return stepsExecuted;
	}
}
