package cn.game.games.core.guard.stateful;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 有状态动作工厂接口与加权动作注册表。
 * 工厂根据当前影子模型与确定性随机流生成不可变的具体 {@link StatefulAction} 实例（可返回 {@code null} 表示当前状态下跳过）。
 *
 * @param <S> 被测系统上下文类型
 * @param <M> 影子参考模型类型
 * @author shuyongqiang
 */
@FunctionalInterface
public interface StatefulActionFactory<S, M> {

    /**
     * 基于当前影子状态与确定性随机流生成一个具体动作实例。
     *
     * @param rng 当前试验的确定性随机流
     * @param model 当前影子参考模型（只读参考，严禁在此修改模型状态）
     * @return 具体动作实例；若当前状态不可生成则返回 {@code null}
     */
    StatefulAction<S, M> generate(DeterministicRng rng, M model);

    /**
     * 带权重的动作工厂条目。
     *
     * @param <S> 被测系统上下文类型
     * @param <M> 影子参考模型类型
     */
    final class WeightedEntry<S, M> {
        private final String name;
        private final ActionKind kind;
        private final double weight;
        private final StatefulActionFactory<S, M> factory;

        public WeightedEntry(String name, ActionKind kind, double weight, StatefulActionFactory<S, M> factory) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("action name must not be blank");
            }
            if (weight <= 0.0 || !Double.isFinite(weight)) {
                throw new IllegalArgumentException("action weight must be finite and > 0: " + weight);
            }
            this.name = name.trim();
            this.kind = Objects.requireNonNull(kind, "kind");
            this.weight = weight;
            this.factory = Objects.requireNonNull(factory, "factory");
        }

        public String getName() {
            return name;
        }

        public ActionKind getKind() {
            return kind;
        }

        public double getWeight() {
            return weight;
        }

        public StatefulActionFactory<S, M> getFactory() {
            return factory;
        }
    }

    /**
     * 动作工厂注册表。
     *
     * @param <S> 被测系统上下文类型
     * @param <M> 影子参考模型类型
     */
    final class ActionRegistry<S, M> {
        private final List<WeightedEntry<S, M>> entries = new ArrayList<>();

        /**
         * 注册常规业务动作工厂（默认权重 {@code 1.0}）。
         *
         * @param name 动作名称
         * @param factory 动作生成器
         * @return 当前注册表
         */
        public ActionRegistry<S, M> registerBusiness(String name, StatefulActionFactory<S, M> factory) {
            return register(name, ActionKind.BUSINESS, 1.0, factory);
        }

        /**
         * 注册指定权重的业务动作工厂。
         *
         * @param name 动作名称
         * @param weight 抽样权重（必须大于 0）
         * @param factory 动作生成器
         * @return 当前注册表
         */
        public ActionRegistry<S, M> registerBusiness(String name, double weight, StatefulActionFactory<S, M> factory) {
            return register(name, ActionKind.BUSINESS, weight, factory);
        }

        /**
         * 注册任意分类动作工厂。
         *
         * @param name 动作名称
         * @param kind 动作分类
         * @param weight 抽样权重（必须大于 0）
         * @param factory 动作生成器
         * @return 当前注册表
         */
        public ActionRegistry<S, M> register(String name, ActionKind kind, double weight, StatefulActionFactory<S, M> factory) {
            entries.add(new WeightedEntry<>(name, kind, weight, factory));
            return this;
        }

        public List<WeightedEntry<S, M>> getEntries() {
            return Collections.unmodifiableList(entries);
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }
}
