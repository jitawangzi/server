package cn.game.games.core.guard;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.base.ServerContext;

/**
 * 基于 JDK 25 {@code java.lang.classfile} 的玩家模块字段访问字节码转换器。
 * 仅对 {@code BasePlayerModule} 子类（含 {@code lambda$*} 合成方法，跳过基类本体、构造器与桥接方法）
 * 访问子类业务字段的 {@code PUTFIELD}/{@code GETFIELD} 织入串行域守卫调用，全程禁止调用 {@code Class.forName}。
 */
public final class ModuleFieldAccessTransformer implements ClassFileTransformer {

	private static final Logger log = LoggerFactory.getLogger(ModuleFieldAccessTransformer.class);

	/** 模块基类内部名 */
	public static final String BASE_MODULE_INTERNAL = "cn/game/games/core/BasePlayerModule";
	/** 运行时字节码织入与重转换统一扫描的业务包前缀 */
	public static final String TARGET_PACKAGE_PREFIX_INTERNAL = "cn/game/games/";
	/** 守卫钩子类内部名 */
	private static final String GUARD_CLASS_INTERNAL = "cn/game/games/core/guard/ModuleFieldAccessGuard";
	/** 守卫钩子类描述符 */
	private static final ClassDesc GUARD_CLASS_DESC = ClassDesc.of("cn.game.games.core.guard.ModuleFieldAccessGuard");
	/** 守卫钩子方法签名 (Object, String, String) -> void */
	private static final MethodTypeDesc GUARD_METHOD_DESC = MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V");

	/** 基类 7 个受框架直接管理的字段集合，元数据解析失败时用作兜底过滤 */
	public static final Set<String> BASE_MODULE_FRAMEWORK_FIELDS = Set.of(
			"log",
			"player",
			"playerId",
			"defaultDbMapperClass",
			"defaultSelectMethodName",
			"tableCount",
			"initial");

	/** 缺失字节码元数据时的缓存哨兵 */
	private static final ClassMeta UNKNOWN_META = new ClassMeta(null, Collections.emptySet());
	/** 无类加载器（Bootstrap）时的缓存键 */
	private static final ClassLoader BOOTSTRAP_SENTINEL = new ClassLoader(null) {
	};

	/** 按类加载器隔离的轻量字节码元数据缓存，防止内存泄漏 */
	private static final Map<ClassLoader, ConcurrentHashMap<String, ClassMeta>> META_CACHE_BY_LOADER =
			Collections.synchronizedMap(new WeakHashMap<>());
	/** 按类加载器隔离的子类判定结果缓存 */
	private static final Map<ClassLoader, ConcurrentHashMap<String, Boolean>> SUBCLASS_CACHE_BY_LOADER =
			Collections.synchronizedMap(new WeakHashMap<>());

	/** 按类加载器隔离的 ClassFile 构建器缓存（内部仅通过 WeakReference 持有 ClassLoader，不阻止动态类加载器回收） */
	private static final Map<ClassLoader, ClassFile> CLASS_FILE_BY_LOADER =
			Collections.synchronizedMap(new WeakHashMap<>());
	/** 只读解析专用 ClassFile 实例 */
	private static final ClassFile PARSER_CLASS_FILE = ClassFile.of();
	/** 正在执行安装期重转换统计的线程（隔离并发线程的类加载计数污染） */
	private volatile Thread installTrackingThread;
	/** 本轮安装周期内真实完成字节码织入的 BasePlayerModule 子类集合（按类名去重防二分重转换重复计数） */
	private final Set<String> installModuleWovenClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 本轮安装周期内正常完成转换（含无业务字段合法跳过）的 BasePlayerModule 子类集合，防止无字段模块误触发全局熔断 */
	private final Set<String> installModuleSucceededClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 本轮安装周期内真实完成字节码织入的普通外部类集合 */
	private final Set<String> installOtherWovenClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 本轮安装周期内 BasePlayerModule 子类发生解析或织入异常的类集合 */
	private final Set<String> installModuleFailureClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 本轮安装周期内普通外部类发生解析或织入异常的类集合 */
	private final Set<String> installOtherFailureClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/** 开启本轮安装期真实织入/失败统计并清零集合 */
	void beginInstallTracking() {
		installModuleWovenClasses.clear();
		installModuleSucceededClasses.clear();
		installOtherWovenClasses.clear();
		installModuleFailureClasses.clear();
		installOtherFailureClasses.clear();
		installTrackingThread = Thread.currentThread();
	}

