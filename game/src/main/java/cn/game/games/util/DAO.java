package cn.game.games.util;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.ToLongFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ReflectionUtils;

import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.dst.DaoSimulationHook;
import cn.game.games.core.dst.DaoSimulationHooks;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.db.DbTask;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.util.JsonUtil;
import cn.game.util.SpringContextLoader;
import cn.game.util.log.LogContext;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 数据库访问统一门面：
 * <ul>
 *   <li>同步查询与强一致写直接运行于当前虚拟线程（严禁在 EventLoop 阻塞），由可重入 {@link Semaphore} 保护 JDBC 连接池不被突发慢查询挤爆；</li>
 *   <li>独立表 {@link DbEntity} 异步写按实体归属 ID（{@code playerId} / 实体主键）路由至有序虚拟线程写通道，保证同一归属实体的增删改严格 FIFO 执行；</li>
 *   <li>提供 {@link #flushAsync(long)} / {@link #flushSync(long)} / {@link #flushAll(long, TimeUnit)} 排空栅栏，供玩家下线、跨服迁出与停服阶段确切等待在途异步写落盘。</li>
 * </ul>
 */
public class DAO {
	private static final Logger log = LoggerFactory.getLogger("Db");

	/** 默认最大并发 JDBC 执行许可数，防止慢 SQL 期间海量虚拟线程耗尽底层连接池。 */
	private static final int DEFAULT_MAX_DB_CONCURRENCY = 64;
	/** 等待获取 JDBC 执行许可的超时秒数，防止底层连接池彻底卡死时无限挂起。 */
	private static final long DB_PERMIT_ACQUIRE_TIMEOUT_SECONDS = 30L;

	private static volatile Semaphore dbConcurrencyLimiter = new Semaphore(resolveConfiguredConcurrency(), false);
	/** 当前线程是否已持有 JDBC 并发许可，避免嵌套调用 {@link #execute(Callable)} 与 {@link #invoke} 时重入自死锁。 */
	private static final ThreadLocal<Boolean> HOLDS_DB_PERMIT = ThreadLocal.withInitial(() -> Boolean.FALSE);
	/** 当前线程正在消费的有序写通道归属 ID，用于快速拦截通道内同步等待自身排空或全局排空的自死锁。 */
	private static final ThreadLocal<Long> CURRENT_LANE_OWNER_ID = new ThreadLocal<>();

	/** 按归属实体 ID 隔离的有序异步写通道映射，空闲排空后在键临界区内原子回收。 */
	private static final ConcurrentHashMap<Long, OwnerWriteLane> OWNER_LANES = new ConcurrentHashMap<>();
	/** 无归属 ID（ownerId <= 0）的在途异步任务集合，供停服 {@link #flushAllAsync()} 统一等待。 */
	private static final Set<Future<?>> IN_FLIGHT_UNKEYED = ConcurrentHashMap.newKeySet();
	/** 分片独立表写纪元计数器（固定 1024 槽，零分配零泄漏），供异常脏实例自愈判定请求期间是否发生过独立分表写入。 */
	private static final AtomicLongArray STANDALONE_WRITE_EPOCHS = new AtomicLongArray(1024);

	/** 为未显式覆写 {@link DbEntity#ownerId()} 的 MBG 生成实体提供零参 {@code getPlayerId()} 缓存提取器。 */
	private static final ClassValue<ToLongFunction<DbEntity>> OWNER_EXTRACTOR_CACHE = new ClassValue<>() {
		@Override
		protected ToLongFunction<DbEntity> computeValue(Class<?> type) {
			try {
				Method m = type.getMethod("getPlayerId");
				Class<?> rt = m.getReturnType();
				if (rt == long.class || rt == Long.class) {
					return entity -> {
						try {
							Object val = m.invoke(entity);
							return val instanceof Number num ? num.longValue() : 0L;
						} catch (Throwable ignored) {
							return 0L;
						}
					};
				}
			} catch (NoSuchMethodException ignored) {
				// 非玩家归属表无 getPlayerId 方法，保持默认 0L
			}
			return entity -> 0L;
		}
	};

	private static int resolveConfiguredConcurrency() {
		int configured = Integer.getInteger("game.dao.maxConcurrency", DEFAULT_MAX_DB_CONCURRENCY);
		return Math.max(1, configured);
	}

	/**
	 * 仅限单元测试动态调整并发限流许可数。
	 *
	 * @param maxPermits 最大并发数（>= 1）
	 */
	static void resetConcurrencyLimitForTest(int maxPermits) {
		if (maxPermits < 1) {
			throw new IllegalArgumentException("maxPermits must be >= 1");
		}
		dbConcurrencyLimiter = new Semaphore(maxPermits, false);
	}

	/**
	 * 返回当前活跃的有序写通道数量（仅供测试与监控诊断）。
	 *
	 * @return 活跃通道数量
	 */
	public static int activeLaneCount() {
		return OWNER_LANES.size();
	}

	/**
	 * 判断指定归属实体是否存在尚未排空的独立表有序异步写队列。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 * @return true 表示存在在途或排队中的独立表异步写任务
	 */
	public static boolean hasPendingWrites(long ownerId) {
		return ownerId > 0L && OWNER_LANES.containsKey(ownerId);
	}

	/**
	 * 读取指定归属实体的分片独立表写纪元计数，用于低开销检测请求期间是否触发过独立分表写入。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 * @return 当前分片单调写计数
	 */
	public static long standaloneWriteEpochFor(long ownerId) {
		if (ownerId <= 0L) {
			return 0L;
		}
		return STANDALONE_WRITE_EPOCHS.get(Long.hashCode(ownerId) & 1023);
	}

	/** 当前线程单调独立表写计数（捕获同步/批量/无归属/跨实体/Callable 等全部独立表写入口，防异常自愈误驱逐导致跨表分裂）。 */
	private static final ThreadLocal<Long> CURRENT_THREAD_WRITE_EPOCH = new ThreadLocal<>();

	/**
	 * 读取当前线程独立表写计数（只读零分配）。
	 *
	 * @return 当前线程单调独立表写计数
	 */
	public static long currentThreadWriteEpoch() {
		Long val = CURRENT_THREAD_WRITE_EPOCH.get();
		return val != null ? val : 0L;
	}

	private static void markCurrentThreadWrite() {
		Long cur = CURRENT_THREAD_WRITE_EPOCH.get();
		CURRENT_THREAD_WRITE_EPOCH.set(cur != null ? cur + 1L : 1L);
	}

	private static void markStandaloneWrite(long ownerId) {
		markCurrentThreadWrite();
		if (ownerId > 0L) {
			STANDALONE_WRITE_EPOCHS.incrementAndGet(Long.hashCode(ownerId) & 1023);
		}
	}

	/**
	 * 解析实体的有序写通道归属 ID。优先读取显式覆写的 {@link DbEntity#ownerId()}，若为 0 则回退检查 {@code getPlayerId()}。
	 *
	 * @param entity 数据库实体
	 * @return 大于 0 表示归属有序写通道，小于等于 0 表示无特定实体归属
	 */
	public static long resolveOwnerId(DbEntity entity) {
		if (entity == null) {
			return 0L;
		}
		long explicit = entity.ownerId();
		if (explicit > 0L) {
			return explicit;
		}
		long reflected = OWNER_EXTRACTOR_CACHE.get(entity.getClass()).applyAsLong(entity);
		return Math.max(0L, reflected);
	}

	/**
	 * 异步插入独立表实体。在当前调用线程先行执行 {@link DbEntity#beforeSave()} 封存序列化状态，随后按实体归属 ID 投入有序写通道。
	 *
	 * @param arg 待插入实体
	 * @return 异步持久化结果凭证；日常高频协议可忽略，强确认场景可 {@code AsyncUtils.await}
	 */
	public static Future<@Nullable Object> insert(DbEntity arg) {
		if (arg == null) {
			return Future.succeededFuture(null);
		}
		long ownerId = resolveOwnerId(arg);
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			arg.beforeSave();
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.insert, arg);
			return dst.executeAsync(ownerId, arg.getMapperClass(), MapperConstant.insert, arg);
		}
		if (shouldSkipWriteBeforeSave(ownerId, arg.getMapperClass(), MapperConstant.insert, arg)) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.insert, arg);
			return Future.succeededFuture(defaultReturnValueForBypassedMethod(arg.getMapperClass(), MapperConstant.insert));
		}
		arg.beforeSave();
		return execute(ownerId, arg.getMapperClass(), MapperConstant.insert, arg);
	}

	/**
	 * 异步插入或更新独立表实体，按实体归属 ID 投入有序写通道。
	 *
	 * @param arg 待写入实体
	 * @return 异步持久化结果凭证
	 */
	public static Future<@Nullable Object> insertOrUpdate(DbEntity arg) {
		if (arg == null) {
			return Future.succeededFuture(null);
		}
		long ownerId = resolveOwnerId(arg);
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			arg.beforeSave();
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.insertOrUpdate, arg);
			return dst.executeAsync(ownerId, arg.getMapperClass(), MapperConstant.insertOrUpdate, arg);
		}
		if (shouldSkipWriteBeforeSave(ownerId, arg.getMapperClass(), MapperConstant.insertOrUpdate, arg)) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.insertOrUpdate, arg);
			return Future.succeededFuture(defaultReturnValueForBypassedMethod(arg.getMapperClass(), MapperConstant.insertOrUpdate));
		}
		arg.beforeSave();
		return execute(ownerId, arg.getMapperClass(), MapperConstant.insertOrUpdate, arg);
	}

	/**
	 * 异步更新整行独立表数据（含 BLOB 字段），按实体归属 ID 投入有序写通道。
	 *
	 * @param arg 待更新实体
	 * @return 异步持久化结果凭证
	 */
	public static Future<@Nullable Object> update(DbEntity arg) {
		if (arg == null) {
			return Future.succeededFuture(null);
		}
		long ownerId = resolveOwnerId(arg);
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			arg.beforeSave();
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg);
			return dst.executeAsync(ownerId, arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg);
		}
		if (shouldSkipWriteBeforeSave(ownerId, arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg)) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg);
			return Future.succeededFuture(defaultReturnValueForBypassedMethod(arg.getMapperClass(), MapperConstant.updateByPrimaryKey));
		}
		arg.beforeSave();
		return execute(ownerId, arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg);
	}

	/**
	 * 异步删除独立表实体，按实体归属 ID 投入有序写通道，避免与同一实体的前序插入或更新乱序。
	 *
	 * @param arg 待删除实体
	 * @return 异步持久化结果凭证
	 */
	public static Future<@Nullable Object> delete(DbEntity arg) {
		if (arg == null) {
			return Future.succeededFuture(null);
		}
		long ownerId = resolveOwnerId(arg);
		Class<?> mapperClass = arg.getMapperClass();
		Object primaryKey = arg.primaryKey();
		if (primaryKey != null && primaryKey.getClass() == Object[].class) {
			return execute(ownerId, mapperClass, MapperConstant.deleteByPrimaryKey, (Object[]) primaryKey);
		}
		return execute(ownerId, mapperClass, MapperConstant.deleteByPrimaryKey, primaryKey);
	}

	/**
	 * 异步批量插入独立表实体；按实体归属 ID 分组路由至各自有序写通道，保证混合多归属批次依然严格 FIFO 且对 {@link #flushAsync(long)} 可见。
	 *
	 * @param mapper Mapper 接口类型
	 * @param list 实体列表
	 * @return 异步持久化结果凭证
	 */
	public static Future<@Nullable Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list) {
		if (list == null || list.isEmpty()) {
			return Future.succeededFuture(null);
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			for (DbEntity dbEntity : list) {
				if (dbEntity != null) {
					dbEntity.beforeSave();
				}
			}
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapper, MapperConstant.insertBatch, list);
			return dst.insertBatch(mapper, list);
		}
		if (SandboxExecutionGuard.isSandboxThreadMuted()) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapper, MapperConstant.insertBatch, list);
			return Future.succeededFuture(defaultReturnValueForBypassedMethod(mapper, MapperConstant.insertBatch));
		}
		for (DbEntity dbEntity : list) {
			if (dbEntity != null && !shouldSkipWriteBeforeSave(resolveOwnerId(dbEntity), mapper, MapperConstant.insertBatch, dbEntity)) {
				dbEntity.beforeSave();
			}
		}
		return executeBatchByOwner(list, (ownerId, subList) -> execute(ownerId, mapper, MapperConstant.insertBatch, subList));
	}

	private static boolean shouldSkipWriteBeforeSave(long ownerId, Class<?> mapperClass, String method, DbEntity arg) {
		return SandboxExecutionGuard.shouldBypassDaoMethod(mapperClass, method, new Object[] { arg })
				|| (ownerId > 0L && PlayerSaveCoordinator.isSandboxPlayerId(ownerId));
	}

	/**
	 * 异步批量删除独立表实体；按实体归属 ID 分组路由至各自有序写通道，保证混合多归属批次依然严格 FIFO 且对 {@link #flushAsync(long)} 可见。
	 *
	 * @param mapper Mapper 接口类型
	 * @param list 实体列表
	 * @return 异步持久化结果凭证
	 */
	public static Future<@Nullable Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list) {
		if (list == null || list.isEmpty()) {
			return Future.succeededFuture(null);
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapper, MapperConstant.deleteBatch, list);
			return dst.deleteBatch(mapper, list);
		}
		return executeBatchByOwner(list, (ownerId, subList) -> execute(ownerId, mapper, MapperConstant.deleteBatch, subList));
	}

	static Future<@Nullable Object> executeBatchByOwner(
			List<? extends DbEntity> list,
			BiFunction<Long, List<DbEntity>, Future<@Nullable Object>> dispatcher) {
		if (list == null || list.isEmpty()) {
			return Future.succeededFuture(null);
		}
		Map<Long, List<DbEntity>> grouped = new LinkedHashMap<>();
		for (DbEntity entity : list) {
			if (entity == null) {
				continue;
			}
			long ownerId = resolveOwnerId(entity);
			grouped.computeIfAbsent(ownerId, ignored -> new ArrayList<>()).add(entity);
		}
		if (grouped.isEmpty()) {
			return Future.succeededFuture(null);
		}
		if (grouped.size() == 1) {
			Map.Entry<Long, List<DbEntity>> only = grouped.entrySet().iterator().next();
			return dispatcher.apply(only.getKey(), only.getValue());
		}
		List<Future<@Nullable Object>> subFutures = new ArrayList<>(grouped.size());
		for (Map.Entry<Long, List<DbEntity>> entry : grouped.entrySet()) {
			subFutures.add(dispatcher.apply(entry.getKey(), entry.getValue()));
		}
		return Future.all(subFutures).map(composite -> {
			int totalRows = 0;
			boolean allNumeric = true;
			for (int i = 0; i < composite.size(); i++) {
				Object val = composite.resultAt(i);
				if (val instanceof Number num) {
					totalRows += num.intValue();
				} else {
					allNumeric = false;
				}
			}
			return allNumeric ? totalRows : null;
		});
	}

	/**
	 * 在当前虚拟线程同步执行 Mapper 方法（严禁在 Vert.x EventLoop 线程调用）。
	 *
	 * @param mapper Mapper 接口类型
	 * @param method 方法名称
	 * @param args 方法入参
	 * @param <T> 返回值类型
	 * @return 数据库执行结果
	 */
	public static <T> T executeSync(Class<?> mapper, String method, Object... args) {
		AsyncUtils.checkEventLoop();
		return invoke(mapper, method, args);
	}

	/**
	 * 先排空指定归属实体的在途有序异步写通道，再在当前虚拟线程同步执行 Mapper 查询，消除独立表写后直读的脏读缝隙。
	 *
	 * @param ownerId 归属实体 ID（<= 0 时不等待写通道）
	 * @param mapper Mapper 接口类型
	 * @param method 方法名称
	 * @param args 方法入参
	 * @param <T> 返回值类型
	 * @return 数据库执行结果
	 */
	public static <T> T executeSyncAfterFlush(long ownerId, Class<?> mapper, String method, Object... args) {
		AsyncUtils.checkEventLoop();
		if (ownerId > 0L) {
			if (!isReadOnlyMethodName(method)) {
				markStandaloneWrite(ownerId);
			}
			flushSync(ownerId);
		}
		return invoke(mapper, method, args);
	}

	/**
	 * 先排空指定归属实体的在途有序异步写通道，再在当前虚拟线程同步执行自定义数据库代码块。
	 *
	 * @param ownerId 归属实体 ID（<= 0 时不等待写通道）
	 * @param blockingCode 数据库操作回调
	 * @param <T> 返回值类型
	 * @return 执行结果
	 */
	public static <T> T executeSyncAfterFlush(long ownerId, Callable<T> blockingCode) {
		AsyncUtils.checkEventLoop();
		if (ownerId > 0L) {
			flushSync(ownerId);
		}
		return executeSync(blockingCode);
	}

	/**
	 * 在当前虚拟线程同步执行自定义数据库代码块（严禁在 Vert.x EventLoop 线程调用）。
	 *
	 * @param blockingCode 数据库操作回调
	 * @param <T> 返回值类型
	 * @return 执行结果（沙盒静音上下文下旁路返回 null）
	 */
	public static <T> @Nullable T executeSync(Callable<T> blockingCode) {
		AsyncUtils.checkEventLoop();
		if (blockingCode == null) {
			return null;
		}
		// 自定义数据库 Callable 可能执行任意独立表写操作，保守标记当前线程写纪元防异常自愈误驱逐
		markCurrentThreadWrite();
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.executeCallableSync(blockingCode);
		}
		if (SandboxExecutionGuard.isSandboxThreadMuted()) {
			log.warn("DAO.executeSync(Callable) 命中沙盒静音上下文，已旁路跳过真实数据库调用");
			return null;
		}
		try (DbPermit ignored = acquireDbPermit()) {
			return blockingCode.call();
		} catch (RuntimeException e) {
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DAO.executeSync 捕获架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("Error executing synchronous DB code", e);
			throw e;
		} catch (Exception e) {
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DAO.executeSync 捕获架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("Error executing synchronous DB code", e);
			throw new RuntimeException("Error executing synchronous DB code", e);
		}
	}

	/**
	 * 在当前虚拟线程按顺序同步执行一组数据库查询或更新任务。
	 *
	 * @param tasks 任务列表
	 * @return 与有效任务一一对应的结果列表
	 */
	public static List<Object> executeDbTaskListSync(List<DbTask> tasks) {
		AsyncUtils.checkEventLoop();
		if (tasks != null) {
			for (DbTask dbTask : tasks) {
				if (dbTask != null) {
					// 在沙盒短路之前登记写意图，确保独立分表验收玩家也能完成持久化闭环对账
					cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(
							dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg());
					if (!isReadOnlyMethodName(dbTask.getMethod())) {
						long taskOwner = dbTask.getArg() instanceof DbEntity entity ? resolveOwnerId(entity) : 0L;
						markStandaloneWrite(taskOwner);
					}
				}
			}
		}
		if (tasks == null || tasks.isEmpty()) {
			return Collections.emptyList();
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.executeDbTaskListSync(tasks);
		}
		if (SandboxExecutionGuard.isSandboxThreadMuted()) {
			return Collections.emptyList();
		}
		List<DbTask> effectiveTasks = new ArrayList<>(tasks.size());
		for (DbTask dbTask : tasks) {
			if (dbTask != null && !SandboxExecutionGuard.shouldBypassDaoMethod(dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg())) {
				effectiveTasks.add(dbTask);
			}
		}
		if (effectiveTasks.isEmpty()) {
			return Collections.emptyList();
		}
		try (DbPermit ignored = acquireDbPermit()) {
			List<Object> ret = new ArrayList<>(effectiveTasks.size());
			for (DbTask dbTask : effectiveTasks) {
				Object result = invokeInternal(dbTask.getMapper(), dbTask.getMethod(), false, dbTask.getArg());
				ret.add(result);
			}
			return ret;
		}
	}

	/**
	 * 异步顺序执行一组数据库任务（基于虚拟线程与并发限流器，不再占用 Vert.x Worker 池）。
	 *
	 * @param tasks 任务列表
	 * @return 包含结果列表的 Future
	 */
	public static Future<List<Object>> executeDbTaskList(List<DbTask> tasks) {
		if (tasks != null) {
			for (DbTask dbTask : tasks) {
				if (dbTask != null) {
					// 在沙盒短路之前登记写意图，确保独立分表验收玩家也能完成持久化闭环对账
					cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(
							dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg());
					if (!isReadOnlyMethodName(dbTask.getMethod())) {
						long taskOwner = dbTask.getArg() instanceof DbEntity entity ? resolveOwnerId(entity) : 0L;
						markStandaloneWrite(taskOwner);
					}
				}
			}
		}
		if (tasks == null || tasks.isEmpty()) {
			return Future.succeededFuture(Collections.emptyList());
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.executeDbTaskListAsync(tasks);
		}
		if (SandboxExecutionGuard.isSandboxThreadMuted()) {
			return Future.succeededFuture(Collections.emptyList());
		}
		List<DbTask> effectiveTasks = new ArrayList<>(tasks.size());
		for (DbTask dbTask : tasks) {
			if (dbTask != null && !SandboxExecutionGuard.shouldBypassDaoMethod(dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg())) {
				effectiveTasks.add(dbTask);
			}
		}
		if (effectiveTasks.isEmpty()) {
			return Future.succeededFuture(Collections.emptyList());
		}
		return submitAsync(0L, "executeDbTaskList(" + effectiveTasks.size() + ")", () -> {
			List<Object> ret = new ArrayList<>(effectiveTasks.size());
			for (DbTask dbTask : effectiveTasks) {
				Object result = invokeInternal(dbTask.getMapper(), dbTask.getMethod(), false, dbTask.getArg());
				ret.add(result);
			}
			return ret;
		});
	}

	/**
	 * 异步执行 Mapper 方法；若首参为带归属 ID 的 {@link DbEntity}，自动按归属 ID 路由至有序异步写通道。
	 *
	 * @param mapperClass Mapper 接口类型
	 * @param method 方法名
	 * @param args 方法入参
	 * @param <T> 结果类型
	 * @return 异步结果凭证
	 */
	public static <T> Future<@Nullable T> execute(Class<?> mapperClass, String method, Object... args) {
		long inferredOwnerId = (args != null && args.length == 1 && args[0] instanceof DbEntity entity)
				? resolveOwnerId(entity)
				: 0L;
		return execute(inferredOwnerId, mapperClass, method, args);
	}

	/**
	 * 指定实体归属 ID 异步执行 Mapper 方法；当 {@code ownerId > 0} 时投入该实体的严格 FIFO 有序异步写通道。
	 *
	 * @param ownerId 归属实体 ID（如 playerId），小于等于 0 时走无序并发虚拟线程
	 * @param mapperClass Mapper 接口类型
	 * @param method 方法名
	 * @param args 方法入参
	 * @param <T> 结果类型
	 * @return 异步结果凭证
	 */
	@SuppressWarnings("unchecked")
	public static <T> Future<@Nullable T> execute(long ownerId, Class<?> mapperClass, String method, Object... args) {
		cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapperClass, method, args);
		if (!isReadOnlyMethodName(method)) {
			markStandaloneWrite(ownerId);
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.executeAsync(ownerId, mapperClass, method, args);
		}
		if (SandboxExecutionGuard.shouldBypassDaoMethod(mapperClass, method, args)
				|| (ownerId > 0L && PlayerSaveCoordinator.isSandboxPlayerId(ownerId) && !isReadOnlyMethodName(method))) {
			return Future.succeededFuture((T) defaultReturnValueForBypassedMethod(mapperClass, method));
		}
		String desc = (mapperClass != null ? mapperClass.getSimpleName() : "null") + "." + method;
		return submitAsync(ownerId, desc, () -> (T) invokeInternal(mapperClass, method, false, args));
	}

	/**
	 * 异步执行自定义数据库任务（无特定实体归属，走受并发限流保护的虚拟线程）。
	 *
	 * @param blockingCode 阻塞数据库逻辑
	 * @param <T> 结果类型
	 * @return 异步结果凭证
	 */
	public static <T> Future<@Nullable T> execute(Callable<T> blockingCode) {
		return execute(0L, blockingCode);
	}

	/**
	 * 指定实体归属 ID 异步执行自定义数据库任务；当 {@code ownerId > 0} 时投入该实体的严格 FIFO 有序写通道。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 * @param blockingCode 阻塞数据库逻辑
	 * @param <T> 结果类型
	 * @return 异步结果凭证
	 */
	public static <T> Future<@Nullable T> execute(long ownerId, Callable<T> blockingCode) {
		if (blockingCode == null) {
			return Future.succeededFuture(null);
		}
		markStandaloneWrite(ownerId);
		cn.game.games.core.guard.RequestInvariantAuditor.RequestAuditSession auditSession =
				cn.game.games.core.guard.RequestInvariantAuditor.currentSession();
		Callable<T> effectiveAction = auditSession == null
				? blockingCode
				: () -> cn.game.games.core.guard.RequestInvariantAuditor.callWithInheritedSession(auditSession, blockingCode);
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.executeCallableAsync(ownerId, effectiveAction);
		}
		if (SandboxExecutionGuard.isSandboxThreadMuted()
				|| (ownerId > 0L && PlayerSaveCoordinator.isSandboxPlayerId(ownerId))) {
			return Future.succeededFuture(null);
		}
		return submitAsync(ownerId, "customCallable", effectiveAction);
	}

	/**
	 * 向指定归属实体的有序异步写通道尾部插入排空栅栏。
	 * 由于同一 {@code ownerId} 的队列严格 FIFO 执行，返回的 Future 完成即代表调用时刻之前该实体的所有“发后即忘”异步写操作均已确切落盘结束。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 * @return 排空完成凭证；当前无在途或排队写入时立即返回已完成 Future
	 */
	public static Future<Void> flushAsync(long ownerId) {
		if (ownerId <= 0L) {
			return Future.succeededFuture();
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.flushAsync(ownerId);
		}
		if (PlayerSaveCoordinator.isSandboxPlayerId(ownerId) || SandboxExecutionGuard.isSandboxThreadMuted()) {
			return Future.succeededFuture();
		}
		AtomicReference<Future<Void>> barrierFuture = new AtomicReference<>();
		OWNER_LANES.computeIfPresent(ownerId, (id, lane) -> {
			LaneJob<Void> barrier = LaneJob.barrier(id);
			lane.queue.addLast(barrier);
			barrierFuture.set(barrier.promise.future());
			return lane;
		});
		Future<Void> pending = barrierFuture.get();
		return pending != null ? pending : Future.succeededFuture();
	}

	/** 单实体 {@link #flushSync(long)} 默认排空超时秒数，防止慢 SQL 导致调用方无限挂起。 */
	private static final long DEFAULT_FLUSH_TIMEOUT_SECONDS = Long.getLong("game.dao.flushTimeoutSeconds", 30L);

	/**
	 * 在虚拟线程中带默认超时同步等待指定归属实体的有序异步写通道彻底排空（严禁在 EventLoop 或任意 DAO 通道内部调用）。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 */
	public static void flushSync(long ownerId) {
		flushSync(ownerId, Math.max(1L, DEFAULT_FLUSH_TIMEOUT_SECONDS), TimeUnit.SECONDS);
	}

	/**
	 * 在虚拟线程中带超时同步等待指定归属实体的有序异步写通道彻底排空（严禁在 EventLoop 或任意 DAO 通道内部调用）。
	 *
	 * @param ownerId 归属实体 ID（如 playerId）
	 * @param timeout 超时时长
	 * @param unit 时间单位
	 */
	public static void flushSync(long ownerId, long timeout, TimeUnit unit) {
		AsyncUtils.checkEventLoop();
		guardNotInAnyLane(ownerId);
		if (ownerId <= 0L) {
			return;
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			dst.flushSync(ownerId, timeout, unit);
			return;
		}
		AsyncUtils.await(flushAsync(ownerId), timeout, unit);
	}

	private static void guardNotInAnyLane(long targetOwnerId) {
		Long currentLane = CURRENT_LANE_OWNER_ID.get();
		if (currentLane != null) {
			throw new IllegalStateException(
					"禁止在 DAO 有序写通道内部同步等待通道排空（防止自死锁或跨通道 AB-BA 死锁）: currentLane=" + currentLane + ", targetOwnerId=" + targetOwnerId);
		}
	}

	/**
	 * 并发排空当前进程内所有实体有序写通道及无归属在途异步写任务（单个失败任务不阻断其余任务排空）。
	 *
	 * @return 所有当前在途与排队任务执行完毕后的汇总 Future
	 */
	public static Future<Void> flushAllAsync() {
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.flushAllAsync();
		}
		List<Future<?>> barriers = new ArrayList<>();
		for (Long ownerId : OWNER_LANES.keySet()) {
			if (ownerId != null && ownerId > 0L) {
				barriers.add(flushAsync(ownerId).recover(err -> Future.succeededFuture()));
			}
		}
		for (Future<?> unkeyed : IN_FLIGHT_UNKEYED) {
			if (unkeyed != null && !unkeyed.isComplete()) {
				barriers.add(unkeyed.recover(err -> Future.succeededFuture()));
			}
		}
		if (barriers.isEmpty()) {
			return Future.succeededFuture();
		}
		return Future.all(barriers).mapEmpty();
	}

	/**
	 * 停服阶段同步等待全部有序写通道与在途异步数据库操作排空（严禁在任意 DAO 有序写通道内部调用）。
	 *
	 * @param timeout 最大等待时长
	 * @param unit 时间单位
	 */
	public static void flushAll(long timeout, TimeUnit unit) {
		AsyncUtils.checkEventLoop();
		Long currentLane = CURRENT_LANE_OWNER_ID.get();
		if (currentLane != null) {
			throw new IllegalStateException("禁止在 DAO 有序写通道内部调用 flushAll（自死锁）: currentLaneOwnerId=" + currentLane);
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			dst.flushAll(timeout, unit);
			return;
		}
		long deadlineNs = System.nanoTime() + unit.toNanos(Math.max(1L, timeout));
		while (!OWNER_LANES.isEmpty() || !IN_FLIGHT_UNKEYED.isEmpty()) {
			long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
			if (remainingMs <= 0L) {
				log.warn("DAO.flushAll timed out: remainingActiveLanes={}, remainingUnkeyedTasks={}",
						OWNER_LANES.size(), IN_FLIGHT_UNKEYED.size());
				return;
			}
			Future<Void> round = flushAllAsync();
			if (round.isComplete()) {
				if (OWNER_LANES.isEmpty() && IN_FLIGHT_UNKEYED.isEmpty()) {
					break;
				}
				continue;
			}
			try {
				AsyncUtils.await(round, Math.max(1L, remainingMs), TimeUnit.MILLISECONDS);
			} catch (Exception e) {
				log.warn("DAO.flushAll round wait interrupted or timed out: activeLanes={}, unkeyedTasks={}",
						OWNER_LANES.size(), IN_FLIGHT_UNKEYED.size(), e);
				return;
			}
		}
	}

	private static <T> Future<@Nullable T> submitAsync(long ownerId, String description, Callable<T> action) {
		LogContext.Snapshot logSnap = LogContext.capture();
		boolean muted = SandboxExecutionGuard.isSandboxThreadMuted();
		if (ownerId > 0L) {
			LaneJob<T> job = LaneJob.task(ownerId, description, action, logSnap, muted);
			enqueueToOwnerLane(ownerId, job);
			return job.promise.future();
		}
		Promise<T> promise = Promise.promise();
		Future<T> future = promise.future();
		IN_FLIGHT_UNKEYED.add(future);
		try {
			Thread.ofVirtual().name("dao-async-", 0).start(() -> {
				try {
					runTaskIntoPromise(0L, description, action, logSnap, muted, promise);
				} finally {
					IN_FLIGHT_UNKEYED.remove(future);
				}
			});
		} catch (Throwable t) {
			IN_FLIGHT_UNKEYED.remove(future);
			log.error("Failed to start unkeyed DAO virtual thread: op={}", description, t);
			failSafely(promise, t, logSnap);
		}
		return future;
	}

	private static void enqueueToOwnerLane(long ownerId, LaneJob<?> job) {
		if (job != null && !job.barrier) {
			markStandaloneWrite(ownerId);
		}
		AtomicBoolean startWorker = new AtomicBoolean(false);
		OWNER_LANES.compute(ownerId, (id, current) -> {
			OwnerWriteLane lane = current != null ? current : new OwnerWriteLane();
			lane.queue.addLast(job);
			if (!lane.workerRunning) {
				lane.workerRunning = true;
				startWorker.set(true);
			}
			return lane;
		});
		if (startWorker.get()) {
			try {
				Thread.ofVirtual().name("dao-lane-" + ownerId).start(() -> drainOwnerLane(ownerId));
			} catch (Throwable t) {
				log.error("Failed to start DAO lane virtual thread for ownerId={}", ownerId, t);
				failAndClearBrokenLane(ownerId, t);
			}
		}
	}

	private static void drainOwnerLane(long ownerId) {
		CURRENT_LANE_OWNER_ID.set(ownerId);
		try {
			while (true) {
				AtomicReference<LaneJob<?>> nextJobRef = new AtomicReference<>();
				OWNER_LANES.computeIfPresent(ownerId, (id, lane) -> {
					LaneJob<?> next = lane.queue.pollFirst();
					if (next != null) {
						nextJobRef.set(next);
						return lane;
					}
					// 仅在上一条任务已彻底执行完毕且队列确实为空时，在同一键临界区内原子退役通道，杜绝孤立入队任务。
					lane.workerRunning = false;
					return null;
				});
				LaneJob<?> job = nextJobRef.get();
				if (job == null) {
					return;
				}
				try {
					job.execute();
				} finally {
					// 清除单任务残留的中断标志，防止同一虚拟线程复用消费后续排队写库任务时在 acquireDbPermit 级联中断失败
					if (Thread.interrupted()) {
						log.warn("Cleared stale interrupt flag on DAO lane thread: ownerId={}, op={}",
								ownerId, job.description);
					}
				}
			}
		} finally {
			CURRENT_LANE_OWNER_ID.remove();
		}
	}

	private static void failAndClearBrokenLane(long ownerId, Throwable cause) {
		List<LaneJob<?>> stranded = new ArrayList<>();
		OWNER_LANES.computeIfPresent(ownerId, (id, lane) -> {
			stranded.addAll(lane.queue);
			lane.queue.clear();
			lane.workerRunning = false;
			return null;
		});
		for (LaneJob<?> job : stranded) {
			job.failSafely(cause);
		}
	}

	private static <T> void runTaskIntoPromise(
			long ownerId,
			String description,
			Callable<T> action,
			LogContext.Snapshot logSnap,
			boolean sandboxMuted,
			Promise<T> promise) {
		boolean prevMuted = SandboxExecutionGuard.isSandboxThreadMuted();
		if (sandboxMuted) {
			SandboxExecutionGuard.setSandboxThreadMuted(true);
		}
		T result;
		try {
			try (LogContext.Scope ignoredLog = logSnap != null ? logSnap.attach() : null;
					DbPermit ignoredPermit = acquireDbPermit()) {
				result = action.call();
			}
		} catch (Throwable t) {
			try (LogContext.Scope ignoredLog = logSnap != null ? logSnap.attach() : null) {
				log.error("DAO async operation failed: ownerId={}, op={}", ownerId, description, t);
			}
			failSafely(promise, t, logSnap);
			return;
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
		}
		// 必须在退出 DbPermit 释放信号量许可与重入标记后再触发完成回调，防止内联监听器跨通道等待时占满信号量死锁。
		completeSafely(promise, result, logSnap);
	}

	private static <T> void completeSafely(Promise<T> promise, T value, LogContext.Snapshot logSnap) {
		try {
			promise.tryComplete(value);
		} catch (Throwable listenerErr) {
			try (LogContext.Scope ignoredLog = logSnap != null ? logSnap.attach() : null) {
				log.error("DAO completion listener threw unexpected error", listenerErr);
			}
		}
	}

	private static void failSafely(Promise<?> promise, Throwable cause, LogContext.Snapshot logSnap) {
		try {
			promise.tryFail(cause);
		} catch (Throwable listenerErr) {
			try (LogContext.Scope ignoredLog = logSnap != null ? logSnap.attach() : null) {
				log.error("DAO failure listener threw unexpected error", listenerErr);
			}
		}
	}

	private static DbPermit acquireDbPermit() {
		if (Boolean.TRUE.equals(HOLDS_DB_PERMIT.get())) {
			return DbPermit.REENTRANT_NOOP;
		}
		Semaphore limiter = dbConcurrencyLimiter;
		boolean acquired;
		try {
			acquired = limiter.tryAcquire(DB_PERMIT_ACQUIRE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for DAO concurrency permit", e);
		}
		if (!acquired) {
			throw new IllegalStateException("Timed out waiting for DAO concurrency permit after "
					+ DB_PERMIT_ACQUIRE_TIMEOUT_SECONDS + "s");
		}
		HOLDS_DB_PERMIT.set(Boolean.TRUE);
		return () -> {
			HOLDS_DB_PERMIT.remove();
			limiter.release();
		};
	}

	private static boolean isReadOnlyMethodName(String method) {
		if (method == null) {
			return false;
		}
		return method.startsWith("select") || method.startsWith("get") || method.startsWith("count") || method.startsWith("find");
	}

	public static <T> T invoke(Class<?> mapperClass, String method, Object... args) {
		return invokeInternal(mapperClass, method, true, args);
	}

	@SuppressWarnings("unchecked")
	private static <T> T invokeInternal(Class<?> mapperClass, String method, boolean recordAudit, Object... args) {
		if (recordAudit) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapperClass, method, args);
			if (!isReadOnlyMethodName(method)) {
				long inferredOwner = (args != null && args.length >= 1 && args[0] instanceof DbEntity entity)
						? resolveOwnerId(entity) : 0L;
				markStandaloneWrite(inferredOwner);
			}
		}
		DaoSimulationHook dst = DaoSimulationHooks.current();
		if (dst != null) {
			return dst.invokeSync(mapperClass, method, args);
		}
		if (SandboxExecutionGuard.shouldBypassDaoMethod(mapperClass, method, args)) {
			log.debug("SandboxExecutionGuard bypassed DAO.invoke: mapperClass[{}]method[{}]",
					mapperClass != null ? mapperClass.getSimpleName() : "null", method);
			return (T) defaultReturnValueForBypassedMethod(mapperClass, method);
		}
		if (log.isDebugEnabled()) {
			log.debug("execute db operation: mapperClass[{}]method[{}]args[{}]", mapperClass.getSimpleName(), method,
					JsonUtil.toJsonString(args));
		}
		try (DbPermit ignored = acquireDbPermit()) {
			long startNs = System.nanoTime();
			Object targetObject = SpringContextLoader.getContext().getBean(mapperClass);
			Method method2 = MapperConstant.getMethod(mapperClass, method);
			Object result = ReflectionUtils.invokeMethod(method2, targetObject, args);
			long costMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
			if (costMs > 100L) {
				log.warn("Slow DB operation: mapperClass[{}]method[{}]argsType[{}] took {} ms",
						mapperClass.getSimpleName(), method, args != null ? args.getClass().getName() : "null", costMs);
			}
			return (T) result;
		}
	}

	private static Object defaultReturnValueForBypassedMethod(Class<?> mapperClass, String methodName) {
		if (mapperClass == null || methodName == null) {
			return null;
		}
		try {
			Method targetMethod = MapperConstant.getMethod(mapperClass, methodName);
			if (targetMethod == null) {
				for (Method candidate : mapperClass.getMethods()) {
					if (methodName.equals(candidate.getName())) {
						targetMethod = candidate;
						break;
					}
				}
			}
			if (targetMethod == null) {
				return null;
			}
			Class<?> rt = targetMethod.getReturnType();
			if (rt == boolean.class) {
				return Boolean.FALSE;
			}
			if (rt == byte.class) {
				return (byte) 0;
			}
			if (rt == short.class) {
				return (short) 0;
			}
			if (rt == int.class) {
				return 0;
			}
			if (rt == long.class) {
				return 0L;
			}
			if (rt == float.class) {
				return 0.0f;
			}
			if (rt == double.class) {
				return 0.0d;
			}
			if (rt == char.class) {
				return '\0';
			}
			return null;
		} catch (Exception e) {
			log.warn("读取绕过 DAO 方法默认返回值失败 mapper={} method={}",
					mapperClass != null ? mapperClass.getSimpleName() : "null", methodName, e);
			return null;
		}
	}

	@FunctionalInterface
	private interface DbPermit extends AutoCloseable {
		DbPermit REENTRANT_NOOP = () -> {};

		@Override
		void close();
	}

	/** 单个归属实体的有序异步写通道，所有队列状态变更均在 {@link #OWNER_LANES} 的键临界区内执行。 */
	private static final class OwnerWriteLane {
		final ArrayDeque<LaneJob<?>> queue = new ArrayDeque<>();
		boolean workerRunning;
	}

	/** 有序通道中的单个写任务或排空栅栏节点。 */
	private static final class LaneJob<T> {
		final long ownerId;
		final String description;
		final Callable<T> action;
		final LogContext.Snapshot logSnap;
		final boolean sandboxMuted;
		final boolean barrier;
		final Promise<T> promise = Promise.promise();

		private LaneJob(
				long ownerId,
				String description,
				Callable<T> action,
				LogContext.Snapshot logSnap,
				boolean sandboxMuted,
				boolean barrier) {
			this.ownerId = ownerId;
			this.description = description;
			this.action = action;
			this.logSnap = logSnap;
			this.sandboxMuted = sandboxMuted;
			this.barrier = barrier;
		}

		static <T> LaneJob<T> task(
				long ownerId,
				String description,
				Callable<T> action,
				LogContext.Snapshot logSnap,
				boolean sandboxMuted) {
			return new LaneJob<>(ownerId, description, action, logSnap, sandboxMuted, false);
		}

		static LaneJob<Void> barrier(long ownerId) {
			return new LaneJob<>(ownerId, "flushBarrier", null, null, false, true);
		}

		void execute() {
			if (barrier) {
				completeSafely(promise, null, logSnap);
				return;
			}
			runTaskIntoPromise(ownerId, description, action, logSnap, sandboxMuted, promise);
		}

		void failSafely(Throwable cause) {
			DAO.failSafely(promise, cause, logSnap);
		}
	}
}
