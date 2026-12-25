package cn.game.games.core.guard.mutation;

/**
 * 变异方法执行超时自毁错误。
 * 继承 {@link Error} 而非 {@link Exception}，确保穿透业务处理器中的 {@code catch (Exception e)} 分支，
 * 使引发死循环的变异在当前执行线程内干净终止而不残留后台跑飞线程。
 */
public final class MutationTimeoutError extends Error {

	private static final long serialVersionUID = 1L;

	/**
	 * 构造变异执行超时错误。
	 *
	 * @param message 超时诊断信息
	 */
	public MutationTimeoutError(String message) {
		super(message);
	}
}
