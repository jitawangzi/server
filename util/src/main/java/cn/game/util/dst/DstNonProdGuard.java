package cn.game.util.dst;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 确定性仿真（DST）非生产运行态 Fail-Closed 门禁。
 * 位于 {@code util} 模块以严守 {@code util -> core -> game} 单向依赖，
 * 同时通过只增不删的检测回调列表与 {@code ServerContext} 联动（任一回调判定为生产/压测或异常即阻断），
 * 防止抢先注册空回调屏蔽权威运行模式检查，确保生产、压测、未配置或非法运行模式下均严格拒绝激活任何仿真钩子。
 */
public final class DstNonProdGuard {

	/** 门禁日志记录器 */
	private static final Logger log = LoggerFactory.getLogger(DstNonProdGuard.class);

	/** 生产或压测态拒绝注册仿真钩子的统一错误码 */
	public static final String CODE_FORBIDDEN_IN_PROD = "DST_FORBIDDEN_IN_PROD";
	/** 已存在活跃仿真会话或钩子时的防嵌套统一错误码 */
	public static final String CODE_SESSION_ALREADY_ACTIVE = "DST_SESSION_ALREADY_ACTIVE";

	/** 运行模式系统属性及历史兼容环境变量名 */
	private static final String PROP_SERVER_RUN_MODE = "server.run.mode";
	/** POSIX 规范运行模式环境变量名 */
	private static final String ENV_SERVER_RUN_MODE = "SERVER_RUN_MODE";

	/** 只增不删的生产/压测态实时检测回调列表（任一回调返回 true 即按 Fail-Closed 拒绝） */
	private static final CopyOnWriteArrayList<BooleanSupplier> PRODUCTION_CHECKERS = new CopyOnWriteArrayList<>();

	private DstNonProdGuard() {
	}

	/**
	 * 注册核心运行模式的生产/压测态检测回调（只增不删，任一回调判定受保护即阻断，防止抢占覆盖权威检测）。
	 *
	 * @param checker 返回 {@code true} 表示当前处于生产/压测或未知非法态，必须禁止 DST
	 * @return {@code true} 表示本次成功追加注册，{@code false} 表示同一实例已存在
	 */
	public static boolean registerProductionChecker(BooleanSupplier checker) {
		Objects.requireNonNull(checker, "checker must not be null");
		return PRODUCTION_CHECKERS.addIfAbsent(checker);
	}

	/**
	 * 校验当前 JVM 是否处于允许激活确定性仿真钩子的非生产模式。
	 * 若核心检测回调或环境变量/系统属性指示为生产、压测、缺失或非法模式，直接抛出 {@link IllegalStateException}。
	 *
	 * @param operation 触发校验的操作名称，用于日志与异常定位
	 * @throws IllegalStateException 当处于生产、压测、未配置或非法模式时抛出
	 */
	public static void requireNonProduction(String operation) {
		if (isProductionOrPressure()) {
			String op = operation == null ? "unknown" : operation;
			throw new IllegalStateException(CODE_FORBIDDEN_IN_PROD + ": operation=" + op);
		}
	}

	/**
	 * 判断当前是否处于禁止 DST 激活的受保护模式（生产、压测、未配置或非法模式均按 Fail-Closed 返回 {@code true}）。
	 *
	 * @return {@code true} 表示必须拒绝 DST，{@code false} 表示明确处于非生产测试/开发态
	 */
	public static boolean isProductionOrPressure() {
		for (BooleanSupplier checker : PRODUCTION_CHECKERS) {
			try {
				if (checker.getAsBoolean()) {
					return true;
				}
			} catch (RuntimeException e) {
				log.warn("核心运行模式检测回调异常，按 Fail-Closed 视为受保护生产态", e);
				return true;
			}
		}
		return isEnvironmentProtectedOrUnconfigured();
	}

	/**
	 * 与 {@code ServerContext#initRunModeFromEnvironment} 保持完全一致的三级键序解析：
	 * 系统属性 {@code server.run.mode} -> 环境变量 {@code SERVER_RUN_MODE} -> 环境变量 {@code server.run.mode}。
	 * 缺失、空白、非法值或 PRODUCTION/PRESSURE 均返回 {@code true}。
	 */
	private static boolean isEnvironmentProtectedOrUnconfigured() {
		String mode = System.getProperty(PROP_SERVER_RUN_MODE);
		if (mode == null || mode.trim().isBlank()) {
			String envMode = System.getenv(ENV_SERVER_RUN_MODE);
			if (envMode != null && !envMode.trim().isBlank()) {
				mode = envMode;
			}
		}
		if (mode == null || mode.trim().isBlank()) {
			String legacyEnvMode = System.getenv(PROP_SERVER_RUN_MODE);
			if (legacyEnvMode != null && !legacyEnvMode.trim().isBlank()) {
				mode = legacyEnvMode;
			}
		}
		if (mode == null || mode.trim().isBlank()) {
			return true;
		}
		String normalized = mode.trim().toUpperCase(Locale.ROOT);
		// 仅明确放行已知的非生产运行模式，其余未知/拼写错误模式一律 Fail-Closed 拒绝
		return !("TEST".equals(normalized) || "DEV".equals(normalized) || "CHECK".equals(normalized));
	}
}
