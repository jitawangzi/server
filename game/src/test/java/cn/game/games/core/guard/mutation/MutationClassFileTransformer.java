package cn.game.games.core.guard.mutation;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.DiscontinuedInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.guard.ModuleFieldAccessTransformer;

/**
 * 基于 JDK 25 {@code java.lang.classfile} 的两阶段内存热变异字节码转换器。
 * <p>
 * 阶段一（{@code DISCOVER}）：在 JVM 转换链的真实位置解析传入的 {@code classfileBuffer}，枚举全部有效变异点且不改动字节码；
 * 阶段二（{@code MUTATE}）：复用与枚举阶段完全同一套候选点判定函数，仅对当前激活的单个 {@link MutationPoint} 执行严格栈平衡替换，
 * 并在该变异方法入口与真实循环回跳头织入 {@link MutationExecutionWatchdog#checkDeadline()} 防死循环探针。
 * </p>
 */
public final class MutationClassFileTransformer implements ClassFileTransformer {

	private static final Logger log = LoggerFactory.getLogger(MutationClassFileTransformer.class);

	/** 只读字节码解析器 */
	private static final ClassFile PARSER_CF = ClassFile.of();
	/** 按类加载器缓存带层次解析器的 ClassFile，用于自动重算 StackMapTable */
	private static final Map<ClassLoader, ClassFile> WRITER_CF_BY_LOADER =
			Collections.synchronizedMap(new WeakHashMap<>());
	/** 按类加载器缓存 (internalName + "->" + baseInternalName) 纯字节码继承判定结果（零类加载风险，T2-03 / P2-2） */
	private static final Map<ClassLoader, Map<String, Boolean>> SUBCLASS_CACHE_BY_LOADER =
			Collections.synchronizedMap(new WeakHashMap<>());
	/** GoodsModule 抽象物品/货币基类内部名（覆盖 AbstractItemIdModule/AbstractItemNoStackModule/AbstractItemOnlyOneModule 等子类，P2-2） */
	private static final String GOODS_MODULE_INTERNAL = "cn/game/games/core/GoodsModule";
	/** DbEntity 独立表持久化实体接口内部名 */
	private static final String DB_ENTITY_INTERFACE_INTERNAL = "cn/game/games/cache/base/DbEntity";
	/** Bootstrap 类加载器缓存键哨兵 */
	private static final ClassLoader BOOTSTRAP_KEY = new ClassLoader(null) {
	};

