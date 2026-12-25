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
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnionType;

/**
 * 基于 JavaParser AST 的双盲净室测试源码白盒越界引用与假绿空壳断言静态门禁。
 * <p>
 * 核心拦截能力：
 * <ul>
 *   <li>反射后门穿透拦截（{@code getDeclaredField}/{@code getDeclaredMethod}/{@code setAccessible}/{@code privateLookupIn}/{@code Unsafe}）；</li>
 *   <li>同包隐式可见与显式导入下的业务实现直调拦截（仅豁免 {@code ensureHandlerRegistered(..., XxxHandler::new)} 处理器挂载引用）；</li>
 *   <li>无任何有效断言的空壳 {@code @Test} 方法与双轨契约验证块拦截；</li>
 *   <li>捕获 {@code AssertionError}/{@code Error}/{@code Throwable} 后静默吞没不重抛的违规 {@code catch} 块拦截。</li>
 * </ul>
 * </p>
 */
public final class CleanRoomIsolationVerifier {

	/** 严禁在净室契约测试中出现的反射与底层内存后门方法名 */
	private static final Set<String> FORBIDDEN_REFLECTION_METHODS = Set.of(
			"getDeclaredField",
			"getDeclaredFields",
			"getDeclaredMethod",
			"getDeclaredMethods",
			"getDeclaredConstructor",
			"getDeclaredConstructors",
			"setAccessible",
			"trySetAccessible",
			"privateLookupIn");

