package cn.game.games.core.guard.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.cache.base.DbEntity;
import cn.game.games.core.dst.DaoSimulationHook;
import cn.game.games.core.dst.DaoSimulationHooks;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.db.DbTask;
import cn.game.util.CborSnappyUtil;
import io.vertx.core.Future;

/**
 * 离线独立分表持久化仿真存储（基于 {@link DaoSimulationHooks}）。
 * <p>
 * 专为独立分表模块（如 {@code MailModule}、{@code FriendModule} 等标记 {@code alwaysStoreDataInStandaloneTable() == true}
 * 且持 {@code @JsonIgnore} 实体容器的模块）提供真实落盘语义与冷重载重建能力：
 * <ul>
 *   <li>所有 {@code insert / insertOrUpdate / update / delete} 均在写操作发生的当下通过 {@link CborSnappyUtil}
 *       独立快照落入内存表，确保内存“改字段却漏调 {@code entity.update()}”不会悄悄污染仿真库；</li>
 *   <li>冷重载时经 {@link #loadRows(Class, long, Class)} 从 CBOR 字节流反序列化全新实体集合并喂给生产
 *       {@code BasePlayerModule#loadFromDb}，完整触发 {@code initFromDb} 与 {@code initFromDbAfter}；</li>
 *   <li>入口强制执行 {@link HostGuardPreconditions#requireNonProdNonPressure} Fail-Closed 门禁，
 *       实现 {@link AutoCloseable} 确保退出时无条件卸载 {@link DaoSimulationHooks}。</li>
 * </ul>
 */
