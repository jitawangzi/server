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

	/** 运行时请求级审计总豁免规则标识（标注于 Handler 类时跳过该协议的双域持久化与奖励守恒审计） */
	String RULE_RUNTIME_REQUEST_AUDIT = "RUNTIME_REQUEST_AUDIT";

	/** 运行时持久化审计豁免规则标识（标注于 Module 类或字段时跳过主表 CBOR 往返审计） */
	String RULE_RUNTIME_PERSISTENCE_AUDIT = "RUNTIME_PERSISTENCE_AUDIT";

	/** 运行时奖励守恒审计豁免规则标识（标注于 Handler 类时仅跳过回包奖励账本对账） */
	String RULE_RUNTIME_REWARD_AUDIT = "RUNTIME_REWARD_AUDIT";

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