	/** 关闭本轮安装期统计窗口 */
	void endInstallTracking() {
		installTrackingThread = null;
	}

	/** 获取本轮安装周期内真实织入的 BasePlayerModule 子类数 */
	int getInstallModuleWovenCount() {
		return installModuleWovenClasses.size();
	}

	/** 获取本轮安装周期内正常通过转换的 BasePlayerModule 子类数（含合法跳过无业务字段的模块） */
	int getInstallModuleSucceededCount() {
		return installModuleSucceededClasses.size();
	}

	/** 获取本轮安装周期内真实织入的普通外部类数 */
	int getInstallOtherWovenCount() {
		return installOtherWovenClasses.size();
	}

	/** 获取本轮安装周期内真实织入的总类数（模块子类 + 外部类） */
	int getInstallWovenCount() {
		return installModuleWovenClasses.size() + installOtherWovenClasses.size();
	}

	/** 获取本轮安装周期内 BasePlayerModule 子类发生异常的类数 */
	int getInstallModuleFailureCount() {
		return installModuleFailureClasses.size();
	}

	/** 获取本轮安装周期内普通外部类发生异常的类数 */
	int getInstallOtherFailureCount() {
		return installOtherFailureClasses.size();
	}

	/** 获取本轮安装周期内发生异常的总类数（模块子类 + 外部类） */
	int getInstallFailureCount() {
		return installModuleFailureClasses.size() + installOtherFailureClasses.size();
	}

	/** 获取本轮安装周期内发生异常的 BasePlayerModule 子类类名快照（供熔断日志定位根因） */
	Set<String> getInstallModuleFailureClasses() {
		return Collections.unmodifiableSet(new HashSet<>(installModuleFailureClasses));
	}

	/** 获取本轮安装周期内已真实完成字节码织入的全部类内部名快照（供熔断卸载后还原原始字节码消除分裂态） */
	Set<String> getInstallAllWovenClassesSnapshot() {
		Set<String> merged = new HashSet<>(installModuleWovenClasses);
		merged.addAll(installOtherWovenClasses);
		return Collections.unmodifiableSet(merged);
	}

