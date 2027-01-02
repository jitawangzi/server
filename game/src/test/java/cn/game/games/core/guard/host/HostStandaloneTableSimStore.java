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
		List<byte[]> snapshotBytes;
		synchronized (rows) {
			snapshotBytes = new ArrayList<>(rows.values());
		}
		List<E> result = new ArrayList<>(snapshotBytes.size());
		for (byte[] bytes : snapshotBytes) {
			Object restored;
			try {
				restored = CborSnappyUtil.decompress(bytes);
			} catch (Exception e) {
				log.error("冷读独立分表行反序列化失败 mapper={} ownerId={} entityClass={}",
						mapperClass.getSimpleName(), ownerId, entityClass.getSimpleName(), e);
				throw new IllegalStateException("独立分表仿真库冷读反序列化失败", e);
			}
			if (!entityClass.isInstance(restored)) {
				throw new IllegalStateException("STANDALONE_ENTITY_TYPE_MISMATCH: mapper="
						+ mapperClass.getSimpleName() + ", expected=" + entityClass.getName()
						+ ", actual=" + (restored != null ? restored.getClass().getName() : "null"));
			}
			result.add(entityClass.cast(restored));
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
		Object result = applyOperation(ownerId, mapperClass, method, false, args);
		return Future.succeededFuture((T) result);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> T invokeSync(Class<?> mapperClass, String method, Object... args) {
		long ownerId = extractOwnerId(method, args);
		return (T) applyOperation(ownerId, mapperClass, method, true, args);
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
				if (task == null) {
					continue;
				}
				results.add(applyOperation(extractOwnerId(task.getMethod(), task.getArg()), task.getMapper(), task.getMethod(), true, task.getArg()));
			}
		}
		return results;
	}

	@Override
	public Future<Object> insertBatch(Class<?> mapper, List<? extends DbEntity> list) {
		return Future.succeededFuture(insertBatchAtomic(mapper, list, false, 0L));
	}

	@Override
	public Future<Object> deleteBatch(Class<?> mapper, List<? extends DbEntity> list) {
		int deleted = 0;
		if (list != null) {
			for (DbEntity entity : list) {
				if (entity != null && deleteEntity(mapper, resolveEffectiveOwnerId(entity, 0L), entity.primaryKey())) {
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

	private Object applyOperation(long ownerId, Class<?> mapperClass, String method, boolean callBeforeSave, Object... args) {
		if (mapperClass == null || method == null) {
			return null;
		}
		if (MapperConstant.insertBatch.equals(method)) {
			return insertBatchAtomic(mapperClass, extractDbEntityList(args), callBeforeSave, ownerId);
		}
		if (MapperConstant.updateBatch.equals(method)) {
			int updated = 0;
			for (DbEntity entity : extractDbEntityList(args)) {
				if (entity != null && updateExistingEntity(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity, callBeforeSave)) {
					updated++;
				}
			}
			return updated;
		}
		if (MapperConstant.deleteBatch.equals(method)) {
			int deleted = 0;
			for (DbEntity entity : extractDbEntityList(args)) {
				if (entity != null && deleteEntity(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity.primaryKey())) {
					deleted++;
				}
			}
			return deleted;
		}
		if (MapperConstant.insert.equals(method) || (method.startsWith("insert") && !method.contains("OrUpdate"))) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				insertEntityStrict(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity, callBeforeSave);
				return 1;
			}
			return 0;
		}
		if (MapperConstant.insertOrUpdate.equals(method) || method.contains("OrUpdate")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				upsertEntity(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity, callBeforeSave);
				return 1;
			}
			return 0;
		}
		if (MapperConstant.updateByPrimaryKey.equals(method) || method.startsWith("update")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				return updateExistingEntity(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity, callBeforeSave) ? 1 : 0;
			}
			return 0;
		}
		if (MapperConstant.deleteByPlayerId.equals(method) || MapperConstant.deletePlayerData.equals(method)) {
			long targetPid = (args != null && args.length >= 1 && args[0] instanceof Long pid) ? pid : ownerId;
			if (targetPid > 0L) {
				int before = rowCount(mapperClass, targetPid);
				clearPlayerRows(mapperClass, targetPid);
				return before;
			}
			return 0;
		}
		if (MapperConstant.deleteByPrimaryKey.equals(method) || method.startsWith("delete")) {
			DbEntity entity = findFirstDbEntity(args);
			if (entity != null) {
				return deleteEntity(mapperClass, resolveEffectiveOwnerId(entity, ownerId), entity.primaryKey()) ? 1 : 0;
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

	private int insertBatchAtomic(Class<?> mapperClass, List<? extends DbEntity> list, boolean callBeforeSave, long fallbackOwnerId) {
		if (list == null || list.isEmpty()) {
			return 0;
		}
		List<DbEntity> nonNull = new ArrayList<>(list.size());
		for (DbEntity e : list) {
			if (e != null) {
				nonNull.add(e);
			}
		}
		if (nonNull.isEmpty()) {
			return 0;
		}
		Map<Long, Map<Object, byte[]>> byOwner = tables.computeIfAbsent(
				mapperClass, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
		synchronized (byOwner) {
			java.util.Set<String> seenInBatch = new java.util.HashSet<>();
			List<Object[]> staged = new ArrayList<>(nonNull.size());
			for (DbEntity entity : nonNull) {
				long oid = resolveEffectiveOwnerId(entity, fallbackOwnerId);
				Object pk = normalizePrimaryKey(entity.primaryKey());
				String batchKey = oid + "#" + pk;
				if (!seenInBatch.add(batchKey)) {
					throw new IllegalStateException("DUPLICATE_PRIMARY_KEY: 批量插入内存在重复主键 mapper="
							+ mapperClass.getSimpleName() + ", ownerId=" + oid + ", pk=" + pk);
				}
				Map<Object, byte[]> existingRows = byOwner.get(oid);
				if (existingRows != null && existingRows.containsKey(pk)) {
					throw new IllegalStateException("DUPLICATE_PRIMARY_KEY: 独立分表重复插入主键 mapper="
							+ mapperClass.getSimpleName() + ", ownerId=" + oid + ", pk=" + pk);
				}
				staged.add(new Object[] { oid, pk, snapshotEntity(mapperClass, entity, callBeforeSave) });
			}
			for (Object[] entry : staged) {
				long oid = (Long) entry[0];
				Object pk = entry[1];
				byte[] snap = (byte[]) entry[2];
				byOwner.computeIfAbsent(oid, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()))
						.put(pk, snap);
			}
			return staged.size();
		}
	}

	private static List<DbEntity> extractDbEntityList(Object... args) {
		List<DbEntity> out = new ArrayList<>();
		if (args == null) {
			return out;
		}
		for (Object arg : args) {
			if (arg instanceof java.util.Collection<?> col) {
				for (Object item : col) {
					if (item instanceof DbEntity de) {
						out.add(de);
					}
				}
			} else if (arg instanceof DbEntity de) {
				out.add(de);
			}
		}
		return out;
	}

	private byte[] snapshotEntity(Class<?> mapperClass, DbEntity entity, boolean callBeforeSave) {
		try {
			if (callBeforeSave) {
				entity.beforeSave();
			}
			return CborSnappyUtil.compress(entity);
		} catch (Exception e) {
			log.error("独立分表仿真存储序列化实体失败 mapper={} ownerId={} pk={}",
					mapperClass.getSimpleName(), resolveEffectiveOwnerId(entity, 0L), entity.primaryKey(), e);
			throw new IllegalStateException("独立分表仿真存储写入失败", e);
		}
	}

	private void insertEntityStrict(Class<?> mapperClass, long ownerId, DbEntity entity, boolean callBeforeSave) {
		byte[] snapshot = snapshotEntity(mapperClass, entity, callBeforeSave);
		Object pk = normalizePrimaryKey(entity.primaryKey());
		Map<Long, Map<Object, byte[]>> byOwner = tables.computeIfAbsent(
				mapperClass, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
		synchronized (byOwner) {
			Map<Object, byte[]> rows = byOwner.computeIfAbsent(
					ownerId, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
			if (rows.putIfAbsent(pk, snapshot) != null) {
				throw new IllegalStateException("DUPLICATE_PRIMARY_KEY: 独立分表重复插入主键 mapper="
						+ mapperClass.getSimpleName() + ", ownerId=" + ownerId + ", pk=" + pk);
			}
		}
	}

	private void upsertEntity(Class<?> mapperClass, long ownerId, DbEntity entity, boolean callBeforeSave) {
		byte[] snapshot = snapshotEntity(mapperClass, entity, callBeforeSave);
		Map<Long, Map<Object, byte[]>> byOwner = tables.computeIfAbsent(
				mapperClass, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
		synchronized (byOwner) {
			Map<Object, byte[]> rows = byOwner.computeIfAbsent(
					ownerId, ignored -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
			rows.put(normalizePrimaryKey(entity.primaryKey()), snapshot);
		}
	}

	private boolean updateExistingEntity(Class<?> mapperClass, long ownerId, DbEntity entity, boolean callBeforeSave) {
		Map<Long, Map<Object, byte[]>> byOwner = tables.get(mapperClass);
		if (byOwner == null) {
			return false;
		}
		Object pk = normalizePrimaryKey(entity.primaryKey());
		synchronized (byOwner) {
			Map<Object, byte[]> rows = byOwner.get(ownerId);
			if (rows == null || !rows.containsKey(pk)) {
				return false;
			}
			byte[] snapshot = snapshotEntity(mapperClass, entity, callBeforeSave);
			return rows.replace(pk, snapshot) != null;
		}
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
		synchronized (byOwner) {
			if (ownerId > 0L) {
				Map<Object, byte[]> rows = byOwner.get(ownerId);
				if (rows != null) {
					found = rows.get(normalizedPk);
				}
			} else {
				for (Map<Object, byte[]> rows : byOwner.values()) {
					byte[] candidate = rows.get(normalizedPk);
					if (candidate != null) {
						found = candidate;
						break;
					}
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
		synchronized (byOwner) {
			if (ownerId > 0L) {
				Map<Object, byte[]> rows = byOwner.get(ownerId);
				return rows != null && rows.remove(normalizedPk) != null;
			}
			boolean removed = false;
			for (Map<Object, byte[]> rows : byOwner.values()) {
				if (rows.remove(normalizedPk) != null) {
					removed = true;
				}
			}
			return removed;
		}
	}

	private static long resolveEffectiveOwnerId(DbEntity entity, long hintOwnerId) {
		if (entity != null) {
			long resolved = cn.game.games.util.DAO.resolveOwnerId(entity);
			if (resolved > 0L) {
				return resolved;
			}
		}
		return hintOwnerId;
	}

	private static Object normalizePrimaryKey(Object pk) {
		if (pk == null) {
			return null;
		}
		if (pk instanceof Object[] arr) {
			if (arr.length == 1) {
				return normalizePrimaryKey(arr[0]);
			}
			List<Object> normalized = new ArrayList<>(arr.length);
			for (Object elem : arr) {
				normalized.add(normalizePrimaryKey(elem));
			}
			return normalized;
		}
		if (pk.getClass().isArray()) {
			int len = java.lang.reflect.Array.getLength(pk);
			List<Object> normalized = new ArrayList<>(len);
			for (int i = 0; i < len; i++) {
				normalized.add(java.lang.reflect.Array.get(pk, i));
			}
			return normalized;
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

	private static long extractOwnerId(String method, Object... args) {
		DbEntity entity = findFirstDbEntity(args);
		if (entity != null) {
			return cn.game.games.util.DAO.resolveOwnerId(entity);
		}
		if ((MapperConstant.selectByPlayerId.equals(method) || "deleteByPlayerId".equals(method))
				&& args != null && args.length >= 1 && args[0] instanceof Long id) {
			return id;
		}
		return 0L;
	}
}
