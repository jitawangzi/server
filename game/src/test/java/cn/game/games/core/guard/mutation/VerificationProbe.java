package cn.game.games.core.guard.mutation;

/**
 * 变异反证测试探针接口。
 * 封装针对被测业务目标类的 JUnit 5 测试集或进程内双轨验收套件（{@code ModuleAcceptanceEngine}）执行逻辑。
 */
public interface VerificationProbe {

	/**
	 * 获取探针的可读名称（用于报告与基线失败诊断）。
	 *
	 * @return 探针标识名
	 */
	String getProbeName();

	/**
	 * 执行一次完整或首败短路的验证探针。
	 *
	 * @return 探针运行结果（包含已执行断言单元数及首个失败异常）
	 */
	ProbeExecutionResult execute();

	/**
	 * 探针单次运行结果。
	 *
	 * @param executedCases 实际执行的测试方法或验收用例数量
	 * @param passed 是否全部通过
	 * @param failingCaseName 首个失败的子用例名（全部通过时为空字符串）
	 * @param failureThrowable 首个失败抛出的异常或错误（全部通过时为 null）
	 */
	record ProbeExecutionResult(
			int executedCases,
			boolean passed,
			String failingCaseName,
			Throwable failureThrowable) {

		/**
		 * 构造通过结果。
		 *
		 * @param executedCases 实际运行用例数
		 * @return 通过态结果
		 */
		public static ProbeExecutionResult success(int executedCases) {
			return new ProbeExecutionResult(executedCases, true, "", null);
		}

		/**
		 * 构造失败结果。
		 *
		 * @param executedCases 截止首败已运行的用例数
		 * @param failingCaseName 失败子用例名
		 * @param failureThrowable 失败异常
		 * @return 失败态结果
		 */
		public static ProbeExecutionResult failure(int executedCases, String failingCaseName, Throwable failureThrowable) {
			return new ProbeExecutionResult(executedCases, false, failingCaseName, failureThrowable);
		}
	}
}
