package cn.game.games.core.guard.mutation;

/**
 * 供验证死循环看门狗（{@link MutationExecutionWatchdog}）毫秒级自毁与字节码恢复的步进循环样本。
 * 当循环内的 {@code iinc +1} 被篡改为 {@code iinc -1} 时，在正数输入下将产生真实紧凑 CPU 死循环。
 */
public class SampleLoopCalculator {

	/**
	 * 执行受控步进累加。
	 *
	 * @param targetSteps 目标步数（正整数）
	 * @return 实际完成步数
	 */
	public static int countToTarget(int targetSteps) {
		int cursor = 0;
		while (cursor < targetSteps) {
			cursor++;
		}
		return cursor;
	}

	/**
	 * 空业务方法样本类，供测试零变异点 Fail-Closed 保护。
	 */
	public static final class EmptyNoOpTarget {
		private int id;

		public int getId() {
			return id;
		}
	}
}
