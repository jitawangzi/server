package cn.game.core.dst;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.vertx.core.Future;

/**
 * {@link cn.game.core.util.AsyncUtils} 的非生产确定性仿真 SPI。
 * 当仿真激活时接管 {@code awaitWithException} 与 {@code join}，在虚拟时间上推进调度并注入挂起窗口混沌。
 */
public interface AsyncSimulationHook {

	/**
	 * 在确定性调度器上等待目标 {@link Future} 完成或虚拟超时。
	 *
	 * @param future 待等待异步凭证
	 * @param timeout 虚拟超时时长
	 * @param unit 时间单位
	 * @param <T> 结果类型
	 * @return 异步完成结果
	 * @throws InterruptedException 线程中断时抛出
	 * @throws TimeoutException 虚拟时间达到超时上限时抛出
	 * @throws ExecutionException 目标 Future 以异常失败时抛出
	 */
	<T> T awaitWithException(Future<T> future, long timeout, TimeUnit unit)
			throws InterruptedException, TimeoutException, ExecutionException;

	/**
	 * 在确定性调度器上同步汇合目标 {@link Future} 结果。
	 *
	 * @param future 待等待异步凭证
	 * @param <T> 结果类型
	 * @return 异步完成结果
	 */
	<T> T join(Future<T> future);
}
