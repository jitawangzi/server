package cn.game.games.core.dst;

import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 确定性混沌故障注入策略配置（不可变对象）。
 * 所有延迟、乱序、分区、{@code COMMITTED_BUT_TIMEOUT} 与异步重入概率均由当前仿真种子确定性驱动。
 */
public final class SimChaosPolicy {

	/** 结构化单向网络分区边键（根除字符串拼接分隔符碰撞） */
	private record LinkKey(String from, String to) {
	}

	/** RPC 最小虚拟网络延迟（毫秒） */
	private final int minRpcDelayMs;
	/** RPC 最大虚拟网络延迟（毫秒） */
	private final int maxRpcDelayMs;
	/** RPC 乱序额外抖动概率 */
	private final double rpcReorderProbability;
	/** RPC 远端提交但调用方超时概率 */
	private final double rpcCommittedButTimeoutProbability;
	/** RPC 丢包/临时故障超时概率 */
	private final double rpcDropProbability;
	/** RPC 丢包/分区触发超时的虚拟毫秒尺度（0 表示沿用 max(1, baseDelay) 快速超时） */
	private final int rpcDropTimeoutMs;
	/** 异步等待挂起窗口注入重入请求概率 */
	private final double awaitReentrancyProbability;
	/** 异步等待挂起窗口注入跨 00:00 自然日事件概率 */
	private final double awaitMidnightProbability;
	/** 异步等待挂起窗口注入跨 05:00 业务日事件概率 */
	private final double awaitBusinessDay5Probability;
	/** 异步等待挂起窗口注入后台保存快照事件概率 */
	private final double awaitBackgroundSaveProbability;
	/** 异步等待挂起窗口注入断线重登事件概率 */
	private final double awaitDisconnectReloginProbability;
	/** 单向网络分区边集合 */
	private final Set<LinkKey> partitionedLinks;

	private SimChaosPolicy(Builder builder) {
		this.minRpcDelayMs = builder.minRpcDelayMs;
		this.maxRpcDelayMs = builder.maxRpcDelayMs;
		this.rpcReorderProbability = builder.rpcReorderProbability;
		this.rpcCommittedButTimeoutProbability = builder.rpcCommittedButTimeoutProbability;
		this.rpcDropProbability = builder.rpcDropProbability;
		this.rpcDropTimeoutMs = builder.rpcDropTimeoutMs;
		this.awaitReentrancyProbability = builder.awaitReentrancyProbability;
		this.awaitMidnightProbability = builder.awaitMidnightProbability;
		this.awaitBusinessDay5Probability = builder.awaitBusinessDay5Probability;
		this.awaitBackgroundSaveProbability = builder.awaitBackgroundSaveProbability;
		this.awaitDisconnectReloginProbability = builder.awaitDisconnectReloginProbability;
		this.partitionedLinks = Collections.unmodifiableSet(new HashSet<>(builder.partitionedLinks));
	}

	/**
	 * 返回零混沌默认策略（适合基础确定性冒烟与定点切点演练）。
	 *
	 * @return 零故障策略
	 */
	public static SimChaosPolicy clean() {
		return builder().build();
	}

	/**
	 * 创建策略构造器。
	 *
	 * @return 构造器实例
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * 获取 RPC 最小虚拟网络延迟（毫秒）。
	 *
	 * @return 最小虚拟延迟毫秒
	 */
	public int minRpcDelayMs() {
		return minRpcDelayMs;
	}

	/**
	 * 获取 RPC 最大虚拟网络延迟（毫秒）。
	 *
	 * @return 最大虚拟延迟毫秒
	 */
	public int maxRpcDelayMs() {
		return maxRpcDelayMs;
	}

	/**
	 * 获取 RPC 乱序注入概率。
	 *
	 * @return 乱序概率
	 */
	public double rpcReorderProbability() {
		return rpcReorderProbability;
	}

	/**
	 * 获取 RPC 远端提交但调用方超时概率。
	 *
	 * @return 远端提交超时概率
	 */
	public double rpcCommittedButTimeoutProbability() {
		return rpcCommittedButTimeoutProbability;
	}

	/**
	 * 获取 RPC 随机丢包超时概率。
	 *
	 * @return 丢包概率
	 */
	public double rpcDropProbability() {
		return rpcDropProbability;
	}