	/** 视为能够吞没 JUnit 断言或第一阶段架构不变量错误的异常类型简单名 */
	private static final Set<String> ASSERTION_SWALLOWING_TYPES = Set.of(
			"Throwable",
			"Error",
			"AssertionError",
			"ArchitectureInvariantError",
			"java.lang.Throwable",
			"java.lang.Error",
			"java.lang.AssertionError",
			"cn.game.core.guard.ArchitectureInvariantError");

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
		return verifySource(javaFile.getFileName().toString(), code, policy);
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
		ParserConfiguration cfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);
		JavaParser parser = new JavaParser(cfg);
		ParseResult<CompilationUnit> parseResult = parser.parse(sourceCode);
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

		ForbiddenSymbolIndex symbolIndex = buildForbiddenSymbolIndex(cu, policy);
		checkImports(cu, sourceName, policy, symbolIndex, violations);
		checkReflectionBackdoors(cu, sourceName, violations);
		if (policy.enforceProtocolBlackbox()) {
			checkForbiddenImplementationCoupling(cu, sourceName, symbolIndex, violations);
		}
		checkSwallowedAssertionErrors(cu, sourceName, violations);
		if (policy.enforceNonEmptyAssertions()) {
			checkNonEmptyAssertions(cu, sourceName, violations);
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
			throw new AssertionError(sb.toString());
		}
	}

	private static ForbiddenSymbolIndex buildForbiddenSymbolIndex(
			CompilationUnit cu,
			CleanRoomIsolationPolicy policy) {
		String currentPkg = cu.getPackageDeclaration()
				.map(pd -> pd.getNameAsString())
				.orElse("");
		boolean sameAsForbiddenPkg = isInForbiddenPackage(currentPkg, policy.forbiddenPackagePrefixes());
		boolean wildcardForbiddenImport = false;

		Set<String> forbiddenFqcn = new HashSet<>(policy.forbiddenClasses());
		Set<String> forbiddenSimpleNames = new HashSet<>();
		Set<String> allowedHandlerSimpleNamesForRegistration = new HashSet<>();

		for (String fqcn : policy.forbiddenClasses()) {
			String simple = extractSimpleName(fqcn);
			forbiddenSimpleNames.add(simple);
			if (simple.endsWith("Handler")) {
				allowedHandlerSimpleNamesForRegistration.add(simple);
			}
		}

		for (ImportDeclaration imp : cu.getImports()) {
			if (imp.isStatic()) {
				continue;
			}
			String impName = imp.getNameAsString();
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
			}
		}

		return new ForbiddenSymbolIndex(
				currentPkg,
				sameAsForbiddenPkg || wildcardForbiddenImport,
				forbiddenFqcn,
				forbiddenSimpleNames,
				allowedHandlerSimpleNamesForRegistration,
				policy.forbiddenPackagePrefixes());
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
			if (imp.isAsterisk() && isInForbiddenPackage(impName, policy.forbiddenPackagePrefixes())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						"<imports>",
						line,
						impName + ".*",
						"严禁对被隔离业务实现包使用通配导入"));
				continue;
			}
			if (imp.isStatic() && (index.forbiddenFqcn.contains(impName)
					|| isClassInForbiddenPackage(impName, policy.forbiddenPackagePrefixes()))) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						"<imports>",
						line,
						"import static " + impName,
						"严禁静态导入被隔离业务实现类成员"));
				continue;
			}
			if (!imp.isAsterisk()
					&& (index.forbiddenFqcn.contains(impName)
							|| isClassInForbiddenPackage(impName, policy.forbiddenPackagePrefixes()))) {
				String simple = extractSimpleName(impName);
				// 仅允许为了 ensureHandlerRegistered(..., XxxHandler::new) 导入 XxxHandler
				if (!simple.endsWith("Handler") || !isOnlyUsedInEnsureHandlerRegistered(cu, simple, impName)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							"<imports>",
							line,
							impName,
							"双盲净室测试禁止直接导入被测业务内部实现类（仅豁免 ensureHandlerRegistered 所需的 Handler 构造器引用）"));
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
			if ("sun.misc.Unsafe".equals(name) || "jdk.internal.misc.Unsafe".equals(name)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						"<imports>",
						lineOf(imp),
						name,
						"严禁在测试中引入 Unsafe 内存后门绕过业务封装"));
			}
		}
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String methodName = call.getNameAsString();
			if (FORBIDDEN_REFLECTION_METHODS.contains(methodName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.REFLECTION_BACKDOOR,
						sourceName,
						enclosingMethodName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止通过反射 API (" + methodName + ") 窥探或篡改私有实现，请改用正式协议与 InProcessAcceptanceKit.inspectModuleField"));
			}
		}
	}

	private static void checkForbiddenImplementationCoupling(
			CompilationUnit cu,
			String sourceName,
			ForbiddenSymbolIndex index,
			List<CleanRoomViolation> violations) {
		// 收集所有局部变量与参数的显式被禁类型绑定
		Map<MethodDeclaration, Set<String>> forbiddenVarsByMethod = new HashMap<>();
		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			Set<String> vars = new HashSet<>();
			for (Parameter p : md.getParameters()) {
				if (index.isForbiddenTypeName(p.getType().asString())) {
					vars.add(p.getNameAsString());
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							md.getNameAsString(),
							lineOf(p),
							p.toString(),
							"测试方法参数禁止直接声明被隔离业务实现类型"));
				}
			}
			for (VariableDeclarator vd : md.findAll(VariableDeclarator.class)) {
				if (index.isForbiddenTypeName(vd.getType().asString())) {
					vars.add(vd.getNameAsString());
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							md.getNameAsString(),
							lineOf(vd),
							vd.toString(),
							"测试局部变量禁止直接持有被隔离业务实现类型引用"));
				}
			}
			forbiddenVarsByMethod.put(md, vars);
		}

		// 检查 new XxxModule() / new XxxHandler() 直接实例化
		for (ObjectCreationExpr oce : cu.findAll(ObjectCreationExpr.class)) {
			String typeName = oce.getType().asString();
			if (index.isForbiddenTypeName(typeName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMethodName(oce),
						lineOf(oce),
						"new " + typeName + "(...)",
						"双盲净室测试禁止直接 new 业务实现类，必须经正式协议入口驱动"));
			}
		}

		// 检查 XxxModule.class 字面量（例如 player.getModule(ShopModule.class) 白盒强取）
		for (ClassExpr ce : cu.findAll(ClassExpr.class)) {
			String typeName = ce.getType().asString();
			if (index.isForbiddenTypeName(typeName)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMethodName(ce),
						lineOf(ce),
						ce.toString(),
						"双盲净室测试禁止使用业务实现类字面量（如 getModule(XxxModule.class)），状态观测请走 InProcessAcceptanceKit.inspectModuleField"));
			}
		}

		// 检查方法引用（仅豁免 ensureHandlerRegistered(..., XxxHandler::new)）
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String scopeText = mre.getScope().toString();
			if (index.isForbiddenTypeName(scopeText)) {
				if (!isExemptHandlerConstructorRef(mre)) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
							sourceName,
							enclosingMethodName(mre),
							lineOf(mre),
							mre.toString(),
							"除 ensureHandlerRegistered(..., XxxHandler::new) 外，禁止引用被隔离业务实现类方法或构造器"));
				}
			}
		}

		// 检查静态调用或经禁用局部变量发起的业务内部方法直调
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			if (call.getScope().isEmpty()) {
				continue;
			}
			Expression scope = call.getScope().get();
			String scopeText = scope.toString();
			Optional<MethodDeclaration> enclosingMd = call.findAncestor(MethodDeclaration.class);
			Set<String> forbiddenVars = enclosingMd.map(forbiddenVarsByMethod::get).orElse(Set.of());
			if (index.isForbiddenTypeName(scopeText) || (forbiddenVars != null && forbiddenVars.contains(scopeText))) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMethodName(call),
						lineOf(call),
						call.toString(),
						"双盲净室测试禁止绕过协议分发直接调用业务实现方法"));
			}
		}

		// 检查直接字段访问（排除包名限定的长类型前缀自身）
		for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
			String scopeText = fae.getScope().toString();
			if (index.isForbiddenTypeName(scopeText)) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.FORBIDDEN_IMPL_COUPLING,
						sourceName,
						enclosingMethodName(fae),
						lineOf(fae),
						fae.toString(),
						"双盲净室测试禁止直接读取或修改被隔离业务实现类的静态/实例字段"));
			}
		}
	}

	private static void checkSwallowedAssertionErrors(
			CompilationUnit cu,
			String sourceName,
			List<CleanRoomViolation> violations) {
		for (CatchClause cc : cu.findAll(CatchClause.class)) {
			Type caughtType = cc.getParameter().getType();
			if (!catchesAssertionOrError(caughtType)) {
				continue;
			}
			boolean hasThrow = !cc.getBody().findAll(ThrowStmt.class).isEmpty();
			boolean hasFailOrAssert = cc.getBody().findAll(MethodCallExpr.class).stream()
					.anyMatch(CleanRoomIsolationVerifier::isAssertionMethodCall);
			if (!hasThrow && !hasFailOrAssert) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.SWALLOWED_ASSERTION_ERROR,
						sourceName,
						enclosingMethodName(cc),
						lineOf(cc),
						"catch (" + cc.getParameter().toString() + ")",
						"禁止捕获 AssertionError/Error/Throwable 后静默吞没而不重抛或调用 Assertions.fail"));
			}
		}
	}

	private static void checkNonEmptyAssertions(
			CompilationUnit cu,
			String sourceName,
			List<CleanRoomViolation> violations) {
		// 建立同文件辅助断言方法索引（支持 1~2 跳提取出的私有 assert*/verify* 辅助方法识别）
		Map<String, MethodDeclaration> localMethodsByName = new HashMap<>();
		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			localMethodsByName.put(md.getNameAsString(), md);
		}

		for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
			boolean isJUnitTest = md.getAnnotations().stream().anyMatch(a -> {
				String n = extractSimpleName(a.getNameAsString());
				return "Test".equals(n) || "ParameterizedTest".equals(n) || "RepeatedTest".equals(n);
			});
			if (isJUnitTest && !containsEffectiveAssertion(md, localMethodsByName, new HashSet<>())) {
				violations.add(new CleanRoomViolation(
						CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
						sourceName,
						md.getNameAsString(),
						lineOf(md),
						"@Test " + md.getNameAsString(),
						"禁止编写不含任何有效断言的空壳冒烟 @Test 方法"));
			}
		}

		// 同时检查双轨验收套件中的 executeContractCase 与 executeMatrixRow(sutVerify 第7参)
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			String name = call.getNameAsString();
			if ("executeContractCase".equals(name) && call.getArguments().size() >= 3) {
				Expression bodyArg = call.getArgument(2);
				if (bodyArg instanceof LambdaExpr lambda
						&& !containsEffectiveAssertion(lambda, localMethodsByName, new HashSet<>())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
							sourceName,
							enclosingMethodName(call),
							lineOf(call),
							"executeContractCase(" + call.getArgument(0) + ")",
							"双轨契约用例 executeContractCase 内部必须包含有效断言"));
				}
			} else if ("executeMatrixRow".equals(name) && call.getArguments().size() >= 7) {
				Expression verifyArg = call.getArgument(6);
				if (verifyArg instanceof LambdaExpr lambda
						&& !containsEffectiveAssertion(lambda, localMethodsByName, new HashSet<>())) {
					violations.add(new CleanRoomViolation(
							CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION,
							sourceName,
							enclosingMethodName(call),
							lineOf(call),
							"executeMatrixRow(" + call.getArgument(0) + ")",
							"配表矩阵扫描 executeMatrixRow 的 sutVerify 回调必须包含有效断言"));
				}
			}
		}
	}

	private static boolean containsEffectiveAssertion(
			Node root,
			Map<String, MethodDeclaration> localMethods,
			Set<String> visitedHelpers) {
		for (MethodCallExpr call : root.findAll(MethodCallExpr.class)) {
			if (isAssertionMethodCall(call)) {
				return true;
			}
			String callee = call.getNameAsString();
			if (localMethods.containsKey(callee) && visitedHelpers.add(callee)) {
				if (containsEffectiveAssertion(localMethods.get(callee), localMethods, visitedHelpers)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isAssertionMethodCall(MethodCallExpr call) {
		String name = call.getNameAsString();
		if (name.startsWith("assert") || "fail".equals(name)) {
			return true;
		}
		return "executeContractCase".equals(name) || "executeMatrixRow".equals(name);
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

	private static boolean isExemptHandlerConstructorRef(MethodReferenceExpr mre) {
		if (!"new".equals(mre.getIdentifier())) {
			return false;
		}
		String scopeSimple = extractSimpleName(mre.getScope().toString());
		if (!scopeSimple.endsWith("Handler")) {
			return false;
		}
		Optional<Node> parent = mre.getParentNode();
		if (parent.isPresent() && parent.get() instanceof MethodCallExpr mce) {
			return "ensureHandlerRegistered".equals(mce.getNameAsString());
		}
		return false;
	}

	private static boolean isOnlyUsedInEnsureHandlerRegistered(
			CompilationUnit cu,
			String handlerSimpleName,
			String handlerFqcn) {
		int exemptCount = 0;
		for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
			String scope = mre.getScope().toString();
			if (handlerSimpleName.equals(scope) || handlerFqcn.equals(scope)) {
				if (!isExemptHandlerConstructorRef(mre)) {
					return false;
				}
				exemptCount++;
			}
		}
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String n = cit.getNameWithScope();
			if (handlerSimpleName.equals(n) || handlerFqcn.equals(n)) {
				boolean insideMethodRef = cit.findAncestor(MethodReferenceExpr.class)
						.map(CleanRoomIsolationVerifier::isExemptHandlerConstructorRef)
						.orElse(false);
				if (!insideMethodRef) {
					return false;
				}
			}
		}
		for (NameExpr ne : cu.findAll(NameExpr.class)) {
			if (handlerSimpleName.equals(ne.getNameAsString())) {
				boolean insideMethodRef = ne.findAncestor(MethodReferenceExpr.class)
						.map(CleanRoomIsolationVerifier::isExemptHandlerConstructorRef)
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

	private static String enclosingMethodName(Node node) {
		return node.findAncestor(MethodDeclaration.class)
				.map(MethodDeclaration::getNameAsString)
				.orElse("<class>");
	}

	private static int lineOf(Node node) {
		return node.getBegin().map(pos -> pos.line).orElse(-1);
	}

	private record ForbiddenSymbolIndex(
			String currentPackage,
			boolean implicitForbiddenPackageVisibility,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenSimpleNames,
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
			if (!clean.contains(".") && forbiddenSimpleNames.contains(clean)) {
				return true;
			}
			// 同包隐式可见或通配导入禁包时，拦截未显式导入的 *Module / *Helper / *Handler / *Service / *Dao / *Manager 业务实现符号
			if (!clean.contains(".") && implicitForbiddenPackageVisibility) {
				if (clean.endsWith("Module")
						|| clean.endsWith("Helper")
						|| clean.endsWith("Handler")
						|| clean.endsWith("Service")
						|| clean.endsWith("Dao")
						|| clean.endsWith("DAO")) {
					return !"PlayerHelper".equals(clean)
							&& !"BasePlayerModule".equals(clean)
							&& !"GameBaseHandler".equals(clean)
							&& !"ProtocolSimulationService".equals(clean)
							&& !"PlayerInspectService".equals(clean);
				}
			}
			return false;
		}
	}
}
