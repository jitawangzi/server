package cn.game.core.guard;

import java.lang.instrument.Instrumentation;

/**
 * 动态挂载架构守卫代理的零外部依赖桥接类。
 * 供非生产环境在未预挂载 HotUpdateAgent 时通过动态临时 Agent JAR 传入 {@link Instrumentation} 句柄。
 */
public final class DynamicGuardAgentBridge {

	/** 动态挂载后保存的 JVM Instrumentation 实例 */
	private static volatile Instrumentation instrumentation;

	private DynamicGuardAgentBridge() {
	}

	/**
	 * JVM 动态 Agent 挂载入口。
	 *
	 * @param args 挂载参数（本守卫无需额外参数）
	 * @param inst JVM 提供的 {@link Instrumentation} 实例
	 */
	public static void agentmain(String args, Instrumentation inst) {
		instrumentation = inst;
	}

	/**
	 * 获取已挂载的 {@link Instrumentation} 实例。
	 *
	 * @return 代理句柄，未挂载时返回 null
	 */
	public static Instrumentation getInstrumentation() {
		return instrumentation;
	}

	/**
	 * 判断动态守卫代理是否已成功激活。
	 *
	 * @return true 表示已持有可用 Instrumentation 句柄
	 */
	public static boolean isActive() {
		return instrumentation != null;
	}
}
