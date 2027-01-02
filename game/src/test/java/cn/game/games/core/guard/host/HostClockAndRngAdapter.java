package cn.game.games.core.guard.host;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentsop.zerobug.spi.ClockAndRngSpi;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 时钟与可控随机源的本服薄适配实现。
 * 桥接宿主 {@link DateUtil} 与 {@link Rnd}，所有公开入口首行执行 Fail-Closed 运行模式校验。
 * 启用固定时钟模式时通过单一 {@link AtomicLong} 锚点原地更新，避免重复 CAS 触发冲突，
 * 并在卸载时按精确句柄执行 CAS 清理；偏移模式下可协同 {@link PlayerStatefulContext} 保持唯一虚拟时钟真源。
 */
public final class HostClockAndRngAdapter implements ClockAndRngSpi {

	private static final Logger log = LoggerFactory.getLogger(HostClockAndRngAdapter.class);

	/** 可选绑定的状态机沙盒上下文，偏移模式下保持唯一虚拟时钟锚点同步 */
	private final PlayerStatefulContext statefulContext;
	/** 固定虚拟时钟模式下的毫秒时间戳锚点 */
	private final AtomicLong fixedEpochMillis = new AtomicLong();
	/** 固定时钟安装与卸载互斥锁，避免同实例并发切换时钟状态 */
	private final Object clockLifecycleLock = new Object();
	/** 当前适配器实例已安装到 DateUtil 的固定时钟句柄，未启用固定时钟时为 null */
	private volatile LongSupplier activeFixedClock;

	/**
	 * 构造独立运行的时钟与随机源适配器（不绑定 {@link PlayerStatefulContext}）。
	 */
	public HostClockAndRngAdapter() {
		this(null);
	}

	/**
	 * 构造可与指定 {@link PlayerStatefulContext} 协同单一虚拟时钟真源的适配器。
	 *
	 * @param statefulContext 可选沙盒上下文，为 null 时直接操作 {@link DateUtil} 偏移量
	 */
	public HostClockAndRngAdapter(PlayerStatefulContext statefulContext) {
		this.statefulContext = statefulContext;
	}

	@Override
	public long nowMillis() {
		HostGuardPreconditions.requireNonProdNonPressure("HostClockAndRngAdapter#nowMillis");
		return DateUtil.currentTimeMillis();
	}

	@Override
	public void advanceMillis(long deltaMillis) {
		HostGuardPreconditions.requireNonProdNonPressure("HostClockAndRngAdapter#advanceMillis");
		synchronized (clockLifecycleLock) {
			if (activeFixedClock != null) {
				long updated = fixedEpochMillis.addAndGet(deltaMillis);
				if (statefulContext != null) {
					statefulContext.syncVirtualClockAnchor(updated);
				}
				return;
			}
			// 检测到外部组件安装了固定时钟时快速失败，避免静默累加被 DateUtil 忽略的偏移量
			if (DateUtil.isFixedClockActive()) {
				throw new IllegalStateException(
						"EXTERNAL_FIXED_CLOCK_ACTIVE: 检测到外部固定时钟生效，禁止静默累加无效偏移量");
			}
			if (statefulContext != null) {
				if (deltaMillis < 0L) {
					throw new IllegalArgumentException(
							"BOUND_CONTEXT_NEGATIVE_ADVANCE_FORBIDDEN: 绑定 PlayerStatefulContext 偏移模式不支持回退时钟 deltaMillis="
									+ deltaMillis + "，请先切换至固定时钟模式");
				}
				if (deltaMillis > 0L) {
					statefulContext.advanceClockTo(statefulContext.currentVirtualTimeMillis() + deltaMillis);
				}
				return;
			}
			// 独立偏移模式下直接原子累加，消除读-改-写丢更新风险
			DateUtil.addTimeOffsetMillis(deltaMillis);
		}
	}

	@Override
	public void setFixedTimeMillis(long epochMillis) {
		HostGuardPreconditions.requireNonProdNonPressure("HostClockAndRngAdapter#setFixedTimeMillis");
		synchronized (clockLifecycleLock) {
			if (activeFixedClock != null) {
				// 本实例已持有固定时钟句柄时仅原地更新锚点，避免重复 CAS 触发 SESSION_ALREADY_ACTIVE
				fixedEpochMillis.set(epochMillis);
				if (statefulContext != null) {
					statefulContext.setOwnedFixedClockUpdater(fixedEpochMillis::set);
					statefulContext.syncVirtualClockAnchor(epochMillis);
				}
				return;
			}
			fixedEpochMillis.set(epochMillis);
			LongSupplier supplier = fixedEpochMillis::get;
			DateUtil.setFixedClock(supplier);
			activeFixedClock = supplier;
			if (statefulContext != null) {
				statefulContext.setOwnedFixedClockUpdater(fixedEpochMillis::set);
				statefulContext.syncVirtualClockAnchor(epochMillis);
			}
		}
	}

	@Override
	public void clearFixedTime() {
		// 先安全卸载本实例持有的活跃固定时钟再校验 RunMode，防止测试中途切至 PRODUCTION 后 finally 清理被阻断导致全局静态时钟泄漏
		boolean clearedOwnedClock = false;
		synchronized (clockLifecycleLock) {
			LongSupplier current = activeFixedClock;
			if (current != null) {
				boolean cleared = DateUtil.clearFixedClock(current);
				if (!cleared) {
					log.warn("卸载 DateUtil 固定时钟 CAS 返回 false，当前活跃固定时钟句柄可能已被外部替换");
				}
				activeFixedClock = null;
				clearedOwnedClock = true;
				if (statefulContext != null) {
					statefulContext.setOwnedFixedClockUpdater(null);
					long lastAnchor = fixedEpochMillis.get();
					statefulContext.syncVirtualClockAnchor(lastAnchor);
					cn.game.core.base.RunMode mode = cn.game.core.base.ServerContext.getInstance().getRunMode();
					if (mode != null && !mode.isProduction() && !mode.isPressure()) {
						statefulContext.syncVirtualClockToDateUtil();
					}
				}
			}
		}
		HostGuardPreconditions.requireNonProdNonPressure("HostClockAndRngAdapter#clearFixedTime");
		if (clearedOwnedClock) {
			return;
		}
		synchronized (clockLifecycleLock) {
			// 若已绑定 PlayerStatefulContext 且当前无本实例固定时钟，保持幂等 no-op，严禁瞬移至系统墙钟
			if (statefulContext != null) {
				statefulContext.setOwnedFixedClockUpdater(null);
				return;
			}
			// 独立无上下文适配器未安装固定时钟时仅重置偏移量
			DateUtil.resetTimeOffset();
		}
	}

	@Override
	public void resetSeed(long seed) {
		HostGuardPreconditions.requireNonProdNonPressure("HostClockAndRngAdapter#resetSeed");
		Rnd.setControlledRandomSeed(seed);
	}
}
