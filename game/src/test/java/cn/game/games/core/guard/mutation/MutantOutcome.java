package cn.game.games.core.guard.mutation;

/**
 * 单个字节码变异点的实测结果。
 *
 * @param point 变异点定义
 * @param status 变异检出终态
 * @param killingProbeName 杀死该变异的测试探针标识（存活时为空字符串）
 * @param diagnosticSummary 失败异常或存活说明摘要
 * @param killedByArchGuard 是否由第一阶段运行时架构守卫（{@code ArchitectureInvariantError}）协同拦截杀死
 * @param durationMillis 本变异点执行耗时（毫秒）
 */
public record MutantOutcome(
		MutationPoint point,
		MutationStatus status,
		String killingProbeName,
		String diagnosticSummary,
		boolean killedByArchGuard,
		long durationMillis) {
}
