package cn.game.util.dst;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link cn.game.util.LockUtil} 非生产仿真钩子注册表。
 * 生产与压测态句柄恒为 {@code null}，热路径仅单次 {@code volatile} 读开销。
 */
public final class LockSimulationHooks {

	/** 当前活跃的非生产分布式锁仿真钩子引用，未激活时为 null */
	private static final AtomicReference<LockSimulationHook> ACTIVE = new AtomicReference<>();

	private LockSimulationHooks() {
	}

	/**
	 * 获取当前活跃的分布式锁仿真钩子，未激活时返回 {@code null}。
	 *
	 * @return 当前钩子或 {@code null}
	 */
	public static LockSimulationHook current() {
		return ACTIVE.get();
	}

	/**
	 * 安装非生产分布式锁仿真钩子（生产/压测态硬拒绝，且禁止嵌套覆盖）。
	 *
	 * @param hook 仿真实现
	 * @throws IllegalStateException 处于生产/压测态或已存在活跃钩子时抛出
	 */
	public static void install(LockSimulationHook hook) {
		DstNonProdGuard.requireNonProduction("LockSimulationHooks#install");
		Objects.requireNonNull(hook, "hook must not be null");
		if (!ACTIVE.compareAndSet(null, hook)) {
			throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": LockSimulationHooks already installed");
		}
	}

	/**
	 * 精准 CAS 卸载此前安装的仿真钩子。
	 *
	 * @param expected 预期当前活跃钩子实例
	 * @return {@code true} 表示卸载成功
	 */
	public static boolean uninstall(LockSimulationHook expected) {
		if (expected == null) {
			return false;
		}
		return ACTIVE.compareAndSet(expected, null);
	}
}
