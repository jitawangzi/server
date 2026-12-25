package cn.game.games.core.guard.mutation;

/**
 * 不可变的单点字节码变异位置描述符。
 * 通过目标方法描述符与方法内候选变异序号唯一定位，不受外部行号空白调整影响。
 *
 * @param mutantId 全局唯一稳定变异点编号
 * @param targetClassName 目标类全限定名（点分隔）
 * @param targetInternalName 目标类 JVM 内部名（斜杠分隔）
 * @param methodName 所属方法名
 * @param methodDescriptor 所属方法 JVM 描述符
 * @param lineNumber 源码行号（无行号表时为 -1）
 * @param operator 变异算子类型
 * @param candidateOrdinalInMethod 该方法内可变异候选点的确定性递增序号
 * @param originalSummary 原始字节码指令摘要（供内部审计留痕）
 * @param mutatedSummary 变异后字节码动作摘要（供内部审计留痕）
 * @param blindSpotHint 面向净室测试补强的脱敏契约诊断提示
 */
public record MutationPoint(
		String mutantId,
		String targetClassName,
		String targetInternalName,
		String methodName,
		String methodDescriptor,
		int lineNumber,
		MutationOperator operator,
		int candidateOrdinalInMethod,
		String originalSummary,
		String mutatedSummary,
		String blindSpotHint) {
}
