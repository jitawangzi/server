package cn.game.games.core.guard.cleanroom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LiteralStringValueExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.PatternExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.IntersectionType;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.ast.type.UnionType;
import com.github.javaparser.ast.type.WildcardType;

/**
 * 基于 JavaParser AST 的双盲净室测试源码白盒越界引用与假绿空壳断言静态门禁。
 * <p>
 * 核心拦截能力：
 * <ul>
 *   <li>剥离 UTF-8 BOM 并开启 JLS §3.3 Unicode 转义预解码，封堵词法编码绕过；</li>
 *   <li>拦截反射、{@code java.lang.invoke}/{@code MethodHandles}/{@code VarHandle}、{@code java.lang.foreign}、{@code javax.script}、
 *       {@code Runtime}/{@code ProcessBuilder}/{@code VirtualMachine}、Spring/Apache 反射工具、全限定 {@code Unsafe} 及方法引用后门；</li>
 *   <li>严格绑定 {@code Assertions}/{@code Assert}/{@code MatcherAssert}/{@code InProcessAcceptanceKit} 至规范全限定包名，
 *       拦截同文件或外包同名类遮蔽伪造，以及局部声明同名 {@code ensureHandlerRegistered}/{@code executeContractCase}/{@code executeMatrixRow}；</li>
 *   <li>封堵 {@code Player} 全部批量/替换模块入口（{@code getModules}/{@code getAllModule}/{@code getModuleSorted}/{@code setModules}/
 *       {@code getGoodsModule}/{@code getAllGoodsModule}）及命中禁用策略的强类型 {@code get*Module()} 访问器，并传播 {@code var} 别名污染；</li>
 *   <li>全位置扫描继承/实现/记录组件/枚举/泛型边界 {@code TypeParameter}/{@code throws}/注解/{@code switch} 模式匹配、
 *       局部与字段常量字符串折叠拼接、括号与 {@code this.} 作用域以及跨嵌套闭包变量捕获；</li>
 *   <li>拦截空文件、空壳 {@code @Test}、{@code if (false)}/{@code if (!true)} 死代码、未调用 Lambda、变量重赋值空回调、
 *       重载方法引用空壳，以及带早退或裸 {@code try-finally { return; }} 吞没 {@code AssertionError/Error/Throwable} 的违规写法。</li>
 * </ul>
 * </p>
 */
public final class CleanRoomIsolationVerifier {

	/** AST 递归遍历最大深度上限（防超深嵌套源码引发 StackOverflowError） */
	private static final int MAX_AST_DEPTH = 64;

	/** 严禁在净室契约测试中出现的高置信度反射、类加载、Instrumentation 桥接与 MethodHandles 后门方法名（P0-1 / T1-01） */
	private static final Set<String> FORBIDDEN_REFLECTION_METHODS = Set.of(
			"forName",
			"loadClass",
			"findClass",
			"defineClass",
			"getDeclaredClasses",
			"getRecordComponents",
			"getEnumConstants",
			"getNestMembers",
			"getDeclaredField",
			"getDeclaredFields",
			"getDeclaredMethod",
			"getDeclaredMethods",
			"getMethod",
			"getDeclaredConstructor",
			"getDeclaredConstructors",
			"setAccessible",
			"trySetAccessible",
			"addOpens",
			"publicLookup",
			"privateLookupIn",
			"findVirtual",
			"findStatic",
			"findGetter",
			"findSetter",
			"findVarHandle",
			"findStaticGetter",
			"findStaticSetter",
			"findStaticVarHandle",
			"findSpecial",
			"findConstructor",
			"unreflect",
			"unreflectGetter",
			"unreflectSetter",
			"unreflectVarHandle",
			"getInstrumentation",
			"probeAgent",
			"getAllLoadedClasses",
			"retransformClasses",
			"addTransformer",
			"tryToReadFieldValue",
			"tryToLoadClass",
			"invokeMethod",
			"getPropertyValue",
			"setPropertyValue",
			"findField",
			"findFields",
			"findFieldByName",
			"findMethod",
			"findMethods",
			"getFieldValue",
			"setField",
			"invokePublic",
			"findSubclasses",
			"findMethodByArgs",
			"lookupInstanceMethod",
			"invokeMethodHandle");

	/** 需结合接收者或参数上下文判定的反射方法名（避免误杀 Protobuf msg.getField(FieldDescriptor) 或业务 cache.lookup(id)，P2-4 / T1-01） */
	private static final Set<String> CONTEXTUAL_REFLECTION_METHODS = Set.of(
			"lookup",
			"getField",
			"getFields",
			"getMethods",
			"getConstructor",
			"getConstructors",
			"getClasses",
			"newInstance",
			"invoke");

	/** 允许合法调用静态 {@code newInstance()} 的标准 JDK 非反射工厂类名白名单（T1-09） */
	private static final Set<String> SAFE_JDK_FACTORY_SIMPLE_NAMES = Set.of(
			"DocumentBuilderFactory",
			"SAXParserFactory",
			"TransformerFactory",
			"XMLInputFactory",
			"KeyFactory",
			"SecretKeyFactory",
			"CertificateFactory");

	/** 反射句柄与元编程类型简单名集合（用于追踪 {@code Class<?>}/{@code Method}/{@code Field}/{@code Constructor} 等变量，T1-01） */
	private static final Set<String> REFLECTION_HANDLE_TYPE_SIMPLES = Set.of(
			"Class",
			"Method",
			"Field",
			"Constructor",
			"MethodHandle",
			"VarHandle",
			"AccessibleObject",
			"Member",
			"ClassLoader",
			"Module");

	/** 严禁调用的反射工具、Instrumentation 桥接、JUnit/Spring 私有访问器、FFM、脚本引擎与进程类型简单名（P0-1） */
	private static final Set<String> FORBIDDEN_REFLECTION_UTILITY_TYPES = Set.of(
			"Unsafe",
			"DynamicGuardAgentBridge",
			"HotUpdateInstrumentationBridge",
			"ReflectionSupport",
			"DirectFieldAccessor",
			"BeanWrapperImpl",
			"PropertyAccessorFactory",
			"AopUtils",
			"ReflectionTestUtils",
			"ReflectionUtils",
			"AopTestUtils",
			"BeanUtils",
			"FieldUtils",
			"MethodUtils",
			"ConstructorUtils",
			"MethodHandles",
			"MethodHandle",
			"MethodType",
			"VarHandle",
			"LambdaMetafactory",
			"Instrumentation",
			"MemorySegment",
			"Linker",
			"SymbolLookup",
			"ProcessBuilder",
			"Runtime",
			"ServiceLoader",
			"Introspector",
			"ScriptEngineManager",
			"Whitebox",
			"PowerMockito",
			"VirtualMachine",
			"Invokers",
			"ClassHelper",
			"MethodHandleUtils",
			"BeanMap",
			"BeanUtil",
			"SpelExpressionParser");

	/** 严禁出现的底层内存操作全限定类型 */
	private static final Set<String> FORBIDDEN_UNSAFE_FQCNS = Set.of(
			"sun.misc.Unsafe",
			"jdk.internal.misc.Unsafe");

	/** 严禁导入的底层反射、JUnit 反射支持、方法句柄、脚本引擎、Attach 与外部内存访问包前缀 */
	private static final Set<String> FORBIDDEN_REFLECTION_IMPORT_PREFIXES = Set.of(
			"java.lang.reflect",
			"java.lang.invoke",
			"java.lang.foreign",
			"java.beans",
			"javax.script",
			"sun.reflect",
			"jdk.internal.reflect",
			"com.sun.tools.attach",
			"org.junit.platform.commons.support",
			"cn.game.util.reflect");

	/** Player 上严禁在净室测试中调用的批量模块表/替换/动态初始化模块入口（P0-1 / P2-3 / T1-08） */
	private static final Set<String> FORBIDDEN_PLAYER_BULK_MODULE_METHODS = Set.of(
			"getModules",
			"getModuleSorted",
			"getAllModule",
			"setModules",
			"getGoodsModule",
			"getAllGoodsModule",
			"createBasePlayerModuleInstance",
			"initPlayerModule",
			"initModule",
			"initModuleCheck");

	/** 视为能够吞没 JUnit 断言或第一阶段架构不变量错误的异常类型名 */
	private static final Set<String> ASSERTION_SWALLOWING_TYPES = Set.of(
			"Throwable",
			"Error",
			"AssertionError",
			"AssertionFailedError",
			"MultipleFailuresError",
			"ComparisonFailure",
			"ArchitectureInvariantError",
			"java.lang.Throwable",
			"java.lang.Error",
			"java.lang.AssertionError",
			"org.opentest4j.AssertionFailedError",
			"org.opentest4j.MultipleFailuresError",
			"org.junit.ComparisonFailure",
			"cn.game.core.guard.ArchitectureInvariantError");

	/** 唯一允许传入 XxxHandler::new 的处理器注册工具类全限定名 */
	private static final String ACCEPTANCE_KIT_FQCN = "cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit";
	/** 唯一允许传入 XxxHandler::new 的处理器注册工具类简单名 */
	private static final String ACCEPTANCE_KIT_SIMPLE = "InProcessAcceptanceKit";
	/** InProcessAcceptanceKit 所在规范包名 */
	private static final String ACCEPTANCE_KIT_PACKAGE = "cn.game.games.net.game.gm.acceptance";

	/** 规范可信断言框架全限定名集合 */
	private static final Set<String> TRUSTED_ASSERTION_FQCNS = Set.of(
			"org.junit.jupiter.api.Assertions",
			"org.junit.Assert",
			"org.assertj.core.api.Assertions",
			"org.hamcrest.MatcherAssert",
			ACCEPTANCE_KIT_FQCN);

	/** 可信框架类型简单名 -> 合法规范全限定名集合（封堵 import com.evil.Assertions / 同包伪造类欺骗） */
	private static final Map<String, Set<String>> CANONICAL_FQCNS_BY_SIMPLE = Map.of(
			"Assertions", Set.of("org.junit.jupiter.api.Assertions", "org.assertj.core.api.Assertions"),
			"Assert", Set.of("org.junit.Assert"),
			"MatcherAssert", Set.of("org.hamcrest.MatcherAssert"),
			ACCEPTANCE_KIT_SIMPLE, Set.of(ACCEPTANCE_KIT_FQCN));

	/** 可信框架类型简单名 -> 允许的通配导入包名集合 */
	private static final Map<String, Set<String>> CANONICAL_PACKAGES_BY_SIMPLE = Map.of(
			"Assertions", Set.of("org.junit.jupiter.api", "org.assertj.core.api"),
			"Assert", Set.of("org.junit"),
			"MatcherAssert", Set.of("org.hamcrest"),
			ACCEPTANCE_KIT_SIMPLE, Set.of(ACCEPTANCE_KIT_PACKAGE));

	/** 禁止在测试源码内部以同名类型遮蔽或从非规范包导入的可信框架类型简名 */
	private static final Set<String> SHADOW_FORBIDDEN_TYPE_NAMES = CANONICAL_FQCNS_BY_SIMPLE.keySet();

	/** 禁止在测试源码内部以同名变量/字段/参数遮蔽可信框架类名或安全工厂类名 */
	private static final Set<String> SHADOW_FORBIDDEN_VAR_NAMES = Set.of(
			"Assertions",
			"Assert",
			"MatcherAssert",
			ACCEPTANCE_KIT_SIMPLE,
			"DocumentBuilderFactory",
			"SAXParserFactory",
			"TransformerFactory",
			"XMLInputFactory",
			"KeyFactory",
			"SecretKeyFactory",
			"CertificateFactory");

	/** 禁止在测试源码内部以同名方法遮蔽的豁免、串行域执行或契约执行入口方法名（T1-02） */
	private static final Set<String> SHADOW_FORBIDDEN_METHOD_NAMES = Set.of(
			"ensureHandlerRegistered",
			"executeContractCase",
			"executeMatrixRow",
			"runWithEntity",
			"callWithEntity",
			"callWithExemption",
			"assertThrows",
			"assertDoesNotThrow",
			"assertAll",
			"assertTimeout",
			"assertTimeoutPreemptively",
			"fail");

	/** AssertJ 必须链式衔接终结断言方法的构建器入口（裸调 assertThat(x); 不构成有效断言，T1-03） */
	private static final Set<String> ASSERTJ_BUILDER_ENTRY_METHODS = Set.of(
			"assertThat",
			"assertThatThrownBy",
			"assertThatCode",
			"assertThatObject",
			"assertThatExceptionOfType",
			"assertThatIllegalArgumentException",
			"assertThatIllegalStateException",
			"assertThatNullPointerException",
			"assertThatIOException",
			"assertThatRuntimeException");

	/** AssertJ 允许作为有效终结断言的动词前缀集合（白名单策略，封堵 .toString()/.hashCode()/.descriptionText()/.asInstanceOf() 等绕过，P1-1） */
	private static final Set<String> ASSERTJ_TERMINAL_PREFIXES = Set.of(
			"is",
			"has",
			"contains",
			"doesNot",
			"satisfies",
			"startsWith",
			"endsWith",
			"matches",
			"allSatisfy",
			"anySatisfy",
			"noneSatisfy",
			"allMatch",
			"anyMatch",
			"noneMatch",
			"zipSatisfy",
			"returns",
			"fail");

	/** 虽然前缀匹配但并非 AssertJ 终结断言的方法黑名单（如 Object.hashCode，P1-1） */
	private static final Set<String> ASSERTJ_FALSE_TERMINAL_METHODS = Set.of(
			"hashCode",
			"isEmptyOrNull",
			"descriptionText",
			"actual",
			"info",
			"toString",
			"getClass",
			"equals",
			"asInstanceOf");

	/** 可信静态断言导入包前缀 */
	private static final Set<String> TRUSTED_STATIC_ASSERTION_PREFIXES = Set.of(
			"org.junit.jupiter.api.Assertions.",
			"org.junit.Assert.",
			"org.assertj.core.api.Assertions.",
			"org.hamcrest.MatcherAssert.",
			ACCEPTANCE_KIT_FQCN + ".");

	/** 规范可信断言框架标准方法名白名单（防止 wildcard 静态导入下误将非标准 assertFoo 放行） */
	private static final Set<String> CANONICAL_TRUSTED_ASSERTION_METHOD_NAMES = Set.of(
			"assertTrue", "assertFalse", "assertNull", "assertNotNull",
			"assertEquals", "assertNotEquals", "assertSame", "assertNotSame",
			"assertArrayEquals", "assertIterableEquals", "assertLinesMatch",
			"assertAll", "assertThrows", "assertThrowsExactly", "assertDoesNotThrow",
			"assertTimeout", "assertTimeoutPreemptively", "assertInstanceOf",
			"assertThat", "assertThatThrownBy", "assertThatCode", "assertThatObject",
			"assertThatExceptionOfType", "assertThatIllegalArgumentException",
			"assertThatIllegalStateException", "assertThatNullPointerException",
			"assertThatIOException", "assertThatRuntimeException", "assertThatNoException",
			"fail",
			"assertProtocolSuccess", "assertErrorCode", "assertResourceDelta",
			"assertHasRewardEvent", "assertModuleFieldEquals");

	/** 直接执行传入 Lambda 参数的已知框架方法名（用于区分真实执行的断言 Lambda 与未调用的空壳赋值 Lambda） */
	private static final Set<String> EXECUTING_LAMBDA_HOST_METHODS = Set.of(
			"assertThrows",
			"assertDoesNotThrow",
			"assertAll",
			"assertTimeout",
			"assertTimeoutPreemptively",
			"executeContractCase",
			"executeMatrixRow",
			"runWithEntity",
			"callWithEntity",
			"callWithExemption");

	/** 函数式接口触发执行方法名集合 */
	private static final Set<String> FUNCTIONAL_INVOCATION_METHODS = Set.of(
			"run", "call", "get", "apply", "accept", "test", "execute");

	/** 同包后缀启发式豁免的公共框架安全类名 */
	private static final Set<String> SAFE_FRAMEWORK_SIMPLE_NAMES = Set.of(
			"PlayerHelper",
			"BasePlayerModule",
			"GameBaseHandler",
			"ProtocolSimulationService",
			"PlayerInspectService",
			"DateUtil",
			"JsonUtil",
			"CborSnappyUtil",
			"ModuleAcceptanceEngine",
			"InJvmMutationEngine",
			"PlayerData");

	private CleanRoomIsolationVerifier() {
	}

	/**
	 * 校验磁盘上的单个测试 Java 源码文件。
	 *
	 * @param javaFile 待检测试文件路径
	 * @param policy 净室隔离校验策略
	 * @return 检出的全部违规列表（无违规返回空列表）
	 * @throws IOException 读取源码文件失败时抛出
	 */
	public static List<CleanRoomViolation> verifyFile(Path javaFile, CleanRoomIsolationPolicy policy) throws IOException {
		String code = Files.readString(javaFile, StandardCharsets.UTF_8);
		Path fileName = javaFile.getFileName();
		String sourceName = fileName != null ? fileName.toString() : javaFile.toString();
		return verifySource(sourceName, code, policy);
	}

	/**
	 * 校验内存中的测试 Java 源码文本。
	 *
	 * @param sourceName 源码文件名或标识
	 * @param sourceCode Java 源码正文
	 * @param policy 净室隔离校验策略
	 * @return 检出的全部违规列表（无违规返回空列表）
	 */
	public static List<CleanRoomViolation> verifySource(
			String sourceName,
			String sourceCode,
			CleanRoomIsolationPolicy policy) {
		if (policy == null) {
			throw new IllegalArgumentException("CleanRoomIsolationPolicy 不能为空");
		}
		String normalizedSource = stripUtf8Bom(sourceCode == null ? "" : sourceCode);
		ParserConfiguration cfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)
				.setPreprocessUnicodeEscapes(true);
		JavaParser parser = new JavaParser(cfg);
		ParseResult<CompilationUnit> parseResult = parser.parse(normalizedSource);
		if (!parseResult.isSuccessful() || parseResult.getResult().isEmpty()) {
			return List.of(new CleanRoomViolation(
					CleanRoomViolationKind.SYNTAX_PARSE_ERROR,
					sourceName,
					"<file>",
					1,
					"JavaParser",
					"测试源码存在 Java 语法错误: " + parseResult.getProblems()));
		}

		CompilationUnit cu = parseResult.getResult().get();
		List<CleanRoomViolation> violations = new ArrayList<>();