	/**
	 * 获取 RPC 丢包/分区触发超时的虚拟毫秒尺度（0 表示沿用 {@code max(1, baseDelay)} 快速超时）。
	 *
	 * @return 丢包超时虚拟毫秒尺度
	 */
	public int rpcDropTimeoutMs() {
		return rpcDropTimeoutMs;
	}

	/**
	 * 获取异步挂起窗口并发重入请求注入概率。
	 *
	 * @return 并发重入概率
	 */
	public double awaitReentrancyProbability() {
		return awaitReentrancyProbability;
	}

	/**
	 * 获取异步挂起窗口自然日跨天注入概率。
	 *
	 * @return 自然日跨天概率
	 */
	public double awaitMidnightProbability() {
		return awaitMidnightProbability;
	}

	/**
	 * 获取异步挂起窗口 05:00 业务日跨天注入概率。
	 *
	 * @return 业务日跨天概率
	 */
	public double awaitBusinessDay5Probability() {
		return awaitBusinessDay5Probability;
	}

	/**
	 * 获取异步挂起窗口后台保存快照注入概率。
	 *
	 * @return 后台保存概率
	 */
	public double awaitBackgroundSaveProbability() {
		return awaitBackgroundSaveProbability;
	}

	/**
	 * 获取异步挂起窗口断线重登注入概率。
	 *
	 * @return 断线重登概率
	 */
	public double awaitDisconnectReloginProbability() {
		return awaitDisconnectReloginProbability;
	}

	/**
	 * 判断从源节点到目标节点是否处于网络分区隔离状态。
	 *
	 * @param fromNodeId 源节点 ID
	 * @param toNodeId 目标节点 ID
	 * @return {@code true} 表示被分区丢包
	 */
	public boolean isPartitioned(String fromNodeId, String toNodeId) {
		if (fromNodeId == null || toNodeId == null) {
			return false;
		}
		return partitionedLinks.contains(new LinkKey(fromNodeId, toNodeId));
	}

	private static double validateProbability(String name, double p) {
		if (Double.isNaN(p) || p < 0.0 || p > 1.0) {
			throw new IllegalArgumentException(name + " must be in [0.0, 1.0], actual=" + p);
		}
		return p;
	}

	/** 混沌策略构造器。 */
	public static final class Builder {
		/** 待配置的 RPC 最小虚拟延迟（毫秒） */
		private int minRpcDelayMs = 1;
		/** 待配置的 RPC 最大虚拟延迟（毫秒） */
		private int maxRpcDelayMs = 15;
		/** 待配置的 RPC 乱序概率 */
		private double rpcReorderProbability = 0.0;
		/** 待配置的 RPC 远端提交超时概率 */
		private double rpcCommittedButTimeoutProbability = 0.0;
		/** 待配置的 RPC 丢包概率 */
		private double rpcDropProbability = 0.0;
		/** 待配置的 RPC 丢包/分区触发超时虚拟毫秒尺度（0 表示沿用 max(1, baseDelay)） */
		private int rpcDropTimeoutMs = 0;
		/** 待配置的挂起窗口重入请求概率 */
		private double awaitReentrancyProbability = 0.0;
		/** 待配置的挂起窗口自然日跨天概率 */
		private double awaitMidnightProbability = 0.0;
		/** 待配置的挂起窗口 05:00 业务日跨天概率 */
		private double awaitBusinessDay5Probability = 0.0;
		/** 待配置的挂起窗口后台保存概率 */
		private double awaitBackgroundSaveProbability = 0.0;
		/** 待配置的挂起窗口断线重登概率 */
		private double awaitDisconnectReloginProbability = 0.0;
		/** 待配置的单向网络分区边集合 */
		private final Set<LinkKey> partitionedLinks = new HashSet<>();

		/**
		 * 设置 RPC 虚拟延迟区间（毫秒）。
		 *
		 * @param minMs 最小延迟
		 * @param maxMs 最大延迟
		 * @return 当前构造器
		 */
		public Builder rpcDelayMs(int minMs, int maxMs) {
			if (minMs < 0 || maxMs < minMs) {
				throw new IllegalArgumentException("Invalid rpc delay range: " + minMs + ".." + maxMs);
			}
			this.minRpcDelayMs = minMs;
			this.maxRpcDelayMs = maxMs;
			return this;
		}

