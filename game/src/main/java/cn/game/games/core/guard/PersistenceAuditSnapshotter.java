package cn.game.games.core.guard;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreType;
import com.google.protobuf.Message;

import cn.game.core.guard.ArchitectureGuardExempt;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.PlayerEventHandler;
import cn.game.games.net.game.helper.PaymentDedupStore;
import cn.game.games.net.game.module.recharge.PaymentCompletion;

/**
 * 双域持久化审计快照采集器（主表 CBOR 域 + 独立分表 {@link DbEntity} 域）。
 * 与仅服务 GM 探查的 {@link BasePlayerModule#inspectState()} 解耦：
 * 顶层主表域强制采集子类声明的 {@code transient}/{@code @JsonIgnore} 非豁免业务字段以检出误标，
 * 嵌套对象（{@code depth >= 1}）跳过运行态引用与懒解析缓存，并保证容器遍历顺序确定性。
 */
public final class PersistenceAuditSnapshotter {

	private static final Logger log = LoggerFactory.getLogger(PersistenceAuditSnapshotter.class);

	/** 嵌套对象最大递归深度（depth=0 为模块直接声明字段） */
	public static final int MAX_DEPTH = 8;
	/** 单个集合/Map/数组最大采集元素上限 */
	public static final int MAX_ELEMENTS = 200;

	/** 不透明系统及框架包名前缀 */
	private static final String[] OPAQUE_PACKAGE_PREFIXES = {
			"java.", "javax.", "sun.", "jdk.", "io.netty.", "io.vertx.", "org.slf4j."
	};

	/**
	 * 受控冻结白名单：经全仓 59 个模块子类逐一核实的 14 项历史合法非持久化运行态/派生索引/句柄字段。
	 * 按 declaringClass.getName() + "#" + field.getName() 精确匹配，严禁通配符或未经评审扩容。
	 */
	public static final Set<String> LEGACY_TRANSIENT_RUNTIME_FIELDS = Set.of(
			"cn.game.games.net.game.module.item.AbstractItemNoStackModule#id_items",
			"cn.game.games.net.game.module.battle.BattleModule#lastBattleRewards",
			"cn.game.games.net.game.module.battle.BattleModule#attackingUid",
			"cn.game.games.net.game.module.battle.BattleModule#randomSeed",
			"cn.game.games.net.game.module.battle.BattleModule#reliveCountPerBattle",
			"cn.game.games.net.game.module.battle.BattleModule#adRogueCountPerBattle",
			"cn.game.games.net.game.module.friend.FriendModule#myApplications",
			"cn.game.games.net.game.module.ginseng.GinsengTreeModule#fruitTimer",
			"cn.game.games.net.game.module.shop.limitedtimegift.LimitedTimeGiftModule#limitedTimeGiftCheck",
			"cn.game.games.net.game.module.currency.MoneyRecoverModule#timerTask",
			"cn.game.games.net.game.module.pvp.OfflineBattleModule#usedPidList",
			"cn.game.games.net.game.module.pvp.OfflineBattleModule#tempRefreshList",
			"cn.game.games.net.game.module.pvp.OfflineBattleModule#inBattlePlayer",
			"cn.game.games.net.game.module.quest.QuestModule#challenges");

	/** 归属于独立分表 DbEntity 域的 6 个存量字段，排除出主表 CBOR 域由独立表域按 Mapper 校验 */
	public static final Set<String> STANDALONE_TABLE_FIELDS = Set.of(
			"cn.game.games.net.game.module.battle.BattleModule#helpData",
			"cn.game.games.net.game.module.friend.FriendModule#friends",
			"cn.game.games.net.game.module.friend.FriendModule#applications",
			"cn.game.games.net.game.module.guild.GuildModule#guildJoin",
			"cn.game.games.net.game.module.mail.MailModule#mails",
			"cn.game.games.net.game.module.mail.MailModule#notice");

	/** 独立表实体类 -> Mapper 类缓存（使用 Void.class 作为无 Mapper 占位哨兵） */
	private static final ConcurrentHashMap<Class<?>, Class<?>> ENTITY_MAPPER_CACHE = new ConcurrentHashMap<>();
	/** 无对应 Mapper 时的缓存哨兵类 */
	private static final Class<?> NO_MAPPER = Void.class;

	private PersistenceAuditSnapshotter() {
	}

