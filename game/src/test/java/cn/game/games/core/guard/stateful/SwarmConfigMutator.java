package cn.game.games.core.guard.stateful;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.core.guard.spi.SwarmConfigSpi;

/**
 * TigerBeetle / FoundationDB 风格 Swarm 配置极小化变异执行器。
 * 通过 {@link SwarmConfigSpi} 按确定性种子在作用域内临时压缩配表/容量上限至极小值，
 * 并在 {@code finally} 中无条件还原，确保异常中断也绝不污染后续测试用例。
 */
public final class SwarmConfigMutator {

	private static final Logger log = LoggerFactory.getLogger(SwarmConfigMutator.class);

	/** 单种子重放系统属性（优先匹配 dst.seed，其次匹配 pbt.seed） */
	public static final String PROP_DST_SEED = "dst.seed";
	public static final String PROP_PBT_SEED = "pbt.seed";

	private final SwarmConfigSpi swarmConfigSpi;

	/**
	 * 构造 Swarm 变异执行器。
	 *
	 * @param swarmConfigSpi 配置极小化 SPI 实现
	 */
	public SwarmConfigMutator(SwarmConfigSpi swarmConfigSpi) {
		this.swarmConfigSpi = Objects.requireNonNull(swarmConfigSpi, "swarmConfigSpi 不允许为 null");
	}

	/**
	 * 解析单种子重放配置：若 JVM 传入 {@code -Ddst.seed=<long>} 或 {@code -Dpbt.seed=<long>} 则优先使用，否则返回默认种子。
	 *
	 * @param defaultSeed 默认确定性种子
	 * @return 生效种子
	 */
	public static long resolveReplaySeed(long defaultSeed) {
		String raw = System.getProperty(PROP_DST_SEED);
		if (raw == null || raw.isBlank()) {
			raw = System.getProperty(PROP_PBT_SEED);
		}
		if (raw == null || raw.isBlank()) {
			return defaultSeed;
		}
		try {
			return Long.parseLong(raw.trim());
		} catch (NumberFormatException nfe) {
			log.warn("无效的种子系统属性 '{}', 回退至默认种子 {}", raw, defaultSeed, nfe);
			throw new IllegalArgumentException("INVALID_SEED_PROPERTY: 无法解析种子值 '" + raw + "'", nfe);
		}
	}

	/**
	 * 在指定种子的极小化配置作用域内执行无返回值动作，结束后无条件恢复原配置。
	 *
	 * @param seed 确定性种子
	 * @param overrides 可选显式上限覆写
	 * @param action 待执行动作
	 */
	public void runWithMinimalLimits(long seed, Map<String, Integer> overrides, Runnable action) {
		Objects.requireNonNull(action, "action 不允许为 null");
		callWithMinimalLimits(seed, overrides, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * 在指定种子的极小化配置作用域内执行带返回值动作，结束后无条件恢复原配置。
	 *
	 * @param seed 确定性种子
	 * @param overrides 可选显式上限覆写
	 * @param action 待执行任务
	 * @param <R> 返回值类型
	 * @return 执行结果
	 */
	public <R> R callWithMinimalLimits(long seed, Map<String, Integer> overrides, Callable<R> action) {
		Objects.requireNonNull(action, "action 不允许为 null");
		AutoCloseable restoreHandle = swarmConfigSpi.applyMinimalLimits(seed, overrides);
		Objects.requireNonNull(restoreHandle, "SwarmConfigSpi#applyMinimalLimits 返回的还原句柄不允许为 null");
		Throwable primaryFailure = null;
		try {
			return action.call();
		} catch (Throwable t) {
			primaryFailure = t;
			if (t instanceof RuntimeException re) {
				throw re;
			}
			if (t instanceof Error err) {
				throw err;
			}
			throw new IllegalStateException("Swarm 极小化作用域执行受检异常 seed=" + seed, t);
		} finally {
			try {
				restoreHandle.close();
			} catch (Throwable closeErr) {
				log.error("关闭 Swarm 配置还原句柄失败 seed={}", seed, closeErr);
				if (primaryFailure != null) {
					primaryFailure.addSuppressed(closeErr);
				} else {
					if (closeErr instanceof Error err) {
						throw err;
					}
					if (closeErr instanceof RuntimeException re) {
						throw re;
					}
					throw new IllegalStateException("关闭 Swarm 配置还原句柄失败 seed=" + seed, closeErr);
				}
			}
		}
	}
}
