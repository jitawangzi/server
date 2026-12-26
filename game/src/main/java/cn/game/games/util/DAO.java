package cn.game.games.util;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ReflectionUtils;

import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.db.DbTask;
import cn.game.util.JsonUtil;
import cn.game.util.SpringContextLoader;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;

/**    
 * 一些数据库操作的方便封装
 * 2024年4月8日 下午6:54:11
 * @author SYQ
 */
public class DAO {
//	private static final Logger log = LoggerFactory.getLogger("dbLog");
	private static final Logger log = LoggerFactory.getLogger("Db");
	// TODO 使用虚拟线程代替vertx worker线程。

	public static Future<@Nullable Object> insert(DbEntity arg) {
		arg.beforeSave();
		return execute(arg.getMapperClass(), MapperConstant.insert, arg);
	}

	public static Future<@Nullable Object> insertOrUpdate(DbEntity arg) {
		arg.beforeSave();
		return execute(arg.getMapperClass(), MapperConstant.insertOrUpdate, arg);
	}

	/** 
	 * 更新整行数据，包含blob字段
	 * @param arg
	 * @return
	 */
	public static Future<@Nullable Object> update(DbEntity arg) {
		return execute(arg.getMapperClass(), MapperConstant.updateByPrimaryKey, arg);
	}

	public static Future<@Nullable Object> delete(DbEntity arg) {

		Class<?> mapperClass = arg.getMapperClass();
		Object primaryKey = arg.primaryKey();
		if (primaryKey.getClass() == Object[].class) {
			return execute(mapperClass, MapperConstant.deleteByPrimaryKey, (Object[]) primaryKey);
		}
		return execute(mapperClass, MapperConstant.deleteByPrimaryKey, primaryKey);
	}


	public static Future<@Nullable Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list) {
		for (DbEntity dbEntity : list) {
			dbEntity.beforeSave();
		}
		return execute(mapper, MapperConstant.insertBatch, list);
	}

	public static Future<@Nullable Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list) {
		return execute(mapper, MapperConstant.deleteBatch, list);
	}

	/**
	 * 同步执行数据库操作,少用
	 * @param mapper
	 * @param method
	 * @param arg
	 */
	public static <T> T executeSync(Class<?> mapper, String method, Object... args) {
		
		return invoke(mapper, method, args);
	}

	/**
	 * 同步执行数据库操作,少用
	 * @param blockingCode 
	 * @return 执行结果（沙盒静音上下文下旁路返回 null）
	 */
	public static <T> @Nullable T executeSync(Callable<T> blockingCode) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			log.warn("DAO.executeSync(Callable) 命中沙盒静音上下文，已旁路跳过真实数据库调用");
			return null;
		}
		try {
			return blockingCode.call();
		} catch (Exception e) {
			cn.game.core.guard.ArchitectureInvariantError invariant =
					cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
			if (invariant != null) {
				log.error("DAO.executeSync 捕获架构不变量违背 code={}", invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("Error executing blocking code", e);
			throw new RuntimeException("Error executing blocking code", e);
		}
	}

	/** 
	 * 一次性执行多个任务，注意这些任务都是在一个线程顺序执行的。 
	 * @param tasks
	 * @return
	 */
	public static Future<List<Object>> executeDbTaskList(List<DbTask> tasks) {
		if (tasks != null) {
			for (DbTask dbTask : tasks) {
				if (dbTask != null) {
					// 在沙盒短路之前登记写意图，确保独立分表验收玩家也能完成持久化闭环对账
					cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(
							dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg());
				}
			}
		}
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted() || tasks == null || tasks.isEmpty()) {
			return Future.succeededFuture(java.util.Collections.emptyList());
		}
		List<DbTask> effectiveTasks = new ArrayList<>(tasks.size());
		for (DbTask dbTask : tasks) {
			if (dbTask != null && !cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.shouldBypassDaoMethod(
					dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg())) {
				effectiveTasks.add(dbTask);
			}
		}
		if (effectiveTasks.isEmpty()) {
			return Future.succeededFuture(java.util.Collections.emptyList());
		}
		return VxHolder.executeBlockingWithTimeout(() -> {
			List<Object> ret = new ArrayList<>();
			for (DbTask dbTask : effectiveTasks) {
				Object result = invokeInternal(dbTask.getMapper(), dbTask.getMethod(), false, dbTask.getArg());
				ret.add(result);
			}
			return ret;
		});

	}

	public static <T> Future<@Nullable T> execute(Class<?> mapperClass, String method, Object... args) {
		cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapperClass, method, args);
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.shouldBypassDaoMethod(mapperClass, method, args)) {
			return Future.succeededFuture(null);
		}
		return VxHolder.executeBlockingWithTimeout(() -> invokeInternal(mapperClass, method, false, args));
	}

	public static <T> Future<@Nullable T> execute(Callable<T> blockingCode) {
		if (blockingCode == null) {
			return Future.succeededFuture(null);
		}
		boolean muted = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
		cn.game.games.core.guard.RequestInvariantAuditor.RequestAuditSession auditSession =
				cn.game.games.core.guard.RequestInvariantAuditor.currentSession();
		if (!muted && auditSession == null) {
			return VxHolder.executeBlockingWithTimeout(blockingCode);
		}
		return VxHolder.executeBlockingWithTimeout(() -> {
			boolean prevMuted = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
			if (muted) {
				cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.setSandboxThreadMuted(true);
			}
			try {
				return cn.game.games.core.guard.RequestInvariantAuditor.callWithInheritedSession(auditSession, blockingCode);
			} finally {
				if (muted) {
					cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
				}
			}
		});
	}

	public static <T> T invoke(Class<?> mapperClass, String method, Object... args) {
		return invokeInternal(mapperClass, method, true, args);
	}

	@SuppressWarnings("unchecked")
	private static <T> T invokeInternal(Class<?> mapperClass, String method, boolean recordAudit, Object... args) {
		if (recordAudit) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDaoOperation(mapperClass, method, args);
		}
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.shouldBypassDaoMethod(mapperClass, method, args)) {
			log.debug("SandboxExecutionGuard bypassed DAO.invoke: mapperClass[{}]method[{}]",
					mapperClass != null ? mapperClass.getSimpleName() : "null", method);
			return (T) defaultReturnValueForBypassedMethod(mapperClass, method);
		}
		if (log.isDebugEnabled()) {
			log.debug("execute db operation: mapperClass[{}]method[{}]args[{}]", mapperClass.getSimpleName(), method,
					JsonUtil.toJsonString(args));
		}
		long startNanos = System.nanoTime();
		Object targetObject = SpringContextLoader.getContext().getBean(mapperClass);
		Method method2 = MapperConstant.getMethod(mapperClass, method);
		Object result = ReflectionUtils.invokeMethod(method2, targetObject, args);
		long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
		if (elapsedMs > 100) {
			log.warn("Slow DB operation: mapperClass[{}]method[{}]args[{}] took {} ms", mapperClass.getSimpleName(), method,
					args != null ? args.getClass().getName() : "null", elapsedMs);
		}
		return (T) result;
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
}
