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
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.DirectMethodHandleDesc;
import java.nio.file.Files;
import java.nio.file.Path;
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
			"Ljava/util/ArrayList;",
			"Ljava/util/LinkedList;",
			"Ljava/util/HashSet;",
			"Ljava/util/LinkedHashSet;",
			"Ljava/util/TreeSet;",
			"Ljava/util/ArrayDeque;",
			"Ljava/util/PriorityQueue;");

	/** 常见容器接口描述符集合（需结合构造/静态初始化块判断实际赋予的实现类是否线程不安全） */
	private static final Set<String> INTERFACE_CONTAINER_TYPES = Set.of(
			"Ljava/util/Map;",
			"Ljava/util/List;",
			"Ljava/util/Set;",
			"Ljava/util/Collection;",
			"Ljava/util/Queue;",
			"Ljava/util/Deque;");

	/** 返回已知非线程安全可变容器的常见静态工厂方法 */
	private static final Set<String> UNSAFE_CONTAINER_STATIC_FACTORIES = Set.of(
			"com/google/common/collect/Maps.newHashMap",
			"com/google/common/collect/Maps.newLinkedHashMap",
			"com/google/common/collect/Maps.newTreeMap",
			"com/google/common/collect/Maps.newIdentityHashMap",
			"com/google/common/collect/Lists.newArrayList",
			"com/google/common/collect/Lists.newLinkedList",
			"com/google/common/collect/Sets.newHashSet",
			"com/google/common/collect/Sets.newLinkedHashSet",
			"com/google/common/collect/Sets.newTreeSet");

	/** 需要额外检查默认/时区/Locale 构造器是否隐式读取系统时钟的 GregorianCalendar 构造器签名 */
	private static final Set<String> NON_DETERMINISTIC_GREGORIAN_CTORS = Set.of(
			"()V",
			"(Ljava/util/TimeZone;)V",
			"(Ljava/util/Locale;)V",
			"(Ljava/util/TimeZone;Ljava/util/Locale;)V");

	private static final Set<String> MUTABLE_ANY_CONTAINER_TYPES = Set.of(
			"Ljava/util/Map;",
			"Ljava/util/Set;",
			"Ljava/util/List;",
			"Ljava/util/Collection;",
			"Ljava/util/Queue;",
			"Ljava/util/Deque;",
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
			"Ljava/util/concurrent/CopyOnWriteArrayList;",
			"Ljava/util/concurrent/CopyOnWriteArraySet;",
			"Ljava/util/concurrent/ConcurrentLinkedQueue;",
			"Ljava/util/concurrent/ConcurrentLinkedDeque;",
			"Ljava/util/concurrent/ConcurrentSkipListMap;",
			"Ljava/util/concurrent/ConcurrentSkipListSet;");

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
				index.put(model.thisClass().asInternalName(), model);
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
		Map<String, Set<String>> referencedTypesCache = new HashMap<>(index.size());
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
			Set<String> allReferencedTypes = referencedTypesCache.computeIfAbsent(
					internalName, ignored -> collectAllReferencedInternalTypes(model));

			checkForbiddenApis(model, internalName, ownerClass, index, effectiveExemptRules, violations);
			checkStatelessSingleton(model, internalName, ownerClass, index, effectiveExemptRules, violations);
			checkCrossBoundary(model, ownerClass, index, allReferencedTypes, effectiveExemptRules, violations);
			checkPersistenceWiring(model, internalName, ownerClass, index, dbEntityToMapper, effectiveExemptRules, violations);
			checkProdTestIsolation(model, ownerClass, allReferencedTypes, effectiveExemptRules, violations);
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
			String reason = "";
			for (AnnotationElement elem : ann.elements()) {
				String elemName = elem.name().stringValue();
				if ("rules".equals(elemName) && elem.value() instanceof AnnotationValue.OfArray arr) {
					for (AnnotationValue v : arr.values()) {
						if (v instanceof AnnotationValue.OfString s) {
							rules.add(s.stringValue());
						}
					}
				} else if ("reason".equals(elemName) && elem.value() instanceof AnnotationValue.OfString s) {
					reason = s.stringValue();
				}
			}
			String trimmedReason = reason != null ? reason.trim() : "";
			boolean badRules = rules.isEmpty() || rules.stream().anyMatch(r -> r == null || r.trim().isBlank());
			boolean unknownRule = !badRules && rules.stream().anyMatch(r -> !KNOWN_EXEMPT_RULES.contains(r.trim()));
			boolean badReason = trimmedReason.length() < 10
					|| PLACEHOLDER_EXEMPT_REASONS.contains(trimmedReason.toLowerCase(Locale.ROOT));
			String allowKey = ownerClass + "|" + memberSig;
			boolean unregistered = !approvedExemptRules.containsKey(allowKey);
			Set<String> approvedRules = approvedExemptRules.get(allowKey);
			boolean unapprovedRule = false;
			if (!badRules && !unknownRule && !unregistered && approvedRules != null && !approvedRules.isEmpty()) {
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
							isDateUtil, isHotUpdateAgent, isRnd, isThreadInfra, isPlayerBusiness, index, violations);
				} else if (elem instanceof InvokeDynamicInstruction idi) {
					for (Object bsmArg : idi.bootstrapArgs()) {
						if (bsmArg instanceof DirectMethodHandleDesc handle) {
							String ownerDesc = handle.owner().descriptorString();
							if (ownerDesc.startsWith("L") && ownerDesc.endsWith(";")) {
								String targetOwner = ownerDesc.substring(1, ownerDesc.length() - 1);
								checkForbiddenInvokeTarget(ownerClass, memberSig,
										targetOwner, handle.methodName(), handle.lookupDescriptor(),
										isDateUtil, isHotUpdateAgent, isRnd, isThreadInfra, isPlayerBusiness, index, violations);
							}
						}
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
		} else if (FORBIDDEN_JAVA_TIME_NOW_OWNERS.contains(targetOwner) && "now".equals(name) && !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 java.time.*.now()，业务时间请改用 cn.game.util.DateUtil"));
		} else if ("java/time/Clock".equals(targetOwner)
				&& ("systemDefaultZone".equals(name) || "systemUTC".equals(name) || "system".equals(name))
				&& !isDateUtil) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Clock.system*()，请改用 cn.game.util.DateUtil"));
		} else if (("java/util/Random".equals(targetOwner)
				|| "java/security/SecureRandom".equals(targetOwner)
				|| "java/util/SplittableRandom".equals(targetOwner))
				&& "<init>".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接 new Random()/SecureRandom()/SplittableRandom()，请改用 cn.game.util.Rnd"));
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
				&& ("of".equals(name) || "getDefault".equals(name)) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 RandomGeneratorFactory.of()/getDefault()，请改用 cn.game.util.Rnd"));
		} else if ("java/lang/Math".equals(targetOwner) && "random".equals(name) && !isRnd) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"禁止直接调用 Math.random()，请改用 cn.game.util.Rnd"));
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
		} else if (isPlayerBusiness
				&& ("java/util/concurrent/CompletableFuture".equals(targetOwner)
						|| "java/util/concurrent/CompletionStage".equals(targetOwner))
				&& isForbiddenCompletableFutureMethod(name)) {
			violations.add(new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API, ownerClass, memberSig, target,
					"玩家业务层禁止直接编排 CompletableFuture/CompletionStage 异步回调链，请使用 AsyncUtils.await(...)"));
		}
	}

	private static void checkStatelessSingleton(
			ClassModel model,
			String internalName,
			String ownerClass,
			Map<String, ClassModel> index,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (ownerClass.startsWith("cn.game.protocol.generated.")) {
			return;
		}
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_STATELESS_SINGLETON)) {
			return;
		}
		int classFlags = model.flags().flagsMask();
		if ((classFlags & ClassFile.ACC_INTERFACE) != 0) {
			return;
		}
		boolean isHandler = isSubclassOf(internalName, BASE_HANDLER, index)
				|| isSubclassOf(internalName, BASE_VERTX_HANDLER, index);
		boolean isSingletonManagerOrService = isSingletonManagerOrService(model, internalName, index);
		if (!isHandler && !isSingletonManagerOrService) {
			return;
		}
		String selfDesc = "L" + internalName + ";";
		Set<String> unsafeInitAssignedFields = findUnsafeInterfaceContainerAssignments(model, internalName, "<init>", false);
		Set<String> unsafeClinitAssignedFields = findUnsafeInterfaceContainerAssignments(model, internalName, "<clinit>", true);
		for (FieldModel field : model.fields()) {
			int fieldFlags = field.flags().flagsMask();
			if ((fieldFlags & ClassFile.ACC_SYNTHETIC) != 0) {
				continue;
			}
			String fieldName = field.fieldName().stringValue();
			String fieldDesc = field.fieldType().stringValue();
			if (STATELESS_FIELD_TYPES.contains(fieldDesc)) {
				continue;
			}
			boolean isStatic = (fieldFlags & ClassFile.ACC_STATIC) != 0;
			boolean isFinal = (fieldFlags & ClassFile.ACC_FINAL) != 0;
			if (isStatic) {
				if (selfDesc.equals(fieldDesc) || "serialVersionUID".equals(fieldName)) {
					continue;
				}
				String memberSig = fieldName + ":" + fieldDesc;
				if (isFinal) {
					boolean unsafeContainer = MUTABLE_UNSAFE_CONTAINER_TYPES.contains(fieldDesc)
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
							"单例禁止持有非线程安全可变 static final 容器字段，请改用 ConcurrentHashMap 或不可变集合"));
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
				boolean unsafeContainer = MUTABLE_UNSAFE_CONTAINER_TYPES.contains(fieldDesc)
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
					isFinal ? "单例禁止持有非线程安全可变 final 容器字段，请改用 ConcurrentHashMap 等并发安全容器"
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
			boolean staticFields) {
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
			List<Instruction> instructions = extractInstructions(codeOpt.get());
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
				if (isImmediateUnsafeContainerProducer(instructions, i)) {
					unsafeFields.add(fi.name().stringValue() + ":" + fieldDesc);
				}
			}
		}
		return unsafeFields;
	}

	private static boolean isImmediateUnsafeContainerProducer(List<Instruction> instructions, int storeIndex) {
		return isUnsafeContainerProducerAt(instructions, storeIndex, new HashSet<>());
	}

	private static boolean isUnsafeContainerProducerAt(
			List<Instruction> instructions,
			int consumerIndex,
			Set<Integer> visitedSlots) {
		for (int j = consumerIndex - 1; j >= 0; j--) {
			Instruction prev = instructions.get(j);
			if (prev instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
					&& tci.opcode() == Opcode.CHECKCAST) {
				continue;
			}
			// 兼容局部变量中转写法（如 Map m = new HashMap<>(); this.m = m;），沿同一方法内最近 ASTORE 回溯
			if (prev instanceof LoadInstruction ld
					&& (ld.opcode() == Opcode.ALOAD || ld.opcode() == Opcode.ALOAD_0
							|| ld.opcode() == Opcode.ALOAD_1 || ld.opcode() == Opcode.ALOAD_2
							|| ld.opcode() == Opcode.ALOAD_3)) {
				int slot = ld.slot();
				if (slot == 0 || !visitedSlots.add(slot)) {
					return false;
				}
				for (int k = j - 1; k >= 0; k--) {
					if (instructions.get(k) instanceof StoreInstruction st && st.slot() == slot) {
						return isUnsafeContainerProducerAt(instructions, k, visitedSlots);
					}
				}
				return false;
			}
			if (prev instanceof InvokeInstruction ii) {
				String owner = ii.owner().asInternalName();
				String name = ii.name().stringValue();
				if (ii.opcode() == Opcode.INVOKESPECIAL && "<init>".equals(name)) {
					return MUTABLE_UNSAFE_CONTAINER_TYPES.contains("L" + owner + ";");
				}
				if (ii.opcode() == Opcode.INVOKESTATIC) {
					return UNSAFE_CONTAINER_STATIC_FACTORIES.contains(owner + "." + name);
				}
				return false;
			}
			return false;
		}
		return false;
	}

	private static boolean isSingletonManagerOrService(ClassModel model, String internalName, Map<String, ClassModel> index) {
		if (hasAnyAnnotation(model.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
			return true;
		}
		String simpleName = simpleClassName(internalName);
		if (!simpleName.endsWith("Manager") && !simpleName.endsWith("Service")) {
			return false;
		}
		if (hasSelfTypedStaticFieldOrHolder(model, internalName, index)) {
			return true;
		}
		return hasZeroArgStaticSingletonGetter(model, internalName);
	}

	private static boolean hasSelfTypedStaticFieldOrHolder(ClassModel model, String internalName, Map<String, ClassModel> index) {
		String selfDesc = "L" + internalName + ";";
		for (FieldModel field : model.fields()) {
			if ((field.flags().flagsMask() & ClassFile.ACC_STATIC) != 0
					&& selfDesc.equals(field.fieldType().stringValue())) {
				return true;
			}
		}
		String holderPrefix = internalName + "$";
		for (Map.Entry<String, ClassModel> entry : index.entrySet()) {
			if (!entry.getKey().startsWith(holderPrefix)) {
				continue;
			}
			for (FieldModel field : entry.getValue().fields()) {
				if ((field.flags().flagsMask() & ClassFile.ACC_STATIC) != 0
						&& selfDesc.equals(field.fieldType().stringValue())) {
					return true;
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
			if ("getInstance".equals(name) || "instance".equals(name) || "shared".equals(name)
					|| "current".equals(name) || "of".equals(name)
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
			Set<String> allTargets,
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
		for (String targetInternal : allTargets) {
			if (selfInternal.equals(targetInternal) || !targetInternal.startsWith("cn/game/games/net/cross/")) {
				continue;
			}
			if (!isAllowedCrossTarget(targetInternal, index)) {
				violations.add(new ArchViolation(
						GuardRuleId.ARCH_CROSS_BOUNDARY,
						ownerClass,
						"<class>",
						targetInternal.replace('/', '.'),
						"业务服禁止直接引用跨服有状态服务/本地单例管理器，请改用 *ServiceInterface 远程代理"));
			}
		}
	}

	/**
	 * 汇总类中常量池（含剥离数组维度后的元素类型）、注解属性、字段/方法描述符及泛型签名引用的全部对象内部类名。
	 */
	private static Set<String> collectAllReferencedInternalTypes(ClassModel model) {
		Set<String> targets = new LinkedHashSet<>();
		for (PoolEntry entry : model.constantPool()) {
			if (!(entry instanceof ClassEntry ce)) {
				continue;
			}
			String raw = ce.asInternalName();
			if (raw.startsWith("[")) {
				extractObjectTypesFromFieldSignature(raw, targets);
			} else {
				targets.add(raw);
			}
		}
		collectAnnotationTypes(model.findAttribute(Attributes.runtimeVisibleAnnotations()), targets);
		collectInvisibleAnnotationTypes(model.findAttribute(Attributes.runtimeInvisibleAnnotations()), targets);
		model.findAttribute(Attributes.signature())
				.ifPresent(sig -> extractObjectTypesFromClassSignature(sig.signature().stringValue(), targets));
		for (FieldModel field : model.fields()) {
			extractObjectTypesFromFieldSignature(field.fieldType().stringValue(), targets);
			collectAnnotationTypes(field.findAttribute(Attributes.runtimeVisibleAnnotations()), targets);
			collectInvisibleAnnotationTypes(field.findAttribute(Attributes.runtimeInvisibleAnnotations()), targets);
			field.findAttribute(Attributes.signature())
					.ifPresent(sig -> extractObjectTypesFromFieldSignature(sig.signature().stringValue(), targets));
		}
		for (MethodModel method : model.methods()) {
			extractObjectTypesFromMethodSignature(method.methodType().stringValue(), targets);
			collectAnnotationTypes(method.findAttribute(Attributes.runtimeVisibleAnnotations()), targets);
			collectInvisibleAnnotationTypes(method.findAttribute(Attributes.runtimeInvisibleAnnotations()), targets);
			method.findAttribute(Attributes.signature())
					.ifPresent(sig -> extractObjectTypesFromMethodSignature(sig.signature().stringValue(), targets));
		}
		return targets;
	}

	private static void collectAnnotationTypes(Optional<RuntimeVisibleAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			extractObjectTypesFromFieldSignature(ann.classSymbol().descriptorString(), targets);
		}
	}

	private static void collectInvisibleAnnotationTypes(Optional<RuntimeInvisibleAnnotationsAttribute> attrOpt, Set<String> targets) {
		if (attrOpt.isEmpty()) {
			return;
		}
		for (Annotation ann : attrOpt.get().annotations()) {
			extractObjectTypesFromFieldSignature(ann.classSymbol().descriptorString(), targets);
		}
	}

	private static boolean isAllowedCrossTarget(String targetInternal, Map<String, ClassModel> index) {
		ClassModel target = index.get(targetInternal);
		if (target == null) {
			return false;
		}
		int flags = target.flags().flagsMask();
		if ((flags & ClassFile.ACC_INTERFACE) != 0) {
			return true;
		}
		if ((flags & ClassFile.ACC_ENUM) != 0) {
			return !hasMutableEnumOrStaticState(target);
		}
		String superInternal = target.superclass().map(ClassEntry::asInternalName).orElse(null);
		if ("java/lang/Record".equals(superInternal)) {
			return !hasMutableStaticState(target);
		}
		if (hasAnyAnnotation(target.findAttribute(Attributes.runtimeVisibleAnnotations()), SPRING_SINGLETON_ANNOTATIONS)) {
			return false;
		}
		if (isSubclassOf(targetInternal, BASE_HANDLER, index)) {
			return false;
		}
		if (hasSelfTypedStaticFieldOrHolder(target, targetInternal, index)) {
			return false;
		}
		if (hasMutableStaticState(target)) {
			return false;
		}
		return !hasZeroArgStaticSingletonGetter(target, targetInternal);
	}

	private static boolean hasMutableEnumOrStaticState(ClassModel model) {
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if ((fFlags & ClassFile.ACC_SYNTHETIC) != 0 || (fFlags & ClassFile.ACC_ENUM) != 0) {
				continue;
			}
			String desc = field.fieldType().stringValue();
			if (STATELESS_FIELD_TYPES.contains(desc)) {
				continue;
			}
			boolean isFinal = (fFlags & ClassFile.ACC_FINAL) != 0;
			if (!isFinal || MUTABLE_ANY_CONTAINER_TYPES.contains(desc)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasMutableStaticState(ClassModel model) {
		for (FieldModel field : model.fields()) {
			int fFlags = field.flags().flagsMask();
			if ((fFlags & ClassFile.ACC_STATIC) == 0 || (fFlags & ClassFile.ACC_SYNTHETIC) != 0) {
				continue;
			}
			String desc = field.fieldType().stringValue();
			if (STATELESS_FIELD_TYPES.contains(desc)) {
				continue;
			}
			boolean isFinal = (fFlags & ClassFile.ACC_FINAL) != 0;
			if (!isFinal || MUTABLE_ANY_CONTAINER_TYPES.contains(desc)) {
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
			if ((fFlags & ClassFile.ACC_STATIC) != 0 || (fFlags & ClassFile.ACC_PRIVATE) != 0) {
				continue;
			}
			String fieldName = field.fieldName().stringValue();
			String fieldDesc = field.fieldType().stringValue();
			if (STATELESS_FIELD_TYPES.contains(fieldDesc)) {
				continue;
			}
			// 非 private final 可变容器仍可被外部类直接 .put()/.add() 绕过封装与写守卫，仅放行非容器 final 字段
			if ((fFlags & ClassFile.ACC_FINAL) != 0 && !MUTABLE_ANY_CONTAINER_TYPES.contains(fieldDesc)) {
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
				? extractReferencedClasses(defaultMapperMethod)
				: Collections.emptySet();
		// Fail-Safe：当 defaultDbMapperClass() 通过静态常量数组间接返回导致无法提取直接 Class 字面量时，回退全量 DbEntity 匹配
		boolean matchAllEntities = defaultMapperMethod == null || targetMappers.isEmpty();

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
						|| hasAnyAnnotation(field.findAttribute(Attributes.runtimeVisibleAnnotations()), JSON_IGNORE_ANNOTATIONS);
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
					if (matchAllEntities || targetMappers.contains(entityMapper)) {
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
			Set<String> allTargets,
			Map<String, Set<String>> effectiveExemptRules,
			List<ArchViolation> violations) {
		if (ownerClass.startsWith("cn.game.games.net.game.gm.")) {
			return;
		}
		if (isExempted(effectiveExemptRules, ownerClass, "<class>", GuardRuleId.ARCH_PROD_TEST_ISOLATION)) {
			return;
		}
		String selfInternal = model.thisClass().asInternalName();
		for (String target : allTargets) {
			// 排除自身类常量池/描述符自引用（如 TestHelper -> TestHelper）
			if (selfInternal.equals(target)) {
				continue;
			}
			if (FORBIDDEN_PROD_TEST_TARGETS.contains(target)) {
				violations.add(new ArchViolation(
						GuardRuleId.ARCH_PROD_TEST_ISOLATION,
						ownerClass,
						"<class>",
						target.replace('/', '.'),
						"生产代码严禁引用 GmDispatcher、TestHelper、ProtocolSimulationService 或验收沙盒内部组件"));
			}
		}
	}

	private static Map<String, String> buildDbEntityMapperMap(Map<String, ClassModel> index) {
		Map<String, String> result = new HashMap<>();
		for (ClassModel model : index.values()) {
			String internalName = model.thisClass().asInternalName();
			if ((model.flags().flagsMask() & ClassFile.ACC_INTERFACE) != 0) {
				continue;
			}
			if (!implementsInterface(internalName, DB_ENTITY_INTERFACE, index)) {
				continue;
			}
			MethodModel method = findMethodInClassHierarchy(internalName, "getMapperClass", "()Ljava/lang/Class;", index);
			if (method == null || isConstantNullReturnMethod(method)) {
				continue;
			}
			// 优先从 LDC Class 字面量提取返回目标，避免先命中其他名字以 Mapper 结尾的辅助调用
			String ldcMapper = extractReturnedMapperClass(method);
			if (ldcMapper != null) {
				result.put(internalName, ldcMapper);
				continue;
			}
			Set<String> refs = extractReferencedClasses(method);
			for (String ref : refs) {
				if (ref.endsWith("Mapper")) {
					result.put(internalName, ref);
					break;
				}
			}
		}
		return result;
	}

	private static String extractReturnedMapperClass(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return null;
		}
		String found = null;
		for (CodeElement elem : codeOpt.get()) {
			if (elem instanceof java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction ldc
					&& ldc.constantValue() instanceof java.lang.constant.ClassDesc cd) {
				String desc = cd.descriptorString();
				if (desc.startsWith("L") && desc.endsWith(";")) {
					String internal = desc.substring(1, desc.length() - 1);
					if (internal.endsWith("Mapper")) {
						found = internal;
					}
				}
			}
		}
		return found;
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

	private static boolean isConstantNullReturnMethod(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return false;
		}
		List<Instruction> instructions = extractInstructions(codeOpt.get());
		if (instructions.size() == 2) {
			return instructions.get(0).opcode() == Opcode.ACONST_NULL
					&& instructions.get(1) instanceof ReturnInstruction;
		}
		if (instructions.size() == 4) {
			return instructions.get(0).opcode() == Opcode.ACONST_NULL
					&& instructions.get(1) instanceof StoreInstruction st
					&& instructions.get(2) instanceof LoadInstruction ld
					&& st.slot() == ld.slot()
					&& instructions.get(3) instanceof ReturnInstruction;
		}
		return false;
	}

	private static boolean isConstantFalseReturnMethod(MethodModel method) {
		Optional<CodeModel> codeOpt = method.code();
		if (codeOpt.isEmpty()) {
			return false;
		}
		List<Instruction> instructions = extractInstructions(codeOpt.get());
		if (instructions.size() == 2) {
			return instructions.get(0).opcode() == Opcode.ICONST_0
					&& instructions.get(1) instanceof ReturnInstruction;
		}
		if (instructions.size() == 4) {
			return instructions.get(0).opcode() == Opcode.ICONST_0
					&& instructions.get(1) instanceof StoreInstruction st
					&& instructions.get(2) instanceof LoadInstruction ld
					&& st.slot() == ld.slot()
					&& instructions.get(3) instanceof ReturnInstruction;
		}
		return false;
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

	private static boolean isThrowableByBytecodeResource(String internalName) {
		ClassLoader loader = ArchitectureBytecodeScanner.class.getClassLoader();
		String cursor = internalName;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			if ("java/lang/Throwable".equals(cursor)
					|| "java/lang/Exception".equals(cursor)
					|| "java/lang/Error".equals(cursor)
					|| "java/lang/RuntimeException".equals(cursor)) {
				return true;
			}
			String resource = cursor + ".class";
			try (java.io.InputStream is = loader != null ? loader.getResourceAsStream(resource) : null) {
				if (is == null) {
					return cursor.endsWith("Exception") || cursor.endsWith("Error");
				}
				ClassModel model = CLASS_FILE.parse(is.readAllBytes());
				cursor = model.superclass().map(ClassEntry::asInternalName).orElse(null);
			} catch (IOException | RuntimeException e) {
				log.warn("无法通过字节码资源解析异常类型判定 printStackTrace，按命名后缀兜底 class={}", internalName, e);
				return internalName.endsWith("Exception") || internalName.endsWith("Error");
			}
		}
		return false;
	}

	private static boolean isForbiddenThreadApi(String targetOwner, String methodName) {
		if ("java/lang/Thread".equals(targetOwner)) {
			return "<init>".equals(methodName)
					|| "ofVirtual".equals(methodName)
					|| "ofPlatform".equals(methodName)
					|| "startVirtualThread".equals(methodName);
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
	 *
	 * @param args 传参格式：{@code --export=<输出JSON路径>}
	 * @throws Exception 导出失败时抛出异常
	 */
	public static void main(String[] args) throws Exception {
		Path exportPath = null;
		if (args != null) {
			for (String arg : args) {
				if (arg != null && arg.startsWith("--export=")) {
					exportPath = Path.of(arg.substring("--export=".length()));
				}
			}
		}
		if (exportPath == null) {
			throw new IllegalArgumentException("请显式指定 --export=<基线输出路径>");
		}
		Path repoRoot = Path.of(".").toAbsolutePath().normalize();
		if (!Files.isDirectory(repoRoot.resolve("game"))) {
			repoRoot = repoRoot.getParent();
		}
		Map<String, Set<String>> existingApprovedRules = Collections.emptyMap();
		List<FrozenBaselineStore.ApprovedExemptEntry> existingApprovedEntries = List.of();
		if (Files.isRegularFile(exportPath)) {
			FrozenBaselineStore existingBaseline = FrozenBaselineStore.load(exportPath);
			existingApprovedRules = existingBaseline.getApprovedExemptRulesByKey();
			existingApprovedEntries = existingBaseline.getApprovedExemptEntries();
		}
		List<ArchViolation> violations = scanDefaultModules(repoRoot, existingApprovedRules);
		Map<String, Integer> counts = new TreeMap<>();
		Map<String, ArchViolation> sampleByKey = new LinkedHashMap<>();
		for (ArchViolation v : violations) {
			String key = v.fingerprintKey();
			counts.merge(key, 1, Integer::sum);
			sampleByKey.putIfAbsent(key, v);
		}
		List<Map<String, Object>> entries = new ArrayList<>(counts.size());
		for (Map.Entry<String, Integer> entry : counts.entrySet()) {
			ArchViolation sample = sampleByKey.get(entry.getKey());
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("ruleId", sample.ruleId().name());
			item.put("ownerClass", sample.ownerClass());
			item.put("memberSignature", sample.memberSignature());
			item.put("targetSymbol", sample.targetSymbol());
			item.put("maxAllowedCount", entry.getValue());
			item.put("reason", "历史存量冻结，禁止扩容");
			entries.add(item);
		}
		Map<String, Object> root = new LinkedHashMap<>();
		root.put("schemaVersion", "1.0");
		root.put("entries", entries);
		if (!existingApprovedEntries.isEmpty()) {
			List<Map<String, Object>> exemptItems = new ArrayList<>(existingApprovedEntries.size());
			for (FrozenBaselineStore.ApprovedExemptEntry ex : existingApprovedEntries) {
				Map<String, Object> item = new LinkedHashMap<>();
				item.put("ownerClass", ex.ownerClass());
				item.put("memberSignature", ex.memberSignature());
				item.put("rules", ex.rules());
				item.put("reason", ex.reason());
				exemptItems.add(item);
			}
			root.put("approvedExempts", exemptItems);
		}

		if (exportPath.getParent() != null) {
			Files.createDirectories(exportPath.getParent());
		}
		ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
		mapper.writeValue(exportPath.toFile(), root);
		log.info("导出静态架构冻结基线完成 entries={} totalViolations={} path={}",
				entries.size(), violations.size(), exportPath);
	}
}
