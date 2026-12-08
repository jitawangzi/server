package cn.game.games.net.game.gm.hotupdate;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.RecordComponentVisitor;

/**
 * JDK 21 (ClassFile v65) 字节码结构兼容预检器。
 * <p>
 * 1. 先校验原始字节头：{@code 0xCAFEBABE} 魔数、主版本号范围 {@code [45, currentJvmMajorVersion]}，并拒绝未启用 preview 时的
 *    {@code minorVersion == 65535}。<br>
 * 2. 复用宿主已引入的 {@code net.bytebuddy.jar.asm.ClassReader} ({@link Opcodes#ASM9}) 提取完整结构指纹，显式比对类继承、
 *    接口、访问修饰符、字段签名/修饰符、方法签名/修饰符、Lambda 合成方法，以及 JDK 21 JVMTI 敏感属性（{@code NestHost}、
 *    {@code NestMembers}、{@code PermittedSubclasses}、{@code RecordComponents}）。<br>
 * 3. 精准识别 {@code static final ConstantValue} 变更与 {@code <clinit>} 字节码体变更，附带 JVM {@code redefineClasses} 原生语义告警。
 * </p>
 *
 * @author shuyongqiang
 */
public class ClassFileCompatibilityChecker {

	public static final int CLASSFILE_MAGIC = 0xCAFEBABE;
	public static final int MIN_SUPPORTED_MAJOR_VERSION = 45;
	public static final int PREVIEW_MINOR_VERSION = 65535;
	public static final String STACK_FRAME_NOTICE = "JVM redefineClasses 语义提示：当前正在调用栈帧中执行的旧方法不会中途切换，需待该方法退出并重新进入后生效。";

	private final int maxSupportedMajorVersion;
	private final boolean previewEnabled;

	public ClassFileCompatibilityChecker() {
		this(Runtime.version().feature() + 44, detectJvmPreviewEnabled());
	}

	public ClassFileCompatibilityChecker(int maxSupportedMajorVersion, boolean previewEnabled) {
		this.maxSupportedMajorVersion = maxSupportedMajorVersion;
		this.previewEnabled = previewEnabled;
	}

