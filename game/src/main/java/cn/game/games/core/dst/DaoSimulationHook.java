package cn.game.games.core.dst;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import cn.game.games.cache.base.DbEntity;
import cn.game.games.net.game.db.DbTask;
import io.vertx.core.Future;

/**
 * {@link cn.game.games.util.DAO} 独立表数据库访问门面的非生产确定性仿真 SPI。
 * 仿真激活时在 {@code RequestInvariantAuditor.recordDaoOperation} 之后、{@code SandboxExecutionGuard}
 * 与 {@code submitAsync} 之前接管全部读写与排空栅栏，彻底避免产生逃逸虚拟线程或访问真实数据库。
 */
public interface DaoSimulationHook {

	/**
	 * 异步执行 Mapper 方法（含独立表 insert/insertOrUpdate/update/delete/batch 等）。
	 *
	 * @param ownerId 归属实体 ID
	 * @param mapperClass Mapper 接口类型
	 * @param method 方法名
	 * @param args 方法入参
	 * @param <T> 结果类型
	 * @return 异步结果 Future
	 */
	<T> Future<T> executeAsync(long ownerId, Class<?> mapperClass, String method, Object... args);

	/**
	 * 同步执行 Mapper 方法（对应 {@code DAO#invoke} / {@code DAO#executeSync}）。
	 *
	 * @param mapperClass Mapper 接口类型
	 * @param method 方法名
	 * @param args 方法入参
	 * @param <T> 结果类型
	 * @return 执行结果
	 */
	<T> T invokeSync(Class<?> mapperClass, String method, Object... args);

	/**
	 * 异步执行自定义数据库任务（对应 {@code DAO#execute(long, Callable)}）。
	 *
	 * @param ownerId 归属实体 ID
	 * @param blockingCode 阻塞数据库逻辑
	 * @param <T> 结果类型
	 * @return 异步结果 Future
	 */
	<T> Future<T> executeCallableAsync(long ownerId, Callable<T> blockingCode);

	/**
	 * 同步执行自定义数据库任务（对应 {@code DAO#executeSync(Callable)}）。
	 *
	 * @param blockingCode 阻塞数据库逻辑
	 * @param <T> 结果类型
	 * @return 执行结果
	 */
	<T> T executeCallableSync(Callable<T> blockingCode);

	/**
	 * 异步顺序执行一组数据库任务（对应 {@code DAO#executeDbTaskList}）。
	 *
	 * @param tasks 任务列表
	 * @return 结果列表 Future
	 */
	Future<List<Object>> executeDbTaskListAsync(List<DbTask> tasks);

	/**
	 * 同步顺序执行一组数据库任务（对应 {@code DAO#executeDbTaskListSync}）。
	 *
	 * @param tasks 任务列表
	 * @return 结果列表
	 */
	List<Object> executeDbTaskListSync(List<DbTask> tasks);

	/**
	 * 异步插入实体列表（已在调用端完成 {@link DbEntity#beforeSave()}）。
	 *
	 * @param mapper Mapper 类型
	 * @param list 实体列表
	 * @return 异步结果 Future
	 */
	Future<Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list);

	/**
	 * 异步删除实体列表。
	 *
	 * @param mapper Mapper 类型
	 * @param list 实体列表
	 * @return 异步结果 Future
	 */
	Future<Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list);

	/**
	 * 异步排空指定归属实体的仿真写通道。
	 *
	 * @param ownerId 归属实体 ID
	 * @return 排空完成 Future
	 */
	Future<Void> flushAsync(long ownerId);

	/**
	 * 同步排空指定归属实体的仿真写通道。
	 *
	 * @param ownerId 归属实体 ID
	 * @param timeout 虚拟超时时长
	 * @param unit 时间单位
	 */
	void flushSync(long ownerId, long timeout, TimeUnit unit);

	/**
	 * 异步排空所有仿真写通道。
	 *
	 * @return 排空完成 Future
	 */
	Future<Void> flushAllAsync();

	/**
	 * 同步排空所有仿真写通道（严格走虚拟时间，不轮询物理墙钟）。
	 *
	 * @param timeout 虚拟超时时长
	 * @param unit 时间单位
	 */
	void flushAll(long timeout, TimeUnit unit);
}
