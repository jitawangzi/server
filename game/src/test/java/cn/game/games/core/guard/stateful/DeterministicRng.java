package cn.game.games.core.guard.stateful;

import java.util.List;
import java.util.Objects;
import java.util.function.ToDoubleFunction;

/**
 * 100% 确定性的 64 位伪随机数生成器（SplitMix64 算法）。
 * 严禁依赖墙钟、{@code ThreadLocalRandom} 或全局可变随机源，保证给定相同 {@code seed} 跨机器跨次运行结果逐位一致。
 *
 * @author shuyongqiang
 */
public final class DeterministicRng {

    private long state;

    /**
     * 使用指定 64 位种子初始化确定性随机数生成器。
     *
     * @param seed 64 位种子
     */
    public DeterministicRng(long seed) {
        this.state = seed;
    }

    /**
     * 生成下一个 64 位均匀分布随机长整型（SplitMix64）。
     *
     * @return 64 位随机值
     */
    public long nextLong() {
        long z = (state += 0x9E3779B97F4A7C15L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /**
     * 生成 {@code [0, bound)} 范围内的无偏随机整数。
     *
     * @param bound 上界（必须大于 0）
     * @return 随机整数
     */
    public int nextInt(int bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("bound must be positive: " + bound);
        }
        int r = (int) (nextLong() >>> 33);
        int m = bound - 1;
        if ((bound & m) == 0) {
            return (int) ((bound * (long) r) >> 31);
        }
        int u = r;
        while (u - (r = u % bound) + m < 0) {
            u = (int) (nextLong() >>> 33);
        }
        return r;
    }

    /**
     * 生成 {@code [minInclusive, maxInclusive]} 闭区间内的随机整数。
     *
     * @param minInclusive 闭区间下界
     * @param maxInclusive 闭区间上界
     * @return 随机整数
     */
    public int nextIntInclusive(int minInclusive, int maxInclusive) {
        if (maxInclusive < minInclusive) {
            throw new IllegalArgumentException("maxInclusive < minInclusive: " + maxInclusive + " < " + minInclusive);
        }
        if (minInclusive == maxInclusive) {
            return minInclusive;
        }
        long span = (long) maxInclusive - (long) minInclusive + 1L;
        if (span <= Integer.MAX_VALUE) {
            return minInclusive + nextInt((int) span);
        }
        long raw = nextLong() & Long.MAX_VALUE;
        return (int) (minInclusive + (raw % span));
    }

    /**
     * 生成 {@code [0.0, 1.0)} 区间的均匀双精度浮点数。
     *
     * @return 浮点数
     */
    public double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53;
    }

    /**
     * 生成等概率布尔值。
     *
     * @return true 或 false
     */
    public boolean nextBoolean() {
        return (nextLong() & 1L) != 0L;
    }

    /**
     * 按指定概率返回 {@code true}。
     *
     * @param probability 命中概率（{@code [0.0, 1.0]}）
     * @return 是否命中
     */
    public boolean nextChance(double probability) {
        if (Double.isNaN(probability)) {
            throw new IllegalArgumentException("probability must not be NaN");
        }
        if (probability <= 0.0) {
            return false;
        }
        if (probability >= 1.0) {
            return true;
        }
        return nextDouble() < probability;
    }

    /**
     * 从非空列表中等概率随机选取一个元素。
     *
     * @param items 候选列表
     * @param <T> 元素类型
     * @return 选中的元素
     */
    public <T> T choose(List<T> items) {
        Objects.requireNonNull(items, "items");
        if (items.isEmpty()) {
            throw new IllegalArgumentException("Cannot choose from empty list");
        }
        return items.get(nextInt(items.size()));
    }

    /**
     * 按正权重从非空列表中随机选取一个元素（单遍提取并缓存权重，禁止 {@code NaN}/{@code Infinity}）。
     *
     * @param items 候选列表
     * @param weightExtractor 权重提取函数（非正权重项将被忽略；{@code NaN}/{@code Infinity} 将 fail-fast 抛错）
     * @param <T> 元素类型
     * @return 选中的元素
     */
    public <T> T weightedPick(List<T> items, ToDoubleFunction<T> weightExtractor) {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(weightExtractor, "weightExtractor");
        int size = items.size();
        if (size == 0) {
            throw new IllegalArgumentException("Cannot weightedPick from empty list");
        }
        double[] weights = new double[size];
        double maxWeight = 0.0;
        for (int i = 0; i < size; i++) {
            double w = weightExtractor.applyAsDouble(items.get(i));
            if (!Double.isFinite(w)) {
                throw new IllegalArgumentException("Weight must be finite at index " + i + ": " + w);
            }
            weights[i] = w;
            if (w > maxWeight) {
                maxWeight = w;
            }
        }
        if (maxWeight <= 0.0) {
            throw new IllegalArgumentException("Total weight must be positive");
        }
        double totalNormalized = 0.0;
        for (int i = 0; i < size; i++) {
            if (weights[i] > 0.0) {
                totalNormalized += (weights[i] / maxWeight);
            }
        }
        if (totalNormalized <= 0.0 || !Double.isFinite(totalNormalized)) {
            throw new IllegalArgumentException("Total weight must be positive and finite");
        }
        double target = nextDouble() * totalNormalized;
        double acc = 0.0;
        T lastPositive = null;
        for (int i = 0; i < size; i++) {
            if (weights[i] > 0.0) {
                T item = items.get(i);
                lastPositive = item;
                acc += (weights[i] / maxWeight);
                if (target < acc) {
                    return item;
                }
            }
        }
        return lastPositive != null ? lastPositive : items.get(size - 1);
    }

    /**
     * 基于当前随机流派生独立子随机流，互不干扰。
     *
     * @param salt 盐值
     * @return 新的子随机流
     */
    public DeterministicRng fork(long salt) {
        return new DeterministicRng(nextLong() ^ (salt * 0x9E3779B97F4A7C15L));
    }
}
