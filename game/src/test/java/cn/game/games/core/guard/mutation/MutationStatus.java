package cn.game.games.core.guard.mutation;

/**
 * 单个字节码变异点的测试反证终态。
 */
public enum MutationStatus {

	/**
	 * 变异被测试断言、预期外异常或第一阶段运行时架构不变量（{@code ArchitectureInvariantError}）成功捕获杀死。
	 */
	KILLED,

	/**
	 * 变异引发死循环或阻塞超出单变异时间预算，被 {@link MutationExecutionWatchdog} 主动熔断检出。
	 */
	TIMED_OUT,

	/**
	 * 变异激活后所有关联测试与验收用例均静默绿灯通过，代表测试套件存在断言盲区。
	 */
	SURVIVED;

	/**
	 * 判断该变异是否已被测试体系检出（杀死或超时熔断均计为已检出）。
	 *
	 * @return true 表示未存活
	 */
	public boolean isDetected() {
		return this == KILLED || this == TIMED_OUT;
	}
}