	private static boolean detectJvmPreviewEnabled() {
		try {
			List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
			if (args != null) {
				for (String arg : args) {
					if ("--enable-preview".equals(arg)) {
						return true;
					}
				}
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	public int getMaxSupportedMajorVersion() {
		return maxSupportedMajorVersion;
	}

	public boolean isPreviewEnabled() {
		return previewEnabled;
	}

	/**
	 * 字段结构指纹。
	 */
	public record FieldFingerprint(String name, String descriptor, int access, Object constantValue) {
	}

	/**
	 * 方法结构指纹。
	 */
	public record MethodFingerprint(String name, String descriptor, int access) {
		public String key() {
			return name + descriptor;
		}
	}

	/**
	 * Record 组件结构指纹。
	 */
	public record RecordComponentFingerprint(String name, String descriptor, String signature) {
	}

	/**
	 * ClassFile 完整结构指纹（含 JDK 21 Nest / Sealed / Record 与 {@code <clinit>} 摘要）。
	 */
	public static final class ClassStructureFingerprint {
		private final int minorVersion;
		private final int majorVersion;
		private final int access;
		private final String internalName;
		private final String superName;
		private final List<String> interfaces;
		private final Map<String, FieldFingerprint> fields;
		private final Map<String, MethodFingerprint> methods;
		private final String nestHost;
		private final Set<String> nestMembers;
		private final Set<String> permittedSubclasses;
		private final List<RecordComponentFingerprint> recordComponents;
		private final boolean hasClinit;
		private final String clinitDigest;

		public ClassStructureFingerprint(
				int minorVersion,
				int majorVersion,
				int access,
				String internalName,
				String superName,
				List<String> interfaces,
				Map<String, FieldFingerprint> fields,
				Map<String, MethodFingerprint> methods,
				String nestHost,
				Set<String> nestMembers,
				Set<String> permittedSubclasses,
				List<RecordComponentFingerprint> recordComponents,
				boolean hasClinit,
				String clinitDigest) {
			this.minorVersion = minorVersion;
			this.majorVersion = majorVersion;
			this.access = access;
			this.internalName = internalName;
			this.superName = superName;
			this.interfaces = Collections.unmodifiableList(interfaces);
			this.fields = Collections.unmodifiableMap(fields);
			this.methods = Collections.unmodifiableMap(methods);
			this.nestHost = nestHost;
			this.nestMembers = Collections.unmodifiableSet(nestMembers);
			this.permittedSubclasses = Collections.unmodifiableSet(permittedSubclasses);
			this.recordComponents = Collections.unmodifiableList(recordComponents);
			this.hasClinit = hasClinit;
			this.clinitDigest = clinitDigest != null ? clinitDigest : "";
		}

		public int getMinorVersion() {
			return minorVersion;
		}

		public int getMajorVersion() {
			return majorVersion;
		}

		public int getAccess() {
			return access;
		}

		public String getInternalName() {
			return internalName;
		}

		public String getClassName() {
			return internalName != null ? internalName.replace('/', '.') : "";
		}

		public String getSuperName() {
			return superName;
		}

		public List<String> getInterfaces() {
			return interfaces;
		}

		public Map<String, FieldFingerprint> getFields() {
			return fields;
		}

		public Map<String, MethodFingerprint> getMethods() {
			return methods;
		}

		public String getNestHost() {
			return nestHost;
		}

		public Set<String> getNestMembers() {
			return nestMembers;
		}

		public Set<String> getPermittedSubclasses() {
			return permittedSubclasses;
		}

		public List<RecordComponentFingerprint> getRecordComponents() {
			return recordComponents;
		}

		public boolean isHasClinit() {
			return hasClinit;
		}

		public String getClinitDigest() {
			return clinitDigest;
		}
	}

	/**
	 * 兼容预检报告。
	 */
	public static final class CompatibilityReport {
		private final boolean compatible;
		private final String className;
		private final int baselineMajorVersion;
		private final int candidateMajorVersion;
		private final List<String> errors;
		private final List<String> warnings;

		public CompatibilityReport(
				boolean compatible,
				String className,
				int baselineMajorVersion,
				int candidateMajorVersion,
				List<String> errors,
				List<String> warnings) {
			this.compatible = compatible;
			this.className = className != null ? className : "";
			this.baselineMajorVersion = baselineMajorVersion;
			this.candidateMajorVersion = candidateMajorVersion;
			this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
			this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
		}

		public boolean isCompatible() {
			return compatible;
		}

		public String getClassName() {
			return className;
		}

		public int getBaselineMajorVersion() {
			return baselineMajorVersion;
		}

		public int getCandidateMajorVersion() {
			return candidateMajorVersion;
		}

		public List<String> getErrors() {
			return errors;
		}

		public List<String> getWarnings() {
			return warnings;
		}

		public Map<String, Object> toMap() {
			Map<String, Object> map = new LinkedHashMap<>();
			map.put("compatible", compatible);
			map.put("className", className);
			map.put("baselineMajorVersion", baselineMajorVersion);
			map.put("candidateMajorVersion", candidateMajorVersion);
			map.put("errors", errors);
			map.put("warnings", warnings);
			return map;
		}
	}

	/**
	 * 解析并校验单个 ClassFile 字节数组，提取完整结构指纹。
	 *
	 * @param bytecode 原始 .class 字节
	 * @return 结构指纹
	 */
	public ClassStructureFingerprint parse(byte[] bytecode) {
		if (bytecode == null || bytecode.length < 10) {
			throw new IllegalArgumentException("INVALID_CLASSFILE_HEADER: 字节码为空或长度不足 10 字节");
		}
		int magic = ((bytecode[0] & 0xFF) << 24)
				| ((bytecode[1] & 0xFF) << 16)
				| ((bytecode[2] & 0xFF) << 8)
				| (bytecode[3] & 0xFF);
		if (magic != CLASSFILE_MAGIC) {
			throw new IllegalArgumentException("INVALID_CLASSFILE_MAGIC: 非法 ClassFile 魔数 0x"
					+ Integer.toHexString(magic).toUpperCase());
		}
		int minorVersion = ((bytecode[4] & 0xFF) << 8) | (bytecode[5] & 0xFF);
		int majorVersion = ((bytecode[6] & 0xFF) << 8) | (bytecode[7] & 0xFF);
		if (majorVersion < MIN_SUPPORTED_MAJOR_VERSION || majorVersion > maxSupportedMajorVersion) {
			throw new IllegalArgumentException("UNSUPPORTED_CLASSFILE_MAJOR_VERSION: 不支持的 ClassFile 主版本 "
					+ majorVersion + " (允许范围 " + MIN_SUPPORTED_MAJOR_VERSION + ".." + maxSupportedMajorVersion + ")");
		}
		if (minorVersion == PREVIEW_MINOR_VERSION && (!previewEnabled || majorVersion != maxSupportedMajorVersion)) {
			throw new IllegalArgumentException("UNSUPPORTED_CLASSFILE_PREVIEW: 拒绝包含预览特性标记 (minorVersion=65535) 的字节码"
					+ " (majorVersion=" + majorVersion + ", previewEnabled=" + previewEnabled + ")");
		}

		StructureCollector collector = new StructureCollector(minorVersion, majorVersion);
		try {
			ClassReader reader = new ClassReader(bytecode);
			// 使用 SKIP_DEBUG | SKIP_FRAMES 跳过行号/局部变量表与栈映射帧，仅对 <clinit> 采集指令摘要
			reader.accept(collector, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalArgumentException("CLASSFILE_PARSE_FAILED: ASM 解析 ClassFile 失败: "
					+ t.getClass().getSimpleName() + ": " + t.getMessage(), t);
		}
		if (collector.internalName == null || collector.internalName.isBlank()) {
			throw new IllegalArgumentException("INVALID_CLASSFILE_NAME: 字节码缺少合法类内部名");
		}
		return collector.build();
	}

	/**
	 * 对比当前 JVM 生效基线字节码与目标候选字节码的结构兼容性。
	 *
	 * @param baselineBytes 当前生效基线字节码
	 * @param candidateBytes 候选新字节码
	 * @return 兼容预检报告
	 */
	public CompatibilityReport checkCompatibility(byte[] baselineBytes, byte[] candidateBytes) {
		List<String> errors = new ArrayList<>();
		List<String> warnings = new ArrayList<>();

		ClassStructureFingerprint baseline;
		try {
			baseline = parse(baselineBytes);
		} catch (IllegalArgumentException e) {
			errors.add("基线字节码解析失败: " + e.getMessage());
			return new CompatibilityReport(false, "", 0, 0, errors, warnings);
		}

		ClassStructureFingerprint candidate;
		try {
			candidate = parse(candidateBytes);
		} catch (IllegalArgumentException e) {
			errors.add("候选字节码解析失败: " + e.getMessage());
			return new CompatibilityReport(false, baseline.getClassName(), baseline.getMajorVersion(), 0, errors, warnings);
		}

		// 1. 类名
		if (!Objects.equals(baseline.getInternalName(), candidate.getInternalName())) {
			errors.add("CLASS_NAME_MISMATCH: 类名不匹配 baseline=" + baseline.getClassName()
					+ ", candidate=" + candidate.getClassName());
		}

		// 2. 类访问修饰符
		if (baseline.getAccess() != candidate.getAccess()) {
			errors.add("CLASS_ACCESS_CHANGED: 类访问修饰符变化 baseline=0x"
					+ Integer.toHexString(baseline.getAccess())
					+ ", candidate=0x" + Integer.toHexString(candidate.getAccess()));
		}

		// 3. 父类
		if (!Objects.equals(baseline.getSuperName(), candidate.getSuperName())) {
			errors.add("SUPERCLASS_CHANGED: 父类变化 baseline=" + baseline.getSuperName()
					+ ", candidate=" + candidate.getSuperName());
		}

		// 4. 接口列表
		if (!Objects.equals(baseline.getInterfaces(), candidate.getInterfaces())) {
			errors.add("INTERFACES_CHANGED: 实现接口变化 baseline=" + baseline.getInterfaces()
					+ ", candidate=" + candidate.getInterfaces());
		}

		// 5. 字段严格比对（禁止增删改签名/改修饰符；static final ConstantValue 变更仅发语义告警）
		compareFields(baseline, candidate, errors, warnings);

		// 6. 方法严格比对（禁止增删方法、改签名或改修饰符，显式标识 Lambda 合成方法变化）
		compareMethods(baseline, candidate, errors);

		// 7. JDK 21 JVMTI 敏感属性（NestHost / NestMembers / PermittedSubclasses / RecordComponents）
		if (!Objects.equals(baseline.getNestHost(), candidate.getNestHost())) {
			errors.add("NEST_HOST_CHANGED: NestHost 属性变化 baseline=" + baseline.getNestHost()
					+ ", candidate=" + candidate.getNestHost());
		}
		if (!Objects.equals(baseline.getNestMembers(), candidate.getNestMembers())) {
			errors.add("NEST_MEMBERS_CHANGED: NestMembers 属性变化 baseline=" + baseline.getNestMembers()
					+ ", candidate=" + candidate.getNestMembers());
		}
		if (!Objects.equals(baseline.getPermittedSubclasses(), candidate.getPermittedSubclasses())) {
			errors.add("PERMITTED_SUBCLASSES_CHANGED: Sealed PermittedSubclasses 属性变化 baseline="
					+ baseline.getPermittedSubclasses() + ", candidate=" + candidate.getPermittedSubclasses());
		}
		if (!Objects.equals(baseline.getRecordComponents(), candidate.getRecordComponents())) {
			errors.add("RECORD_COMPONENTS_CHANGED: RecordComponents 属性变化 baseline="
					+ baseline.getRecordComponents() + ", candidate=" + candidate.getRecordComponents());
		}

		// 8. 精准语义告警：<clinit> 方法体摘要变更
		if (candidate.isHasClinit() && !Objects.equals(baseline.getClinitDigest(), candidate.getClinitDigest())) {
			warnings.add("CLINIT_CHANGED: 检测到静态初始化块 <clinit> 方法体变更；JVM redefineClasses 不会重跑 <clinit>，静态字段初始化修改不会生效。");
		}

		// 9. 固定附带栈帧生效语义提示
		warnings.add(STACK_FRAME_NOTICE);

		return new CompatibilityReport(
				errors.isEmpty(),
				baseline.getClassName(),
				baseline.getMajorVersion(),
				candidate.getMajorVersion(),
				errors,
				warnings);
	}

	private void compareFields(
			ClassStructureFingerprint baseline,
			ClassStructureFingerprint candidate,
			List<String> errors,
			List<String> warnings) {
		Set<String> allFieldNames = new TreeSet<>();
		allFieldNames.addAll(baseline.getFields().keySet());
		allFieldNames.addAll(candidate.getFields().keySet());

		List<String> changedConstants = new ArrayList<>();
		for (String name : allFieldNames) {
			FieldFingerprint baseField = baseline.getFields().get(name);
			FieldFingerprint candField = candidate.getFields().get(name);
			if (baseField == null) {
				errors.add("FIELD_ADDED: 禁止新增字段 " + name + " " + candField.descriptor());
			} else if (candField == null) {
				errors.add("FIELD_REMOVED: 禁止删除字段 " + name + " " + baseField.descriptor());
			} else {
				if (!Objects.equals(baseField.descriptor(), candField.descriptor())) {
					errors.add("FIELD_DESCRIPTOR_CHANGED: 字段类型变化 " + name
							+ " baseline=" + baseField.descriptor() + ", candidate=" + candField.descriptor());
				}
				if (baseField.access() != candField.access()) {
					errors.add("FIELD_ACCESS_CHANGED: 字段访问修饰符变化 " + name
							+ " baseline=0x" + Integer.toHexString(baseField.access())
							+ ", candidate=0x" + Integer.toHexString(candField.access()));
				}
				boolean isStaticFinal = (candField.access() & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL))
						== (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL);
				if (isStaticFinal && !Objects.equals(baseField.constantValue(), candField.constantValue())) {
					changedConstants.add(name + " (" + baseField.constantValue() + " -> " + candField.constantValue() + ")");
				}
			}
		}
		if (!changedConstants.isEmpty()) {
			warnings.add("STATIC_FINAL_CONSTANT_CHANGED: 检测到 static final 编译期常量值变更 " + changedConstants
					+ "；调用方已内联的编译期常量不会刷新，且静态字段不会重新初始化。");
		}
	}

	private void compareMethods(
			ClassStructureFingerprint baseline,
			ClassStructureFingerprint candidate,
			List<String> errors) {
		Set<String> allKeys = new TreeSet<>();
		allKeys.addAll(baseline.getMethods().keySet());
		allKeys.addAll(candidate.getMethods().keySet());

		for (String key : allKeys) {
			MethodFingerprint baseMethod = baseline.getMethods().get(key);
			MethodFingerprint candMethod = candidate.getMethods().get(key);
			if (baseMethod == null) {
				if (isLambdaOrSynthetic(candMethod)) {
					errors.add("LAMBDA_SYNTHETIC_METHOD_ADDED: 禁止新增 Lambda/合成方法（修改 Lambda 表达式或捕获变量会改变合成方法名/签名）: " + key);
				} else {
					errors.add("METHOD_ADDED: 禁止新增方法或更改方法签名: " + key);
				}
			} else if (candMethod == null) {
				if (isLambdaOrSynthetic(baseMethod)) {
					errors.add("LAMBDA_SYNTHETIC_METHOD_REMOVED: 禁止删除或变更原有 Lambda/合成方法签名: " + key);
				} else {
					errors.add("METHOD_REMOVED: 禁止删除方法或更改方法签名: " + key);
				}
			} else if (baseMethod.access() != candMethod.access()) {
				errors.add("METHOD_ACCESS_CHANGED: 方法访问修饰符变化 " + key
						+ " baseline=0x" + Integer.toHexString(baseMethod.access())
						+ ", candidate=0x" + Integer.toHexString(candMethod.access()));
			}
		}
	}

	private static boolean isLambdaOrSynthetic(MethodFingerprint m) {
		return m != null && (m.name().startsWith("lambda$") || (m.access() & Opcodes.ACC_SYNTHETIC) != 0);
	}

	private static final class StructureCollector extends ClassVisitor {
		private final int minorVersion;
		private final int majorVersion;
		private int access;
		private String internalName;
		private String superName;
		private final List<String> interfaces = new ArrayList<>();
		private final Map<String, FieldFingerprint> fields = new LinkedHashMap<>();
		private final Map<String, MethodFingerprint> methods = new LinkedHashMap<>();
		private String nestHost;
		private final Set<String> nestMembers = new TreeSet<>();
		private final Set<String> permittedSubclasses = new TreeSet<>();
		private final List<RecordComponentFingerprint> recordComponents = new ArrayList<>();
		private boolean hasClinit;
		private ClinitDigestCollector clinitCollector;

		StructureCollector(int minorVersion, int majorVersion) {
			super(Opcodes.ASM9);
			this.minorVersion = minorVersion;
			this.majorVersion = majorVersion;
		}

		@Override
		public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
			this.access = access;
			this.internalName = name;
			this.superName = superName;
			if (interfaces != null) {
				Collections.addAll(this.interfaces, interfaces);
			}
		}

		@Override
		public void visitNestHost(String nestHost) {
			this.nestHost = nestHost;
		}

		@Override
		public void visitNestMember(String nestMember) {
			if (nestMember != null) {
				this.nestMembers.add(nestMember);
			}
		}

		@Override
		public void visitPermittedSubclass(String permittedSubclass) {
			if (permittedSubclass != null) {
				this.permittedSubclasses.add(permittedSubclass);
			}
		}

		@Override
		public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
			this.recordComponents.add(new RecordComponentFingerprint(name, descriptor, signature));
			return null;
		}

		@Override
		public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
			this.fields.put(name, new FieldFingerprint(name, descriptor, access, value));
			return null;
		}

		@Override
		public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
			MethodFingerprint fp = new MethodFingerprint(name, descriptor, access);
			this.methods.put(fp.key(), fp);
			if ("<clinit>".equals(name) && "()V".equals(descriptor)) {
				this.hasClinit = true;
				this.clinitCollector = new ClinitDigestCollector();
				return this.clinitCollector;
			}
			return null;
		}