	@Override
	public byte[] transform(
			ClassLoader loader,
			String className,
			Class<?> classBeingRedefined,
			ProtectionDomain protectionDomain,
			byte[] classfileBuffer) {
		try {
			if (GuardEnforcementMode.resolveWriteMode(ServerContext.getInstance().getRunMode()) == GuardEnforcementMode.DISABLED) {
				return null;
			}
		} catch (Throwable t) {
			if (className != null) {
				if (installTrackingThread == Thread.currentThread()) {
					boolean isRelevantModuleFailure = (classBeingRedefined != null
							&& cn.game.games.core.BasePlayerModule.class.isAssignableFrom(classBeingRedefined))
							|| Boolean.TRUE.equals(subclassCache(loader).get(className));
					if (isRelevantModuleFailure) {
						installModuleFailureClasses.add(className);
					} else {
						installOtherFailureClasses.add(className);
					}
				}
				cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(className);
			}
			log.warn("字节码守卫读取运行模式失败，已跳过 class={}", className, t);
			return null;
		}
		// 热更新 captureCurrentBytecode 抓取原始字节码期间仅对目标类本身临时绕过织入，避免脏字节码污染基线且不影响同线程其他类
		if (cn.game.core.hotupdate.HotUpdateInstrumentationBridge.isCapturingRawBytecode(classBeingRedefined)) {
			return null;
		}
		if (className == null || classfileBuffer == null || classfileBuffer.length == 0) {
			return null;
		}
		// 严格跳过基类本体，避免初始化及基类框架字段内部读写产生递归或误判
		if (BASE_MODULE_INTERNAL.equals(className)) {
			return null;
		}
		// 非生产态扫描 cn/game/games/ 下全部业务类（精确跳过 6 个生产守卫类及其嵌套类，保留同包单测探针与外部写测试夹具），兜底拦截外部类直接读写非 private 模块字段
		if (!className.startsWith(TARGET_PACKAGE_PREFIX_INTERNAL) || isProductionGuardClass(className)) {
			return null;
		}
		boolean isTrackedThread = installTrackingThread == Thread.currentThread();
		boolean isModuleSubclass = false;
		try {
			ClassModel model = PARSER_CLASS_FILE.parse(classfileBuffer);
			// 热更新 redefineClasses 提交前禁止强制覆写已有元数据缓存（防批次失败回滚时毒化缓存）；
			// 仅在缺失或 UNKNOWN_META 时填充，已提交的热更新元数据由 postRedefineCommitHook 在 redefineClasses 成功返回后统一刷新
			cacheParsedMeta(loader, className, model, false);
			isModuleSubclass = isBasePlayerModuleSubclass(loader, className);
			if (!hasRelevantFieldAccess(loader, model, isModuleSubclass)) {
				if (isTrackedThread && isModuleSubclass) {
					installModuleSucceededClasses.add(className);
				}
				return null;
			}
			boolean[] modified = new boolean[] { false };
			final boolean moduleFlag = isModuleSubclass;
			ClassTransform classTransform = ClassTransform.transformingMethods(
					method -> shouldTransformMethod(method, moduleFlag),
					(methodBuilder, methodElement) -> {
						if (methodElement instanceof java.lang.classfile.CodeModel codeModel) {
							methodBuilder.transformCode(codeModel, new FieldGuardCodeTransform(loader, modified));
						} else {
							methodBuilder.with(methodElement);
						}
					});
			byte[] transformed = classFileFor(loader).transformClass(model, classTransform);
			if (isTrackedThread && isModuleSubclass) {
				installModuleSucceededClasses.add(className);
			}
			if (modified[0]) {
				if (isTrackedThread) {
					if (isModuleSubclass) {
						installModuleWovenClasses.add(className);
					} else {
						installOtherWovenClasses.add(className);
					}
				}
				return transformed;
			}
			return null;
		} catch (Throwable t) {
			if (isTrackedThread) {
				boolean isRelevantModuleFailure = isModuleSubclass
						|| (classBeingRedefined != null && cn.game.games.core.BasePlayerModule.class.isAssignableFrom(classBeingRedefined))
						|| Boolean.TRUE.equals(subclassCache(loader).get(className));
				if (isRelevantModuleFailure) {
					installModuleFailureClasses.add(className);
				} else {
					installOtherFailureClasses.add(className);
				}
			}
			// 向热更新桥接上报单类转换失败，避免抓包恢复 retransform / redefine 因返回 null 而误判恢复成功
			cn.game.core.hotupdate.HotUpdateInstrumentationBridge.reportGuardTransformFailure(className);
			// 单类解析或织入异常仅记录告警并跳过，防止阻塞其他模块或 JVM 类加载
			log.warn("字节码守卫转换类失败，已跳过 class={}", className, t);
			return null;
		}
	}

	private static final Set<String> PRODUCTION_GUARD_CLASS_PREFIXES = Set.of(
			"cn/game/games/core/guard/ModuleFieldAccessGuard",
			"cn/game/games/core/guard/ModuleFieldAccessTransformer",
			"cn/game/games/core/guard/ModuleMailboxGuardInstaller",
			"cn/game/games/core/guard/PersistenceAuditSnapshotter",
			"cn/game/games/core/guard/PlayerFlightRecorder",
			"cn/game/games/core/guard/ProductionAssetFuse",
			"cn/game/games/core/guard/RequestInvariantAuditor",
			"cn/game/games/core/guard/RewardLedgerNormalizer");

