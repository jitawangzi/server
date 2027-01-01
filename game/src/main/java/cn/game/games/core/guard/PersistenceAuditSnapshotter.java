package cn.game.games.core.guard;

import java.io.IOException;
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
import java.util.LinkedHashSet;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreType;
import com.google.protobuf.CodedOutputStream;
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

	/** 独立表实体类 -> Mapper 类惰性缓存（ClassValue 避免动态 ClassLoader 泄漏；仅在解析成功时写入，防止暂态异常永久毒化） */
	private static final ClassValue<EntityMapperCacheEntry> ENTITY_MAPPER_CACHE = new ClassValue<>() {
		@Override
		protected EntityMapperCacheEntry computeValue(Class<?> type) {
			return new EntityMapperCacheEntry();
		}
	};

	/** 独立表实体 Mapper 缓存与退避状态（随 ClassValue 随热更新类加载器自动回收，零强引用泄漏） */
	private static final class EntityMapperCacheEntry {
		final AtomicReference<Class<?>> mapper = new AtomicReference<>();
		final java.util.concurrent.atomic.AtomicLong nextRetryNanos = new java.util.concurrent.atomic.AtomicLong(0L);
		final java.util.concurrent.atomic.AtomicBoolean hasRetryCooldown = new java.util.concurrent.atomic.AtomicBoolean(false);
	}
	/** 无对应 Mapper 时的缓存哨兵类 */
	private static final Class<?> NO_MAPPER = Void.class;
	/** 已告警过的未声明 Mapper 的存量独立表字段，避免重复刷屏 */
	private static final Set<String> UNCLAIMED_STANDALONE_WARNED = ConcurrentHashMap.newKeySet();
	/** 已告警过的非业务包不可访问强封装字段，避免重复刷屏 */
	private static final Set<String> INACCESSIBLE_FIELD_WARNED = ConcurrentHashMap.newKeySet();

	/** 快照读取失败全局自增序号（确保尾部摘要/字符串化键场景下两次相同异常文本也绝不相等） */
	private static final java.util.concurrent.atomic.AtomicLong SNAPSHOT_FAILURE_SEQ =
			new java.util.concurrent.atomic.AtomicLong();

	/** 快照读取失败哨兵：每次失败均独立实例且仅按引用相等，防止前后两次相同错误文本被误判为无变更而掩盖故障 */
	private static final class SnapshotFailure {
		private final long seq = SNAPSHOT_FAILURE_SEQ.incrementAndGet();
		private final String detail;

		private SnapshotFailure(String detail) {
			this.detail = detail;
		}

		long sequenceId() {
			return seq;
		}

		@Override
		public boolean equals(Object obj) {
			return this == obj;
		}

		@Override
		public int hashCode() {
			return System.identityHashCode(this);
		}

		@Override
		public String toString() {
			return "{_snapshotError#" + seq + "=" + detail + "}";
		}
	}

	/** 按类缓存已过滤、已排序且已尝试解锁访问权的非 static、非 synthetic 声明字段（不可访问字段仍保留以触发 SnapshotFailure 哨兵） */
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
					log.warn("快照字段受 JDK 模块强封装限制无法解锁访问，保留字段引用以触发失败哨兵 type={} field={}",
							type.getName(), field.getName());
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
							? cursor.getName() + "#" + fieldName
							: fieldName;
					try {
						Object value = field.get(module);
						snapshot.put(snapshotKey, toDeterministicSnapshot(value, 1, activeAncestors));
					} catch (IllegalAccessException | RuntimeException e) {
						rethrowIfInvariant(e);
						log.warn("主表持久化快照读取字段失败 module={} field={}", module.getClass().getSimpleName(), snapshotKey, e);
						snapshot.put(snapshotKey, new SnapshotFailure(formatError(e)));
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
					Set<Class<?>> matchedMappers = resolveStandaloneFieldMappers(cursor, field, declaredMapperSet);
					if (matchedMappers.isEmpty()) {
						continue;
					}
					try {
						Object value = field.get(module);
						Object snap = toDeterministicSnapshot(value, 1, activeAncestors);
						for (Class<?> matchedMapper : matchedMappers) {
							Map<String, Object> mapperFields = result.computeIfAbsent(matchedMapper, ignored -> new LinkedHashMap<>());
							String fieldName = field.getName();
							String key = mapperFields.containsKey(fieldName)
									? cursor.getName() + "#" + fieldName
									: fieldName;
							mapperFields.put(key, snap);
						}
					} catch (IllegalAccessException | RuntimeException e) {
						rethrowIfInvariant(e);
						log.warn("独立表持久化快照读取字段失败 module={} field={} mappers={}",
								module.getClass().getSimpleName(), field.getName(), matchedMappers, e);
						SnapshotFailure failure = new SnapshotFailure(formatError(e));
						for (Class<?> matchedMapper : matchedMappers) {
							Map<String, Object> mapperFields = result.computeIfAbsent(matchedMapper, ignored -> new LinkedHashMap<>());
							String fieldName = field.getName();
							String key = mapperFields.containsKey(fieldName)
									? cursor.getName() + "#" + fieldName
									: fieldName;
							mapperFields.put(key, failure);
						}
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
			double d = f.doubleValue();
			return d == 0.0d ? 0.0d : d;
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
		if (value instanceof java.util.Calendar cal) {
			return formatCalendarSnapshot(cal);
		}
		if (value instanceof java.util.TimeZone tz) {
			return "TimeZone:" + tz.getID();
		}
		if (value instanceof java.time.ZoneId zoneId) {
			return "ZoneId:" + zoneId.getId();
		}
		if (value instanceof java.util.Locale locale) {
			return "Locale:" + locale.toLanguageTag();
		}
		if (value instanceof java.util.Currency currency) {
			return "Currency:" + currency.getCurrencyCode();
		}
		if (value instanceof UUID uuid) {
			return "UUID:" + uuid;
		}
		if (value instanceof TemporalAccessor temporal) {
			return value.getClass().getSimpleName() + ":" + temporal;
		}
		if (value instanceof java.time.temporal.TemporalAmount amount) {
			return value.getClass().getSimpleName() + ":" + amount;
		}
		if (value instanceof java.util.BitSet bitSet) {
			return "BitSet:" + Arrays.toString(bitSet.toLongArray());
		}
		if (value instanceof AtomicBoolean atomicBoolean) {
			return atomicBoolean.get();
		}
		if (value instanceof AtomicReference<?> atomicRef) {
			if (activeAncestors.containsKey(atomicRef)) {
				return "<circular:AtomicReference>";
			}
			activeAncestors.put(atomicRef, Boolean.TRUE);
			try {
				return toDeterministicSnapshot(atomicRef.get(), depth + 1, activeAncestors);
			} finally {
				activeAncestors.remove(atomicRef);
			}
		}
		if (value instanceof java.util.concurrent.atomic.AtomicIntegerArray intArr) {
			int[] copy = new int[intArr.length()];
			for (int i = 0; i < copy.length; i++) {
				copy[i] = intArr.get(i);
			}
			return convertArray(copy, depth + 1, activeAncestors);
		}
		if (value instanceof java.util.concurrent.atomic.AtomicLongArray longArr) {
			long[] copy = new long[longArr.length()];
			for (int i = 0; i < copy.length; i++) {
				copy[i] = longArr.get(i);
			}
			return convertArray(copy, depth + 1, activeAncestors);
		}
		if (value instanceof java.util.concurrent.atomic.AtomicReferenceArray<?> refArr) {
			Object[] copy = new Object[refArr.length()];
			for (int i = 0; i < copy.length; i++) {
				copy[i] = refArr.get(i);
			}
			return convertArray(copy, depth + 1, activeAncestors);
		}
		if (value instanceof StringBuilder || value instanceof StringBuffer) {
			return value.getClass().getSimpleName() + ":" + value;
		}
		if (value instanceof Optional<?> optional) {
			return optional.isPresent()
					? toDeterministicSnapshot(optional.get(), depth + 1, activeAncestors)
					: SnapshotSentinel.OPTIONAL_EMPTY;
		}
		if (value instanceof java.nio.ByteBuffer byteBuffer) {
			return formatByteBufferSnapshot(byteBuffer);
		}
		if (value instanceof Message protoMessage) {
			return "Proto:" + protoMessage.getClass().getName() + ":" + Base64.getEncoder().encodeToString(toDeterministicProtoBytes(protoMessage));
		}
		if (value instanceof com.google.protobuf.ByteString byteString) {
			// ByteString 含非 transient 惰性缓存字段 hash，作为不可变字节叶子节点处理防误报
			return "ByteString:" + Base64.getEncoder().encodeToString(byteString.toByteArray());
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
				return convertUnorderedCollection(set, depth, activeAncestors);
			}
			if (value instanceof Collection<?> collection) {
				// 仅 List/SequencedCollection 保留迭代顺序；HashMap.values()/ConcurrentHashMap.values()/PriorityQueue 等无序集合统一排序防假差异
				if (collection instanceof List<?> || collection instanceof java.util.SequencedCollection<?>) {
					return convertCollection(collection, depth, activeAncestors);
				}
				return convertUnorderedCollection(collection, depth, activeAncestors);
			}
			if (value.getClass().isArray()) {
				return convertArray(value, depth, activeAncestors);
			}
			if (value instanceof io.vertx.core.json.JsonObject jsonObj) {
				return convertMap(jsonObj.getMap(), depth, activeAncestors);
			}
			if (value instanceof io.vertx.core.json.JsonArray jsonArr) {
				return convertCollection(jsonArr.getList(), depth, activeAncestors);
			}
			if (isOpaquePackageType(value.getClass())) {
				return "<opaque:" + value.getClass().getSimpleName() + ">";
			}
			return convertPojo(value, depth, activeAncestors);
		} catch (RuntimeException e) {
			rethrowIfInvariant(e);
			log.warn("转换确定性持久化快照异常 valueType={}", value.getClass().getName(), e);
			return new SnapshotFailure(formatError(e));
		} finally {
			activeAncestors.remove(value);
		}
	}

	private static Map<String, Object> convertMap(Map<?, ?> map, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		Map<String, Object> result = new LinkedHashMap<>();
		// 预提取规范键与带类型标签的值快照文本后再排序：冲突键按带类型标签文本二次排序，防止 Long(1)/"1" 与 null/"null" 碰撞
		List<MapEntrySnapshot> keyedEntries = new ArrayList<>(map.size());
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			String baseKey = formatTypedMapKey(entry.getKey(), depth + 1, activeAncestors);
			Object snap = toDeterministicSnapshot(entry.getValue(), depth + 1, activeAncestors);
			keyedEntries.add(new MapEntrySnapshot(baseKey, snap, formatTypedSetKey(snap)));
		}
		keyedEntries.sort(Comparator.comparing(MapEntrySnapshot::baseKey)
				.thenComparing(MapEntrySnapshot::snapText));
		int count = 0;
		long digest = 1469598103934665603L;
		boolean truncated = false;
		for (MapEntrySnapshot entry : keyedEntries) {
			String baseKey = entry.baseKey();
			String key = baseKey;
			// 若不同原始键格式化后冲突，追加确定性消歧后缀防止静默覆盖漏检
			if (result.containsKey(key)) {
				int suffix = 1;
				while (result.containsKey(baseKey + "#" + suffix)) {
					suffix++;
				}
				key = baseKey + "#" + suffix;
			}
			digest = mixDigest(digest, key);
			digest = mixCanonicalDigest(digest, entry.snap());
			if (count < MAX_ELEMENTS) {
				result.put(key, entry.snap());
			} else {
				truncated = true;
			}
			count++;
		}
		if (truncated) {
			result.put("_truncated", true);
			result.put("_totalSize", count);
			result.put("_digest", Long.toUnsignedString(digest, 16));
		}
		return result;
	}

	private record MapEntrySnapshot(String baseKey, Object snap, String snapText) {
	}

	private enum SnapshotSentinel {
		OPTIONAL_EMPTY
	}

	private static String formatTypedMapKey(Object key, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		if (key == null) {
			return "<null>";
		}
		if (key instanceof String s) {
			return "S:" + s;
		}
		if (key instanceof Number n) {
			// 归一化整型宽度、原子数值/Adder、-0.0、整值浮点与 BigDecimal 尾随零，同时与 String("1") 隔离
			if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long
					|| n instanceof AtomicInteger || n instanceof AtomicLong || n instanceof LongAdder) {
				return "N:" + n.longValue();
			}
			if (n instanceof Double || n instanceof Float || n instanceof DoubleAdder) {
				double d = n.doubleValue();
				if (d == 0.0d) {
					return "N:0";
				}
				if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d < 0x1.0p63) {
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
			return "E:" + e.getClass().getName() + ":" + e.name();
		}
		// 对自定义 POJO/复合对象 Key 走确定性字段快照序列化，并使用全限定类名防跨包同名碰撞
		Object snap = toDeterministicSnapshot(key, depth, activeAncestors);
		return "O:" + key.getClass().getName() + ":" + formatTypedSetKey(snap);
	}

	private static List<Object> convertUnorderedCollection(Collection<?> set, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		List<Object> converted = new ArrayList<>(Math.min(set.size(), MAX_ELEMENTS + 1));
		// 统一预计算 (类型前缀 sortKey, snapshot) 避免 Comparator 重复执行 toString()，并消除异构 Set（如 1L vs "1"）与无序集合顺序差异假阳性
		List<Map.Entry<String, Object>> keyedItems = new ArrayList<>(set.size());
		for (Object item : set) {
			Object snap = toDeterministicSnapshot(item, depth + 1, activeAncestors);
			String typedKey = formatTypedSetKey(snap);
			keyedItems.add(new java.util.AbstractMap.SimpleImmutableEntry<>(typedKey, snap));
		}
		keyedItems.sort(Comparator.comparing(Map.Entry::getKey));
		long digest = 1469598103934665603L;
		int limit = Math.min(keyedItems.size(), MAX_ELEMENTS);
		for (int i = 0; i < keyedItems.size(); i++) {
			Map.Entry<String, Object> item = keyedItems.get(i);
			digest = mixCanonicalDigest(digest, item.getValue());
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

	private static String formatTypedSetKey(Object snap) {
		if (snap == null) {
			return "<null>";
		}
		if (snap instanceof SnapshotSentinel sentinel) {
			return "<sentinel:" + sentinel.name() + ">";
		}
		if (snap instanceof String s) {
			return "S" + s.length() + ":" + s;
		}
		if (snap instanceof Number n) {
			String cls = n.getClass().getSimpleName();
			String val = formatCanonicalNumberText(n);
			return "N" + cls.length() + ":" + cls + ":" + val.length() + ":" + val;
		}
		if (snap instanceof Boolean b) {
			return b ? "B:1" : "B:0";
		}
		if (snap instanceof Character c) {
			return "C:" + (int) c;
		}
		if (snap instanceof Map<?, ?> map) {
			StringBuilder sb = new StringBuilder("M").append(map.size()).append(":{");
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				String k = formatTypedSetKey(entry.getKey());
				String v = formatTypedSetKey(entry.getValue());
				sb.append(k.length()).append(':').append(k)
						.append("=>")
						.append(v.length()).append(':').append(v)
						.append(';');
			}
			sb.append('}');
			return sb.toString();
		}
		if (snap instanceof List<?> list) {
			StringBuilder sb = new StringBuilder("L").append(list.size()).append(":[");
			for (Object elem : list) {
				String e = formatTypedSetKey(elem);
				sb.append(e.length()).append(':').append(e).append(',');
			}
			sb.append(']');
			return sb.toString();
		}
		String cls = snap.getClass().getName();
		String val = String.valueOf(snap);
		return "O" + cls.length() + ":" + cls + ":" + val.length() + ":" + val;
	}

	private static String formatCanonicalNumberText(Number n) {
		if (n instanceof java.math.BigDecimal bd) {
			java.math.BigDecimal stripped = bd.stripTrailingZeros();
			return stripped.compareTo(java.math.BigDecimal.ZERO) == 0 ? "0" : stripped.toPlainString();
		}
		return String.valueOf(n);
	}

	private static String formatByteBufferSnapshot(java.nio.ByteBuffer buffer) {
		java.nio.ByteBuffer dup = buffer.duplicate();
		long digest = mixByteBufferDigest(1469598103934665603L, dup);
		return "ByteBuffer:" + buffer.position() + ":" + buffer.limit() + ":" + buffer.capacity()
				+ ":" + Long.toUnsignedString(digest, 16);
	}

	private static long mixByteBufferDigest(long hash, java.nio.ByteBuffer buffer) {
		java.nio.ByteBuffer dup = buffer.duplicate();
		long h = mixDigest(hash, "ByteBuffer");
		h = mixLong(h, dup.position());
		h = mixLong(h, dup.limit());
		h = mixLong(h, dup.capacity());
		int rem = dup.remaining();
		h = mixLong(h, rem);
		while (dup.hasRemaining()) {
			h ^= (dup.get() & 0xffL);
			h *= 1099511628211L;
		}
		return h;
	}

	/**
	 * 对已规范化的快照树（null/String/Number/Boolean/Map/List 等）按显式类型标签递归混合 FNV-1a 摘要，
	 * 彻底杜绝截断尾部中 {@code Long(1)} vs {@code "1"}、{@code null} vs {@code "null"}、{@code true} vs {@code "true"} 碰撞。
	 */
	private static long mixCanonicalDigest(long hash, Object snap) {
		if (snap == null) {
			return mixDigest(hash, "<null>");
		}
		if (snap instanceof SnapshotSentinel sentinel) {
			return mixDigest(hash, "<sentinel:" + sentinel.name() + ">");
		}
		if (snap instanceof String s) {
			return mixDigest(mixDigest(hash, "S"), s);
		}
		if (snap instanceof Number n) {
			return mixDigest(mixDigest(mixDigest(hash, "N"), n.getClass().getSimpleName()), formatCanonicalNumberText(n));
		}
		if (snap instanceof Boolean b) {
			return mixDigest(hash, b ? "B:1" : "B:0");
		}
		if (snap instanceof Character c) {
			return mixLong(mixDigest(hash, "C"), c);
		}
		if (snap instanceof Map<?, ?> map) {
			long h = mixLong(mixDigest(hash, "M"), map.size());
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				h = mixCanonicalDigest(h, entry.getKey());
				h = mixCanonicalDigest(h, entry.getValue());
			}
			return mixDigest(h, "/M");
		}
		if (snap instanceof List<?> list) {
			long h = mixLong(mixDigest(hash, "L"), list.size());
			for (Object elem : list) {
				h = mixCanonicalDigest(h, elem);
			}
			return mixDigest(h, "/L");
		}
		return mixDigest(mixDigest(mixDigest(hash, "O"), snap.getClass().getName()), String.valueOf(snap));
	}

	private static List<Object> convertCollection(Collection<?> collection, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		List<Object> result = new ArrayList<>(Math.min(collection.size(), MAX_ELEMENTS + 1));
		int count = 0;
		long digest = 1469598103934665603L;
		boolean truncated = false;
		for (Object item : collection) {
			if (count < MAX_ELEMENTS) {
				Object snap = toDeterministicSnapshot(item, depth + 1, activeAncestors);
				digest = mixCanonicalDigest(digest, snap);
				result.add(snap);
			} else {
				// 尾部截断区间改走无分配流式 FNV-1a 摘要，避免大容器全量构造临时快照树与 String
				digest = mixObjectDigest(digest, item, depth + 1, activeAncestors);
				truncated = true;
			}
			count++;
		}
		if (truncated) {
			result.add(Map.of("_truncated", true, "_totalSize", count,
					"_digest", Long.toUnsignedString(digest, 16)));
		}
		return result;
	}

	private static List<Object> convertArray(Object array, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		int length = Array.getLength(array);
		int limit = Math.min(length, MAX_ELEMENTS);
		List<Object> result = new ArrayList<>(limit + (length > MAX_ELEMENTS ? 1 : 0));
		long digest = 1469598103934665603L;
		// 对常见原始类型数组走无装箱/归一化快速通道：前 MAX_ELEMENTS 走 mixCanonicalDigest 与 convertCollection 严格对齐，防 Map<String,Object> CBOR 往返转 ArrayList 时 _digest 失配
		if (array instanceof int[] arr) {
			for (int i = 0; i < length; i++) {
				long v = arr[i];
				if (i < limit) {
					digest = mixCanonicalDigest(digest, v);
					result.add(v);
				} else {
					digest = mixLong(mixLong(digest, DIGEST_TAG_INT), v);
				}
			}
		} else if (array instanceof long[] arr) {
			for (int i = 0; i < length; i++) {
				long v = arr[i];
				if (i < limit) {
					digest = mixCanonicalDigest(digest, v);
					result.add(v);
				} else {
					digest = mixLong(mixLong(digest, DIGEST_TAG_INT), v);
				}
			}
		} else if (array instanceof byte[] arr) {
			for (int i = 0; i < length; i++) {
				long v = arr[i];
				if (i < limit) {
					digest = mixCanonicalDigest(digest, v);
					result.add(v);
				} else {
					digest = mixLong(mixLong(digest, DIGEST_TAG_INT), v);
				}
			}
		} else if (array instanceof double[] arr) {
			for (int i = 0; i < length; i++) {
				double v = arr[i] == 0.0d ? 0.0d : arr[i];
				if (i < limit) {
					digest = mixCanonicalDigest(digest, v);
					result.add(v);
				} else {
					digest = mixLong(mixLong(digest, DIGEST_TAG_FLOAT), Double.doubleToLongBits(v));
				}
			}
		} else {
			for (int i = 0; i < length; i++) {
				Object element = Array.get(array, i);
				if (i < limit) {
					Object snap = toDeterministicSnapshot(element, depth + 1, activeAncestors);
					digest = mixCanonicalDigest(digest, snap);
					result.add(snap);
				} else {
					digest = mixObjectDigest(digest, element, depth + 1, activeAncestors);
				}
			}
		}
		if (length > MAX_ELEMENTS) {
			result.add(Map.of("_truncated", true, "_totalSize", length,
					"_digest", Long.toUnsignedString(digest, 16)));
		}
		return result;
	}

	private static final long DIGEST_TAG_NULL = 0x01L;
	private static final long DIGEST_TAG_INT = 0x02L;
	private static final long DIGEST_TAG_FLOAT = 0x03L;
	private static final long DIGEST_TAG_DECIMAL = 0x04L;
	private static final long DIGEST_TAG_BOOL = 0x05L;
	private static final long DIGEST_TAG_CHAR = 0x06L;
	private static final long DIGEST_TAG_STRING = 0x07L;
	private static final long DIGEST_TAG_NUMBER_OTHER = 0x08L;
	private static final long DIGEST_TAG_ENUM = 0x09L;

	/**
	 * 针对超过 {@link #MAX_ELEMENTS} 的有序容器/数组尾部元素执行无分配流式 FNV-1a 摘要，
	 * 与 {@link #toDeterministicSnapshot} 保持数值归一化、类型标签隔离、环检测与字段排序语义一致。
	 */
	private static long mixObjectDigest(long hash, Object value, int depth, IdentityHashMap<Object, Boolean> activeAncestors) {
		if (value == null) {
			return mixLong(hash, DIGEST_TAG_NULL);
		}
		if (depth > MAX_DEPTH) {
			return mixDigest(hash, "<maxDepth>");
		}
		if (value instanceof AtomicInteger ai) {
			return mixLong(mixLong(hash, DIGEST_TAG_INT), ai.get());
		}
		if (value instanceof AtomicLong al) {
			return mixLong(mixLong(hash, DIGEST_TAG_INT), al.get());
		}
		if (value instanceof LongAdder la) {
			return mixLong(mixLong(hash, DIGEST_TAG_INT), la.sum());
		}
		if (value instanceof DoubleAdder da) {
			double sum = da.sum();
			return mixLong(mixLong(hash, DIGEST_TAG_FLOAT), Double.doubleToLongBits(sum == 0.0d ? 0.0d : sum));
		}
		if (value instanceof java.math.BigDecimal decimal) {
			java.math.BigDecimal normalized = decimal.stripTrailingZeros();
			return mixDigest(mixLong(hash, DIGEST_TAG_DECIMAL),
					normalized.compareTo(java.math.BigDecimal.ZERO) == 0 ? "0" : normalized.toPlainString());
		}
		if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
			return mixLong(mixLong(hash, DIGEST_TAG_INT), ((Number) value).longValue());
		}
		if (value instanceof Float f) {
			double d = f.doubleValue();
			return mixLong(mixLong(hash, DIGEST_TAG_FLOAT), Double.doubleToLongBits(d == 0.0d ? 0.0d : d));
		}
		if (value instanceof Double d) {
			return mixLong(mixLong(hash, DIGEST_TAG_FLOAT), Double.doubleToLongBits(d == 0.0d ? 0.0d : d));
		}
		if (value instanceof Boolean b) {
			return mixLong(mixLong(hash, DIGEST_TAG_BOOL), b ? 1L : 0L);
		}
		if (value instanceof Character c) {
			return mixLong(mixLong(hash, DIGEST_TAG_CHAR), c);
		}
		if (value instanceof String s) {
			return mixDigest(mixLong(hash, DIGEST_TAG_STRING), s);
		}
		if (value instanceof Number n) {
			return mixDigest(mixLong(hash, DIGEST_TAG_NUMBER_OTHER), n.toString());
		}
		if (value instanceof Enum<?> e) {
			return mixDigest(mixLong(hash, DIGEST_TAG_ENUM), e.name());
		}
		if (value instanceof Date date) {
			return mixLong(mixDigest(hash, "D:"), date.getTime());
		}
		if (value instanceof java.util.Calendar cal) {
			return mixDigest(hash, formatCalendarSnapshot(cal));
		}
		if (value instanceof java.util.TimeZone tz) {
			return mixDigest(mixDigest(hash, "TZ:"), tz.getID());
		}
		if (value instanceof java.time.ZoneId zoneId) {
			return mixDigest(mixDigest(hash, "ZID:"), zoneId.getId());
		}
		if (value instanceof java.util.Locale locale) {
			return mixDigest(mixDigest(hash, "Loc:"), locale.toLanguageTag());
		}
		if (value instanceof java.util.Currency currency) {
			return mixDigest(mixDigest(hash, "Cur:"), currency.getCurrencyCode());
		}
		if (value instanceof UUID uuid) {
			return mixLong(mixLong(mixDigest(hash, "U:"), uuid.getMostSignificantBits()), uuid.getLeastSignificantBits());
		}
		if (value instanceof TemporalAccessor temporal) {
			return mixDigest(mixDigest(hash, value.getClass().getSimpleName()), temporal.toString());
		}
		if (value instanceof java.time.temporal.TemporalAmount amount) {
			return mixDigest(mixDigest(hash, value.getClass().getSimpleName()), amount.toString());
		}
		if (value instanceof java.util.BitSet bitSet) {
			long[] words = bitSet.toLongArray();
			long h = mixLong(mixDigest(hash, "BitSet"), words.length);
			for (long w : words) {
				h = mixLong(h, w);
			}
			return h;
		}
		if (value instanceof AtomicBoolean ab) {
			return mixLong(mixLong(hash, DIGEST_TAG_BOOL), ab.get() ? 1L : 0L);
		}
		if (value instanceof AtomicReference<?> atomicRef) {
			if (activeAncestors.containsKey(atomicRef)) {
				return mixDigest(hash, "<circular:AtomicReference>");
			}
			activeAncestors.put(atomicRef, Boolean.TRUE);
			try {
				return mixObjectDigest(hash, atomicRef.get(), depth + 1, activeAncestors);
			} finally {
				activeAncestors.remove(atomicRef);
			}
		}
		if (value instanceof java.util.concurrent.atomic.AtomicIntegerArray intArr) {
			int len = intArr.length();
			long h = mixLong(hash, len);
			for (int i = 0; i < len; i++) {
				h = mixLong(mixLong(h, DIGEST_TAG_INT), intArr.get(i));
			}
			return h;
		}
		if (value instanceof java.util.concurrent.atomic.AtomicLongArray longArr) {
			int len = longArr.length();
			long h = mixLong(hash, len);
			for (int i = 0; i < len; i++) {
				h = mixLong(mixLong(h, DIGEST_TAG_INT), longArr.get(i));
			}
			return h;
		}
		if (value instanceof java.util.concurrent.atomic.AtomicReferenceArray<?> refArr) {
			int len = refArr.length();
			long h = mixLong(hash, len);
			for (int i = 0; i < len; i++) {
				h = mixObjectDigest(h, refArr.get(i), depth + 1, activeAncestors);
			}
			return h;
		}
		if (value instanceof StringBuilder || value instanceof StringBuffer) {
			return mixDigest(mixDigest(hash, value.getClass().getSimpleName()), value.toString());
		}
		if (value instanceof Optional<?> opt) {
			return opt.isPresent()
					? mixObjectDigest(hash, opt.get(), depth + 1, activeAncestors)
					: mixDigest(hash, "<optional:empty>");
		}
		if (value instanceof java.nio.ByteBuffer byteBuffer) {
			return mixByteBufferDigest(hash, byteBuffer);
		}
		if (value instanceof Message protoMessage) {
			long h = mixDigest(hash, protoMessage.getClass().getName());
			return mixBytes(h, toDeterministicProtoBytes(protoMessage));
		}
		if (value instanceof com.google.protobuf.ByteString byteString) {
			return mixBytes(mixDigest(hash, "ByteString"), byteString.toByteArray());
		}
		if (value instanceof Player || value instanceof Logger) {
			return mixDigest(hash, "<skipped:" + value.getClass().getSimpleName() + ">");
		}
		if (activeAncestors.containsKey(value)) {
			return mixDigest(hash, "<circular:" + value.getClass().getSimpleName() + ">");
		}
		// 无序容器（Map/Set）尾部复用规范快照并按递归类型标签混合摘要，严格保持跨 CBOR 往返排序确定性且杜绝类型碰撞
		if (value instanceof Map<?, ?> || value instanceof Set<?>
				|| (value instanceof Collection<?> && !(value instanceof List<?>) && !(value instanceof java.util.SequencedCollection<?>))) {
			return mixCanonicalDigest(hash, toDeterministicSnapshot(value, depth, activeAncestors));
		}
		activeAncestors.put(value, Boolean.TRUE);
		try {
			long h = hash;
			if (value instanceof Collection<?> col) {
				h = mixLong(h, col.size());
				for (Object elem : col) {
					h = mixObjectDigest(h, elem, depth + 1, activeAncestors);
				}
				return h;
			}
			if (value.getClass().isArray()) {
				int len = Array.getLength(value);
				h = mixLong(h, len);
				for (int i = 0; i < len; i++) {
					h = mixObjectDigest(h, Array.get(value, i), depth + 1, activeAncestors);
				}
				return h;
			}
			if (value instanceof io.vertx.core.json.JsonObject jsonObj) {
				return mixCanonicalDigest(h, convertMap(jsonObj.getMap(), depth, activeAncestors));
			}
			if (value instanceof io.vertx.core.json.JsonArray jsonArr) {
				return mixObjectDigest(h, jsonArr.getList(), depth, activeAncestors);
			}
			if (isOpaquePackageType(value.getClass())) {
				return mixDigest(h, "<opaque:" + value.getClass().getSimpleName() + ">");
			}
			Set<String> seenFieldNames = new java.util.HashSet<>();
			for (Class<?> cursor = value.getClass(); cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
				if (isOpaquePackageType(cursor)) {
					break;
				}
				for (Field field : DECLARED_FIELDS_CACHE.get(cursor)) {
					if (Modifier.isTransient(field.getModifiers())
							|| isJsonIgnored(field)
							|| Player.class.isAssignableFrom(field.getType())
							|| Logger.class.isAssignableFrom(field.getType())) {
						continue;
					}
					String fieldName = field.getName();
					String digestKey = seenFieldNames.add(fieldName)
							? fieldName
							: cursor.getName() + "#" + fieldName;
					h = mixDigest(h, digestKey);
					if (!field.canAccess(value) && !cursor.getName().startsWith("cn.game.")) {
						// 非业务包受 JDK 模块强封装阻断访问时输出确定性 FQN 哨兵并去重告警，避免无变更字段每次生成唯一 SnapshotFailure 假阳性
						h = mixDigest(h, formatInaccessibleSentinel(cursor, fieldName));
						continue;
					}
					try {
						h = mixObjectDigest(h, field.get(value), depth + 1, activeAncestors);
					} catch (Throwable t) {
						rethrowIfInvariant(t);
						log.warn("尾部流式摘要读取字段失败 type={} field={}", value.getClass().getSimpleName(), field.getName(), t);
						h = mixLong(h, SNAPSHOT_FAILURE_SEQ.incrementAndGet());
						h = mixDigest(h, formatError(t));
					}
				}
			}
			return h;
		} finally {
			activeAncestors.remove(value);
		}
	}

	private static long mixLong(long hash, long value) {
		long h = hash;
		for (int i = 0; i < 8; i++) {
			h ^= (value >>> (i * 8)) & 0xFFL;
			h *= 1099511628211L;
		}
		h ^= '|';
		h *= 1099511628211L;
		return h;
	}

	private static long mixBytes(long hash, byte[] bytes) {
		long h = hash;
		for (byte b : bytes) {
			h ^= (b & 0xFFL);
			h *= 1099511628211L;
		}
		h ^= '|';
		h *= 1099511628211L;
		return h;
	}

	/** FNV-1a 64 位长度前缀增量摘要，确保超过 MAX_ELEMENTS 截断位之后的元素变更仍可确定性检出且杜绝分隔符边界碰撞 */
	private static long mixDigest(long hash, String value) {
		long h = hash;
		if (value == null) {
			return (h ^ 0xFFL) * 1099511628211L;
		}
		h = mixLong(h, value.length());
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
		Set<String> seenFieldNames = new java.util.HashSet<>();
		for (Class<?> cursor = pojo.getClass(); cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
			if (isOpaquePackageType(cursor)) {
				break;
			}
			for (Field field : DECLARED_FIELDS_CACHE.get(cursor)) {
				if (Modifier.isTransient(field.getModifiers())) {
					continue;
				}
				if (isJsonIgnored(field)) {
					continue;
				}
				if (Player.class.isAssignableFrom(field.getType()) || Logger.class.isAssignableFrom(field.getType())) {
					continue;
				}
				String name = field.getName();
				String snapshotKey = seenFieldNames.add(name)
						? name
						: cursor.getName() + "#" + name;
				Object fieldSnap;
				if (!field.canAccess(pojo) && !cursor.getName().startsWith("cn.game.")) {
					// 非业务包受 JDK 模块强封装阻断访问时输出确定性 FQN 哨兵并去重告警，避免无变更字段每次生成唯一 SnapshotFailure 假阳性
					fieldSnap = formatInaccessibleSentinel(cursor, name);
				} else {
					try {
						fieldSnap = toDeterministicSnapshot(field.get(pojo), depth + 1, activeAncestors);
					} catch (IllegalAccessException | RuntimeException e) {
						rethrowIfInvariant(e);
						log.warn("读取嵌套对象快照字段失败 type={} field={}", pojo.getClass().getSimpleName(), snapshotKey, e);
						fieldSnap = new SnapshotFailure(formatError(e));
					}
				}
				digest = mixDigest(digest, snapshotKey);
				digest = mixCanonicalDigest(digest, fieldSnap);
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

	private static byte[] toDeterministicProtoBytes(Message message) {
		try {
			int size = message.getSerializedSize();
			byte[] bytes = new byte[size];
			CodedOutputStream cos = CodedOutputStream.newInstance(bytes);
			cos.useDeterministicSerialization();
			message.writeTo(cos);
			cos.checkNoSpaceLeft();
			return bytes;
		} catch (IOException | RuntimeException e) {
			log.warn("Protobuf 确定性序列化失败，回退默认序列化 type={}", message.getClass().getName(), e);
			return message.toByteArray();
		}
	}

	private static boolean shouldExcludeFromMainDomain(
			Class<?> declaringClass,
			Field field,
			Set<Class<?>> declaredStandaloneMappers) {
		String key = declaringClass.getName() + "#" + field.getName();
		if (STANDALONE_TABLE_FIELDS.contains(key)) {
			if (!declaredStandaloneMappers.isEmpty()
					&& !resolveStandaloneFieldMappers(declaringClass, field, declaredStandaloneMappers).isEmpty()) {
				return true;
			}
			if (UNCLAIMED_STANDALONE_WARNED.add(key)) {
				log.warn("存量独立表字段未被当前模块声明的 Mapper 接管 field={} declaredMappers={}", key, declaredStandaloneMappers);
			}
			// 若字段未标 transient/@JsonIgnore 则回退交由主表域审计，防止双域盲区；否则保留排除以免触发 CBOR 往返假阳性
			return Modifier.isTransient(field.getModifiers()) || isJsonIgnored(field);
		}
		if (!declaredStandaloneMappers.isEmpty()
				&& !resolveStandaloneFieldMappers(declaringClass, field, declaredStandaloneMappers).isEmpty()) {
			return true;
		}
		if (LEGACY_TRANSIENT_RUNTIME_FIELDS.contains(key)) {
			return true;
		}
		if (GuardEnforcementMode.isExemptForRule(field, ArchitectureGuardExempt.RULE_RUNTIME_PERSISTENCE_AUDIT)) {
			return true;
		}
		if (field.isAnnotationPresent(Deprecated.class) && isJsonIgnored(field)) {
			return true;
		}
		return isRuntimeHandleField(field);
	}

	private static boolean isJsonIgnored(Field field) {
		JsonIgnore ann = field.getAnnotation(JsonIgnore.class);
		return ann != null && ann.value();
	}

	/**
	 * 无副作用地提取 {@link java.util.Calendar} 确定性快照：先克隆副本再读取时间戳，
	 * 避免未完成计算的活对象被 {@code getTimeInMillis()} 隐式调用 {@code complete()} 篡改内部状态。
	 */
	private static String formatCalendarSnapshot(java.util.Calendar cal) {
		try {
			java.util.Calendar copy = (java.util.Calendar) cal.clone();
			java.util.TimeZone tz = copy.getTimeZone();
			String tzId = tz != null ? tz.getID() : "null";
			return "Calendar:" + copy.getTimeInMillis()
					+ ":" + tzId
					+ ":fdow=" + copy.getFirstDayOfWeek()
					+ ":mdifw=" + copy.getMinimalDaysInFirstWeek()
					+ ":lenient=" + copy.isLenient();
		} catch (RuntimeException e) {
			log.warn("克隆或提取 Calendar 快照失败，回退基础属性摘要 type={}", cal.getClass().getName(), e);
			java.util.TimeZone tz = cal.getTimeZone();
			String tzId = tz != null ? tz.getID() : "null";
			return "Calendar:invalid:" + cal.getClass().getName()
					+ ":" + tzId
					+ ":fdow=" + cal.getFirstDayOfWeek()
					+ ":mdifw=" + cal.getMinimalDaysInFirstWeek()
					+ ":lenient=" + cal.isLenient();
		}
	}

	private static String formatInaccessibleSentinel(Class<?> declaringClass, String fieldName) {
		String key = declaringClass.getName() + "#" + fieldName;
		if (INACCESSIBLE_FIELD_WARNED.add(key)) {
			log.warn("非业务包字段受 JDK 模块强封装无法访问，已降级为确定性哨兵 field={}", key);
		}
		return "<inaccessible:" + key + ">";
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

	private static Set<Class<?>> resolveStandaloneFieldMappers(Class<?> declaringClass, Field field, Set<Class<?>> declaredMappers) {
		Set<Class<?>> entityClasses = extractDbEntityClasses(field);
		if (entityClasses.isEmpty()) {
			return Set.of();
		}
		String key = declaringClass.getName() + "#" + field.getName();
		if (!STANDALONE_TABLE_FIELDS.contains(key)
				&& !Modifier.isTransient(field.getModifiers())
				&& !isJsonIgnored(field)) {
			return Set.of();
		}
		Set<Class<?>> matched = new LinkedHashSet<>();
		for (Class<?> entityClass : entityClasses) {
			EntityMapperCacheEntry entry = ENTITY_MAPPER_CACHE.get(entityClass);
			Class<?> mapper = entry.mapper.get();
			if (mapper == null) {
				mapper = resolveEntityMapperUncached(entityClass, field, entry);
				if (mapper != null) {
					entry.mapper.compareAndSet(null, mapper);
				}
			}
			if (mapper != null && mapper != NO_MAPPER && declaredMappers.contains(mapper)) {
				matched.add(mapper);
			}
		}
		return matched;
	}

	/** 独立表实体反射失败退避冷却时间（60 秒），防止确定性构造异常在每次请求上重复 newInstance() 与刷屏告警 */
	private static final long ENTITY_MAPPER_RETRY_COOLDOWN_NANOS = 60_000_000_000L;

	private static Class<?> resolveEntityMapperUncached(Class<?> entityClass, Field field, EntityMapperCacheEntry entry) {
		long nowNanos = System.nanoTime();
		if (entry.hasRetryCooldown.get() && nowNanos - entry.nextRetryNanos.get() < 0L) {
			return null;
		}
		try {
			Constructor<?> ctor = entityClass.getDeclaredConstructor();
			if (!ctor.trySetAccessible()) {
				log.warn("独立表实体无参构造受强封装限制无法解锁访问，按永久不可解析缓存 entity={} field={}",
						entityClass.getName(), field.getName());
				return NO_MAPPER;
			}
			DbEntity sample = (DbEntity) ctor.newInstance();
			entry.hasRetryCooldown.set(false);
			Class<?> resolved = sample.getMapperClass();
			return resolved != null ? resolved : NO_MAPPER;
		} catch (NoSuchMethodException | InstantiationException | IllegalAccessException e) {
			// 结构性反射失败（缺无参构造/抽象类/不可访问）不会自愈，写入 NO_MAPPER 避免每次请求重复反射告警刷屏
			log.warn("独立表实体结构性反射失败，按永久不可解析缓存 entity={} field={}", entityClass.getName(), field.getName(), e);
			return NO_MAPPER;
		} catch (ReflectiveOperationException | RuntimeException e) {
			rethrowIfInvariant(e);
			// 暂态或构造体异常不永久毒化缓存，但设置 60 秒退避冷却避免每请求重试与 WARN 刷屏
			entry.nextRetryNanos.set(nowNanos + ENTITY_MAPPER_RETRY_COOLDOWN_NANOS);
			entry.hasRetryCooldown.set(true);
			log.warn("解析独立表实体 Mapper 失败（60s 内冷却跳过重试） entity={} field={}", entityClass.getName(), field.getName(), e);
			return null;
		}
	}

	private static Set<Class<?>> extractDbEntityClasses(Field field) {
		Set<Class<?>> classes = new LinkedHashSet<>();
		collectDbEntityClassesFromType(field.getType(), classes);
		collectDbEntityClassesFromType(field.getGenericType(), classes);
		return classes;
	}

	/**
	 * 递归解析原始类型、数组、泛型数组、通配符与多层嵌套泛型参数中的全部具体 {@link DbEntity} 子类。
	 */
	private static void collectDbEntityClassesFromType(Type type, Set<Class<?>> out) {
		if (type == null) {
			return;
		}
		if (type instanceof Class<?> cls) {
			if (cls.isArray()) {
				collectDbEntityClassesFromType(cls.getComponentType(), out);
				return;
			}
			if (DbEntity.class.isAssignableFrom(cls) && !Modifier.isAbstract(cls.getModifiers()) && !cls.isInterface()) {
				out.add(cls);
			}
			return;
		}
		if (type instanceof GenericArrayType genericArray) {
			collectDbEntityClassesFromType(genericArray.getGenericComponentType(), out);
			return;
		}
		if (type instanceof WildcardType wildcard) {
			for (Type upper : wildcard.getUpperBounds()) {
				collectDbEntityClassesFromType(upper, out);
			}
			for (Type lower : wildcard.getLowerBounds()) {
				collectDbEntityClassesFromType(lower, out);
			}
			return;
		}
		if (type instanceof ParameterizedType pt) {
			collectDbEntityClassesFromType(pt.getRawType(), out);
			for (Type arg : pt.getActualTypeArguments()) {
				collectDbEntityClassesFromType(arg, out);
			}
		}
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
