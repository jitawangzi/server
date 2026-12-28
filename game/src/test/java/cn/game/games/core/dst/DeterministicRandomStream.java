package cn.game.games.core.dst;

import java.util.List;
import java.util.SplittableRandom;

/**
 * 基于单 64 位根种子的确定性伪随机流，支持按领域盐值派生相互隔离的子流（调度、混沌、RPC、业务随机），
 * 防止某一子系统多消费一次随机数扰动其他子系统的确定性序列。
 */
public final class DeterministicRandomStream {

	/** 根种子 */
	private final long rootSeed;
	/** 当前子流生成器 */
	private final SplittableRandom random;

	/**
	 * 以指定种子构造随机流。
	 *
	 * @param seed 64 位种子
	 */
	public DeterministicRandomStream(long seed) {
		this.rootSeed = seed;
		this.random = new SplittableRandom(seed);
	}

	/**
	 * 获取根种子。
	 *
	 * @return 64 位种子
	 */
	public long rootSeed() {
		return rootSeed;
	}

	/**
	 * 按固定盐值派生独立子随机流（纯确定性函数 {@code mix64(rootSeed ^ salt)}：相同 {@code salt} 必然返回等价随机流，调用方不同领域应传入互异盐值）。
	 *
	 * @param salt 子流领域盐值
	 * @return 独立子随机流
	 */
	public DeterministicRandomStream derive(long salt) {
		return new DeterministicRandomStream(mix64(rootSeed ^ salt));
	}

	/**
	 * 返回 {@code [0, bound)} 均匀分布整数。
	 *
	 * @param bound 上界（必须 {@code > 0}）
	 * @return 随机整数
	 */
	public synchronized int nextInt(int bound) {
		if (bound <= 0) {
			throw new IllegalArgumentException("bound must be > 0");
		}
		return random.nextInt(bound);
	}

	/**
	 * 返回 {@code [minInclusive, maxInclusive]} 闭区间随机整数。
	 *
	 * @param minInclusive 下界（含）
	 * @param maxInclusive 上界（含）
	 * @return 闭区间随机整数
	 */
	public synchronized int nextIntBetween(int minInclusive, int maxInclusive) {
		if (maxInclusive < minInclusive) {
			throw new IllegalArgumentException("maxInclusive < minInclusive");
		}
		if (minInclusive == maxInclusive) {
			return minInclusive;
		}
		if (minInclusive == Integer.MIN_VALUE && maxInclusive == Integer.MAX_VALUE) {
			return random.nextInt();
		}
		long range = (long) maxInclusive - (long) minInclusive + 1L;
		return (int) (minInclusive + random.nextLong(range));
	}

	/**
	 * 返回 {@code [0.0, 1.0)} 均匀分布双精度浮点数。
	 *
	 * @return 随机浮点数
	 */
	public synchronized double nextDouble() {
		return random.nextDouble();
	}

	/**
	 * 返回 64 位随机长整型。
	 *
	 * @return 随机长整型
	 */
	public synchronized long nextLong() {
		return random.nextLong();
	}

	/**
	 * 按给定概率判定是否命中事件。
	 *
	 * @param probability 命中概率（{@code <= 0} 恒为 false，{@code >= 1} 恒为 true）
	 * @return 是否命中
	 */
	public boolean chance(double probability) {
		if (!Double.isFinite(probability)) {
			throw new IllegalArgumentException("probability must be finite, actual=" + probability);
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
	 * 从非空列表中确定性随机抽取一个元素。
	 *
	 * @param items 候选列表
	 * @param <T> 元素类型
	 * @return 抽取元素
	 */
	public <T> T pick(List<T> items) {
		if (items == null || items.isEmpty()) {
			throw new IllegalArgumentException("items must not be empty");
		}
		return items.get(nextInt(items.size()));
	}

	private static long mix64(long z) {
		z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
		z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
		return z ^ (z >>> 31);
	}
}