		/**
		 * 设置 RPC 乱序注入概率。
		 *
		 * @param p 乱序概率
		 * @return 当前构造器
		 */
		public Builder rpcReorderProbability(double p) {
			this.rpcReorderProbability = validateProbability("rpcReorderProbability", p);
			return this;
		}

		/**
		 * 设置 RPC 远端提交但调用方超时注入概率。
		 *
		 * @param p 远端提交超时概率
		 * @return 当前构造器
		 */
		public Builder rpcCommittedButTimeoutProbability(double p) {
			this.rpcCommittedButTimeoutProbability = validateProbability("rpcCommittedButTimeoutProbability", p);
			return this;
		}

		/**
		 * 设置 RPC 丢包超时概率。
		 *
		 * @param p 丢包概率
		 * @return 当前构造器
		 */
		public Builder rpcDropProbability(double p) {
			this.rpcDropProbability = validateProbability("rpcDropProbability", p);
			return this;
		}

		/**
		 * 设置 RPC 丢包/分区触发超时的虚拟毫秒尺度（0 表示沿用 {@code max(1, baseDelay)} 快速超时；
		 * 设为正整数如 {@code 30_000} 可精确测试 30s RPC 超时与分布式锁租约边界交错）。
		 *
		 * @param timeoutMs 丢包超时毫秒（必须 {@code >= 0}）
		 * @return 当前构造器
		 */
		public Builder rpcDropTimeoutMs(int timeoutMs) {
			if (timeoutMs < 0) {
				throw new IllegalArgumentException("rpcDropTimeoutMs must be >= 0, actual=" + timeoutMs);
			}
			this.rpcDropTimeoutMs = timeoutMs;
			return this;
		}

		/**
		 * 设置挂起窗口并发重入概率。
		 *
		 * @param p 并发重入概率
		 * @return 当前构造器
		 */
		public Builder awaitReentrancyProbability(double p) {
			this.awaitReentrancyProbability = validateProbability("awaitReentrancyProbability", p);
			return this;
		}

		/**
		 * 设置挂起窗口自然日跨天概率。
		 *
		 * @param p 自然日跨天概率
		 * @return 当前构造器
		 */
		public Builder awaitMidnightProbability(double p) {
			this.awaitMidnightProbability = validateProbability("awaitMidnightProbability", p);
			return this;
		}

		/**
		 * 设置挂起窗口 05:00 业务日跨天概率。
		 *
		 * @param p 业务日跨天概率
		 * @return 当前构造器
		 */
		public Builder awaitBusinessDay5Probability(double p) {
			this.awaitBusinessDay5Probability = validateProbability("awaitBusinessDay5Probability", p);
			return this;
		}

		/**
		 * 设置挂起窗口后台保存快照概率。
		 *
		 * @param p 后台保存概率
		 * @return 当前构造器
		 */
		public Builder awaitBackgroundSaveProbability(double p) {
			this.awaitBackgroundSaveProbability = validateProbability("awaitBackgroundSaveProbability", p);
			return this;
		}

		/**
		 * 设置挂起窗口断线重登概率。
		 *
		 * @param p 断线重登概率
		 * @return 当前构造器
		 */
		public Builder awaitDisconnectReloginProbability(double p) {
			this.awaitDisconnectReloginProbability = validateProbability("awaitDisconnectReloginProbability", p);
			return this;
		}

		/**
		 * 声明单向网络分区边。
		 *
		 * @param fromNodeId 源节点
		 * @param toNodeId 目标节点
		 * @return 当前构造器
		 */
		public Builder partitionOneWay(String fromNodeId, String toNodeId) {
			Objects.requireNonNull(fromNodeId, "fromNodeId must not be null");
			Objects.requireNonNull(toNodeId, "toNodeId must not be null");
			this.partitionedLinks.add(new LinkKey(fromNodeId, toNodeId));
			return this;
		}

		/**
		 * 声明双向网络分区。
		 *
		 * @param nodeA 节点 A
		 * @param nodeB 节点 B
		 * @return 当前构造器
		 */
		public Builder partitionBidirectional(String nodeA, String nodeB) {
			partitionOneWay(nodeA, nodeB);
			partitionOneWay(nodeB, nodeA);
			return this;
		}

		/**
		 * 构建不可变混沌策略实例。
		 *
		 * @return 策略实例
		 */
		public SimChaosPolicy build() {
			return new SimChaosPolicy(this);
		}
	}
}
