package cn.game.core.guard;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

import cn.game.core.execute.MailboxProcessor;

/**
 * 基于 JDK 25 {@link ScopedValue} 的邮箱串行域与框架豁免作用域。
 * 使用词法作用域确保退出或异常时自动还原绑定状态，避免线程池或虚拟线程复用引发上下文泄漏。
 */
public final class MailboxExecutionScope {

	/** 当前词法作用域绑定的实体 ID（显式绑定为 null 表示模拟非邮箱驱动线程） */
	private static final ScopedValue<Long> CURRENT_ENTITY_ID = ScopedValue.newInstance();
	/** 当前词法作用域激活的框架豁免原因 */
	private static final ScopedValue<ExemptionReason> ACTIVE_EXEMPTION = ScopedValue.newInstance();

	private MailboxExecutionScope() {
	}

	/**
	 * 判断当前运行模式是否启用了邮箱串行域作用域绑定（{@code PRODUCTION}/{@code PRESSURE} 物理短路零开销）。
	 *
	 * @return true 表示非生产态，需执行 ScopedValue 绑定
	 */
	public static boolean isActive() {
		return GuardEnforcementMode.resolveWriteMode(
				cn.game.core.base.ServerContext.getInstance().getRunMode()) != GuardEnforcementMode.DISABLED;
	}

	/**
	 * 判断外层调用点是否需要进入 {@link MailboxExecutionScope}（非生产态，或运行期切回生产态时线程仍有残留绑定需显式解绑）。
	 * 稳态 {@code PRODUCTION}/{@code PRESSURE} 下始终返回 {@code false}，保持零 Lambda 分配与零开销。
	 *
	 * @return true 表示需通过本类执行绑定或解绑
	 */
	public static boolean shouldBind() {
		return isActive() || hasResidualBinding();
	}

	private static boolean hasResidualBinding() {
		return CURRENT_ENTITY_ID.isBound() || ACTIVE_EXEMPTION.isBound();
	}

	/**
	 * 在指定实体邮箱串行域内执行无返回值动作。
	 *
	 * @param entityId 目标实体 ID；小于等于 0 时显式解绑当前作用域，避免嵌套调用误继承外层实体 ID
	 * @param action 待执行动作
	 */
	public static void runWithEntity(long entityId, Runnable action) {
		if (action == null) {
			return;
		}
		if (!isActive()) {
			if (!hasResidualBinding()) {
				action.run();
			} else {
				// 运行期切回 PRODUCTION/PRESSURE 时若仍有残留绑定，统一干净解绑而非写入新 entityId
				ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).run(action);
			}
			return;
		}
		if (entityId <= 0L) {
			// 与 supplyUnbound 对齐：解绑实体时同步清除外层框架豁免，防止 INIT_AND_LOAD 与 null 实体组合放行越界写
			ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).run(action);
			return;
		}
		// 切换进入具体实体邮箱时同步清除外层框架豁免，防止外层 GM_AND_INSPECT/INIT_AND_LOAD 污染业务写检查
		ScopedValue.where(CURRENT_ENTITY_ID, entityId).where(ACTIVE_EXEMPTION, null).run(action);
	}

	/**
	 * 在指定实体邮箱串行域内执行有返回值动作。
	 *
	 * @param entityId 目标实体 ID；小于等于 0 时显式解绑当前作用域，避免嵌套调用误继承外层实体 ID
	 * @param action 待执行回调
	 * @param <T> 返回值类型
	 * @return 回调返回值
	 * @throws Exception 回调抛出的受检或非受检异常
	 */
	public static <T> T callWithEntity(long entityId, Callable<T> action) throws Exception {
		if (action == null) {
			return null;
		}
		if (!isActive()) {
			if (!hasResidualBinding()) {
				return action.call();
			}
			return ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).call(action::call);
		}
		if (entityId <= 0L) {
			return ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).call(action::call);
		}
		return ScopedValue.where(CURRENT_ENTITY_ID, entityId).where(ACTIVE_EXEMPTION, null).call(action::call);
	}

	/**
	 * 临时解除当前线程的实体串行域绑定并执行动作。
	 * 仅用于驱动线程在进入业务邮箱之前验证非邮箱越界场景，避免 {@link #currentEntityId()} 回退读取旧 ThreadLocal。
	 *
	 * @param action 待执行动作
	 * @param <T> 返回值类型
	 * @return 动作返回值
	 */
	public static <T> T supplyUnbound(Supplier<T> action) {
		if (action == null) {
			return null;
		}
		if (!isActive() && !hasResidualBinding()) {
			return action.get();
		}
		// 同步解除实体绑定与框架豁免，防止与外层 INIT_AND_LOAD 组合后放行越界写入
		return ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).call(action::get);
	}

	/**
	 * 在指定框架豁免作用域内执行无返回值动作。
	 *
	 * @param reason 豁免原因；为 null 时显式清除外层框架豁免（防止嵌套静默继承外层豁免）
	 * @param action 待执行动作
	 */
	public static void runWithExemption(ExemptionReason reason, Runnable action) {
		if (action == null) {
			return;
		}
		if (!isActive()) {
			if (!hasResidualBinding()) {
				action.run();
			} else {
				ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).run(action);
			}
			return;
		}
		ScopedValue.where(ACTIVE_EXEMPTION, reason).run(action);
	}

	/**
	 * 在指定框架豁免作用域内执行有返回值动作。
	 *
	 * @param reason 豁免原因；为 null 时显式清除外层框架豁免（防止嵌套静默继承外层豁免）
	 * @param action 待执行回调
	 * @param <T> 返回值类型
	 * @return 回调返回值
	 * @throws Exception 回调抛出的受检或非受检异常
	 */
	public static <T> T callWithExemption(ExemptionReason reason, Callable<T> action) throws Exception {
		if (action == null) {
			return null;
		}
		if (!isActive()) {
			if (!hasResidualBinding()) {
				return action.call();
			}
			return ScopedValue.where(CURRENT_ENTITY_ID, null).where(ACTIVE_EXEMPTION, null).call(action::call);
		}
		return ScopedValue.where(ACTIVE_EXEMPTION, reason).call(action::call);
	}

	/**
	 * 获取当前线程绑定的实体邮箱 ID。
	 * 若当前处于 {@link #supplyUnbound(Supplier)} 显式解绑作用域，则直接返回 null 而不回退读取旧 ThreadLocal。
	 *
	 * @return 实体 ID；未绑定或显式解绑时返回 null
	 */
	public static Long currentEntityId() {
		if (CURRENT_ENTITY_ID.isBound()) {
			return CURRENT_ENTITY_ID.get();
		}
		return MailboxProcessor.currentEntityId();
	}

	/**
	 * 获取当前线程激活的框架豁免原因。
	 *
	 * @return 豁免原因；未处于豁免作用域时返回 null
	 */
	public static ExemptionReason currentExemption() {
		return ACTIVE_EXEMPTION.isBound() ? ACTIVE_EXEMPTION.get() : null;
	}
}
