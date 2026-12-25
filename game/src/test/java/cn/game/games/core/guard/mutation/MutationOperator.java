package cn.game.games.core.guard.mutation;

/**
 * 双层字节码变异算子枚举（对齐 Pitest 核心算子 + 游戏服务端高危副作用靶向算子）。
 * 每个算子负责生成面向双盲净室测试补强的脱敏契约盲区提示，避免向测试生成侧泄露实现源码。
 */
public enum MutationOperator {

	/**
	 * 条件比较边界翻转（{@code <} 与 {@code <=}、{@code >} 与 {@code >=} 互换）。
	 */
	CONDITIONALS_BOUNDARY(
			MutationSeverity.STANDARD,
			"条件边界比较被做差一翻转仍未失败，请核对设计契约 STM-*/INV-* 补充精确等于上限/阈值/时间边界的临界值断言"),

	/**
	 * 条件分支极性取反（相等与不等、空与非空、布尔真假分支反转）。
	 */
	NEGATE_CONDITIONALS(
			MutationSeverity.STANDARD,
			"条件判定分支被反转后测试仍全绿，请核对设计契约 STM-* 状态转换矩阵补齐正向与反向前置条件断言"),

	/**
	 * 算术与局部变量步进运算篡改（加减互换、乘改加、位与或互换、自增步进正负翻转）。
	 */
	MATH_AND_INCREMENTS(
			MutationSeverity.STANDARD,
			"数值公式或计数步进被篡改后仍通过，请核对设计契约 INV-* 守恒不变量补充精确资源净额或累计计数值断言"),

	/**
	 * 布尔或整型/长整型业务方法返回值篡改。
	 */
	RETURN_VALUES(
			MutationSeverity.STANDARD,
			"方法返回值被篡改后未触发断言失败，请核对调用链上的状态结果或响应字段断言"),

	/**
	 * 游戏服高危算子：剥离资源/货币/支付扣除调用并伪造扣费成功。
	 */
	GAME_COST_DEDUCTION_REMOVAL(
			MutationSeverity.CRITICAL,
			"[高危盲区] 剥离资源扣费/支付调用后测试依然通过！请按契约 INV-* 补充扣费前后资产余额或 assertResourceDelta 负向扣减净额断言"),

	/**
	 * 游戏服高危算子：剥离奖励/道具发放调用并返回空奖励列表。
	 */
	GAME_REWARD_GRANT_REMOVAL(
			MutationSeverity.CRITICAL,
			"[高危盲区] 剥离奖励发放调用后测试依然通过！请按契约 INV-* 补充实际入账资源增量、背包道具或回包 RewardInfo 断言"),

	/**
	 * 游戏服高危算子：剥离 {@code player.fail(ErrorMsgEnum...)} 业务拦截守卫。
	 */
	GAME_GUARD_FAIL_REMOVAL(
			MutationSeverity.CRITICAL,
			"[高危盲区] 剥离业务错误码拦截守卫后测试依然通过！请按契约 STM-* 反例行补充对应非法参数/余额不足/超限场景的错误码断言"),

	/**
	 * 游戏服高危算子：剥离 {@code DAO} 落库、跨天周期重置或 {@code BasePlayerModule} 持久化业务字段写入。
	 */
	GAME_PERSISTENCE_AND_RESET_REMOVAL(
			MutationSeverity.CRITICAL,
			"[高危盲区] 剥离持久化写入、状态字段更新或跨周期重置调用后测试依然通过！请按契约 PFS-* 补充模块状态自省、跨周期自愈及冷重载断言");

	/** 算子严重度分级 */
	private final MutationSeverity severity;
	/** 面向净室双盲反馈的契约层修复指引模板 */
	private final String remediationGuidance;

	MutationOperator(MutationSeverity severity, String remediationGuidance) {
		this.severity = severity;
		this.remediationGuidance = remediationGuidance;
	}

	/**
	 * 获取当前变异算子的严重度等级。
	 *
	 * @return 严重度枚举
	 */
	public MutationSeverity getSeverity() {
		return severity;
	}

	/**
	 * 判断当前算子是否属于零容忍的高危游戏领域算子。
	 *
	 * @return true 表示属于 CRITICAL 高危算子
	 */
	public boolean isCritical() {
		return severity == MutationSeverity.CRITICAL;
	}

	/**
	 * 构建脱敏的契约测试盲区提示（仅含方法名、行号与契约表补充建议，不暴露具体源码语句）。
	 *
	 * @param simpleClassName 目标类简单名
	 * @param methodName 目标方法名
	 * @param lineNumber 字节码行号（未知时为 -1）
	 * @return 脱敏盲区诊断文案
	 */
	public String buildBlindSpotHint(String simpleClassName, String methodName, int lineNumber) {
		String loc = lineNumber > 0
				? (simpleClassName + "#" + methodName + "@L" + lineNumber)
				: (simpleClassName + "#" + methodName);
		return "[" + name() + " @ " + loc + "] " + remediationGuidance;
	}
}
