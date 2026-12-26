package cn.game.games.core.guard.cleanroom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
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
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.IntersectionType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnionType;
import com.github.javaparser.ast.type.WildcardType;

/**
 * 基于 JavaParser AST 的双盲净室测试源码白盒越界引用与假绿空壳断言静态门禁。
 * <p>
 * 核心拦截能力：
 * <ul>
 *   <li>剥离 UTF-8 BOM 并开启 JLS §3.3 Unicode 转义预解码，封堵词法编码绕过；</li>
 *   <li>拦截反射、{@code Class.forName}/{@code loadClass}、{@code MethodHandles}/{@code VarHandle}、{@code java.lang.foreign}、
 *       {@code ReflectionTestUtils}/{@code FieldUtils}/{@code AopTestUtils}/{@code BeanUtils}/{@code ProcessBuilder}、全限定 {@code Unsafe}
 *       以及对应方法引用（如 {@code Class::forName} / {@code Field::setAccessible}）后门；</li>
 *   <li>禁止同名嵌套/局部类型遮蔽 {@code Assertions}/{@code InProcessAcceptanceKit}，禁止局部声明同名 {@code ensureHandlerRegistered}/
 *       {@code executeContractCase}/{@code executeMatrixRow} 伪造豁免或空壳断言；</li>
 *   <li>全位置扫描类/记录/枚举继承与实现、字段/构造器/初始化块/方法、通配符/数组/强转/{@code instanceof}、常量字符串拼接/文本块、
 *       括号与 {@code this.} 作用域以及跨嵌套闭包变量捕获；</li>
 *   <li>拦截空文件、空壳 {@code @Test}、{@code if (false)} 死代码断言、变量重赋值空回调、重载方法引用空壳，以及带早退
 *       {@code return} 或 {@code finally { return; }} 吞没 {@code AssertionError/Error/Throwable} 的违规 {@code catch} 块。</li>
 * </ul>
 * </p>
 */
public final class CleanRoomIsolationVerifier {

	/** 严禁在净室契约测试中出现的反射、类加载与 MethodHandles 后门方法名 */
	private static final Set<String> FORBIDDEN_REFLECTION_METHODS = Set.of(
			"forName",
			"loadClass",
			"findClass",
			"defineClass",
			"getField",
			"getFields",
			"getMethod",
			"getMethods",
			"getConstructor",
			"getConstructors",
			"getDeclaredField",
			"getDeclaredFields",
			"getDeclaredMethod",
			"getDeclaredMethods",
			"getDeclaredConstructor",
			"getDeclaredConstructors",
			"setAccessible",
			"trySetAccessible",
			"addOpens",
			"lookup",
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
			"unreflectVarHandle");

	/** 严禁调用的反射工具、FFM、进程与底层内存操作类型简单名 */
	private static final Set<String> FORBIDDEN_REFLECTION_UTILITY_TYPES = Set.of(
			"Unsafe",
			"ReflectionTestUtils",
			"ReflectionUtils",
			"AopTestUtils",
			"BeanUtils",
			"FieldUtils",
			"MethodUtils",
			"ConstructorUtils",
			"MethodHandles",
			"VarHandle",
			"LambdaMetafactory",
			"Instrumentation",
			"MemorySegment",
			"Linker",
			"SymbolLookup",
			"ProcessBuilder");

	/** 严禁出现的底层内存操作或 FFM 包/全限定前缀 */
	private static final Set<String> FORBIDDEN_UNSAFE_FQCNS = Set.of(
			"sun.misc.Unsafe",
			"jdk.internal.misc.Unsafe");

	/** 严禁导入的底层反射与外部内存访问包前缀 */
	private static final Set<String> FORBIDDEN_REFLECTION_IMPORT_PREFIXES = Set.of(
			"java.lang.reflect",
			"java.lang.foreign");

