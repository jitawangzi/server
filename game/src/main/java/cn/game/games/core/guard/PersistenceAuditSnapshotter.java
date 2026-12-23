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
import java.util.Arrays;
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
	/** 按类缓存已过滤、已排序且已尝试解锁访问权的非 static、非 synthetic 声明字段 */
	private static final ClassValue<Field[]> DECLARED_FIELDS_CACHE = new ClassValue<>() {
		@Override
		protected Field[] computeValue(Class<?> type) {
			Field[] raw = type.getDeclaredFields();
			List<Field> filtered = new ArrayList<>(raw.length);
			for (Field field : raw) {
				int modifiers = field.getModifiers();
				if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
					continue;
				}
				if (!field.trySetAccessible()) {
					log.warn("快照字段受 JDK 模块强封装限制无法解锁访问，跳过缓存 type={} field={}",
							type.getName(), field.getName());
					continue;
				}
				filtered.add(field);
			}
			filtered.sort(Comparator.comparing(Field::getName));
			return filtered.toArray(new Field[0]);
		}
	};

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
				for (Field field : DECLARED_FIELDS_CACHE.get(cursor)) {
					if (shouldExcludeFromMainDomain(cursor, field, declaredStandaloneMappers)) {
						continue;
					}
					String fieldName = field.getName();
					String snapshotKey = snapshot.containsKey(fieldName)
							? cursor.getSimpleName() + "#" + fieldName
							: fieldName;
					try {
						Object value = field.get(module);
						snapshot.put(snapshotKey, toDeterministicSnapshot(value, 1, activeAncestors));
					} catch (Throwable t) {
						rethrowIfInvariant(t);
						log.warn("主表持久化快照读取字段失败 module={} field={}", module.getClass().getSimpleName(), snapshotKey, t);
						snapshot.put(snapshotKey, Map.of("_snapshotError", formatError(t)));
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
				for (Field field : DECLARED_FIELDS_CACHE.get(cursor)) {
					Class<?> matchedMapper = resolveStandaloneFieldMapper(cursor, field, declaredMapperSet);
					if (matchedMapper == null) {
						continue;
					}
					try {
						Object value = field.get(module);
						Map<String, Object> mapperFields = result.computeIfAbsent(matchedMapper, ignored -> new LinkedHashMap<>());
						String fieldName = field.getName();
						String key = mapperFields.containsKey(fieldName)
								? cursor.getSimpleName() + "#" + fieldName
								: fieldName;
						mapperFields.put(key, toDeterministicSnapshot(value, 1, activeAncestors));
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
		// 原子数值类继承 Number 但未覆写 equals，必须先提取归一化值避免引用相等或 Integer/Long 类型不匹配误报
		if (value instanceof AtomicInteger atomicInteger) {
			return (long) atomicInteger.get();
		}
		if (value instanceof AtomicLong atomicLong) {
			return atomicLong.get();
		}
		if (value instanceof LongAdder longAdder) {
			return longAdder.sum();
		}
		if (value instanceof DoubleAdder doubleAdder) {
			double sum = doubleAdder.sum();
			return sum == 0.0d ? 0.0d : sum;
		}
		if (value instanceof java.math.BigDecimal decimal) {
			java.math.BigDecimal normalized = decimal.stripTrailingZeros();
			return normalized.compareTo(java.math.BigDecimal.ZERO) == 0 ? java.math.BigDecimal.ZERO : normalized;
		}
		// 归一化整型数值宽度与浮点 -0.0，避免 Object/Map<String, Object> 经 CBOR 反序列化出现 Long/Integer 窄化假阳性
		if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
			return ((Number) value).longValue();
		}
		if (value instanceof Float f) {
			return f == 0.0f ? 0.0f : f;
		}
		if (value instanceof Double d) {
			return d == 0.0d ? 0.0d : d;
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
		// 预提取规范键后再排序，将 formatTypedMapKey 调用次数从 O(N log N) 降至 O(N)，同时保持截断摘要完整确定性
		List<Map.Entry<String, Object>> keyedEntries = new ArrayList<>(map.size());
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			keyedEntries.add(new java.util.AbstractMap.SimpleImmutableEntry<>(formatTypedMapKey(entry.getKey()), entry.getValue()));
		}
		keyedEntries.sort(Comparator.comparing(Map.Entry::getKey));
		int count = 0;
		long digest = 1469598103934665603L;
		boolean truncated = false;
		for (Map.Entry<String, Object> entry : keyedEntries) {
			String baseKey = entry.getKey();
			String key = baseKey;
			// 若不同原始键格式化后冲突，追加确定性消歧后缀防止静默覆盖漏检
			if (result.containsKey(key)) {
				int suffix = 1;
				while (result.containsKey(baseKey + "#" + suffix)) {
					suffix++;
				}
				key = baseKey + "#" + suffix;
			}
			Object snap = toDeterministicSnapshot(entry.getValue(), depth + 1, activeAncestors);
			digest = mixDigest(digest, key);
			digest = mixDigest(digest, String.valueOf(snap));
			if (count < MAX_ELEMENTS) {
				result.put(key, snap);
			} else {
				truncated = true;
			}
			count++;
		}
		if (truncated) {
			result.put("_truncated", true);
			result.put("_totalSize", map.size());
			result.put("_digest", Long.toUnsignedString(digest, 16));
		}
		return result;
	}

	private static String formatTypedMapKey(Object key) {
		if (key == null) {
			return "<null>";
		}
		if (key instanceof String s) {
			return "S:" + s;
		}
		if (key instanceof Number n) {
			// 归一化整型宽度、-0.0、整值浮点与 BigDecimal 尾随零，同时与 String("1") 隔离
			if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long) {
				return "N:" + n.longValue();
			}
			if (n instanceof Double || n instanceof Float) {
				double d = n.doubleValue();
				if (d == 0.0d) {
					return "N:0";
				}
				if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
					return "N:" + (long) d;
				}
				return "N:" + d;
			}
			if (n instanceof java.math.BigDecimal bd) {
				java.math.BigDecimal stripped = bd.stripTrailingZeros();
				return "N:" + (stripped.compareTo(java.math.BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString());
			}
			return "N:" + n;
		}
		if (key instanceof Enum<?> e) {
			return "E:" + e.getClass().getSimpleName() + ":" + e.name();
		}
		return "O:" + key.getClass().getSimpleName() + ":" + key;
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
		long digest = 1469598103934665603L;
		int limit = Math.min(keyedItems.size(), MAX_ELEMENTS);
		for (int i = 0; i < keyedItems.size(); i++) {
			Map.Entry<String, Object> item = keyedItems.get(i);
			digest = mixDigest(digest, item.getKey());
			if (i < limit) {
				converted.add(item.getValue());
			}
		}
		if (keyedItems.size() > MAX_ELEMENTS) {
			converted.add(Map.of("_truncated", true, "_totalSize", keyedItems.size(),
					"_digest", Long.toUnsignedString(digest, 16)));
		}
		return converted;
	}

	private static List<Object> convertCollection(Collection<?> collection, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		List<Object> result = new ArrayList<>(Math.min(collection.size(), MAX_ELEMENTS + 1));
		int count = 0;
		long digest = 1469598103934665603L;
		boolean truncated = false;
		for (Object item : collection) {
			Object snap = toDeterministicSnapshot(item, depth + 1, activeAncestors);
			digest = mixDigest(digest, String.valueOf(snap));
			if (count < MAX_ELEMENTS) {
				result.add(snap);
			} else {
				truncated = true;
			}
			count++;
		}
		if (truncated) {
			result.add(Map.of("_truncated", true, "_totalSize", collection.size(),
					"_digest", Long.toUnsignedString(digest, 16)));
		}
		return result;
	}

	private static List<Object> convertArray(Object array, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		int length = Array.getLength(array);
		int limit = Math.min(length, MAX_ELEMENTS);
		List<Object> result = new ArrayList<>(limit + (length > MAX_ELEMENTS ? 1 : 0));
		long digest = 1469598103934665603L;
		for (int i = 0; i < length; i++) {
			Object snap = toDeterministicSnapshot(Array.get(array, i), depth + 1, activeAncestors);
			digest = mixDigest(digest, String.valueOf(snap));
			if (i < limit) {
				result.add(snap);
			}
		}
		if (length > MAX_ELEMENTS) {
			result.add(Map.of("_truncated", true, "_totalSize", length,
					"_digest", Long.toUnsignedString(digest, 16)));
		}
		return result;
	}

	/** FNV-1a 64 位增量摘要，确保超过 MAX_ELEMENTS 截断位之后的元素变更仍可确定性检出 */
	private static long mixDigest(long hash, String value) {
		long h = hash;
		if (value == null) {
			return (h ^ 0xFFL) * 1099511628211L;
		}
		for (int i = 0; i < value.length(); i++) {
			h ^= value.charAt(i);
			h *= 1099511628211L;
		}
		h ^= '|';
		h *= 1099511628211L;
		return h;
	}

	private static Map<String, Object> convertPojo(Object pojo, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		Map<String, Object> result = new LinkedHashMap<>();
		int fieldCount = 0;
		long digest = 1469598103934665603L;
		boolean truncated = false;
		for (Class<?> cursor = pojo.getClass(); cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
			if (isOpaquePackageType(cursor)) {
				break;
			}
			for (Field field : DECLARED_FIELDS_CACHE.get(cursor)) {
				if (Modifier.isTransient(field.getModifiers())) {
					continue;
				}
				if (field.isAnnotationPresent(JsonIgnore.class)) {
					continue;
				}
				if (Player.class.isAssignableFrom(field.getType()) || Logger.class.isAssignableFrom(field.getType())) {
					continue;
				}
				String name = field.getName();
				String snapshotKey = result.containsKey(name)
						? cursor.getSimpleName() + "#" + name
						: name;
				Object fieldSnap;
				try {
					fieldSnap = toDeterministicSnapshot(field.get(pojo), depth + 1, activeAncestors);
				} catch (Throwable t) {
					rethrowIfInvariant(t);
					log.warn("读取嵌套对象快照字段失败 type={} field={}", pojo.getClass().getSimpleName(), snapshotKey, t);
					fieldSnap = Map.of("_snapshotError", formatError(t));
				}
				digest = mixDigest(digest, snapshotKey);
				digest = mixDigest(digest, String.valueOf(fieldSnap));
				if (fieldCount < MAX_ELEMENTS) {
					result.put(snapshotKey, fieldSnap);
				} else {
					truncated = true;
				}
				fieldCount++;
			}
		}
		if (truncated) {
			result.put("_truncated", true);
			result.put("_totalSize", fieldCount);
			result.put("_digest", Long.toUnsignedString(digest, 16));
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
		return containsRuntimeHandleType(field.getType()) || containsRuntimeHandleType(field.getGenericType());
	}

	private static boolean containsRuntimeHandleType(Type type) {
		if (type == null) {
			return false;
		}
		if (type instanceof Class<?> cls) {
			if (cls.isArray()) {
				return containsRuntimeHandleType(cls.getComponentType());
			}
			return isRuntimeHandleType(cls);
		}
		if (type instanceof GenericArrayType genericArray) {
			return containsRuntimeHandleType(genericArray.getGenericComponentType());
		}
		if (type instanceof WildcardType wildcard) {
			for (Type upper : wildcard.getUpperBounds()) {
				if (containsRuntimeHandleType(upper)) {
					return true;
				}
			}
			for (Type lower : wildcard.getLowerBounds()) {
				if (containsRuntimeHandleType(lower)) {
					return true;
				}
			}
			return false;
		}
		if (type instanceof ParameterizedType pt) {
			if (containsRuntimeHandleType(pt.getRawType())) {
				return true;
			}
			for (Type arg : pt.getActualTypeArguments()) {
				if (containsRuntimeHandleType(arg)) {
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
