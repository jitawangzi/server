package cn.game.core.guard;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 架构守卫受控豁免标记。
 * 仅用于经过评审备案的特定规则豁免，静态门禁会强制校验 {@link #rules()} 与 {@link #reason()} 非空白。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.TYPE, ElementType.METHOD, ElementType.FIELD })
public @interface ArchitectureGuardExempt {

	/**
	 * 允许豁免的规则标识列表（禁止为空或空白）。
	 *
	 * @return 规则标识数组
	 */
	String[] rules();

	/**
	 * 豁免的具体技术原因或兼容约束说明（禁止空白）。
	 *
	 * @return 豁免理由
	 */
	String reason();
}