	/**
	 * 判定模块是否纳入主表 CBOR 域持久化往返审计。
	 *
	 * @param module 待判定模块实例
	 * @return true 表示纳入主表审计
	 */
	public static boolean isMainDomainAuditable(BasePlayerModule module) {
		if (module == null) {
			return false;
		}
		Class<?> clazz = module.getClass();
		if (clazz.isAnnotationPresent(JsonIgnoreType.class)) {
			return false;
		}
		if (GuardEnforcementMode.isExemptForRule(clazz, ArchitectureGuardExempt.RULE_RUNTIME_PERSISTENCE_AUDIT)) {
			return false;
		}
		return true;
	}

	/**
	 * 采集指定模块的主表 CBOR 域顶层字段快照。
	 *
	 * @param module 目标玩家模块
	 * @return 主表字段名 -> 确定性快照值；不参与主表审计时返回 null
	 */
	public static Map<String, Object> extractMainDomainSnapshot(BasePlayerModule module) {
		if (!isMainDomainAuditable(module)) {
			return null;
		}
		Set<Class<?>> declaredStandaloneMappers = collectDeclaredStandaloneMappers(module);
		Map<String, Object> snapshot = new LinkedHashMap<>();
		IdentityHashMap<Object, Boolean> activeAncestors = new IdentityHashMap<>();
		activeAncestors.put(module, Boolean.TRUE);
		try {
			for (Class<?> cursor = module.getClass();
					cursor != null && cursor != BasePlayerModule.class && cursor != Object.class;
					cursor = cursor.getSuperclass()) {
				for (Field field : cursor.getDeclaredFields()) {
					int modifiers = field.getModifiers();
					if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
						continue;
					}
					if (shouldExcludeFromMainDomain(cursor, field, declaredStandaloneMappers)) {
						continue;
					}
					String fieldName = field.getName();
					if (snapshot.containsKey(fieldName)) {
						continue;
					}
					try {
						field.setAccessible(true);
						Object value = field.get(module);
						snapshot.put(fieldName, toDeterministicSnapshot(value, 1, activeAncestors));
					} catch (Throwable t) {
						rethrowIfInvariant(t);
						log.warn("主表持久化快照读取字段失败 module={} field={}", module.getClass().getSimpleName(), fieldName, t);
						snapshot.put(fieldName, Map.of("_snapshotError", formatError(t)));
					}
				}
			}
		} finally {
			activeAncestors.remove(module);
		}
		return snapshot;
	}

	private static Set<Class<?>> collectDeclaredStandaloneMappers(BasePlayerModule module) {
		if (module == null || !module.alwaysStoreDataInStandaloneTable()) {
			return Set.of();
		}
		Class<?>[] mappers = module.getConfiguredDbMapperClasses();
		if (mappers == null || mappers.length == 0) {
			return Set.of();
		}
		Set<Class<?>> set = new HashSet<>();
		for (Class<?> mapper : mappers) {
			if (mapper != null) {
				set.add(mapper);
			}
		}
		return set;
	}

	/**
	 * 采集独立表/混合模块中归属各 {@code Mapper} 的 {@link DbEntity} 子快照。
	 *
	 * @param module 目标玩家模块
	 * @return Mapper 类 ->（字段名 -> 确定性快照值）
	 */
	public static Map<Class<?>, Map<String, Object>> extractStandaloneByMapper(BasePlayerModule module) {
		Map<Class<?>, Map<String, Object>> result = new LinkedHashMap<>();
		Set<Class<?>> declaredMapperSet = collectDeclaredStandaloneMappers(module);
		if (declaredMapperSet.isEmpty()) {
			return result;
		}
		IdentityHashMap<Object, Boolean> activeAncestors = new IdentityHashMap<>();
		activeAncestors.put(module, Boolean.TRUE);
		try {
			for (Class<?> cursor = module.getClass();
					cursor != null && cursor != BasePlayerModule.class && cursor != Object.class;
					cursor = cursor.getSuperclass()) {
				for (Field field : cursor.getDeclaredFields()) {
					int modifiers = field.getModifiers();
					if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
						continue;
					}
					Class<?> matchedMapper = resolveStandaloneFieldMapper(cursor, field, declaredMapperSet);
					if (matchedMapper == null) {
						continue;
					}
					try {
						field.setAccessible(true);
						Object value = field.get(module);
						Map<String, Object> mapperFields = result.computeIfAbsent(matchedMapper, ignored -> new LinkedHashMap<>());
						mapperFields.putIfAbsent(field.getName(), toDeterministicSnapshot(value, 1, activeAncestors));
					} catch (Throwable t) {
						rethrowIfInvariant(t);
						log.warn("独立表持久化快照读取字段失败 module={} field={} mapper={}",
								module.getClass().getSimpleName(), field.getName(), matchedMapper.getSimpleName(), t);
						Map<String, Object> mapperFields = result.computeIfAbsent(matchedMapper, ignored -> new LinkedHashMap<>());
						mapperFields.putIfAbsent(field.getName(), Map.of("_snapshotError", formatError(t)));
					}
				}
			}
		} finally {
			activeAncestors.remove(module);
		}
		return result;
	}

	/**
	 * 将任意对象转换为确定性、带深度与环检测保护的快照值树。
	 * 值类型（Date/UUID/TemporalAccessor/AtomicBoolean/Optional）必须先于不透明包过滤处理。
	 *
	 * @param value 待转换对象
	 * @param depth 当前递归深度（顶层模块字段值为 1）
	 * @param activeAncestors 当前递归祖先链集合
	 * @return 可安全进行深度 {@code equals} 比对的快照对象
	 */
	public static Object toDeterministicSnapshot(Object value, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		if (value == null) {
			return null;
		}
		if (depth > MAX_DEPTH) {
			return "<maxDepth>";
		}
		// 原子数值类继承 Number 但未覆写 equals，必须先提取快照值避免引用相等导致漏检或冷读假阳性
		if (value instanceof AtomicInteger atomicInteger) {
			return atomicInteger.get();
		}
		if (value instanceof AtomicLong atomicLong) {
			return atomicLong.get();
		}
		if (value instanceof LongAdder longAdder) {
			return longAdder.sum();
		}
		if (value instanceof DoubleAdder doubleAdder) {
			return doubleAdder.sum();
		}
		if (value instanceof Boolean || value instanceof Number || value instanceof Character || value instanceof String) {
			return value;
		}
		if (value instanceof Enum<?> e) {
			return e.name();
		}
		// 优先保留常用值类型语义，避免被后续 java./javax. 不透明包名过滤折叠为 <opaque:...>
		if (value instanceof Date date) {
			return "Date:" + date.getTime();
		}
		if (value instanceof UUID uuid) {
			return "UUID:" + uuid;
		}
		if (value instanceof TemporalAccessor temporal) {
			return value.getClass().getSimpleName() + ":" + temporal;
		}
		if (value instanceof AtomicBoolean atomicBoolean) {
			return atomicBoolean.get();
		}
		if (value instanceof Optional<?> optional) {
			return optional.isPresent() ? toDeterministicSnapshot(optional.get(), depth + 1, activeAncestors) : null;
		}
		if (value instanceof Message protoMessage) {
			return "Proto:" + protoMessage.getClass().getName() + ":" + Base64.getEncoder().encodeToString(protoMessage.toByteArray());
		}
		if (value instanceof Player || value instanceof Logger) {
			return "<skipped:" + value.getClass().getSimpleName() + ">";
		}
		if (activeAncestors.containsKey(value)) {
			return "<circular:" + value.getClass().getSimpleName() + ">";
		}

		activeAncestors.put(value, Boolean.TRUE);
		try {
			if (value instanceof Map<?, ?> map) {
				return convertMap(map, depth, activeAncestors);
			}
			if (value instanceof Set<?> set) {
				return convertSet(set, depth, activeAncestors);
			}
			if (value instanceof Collection<?> collection) {
				return convertCollection(collection, depth, activeAncestors);
			}
			if (value.getClass().isArray()) {
				return convertArray(value, depth, activeAncestors);
			}
			if (isOpaquePackageType(value.getClass())) {
				return "<opaque:" + value.getClass().getSimpleName() + ">";
			}
			return convertPojo(value, depth, activeAncestors);
		} catch (Throwable t) {
			rethrowIfInvariant(t);
			log.warn("转换确定性持久化快照异常 valueType={}", value.getClass().getName(), t);
			return Map.of("_snapshotError", formatError(t));
		} finally {
			activeAncestors.remove(value);
		}
	}

	private static Map<String, Object> convertMap(Map<?, ?> map, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		Map<String, Object> result = new LinkedHashMap<>();
		List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
		// 非保序 Map 或超限需截断时按键字典序排序，防止 HashMap 与 CBOR 反序列化后的 LinkedHashMap 截断子集不一致
		if (entries.size() > MAX_ELEMENTS || (!(map instanceof LinkedHashMap<?, ?>) && !(map instanceof SortedMap<?, ?>))) {
			entries.sort(Comparator.comparing(e -> e.getKey() == null ? "null" : String.valueOf(e.getKey())));
		}
		int count = 0;
		for (Map.Entry<?, ?> entry : entries) {
			if (count >= MAX_ELEMENTS) {
				result.put("_truncated", true);
				result.put("_totalSize", map.size());
				break;
			}
			String key = entry.getKey() == null ? "null" : String.valueOf(entry.getKey());
			result.put(key, toDeterministicSnapshot(entry.getValue(), depth + 1, activeAncestors));
			count++;
		}
		return result;
	}

	private static List<Object> convertSet(Set<?> set, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		List<Object> converted = new ArrayList<>(Math.min(set.size(), MAX_ELEMENTS + 1));
		// 统一预计算 (sortKey, snapshot) 避免 Comparator 重复执行 toString()，并消除 LinkedHashSet/HashSet 顺序差异假阳性
		List<Map.Entry<String, Object>> keyedItems = new ArrayList<>(set.size());
		for (Object item : set) {
			Object snap = toDeterministicSnapshot(item, depth + 1, activeAncestors);
			keyedItems.add(new java.util.AbstractMap.SimpleImmutableEntry<>(String.valueOf(snap), snap));
		}
		keyedItems.sort(Comparator.comparing(Map.Entry::getKey));
		int limit = Math.min(keyedItems.size(), MAX_ELEMENTS);
		for (int i = 0; i < limit; i++) {
			converted.add(keyedItems.get(i).getValue());
		}
		if (keyedItems.size() > MAX_ELEMENTS) {
			converted.add(Map.of("_truncated", true, "_totalSize", keyedItems.size()));
		}
		return converted;
	}

	private static List<Object> convertCollection(Collection<?> collection, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		List<Object> result = new ArrayList<>(Math.min(collection.size(), MAX_ELEMENTS + 1));
		int count = 0;
		for (Object item : collection) {
			if (count >= MAX_ELEMENTS) {
				result.add(Map.of("_truncated", true, "_totalSize", collection.size()));
				break;
			}
			result.add(toDeterministicSnapshot(item, depth + 1, activeAncestors));
			count++;
		}
		return result;
	}

	private static List<Object> convertArray(Object array, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		int length = Array.getLength(array);
		int limit = Math.min(length, MAX_ELEMENTS);
		List<Object> result = new ArrayList<>(limit + (length > MAX_ELEMENTS ? 1 : 0));
		for (int i = 0; i < limit; i++) {
			result.add(toDeterministicSnapshot(Array.get(array, i), depth + 1, activeAncestors));
		}
		if (length > MAX_ELEMENTS) {
			result.add(Map.of("_truncated", true, "_totalSize", length));
		}
		return result;
	}

	private static Map<String, Object> convertPojo(Object pojo, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		Map<String, Object> result = new LinkedHashMap<>();
		int fieldCount = 0;
		for (Class<?> cursor = pojo.getClass(); cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
			if (isOpaquePackageType(cursor)) {
				break;
			}
			for (Field field : cursor.getDeclaredFields()) {
				int modifiers = field.getModifiers();
				if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers) || field.isSynthetic()) {
					continue;
				}
				if (field.isAnnotationPresent(JsonIgnore.class)) {
					continue;
				}
				if (Player.class.isAssignableFrom(field.getType()) || Logger.class.isAssignableFrom(field.getType())) {
					continue;
				}
				String name = field.getName();
				if (result.containsKey(name)) {
					continue;
				}
				if (fieldCount >= MAX_ELEMENTS) {
					result.put("_truncated", true);
					return result;
				}
				fieldCount++;
				try {
					field.setAccessible(true);
					result.put(name, toDeterministicSnapshot(field.get(pojo), depth + 1, activeAncestors));
				} catch (Throwable t) {
					rethrowIfInvariant(t);
					log.warn("读取嵌套对象快照字段失败 type={} field={}", pojo.getClass().getSimpleName(), name, t);
					result.put(name, Map.of("_snapshotError", formatError(t)));
				}
			}
		}
		return result;
	}

	private static boolean shouldExcludeFromMainDomain(
			Class<?> declaringClass,
			Field field,
			Set<Class<?>> declaredStandaloneMappers) {
		String key = declaringClass.getName() + "#" + field.getName();
		if (STANDALONE_TABLE_FIELDS.contains(key)) {
			return true;
		}
		if (!declaredStandaloneMappers.isEmpty()
				&& resolveStandaloneFieldMapper(declaringClass, field, declaredStandaloneMappers) != null) {
			return true;
		}
		if (LEGACY_TRANSIENT_RUNTIME_FIELDS.contains(key)) {
			return true;
		}
		if (GuardEnforcementMode.isExemptForRule(field, ArchitectureGuardExempt.RULE_RUNTIME_PERSISTENCE_AUDIT)) {
			return true;
		}
		if (field.isAnnotationPresent(Deprecated.class) && field.isAnnotationPresent(JsonIgnore.class)) {
			return true;
		}
		return isRuntimeHandleField(field);
	}

	private static boolean isRuntimeHandleField(Field field) {
		Class<?> rawType = field.getType();
		if (isRuntimeHandleType(rawType)) {
			return true;
		}
		Type genericType = field.getGenericType();
		if (genericType instanceof ParameterizedType pt) {
			for (Type arg : pt.getActualTypeArguments()) {
				if (arg instanceof Class<?> argClass && isRuntimeHandleType(argClass)) {
					return true;
				}
				if (arg instanceof ParameterizedType nestedPt && nestedPt.getRawType() instanceof Class<?> rawArg
						&& isRuntimeHandleType(rawArg)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isRuntimeHandleType(Class<?> type) {
		return Player.class.isAssignableFrom(type)
				|| Logger.class.isAssignableFrom(type)
				|| PlayerEventHandler.class.isAssignableFrom(type)
				|| io.vertx.core.Future.class.isAssignableFrom(type)
				|| io.vertx.core.Promise.class.isAssignableFrom(type)
				|| Future.class.isAssignableFrom(type)
				|| PaymentCompletion.class.isAssignableFrom(type)
				|| PaymentDedupStore.Completion.class.isAssignableFrom(type);
	}

	private static Class<?> resolveStandaloneFieldMapper(Class<?> declaringClass, Field field, Set<Class<?>> declaredMappers) {
		Class<?> entityClass = extractDbEntityClass(field);
		if (entityClass == null) {
			return null;
		}
		String key = declaringClass.getName() + "#" + field.getName();
		if (!STANDALONE_TABLE_FIELDS.contains(key)
				&& !Modifier.isTransient(field.getModifiers())
				&& !field.isAnnotationPresent(JsonIgnore.class)) {
			return null;
		}
		Class<?> mapper = ENTITY_MAPPER_CACHE.computeIfAbsent(entityClass, cls -> {
			try {
				Constructor<?> ctor = cls.getDeclaredConstructor();
				ctor.setAccessible(true);
				DbEntity sample = (DbEntity) ctor.newInstance();
				Class<?> resolved = sample.getMapperClass();
				return resolved != null ? resolved : NO_MAPPER;
			} catch (Throwable t) {
				rethrowIfInvariant(t);
				log.warn("解析独立表实体 Mapper 失败 entity={} field={}", cls.getName(), field.getName(), t);
				return NO_MAPPER;
			}
		});
		if (mapper != NO_MAPPER && declaredMappers.contains(mapper)) {
			return mapper;
		}
		return null;
	}

	private static Class<?> extractDbEntityClass(Field field) {
		Class<?> fromRaw = extractDbEntityClassFromType(field.getType());
		if (fromRaw != null) {
			return fromRaw;
		}
		return extractDbEntityClassFromType(field.getGenericType());
	}

	/**
	 * 递归解析原始类型、数组、泛型数组、通配符与多层嵌套泛型参数中的具体 {@link DbEntity} 子类。
	 */
	private static Class<?> extractDbEntityClassFromType(Type type) {
		if (type == null) {
			return null;
		}
		if (type instanceof Class<?> cls) {
			if (cls.isArray()) {
				return extractDbEntityClassFromType(cls.getComponentType());
			}
			if (DbEntity.class.isAssignableFrom(cls) && !Modifier.isAbstract(cls.getModifiers()) && !cls.isInterface()) {
				return cls;
			}
			return null;
		}
		if (type instanceof GenericArrayType genericArray) {
			return extractDbEntityClassFromType(genericArray.getGenericComponentType());
		}
		if (type instanceof WildcardType wildcard) {
			for (Type upper : wildcard.getUpperBounds()) {
				Class<?> matched = extractDbEntityClassFromType(upper);
				if (matched != null) {
					return matched;
				}
			}
			for (Type lower : wildcard.getLowerBounds()) {
				Class<?> matched = extractDbEntityClassFromType(lower);
				if (matched != null) {
					return matched;
				}
			}
			return null;
		}
		if (type instanceof ParameterizedType pt) {
			Class<?> raw = extractDbEntityClassFromType(pt.getRawType());
			if (raw != null) {
				return raw;
			}
			for (Type arg : pt.getActualTypeArguments()) {
				Class<?> matched = extractDbEntityClassFromType(arg);
				if (matched != null) {
					return matched;
				}
			}
		}
		return null;
	}

	private static boolean isOpaquePackageType(Class<?> type) {
		String name = type.getName();
		for (String prefix : OPAQUE_PACKAGE_PREFIXES) {
			if (name.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	private static void rethrowIfInvariant(Throwable t) {
		ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
		if (invariant != null) {
			throw invariant;
		}
	}

	private static String formatError(Throwable t) {
		return t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage());
	}
}