		ClassStructureFingerprint build() {
			String clinitHex = clinitCollector != null ? clinitCollector.digestHex() : "";
			return new ClassStructureFingerprint(
					minorVersion,
					majorVersion,
					access,
					internalName,
					superName,
					interfaces,
					fields,
					methods,
					nestHost,
					new LinkedHashSet<>(nestMembers),
					new LinkedHashSet<>(permittedSubclasses),
					recordComponents,
					hasClinit,
					clinitHex);
		}
	}

	/**
	 * 仅用于计算 {@code <clinit>} 指令流规范化摘要，不依赖行号与局部变量名。
	 */
	private static final class ClinitDigestCollector extends MethodVisitor {
		private final MessageDigest digest;
		private final IdentityHashMap<Label, Integer> labelIds = new IdentityHashMap<>();
		private int nextLabelId = 0;

		ClinitDigestCollector() {
			super(Opcodes.ASM9);
			try {
				this.digest = MessageDigest.getInstance("SHA-256");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
			}
		}

		private void feed(String token) {
			byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
			digest.update(bytes);
			digest.update((byte) '\n');
		}

		private int labelId(Label label) {
			return labelIds.computeIfAbsent(label, l -> nextLabelId++);
		}

		@Override
		public void visitInsn(int opcode) {
			feed("INSN:" + opcode);
		}

		@Override
		public void visitIntInsn(int opcode, int operand) {
			feed("INT:" + opcode + ":" + operand);
		}

		@Override
		public void visitVarInsn(int opcode, int varIndex) {
			feed("VAR:" + opcode + ":" + varIndex);
		}

		@Override
		public void visitTypeInsn(int opcode, String type) {
			feed("TYPE:" + opcode + ":" + type);
		}

		@Override
		public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
			feed("FIELD:" + opcode + ":" + owner + "." + name + ":" + descriptor);
		}

		@Override
		public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
			feed("METHOD:" + opcode + ":" + owner + "." + name + descriptor + ":" + isInterface);
		}

		@Override
		public void visitInvokeDynamicInsn(String name, String descriptor, Handle bsm, Object... bsmArgs) {
			StringBuilder sb = new StringBuilder("INDY:").append(name).append(descriptor)
					.append(":").append(bsm);
			if (bsmArgs != null) {
				for (Object arg : bsmArgs) {
					sb.append("|").append(arg);
				}
			}
			feed(sb.toString());
		}

		@Override
		public void visitJumpInsn(int opcode, Label label) {
			feed("JUMP:" + opcode + ":L" + labelId(label));
		}

		@Override
		public void visitLabel(Label label) {
			feed("LABEL:L" + labelId(label));
		}

		@Override
		public void visitLdcInsn(Object value) {
			feed("LDC:" + (value != null ? value.getClass().getName() + "=" + value : "null"));
		}

		@Override
		public void visitIincInsn(int varIndex, int increment) {
			feed("IINC:" + varIndex + ":" + increment);
		}

		@Override
		public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
			StringBuilder sb = new StringBuilder("TSWITCH:").append(min).append("..").append(max)
					.append(":D").append(labelId(dflt));
			if (labels != null) {
				for (Label l : labels) {
					sb.append(",L").append(labelId(l));
				}
			}
			feed(sb.toString());
		}

		@Override
		public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
			StringBuilder sb = new StringBuilder("LSWITCH:D").append(labelId(dflt));
			if (keys != null && labels != null) {
				for (int i = 0; i < Math.min(keys.length, labels.length); i++) {
					sb.append(",").append(keys[i]).append("->L").append(labelId(labels[i]));
				}
			}
			feed(sb.toString());
		}

		@Override
		public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
			feed("MULTIANEW:" + descriptor + ":" + numDimensions);
		}

		@Override
		public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
			feed("TRY:L" + labelId(start) + "-L" + labelId(end) + "->L" + labelId(handler) + ":" + type);
		}

		String digestHex() {
			return HexFormat.of().formatHex(digest.digest());
		}
	}
}