public final class HostStandaloneTableSimStore implements DaoSimulationHook, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(HostStandaloneTableSimStore.class);

	/** mapperClass -> (ownerId -> (primaryKey -> CBOR 压缩行快照)) */
	private final Map<Class<?>, Map<Long, Map<Object, byte[]>>> tables = new ConcurrentHashMap<>();
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private HostStandaloneTableSimStore() {
	}

	/**
	 * 安装新的独立分表仿真存储并绑定至全局 {@link DaoSimulationHooks}。
	 *
	 * @return 可自动卸载的仿真存储句柄
	 */
	public static HostStandaloneTableSimStore install() {
		HostGuardPreconditions.requireNonProdNonPressure("HostStandaloneTableSimStore#install");
		HostStandaloneTableSimStore store = new HostStandaloneTableSimStore();
		DaoSimulationHooks.install(store);
		return store;
	}

	/**
	 * 清空指定分表与玩家的全部已持久化行（通常用于单次试验重置）。
	 *
	 * @param mapperClass 分表 Mapper 类型
	 * @param ownerId     归属玩家 ID
	 */
	public void clearPlayerRows(Class<?> mapperClass, long ownerId) {
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner != null) {
			byOwner.remove(ownerId);
		}
	}

	/**
	 * 模拟数据库 {@code selectByPlayerId} 冷读：从落盘 CBOR 字节流反序列化全新实体列表。
	 *
	 * @param mapperClass 分表 Mapper 类型
	 * @param ownerId     归属玩家 ID
	 * @param entityClass 目标实体类
	 * @param <E>         实体泛型
	 * @return 全新反序列化的实体列表
	 */
	public <E extends DbEntity> List<E> loadRows(Class<?> mapperClass, long ownerId, Class<E> entityClass) {
		Objects.requireNonNull(mapperClass, "mapperClass 不允许为 null");
		Objects.requireNonNull(entityClass, "entityClass 不允许为 null");
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return new ArrayList<>();
		}
		Map<Object, byte[]> rows = byOwner.get(ownerId);
		if (rows == null || rows.isEmpty()) {
			return new ArrayList<>();
		}
		List<E> result = new ArrayList<>(rows.size());
		for (byte[] bytes : rows.values()) {
			try {
				Object restored = CborSnappyUtil.decompress(bytes);
				if (entityClass.isInstance(restored)) {
					result.add(entityClass.cast(restored));
				}
			} catch (Exception e) {
				log.error("冷读独立分表行反序列化失败 mapper={} ownerId={} entityClass={}",
						mapperClass.getSimpleName(), ownerId, entityClass.getSimpleName(), e);
				throw new IllegalStateException("独立分表仿真库冷读反序列化失败", e);
			}
		}
		return result;
	}

	/**
	 * 查询当前仿真库中指定分表、归属玩家的已持久化行数。
	 *
	 * @param mapperClass 分表 Mapper 类型
	 * @param ownerId     归属玩家 ID
	 * @return 行数
	 */
	public int rowCount(Class<?> mapperClass, long ownerId) {
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return 0;
		}
		Map<Object, byte[]> rows = byOwner.get(ownerId);
		return rows == null ? 0 : rows.size();
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> Future<T> executeAsync(long ownerId, Class<?> mapperClass, String method, Object... args) {
		Object result = applyOperation(ownerId, mapperClass, method, args);
		return Future.succeededFuture((T) result);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> T invokeSync(Class<?> mapperClass, String method, Object... args) {
		long ownerId = extractOwnerId(args);
		return (T) applyOperation(ownerId, mapperClass, method, args);
	}

	@Override
	public <T> Future<T> executeCallableAsync(long ownerId, Callable<T> blockingCode) {
		try {
			return Future.succeededFuture(blockingCode.call());
		} catch (Exception e) {
			log.warn("独立分表仿真存储执行异步回调失败 ownerId={}", ownerId, e);
			return Future.failedFuture(e);
		}
	}

	@Override
	public <T> T executeCallableSync(Callable<T> blockingCode) {
		try {
			return blockingCode.call();
		} catch (RuntimeException re) {
			throw re;
		} catch (Exception e) {
			log.warn("独立分表仿真存储执行同步回调失败", e);
			throw new RuntimeException("独立分表仿真存储执行同步回调失败", e);
		}
	}

	@Override
	public Future<List<Object>> executeDbTaskListAsync(List<DbTask> tasks) {
		return Future.succeededFuture(executeDbTaskListSync(tasks));
	}

	@Override
	public List<Object> executeDbTaskListSync(List<DbTask> tasks) {
		List<Object> results = new ArrayList<>();
		if (tasks != null) {
			for (DbTask task : tasks) {
				results.add(applyOperation(extractOwnerId(task.getArg()), task.getMapper(), task.getMethod(), task.getArg()));
			}
		}
		return results;
	}

	@Override
	public Future<Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list) {
		int inserted = 0;
		if (list != null) {
			for (DbEntity entity : list) {
				if (entity != null) {
					insertEntityStrict(mapper, entity);
					inserted++;
				}
			}
		}
		return Future.succeededFuture(inserted);
	}

	@Override
	public Future<Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list) {
		int deleted = 0;
		if (list != null) {
			for (DbEntity entity : list) {
				if (entity != null && deleteEntity(mapper, entity.ownerId(), entity.primaryKey())) {
					deleted++;
				}
			}
		}
		return Future.succeededFuture(deleted);
	}

	@Override
	public Future<Void> flushAsync(long ownerId) {
		return Future.succeededFuture();
	}

	@Override
	public void flushSync(long ownerId, long timeout, TimeUnit unit) {
	}

	@Override
	public Future<Void> flushAllAsync() {
		return Future.succeededFuture();
	}

	@Override
	public void flushAll(long timeout, TimeUnit unit) {
	}

	@Override
	public void close() {
		if (closed.compareAndSet(false, true)) {
			DaoSimulationHooks.uninstall(this);
			tables.clear();
		}
	}

	private Object applyOperation(long ownerId, Class<?> mapperClass, String method, Object... args) {
		if (mapperClass == null || method == null) {
			return null;
		}
		if (MapperConstant.insert.equals(method) || (method.startsWith("insert") && !method.contains("OrUpdate"))) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				insertEntityStrict(mapperClass, entity);
				return 1;
			}
			return 0;
		}
		if (MapperConstant.insertOrUpdate.equals(method) || method.contains("OrUpdate")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				upsertEntity(mapperClass, entity);
				return 1;
			}
			return 0;
		}
		if (MapperConstant.updateByPrimaryKey.equals(method) || method.startsWith("update")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				return updateExistingEntity(mapperClass, entity) ? 1 : 0;
			}
			return 0;
		}
		if (MapperConstant.deleteByPrimaryKey.equals(method) || method.startsWith("delete")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				return deleteEntity(mapperClass, entity.ownerId(), entity.primaryKey()) ? 1 : 0;
			}
			if (args != null && args.length >= 1) {
				Object pk = args.length == 1 ? args[0] : args;
				return deleteEntity(mapperClass, ownerId, pk) ? 1 : 0;
			}
			return 0;
		}
		if (MapperConstant.selectByPrimaryKey.equals(method) && args != null && args.length >= 1) {
			Object pk = args.length == 1 ? args[0] : args;
			return selectByPrimaryKey(mapperClass, ownerId, pk);
		}
		if (MapperConstant.selectByPlayerId.equals(method) && args != null && args.length == 1 && args[0] instanceof Long pid) {
			return loadRows(mapperClass, pid, DbEntity.class);
		}
		if (method.startsWith("select") && method.toLowerCase().contains("list")) {
			return new ArrayList<>();
		}
		return null;
	}

	private byte[] snapshotEntityWithBeforeSave(Class<?> mapperClass, DbEntity entity) {
		try {
			entity.beforeSave();
			return CborSnappyUtil.compress(entity);
		} catch (Exception e) {
			log.error("独立分表仿真存储序列化实体失败 mapper={} ownerId={} pk={}",
					mapperClass.getSimpleName(), entity.ownerId(), entity.primaryKey(), e);
			throw new IllegalStateException("独立分表仿真存储写入失败", e);
		}
	}

	private void insertEntityStrict(Class<?> mapperClass, DbEntity entity) {
		byte[] snapshot = snapshotEntityWithBeforeSave(mapperClass, entity);
		Object pk = normalizePrimaryKey(entity.primaryKey());
		Map<Object, byte[]> rows = tables.computeIfAbsent(mapperClass, ignored -> new ConcurrentHashMap<>())
				.computeIfAbsent(entity.ownerId(), ignored -> new ConcurrentHashMap<>());
		if (rows.putIfAbsent(pk, snapshot) != null) {
			throw new IllegalStateException("DUPLICATE_PRIMARY_KEY: 独立分表重复插入主键 mapper="
					+ mapperClass.getSimpleName() + ", ownerId=" + entity.ownerId() + ", pk=" + pk);
		}
	}

	private void upsertEntity(Class<?> mapperClass, DbEntity entity) {
		byte[] snapshot = snapshotEntityWithBeforeSave(mapperClass, entity);
		tables.computeIfAbsent(mapperClass, ignored -> new ConcurrentHashMap<>())
				.computeIfAbsent(entity.ownerId(), ignored -> new ConcurrentHashMap<>())
				.put(normalizePrimaryKey(entity.primaryKey()), snapshot);
	}

	private boolean updateExistingEntity(Class<?> mapperClass, DbEntity entity) {
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return false;
		}
		Map<Object, byte[]> rows = byOwner.get(entity.ownerId());
		if (rows == null) {
			return false;
		}
		Object pk = normalizePrimaryKey(entity.primaryKey());
		if (!rows.containsKey(pk)) {
			return false;
		}
		byte[] snapshot = snapshotEntityWithBeforeSave(mapperClass, entity);
		return rows.replace(pk, snapshot) != null;
	}

	private DbEntity selectByPrimaryKey(Class<?> mapperClass, long ownerId, Object pk) {
		if (pk == null) {
			return null;
		}
		Object normalizedPk = normalizePrimaryKey(pk);
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return null;
		}
		byte[] found = null;
		if (ownerId > 0L) {
			Map<Object, byte[]> rows = byOwner.get(ownerId);
			if (rows != null) {
				found = rows.get(normalizedPk);
			}
		}
		if (found == null) {
			for (Map<Object, byte[]> rows : byOwner.values()) {
				byte[] candidate = rows.get(normalizedPk);
				if (candidate != null) {
					found = candidate;
					break;
				}
			}
		}
		if (found == null) {
			return null;
		}
		try {
			Object restored = CborSnappyUtil.decompress(found);
			return restored instanceof DbEntity de ? de : null;
		} catch (Exception e) {
			throw new IllegalStateException("独立分表 selectByPrimaryKey 反序列化失败 mapper=" + mapperClass.getSimpleName(), e);
		}
	}

	private boolean deleteEntity(Class<?> mapperClass, long ownerId, Object pk) {
		if (pk == null) {
			return false;
		}
		Object normalizedPk = normalizePrimaryKey(pk);
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return false;
		}
		if (ownerId > 0L) {
			Map<Object, byte[]> rows = byOwner.get(ownerId);
			if (rows != null && rows.remove(normalizedPk) != null) {
				return true;
			}
		}
		boolean removed = false;
		for (Map<Object, byte[]> rows : byOwner.values()) {
			if (rows.remove(normalizedPk) != null) {
				removed = true;
			}
		}
		return removed;
	}

	private static Object normalizePrimaryKey(Object pk) {
		if (pk instanceof Object[] arr) {
			return java.util.Arrays.asList(arr);
		}
		return pk;
	}

	private static DbEntity findFirstDbEntity(Object... args) {
		if (args == null) {
			return null;
		}
		for (Object arg : args) {
			if (arg instanceof DbEntity entity) {
				return entity;
			}
		}
		return null;
	}

	private static long extractOwnerId(Object... args) {
		DbEntity entity = findFirstDbEntity(args);
		if (entity != null) {
			return entity.ownerId();
		}
		if (args != null && args.length >= 1 && args[0] instanceof Long id) {
			return id;
		}
		return 0L;
	}
}
