package cn.game.games.core.guard.stateful;

import java.util.Collections;
import java.util.List;

/**
 * 单步具体、不可变且可重复重放的有状态动作契约。
 * 每个实例在生成阶段已固化随机参数，确保在自动路径坍缩（Shrink）期间删除任意前后无关步骤后仍可从零精确重放。
 *
 * @param <S> 被测系统上下文类型（如 {@link PlayerStatefulContext}）
 * @param <M> 极简影子参考模型类型
 * @author shuyongqiang
 */
public interface StatefulAction<S, M> {

    /**
     * 动作短名称（用于覆盖度统计，如 {@code ShopBuy}、{@code EvilColdReload}）。
     *
     * @return 动作名称
     */
    String name();

    /**
     * 动作类别（业务动作或内置环境恶魔动作）。
     *
     * @return 动作分类枚举
     */
    ActionKind kind();

    /**
     * 包含具体参数的单步人类可读描述（用于最短复现反例报告）。
     *
     * @return 可读描述
     */
    String describe();

    /**
     * 判断当前动作在给定影子模型状态下是否允许执行（前置守卫）。
     *
     * @param model 当前影子模型
     * @return true 表示允许执行
     */
    default boolean canApply(M model) {
        return true;
    }

    /**
     * 在真实被测系统上执行本步动作。
     *
     * @param sut 被测系统上下文
     * @return 执行结果
     * @throws Exception 执行异常（断言或架构不变量违背将直接触发失败与坍缩）
     */
    ActionOutcome applyToSut(S sut) throws Exception;

    /**
     * 在极简影子参考模型上同步推演本步动作并核对 {@code sutOutcome}（例如断言错误码一致）。
     *
     * @param model 影子参考模型
     * @param sutOutcome 真实被测系统当步返回结果
     */
    void applyToModelAndVerifyOutcome(M model, ActionOutcome sutOutcome);

    /**
     * 返回可选的更简化参数候选动作列表，供 {@link SequenceShrinker} 第 4 阶段进一步精简参数边界
     * （例如将购买数量 {@code count=10} 坍缩为 {@code count=1}）。
     * <p>
     * <strong>值语义约定</strong>：覆写本方法的自定义动作应实现确定性值语义（推荐 {@code record} 或正确覆写
     * {@code equals}/{@code hashCode}）并提供包含具体参数的 {@link #describe()}，以便第 4 阶段去重缓存高效工作。
     * </p>
     *
     * @return 更简化的候选动作列表（默认为空）
     */
    default List<StatefulAction<S, M>> shrinkCandidates() {
        return Collections.emptyList();
    }
}
