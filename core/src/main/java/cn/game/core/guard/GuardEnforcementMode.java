package cn.game.core.guard;

import java.lang.reflect.AnnotatedElement;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;

/**
 * 运行时架构守卫执行强度枚举及确定性优先级解析器。
 * 生产与压测模式强制短路为 {@link #DISABLED}，非生产模式下的字段写入违背无条件维持 {@link #FAIL_FAST}。
 */
public enum GuardEnforcementMode {
	/** 完全关闭（仅生产/压测强制短路或显式细粒度关闭读/请求审计时使用） */
	DISABLED,
	/** 仅记录告警/错误日志，不中断当前执行流程 */
	WARN_ONLY,
	/** 快速失败，违背不变量时直接抛出 {@link ArchitectureInvariantError} */
	FAIL_FAST;

	private static final Logger log = LoggerFactory.getLogger(GuardEnforcementMode.class);

	/** 全局守卫强度系统属性名 */
	public static final String PROP_GLOBAL_ENFORCEMENT = "game.guard.enforcement";
	/** 邮箱跨线程字段读取守卫强度系统属性名 */
	public static final String PROP_MAILBOX_READ_MODE = "game.guard.mailbox.read.mode";
	/** 七段请求链路双域闭环审计强度系统属性名 */
	public static final String PROP_REQUEST_MODE = "game.guard.request.mode";

	/**
	 * 解析模块字段写入（PUTFIELD 及显式写入口）的守卫执行强度。
	 * 生产与压测模式物理短路为 DISABLED；非生产模式为防静默并发损坏，禁止通过任何系统属性降级。
	 *
	 * @param runMode 当前服务运行模式，为 null 时按 Fail-Closed 视作生产态关闭
	 * @return 字段写守卫强度
	 */
	public static GuardEnforcementMode resolveWriteMode(RunMode runMode) {
		if (isHardDisabledMode(runMode)) {
			return DISABLED;
		}
		return FAIL_FAST;
	}

	/**
	 * 解析模块字段读取（GETFIELD）的守卫执行强度。
	 * 优先级：生产/压测硬关闭 > 细粒度读属性 > 全局属性 > 运行模式默认值（DEV 默认 WARN_ONLY，TEST/CHECK 默认 FAIL_FAST）。
	 *
	 * @param runMode 当前服务运行模式，为 null 时硬返回 DISABLED
	 * @return 字段读守卫强度
	 */
	public static GuardEnforcementMode resolveReadMode(RunMode runMode) {
		if (isHardDisabledMode(runMode)) {
			return DISABLED;
		}
		GuardEnforcementMode specific = parseProperty(PROP_MAILBOX_READ_MODE);
		if (specific != null) {
			return specific;
		}
		GuardEnforcementMode global = parseProperty(PROP_GLOBAL_ENFORCEMENT);
		if (global != null) {
			return global;
		}
		return defaultForNonProd(runMode);
	}

	/**
	 * 解析七段请求链路闭环审计的守卫执行强度。
	 * 优先级：生产/压测硬关闭 > 细粒度请求属性 > 全局属性 > 运行模式默认值（DEV 默认 WARN_ONLY，TEST/CHECK 默认 FAIL_FAST）。
	 *
	 * @param runMode 当前服务运行模式，为 null 时硬返回 DISABLED
	 * @return 请求审计守卫强度
	 */
	public static GuardEnforcementMode resolveRequestMode(RunMode runMode) {
		if (isHardDisabledMode(runMode)) {
			return DISABLED;
		}
		GuardEnforcementMode specific = parseProperty(PROP_REQUEST_MODE);
		if (specific != null) {
			return specific;
		}
		GuardEnforcementMode global = parseProperty(PROP_GLOBAL_ENFORCEMENT);
		if (global != null) {
			return global;
		}
		return defaultForNonProd(runMode);
	}

	/**
	 * 判断目标类或成员上的 {@link ArchitectureGuardExempt} 是否精确豁免指定规则。
	 * 未标注注解、规则为空或未包含目标规则名时一律返回 {@code false}，避免宽泛豁免误关运行时守卫。
	 *
	 * @param element 类、字段或方法反射元素
	 * @param ruleId 目标规则标识（精确匹配）
	 * @return true 表示精确命中豁免规则
	 */
	public static boolean isExemptForRule(AnnotatedElement element, String ruleId) {
		if (element == null || ruleId == null || ruleId.isBlank()) {
			return false;
		}
		ArchitectureGuardExempt exempt = element.getAnnotation(ArchitectureGuardExempt.class);
		if (exempt == null) {
			return false;
		}
		String[] rules = exempt.rules();
		if (rules == null || rules.length == 0) {
			return false;
		}
		for (String declared : rules) {
			if (declared != null && ruleId.equals(declared.trim())) {
				return true;
			}
		}
		return false;
	}

	private static boolean isHardDisabledMode(RunMode runMode) {
		return runMode == null || runMode.isProduction() || runMode.isPressure();
	}

	private static GuardEnforcementMode defaultForNonProd(RunMode runMode) {
		if (runMode.isDev()) {
			return WARN_ONLY;
		}
		return FAIL_FAST;
	}

	private static GuardEnforcementMode parseProperty(String propName) {
		String raw = System.getProperty(propName);
		if (raw == null || raw.trim().isBlank()) {
			return null;
		}
		String normalized = raw.trim().toUpperCase(Locale.ROOT);
		try {
			return GuardEnforcementMode.valueOf(normalized);
		} catch (IllegalArgumentException e) {
			// 非法配置值不阻断启动，记录告警后回退下一优先级
			log.warn("无法识别的守卫模式配置，已回退下一优先级 property={} value={}", propName, raw, e);
			return null;
		}
	}
}
