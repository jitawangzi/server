package cn.game.games.core.guard.arch;

import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Opcode;
import java.lang.classfile.Signature;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleTypeAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleTypeAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.constant.DirectMethodHandleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * 基于 JDK 25 {@code java.lang.classfile} 的静态字节码架构门禁扫描器。
 * 扫描全工程 5 个核心模块生产 {@code target/classes} 目录并执行五大确定性规则校验，
 * 缺失目录或零类文件时严格 Fail-Closed 抛出 {@link IllegalStateException}。
 */
public final class ArchitectureBytecodeScanner {

	private static final Logger log = LoggerFactory.getLogger(ArchitectureBytecodeScanner.class);

	/** 默认强制扫描的 5 个 Maven 模块名称 */
	public static final List<String> DEFAULT_MODULES = List.of(
			"util", "core", "game", "login", "hotupdate-agent");

	private static final String BASE_PLAYER_MODULE = "cn/game/games/core/BasePlayerModule";
	private static final String DB_ENTITY_INTERFACE = "cn/game/games/cache/base/DbEntity";
	private static final String BASE_HANDLER = "cn/game/core/net/socket/handler/BaseHandler";
	private static final String BASE_VERTX_HANDLER = "cn/game/login/net/clientpacket/vertx/BaseVertxHandler";
	private static final String EXEMPT_ANNOTATION_DESC = "Lcn/game/core/guard/ArchitectureGuardExempt;";

	private static final Set<String> SPRING_SINGLETON_ANNOTATIONS = Set.of(
			"Lorg/springframework/stereotype/Component;",
			"Lorg/springframework/stereotype/Service;",
			"Lorg/springframework/stereotype/Repository;",
			"Lorg/springframework/stereotype/Controller;",
			"Lorg/springframework/web/bind/annotation/RestController;",
			"Lorg/springframework/context/annotation/Configuration;");

	private static final Set<String> INJECT_FIELD_ANNOTATIONS = Set.of(
			"Lorg/springframework/beans/factory/annotation/Autowired;",
			"Ljakarta/annotation/Resource;",
			"Ljavax/annotation/Resource;",
			"Lorg/springframework/beans/factory/annotation/Value;");

	private static final Set<String> STATELESS_FIELD_TYPES = Set.of(
			"Lorg/slf4j/Logger;",
			"Ljava/lang/System$Logger;",
			"Ljava/lang/ThreadLocal;",
			"Ljava/lang/ScopedValue;");

	/** 已知非线程安全可变容器描述符集合（用于单例 final 容器与跨服静态容器收口） */
	private static final Set<String> MUTABLE_UNSAFE_CONTAINER_TYPES = Set.of(
			"Ljava/util/HashMap;",
			"Ljava/util/LinkedHashMap;",
			"Ljava/util/TreeMap;",
			"Ljava/util/WeakHashMap;",
			"Ljava/util/IdentityHashMap;",
			"Ljava/util/EnumMap;",
			"Ljava/util/AbstractMap;",
			"Ljava/util/AbstractList;",
			"Ljava/util/AbstractSet;",
			"Ljava/util/AbstractQueue;",
			"Ljava/util/AbstractCollection;",
			"Ljava/util/Dictionary;",
			"Ljava/util/Hashtable;",
			"Ljava/util/ArrayList;",
			"Ljava/util/LinkedList;",
			"Ljava/util/HashSet;",
			"Ljava/util/LinkedHashSet;",
			"Ljava/util/TreeSet;",
			"Ljava/util/EnumSet;",
			"Ljava/util/ArrayDeque;",
			"Ljava/util/PriorityQueue;",
			"Ljava/util/BitSet;",
			"Ljava/util/Properties;",
			"Ljava/util/Vector;",
			"Ljava/util/Stack;",
			"Ljava/text/DateFormat;",
			"Ljava/text/SimpleDateFormat;",
			"Ljava/text/NumberFormat;",
			"Ljava/text/DecimalFormat;",
			"Ljava/text/MessageFormat;",
			"Ljava/text/ChoiceFormat;",
			"Ljava/nio/Buffer;",
			"Ljava/nio/ByteBuffer;",
			"Ljava/nio/CharBuffer;",
			"Ljava/nio/ShortBuffer;",
			"Ljava/nio/IntBuffer;",
			"Ljava/nio/LongBuffer;",
			"Ljava/nio/FloatBuffer;",
			"Ljava/nio/DoubleBuffer;",
			"Ljava/util/Date;",
			"Ljava/util/Calendar;",
			"Ljava/util/GregorianCalendar;",
			"Ljava/lang/StringBuilder;",
			"Ljava/lang/StringBuffer;",
			"Lio/vertx/core/json/JsonObject;",
			"Lio/vertx/core/json/JsonArray;",
			"Lio/netty/buffer/ByteBuf;",
			"Lcom/alibaba/fastjson/JSONObject;",
			"Lcom/alibaba/fastjson/JSONArray;",
			"Lcom/alibaba/fastjson2/JSONObject;",
			"Lcom/alibaba/fastjson2/JSONArray;",
			"Lcom/google/common/collect/ArrayListMultimap;",
			"Lcom/google/common/collect/HashMultimap;",
			"Lcom/google/common/collect/LinkedHashMultimap;",
			"Lcom/google/common/collect/LinkedListMultimap;",
			"Lcom/google/common/collect/TreeMultimap;",
			"Lcom/google/common/collect/HashMultiset;",
			"Lcom/google/common/collect/LinkedHashMultiset;",
			"Lcom/google/common/collect/TreeMultiset;",
			"Lcom/google/common/collect/EnumMultiset;",
			"Lcom/google/common/collect/SortedMultiset;",
			"Lcom/google/common/collect/HashBiMap;",
			"Lcom/google/common/collect/EnumHashBiMap;",
			"Lcom/google/common/collect/HashBasedTable;",
			"Lcom/google/common/collect/TreeBasedTable;",
			"Lcom/google/common/collect/TreeRangeMap;",
			"Lcom/google/common/collect/TreeRangeSet;",
			"Lcom/google/common/collect/MinMaxPriorityQueue;",
			"Lcom/google/common/collect/MutableClassToInstanceMap;",
			"Lcom/google/common/collect/EvictingQueue;",
			"Lcn/game/util/MapWrapper;",
			"Lcn/game/util/IntMapWrapper;",
			"Lcn/game/util/FloatMapWrapper;",
			"Lcn/game/util/StringMapWrapper;");

	/** 常见容器接口描述符集合（需结合构造/静态初始化块判断实际赋予的实现类是否线程不安全） */
	private static final Set<String> INTERFACE_CONTAINER_TYPES = Set.of(
			"Ljava/util/Map;",
			"Ljava/util/SortedMap;",
			"Ljava/util/NavigableMap;",
			"Ljava/util/SequencedMap;",
			"Ljava/util/List;",
			"Ljava/util/Set;",
			"Ljava/util/SortedSet;",
			"Ljava/util/NavigableSet;",
			"Ljava/util/SequencedSet;",
			"Ljava/util/Collection;",
			"Ljava/util/SequencedCollection;",
			"Ljava/util/Queue;",
			"Ljava/util/Deque;",
			"Lcom/google/common/collect/Multimap;",
			"Lcom/google/common/collect/ListMultimap;",
			"Lcom/google/common/collect/SetMultimap;",
			"Lcom/google/common/collect/BiMap;",
			"Lcom/google/common/collect/Table;",
			"Lcom/google/common/collect/Multiset;");

	/** 返回已知非线程安全可变容器的常见静态工厂方法 */
	private static final Set<String> UNSAFE_CONTAINER_STATIC_FACTORIES = Set.of(
			"com/google/common/collect/Maps.newHashMap",
			"com/google/common/collect/Maps.newHashMapWithExpectedSize",
			"com/google/common/collect/Maps.newLinkedHashMap",
			"com/google/common/collect/Maps.newLinkedHashMapWithExpectedSize",
			"com/google/common/collect/Maps.newTreeMap",
			"com/google/common/collect/Maps.newIdentityHashMap",
			"com/google/common/collect/Maps.newEnumMap",
			"com/google/common/collect/Maps.newWeakHashMap",
			"com/google/common/collect/Lists.newArrayList",
			"com/google/common/collect/Lists.newArrayListWithCapacity",
			"com/google/common/collect/Lists.newArrayListWithExpectedSize",
			"com/google/common/collect/Lists.newLinkedList",
			"com/google/common/collect/Sets.newHashSet",
			"com/google/common/collect/Sets.newHashSetWithExpectedSize",
			"com/google/common/collect/Sets.newLinkedHashSet",
			"com/google/common/collect/Sets.newLinkedHashSetWithExpectedSize",
			"com/google/common/collect/Sets.newTreeSet",
			"com/google/common/collect/Sets.newIdentityHashSet",
			"com/google/common/collect/Sets.newEnumSet",
			"com/google/common/collect/HashMultimap.create",
			"com/google/common/collect/ArrayListMultimap.create",
			"com/google/common/collect/LinkedHashMultimap.create",
			"com/google/common/collect/LinkedListMultimap.create",
			"com/google/common/collect/TreeMultimap.create",
			"com/google/common/collect/HashBiMap.create",
			"com/google/common/collect/EnumHashBiMap.create",
			"com/google/common/collect/HashBasedTable.create",
			"com/google/common/collect/TreeBasedTable.create",
			"com/google/common/collect/EvictingQueue.create",
			"com/google/common/collect/Queues.newArrayDeque",
			"com/google/common/collect/Queues.newPriorityQueue",
			"com/google/common/collect/HashMultiset.create",
			"com/google/common/collect/LinkedHashMultiset.create",
			"com/google/common/collect/TreeMultiset.create",
			"com/google/common/collect/EnumMultiset.create",
			"java/util/Collections.checkedMap",
			"java/util/Collections.checkedSortedMap",
			"java/util/Collections.checkedNavigableMap",
			"java/util/Collections.checkedList",
			"java/util/Collections.checkedSet",
			"java/util/Collections.checkedSortedSet",
			"java/util/Collections.checkedNavigableSet",
			"java/util/Collections.checkedCollection",
			"java/util/Collections.checkedQueue",
			"java/util/EnumSet.noneOf",
			"java/util/EnumSet.allOf",
			"java/util/EnumSet.of",
			"java/util/EnumSet.copyOf",
			"java/util/EnumSet.complementOf",
			"java/util/EnumSet.range",
			"java/util/Arrays.asList");

	/** 返回非线程安全可变容器的 Stream Collectors 工厂方法名 */
	private static final Set<String> UNSAFE_STREAM_COLLECTORS = Set.of(
			"toList",
			"toSet",
			"toMap",
			"groupingBy",
			"partitioningBy",
			"toCollection");

	/** 额外视为可变静态状态的容器/并发原子/可变缓冲类型描述符（用于跨服静态可变态收口） */
	private static final Set<String> EXTRA_MUTABLE_STATIC_TYPES = Set.of(
			"Ljava/lang/StringBuilder;",
			"Ljava/lang/StringBuffer;",
			"Ljava/util/concurrent/atomic/AtomicBoolean;",
			"Ljava/util/concurrent/atomic/AtomicInteger;",
			"Ljava/util/concurrent/atomic/AtomicLong;",
			"Ljava/util/concurrent/atomic/AtomicReference;",
			"Ljava/util/concurrent/atomic/AtomicIntegerArray;",
			"Ljava/util/concurrent/atomic/AtomicLongArray;",
			"Ljava/util/concurrent/atomic/AtomicReferenceArray;",
			"Ljava/util/concurrent/atomic/AtomicStampedReference;",
			"Ljava/util/concurrent/atomic/AtomicMarkableReference;",
			"Ljava/util/concurrent/atomic/LongAdder;",
			"Ljava/util/concurrent/atomic/DoubleAdder;",
			"Ljava/util/concurrent/atomic/LongAccumulator;",
			"Ljava/util/concurrent/atomic/DoubleAccumulator;",
			"Lcom/google/common/collect/Multimap;",
			"Lcom/google/common/collect/ListMultimap;",
			"Lcom/google/common/collect/SetMultimap;",
			"Lcom/google/common/collect/ArrayListMultimap;",
			"Lcom/google/common/collect/HashMultimap;",
			"Lcom/google/common/collect/LinkedHashMultimap;",
			"Lcom/google/common/collect/LinkedListMultimap;",
			"Lcom/google/common/collect/Table;",
			"Lcom/google/common/collect/HashBasedTable;",
			"Lcom/google/common/collect/BiMap;",
			"Lcom/google/common/collect/HashBiMap;");

	/** 需要额外检查默认/时区/Locale 构造器是否隐式读取系统时钟的 GregorianCalendar 构造器签名 */
	private static final Set<String> NON_DETERMINISTIC_GREGORIAN_CTORS = Set.of(
			"()V",
			"(Ljava/util/TimeZone;)V",
			"(Ljava/util/Locale;)V",
			"(Ljava/util/TimeZone;Ljava/util/Locale;)V");

	private static final Set<String> MUTABLE_ANY_CONTAINER_TYPES = buildMutableAnyContainerTypes();

	private static Set<String> buildMutableAnyContainerTypes() {
		Set<String> all = new HashSet<>(INTERFACE_CONTAINER_TYPES);
		all.addAll(Set.of(
				"Ljava/util/HashMap;",
				"Ljava/util/LinkedHashMap;",
				"Ljava/util/TreeMap;",
				"Ljava/util/WeakHashMap;",
				"Ljava/util/IdentityHashMap;",
				"Ljava/util/ArrayList;",
				"Ljava/util/LinkedList;",
				"Ljava/util/HashSet;",
				"Ljava/util/LinkedHashSet;",
				"Ljava/util/TreeSet;",
				"Ljava/util/ArrayDeque;",
				"Ljava/util/PriorityQueue;",
				"Ljava/util/concurrent/ConcurrentHashMap;",
				"Ljava/util/concurrent/ConcurrentMap;",
				"Ljava/util/concurrent/ConcurrentNavigableMap;",
				"Ljava/util/concurrent/CopyOnWriteArrayList;",
				"Ljava/util/concurrent/CopyOnWriteArraySet;",
				"Ljava/util/concurrent/ConcurrentLinkedQueue;",
				"Ljava/util/concurrent/ConcurrentLinkedDeque;",
				"Ljava/util/concurrent/ConcurrentSkipListMap;",
				"Ljava/util/concurrent/ConcurrentSkipListSet;",
				"Ljava/util/concurrent/BlockingQueue;",
				"Ljava/util/concurrent/BlockingDeque;",
				"Ljava/util/concurrent/TransferQueue;",
				"Ljava/util/concurrent/LinkedBlockingQueue;",
				"Ljava/util/concurrent/LinkedBlockingDeque;",
				"Ljava/util/concurrent/ArrayBlockingQueue;",
				"Ljava/util/concurrent/PriorityBlockingQueue;",
				"Ljava/util/concurrent/DelayQueue;",
				"Ljava/util/concurrent/SynchronousQueue;",
				"Ljava/util/concurrent/LinkedTransferQueue;"));
		return Set.copyOf(all);
	}

	private static final Set<String> JSON_IGNORE_ANNOTATIONS = Set.of(
			"Lcom/fasterxml/jackson/annotation/JsonIgnore;");

	private static final Set<String> FORBIDDEN_PROD_TEST_TARGETS = Set.of(
			"cn/game/games/net/game/gm/GmDispatcher",
			"cn/game/games/net/game/helper/TestHelper",
			"cn/game/games/net/game/gm/proto/ProtocolSimulationService",
			"cn/game/games/net/game/gm/acceptance/AcceptanceContext",
			"cn/game/games/net/game/gm/acceptance/SandboxResetter",
			"cn/game/games/net/game/gm/acceptance/InProcessAcceptanceKit",
			"cn/game/games/net/game/gm/acceptance/ModuleAcceptanceEngine");

	static final Set<String> PLACEHOLDER_EXEMPT_REASONS = Set.of(
			"skip", "exempt", "n/a", "na", "todo", "none", "ignore", "不适用", "跳过", "忽略");

	private static final Set<String> COMPLETABLE_FUTURE_ASYNC_METHODS = Set.of(
			"runAsync", "supplyAsync", "completeAsync");

	private static final List<String> COMPLETABLE_FUTURE_CALLBACK_PREFIXES = List.of(
			"thenAccept", "thenApply", "thenCompose", "thenCombine", "thenRun",
			"whenComplete", "handle", "exceptionally",
			"applyToEither", "acceptEither", "runAfterBoth", "runAfterEither");

	/** 禁止直接调用 now() 的非确定性 java.time 时钟类型 */
	private static final Set<String> FORBIDDEN_JAVA_TIME_NOW_OWNERS = Set.of(
			"java/time/Instant",
			"java/time/LocalDateTime",
			"java/time/LocalDate",
			"java/time/LocalTime",
			"java/time/ZonedDateTime",
			"java/time/OffsetDateTime",
			"java/time/OffsetTime",
			"java/time/Year",
			"java/time/YearMonth",
			"java/time/MonthDay");

	/** 线程基础设施白名单类（仅豁免线程/线程池 API，不豁免时钟 API） */
	private static final Set<String> THREAD_INFRA_EXACT_CLASSES = Set.of(
			"cn.game.util.PriorityThreadFactory",
			"cn.game.util.ThreadPoolManager",
			"cn.game.util.db.HikariReporter",
			"cn.game.core.id.SnowflakeService");

	/** 所有已知合法的静态与运行时 @ArchitectureGuardExempt 规则标识集合 */
	static final Set<String> KNOWN_EXEMPT_RULES = Set.of(
			GuardRuleId.ARCH_FORBIDDEN_API.name(),
			GuardRuleId.ARCH_STATELESS_SINGLETON.name(),
			GuardRuleId.ARCH_CROSS_BOUNDARY.name(),
			GuardRuleId.ARCH_PERSISTENCE_WIRING.name(),
			GuardRuleId.ARCH_PROD_TEST_ISOLATION.name(),
			cn.game.core.guard.ArchitectureGuardExempt.RULE_RUNTIME_REQUEST_AUDIT,
			cn.game.core.guard.ArchitectureGuardExempt.RULE_RUNTIME_PERSISTENCE_AUDIT,
			cn.game.core.guard.ArchitectureGuardExempt.RULE_RUNTIME_REWARD_AUDIT);

	/** 复用无状态 ClassFile 解析器 */
	private static final ClassFile CLASS_FILE = ClassFile.of();

	private ArchitectureBytecodeScanner() {
	}

	/**
	 * 扫描全工程默认的 5 个模块生产类输出目录。
	 *
	 * @param repoRoot 仓库根目录
	 * @return 检出的全部违规列表
	 */
	public static List<ArchViolation> scanDefaultModules(Path repoRoot) {
		return scanDefaultModules(repoRoot, Collections.emptyMap());
	}

	/**
	 * 扫描全工程默认的 5 个模块生产类输出目录（支持传入基线中已备案且绑定规则集合的合法豁免映射）。
	 *
	 * @param repoRoot 仓库根目录
	 * @param approvedExemptRules 已备案的合法豁免映射：{@code ownerClass|memberSignature} -> 已批准规则名集合
	 * @return 检出的全部违规列表
	 */
	public static List<ArchViolation> scanDefaultModules(Path repoRoot, Map<String, Set<String>> approvedExemptRules) {
		List<Path> dirs = new ArrayList<>(DEFAULT_MODULES.size());
		for (String module : DEFAULT_MODULES) {
			dirs.add(repoRoot.resolve(module).resolve("target").resolve("classes"));
		}
		return scanDirectories(dirs, approvedExemptRules);
	}

	/**
	 * 扫描指定的 {@code target/classes} 目录集合（强制校验每条豁免规则均在基线 {@code rules} 白名单中）。
	 *
	 * @param classDirs 待扫描的类输出目录列表
	 * @param approvedExemptRules 已备案的合法豁免映射：{@code ownerClass|memberSignature} -> 已批准规则名集合
	 * @return 检出的全部违规列表
	 */
	public static List<ArchViolation> scanDirectories(List<Path> classDirs, Map<String, Set<String>> approvedExemptRules) {
		if (classDirs == null || classDirs.isEmpty()) {
			throw new IllegalStateException("静态架构门禁待扫描目录集合不能为空");
		}
		Map<String, ClassModel> index = new LinkedHashMap<>();
		for (Path dir : classDirs) {
			loadClassesFromDirectory(dir, index);
		}
		return analyzeIndex(index, approvedExemptRules != null ? approvedExemptRules : Collections.emptyMap());
	}

