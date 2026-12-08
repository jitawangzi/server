package cn.game.core.hotupdate;

import java.lang.instrument.ClassDefinition;

/**
 * 本地 JVM 字节码重定义与实时基线捕获 SPI 抽象。
 * <p>
 * 生产环境由 {@link HotUpdateInstrumentationBridge} 委托至 {@link java.lang.instrument.Instrumentation}；
 * Surefire 离线单元测试可注入内存 Fake 实现以在无 {@code -javaagent} 环境下完整验证热更引擎与回滚闭环。
 * </p>
 *
 * @author shuyongqiang
 */
public interface ClassRedefiner {

	/**
	 * 当前是否已具备可用的字节码重定义能力。
	 *
	 * @return true 表示可用
	 */
	boolean isAvailable();

	/**
	 * 获取当前 Agent 挂载模式（如 {@code PREMAIN} / {@code AGENTMAIN} / {@code TEST_FAKE} / {@code NONE}）。
	 *
	 * @return 挂载模式
	 */
	String getAttachMode();

	/**
	 * 获取当前重定义器状态说明（不含敏感目录信息）。
	 *
	 * @return 状态描述
	 */
	String getStatusDetail();

	/**
	 * 是否支持通过 {@code retransformClasses} 捕获目标类当前实时字节码。
	 *
	 * @return true 表示支持
	 */
	boolean isRetransformSupported();

	/**
	 * 判断目标类是否允许被 JVM 重定义/重转换。
	 *
	 * @param clazz 目标类
	 * @return true 表示可修改
	 */
	boolean isModifiableClass(Class<?> clazz);

	/**
	 * 返回当前 JVM 已加载的全部类快照（用于避免 {@code Class.forName} 触发 {@code <clinit>}）。
	 *
	 * @return 已加载类数组
	 */
	Class<?>[] getAllLoadedClasses();

	/**
	 * 捕获目标类当前在 JVM 中生效的实时字节码快照（严禁从磁盘回退读取）。
	 *
	 * @param targetClass 目标类
	 * @param expectedLoader 预期的类加载器（严格身份匹配）
	 * @return 目标类当前生效字节码副本
	 * @throws Exception 捕获失败时抛出异常
	 */
	byte[] captureCurrentBytecode(Class<?> targetClass, ClassLoader expectedLoader) throws Exception;

	/**
	 * 单次原子重定义一批类的方法体字节码。
	 *
	 * @param definitions 类定义数组
	 * @throws Exception 重定义失败时抛出异常
	 */
	void redefineClasses(ClassDefinition... definitions) throws Exception;
}