	static boolean isProductionGuardClass(String className) {
		if (!className.startsWith("cn/game/games/core/guard/")) {
			return false;
		}
		int dollar = className.indexOf('$');
		String topLevel = dollar >= 0 ? className.substring(0, dollar) : className;
		return PRODUCTION_GUARD_CLASS_PREFIXES.contains(topLevel);
	}

	/**
	 * 只读预扫描当前类字节码，仅在至少存在一条命中 {@code BasePlayerModule} 子类非框架字段的
	 * {@code PUTFIELD}/{@code GETFIELD} 指令时才触发完整的 {@code transformClass} 字节码重建。
	 */
	private boolean hasRelevantFieldAccess(ClassLoader loader, ClassModel model, boolean isModuleSubclass) {
		for (MethodModel method : model.methods()) {
			if (!shouldTransformMethod(method, isModuleSubclass)) {
				continue;
			}
			Optional<java.lang.classfile.CodeModel> codeOpt = method.code();
			if (codeOpt.isEmpty()) {
				continue;
			}
			for (CodeElement elem : codeOpt.get()) {
				if (!(elem instanceof FieldInstruction fieldInst)) {
					continue;
				}
				Opcode opcode = fieldInst.opcode();
				if (opcode != Opcode.PUTFIELD && opcode != Opcode.GETFIELD) {
					continue;
				}
				String fieldOwner = fieldInst.owner().asInternalName();
				if (!isBasePlayerModuleSubclass(loader, fieldOwner)) {
					continue;
				}
				String fieldName = fieldInst.name().stringValue();
				String fieldDesc = fieldInst.type().stringValue();
				String declaringClass = resolveDeclaringClass(loader, fieldOwner, fieldName, fieldDesc);
				if (BASE_MODULE_INTERNAL.equals(declaringClass)
						|| (declaringClass == null && BASE_MODULE_FRAMEWORK_FIELDS.contains(fieldName))) {
					continue;
				}
				return true;
			}
		}
		return false;
	}

	private static ClassFile classFileFor(ClassLoader loader) {
		ClassLoader key = loader != null ? loader : BOOTSTRAP_SENTINEL;
		synchronized (CLASS_FILE_BY_LOADER) {
			ClassFile existing = CLASS_FILE_BY_LOADER.get(key);
			if (existing != null) {
				return existing;
			}
			ClassHierarchyResolver resolver;
			if (loader != null) {
				// 仅通过 WeakReference 持有目标 ClassLoader，配合 .cached() 既防 Minor GC 失效又避免阻止动态类加载器回收
				WeakReference<ClassLoader> loaderRef = new WeakReference<>(loader);
				resolver = ClassHierarchyResolver.ofResourceParsing(classDesc -> {
					ClassLoader current = loaderRef.get();
					if (current == null) {
						return null;
					}
					String desc = classDesc.descriptorString();
					if (!desc.startsWith("L") || !desc.endsWith(";")) {
						return null;
					}
					return current.getResourceAsStream(desc.substring(1, desc.length() - 1) + ".class");
				}).cached().orElse(ClassHierarchyResolver.defaultResolver());
			} else {
				resolver = ClassHierarchyResolver.defaultResolver();
			}
			ClassFile created = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
			CLASS_FILE_BY_LOADER.put(key, created);
			return created;
		}
	}

	/**
	 * 判定目标方法是否需要织入字段访问守卫。
	 * 跳过静态初始化块、模块子类构造器（严禁对 super() 之前的 uninitializedThis 织入避免 VerifyError）及桥接方法，保留外部类构造器及 {@code lambda$*} 闭包方法体。
	 *
	 * @param method 待检查方法模型
	 * @param isModuleSubclass 当前类是否为 {@code BasePlayerModule} 子类
	 * @return true 表示需要织入
	 */
	private boolean shouldTransformMethod(MethodModel method, boolean isModuleSubclass) {
		String methodName = method.methodName().stringValue();
		if ("<clinit>".equals(methodName)) {
			return false;
		}
		if ("<init>".equals(methodName) && isModuleSubclass) {
			return false;
		}
		int flags = method.flags().flagsMask();
		if ((flags & ClassFile.ACC_BRIDGE) != 0) {
			return false;
		}
		if ((flags & ClassFile.ACC_ABSTRACT) != 0 || (flags & ClassFile.ACC_NATIVE) != 0) {
			return false;
		}
		return true;
	}