	/**
	 * 扫描内存中动态合成的类字节码映射（强制校验每条豁免规则均在基线 {@code rules} 白名单中）。
	 *
	 * @param bytecodeByInternalName 内部名 -> class 字节数组
	 * @param approvedExemptRules 已备案的合法豁免映射：{@code ownerClass|memberSignature} -> 已批准规则名集合
	 * @return 检出的全部违规列表
	 */
	public static List<ArchViolation> scanInMemory(
			Map<String, byte[]> bytecodeByInternalName,
			Map<String, Set<String>> approvedExemptRules) {
		if (bytecodeByInternalName == null || bytecodeByInternalName.isEmpty()) {
			throw new IllegalStateException("静态架构门禁内存字节码样本不能为空");
		}
		Map<String, ClassModel> index = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> entry : bytecodeByInternalName.entrySet()) {
			ClassModel model = CLASS_FILE.parse(entry.getValue());
			index.put(model.thisClass().asInternalName(), model);
		}
		return analyzeIndex(index, approvedExemptRules != null ? approvedExemptRules : Collections.emptyMap());
	}

	private static void loadClassesFromDirectory(Path dir, Map<String, ClassModel> index) {
		if (dir == null || !Files.isDirectory(dir)) {
			throw new IllegalStateException("静态架构门禁 Fail-Closed：目标类目录不存在或不可读取: " + dir);
		}
		List<Path> classFiles = new ArrayList<>();
		try (Stream<Path> stream = Files.walk(dir)) {
			stream.filter(Files::isRegularFile)
					.filter(p -> p.getFileName().toString().endsWith(".class"))
					.sorted()
					.forEach(classFiles::add);
		} catch (IOException e) {
			log.warn("遍历静态架构扫描目录失败 dir={}", dir, e);
			throw new IllegalStateException("遍历类输出目录失败: " + dir, e);
		}
		if (classFiles.isEmpty()) {
			throw new IllegalStateException("静态架构门禁 Fail-Closed：目标类目录不包含任何 .class 文件: " + dir);
		}
		for (Path classFile : classFiles) {
			try {
				ClassModel model = CLASS_FILE.parse(classFile);
				String internalName = model.thisClass().asInternalName();
				if (index.putIfAbsent(internalName, model) != null) {
					throw new IllegalStateException("静态架构门禁 Fail-Closed：扫描目录存在重复类定义: " + internalName + " (" + classFile + ")");
				}
			} catch (IOException | RuntimeException e) {
				log.warn("解析字节码文件失败 file={}", classFile, e);
				throw new IllegalStateException("解析字节码文件失败: " + classFile, e);
			}
		}
	}

	private static List<ArchViolation> analyzeIndex(
			Map<String, ClassModel> index,
			Map<String, Set<String>> approvedExemptRules) {
		List<ArchViolation> violations = new ArrayList<>();
		Map<String, String> dbEntityToMapper = buildDbEntityMapperMap(index);
		Map<String, Map<String, Set<String>>> memberReferencedTypesCache = new HashMap<>(index.size());
		Set<String> checkedSingletonParents = new HashSet<>();
		// 预构建 outerInternal -> 全部后代嵌套类列表索引，覆盖多层嵌套 Static Holder（如 Outer$Inner$Holder）
		Map<String, List<ClassModel>> nestedByOuter = new HashMap<>();
		for (Map.Entry<String, ClassModel> entry : index.entrySet()) {
			String name = entry.getKey();
			int dollar = name.lastIndexOf('$');
			while (dollar > 0) {
				String outer = name.substring(0, dollar);
				nestedByOuter.computeIfAbsent(outer, ignored -> new ArrayList<>()).add(entry.getValue());
				dollar = outer.lastIndexOf('$');
			}
		}
		// 第一遍全局采集 @ArchitectureGuardExempt，修复抽象父类字段级豁免无法在子类扫描中生效的缺陷
		Map<String, Set<String>> effectiveExemptRules = new HashMap<>();
		for (ClassModel model : index.values()) {
			String ownerClass = model.thisClass().asInternalName().replace('/', '.');
			checkExemptAnnotations(model, ownerClass, approvedExemptRules, effectiveExemptRules, violations);
		}
		logStaleApprovedExempts(approvedExemptRules, effectiveExemptRules);

		for (ClassModel model : index.values()) {
			String internalName = model.thisClass().asInternalName();
			String ownerClass = internalName.replace('/', '.');
			Map<String, Set<String>> memberReferencedTypes = memberReferencedTypesCache.computeIfAbsent(
					internalName, ignored -> collectMemberReferencedInternalTypes(model));

			checkForbiddenApis(model, internalName, ownerClass, index, effectiveExemptRules, violations);
			checkStatelessSingleton(model, internalName, ownerClass, index, nestedByOuter,
					checkedSingletonParents, effectiveExemptRules, violations);
			checkCrossBoundary(model, ownerClass, index, nestedByOuter, memberReferencedTypes, effectiveExemptRules, violations);
			checkPersistenceWiring(model, internalName, ownerClass, index, dbEntityToMapper, effectiveExemptRules, violations);
			checkProdTestIsolation(model, ownerClass, memberReferencedTypes, effectiveExemptRules, violations);
		}
		return violations;
	}

	private static void logStaleApprovedExempts(
			Map<String, Set<String>> approvedExemptRules,
			Map<String, Set<String>> effectiveExemptRules) {
		if (approvedExemptRules == null || approvedExemptRules.isEmpty()) {
			return;
		}
		for (Map.Entry<String, Set<String>> entry : approvedExemptRules.entrySet()) {
			String allowKey = entry.getKey();
			Set<String> effective = effectiveExemptRules.get(allowKey);
			for (String approvedRule : entry.getValue()) {
				if (effective == null || !effective.contains(approvedRule)) {
					log.info("[ARCH_EXEMPT_STALE] allowKey={} rule={}", allowKey, approvedRule);
				}
			}
		}
	}

	private static boolean isExempted(
			Map<String, Set<String>> effectiveExemptRules,
			String ownerClass,
			String memberSig,
			GuardRuleId ruleId) {
		Set<String> classRules = effectiveExemptRules.get(ownerClass + "|<class>");
		if (classRules != null && classRules.contains(ruleId.name())) {
			return true;
		}
		if (memberSig != null && !"<class>".equals(memberSig)) {
			Set<String> memberRules = effectiveExemptRules.get(ownerClass + "|" + memberSig);
			return memberRules != null && memberRules.contains(ruleId.name());
		}
		return false;
	}

	private static void checkExemptAnnotations(
			ClassModel model,
			String ownerClass,
			Map<String, Set<String>> approvedExemptRules,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		validateExemptOn(model.findAttribute(Attributes.runtimeVisibleAnnotations()), ownerClass, "<class>",
				approvedExemptRules, effectiveExemptRules, violations);
		for (FieldModel field : model.fields()) {
			String memberSig = field.fieldName().stringValue() + ":" + field.fieldType().stringValue();
			validateExemptOn(field.findAttribute(Attributes.runtimeVisibleAnnotations()), ownerClass, memberSig,
					approvedExemptRules, effectiveExemptRules, violations);
		}
		for (MethodModel method : model.methods()) {
			String memberSig = method.methodName().stringValue() + method.methodType().stringValue();
			validateExemptOn(method.findAttribute(Attributes.runtimeVisibleAnnotations()), ownerClass, memberSig,
					approvedExemptRules, effectiveExemptRules, violations);
		}
	}

	private static void validateExemptOn(
			Optional<RuntimeVisibleAnnotationsAttribute> attrOpt,
			String ownerClass,
			String memberSig,
			Map<String, Set<String>> approvedExemptRules,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			if (!EXEMPT_ANNOTATION_DESC.equals(ann.classSymbol().descriptorString())) {
				continue;
			}
			List<String> rules = new ArrayList<>();
			boolean nonStringRuleElement = false;
			String reason = "";
			for (AnnotationElement elem : ann.elements()) {
				String elemName = elem.name().stringValue();
				if ("rules".equals(elemName) && elem.value() instanceof AnnotationValue.OfArray arr) {
					for (AnnotationValue v : arr.values()) {
						if (v instanceof AnnotationValue.OfString s) {
							rules.add(s.stringValue());
						} else {
							nonStringRuleElement = true;
						}
					}
				} else if ("reason".equals(elemName) && elem.value() instanceof AnnotationValue.OfString s) {
					reason = s.stringValue();
				}
			}
			String trimmedReason = reason != null ? reason.trim() : "";
			boolean badRules = nonStringRuleElement || rules.isEmpty() || rules.stream().anyMatch(r -> r == null || r.trim().isBlank());
			boolean unknownRule = !badRules && rules.stream().anyMatch(r -> !KNOWN_EXEMPT_RULES.contains(r.trim()));
			boolean badReason = isWeakExemptReason(trimmedReason);
			String allowKey = ownerClass + "|" + memberSig;
			boolean unregistered = !approvedExemptRules.containsKey(allowKey);
			Set<String> approvedRules = approvedExemptRules.get(allowKey);
			boolean unapprovedRule = false;
			if (!badRules && !unknownRule && !unregistered && approvedRules != null) {
				for (String r : rules) {
					if (!approvedRules.contains(r.trim())) {
						unapprovedRule = true;
						break;
					}
				}
			}
			if (badRules || unknownRule || badReason || unregistered || unapprovedRule) {
				String errorKind = badRules ? "emptyRules"
						: unknownRule ? "unknownRule"
						: badReason ? "weakReason"
						: unregistered ? "unregistered"
						: "unapprovedRule";
				violations.add(new ArchViolation(
						GuardRuleId.ARCH_FORBIDDEN_API,
						ownerClass,
						memberSig,
						"INVALID_EXEMPT:" + errorKind,
						"非法 @ArchitectureGuardExempt：必须声明已知非空 rules、不少于10字的具体技术 reason 并在基线中逐条备案批准规则"));
			} else {
				Set<String> registeredRules = effectiveExemptRules.computeIfAbsent(allowKey, ignored -> new HashSet<>());
				for (String r : rules) {
					registeredRules.add(r.trim());
				}
			}
		}
	}

	private static void checkForbiddenApis(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_FORBIDDEN_API)) {
			return;
		}
		boolean isDateUtil = "cn.game.util.DateUtil".equals(ownerClass);
		boolean isHotUpdateAgent = "cn.game.hotupdate.agent.HotUpdateAgent".equals(ownerClass);
		boolean isRnd = "cn.game.util.Rnd".equals(ownerClass) || ownerClass.startsWith("cn.game.util.Rnd$");
		boolean isThreadInfra = THREAD_INFRA_EXACT_CLASSES.contains(ownerClass)
				|| ownerClass.startsWith("cn.game.core.execute.")
				|| ownerClass.startsWith("cn.game.core.task.")
				|| ownerClass.startsWith("cn.game.core.net.")
				|| ownerClass.startsWith("cn.game.games.net.game.gm.");
		boolean isPlayerBusiness = ownerClass.startsWith("cn.game.games.net.game.module.")
				|| ownerClass.startsWith("cn.game.games.net.game.handler.")
				|| ownerClass.startsWith("cn.game.games.net.game.manager.")
				|| ownerClass.startsWith("cn.game.games.net.game.helper.");

		for (MethodModel method : model.methods()) {
			Optional<CodeModel> codeOpt = method.code();
			if (codeOpt.isEmpty()) {
				continue;
			}
			String memberSig = method.methodName().stringValue() + method.methodType().stringValue();
			if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_FORBIDDEN_API)) {
				continue;
			}
			for (CodeElement elem : codeOpt.get()) {
				if (elem instanceof FieldInstruction fi) {
					String targetOwner = fi.owner().asInternalName();
					String fieldName = fi.name().stringValue();
					if ("java/lang/System".equals(targetOwner) && ("out".equals(fieldName) || "err".equals(fieldName))) {
						violations.add(new ArchViolation(
								GuardRuleId.ARCH_FORBIDDEN_API,
								ownerClass,
								memberSig,
								"java/lang/System." + fieldName,
								"禁止使用 System.out/err，请改用 SLF4J Logger"));
					}
				} else if (elem instanceof InvokeInstruction ii) {
					checkForbiddenInvokeTarget(ownerClass, memberSig,
							ii.owner().asInternalName(), ii.name().stringValue(), ii.type().stringValue(),
							ii.opcode() == Opcode.INVOKESPECIAL,
							isDateUtil, isHotUpdateAgent, isRnd, isThreadInfra, isPlayerBusiness, index, violations);
				} else if (elem instanceof InvokeDynamicInstruction idi) {
					for (Object bsmArg : idi.bootstrapArgs()) {
						if (bsmArg instanceof DirectMethodHandleDesc handle) {
							String ownerDesc = handle.owner().descriptorString();
							if (ownerDesc.startsWith("L") && ownerDesc.endsWith(";")) {
								String targetOwner = ownerDesc.substring(1, ownerDesc.length() - 1);
								checkForbiddenInvokeTarget(ownerClass, memberSig,
										targetOwner, handle.methodName(), handle.lookupDescriptor(),
										false,
										isDateUtil, isHotUpdateAgent, isRnd, isThreadInfra, isPlayerBusiness, index, violations);
							}
						}
					}
				} else if (elem instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction lci
						&& lci.constantValue() instanceof DirectMethodHandleDesc handle) {
					String ownerDesc = handle.owner().descriptorString();
					if (ownerDesc.startsWith("L") && ownerDesc.endsWith(";")) {
						String targetOwner = ownerDesc.substring(1, ownerDesc.length() - 1);
						checkForbiddenInvokeTarget(ownerClass, memberSig,
								targetOwner, handle.methodName(), handle.lookupDescriptor(),
								false,
								isDateUtil, isHotUpdateAgent, isRnd, isThreadInfra, isPlayerBusiness, index, violations);
					}
				}
			}
		}
	}

	private static void checkForbiddenInvokeTarget(
			String ownerClass,
			String memberSig,
			String targetOwner,
			String name,
			String desc,
			boolean isSuperCall,
			boolean isDateUtil,
			boolean isHotUpdateAgent,
			boolean isRnd,
			boolean isThreadInfra,
			boolean isPlayerBusiness,
			Map<String, ClassModel> index,
			List<ArchViolation> violations) {
		String target = targetOwner + "." + name + ":" + desc;
		if ("java/lang/System".equals(targetOwner) && "currentTimeMillis".equals(name) && "()J".equals(desc)
				&& !isDateUtil && !isHotUpdateAgent) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 System.currentTimeMillis()，业务时间请改用 DateUtil.currentTimeMillis()"));
		} else if (("java/util/Date".equals(targetOwner) && "<init>".equals(name) && "()V".equals(desc)
				|| "java/util/GregorianCalendar".equals(targetOwner) && "<init>".equals(name)
						&& NON_DETERMINISTIC_GREGORIAN_CTORS.contains(desc))
				&& !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接 new Date()/GregorianCalendar()，请改用 cn.game.util.DateUtil"));
		} else if ("java/util/Calendar".equals(targetOwner) && "getInstance".equals(name) && !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Calendar.getInstance()，请改用 cn.game.util.DateUtil"));
		} else if ((FORBIDDEN_JAVA_TIME_NOW_OWNERS.contains(targetOwner) && "now".equals(name)
				|| targetOwner.startsWith("java/time/chrono/") && ("now".equals(name) || "dateNow".equals(name)))
				&& !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 java.time.*.now() / java.time.chrono.*.{now,dateNow}()，业务时间请改用 cn.game.util.DateUtil"));
		} else if ("java/time/InstantSource".equals(targetOwner) && "system".equals(name) && !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 InstantSource.system()，业务时间请改用 cn.game.util.DateUtil"));
		} else if ("java/time/Clock".equals(targetOwner)
				&& ("systemDefaultZone".equals(name) || "systemUTC".equals(name) || "system".equals(name)
						|| "tickSeconds".equals(name) || "tickMinutes".equals(name) || "tickMillis".equals(name))
				&& !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Clock.system*()/tick*()，请改用 cn.game.util.DateUtil"));
		} else if (("java/util/Random".equals(targetOwner)
				|| "java/security/SecureRandom".equals(targetOwner)
				|| "java/util/SplittableRandom".equals(targetOwner))
				&& "<init>".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接 new Random()/SecureRandom()/SplittableRandom()，请改用 cn.game.util.Rnd"));
		} else if ("java/util/Random".equals(targetOwner) && "from".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Random.from()，请改用 cn.game.util.Rnd"));
		} else if ("java/security/SecureRandom".equals(targetOwner)
				&& ("getInstance".equals(name) || "getInstanceStrong".equals(name)) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 SecureRandom.getInstance*()，请改用 cn.game.util.Rnd"));
		} else if ("java/util/random/RandomGenerator".equals(targetOwner)
				&& ("getDefault".equals(name) || "of".equals(name)) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 RandomGenerator.getDefault()/of()，请改用 cn.game.util.Rnd"));
		} else if ("java/util/random/RandomGeneratorFactory".equals(targetOwner)
				&& ("of".equals(name) || "getDefault".equals(name) || "all".equals(name)) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 RandomGeneratorFactory.of()/getDefault()/all()，请改用 cn.game.util.Rnd"));
		} else if (("java/lang/Math".equals(targetOwner) || "java/lang/StrictMath".equals(targetOwner))
				&& "random".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Math/StrictMath.random()，请改用 cn.game.util.Rnd"));
		} else if ("java/util/concurrent/ThreadLocalRandom".equals(targetOwner) && "current".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 ThreadLocalRandom.current()，请改用 cn.game.util.Rnd"));
		} else if ("printStackTrace".equals(name) && isThrowableType(targetOwner, index)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止调用 printStackTrace，请使用 log.warn/error(..., e) 记录完整异常栈"));
		} else if (!isThreadInfra && isForbiddenThreadApi(targetOwner, name)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层私建线程或线程池，请复用统一邮箱执行器"));
		} else if (!isThreadInfra && "parallelStream".equals(name) && "()Ljava/util/stream/Stream;".equals(desc)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层调用 parallelStream()（隐式投递 ForkJoinPool.commonPool），请保持邮箱单线程顺序执行"));
		} else if (!isThreadInfra && "parallel".equals(name) && isStreamParallelTarget(targetOwner, desc)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层调用 Stream/BaseStream.parallel()（隐式投递 ForkJoinPool.commonPool），请保持邮箱单线程顺序执行"));
		} else if (!isThreadInfra
				&& "java/util/Arrays".equals(targetOwner)
				&& ("parallelSort".equals(name) || "parallelPrefix".equals(name) || "parallelSetAll".equals(name))) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层调用 Arrays.parallelSort/parallelPrefix/parallelSetAll（隐式投递 ForkJoinPool.commonPool），请保持邮箱单线程顺序执行"));
		} else if (!isThreadInfra
				&& "java/util/concurrent/CompletableFuture".equals(targetOwner)
				&& ("delayedExecutor".equals(name) || "orTimeout".equals(name) || "completeOnTimeout".equals(name))) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层调用 CompletableFuture.delayedExecutor()/orTimeout()/completeOnTimeout()，请复用统一邮箱定时调度"));
		} else if (!isThreadInfra
				&& (ownerClass.startsWith("cn.game.games.net.game.module.")
						|| ownerClass.startsWith("cn.game.games.net.cross.")
						|| ownerClass.startsWith("cn.game.games.net.game.helper.")
						|| ownerClass.startsWith("cn.game.games.net.game.manager."))
				&& "java/util/concurrent/CompletableFuture".equals(targetOwner)
				&& ("runAsync".equals(name) || "supplyAsync".equals(name) || "completeAsync".equals(name))
				&& !desc.contains("Ljava/util/concurrent/Executor;")) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止业务层调用无显式 Executor 的 CompletableFuture.runAsync/supplyAsync/completeAsync()（隐式投递 ForkJoinPool.commonPool）"));
		} else if (isPlayerBusiness
				&& ("java/util/concurrent/CompletableFuture".equals(targetOwner)
						|| "java/util/concurrent/CompletionStage".equals(targetOwner))
				&& isForbiddenCompletableFutureMethod(name)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"玩家业务层禁止直接编排 CompletableFuture/CompletionStage 异步回调链，请使用 AsyncUtils.await(...)"));
		} else if (isDirectGoodsOrCurrencyAddBypass(ownerClass, targetOwner, name, isSuperCall, index)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止绕过 PlayerHelper.addResources 直接调用 CurrencyModule/GoodsModule 的加币/直接改值方法（add/addReward/setCount/addExp/getCurrencyMap），以防旁路 ProductionAssetFuse 资产熔断与奖励账本审计"));
		}
	}

	private static boolean isDirectGoodsOrCurrencyAddBypass(
			String ownerClass,
			String targetOwner,
			String methodName,
			boolean isSuperCall,
			Map<String, ClassModel> index) {
		boolean isAddMethod = "add".equals(methodName) || "addReward".equals(methodName);
		boolean isCurrencyStateBypassMethod = "cn/game/games/net/game/module/currency/CurrencyModule".equals(targetOwner)
				&& ("setCount".equals(methodName) || "addExp".equals(methodName)
						|| "getCurrencyMap".equals(methodName) || "setCurrencyMap".equals(methodName));
		if (!isAddMethod && !isCurrencyStateBypassMethod) {
			return false;
		}
		if ("cn.game.games.net.game.helper.PlayerHelper".equals(ownerClass)
				|| "cn.game.games.core.GoodsModule".equals(ownerClass)) {
			return false;
		}
		if (isCurrencyStateBypassMethod) {
			return !"cn.game.games.net.game.module.currency.CurrencyModule".equals(ownerClass);
		}
		boolean targetIsGoodsAdd = "cn/game/games/net/game/module/currency/CurrencyModule".equals(targetOwner)
				|| "cn/game/games/core/GoodsModule".equals(targetOwner)
				|| isSubclassOf(targetOwner, "cn/game/games/core/GoodsModule", index);
		if (!targetIsGoodsAdd) {
			return false;
		}
		String ownerInternal = ownerClass.replace('.', '/');
		// 允许 GoodsModule 子类内部调用自身的 super.add(...) 或 this.add(...) 重载，但禁止跨模块直调 CurrencyModule.add / 其他 GoodsModule.add
		if (isSubclassOf(ownerInternal, "cn/game/games/core/GoodsModule", index)) {
			if (isSuperCall || ownerInternal.equals(targetOwner)) {
				return false;
			}
		}
		return true;
	}

	private static boolean isStreamParallelTarget(String targetOwner, String desc) {
		return ("java/util/stream/BaseStream".equals(targetOwner) && "()Ljava/util/stream/BaseStream;".equals(desc))
				|| ("java/util/stream/Stream".equals(targetOwner) && "()Ljava/util/stream/Stream;".equals(desc))
				|| ("java/util/stream/IntStream".equals(targetOwner) && "()Ljava/util/stream/IntStream;".equals(desc))
				|| ("java/util/stream/LongStream".equals(targetOwner) && "()Ljava/util/stream/LongStream;".equals(desc))
				|| ("java/util/stream/DoubleStream".equals(targetOwner) && "()Ljava/util/stream/DoubleStream;".equals(desc));
	}

	private static void checkStatelessSingleton(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> checkedSingletonParents,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (ownerClass.startsWith("cn.game.protocol.generated.")) {
			return;
		}
		int classFlags = model.flags().flagsMask();
		if ((classFlags & ClassFile.ACC_INTERFACE) != 0) {
			return;
		}
		boolean isHandler = isHandlerType(internalName, index);
		boolean isSingletonManagerOrService = isSingletonManagerOrService(model, internalName, nestedByOuter);
		if (!isHandler && !isSingletonManagerOrService) {
			return;
		}
		// 子类自身类级豁免仅豁免其直接声明字段，不连带短路未豁免抽象父类的可变字段检查；同时登记 checkedSingletonParents 避免抽象 Handler 被自身扫描与子类向上追溯重复计入
		if (checkedSingletonParents.add(internalName)
				&& !isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_STATELESS_SINGLETON)) {
			checkStatelessFieldsOnClass(model, internalName, ownerClass, index, effectiveExemptRules, violations);
		}
		// 沿继承链向上排查项目内抽象父类的可变字段（按声明父类去重报告，避免在数十个子类中重复刷屏）
		String cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
		Set<String> visitedParents = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && visitedParents.add(cursor)) {
			ClassModel parentModel = index.get(cursor);
			if (parentModel == null) {
				break;
			}
			if (checkedSingletonParents.add(cursor)) {
				String parentOwner = cursor.replace('/', '.');
				if (!isExempted(effectiveExemptRules, parentOwner, "<class>", GuardRuleId.ARCH_STATELESS_SINGLETON)) {
					checkStatelessFieldsOnClass(parentModel, cursor, parentOwner, index, effectiveExemptRules, violations);
				}
			}
			cursor = parentModel.superclass().map(ClassEntry::asInternalName).orElse(null);
		}
	}

	private static void checkStatelessFieldsOnClass(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		String selfDesc = "L" + internalName + ";";
		Set<String> unsafeInitAssignedFields = findUnsafeInterfaceContainerAssignments(model, internalName, "<init>", false, index);
		Set<String> unsafeClinitAssignedFields = findUnsafeInterfaceContainerAssignments(model, internalName, "<clinit>", true, index);
		for (FieldModel field : model.fields()) {
			int fieldFlags = field.flags().flagsMask();
			if ((fieldFlags & ClassFile.ACC_SYNTHETIC) != 0) {
				continue;
			}
			String fieldName = field.fieldName().stringValue();
			String fieldDesc = field.fieldType().stringValue();
			boolean isFinal = (fieldFlags & ClassFile.ACC_FINAL) != 0;
			// ThreadLocal/ScopedValue 必须为 final 才能豁免；Logger 允许常规非 final 声明兼容既有写法
			if (isStatelessFieldExempt(fieldDesc, isFinal)) {
				continue;
			}
			boolean isStatic = (fieldFlags & ClassFile.ACC_STATIC) != 0;
			if (isStatic) {
				if (selfDesc.equals(fieldDesc) || ("serialVersionUID".equals(fieldName) && isFinal && "J".equals(fieldDesc))) {
					continue;
				}
				String memberSig = fieldName + ":" + fieldDesc;
				if (isFinal) {
					boolean unsafeArray = fieldDesc.startsWith("[");
					boolean unsafeContainer = unsafeArray
							|| isUnsafeContainerDescriptor(fieldDesc, index)
							|| (INTERFACE_CONTAINER_TYPES.contains(fieldDesc) && unsafeClinitAssignedFields.contains(memberSig));
					if (!unsafeContainer) {
						continue;
					}
					if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_STATELESS_SINGLETON)) {
						continue;
					}
					violations.add(new ArchViolation(
							GuardRuleId.ARCH_STATELESS_SINGLETON,
							ownerClass,
							memberSig,
							"FINAL_MUTABLE_UNSAFE_CONTAINER:" + memberSig,
							"单例禁止持有非线程安全可变 static final 容器或数组字段，请改用 ConcurrentHashMap 或不可变集合"));
					continue;
				}
				if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_STATELESS_SINGLETON)) {
					continue;
				}
				violations.add(new ArchViolation(
						GuardRuleId.ARCH_STATELESS_SINGLETON,
						ownerClass,
						memberSig,
						"MUTABLE_STATIC_FIELD:" + memberSig,
						"单例 Handler/Manager/Service/Spring Bean 禁止持有可变非 final static 字段"));
				continue;
			}
			if (hasAnyAnnotation(field.findAttribute(Attributes.runtimeVisibleAnnotations()), INJECT_FIELD_ANNOTATIONS)) {
				continue;
			}
			String memberSig = fieldName + ":" + fieldDesc;
			if (isFinal) {
				boolean unsafeArray = fieldDesc.startsWith("[");
				boolean unsafeContainer = unsafeArray
						|| isUnsafeContainerDescriptor(fieldDesc, index)
						|| (INTERFACE_CONTAINER_TYPES.contains(fieldDesc) && unsafeInitAssignedFields.contains(memberSig));
				if (!unsafeContainer) {
					continue;
				}
			}
			if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_STATELESS_SINGLETON)) {
				continue;
			}
			String kind = isFinal ? "FINAL_MUTABLE_UNSAFE_CONTAINER:" : "MUTABLE_INSTANCE_FIELD:";
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_STATELESS_SINGLETON,
					ownerClass,
					memberSig,
					kind + memberSig,
					isFinal ? "单例禁止持有非线程安全可变 final 容器或数组字段，请改用 ConcurrentHashMap 等并发安全或不可变结构"
							: "单例 Handler/Manager/Service/Spring Bean 禁止持有可变非 final 实例字段"));
		}
	}

	/**
	 * 扫描指定构造或静态初始化方法（{@code <init>} 或 {@code <clinit>}）中向本类接口型容器字段赋值的
	 * {@code PUTFIELD}/{@code PUTSTATIC} 指令，识别直接赋予非线程安全可变容器实现或工厂调用的字段签名。
	 */
	private static Set<String> findUnsafeInterfaceContainerAssignments(
			ClassModel model,
			String internalName,
			String methodName,
			boolean staticFields,
			Map<String, ClassModel> index) {
		Set<String> unsafeFields = new HashSet<>();
		Opcode storeOpcode = staticFields ? Opcode.PUTSTATIC : Opcode.PUTFIELD;
		for (MethodModel method : model.methods()) {
			if (!methodName.equals(method.methodName().stringValue())) {
				continue;
			}
			Optional<CodeModel> codeOpt = method.code();
			if (codeOpt.isEmpty()) {
				continue;
			}
			CodeModel codeModel = codeOpt.get();
			List<Instruction> instructions = extractInstructions(codeModel);
			ControlFlowInfo cfg = collectControlFlowInfo(codeModel);
			for (int i = 0; i < instructions.size(); i++) {
				if (!(instructions.get(i) instanceof FieldInstruction fi) || fi.opcode() != storeOpcode) {
					continue;
				}
				if (!internalName.equals(fi.owner().asInternalName())) {
					continue;
				}
				String fieldDesc = fi.type().stringValue();
				if (!INTERFACE_CONTAINER_TYPES.contains(fieldDesc)) {
					continue;
				}
				if (isUnsafeContainerProducerAt(model, internalName, instructions, cfg, i, staticFields,
						index, new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>())) {
					unsafeFields.add(fi.name().stringValue() + ":" + fieldDesc);
				}
			}
		}
		return unsafeFields;
	}

	private static final class ControlFlowInfo {
		private final Set<Integer> branchTargets;
		private final Map<Integer, List<Integer>> incomingGotoSources;
		private final Set<Integer> nonGotoTargetIndices;
		private final List<int[]> backEdges;
		private final Map<java.lang.classfile.Label, Integer> labelToIndex;
		private final Set<Integer> handlerTargets;
		private List<StackSlot>[] cachedEntryStacks;
		private boolean entryStacksComputed;

		ControlFlowInfo(
				Set<Integer> branchTargets,
				Map<Integer, List<Integer>> incomingGotoSources,
				Set<Integer> nonGotoTargetIndices,
				List<int[]> backEdges,
				Map<java.lang.classfile.Label, Integer> labelToIndex,
				Set<Integer> handlerTargets) {
			this.branchTargets = branchTargets;
			this.incomingGotoSources = incomingGotoSources;
			this.nonGotoTargetIndices = nonGotoTargetIndices;
			this.backEdges = backEdges;
			this.labelToIndex = labelToIndex;
			this.handlerTargets = handlerTargets;
		}

		Set<Integer> branchTargets() {
			return branchTargets;
		}

		Map<Integer, List<Integer>> incomingGotoSources() {
			return incomingGotoSources;
		}

		Set<Integer> nonGotoTargetIndices() {
			return nonGotoTargetIndices;
		}

		List<int[]> backEdges() {
			return backEdges;
		}

		Map<java.lang.classfile.Label, Integer> labelToIndex() {
			return labelToIndex;
		}

		Set<Integer> handlerTargets() {
			return handlerTargets;
		}

		List<StackSlot>[] entryStacks(List<Instruction> instructions) {
			if (!entryStacksComputed) {
				cachedEntryStacks = computeEntryStacks(instructions, this);
				entryStacksComputed = true;
			}
			return cachedEntryStacks;
		}
	}

	private record StackSlot(boolean wide, Set<Integer> producerIndices) {
	}

	private static ControlFlowInfo collectControlFlowInfo(CodeModel codeModel) {
		Set<java.lang.classfile.Label> labels = new HashSet<>();
		for (CodeElement elem : codeModel) {
			if (elem instanceof BranchInstruction bi) {
				labels.add(bi.target());
			} else if (elem instanceof TableSwitchInstruction tsi) {
				labels.add(tsi.defaultTarget());
				for (var c : tsi.cases()) {
					labels.add(c.target());
				}
			} else if (elem instanceof LookupSwitchInstruction lsi) {
				labels.add(lsi.defaultTarget());
				for (var c : lsi.cases()) {
					labels.add(c.target());
				}
			}
		}
		for (var eh : codeModel.exceptionHandlers()) {
			labels.add(eh.handler());
		}
		Map<java.lang.classfile.Label, Integer> labelToIndex = new HashMap<>();
		Set<Integer> targetIndices = new HashSet<>();
		int instIndex = 0;
		for (CodeElement elem : codeModel) {
			if (elem instanceof java.lang.classfile.instruction.LabelTarget lt && labels.contains(lt.label())) {
				labelToIndex.put(lt.label(), instIndex);
				targetIndices.add(instIndex);
			} else if (elem instanceof Instruction) {
				instIndex++;
			}
		}
		Map<Integer, List<Integer>> incomingGotoSources = new HashMap<>();
		Set<Integer> nonGotoTargetIndices = new HashSet<>();
		Set<Integer> handlerTargets = new HashSet<>();
		List<int[]> backEdges = new ArrayList<>();
		for (var eh : codeModel.exceptionHandlers()) {
			Integer tgt = labelToIndex.get(eh.handler());
			if (tgt != null) {
				nonGotoTargetIndices.add(tgt);
				handlerTargets.add(tgt);
			}
		}
		int srcIdx = 0;
		for (CodeElement elem : codeModel) {
			if (elem instanceof BranchInstruction bi) {
				Integer tgt = labelToIndex.get(bi.target());
				if (tgt != null) {
					if (bi.opcode() == Opcode.GOTO || bi.opcode() == Opcode.GOTO_W) {
						incomingGotoSources.computeIfAbsent(tgt, ignored -> new ArrayList<>()).add(srcIdx);
					} else {
						nonGotoTargetIndices.add(tgt);
					}
					if (tgt <= srcIdx) {
						backEdges.add(new int[] { srcIdx, tgt });
					}
				}
			} else if (elem instanceof TableSwitchInstruction tsi) {
				recordSwitchTarget(tsi.defaultTarget(), labelToIndex, srcIdx, nonGotoTargetIndices, backEdges);
				for (var c : tsi.cases()) {
					recordSwitchTarget(c.target(), labelToIndex, srcIdx, nonGotoTargetIndices, backEdges);
				}
			} else if (elem instanceof LookupSwitchInstruction lsi) {
				recordSwitchTarget(lsi.defaultTarget(), labelToIndex, srcIdx, nonGotoTargetIndices, backEdges);
				for (var c : lsi.cases()) {
					recordSwitchTarget(c.target(), labelToIndex, srcIdx, nonGotoTargetIndices, backEdges);
				}
			}
			if (elem instanceof Instruction) {
				srcIdx++;
			}
		}
		return new ControlFlowInfo(targetIndices, incomingGotoSources, nonGotoTargetIndices, backEdges,
				labelToIndex, handlerTargets);
	}

	private static void recordSwitchTarget(
			java.lang.classfile.Label target,
			Map<java.lang.classfile.Label, Integer> labelToIndex,
			int srcIdx,
			Set<Integer> nonGotoTargetIndices,
			List<int[]> backEdges) {
		Integer tgt = labelToIndex.get(target);
		if (tgt != null) {
			nonGotoTargetIndices.add(tgt);
			if (tgt <= srcIdx) {
				backEdges.add(new int[] { srcIdx, tgt });
			}
		}
	}

	private static boolean hasBackEdgeReaching(List<int[]> backEdges, int storeIndex, int loadIndex) {
		for (int[] edge : backEdges) {
			if (edge[0] >= storeIndex && edge[1] <= loadIndex) {
				return true;
			}
		}
		return false;
	}

	private static boolean isReferenceStore(StoreInstruction st) {
		return switch (st.opcode()) {
			case ASTORE, ASTORE_0, ASTORE_1, ASTORE_2, ASTORE_3, ASTORE_W -> true;
			default -> false;
		};
	}

	private static boolean isIntStore(StoreInstruction st) {
		return switch (st.opcode()) {
			case ISTORE, ISTORE_0, ISTORE_1, ISTORE_2, ISTORE_3, ISTORE_W -> true;
			default -> false;
		};
	}

	private static boolean isReferenceLoad(LoadInstruction ld) {
		return switch (ld.opcode()) {
			case ALOAD, ALOAD_0, ALOAD_1, ALOAD_2, ALOAD_3, ALOAD_W -> true;
			default -> false;
		};
	}

	private static boolean isIntLoad(LoadInstruction ld) {
		return switch (ld.opcode()) {
			case ILOAD, ILOAD_0, ILOAD_1, ILOAD_2, ILOAD_3, ILOAD_W -> true;
			default -> false;
		};
	}

	private static boolean isUnsafeContainerDescriptor(String fieldDesc, Map<String, ClassModel> index) {
		if (fieldDesc == null) {
			return false;
		}
		if (MUTABLE_UNSAFE_CONTAINER_TYPES.contains(fieldDesc)) {
			return true;
		}
		if (fieldDesc.startsWith("L") && fieldDesc.endsWith(";")) {
			return isUnsafeContainerType(fieldDesc.substring(1, fieldDesc.length() - 1), index);
		}
		return false;
	}

	private static boolean isUnsafeContainerType(String ownerInternal, Map<String, ClassModel> index) {
		if (ownerInternal == null) {
			return false;
		}
		ArrayDeque<String> queue = new ArrayDeque<>();
		Set<String> visited = new HashSet<>();
		queue.add(ownerInternal);
		while (!queue.isEmpty()) {
			String cursor = queue.poll();
			if (cursor == null || "java/lang/Object".equals(cursor) || !visited.add(cursor)) {
				continue;
			}
			if (MUTABLE_UNSAFE_CONTAINER_TYPES.contains("L" + cursor + ";")) {
				return true;
			}
			ClassModel model = index.get(cursor);
			if (model == null) {
				continue;
			}
			model.superclass().map(ClassEntry::asInternalName).ifPresent(queue::add);
			for (ClassEntry iface : model.interfaces()) {
				queue.add(iface.asInternalName());
			}
		}
		return false;
	}

	private static boolean isUnsafeContainerProducerAt(
			ClassModel model,
			String internalName,
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			boolean isStaticMethod,
			Map<String, ClassModel> index,
			Set<Integer> visitedSlots,
			Set<String> visitedMethods,
			Set<String> visitedFields,
			Set<Integer> visitedConsumers) {
		return isUnsafeContainerProducerAt(model, internalName, instructions, cfg, consumerIndex,
				isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true);
	}

	private static boolean isUnsafeContainerProducerAt(
			ClassModel model,
			String internalName,
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			boolean isStaticMethod,
			Map<String, ClassModel> index,
			Set<Integer> visitedSlots,
			Set<String> visitedMethods,
			Set<String> visitedFields,
			Set<Integer> visitedConsumers,
			boolean followIncomingGotos) {
		int visitKey = followIncomingGotos ? consumerIndex : -(consumerIndex + 1);
		if (!visitedConsumers.add(visitKey)) {
			return false;
		}
		try {
			// 若消费指令位于汇合标签（如三元表达式 this.map = flag ? new HashMap<>() : Map.of()），并行追溯所有 GOTO 前驱分支
			if (followIncomingGotos) {
				List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
				if (gotoSources != null) {
					for (int gotoIdx : gotoSources) {
						if (isUnsafeContainerProducerAt(model, internalName, instructions, cfg, gotoIdx,
								isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
				}
			}
			for (int j = consumerIndex - 1; j >= 0; j--) {
				Instruction prev = instructions.get(j);
				// 在跳过 CHECKCAST/DUP/DUP_X1/链式存储后若命中汇合标签，同样并行追溯其 GOTO 前驱分支
				List<Integer> midGotoSources = cfg.incomingGotoSources().get(j + 1);
				if (midGotoSources != null && (j + 1) != consumerIndex) {
					for (int gotoIdx : midGotoSources) {
						if (isUnsafeContainerProducerAt(model, internalName, instructions, cfg, gotoIdx,
								isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
				}
				if (prev instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
						&& tci.opcode() == Opcode.CHECKCAST) {
					continue;
				}
				if (prev instanceof java.lang.classfile.instruction.NewObjectInstruction noi) {
					return isUnsafeContainerType(noi.className().asInternalName(), index);
				}
				// 兼容链式赋值右侧目标本身（如 DUP_X1; PUTFIELD b）：DUP/DUP_X1 仅复制值引用，继续向前追溯真实生产者
				if (prev instanceof java.lang.classfile.instruction.StackInstruction dupInst
						&& (dupInst.opcode() == Opcode.DUP_X1 || dupInst.opcode() == Opcode.DUP)) {
					continue;
				}
				// 兼容局部变量链式赋值（如 this.a = local = new HashMap<>()）：javac 生成 DUP; ASTORE n; PUTFIELD a
				if (prev instanceof StoreInstruction chainLocalStore && isReferenceStore(chainLocalStore)) {
					int dupIdx = j - 1;
					if (dupIdx >= 0 && instructions.get(dupIdx) instanceof java.lang.classfile.instruction.StackInstruction si
							&& (si.opcode() == Opcode.DUP || si.opcode() == Opcode.DUP_X1)) {
						j = dupIdx;
						continue;
					}
					return false;
				}
				// 兼容链式赋值（如 this.a = this.b = new HashMap<>()）：
				// javac 生成 DUP_X1; PUTFIELD b; PUTFIELD a（静态为 DUP; PUTSTATIC b; PUTSTATIC a）
				if (prev instanceof FieldInstruction chainStore
						&& (chainStore.opcode() == Opcode.PUTFIELD || chainStore.opcode() == Opcode.PUTSTATIC)) {
					int dupIdx = j - 1;
					if (dupIdx >= 0 && instructions.get(dupIdx) instanceof java.lang.classfile.instruction.StackInstruction si
							&& (si.opcode() == Opcode.DUP_X1 || si.opcode() == Opcode.DUP)) {
						j = dupIdx;
						continue;
					}
					return false;
				}
				// 兼容单跳本类字段别名（如 this.b = this.a / CACHE_B = CACHE_A）
				if (prev instanceof FieldInstruction aliasRead
						&& (aliasRead.opcode() == Opcode.GETFIELD || aliasRead.opcode() == Opcode.GETSTATIC)
						&& internalName.equals(aliasRead.owner().asInternalName())) {
					String aliasFieldKey = aliasRead.name().stringValue() + ":" + aliasRead.type().stringValue();
					if (visitedFields.add(aliasFieldKey)) {
						try {
							Opcode aliasStoreOp = aliasRead.opcode() == Opcode.GETSTATIC ? Opcode.PUTSTATIC : Opcode.PUTFIELD;
							for (int k = 0; k < instructions.size(); k++) {
								if (instructions.get(k) instanceof FieldInstruction fi
										&& fi.opcode() == aliasStoreOp
										&& internalName.equals(fi.owner().asInternalName())
										&& aliasRead.name().stringValue().equals(fi.name().stringValue())
										&& aliasRead.type().stringValue().equals(fi.type().stringValue())
										&& isUnsafeContainerProducerAt(model, internalName, instructions, cfg, k,
												isStaticMethod, index, new HashSet<>(), visitedMethods, visitedFields, visitedConsumers, true)) {
									return true;
								}
							}
						} finally {
							visitedFields.remove(aliasFieldKey);
						}
					}
					return false;
				}
				// 兼容局部变量中转与 if/else 分支汇合，并在同基本块内按反向到达定义处理死变量槽复用防误报；静态方法允许回溯 slot 0
				if (prev instanceof LoadInstruction ld && isReferenceLoad(ld)) {
					int slot = ld.slot();
					if ((!isStaticMethod && slot == 0) || !visitedSlots.add(slot)) {
						return false;
					}
					try {
						int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), j, slot, true);
						if (dominatingStore >= 0) {
							return isUnsafeContainerProducerAt(model, internalName, instructions, cfg, dominatingStore,
									isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true);
						}
						for (int k = 0; k < instructions.size(); k++) {
							if (k >= j && !hasBackEdgeReaching(cfg.backEdges(), k, j)) {
								continue;
							}
							if (instructions.get(k) instanceof StoreInstruction st
									&& isReferenceStore(st) && st.slot() == slot
									&& isUnsafeContainerProducerAt(model, internalName, instructions, cfg, k,
											isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true)) {
								return true;
							}
						}
						return false;
					} finally {
						visitedSlots.remove(slot);
					}
				}
				if (prev instanceof InvokeInstruction ii) {
					String owner = ii.owner().asInternalName();
					String name = ii.name().stringValue();
					String desc = ii.type().stringValue();
					if (ii.opcode() == Opcode.INVOKESPECIAL && "<init>".equals(name)) {
						return isUnsafeContainerType(owner, index);
					}
					if (ii.opcode() == Opcode.INVOKEVIRTUAL && "java/util/Optional".equals(owner)) {
						if ("orElse".equals(name) && "(Ljava/lang/Object;)Ljava/lang/Object;".equals(desc)) {
							if (isUnsafeContainerProducerAt(model, internalName, instructions, cfg, j,
									isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true)) {
								return true;
							}
						} else if ("orElseGet".equals(name)
								&& "(Ljava/util/function/Supplier;)Ljava/lang/Object;".equals(desc)) {
							if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, j,
									isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), true)) {
								return true;
							}
						}
					}
					if (ii.opcode() == Opcode.INVOKEINTERFACE && "collect".equals(name)) {
						if ("java/util/stream/Stream".equals(owner)) {
							if ("(Ljava/util/stream/Collector;)Ljava/lang/Object;".equals(desc)
									&& isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, j,
											isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), true)) {
								return true;
							}
							// 3 参 Stream.collect(Supplier, BiConsumer, BiConsumer)：按前向 CFG 操作数栈直接定位第 1 参数 Supplier 生产者
							if ("(Ljava/util/function/Supplier;Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;)Ljava/lang/Object;".equals(desc)) {
								for (int supplierNext : findArgProducerNextIndices(instructions, cfg, j, 2)) {
									if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, supplierNext,
											isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), false)) {
										return true;
									}
								}
							}
						} else if (("java/util/stream/IntStream".equals(owner)
								|| "java/util/stream/LongStream".equals(owner)
								|| "java/util/stream/DoubleStream".equals(owner))
								&& desc.startsWith("(Ljava/util/function/Supplier;")) {
							// 原始流 3 参 collect(Supplier, Obj{Int,Long,Double}Consumer, BiConsumer)：第 1 参数 Supplier 同样位于栈顶起第 3 槽位
							for (int supplierNext : findArgProducerNextIndices(instructions, cfg, j, 2)) {
								if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, supplierNext,
										isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), false)) {
									return true;
								}
							}
						}
					}
					if (ii.opcode() == Opcode.INVOKESTATIC) {
						if (UNSAFE_CONTAINER_STATIC_FACTORIES.contains(owner + "." + name)) {
							return true;
						}
						// 透传 Objects.requireNonNull(expr[, msg]) 与 requireNonNullElse/requireNonNullElseGet，按前向 CFG 操作数栈精确解析各参数生产者
						if ("java/util/Objects".equals(owner)
								&& ("requireNonNull".equals(name)
										|| "requireNonNullElse".equals(name)
										|| "requireNonNullElseGet".equals(name))) {
							if ("(Ljava/lang/Object;)Ljava/lang/Object;".equals(desc)) {
								return isUnsafeContainerProducerAt(model, internalName, instructions, cfg, j,
										isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true);
							}
							// requireNonNullElse(obj, defaultObj)：任一参数为不安全可变容器均须拦截
							if ("requireNonNullElse".equals(name)
									&& isUnsafeContainerProducerAt(model, internalName, instructions, cfg, j,
											isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, true)) {
								return true;
							}
							// requireNonNullElseGet(obj, supplier)：检查第 2 参数 Supplier（支持三元汇合、字段常量、局部槽回溯与方法引用/lambda）是否返回不安全可变容器
							if ("requireNonNullElseGet".equals(name)
									&& isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, j,
											isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), true)) {
								return true;
							}
							// 第 1 参数 obj（栈顶起第 2 个槽位）：通过前向 CFG 操作数栈分析兼容 &&/||、带副作用前缀嵌套三元与 DUP2/POP2
							for (int firstArgNext : findArgProducerNextIndices(instructions, cfg, j, 1)) {
								if (isUnsafeContainerProducerAt(model, internalName, instructions, cfg, firstArgNext,
										isStaticMethod, index, visitedSlots, visitedMethods, visitedFields, visitedConsumers, false)) {
									return true;
								}
							}
							return false;
						}
					}
					// 递归追踪同类私有/静态工厂方法，以及全项目（cn/game/）跨类静态工厂方法（受 index 与 visitedMethods 保护防循环）
					boolean sameClassHelper = internalName.equals(owner)
							&& (ii.opcode() == Opcode.INVOKESTATIC || ii.opcode() == Opcode.INVOKESPECIAL || ii.opcode() == Opcode.INVOKEVIRTUAL);
					boolean crossClassStaticHelper = !sameClassHelper
							&& ii.opcode() == Opcode.INVOKESTATIC
							&& owner.startsWith("cn/game/")
							&& index.containsKey(owner);
					if (sameClassHelper || crossClassStaticHelper) {
						ClassModel targetModel = sameClassHelper ? model : index.get(owner);
						String methodKey = owner + "#" + name + desc;
						if (targetModel != null && visitedMethods.add(methodKey)) {
							try {
								return helperReturnsUnsafeContainer(targetModel, owner, name, desc, index, visitedMethods);
							} finally {
								visitedMethods.remove(methodKey);
							}
						}
					}
					return false;
				}
				return false;
			}
			return false;
		} finally {
			visitedConsumers.remove(visitKey);
		}
	}

	/** {@code Collectors.collectingAndThen} 常见不可变结果包装 finisher（命中时不误报为可变容器） */
	private static final Set<String> IMMUTABLE_WRAPPER_FINISHERS = Set.of(
			"java/util/Collections.unmodifiableList",
			"java/util/Collections.unmodifiableSet",
			"java/util/Collections.unmodifiableMap",
			"java/util/Collections.unmodifiableSortedMap",
			"java/util/Collections.unmodifiableNavigableMap",
			"java/util/Collections.unmodifiableSortedSet",
			"java/util/Collections.unmodifiableNavigableSet",
			"java/util/Collections.unmodifiableCollection",
			"java/util/List.copyOf",
			"java/util/Set.copyOf",
			"java/util/Map.copyOf");

	private static boolean isImmutableWrapperFinisher(List<Instruction> instructions, int collectingAndThenIndex) {
		int idx = collectingAndThenIndex - 1;
		while (idx >= 0
				&& instructions.get(idx) instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
				&& tci.opcode() == Opcode.CHECKCAST) {
			idx--;
		}
		if (idx < 0 || !(instructions.get(idx) instanceof InvokeDynamicInstruction idi)) {
			return false;
		}
		for (Object bsmArg : idi.bootstrapArgs()) {
			if (bsmArg instanceof DirectMethodHandleDesc handle
					&& handle.kind() == DirectMethodHandleDesc.Kind.STATIC) {
				String ownerDesc = handle.owner().descriptorString();
				if (ownerDesc.startsWith("L") && ownerDesc.endsWith(";")) {
					String targetOwner = ownerDesc.substring(1, ownerDesc.length() - 1);
					if (IMMUTABLE_WRAPPER_FINISHERS.contains(targetOwner + "." + handle.methodName())) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/**
	 * 检查 {@code Stream.collect(Collector)} 实参是否为非线程安全可变容器收集器
	 * （支持三元汇合、局部槽中转、本类字段常量、{@code Collectors.{collectingAndThen,mapping,filtering,flatMapping}} 组合器解包
	 * 与同类/项目静态 Collector 工厂追踪）。
	 */
	private static boolean isUnsafeCollectorProducerAt(
			ClassModel model,
			String internalName,
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			boolean isStaticMethod,
			Map<String, ClassModel> index,
			Set<String> visitedMethods,
			Set<Integer> visitedSlots,
			Set<String> visitedFields,
			Set<Integer> visitedConsumers,
			boolean followIncomingGotos) {
		int visitKey = followIncomingGotos ? consumerIndex : -(consumerIndex + 1);
		if (!visitedConsumers.add(visitKey)) {
			return false;
		}
		try {
			if (followIncomingGotos) {
				List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
				if (gotoSources != null) {
					for (int gotoIdx : gotoSources) {
						if (isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, gotoIdx,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
				}
			}
			int idx = consumerIndex - 1;
			while (idx >= 0
					&& instructions.get(idx) instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
					&& tci.opcode() == Opcode.CHECKCAST) {
				idx--;
			}
			if (idx < 0) {
				return false;
			}
			List<Integer> midGotoSources = cfg.incomingGotoSources().get(idx + 1);
			if (midGotoSources != null && (idx + 1) != consumerIndex) {
				for (int gotoIdx : midGotoSources) {
					if (isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, gotoIdx,
							isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
						return true;
					}
				}
			}
			Instruction prev = instructions.get(idx);
			if (prev instanceof FieldInstruction fi
					&& (fi.opcode() == Opcode.GETSTATIC || fi.opcode() == Opcode.GETFIELD)
					&& internalName.equals(fi.owner().asInternalName())) {
				String fieldKey = fi.name().stringValue() + ":" + fi.type().stringValue();
				if (visitedFields.add(fieldKey)) {
					try {
						Opcode storeOp = fi.opcode() == Opcode.GETSTATIC ? Opcode.PUTSTATIC : Opcode.PUTFIELD;
						String initMethod = fi.opcode() == Opcode.GETSTATIC ? "<clinit>" : "<init>";
						for (MethodModel mm : model.methods()) {
							if (!initMethod.equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
								continue;
							}
							CodeModel initCode = mm.code().get();
							List<Instruction> initInsts = extractInstructions(initCode);
							ControlFlowInfo initCfg = collectControlFlowInfo(initCode);
							boolean initStatic = "<clinit>".equals(initMethod);
							for (int k = 0; k < initInsts.size(); k++) {
								if (initInsts.get(k) instanceof FieldInstruction st
										&& st.opcode() == storeOp
										&& internalName.equals(st.owner().asInternalName())
										&& fi.name().stringValue().equals(st.name().stringValue())
										&& fi.type().stringValue().equals(st.type().stringValue())
										&& isUnsafeCollectorProducerAt(model, internalName, initInsts, initCfg, k,
												initStatic, index, visitedMethods, new HashSet<>(), visitedFields, new HashSet<>(), true)) {
									return true;
								}
							}
						}
					} finally {
						visitedFields.remove(fieldKey);
					}
				}
				return false;
			}
			if (prev instanceof LoadInstruction ld && isReferenceLoad(ld)) {
				int slot = ld.slot();
				if ((!isStaticMethod && slot == 0) || !visitedSlots.add(slot)) {
					return false;
				}
				try {
					int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), idx, slot, true);
					if (dominatingStore >= 0) {
						return isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, dominatingStore,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true);
					}
					for (int k = 0; k < instructions.size(); k++) {
						if (k >= idx && !hasBackEdgeReaching(cfg.backEdges(), k, idx)) {
							continue;
						}
						if (instructions.get(k) instanceof StoreInstruction st
								&& isReferenceStore(st) && st.slot() == slot
								&& isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, k,
										isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
					return false;
				} finally {
					visitedSlots.remove(slot);
				}
			}
			if (prev instanceof InvokeInstruction collectorCall) {
				String cOwner = collectorCall.owner().asInternalName();
				String cName = collectorCall.name().stringValue();
				String cDesc = collectorCall.type().stringValue();
				if (collectorCall.opcode() == Opcode.INVOKESTATIC && "java/util/stream/Collector".equals(cOwner)
						&& "of".equals(cName) && cDesc.startsWith("(Ljava/util/function/Supplier;")) {
					int paramCount = countMethodDescriptorParams(cDesc);
					if (paramCount >= 4) {
						for (int supNext : findArgProducerNextIndices(instructions, cfg, idx, paramCount - 1)) {
							if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, supNext,
									isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), false)) {
								return true;
							}
						}
					}
					return false;
				}
				if (collectorCall.opcode() == Opcode.INVOKESTATIC && "java/util/stream/Collectors".equals(cOwner)) {
					if (UNSAFE_STREAM_COLLECTORS.contains(cName)) {
						return true;
					}
					// Collectors.mapping / filtering / flatMapping 的下游 Collector 位于最后一位参数（栈顶）
					if ("mapping".equals(cName) || "filtering".equals(cName) || "flatMapping".equals(cName)) {
						return isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, idx,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true);
					}
					// Collectors.groupingByConcurrent(fn[, mapFactory][, downstream])：
					// 1 参重载默认下游为 Collectors.toList()（非线程安全 ArrayList），2/3 参检查下游 Collector 与可选 mapFactory
					if ("groupingByConcurrent".equals(cName)) {
						if (!cDesc.contains("Ljava/util/stream/Collector;)")) {
							return true;
						}
						if (isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, idx,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
							return true;
						}
						if (cDesc.contains("Ljava/util/function/Supplier;Ljava/util/stream/Collector;)")) {
							for (int mapSupNext : findArgProducerNextIndices(instructions, cfg, idx, 1)) {
								if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, mapSupNext,
										isStaticMethod, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), false)) {
									return true;
								}
							}
						}
						return false;
					}
					// Collectors.teeing(downstream1, downstream2, merger)：任一下游 Collector 产出非线程安全容器即拦截
					if ("teeing".equals(cName)) {
						for (int offset = 1; offset <= 2; offset++) {
							for (int downstreamNext : findArgProducerNextIndices(instructions, cfg, idx, offset)) {
								if (isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, downstreamNext,
										isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, false)) {
									return true;
								}
							}
						}
						return false;
					}
					if ("collectingAndThen".equals(cName)) {
						// 若 finisher 为 Collections::unmodifiable* 或 List/Set/Map::copyOf 等不可变包装，最终产物线程安全不误报
						if (isImmutableWrapperFinisher(instructions, idx)) {
							return false;
						}
						for (int downstreamNext : findArgProducerNextIndices(instructions, cfg, idx, 1)) {
							if (isUnsafeCollectorProducerAt(model, internalName, instructions, cfg, downstreamNext,
									isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, false)) {
								return true;
							}
						}
					}
					return false;
				}
				// 追踪同类或 cn/game/ 下返回 Collector 的辅助工厂方法
				if (cDesc.endsWith(")Ljava/util/stream/Collector;")) {
					boolean sameClassHelper = internalName.equals(cOwner)
							&& (collectorCall.opcode() == Opcode.INVOKESTATIC
									|| collectorCall.opcode() == Opcode.INVOKESPECIAL
									|| collectorCall.opcode() == Opcode.INVOKEVIRTUAL);
					boolean crossClassStaticHelper = !sameClassHelper
							&& collectorCall.opcode() == Opcode.INVOKESTATIC
							&& cOwner.startsWith("cn/game/")
							&& index.containsKey(cOwner);
					if (sameClassHelper || crossClassStaticHelper) {
						ClassModel targetModel = sameClassHelper ? model : index.get(cOwner);
						String methodKey = "collector:" + cOwner + "#" + cName + cDesc;
						if (targetModel != null && visitedMethods.add(methodKey)) {
							try {
								return helperReturnsUnsafeCollector(targetModel, cOwner, cName, cDesc, index, visitedMethods);
							} finally {
								visitedMethods.remove(methodKey);
							}
						}
					}
				}
			}
			return false;
		} finally {
			visitedConsumers.remove(visitKey);
		}
	}

	/**
	 * 检查 {@code Objects.requireNonNullElseGet(obj, supplier)} 或 3 参 {@code Stream.collect(supplier, ...)} 的 {@code Supplier}
	 * 参数（支持三元汇合、本类字段常量、局部槽中转、方法引用如 {@code HashMap::new} / {@code Maps::newHashMap} 或全项目 {@code cn/game/} lambda/静态方法）
	 * 是否返回非线程安全可变容器。
	 */
	private static boolean isUnsafeSupplierProducerAt(
			ClassModel model,
			String internalName,
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			boolean isStaticMethod,
			Map<String, ClassModel> index,
			Set<String> visitedMethods,
			Set<Integer> visitedSlots,
			Set<String> visitedFields,
			Set<Integer> visitedConsumers,
			boolean followIncomingGotos) {
		int visitKey = followIncomingGotos ? consumerIndex : -(consumerIndex + 1);
		if (!visitedConsumers.add(visitKey)) {
			return false;
		}
		try {
			if (followIncomingGotos) {
				List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
				if (gotoSources != null) {
					for (int gotoIdx : gotoSources) {
						if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, gotoIdx,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
				}
			}
			int idx = consumerIndex - 1;
			while (idx >= 0
					&& instructions.get(idx) instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
					&& tci.opcode() == Opcode.CHECKCAST) {
				idx--;
			}
			if (idx < 0) {
				return false;
			}
			List<Integer> midGotoSources = cfg.incomingGotoSources().get(idx + 1);
			if (midGotoSources != null && (idx + 1) != consumerIndex) {
				for (int gotoIdx : midGotoSources) {
					if (isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, gotoIdx,
							isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
						return true;
					}
				}
			}
			Instruction prev = instructions.get(idx);
			if (prev instanceof FieldInstruction fi
					&& (fi.opcode() == Opcode.GETSTATIC || fi.opcode() == Opcode.GETFIELD)
					&& internalName.equals(fi.owner().asInternalName())) {
				String fieldKey = fi.name().stringValue() + ":" + fi.type().stringValue();
				if (visitedFields.add(fieldKey)) {
					try {
						Opcode storeOp = fi.opcode() == Opcode.GETSTATIC ? Opcode.PUTSTATIC : Opcode.PUTFIELD;
						String initMethod = fi.opcode() == Opcode.GETSTATIC ? "<clinit>" : "<init>";
						for (MethodModel mm : model.methods()) {
							if (!initMethod.equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
								continue;
							}
							CodeModel initCode = mm.code().get();
							List<Instruction> initInsts = extractInstructions(initCode);
							ControlFlowInfo initCfg = collectControlFlowInfo(initCode);
							boolean initStatic = "<clinit>".equals(initMethod);
							for (int k = 0; k < initInsts.size(); k++) {
								if (initInsts.get(k) instanceof FieldInstruction st
										&& st.opcode() == storeOp
										&& internalName.equals(st.owner().asInternalName())
										&& fi.name().stringValue().equals(st.name().stringValue())
										&& fi.type().stringValue().equals(st.type().stringValue())
										&& isUnsafeSupplierProducerAt(model, internalName, initInsts, initCfg, k,
												initStatic, index, visitedMethods, new HashSet<>(), visitedFields, new HashSet<>(), true)) {
									return true;
								}
							}
						}
					} finally {
						visitedFields.remove(fieldKey);
					}
				}
				return false;
			}
			if (prev instanceof LoadInstruction ld && isReferenceLoad(ld)) {
				int slot = ld.slot();
				if ((!isStaticMethod && slot == 0) || !visitedSlots.add(slot)) {
					return false;
				}
				try {
					int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), idx, slot, true);
					if (dominatingStore >= 0) {
						return isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, dominatingStore,
								isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true);
					}
					for (int k = 0; k < instructions.size(); k++) {
						if (k >= idx && !hasBackEdgeReaching(cfg.backEdges(), k, idx)) {
							continue;
						}
						if (instructions.get(k) instanceof StoreInstruction st
								&& isReferenceStore(st) && st.slot() == slot
								&& isUnsafeSupplierProducerAt(model, internalName, instructions, cfg, k,
										isStaticMethod, index, visitedMethods, visitedSlots, visitedFields, visitedConsumers, true)) {
							return true;
						}
					}
					return false;
				} finally {
					visitedSlots.remove(slot);
				}
			}
			if (prev instanceof InvokeDynamicInstruction idi) {
				for (Object bsmArg : idi.bootstrapArgs()) {
					if (bsmArg instanceof DirectMethodHandleDesc handle) {
						String ownerDesc = handle.owner().descriptorString();
						if (!ownerDesc.startsWith("L") || !ownerDesc.endsWith(";")) {
							continue;
						}
						String targetOwner = ownerDesc.substring(1, ownerDesc.length() - 1);
						String targetMethod = handle.methodName();
						String targetDesc = handle.lookupDescriptor();
						if (handle.kind() == DirectMethodHandleDesc.Kind.CONSTRUCTOR
								&& isUnsafeContainerType(targetOwner, index)) {
							return true;
						}
						if (handle.kind() == DirectMethodHandleDesc.Kind.STATIC
								&& UNSAFE_CONTAINER_STATIC_FACTORIES.contains(targetOwner + "." + targetMethod)) {
							return true;
						}
						ClassModel targetModel = internalName.equals(targetOwner)
								? model
								: (targetOwner.startsWith("cn/game/") ? index.get(targetOwner) : null);
						if (targetModel != null) {
							String methodKey = targetOwner + "#" + targetMethod + targetDesc;
							if (visitedMethods.add(methodKey)) {
								try {
									if (helperReturnsUnsafeContainer(targetModel, targetOwner, targetMethod, targetDesc, index, visitedMethods)) {
										return true;
									}
								} finally {
									visitedMethods.remove(methodKey);
								}
							}
						}
					}
				}
			}
			return false;
		} finally {
			visitedConsumers.remove(visitKey);
		}
	}

	/**
	 * 基于方法级前向 CFG 抽象操作数栈分析，返回调用指令 {@code invokeIndex} 处自栈顶向下第 {@code argOffsetFromTop}
	 * 个实参（0=最末参数，1=倒数第 2 参数，2=倒数第 3 参数）所有可能生产者指令的 {@code producerIndex + 1} 列表。
	 * 天然兼容短路布尔 {@code &&}/{@code ||}、带副作用前缀的嵌套三元表达式、{@code switch} 与 {@code DUP2}/{@code POP2} 宽窄槽位。
	 */
	private static List<Integer> findArgProducerNextIndices(
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int invokeIndex,
			int argOffsetFromTop) {
		List<StackSlot>[] stacks = cfg.entryStacks(instructions);
		if (stacks == null || invokeIndex < 0 || invokeIndex >= stacks.length) {
			return Collections.emptyList();
		}
		List<StackSlot> entryStack = stacks[invokeIndex];
		if (entryStack == null) {
			return Collections.emptyList();
		}
		int slotIndex = entryStack.size() - 1 - argOffsetFromTop;
		if (slotIndex < 0 || slotIndex >= entryStack.size()) {
			return Collections.emptyList();
		}
		Set<Integer> producers = entryStack.get(slotIndex).producerIndices();
		if (producers.isEmpty()) {
			return Collections.emptyList();
		}
		List<Integer> nextIndices = new ArrayList<>(producers.size());
		for (int p : producers) {
			if (p >= 0 && p < instructions.size()) {
				nextIndices.add(p + 1);
			}
		}
		return nextIndices;
	}

	private static final java.util.concurrent.atomic.AtomicInteger STACK_ABORT_COUNT =
			new java.util.concurrent.atomic.AtomicInteger(0);

	/** 重置前向 CFG 栈帧分析中止计数（供测试套件全仓扫描前清零） */
	static void resetStackAbortCount() {
		STACK_ABORT_COUNT.set(0);
	}

	/** 获取前向 CFG 栈帧分析中止次数（非零说明发生步数超限或未支持指令降级，测试套件须断言为 0） */
	static int getStackAbortCount() {
		return STACK_ABORT_COUNT.get();
	}

	@SuppressWarnings("unchecked")
	private static List<StackSlot>[] computeEntryStacks(List<Instruction> instructions, ControlFlowInfo cfg) {
		int size = instructions.size();
		if (size == 0) {
			return new List[0];
		}
		List<StackSlot>[] entryStacks = new List[size];
		ArrayDeque<Integer> worklist = new ArrayDeque<>();
		boolean[] inQueue = new boolean[size];

		entryStacks[0] = new ArrayList<>();
		worklist.add(0);
		inQueue[0] = true;

		for (int handlerIdx : cfg.handlerTargets()) {
			if (handlerIdx >= 0 && handlerIdx < size) {
				List<StackSlot> exStack = new ArrayList<>(1);
				exStack.add(new StackSlot(false, Set.of(-1)));
				if (mergeStackInto(entryStacks, handlerIdx, exStack) && !inQueue[handlerIdx]) {
					worklist.add(handlerIdx);
					inQueue[handlerIdx] = true;
				}
			}
		}

		int maxSteps = Math.max(size * 64 + 1024, 8192);
		int steps = 0;
		while (!worklist.isEmpty()) {
			if (++steps > maxSteps) {
				STACK_ABORT_COUNT.incrementAndGet();
				log.warn("[ARCH_SCANNER_STACK_ABORT] 前向 CFG 操作数栈分析步数超限 size={} maxSteps={}", size, maxSteps);
				return null;
			}
			int i = worklist.poll();
			inQueue[i] = false;
			List<StackSlot> inStack = entryStacks[i];
			if (inStack == null) {
				continue;
			}
			List<StackSlot> stack = new ArrayList<>(inStack);
			Instruction inst = instructions.get(i);
			boolean fallthrough = true;
			List<Integer> jumpTargets = null;

			if (inst instanceof java.lang.classfile.instruction.ConstantInstruction ci) {
				Opcode op = ci.opcode();
				boolean wide = op == Opcode.LCONST_0 || op == Opcode.LCONST_1
						|| op == Opcode.DCONST_0 || op == Opcode.DCONST_1 || op == Opcode.LDC2_W;
				stack.add(new StackSlot(wide, Set.of(i)));
			} else if (inst instanceof LoadInstruction ld) {
				boolean wide = ld.typeKind() == java.lang.classfile.TypeKind.LONG
						|| ld.typeKind() == java.lang.classfile.TypeKind.DOUBLE;
				stack.add(new StackSlot(wide, Set.of(i)));
			} else if (inst instanceof StoreInstruction) {
				if (!popN(stack, 1)) {
					return null;
				}
			} else if (inst instanceof java.lang.classfile.instruction.NewObjectInstruction) {
				stack.add(new StackSlot(false, Set.of(i)));
			} else if (inst instanceof java.lang.classfile.instruction.NewPrimitiveArrayInstruction
					|| inst instanceof java.lang.classfile.instruction.NewReferenceArrayInstruction) {
				if (!popN(stack, 1)) {
					return null;
				}
				stack.add(new StackSlot(false, Set.of(i)));
			} else if (inst instanceof java.lang.classfile.instruction.NewMultiArrayInstruction nma) {
				if (!popN(stack, nma.dimensions())) {
					return null;
				}
				stack.add(new StackSlot(false, Set.of(i)));
			} else if (inst instanceof java.lang.classfile.instruction.ArrayLoadInstruction ali) {
				if (!popN(stack, 2)) {
					return null;
				}
				boolean wide = ali.opcode() == Opcode.LALOAD || ali.opcode() == Opcode.DALOAD;
				stack.add(new StackSlot(wide, Set.of(i)));
			} else if (inst instanceof java.lang.classfile.instruction.ArrayStoreInstruction) {
				if (!popN(stack, 3)) {
					return null;
				}
			} else if (inst instanceof java.lang.classfile.instruction.TypeCheckInstruction tci) {
				if (tci.opcode() == Opcode.CHECKCAST) {
					if (stack.isEmpty()) {
						return null;
					}
					// CHECKCAST 不改变运行时对象，透传原有生产者集合
				} else {
					if (!popN(stack, 1)) {
						return null;
					}
					stack.add(new StackSlot(false, Set.of(i)));
				}
			} else if (inst instanceof java.lang.classfile.instruction.ConvertInstruction cv) {
				if (!popN(stack, 1)) {
					return null;
				}
				boolean wide = cv.toType() == java.lang.classfile.TypeKind.LONG
						|| cv.toType() == java.lang.classfile.TypeKind.DOUBLE;
				stack.add(new StackSlot(wide, Set.of(i)));
			} else if (inst instanceof java.lang.classfile.instruction.OperatorInstruction oi) {
				Opcode op = oi.opcode();
				int popCount = (op == Opcode.INEG || op == Opcode.LNEG || op == Opcode.FNEG
						|| op == Opcode.DNEG || op == Opcode.ARRAYLENGTH) ? 1 : 2;
				if (!popN(stack, popCount)) {
					return null;
				}
				boolean wide = op != Opcode.LCMP && op != Opcode.FCMPL && op != Opcode.FCMPG
						&& op != Opcode.DCMPL && op != Opcode.DCMPG && op != Opcode.ARRAYLENGTH
						&& (oi.typeKind() == java.lang.classfile.TypeKind.LONG
								|| oi.typeKind() == java.lang.classfile.TypeKind.DOUBLE);
				stack.add(new StackSlot(wide, Set.of(i)));
			} else if (inst instanceof FieldInstruction fi) {
				boolean wide = isWideDescriptor(fi.type().stringValue());
				if (fi.opcode() == Opcode.GETSTATIC) {
					stack.add(new StackSlot(wide, Set.of(i)));
				} else if (fi.opcode() == Opcode.GETFIELD) {
					if (!popN(stack, 1)) {
						return null;
					}
					stack.add(new StackSlot(wide, Set.of(i)));
				} else if (fi.opcode() == Opcode.PUTSTATIC) {
					if (!popN(stack, 1)) {
						return null;
					}
				} else if (fi.opcode() == Opcode.PUTFIELD) {
					if (!popN(stack, 2)) {
						return null;
					}
				} else {
					return null;
				}
			} else if (inst instanceof InvokeInstruction ii) {
				String mDesc = ii.type().stringValue();
				int popCount = countMethodDescriptorParams(mDesc) + (ii.opcode() == Opcode.INVOKESTATIC ? 0 : 1);
				if (!popN(stack, popCount)) {
					return null;
				}
				if (!mDesc.endsWith(")V")) {
					stack.add(new StackSlot(isWideReturnDescriptor(mDesc), Set.of(i)));
				}
			} else if (inst instanceof InvokeDynamicInstruction idi) {
				String mDesc = idi.type().stringValue();
				if (!popN(stack, countMethodDescriptorParams(mDesc))) {
					return null;
				}
				if (!mDesc.endsWith(")V")) {
					stack.add(new StackSlot(isWideReturnDescriptor(mDesc), Set.of(i)));
				}
			} else if (inst instanceof java.lang.classfile.instruction.StackInstruction si) {
				if (!applyStackInstruction(stack, si.opcode())) {
					return null;
				}
			} else if (inst instanceof BranchInstruction bi) {
				Opcode op = bi.opcode();
				if (op == Opcode.GOTO || op == Opcode.GOTO_W) {
					fallthrough = false;
					Integer tgt = cfg.labelToIndex().get(bi.target());
					if (tgt != null) {
						jumpTargets = List.of(tgt);
					}
				} else {
					int condPop = countConditionalBranchOperands(op);
					if (condPop <= 0 || !popN(stack, condPop)) {
						return null;
					}
					Integer tgt = cfg.labelToIndex().get(bi.target());
					if (tgt != null) {
						jumpTargets = List.of(tgt);
					}
				}
			} else if (inst instanceof TableSwitchInstruction tsi) {
				if (!popN(stack, 1)) {
					return null;
				}
				fallthrough = false;
				jumpTargets = new ArrayList<>();
				Integer defTgt = cfg.labelToIndex().get(tsi.defaultTarget());
				if (defTgt != null) {
					jumpTargets.add(defTgt);
				}
				for (var c : tsi.cases()) {
					Integer cTgt = cfg.labelToIndex().get(c.target());
					if (cTgt != null) {
						jumpTargets.add(cTgt);
					}
				}
			} else if (inst instanceof LookupSwitchInstruction lsi) {
				if (!popN(stack, 1)) {
					return null;
				}
				fallthrough = false;
				jumpTargets = new ArrayList<>();
				Integer defTgt = cfg.labelToIndex().get(lsi.defaultTarget());
				if (defTgt != null) {
					jumpTargets.add(defTgt);
				}
				for (var c : lsi.cases()) {
					Integer cTgt = cfg.labelToIndex().get(c.target());
					if (cTgt != null) {
						jumpTargets.add(cTgt);
					}
				}
			} else if (inst instanceof ReturnInstruction ri) {
				if (ri.opcode() != Opcode.RETURN && !popN(stack, 1)) {
					return null;
				}
				fallthrough = false;
			} else if (inst instanceof java.lang.classfile.instruction.ThrowInstruction) {
				if (!popN(stack, 1)) {
					return null;
				}
				fallthrough = false;
			} else if (inst instanceof java.lang.classfile.instruction.MonitorInstruction) {
				if (!popN(stack, 1)) {
					return null;
				}
			} else if (inst instanceof java.lang.classfile.instruction.IncrementInstruction
					|| inst instanceof java.lang.classfile.instruction.NopInstruction) {
				// 栈帧不变
			} else {
				STACK_ABORT_COUNT.incrementAndGet();
				log.warn("[ARCH_SCANNER_STACK_ABORT] 前向 CFG 操作数栈分析遇到未支持指令 index={} opcode={}", i, inst.opcode());
				return null;
			}

			if (fallthrough && i + 1 < size) {
				if (mergeStackInto(entryStacks, i + 1, stack) && !inQueue[i + 1]) {
					worklist.add(i + 1);
					inQueue[i + 1] = true;
				}
			}
			if (jumpTargets != null) {
				for (int tgt : jumpTargets) {
					if (tgt >= 0 && tgt < size) {
						if (mergeStackInto(entryStacks, tgt, stack) && !inQueue[tgt]) {
							worklist.add(tgt);
							inQueue[tgt] = true;
						}
					}
				}
			}
		}
		return entryStacks;
	}

	private static final int MAX_STACK_SLOT_PRODUCERS = 256;

	private static boolean mergeStackInto(List<StackSlot>[] entryStacks, int targetIdx, List<StackSlot> incoming) {
		List<StackSlot> existing = entryStacks[targetIdx];
		if (existing == null) {
			List<StackSlot> copy = new ArrayList<>(incoming.size());
			for (StackSlot slot : incoming) {
				copy.add(new StackSlot(slot.wide(), new HashSet<>(slot.producerIndices())));
			}
			entryStacks[targetIdx] = copy;
			return true;
		}
		if (existing.size() != incoming.size()) {
			STACK_ABORT_COUNT.incrementAndGet();
			log.warn("[ARCH_SCANNER_STACK_MISMATCH] 操作数栈深度合并失配 targetIdx={} existing={} incoming={}",
					targetIdx, existing.size(), incoming.size());
			return false;
		}
		boolean changed = false;
		for (int k = 0; k < existing.size(); k++) {
			Set<Integer> dst = existing.get(k).producerIndices();
			if (dst.size() >= MAX_STACK_SLOT_PRODUCERS) {
				continue;
			}
			for (int p : incoming.get(k).producerIndices()) {
				if (dst.add(p)) {
					changed = true;
					if (dst.size() >= MAX_STACK_SLOT_PRODUCERS) {
						log.warn("[ARCH_SCANNER_STACK_TRUNCATED] 操作数栈槽生产者集合达到上限 targetIdx={} slot={} cap={}",
								targetIdx, k, MAX_STACK_SLOT_PRODUCERS);
						break;
					}
				}
			}
		}
		return changed;
	}

	private static boolean popN(List<StackSlot> stack, int count) {
		if (stack.size() < count) {
			STACK_ABORT_COUNT.incrementAndGet();
			return false;
		}
		for (int k = 0; k < count; k++) {
			stack.remove(stack.size() - 1);
		}
		return true;
	}

	private static boolean applyStackInstruction(List<StackSlot> stack, Opcode op) {
		switch (op) {
			case POP -> {
				return popN(stack, 1);
			}
			case POP2 -> {
				if (stack.isEmpty()) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				return v1.wide() || popN(stack, 1);
			}
			case DUP -> {
				if (stack.isEmpty()) {
					return false;
				}
				stack.add(stack.get(stack.size() - 1));
				return true;
			}
			case DUP_X1 -> {
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				StackSlot v2 = stack.remove(stack.size() - 1);
				stack.add(v1);
				stack.add(v2);
				stack.add(v1);
				return true;
			}
			case DUP_X2 -> {
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				StackSlot v2 = stack.remove(stack.size() - 1);
				if (v2.wide()) {
					stack.add(v1);
					stack.add(v2);
					stack.add(v1);
					return true;
				}
				if (stack.isEmpty()) {
					return false;
				}
				StackSlot v3 = stack.remove(stack.size() - 1);
				stack.add(v1);
				stack.add(v3);
				stack.add(v2);
				stack.add(v1);
				return true;
			}
			case DUP2 -> {
				if (stack.isEmpty()) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				if (v1.wide()) {
					stack.add(v1);
					stack.add(v1);
					return true;
				}
				if (stack.isEmpty()) {
					return false;
				}
				StackSlot v2 = stack.remove(stack.size() - 1);
				stack.add(v2);
				stack.add(v1);
				stack.add(v2);
				stack.add(v1);
				return true;
			}
			case DUP2_X1 -> {
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				if (v1.wide()) {
					StackSlot v2 = stack.remove(stack.size() - 1);
					stack.add(v1);
					stack.add(v2);
					stack.add(v1);
					return true;
				}
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v2 = stack.remove(stack.size() - 1);
				StackSlot v3 = stack.remove(stack.size() - 1);
				stack.add(v2);
				stack.add(v1);
				stack.add(v3);
				stack.add(v2);
				stack.add(v1);
				return true;
			}
			case DUP2_X2 -> {
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				if (v1.wide()) {
					StackSlot v2 = stack.remove(stack.size() - 1);
					if (v2.wide()) {
						stack.add(v1);
						stack.add(v2);
						stack.add(v1);
						return true;
					}
					if (stack.isEmpty()) {
						return false;
					}
					StackSlot v3 = stack.remove(stack.size() - 1);
					stack.add(v1);
					stack.add(v3);
					stack.add(v2);
					stack.add(v1);
					return true;
				}
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v2 = stack.remove(stack.size() - 1);
				StackSlot v3 = stack.remove(stack.size() - 1);
				if (v3.wide()) {
					stack.add(v2);
					stack.add(v1);
					stack.add(v3);
					stack.add(v2);
					stack.add(v1);
					return true;
				}
				if (stack.isEmpty()) {
					return false;
				}
				StackSlot v4 = stack.remove(stack.size() - 1);
				stack.add(v2);
				stack.add(v1);
				stack.add(v4);
				stack.add(v3);
				stack.add(v2);
				stack.add(v1);
				return true;
			}
			case SWAP -> {
				if (stack.size() < 2) {
					return false;
				}
				StackSlot v1 = stack.remove(stack.size() - 1);
				StackSlot v2 = stack.remove(stack.size() - 1);
				stack.add(v1);
				stack.add(v2);
				return true;
			}
			default -> {
				return false;
			}
		}
	}

	private static boolean isWideDescriptor(String desc) {
		return "J".equals(desc) || "D".equals(desc);
	}

	private static boolean isWideReturnDescriptor(String methodDesc) {
		int close = methodDesc.indexOf(')');
		if (close < 0 || close + 1 >= methodDesc.length()) {
			return false;
		}
		char ret = methodDesc.charAt(close + 1);
		return ret == 'J' || ret == 'D';
	}

	private static int countConditionalBranchOperands(Opcode opcode) {
		return switch (opcode) {
			case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL -> 1;
			case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE, IF_ACMPEQ, IF_ACMPNE -> 2;
			default -> 0;
		};
	}

	private static int countMethodDescriptorParams(String desc) {
		int count = 0;
		int idx = desc.indexOf('(');
		int end = desc.indexOf(')');
		if (idx < 0 || end <= idx) {
			return 0;
		}
		int i = idx + 1;
		while (i < end) {
			char c = desc.charAt(i);
			if (c == '[') {
				i++;
				continue;
			}
			if (c == 'L') {
				int semi = desc.indexOf(';', i);
				if (semi < 0 || semi > end) {
					break;
				}
				count++;
				i = semi + 1;
			} else {
				count++;
				i++;
			}
		}
		return count;
	}

	private static int findSameBlockDominatingStore(
			List<Instruction> instructions,
			Set<Integer> branchTargets,
			int loadIndex,
			int slot,
			boolean refStore) {
		for (int k = loadIndex - 1; k >= 0; k--) {
			if (branchTargets.contains(k + 1)) {
				return -1;
			}
			Instruction inst = instructions.get(k);
			if (inst instanceof StoreInstruction st) {
				boolean sameKind = refStore ? isReferenceStore(st) : isIntStore(st);
				if (sameKind && st.slot() == slot) {
					return k;
				}
				// 若同一槽位被异类 Store 覆盖，或被紧邻前一位的宽类型（LSTORE/DSTORE）占用高半槽，则支配存储失效需退回全路径判定
				boolean dualSlotOverwrite = (st.typeKind() == java.lang.classfile.TypeKind.LONG
						|| st.typeKind() == java.lang.classfile.TypeKind.DOUBLE)
						&& st.slot() == slot - 1;
				if (st.slot() == slot || dualSlotOverwrite) {
					return -1;
				}
			}
			// 整型槽位若被 IINC 原地修改，此前 Store 的常量值已失效
			if (!refStore && inst instanceof java.lang.classfile.instruction.IncrementInstruction inc && inc.slot() == slot) {
				return -1;
			}
			if (inst instanceof BranchInstruction
					|| inst instanceof TableSwitchInstruction
					|| inst instanceof LookupSwitchInstruction
					|| inst instanceof ReturnInstruction
					|| inst instanceof java.lang.classfile.instruction.ThrowInstruction) {
				return -1;
			}
		}
		return -1;
	}

	private static boolean helperReturnsUnsafeContainer(
			ClassModel model,
			String internalName,
			String targetName,
			String targetDesc,
			Map<String, ClassModel> index,
			Set<String> visitedMethods) {
		Set<String> visitedOwners = new HashSet<>();
		ClassModel curModel = model;
		String curInternal = internalName;
		while (curModel != null && curInternal != null && !"java/lang/Object".equals(curInternal)
				&& visitedOwners.add(curInternal)) {
			for (MethodModel helper : curModel.methods()) {
				if (!targetName.equals(helper.methodName().stringValue())
						|| !targetDesc.equals(helper.methodType().stringValue())) {
					continue;
				}
				Optional<CodeModel> codeOpt = helper.code();
				if (codeOpt.isEmpty()) {
					return false;
				}
				boolean helperIsStatic = (helper.flags().flagsMask() & ClassFile.ACC_STATIC) != 0;
				CodeModel helperCode = codeOpt.get();
				List<Instruction> helperInsts = extractInstructions(helperCode);
				ControlFlowInfo helperCfg = collectControlFlowInfo(helperCode);
				for (int i = 0; i < helperInsts.size(); i++) {
					if (helperInsts.get(i).opcode() == Opcode.ARETURN
							&& isUnsafeContainerProducerAt(curModel, curInternal, helperInsts, helperCfg, i,
									helperIsStatic, index, new HashSet<>(), visitedMethods, new HashSet<>(), new HashSet<>())) {
						return true;
					}
				}
				return false;
			}
			curInternal = curModel.superclass().map(ClassEntry::asInternalName).orElse(null);
			curModel = curInternal != null ? index.get(curInternal) : null;
		}
		return false;
	}

	private static boolean helperReturnsUnsafeCollector(
			ClassModel model,
			String internalName,
			String targetName,
			String targetDesc,
			Map<String, ClassModel> index,
			Set<String> visitedMethods) {
		Set<String> visitedOwners = new HashSet<>();
		ClassModel curModel = model;
		String curInternal = internalName;
		while (curModel != null && curInternal != null && !"java/lang/Object".equals(curInternal)
				&& visitedOwners.add(curInternal)) {
			for (MethodModel helper : curModel.methods()) {
				if (!targetName.equals(helper.methodName().stringValue())
						|| !targetDesc.equals(helper.methodType().stringValue())) {
					continue;
				}
				Optional<CodeModel> codeOpt = helper.code();
				if (codeOpt.isEmpty()) {
					return false;
				}
				boolean helperIsStatic = (helper.flags().flagsMask() & ClassFile.ACC_STATIC) != 0;
				CodeModel helperCode = codeOpt.get();
				List<Instruction> helperInsts = extractInstructions(helperCode);
				ControlFlowInfo helperCfg = collectControlFlowInfo(helperCode);
				for (int i = 0; i < helperInsts.size(); i++) {
					if (helperInsts.get(i).opcode() == Opcode.ARETURN
							&& isUnsafeCollectorProducerAt(curModel, curInternal, helperInsts, helperCfg, i,
									helperIsStatic, index, visitedMethods, new HashSet<>(), new HashSet<>(), new HashSet<>(), true)) {
						return true;
					}
				}
				return false;
			}
			curInternal = curModel.superclass().map(ClassEntry::asInternalName).orElse(null);
			curModel = curInternal != null ? index.get(curInternal) : null;
		}
		return false;
	}

	private static boolean isHandlerType(String internalName, Map<String, ClassModel> index) {
		return isSubclassOf(internalName, BASE_HANDLER, index)
				|| isSubclassOf(internalName, BASE_VERTX_HANDLER, index);
	}

	private static boolean isStatelessFieldExempt(String fieldDesc, boolean isFinal) {
		if (!STATELESS_FIELD_TYPES.contains(fieldDesc)) {
			return false;
		}
		if ("Ljava/lang/ThreadLocal;".equals(fieldDesc) || "Ljava/lang/ScopedValue;".equals(fieldDesc)) {
			return isFinal;
		}
		return true;
	}

	private static boolean isSingletonManagerOrService(
			ClassModel model,
			String internalName,
			Map<String, List<ClassModel>> nestedByOuter) {
		if (hasAnyAnnotation(model.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
			return true;
		}
		String simpleName = simpleClassName(internalName);
		if (!simpleName.endsWith("Manager") && !simpleName.endsWith("Service")) {
			return false;
		}
		if (hasSelfTypedStaticFieldOrHolder(model, internalName, nestedByOuter)) {
			return true;
		}
		return hasZeroArgStaticSingletonGetter(model, internalName);
	}

	private static boolean hasSelfTypedStaticFieldOrHolder(
			ClassModel model,
			String internalName,
			Map<String, List<ClassModel>> nestedByOuter) {
		return hasSelfTypedStaticFieldOrHolder(model, internalName, nestedByOuter, false);
	}

	private static boolean hasSelfTypedStaticFieldOrHolder(
			ClassModel model,
			String internalName,
			Map<String, List<ClassModel>> nestedByOuter,
			boolean skipEnumConstants) {
		String selfDesc = "L" + internalName + ";";
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if (skipEnumConstants && (fFlags & ClassFile.ACC_ENUM) != 0) {
				continue;
			}
			if ((fFlags & ClassFile.ACC_STATIC) != 0
					&& selfDesc.equals(field.fieldType().stringValue())) {
				return true;
			}
		}
		List<ClassModel> nestedClasses = nestedByOuter.get(internalName);
		if (nestedClasses != null) {
			for (ClassModel nested : nestedClasses) {
				for (FieldModel field : nested.fields()) {
					if ((field.flags().flagsMask() & ClassFile.ACC_STATIC) != 0
							&& selfDesc.equals(field.fieldType().stringValue())) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/**
	 * 判定类是否声明了返回自身的无参静态单例获取器（如 getInstance/instance/shared/current/of）。
	 * 排除带参数的静态工厂方法（如 DTO 的 success/fail/of(arg)/valueOf(arg)）。
	 */
	private static boolean hasZeroArgStaticSingletonGetter(ClassModel model, String internalName) {
		String exactDesc = "()L" + internalName + ";";
		for (MethodModel method : model.methods()) {
			if ((method.flags().flagsMask() & ClassFile.ACC_STATIC) == 0) {
				continue;
			}
			if (!exactDesc.equals(method.methodType().stringValue())) {
				continue;
			}
			String name = method.methodName().stringValue();
			if ("getInstance".equals(name) || "instance".equals(name) || "inst".equals(name)
					|| "holder".equals(name) || "shared".equals(name)
					|| "current".equals(name) || "of".equals(name)
					|| "singleton".equals(name) || "defaultInstance".equals(name)
					|| "acquire".equals(name) || "create".equals(name)
					|| name.toLowerCase(Locale.ROOT).startsWith("get")) {
				return true;
			}
		}
		return false;
	}

	private static void checkCrossBoundary(
			ClassModel model,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Map<String, Set<String>> memberRefs,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (!ownerClass.startsWith("cn.game.games.net.game.")
				|| ownerClass.startsWith("cn.game.games.net.game.gm.acceptance.")) {
			return;
		}
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_CROSS_BOUNDARY)) {
			return;
		}
		String selfInternal = model.thisClass().asInternalName();
		for (Map.Entry<String, Set<String>> memberEntry : memberRefs.entrySet()) {
			String memberSig = memberEntry.getKey();
			if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_CROSS_BOUNDARY)) {
				continue;
			}
			for (String targetInternal : memberEntry.getValue()) {
				if (selfInternal.equals(targetInternal) || !targetInternal.startsWith("cn/game/games/net/cross/")) {
					continue;
				}
				if (!isAllowedCrossTarget(targetInternal, index, nestedByOuter)) {
					violations.add(new ArchViolation(
							GuardRuleId.ARCH_CROSS_BOUNDARY,
							ownerClass,
							memberSig,
							targetInternal.replace('/', '.'),
							"业务服禁止直接引用跨服有状态服务/本地单例管理器，请改用 *ServiceInterface 远程代理"));
				}
			}
		}
	}

	/**
	 * 按成员粒度（{@code <class>}、{@code fieldName:fieldDesc}、{@code methodName+methodDesc}）汇总类中
	 * 常量池、注解与注解属性值、方法参数注解、字段/方法描述符、泛型签名及字节码指令引用的全部对象内部类名。
	 * 若常量池中存在未能归属到具体成员的残余类型引用，统一归入 {@code <class>} 确保零漏检。
	 */
	private static Map<String, Set<String>> collectMemberReferencedInternalTypes(ClassModel model) {
		Map<String, Set<String>> byMember = new LinkedHashMap<>();
		Set<String> classTargets = new LinkedHashSet<>();
		model.superclass().ifPresent(sc -> classTargets.add(sc.asInternalName()));
		for (ClassEntry iface : model.interfaces()) {
			classTargets.add(iface.asInternalName());
		}
		collectAnnotationTypes(model.findAttribute(Attributes.runtimeVisibleAnnotations()), classTargets);
		collectInvisibleAnnotationTypes(model.findAttribute(Attributes.runtimeInvisibleAnnotations()), classTargets);
		collectTypeAnnotationTypes(model.findAttribute(Attributes.runtimeVisibleTypeAnnotations()), classTargets);
		collectInvisibleTypeAnnotationTypes(model.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()), classTargets);
		model.findAttribute(Attributes.record()).ifPresent(recordAttr -> {
			for (RecordComponentInfo comp : recordAttr.components()) {
				extractObjectTypesFromFieldSignature(comp.descriptor().stringValue(), classTargets);
				collectAnnotationTypes(comp.findAttribute(Attributes.runtimeVisibleAnnotations()), classTargets);
				collectInvisibleAnnotationTypes(comp.findAttribute(Attributes.runtimeInvisibleAnnotations()), classTargets);
				collectTypeAnnotationTypes(comp.findAttribute(Attributes.runtimeVisibleTypeAnnotations()), classTargets);
				collectInvisibleTypeAnnotationTypes(comp.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()), classTargets);
				comp.findAttribute(Attributes.signature())
						.ifPresent(sig -> extractObjectTypesFromFieldSignature(sig.signature().stringValue(), classTargets));
			}
		});
		model.findAttribute(Attributes.signature())
				.ifPresent(sig -> extractObjectTypesFromClassSignature(sig.signature().stringValue(), classTargets));

		Set<String> attributedAll = new HashSet<>(classTargets);
		for (FieldModel field : model.fields()) {
			String fieldSig = field.fieldName().stringValue() + ":" + field.fieldType().stringValue();
			Set<String> fieldTargets = new LinkedHashSet<>();
			extractObjectTypesFromFieldSignature(field.fieldType().stringValue(), fieldTargets);
			collectAnnotationTypes(field.findAttribute(Attributes.runtimeVisibleAnnotations()), fieldTargets);
			collectInvisibleAnnotationTypes(field.findAttribute(Attributes.runtimeInvisibleAnnotations()), fieldTargets);
			collectTypeAnnotationTypes(field.findAttribute(Attributes.runtimeVisibleTypeAnnotations()), fieldTargets);
			collectInvisibleTypeAnnotationTypes(field.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()), fieldTargets);
			field.findAttribute(Attributes.signature())
					.ifPresent(sig -> extractObjectTypesFromFieldSignature(sig.signature().stringValue(), fieldTargets));
			if (!fieldTargets.isEmpty()) {
				byMember.put(fieldSig, fieldTargets);
				attributedAll.addAll(fieldTargets);
			}
		}
		for (MethodModel method : model.methods()) {
			String methodSig = method.methodName().stringValue() + method.methodType().stringValue();
			Set<String> methodTargets = new LinkedHashSet<>();
			extractObjectTypesFromMethodSignature(method.methodType().stringValue(), methodTargets);
			collectAnnotationTypes(method.findAttribute(Attributes.runtimeVisibleAnnotations()), methodTargets);
			collectInvisibleAnnotationTypes(method.findAttribute(Attributes.runtimeInvisibleAnnotations()), methodTargets);
			collectTypeAnnotationTypes(method.findAttribute(Attributes.runtimeVisibleTypeAnnotations()), methodTargets);
			collectInvisibleTypeAnnotationTypes(method.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()), methodTargets);
			method.findAttribute(Attributes.runtimeVisibleParameterAnnotations()).ifPresent(attr -> {
				for (List<Annotation> paramAnns : attr.parameterAnnotations()) {
					for (Annotation ann : paramAnns) {
						collectSingleAnnotationTypes(ann, methodTargets);
					}
				}
			});
			method.findAttribute(Attributes.runtimeInvisibleParameterAnnotations()).ifPresent(attr -> {
				for (List<Annotation> paramAnns : attr.parameterAnnotations()) {
					for (Annotation ann : paramAnns) {
						collectSingleAnnotationTypes(ann, methodTargets);
					}
				}
			});
			method.findAttribute(Attributes.signature())
					.ifPresent(sig -> extractObjectTypesFromMethodSignature(sig.signature().stringValue(), methodTargets));
			method.code().ifPresent(code -> collectCodeReferencedInternalTypes(code, methodTargets));
			if (!methodTargets.isEmpty()) {
				byMember.put(methodSig, methodTargets);
				attributedAll.addAll(methodTargets);
			}
		}

		String selfInternal = model.thisClass().asInternalName();
		for (PoolEntry entry : model.constantPool()) {
			if (!(entry instanceof ClassEntry ce)) {
				continue;
			}
			String raw = ce.asInternalName();
			Set<String> cpTypes = new LinkedHashSet<>();
			if (raw.startsWith("[")) {
				extractObjectTypesFromFieldSignature(raw, cpTypes);
			} else {
				cpTypes.add(raw);
			}
			for (String t : cpTypes) {
				if (!selfInternal.equals(t) && !attributedAll.contains(t)) {
					classTargets.add(t);
					attributedAll.add(t);
				}
			}
		}
		if (!classTargets.isEmpty()) {
			Map<String, Set<String>> ordered = new LinkedHashMap<>();
			ordered.put("<class>", classTargets);
			ordered.putAll(byMember);
			return ordered;
		}
		return byMember;
	}

	private static void collectCodeReferencedInternalTypes(CodeModel codeModel, Set<String> targets) {
		for (var eh : codeModel.exceptionHandlers()) {
			eh.catchType().ifPresent(ce -> targets.add(ce.asInternalName()));
		}
		for (CodeElement elem : codeModel) {
			if (elem instanceof InvokeInstruction ii) {
				String owner = ii.owner().asInternalName();
				if (owner.startsWith("[")) {
					extractObjectTypesFromFieldSignature(owner, targets);
				} else {
					targets.add(owner);
				}
				extractObjectTypesFromMethodSignature(ii.type().stringValue(), targets);
			} else if (elem instanceof FieldInstruction fi) {
				String owner = fi.owner().asInternalName();
				if (owner.startsWith("[")) {
					extractObjectTypesFromFieldSignature(owner, targets);
				} else {
					targets.add(owner);
				}
				extractObjectTypesFromFieldSignature(fi.type().stringValue(), targets);
			} else if (elem instanceof java.lang.classfile.instruction.TypeCheckInstruction tci) {
				String raw = tci.type().asInternalName();
				if (raw.startsWith("[")) {
					extractObjectTypesFromFieldSignature(raw, targets);
				} else {
					targets.add(raw);
				}
			} else if (elem instanceof java.lang.classfile.instruction.NewObjectInstruction noi) {
				targets.add(noi.className().asInternalName());
			} else if (elem instanceof java.lang.classfile.instruction.NewReferenceArrayInstruction nrai) {
				String raw = nrai.componentType().asInternalName();
				if (raw.startsWith("[")) {
					extractObjectTypesFromFieldSignature(raw, targets);
				} else {
					targets.add(raw);
				}
			} else if (elem instanceof java.lang.classfile.instruction.NewMultiArrayInstruction nmai) {
				extractObjectTypesFromFieldSignature(nmai.arrayType().asInternalName(), targets);
			} else if (elem instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction ldc) {
				if (ldc.constantValue() instanceof java.lang.constant.ClassDesc cd) {
					extractObjectTypesFromFieldSignature(cd.descriptorString(), targets);
				} else if (ldc.constantValue() instanceof java.lang.constant.MethodTypeDesc mtd) {
					extractObjectTypesFromMethodSignature(mtd.descriptorString(), targets);
				} else if (ldc.constantValue() instanceof java.lang.constant.DirectMethodHandleDesc dmhd) {
					extractObjectTypesFromFieldSignature(dmhd.owner().descriptorString(), targets);
					String lookupDesc = dmhd.lookupDescriptor();
					if (lookupDesc.startsWith("(")) {
						extractObjectTypesFromMethodSignature(lookupDesc, targets);
					} else {
						extractObjectTypesFromFieldSignature(lookupDesc, targets);
					}
				}
			} else if (elem instanceof java.lang.classfile.instruction.InvokeDynamicInstruction idi) {
				extractObjectTypesFromMethodSignature(idi.type().stringValue(), targets);
				for (var arg : idi.bootstrapArgs()) {
					if (arg instanceof java.lang.constant.DirectMethodHandleDesc dmhd) {
						extractObjectTypesFromFieldSignature(dmhd.owner().descriptorString(), targets);
						String lookupDesc = dmhd.lookupDescriptor();
						if (lookupDesc.startsWith("(")) {
							extractObjectTypesFromMethodSignature(lookupDesc, targets);
						} else {
							extractObjectTypesFromFieldSignature(lookupDesc, targets);
						}
					} else if (arg instanceof java.lang.constant.ClassDesc cd) {
						extractObjectTypesFromFieldSignature(cd.descriptorString(), targets);
					} else if (arg instanceof java.lang.constant.MethodTypeDesc mtd) {
						extractObjectTypesFromMethodSignature(mtd.descriptorString(), targets);
					}
				}
			}
		}
	}

	private static void collectTypeAnnotationTypes(Optional<RuntimeVisibleTypeAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (TypeAnnotation typeAnn : attrOpt.get().annotations()) {
			collectSingleAnnotationTypes(typeAnn.annotation(), targets);
		}
	}

	private static void collectInvisibleTypeAnnotationTypes(Optional<RuntimeInvisibleTypeAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (TypeAnnotation typeAnn : attrOpt.get().annotations()) {
			collectSingleAnnotationTypes(typeAnn.annotation(), targets);
		}
	}

	private static void collectAnnotationTypes(Optional<RuntimeVisibleAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			collectSingleAnnotationTypes(ann, targets);
		}
	}

	private static void collectInvisibleAnnotationTypes(Optional<RuntimeInvisibleAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			collectSingleAnnotationTypes(ann, targets);
		}
	}

	private static void collectSingleAnnotationTypes(Annotation ann, Set<String> targets) {
		extractObjectTypesFromFieldSignature(ann.classSymbol().descriptorString(), targets);
		for (AnnotationElement elem : ann.elements()) {
			collectAnnotationValueTypes(elem.value(), targets);
		}
	}

	private static void collectAnnotationValueTypes(AnnotationValue value, Set<String> targets) {
		if (value instanceof AnnotationValue.OfClass ofClass) {
			extractObjectTypesFromFieldSignature(ofClass.className().stringValue(), targets);
		} else if (value instanceof AnnotationValue.OfEnum ofEnum) {
			extractObjectTypesFromFieldSignature(ofEnum.className().stringValue(), targets);
		} else if (value instanceof AnnotationValue.OfAnnotation ofAnn) {
			collectSingleAnnotationTypes(ofAnn.annotation(), targets);
		} else if (value instanceof AnnotationValue.OfArray ofArray) {
			for (AnnotationValue item : ofArray.values()) {
				collectAnnotationValueTypes(item, targets);
			}
		}
	}

	private static boolean isAllowedCrossTarget(
			String targetInternal,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter) {
		return isAllowedCrossTarget(targetInternal, index, nestedByOuter, new HashSet<>());
	}

	private static boolean isAllowedCrossTarget(
			String targetInternal,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> evalVisited) {
		if (!evalVisited.add(targetInternal)) {
			// 自引用或互相引用的类型在当前调用栈中视为暂不阻断，由外层静态字段/Holder 规则裁决防无限递归
			return true;
		}
		try {
			ClassModel target = index.get(targetInternal);
			if (target == null) {
				return false;
			}
			int flags = target.flags().flagsMask();
			if ((flags & ClassFile.ACC_INTERFACE) != 0) {
				if (hasAnyAnnotation(target.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
					return false;
				}
				if (hasSelfTypedStaticFieldOrHolder(target, targetInternal, nestedByOuter)) {
					return false;
				}
				if (hasZeroArgStaticSingletonGetter(target, targetInternal)) {
					return false;
				}
				return !hasDisallowedStaticStateInInterfaceHierarchy(targetInternal, index, nestedByOuter, evalVisited);
			}
			if ((flags & ClassFile.ACC_ENUM) != 0) {
				if (hasAnyAnnotation(target.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
					return false;
				}
				if (hasMutableEnumOrStaticState(target, index, nestedByOuter, evalVisited)) {
					return false;
				}
				if (hasSelfTypedStaticFieldOrHolder(target, targetInternal, nestedByOuter, true)) {
					return false;
				}
				if (hasZeroArgStaticSingletonGetter(target, targetInternal)) {
					return false;
				}
				// 检查枚举常量匿名子类（如 CrossEnum$1）上定义的可变字段
				List<ClassModel> nestedList = nestedByOuter.get(targetInternal);
				if (nestedList != null) {
					for (ClassModel nested : nestedList) {
						String nestedSuper = nested.superclass().map(ClassEntry::asInternalName).orElse(null);
						if (targetInternal.equals(nestedSuper)
								&& hasMutableEnumOrStaticState(nested, index, nestedByOuter, evalVisited)) {
							return false;
						}
					}
				}
				// 若当前枚举本身是枚举常量匿名子类（superclass != java/lang/Enum），递归校验外层枚举父类
				String enumSuper = target.superclass().map(ClassEntry::asInternalName).orElse(null);
				if (enumSuper != null && !"java/lang/Enum".equals(enumSuper)
						&& !isAllowedCrossTarget(enumSuper, index, nestedByOuter, evalVisited)) {
					return false;
				}
				for (ClassEntry iface : target.interfaces()) {
					if (hasDisallowedStaticStateInInterfaceHierarchy(iface.asInternalName(), index, nestedByOuter, evalVisited)) {
						return false;
					}
				}
				return true;
			}
			if (isHandlerType(targetInternal, index)) {
				return false;
			}
			// 沿父类继承链及所实现父接口向上排查 Spring 单例注解、可变静态状态与自引用 Holder（含 Record，防 @Service record 或接口/子类套壳绕过跨服边界）
			String cursor = targetInternal;
			Set<String> visited = new HashSet<>();
			while (cursor != null && !"java/lang/Object".equals(cursor) && !"java/lang/Record".equals(cursor) && visited.add(cursor)) {
				ClassModel current = index.get(cursor);
				if (current == null) {
					break;
				}
				if (hasAnyAnnotation(current.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
					return false;
				}
				if (hasSelfTypedStaticFieldOrHolder(current, cursor, nestedByOuter)) {
					return false;
				}
				if (hasMutableStaticState(current, index, nestedByOuter, evalVisited)) {
					return false;
				}
				if (hasZeroArgStaticSingletonGetter(current, cursor)) {
					return false;
				}
				for (ClassEntry iface : current.interfaces()) {
					if (hasDisallowedStaticStateInInterfaceHierarchy(iface.asInternalName(), index, nestedByOuter, evalVisited)) {
						return false;
					}
				}
				cursor = current.superclass().map(ClassEntry::asInternalName).orElse(null);
			}
			return true;
		} finally {
			evalVisited.remove(targetInternal);
		}
	}

	private static boolean hasDisallowedStaticStateInInterfaceHierarchy(
			String interfaceInternal,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> evalVisited) {
		java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
		Set<String> visited = new HashSet<>();
		queue.add(interfaceInternal);
		while (!queue.isEmpty()) {
			String cur = queue.poll();
			if (cur == null || !visited.add(cur)) {
				continue;
			}
			ClassModel model = index.get(cur);
			if (model == null) {
				continue;
			}
			if (hasMutableStaticState(model, index, nestedByOuter, evalVisited)
					|| hasSelfTypedStaticFieldOrHolder(model, cur, nestedByOuter)) {
				return true;
			}
			for (ClassEntry superIface : model.interfaces()) {
				queue.add(superIface.asInternalName());
			}
		}
		return false;
	}

	private static boolean isMutableContainerOrStateType(String desc) {
		return desc.startsWith("[")
				|| MUTABLE_UNSAFE_CONTAINER_TYPES.contains(desc)
				|| MUTABLE_ANY_CONTAINER_TYPES.contains(desc)
				|| EXTRA_MUTABLE_STATIC_TYPES.contains(desc);
	}

	private static boolean isDisallowedCrossFieldType(
			String ownerInternal,
			String desc,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> evalVisited) {
		if (desc == null || !desc.startsWith("L") || !desc.endsWith(";")) {
			return false;
		}
		String fieldInternal = desc.substring(1, desc.length() - 1);
		if (!fieldInternal.startsWith("cn/game/games/net/cross/") || fieldInternal.equals(ownerInternal)) {
			return false;
		}
		if (!index.containsKey(fieldInternal)) {
			return false;
		}
		return !isAllowedCrossTarget(fieldInternal, index, nestedByOuter, evalVisited);
	}

	private static boolean hasMutableEnumOrStaticState(
			ClassModel model,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> evalVisited) {
		String ownerInternal = model.thisClass().asInternalName();
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if ((fFlags & ClassFile.ACC_SYNTHETIC) != 0 || (fFlags & ClassFile.ACC_ENUM) != 0) {
				continue;
			}
			String desc = field.fieldType().stringValue();
			boolean isFinal = (fFlags & ClassFile.ACC_FINAL) != 0;
			if (isStatelessFieldExempt(desc, isFinal)) {
				continue;
			}
			if (!isFinal || isMutableContainerOrStateType(desc)
					|| isDisallowedCrossFieldType(ownerInternal, desc, index, nestedByOuter, evalVisited)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasMutableStaticState(
			ClassModel model,
			Map<String, ClassModel> index,
			Map<String, List<ClassModel>> nestedByOuter,
			Set<String> evalVisited) {
		String ownerInternal = model.thisClass().asInternalName();
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if ((fFlags & ClassFile.ACC_STATIC) == 0 || (fFlags & ClassFile.ACC_SYNTHETIC) != 0) {
				continue;
			}
			String desc = field.fieldType().stringValue();
			boolean isFinal = (fFlags & ClassFile.ACC_FINAL) != 0;
			if (isStatelessFieldExempt(desc, isFinal)) {
				continue;
			}
			if (!isFinal || isMutableContainerOrStateType(desc)
					|| isDisallowedCrossFieldType(ownerInternal, desc, index, nestedByOuter, evalVisited)) {
				return true;
			}
		}
		return false;
	}

	private static void checkPersistenceWiring(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, String> dbEntityToMapper,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_PERSISTENCE_WIRING)) {
			return;
		}
		int flags = model.flags().flagsMask();
		boolean isConcrete = (flags & ClassFile.ACC_ABSTRACT) == 0 && (flags & ClassFile.ACC_INTERFACE) == 0;
		if (!BASE_PLAYER_MODULE.equals(internalName) && isSubclassOf(internalName, BASE_PLAYER_MODULE, index)) {
			checkNonPrivateMutableModuleFields(model, ownerClass, effectiveExemptRules, violations);
			if (isConcrete) {
				boolean hasAccessibleNoArgCtor = false;
				for (MethodModel method : model.methods()) {
					if ("<init>".equals(method.methodName().stringValue())
							&& "()V".equals(method.methodType().stringValue())
							&& (method.flags().flagsMask() & ClassFile.ACC_PRIVATE) == 0) {
						hasAccessibleNoArgCtor = true;
						break;
					}
				}
				if (!hasAccessibleNoArgCtor && !isExempted(effectiveExemptRules, ownerClass, "<init>()V", GuardRuleId.ARCH_PERSISTENCE_WIRING)) {
					violations.add(new ArchViolation(
							GuardRuleId.ARCH_PERSISTENCE_WIRING,
							ownerClass,
							"<init>()V",
							"MISSING_NO_ARG_CTOR",
							"非抽象 BasePlayerModule 子类必须提供非 private 无参构造器以支持反序列化"));
				}
				checkStandaloneFieldIsolation(model, internalName, ownerClass, index, dbEntityToMapper, effectiveExemptRules, violations);
			}
		}
		if (isConcrete && !DB_ENTITY_INTERFACE.equals(internalName) && implementsInterface(internalName, DB_ENTITY_INTERFACE, index)) {
			MethodModel mapperMethod = findMethodInClassHierarchy(internalName, "getMapperClass", "()Ljava/lang/Class;", index);
			if ((mapperMethod == null || isConstantNullReturnMethod(mapperMethod))
					&& !isExempted(effectiveExemptRules, ownerClass, "getMapperClass()Ljava/lang/Class;", GuardRuleId.ARCH_PERSISTENCE_WIRING)) {
				violations.add(new ArchViolation(
						GuardRuleId.ARCH_PERSISTENCE_WIRING,
						ownerClass,
						"getMapperClass()Ljava/lang/Class;",
						mapperMethod == null ? "MISSING_GET_MAPPER_CLASS" : "NULL_GET_MAPPER_CLASS",
						"DbEntity 实现类必须在类继承链上显式覆写 getMapperClass() 并返回非空 Mapper Class"));
			}
		}
	}

	/**
	 * 静态门禁收口（P0 #3 C 方案）：禁止 BasePlayerModule 子类新增非 private 可变业务实例字段，防止绕过模块封装与串行域治理。
	 */
	private static void checkNonPrivateMutableModuleFields(
			ClassModel model,
			String ownerClass,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if ((model.flags().flagsMask() & ClassFile.ACC_INTERFACE) != 0) {
			return;
		}
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if ((fFlags & ClassFile.ACC_STATIC) != 0
					|| (fFlags & ClassFile.ACC_PRIVATE) != 0
					|| (fFlags & ClassFile.ACC_SYNTHETIC) != 0) {
				continue;
			}
			String fieldName = field.fieldName().stringValue();
			String fieldDesc = field.fieldType().stringValue();
			boolean isFinal = (fFlags & ClassFile.ACC_FINAL) != 0;
			if (isStatelessFieldExempt(fieldDesc, isFinal)) {
				continue;
			}
			// 非 private final 可变容器、数组或原子/可变状态仍可被外部类直接修改绕过封装与写守卫，仅放行非可变 final 字段
			if ((fFlags & ClassFile.ACC_FINAL) != 0 && !isMutableContainerOrStateType(fieldDesc)) {
				continue;
			}
			String memberSig = fieldName + ":" + fieldDesc;
			if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_PERSISTENCE_WIRING)) {
				continue;
			}
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_PERSISTENCE_WIRING,
					ownerClass,
					memberSig,
					"NON_PRIVATE_MODULE_FIELD:" + memberSig,
					"BasePlayerModule 子类禁止声明非 private 可变业务字段或容器字段，请改为 private 并通过方法暴露"));
		}
	}

	private static void checkStandaloneFieldIsolation(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, String> dbEntityToMapper,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		// 沿父类链（排除 BasePlayerModule 本体）查找覆写方法，兼容多层抽象业务模块基类
		MethodModel defaultMapperMethod = findMethodInClassHierarchyExcluding(
				internalName, "defaultDbMapperClass", "()[Ljava/lang/Class;", BASE_PLAYER_MODULE, index);
		MethodModel alwaysStandaloneMethod = findMethodInClassHierarchyExcluding(
				internalName, "alwaysStoreDataInStandaloneTable", "()Z", BASE_PLAYER_MODULE, index);
		boolean declaresStandalone = defaultMapperMethod != null
				|| (alwaysStandaloneMethod != null && !isConstantFalseReturnMethod(alwaysStandaloneMethod));
		if (!declaresStandalone) {
			return;
		}
		Set<String> targetMappers = defaultMapperMethod != null
				? collectDefaultDbMappersWithSuper(internalName, index, dbEntityToMapper)
				: Collections.emptySet();
		// Fail-Safe：当 defaultDbMapperClass() 通过静态常量数组、.clone() 或辅助方法间接返回导致无法提取真实 Mapper 类时，回退全量 DbEntity 匹配
		boolean matchAllEntities = defaultMapperMethod == null
				|| targetMappers.isEmpty()
				|| targetMappers.contains(WILDCARD_MAPPER);

		Set<String> visitedClasses = new HashSet<>();
		String cursor = internalName;
		while (cursor != null && !"java/lang/Object".equals(cursor) && !BASE_PLAYER_MODULE.equals(cursor)
				&& visitedClasses.add(cursor)) {
			ClassModel cursorModel = index.get(cursor);
			if (cursorModel == null) {
				break;
			}
			for (FieldModel field : cursorModel.fields()) {
				int fFlags = field.flags().flagsMask();
				if ((fFlags & ClassFile.ACC_STATIC) != 0) {
					continue;
				}
				boolean isolated = (fFlags & ClassFile.ACC_TRANSIENT) != 0
						|| isJsonIgnoreActive(field.findAttribute(Attributes.runtimeVisibleAnnotations()));
				if (isolated) {
					continue;
				}
				String memberSig = field.fieldName().stringValue() + ":" + field.fieldType().stringValue();
				String declaringOwner = cursor.replace('/', '.');
				if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_PERSISTENCE_WIRING)
						|| isExempted(effectiveExemptRules, declaringOwner, memberSig, GuardRuleId.ARCH_PERSISTENCE_WIRING)) {
					continue;
				}
				Set<String> referencedTypes = extractFieldReferencedTypes(field);
				for (String typeInternal : referencedTypes) {
					String entityMapper = dbEntityToMapper.get(typeInternal);
					if (entityMapper == null) {
						continue;
					}
					if (matchAllEntities || WILDCARD_MAPPER.equals(entityMapper) || targetMappers.contains(entityMapper)) {
						violations.add(new ArchViolation(
								GuardRuleId.ARCH_PERSISTENCE_WIRING,
								ownerClass,
								memberSig,
								typeInternal.replace('/', '.'),
								"独立分表 DbEntity 字段必须标记 transient 或 @JsonIgnore，防止混入主表 CBOR 序列化"));
						break;
					}
				}
			}
			cursor = cursorModel.superclass().map(ClassEntry::asInternalName).orElse(null);
		}
	}

	private static void checkProdTestIsolation(
			ClassModel model,
			String ownerClass,
			Map<String, Set<String>> memberRefs,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (ownerClass.startsWith("cn.game.games.net.game.gm.")) {
			return;
		}
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_PROD_TEST_ISOLATION)) {
			return;
		}
		String selfInternal = model.thisClass().asInternalName();
		for (Map.Entry<String, Set<String>> memberEntry : memberRefs.entrySet()) {
			String memberSig = memberEntry.getKey();
			if (isExempted(effectiveExemptRules, ownerClass, memberSig, GuardRuleId.ARCH_PROD_TEST_ISOLATION)) {
				continue;
			}
			for (String target : memberEntry.getValue()) {
				// 排除自身类常量池/描述符自引用（如 TestHelper -> TestHelper）
				if (selfInternal.equals(target)) {
					continue;
				}
				if (isForbiddenProdTestTarget(target)) {
					violations.add(new ArchViolation(
							GuardRuleId.ARCH_PROD_TEST_ISOLATION,
							ownerClass,
							memberSig,
							target.replace('/', '.'),
							"生产代码严禁引用 GmDispatcher、TestHelper、ProtocolSimulationService 或验收沙盒内部组件（含公开嵌套类）"));
				}
			}
		}
	}

	private static boolean isForbiddenProdTestTarget(String target) {
		if (FORBIDDEN_PROD_TEST_TARGETS.contains(target)) {
			return true;
		}
		for (String forbidden : FORBIDDEN_PROD_TEST_TARGETS) {
			if (target.startsWith(forbidden + "$")) {
				return true;
			}
		}
		return false;
	}

	private static Map<String, String> buildDbEntityMapperMap(Map<String, ClassModel> index) {
		Map<String, String> result = new HashMap<>();
		result.put(DB_ENTITY_INTERFACE, WILDCARD_MAPPER);
		for (ClassModel model : index.values()) {
			String internalName = model.thisClass().asInternalName();
			if (!implementsInterface(internalName, DB_ENTITY_INTERFACE, index)) {
				continue;
			}
			int flags = model.flags().flagsMask();
			if ((flags & ClassFile.ACC_INTERFACE) != 0) {
				result.put(internalName, WILDCARD_MAPPER);
				continue;
			}
			MethodModel method = findMethodInClassHierarchy(internalName, "getMapperClass", "()Ljava/lang/Class;", index);
			if (method == null || isConstantNullReturnMethod(method)) {
				if ((flags & ClassFile.ACC_ABSTRACT) != 0) {
					result.put(internalName, WILDCARD_MAPPER);
				}
				continue;
			}
			// 仅当 getMapperClass() 流入 ARETURN 的 *Mapper 字面量唯一时才精确绑定；
			// 若为 0 或 ≥2 个不同目标返回 null，写入 WILDCARD_MAPPER 触发独立表隔离 Fail-Safe，禁止错绑首个引用 Mapper
			String ldcMapper = extractReturnedMapperClass(method);
			result.put(internalName, ldcMapper != null ? ldcMapper : WILDCARD_MAPPER);
		}
		return result;
	}

	/** 当 DbEntity#getMapperClass() 返回多个或动态目标无法唯一绑定时使用的 Fail-Safe 哨兵 */
	private static final String WILDCARD_MAPPER = "<WILDCARD_MAPPER>";

	/**
	 * 提取 {@code defaultDbMapperClass()} 引用的全部 Mapper 类，若子类通过 {@code INVOKESPECIAL} 调用父类实现则递归合并。
	 */
	private static Set<String> collectDefaultDbMappersWithSuper(
			String startInternal,
			Map<String, ClassModel> index,
			Map<String, String> dbEntityToMapper) {
		Set<String> knownMappers = new HashSet<>(dbEntityToMapper.values());
		knownMappers.remove(WILDCARD_MAPPER);
		Set<String> merged = new LinkedHashSet<>();
		String cursor = startInternal;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && !BASE_PLAYER_MODULE.equals(cursor)
				&& visited.add(cursor)) {
			ClassModel model = index.get(cursor);
			if (model == null) {
				break;
			}
			MethodModel found = null;
			for (MethodModel m : model.methods()) {
				if ("defaultDbMapperClass".equals(m.methodName().stringValue())
						&& "()[Ljava/lang/Class;".equals(m.methodType().stringValue())) {
					found = m;
					break;
				}
			}
			if (found == null) {
				cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
				continue;
			}
			// 仅保留已知 Mapper 或 *Mapper 类型，防止 .clone()（[Ljava/lang/Class;）或辅助方法 Owner 污染导致 Fail-Safe 回退失效
			if (containsUnresolvedDynamicMapperArraySource(found, cursor)) {
				return Set.of(WILDCARD_MAPPER);
			}
			for (String ref : extractReferencedClasses(found)) {
				if (knownMappers.contains(ref) || ref.endsWith("Mapper")) {
					merged.add(ref);
				}
			}
			String superTarget = findSuperDefaultDbMapperCall(found, cursor);
			if (superTarget == null) {
				break;
			}
			cursor = superTarget;
		}
		return merged;
	}

	/**
	 * 检测 {@code defaultDbMapperClass()} 是否通过静态/实例 {@code Class<?>[]} 字段或非 {@code super.defaultDbMapperClass()}
	 * 辅助方法动态装配返回数组；若是，说明即使同时出现部分字面量 {@code XxxMapper.class} 也无法静态枚举全集，须触发 {@link #WILDCARD_MAPPER} Fail-Safe。
	 */
	private static boolean containsUnresolvedDynamicMapperArraySource(MethodModel method, String ownerInternal) {
		CodeModel code = method.code().orElse(null);
		if (code == null) {
			return false;
		}
		for (CodeElement el : code) {
			if (el instanceof FieldInstruction fi) {
				if ((fi.opcode() == Opcode.GETSTATIC || fi.opcode() == Opcode.GETFIELD)
						&& "[Ljava/lang/Class;".equals(fi.type().stringValue())) {
					return true;
				}
			} else if (el instanceof InvokeInstruction ii) {
				String desc = ii.type().stringValue();
				if (desc.endsWith(")[Ljava/lang/Class;")) {
					boolean isSuperDefault = ii.opcode() == Opcode.INVOKESPECIAL
							&& "defaultDbMapperClass".equals(ii.name().stringValue())
							&& "()[Ljava/lang/Class;".equals(desc)
							&& !ownerInternal.equals(ii.owner().asInternalName());
					if (!isSuperDefault) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static String findSuperDefaultDbMapperCall(MethodModel method, String currentInternal) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return null;
		}
		for (CodeElement elem : codeOpt.get()) {
			if (elem instanceof InvokeInstruction ii
					&& ii.opcode() == Opcode.INVOKESPECIAL
					&& "defaultDbMapperClass".equals(ii.name().stringValue())
					&& "()[Ljava/lang/Class;".equals(ii.type().stringValue())) {
				String owner = ii.owner().asInternalName();
				if (!currentInternal.equals(owner) && !BASE_PLAYER_MODULE.equals(owner)) {
					return owner;
				}
			}
		}
		return null;
	}

	private static String extractReturnedMapperClass(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return null;
		}
		CodeModel codeModel = codeOpt.get();
		List<Instruction> instructions = extractInstructions(codeModel);
		ControlFlowInfo cfg = collectControlFlowInfo(codeModel);
		Set<String> returnedMappers = new LinkedHashSet<>();
		for (int i = 0; i < instructions.size(); i++) {
			if (instructions.get(i).opcode() == Opcode.ARETURN) {
				collectMapperLiteralsProducing(instructions, cfg, i, returnedMappers, new HashSet<>(), new HashSet<>());
			}
		}
		// 仅当流入 ARETURN 的 *Mapper 字面量唯一时才精确绑定，多个不同目标返回 null 触发 Fail-Safe
		return returnedMappers.size() == 1 ? returnedMappers.iterator().next() : null;
	}

	private static void collectMapperLiteralsProducing(
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			Set<String> out,
			Set<Integer> visitedSlots,
			Set<Integer> visitedConsumers) {
		if (!visitedConsumers.add(consumerIndex)) {
			return;
		}
		try {
			List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
			if (gotoSources != null) {
				for (int gotoIdx : gotoSources) {
					collectMapperLiteralsProducing(instructions, cfg, gotoIdx, out, visitedSlots, visitedConsumers);
				}
			}
			for (int j = consumerIndex - 1; j >= 0; j--) {
				List<Integer> midGotoSources = cfg.incomingGotoSources().get(j + 1);
				if (midGotoSources != null && (j + 1) != consumerIndex) {
					for (int gotoIdx : midGotoSources) {
						collectMapperLiteralsProducing(instructions, cfg, gotoIdx, out, visitedSlots, visitedConsumers);
					}
				}
				Instruction prev = instructions.get(j);
				if (prev instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
						&& tci.opcode() == Opcode.CHECKCAST) {
					continue;
				}
				if (prev instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction ldc
						&& ldc.constantValue() instanceof java.lang.constant.ClassDesc cd) {
					String desc = cd.descriptorString();
					if (desc.startsWith("L") && desc.endsWith(";")) {
						String internal = desc.substring(1, desc.length() - 1);
						if (internal.endsWith("Mapper")) {
							out.add(internal);
						}
					}
					return;
				}
				if (prev instanceof LoadInstruction ld && isReferenceLoad(ld)) {
					int slot = ld.slot();
					if (slot == 0 || !visitedSlots.add(slot)) {
						return;
					}
					try {
						int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), j, slot, true);
						if (dominatingStore >= 0) {
							collectMapperLiteralsProducing(instructions, cfg, dominatingStore, out, visitedSlots, visitedConsumers);
							return;
						}
						for (int k = 0; k < instructions.size(); k++) {
							if (k >= j && !hasBackEdgeReaching(cfg.backEdges(), k, j)) {
								continue;
							}
							if (instructions.get(k) instanceof StoreInstruction st
									&& isReferenceStore(st) && st.slot() == slot) {
								collectMapperLiteralsProducing(instructions, cfg, k, out, visitedSlots, visitedConsumers);
							}
						}
					} finally {
						visitedSlots.remove(slot);
					}
					return;
				}
				return;
			}
		} finally {
			visitedConsumers.remove(consumerIndex);
		}
	}

	private static MethodModel findMethodInClassHierarchy(
			String startInternal,
			String methodName,
			String methodDesc,
			Map<String, ClassModel> index) {
		return findMethodInClassHierarchyExcluding(startInternal, methodName, methodDesc, "java/lang/Object", index);
	}

	private static MethodModel findMethodInClassHierarchyExcluding(
			String startInternal,
			String methodName,
			String methodDesc,
			String stopAtInternal,
			Map<String, ClassModel> index) {
		String cursor = startInternal;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && !stopAtInternal.equals(cursor) && visited.add(cursor)) {
			ClassModel model = index.get(cursor);
			if (model == null) {
				return null;
			}
			for (MethodModel method : model.methods()) {
				if (methodName.equals(method.methodName().stringValue())
						&& methodDesc.equals(method.methodType().stringValue())) {
					return method;
				}
			}
			cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
		}
		return null;
	}

	private static int countParamLocalSlots(MethodModel method) {
		int slots = (method.flags().flagsMask() & ClassFile.ACC_STATIC) != 0 ? 0 : 1;
		for (java.lang.constant.ClassDesc param : method.methodTypeSymbol().parameterList()) {
			String desc = param.descriptorString();
			slots += ("J".equals(desc) || "D".equals(desc)) ? 2 : 1;
		}
		return slots;
	}

	private static boolean isConstantNullReturnMethod(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return false;
		}
		int paramSlots = countParamLocalSlots(method);
		CodeModel codeModel = codeOpt.get();
		List<Instruction> instructions = extractInstructions(codeModel);
		ControlFlowInfo cfg = collectControlFlowInfo(codeModel);
		for (int i = 0; i < instructions.size(); i++) {
			if (instructions.get(i).opcode() == Opcode.ARETURN) {
				if (!isGuaranteedNullProducer(instructions, cfg, i, paramSlots, new HashSet<>(), new HashSet<>())) {
					return false;
				}
			}
		}
		// 具体方法若无任何 ARETURN（例如仅抛异常），同样无法返回有效非空 Mapper Class
		return true;
	}

	private static boolean isGuaranteedNullProducer(
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			int paramSlots,
			Set<Integer> visitedSlots,
			Set<Integer> visitedConsumers) {
		if (!visitedConsumers.add(consumerIndex)) {
			return true;
		}
		try {
			// 全称（AND）校验：汇合标签处所有 GOTO 前驱分支都必须恒返 null
			List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
			if (gotoSources != null && !gotoSources.isEmpty()) {
				for (int gotoIdx : gotoSources) {
					if (!isGuaranteedNullProducer(instructions, cfg, gotoIdx, paramSlots, visitedSlots, visitedConsumers)) {
						return false;
					}
				}
				// 仅当前一条为无条件控制转移且该汇合标签不存在非-GOTO 入边（IF*/switch/异常处理器）时才可直接 return true
				if (consumerIndex > 0
						&& !cfg.nonGotoTargetIndices().contains(consumerIndex)
						&& isUnconditionalControlTransfer(instructions.get(consumerIndex - 1))) {
					return true;
				}
			}
			for (int j = consumerIndex - 1; j >= 0; j--) {
				List<Integer> midGotoSources = cfg.incomingGotoSources().get(j + 1);
				if (midGotoSources != null && !midGotoSources.isEmpty() && (j + 1) != consumerIndex) {
					for (int gotoIdx : midGotoSources) {
						if (!isGuaranteedNullProducer(instructions, cfg, gotoIdx, paramSlots, visitedSlots, visitedConsumers)) {
							return false;
						}
					}
					if (!cfg.nonGotoTargetIndices().contains(j + 1)
							&& isUnconditionalControlTransfer(instructions.get(j))) {
						return true;
					}
				}
				Instruction prev = instructions.get(j);
				if (prev instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
						&& tci.opcode() == Opcode.CHECKCAST) {
					continue;
				}
				if (prev.opcode() == Opcode.ACONST_NULL) {
					return true;
				}
				if (prev instanceof LoadInstruction ld && isReferenceLoad(ld)) {
					int slot = ld.slot();
					if (slot < paramSlots) {
						return false;
					}
					if (!visitedSlots.add(slot)) {
						return true;
					}
					try {
						int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), j, slot, true);
						if (dominatingStore >= 0) {
							return isGuaranteedNullProducer(instructions, cfg, dominatingStore, paramSlots, visitedSlots, visitedConsumers);
						}
						int storeCount = 0;
						for (int k = 0; k < instructions.size(); k++) {
							if (k >= j && !hasBackEdgeReaching(cfg.backEdges(), k, j)) {
								continue;
							}
							if (instructions.get(k) instanceof StoreInstruction st
									&& isReferenceStore(st) && st.slot() == slot) {
								storeCount++;
								// 必然性判定必须要求所有可达写入点均为 null（逻辑 AND），杜绝 if/else 汇合误报
								if (!isGuaranteedNullProducer(instructions, cfg, k, paramSlots, visitedSlots, visitedConsumers)) {
									return false;
								}
							}
						}
						return storeCount > 0;
					} finally {
						visitedSlots.remove(slot);
					}
				}
				return false;
			}
			return false;
		} finally {
			visitedConsumers.remove(consumerIndex);
		}
	}

	private static boolean isConstantFalseReturnMethod(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return false;
		}
		int paramSlots = countParamLocalSlots(method);
		CodeModel codeModel = codeOpt.get();
		List<Instruction> instructions = extractInstructions(codeModel);
		ControlFlowInfo cfg = collectControlFlowInfo(codeModel);
		int returnCount = 0;
		for (int i = 0; i < instructions.size(); i++) {
			if (instructions.get(i).opcode() == Opcode.IRETURN) {
				returnCount++;
				if (!isGuaranteedFalseProducer(instructions, cfg, i, paramSlots, new HashSet<>(), new HashSet<>())) {
					return false;
				}
			}
		}
		return returnCount > 0;
	}

	private static boolean isGuaranteedFalseProducer(
			List<Instruction> instructions,
			ControlFlowInfo cfg,
			int consumerIndex,
			int paramSlots,
			Set<Integer> visitedSlots,
			Set<Integer> visitedConsumers) {
		if (!visitedConsumers.add(consumerIndex)) {
			return true;
		}
		try {
			// 全称（AND）校验：汇合标签处所有 GOTO 前驱分支都必须恒返 false（ICONST_0）
			List<Integer> gotoSources = cfg.incomingGotoSources().get(consumerIndex);
			if (gotoSources != null && !gotoSources.isEmpty()) {
				for (int gotoIdx : gotoSources) {
					if (!isGuaranteedFalseProducer(instructions, cfg, gotoIdx, paramSlots, visitedSlots, visitedConsumers)) {
						return false;
					}
				}
				if (consumerIndex > 0
						&& !cfg.nonGotoTargetIndices().contains(consumerIndex)
						&& isUnconditionalControlTransfer(instructions.get(consumerIndex - 1))) {
					return true;
				}
			}
			for (int j = consumerIndex - 1; j >= 0; j--) {
				List<Integer> midGotoSources = cfg.incomingGotoSources().get(j + 1);
				if (midGotoSources != null && !midGotoSources.isEmpty() && (j + 1) != consumerIndex) {
					for (int gotoIdx : midGotoSources) {
						if (!isGuaranteedFalseProducer(instructions, cfg, gotoIdx, paramSlots, visitedSlots, visitedConsumers)) {
							return false;
						}
					}
					if (!cfg.nonGotoTargetIndices().contains(j + 1)
							&& isUnconditionalControlTransfer(instructions.get(j))) {
						return true;
					}
				}
				Instruction prev = instructions.get(j);
				if (prev.opcode() == Opcode.ICONST_0) {
					return true;
				}
				if (prev instanceof LoadInstruction ld && isIntLoad(ld)) {
					int slot = ld.slot();
					if (slot < paramSlots) {
						return false;
					}
					if (!visitedSlots.add(slot)) {
						return true;
					}
					try {
						int dominatingStore = findSameBlockDominatingStore(instructions, cfg.branchTargets(), j, slot, false);
						if (dominatingStore >= 0) {
							return isGuaranteedFalseProducer(instructions, cfg, dominatingStore, paramSlots, visitedSlots, visitedConsumers);
						}
						int storeCount = 0;
						for (int k = 0; k < instructions.size(); k++) {
							if (k >= j && !hasBackEdgeReaching(cfg.backEdges(), k, j)) {
								continue;
							}
							if (instructions.get(k) instanceof StoreInstruction st
									&& isIntStore(st) && st.slot() == slot) {
								storeCount++;
								if (!isGuaranteedFalseProducer(instructions, cfg, k, paramSlots, visitedSlots, visitedConsumers)) {
									return false;
								}
							}
						}
						return storeCount > 0;
					} finally {
						visitedSlots.remove(slot);
					}
				}
				return false;
			}
			return false;
		} finally {
			visitedConsumers.remove(consumerIndex);
		}
	}

	private static boolean isUnconditionalControlTransfer(Instruction inst) {
		Opcode op = inst.opcode();
		return op == Opcode.GOTO || op == Opcode.GOTO_W
				|| op == Opcode.ATHROW
				|| inst instanceof ReturnInstruction
				|| inst instanceof TableSwitchInstruction
				|| inst instanceof LookupSwitchInstruction;
	}

	private static List<Instruction> extractInstructions(CodeModel codeModel) {
		List<Instruction> instructions = new ArrayList<>();
		for (CodeElement elem : codeModel) {
			if (elem instanceof Instruction inst) {
				instructions.add(inst);
			}
		}
		return instructions;
	}

	private static Set<String> extractReferencedClasses(MethodModel method) {
		Set<String> classes = new LinkedHashSet<>();
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return classes;
		}
		for (CodeElement elem : codeOpt.get()) {
			if (elem instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction ldc
					&& ldc.constantValue() instanceof java.lang.constant.ClassDesc cd) {
				String desc = cd.descriptorString();
				if (desc.startsWith("L") && desc.endsWith(";")) {
					classes.add(desc.substring(1, desc.length() - 1));
				}
			} else if (elem instanceof java.lang.classfile.instruction.TypeCheckInstruction tci) {
				classes.add(tci.type().asInternalName());
			} else if (elem instanceof InvokeInstruction ii) {
				classes.add(ii.owner().asInternalName());
			}
		}
		return classes;
	}

	private static Set<String> extractFieldReferencedTypes(FieldModel field) {
		Set<String> types = new LinkedHashSet<>();
		extractObjectTypesFromFieldSignature(field.fieldType().stringValue(), types);
		Optional<SignatureAttribute> sigOpt = field.findAttribute(Attributes.signature());
		if (sigOpt.isPresent()) {
			extractObjectTypesFromFieldSignature(sigOpt.get().signature().stringValue(), types);
		}
		return types;
	}

	/**
	 * 基于 JDK 25 标准 {@link Signature} AST 提取字段描述符或泛型签名引用的全部对象内部类名，
	 * 准确处理含大写 {@code L} 的类型参数名（如 {@code <LIST:...>}）及泛型内部类（如 {@code LOuter<T>.Inner;}）。
	 */
	static void extractObjectTypesFromFieldSignature(String signatureText, Set<String> output) {
		if (signatureText == null || signatureText.isEmpty()) {
			return;
		}
		try {
			collectFromSignature(Signature.parseFrom(signatureText), output);
		} catch (IllegalArgumentException e) {
			log.warn("解析字段泛型签名失败 signature={}", signatureText, e);
		}
	}

	static void extractObjectTypesFromMethodSignature(String signatureText, Set<String> output) {
		if (signatureText == null || signatureText.isEmpty()) {
			return;
		}
		try {
			MethodSignature methodSig = MethodSignature.parseFrom(signatureText);
			collectFromTypeParams(methodSig.typeParameters(), output);
			for (Signature arg : methodSig.arguments()) {
				collectFromSignature(arg, output);
			}
			collectFromSignature(methodSig.result(), output);
			for (Signature.ThrowableSig thrown : methodSig.throwableSignatures()) {
				collectFromSignature(thrown, output);
			}
		} catch (IllegalArgumentException e) {
			log.warn("解析方法泛型签名失败 signature={}", signatureText, e);
		}
	}

	static void extractObjectTypesFromClassSignature(String signatureText, Set<String> output) {
		if (signatureText == null || signatureText.isEmpty()) {
			return;
		}
		try {
			ClassSignature classSig = ClassSignature.parseFrom(signatureText);
			collectFromTypeParams(classSig.typeParameters(), output);
			collectFromSignature(classSig.superclassSignature(), output);
			for (Signature.ClassTypeSig iface : classSig.superinterfaceSignatures()) {
				collectFromSignature(iface, output);
			}
		} catch (IllegalArgumentException e) {
			log.warn("解析类泛型签名失败 signature={}", signatureText, e);
		}
	}

	private static void collectFromTypeParams(List<Signature.TypeParam> typeParams, Set<String> output) {
		for (Signature.TypeParam tp : typeParams) {
			tp.classBound().ifPresent(bound -> collectFromSignature(bound, output));
			for (Signature.RefTypeSig ifaceBound : tp.interfaceBounds()) {
				collectFromSignature(ifaceBound, output);
			}
		}
	}

	private static void collectFromSignature(Signature sig, Set<String> output) {
		if (sig instanceof Signature.ClassTypeSig cts) {
			output.add(resolveClassTypeInternalName(cts));
			cts.outerType().ifPresent(outer -> collectFromSignature(outer, output));
			for (Signature.TypeArg arg : cts.typeArgs()) {
				if (arg instanceof Signature.TypeArg.Bounded bounded) {
					collectFromSignature(bounded.boundType(), output);
				}
			}
		} else if (sig instanceof Signature.ArrayTypeSig arraySig) {
			collectFromSignature(arraySig.componentSignature(), output);
		} else if (sig instanceof Signature.TypeVarSig) {
			// 类型变量边界已在类/方法级 collectFromTypeParams 中采集，显式分支确保所有 Signature 子类型均完整覆盖
		}
	}

	private static String resolveClassTypeInternalName(Signature.ClassTypeSig cts) {
		String name = cts.className().replace('.', '/');
		if (cts.outerType().isPresent()) {
			return resolveClassTypeInternalName(cts.outerType().get()) + "$" + name;
		}
		return name;
	}

	private static boolean isSubclassOf(String startInternal, String targetInternal, Map<String, ClassModel> index) {
		String cursor = startInternal;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			ClassModel model = index.get(cursor);
			if (model == null) {
				return false;
			}
			String superName = model.superclass().map(ClassEntry::asInternalName).orElse(null);
			if (targetInternal.equals(superName)) {
				return true;
			}
			cursor = superName;
		}
		return false;
	}

	private static boolean implementsInterface(String startInternal, String targetInterface, Map<String, ClassModel> index) {
		Set<String> visited = new HashSet<>();
		return implementsInterfaceRecursive(startInternal, targetInterface, index, visited);
	}

	private static boolean implementsInterfaceRecursive(
			String currentInternal,
			String targetInterface,
			Map<String, ClassModel> index,
			Set<String> visited) {
		if (currentInternal == null || !visited.add(currentInternal)) {
			return false;
		}
		ClassModel model = index.get(currentInternal);
		if (model == null) {
			return false;
		}
		for (ClassEntry iface : model.interfaces()) {
			String ifaceName = iface.asInternalName();
			if (targetInterface.equals(ifaceName)
					|| implementsInterfaceRecursive(ifaceName, targetInterface, index, visited)) {
				return true;
			}
		}
		String superName = model.superclass().map(ClassEntry::asInternalName).orElse(null);
		return superName != null && implementsInterfaceRecursive(superName, targetInterface, index, visited);
	}

	private static boolean isThrowableType(String internalName, Map<String, ClassModel> index) {
		String cursor = internalName;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			if ("java/lang/Throwable".equals(cursor)
					|| "java/lang/Exception".equals(cursor)
					|| "java/lang/Error".equals(cursor)
					|| "java/lang/RuntimeException".equals(cursor)) {
				return true;
			}
			ClassModel model = index.get(cursor);
			if (model == null) {
				// 工程内自定义异常沿 index 走到 JDK/三方边界父类时继续走字节码资源溯源，防止 LogicException 等绕过
				return isThrowableByBytecodeResource(cursor);
			}
			cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
		}
		return false;
	}

	private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> THROWABLE_RESOURCE_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static boolean isThrowableByBytecodeResource(String internalName) {
		Boolean cached = THROWABLE_RESOURCE_CACHE.get(internalName);
		if (cached != null) {
			return cached;
		}
		ClassLoader loader = ArchitectureBytecodeScanner.class.getClassLoader();
		String cursor = internalName;
		Set<String> visited = new HashSet<>();
		boolean result = false;
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			if ("java/lang/Throwable".equals(cursor)
					|| "java/lang/Exception".equals(cursor)
					|| "java/lang/Error".equals(cursor)
					|| "java/lang/RuntimeException".equals(cursor)) {
				result = true;
				break;
			}
			Boolean cursorCached = THROWABLE_RESOURCE_CACHE.get(cursor);
			if (cursorCached != null) {
				result = cursorCached;
				break;
			}
			String resource = cursor + ".class";
			try (java.io.InputStream is = loader != null ? loader.getResourceAsStream(resource) : null) {
				if (is == null) {
					result = cursor.endsWith("Exception") || cursor.endsWith("Error");
					break;
				}
				ClassModel model = CLASS_FILE.parse(is.readAllBytes());
				cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
			} catch (IOException | RuntimeException e) {
				log.warn("无法通过字节码资源解析异常类型判定 printStackTrace，按命名后缀兜底 class={}", cursor, e);
				result = cursor.endsWith("Exception") || cursor.endsWith("Error");
				break;
			}
		}
		THROWABLE_RESOURCE_CACHE.putIfAbsent(internalName, result);
		return result;
	}

	private static boolean isForbiddenThreadApi(String targetOwner, String methodName) {
		if ("java/lang/Thread".equals(targetOwner)) {
			return "<init>".equals(methodName)
					|| "ofVirtual".equals(methodName)
					|| "ofPlatform".equals(methodName)
					|| "startVirtualThread".equals(methodName);
		}
		if ("java/util/Timer".equals(targetOwner)) {
			return "<init>".equals(methodName);
		}
		if ("java/util/concurrent/Executors".equals(targetOwner)) {
			return methodName.startsWith("new");
		}
		if ("java/util/concurrent/ThreadPoolExecutor".equals(targetOwner)
				|| "java/util/concurrent/ScheduledThreadPoolExecutor".equals(targetOwner)) {
			return "<init>".equals(methodName);
		}
		if ("java/util/concurrent/ForkJoinPool".equals(targetOwner)) {
			return "<init>".equals(methodName) || "commonPool".equals(methodName);
		}
		if ("java/util/concurrent/ForkJoinTask".equals(targetOwner)
				|| "java/util/concurrent/RecursiveAction".equals(targetOwner)
				|| "java/util/concurrent/RecursiveTask".equals(targetOwner)
				|| "java/util/concurrent/CountedCompleter".equals(targetOwner)) {
			return "fork".equals(methodName) || "invokeAll".equals(methodName);
		}
		if (targetOwner.startsWith("java/util/concurrent/StructuredTaskScope")) {
			return "<init>".equals(methodName) || "open".equals(methodName);
		}
		return false;
	}

	private static boolean isForbiddenCompletableFutureMethod(String methodName) {
		if (COMPLETABLE_FUTURE_ASYNC_METHODS.contains(methodName)) {
			return true;
		}
		for (String prefix : COMPLETABLE_FUTURE_CALLBACK_PREFIXES) {
			if (methodName.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isJsonIgnoreActive(Optional<RuntimeVisibleAnnotationsAttribute> attrOpt) {
		if (attrOpt.isEmpty()) {
			return false;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			if (!JSON_IGNORE_ANNOTATIONS.contains(ann.classSymbol().descriptorString())) {
				continue;
			}
			boolean active = true;
			for (AnnotationElement elem : ann.elements()) {
				if ("value".equals(elem.name().stringValue())
						&& elem.value() instanceof AnnotationValue.OfBoolean boolVal) {
					active = boolVal.booleanValue();
				}
			}
			if (active) {
				return true;
			}
		}
		return false;
	}

	static boolean isWeakExemptReason(String reason) {
		if (reason == null) {
			return true;
		}
		String trimmed = reason.trim();
		if (trimmed.length() < 10) {
			return true;
		}
		String lower = trimmed.toLowerCase(Locale.ROOT);
		if (PLACEHOLDER_EXEMPT_REASONS.contains(lower)) {
			return true;
		}
		boolean hasLetter = false;
		boolean allSameChar = true;
		int firstCp = trimmed.codePointAt(0);
		for (int i = 0; i < trimmed.length(); ) {
			int cp = trimmed.codePointAt(i);
			if (cp != firstCp) {
				allSameChar = false;
			}
			if (Character.isLetter(cp)) {
				hasLetter = true;
			}
			i += Character.charCount(cp);
		}
		if (allSameChar || !hasLetter) {
			return true;
		}
		String[] tokens = lower.split("\\s+");
		boolean allPlaceholder = tokens.length > 0;
		for (String tok : tokens) {
			if (!PLACEHOLDER_EXEMPT_REASONS.contains(tok)) {
				allPlaceholder = false;
				break;
			}
		}
		return allPlaceholder;
	}

	private static boolean hasAnyAnnotation(
			Optional<RuntimeVisibleAnnotationsAttribute> attrOpt,
			Set<String> targetDescriptors) {
		if (attrOpt.isEmpty()) {
			return false;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			if (targetDescriptors.contains(ann.classSymbol().descriptorString())) {
				return true;
			}
		}
		return false;
	}

	private static String simpleClassName(String internalName) {
		int slash = internalName.lastIndexOf('/');
		String name = slash >= 0 ? internalName.substring(slash + 1) : internalName;
		int dollar = name.lastIndexOf('$');
		return dollar >= 0 ? name.substring(dollar + 1) : name;
	}

	/**
	 * 仅供人工初始化或核对基线使用的导出入口；扫描测试运行期间绝不调用此方法写回基线。
	 * 若目标文件已存在，保留既有条目的人工 {@code reason}、默认拒绝扩容（需显式传入 {@code --allow-expand}）
	 * 与异常大幅缩容（需显式传入 {@code --allow-shrink}）、
	 * 始终输出 {@code approvedExempts} 数组，并通过临时文件原子替换写入。
	 *
	 * @param args 传参格式：{@code --export=<输出JSON路径> [--allow-expand] [--allow-shrink]}
	 * @throws Exception 导出失败时抛出异常
	 */
	public static void main(String[] args) throws Exception {
		Path exportPath = null;
		boolean allowExpand = false;
		boolean allowShrink = false;
		if (args != null) {
			for (String arg : args) {
				if (arg != null && arg.startsWith("--export=")) {
					exportPath = Path.of(arg.substring("--export=".length()));
				} else if ("--allow-expand".equals(arg)) {
					allowExpand = true;
				} else if ("--allow-shrink".equals(arg)) {
					allowShrink = true;
				} else {
					throw new IllegalArgumentException("未知导出参数: " + arg + "（仅支持 --export=<路径> / --allow-expand / --allow-shrink）");
				}
			}
		}
		if (exportPath == null) {
			throw new IllegalArgumentException("请显式指定 --export=<基线输出路径>");
		}
		Path repoRoot = Path.of(".").toAbsolutePath().normalize();
		while (repoRoot != null && !Files.isDirectory(repoRoot.resolve("game"))) {
			repoRoot = repoRoot.getParent();
		}
		if (repoRoot == null) {
			throw new IllegalStateException("未能向上定位包含 game/ 子目录的仓库根目录");
		}
		Map<String, Set<String>> existingApprovedRules = Collections.emptyMap();
		List<FrozenBaselineStore.ApprovedExemptEntry> existingApprovedEntries = List.of();
		Map<String, FrozenBaselineStore.BaselineEntry> existingEntriesByKey = Collections.emptyMap();
		int existingTotalViolations = 0;
		if (Files.isRegularFile(exportPath)) {
			FrozenBaselineStore existingBaseline = FrozenBaselineStore.load(exportPath);
			existingApprovedRules = existingBaseline.getApprovedExemptRulesByKey();
			existingApprovedEntries = existingBaseline.getApprovedExemptEntries();
			Map<String, FrozenBaselineStore.BaselineEntry> byKey = new HashMap<>();
			for (FrozenBaselineStore.BaselineEntry e : existingBaseline.getEntries()) {
				byKey.put(e.fingerprintKey(), e);
				existingTotalViolations += e.maxAllowedCount();
			}
			existingEntriesByKey = byKey;
		}
		List<ArchViolation> violations = scanDefaultModules(repoRoot, existingApprovedRules);
		for (ArchViolation v : violations) {
			if (v.targetSymbol() != null && v.targetSymbol().startsWith("INVALID_EXEMPT:")) {
				throw new IllegalStateException("静态架构冻结基线严禁冻结非法豁免注解 INVALID_EXEMPT: "
						+ v.ownerClass() + " " + v.memberSignature() + " -> " + v.targetSymbol());
			}
		}
		Map<String, Integer> counts = new TreeMap<>();
		Map<String, ArchViolation> sampleByKey = new LinkedHashMap<>();
		for (ArchViolation v : violations) {
			String key = v.fingerprintKey();
			counts.merge(key, 1, Integer::sum);
			sampleByKey.putIfAbsent(key, v);
		}
		if (!existingEntriesByKey.isEmpty() && !allowExpand) {
			List<String> expanded = new ArrayList<>();
			for (Map.Entry<String, Integer> entry : counts.entrySet()) {
				FrozenBaselineStore.BaselineEntry prev = existingEntriesByKey.get(entry.getKey());
				int allowed = prev != null ? prev.maxAllowedCount() : 0;
				if (entry.getValue() > allowed) {
					expanded.add(entry.getKey() + " (actual=" + entry.getValue() + ", allowed=" + allowed + ")");
				}
			}
			if (!expanded.isEmpty()) {
				throw new IllegalStateException("静态架构冻结基线拒绝自动扩容（如确系新规则存量冻结请显式传 --allow-expand）: "
						+ String.join("; ", expanded));
			}
		}
		if (!existingEntriesByKey.isEmpty() && !allowShrink) {
			if (counts.isEmpty() || (existingTotalViolations >= 10 && violations.size() * 2 < existingTotalViolations)) {
				throw new IllegalStateException("静态架构冻结基线拒绝异常大幅缩容（prevTotal=" + existingTotalViolations
						+ ", newTotal=" + violations.size() + "；如确系大规模清理请显式传 --allow-shrink）");
			}
		}
		List<Map<String, Object>> entries = new ArrayList<>(counts.size());
		for (Map.Entry<String, Integer> entry : counts.entrySet()) {
			String key = entry.getKey();
			ArchViolation sample = sampleByKey.get(key);
			FrozenBaselineStore.BaselineEntry prev = existingEntriesByKey.get(key);
			String reason = (prev != null && prev.reason() != null && !prev.reason().isBlank())
					? prev.reason()
					: "历史存量冻结，禁止扩容";
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("ruleId", sample.ruleId().name());
			item.put("ownerClass", sample.ownerClass());
			item.put("memberSignature", sample.memberSignature());
			item.put("targetSymbol", sample.targetSymbol());
			item.put("maxAllowedCount", entry.getValue());
			item.put("reason", reason);
			entries.add(item);
		}
		List<Map<String, Object>> exemptItems = new ArrayList<>(existingApprovedEntries.size());
		for (FrozenBaselineStore.ApprovedExemptEntry ex : existingApprovedEntries) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("ownerClass", ex.ownerClass());
			item.put("memberSignature", ex.memberSignature());
			item.put("rules", ex.rules());
			item.put("reason", ex.reason());
			exemptItems.add(item);
		}
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("schemaVersion", "1.0");
		root.put("entries", entries);
		root.put("approvedExempts", exemptItems);

		Path parent = exportPath.toAbsolutePath().normalize().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
		Path tempFile = Files.createTempFile(parent != null ? parent : Path.of("."), "arch-guard-baseline-", ".tmp");
		try {
			mapper.writeValue(tempFile.toFile(), root);
			try {
				Files.move(tempFile, exportPath,
						java.nio.file.StandardCopyOption.REPLACE_EXISTING,
						java.nio.file.StandardCopyOption.ATOMIC_MOVE);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				log.warn("文件系统不支持原子移动基线文件，回退普通替换 path={}", exportPath, e);
				Files.move(tempFile, exportPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			try {
				Files.deleteIfExists(tempFile);
			} catch (IOException e) {
				log.warn("清理基线导出临时文件失败 temp={}", tempFile, e);
			}
		}
		log.info("导出静态架构冻结基线完成 entries={} totalViolations={} path={}",
				entries.size(), violations.size(), exportPath);
	}
}
