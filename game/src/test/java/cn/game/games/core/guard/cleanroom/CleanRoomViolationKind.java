package cn.game.games.core.guard.cleanroom;

/**
 * 双盲净室测试源码违规类型枚举。
 */
public enum CleanRoomViolationKind {

	/**
	 * 使用反射后门（{@code getDeclaredField}/{@code setAccessible}/{@code privateLookupIn} 等）穿透业务私有实现。
	 */
	REFLECTION_BACKDOOR,

	/**
	 * 违反双盲协议黑盒契约，绕过正式协议直接实例化或调用被隔离业务实现类（{@code *Module}/{@code *Helper}/{@code *Handler}）内部方法。
	 */
	FORBIDDEN_IMPL_COUPLING,

	/**
	 * 空壳假绿测试：{@code @Test} 方法或双轨契约验证块中未包含任何有效断言调用。
	 */
	VACUOUS_TEST_NO_ASSERTION,

	/**
	 * 异常静默吞没：{@code catch} 块捕获了 {@code AssertionError}/{@code Error}/{@code Throwable} 却未重抛或触发断言失败。
	 */
	SWALLOWED_ASSERTION_ERROR,

	/**
	 * 源码语法解析失败。
	 */
	SYNTAX_PARSE_ERROR
}