	/**
	 * 通过 {@link ClassLoader#getResource(String)} 解析并判断目标类是否为 {@code BasePlayerModule} 子类。
	 *
	 * @param loader 目标类加载器
	 * @param internalName 目标类内部名（使用 {@code /} 分隔）
	 * @return true 表示严格继承自 {@code BasePlayerModule}（不含基类自身）
	 */
	boolean isBasePlayerModuleSubclass(ClassLoader loader, String internalName) {
		if (internalName == null || internalName.isEmpty() || BASE_MODULE_INTERNAL.equals(internalName)) {
			return false;
		}
		if (internalName.startsWith("java/") || internalName.startsWith("javax/")
				|| internalName.startsWith("jdk/") || internalName.startsWith("sun/")) {
			return false;
		}
		ConcurrentHashMap<String, Boolean> cache = subclassCache(loader);
		Boolean cached = cache.get(internalName);
		if (cached != null) {
			return cached;
		}
		return cache.computeIfAbsent(internalName, key -> checkSubclassChain(loader, key, new HashSet<>()));
	}

	private boolean checkSubclassChain(ClassLoader loader, String internalName, Set<String> visited) {
		String cursor = internalName;
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			if (BASE_MODULE_INTERNAL.equals(cursor)) {
				return true;
			}
			ClassMeta meta = loadMeta(loader, cursor);
			if (meta == UNKNOWN_META || meta.superInternalName == null) {
				return false;
			}
			if (BASE_MODULE_INTERNAL.equals(meta.superInternalName)) {
				return true;
			}
			cursor = meta.superInternalName;
		}
		return false;
	}

	/**
	 * 沿字节码父类链解析字段真实声明类。
	 *
	 * @param loader 目标类加载器
	 * @param ownerInternal 字段访问指令携带的类内部名
	 * @param fieldName 字段名
	 * @param fieldDesc 字段描述符
	 * @return 实际声明该字段的类内部名；元数据缺失时返回 null
	 */
	String resolveDeclaringClass(ClassLoader loader, String ownerInternal, String fieldName, String fieldDesc) {
		String fieldKey = fieldName + ":" + fieldDesc;
		String cursor = ownerInternal;
		Set<String> visited = new HashSet<>();
		while (cursor != null && !"java/lang/Object".equals(cursor) && visited.add(cursor)) {
			ClassMeta meta = loadMeta(loader, cursor);
			if (meta == UNKNOWN_META) {
				return null;
			}
			if (meta.declaredFields.contains(fieldKey)) {
				return cursor;
			}
			cursor = meta.superInternalName;
		}
		return null;
	}

	private ClassMeta loadMeta(ClassLoader loader, String internalName) {
		ConcurrentHashMap<String, ClassMeta> cache = metaCache(loader);
		ClassMeta cached = cache.get(internalName);
		if (cached != null) {
			return cached;
		}
		return cache.computeIfAbsent(internalName, key -> readClassMeta(loader, key));
	}

	private ClassMeta readClassMeta(ClassLoader loader, String internalName) {
		ClassLoader effectiveLoader = loader != null ? loader : ClassLoader.getSystemClassLoader();
		String resourcePath = internalName + ".class";
		try (InputStream is = effectiveLoader != null ? effectiveLoader.getResourceAsStream(resourcePath) : null) {
			if (is == null) {
				return UNKNOWN_META;
			}
			byte[] bytes = is.readAllBytes();
			ClassModel model = PARSER_CLASS_FILE.parse(bytes);
			return extractMeta(model);
		} catch (IOException | RuntimeException e) {
			// 动态类或隐藏类缺少类文件资源时缓存 UNKNOWN，避免重复 IO 与异常干扰
			log.warn("读取字节码元数据失败，已按 UNKNOWN 缓存 class={}", internalName, e);
			return UNKNOWN_META;
		}
	}

	/**
	 * 在热更新 {@code Instrumentation.redefineClasses} 原子提交成功后，按实际生效字节码刷新元数据缓存，
	 * 避免批次失败回滚时预写入缓存导致元数据毒化。
	 *
	 * @param definitions 已成功提交的类重定义集合
	 */
	void refreshMetaAfterRedefine(java.lang.instrument.ClassDefinition[] definitions) {
		if (definitions == null || definitions.length == 0) {
			return;
		}
		for (java.lang.instrument.ClassDefinition def : definitions) {
			if (def == null || def.getDefinitionClass() == null || def.getDefinitionClassFile() == null
					|| def.getDefinitionClassFile().length == 0) {
				continue;
			}
			Class<?> clazz = def.getDefinitionClass();
			String internalName = clazz.getName().replace('.', '/');
			refreshMetaAfterCommit(clazz.getClassLoader(), internalName, def.getDefinitionClassFile());
		}
	}

	/** 供热更新原子提交后刷新单类元数据缓存（与 {@link #refreshMetaAfterRedefine} 共用核心逻辑） */
	void refreshMetaAfterCommit(ClassLoader loader, String internalName, byte[] committedBytes) {
		if (internalName == null || committedBytes == null || committedBytes.length == 0
				|| !internalName.startsWith(TARGET_PACKAGE_PREFIX_INTERNAL) || isProductionGuardClass(internalName)) {
			return;
		}
		try {
			ClassModel committed = PARSER_CLASS_FILE.parse(committedBytes);
			cacheParsedMeta(loader, internalName, committed, true);
		} catch (Throwable t) {
			log.warn("热更新提交后刷新串行域守卫元数据缓存失败 class={}", internalName, t);
		}
	}

	private void cacheParsedMeta(ClassLoader loader, String internalName, ClassModel model, boolean forceRefresh) {
		ConcurrentHashMap<String, ClassMeta> cache = metaCache(loader);
		ClassMeta parsed = extractMeta(model);
		// 允许后续真实解析到的字节码元数据覆盖此前因资源缺失写入的 UNKNOWN_META 占位，
		// 或在热更新重定义（classBeingRedefined != null）时强制刷新旧元数据，并按需失效子类缓存
		boolean[] invalidateSubclassCache = new boolean[] { false };
		boolean[] clearAllSubclassCache = new boolean[] { false };
		cache.compute(internalName, (key, existing) -> {
			if (existing == null) {
				return parsed;
			}
			if (existing == UNKNOWN_META) {
				invalidateSubclassCache[0] = true;
				return parsed;
			}
			if (forceRefresh) {
				if (!java.util.Objects.equals(existing.superInternalName, parsed.superInternalName)) {
					clearAllSubclassCache[0] = true;
				}
				return parsed;
			}
			return existing;
		});
		if (clearAllSubclassCache[0]) {
			subclassCache(loader).clear();
			CLASS_FILE_BY_LOADER.remove(loader != null ? loader : BOOTSTRAP_SENTINEL);
		} else if (invalidateSubclassCache[0]) {
			subclassCache(loader).values().removeIf(Boolean.FALSE::equals);
		}
	}

	private static ClassMeta extractMeta(ClassModel model) {
		String superName = model.superclass().map(c -> c.asInternalName()).orElse(null);
		Set<String> fields = new HashSet<>();
		for (FieldModel field : model.fields()) {
			fields.add(field.fieldName().stringValue() + ":" + field.fieldType().stringValue());
		}
		return new ClassMeta(superName, fields);
	}

	private static ConcurrentHashMap<String, ClassMeta> metaCache(ClassLoader loader) {
		ClassLoader key = loader != null ? loader : BOOTSTRAP_SENTINEL;
		synchronized (META_CACHE_BY_LOADER) {
			return META_CACHE_BY_LOADER.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
		}
	}

	private static ConcurrentHashMap<String, Boolean> subclassCache(ClassLoader loader) {
		ClassLoader key = loader != null ? loader : BOOTSTRAP_SENTINEL;
		synchronized (SUBCLASS_CACHE_BY_LOADER) {
			return SUBCLASS_CACHE_BY_LOADER.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
		}
	}

	/**
	 * 轻量类字节码元数据，记录直接父类与当前类声明字段签名集合。
	 */
	private static final class ClassMeta {
		/** 直接父类内部名 */
		private final String superInternalName;
		/** 当前类声明字段签名（name:desc）集合 */
		private final Set<String> declaredFields;

		private ClassMeta(String superInternalName, Set<String> declaredFields) {
			this.superInternalName = superInternalName;
			this.declaredFields = declaredFields;
		}
	}

	/**
	 * 方法字节码转换器，拦截属于 {@code BasePlayerModule} 子类业务字段的 {@code PUTFIELD}/{@code GETFIELD}。
	 */
	private final class FieldGuardCodeTransform implements CodeTransform {
		/** 目标类加载器 */
		private final ClassLoader loader;
		/** 标记当前类是否发生实质织入 */
		private final boolean[] modified;
		/** 单方法内按 TypeKind 懒分配并复用的暂存局部槽位，避免大方法 maxLocals 线性膨胀 */
		private final Map<TypeKind, Integer> tempSlotsByKind = new EnumMap<>(TypeKind.class);
		/** 幂等防线：前一条有效字节码是否为本守卫的 beforeRead 调用 */
		private boolean prevWasBeforeRead;
		/** 幂等防线：前一条有效字节码是否为本守卫的 beforeWrite 调用 */
		private boolean prevWasBeforeWrite;
		/** 幂等防线：前两条有效字节码是否为 beforeWrite 紧接匹配暂存槽位的 loadLocal（PUTFIELD 织入序列） */
		private boolean prevWasBeforeWriteThenLoad;
		/** 幂等防线：PUTFIELD 织入序列起始 storeLocal 的局部槽位（用于校验后续 loadLocal 槽位一致） */
		private int pendingWriteTempSlot = -1;
		/** 幂等防线：当前处于 storeLocal -> dup -> ldc -> ldc -> beforeWrite 序列的步骤（0=无,1=store,2=dup,3=ldc1,4=ldc2,5=beforeWrite） */
		private int writeSeqStage;

		private FieldGuardCodeTransform(ClassLoader loader, boolean[] modified) {
			this.loader = loader;
			this.modified = modified;
		}

		@Override
		public void accept(CodeBuilder builder, CodeElement element) {
			if (!(element instanceof java.lang.classfile.Instruction)) {
				// 遇到跳转目标标签或异常捕获边界时重置前序指令状态，防止跨基本块误判幂等跳过
				if (element instanceof java.lang.classfile.instruction.LabelTarget
						|| element instanceof java.lang.classfile.instruction.ExceptionCatch) {
					prevWasBeforeRead = false;
					prevWasBeforeWrite = false;
					prevWasBeforeWriteThenLoad = false;
					pendingWriteTempSlot = -1;
					writeSeqStage = 0;
				}
				builder.with(element);
				return;
			}
			boolean alreadyGuardedRead = prevWasBeforeRead;
			boolean alreadyGuardedWrite = prevWasBeforeWriteThenLoad;
			updateGuardHistory(element);

			if (!(element instanceof FieldInstruction fieldInst)) {
				builder.with(element);
				return;
			}
			Opcode opcode = fieldInst.opcode();
			if (opcode != Opcode.PUTFIELD && opcode != Opcode.GETFIELD) {
				builder.with(element);
				return;
			}
			if ((opcode == Opcode.GETFIELD && alreadyGuardedRead)
					|| (opcode == Opcode.PUTFIELD && alreadyGuardedWrite)) {
				builder.with(element);
				return;
			}
			String fieldOwner = fieldInst.owner().asInternalName();
			if (!isBasePlayerModuleSubclass(loader, fieldOwner)) {
				builder.with(element);
				return;
			}
			String fieldName = fieldInst.name().stringValue();
			String fieldDesc = fieldInst.type().stringValue();
			String declaringClass = resolveDeclaringClass(loader, fieldOwner, fieldName, fieldDesc);
			// 基类框架字段（以及元数据缺失且命中基类 7 字段名时）一律跳过，避免拦截框架基础设施字段
			if (BASE_MODULE_INTERNAL.equals(declaringClass)
					|| (declaringClass == null && BASE_MODULE_FRAMEWORK_FIELDS.contains(fieldName))) {
				builder.with(element);
				return;
			}

			String ownerDisplay = fieldOwner.replace('/', '.');
			if (opcode == Opcode.PUTFIELD) {
				// 使用局部槽位暂存写入值，统一兼容 Category-1 与 Category-2（long/double）双槽位栈平衡
				TypeKind kind = TypeKind.fromDescriptor(fieldDesc).asLoadable();
				int valueSlot = tempSlotsByKind.computeIfAbsent(kind, builder::allocateLocal);
				builder.storeLocal(kind, valueSlot);
				builder.dup();
				builder.ldc(ownerDisplay);
				builder.ldc(fieldName);
				builder.invokestatic(GUARD_CLASS_DESC, "beforeWrite", GUARD_METHOD_DESC);
				builder.loadLocal(kind, valueSlot);
				builder.with(fieldInst);
			} else {
				builder.dup();
				builder.ldc(ownerDisplay);
				builder.ldc(fieldName);
				builder.invokestatic(GUARD_CLASS_DESC, "beforeRead", GUARD_METHOD_DESC);
				builder.with(fieldInst);
			}
			modified[0] = true;
		}

		private void updateGuardHistory(CodeElement element) {
			boolean nextBeforeRead = false;
			boolean nextBeforeWrite = false;
			boolean nextBeforeWriteThenLoad = false;
			int nextPendingWriteTempSlot = -1;
			int nextWriteSeqStage = 0;
			if (element instanceof java.lang.classfile.instruction.StoreInstruction storeInst) {
				nextPendingWriteTempSlot = storeInst.slot();
				nextWriteSeqStage = 1;
			} else if (writeSeqStage == 1
					&& element instanceof java.lang.classfile.instruction.StackInstruction stackInst
					&& stackInst.opcode() == Opcode.DUP) {
				nextPendingWriteTempSlot = pendingWriteTempSlot;
				nextWriteSeqStage = 2;
			} else if ((writeSeqStage == 2 || writeSeqStage == 3)
					&& element instanceof java.lang.classfile.instruction.ConstantInstruction) {
				nextPendingWriteTempSlot = pendingWriteTempSlot;
				nextWriteSeqStage = writeSeqStage + 1;
			} else if (element instanceof java.lang.classfile.instruction.InvokeInstruction invoke
					&& invoke.opcode() == Opcode.INVOKESTATIC
					&& GUARD_CLASS_INTERNAL.equals(invoke.owner().asInternalName())
					&& GUARD_METHOD_DESC.descriptorString().equals(invoke.type().stringValue())) {
				String mName = invoke.name().stringValue();
				nextBeforeRead = "beforeRead".equals(mName);
				if ("beforeWrite".equals(mName)) {
					nextBeforeWrite = true;
					if (writeSeqStage == 4 && pendingWriteTempSlot >= 0) {
						nextPendingWriteTempSlot = pendingWriteTempSlot;
						nextWriteSeqStage = 5;
					}
				}
			} else if (prevWasBeforeWrite && writeSeqStage == 5
					&& element instanceof java.lang.classfile.instruction.LoadInstruction loadInst
					&& loadInst.slot() == pendingWriteTempSlot) {
				nextBeforeWriteThenLoad = true;
			}
			prevWasBeforeRead = nextBeforeRead;
			prevWasBeforeWrite = nextBeforeWrite;
			prevWasBeforeWriteThenLoad = nextBeforeWriteThenLoad;
			pendingWriteTempSlot = nextPendingWriteTempSlot;
			writeSeqStage = nextWriteSeqStage;
		}
	}
}