	/** 视为能够吞没 JUnit 断言或第一阶段架构不变量错误的异常类型名 */
	private static final Set<String> ASSERTION_SWALLOWING_TYPES = Set.of(
			"Throwable",
			"Error",
			"AssertionError",
			"ArchitectureInvariantError",
			"java.lang.Throwable",
			"java.lang.Error",
			"java.lang.AssertionError",
			"cn.game.core.guard.ArchitectureInvariantError");

	/** 可信断言框架及官方验收工具接收者名（拒绝把本地空方法 assertNothing() 误判为有效断言） */
	private static final Set<String> TRUSTED_ASSERTION_RECEIVERS = Set.of(
			"Assertions",
			"Assert",
			"MatcherAssert",
			"InProcessAcceptanceKit",
			"org.junit.jupiter.api.Assertions",
			"org.junit.Assert",
			"org.assertj.core.api.Assertions",
			"org.hamcrest.MatcherAssert",
			"cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit");

	/** 禁止在测试源码内部以同名类型遮蔽的可信框架类型简名 */
	private static final Set<String> SHADOW_FORBIDDEN_TYPE_NAMES = Set.of(
			"Assertions",
			"Assert",
			"MatcherAssert",
			"InProcessAcceptanceKit");

	/** 禁止在测试源码内部以同名方法遮蔽的豁免或契约执行入口方法名 */
	private static final Set<String> SHADOW_FORBIDDEN_METHOD_NAMES = Set.of(
			"ensureHandlerRegistered",
			"executeContractCase",
			"executeMatrixRow");

	/** 可信静态断言导入包前缀 */
	private static final Set<String> TRUSTED_STATIC_ASSERTION_PREFIXES = Set.of(
			"org.junit.jupiter.api.Assertions.",
			"org.junit.Assert.",
			"org.assertj.core.api.Assertions.",
			"org.hamcrest.MatcherAssert.",
			"cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit.");

	/** 唯一允许传入 XxxHandler::new 的处理器注册工具类全限定名 */
	private static final String ACCEPTANCE_KIT_FQCN = "cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit";
	/** 唯一允许传入 XxxHandler::new 的处理器注册工具类简单名 */
	private static final String ACCEPTANCE_KIT_SIMPLE = "InProcessAcceptanceKit";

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

		ForbiddenSymbolIndex symbolIndex = buildForbiddenSymbolIndex(cu, policy);
		TrustedAssertionImports assertionImports = buildTrustedAssertionImports(cu);

