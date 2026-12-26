package cn.game.games.core.guard.mutation;

import java.util.List;
import java.util.Set;

/**
 * 内存热变异反证门禁配置。
 *
 * @param targetClasses 待实施字节码变异的业务目标类列表（严禁为空）
 * @param probe 执行断言校验的测试/验收探针
 * @param allowedTargetMethods 可选的目标类方法名白名单（为空表示扫描全部合规业务方法）
 * @param enabledOperators 启用的变异算子集合（为空表示启用全部 8 类算子）
 * @param minMutationScore 最低允许总变异杀死率（取值范围 {@code (0.0, 1.0]}，推荐默认 {@code 0.80}）
 * @param enforceZeroCriticalSurvivors 是否强制高危游戏领域变异算子（{@code CRITICAL}）零存活
 * @param perMutantTimeoutMillis 单个变异点的死循环看门狗超时预算（毫秒，范围 {@code [50, 600000]}，默认 {@code 2500ms}）
 * @param maxMutantsPerClass 单类最大变异点采样上限（{@code 0} 表示不限制全量遍历；注意 {@code CRITICAL} 算子始终全量保留，不受该采样预算截断）
 * @param failOnZeroMutants 当目标类未发现任何可变异指令时是否按 Fail-Closed 报错阻断
 * @param maxTimedOutRatio 当变异总数达到阈值时允许的最大 {@code TIMED_OUT} 占比上限（默认 {@code 0.50}，防超时预算过短导致假绿）
 */
public record MutationGateConfig(
		List<Class<?>> targetClasses,
		VerificationProbe probe,
		Set<String> allowedTargetMethods,
		Set<MutationOperator> enabledOperators,
		double minMutationScore,
		boolean enforceZeroCriticalSurvivors,
		long perMutantTimeoutMillis,
		int maxMutantsPerClass,
		boolean failOnZeroMutants,
		double maxTimedOutRatio) {

	/** 默认允许的最大超时变异占比上限（50%），避免全量超时仍因计入分子拿 100% 假绿。 */
	public static final double DEFAULT_MAX_TIMED_OUT_RATIO = 0.50;
	/** 单变异点允许设置的最大看门狗超时上限（10 分钟），防止超大毫秒值转纳秒溢出致看门狗失效（P1-7）。 */
	public static final long MAX_PER_MUTANT_TIMEOUT_MILLIS = 600_000L;

	/**
	 * 兼容 9 参构造器，默认启用 {@link #DEFAULT_MAX_TIMED_OUT_RATIO} 超时占比上限。
	 */
	public MutationGateConfig(
			List<Class<?>> targetClasses,
			VerificationProbe probe,
			Set<String> allowedTargetMethods,
			Set<MutationOperator> enabledOperators,
			double minMutationScore,
			boolean enforceZeroCriticalSurvivors,
			long perMutantTimeoutMillis,
			int maxMutantsPerClass,
			boolean failOnZeroMutants) {
		this(
				targetClasses,
				probe,
				allowedTargetMethods,
				enabledOperators,
				minMutationScore,
				enforceZeroCriticalSurvivors,
				perMutantTimeoutMillis,
				maxMutantsPerClass,
				failOnZeroMutants,
				DEFAULT_MAX_TIMED_OUT_RATIO);
	}

	/**
	 * 校验配置参数合法性。
	 */
	public MutationGateConfig {
		if (targetClasses == null || targetClasses.isEmpty()) {
			throw new IllegalArgumentException("targetClasses 不能为空");
		}
		if (probe == null) {
			throw new IllegalArgumentException("VerificationProbe 不能为空");
		}
		if (!Double.isFinite(minMutationScore) || minMutationScore <= 0.0 || minMutationScore > 1.0) {
			throw new IllegalArgumentException("minMutationScore 必须为位于 (0.0, 1.0] 区间的有限数值: " + minMutationScore);
		}
		if (!Double.isFinite(maxTimedOutRatio) || maxTimedOutRatio <= 0.0 || maxTimedOutRatio > 1.0) {
			throw new IllegalArgumentException("maxTimedOutRatio 必须为位于 (0.0, 1.0] 区间的有限数值: " + maxTimedOutRatio);
		}
		if (perMutantTimeoutMillis < 50L || perMutantTimeoutMillis > MAX_PER_MUTANT_TIMEOUT_MILLIS) {
			throw new IllegalArgumentException(
					"perMutantTimeoutMillis 必须位于 [50, " + MAX_PER_MUTANT_TIMEOUT_MILLIS + "] 毫秒区间: " + perMutantTimeoutMillis);
		}
		if (maxMutantsPerClass < 0) {
			throw new IllegalArgumentException("maxMutantsPerClass 不能为负数（0 表示不限）: " + maxMutantsPerClass);
		}
		targetClasses = List.copyOf(targetClasses);
		allowedTargetMethods = allowedTargetMethods == null ? Set.of() : Set.copyOf(allowedTargetMethods);
		enabledOperators = (enabledOperators == null || enabledOperators.isEmpty())
				? Set.of(MutationOperator.values())
				: Set.copyOf(enabledOperators);
	}

	/**
	 * 构建标准默认门禁配置（80% 总杀死率阈值 + 高危游戏领域算子零存活 + 空变异 Fail-Closed + 50% 超时占比上限）。
	 *
	 * @param targetClasses 被测业务目标类
	 * @param probe 验证探针
	 * @return 默认门禁配置
	 */
	public static MutationGateConfig defaultGate(List<Class<?>> targetClasses, VerificationProbe probe) {
		return new MutationGateConfig(
				targetClasses,
				probe,
				Set.of(),
				Set.of(MutationOperator.values()),
				0.80,
				true,
				2500L,
				0,
				true,
				DEFAULT_MAX_TIMED_OUT_RATIO);
	}
}
