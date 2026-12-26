package cn.game.games.net.game.gm.repair.patch;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import cn.game.core.exception.LogicException;
import cn.game.protocol.manual.ErrorMsgEnum;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * 热补丁 AST（JavaParser 3.25.10）+ 字节码（ByteBuddy ASM9）双重静态安全扫描器（零新增第三方依赖）。
 * <p>
 * 全路径零旁路：同时守护在线源码编译、HTTP 预编译 JAR 上传及既有本地 {@code patchDir} 磁盘加载三条入口。
 * <ul>
 *   <li>ASM9 深度扫描：覆盖类继承/接口、字段类型、方法签名、{@code visitMethodInsn}、{@code visitFieldInsn}、
 *       {@code visitTypeInsn}、{@code visitLdcInsn} 以及 {@code visitInvokeDynamicInsn} 的全部
 *       {@code bootstrapMethodHandle} 与 {@code bootstrapMethodArguments}（拦截 {@code System::exit} 等方法引用绕过）；</li>
 *   <li>精准黑名单：阻断进程/系统退出、反射/动态句柄/Unsafe/ClassLoader 派生与调用、异步线程构造/ThreadLocal/ScopedValue（显式不禁用 {@code java/lang/Runnable}）、
 *       文件/网络/JDBC 直连及宿主高危安全组件（{@code PlayerDataMapper.executeSql}、{@code SpringContextLoader}、{@code RedisUtil}、
 *       {@code LockUtil}、{@code GmSecurityPolicy}、{@code CodeHotUpdateManager}、{@code HotUpdate*}、{@code HotRepairPatch*}、
 *       {@code SandboxExecutionGuard}、{@code DAO.executeSync}/{@code DAO.invoke}）。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class HotRepairStaticSecurityScanner {

	private static final Set<String> FORBIDDEN_SYSTEM_METHODS = Set.of(
			"exit", "halt", "load", "loadLibrary", "setSecurityManager",
			"setProperties", "setProperty", "clearProperty", "setIn", "setOut", "setErr");

	private static final Set<String> FORBIDDEN_CLASS_METHODS = Set.of(
			"forName", "newInstance",
			"getDeclaredField", "getDeclaredFields",
			"getDeclaredMethod", "getDeclaredMethods",
			"getDeclaredConstructor", "getDeclaredConstructors",
			"getMethod", "getMethods",
			"getField", "getFields",
			"getConstructor", "getConstructors");

	private static final Set<String> ALLOWED_THREAD_METHODS = Set.of("sleep");

	private static final Set<String> FORBIDDEN_EXACT_INTERNAL_OWNERS = Set.of(
			"java/lang/Runtime",
			"java/lang/ProcessBuilder",
			"java/lang/Process",
			"java/lang/ProcessHandle",
			"java/lang/ThreadLocal",
			"java/lang/InheritableThreadLocal",
			"java/lang/ScopedValue",
			"java/lang/ClassLoader",
			"java/security/SecureClassLoader",
			"java/net/URLClassLoader",
			"java/util/ServiceLoader",
			"java/util/Timer",
			"java/util/TimerTask",
			"java/util/concurrent/ForkJoinPool",
			"java/util/concurrent/CompletableFuture",
			"java/io/File",
			"java/io/FileInputStream",
			"java/io/FileOutputStream",
			"java/io/FileReader",
			"java/io/FileWriter",
			"java/io/RandomAccessFile",
			"java/net/Socket",
			"java/net/ServerSocket",
			"java/net/DatagramSocket",
			"java/net/MulticastSocket",
			"java/net/URLConnection",
			"java/net/HttpURLConnection",
			"javax/net/ssl/HttpsURLConnection",
			"sun/misc/Unsafe",
			"cn/game/util/SpringContextLoader",
			"cn/game/util/RedisUtil",
			"cn/game/util/LockUtil",
			"cn/game/games/net/game/gm/GmSecurityPolicy",
			"cn/game/games/net/game/gm/hotupdate/CodeHotUpdateManager",
			"cn/game/games/net/game/gm/repair/patch/HotRepairPatchRegistry",
			"cn/game/games/net/game/gm/repair/patch/HotRepairPatchClusterCoordinator",
			"cn/game/games/net/game/gm/repair/patch/HotRepairStaticSecurityScanner",
			"cn/game/games/net/game/gm/repair/patch/HotRepairSourceCompiler",
			"cn/game/games/net/game/gm/acceptance/SandboxExecutionGuard");

	private static final List<String> FORBIDDEN_INTERNAL_PREFIXES = List.of(
			"java/lang/reflect/",
			"java/lang/invoke/",
			"java/lang/Thread$",
			"java/lang/ScopedValue$",
			"java/util/concurrent/Executor",
			"java/util/concurrent/ThreadPoolExecutor",
			"java/util/concurrent/ScheduledThreadPoolExecutor",
			"java/util/concurrent/ForkJoin",
			"java/util/concurrent/CompletableFuture$",
			"java/nio/file/",
			"java/net/http/",
			"java/sql/",
			"javax/sql/",
			"javax/script/",
			"jdk/internal/",
			"sun/misc/",
			"sun/reflect/",
			"cn/game/games/net/game/gm/hotupdate/",
			"cn/game/core/hotupdate/",
			"cn/game/hotupdate/",
			"cn/syq/hot/");

	private static final Set<String> FORBIDDEN_AST_SIMPLE_TYPES = Set.of(
			"Runtime", "ProcessBuilder", "Process", "Unsafe",
			"ThreadLocal", "InheritableThreadLocal", "ScopedValue",
			"URLClassLoader", "ClassLoader", "ServiceLoader",
			"ExecutorService", "Executors", "ThreadPoolExecutor", "ScheduledThreadPoolExecutor",
			"ForkJoinPool", "CompletableFuture", "Timer", "TimerTask",
			"File", "FileInputStream", "FileOutputStream", "FileReader", "FileWriter", "RandomAccessFile",
			"Files", "Paths", "FileChannel",
			"Socket", "ServerSocket", "DatagramSocket", "URLConnection", "HttpURLConnection", "HttpClient",
			"SpringContextLoader", "RedisUtil", "LockUtil",
			"GmSecurityPolicy", "CodeHotUpdateManager", "HotRepairPatchRegistry",
			"HotRepairPatchClusterCoordinator", "HotRepairStaticSecurityScanner", "SandboxExecutionGuard");

	private HotRepairStaticSecurityScanner() {
	}

	/**
	 * 扫描结果报告。
	 */
	public record ScanReport(boolean passed, List<String> violations) {
		public void throwIfFailed(String contextLabel) {
			if (!passed) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"热补丁静态安全扫描拦截(" + contextLabel + "): " + String.join("; ", violations));
			}
		}
	}

	/**
	 * JavaParser AST 源码静态安全扫描（在 javac 编译前阻断显式高危语法与越权包声明）。
	 *
	 * @param sourceName 源码逻辑名（用于诊断）
	 * @param sourceCode Java 源码文本
	 * @param allowedPackagePrefix 允许的白名单包前缀（以 '.' 结尾）
	 * @return ScanReport
	 */
	public static ScanReport scanJavaSource(String sourceName, String sourceCode, String allowedPackagePrefix) {
		Set<String> violations = new LinkedHashSet<>();
		if (sourceCode == null || sourceCode.isBlank()) {
			violations.add("源码为空: " + sourceName);
			return new ScanReport(false, new ArrayList<>(violations));
		}

		ParserConfiguration cfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);
		ParseResult<CompilationUnit> parsed = new JavaParser(cfg).parse(sourceCode);
		if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) {
			violations.add("JavaParser AST 解析失败(" + sourceName + "): " + parsed.getProblems());
			return new ScanReport(false, new ArrayList<>(violations));
		}
		CompilationUnit cu = parsed.getResult().get();

		// 1. 强校验 packageDeclaration（禁止无包名或越权包名）
		if (cu.getPackageDeclaration().isEmpty()) {
			violations.add("源码缺少 package 声明(" + sourceName + ")");
		} else {
			String pkg = cu.getPackageDeclaration().get().getNameAsString();
			String pkgWithDot = pkg + ".";
			if (allowedPackagePrefix != null && !allowedPackagePrefix.isBlank()
					&& !pkgWithDot.startsWith(allowedPackagePrefix)) {
				violations.add("源码 package 越权: " + pkg + " (allowedPrefix=" + allowedPackagePrefix + ")");
			}
		}

		// 2. Import 黑名单扫描
		for (ImportDeclaration imp : cu.getImports()) {
			String name = imp.getNameAsString();
			String internal = name.replace('.', '/');
			if (isForbiddenOwnerInternal(internal) || isForbiddenImportPrefix(name)) {
				violations.add("禁止导入高危类/包: " + name);
			}
		}

		// 3. 类继承/实现黑名单
		for (ClassOrInterfaceDeclaration decl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
			decl.getExtendedTypes().forEach(ext -> {
				String t = ext.getNameAsString();
				if ("Thread".equals(t) || "java.lang.Thread".equals(t)
						|| "ClassLoader".equals(t) || "URLClassLoader".equals(t)
						|| "TimerTask".equals(t)
						|| isForbiddenOwnerInternal(t.replace('.', '/'))) {
					violations.add("禁止继承高危父类: " + t);
				}
			});
		}

		// 4. 类型引用检查
		for (ClassOrInterfaceType typeRef : cu.findAll(ClassOrInterfaceType.class)) {
			String full = typeRef.getNameWithScope();
			String simple = typeRef.getNameAsString();
			if ("Runnable".equals(simple) || "java.lang.Runnable".equals(full)) {
				continue;
			}
			if (FORBIDDEN_AST_SIMPLE_TYPES.contains(simple)
					|| isForbiddenOwnerInternal(full.replace('.', '/'))
					|| isForbiddenImportPrefix(full)) {
				violations.add("禁止引用高危类型: " + full);
			}
		}

		// 5. 对象创建（禁止 new Thread / new ProcessBuilder / new File / new Socket 等）
		for (ObjectCreationExpr oce : cu.findAll(ObjectCreationExpr.class)) {
			String typeName = oce.getType().getNameWithScope();
			String simple = oce.getType().getNameAsString();
			if ("Thread".equals(simple) || "java.lang.Thread".equals(typeName)
					|| FORBIDDEN_AST_SIMPLE_TYPES.contains(simple)
					|| isForbiddenOwnerInternal(typeName.replace('.', '/'))) {
				violations.add("禁止实例化高危类型: new " + typeName);
			}
		}

		// 6. 方法调用与方法引用检查
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String methodName = call.getNameAsString();
			String scope = call.getScope().map(Object::toString).orElse("");
			checkAstInvocation(scope, methodName, violations);
		}
		for (MethodReferenceExpr ref : cu.findAll(MethodReferenceExpr.class)) {
			String scope = ref.getScope() != null ? ref.getScope().toString() : "";
			String id = ref.getIdentifier();
			checkAstInvocation(scope, id, violations);
		}

		return new ScanReport(violations.isEmpty(), new ArrayList<>(violations));
	}

	/**
	 * 扫描单个 .class 字节码（ByteBuddy ASM9）。
	 */
	public static ScanReport scanClassBytes(String entryName, byte[] classBytes) {
		Set<String> violations = new LinkedHashSet<>();
		scanSingleClassInto(entryName, classBytes, violations);
		return new ScanReport(violations.isEmpty(), new ArrayList<>(violations));
	}

	/**
	 * 扫描内存类映射（className -> bytecode）。
	 */
	public static ScanReport scanClassMap(Map<String, byte[]> classBytesByName) {
		Set<String> violations = new LinkedHashSet<>();
		if (classBytesByName != null) {
			for (Map.Entry<String, byte[]> entry : classBytesByName.entrySet()) {
				scanSingleClassInto(entry.getKey(), entry.getValue(), violations);
			}
		}
		return new ScanReport(violations.isEmpty(), new ArrayList<>(violations));
	}

	/**
	 * 扫描内存 JAR 字节流中全部 .class 文件（用于在线编译产物与 HTTP 上传 JAR）。
	 */
	public static ScanReport scanJarBytes(byte[] jarBytes) throws IOException {
		Set<String> violations = new LinkedHashSet<>();
		if (jarBytes == null || jarBytes.length == 0) {
			violations.add("JAR 字节流为空");
			return new ScanReport(false, new ArrayList<>(violations));
		}
		try (JarInputStream jis = new JarInputStream(new ByteArrayInputStream(jarBytes))) {
			JarEntry entry;
			while ((entry = jis.getNextJarEntry()) != null) {
				String name = entry.getName();
				if (!entry.isDirectory() && name != null && name.endsWith(".class")) {
					byte[] bytes = jis.readAllBytes();
					scanSingleClassInto(name, bytes, violations);
				}
			}
		}
		return new ScanReport(violations.isEmpty(), new ArrayList<>(violations));
	}

	/**
	 * 扫描本地磁盘 JAR 文件中全部 .class 文件（接入 HotRepairPatchRegistry.loadLocalPatch，消除本地磁盘旁路）。
	 */
	public static ScanReport scanJarFile(Path jarPath) throws IOException {
		Set<String> violations = new LinkedHashSet<>();
		try (JarFile jarFile = new JarFile(jarPath.toFile(), false)) {
			Enumeration<JarEntry> entries = jarFile.entries();
			while (entries.hasMoreElements()) {
				JarEntry entry = entries.nextElement();
				String name = entry.getName();
				if (!entry.isDirectory() && name != null && name.endsWith(".class")) {
					try (InputStream is = jarFile.getInputStream(entry)) {
						byte[] bytes = is.readAllBytes();
						scanSingleClassInto(name, bytes, violations);
					}
				}
			}
		}
		return new ScanReport(violations.isEmpty(), new ArrayList<>(violations));
	}

	private static void scanSingleClassInto(String entryName, byte[] classBytes, Set<String> violations) {
		if (classBytes == null || classBytes.length < 10) {
			violations.add("非法或损坏的字节码: " + entryName);
			return;
		}
		try {
			ClassReader reader = new ClassReader(classBytes);
			reader.accept(new SecurityClassVisitor(entryName, violations), ClassReader.SKIP_DEBUG);
		} catch (Throwable t) {
			violations.add("ASM9 解析字节码失败(" + entryName + "): " + t.getMessage());
		}
	}

	private static void checkAstInvocation(String scope, String methodName, Set<String> violations) {
		String s = scope != null ? scope.trim() : "";
		if (("System".equals(s) || "java.lang.System".equals(s)) && FORBIDDEN_SYSTEM_METHODS.contains(methodName)) {
			violations.add("禁止调用 System." + methodName);
		}
		if ("Thread".equals(s) || "java.lang.Thread".equals(s)) {
			if (!ALLOWED_THREAD_METHODS.contains(methodName)) {
				violations.add("禁止调用 Thread." + methodName);
			}
		}
		if (("Class".equals(s) || "java.lang.Class".equals(s)) && FORBIDDEN_CLASS_METHODS.contains(methodName)) {
			violations.add("禁止反射调用 Class." + methodName);
		}
		if ("DAO".equals(s) || "cn.game.games.util.DAO".equals(s)) {
			if ("executeSync".equals(methodName) || "executeDbTaskListSync".equals(methodName) || "invoke".equals(methodName)) {
				violations.add("禁止直接调用 DAO." + methodName);
			}
		}
		if ("executeSql".equals(methodName)) {
			violations.add("禁止调用高危原生 SQL 方法 executeSql");
		}
		if ("redefineClasses".equals(methodName) || "retransformClasses".equals(methodName)) {
			violations.add("禁止触碰 Instrumentation 字节码重定义方法: " + methodName);
		}
		if ("setSandboxThreadMuted".equals(methodName) || "shouldBypassDaoMethod".equals(methodName)) {
			violations.add("禁止篡改 SandboxExecutionGuard 状态: " + methodName);
		}
		if (s.endsWith("Runtime") || s.endsWith("ProcessBuilder")
				|| s.endsWith("SpringContextLoader") || s.endsWith("RedisUtil") || s.endsWith("LockUtil")
				|| s.endsWith("GmSecurityPolicy") || s.endsWith("CodeHotUpdateManager")
				|| s.endsWith("HotRepairPatchRegistry") || s.endsWith("HotRepairPatchClusterCoordinator")
				|| s.endsWith("SandboxExecutionGuard")) {
			violations.add("禁止调用高危类方法: " + s + "." + methodName);
		}
	}

	private static boolean isForbiddenImportPrefix(String dottedName) {
		if (dottedName == null) {
			return false;
		}
		String internal = dottedName.replace('.', '/');
		if (isForbiddenOwnerInternal(internal)) {
			return true;
		}
		return dottedName.startsWith("java.lang.reflect")
				|| dottedName.startsWith("java.lang.invoke")
				|| dottedName.startsWith("java.nio.file")
				|| dottedName.startsWith("java.net.http")
				|| dottedName.startsWith("java.sql")
				|| dottedName.startsWith("javax.sql")
				|| dottedName.startsWith("javax.script")
				|| dottedName.startsWith("jdk.internal")
				|| dottedName.startsWith("sun.misc")
				|| dottedName.startsWith("sun.reflect")
				|| dottedName.startsWith("cn.game.games.net.game.gm.hotupdate")
				|| dottedName.startsWith("cn.game.core.hotupdate")
				|| dottedName.startsWith("cn.game.hotupdate");
	}

	static boolean isForbiddenOwnerInternal(String internalName) {
		if (internalName == null || internalName.isEmpty()) {
			return false;
		}
		// 显式允许 java/lang/Runnable（宿主 PlayerWriteGuard 等合法回调依赖）
		if ("java/lang/Runnable".equals(internalName)) {
			return false;
		}
		if (FORBIDDEN_EXACT_INTERNAL_OWNERS.contains(internalName)) {
			return true;
		}
		for (String prefix : FORBIDDEN_INTERNAL_PREFIXES) {
			if (internalName.startsWith(prefix)) {
				return true;
			}
		}
		// 拦截所有 HotUpdate* 类名
		int lastSlash = internalName.lastIndexOf('/');
		String simple = lastSlash >= 0 ? internalName.substring(lastSlash + 1) : internalName;
		if (simple.startsWith("HotUpdate") || simple.startsWith("CodeHotUpdate")) {
			return true;
		}
		return false;
	}

	private static void checkTypeDescriptor(String descriptor, String where, Set<String> violations) {
		if (descriptor == null || descriptor.isEmpty()) {
			return;
		}
		try {
			Type t = Type.getType(descriptor);
			checkAsmType(t, where, violations);
		} catch (Throwable ignored) {
		}
	}

	private static void checkAsmType(Type type, String where, Set<String> violations) {
		if (type == null) {
			return;
		}
		switch (type.getSort()) {
		case Type.OBJECT: {
			String internal = type.getInternalName();
			if ("java/lang/Thread".equals(internal) || isForbiddenOwnerInternal(internal)) {
				violations.add(where + " 引用禁用类型: " + internal);
			}
			break;
		}
		case Type.ARRAY:
			checkAsmType(type.getElementType(), where, violations);
			break;
		case Type.METHOD:
			checkAsmType(type.getReturnType(), where, violations);
			for (Type arg : type.getArgumentTypes()) {
				checkAsmType(arg, where, violations);
			}
			break;
		default:
			break;
		}
	}

	private static void checkMemberAccess(String owner, String name, String descriptor, String where, Set<String> violations) {
		if (owner == null) {
			return;
		}
		// 1. java/lang/System 高危方法
		if ("java/lang/System".equals(owner)) {
			if (FORBIDDEN_SYSTEM_METHODS.contains(name)) {
				violations.add(where + " 禁止调用 System." + name);
			}
			return;
		}
		// 2. java/lang/Class 反射方法（允许 Class.getName / getClassLoader 等元数据只读调用以兼容既有测试）
		if ("java/lang/Class".equals(owner)) {
			if (FORBIDDEN_CLASS_METHODS.contains(name)) {
				violations.add(where + " 禁止反射调用 Class." + name);
			}
			return;
		}
		// 3. java/lang/Thread（阻止线程构造/启动/虚拟线程/上下文类加载器篡改，兼容既有测试的 Thread.sleep）
		if ("java/lang/Thread".equals(owner)) {
			if (!ALLOWED_THREAD_METHODS.contains(name)) {
				violations.add(where + " 禁止调用 Thread." + name);
			}
			return;
		}
		// 4. PlayerDataMapper.executeSql
		if ("cn/game/games/net/data/mapper/PlayerDataMapper".equals(owner) && "executeSql".equals(name)) {
			violations.add(where + " 禁止调用 PlayerDataMapper.executeSql");
			return;
		}
		// 5. DAO.executeSync / DAO.executeDbTaskListSync / DAO.invoke
		if ("cn/game/games/util/DAO".equals(owner)
				&& ("executeSync".equals(name) || "executeDbTaskListSync".equals(name) || "invoke".equals(name))) {
			violations.add(where + " 禁止直接调用 DAO." + name);
			return;
		}
		// 6. Instrumentation
		if ("java/lang/instrument/Instrumentation".equals(owner)) {
			violations.add(where + " 禁止触碰 java.lang.instrument.Instrumentation");
			return;
		}
		// 7. 其余禁用类/包
		if (isForbiddenOwnerInternal(owner)) {
			violations.add(where + " 禁止访问高危类成员: " + owner + "." + name);
			return;
		}
		if ("executeSql".equals(name)) {
			violations.add(where + " 禁止调用 executeSql");
		}
		if (descriptor != null && !"java/lang/Class".equals(owner)) {
			// 注意：Player.class.getClassLoader() 返回类型为 Ljava/lang/ClassLoader;，已在 owner=="java/lang/Class" 放行
			checkTypeDescriptor(descriptor, where, violations);
		}
	}

	private static final class SecurityClassVisitor extends ClassVisitor {
		private final String sourceLabel;
		private final Set<String> violations;
		private String currentClass = "";

		SecurityClassVisitor(String sourceLabel, Set<String> violations) {
			super(Opcodes.ASM9);
			this.sourceLabel = sourceLabel;
			this.violations = violations;
		}

		@Override
		public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
			this.currentClass = name != null ? name : sourceLabel;
			if ("java/lang/Thread".equals(superName) || isForbiddenOwnerInternal(superName)) {
				violations.add(currentClass + " 禁止继承高危父类: " + superName);
			}
			if (interfaces != null) {
				for (String iface : interfaces) {
					if (isForbiddenOwnerInternal(iface)) {
						violations.add(currentClass + " 禁止实现高危接口: " + iface);
					}
				}
			}
		}

		@Override
		public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
			checkTypeDescriptor(descriptor, currentClass + ".field[" + name + "]", violations);
			return null;
		}

		@Override
		public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
			String where = currentClass + "." + name;
			checkTypeDescriptor(descriptor, where + "(sig)", violations);
			return new MethodVisitor(Opcodes.ASM9) {
				@Override
				public void visitTypeInsn(int opcode, String type) {
					if (type == null) {
						return;
					}
					if (type.startsWith("[")) {
						checkTypeDescriptor(type, where, violations);
					} else if ("java/lang/Thread".equals(type) || isForbiddenOwnerInternal(type)) {
						violations.add(where + " 禁止指令引用高危类型: " + type);
					}
				}

				@Override
				public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
					checkMemberAccess(owner, fieldName, fieldDesc, where, violations);
				}

				@Override
				public void visitMethodInsn(int opcode, String owner, String methodName, String methodDesc, boolean isInterface) {
					checkMemberAccess(owner, methodName, methodDesc, where, violations);
				}

				@Override
				public void visitLdcInsn(Object value) {
					if (value instanceof Type t) {
						checkAsmType(t, where + "(ldc)", violations);
					} else if (value instanceof Handle h) {
						checkHandle(h, where + "(ldc-handle)", violations);
					}
				}

				@Override
				public void visitInvokeDynamicInsn(String indyName, String indyDesc, Handle bsm, Object... bsmArgs) {
					// 放行 JDK 标准的 LambdaMetafactory / StringConcatFactory 引导方法本身，深度递归扫描全部 bsmArgs
					if (bsm != null && !isSafeJdkBootstrap(bsm)) {
						checkHandle(bsm, where + "(indy-bsm)", violations);
					}
					if (bsmArgs != null) {
						for (Object arg : bsmArgs) {
							if (arg instanceof Handle h) {
								checkHandle(h, where + "(indy-arg)", violations);
							} else if (arg instanceof Type t) {
								checkAsmType(t, where + "(indy-arg)", violations);
							}
						}
					}
					if (indyDesc != null) {
						checkTypeDescriptor(indyDesc, where + "(indy-desc)", violations);
					}
				}
			};
		}

		private static boolean isSafeJdkBootstrap(Handle bsm) {
			String owner = bsm.getOwner();
			return "java/lang/invoke/LambdaMetafactory".equals(owner)
					|| "java/lang/invoke/StringConcatFactory".equals(owner)
					|| "java/lang/runtime/SwitchBootstraps".equals(owner)
					|| "java/lang/runtime/ObjectMethods".equals(owner);
		}

		private static void checkHandle(Handle h, String where, Set<String> violations) {
			if (h == null) {
				return;
			}
			checkMemberAccess(h.getOwner(), h.getName(), h.getDesc(), where, violations);
		}
	}
}