		checkShadowingDeclarations(cu, sourceName, violations);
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
			CleanRoomIsolationPolicy policy) {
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
				if (isInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())) {
					wildcardForbiddenImport = true;
				}
			} else if (forbiddenFqcn.contains(impName)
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
				forbiddenFqcn,
				forbiddenSimpleNames,
				explicitlyImportedSafeSimpleNames,
				declaredTypeSimpleNames,
				allowedHandlerSimpleNamesForRegistration,
				policy.forbiddenPackagePrefixes());
	}

	private static TrustedAssertionImports buildTrustedAssertionImports(CompilationUnit cu) {
		boolean wildcardTrusted = false;
		Set<String> importedAssertionMethods = new HashSet<>();
		for (ImportDeclaration imp : cu.getImports()) {
			if (!imp.isStatic()) {
				continue;
			}
			String name = imp.getNameAsString();
			if (imp.isAsterisk()) {
				if (TRUSTED_ASSERTION_RECEIVERS.contains(name)) {
					wildcardTrusted = true;
				}
			} else {
				for (String prefix : TRUSTED_STATIC_ASSERTION_PREFIXES) {
					if (name.startsWith(prefix)) {
						importedAssertionMethods.add(extractSimpleName(name));
						break;
					}
				}
			}
		}
		return new TrustedAssertionImports(wildcardTrusted, importedAssertionMethods);
	}

	/**
	 * 拦截测试源码内声明与可信断言/验收工具同名的嵌套/局部类型，或声明同名豁免/双轨执行方法以伪造门禁通过。
	 */
	private static void checkShadowingDeclarations(
			CompilationUnit cu,
			String sourceName,
			List<CleanRoomViolation> violations) {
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
			if (imp.isAsterisk() && !imp.isStatic() && isInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						"<imports>",
						line,
						impName + ".*",
						"严禁对被隔离业务实现包使用通配导入"));
				continue;
			}
			if (imp.isStatic()) {
				// 静态导入可能是 ClassName.* 或 ClassName.memberName，需同时检查完整名与剥离末段成员名后的宿主类 FQCN
				String ownerCandidate = imp.isAsterisk() ? impName : stripLastSegment(impName);
				if (index.forbiddenFqcn.contains(impName)
						|| index.forbiddenFqcn.contains(ownerCandidate)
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
					&& (index.forbiddenFqcn.contains(impName)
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
						"严禁在测试中引入 Unsafe、反射或外部内存访问工具类绕过业务封装"));
			}
		}

		// 全 AST 扫描全限定 sun.misc.Unsafe / jdk.internal.misc.Unsafe 与反射/FFM 工具类型引用
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String typeText = cit.getNameWithScope();
			if (isUnsafeOrReflectionUtilityType(typeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(cit),
						lineOf(cit),
						typeText,
						"严禁引用 Unsafe、反射或 FFM 后门工具类型"));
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

		// 封堵方法引用绕过（如 Class::forName、Field::setAccessible、MethodHandles::privateLookupIn、ReflectionTestUtils::getField）
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String id = mre.getIdentifier();
			String scopeText = mre.getScope().toString();
			if (FORBIDDEN_REFLECTION_METHODS.contains(id)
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
			if (FORBIDDEN_REFLECTION_METHODS.contains(methodName)
					|| zeroArgClassGetModule
					|| isUnsafeOrReflectionUtilityType(scopeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止通过反射/MethodHandles/Unsafe API (" + methodName + ") 窥探或篡改私有实现，请改用正式协议与 InProcessAcceptanceKit.inspectModuleField"));
			}
		}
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
		// 1. 类/接口/记录/枚举继承、实现与记录组件（封堵 extends/implements 被隔离类型后无 scope 直调内部方法）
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

		// 2. 字段声明（封堵类成员变量持有 ShopModule 等内部引用）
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
				}
			}
		}

		// 3. 方法、构造器与初始化块的参数、返回值及局部变量（含 var 容器逃逸推导）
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
			collectForbiddenLocalVars(callable, sourceName, callable.getNameAsString(), index, vars, violations);
			forbiddenVarsByOwner.put(callable, vars);
		}
		for (InitializerDeclaration init : cu.findAll(InitializerDeclaration.class)) {
			Set<String> vars = new HashSet<>(forbiddenFieldNames);
			collectForbiddenLocalVars(init, sourceName, "<init>", index, vars, violations);
			forbiddenVarsByOwner.put(init, vars);
		}

		// 4. 全 AST 扫描任意类型出现点（强转、instanceof、泛型实参、通配符上下界、数组创建与类型、交并类型）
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

		// 5. 检查 new XxxModule() / new XxxHandler() 直接实例化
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

		// 7. 检查方法引用（仅豁免真实 InProcessAcceptanceKit.ensureHandlerRegistered(moduleId, XxxHandler::new)）
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String scopeText = mre.getScope().toString();
			if (index.isForbiddenTypeName(scopeText)) {
				if (!isExemptHandlerConstructorRef(mre, index)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(mre),
							lineOf(mre),
							mre.toString(),
							"除 InProcessAcceptanceKit.ensureHandlerRegistered(moduleId, XxxHandler::new) 外，禁止引用被隔离业务实现类方法或构造器"));
				}
			}
		}

		// 8. 检查静态调用、经禁用变量/字段直调、getModules()/动态 getModule(var) 逃逸及常量字符串拼接/文本块 FQCN 传入
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String methodName = call.getNameAsString();
			if ("getModules".equals(methodName) && call.getArguments().isEmpty()) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMemberName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止调用 getModules() 获取原始玩家模块表绕过协议黑盒，状态观测请走 InProcessAcceptanceKit.inspectModuleField"));
				continue;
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
				String lit = extractConstantString(arg, 0);
				if (lit != null && (index.forbiddenFqcn.contains(lit)
						|| isClassInForbiddenPackage(lit, index.forbiddenPackagePrefixes))) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMemberName(call),
							lineOf(call),
							call.toString(),
							"双盲净室测试禁止以字符串类名/拼接/文本块引用被隔离业务实现类 (" + lit + ")"));
				}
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

	private static void collectForbiddenLocalVars(
			Node container,
			String sourceName,
			String ownerName,
			ForbiddenSymbolIndex index,
			Set<String> forbiddenVars,
			List<CleanRoomViolation> violations) {
		for (VariableDeclarator vd : container.findAll(VariableDeclarator.class)) {
			if (index.isForbiddenTypeName(vd.getType().asString())) {
				forbiddenVars.add(vd.getNameAsString());
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						ownerName,
						lineOf(vd),
						vd.toString(),
						"测试局部变量禁止直接持有被隔离业务实现类型引用"));
			} else if (vd.getInitializer().isPresent() && isForbiddenInitializerExpr(vd.getInitializer().get(), index)) {
				// 针对 var 推导场景，若初始化表达式直接指向被禁类型或 getModules()/动态 getModule() 逃逸，纳入禁用追踪集
				forbiddenVars.add(vd.getNameAsString());
			}
		}
	}

	private static boolean isForbiddenInitializerExpr(Expression init, ForbiddenSymbolIndex index) {
		Expression unwrapped = unwrapEnclosed(init);
		if (unwrapped instanceof ObjectCreationExpr oce) {
			return index.isForbiddenTypeName(oce.getType().asString());
		}
		if (unwrapped instanceof CastExpr cast) {
			return index.isForbiddenTypeName(cast.getType().asString());
		}
		for (MethodCallExpr mc : unwrapped.findAll(MethodCallExpr.class)) {
			String name = mc.getNameAsString();
			if ("getModules".equals(name)) {
				return true;
			}
			if ("getModule".equals(name) && mc.getArguments().size() == 1
					&& !(unwrapEnclosed(mc.getArgument(0)) instanceof ClassExpr)) {
				return true;
			}
			for (Expression arg : mc.getArguments()) {
				String lit = extractConstantString(arg, 0);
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
		while (cursor.isPresent()) {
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
		while (cur instanceof EnclosedExpr ee) {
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
	 * 递归折叠字符串字面量、Java 文本块与 {@code +} 常量拼接表达式，封堵字符串拼接拆分 FQCN 绕过。
	 */
	private static String extractConstantString(Expression expr, int depth) {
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
		if (unwrapped instanceof BinaryExpr be && be.getOperator() == BinaryExpr.Operator.PLUS) {
			String left = extractConstantString(be.getLeft(), depth + 1);
			String right = extractConstantString(be.getRight(), depth + 1);
			if (left != null && right != null) {
				return left + right;
			}
		}
		return null;
	}

	private static void checkSwallowedAssertionErrors(
			CompilationUnit cu,
			String sourceName,
			TrustedAssertionImports assertionImports,
			List<CleanRoomViolation> violations) {
		for (CatchClause cc : cu.findAll(CatchClause.class)) {
			Type caughtType = cc.getParameter().getType();
			if (!catchesAssertionOrError(caughtType)) {
				continue;
			}
			if (!blockUnconditionallyRethrowsOrFails(cc.getBody(), assertionImports)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR,
						sourceName,
						enclosingMemberName(cc),
						lineOf(cc),
						"catch (" + cc.getParameter().toString() + ")",
						"禁止捕获 AssertionError/Error/Throwable 后静默吞没（不得早退 return 或在 finally 中 return，必须在所有控制流路径无条件重抛或调用 Assertions.fail）"));
			}
		}
	}

	/**
	 * 检查语句块是否在所有控制流路径上无条件抛出异常或调用可信 {@code Assertions.fail}，
	 * 封堵 {@code if (false) throw e}、早退 {@code if (...) return; throw e;} 与 {@code finally { return; }} 等吞断言伪造写法。
	 */
	private static boolean blockUnconditionallyRethrowsOrFails(
			BlockStmt block,
			TrustedAssertionImports assertionImports) {
		for (Statement stmt : block.getStatements()) {
			if (statementUnconditionallyRethrowsOrFails(stmt, assertionImports)) {
				return true;
			}
			// 在无条件重抛之前若任意语句可能经 return/break/continue 提前离开当前 catch 块，立即按 Fail-Closed 判定吞断言
			if (containsDirectAbruptExit(stmt, false)) {
				return false;
			}
		}
		return false;
	}

	private static boolean statementUnconditionallyRethrowsOrFails(
			Statement stmt,
			TrustedAssertionImports assertionImports) {
		if (stmt instanceof ThrowStmt) {
			return true;
		}
		if (stmt instanceof BlockStmt nested) {
			return blockUnconditionallyRethrowsOrFails(nested, assertionImports);
		}
		if (stmt instanceof IfStmt ifStmt) {
			return ifStmt.getElseStmt().isPresent()
					&& statementUnconditionallyRethrowsOrFails(ifStmt.getThenStmt(), assertionImports)
					&& statementUnconditionallyRethrowsOrFails(ifStmt.getElseStmt().get(), assertionImports);
		}
		if (stmt instanceof TryStmt tryStmt) {
			if (tryStmt.getFinallyBlock().isPresent()) {
				BlockStmt finallyBlock = tryStmt.getFinallyBlock().get();
				if (blockUnconditionallyRethrowsOrFails(finallyBlock, assertionImports)) {
					return true;
				}
				// finally 中包含 return/break/continue 会直接吞掉 try/catch 中抛出的异常
				if (containsDirectAbruptExit(finallyBlock, false)) {
					return false;
				}
			}
			if (!blockUnconditionallyRethrowsOrFails(tryStmt.getTryBlock(), assertionImports)) {
				return false;
			}
			for (CatchClause innerCatch : tryStmt.getCatchClauses()) {
				if (!blockUnconditionallyRethrowsOrFails(innerCatch.getBody(), assertionImports)) {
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
	 * 检查节点内（跳过嵌套 Lambda、匿名类与局部类型定义）是否存在可提前逃逸外层 catch 块的 return/break/continue 语句。
	 */
	private static boolean containsDirectAbruptExit(Node node, boolean insideLoopOrSwitch) {
		if (node instanceof LambdaExpr || node instanceof TypeDeclaration<?>) {
			return false;
		}
		if (node instanceof ObjectCreationExpr oce && oce.getAnonymousClassBody().isPresent()) {
			return false;
		}
		if (node instanceof ReturnStmt) {
			return true;
		}
		if ((node instanceof BreakStmt || node instanceof ContinueStmt) && !insideLoopOrSwitch) {
			return true;
		}
		boolean childLoopOrSwitch = insideLoopOrSwitch
				|| node instanceof ForStmt
				|| node instanceof ForEachStmt
				|| node instanceof WhileStmt
				|| node instanceof DoStmt
				|| node instanceof SwitchStmt;
		for (Node child : node.getChildNodes()) {
			if (containsDirectAbruptExit(child, childLoopOrSwitch)) {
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
			return TRUSTED_ASSERTION_RECEIVERS.contains(call.getScope().get().toString());
		}
		return assertionImports.wildcardTrusted || assertionImports.importedMethods.contains("fail");
	}

	private static void checkNonEmptyAssertions(
			CompilationUnit cu,
			String sourceName,
			TrustedAssertionImports assertionImports,
			List<CleanRoomViolation> violations) {
		// 按 (所属类型, 方法名, 参数个数) 列表建索引，防止方法重载互相覆盖
		Map<String, List<MethodDeclaration>> localMethodsByKey = new HashMap<>();
		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			String key = localMethodKey(enclosingTypeKey(md), md.getNameAsString(), md.getParameters().size());
			localMethodsByKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(md);
			// 同时登记无参数个数通配键供方法引用（this::verifyCase）匹配
			String refKey = localMethodRefKey(enclosingTypeKey(md), md.getNameAsString());
			localMethodsByKey.computeIfAbsent(refKey, ignored -> new ArrayList<>()).add(md);
		}

		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			boolean isJUnitTest = md.getAnnotations().stream().anyMatch(a -> {
				String n = extractSimpleName(a.getNameAsString());
				return "Test".equals(n) || "ParameterizedTest".equals(n) || "RepeatedTest".equals(n);
			});
			if (isJUnitTest && !containsEffectiveAssertion(md, localMethodsByKey, assertionImports, new HashSet<>())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						md.getNameAsString(),
						lineOf(md),
						"@Test " + md.getNameAsString(),
						"禁止编写不含任何有效断言的空壳冒烟 @Test 方法（须调用 JUnit Assertions / InProcessAcceptanceKit.assert*）"));
			}
		}

		// 同时检查双轨验收套件中的 executeContractCase 与 executeMatrixRow(sutVerify 第7参)，兼容 Lambda、方法引用与变量句柄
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
			return containsEffectiveAssertion(lambda, localMethodsByKey, assertionImports, new HashSet<>());
		}
		if (unwrapped instanceof MethodReferenceExpr mre) {
			String refKey = localMethodRefKey(enclosingTypeKey(hostCall), mre.getIdentifier());
			List<MethodDeclaration> targets = localMethodsByKey.get(refKey);
			if (targets == null || targets.isEmpty()) {
				return false;
			}
			// 保守 Fail-Closed：方法引用对应名称的全部重载方法均必须包含有效断言，防止空壳重载混入放行
			for (MethodDeclaration target : targets) {
				if (!containsEffectiveAssertion(target, localMethodsByKey, assertionImports, new HashSet<>())) {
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
			Optional<CallableDeclaration> enclosing = hostCall.findAncestor(CallableDeclaration.class);
			if (enclosing.isEmpty()) {
				return false;
			}
			List<Expression> assignedValues = new ArrayList<>();
			for (VariableDeclarator vd : enclosing.get().findAll(VariableDeclarator.class)) {
				if (varName.equals(vd.getNameAsString()) && vd.getInitializer().isPresent()) {
					assignedValues.add(vd.getInitializer().get());
				}
			}
			for (AssignExpr assign : enclosing.get().findAll(AssignExpr.class)) {
				if (unwrapEnclosed(assign.getTarget()) instanceof NameExpr targetName
						&& varName.equals(targetName.getNameAsString())) {
					assignedValues.add(assign.getValue());
				}
			}
			if (assignedValues.isEmpty()) {
				return false;
			}
			// 若回调变量存在重赋值（如 r = valid; r = empty;），要求全部赋值表达式均包含有效断言
			for (Expression expr : assignedValues) {
				if (!callbackContainsEffectiveAssertion(
						expr, hostCall, localMethodsByKey, assertionImports, new HashSet<>(visitedVars))) {
					return false;
				}
			}
			return true;
		}
		return containsEffectiveAssertion(unwrapped, localMethodsByKey, assertionImports, new HashSet<>());
	}

	/**
	 * 递归遍历语法树查找可达的有效断言，自动忽略 {@code if (false) { ... }} 等常量不可达死代码分支。
	 */
	private static boolean containsEffectiveAssertion(
			Node node,
			Map<String, List<MethodDeclaration>> localMethodsByKey,
			TrustedAssertionImports assertionImports,
			Set<MethodDeclaration> visitedHelpers) {
		if (node instanceof IfStmt ifStmt) {
			Expression cond = unwrapEnclosed(ifStmt.getCondition());
			if (cond instanceof BooleanLiteralExpr ble) {
				if (!ble.getValue()) {
					return ifStmt.getElseStmt().isPresent()
							&& containsEffectiveAssertion(ifStmt.getElseStmt().get(), localMethodsByKey, assertionImports, visitedHelpers);
				}
				return containsEffectiveAssertion(ifStmt.getThenStmt(), localMethodsByKey, assertionImports, visitedHelpers);
			}
		}
		if (node instanceof MethodCallExpr call) {
			if (isTrustedAssertionCall(call, assertionImports)) {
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
			// 本地辅助方法（即使方法名以 assert 开头）必须递归展开验证内部真实存在可信断言调用
			boolean isLocalCall = call.getScope().isEmpty()
					|| "this".equals(call.getScope().get().toString())
					|| enclosingTypeKey(call).equals(call.getScope().get().toString());
			if (isLocalCall) {
				String key = localMethodKey(enclosingTypeKey(call), name, call.getArguments().size());
				List<MethodDeclaration> candidates = localMethodsByKey.get(key);
				if (candidates != null) {
					for (MethodDeclaration helper : candidates) {
						if (visitedHelpers.add(helper)
								&& containsEffectiveAssertion(helper, localMethodsByKey, assertionImports, visitedHelpers)) {
							return true;
						}
					}
				}
			}
		}
		for (Node child : node.getChildNodes()) {
			if (containsEffectiveAssertion(child, localMethodsByKey, assertionImports, visitedHelpers)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isTrustedAssertionCall(
			MethodCallExpr call,
			TrustedAssertionImports assertionImports) {
		String name = call.getNameAsString();
		boolean assertionNamed = name.startsWith("assert") || "fail".equals(name);
		if (!assertionNamed) {
			return false;
		}
		if (call.getScope().isPresent()) {
			String scope = call.getScope().get().toString();
			return TRUSTED_ASSERTION_RECEIVERS.contains(scope);
		}
		return assertionImports.wildcardTrusted || assertionImports.importedMethods.contains(name);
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
				return ACCEPTANCE_KIT_SIMPLE.equals(receiver) || ACCEPTANCE_KIT_FQCN.equals(receiver);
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

	private static String stripGenerics(String typeText) {
		int lt = typeText.indexOf('<');
		String base = lt >= 0 ? typeText.substring(0, lt) : typeText;
		int bracket = base.indexOf('[');
		return (bracket >= 0 ? base.substring(0, bracket) : base).trim();
	}

	private static String extractSimpleName(String name) {
		int dot = name.lastIndexOf('.');
		return dot >= 0 ? name.substring(dot + 1) : name;
	}

	private static String enclosingTypeKey(Node node) {
		return node.findAncestor(TypeDeclaration.class)
				.map(td -> td.getNameAsString())
				.orElse("<top>");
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

	private record TrustedAssertionImports(boolean wildcardTrusted, Set<String> importedMethods) {
	}

	private record ForbiddenSymbolIndex(
			String currentPackage,
			boolean implicitForbiddenPackageVisibility,
			boolean hasStaticImportEnsureHandlerRegistered,
			boolean hasLocalEnsureHandlerRegisteredMethod,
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
			if (forbiddenFqcn.contains(clean) || isClassInForbiddenPackage(clean, forbiddenPackagePrefixes)) {
				return true;
			}
			if (!clean.contains(".")
					&& !explicitlyImportedSafeSimpleNames.contains(clean)
					&& forbiddenSimpleNames.contains(clean)) {
				return true;
			}
			// 同包隐式可见或通配导入禁包时，排除已从安全包显式导入及本测试文件自声明的类型后，拦截业务实现类后缀符号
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
	}
}
