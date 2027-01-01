package cn.game.games.core.guard.host;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import io.agentsop.zerobug.core.QualityInvariantError;

/**
 * 本服薄适配层 Fail-Closed 前置运行模式门禁。
 * 强制拒绝在生产、压测或运行模式未初始化状态下调用任何测试适配入口，确保零误触风险；
 * 并在类加载时一次性向 {@link QualityInvariantError} 注册本服 {@link ArchitectureInvariantError} 桥接识别器。
 */
public final class HostGuardPreconditions {

	/** 禁止在受保护运行模式下调用宿主薄适配入口的错误前缀 */
	public static final String CODE_HOST_GUARD_MODE_FORBIDDEN = "HOST_GUARD_MODE_FORBIDDEN";

	private static final java.util.function.Function<Throwable, QualityInvariantError.InvariantErrorInfo> HOST_INVARIANT_CLASSIFIER = t -> {
		if (t instanceof ArchitectureInvariantError aie) {
			return new QualityInvariantError.InvariantErrorInfo(
					aie.getInvariantCode(), aie.getPlayerId(), aie.getContextSummary(), aie);
		}
		return null;
	};

	static {
		registerHostInvariantBridge();
	}

	private HostGuardPreconditions() {
	}

	/**
	 * 幂等注册本服 {@link ArchitectureInvariantError} 到通用 {@link QualityInvariantError} 的外部不变量分类桥接器。
	 */
	public static void registerHostInvariantBridge() {
		QualityInvariantError.registerForeignClassifier(HOST_INVARIANT_CLASSIFIER);
	}

	/**
	 * 校验当前运行模式严格属于非生产、非压测的已初始化测试/开发模式。
	 * 若运行模式为 {@code null}、{@link RunMode#PRODUCTION} 或 {@link RunMode#PRESSURE}，
	 * 立即抛出 {@link IllegalStateException} 阻断执行。
	 *
	 * @param operation 触发校验的入口操作名称，用于诊断定位
	 * @throws IllegalStateException 当前处于受保护或未初始化运行模式时抛出
	 */
	public static void requireNonProdNonPressure(String operation) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == null || runMode.isProduction() || runMode.isPressure()) {
			String opName = (operation == null || operation.isBlank()) ? "unknown" : operation;
			throw new IllegalStateException(
					CODE_HOST_GUARD_MODE_FORBIDDEN + ": 禁止在受保护或未初始化运行模式下调用 "
							+ opName + ", runMode=" + runMode);
		}
	}
}
