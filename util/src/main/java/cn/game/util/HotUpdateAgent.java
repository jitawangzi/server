package cn.game.util;

import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 历史遗留热更新代理兼容壳（已废弃）。
 * <p>
 * 已彻底移除无鉴权 {@code ./cn} 目录 {@code WatchDir} 自动监听、存在截断与泄漏风险的
 * {@code fileToBytes(in.available())} 及无结构预检的 {@code redefineClasses(Path)}。
 * 新部署请使用独立零依赖模块 {@code hotupdate-agent} 产出的 {@code hotupdate-1.0.jar}
 * ({@code cn.game.hotupdate.agent.HotUpdateAgent}) 并通过 {@code -javaagent:hotupdate-1.0.jar} 挂载。
 * </p>
 *
 * @author shuyongqiang
 * @deprecated 请改用 {@code cn.game.hotupdate.agent.HotUpdateAgent}
 */
@Deprecated
public class HotUpdateAgent {

	private static final AtomicReference<Instrumentation> INSTRUMENTATION = new AtomicReference<>();

	public static void premain(String args, Instrumentation inst) {
		if (inst != null) {
			INSTRUMENTATION.set(inst);
		}
	}

	public static void agentmain(String args, Instrumentation inst) {
		if (inst != null) {
			INSTRUMENTATION.set(inst);
		}
	}

	public static Instrumentation getInstrumentation() {
		return INSTRUMENTATION.get();
	}

	public static boolean isActive() {
		return INSTRUMENTATION.get() != null;
	}
}
