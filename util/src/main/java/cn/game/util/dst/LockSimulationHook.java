package cn.game.util.dst;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.redisson.api.RFuture;
import org.redisson.api.RLock;

/**
 * {@link cn.game.util.LockUtil} 的非生产确定性仿真 SPI。
 * 仿真激活时接管分布式锁与租约全量入口，避免测试访问真实 Redis 连接并实现基于虚拟时钟的租约过期与竞争模拟。
 */
public interface LockSimulationHook {

	/**
	 * 同步获取带虚拟时钟租约的排他标记。
	 *
	 * @param key 业务键
	 * @param leaseTime 租约时长
	 * @param unit 时间单位
	 * @return {@code true} 表示抢占成功
	 */
	boolean acquire(String key, long leaseTime, TimeUnit unit);

	/**
	 * 异步获取带虚拟时钟租约的排他标记。
	 *
	 * @param key 业务键
	 * @param leaseTime 租约时长
	 * @param unit 时间单位
	 * @return 仿真 {@link RFuture}
	 */
	RFuture<Boolean> acquireAsync(String key, long leaseTime, TimeUnit unit);

	/**
	 * 同步尝试获取分布式锁（支持虚拟时间等待与租约）。
	 *
	 * @param waitTime 最长等待时长
	 * @param leaseTime 租约时长
	 * @param unit 时间单位
	 * @param locks 锁键集合
	 * @return 成功返回仿真 {@link RLock}，超时或失败返回 {@code null}
	 */
	RLock tryLockSync(long waitTime, long leaseTime, TimeUnit unit, String... locks);

	/**
	 * 零等待尝试获取分布式锁。
	 *
	 * @param leaseTime 租约时长（秒）
	 * @param keys 锁键集合
	 * @return 成功返回仿真 {@link RLock}，失败返回 {@code null}
	 */
	RLock tryLockNoWait(int leaseTime, String... keys);

	/**
	 * 零等待获取永不过期锁。
	 *
	 * @param locks 锁键集合
	 * @return 成功返回仿真 {@link RLock}，失败返回 {@code null}
	 */
	RLock tryLockNoExpiredNoWaitSync(String... locks);

	/**
	 * 异步尝试获取分布式锁。
	 *
	 * @param locks 锁键集合
	 * @return 仿真 {@link RFuture}
	 */
	RFuture<Boolean> lockAsync(String... locks);

	/**
	 * 异步加锁并在回调中执行任务后自动解锁。
	 *
	 * @param action 回调任务
	 * @param locks 锁键集合
	 */
	void lockAndRunAsync(Consumer<? super Boolean> action, String... locks);

	/**
	 * 异步加锁并从仿真内存 KV 批量读取数据后执行回调（绝不访问真实 Redis）。
	 *
	 * @param action 成功读到模拟 KV 数据后的回调
	 * @param failAction 加锁失败回调
	 * @param keys 业务键集合
	 */
	void lockAndRunAsyncBatch(Consumer<List<?>> action, Consumer<?> failAction, String... keys);

	/**
	 * 释放仿真锁（对 {@code null} 必须安全空操作）。
	 *
	 * @param lock 待释放锁对象
	 */
	void unlock(RLock lock);

	/**
	 * 构造或获取仿真 {@link RLock} 实例。
	 *
	 * @param locks 锁键集合
	 * @return 仿真 {@link RLock}
	 */
	RLock initLock(String... locks);
}