	/** 看门狗类描述符 */
	private static final ClassDesc WATCHDOG_DESC =
			ClassDesc.of("cn.game.games.core.guard.mutation.MutationExecutionWatchdog");
	/** Collections 工具类描述符 */
	private static final ClassDesc COLLECTIONS_DESC = ClassDesc.of("java.util.Collections");
	/** Boolean 包装类描述符 */
	private static final ClassDesc BOOLEAN_BOX_DESC = ClassDesc.of("java.lang.Boolean");
	/** Integer 包装类描述符 */
	private static final ClassDesc INTEGER_BOX_DESC = ClassDesc.of("java.lang.Integer");
	/** Long 包装类描述符 */
	private static final ClassDesc LONG_BOX_DESC = ClassDesc.of("java.lang.Long");
	private static final MethodTypeDesc MTD_INTEGER_VALUE_OF = MethodTypeDesc.ofDescriptor("(I)Ljava/lang/Integer;");
	private static final MethodTypeDesc MTD_LONG_VALUE_OF = MethodTypeDesc.ofDescriptor("(J)Ljava/lang/Long;");
	/** Vert.x Future 描述符 */
	private static final ClassDesc VERTX_FUTURE_DESC = ClassDesc.of("io.vertx.core.Future");
	/** PaymentReply 异步支付应答类描述符 */
	private static final ClassDesc PAYMENT_REPLY_DESC =
			ClassDesc.of("cn.game.games.net.game.module.recharge.PaymentReply");
	/** Collections.emptyList/emptyMap/emptySet 描述符 */
	private static final MethodTypeDesc MTD_EMPTY_LIST = MethodTypeDesc.ofDescriptor("()Ljava/util/List;");
	private static final MethodTypeDesc MTD_EMPTY_MAP = MethodTypeDesc.ofDescriptor("()Ljava/util/Map;");
	private static final MethodTypeDesc MTD_EMPTY_SET = MethodTypeDesc.ofDescriptor("()Ljava/util/Set;");
	/** Future.succeededFuture(Object) 描述符 */
	private static final MethodTypeDesc MTD_SUCCEEDED_FUTURE =
			MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)Lio/vertx/core/Future;");
	/** PaymentReply.send(Message) 描述符 */
	private static final MethodTypeDesc MTD_PAYMENT_REPLY_SEND =
			MethodTypeDesc.ofDescriptor("(Lcom/google/protobuf/Message;)V");

	/** 转换器运行模式 */
	private enum Mode {
		IDLE,
		DISCOVER,
		MUTATE
	}

	/** 当前运行模式 */
	private volatile Mode mode = Mode.IDLE;
	/** 当前发现阶段锁定的目标类内部名 */
	private volatile String discoverInternalName;
	/** 防止同一次发现窗口因重转换回调重复枚举同一类变异点 */
	private final AtomicBoolean discoveredInCurrentWindow = new AtomicBoolean(false);
	/** 当前目标类所属类加载器 */
	private volatile ClassLoader targetClassLoader;
	/** 当前目标类及其 BasePlayerModule 继承链（不含 BasePlayerModule 基类本身）内部名集合，用于 PUTFIELD 精准限定模块归属 */
	private volatile Set<String> targetModuleOwnerInternals = Collections.emptySet();
	/** 可选的方法名白名单过滤（为空表示扫描类中全部合规业务方法） */
	private volatile Set<String> allowedMethodNames = Collections.emptySet();
	/** 可选的启用算子集合 */
	private volatile Set<MutationOperator> enabledOperators = Set.of(MutationOperator.values());
	/** 发现阶段收集到的有序变异点列表 */
	private final List<MutationPoint> discoveredPoints = Collections.synchronizedList(new ArrayList<>());
	/** 变异阶段当前激活的唯一变异点 */
	private volatile MutationPoint activeMutant;
	/** 标记当前激活变异点是否在最近一次 retransformClasses 中真实命中并写入字节码 */
	private final AtomicBoolean activeMutantApplied = new AtomicBoolean(false);
	/** 会话级全局单调递增变异序号（避免不同包下同名目标类产生重复 mutantId） */
	private final AtomicInteger sessionMutantSeq = new AtomicInteger(1);
	/** 转换期捕获到的内部异常（用于 Fail-Closed 诊断） */
	private volatile Throwable lastTransformError;

	/**
	 * 切换至变异点枚举发现模式。
	 *
	 * @param targetClass 待分析目标类
	 * @param methodFilter 方法名白名单（为空或空集时不限方法）
	 * @param operators 启用的变异算子集合
	 */
	public void beginDiscovery(
			Class<?> targetClass,
			Set<String> methodFilter,
			Set<MutationOperator> operators) {
		this.discoveredPoints.clear();
		this.discoveredInCurrentWindow.set(false);
		this.activeMutant = null;
		this.activeMutantApplied.set(false);
		this.lastTransformError = null;
		this.discoverInternalName = targetClass.getName().replace('.', '/');
		this.targetClassLoader = targetClass.getClassLoader();
		this.targetModuleOwnerInternals = collectModuleOwnerInternals(targetClass);
		this.allowedMethodNames = (methodFilter == null || methodFilter.isEmpty())
				? Collections.emptySet()
				: Set.copyOf(methodFilter);
		this.enabledOperators = (operators == null || operators.isEmpty())
				? Set.of(MutationOperator.values())
				: Set.copyOf(operators);
		this.mode = Mode.DISCOVER;
	}

	/**
	 * 获取最近一次发现阶段采集到的全部不可变变异点清单。
	 *
	 * @return 变异点列表
	 */
	public List<MutationPoint> getDiscoveredPoints() {
		synchronized (discoveredPoints) {
			return List.copyOf(discoveredPoints);
		}
	}

	/**
	 * 激活单个待测变异点，准备接受 {@code retransformClasses} 重织。
	 *
	 * @param targetClass 目标类对象
	 * @param point 待激活变异点
	 */
	public void activateMutant(Class<?> targetClass, MutationPoint point) {
		this.activeMutantApplied.set(false);
		this.lastTransformError = null;
		this.targetClassLoader = targetClass.getClassLoader();
		this.targetModuleOwnerInternals = collectModuleOwnerInternals(targetClass);
		this.activeMutant = point;
		this.mode = Mode.MUTATE;
	}

	private static Set<String> collectModuleOwnerInternals(Class<?> targetClass) {
		if (!BasePlayerModule.class.isAssignableFrom(targetClass) || BasePlayerModule.class.equals(targetClass)) {
			return Collections.emptySet();
		}
		Set<String> owners = new HashSet<>();
		for (Class<?> c = targetClass; c != null && !BasePlayerModule.class.equals(c) && !Object.class.equals(c); c = c.getSuperclass()) {
			owners.add(c.getName().replace('.', '/'));
		}
		return Set.copyOf(owners);
	}

	/**
	 * 清空激活状态并切回空闲旁路模式，使后续 {@code retransformClasses} 还原原始字节码。
	 */
	public void clearToIdle() {
		this.mode = Mode.IDLE;
		this.activeMutant = null;
		this.discoverInternalName = null;
		this.discoveredInCurrentWindow.set(false);
		this.activeMutantApplied.set(false);
	}

	/**
	 * 判断当前激活的变异点是否已成功应用到新字节码。
	 *
	 * @return true 表示已成功替换目标指令
	 */
	public boolean isActiveMutantApplied() {
		return activeMutantApplied.get();
	}

	/**
	 * 获取最近一次字节码转换内部发生的异常（若无则返回 null）。
	 *
	 * @return 异常实例或 null
	 */
	public Throwable getLastTransformError() {
		return lastTransformError;
	}

	@Override
	public byte[] transform(
			ClassLoader loader,
			String className,
			Class<?> classBeingRedefined,
			ProtectionDomain protectionDomain,
			byte[] classfileBuffer) {
		if (HotUpdateInstrumentationBridge.isCapturingRawBytecode(classBeingRedefined)) {
			return null;
		}
		Mode currentMode = this.mode;
		if (currentMode == Mode.IDLE || className == null || classfileBuffer == null || classfileBuffer.length == 0) {
			return null;
		}
		if (loader != this.targetClassLoader) {
			return null;
		}
		try {
			if (currentMode == Mode.DISCOVER) {
				if (!className.equals(this.discoverInternalName)) {
					return null;
				}
				if (discoveredInCurrentWindow.compareAndSet(false, true)) {
					discoverInClass(loader, className, classfileBuffer);
				}
				return null;
			}
			MutationPoint mutant = this.activeMutant;
			if (currentMode == Mode.MUTATE && mutant != null && className.equals(mutant.targetInternalName())) {
				return mutateSinglePointInClass(loader, classfileBuffer, mutant);
			}
			return null;
		} catch (Throwable t) {
			this.lastTransformError = t;
			log.error("字节码热变异转换失败 class={} mode={}", className, currentMode, t);
			return null;
		}
	}

	private void discoverInClass(ClassLoader loader, String internalName, byte[] classfileBuffer) {
		ClassModel model = PARSER_CF.parse(classfileBuffer);
		boolean isRecord = model.superclass()
				.map(sc -> "java/lang/Record".equals(sc.asInternalName()))
				.orElse(false);
		boolean isEnum = (model.flags().flagsMask() & ClassFile.ACC_ENUM) != 0;
		String dotClassName = internalName.replace('/', '.');
		String simpleClassName = extractSimpleName(internalName);

		for (MethodModel method : model.methods()) {
			if (!isEligibleMethod(method, isRecord, isEnum)) {
				continue;
			}
			Optional<CodeModel> codeOpt = method.code();
			if (codeOpt.isEmpty()) {
				continue;
			}
			List<CodeElement> elements = codeOpt.get().elementList();
			String methodName = method.methodName().stringValue();
			String methodDesc = method.methodType().stringValue();
			if (isTrivialFieldAccessor(methodDesc, elements)) {
				continue;
			}
			int currentLine = -1;
			int candidateOrdinal = 0;

			for (int i = 0; i < elements.size(); i++) {
				CodeElement elem = elements.get(i);
				if (elem instanceof LineNumber ln) {
					currentLine = ln.line();
					continue;
				}
				List<CandidateMutation> candidates = classifyCandidates(
						loader, internalName, methodName, methodDesc, elements, i, targetModuleOwnerInternals);
				for (CandidateMutation cand : candidates) {
					int thisOrdinal = candidateOrdinal++;
					if (!enabledOperators.contains(cand.operator)) {
						continue;
					}
					String mutantId = String.format(
							Locale.ROOT,
							"M%03d:%s:%s#%s@L%d#%d",
							sessionMutantSeq.getAndIncrement(),
							cand.operator.name(),
							simpleClassName,
							methodName,
							currentLine,
							thisOrdinal);
					String hint = cand.operator.buildBlindSpotHint(simpleClassName, methodName, currentLine);
					discoveredPoints.add(new MutationPoint(
							mutantId,
							dotClassName,
							internalName,
							methodName,
							methodDesc,
							currentLine,
							cand.operator,
							thisOrdinal,
							cand.originalSummary,
							cand.mutatedSummary,
							hint));
				}
			}
		}
	}

	private byte[] mutateSinglePointInClass(
			ClassLoader loader,
			byte[] classfileBuffer,
			MutationPoint mutant) {
		ClassModel model = PARSER_CF.parse(classfileBuffer);
		boolean isRecord = model.superclass()
				.map(sc -> "java/lang/Record".equals(sc.asInternalName()))
				.orElse(false);
		boolean isEnum = (model.flags().flagsMask() & ClassFile.ACC_ENUM) != 0;

		// T2-04: 目标方法织入单点变异与看门狗，同目标类内其他非构造/非抽象兄弟方法（即使不在 allowedMethodNames 中）同步织入轻量看门狗
		ClassTransform transform = (classBuilder, classElement) -> {
			if (classElement instanceof MethodModel method && isWatchdogEligibleMethod(method, isRecord, isEnum)) {
				boolean isTargetMethod = isEligibleMethod(method, isRecord, isEnum)
						&& method.methodName().stringValue().equals(mutant.methodName())
						&& method.methodType().stringValue().equals(mutant.methodDescriptor());
				classBuilder.transformMethod(method, (methodBuilder, methodElement) -> {
					if (methodElement instanceof CodeModel codeModel) {
						List<CodeElement> elements = codeModel.elementList();
						Set<Label> backwardLoopHeaders = findBackwardLoopHeaderLabels(elements);
						if (isTargetMethod) {
							methodBuilder.transformCode(codeModel, new SingleMutantCodeTransform(
									loader,
									mutant,
									elements,
									backwardLoopHeaders,
									targetModuleOwnerInternals));
						} else {
							methodBuilder.transformCode(codeModel, new WatchdogOnlyCodeTransform(backwardLoopHeaders));
						}
					} else {
						methodBuilder.with(methodElement);
					}
				});
			} else {
				classBuilder.with(classElement);
			}
		};
		byte[] mutatedBytes = writerClassFileFor(loader).transformClass(model, transform);
		return activeMutantApplied.get() ? mutatedBytes : null;
	}

	/**
	 * 识别方法字节码中所有回跳（循环头）目标标签。
	 * 根据 JVMS §4.10.2.4，合法 Java 字节码在回跳目标处绝不存在未初始化（uninitialized）对象引用，
	 * 在此处织入无参无返回值的静态看门狗检查 100% 满足栈帧校验器约束。
	 */
	private static Set<Label> findBackwardLoopHeaderLabels(List<CodeElement> elements) {
		Set<Label> seenLabels = new HashSet<>();
		Set<Label> backwardHeaders = new HashSet<>();
		for (CodeElement elem : elements) {
			if (elem instanceof LabelTarget lt) {
				seenLabels.add(lt.label());
			} else if (elem instanceof BranchInstruction bi) {
				if (seenLabels.contains(bi.target())) {
					backwardHeaders.add(bi.target());
				}
			} else if (elem instanceof java.lang.classfile.instruction.TableSwitchInstruction tsi) {
				if (seenLabels.contains(tsi.defaultTarget())) {
					backwardHeaders.add(tsi.defaultTarget());
				}
				for (java.lang.classfile.instruction.SwitchCase sc : tsi.cases()) {
					if (seenLabels.contains(sc.target())) {
						backwardHeaders.add(sc.target());
					}
				}
			} else if (elem instanceof java.lang.classfile.instruction.LookupSwitchInstruction lsi) {
				if (seenLabels.contains(lsi.defaultTarget())) {
					backwardHeaders.add(lsi.defaultTarget());
				}
				for (java.lang.classfile.instruction.SwitchCase sc : lsi.cases()) {
					if (seenLabels.contains(sc.target())) {
						backwardHeaders.add(sc.target());
					}
				}
			} else if (elem instanceof DiscontinuedInstruction.JsrInstruction) {
				// 现代 JDK 25 类文件不使用 JSR，忽略即可
			}
		}
		return backwardHeaders;
	}

	private boolean isWatchdogEligibleMethod(MethodModel method, boolean isRecord, boolean isEnum) {
		String name = method.methodName().stringValue();
		if ("<clinit>".equals(name) || "<init>".equals(name)) {
			return false;
		}
		int flags = method.flags().flagsMask();
		if ((flags & (ClassFile.ACC_ABSTRACT | ClassFile.ACC_NATIVE | ClassFile.ACC_BRIDGE)) != 0) {
			return false;
		}
		if ((flags & ClassFile.ACC_SYNTHETIC) != 0 && !name.startsWith("lambda$")) {
			return false;
		}
		if (name.startsWith("$jacoco") || "toString".equals(name) || "hashCode".equals(name)) {
			return false;
		}
		if (isRecord && ("equals".equals(name) || "toString".equals(name) || "hashCode".equals(name))) {
			return false;
		}
		if (isEnum && ("values".equals(name) || "valueOf".equals(name) || "$values".equals(name))) {
			return false;
		}
		return true;
	}

	private boolean isEligibleMethod(MethodModel method, boolean isRecord, boolean isEnum) {
		if (!isWatchdogEligibleMethod(method, isRecord, isEnum)) {
			return false;
		}
		String name = method.methodName().stringValue();
		if (!allowedMethodNames.isEmpty()
				&& !allowedMethodNames.contains(name)
				&& !matchesAllowedLambdaOwner(name, allowedMethodNames)) {
			return false;
		}
		return true;
	}

	/**
	 * 匹配由白名单方法生成的合成 Lambda 体（例如 {@code sell} 内的异步回调 {@code lambda$sell$0}），
	 * 避免启用 {@code allowedTargetMethods} 时静默漏掉 Vert.x {@code onSuccess}/{@code onFailure} 回调内的核心发奖与写库变异点（P2-5）。
	 */
	private static boolean matchesAllowedLambdaOwner(String methodName, Set<String> allowedNames) {
		if (!methodName.startsWith("lambda$")) {
			return false;
		}
		int secondDollar = methodName.indexOf('$', "lambda$".length());
		if (secondDollar <= "lambda$".length()) {
			return false;
		}
		String ownerMethod = methodName.substring("lambda$".length(), secondDollar);
		return allowedNames.contains(ownerMethod);
	}

	/**
	 * 严格过滤无参纯单字段读取 Getter（仅允许 {@code ()*} 无参签名且指令为 {@code [ALOAD_0,] GETFIELD/GETSTATIC, *RETURN}
	 * 及第一阶段守卫织入的 {@code dup; ldc ownerDisplay; ldc fieldName; invokestatic beforeRead} 序列），
	 * 绝不误跳带参方法（如 {@code isAllowed(int id)}）或短纯业务方法（如 {@code add(a, b)} / {@code feeRate()}）。
	 */
	private static boolean isTrivialFieldAccessor(String methodDesc, List<CodeElement> elements) {
		if (methodDesc == null || !methodDesc.startsWith("()")) {
			return false;
		}
		List<java.lang.classfile.Instruction> insts = new ArrayList<>();
		for (CodeElement elem : elements) {
			if (elem instanceof java.lang.classfile.Instruction inst) {
				insts.add(inst);
			}
		}
		int fieldReadCount = 0;
		int returnCount = 0;
		for (int i = 0; i < insts.size(); i++) {
			java.lang.classfile.Instruction inst = insts.get(i);
			// 精准跳过第一阶段 ModuleFieldAccessTransformer 织入的 [ldc ownerDisplay, ldc fieldName, invokestatic beforeRead] 三指令序列
			if (i + 2 < insts.size()
					&& inst instanceof java.lang.classfile.instruction.ConstantInstruction
					&& insts.get(i + 1) instanceof java.lang.classfile.instruction.ConstantInstruction
					&& insts.get(i + 2) instanceof InvokeInstruction inv
					&& isFrameworkGuardOrLoggerOwner(inv.owner().asInternalName())) {
				i += 2;
				continue;
			}
			if (inst instanceof InvokeInstruction inv) {
				if (isFrameworkGuardOrLoggerOwner(inv.owner().asInternalName())) {
					continue;
				}
				return false;
			}
			if (inst instanceof FieldInstruction fi
					&& (fi.opcode() == Opcode.GETFIELD || fi.opcode() == Opcode.GETSTATIC)) {
				fieldReadCount++;
				continue;
			}
			if (inst instanceof ReturnInstruction ri && ri.opcode() != Opcode.RETURN) {
				returnCount++;
				continue;
			}
			if (inst instanceof LoadInstruction li && li.typeKind() == TypeKind.REFERENCE && li.slot() == 0) {
				continue;
			}
			if (inst instanceof StackInstruction si && si.opcode() == Opcode.DUP) {
				continue;
			}
			return false;
		}
		return fieldReadCount == 1 && returnCount == 1;
	}

	/**
	 * 单条字节码元素候选变异分类器（发现阶段与织入阶段严格共用同一逻辑，保证序号 100% 对齐）。
	 */
	private static List<CandidateMutation> classifyCandidates(
			ClassLoader loader,
			String classInternalName,
			String methodName,
			String methodDesc,
			List<CodeElement> elements,
			int index,
			Set<String> targetModuleOwnerInternals) {
		CodeElement elem = elements.get(index);

		if (elem instanceof BranchInstruction bi) {
			if (isCompilerAssertionOrLogGuardBranch(elements, index)) {
				return Collections.emptyList();
			}
			List<CandidateMutation> list = new ArrayList<>(2);
			Opcode boundaryFlip = flipConditionalBoundary(bi.opcode());
			if (boundaryFlip != null) {
				list.add(new CandidateMutation(
						MutationOperator.CONDITIONALS_BOUNDARY,
						bi.opcode().name(),
						boundaryFlip.name(),
						builder -> builder.branch(boundaryFlip, bi.target())));
			}
			Opcode negated = negateConditional(bi.opcode());
			if (negated != null) {
				list.add(new CandidateMutation(
						MutationOperator.NEGATE_CONDITIONALS,
						bi.opcode().name(),
						negated.name(),
						builder -> builder.branch(negated, bi.target())));
			}
			return list;
		}

		if (elem instanceof OperatorInstruction oi) {
			Opcode mutatedOp = mutateMathOperator(oi.opcode());
			if (mutatedOp != null) {
				return List.of(new CandidateMutation(
						MutationOperator.MATH_AND_INCREMENTS,
						oi.opcode().name(),
						mutatedOp.name(),
						builder -> builder.with(OperatorInstruction.of(mutatedOp))));
			}
			return Collections.emptyList();
		}

		if (elem instanceof IncrementInstruction inc) {
			if (inc.constant() != 0) {
				int flipped = -inc.constant();
				return List.of(new CandidateMutation(
						MutationOperator.MATH_AND_INCREMENTS,
						"IINC(slot=" + inc.slot() + ",delta=" + inc.constant() + ")",
						"IINC(slot=" + inc.slot() + ",delta=" + flipped + ")",
						builder -> builder.iinc(inc.slot(), flipped)));
			}
			return Collections.emptyList();
		}

		if (elem instanceof InvokeInstruction inv) {
			String owner = inv.owner().asInternalName();
			String name = inv.name().stringValue();
			String desc = inv.type().stringValue();
			if (isFrameworkGuardOrLoggerOwner(owner)) {
				return Collections.emptyList();
			}
			if (isCostDeductionCall(loader, owner, name)) {
				return List.of(new CandidateMutation(
						MutationOperator.GAME_COST_DEDUCTION_REMOVAL,
						"INVOKE " + extractSimpleName(owner) + "." + name + desc,
						"ELIDE_COST_DEDUCTION",
						builder -> emitElidedInvocation(builder, inv, true)));
			}
			if (isRewardGrantCall(loader, owner, name)) {
				return List.of(new CandidateMutation(
						MutationOperator.GAME_REWARD_GRANT_REMOVAL,
						"INVOKE " + extractSimpleName(owner) + "." + name + desc,
						"ELIDE_REWARD_GRANT",
						builder -> emitElidedInvocation(builder, inv, false)));
			}
			if (isGuardFailCall(owner, name, desc)) {
				return List.of(new CandidateMutation(
						MutationOperator.GAME_GUARD_FAIL_REMOVAL,
						"INVOKE Player.fail" + desc,
						"ELIDE_PLAYER_FAIL_GUARD",
						builder -> emitElidedInvocation(builder, inv, false)));
			}
			if (isPaymentReplyFailCall(classInternalName, owner, name, desc)) {
				return List.of(new CandidateMutation(
						MutationOperator.GAME_GUARD_FAIL_REMOVAL,
						"INVOKE PaymentReply.fail(response,failure,fallback)",
						"NEUTRALIZE_PAYMENT_REPLY_FAIL_TO_SUCCESS_SEND",
						builder -> {
							builder.pop();
							builder.pop();
							builder.invokevirtual(PAYMENT_REPLY_DESC, "send", MTD_PAYMENT_REPLY_SEND);
						}));
			}
			if (isClientErrorProtocolSend(classInternalName, owner, name, desc)
					&& !isPrecedingIntConstantZero(elements, index)) {
				return List.of(new CandidateMutation(
						MutationOperator.GAME_GUARD_FAIL_REMOVAL,
						"INVOKE " + extractSimpleName(owner) + "." + name + "(msg,errorCode)",
						"NEUTRALIZE_SEND_PROTOCOL_ERROR_CODE_TO_ZERO",
						builder -> {
							builder.pop();
							builder.iconst_0();
							builder.with(inv);
						}));
			}
			if (isPersistenceOrCycleResetCall(elements, index, owner, name, desc)) {
				String nextCastInternal = peekNextCheckcastInternalName(elements, index);
				return List.of(new CandidateMutation(
						MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL,
						"INVOKE " + extractSimpleName(owner) + "." + name + desc,
						"ELIDE_PERSISTENCE_OR_RESET",
						builder -> emitElidedInvocation(builder, inv, false, nextCastInternal)));
			}
			return Collections.emptyList();
		}

		if (elem instanceof FieldInstruction fi && fi.opcode() == Opcode.PUTFIELD) {
			String fieldName = fi.name().stringValue();
			String fieldOwner = fi.owner().asInternalName();
			boolean isModuleOwner = targetModuleOwnerInternals.contains(fieldOwner)
					|| isBasePlayerModuleSubclass(loader, fieldOwner);
			boolean isDbEntityOwner = !isModuleOwner && isDbEntityImplementor(loader, fieldOwner);
			if ((isModuleOwner || isDbEntityOwner)
					&& !fieldName.contains("$")
					&& !ModuleFieldAccessTransformer.BASE_MODULE_FRAMEWORK_FIELDS.contains(fieldName)
					&& !ModuleFieldAccessTransformer.BASE_MODULE_INTERNAL.equals(fieldOwner)) {
				String fieldDesc = fi.type().stringValue();
				return List.of(new CandidateMutation(
						MutationOperator.GAME_PERSISTENCE_AND_RESET_REMOVAL,
						"PUTFIELD " + extractSimpleName(fi.owner().asInternalName()) + "." + fieldName,
						"ELIDE_MODULE_FIELD_WRITE(" + fieldName + ")",
						builder -> {
							if (TypeKind.fromDescriptor(fieldDesc).slotSize() == 2) {
								builder.pop2();
							} else {
								builder.pop();
							}
							builder.pop();
						}));
			}
			return Collections.emptyList();
		}

		if (elem instanceof ReturnInstruction ri && !"compareTo".equals(methodName)) {
			if (isUnreachableReturnAfterGuardFail(elements, index)) {
				return Collections.emptyList();
			}
			String retDesc = MethodTypeDesc.ofDescriptor(methodDesc).returnType().descriptorString();
			if ("Z".equals(retDesc) && ri.opcode() == Opcode.IRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"IRETURN(boolean)",
						"IXOR_1_IRETURN(!boolean)",
						builder -> {
							builder.iconst_1();
							builder.ixor();
							builder.ireturn();
						}));
			}
			if ("I".equals(retDesc) && ri.opcode() == Opcode.IRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"IRETURN(int)",
						"IADD_1_IRETURN(int+1)",
						builder -> {
							builder.iconst_1();
							builder.iadd();
							builder.ireturn();
						}));
			}
			if ("J".equals(retDesc) && ri.opcode() == Opcode.LRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"LRETURN(long)",
						"LADD_1_LRETURN(long+1L)",
						builder -> {
							builder.lconst_1();
							builder.ladd();
							builder.lreturn();
						}));
			}
			if ("F".equals(retDesc) && ri.opcode() == Opcode.FRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"FRETURN(float)",
						"FLOAT_ZERO_TO_ONE_ELSE_NEGATE(x==0?1f:-x)",
						builder -> {
							Label negateLabel = builder.newLabel();
							builder.dup();
							builder.fconst_0();
							builder.fcmpl();
							builder.ifne(negateLabel);
							builder.pop();
							builder.fconst_1();
							builder.freturn();
							builder.labelBinding(negateLabel);
							builder.fneg();
							builder.freturn();
						}));
			}
			if ("D".equals(retDesc) && ri.opcode() == Opcode.DRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"DRETURN(double)",
						"DOUBLE_ZERO_TO_ONE_ELSE_NEGATE(x==0?1d:-x)",
						builder -> {
							Label negateLabel = builder.newLabel();
							builder.dup2();
							builder.dconst_0();
							builder.dcmpl();
							builder.ifne(negateLabel);
							builder.pop2();
							builder.dconst_1();
							builder.dreturn();
							builder.labelBinding(negateLabel);
							builder.dneg();
							builder.dreturn();
						}));
			}
			if ("B".equals(retDesc) && ri.opcode() == Opcode.IRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"IRETURN(byte)",
						"IADD_1_I2B_IRETURN((byte)(val+1))",
						builder -> {
							builder.iconst_1();
							builder.iadd();
							builder.i2b();
							builder.ireturn();
						}));
			}
			if ("S".equals(retDesc) && ri.opcode() == Opcode.IRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"IRETURN(short)",
						"IADD_1_I2S_IRETURN((short)(val+1))",
						builder -> {
							builder.iconst_1();
							builder.iadd();
							builder.i2s();
							builder.ireturn();
						}));
			}
			if ("C".equals(retDesc) && ri.opcode() == Opcode.IRETURN) {
				return List.of(new CandidateMutation(
						MutationOperator.RETURN_VALUES,
						"IRETURN(char)",
						"IADD_1_I2C_IRETURN((char)(val+1))",
						builder -> {
							builder.iconst_1();
							builder.iadd();
							builder.i2c();
							builder.ireturn();
						}));
			}
		}

		return Collections.emptyList();
	}

	/**
	 * 过滤编译器合成的 {@code $assertionsDisabled} 分支与日志开关（{@code log.isDebugEnabled()}）分支，
	 * 消除无业务意义的等价变异噪音。
	 */
	private static boolean isCompilerAssertionOrLogGuardBranch(List<CodeElement> elements, int branchIdx) {
		for (int k = branchIdx - 1; k >= 0 && k >= branchIdx - 3; k--) {
			CodeElement prev = elements.get(k);
			if (prev instanceof LineNumber || prev instanceof LabelTarget) {
				continue;
			}
			if (prev instanceof FieldInstruction fi
					&& fi.opcode() == Opcode.GETSTATIC
					&& "$assertionsDisabled".equals(fi.name().stringValue())) {
				return true;
			}
			if (prev instanceof InvokeInstruction inv) {
				String owner = inv.owner().asInternalName();
				String name = inv.name().stringValue();
				if ((owner.startsWith("org/slf4j/") || owner.startsWith("org/apache/logging/"))
						&& name.startsWith("is") && name.endsWith("Enabled")) {
					return true;
				}
			}
			break;
		}
		return false;
	}

	private static boolean isFrameworkGuardOrLoggerOwner(String owner) {
		// 显式排除测试域 mutation/cleanroom 自身样本夹具及 stateful 双样本夹具，避免前缀误伤周期重置变异点，同时保持 stateful 引擎基础设施受保护
		if (owner.startsWith("cn/game/games/core/guard/mutation/")
				|| owner.startsWith("cn/game/games/core/guard/cleanroom/")
				|| "cn/game/games/core/guard/stateful/SampleStatefulGiftModule".equals(owner)
				|| "cn/game/games/core/guard/stateful/BuggyStatefulGiftModule".equals(owner)) {
			return false;
		}
		return owner.startsWith("cn/game/core/guard/")
				|| owner.startsWith("cn/game/games/core/guard/")
				|| owner.startsWith("org/slf4j/")
				|| owner.startsWith("org/apache/logging/");
	}

	/**
	 * 判断返回指令是否为紧跟在无条件抛异常守卫（如 {@code player.fail(ErrorMsgEnum.xxx)}）之后的编译器占位死代码（如 {@code return 0;}）。
	 * 若两者之间仅间隔常量压栈与调试伪指令，且中间没有任何控制流跳转或异常处理器目标标签，则该返回指令物理不可达，属于等价死代码变异，必须跳过。
	 */
	private static boolean isUnreachableReturnAfterGuardFail(List<CodeElement> elements, int returnIdx) {
		Set<Label> interveningLabels = null;
		for (int k = returnIdx - 1; k >= 0; k--) {
			CodeElement prev = elements.get(k);
			if (prev instanceof LabelTarget lt) {
				if (interveningLabels == null) {
					interveningLabels = new HashSet<>(4);
				}
				interveningLabels.add(lt.label());
				continue;
			}
			if (!(prev instanceof java.lang.classfile.Instruction)) {
				continue;
			}
			if (prev instanceof java.lang.classfile.instruction.ConstantInstruction) {
				continue;
			}
			if (prev instanceof InvokeInstruction inv
					&& isGuardFailCall(inv.owner().asInternalName(), inv.name().stringValue(), inv.type().stringValue())) {
				return interveningLabels == null || !isAnyControlFlowTarget(elements, interveningLabels);
			}
			return false;
		}
		return false;
	}

	private static boolean isAnyControlFlowTarget(List<CodeElement> elements, Set<Label> labels) {
		for (CodeElement elem : elements) {
			if (elem instanceof BranchInstruction bi && labels.contains(bi.target())) {
				return true;
			}
			if (elem instanceof java.lang.classfile.instruction.ExceptionCatch ec && labels.contains(ec.handler())) {
				return true;
			}
			if (elem instanceof java.lang.classfile.instruction.LookupSwitchInstruction lsi) {
				if (labels.contains(lsi.defaultTarget())) {
					return true;
				}
				for (java.lang.classfile.instruction.SwitchCase sc : lsi.cases()) {
					if (labels.contains(sc.target())) {
						return true;
					}
				}
			}
			if (elem instanceof java.lang.classfile.instruction.TableSwitchInstruction tsi) {
				if (labels.contains(tsi.defaultTarget())) {
					return true;
				}
				for (java.lang.classfile.instruction.SwitchCase sc : tsi.cases()) {
					if (labels.contains(sc.target())) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean isCostDeductionCall(ClassLoader loader, String owner, String name) {
		if ("cn/game/games/net/game/helper/PlayerHelper".equals(owner) && name.startsWith("delResources")) {
			return true;
		}
		if ("cn/game/games/cache/entity/Player".equals(owner) && "pay".equals(name)) {
			return true;
		}
		if (("del".equals(name) || "delItem".equals(name))
				&& (owner.endsWith("GoodsModule")
						|| owner.endsWith("CurrencyModule")
						|| owner.endsWith("ItemModule")
						|| isSubclassOf(loader, owner, GOODS_MODULE_INTERNAL))) {
			return true;
		}
		return (owner.endsWith("Module") || owner.endsWith("Helper"))
				&& ("deductCost".equals(name) || "consumeCost".equals(name) || "delResources".equals(name));
	}

	private static boolean isRewardGrantCall(ClassLoader loader, String owner, String name) {
		if ("cn/game/games/net/game/helper/PlayerHelper".equals(owner)
				&& (name.startsWith("addResources") || "addReward".equals(name) || "addGoods".equals(name))) {
			return true;
		}
		return ("addReward".equals(name) || "add".equals(name))
				&& (owner.endsWith("GoodsModule")
						|| owner.endsWith("CurrencyModule")
						|| owner.endsWith("ItemModule")
						|| isSubclassOf(loader, owner, GOODS_MODULE_INTERNAL));
	}

	private static boolean isGuardFailCall(String owner, String name, String desc) {
		return ("cn/game/games/cache/entity/Player".equals(owner)
				|| owner.endsWith("Handler")
				|| owner.endsWith("Module")
				|| owner.endsWith("Service"))
				&& "fail".equals(name)
				&& desc.endsWith(")V")
				&& desc.contains("ErrorMsgEnum");
	}

	private static boolean isPaymentReplyFailCall(String callerClass, String owner, String name, String desc) {
		return !"cn/game/games/net/game/module/recharge/PaymentReply".equals(callerClass)
				&& "cn/game/games/net/game/module/recharge/PaymentReply".equals(owner)
				&& "fail".equals(name)
				&& "(Lcom/google/protobuf/Message;Ljava/lang/Throwable;I)V".equals(desc);
	}

	private static boolean isClientErrorProtocolSend(String callerClass, String owner, String name, String desc) {
		if ("cn/game/core/net/client/NetClient".equals(callerClass)
				|| "cn/game/core/net/client/AbstractNetClient".equals(callerClass)
				|| "cn/game/games/net/client/GameClient".equals(callerClass)
				|| "cn/game/games/net/client/GameGateClient".equals(callerClass)
				|| "cn/game/games/net/client/GateClient".equals(callerClass)
				|| "cn/game/games/net/game/module/recharge/PaymentReply".equals(callerClass)) {
			return false;
		}
		if ("cn/game/games/net/game/module/recharge/PaymentReply".equals(owner)
				&& "send".equals(name)
				&& "(Lcom/google/protobuf/Message;I)V".equals(desc)) {
			return true;
		}
		return ("cn/game/core/net/client/NetClient".equals(owner)
				|| "cn/game/core/net/client/AbstractNetClient".equals(owner)
				|| "cn/game/games/net/client/GameClient".equals(owner)
				|| "cn/game/games/net/client/GameGateClient".equals(owner)
				|| "cn/game/games/net/client/GateClient".equals(owner))
				&& "sendProtocol".equals(name)
				&& "(Ljava/lang/Object;I)V".equals(desc);
	}

	/**
	 * 检查紧邻方法调用前的整型压栈指令是否为无控制流汇流的字面量 {@code 0}（{@code ICONST_0}/{@code BIPUSH 0}/{@code SIPUSH 0}/{@code LDC 0}），
	 * 避免对本就传错误码 {@code 0} 的成功回包生成不可击杀的等价 {@code CRITICAL} 变异体；
	 * 若调用与常量 {@code 0} 之间经过任何跳转/分支/异常汇流目标标签（如三目表达式 {@code cond ? errCode : 0}），
	 * 立即返回 {@code false} 以防静默漏扫真实错误码回包（T2-01）。
	 */
	private static boolean isPrecedingIntConstantZero(List<CodeElement> elements, int invokeIdx) {
		Set<Label> interveningLabels = null;
		for (int k = invokeIdx - 1; k >= 0; k--) {
			CodeElement prev = elements.get(k);
			if (prev instanceof LabelTarget lt) {
				if (interveningLabels == null) {
					interveningLabels = new HashSet<>(4);
				}
				interveningLabels.add(lt.label());
				continue;
			}
			if (!(prev instanceof java.lang.classfile.Instruction)) {
				continue;
			}
			if (prev instanceof java.lang.classfile.instruction.ConstantInstruction ci) {
				if (!Integer.valueOf(0).equals(ci.constantValue())) {
					return false;
				}
				return interveningLabels == null || !isAnyControlFlowTarget(elements, interveningLabels);
			}
			return false;
		}
		return false;
	}

	private static boolean isPersistenceOrCycleResetCall(
			List<CodeElement> elements,
			int invokeIdx,
			String owner,
			String name,
			String desc) {
		if ("cn/game/games/util/DAO".equals(owner)) {
			if ("insert".equals(name)
					|| "insertOrUpdate".equals(name)
					|| "update".equals(name)
					|| "delete".equals(name)
					|| "insertBatch".equals(name)
					|| "deleteBatch".equals(name)
					|| "executeDbTaskList".equals(name)) {
				return true;
			}
			if ("execute".equals(name) || "executeSync".equals(name) || "executeSyncAfterFlush".equals(name) || "invoke".equals(name)) {
				if (desc.startsWith("(Ljava/lang/Class;Ljava/lang/String;")
						|| desc.startsWith("(JLjava/lang/Class;Ljava/lang/String;")) {
					return !isDaoExecuteReadQuery(elements, invokeIdx);
				}
				return true;
			}
			return false;
		}
		String lower = name.toLowerCase(Locale.ROOT);
		boolean isCycleResetName = lower.startsWith("resetday")
				|| lower.startsWith("resetdaily")
				|| lower.startsWith("resetweekly")
				|| lower.startsWith("resetcycle")
				|| lower.startsWith("resetif")
				|| lower.startsWith("checkreset")
				|| lower.startsWith("lazyreset")
				|| lower.startsWith("refreshday")
				|| lower.startsWith("refreshfiveday")
				|| lower.startsWith("refreshweek")
				|| lower.startsWith("refreshmonth")
				|| lower.startsWith("refreshbytype")
				|| lower.startsWith("refreshshopbyrefreshtype")
				|| lower.startsWith("refreshshopitembuycount")
				|| lower.startsWith("dailyreset")
				|| lower.startsWith("weeklyreset")
				|| lower.startsWith("monthlyreset")
				|| "newday".equals(lower)
				|| "newday5".equals(lower)
				|| "onnewday".equals(lower)
				|| "onnewday5".equals(lower)
				|| ("reset".equals(lower) && isDomainResetOwner(owner));
		if (!isCycleResetName) {
			return false;
		}
		String retDesc = MethodTypeDesc.ofDescriptor(desc).returnType().descriptorString();
		return "V".equals(retDesc) || "Z".equals(retDesc);
	}

	private static boolean isDomainResetOwner(String owner) {
		if (owner == null || !owner.startsWith("cn/game/games/")) {
			return false;
		}
		return owner.endsWith("Module") || owner.endsWith("ActivityManager");
	}

	/**
	 * 识别 {@code DAO.execute(Class, String, Object...)} / {@code DAO.executeSync(Class, String, Object...)}
	 * 中的只读查询（{@code select*}/{@code count*}/{@code find*}/{@code query*}/{@code get*}/{@code list*}/{@code load*}/{@code exist*}），
	 * 避免把读库误标为 {@code CRITICAL} 写持久化变异点。
	 * <p>
	 * 通过校验紧邻 {@code ANEWARRAY java/lang/Object} 之前的 {@code [ClassConstant(*Mapper), String/MapperConstant, arrayLen]}
	 * 完整参数签名前缀，精确穿透参数内部的 {@code String.format(...)} 等内嵌 {@code ANEWARRAY} 与三目分支。
	 * </p>
	 */
	private static boolean isDaoExecuteReadQuery(List<CodeElement> elements, int invokeIdx) {
		int lastArgIdx = previousRealInstructionIndex(elements, invokeIdx - 1);
		if (lastArgIdx < 0) {
			return false;
		}
		CodeElement lastArgInst = elements.get(lastArgIdx);
		// 若第 3 参 Object[] 来自既有局部变量/字段/方法返回值（而非当前调用内联构造的 ANEWARRAY + AASTORE），
		// 仅检查紧邻该实参之前的 [ClassDesc(*Mapper), methodName]，绝不越界回扫到同方法内前一条 DAO.execute 的 ANEWARRAY（P1-4）
		boolean inlineVarargsTail = lastArgInst instanceof java.lang.classfile.instruction.ArrayStoreInstruction
				|| (lastArgInst instanceof java.lang.classfile.instruction.NewReferenceArrayInstruction nra
						&& "java/lang/Object".equals(nra.componentType().asInternalName()));
		if (!inlineVarargsTail) {
			int methodNameIdx = previousRealInstructionIndex(elements, lastArgIdx - 1);
			if (methodNameIdx < 0) {
				return false;
			}
			String daoMethodName = extractDaoMethodName(elements.get(methodNameIdx));
			if (daoMethodName == null || daoMethodName.isEmpty()) {
				return false;
			}
			int mapperIdx = previousRealInstructionIndex(elements, methodNameIdx - 1);
			if (mapperIdx < 0 || !isMapperClassConstant(elements.get(mapperIdx))) {
				return false;
			}
			return isReadOnlyDaoMethodName(daoMethodName);
		}

		for (int k = lastArgIdx; k >= 0; k--) {
			CodeElement elem = elements.get(k);
			// 遇到前一条 DAO 调用立即止步，彻底杜绝跨语句回扫误匹配前一条 select 查询（P1-4）
			if (elem instanceof InvokeInstruction prevInv
					&& prevInv.owner().asInternalName().endsWith("/DAO")) {
				return false;
			}
			if (!(elem instanceof java.lang.classfile.instruction.NewReferenceArrayInstruction nra)
					|| !"java/lang/Object".equals(nra.componentType().asInternalName())) {
				continue;
			}
			// 向上提取紧邻该 ANEWARRAY 之前的 3 条真实指令：[prev3=MapperClass, prev2=methodName, prev1=arrayLen]
			java.lang.classfile.Instruction prev1 = previousRealInstruction(elements, k - 1);
			if (!(prev1 instanceof java.lang.classfile.instruction.ConstantInstruction)) {
				continue;
			}
			int prev1Idx = previousRealInstructionIndex(elements, k - 1);
			int prev2Idx = previousRealInstructionIndex(elements, prev1Idx - 1);
			if (prev2Idx < 0) {
				continue;
			}
			String daoMethodName = extractDaoMethodName(elements.get(prev2Idx));
			if (daoMethodName == null || daoMethodName.isEmpty()) {
				continue;
			}
			int prev3Idx = previousRealInstructionIndex(elements, prev2Idx - 1);
			if (prev3Idx < 0 || !isMapperClassConstant(elements.get(prev3Idx))) {
				continue;
			}
			return isReadOnlyDaoMethodName(daoMethodName);
		}
		return false;
	}

	private static boolean isMapperClassConstant(CodeElement elem) {
		return elem instanceof java.lang.classfile.instruction.ConstantInstruction ci
				&& ci.constantValue() instanceof ClassDesc cd
				&& cd.descriptorString().endsWith("Mapper;");
	}

	private static boolean isReadOnlyDaoMethodName(String daoMethodName) {
		String lower = daoMethodName.toLowerCase(Locale.ROOT);
		if (lower.startsWith("get")) {
			// T2-06: 排除 getAndUpdate*/getAndIncrement*/getAndSet*/getOrCreate* 等读写复合 Mapper 方法
			return !lower.startsWith("getand") && !lower.startsWith("getor");
		}
		return lower.startsWith("select")
				|| lower.startsWith("count")
				|| lower.startsWith("find")
				|| lower.startsWith("query")
				|| lower.startsWith("list")
				|| lower.startsWith("load")
				|| lower.startsWith("exist");
	}

	private static int previousRealInstructionIndex(List<CodeElement> elements, int startIdx) {
		for (int i = startIdx; i >= 0; i--) {
			if (elements.get(i) instanceof java.lang.classfile.Instruction) {
				return i;
			}
		}
		return -1;
	}

	private static java.lang.classfile.Instruction previousRealInstruction(List<CodeElement> elements, int startIdx) {
		int idx = previousRealInstructionIndex(elements, startIdx);
		return idx >= 0 ? (java.lang.classfile.Instruction) elements.get(idx) : null;
	}

	private static String extractDaoMethodName(CodeElement elem) {
		if (elem instanceof java.lang.classfile.instruction.ConstantInstruction ci
				&& ci.constantValue() instanceof String s) {
			return s;
		}
		if (elem instanceof FieldInstruction fi
				&& fi.opcode() == Opcode.GETSTATIC
				&& fi.owner().asInternalName().endsWith("MapperConstant")) {
			return fi.name().stringValue();
		}
		return null;
	}

	/**
	 * 安全剥离方法调用指令并保持操作数栈高度与返回类型 100% 平衡。
	 *
	 * @param builder 字节码构建器
	 * @param inv 原方法调用指令
	 * @param preferTrueForPay 针对扣费/支付方法在返回 boolean 或 {@code Player.pay* Future<Boolean>} 时注入伪成功真值
	 */
	private static String peekNextCheckcastInternalName(List<CodeElement> elements, int startIdx) {
		for (int i = startIdx + 1; i < elements.size(); i++) {
			CodeElement el = elements.get(i);
			if (el instanceof LineNumber || el instanceof LabelTarget) {
				continue;
			}
			if (el instanceof java.lang.classfile.instruction.TypeCheckInstruction tci
					&& tci.opcode() == Opcode.CHECKCAST) {
				return tci.type().asInternalName();
			}
			return null;
		}
		return null;
	}

	private static void emitElidedInvocation(CodeBuilder builder, InvokeInstruction inv, boolean preferTrueForPay) {
		emitElidedInvocation(builder, inv, preferTrueForPay, null);
	}

	private static void emitElidedInvocation(CodeBuilder builder, InvokeInstruction inv, boolean preferTrueForPay, String nextCastInternal) {
		MethodTypeDesc mtd = inv.typeSymbol();
		for (int i = mtd.parameterCount() - 1; i >= 0; i--) {
			TypeKind paramKind = TypeKind.from(mtd.parameterType(i));
			if (paramKind.slotSize() == 2) {
				builder.pop2();
			} else {
				builder.pop();
			}
		}
		if (inv.opcode() != Opcode.INVOKESTATIC) {
			builder.pop();
		}
		String retDesc = mtd.returnType().descriptorString();
		switch (retDesc) {
			case "V" -> {
				// void 返回无需压栈
			}
			case "Z" -> {
				if (preferTrueForPay) {
					builder.iconst_1();
				} else {
					builder.iconst_0();
				}
			}
			case "B", "C", "S", "I" -> builder.iconst_0();
			case "J" -> builder.lconst_0();
			case "F" -> builder.fconst_0();
			case "D" -> builder.dconst_0();
			case "Ljava/util/List;", "Ljava/util/Collection;", "Ljava/lang/Iterable;" ->
					builder.invokestatic(COLLECTIONS_DESC, "emptyList", MTD_EMPTY_LIST);
			case "Ljava/util/Map;" ->
					builder.invokestatic(COLLECTIONS_DESC, "emptyMap", MTD_EMPTY_MAP);
			case "Ljava/util/Set;" ->
					builder.invokestatic(COLLECTIONS_DESC, "emptySet", MTD_EMPTY_SET);
			case "Lio/vertx/core/Future;" -> {
				String invOwner = inv.owner().asInternalName();
				String invName = inv.name().stringValue();
				if (preferTrueForPay
						&& (invName.startsWith("pay") || invName.startsWith("deduct") || invName.startsWith("consume"))) {
					builder.getstatic(BOOLEAN_BOX_DESC, "TRUE", BOOLEAN_BOX_DESC);
				} else if ("cn/game/games/util/DAO".equals(invOwner) && "executeDbTaskList".equals(invName)) {
					// P2-3: DAO.executeDbTaskList 返回 Future<List<Object>>，注入空列表而非 null 避免下游遍历触发 NPE 假杀
					builder.invokestatic(COLLECTIONS_DESC, "emptyList", MTD_EMPTY_LIST);
				} else {
					builder.aconst_null();
				}
				builder.invokestatic(VERTX_FUTURE_DESC, "succeededFuture", MTD_SUCCEEDED_FUTURE, true);
			}
			case "Ljava/lang/Object;" -> {
				if ("cn/game/games/util/DAO".equals(inv.owner().asInternalName()) && nextCastInternal != null) {
					if ("java/lang/Integer".equals(nextCastInternal)) {
						builder.iconst_1();
						builder.invokestatic(INTEGER_BOX_DESC, "valueOf", MTD_INTEGER_VALUE_OF);
					} else if ("java/lang/Long".equals(nextCastInternal)) {
						builder.lconst_1();
						builder.invokestatic(LONG_BOX_DESC, "valueOf", MTD_LONG_VALUE_OF);
					} else if ("java/lang/Boolean".equals(nextCastInternal)) {
						builder.getstatic(BOOLEAN_BOX_DESC, "TRUE", BOOLEAN_BOX_DESC);
					} else {
						builder.aconst_null();
					}
				} else {
					builder.aconst_null();
				}
			}
			default -> builder.aconst_null();
		}
	}

	private static Opcode flipConditionalBoundary(Opcode opcode) {
		return switch (opcode) {
			case IFLT -> Opcode.IFLE;
			case IFLE -> Opcode.IFLT;
			case IFGT -> Opcode.IFGE;
			case IFGE -> Opcode.IFGT;
			case IF_ICMPLT -> Opcode.IF_ICMPLE;
			case IF_ICMPLE -> Opcode.IF_ICMPLT;
			case IF_ICMPGT -> Opcode.IF_ICMPGE;
			case IF_ICMPGE -> Opcode.IF_ICMPGT;
			default -> null;
		};
	}

	private static Opcode negateConditional(Opcode opcode) {
		return switch (opcode) {
			case IFEQ -> Opcode.IFNE;
			case IFNE -> Opcode.IFEQ;
			case IFLT -> Opcode.IFGE;
			case IFGE -> Opcode.IFLT;
			case IFLE -> Opcode.IFGT;
			case IFGT -> Opcode.IFLE;
			case IFNULL -> Opcode.IFNONNULL;
			case IFNONNULL -> Opcode.IFNULL;
			case IF_ICMPEQ -> Opcode.IF_ICMPNE;
			case IF_ICMPNE -> Opcode.IF_ICMPEQ;
			case IF_ICMPLT -> Opcode.IF_ICMPGE;
			case IF_ICMPGE -> Opcode.IF_ICMPLT;
			case IF_ICMPLE -> Opcode.IF_ICMPGT;
			case IF_ICMPGT -> Opcode.IF_ICMPLE;
			case IF_ACMPEQ -> Opcode.IF_ACMPNE;
			case IF_ACMPNE -> Opcode.IF_ACMPEQ;
			default -> null;
		};
	}

	private static Opcode mutateMathOperator(Opcode opcode) {
		return switch (opcode) {
			case IADD -> Opcode.ISUB;
			case ISUB -> Opcode.IADD;
			case IMUL -> Opcode.IADD;
			case IDIV -> Opcode.IMUL;
			case IREM -> Opcode.IMUL;
			case LADD -> Opcode.LSUB;
			case LSUB -> Opcode.LADD;
			case LMUL -> Opcode.LADD;
			case LDIV -> Opcode.LMUL;
			case LREM -> Opcode.LMUL;
			case FADD -> Opcode.FSUB;
			case FSUB -> Opcode.FADD;
			case FMUL -> Opcode.FADD;
			case FDIV -> Opcode.FMUL;
			case DADD -> Opcode.DSUB;
			case DSUB -> Opcode.DADD;
			case DMUL -> Opcode.DADD;
			case DDIV -> Opcode.DMUL;
			case IAND -> Opcode.IOR;
			case IOR -> Opcode.IAND;
			case IXOR -> Opcode.IAND;
			case LAND -> Opcode.LOR;
			case LOR -> Opcode.LAND;
			case LXOR -> Opcode.LAND;
			case ISHL -> Opcode.ISHR;
			case ISHR -> Opcode.ISHL;
			case IUSHR -> Opcode.ISHL;
			case LSHL -> Opcode.LSHR;
			case LSHR -> Opcode.LSHL;
			case LUSHR -> Opcode.LSHL;
			default -> null;
		};
	}

	private static String extractSimpleName(String internalName) {
		int slash = internalName.lastIndexOf('/');
		return slash >= 0 ? internalName.substring(slash + 1) : internalName;
	}

	/**
	 * 基于纯类资源字节码解析 {@code PARSER_CF.parse}（零类加载与初始化风险）判断任意 {@code PUTFIELD} 目标类是否为 {@link BasePlayerModule} 子类，
	 * 补齐非模块类（如 Handler/Helper）直接写入玩家模块业务字段时的 {@code CRITICAL} 变异点覆盖（T2-03）。
	 */
	private static boolean isBasePlayerModuleSubclass(ClassLoader loader, String internalName) {
		return isSubclassOf(loader, internalName, ModuleFieldAccessTransformer.BASE_MODULE_INTERNAL);
	}

	private static boolean isDbEntityImplementor(ClassLoader loader, String internalName) {
		if (loader == null || internalName == null || !internalName.startsWith("cn/game/")) {
			return false;
		}
		Map<String, Boolean> cache;
		synchronized (SUBCLASS_CACHE_BY_LOADER) {
			cache = SUBCLASS_CACHE_BY_LOADER.computeIfAbsent(loader, ignored -> new ConcurrentHashMap<>());
		}
		String cacheKey = internalName + "=>" + DB_ENTITY_INTERFACE_INTERNAL;
		Boolean cached = cache.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		boolean result = resolveImplementsInterface(loader, internalName, DB_ENTITY_INTERFACE_INTERNAL, new HashSet<>(), 0);
		cache.put(cacheKey, result);
		return result;
	}

	private static boolean resolveImplementsInterface(
			ClassLoader loader,
			String internalName,
			String targetInterface,
			Set<String> visited,
			int depth) {
		if (depth > 16 || internalName == null || "java/lang/Object".equals(internalName) || !visited.add(internalName)) {
			return false;
		}
		try (InputStream is = loader.getResourceAsStream(internalName + ".class")) {
			if (is == null) {
				return false;
			}
			ClassModel cm = PARSER_CF.parse(is.readAllBytes());
			for (java.lang.classfile.constantpool.ClassEntry iface : cm.interfaces()) {
				String ifaceName = iface.asInternalName();
				if (targetInterface.equals(ifaceName)
						|| resolveImplementsInterface(loader, ifaceName, targetInterface, visited, depth + 1)) {
					return true;
				}
			}
			String superInternal = cm.superclass().map(sc -> sc.asInternalName()).orElse(null);
			return superInternal != null && resolveImplementsInterface(loader, superInternal, targetInterface, visited, depth + 1);
		} catch (Exception ignored) {
			return false;
		}
	}

	/**
	 * 基于纯类资源字节码解析判断 {@code internalName} 是否继承自指定基类 {@code baseInternalName}（不触发类加载与 {@code <clinit>}，P2-2）。
	 */
	private static boolean isSubclassOf(ClassLoader loader, String internalName, String baseInternalName) {
		if (loader == null
				|| internalName == null
				|| internalName.isEmpty()
				|| !internalName.startsWith("cn/game/")
				|| baseInternalName.equals(internalName)) {
			return false;
		}
		Map<String, Boolean> cache;
		synchronized (SUBCLASS_CACHE_BY_LOADER) {
			cache = SUBCLASS_CACHE_BY_LOADER.computeIfAbsent(loader, ignored -> new ConcurrentHashMap<>());
		}
		String cacheKey = internalName + "->" + baseInternalName;
		Boolean cached = cache.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		boolean result = resolveIsSubclassOf(loader, internalName, baseInternalName);
		cache.put(cacheKey, result);
		return result;
	}

	private static boolean resolveIsSubclassOf(ClassLoader loader, String internalName, String baseInternalName) {
		String cursor = internalName;
		for (int depth = 0; depth < 16 && cursor != null; depth++) {
			try (InputStream is = loader.getResourceAsStream(cursor + ".class")) {
				if (is == null) {
					return false;
				}
				ClassModel cm = PARSER_CF.parse(is.readAllBytes());
				if ((cm.flags().flagsMask() & ClassFile.ACC_INTERFACE) != 0) {
					return false;
				}
				String superInternal = cm.superclass().map(sc -> sc.asInternalName()).orElse(null);
				if (superInternal == null || "java/lang/Object".equals(superInternal)) {
					return false;
				}
				if (baseInternalName.equals(superInternal)) {
					return true;
				}
				cursor = superInternal;
			} catch (Exception ignored) {
				return false;
			}
		}
		return false;
	}

	private static ClassFile writerClassFileFor(ClassLoader loader) {
		ClassLoader key = loader != null ? loader : BOOTSTRAP_KEY;
		synchronized (WRITER_CF_BY_LOADER) {
			ClassFile cached = WRITER_CF_BY_LOADER.get(key);
			if (cached != null) {
				return cached;
			}
			ClassHierarchyResolver resolver;
			if (loader != null) {
				WeakReference<ClassLoader> ref = new WeakReference<>(loader);
				resolver = ClassHierarchyResolver.ofResourceParsing(cd -> {
					ClassLoader cl = ref.get();
					if (cl == null) {
						return null;
					}
					String desc = cd.descriptorString();
					if (!desc.startsWith("L") || !desc.endsWith(";")) {
						return null;
					}
					return cl.getResourceAsStream(desc.substring(1, desc.length() - 1) + ".class");
				}).cached().orElse(ClassHierarchyResolver.defaultResolver());
			} else {
				resolver = ClassHierarchyResolver.defaultResolver();
			}
			ClassFile created = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
			WRITER_CF_BY_LOADER.put(key, created);
			return created;
		}
	}

	/**
	 * 内部候选变异发射动作定义。
	 */
	@FunctionalInterface
	private interface MutationEmitter {
		void emit(CodeBuilder builder);
	}

	/**
	 * 单条字节码元素关联的候选变异描述。
	 */
	private record CandidateMutation(
			MutationOperator operator,
			String originalSummary,
			String mutatedSummary,
			MutationEmitter emitter) {
	}

	/**
	 * 同目标类内非被变异兄弟方法的轻量级看门狗织入器（仅在入口与后向循环头插入 {@code checkDeadline()}，不改变业务逻辑，T2-04）。
	 */
	private static final class WatchdogOnlyCodeTransform implements CodeTransform {

		private final Set<Label> backwardLoopHeaders;

		private WatchdogOnlyCodeTransform(Set<Label> backwardLoopHeaders) {
			this.backwardLoopHeaders = backwardLoopHeaders;
		}

		@Override
		public void atStart(CodeBuilder builder) {
			builder.invokestatic(WATCHDOG_DESC, "checkDeadline", ConstantDescs.MTD_void);
		}

		@Override
		public void accept(CodeBuilder builder, CodeElement element) {
			builder.with(element);
			if (element instanceof LabelTarget lt && backwardLoopHeaders.contains(lt.label())) {
				builder.invokestatic(WATCHDOG_DESC, "checkDeadline", ConstantDescs.MTD_void);
			}
		}
	}

	/**
	 * 仅替换目标序号单个变异点并织入死循环超时看门狗的方法体转换器。
	 */
	private final class SingleMutantCodeTransform implements CodeTransform {

		private final ClassLoader loader;
		private final MutationPoint targetMutant;
		private final List<CodeElement> originalElements;
		private final Set<Label> backwardLoopHeaders;
		private final Set<String> targetModuleOwnerInternals;
		private int currentIndex;
		private int candidateOrdinal;

		private SingleMutantCodeTransform(
				ClassLoader loader,
				MutationPoint targetMutant,
				List<CodeElement> originalElements,
				Set<Label> backwardLoopHeaders,
				Set<String> targetModuleOwnerInternals) {
			this.loader = loader;
			this.targetMutant = targetMutant;
			this.originalElements = originalElements;
			this.backwardLoopHeaders = backwardLoopHeaders;
			this.targetModuleOwnerInternals = targetModuleOwnerInternals;
		}

		@Override
		public void atStart(CodeBuilder builder) {
			builder.invokestatic(WATCHDOG_DESC, "checkDeadline", ConstantDescs.MTD_void);
		}

		@Override
		public void accept(CodeBuilder builder, CodeElement element) {
			int idx = currentIndex++;
			if (element instanceof LabelTarget lt) {
				builder.with(element);
				if (backwardLoopHeaders.contains(lt.label())) {
					builder.invokestatic(WATCHDOG_DESC, "checkDeadline", ConstantDescs.MTD_void);
				}
				return;
			}
			if (element instanceof LineNumber) {
				builder.with(element);
				return;
			}
			List<CandidateMutation> candidates = classifyCandidates(
					loader,
					targetMutant.targetInternalName(),
					targetMutant.methodName(),
					targetMutant.methodDescriptor(),
					originalElements,
					idx,
					targetModuleOwnerInternals);
			if (candidates.isEmpty()) {
				builder.with(element);
				return;
			}
			CandidateMutation matched = null;
			for (CandidateMutation cand : candidates) {
				int thisOrd = candidateOrdinal++;
				if (thisOrd == targetMutant.candidateOrdinalInMethod()
						&& cand.operator == targetMutant.operator()) {
					matched = cand;
				}
			}
			if (matched != null) {
				matched.emitter.emit(builder);
				activeMutantApplied.set(true);
			} else {
				builder.with(element);
			}
		}
	}
}
