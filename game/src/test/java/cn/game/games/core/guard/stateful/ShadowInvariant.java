package cn.game.games.core.guard.stateful;

import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * 全局业务守恒不变量（Global Conservation Invariant）。
 * 对应 {@code 06_design_contract.md} 表 2 的 {@code INV-*} 条款，在每一步业务或恶魔动作后自动核验。
 *
 * @param <S> 被测系统上下文类型
 * @param <M> 影子参考模型类型
 * @author shuyongqiang
 */
public final class ShadowInvariant<S, M> {

    private final String id;
    private final String description;
    private final BiConsumer<S, M> verifier;

    /**
     * 构造命名守恒不变量。
     *
     * @param id 不变量编号（如 {@code INV-01}）
     * @param description 中文可读描述
     * @param verifier 断言逻辑（违背时抛出 {@link AssertionError}）
     */
    public ShadowInvariant(String id, String description, BiConsumer<S, M> verifier) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("invariant id must not be blank");
        }
        this.id = id.trim();
        this.description = description != null ? description : "";
        this.verifier = Objects.requireNonNull(verifier, "verifier");
    }

    /**
     * 便捷工厂方法。
     *
     * @param id 不变量编号
     * @param description 描述
     * @param verifier 断言逻辑
     * @param <S> 被测系统上下文类型
     * @param <M> 影子参考模型类型
     * @return 不变量实例
     */
    public static <S, M> ShadowInvariant<S, M> of(String id, String description, BiConsumer<S, M> verifier) {
        return new ShadowInvariant<>(id, description, verifier);
    }

    public String getId() {
        return id;
    }

    public String getDescription() {
        return description;
    }

    public void verify(S sut, M model) {
        verifier.accept(sut, model);
    }
}
