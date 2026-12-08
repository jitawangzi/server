package cn.game.hotupdate.agent;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.lang.instrument.Instrumentation;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 零第三方依赖的受控 JVM 字节码热更新代理入口。
 * <p>
 * 仅在启动阶段 ({@code -javaagent:hotupdate-1.0.jar}) 或受控动态附加 ({@code agentmain}) 时捕获并持有
 * {@link Instrumentation} 引用，严禁启动任何工作目录文件监听 ({@code WatchDir}) 或无鉴权自动 {@code redefineClasses}。
 * </p>
 * <p>
 * 外部兼容仓库 {@code D:/work-all/game/loadagent} 对齐改造清单（保持与本仓桥接契约一致）：
 * <ol>
 *   <li>移除 {@code ch.qos.logback:logback-classic} 等第三方依赖，仅使用 JDK 标准库与 {@link java.lang.System.Logger}。</li>
 *   <li>在 JAR Manifest 补齐 {@code Premain-Class: cn.syq.hot.agent.HotUpdateAgent}（与既有 {@code Agent-Class}、
 *       {@code Can-Redefine-Classes: true}、{@code Can-Retransform-Classes: true} 一致）。</li>
 *   <li>默认彻底关闭 {@code ./cn} 目录 {@code WatchDir} 自动监听与无鉴权 {@code Class.forName + redefineClasses}。</li>
 *   <li>保留静态访问器 {@code getInstrumentation()}、{@code isActive()} 供服务端桥接层反射探测。</li>
 * </ol>
 * </p>
 *
 * @author shuyongqiang
 */
public final class HotUpdateAgent {

	public static final String MODE_NONE = "NONE";
	public static final String MODE_PREMAIN = "PREMAIN";
	public static final String MODE_AGENTMAIN = "AGENTMAIN";

	private static final Logger LOG = System.getLogger(HotUpdateAgent.class.getName());

	private static final AtomicReference<Instrumentation> INSTRUMENTATION = new AtomicReference<>();
	private static final AtomicReference<String> ATTACH_MODE = new AtomicReference<>(MODE_NONE);
	private static final AtomicLong ATTACHED_AT_EPOCH_MS = new AtomicLong(0L);

	private HotUpdateAgent() {
	}

	/**
	 * JVM 启动参数 {@code -javaagent:hotupdate-1.0.jar} 入口（生产推荐模式）。
	 *
	 * @param agentArgs 启动参数（忽略自动监听，不执行任何文件扫描）
	 * @param inst JVM 提供的 Instrumentation 实例
	 */
	public static void premain(String agentArgs, Instrumentation inst) {
		registerInstrumentation(inst, MODE_PREMAIN);
	}

	/**
	 * 动态 Attach 入口（仅作为受控回退方案，生产环境推荐改用 {@code -javaagent:hotupdate-1.0.jar}）。
	 *
	 * @param agentArgs 附加参数（忽略自动监听，不执行任何文件扫描）
	 * @param inst JVM 提供的 Instrumentation 实例
	 */
	public static void agentmain(String agentArgs, Instrumentation inst) {
		registerInstrumentation(inst, MODE_AGENTMAIN);
	}

	private static void registerInstrumentation(Instrumentation inst, String mode) {
		if (inst == null) {
			LOG.log(Level.WARNING, "HotUpdateAgent ignored null Instrumentation in mode={0}", mode);
			return;
		}
		boolean first = INSTRUMENTATION.compareAndSet(null, inst);
		if (first) {
			ATTACH_MODE.set(mode);
			ATTACHED_AT_EPOCH_MS.compareAndSet(0L, System.currentTimeMillis());
		} else {
			INSTRUMENTATION.set(inst);
			if (MODE_PREMAIN.equals(mode)) {
				ATTACH_MODE.set(MODE_PREMAIN);
			} else {
				ATTACH_MODE.compareAndSet(MODE_NONE, mode);
			}
			ATTACHED_AT_EPOCH_MS.compareAndSet(0L, System.currentTimeMillis());
		}
		LOG.log(Level.INFO,
				"HotUpdateAgent initialized (mode={0}, redefineSupported={1}, retransformSupported={2}, watchDir=DISABLED)",
				ATTACH_MODE.get(), inst.isRedefineClassesSupported(), inst.isRetransformClassesSupported());
	}

	/**
	 * 获取当前持有的 {@link Instrumentation} 实例（只读）。
	 *
	 * @return Instrumentation 实例，未挂载时返回 {@code null}
	 */
	public static Instrumentation getInstrumentation() {
		return INSTRUMENTATION.get();
	}

	/**
	 * 判断代理是否已激活并持有可用 {@link Instrumentation}。
	 *
	 * @return true 表示已激活
	 */
	public static boolean isActive() {
		return INSTRUMENTATION.get() != null;
	}

	/**
	 * 获取当前挂载模式（{@code PREMAIN} / {@code AGENTMAIN} / {@code NONE}）。
	 *
	 * @return 挂载模式标识
	 */
	public static String getAttachMode() {
		return ATTACH_MODE.get();
	}

	/**
	 * 获取首次挂载时间戳（毫秒 Epoch，未挂载返回 0）。
	 *
	 * @return 挂载时间戳
	 */
	public static long getAttachedAtEpochMs() {
		return ATTACHED_AT_EPOCH_MS.get();
	}
}