		if (policy.enforceNonEmptyAssertions() && cu.getTypes().isEmpty()) {
			violations.add(new CleanRoomViolation(
					CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
					sourceName,
					"<file>",
					1,
					"<empty>",
					"测试源码为空文件或不含任何类型声明，严禁空文件绕过净室门禁"));
			return List.copyOf(violations);
		}

		TrustedAssertionImports assertionImports = buildTrustedAssertionImports(cu);
		ForbiddenSymbolIndex symbolIndex = buildForbiddenSymbolIndex(cu, policy, assertionImports);

		checkShadowingDeclarationsAndImports(cu, sourceName, violations);
		checkImports(cu, sourceName, policy, symbolIndex, violations);
		checkReflectionBackdoors(cu, sourceName, violations);
		if (policy.enforceProtocolBlackbox()) {
			checkForbiddenImplementationCoupling(cu, sourceName, symbolIndex, violations);
		}
		checkSwallowedAssertionErrors(cu, sourceName, assertionImports, violations);
		if (policy.enforceNonEmptyAssertions()) {
			checkNonEmptyAssertions(cu, sourceName, assertionImports, violations);
		}
		return List.copyOf(violations);
	}

	/**
	 * 断言源码完全满足净室隔离契约，存在任何违规时抛出带明细清单的 {@link AssertionError}。
	 *
	 * @param sourceName 源码标识
	 * @param sourceCode 源码正文
	 * @param policy 校验策略
	 */
	public static void assertCleanRoomCompliant(
			String sourceName,
			String sourceCode,
			CleanRoomIsolationPolicy policy) {
		List<CleanRoomViolation> violations = verifySource(sourceName, sourceCode, policy);
		if (!violations.isEmpty()) {
			throw new AssertionError(formatViolations(violations));
		}
	}

	/**
	 * 将已检出的违规列表格式化为可直接抛出的门禁诊断文本，避免调用方重复解析源码。
	 *
	 * @param violations 非空违规列表
	 * @return 格式化门禁诊断消息
	 */
	public static String formatViolations(List<CleanRoomViolation> violations) {
		StringBuilder sb = new StringBuilder("净室双盲隔离 AST 门禁拦截 (violations=")
				.append(violations.size())
				.append("):");
		for (CleanRoomViolation v : violations) {
			sb.append("\n  [").append(v.kind()).append("] ")
					.append(v.sourceName()).append("#").append(v.enclosingMethod())
					.append("@L").append(v.lineNumber())
					.append(" (").append(v.offendingSymbol()).append("): ")
					.append(v.message());
		}
		return sb.toString();
	}

	private static String stripUtf8Bom(String text) {
		if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
			return text.substring(1);
		}
		return text;
	}

	private static ForbiddenSymbolIndex buildForbiddenSymbolIndex(
			CompilationUnit cu,
			CleanRoomIsolationPolicy policy,
			TrustedAssertionImports assertionImports) {
		String currentPkg = cu.getPackageDeclaration()
				.map(pd -> pd.getNameAsString())
				.orElse("");
		boolean sameAsForbiddenPkg = isInForbiddenPackage(currentPkg, policy.forbiddenPackagePrefixes());
		boolean wildcardForbiddenImport = false;
		boolean hasStaticImportEnsureHandlerRegistered = false;
		boolean hasLocalEnsureHandlerRegisteredMethod = cu.findAll(MethodDeclaration.class).stream()
				.anyMatch(md -> "ensureHandlerRegistered".equals(md.getNameAsString()));

		Set<String> declaredTypeSimpleNames = new HashSet<>();
		for (TypeDeclaration<?> td : cu.findAll(TypeDeclaration.class)) {
			declaredTypeSimpleNames.add(td.getNameAsString());
		}

		Set<String> forbiddenFqcn = new HashSet<>(policy.forbiddenClasses());
		Set<String> forbiddenSimpleNames = new HashSet<>();
		Set<String> explicitlyImportedSafeSimpleNames = new HashSet<>();
		Set<String> allowedHandlerSimpleNamesForRegistration = new HashSet<>();

		for (String fqcn : policy.forbiddenClasses()) {
			String simple = extractSimpleName(fqcn);
			forbiddenSimpleNames.add(simple);
			if (simple.endsWith("Handler")) {
				allowedHandlerSimpleNamesForRegistration.add(simple);
			}
		}

		for (ImportDeclaration imp : cu.getImports()) {
			String impName = imp.getNameAsString();
			if (imp.isStatic()) {
				if (imp.isAsterisk()) {
					if (ACCEPTANCE_KIT_FQCN.equals(impName)) {
						hasStaticImportEnsureHandlerRegistered = true;
					}
				} else if ((ACCEPTANCE_KIT_FQCN + ".ensureHandlerRegistered").equals(impName)) {
					hasStaticImportEnsureHandlerRegistered = true;
				}
				continue;
			}
			if (imp.isAsterisk()) {
				if (isInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())
						|| matchesForbiddenFqcnOrInner(impName, forbiddenFqcn)) {
					wildcardForbiddenImport = true;
				}
			} else if (matchesForbiddenFqcnOrInner(impName, forbiddenFqcn)
					|| isClassInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())) {
				forbiddenFqcn.add(impName);
				String simple = extractSimpleName(impName);
				forbiddenSimpleNames.add(simple);
				if (simple.endsWith("Handler")) {
					allowedHandlerSimpleNamesForRegistration.add(simple);
				}
			} else {
				// 显式从安全包导入的符号（如 AssertHelper、ProtobufHelper）绝不应被同包后缀启发式或同名冲突误伤
				explicitlyImportedSafeSimpleNames.add(extractSimpleName(impName));
			}
		}

		return new ForbiddenSymbolIndex(
				currentPkg,
				sameAsForbiddenPkg || wildcardForbiddenImport,
				hasStaticImportEnsureHandlerRegistered,
				hasLocalEnsureHandlerRegisteredMethod,
				assertionImports,
				forbiddenFqcn,
				forbiddenSimpleNames,
				explicitlyImportedSafeSimpleNames,
				declaredTypeSimpleNames,
				allowedHandlerSimpleNamesForRegistration,
				policy.forbiddenPackagePrefixes());
	}

	private static TrustedAssertionImports buildTrustedAssertionImports(CompilationUnit cu) {
		String currentPkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
		boolean wildcardTrustedStatic = false;
		boolean junit4StaticAssert = false;
		Set<String> importedStaticAssertionMethods = new HashSet<>();
		Map<String, String> explicitTypeImportsBySimple = new HashMap<>();
		Set<String> wildcardTypeImportPackages = new HashSet<>();

		for (ImportDeclaration imp : cu.getImports()) {
			String name = imp.getNameAsString();
			if (imp.isStatic()) {
				if (imp.isAsterisk()) {
					if (TRUSTED_ASSERTION_FQCNS.contains(name)) {
						wildcardTrustedStatic = true;
						if ("org.junit.Assert".equals(name)) {
							junit4StaticAssert = true;
						}
					}
				} else {
					for (String prefix : TRUSTED_STATIC_ASSERTION_PREFIXES) {
						if (name.startsWith(prefix)) {
							importedStaticAssertionMethods.add(extractSimpleName(name));
							if ("org.junit.Assert.".equals(prefix)) {
								junit4StaticAssert = true;
							}
							break;
						}
					}
				}
				continue;
			}
			if (imp.isAsterisk()) {
				wildcardTypeImportPackages.add(name);
			} else {
				explicitTypeImportsBySimple.put(extractSimpleName(name), name);
			}
		}
		return new TrustedAssertionImports(
				currentPkg,
				wildcardTrustedStatic,
				junit4StaticAssert,
				importedStaticAssertionMethods,
				explicitTypeImportsBySimple,
				wildcardTypeImportPackages);
	}

	/**
	 * 拦截测试源码内声明与可信断言/验收工具同名的嵌套/局部类型、从非规范包导入同名欺骗类（如 {@code import com.evil.Assertions;}），
	 * 以及局部声明同名豁免/双轨执行方法以伪造门禁通过。
	 */
	private static void checkShadowingDeclarationsAndImports(
			CompilationUnit cu,
			String sourceName,
			List<CleanRoomViolation> violations) {
		for (ImportDeclaration imp : cu.getImports()) {
			String fqcn = imp.getNameAsString();
			if (imp.isStatic()) {
				if (imp.isAsterisk()) {
					continue;
				}
				String ownerFqcn = stripLastSegment(fqcn);
				String memberName = extractSimpleName(fqcn);
				boolean fromTrustedOwner = TRUSTED_ASSERTION_FQCNS.contains(ownerFqcn);
				if (!fromTrustedOwner) {
					if (SHADOW_FORBIDDEN_METHOD_NAMES.contains(memberName)) {
						CleanRoomViolationKind kind = "ensureHandlerRegistered".equals(memberName)
								? CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING
								: CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION;
						violations.add(new CleanRoomViolation(
								kind,
								sourceName,
								"<imports>",
								lineOf(imp),
								"import static " + fqcn,
								"禁止从非规范类静态导入与豁免/双轨执行同名的方法 (" + fqcn + ") 遮蔽通配可信导入"));
					} else if (memberName.startsWith("assert") || "fail".equals(memberName)) {
						violations.add(new CleanRoomViolation(
								CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
								sourceName,
								"<imports>",
								lineOf(imp),
								"import static " + fqcn,
								"禁止从非规范断言类静态导入 assert*/fail 方法 (" + fqcn + ") 遮蔽可信断言通配导入"));
					}
				}
				continue;
			}
			if (imp.isAsterisk()) {
				continue;
			}
			String simple = extractSimpleName(fqcn);
			Set<String> canonicals = CANONICAL_FQCNS_BY_SIMPLE.get(simple);
			if (canonicals != null && !canonicals.contains(fqcn)) {
				CleanRoomViolationKind kind = ACCEPTANCE_KIT_SIMPLE.equals(simple)
						? CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING
						: CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION;
				violations.add(new CleanRoomViolation(
						kind,
						sourceName,
						"<imports>",
						lineOf(imp),
						fqcn,
						"禁止从非规范包导入与可信框架同名的类型 (" + fqcn + ") 伪造断言或处理器注册豁免"));
			}
		}
		for (TypeDeclaration<?> td : cu.findAll(TypeDeclaration.class)) {
			String simpleName = td.getNameAsString();
			if (SHADOW_FORBIDDEN_TYPE_NAMES.contains(simpleName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						simpleName,
						lineOf(td),
						"type " + simpleName,
						"禁止在净室测试中声明与可信框架同名的类型 (" + simpleName + ") 遮蔽断言或处理器注册校验"));
			}
		}
		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			String methodName = md.getNameAsString();
			if (SHADOW_FORBIDDEN_METHOD_NAMES.contains(methodName)) {
				CleanRoomViolationKind kind = "ensureHandlerRegistered".equals(methodName)
						? CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING
						: CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION;
				violations.add(new CleanRoomViolation(
						kind,
						sourceName,
						methodName,
						lineOf(md),
						"method " + methodName,
						"禁止在净室测试中局部声明同名方法 (" + methodName + ") 伪造处理器注册豁免或空壳断言"));
			}
		}
		for (VariableDeclarator vd : cu.findAll(VariableDeclarator.class)) {
			String varName = vd.getNameAsString();
			if (SHADOW_FORBIDDEN_VAR_NAMES.contains(varName)) {
				CleanRoomViolationKind kind = SAFE_JDK_FACTORY_SIMPLE_NAMES.contains(varName)
						? CleanRoomViolationKind.REFLECTION_BACKDOOR
						: (ACCEPTANCE_KIT_SIMPLE.equals(varName)
								? CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING
								: CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION);
				violations.add(new CleanRoomViolation(
						kind,
						sourceName,
						enclosingMemberName(vd),
						lineOf(vd),
						"var " + varName,
						"禁止在净室测试中声明与可信框架或安全工厂同名的变量/字段 (" + varName + ") 遮蔽静态接收者"));
			}
		}
		for (Parameter p : cu.findAll(Parameter.class)) {
			String paramName = p.getNameAsString();
			if (SHADOW_FORBIDDEN_VAR_NAMES.contains(paramName)) {
				CleanRoomViolationKind kind = SAFE_JDK_FACTORY_SIMPLE_NAMES.contains(paramName)
						? CleanRoomViolationKind.REFLECTION_BACKDOOR
						: (ACCEPTANCE_KIT_SIMPLE.equals(paramName)
								? CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING
								: CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION);
				violations.add(new CleanRoomViolation(
						kind,
						sourceName,
						enclosingMemberName(p),
						lineOf(p),
						"param " + paramName,
						"禁止在净室测试中声明与可信框架或安全工厂同名的参数 (" + paramName + ") 遮蔽静态接收者"));
			}
		}
	}

	private static void checkImports(
			CompilationUnit cu,
			String sourceName,
			CleanRoomIsolationPolicy policy,
			ForbiddenSymbolIndex index,
			List<CleanRoomViolation> violations) {
		if (!policy.enforceProtocolBlackbox()) {
			return;
		}
		for (ImportDeclaration imp : cu.getImports()) {
			String impName = imp.getNameAsString();
			int line = lineOf(imp);
			if (imp.isAsterisk() && !imp.isStatic()
					&& (isInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())
							|| matchesForbiddenFqcnOrInner(impName, index.forbiddenFqcn))) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						"<imports>",
						line,
						impName + ".*",
						"严禁对被隔离业务实现包或实现类内部类使用通配导入"));
				continue;
			}
			if (imp.isStatic()) {
				String ownerCandidate = imp.isAsterisk() ? impName : stripLastSegment(impName);
				if (matchesForbiddenFqcnOrInner(impName, index.forbiddenFqcn)
						|| matchesForbiddenFqcnOrInner(ownerCandidate, index.forbiddenFqcn)
						|| isClassInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())
						|| isClassInForbiddenPackage(ownerCandidate, policy.forbiddenPackagePrefixes())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							"<imports>",
							line,
							"import static " + impName + (imp.isAsterisk() ? ".*" : ""),
							"严禁静态导入被隔离业务实现类成员"));
				}
				continue;
			}
			if (!imp.isAsterisk()
					&& (matchesForbiddenFqcnOrInner(impName, index.forbiddenFqcn)
							|| isClassInForbiddenPackage(impName, policy.forbiddenPackagePrefixes()))) {
				String simple = extractSimpleName(impName);
				if (!simple.endsWith("Handler") || !isOnlyUsedInEnsureHandlerRegistered(cu, simple, impName, index)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							"<imports>",
							line,
							impName,
							"双盲净室测试禁止直接导入被测业务内部实现类（仅豁免 InProcessAcceptanceKit.ensureHandlerRegistered 所需的 Handler 构造器引用）"));
				}
			}
		}
	}

	private static void checkReflectionBackdoors(
			CompilationUnit cu,
			String sourceName,
			List<CleanRoomViolation> violations) {
		for (ImportDeclaration imp : cu.getImports()) {
			String name = imp.getNameAsString();
			String owner = imp.isStatic() && !imp.isAsterisk() ? stripLastSegment(name) : name;
			if (FORBIDDEN_UNSAFE_FQCNS.contains(name)
					|| FORBIDDEN_UNSAFE_FQCNS.contains(owner)
					|| isInForbiddenPackage(name, FORBIDDEN_REFLECTION_IMPORT_PREFIXES)
					|| isClassInForbiddenPackage(name, FORBIDDEN_REFLECTION_IMPORT_PREFIXES)
					|| isClassInForbiddenPackage(owner, FORBIDDEN_REFLECTION_IMPORT_PREFIXES)
					|| FORBIDDEN_REFLECTION_UTILITY_TYPES.contains(extractSimpleName(owner))) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						"<imports>",
						lineOf(imp),
						name,
						"严禁在测试中引入 Unsafe、反射、脚本引擎、进程执行或外部内存访问工具类绕过业务封装"));
			}
		}

		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String typeText = cit.getNameWithScope();
			if (isUnsafeOrReflectionUtilityType(typeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(cit),
						lineOf(cit),
						typeText,
						"严禁引用 Unsafe、反射、脚本引擎、进程执行或 FFM 后门工具类型"));
			}
		}
		for (ClassExpr ce : cu.findAll(ClassExpr.class)) {
			String typeText = stripGenerics(ce.getType().asString());
			if (isUnsafeOrReflectionUtilityType(typeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(ce),
						lineOf(ce),
						ce.toString(),
						"严禁引用 Unsafe 或反射后门类字面量"));
			}
		}
		for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
			String full = fae.toString();
			String scope = fae.getScope().toString();
			if (FORBIDDEN_UNSAFE_FQCNS.contains(full)
					|| isUnsafeOrReflectionUtilityType(scope)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(fae),
						lineOf(fae),
						full,
						"严禁访问 Unsafe 或反射后门工具类成员"));
			}
		}

		Set<String> reflectionHandleVars = collectReflectionHandleVars(cu);
		Set<String> protobufDescriptorVars = collectProtobufDescriptorVars(cu);

		// 封堵方法引用绕过（如 Class::forName、Class::getModule、Field::setAccessible、MethodHandles::lookup、Runtime::getRuntime），
		// 同时对 CONTEXTUAL_REFLECTION_METHODS 复用上下文豁免避免误杀合法 cache::lookup / DocumentBuilderFactory::newInstance
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String id = mre.getIdentifier();
			String scopeText = mre.getScope().toString();
			boolean contextualReflection = CONTEXTUAL_REFLECTION_METHODS.contains(id)
					&& isContextualReflectionMethodRef(mre, id, scopeText, reflectionHandleVars);
			if (FORBIDDEN_REFLECTION_METHODS.contains(id)
					|| contextualReflection
					|| "getModule".equals(id)
					|| isUnsafeOrReflectionUtilityType(scopeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(mre),
						lineOf(mre),
						mre.toString(),
						"双盲净室测试禁止通过方法引用 (" + mre + ") 绕过反射/MethodHandles/Unsafe 禁令"));
			}
		}

		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String methodName = call.getNameAsString();
			String scopeText = call.getScope().map(Expression::toString).orElse("");
			boolean zeroArgClassGetModule = "getModule".equals(methodName) && call.getArguments().isEmpty();
			boolean contextualReflection = CONTEXTUAL_REFLECTION_METHODS.contains(methodName)
					&& isContextualReflectionCall(call, methodName, scopeText, reflectionHandleVars, protobufDescriptorVars);
			boolean assertjReflectiveFieldAccess = isAssertjReflectiveFieldAccessCall(call, methodName);
			if (FORBIDDEN_REFLECTION_METHODS.contains(methodName)
					|| zeroArgClassGetModule
					|| contextualReflection
					|| assertjReflectiveFieldAccess
					|| isUnsafeOrReflectionUtilityType(scopeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止通过反射/MethodHandles/Unsafe/AssertJ字符串字段反射/脚本/进程 API (" + methodName + ") 窥探或篡改私有实现，请改用正式协议与 InProcessAcceptanceKit.inspectModuleField"));
			}
		}
	}

	private static final Set<String> ALWAYS_FORBIDDEN_ASSERTJ_REFLECTIVE_METHODS = Set.of(
			"usingRecursiveComparison",
			"isEqualToComparingFieldByField",
			"isEqualToComparingFieldByFieldRecursively",
			"isEqualToIgnoringGivenFields",
			"isEqualToIgnoringNullFields",
			"usingFieldByFieldElementComparator",
			"usingFieldByFieldElementComparatorOnFields",
			"usingRecursiveFieldByFieldElementComparator",
			"usingRecursiveFieldByFieldElementComparatorIgnoringFields",
			"usingRecursiveFieldByFieldElementComparatorOnFields",
			"usingElementComparatorIgnoringFields",
			"usingElementComparatorOnFields",
			"hasFieldOrProperty",
			"hasFieldOrPropertyWithValue",
			"hasNoNullFieldsOrProperties",
			"hasNoNullFieldsOrPropertiesExcept",
			"hasAllNullFieldsOrProperties",
			"hasAllNullFieldsOrPropertiesExcept",
			"hasOnlyFields",
			"filteredOnNull");

	/**
	 * 识别 AssertJ 底层通过反射读取私有字段的字段名提取与递归对比 API（Fail-Closed：除明确传入 Lambda 或方法引用外一律拦截，
	 * 封堵字符串变量、拼接表达式与 {@code filteredOn("secret", ...)} / {@code isEqualToIgnoringGivenFields} 等旁路）。
	 */
	private static boolean isAssertjReflectiveFieldAccessCall(MethodCallExpr call, String methodName) {
		if (ALWAYS_FORBIDDEN_ASSERTJ_REFLECTIVE_METHODS.contains(methodName)) {
			return true;
		}
		if ("filteredOn".equals(methodName)) {
			if (call.getArguments().isEmpty()) {
				return false;
			}
			Expression first = unwrapEnclosed(call.getArgument(0));
			return !(first instanceof LambdaExpr) && !(first instanceof MethodReferenceExpr);
		}
		if ("extracting".equals(methodName)
				|| "flatExtracting".equals(methodName)
				|| "extractingObject".equals(methodName)
				|| "extractingFromEntries".equals(methodName)) {
			List<Expression> args = call.getArguments();
			if (args.isEmpty()) {
				return false;
			}
			for (int i = 0; i < args.size(); i++) {
				Expression u = unwrapEnclosed(args.get(i));
				if (u instanceof LambdaExpr || u instanceof MethodReferenceExpr) {
					continue;
				}
				// extracting(Obj::getX, InstanceOfAssertFactories.STRING) 第二参为类型工厂时放行
				if (i == 1 && args.size() == 2
						&& ("extracting".equals(methodName) || "extractingObject".equals(methodName))
						&& u.toString().contains("InstanceOfAssertFactories")) {
					continue;
				}
				return true;
			}
		}
		return false;
	}

	/**
	 * 追踪测试源码内声明或经 {@code getClass()}/{@code .class}/{@code getMethod}/{@code getField} 推导得到的反射句柄变量，
	 * 封堵通过 {@code Class<?> cls = player.getClass(); cls.getField(fName);} 与 {@code m.invoke(player)} 的逃逸链（T1-01）。
	 */
	private static Set<String> collectReflectionHandleVars(CompilationUnit cu) {
		Set<String> vars = new HashSet<>();
		for (FieldDeclaration fd : cu.findAll(FieldDeclaration.class)) {
			for (VariableDeclarator vd : fd.getVariables()) {
				if (isReflectionHandleType(vd.getType().asString())) {
					vars.add(vd.getNameAsString());
				}
			}
		}
		for (Parameter p : cu.findAll(Parameter.class)) {
			if (isReflectionHandleType(p.getType().asString())) {
				vars.add(p.getNameAsString());
			}
		}
		List<VariableDeclarator> allDecls = cu.findAll(VariableDeclarator.class);
		List<AssignExpr> allAssigns = cu.findAll(AssignExpr.class);
		for (int pass = 0; pass < 3; pass++) {
			boolean added = false;
			for (VariableDeclarator vd : allDecls) {
				if (isReflectionHandleType(vd.getType().asString())) {
					if (vars.add(vd.getNameAsString())) {
						added = true;
					}
					continue;
				}
				if (vd.getInitializer().isPresent() && isReflectionHandleInitializer(vd.getInitializer().get(), vars)) {
					if (vars.add(vd.getNameAsString())) {
						added = true;
					}
				}
			}
			for (AssignExpr assign : allAssigns) {
				if (isReflectionHandleInitializer(assign.getValue(), vars)) {
					Expression target = unwrapEnclosed(assign.getTarget());
					if (target instanceof NameExpr ne) {
						if (vars.add(ne.getNameAsString())) {
							added = true;
						}
					} else if (target instanceof FieldAccessExpr fae && "this".equals(fae.getScope().toString())) {
						if (vars.add(fae.getNameAsString())) {
							added = true;
						}
					}
				}
			}
			if (!added) {
				break;
			}
		}
		return vars;
	}

	private static boolean isReflectionHandleType(String rawType) {
		if (rawType == null || rawType.isBlank()) {
			return false;
		}
		return REFLECTION_HANDLE_TYPE_SIMPLES.contains(extractSimpleName(stripGenerics(rawType)));
	}

	private static boolean isReflectionHandleInitializer(Expression init, Set<String> knownReflectionVars) {
		Expression unwrapped = unwrapEnclosed(init);
		if (unwrapped instanceof ClassExpr) {
			return true;
		}
		if (unwrapped instanceof CastExpr ce && isReflectionHandleType(ce.getType().asString())) {
			return true;
		}
		if (unwrapped instanceof NameExpr ne && knownReflectionVars.contains(ne.getNameAsString())) {
			return true;
		}
		if (unwrapped instanceof FieldAccessExpr fae && knownReflectionVars.contains(normalizeScopeText(fae))) {
			return true;
		}
		if (unwrapped instanceof MethodCallExpr mc) {
			String name = mc.getNameAsString();
			if ("getClass".equals(name)
					|| "getSuperclass".equals(name)
					|| "getComponentType".equals(name)
					|| "getClassLoader".equals(name)
					|| FORBIDDEN_REFLECTION_METHODS.contains(name)
					|| ("getField".equals(name) && mc.getScope().isPresent()
							&& knownReflectionVars.contains(normalizeScopeText(mc.getScope().get())))
					|| "getConstructor".equals(name)) {
				return true;
			}
		}
		return false;
	}

	private static Set<String> collectProtobufDescriptorVars(CompilationUnit cu) {
		Set<String> vars = new HashSet<>();
		for (FieldDeclaration fd : cu.findAll(FieldDeclaration.class)) {
			for (VariableDeclarator vd : fd.getVariables()) {
				if (isProtobufFieldDescriptorType(vd.getType().asString())) {
					vars.add(vd.getNameAsString());
				}
			}
		}
		for (Parameter p : cu.findAll(Parameter.class)) {
			if (isProtobufFieldDescriptorType(p.getType().asString())) {
				vars.add(p.getNameAsString());
			}
		}
		for (VariableDeclarator vd : cu.findAll(VariableDeclarator.class)) {
			if (isProtobufFieldDescriptorType(vd.getType().asString())) {
				vars.add(vd.getNameAsString());
			} else if (vd.getInitializer().isPresent() && isProtobufDescriptorExpression(vd.getInitializer().get(), vars)) {
				vars.add(vd.getNameAsString());
			}
		}
		return vars;
	}

	private static boolean isProtobufFieldDescriptorType(String rawType) {
		if (rawType == null || rawType.isBlank()) {
			return false;
		}
		return "FieldDescriptor".equals(extractSimpleName(stripGenerics(rawType)));
	}

	private static boolean isProtobufDescriptorExpression(Expression expr, Set<String> descriptorVars) {
		Expression unwrapped = unwrapEnclosed(expr);
		if (unwrapped instanceof NameExpr ne) {
			return descriptorVars.contains(ne.getNameAsString());
		}
		if (unwrapped instanceof FieldAccessExpr fae) {
			return descriptorVars.contains(normalizeScopeText(fae));
		}
		if (unwrapped instanceof MethodCallExpr mc) {
			String name = mc.getNameAsString();
			if (name.startsWith("findFieldBy") && mc.getScope().isPresent()) {
				Expression scope = unwrapEnclosed(mc.getScope().get());
				if (scope instanceof MethodCallExpr scopeCall) {
					String sn = scopeCall.getNameAsString();
					return "getDescriptor".equals(sn) || "getDescriptorForType".equals(sn);
				}
				String scopeStr = normalizeScopeText(scope);
				return descriptorVars.contains(scopeStr)
						|| scopeStr.endsWith("Descriptor")
						|| scopeStr.endsWith("descriptor");
			}
		}
		return false;
	}

	/**
	 * 结合接收者与实参上下文判定通用命名反射调用，对 {@code getField}/{@code invoke}/{@code newInstance} 实行 Fail-Closed 策略，
	 * 仅精准豁免 Protobuf {@code msg.getField(FieldDescriptor)}、带参业务 {@code cache.lookup(id)} 与已知 JDK XML/加密工厂（P2-4 / T1-01 / T1-09）。
	 */
	private static boolean isContextualReflectionCall(
			MethodCallExpr call,
			String methodName,
			String scopeText,
			Set<String> reflectionHandleVars,
			Set<String> protobufDescriptorVars) {
		if (call.getScope().isEmpty()) {
			return true;
		}
		String normalizedScope = normalizeScopeText(call.getScope().get());
		if (scopeText.endsWith(".class")
				|| scopeText.endsWith("getClass()")
				|| scopeText.endsWith("getSuperclass()")
				|| scopeText.endsWith("getComponentType()")
				|| reflectionHandleVars.contains(normalizedScope)
				|| "Class".equals(extractSimpleName(scopeText))
				|| "MethodHandles".equals(extractSimpleName(scopeText))
				|| "Constructor".equals(extractSimpleName(scopeText))
				|| "Field".equals(extractSimpleName(scopeText))
				|| "Method".equals(extractSimpleName(scopeText))) {
			return true;
		}
		Expression unwrappedScope = unwrapEnclosed(call.getScope().get());
		if (unwrappedScope instanceof CastExpr ce && isReflectionHandleType(ce.getType().asString())) {
			return true;
		}
		if ("invoke".equals(methodName)) {
			if (unwrappedScope instanceof MethodCallExpr prevCall) {
				String prevName = prevCall.getNameAsString();
				return FORBIDDEN_REFLECTION_METHODS.contains(prevName)
						|| CONTEXTUAL_REFLECTION_METHODS.contains(prevName);
			}
			return false;
		}
		if ("lookup".equals(methodName)) {
			return call.getArguments().isEmpty();
		}
		if ("getField".equals(methodName)) {
			if (call.getArguments().size() != 1) {
				return true;
			}
			return !isProtobufDescriptorExpression(call.getArgument(0), protobufDescriptorVars);
		}
		if ("getFields".equals(methodName) || "getMethods".equals(methodName)
				|| "getConstructor".equals(methodName) || "getConstructors".equals(methodName)
				|| "getClasses".equals(methodName)) {
			return call.getArguments().isEmpty() || "getConstructor".equals(methodName);
		}
		if ("newInstance".equals(methodName)) {
			return !SAFE_JDK_FACTORY_SIMPLE_NAMES.contains(extractSimpleName(scopeText));
		}
		return true;
	}

	/**
	 * 针对 {@code MethodReferenceExpr} 复用 {@link #CONTEXTUAL_REFLECTION_METHODS} 上下文豁免语义：
	 * 拦截 {@code MethodHandles::lookup}/{@code Class::newInstance}/反射句柄变量等危险引用，
	 * 同时豁免合法的 {@code cache::lookup} 与白名单 JDK 工厂 {@code DocumentBuilderFactory::newInstance}。
	 */
	private static boolean isContextualReflectionMethodRef(
			MethodReferenceExpr mre,
			String methodName,
			String scopeText,
			Set<String> reflectionHandleVars) {
		Expression unwrappedScope = unwrapEnclosed(mre.getScope());
		String normalizedScope = normalizeScopeText(unwrappedScope);
		String simpleScope = extractSimpleName(scopeText);
		if (scopeText.endsWith(".class")
				|| scopeText.endsWith("getClass()")
				|| scopeText.endsWith("getSuperclass()")
				|| scopeText.endsWith("getComponentType()")
				|| reflectionHandleVars.contains(normalizedScope)
				|| "Class".equals(simpleScope)
				|| "MethodHandles".equals(simpleScope)
				|| "Constructor".equals(simpleScope)
				|| "Field".equals(simpleScope)
				|| "Method".equals(simpleScope)
				|| isUnsafeOrReflectionUtilityType(scopeText)) {
			return true;
		}
		if (unwrappedScope instanceof CastExpr ce && isReflectionHandleType(ce.getType().asString())) {
			return true;
		}
		if ("newInstance".equals(methodName)) {
			return !SAFE_JDK_FACTORY_SIMPLE_NAMES.contains(simpleScope);
		}
		if ("lookup".equals(methodName)) {
			// MethodHandles::lookup 及反射句柄变量已在上文拦截；普通业务实例/类型（如 cache::lookup）允许放行
			return false;
		}
		return true;
	}

	private static boolean isUnsafeOrReflectionUtilityType(String rawType) {
		if (rawType == null || rawType.isBlank()) {
			return false;
		}
		String clean = stripGenerics(rawType);
		if (FORBIDDEN_UNSAFE_FQCNS.contains(clean)
				|| isClassInForbiddenPackage(clean, FORBIDDEN_REFLECTION_IMPORT_PREFIXES)) {
			return true;
		}
		return FORBIDDEN_REFLECTION_UTILITY_TYPES.contains(extractSimpleName(clean));
	}

	private static void checkForbiddenImplementationCoupling(
			CompilationUnit cu,
			String sourceName,
			ForbiddenSymbolIndex index,
			List<CleanRoomViolation> violations) {
		ScopedStringConstants stringConstants = collectConstantStrings(cu);

		// 1. 类/接口/记录/枚举继承、实现、泛型类型参数边界与记录组件
		for (ClassOrInterfaceDeclaration cid : cu.findAll(ClassOrInterfaceDeclaration.class)) {
			for (ClassOrInterfaceType ext : cid.getExtendedTypes()) {
				if (index.isForbiddenTypeName(ext.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							cid.getNameAsString(),
							lineOf(ext),
							"extends " + ext.asString(),
							"双盲净室测试禁止继承被隔离业务实现类"));
				}
			}
			for (ClassOrInterfaceType impl : cid.getImplementedTypes()) {
				if (index.isForbiddenTypeName(impl.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							cid.getNameAsString(),
							lineOf(impl),
							"implements " + impl.asString(),
							"双盲净室测试禁止实现被隔离业务内部接口"));
				}
			}
		}
		for (RecordDeclaration rd : cu.findAll(RecordDeclaration.class)) {
			for (ClassOrInterfaceType impl : rd.getImplementedTypes()) {
				if (index.isForbiddenTypeName(impl.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							rd.getNameAsString(),
							lineOf(impl),
							"implements " + impl.asString(),
							"双盲净室测试 record 禁止实现被隔离业务内部接口"));
				}
			}
			for (Parameter comp : rd.getParameters()) {
				if (index.isForbiddenTypeName(comp.getType().asString())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							rd.getNameAsString(),
							lineOf(comp),
							comp.toString(),
							"双盲净室测试 record 组件禁止持有被隔离业务实现类型"));
				}
			}
		}
		for (EnumDeclaration ed : cu.findAll(EnumDeclaration.class)) {
			for (ClassOrInterfaceType impl : ed.getImplementedTypes()) {
				if (index.isForbiddenTypeName(impl.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							ed.getNameAsString(),
							lineOf(impl),
							"implements " + impl.asString(),
							"双盲净室测试 enum 禁止实现被隔离业务内部接口"));
				}
			}
		}
		for (TypeParameter tp : cu.findAll(TypeParameter.class)) {
			for (ClassOrInterfaceType bound : tp.getTypeBound()) {
				if (index.isForbiddenTypeName(bound.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(tp),
							lineOf(bound),
							tp.toString(),
							"双盲净室测试泛型类型参数边界禁止引用被隔离业务实现类型"));
				}
			}
		}

		// 2. 字段声明（封堵类成员变量持有 ShopModule 等内部引用及常量字符串藏匿禁止类 FQCN）
		Set<String> forbiddenFieldNames = new HashSet<>();
		for (FieldDeclaration fd : cu.findAll(FieldDeclaration.class)) {
			for (VariableDeclarator vd : fd.getVariables()) {
				if (index.isForbiddenTypeName(vd.getType().asString())) {
					forbiddenFieldNames.add(vd.getNameAsString());
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(fd),
							lineOf(vd),
							vd.toString(),
							"测试类字段禁止直接持有被隔离业务实现类型引用"));
				} else if (vd.getInitializer().isPresent()) {
					Expression init = vd.getInitializer().get();
					checkForbiddenStringLiteralInExpression(
							init, sourceName, enclosingMemberName(fd), vd.toString(), index, stringConstants, violations);
					if (isForbiddenInitializerExpr(init, index, forbiddenFieldNames, stringConstants)) {
						forbiddenFieldNames.add(vd.getNameAsString());
					}
				}
			}
		}

		// 3. 方法、构造器与初始化块的参数、返回值、throws 异常表及局部变量（含 var 别名污染传播）
		Map<Node, Set<String>> forbiddenVarsByOwner = new HashMap<>();
		for (CallableDeclaration<?> callable : cu.findAll(CallableDeclaration.class)) {
			Set<String> vars = new HashSet<>(forbiddenFieldNames);
			if (callable instanceof MethodDeclaration md && index.isForbiddenTypeName(md.getType().asString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						md.getNameAsString(),
						lineOf(md),
						md.getType().asString() + " " + md.getNameAsString(),
						"测试方法返回值禁止暴露被隔离业务实现类型"));
			}
			for (ReferenceType thrown : callable.getThrownExceptions()) {
				if (index.isForbiddenTypeName(thrown.asString())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							callable.getNameAsString(),
							lineOf(thrown),
							"throws " + thrown.asString(),
							"测试方法 throws 声明禁止暴露被隔离业务内部异常类型"));
				}
			}
			for (Parameter p : callable.getParameters()) {
				if (index.isForbiddenTypeName(p.getType().asString())) {
					vars.add(p.getNameAsString());
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							callable.getNameAsString(),
							lineOf(p),
							p.toString(),
							"测试方法/构造器参数禁止直接声明被隔离业务实现类型"));
				}
			}
			collectForbiddenLocalVars(callable, sourceName, callable.getNameAsString(), index, vars, stringConstants, violations);
			forbiddenVarsByOwner.put(callable, vars);
		}
		for (InitializerDeclaration init : cu.findAll(InitializerDeclaration.class)) {
			Set<String> vars = new HashSet<>(forbiddenFieldNames);
			collectForbiddenLocalVars(init, sourceName, "<init>", index, vars, stringConstants, violations);
			forbiddenVarsByOwner.put(init, vars);
		}

		// 4. 全 AST 扫描任意类型出现点（强转、instanceof、switch 模式匹配、注解、泛型实参/通配符/数组/交并类型）
		for (CastExpr cast : cu.findAll(CastExpr.class)) {
			if (index.isForbiddenTypeName(cast.getType().asString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(cast),
						lineOf(cast),
						cast.toString(),
						"双盲净室测试禁止将对象强转为被隔离业务实现类型"));
			}
		}
		for (InstanceOfExpr ioe : cu.findAll(InstanceOfExpr.class)) {
			if (index.isForbiddenTypeName(ioe.getType().asString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(ioe),
						lineOf(ioe),
						ioe.toString(),
						"双盲净室测试禁止使用 instanceof 探测被隔离业务实现类型"));
			}
		}
		for (PatternExpr pe : cu.findAll(PatternExpr.class)) {
			if (index.isForbiddenTypeName(pe.getType().asString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(pe),
						lineOf(pe),
						pe.toString(),
						"双盲净室测试禁止在模式匹配（switch/instanceof pattern）中引用被隔离业务实现类型"));
			}
		}
		for (AnnotationExpr ann : cu.findAll(AnnotationExpr.class)) {
			if (index.isForbiddenTypeName(ann.getNameAsString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(ann),
						lineOf(ann),
						ann.toString(),
						"双盲净室测试注解禁止引用被隔离业务实现类型"));
			}
		}
		for (ArrayCreationExpr ace : cu.findAll(ArrayCreationExpr.class)) {
			if (index.isForbiddenTypeName(ace.getElementType().asString())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(ace),
						lineOf(ace),
						ace.toString(),
						"双盲净室测试禁止创建被隔离业务实现类型数组"));
			}
		}
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			Optional<Node> parent = cit.getParentNode();
			if (parent.isPresent()) {
				Node p = parent.get();
				boolean isNestedTypeArgOrBound = p instanceof ClassOrInterfaceType
						|| p instanceof WildcardType
						|| p instanceof ArrayType
						|| p instanceof IntersectionType
						|| p instanceof UnionType;
				if (isNestedTypeArgOrBound && index.isForbiddenTypeName(cit.getNameWithScope())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(cit),
							lineOf(cit),
							cit.asString(),
							"双盲净室测试禁止在泛型实参/通配符上下界/数组/复合类型中引用被隔离业务实现类型"));
				}
			}
		}

		// 5. 检查 new XxxModule() / new XxxHandler() 直接实例化及构造器实参中的常量 FQCN 字符串（T1-07）
		for (ObjectCreationExpr oce : cu.findAll(ObjectCreationExpr.class)) {
			String typeName = oce.getType().asString();
			if (index.isForbiddenTypeName(typeName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(oce),
						lineOf(oce),
						"new " + typeName + "(...)",
						"双盲净室测试禁止直接 new 业务实现类，必须经正式协议入口驱动"));
			}
			for (Expression arg : oce.getArguments()) {
				checkForbiddenStringLiteralInExpression(
						arg, sourceName, enclosingMemberName(oce), oce.toString(), index, stringConstants, violations);
			}
		}

		// 6. 检查 XxxModule.class 字面量（例如 player.getModule(ShopModule.class) 白盒强取）
		for (ClassExpr ce : cu.findAll(ClassExpr.class)) {
			String typeName = ce.getType().asString();
			if (index.isForbiddenTypeName(typeName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(ce),
						lineOf(ce),
						ce.toString(),
						"双盲净室测试禁止使用业务实现类字面量（如 getModule(XxxModule.class)），状态观测请走 InProcessAcceptanceKit.inspectModuleField"));
			}
		}

		// 7. 检查方法引用（封堵 Player::getShopModule / Player::getModules / player::getGoodsModule，仅豁免规范 ensureHandlerRegistered(..., XxxHandler::new)）
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String scopeText = mre.getScope().toString();
			String id = mre.getIdentifier();
			if (FORBIDDEN_PLAYER_BULK_MODULE_METHODS.contains(id)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(mre),
						lineOf(mre),
						mre.toString(),
						"双盲净室测试禁止通过方法引用 (" + mre + ") 访问玩家批量/动态模块表入口"));
				continue;
			}
			String refTypedModule = extractTypedModuleGetterTarget(id, 0);
			if (refTypedModule != null && index.isForbiddenModuleNameIgnoringSafeDecoy(refTypedModule)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(mre),
						lineOf(mre),
						mre.toString(),
						"双盲净室测试禁止通过方法引用 (" + mre + ") 直接获取被隔离模块 " + refTypedModule));
				continue;
			}
			if (index.isForbiddenTypeName(scopeText)) {
				if (!isExemptHandlerConstructorRef(mre, index)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(mre),
							lineOf(mre),
							mre.toString(),
							"除规范 InProcessAcceptanceKit.ensureHandlerRegistered(moduleId, XxxHandler::new) 外，禁止引用被隔离业务实现类方法或构造器"));
				}
			}
		}

		// 8. 检查静态调用、禁用变量直调、Player 批量/强类型模块入口（P0-1）及常量字符串 FQCN 传入（P1-2）
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String methodName = call.getNameAsString();
			if (FORBIDDEN_PLAYER_BULK_MODULE_METHODS.contains(methodName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止调用 " + methodName + "(...) 批量获取或替换玩家模块表绕过协议黑盒，状态观测请走 InProcessAcceptanceKit.inspectModuleField"));
				continue;
			}
			// P0-1: 拦截零参强类型模块 Getter（如 player.getShopModule()），命中被隔离模块策略即阻断
			String typedModuleSimple = extractTypedModuleGetterTarget(methodName, call.getArguments().size());
			if (typedModuleSimple != null && index.isForbiddenModuleNameIgnoringSafeDecoy(typedModuleSimple)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止通过 " + methodName + "() 直接获取被隔离模块 " + typedModuleSimple + "，请走正式协议与 InProcessAcceptanceKit.inspectModuleField"));
			}
			// 单参 getModule(arg)：若参数不是显式安全 Class 字面量（例如动态 Class<?> 变量），拒绝白盒偷取模块实例
			if ("getModule".equals(methodName) && call.getArguments().size() == 1) {
				Expression arg0 = unwrapEnclosed(call.getArgument(0));
				if (!(arg0 instanceof ClassExpr)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(call),
							lineOf(call),
							call.toString(),
							"双盲净室测试禁止向 getModule(...) 传入动态 Class 变量绕过模块隔离校验"));
				}
			}
			for (Expression arg : call.getArguments()) {
				checkForbiddenStringLiteralInExpression(
						arg, sourceName, enclosingMemberName(call), call.toString(), index, stringConstants, violations);
			}
			if (call.getScope().isEmpty()) {
				continue;
			}
			String normalizedScope = normalizeScopeText(call.getScope().get());
			Set<String> forbiddenVars = findForbiddenVarsForNode(call, forbiddenVarsByOwner, forbiddenFieldNames);
			if (index.isForbiddenTypeName(normalizedScope) || forbiddenVars.contains(normalizedScope)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止绕过协议分发直接调用业务实现方法"));
			}
		}

		// 检查 ReturnStmt、AssignExpr 右值、ArrayInitializerExpr 与 ConditionalExpr 分支中的禁止类常量 FQCN 字符串（P1-2 / P2-1）
		for (ReturnStmt ret : cu.findAll(ReturnStmt.class)) {
			if (ret.getExpression().isPresent()) {
				checkForbiddenStringLiteralInExpression(
						ret.getExpression().get(), sourceName, enclosingMemberName(ret), ret.toString(), index, stringConstants, violations);
			}
		}
		for (AssignExpr assign : cu.findAll(AssignExpr.class)) {
			checkForbiddenStringLiteralInExpression(
					assign.getValue(), sourceName, enclosingMemberName(assign), assign.toString(), index, stringConstants, violations);
		}
		for (ArrayInitializerExpr arrInit : cu.findAll(ArrayInitializerExpr.class)) {
			for (Expression elem : arrInit.getValues()) {
				checkForbiddenStringLiteralInExpression(
						elem, sourceName, enclosingMemberName(arrInit), elem.toString(), index, stringConstants, violations);
			}
		}
		for (ConditionalExpr cond : cu.findAll(ConditionalExpr.class)) {
			checkForbiddenStringLiteralInExpression(
					cond.getThenExpr(), sourceName, enclosingMemberName(cond), cond.toString(), index, stringConstants, violations);
			checkForbiddenStringLiteralInExpression(
					cond.getElseExpr(), sourceName, enclosingMemberName(cond), cond.toString(), index, stringConstants, violations);
		}

		// 9. 检查直接字段访问（含括号与 this. 前缀包装后的被禁变量字段访问）
		for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
			String normalizedScope = normalizeScopeText(fae.getScope());
			Set<String> forbiddenVars = findForbiddenVarsForNode(fae, forbiddenVarsByOwner, forbiddenFieldNames);
			if (index.isForbiddenTypeName(normalizedScope) || forbiddenVars.contains(normalizedScope)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(fae),
						lineOf(fae),
						fae.toString(),
						"双盲净室测试禁止直接读取或修改被隔离业务实现类的静态/实例字段"));
			}
		}
	}

	/**
	 * 匹配 {@code Player} 上无参强类型模块访问器（如 {@code getShopModule()} -> {@code ShopModule}）。
	 */
	private static String extractTypedModuleGetterTarget(String methodName, int argCount) {
		if (argCount != 0 || !methodName.startsWith("get") || !methodName.endsWith("Module")) {
			return null;
		}
		if (methodName.length() <= "getModule".length()) {
			return null;
		}
		String moduleSimple = methodName.substring(3);
		return Character.isUpperCase(moduleSimple.charAt(0)) ? moduleSimple : null;
	}

	/**
	 * 按词法作用域分桶收集常量字符串表（字段按外层类型分桶、局部变量按所在方法/初始化块分桶），
	 * 彻底消除不同方法内同名 {@code final String} 互相覆盖导致的漏报或误报（T1-06）。
	 */
	private static ScopedStringConstants collectConstantStrings(CompilationUnit cu) {
		Map<Node, Map<String, String>> byScope = new HashMap<>();
		ScopedStringConstants scoped = new ScopedStringConstants(byScope);
		List<VariableDeclarator> allDecls = cu.findAll(VariableDeclarator.class);
		Map<Node, Set<String>> reassignedByOwner = new HashMap<>();
		for (AssignExpr assign : cu.findAll(AssignExpr.class)) {
			if (unwrapEnclosed(assign.getTarget()) instanceof NameExpr ne) {
				Node owner = enclosingScopeOwner(assign);
				reassignedByOwner.computeIfAbsent(owner, ignored -> new HashSet<>()).add(ne.getNameAsString());
			}
		}
		for (int pass = 0; pass < 3; pass++) {
			boolean changed = false;
			for (VariableDeclarator vd : allDecls) {
				if (vd.getInitializer().isEmpty()) {
					continue;
				}
				String varName = vd.getNameAsString();
				Node owner = enclosingScopeOwner(vd);
				boolean isFinal = isDeclaredFinal(vd);
				if (!isFinal) {
					Set<String> ownerReassigned = reassignedByOwner.get(owner);
					if (ownerReassigned != null && ownerReassigned.contains(varName)) {
						continue;
					}
				}
				String folded = extractConstantString(vd.getInitializer().get(), vd, scoped, 0);
				if (folded != null) {
					Map<String, String> bucket = byScope.computeIfAbsent(owner, ignored -> new HashMap<>());
					if (!folded.equals(bucket.get(varName))) {
						bucket.put(varName, folded);
						changed = true;
					}
				}
			}
			if (!changed) {
				break;
			}
		}
		return scoped;
	}

	private static boolean isDeclaredFinal(VariableDeclarator vd) {
		Optional<Node> parent = vd.getParentNode();
		if (parent.isEmpty()) {
			return false;
		}
		if (parent.get() instanceof FieldDeclaration fd) {
			return fd.isFinal();
		}
		if (parent.get() instanceof VariableDeclarationExpr vde) {
			return vde.isFinal();
		}
		return false;
	}

	private static Node enclosingScopeOwner(Node node) {
		Optional<CallableDeclaration> callable = node.findAncestor(CallableDeclaration.class);
		if (callable.isPresent()) {
			return callable.get();
		}
		Optional<InitializerDeclaration> init = node.findAncestor(InitializerDeclaration.class);
		if (init.isPresent()) {
			return init.get();
		}
		return node.findAncestor(TypeDeclaration.class).map(n -> (Node) n).orElse(node.findRootNode());
	}

	private static void checkForbiddenStringLiteralInExpression(
			Expression expr,
			String sourceName,
			String enclosingMember,
			String symbol,
			ForbiddenSymbolIndex index,
			ScopedStringConstants stringConstants,
			List<CleanRoomViolation> violations) {
		String lit = extractConstantString(expr, expr, stringConstants, 0);
		if (lit != null && (index.forbiddenFqcn.contains(lit)
				|| isClassInForbiddenPackage(lit, index.forbiddenPackagePrefixes))) {
			violations.add(new CleanRoomViolation(
					CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
					sourceName,
					enclosingMember,
					lineOf(expr),
					symbol,
					"双盲净室测试禁止以字符串类名/常量拼接/文本块引用被隔离业务实现类 (" + lit + ")"));
		}
	}

	private static void collectForbiddenLocalVars(
			Node container,
			String sourceName,
			String ownerName,
			ForbiddenSymbolIndex index,
			Set<String> forbiddenVars,
			ScopedStringConstants stringConstants,
			List<CleanRoomViolation> violations) {
		List<VariableDeclarator> decls = container.findAll(VariableDeclarator.class);
		Set<VariableDeclarator> reported = new HashSet<>();
		// 两轮迭代支持 var alias = mod; 别名污染传播（P2-7）
		for (int pass = 0; pass < 2; pass++) {
			boolean added = false;
			for (VariableDeclarator vd : decls) {
				if (index.isForbiddenTypeName(vd.getType().asString())) {
					if (forbiddenVars.add(vd.getNameAsString())) {
						added = true;
					}
					if (reported.add(vd)) {
						violations.add(new CleanRoomViolation(
								CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
								sourceName,
								ownerName,
								lineOf(vd),
								vd.toString(),
								"测试局部变量禁止直接持有被隔离业务实现类型引用"));
					}
				} else if (vd.getInitializer().isPresent()) {
					Expression init = vd.getInitializer().get();
					if (pass == 0) {
						checkForbiddenStringLiteralInExpression(
								init, sourceName, ownerName, vd.toString(), index, stringConstants, violations);
					}
					if (isForbiddenInitializerExpr(init, index, forbiddenVars, stringConstants)) {
						if (forbiddenVars.add(vd.getNameAsString())) {
							added = true;
						}
					}
				}
			}
			if (!added) {
				break;
			}
		}
	}

	private static boolean isForbiddenInitializerExpr(
			Expression init,
			ForbiddenSymbolIndex index,
			Set<String> forbiddenVars,
			ScopedStringConstants stringConstants) {
		Expression unwrapped = unwrapEnclosed(init);
		if (unwrapped instanceof ObjectCreationExpr oce) {
			if (index.isForbiddenTypeName(oce.getType().asString())) {
				return true;
			}
			for (Expression arg : oce.getArguments()) {
				String lit = extractConstantString(arg, arg, stringConstants, 0);
				if (lit != null && (index.forbiddenFqcn.contains(lit)
						|| isClassInForbiddenPackage(lit, index.forbiddenPackagePrefixes))) {
					return true;
				}
			}
		}
		if (unwrapped instanceof CastExpr cast) {
			return index.isForbiddenTypeName(cast.getType().asString());
		}
		// P2-7: 传播已有禁用变量别名（var alias = mod; / var alias = this.mod;）
		if (unwrapped instanceof NameExpr ne && forbiddenVars.contains(ne.getNameAsString())) {
			return true;
		}
		if (unwrapped instanceof FieldAccessExpr fae && forbiddenVars.contains(normalizeScopeText(fae))) {
			return true;
		}
		for (MethodReferenceExpr mre : unwrapped.findAll(MethodReferenceExpr.class)) {
			String id = mre.getIdentifier();
			if (FORBIDDEN_PLAYER_BULK_MODULE_METHODS.contains(id)) {
				return true;
			}
			String typed = extractTypedModuleGetterTarget(id, 0);
			if (typed != null && index.isForbiddenTypeName(typed)) {
				return true;
			}
			if (index.isForbiddenTypeName(mre.getScope().toString())) {
				return true;
			}
		}
		for (MethodCallExpr mc : unwrapped.findAll(MethodCallExpr.class)) {
			String name = mc.getNameAsString();
			if (FORBIDDEN_PLAYER_BULK_MODULE_METHODS.contains(name)) {
				return true;
			}
			String typedModuleSimple = extractTypedModuleGetterTarget(name, mc.getArguments().size());
			if (typedModuleSimple != null && index.isForbiddenModuleNameIgnoringSafeDecoy(typedModuleSimple)) {
				return true;
			}
			if ("getModule".equals(name) && mc.getArguments().size() == 1
					&& !(unwrapEnclosed(mc.getArgument(0)) instanceof ClassExpr)) {
				return true;
			}
			if (mc.getScope().isPresent() && forbiddenVars.contains(normalizeScopeText(mc.getScope().get()))) {
				return true;
			}
			for (Expression arg : mc.getArguments()) {
				String lit = extractConstantString(arg, arg, stringConstants, 0);
				if (lit != null && (index.forbiddenFqcn.contains(lit)
						|| isClassInForbiddenPackage(lit, index.forbiddenPackagePrefixes))) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 向上合并全部外层 Callable/Initializer 祖先的禁用变量集合，覆盖匿名类与局部类捕获外层 {@code var} 变量的场景。
	 */
	private static Set<String> findForbiddenVarsForNode(
			Node node,
			Map<Node, Set<String>> forbiddenVarsByOwner,
			Set<String> fallbackFields) {
		Set<String> merged = new HashSet<>(fallbackFields);
		Optional<Node> cursor = node.getParentNode();
		int depth = 0;
		while (cursor.isPresent() && depth++ < MAX_AST_DEPTH) {
			Node cur = cursor.get();
			Set<String> ownerVars = forbiddenVarsByOwner.get(cur);
			if (ownerVars != null) {
				merged.addAll(ownerVars);
			}
			cursor = cur.getParentNode();
		}
		return merged;
	}

	private static Expression unwrapEnclosed(Expression expr) {
		Expression cur = expr;
		int depth = 0;
		while (cur instanceof EnclosedExpr ee && depth++ < MAX_AST_DEPTH) {
			cur = ee.getInner();
		}
		return cur;
	}

	private static String normalizeScopeText(Expression scope) {
		Expression unwrapped = unwrapEnclosed(scope);
		if (unwrapped instanceof FieldAccessExpr fae && "this".equals(fae.getScope().toString())) {
			return fae.getNameAsString();
		}
		return unwrapped.toString();
	}

	/**
	 * 递归折叠字符串字面量、Java 文本块、按作用域解析的常量标识符、{@code +} 拼接、
	 * {@code String.join}、{@code .concat} 与 {@code new String(...)}，封堵字符串拆分 FQCN 绕过（T1-06 / T1-07）。
	 */
	private static String extractConstantString(
			Expression expr,
			Node contextNode,
			ScopedStringConstants stringConstants,
			int depth) {
		if (expr == null || depth > 32) {
			return null;
		}
		Expression unwrapped = unwrapEnclosed(expr);
		if (unwrapped instanceof StringLiteralExpr sle) {
			return sle.asString();
		}
		if (unwrapped instanceof TextBlockLiteralExpr tble) {
			return tble.stripIndent();
		}
		if (unwrapped instanceof NameExpr ne) {
			return stringConstants.resolve(contextNode, ne.getNameAsString());
		}
		if (unwrapped instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
			String left = extractConstantString(be.getLeft(), contextNode, stringConstants, depth + 1);
			String right = extractConstantString(be.getRight(), contextNode, stringConstants, depth + 1);
			if (left != null && right != null) {
				return left + right;
			}
		}
		if (unwrapped instanceof ObjectCreationExpr oce
				&& oce.getArguments().size() == 1
				&& "String".equals(extractSimpleName(stripGenerics(oce.getType().asString())))) {
			return extractConstantString(oce.getArgument(0), contextNode, stringConstants, depth + 1);
		}
		if (unwrapped instanceof MethodCallExpr mc) {
			String name = mc.getNameAsString();
			if ("concat".equals(name) && mc.getArguments().size() == 1 && mc.getScope().isPresent()) {
				String left = extractConstantString(mc.getScope().get(), contextNode, stringConstants, depth + 1);
				String right = extractConstantString(mc.getArgument(0), contextNode, stringConstants, depth + 1);
				if (left != null && right != null) {
					return left + right;
				}
			}
			if ("join".equals(name) && mc.getArguments().size() >= 2 && mc.getScope().isPresent()
					&& "String".equals(extractSimpleName(mc.getScope().get().toString()))) {
				String delim = extractConstantString(mc.getArgument(0), contextNode, stringConstants, depth + 1);
				if (delim != null) {
					List<String> parts = new ArrayList<>(mc.getArguments().size() - 1);
					for (int i = 1; i < mc.getArguments().size(); i++) {
						String part = extractConstantString(mc.getArgument(i), contextNode, stringConstants, depth + 1);
						if (part == null) {
							return null;
						}
						parts.add(part);
					}
					return String.join(delim, parts);
				}
			}
		}
		return null;
	}

	private record ScopedStringConstants(Map<Node, Map<String, String>> byScope) {

		String resolve(Node contextNode, String varName) {
			if (contextNode == null || varName == null) {
				return null;
			}
			Optional<Node> cursor = Optional.of(contextNode);
			int depth = 0;
			while (cursor.isPresent() && depth++ < MAX_AST_DEPTH) {
				Node cur = cursor.get();
				if (cur instanceof CallableDeclaration<?>
						|| cur instanceof InitializerDeclaration
						|| cur instanceof TypeDeclaration<?>) {
					Map<String, String> bucket = byScope.get(cur);
					if (bucket != null && bucket.containsKey(varName)) {
						return bucket.get(varName);
					}
				}
				cursor = cur.getParentNode();
			}
			return null;
		}
	}

	private static void checkSwallowedAssertionErrors(
			CompilationUnit cu,
			String sourceName,
			TrustedAssertionImports assertionImports,
			List<CleanRoomViolation> violations) {
		Set<CatchClause> reportedCatches = new HashSet<>();
		for (CatchClause cc : cu.findAll(CatchClause.class)) {
			Type caughtType = cc.getParameter().getType();
			if (!catchesAssertionOrError(caughtType)) {
				continue;
			}
			if (!blockUnconditionallyRethrowsOrFails(cc.getBody(), assertionImports, 0)) {
				reportedCatches.add(cc);
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR,
						sourceName,
						enclosingMemberName(cc),
						lineOf(cc),
						"catch (" + cc.getParameter().toString() + ")",
						"禁止捕获 AssertionError/Error/Throwable 后静默吞没（不得早退 return 或在 finally 中 return，必须在所有控制流路径无条件重抛或调用 Assertions.fail）"));
			}
		}

		// P1-3: 拦截裸 try-finally 或仅捕获其他异常的 try-catch-finally 中通过 return/break/continue 吞没 AssertionError（避免与已报外层 catch 重复告警）
		for (TryStmt ts : cu.findAll(TryStmt.class)) {
			if (ts.getFinallyBlock().isEmpty()) {
				continue;
			}
			Optional<CatchClause> enclosingCatch = ts.findAncestor(CatchClause.class);
			if (enclosingCatch.isPresent() && reportedCatches.contains(enclosingCatch.get())) {
				continue;
			}
			BlockStmt finallyBlock = ts.getFinallyBlock().get();
			if (containsDirectAbruptExit(finallyBlock, false, 0)
					&& !blockUnconditionallyRethrowsOrFails(finallyBlock, assertionImports, 0)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR,
						sourceName,
						enclosingMemberName(ts),
						lineOf(finallyBlock),
						"try-finally { return/break/continue }",
						"禁止在 finally 块中使用 return/break/continue 静默吞没 try 块抛出的 AssertionError/ArchitectureInvariantError"));
			}
		}
	}

	/**
	 * 检查语句块是否在所有控制流路径上无条件抛出异常或调用规范可信 {@code Assertions.fail}。
	 */
	private static boolean blockUnconditionallyRethrowsOrFails(
			BlockStmt block,
			TrustedAssertionImports assertionImports,
			int depth) {
		if (depth > MAX_AST_DEPTH) {
			return false;
		}
		for (Statement stmt : block.getStatements()) {
			if (statementUnconditionallyRethrowsOrFails(stmt, assertionImports, depth + 1)) {
				return true;
			}
			if (containsDirectAbruptExit(stmt, false, 0)) {
				return false;
			}
		}
		return false;
	}

	private static boolean statementUnconditionallyRethrowsOrFails(
			Statement stmt,
			TrustedAssertionImports assertionImports,
			int depth) {
		if (depth > MAX_AST_DEPTH) {
			return false;
		}
		if (stmt instanceof ThrowStmt) {
			return true;
		}
		if (stmt instanceof BlockStmt nested) {
			return blockUnconditionallyRethrowsOrFails(nested, assertionImports, depth + 1);
		}
		if (stmt instanceof IfStmt ifStmt) {
			return ifStmt.getElseStmt().isPresent()
					&& statementUnconditionallyRethrowsOrFails(ifStmt.getThenStmt(), assertionImports, depth + 1)
					&& statementUnconditionallyRethrowsOrFails(ifStmt.getElseStmt().get(), assertionImports, depth + 1);
		}
		if (stmt instanceof TryStmt tryStmt) {
			if (tryStmt.getFinallyBlock().isPresent()) {
				BlockStmt finallyBlock = tryStmt.getFinallyBlock().get();
				if (blockUnconditionallyRethrowsOrFails(finallyBlock, assertionImports, depth + 1)) {
					return true;
				}
				if (containsDirectAbruptExit(finallyBlock, false, 0)) {
					return false;
				}
			}
			if (!blockUnconditionallyRethrowsOrFails(tryStmt.getTryBlock(), assertionImports, depth + 1)) {
				return false;
			}
			for (CatchClause innerCatch : tryStmt.getCatchClauses()) {
				if (!blockUnconditionallyRethrowsOrFails(innerCatch.getBody(), assertionImports, depth + 1)) {
					return false;
				}
			}
			return true;
		}
		if (stmt.isExpressionStmt()) {
			Expression expr = stmt.asExpressionStmt().getExpression();
			if (expr instanceof MethodCallExpr call && isTrustedFailCall(call, assertionImports)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 检查节点内（跳过嵌套 Lambda、匿名类与局部类型定义）是否存在可提前逃逸外层 catch/finally 块的 return/break/continue 语句。
	 */
	private static boolean containsDirectAbruptExit(Node node, boolean insideLoopOrSwitch, int depth) {
		if (depth > MAX_AST_DEPTH) {
			return true;
		}
		if (node instanceof LambdaExpr || node instanceof TypeDeclaration<?>) {
			return false;
		}
		if (node instanceof ObjectCreationExpr oce && oce.getAnonymousClassBody().isPresent()) {
			return false;
		}
		if (node instanceof ReturnStmt) {
			return true;
		}
		// P1-1: 带标签 break/continue 可能直接逃逸外层 catch/finally（即使位于内嵌循环内），保守按吞断言拦截
		if (node instanceof BreakStmt bs && (!insideLoopOrSwitch || bs.getLabel().isPresent())) {
			return true;
		}
		if (node instanceof ContinueStmt cs && (!insideLoopOrSwitch || cs.getLabel().isPresent())) {
			return true;
		}
		boolean childLoopOrSwitch = insideLoopOrSwitch
				|| node instanceof ForStmt
				|| node instanceof ForEachStmt
				|| node instanceof WhileStmt
				|| node instanceof DoStmt
				|| node instanceof SwitchStmt;
		for (Node child : node.getChildNodes()) {
			if (containsDirectAbruptExit(child, childLoopOrSwitch, depth + 1)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isTrustedFailCall(MethodCallExpr call, TrustedAssertionImports assertionImports) {
		if (!"fail".equals(call.getNameAsString())) {
			return false;
		}
		if (call.getScope().isPresent()) {
			return assertionImports.isTrustedAssertionReceiver(call.getScope().get().toString());
		}
		return assertionImports.wildcardTrustedStatic || assertionImports.importedStaticMethods.contains("fail");
	}

	private static void checkNonEmptyAssertions(
			CompilationUnit cu,
			String sourceName,
			TrustedAssertionImports assertionImports,
			List<CleanRoomViolation> violations) {
		Map<String, List<MethodDeclaration>> localMethodsByKey = new HashMap<>();
		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			String typeKey = enclosingTypeKey(md);
			String key = localMethodKey(typeKey, md.getNameAsString(), md.getParameters().size());
			localMethodsByKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(md);
			String refKey = localMethodRefKey(typeKey, md.getNameAsString());
			localMethodsByKey.computeIfAbsent(refKey, ignored -> new ArrayList<>()).add(md);
		}

		for (TypeDeclaration<?> td : cu.findAll(TypeDeclaration.class)) {
			boolean disabledType = td.getAnnotations().stream()
					.anyMatch(a -> "Disabled".equals(extractSimpleName(a.getNameAsString())));
			if (disabledType) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						td.getNameAsString(),
						lineOf(td),
						"@Disabled " + td.getNameAsString(),
						"双盲净室契约测试类严禁标注 @Disabled 静默跳过执行"));
			}
		}

		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			boolean isJUnitTest = md.getAnnotations().stream().anyMatch(a -> {
				String n = extractSimpleName(a.getNameAsString());
				return "Test".equals(n) || "ParameterizedTest".equals(n) || "RepeatedTest".equals(n);
			});
			if (!isJUnitTest) {
				continue;
			}
			boolean isDisabled = md.getAnnotations().stream()
					.anyMatch(a -> "Disabled".equals(extractSimpleName(a.getNameAsString())));
			if (isDisabled) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						md.getNameAsString(),
						lineOf(md),
						"@Disabled @Test " + md.getNameAsString(),
						"双盲净室契约测试方法严禁标注 @Disabled 静默跳过执行"));
				continue;
			}
			if (!containsEffectiveAssertion(md, localMethodsByKey, assertionImports, new HashSet<>(), true, 0)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						md.getNameAsString(),
						lineOf(md),
						"@Test " + md.getNameAsString(),
						"禁止编写不含任何有效断言的空壳冒烟 @Test 方法（须调用规范包导入的 JUnit Assertions / InProcessAcceptanceKit.assert*）"));
			}
		}

		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String name = call.getNameAsString();
			if ("executeContractCase".equals(name) && call.getArguments().size() >= 3) {
				Expression bodyArg = call.getArgument(2);
				if (!callbackContainsEffectiveAssertion(bodyArg, call, localMethodsByKey, assertionImports, new HashSet<>())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
							sourceName,
							enclosingMemberName(call),
							lineOf(call),
							"executeContractCase(" + call.getArgument(0) + ")",
							"双轨契约用例 executeContractCase 内部必须包含有效断言"));
				}
			} else if ("executeMatrixRow".equals(name) && call.getArguments().size() >= 7) {
				Expression verifyArg = call.getArgument(6);
				if (!callbackContainsEffectiveAssertion(verifyArg, call, localMethodsByKey, assertionImports, new HashSet<>())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
							sourceName,
							enclosingMemberName(call),
							lineOf(call),
							"executeMatrixRow(" + call.getArgument(0) + ")",
							"配表矩阵扫描 executeMatrixRow 的 sutVerify 回调必须包含有效断言"));
				}
			}
		}
	}

	private static boolean callbackContainsEffectiveAssertion(
			Expression callbackArg,
			MethodCallExpr hostCall,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports,
			Set<String> visitedVars) {
		Expression unwrapped = unwrapEnclosed(callbackArg);
		if (unwrapped instanceof LambdaExpr lambda) {
			return containsEffectiveAssertion(lambda, localMethodsByKey, assertionImports, new HashSet<>(), true, 0);
		}
		if (unwrapped instanceof MethodReferenceExpr mre) {
			String targetTypeKey = resolveMethodRefTargetTypeKey(mre, hostCall, localMethodsByKey);
			if (targetTypeKey == null) {
				return false;
			}
			String refKey = localMethodRefKey(targetTypeKey, mre.getIdentifier());
			List<MethodDeclaration> targets = localMethodsByKey.get(refKey);
			if (targets == null || targets.isEmpty()) {
				return false;
			}
			for (MethodDeclaration target : targets) {
				if (!containsEffectiveAssertion(target, localMethodsByKey, assertionImports, new HashSet<>(), true, 0)) {
					return false;
				}
			}
			return true;
		}
		if (unwrapped instanceof NameExpr varRef) {
			String varName = varRef.getNameAsString();
			if (!visitedVars.add(varName)) {
				return false;
			}
			// P3-5: 优先在离调用点最近的词法作用域块查找该变量声明与赋值，避免无关嵌套 Lambda 同名变量干扰
			Node scopeRoot = findDeclaringLexicalScope(hostCall, varName);
			if (scopeRoot == null) {
				return false;
			}
			List<Expression> assignedValues = new ArrayList<>();
			for (VariableDeclarator vd : scopeRoot.findAll(VariableDeclarator.class)) {
				if (varName.equals(vd.getNameAsString()) && vd.getInitializer().isPresent()
						&& belongsToSameLexicalCallable(vd, scopeRoot)) {
					assignedValues.add(vd.getInitializer().get());
				}
			}
			for (AssignExpr assign : scopeRoot.findAll(AssignExpr.class)) {
				if (unwrapEnclosed(assign.getTarget()) instanceof NameExpr targetName
						&& varName.equals(targetName.getNameAsString())
						&& belongsToSameLexicalCallable(assign, scopeRoot)) {
					assignedValues.add(assign.getValue());
				}
			}
			if (assignedValues.isEmpty()) {
				return false;
			}
			for (Expression expr : assignedValues) {
				if (!callbackContainsEffectiveAssertion(
						expr, hostCall, localMethodsByKey, assertionImports, new HashSet<>(visitedVars))) {
					return false;
				}
			}
			return true;
		}
		return containsEffectiveAssertion(unwrapped, localMethodsByKey, assertionImports, new HashSet<>(), true, 0);
	}

	private static Node findDeclaringLexicalScope(Node start, String varName) {
		Optional<Node> cursor = start.getParentNode();
		int depth = 0;
		while (cursor.isPresent() && depth++ < MAX_AST_DEPTH) {
			Node cur = cursor.get();
			if (cur instanceof BlockStmt || cur instanceof CallableDeclaration<?>) {
				for (VariableDeclarator vd : cur.findAll(VariableDeclarator.class)) {
					if (varName.equals(vd.getNameAsString()) && belongsToSameLexicalCallable(vd, cur)) {
						return cur;
					}
				}
				if (cur instanceof CallableDeclaration<?>) {
					return cur;
				}
			}
			cursor = cur.getParentNode();
		}
		return null;
	}

	private static boolean belongsToSameLexicalCallable(Node candidate, Node scopeRoot) {
		Optional<Node> cur = candidate.getParentNode();
		int depth = 0;
		while (cur.isPresent() && depth++ < MAX_AST_DEPTH) {
			Node n = cur.get();
			if (n == scopeRoot) {
				return true;
			}
			if (n instanceof LambdaExpr || n instanceof TypeDeclaration<?>) {
				return false;
			}
			cur = n.getParentNode();
		}
		return false;
	}

	/**
	 * 递归遍历语法树查找可达且真实会被执行的有效断言：
	 * 忽略早退 {@code return}/{@code throw} 之后的不可达死代码、{@code if (false)}/{@code if (!true)}/{@code if (1 == 2)}/
	 * {@code while (false)} 等常量不可达死分支，以及未被调用的局部 Lambda 赋值（P1-2 / P2-6）。
	 */
	private static boolean containsEffectiveAssertion(
			Node node,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports,
			Set<MethodDeclaration> visitedHelpers,
			boolean allowDirectLambdaRoot,
			int depth) {
		if (depth > MAX_AST_DEPTH) {
			return false;
		}
		if (depth > 0 && node instanceof TypeDeclaration<?>) {
			return false;
		}
		if (node instanceof ObjectCreationExpr oce && oce.getAnonymousClassBody().isPresent()) {
			return false;
		}
		if (node instanceof LambdaExpr lambda && !allowDirectLambdaRoot) {
			if (!isExecutedLambda(lambda, localMethodsByKey, assertionImports)) {
				return false;
			}
		}
		if (node instanceof BlockStmt block) {
			for (Statement stmt : block.getStatements()) {
				if (containsEffectiveAssertion(stmt, localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
					return true;
				}
				// 无条件 return / throw / 恒假 Assumptions 之后的语句物理不可达，截断扫描防止死代码断言绕过（P1-2 / T1-05）
				if (stmt instanceof ReturnStmt
						|| stmt instanceof ThrowStmt
						|| isUnconditionalAssumptionAbort(stmt)) {
					break;
				}
			}
			return false;
		}
		if (node instanceof WhileStmt ws && Boolean.FALSE.equals(resolveConstantBoolean(ws.getCondition(), 0))) {
			return false;
		}
		if (node instanceof ForStmt fs && isDeadForLoop(fs)) {
			return false;
		}
		if (node instanceof SwitchStmt ss) {
			Object constSelector = extractLiteralConstantValue(ss.getSelector());
			if (constSelector != null) {
				return switchEntriesContainEffectiveAssertionForConstant(
						ss.getEntries(), constSelector, localMethodsByKey, assertionImports, visitedHelpers, depth + 1);
			}
		}
		if (node instanceof com.github.javaparser.ast.expr.SwitchExpr se) {
			Object constSelector = extractLiteralConstantValue(se.getSelector());
			if (constSelector != null) {
				return switchEntriesContainEffectiveAssertionForConstant(
						se.getEntries(), constSelector, localMethodsByKey, assertionImports, visitedHelpers, depth + 1);
			}
		}
		if (node instanceof com.github.javaparser.ast.expr.ConditionalExpr ce) {
			Boolean constCond = resolveConstantBoolean(ce.getCondition(), 0);
			if (constCond != null) {
				return containsEffectiveAssertion(
						constCond ? ce.getThenExpr() : ce.getElseExpr(),
						localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1);
			}
		}
		if (node instanceof BinaryExpr be) {
			if (be.getOperator() == BinaryExpr.Operator.AND
					&& Boolean.FALSE.equals(resolveConstantBoolean(be.getLeft(), 0))) {
				return containsEffectiveAssertion(
						be.getLeft(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1);
			}
			if (be.getOperator() == BinaryExpr.Operator.OR
					&& Boolean.TRUE.equals(resolveConstantBoolean(be.getLeft(), 0))) {
				return containsEffectiveAssertion(
						be.getLeft(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1);
			}
		}
		if (node instanceof TryStmt tryStmt) {
			if (containsEffectiveAssertion(
					tryStmt.getTryBlock(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
				return true;
			}
			if (tryStmt.getFinallyBlock().isPresent()
					&& containsEffectiveAssertion(
							tryStmt.getFinallyBlock().get(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
				return true;
			}
			// try {} catch { Assertions.fail(); } 或 try 块内仅含无调用占位语句时，catch 不可达，禁止充当有效断言绕过
			if (tryBlockContainsRealExecutableCall(tryStmt)) {
				for (CatchClause cc : tryStmt.getCatchClauses()) {
					if (containsEffectiveAssertion(
							cc.getBody(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
						return true;
					}
				}
			}
			return false;
		}
		if (node instanceof IfStmt ifStmt) {
			Boolean constCond = resolveConstantBoolean(ifStmt.getCondition(), 0);
			if (constCond != null) {
				if (!constCond) {
					return ifStmt.getElseStmt().isPresent()
							&& containsEffectiveAssertion(
									ifStmt.getElseStmt().get(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1);
				}
				return containsEffectiveAssertion(
						ifStmt.getThenStmt(), localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1);
			}
		}
		if (node instanceof MethodCallExpr call) {
			if (isTrustedAssertionCall(call, localMethodsByKey, assertionImports)) {
				return true;
			}
			String name = call.getNameAsString();
			if ("executeContractCase".equals(name) && call.getArguments().size() >= 3) {
				return callbackContainsEffectiveAssertion(
						call.getArgument(2), call, localMethodsByKey, assertionImports, new HashSet<>());
			}
			if ("executeMatrixRow".equals(name) && call.getArguments().size() >= 7) {
				return callbackContainsEffectiveAssertion(
						call.getArgument(6), call, localMethodsByKey, assertionImports, new HashSet<>());
			}
			if (isLocalReceiver(call)) {
				String key = localMethodKey(enclosingTypeKey(call), name, call.getArguments().size());
				List<MethodDeclaration> candidates = localMethodsByKey.get(key);
				if (candidates != null && !candidates.isEmpty()) {
					// Fail-Closed：无类型解析时对同名同参重载须全部包含有效断言方授予信用，防止空壳重载绕过
					boolean allMatch = true;
					for (MethodDeclaration helper : candidates) {
						if (visitedHelpers.contains(helper)) {
							allMatch = false;
							break;
						}
						Set<MethodDeclaration> branchVisited = new HashSet<>(visitedHelpers);
						branchVisited.add(helper);
						if (!containsEffectiveAssertion(
								helper, localMethodsByKey, assertionImports, branchVisited, true, depth + 1)) {
							allMatch = false;
							break;
						}
					}
					if (allMatch) {
						return true;
					}
				}
			}
		}
		for (Node child : node.getChildNodes()) {
			if (containsEffectiveAssertion(child, localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 检查 {@code try} 块（或其 try-with-resources 资源初始化表达式）是否非空且包含至少一处可达的真实方法/构造器调用或显式抛出，
	 * 防止 {@code try {} catch (Exception e) { Assertions.fail(); }} 或仅含无调用占位语句的空壳绕过断言覆盖门禁。
	 */
	private static boolean tryBlockContainsRealExecutableCall(TryStmt tryStmt) {
		for (Expression resource : tryStmt.getResources()) {
			if (nodeContainsReachableExecutableCall(resource, 0)) {
				return true;
			}
		}
		BlockStmt tryBlock = tryStmt.getTryBlock();
		if (tryBlock.getStatements().isEmpty()) {
			return false;
		}
		return nodeContainsReachableExecutableCall(tryBlock, 0);
	}

	private static boolean nodeContainsReachableExecutableCall(Node node, int depth) {
		if (depth > MAX_AST_DEPTH) {
			return false;
		}
		if (node instanceof LambdaExpr || node instanceof TypeDeclaration<?>) {
			return false;
		}
		if (node instanceof ObjectCreationExpr oce) {
			return true;
		}
		if (node instanceof MethodCallExpr || node instanceof ThrowStmt) {
			return true;
		}
		if (node instanceof BlockStmt block) {
			for (Statement stmt : block.getStatements()) {
				if (nodeContainsReachableExecutableCall(stmt, depth + 1)) {
					return true;
				}
				if (stmt instanceof ReturnStmt || stmt instanceof ThrowStmt || isUnconditionalAssumptionAbort(stmt)) {
					break;
				}
			}
			return false;
		}
		if (node instanceof IfStmt ifStmt) {
			Boolean constCond = resolveConstantBoolean(ifStmt.getCondition(), 0);
			if (constCond != null) {
				if (!constCond) {
					return ifStmt.getElseStmt().isPresent()
							&& nodeContainsReachableExecutableCall(ifStmt.getElseStmt().get(), depth + 1);
				}
				return nodeContainsReachableExecutableCall(ifStmt.getThenStmt(), depth + 1);
			}
		}
		if (node instanceof WhileStmt ws && Boolean.FALSE.equals(resolveConstantBoolean(ws.getCondition(), 0))) {
			return false;
		}
		if (node instanceof ForStmt fs && isDeadForLoop(fs)) {
			return false;
		}
		for (Node child : node.getChildNodes()) {
			if (nodeContainsReachableExecutableCall(child, depth + 1)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isLocalReceiver(MethodCallExpr call) {
		return call.getScope().isEmpty()
				|| "this".equals(call.getScope().get().toString())
				|| enclosingTypeKey(call).equals(call.getScope().get().toString())
				|| extractLastNestedTypeName(enclosingTypeKey(call)).equals(call.getScope().get().toString());
	}

	private static boolean isLocalMethodCall(MethodCallExpr call, Map<String, List<MethodDeclaration>> localMethodsByKey) {
		if (!isLocalReceiver(call)) {
			return false;
		}
		String typeKey = enclosingTypeKey(call);
		String exactKey = localMethodKey(typeKey, call.getNameAsString(), call.getArguments().size());
		if (localMethodsByKey.containsKey(exactKey)) {
			return true;
		}
		return localMethodsByKey.containsKey(localMethodRefKey(typeKey, call.getNameAsString()));
	}

	private static boolean isUnconditionalAssumptionAbort(Statement stmt) {
		if (stmt instanceof ThrowStmt ts) {
			String thrownText = ts.getExpression().toString();
			return thrownText.contains("TestAbortedException")
					|| thrownText.contains("TestSkippedException")
					|| thrownText.contains("AssumptionViolatedException");
		}
		if (!stmt.isExpressionStmt()) {
			return false;
		}
		Expression expr = unwrapEnclosed(stmt.asExpressionStmt().getExpression());
		if (!(expr instanceof MethodCallExpr call)) {
			return false;
		}
		String name = call.getNameAsString();
		if (call.getScope().isPresent()) {
			String scope = call.getScope().get().toString();
			if (!"Assumptions".equals(scope) && !"org.junit.jupiter.api.Assumptions".equals(scope)) {
				return false;
			}
		}
		if ("abort".equals(name)) {
			return true;
		}
		if ("assumeTrue".equals(name) && !call.getArguments().isEmpty()) {
			return Boolean.FALSE.equals(resolveConstantBoolean(call.getArgument(0), 0));
		}
		if ("assumeFalse".equals(name) && !call.getArguments().isEmpty()) {
			return Boolean.TRUE.equals(resolveConstantBoolean(call.getArgument(0), 0));
		}
		return false;
	}

	private static Boolean resolveConstantBoolean(Expression expr, int depth) {
		if (expr == null || depth > 16) {
			return null;
		}
		Expression unwrapped = unwrapEnclosed(expr);
		if (unwrapped instanceof BooleanLiteralExpr ble) {
			return ble.getValue();
		}
		if (unwrapped instanceof FieldAccessExpr fae) {
			String full = fae.toString();
			if ("Boolean.TRUE".equals(full) || "java.lang.Boolean.TRUE".equals(full)) {
				return Boolean.TRUE;
			}
			if ("Boolean.FALSE".equals(full) || "java.lang.Boolean.FALSE".equals(full)) {
				return Boolean.FALSE;
			}
		}
		if (unwrapped instanceof UnaryExpr ue && ue.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
			Boolean inner = resolveConstantBoolean(ue.getExpression(), depth + 1);
			return inner != null ? !inner : null;
		}
		if (unwrapped instanceof BinaryExpr be) {
			BinaryExpr.Operator op = be.getOperator();
			if (op == BinaryExpr.Operator.AND) {
				Boolean l = resolveConstantBoolean(be.getLeft(), depth + 1);
				Boolean r = resolveConstantBoolean(be.getRight(), depth + 1);
				if (Boolean.FALSE.equals(l) || Boolean.FALSE.equals(r)) {
					return Boolean.FALSE;
				}
				return (l != null && r != null) ? (l && r) : null;
			}
			if (op == BinaryExpr.Operator.OR) {
				Boolean l = resolveConstantBoolean(be.getLeft(), depth + 1);
				Boolean r = resolveConstantBoolean(be.getRight(), depth + 1);
				if (Boolean.TRUE.equals(l) || Boolean.TRUE.equals(r)) {
					return Boolean.TRUE;
				}
				return (l != null && r != null) ? (l || r) : null;
			}
			if (areIdenticalPureExpressions(be.getLeft(), be.getRight())) {
				return switch (op) {
					case EQUALS, LESS_EQUALS, GREATER_EQUALS -> Boolean.TRUE;
					case NOT_EQUALS, LESS, GREATER -> Boolean.FALSE;
					default -> null;
				};
			}
			Long leftNum = resolveConstantLong(be.getLeft(), depth + 1);
			Long rightNum = resolveConstantLong(be.getRight(), depth + 1);
			if (leftNum != null && rightNum != null) {
				return switch (op) {
					case EQUALS -> leftNum.longValue() == rightNum.longValue();
					case NOT_EQUALS -> leftNum.longValue() != rightNum.longValue();
					case LESS -> leftNum.longValue() < rightNum.longValue();
					case LESS_EQUALS -> leftNum.longValue() <= rightNum.longValue();
					case GREATER -> leftNum.longValue() > rightNum.longValue();
					case GREATER_EQUALS -> leftNum.longValue() >= rightNum.longValue();
					default -> null;
				};
			}
			Boolean leftBool = resolveConstantBoolean(be.getLeft(), depth + 1);
			Boolean rightBool = resolveConstantBoolean(be.getRight(), depth + 1);
			if (leftBool != null && rightBool != null) {
				if (op == BinaryExpr.Operator.EQUALS) {
					return leftBool.booleanValue() == rightBool.booleanValue();
				}
				if (op == BinaryExpr.Operator.NOT_EQUALS) {
					return leftBool.booleanValue() != rightBool.booleanValue();
				}
			}
		}
		return null;
	}

	/**
	 * 判断两个表达式是否均为无副作用的纯读取/字面量表达式且规范化 AST 形态完全一致（如 {@code x} 与 {@code (x)}、{@code a.b} 与 {@code a.b}）。
	 */
	private static boolean areIdenticalPureExpressions(Expression left, Expression right) {
		String normLeft = canonicalPureExpr(left, 0);
		if (normLeft == null) {
			return false;
		}
		String normRight = canonicalPureExpr(right, 0);
		return normLeft.equals(normRight);
	}

	private static String canonicalPureExpr(Expression expr, int depth) {
		if (expr == null || depth > 16) {
			return null;
		}
		Expression u = unwrapEnclosed(expr);
		if (u instanceof NameExpr ne) {
			return "N:" + ne.getNameAsString();
		}
		if (u instanceof ThisExpr) {
			return "THIS";
		}
		if (u instanceof NullLiteralExpr) {
			return "NULL";
		}
		if (u instanceof BooleanLiteralExpr ble) {
			return "B:" + ble.getValue();
		}
		if (u instanceof StringLiteralExpr sle) {
			return "S:" + sle.asString();
		}
		if (u instanceof TextBlockLiteralExpr tble) {
			return "S:" + tble.stripIndent();
		}
		if (u instanceof CharLiteralExpr cle) {
			return "C:" + cle.asChar();
		}
		if (u instanceof DoubleLiteralExpr dle) {
			try {
				return "D:" + Double.doubleToLongBits(dle.asDouble());
			} catch (RuntimeException ignored) {
				return "D:" + dle.getValue();
			}
		}
		Long num = resolveConstantLong(u, depth + 1);
		if (num != null) {
			return "L:" + num;
		}
		if (u instanceof FieldAccessExpr fae) {
			String scope = canonicalPureExpr(fae.getScope(), depth + 1);
			return scope != null ? (scope + "." + fae.getNameAsString()) : null;
		}
		return null;
	}

	private static Long resolveConstantLong(Expression expr, int depth) {
		if (expr == null || depth > 16) {
			return null;
		}
		Expression unwrapped = unwrapEnclosed(expr);
		if (unwrapped instanceof IntegerLiteralExpr ile) {
			try {
				return ile.asNumber().longValue();
			} catch (RuntimeException ignored) {
				return null;
			}
		}
		if (unwrapped instanceof LongLiteralExpr lle) {
			try {
				return lle.asNumber().longValue();
			} catch (RuntimeException ignored) {
				return null;
			}
		}
		if (unwrapped instanceof UnaryExpr ue && ue.getOperator() == UnaryExpr.Operator.MINUS) {
			Long inner = resolveConstantLong(ue.getExpression(), depth + 1);
			return inner != null ? -inner : null;
		}
		return null;
	}

	/**
	 * 严格解析方法引用接收者对应的本文件类型键，封堵外部/内部空壳类型（如 {@code NoOp::verify}）窃取外层宿主类同名方法断言信用（P1-2）。
	 */
	private static String resolveMethodRefTargetTypeKey(
			MethodReferenceExpr mre,
			MethodCallExpr hostCall,
			Map<String, List<MethodDeclaration>> localMethodsByKey) {
		String hostTypeKey = enclosingTypeKey(hostCall);
		String rawScope = stripGenerics(unwrapEnclosed(mre.getScope()).toString());
		if (rawScope.isEmpty()) {
			return null;
		}
		if ("this".equals(rawScope)
				|| hostTypeKey.equals(rawScope)
				|| hostTypeKey.replace('$', '.').equals(rawScope)
				|| extractLastNestedTypeName(hostTypeKey).equals(rawScope)) {
			return hostTypeKey;
		}
		String dottedToDollar = rawScope.replace('.', '$');
		String nestedCandidate = hostTypeKey + "$" + dottedToDollar;
		if (hasAnyMethodForTypeKey(nestedCandidate, localMethodsByKey)) {
			return nestedCandidate;
		}
		if (hasAnyMethodForTypeKey(dottedToDollar, localMethodsByKey)) {
			return dottedToDollar;
		}
		// 向上沿外层宿主类型链查找同文件可见的兄弟/外层嵌套类型
		String prefix = hostTypeKey;
		int dollarIdx = prefix.lastIndexOf('$');
		while (dollarIdx > 0) {
			prefix = prefix.substring(0, dollarIdx);
			String siblingCandidate = prefix + "$" + dottedToDollar;
			if (hasAnyMethodForTypeKey(siblingCandidate, localMethodsByKey)) {
				return siblingCandidate;
			}
			dollarIdx = prefix.lastIndexOf('$');
		}
		return null;
	}

	private static boolean hasAnyMethodForTypeKey(
			String typeKey,
			Map<String, List<MethodDeclaration>> localMethodsByKey) {
		String prefix = typeKey + "::";
		for (String k : localMethodsByKey.keySet()) {
			if (k.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 识别明显零次执行的死 {@code for} 循环（如 {@code for (; false; )} 或 {@code for (int i = 0; i < 0; i++)}，P2-6）。
	 */
	private static boolean isDeadForLoop(ForStmt fs) {
		if (fs.getCompare().isEmpty()) {
			return false;
		}
		Expression cmp = fs.getCompare().get();
		if (Boolean.FALSE.equals(resolveConstantBoolean(cmp, 0))) {
			return true;
		}
		if (fs.getInitialization().size() == 1
				&& fs.getInitialization().get(0) instanceof VariableDeclarationExpr vde
				&& vde.getVariables().size() == 1) {
			VariableDeclarator vd = vde.getVariable(0);
			if (vd.getInitializer().isPresent()) {
				Long initVal = resolveConstantLong(vd.getInitializer().get(), 0);
				if (initVal != null) {
					Expression unwrappedCmp = unwrapEnclosed(cmp);
					if (unwrappedCmp instanceof BinaryExpr be) {
						Long leftVal = resolveForInitOrConstantLong(be.getLeft(), vd.getNameAsString(), initVal);
						Long rightVal = resolveForInitOrConstantLong(be.getRight(), vd.getNameAsString(), initVal);
						if (leftVal != null && rightVal != null) {
							Boolean eval = switch (be.getOperator()) {
								case EQUALS -> leftVal.longValue() == rightVal.longValue();
								case NOT_EQUALS -> leftVal.longValue() != rightVal.longValue();
								case LESS -> leftVal.longValue() < rightVal.longValue();
								case LESS_EQUALS -> leftVal.longValue() <= rightVal.longValue();
								case GREATER -> leftVal.longValue() > rightVal.longValue();
								case GREATER_EQUALS -> leftVal.longValue() >= rightVal.longValue();
								default -> null;
							};
							return Boolean.FALSE.equals(eval);
						}
					}
				}
			}
		}
		return false;
	}

	private static Long resolveForInitOrConstantLong(Expression expr, String loopVar, long initVal) {
		Expression u = unwrapEnclosed(expr);
		if (u instanceof NameExpr ne && loopVar.equals(ne.getNameAsString())) {
			return initVal;
		}
		return resolveConstantLong(u, 0);
	}

	/**
	 * 针对常量选择器 {@code switch (0) { case 1 -> ... }} 仅检查真实命中的分支或 {@code default} 分支（含无 break 穿透，P2-6）。
	 */
	private static boolean switchEntriesContainEffectiveAssertionForConstant(
			List<SwitchEntry> entries,
			Object constSelector,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports,
			Set<MethodDeclaration> visitedHelpers,
			int depth) {
		int matchedIdx = -1;
		int defaultIdx = -1;
		for (int i = 0; i < entries.size(); i++) {
			SwitchEntry entry = entries.get(i);
			if (entry.getLabels().isEmpty()) {
				defaultIdx = i;
				continue;
			}
			for (Expression label : entry.getLabels()) {
				Object labelVal = extractLiteralConstantValue(label);
				if (labelVal != null && labelVal.equals(constSelector)) {
					matchedIdx = i;
					break;
				}
			}
			if (matchedIdx >= 0) {
				break;
			}
		}
		int startIdx = matchedIdx >= 0 ? matchedIdx : defaultIdx;
		if (startIdx < 0) {
			return false;
		}
		for (int i = startIdx; i < entries.size(); i++) {
			SwitchEntry entry = entries.get(i);
			boolean terminated = false;
			for (Statement stmt : entry.getStatements()) {
				if (containsEffectiveAssertion(stmt, localMethodsByKey, assertionImports, visitedHelpers, false, depth + 1)) {
					return true;
				}
				if (stmt instanceof BreakStmt || stmt instanceof ReturnStmt || stmt instanceof ThrowStmt
						|| isUnconditionalAssumptionAbort(stmt)) {
					terminated = true;
					break;
				}
			}
			if (terminated || entry.getType() == SwitchEntry.Type.EXPRESSION || entry.getType() == SwitchEntry.Type.THROWS_STATEMENT
					|| entry.getType() == SwitchEntry.Type.BLOCK) {
				break;
			}
		}
		return false;
	}

	/**
	 * 判断 Lambda 表达式是否会被实际执行：作为非本地遮蔽的已知框架执行器（如 {@code assertThrows}/{@code forEach}）的直接实参，
	 * 或赋给未被重赋值的局部变量后在同一可调用体的可达控制流中显式调用了 {@code var.run()/call()/get()/apply()/accept()}（T1-02 / P1-3）。
	 */
	private static boolean isExecutedLambda(
			LambdaExpr lambda,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports) {
		Optional<Node> parentOpt = lambda.getParentNode();
		while (parentOpt.isPresent() && parentOpt.get() instanceof EnclosedExpr) {
			parentOpt = parentOpt.get().getParentNode();
		}
		if (parentOpt.isEmpty()) {
			return false;
		}
		Node parent = parentOpt.get();
		if (parent instanceof MethodCallExpr mce) {
			if (isLocalMethodCall(mce, localMethodsByKey)) {
				return false;
			}
			String hostName = mce.getNameAsString();
			if (!EXECUTING_LAMBDA_HOST_METHODS.contains(hostName)) {
				return false;
			}
			if (hostName.startsWith("assert")) {
				return mce.getScope().isPresent()
						? assertionImports.isTrustedAssertionReceiver(mce.getScope().get().toString())
						: (assertionImports.wildcardTrustedStatic || assertionImports.importedStaticMethods.contains(hostName));
			}
			return true;
		}
		if (parent instanceof VariableDeclarator vd) {
			String varName = vd.getNameAsString();
			Optional<CallableDeclaration> enclosing = vd.findAncestor(CallableDeclaration.class);
			if (enclosing.isEmpty()) {
				return false;
			}
			CallableDeclaration<?> ownerCallable = enclosing.get();
			// P1-3: 若该变量在所在方法内存在任何重赋值（如 r = () -> {}），保守拒绝授予执行信用
			for (AssignExpr assign : ownerCallable.findAll(AssignExpr.class)) {
				if (unwrapEnclosed(assign.getTarget()) instanceof NameExpr targetName
						&& varName.equals(targetName.getNameAsString())
						&& belongsToSameLexicalCallable(assign, ownerCallable)) {
					return false;
				}
			}
			for (MethodCallExpr call : ownerCallable.findAll(MethodCallExpr.class)) {
				if (call.getScope().isPresent()
						&& varName.equals(normalizeScopeText(call.getScope().get()))
						&& FUNCTIONAL_INVOCATION_METHODS.contains(call.getNameAsString())
						&& belongsToSameLexicalCallable(call, ownerCallable)
						&& !isNodeInPrunedDeadBranch(call, ownerCallable)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 检查节点是否位于 {@code if (false)}、{@code while (false)}、零次 {@code for} 循环或无条件 {@code return}/{@code throw} 之后的死分支中（P1-3）。
	 */
	private static boolean isNodeInPrunedDeadBranch(Node target, Node stopAncestor) {
		Node cur = target;
		int depth = 0;
		while (cur != null && cur != stopAncestor && depth++ < MAX_AST_DEPTH) {
			Optional<Node> parentOpt = cur.getParentNode();
			if (parentOpt.isEmpty()) {
				break;
			}
			Node parent = parentOpt.get();
			if (parent instanceof IfStmt ifStmt) {
				Boolean cond = resolveConstantBoolean(ifStmt.getCondition(), 0);
				if (Boolean.FALSE.equals(cond) && cur == ifStmt.getThenStmt()) {
					return true;
				}
				if (Boolean.TRUE.equals(cond) && ifStmt.getElseStmt().isPresent() && cur == ifStmt.getElseStmt().get()) {
					return true;
				}
			} else if (parent instanceof WhileStmt ws && cur == ws.getBody()
					&& Boolean.FALSE.equals(resolveConstantBoolean(ws.getCondition(), 0))) {
				return true;
			} else if (parent instanceof ForStmt fs && cur == fs.getBody() && isDeadForLoop(fs)) {
				return true;
			} else if (parent instanceof com.github.javaparser.ast.expr.ConditionalExpr ce) {
				Boolean cond = resolveConstantBoolean(ce.getCondition(), 0);
				if (Boolean.FALSE.equals(cond) && cur == ce.getThenExpr()) {
					return true;
				}
				if (Boolean.TRUE.equals(cond) && cur == ce.getElseExpr()) {
					return true;
				}
			} else if (parent instanceof BinaryExpr be && cur == be.getRight()) {
				if (be.getOperator() == BinaryExpr.Operator.AND
						&& Boolean.FALSE.equals(resolveConstantBoolean(be.getLeft(), 0))) {
					return true;
				}
				if (be.getOperator() == BinaryExpr.Operator.OR
						&& Boolean.TRUE.equals(resolveConstantBoolean(be.getLeft(), 0))) {
					return true;
				}
			} else if (parent instanceof BlockStmt block && cur instanceof Statement curStmt) {
				for (Statement s : block.getStatements()) {
					if (s == curStmt) {
						break;
					}
					if (s instanceof ReturnStmt || s instanceof ThrowStmt || isUnconditionalAssumptionAbort(s)) {
						return true;
					}
				}
			}
			cur = parent;
		}
		return false;
	}

	private static boolean isTrustedAssertionCall(
			MethodCallExpr call,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports) {
		String name = call.getNameAsString();
		boolean assertionNamed = name.startsWith("assert") || "fail".equals(name);
		if (!assertionNamed) {
			return false;
		}
		boolean trustedReceiver;
		if (call.getScope().isPresent()) {
			trustedReceiver = assertionImports.isTrustedAssertionReceiver(call.getScope().get().toString());
		} else {
			// 局部类/嵌套类自身声明的同名同参方法（如 private static void assertFake() {}）绝不可借由通配静态导入获得可信断言信用
			String localKey = localMethodKey(enclosingTypeKey(call), name, call.getArguments().size());
			if (localMethodsByKey != null && localMethodsByKey.containsKey(localKey)) {
				return false;
			}
			boolean explicitlyImported = assertionImports.importedStaticMethods.contains(name);
			boolean wildcardCanonical = assertionImports.wildcardTrustedStatic
					&& CANONICAL_TRUSTED_ASSERTION_METHOD_NAMES.contains(name);
			trustedReceiver = explicitlyImported || wildcardCanonical;
		}
		if (!trustedReceiver) {
			return false;
		}
		if (ASSERTJ_BUILDER_ENTRY_METHODS.contains(name)) {
			// Hamcrest 2/3 参 MatcherAssert.assertThat(actual, matcher) / assertThat(reason, actual, matcher) 属于独立终结断言，不走 AssertJ 链式构建器校验
			if ("assertThat".equals(name)
					&& (call.getArguments().size() >= 2 || assertionImports.isMatcherAssertCall(call))) {
				return call.getArguments().size() >= 2;
			}
			return hasEffectiveAssertJTerminalCall(call);
		}
		return !isTautologicalOrEmptyAssertion(call, name, localMethodsByKey, assertionImports);
	}

	/**
	 * 基于 AssertJ 终结断言动词白名单校验 {@code assertThat(...)} 链上至少存在一处非恒真的终结断言调用，
	 * 封堵 {@code assertThat(x).toString()} / {@code .hashCode()} / {@code .asInstanceOf(...)} 及
	 * {@code assertThat(true).isTrue()} / {@code assertThat(x).isEqualTo(x)} 等假绿绕过（P1-1 / P2-6）。
	 */
	private static boolean hasEffectiveAssertJTerminalCall(MethodCallExpr builderCall) {
		Expression subject = builderCall.getArguments().size() == 1 ? builderCall.getArgument(0) : null;
		boolean subjectTransformed = false;
		Node cur = builderCall;
		int depth = 0;
		while (depth++ < MAX_AST_DEPTH) {
			Optional<Node> parentOpt = cur.getParentNode();
			if (parentOpt.isEmpty()) {
				return false;
			}
			Node parent = parentOpt.get();
			if (parent instanceof EnclosedExpr) {
				cur = parent;
				continue;
			}
			if (parent instanceof MethodCallExpr outer
					&& outer.getScope().isPresent()
					&& outer.getScope().get() == cur) {
				String mName = outer.getNameAsString();
				if (isAssertJTerminalAssertionName(mName)) {
					if (subjectTransformed || !isTautologicalAssertJTerminal(subject, outer, mName)) {
						return true;
					}
				} else if ("extracting".equals(mName)
						|| "filteredOn".equals(mName)
						|| "map".equals(mName)
						|| "flatMap".equals(mName)
						|| "flatExtracting".equals(mName)
						|| "size".equals(mName)
						|| "element".equals(mName)
						|| "first".equals(mName)
						|| "last".equals(mName)) {
					subjectTransformed = true;
				}
				cur = outer;
				continue;
			}
			return false;
		}
		return false;
	}

	private static boolean isAssertJTerminalAssertionName(String methodName) {
		if (methodName == null || methodName.isEmpty() || ASSERTJ_FALSE_TERMINAL_METHODS.contains(methodName)) {
			return false;
		}
		for (String prefix : ASSERTJ_TERMINAL_PREFIXES) {
			if (methodName.equals(prefix)) {
				return true;
			}
			if (methodName.startsWith(prefix) && methodName.length() > prefix.length()) {
				char next = methodName.charAt(prefix.length());
				if (Character.isUpperCase(next)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isTautologicalAssertJTerminal(Expression subject, MethodCallExpr terminalCall, String mName) {
		if (subject == null) {
			return false;
		}
		List<Expression> args = terminalCall.getArguments();
		if ("isTrue".equals(mName) && args.isEmpty()) {
			return Boolean.TRUE.equals(resolveConstantBoolean(subject, 0));
		}
		if ("isFalse".equals(mName) && args.isEmpty()) {
			return Boolean.FALSE.equals(resolveConstantBoolean(subject, 0));
		}
		if ("isNotNull".equals(mName) && args.isEmpty()) {
			return isGuaranteedNonNullExpr(subject);
		}
		if ("isNull".equals(mName) && args.isEmpty()) {
			return unwrapCastAndEnclosed(subject) instanceof NullLiteralExpr;
		}
		if (("isEqualTo".equals(mName) || "isSameAs".equals(mName)) && args.size() == 1) {
			if (areIdenticalPureExpressions(subject, args.get(0))) {
				return true;
			}
			Object a = extractLiteralConstantValue(subject);
			Object b = extractLiteralConstantValue(args.get(0));
			return a != null && a.equals(b);
		}
		if ("isNotEqualTo".equals(mName) && args.size() == 1) {
			Object a = extractLiteralConstantValue(subject);
			Object b = extractLiteralConstantValue(args.get(0));
			return a != null && b != null && !a.equals(b);
		}
		if ("isNotSameAs".equals(mName) && args.size() == 1) {
			Expression s = unwrapEnclosed(subject);
			Expression a = unwrapEnclosed(args.get(0));
			return s instanceof ObjectCreationExpr || s instanceof ArrayCreationExpr
					|| a instanceof ObjectCreationExpr || a instanceof ArrayCreationExpr;
		}
		if ("doesNotThrowAnyException".equals(mName) && args.isEmpty()) {
			return isEmptyOrConstantLambda(subject);
		}
		return false;
	}

	private static boolean isGuaranteedNonNullExpr(Expression expr) {
		Expression target = unwrapEnclosed(expr);
		return target instanceof ObjectCreationExpr
				|| target instanceof ArrayCreationExpr
				|| target instanceof ThisExpr
				|| target instanceof ClassExpr
				|| target instanceof LambdaExpr
				|| target instanceof MethodReferenceExpr
				|| target instanceof StringLiteralExpr
				|| target instanceof TextBlockLiteralExpr
				|| target instanceof LiteralStringValueExpr
				|| target instanceof BooleanLiteralExpr
				|| target instanceof DoubleLiteralExpr
				|| target instanceof CharLiteralExpr
				|| target instanceof IntegerLiteralExpr
				|| target instanceof LongLiteralExpr;
	}

	/**
	 * 拦截恒真字面量/同表达式断言与空体/空壳执行器断言（如 {@code assertTrue(true)}、{@code assertTrue(x == x)}、
	 * {@code assertTrue(Boolean.TRUE)}、{@code assertEquals(x, x)}、{@code assertEquals(1.0, 1.0)}、
	 * {@code assertNotEquals(1, 2)}、{@code assertNotSame(new Object(), new Object())}、
	 * {@code assertNotNull(this)}、{@code assertNotNull(new int[0])}、{@code assertDoesNotThrow(() -> {})}、
	 * {@code assertAll(() -> Assertions.assertTrue(true))}），封堵空壳假绿测试（P1-2 / T1-04 / P2-6）。
	 */
	private static boolean isStringLiteralOrTextBlock(Expression expr) {
		return expr instanceof StringLiteralExpr || expr instanceof TextBlockLiteralExpr;
	}

	private static boolean isTautologicalOrEmptyAssertion(
			MethodCallExpr call,
			String name,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports) {
		List<Expression> args = call.getArguments();
		boolean junit4LeadingMsg = assertionImports != null
				&& assertionImports.isJUnit4AssertCall(call)
				&& !args.isEmpty()
				&& isStringLiteralOrTextBlock(unwrapEnclosed(args.get(0)));
		if ("assertTrue".equals(name) && !args.isEmpty()) {
			int idx = (junit4LeadingMsg && args.size() >= 2) ? 1 : 0;
			return Boolean.TRUE.equals(resolveConstantBoolean(args.get(idx), 0));
		}
		if ("assertFalse".equals(name) && !args.isEmpty()) {
			int idx = (junit4LeadingMsg && args.size() >= 2) ? 1 : 0;
			return Boolean.FALSE.equals(resolveConstantBoolean(args.get(idx), 0));
		}
		if (("assertEquals".equals(name)
				|| "assertSame".equals(name)
				|| "assertArrayEquals".equals(name)
				|| "assertIterableEquals".equals(name))
				&& args.size() >= 2) {
			int offset = (junit4LeadingMsg && args.size() >= 3) ? 1 : 0;
			if (areIdenticalPureExpressions(args.get(offset), args.get(offset + 1))) {
				return true;
			}
			Object a = extractLiteralConstantValue(args.get(offset));
			Object b = extractLiteralConstantValue(args.get(offset + 1));
			return a != null && a.equals(b);
		}
		if ("assertNotEquals".equals(name) && args.size() >= 2) {
			int offset = (junit4LeadingMsg && args.size() >= 3) ? 1 : 0;
			Object a = extractLiteralConstantValue(args.get(offset));
			Object b = extractLiteralConstantValue(args.get(offset + 1));
			return a != null && b != null && !a.equals(b);
		}
		if ("assertNotSame".equals(name) && args.size() >= 2) {
			int offset = (junit4LeadingMsg && args.size() >= 3) ? 1 : 0;
			Expression a = unwrapEnclosed(args.get(offset));
			Expression b = unwrapEnclosed(args.get(offset + 1));
			return a instanceof ObjectCreationExpr || a instanceof ArrayCreationExpr
					|| b instanceof ObjectCreationExpr || b instanceof ArrayCreationExpr;
		}
		if ("assertNotNull".equals(name) && !args.isEmpty()) {
			int idx = (junit4LeadingMsg && args.size() >= 2) ? 1 : 0;
			return isGuaranteedNonNullExpr(args.get(idx));
		}
		if ("assertNull".equals(name) && !args.isEmpty()) {
			int idx = (junit4LeadingMsg && args.size() >= 2) ? 1 : 0;
			return unwrapCastAndEnclosed(args.get(idx)) instanceof NullLiteralExpr;
		}
		if ("assertDoesNotThrow".equals(name) && !args.isEmpty()) {
			return isEmptyOrConstantLambda(args.get(0));
		}
		if (("assertTimeout".equals(name) || "assertTimeoutPreemptively".equals(name)) && args.size() >= 2) {
			return isEmptyOrConstantLambda(args.get(1));
		}
		if ("assertAll".equals(name)) {
			if (args.isEmpty()) {
				return true;
			}
			boolean sawExecutable = false;
			for (Expression arg : args) {
				Expression u = unwrapEnclosed(arg);
				if (u instanceof StringLiteralExpr || u instanceof TextBlockLiteralExpr) {
					continue;
				}
				sawExecutable = true;
				if (isEmptyLambda(u)
						|| !callbackContainsEffectiveAssertion(
								u, call, localMethodsByKey, assertionImports, new HashSet<>())) {
					return true;
				}
			}
			return !sawExecutable;
		}
		return false;
	}

	private static Expression unwrapCastAndEnclosed(Expression expr) {
		Expression cur = expr;
		int depth = 0;
		while (cur != null && depth++ < MAX_AST_DEPTH) {
			if (cur instanceof EnclosedExpr ee) {
				cur = ee.getInner();
			} else if (cur instanceof CastExpr ce) {
				cur = ce.getExpression();
			} else {
				break;
			}
		}
		return cur;
	}

	private static boolean isEmptyLambda(Expression expr) {
		Expression u = unwrapEnclosed(expr);
		if (u instanceof LambdaExpr le) {
			Statement body = le.getBody();
			return body instanceof BlockStmt bs && bs.getStatements().isEmpty();
		}
		return false;
	}

	private static boolean isEmptyOrConstantLambda(Expression expr) {
		Expression u = unwrapEnclosed(expr);
		if (!(u instanceof LambdaExpr le)) {
			return false;
		}
		Statement body = le.getBody();
		if (body instanceof BlockStmt bs) {
			if (bs.getStatements().isEmpty()) {
				return true;
			}
			if (bs.getStatements().size() == 1 && bs.getStatement(0) instanceof ReturnStmt rs) {
				return rs.getExpression().isEmpty()
						|| extractLiteralConstantValue(rs.getExpression().get()) != null;
			}
			return false;
		}
		if (body.isExpressionStmt()) {
			return extractLiteralConstantValue(body.asExpressionStmt().getExpression()) != null;
		}
		return false;
	}

	private static Object extractLiteralConstantValue(Expression expr) {
		Expression u = unwrapEnclosed(expr);
		if (u instanceof BooleanLiteralExpr ble) {
			return ble.getValue();
		}
		if (u instanceof StringLiteralExpr sle) {
			return sle.asString();
		}
		if (u instanceof TextBlockLiteralExpr tble) {
			return tble.stripIndent();
		}
		if (u instanceof CharLiteralExpr cle) {
			return Character.valueOf(cle.asChar());
		}
		if (u instanceof DoubleLiteralExpr dle) {
			try {
				return Double.valueOf(dle.asDouble());
			} catch (RuntimeException ignored) {
				return dle.getValue();
			}
		}
		if (u instanceof NullLiteralExpr) {
			return "<null>";
		}
		Long num = resolveConstantLong(u, 0);
		if (num != null) {
			return num;
		}
		return null;
	}

	private static boolean catchesAssertionOrError(Type type) {
		if (type instanceof UnionType ut) {
			for (Type elem : ut.getElements()) {
				if (catchesAssertionOrError(elem)) {
					return true;
				}
			}
			return false;
		}
		String raw = stripGenerics(type.asString());
		return ASSERTION_SWALLOWING_TYPES.contains(raw)
				|| ASSERTION_SWALLOWING_TYPES.contains(extractSimpleName(raw));
	}

	private static boolean isExemptHandlerConstructorRef(MethodReferenceExpr mre, ForbiddenSymbolIndex index) {
		if (index.hasLocalEnsureHandlerRegisteredMethod || !"new".equals(mre.getIdentifier())) {
			return false;
		}
		String scopeSimple = extractSimpleName(mre.getScope().toString());
		if (!scopeSimple.endsWith("Handler")) {
			return false;
		}
		Optional<Node> parent = mre.getParentNode();
		if (parent.isPresent() && parent.get() instanceof MethodCallExpr mce
				&& "ensureHandlerRegistered".equals(mce.getNameAsString())
				&& mce.getArguments().size() == 2
				&& mce.getArgument(1) == mre) {
			if (mce.getScope().isPresent()) {
				String receiver = mce.getScope().get().toString();
				return index.assertionImports.isTrustedAcceptanceKitReceiver(receiver);
			}
			return index.hasStaticImportEnsureHandlerRegistered;
		}
		return false;
	}

	private static boolean isOnlyUsedInEnsureHandlerRegistered(
			CompilationUnit cu,
			String handlerSimpleName,
			String handlerFqcn,
			ForbiddenSymbolIndex index) {
		int exemptCount = 0;
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String scope = mre.getScope().toString();
			if (handlerSimpleName.equals(scope) || handlerFqcn.equals(scope)) {
				if (!isExemptHandlerConstructorRef(mre, index)) {
					return false;
				}
				exemptCount++;
			}
		}
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String n = cit.getNameWithScope();
			if (handlerSimpleName.equals(n) || handlerFqcn.equals(n)) {
				boolean insideMethodRef = cit.findAncestor(MethodReferenceExpr.class)
						.map(mre -> isExemptHandlerConstructorRef(mre, index))
						.orElse(false);
				if (!insideMethodRef) {
					return false;
				}
			}
		}
		for (NameExpr ne : cu.findAll(NameExpr.class)) {
			if (handlerSimpleName.equals(ne.getNameAsString())) {
				boolean insideMethodRef = ne.findAncestor(MethodReferenceExpr.class)
						.map(mre -> isExemptHandlerConstructorRef(mre, index))
						.orElse(false);
				if (!insideMethodRef) {
					return false;
				}
			}
		}
		return exemptCount > 0;
	}

	private static boolean isInForbiddenPackage(String pkg, Set<String> forbiddenPrefixes) {
		if (pkg == null || pkg.isEmpty()) {
			return false;
		}
		for (String prefix : forbiddenPrefixes) {
			if (pkg.equals(prefix) || pkg.startsWith(prefix + ".")) {
				return true;
			}
		}
		return false;
	}

	private static boolean isClassInForbiddenPackage(String fqcn, Set<String> forbiddenPrefixes) {
		int lastDot = fqcn.lastIndexOf('.');
		if (lastDot <= 0) {
			return false;
		}
		String pkg = fqcn.substring(0, lastDot);
		return isInForbiddenPackage(pkg, forbiddenPrefixes);
	}

	private static String stripLastSegment(String fqcn) {
		int lastDot = fqcn.lastIndexOf('.');
		return lastDot > 0 ? fqcn.substring(0, lastDot) : fqcn;
	}

	/**
	 * 线性剥离类型字符串中的平衡泛型实参（支持限定泛型 {@code Outer<String>.Inner<T>}）、
	 * 类型注解（{@code java.lang.@Deprecated Class<?>} / {@code @SuppressWarnings("x") Unsafe}）与数组后缀（P2-4）。
	 */
	private static String stripGenerics(String typeText) {
		if (typeText == null || typeText.isEmpty()) {
			return "";
		}
		StringBuilder noGenerics = new StringBuilder(typeText.length());
		int angleDepth = 0;
		for (int i = 0; i < typeText.length(); i++) {
			char c = typeText.charAt(i);
			if (c == '<') {
				angleDepth++;
			} else if (c == '>') {
				if (angleDepth > 0) {
					angleDepth--;
				}
			} else if (angleDepth == 0) {
				noGenerics.append(c);
			}
		}
		String s = noGenerics.toString();
		StringBuilder noAnnotations = new StringBuilder(s.length());
		int i = 0;
		while (i < s.length()) {
			char c = s.charAt(i);
			if (c == '@') {
				i++;
				while (i < s.length()
						&& (Character.isJavaIdentifierPart(s.charAt(i)) || s.charAt(i) == '.')) {
					i++;
				}
				while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
					i++;
				}
				if (i < s.length() && s.charAt(i) == '(') {
					int parenDepth = 1;
					i++;
					boolean inQuote = false;
					while (i < s.length() && parenDepth > 0) {
						char pc = s.charAt(i++);
						if (pc == '\\' && inQuote && i < s.length()) {
							i++;
						} else if (pc == '"') {
							inQuote = !inQuote;
						} else if (!inQuote) {
							if (pc == '(') {
								parenDepth++;
							} else if (pc == ')') {
								parenDepth--;
							}
						}
					}
				}
				continue;
			}
			noAnnotations.append(c);
			i++;
		}
		String cleaned = noAnnotations.toString();
		int bracket = cleaned.indexOf('[');
		if (bracket >= 0) {
			cleaned = cleaned.substring(0, bracket);
		}
		// 压缩类型注解移除后在 "." 附近残留的空白（如 "java.lang. Class" -> "java.lang.Class"）
		StringBuilder compact = new StringBuilder(cleaned.length());
		for (int j = 0; j < cleaned.length(); j++) {
			char ch = cleaned.charAt(j);
			if (!Character.isWhitespace(ch)) {
				compact.append(ch);
			}
		}
		return compact.toString();
	}

	private static String extractSimpleName(String name) {
		int dot = name.lastIndexOf('.');
		return dot >= 0 ? name.substring(dot + 1) : name;
	}

	private static String extractLastNestedTypeName(String nestedKey) {
		int dollar = nestedKey.lastIndexOf('$');
		return dollar >= 0 ? nestedKey.substring(dollar + 1) : nestedKey;
	}

	/**
	 * 拼接完整嵌套类型路径（如 {@code Outer$Inner}），防止不同外层类下的同名内部类发生方法索引键碰撞（P2-7）。
	 */
	private static String enclosingTypeKey(Node node) {
		List<String> names = new ArrayList<>();
		Optional<Node> cursor = node instanceof TypeDeclaration<?> ? Optional.of(node) : node.getParentNode();
		int depth = 0;
		while (cursor.isPresent() && depth++ < MAX_AST_DEPTH) {
			Node cur = cursor.get();
			if (cur instanceof TypeDeclaration<?> td) {
				names.add(td.getNameAsString());
			}
			cursor = cur.getParentNode();
		}
		if (names.isEmpty()) {
			return "<top>";
		}
		Collections.reverse(names);
		return String.join("$", names);
	}

	private static String localMethodKey(String typeKey, String name, int arity) {
		return typeKey + "#" + name + "/" + arity;
	}

	private static String localMethodRefKey(String typeKey, String name) {
		return typeKey + "::" + name;
	}

	private static String enclosingMemberName(Node node) {
		Optional<CallableDeclaration> callable = node.findAncestor(CallableDeclaration.class);
		if (callable.isPresent()) {
			return callable.get().getNameAsString();
		}
		if (node.findAncestor(InitializerDeclaration.class).isPresent()) {
			return "<init>";
		}
		return node.findAncestor(TypeDeclaration.class)
				.map(td -> td.getNameAsString())
				.orElse("<class>");
	}

	private static int lineOf(Node node) {
		return node.getBegin().map(pos -> pos.line).orElse(-1);
	}

	private record TrustedAssertionImports(
			String currentPackage,
			boolean wildcardTrustedStatic,
			boolean junit4StaticAssert,
			Set<String> importedStaticMethods,
			Map<String, String> explicitTypeImportsBySimple,
			Set<String> wildcardTypeImportPackages) {

		boolean isJUnit4AssertCall(MethodCallExpr call) {
			if (call.getScope().isPresent()) {
				String recv = call.getScope().get().toString();
				if ("org.junit.Assert".equals(recv)) {
					return true;
				}
				return "Assert".equals(recv) && isCanonicalSimpleReceiver("Assert");
			}
			return junit4StaticAssert;
		}

		boolean isMatcherAssertCall(MethodCallExpr call) {
			if (call.getScope().isPresent()) {
				String recv = call.getScope().get().toString();
				if ("org.hamcrest.MatcherAssert".equals(recv)) {
					return true;
				}
				return "MatcherAssert".equals(recv) && isCanonicalSimpleReceiver("MatcherAssert");
			}
			return false;
		}

		/**
		 * 严格核验断言接收者必须解析至规范框架 FQCN（封堵外包同名 {@code import com.evil.Assertions} 或同包伪造类欺骗）。
		 */
		boolean isTrustedAssertionReceiver(String receiver) {
			if (receiver == null || receiver.isBlank()) {
				return false;
			}
			if (receiver.contains(".")) {
				return TRUSTED_ASSERTION_FQCNS.contains(receiver);
			}
			return isCanonicalSimpleReceiver(receiver);
		}

		/**
		 * 严格核验处理器注册豁免接收者必须解析至规范 {@code InProcessAcceptanceKit}。
		 */
		boolean isTrustedAcceptanceKitReceiver(String receiver) {
			if (receiver == null || receiver.isBlank()) {
				return false;
			}
			if (ACCEPTANCE_KIT_FQCN.equals(receiver)) {
				return true;
			}
			return ACCEPTANCE_KIT_SIMPLE.equals(receiver) && isCanonicalSimpleReceiver(ACCEPTANCE_KIT_SIMPLE);
		}

		private boolean isCanonicalSimpleReceiver(String simpleName) {
			Set<String> canonicals = CANONICAL_FQCNS_BY_SIMPLE.get(simpleName);
			if (canonicals == null) {
				return false;
			}
			String explicit = explicitTypeImportsBySimple.get(simpleName);
			if (explicit != null) {
				return canonicals.contains(explicit);
			}
			Set<String> canonicalPkgs = CANONICAL_PACKAGES_BY_SIMPLE.get(simpleName);
			if (canonicalPkgs == null) {
				return false;
			}
			if (canonicalPkgs.contains(currentPackage)) {
				return true;
			}
			for (String pkg : canonicalPkgs) {
				if (wildcardTypeImportPackages.contains(pkg)) {
					return true;
				}
			}
			return false;
		}
	}

	private static boolean matchesForbiddenFqcnOrInner(String candidate, Set<String> forbiddenFqcn) {
		if (candidate == null || candidate.isBlank() || forbiddenFqcn == null || forbiddenFqcn.isEmpty()) {
			return false;
		}
		if (forbiddenFqcn.contains(candidate)) {
			return true;
		}
		for (String fqcn : forbiddenFqcn) {
			if (candidate.startsWith(fqcn + ".")) {
				return true;
			}
		}
		return false;
	}

	private record ForbiddenSymbolIndex(
			String currentPackage,
			boolean implicitForbiddenPackageVisibility,
			boolean hasStaticImportEnsureHandlerRegistered,
			boolean hasLocalEnsureHandlerRegisteredMethod,
			TrustedAssertionImports assertionImports,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenSimpleNames,
			Set<String> explicitlyImportedSafeSimpleNames,
			Set<String> declaredTypeSimpleNames,
			Set<String> allowedHandlerSimpleNames,
			Set<String> forbiddenPackagePrefixes) {

		boolean isForbiddenTypeName(String rawType) {
			if (rawType == null || rawType.isBlank()) {
				return false;
			}
			String clean = stripGenerics(rawType);
			if (matchesForbiddenFqcnOrInner(clean, forbiddenFqcn) || isClassInForbiddenPackage(clean, forbiddenPackagePrefixes)) {
				return true;
			}
			int firstDot = clean.indexOf('.');
			if (firstDot > 0) {
				String leading = clean.substring(0, firstDot);
				if (!explicitlyImportedSafeSimpleNames.contains(leading)
						&& forbiddenSimpleNames.contains(leading)) {
					return true;
				}
			}
			if (!clean.contains(".")
					&& !explicitlyImportedSafeSimpleNames.contains(clean)
					&& forbiddenSimpleNames.contains(clean)) {
				return true;
			}
			if (!clean.contains(".") && implicitForbiddenPackageVisibility
					&& !explicitlyImportedSafeSimpleNames.contains(clean)
					&& !declaredTypeSimpleNames.contains(clean)) {
				if (clean.endsWith("Module")
						|| clean.endsWith("Helper")
						|| clean.endsWith("Handler")
						|| clean.endsWith("Service")
						|| clean.endsWith("Manager")
						|| clean.endsWith("System")
						|| clean.endsWith("Logic")
						|| clean.endsWith("Controller")
						|| clean.endsWith("Repository")
						|| clean.endsWith("Cache")
						|| clean.endsWith("Store")
						|| clean.endsWith("Engine")
						|| clean.endsWith("Facade")
						|| clean.endsWith("State")
						|| clean.endsWith("Data")
						|| clean.endsWith("Util")
						|| clean.endsWith("Processor")
						|| clean.endsWith("Dao")
						|| clean.endsWith("DAO")) {
					return !SAFE_FRAMEWORK_SIMPLE_NAMES.contains(clean);
				}
			}
			return false;
		}

		boolean isForbiddenModuleNameIgnoringSafeDecoy(String rawModuleSimpleName) {
			if (rawModuleSimpleName == null || rawModuleSimpleName.isBlank()) {
				return false;
			}
			String clean = stripGenerics(rawModuleSimpleName);
			if (forbiddenFqcn.contains(clean) || isClassInForbiddenPackage(clean, forbiddenPackagePrefixes)) {
				return true;
			}
			if (!clean.contains(".") && forbiddenSimpleNames.contains(clean)) {
				return true;
			}
			if (!clean.contains(".") && implicitForbiddenPackageVisibility && clean.endsWith("Module")) {
				return !SAFE_FRAMEWORK_SIMPLE_NAMES.contains(clean);
			}
			return false;
		}
	}
}
