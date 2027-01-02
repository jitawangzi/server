package cn.game.games.core.guard.mutation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomViolation;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.protocol.generated.helper.ManagerHelper;

/**
 * 动态参数驱动的靶向业务模块变异门禁与净室 AST 联合检验入口。
 * <p>
 * 刻意不以 {@code *Test} 结尾，避免常规 {@code mvn test -DskipTests=false} 无参全量扫描时因缺少目标参数而误报失败；
 * 由 {@code .ai-workspace/scripts/run-mutation-gate.ps1 -Feature <Feature>} 或 {@code -TargetClasses ...}
 * 显式以 {@code -Dtest=DynamicMutationTargetRunner#runConfiguredMutationGate} 精确拉起执行。
 * </p>
 * <p>
 * <strong>运行环境前提</strong>：{@link #initRuntimeEnvironment()} 仅引导轻量级静态运行环境（{@code RunMode.TEST}、
 * {@link ClassManager}、{@link ManagerHelper} 与 {@link ServerEventBus}），不启动完整 Spring、Vert.x 集群或远程数据库；
 * 若待测业务测试夹具依赖额外 Spring Bean、Vert.x EventLoop 或自定义替身，须由测试夹具自身在 {@code @BeforeAll}/{@code @BeforeEach} 中引导。
 * </p>
 */
@Isolated
public class DynamicMutationTargetRunner {

	private static final Logger log = LoggerFactory.getLogger(DynamicMutationTargetRunner.class);

	/** 多模块仓库内可能存放生产或测试源码的兄弟模块目录名（含 hotupdate-agent 与 protocol 子仓，P1-4） */
	private static final List<String> SIBLING_MODULES = List.of(
			"game", "core", "util", "protocol", "hotupdate-agent", "login", "simulationclient");

	/** 第二阶段门禁平台自身精确类白名单（不再按宽泛包前缀跳过，防止有人将白盒辅助类藏进 guard.mutation/cleanroom 包绕过） */
	private static final Set<String> PLATFORM_INFRA_FQCNS = Set.of(
			"cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy",
			"cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier",
			"cn.game.games.core.guard.cleanroom.CleanRoomViolation",
			"cn.game.games.core.guard.cleanroom.CleanRoomViolationKind",
			"cn.game.games.core.guard.mutation.DynamicMutationTargetRunner",
			"cn.game.games.core.guard.mutation.InJvmMutationEngine",
			"cn.game.games.core.guard.mutation.JUnit5ProbeRunner",
			"cn.game.games.core.guard.mutation.MutantOutcome",
			"cn.game.games.core.guard.mutation.MutationClassFileTransformer",
			"cn.game.games.core.guard.mutation.MutationExecutionWatchdog",
			"cn.game.games.core.guard.mutation.MutationGateConfig",
			"cn.game.games.core.guard.mutation.MutationGateReport",
			"cn.game.games.core.guard.mutation.MutationOperator",
			"cn.game.games.core.guard.mutation.MutationPoint",
			"cn.game.games.core.guard.mutation.MutationSeverity",
			"cn.game.games.core.guard.mutation.MutationStatus",
			"cn.game.games.core.guard.mutation.MutationTimeoutError",
			"cn.game.games.core.guard.mutation.VerificationProbe");

	/**
	 * 独立 Surefire JVM 启动时初始化轻量级测试运行模式、类扫描注册表、正式配表与事件总线；
	 * 初始化失败时立即 Fail-Fast 抛错，杜绝半残环境继续执行产生假结论。
	 *
	 * @throws Exception 初始化类扫描或配置表失败时抛出
	 */
	@BeforeAll
	public static void initRuntimeEnvironment() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		ManagerHelper.init();
		if (ServerContext.getInstance().getEventBus() == null) {
			ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		}
	}

	@AfterEach
	public void cleanUpThreadState() {
		SandboxExecutionGuard.setSandboxThreadMuted(false);
	}

	/**
	 * 按系统属性或环境变量配置对目标业务模块执行净室 AST 核验与内存字节码热变异门禁。
	 * 同时兼容 IDE 直接传 {@code -Dmutation.gate.*} 与 Maven Surefire 子进程继承 {@code AI_MUTATION_GATE_*} 环境变量。
	 *
	 * @throws Exception 类加载或报告写入异常
	 */
	@Test
	public void runConfiguredMutationGate() throws Exception {
		String rawTargets = readConfig("mutation.gate.targetClasses", "AI_MUTATION_GATE_TARGET_CLASSES", "");
		if (rawTargets.isEmpty()) {
			Assertions.fail("MISSING_MUTATION_TARGETS: 调用 DynamicMutationTargetRunner 必须通过 -Dmutation.gate.targetClasses 或 AI_MUTATION_GATE_TARGET_CLASSES 指定至少一个被测业务类");
		}

		List<Class<?>> targetClasses = new ArrayList<>();
		Set<String> forbiddenFqcn = new LinkedHashSet<>();
		Set<String> forbiddenPackages = new LinkedHashSet<>();
		for (String token : rawTargets.split(",")) {
			String fqcn = token.trim();
			if (fqcn.isEmpty()) {
				continue;
			}
			Class<?> clazz = Class.forName(fqcn);
			targetClasses.add(clazz);
			forbiddenFqcn.add(fqcn);
			int dot = fqcn.lastIndexOf('.');
			if (dot > 0) {
				String pkg = fqcn.substring(0, dot);
				if (!pkg.endsWith(".gm.acceptance")) {
					forbiddenPackages.add(pkg);
				}
			}
		}
		Assertions.assertFalse(targetClasses.isEmpty(), "解析后的 targetClasses 不能为空");

		// 支持显式追加父模块/兄弟子包（如 .helper/.dao）至净室禁读包前缀集合
		String rawExtraForbiddenPkgs = readConfig(
				"mutation.gate.forbiddenPackages", "AI_MUTATION_GATE_FORBIDDEN_PACKAGES", "");
		if (!rawExtraForbiddenPkgs.isEmpty()) {
			for (String pkg : rawExtraForbiddenPkgs.split(",")) {
				String trimmed = pkg.trim();
				if (!trimmed.isEmpty()) {
					forbiddenPackages.add(trimmed);
				}
			}
		}

		boolean requireCleanRoom = parseStrictBoolean(
				"mutation.gate.requireCleanRoom / AI_MUTATION_GATE_REQUIRE_CLEAN_ROOM",
				readConfig("mutation.gate.requireCleanRoom", "AI_MUTATION_GATE_REQUIRE_CLEAN_ROOM", "false"));

		// P1-1 & P2-9 & T3-04: 扫描全仓多模块 src/main/java 中禁用包下的全部真实生产类注入 forbiddenFqcn（requireCleanRoom=true 且源根不可达时 Fail-Closed）
		collectProductionClassesInPackages(resolveMainSourceRoots(), forbiddenPackages, forbiddenFqcn, requireCleanRoom);

		List<Class<?>> testClasses = new ArrayList<>();
		String rawTestClasses = readConfig("mutation.gate.testClasses", "AI_MUTATION_GATE_TEST_CLASSES", "");
		if (!rawTestClasses.isEmpty()) {
			for (String token : rawTestClasses.split(",")) {
				String fqcn = token.trim();
				if (!fqcn.isEmpty()) {
					testClasses.add(Class.forName(fqcn));
				}
			}
		}

		// 净室 AST 协议黑盒与非空断言强校验（基于 AST 递归追踪跨文件、多级嵌套类与兄弟模块测试辅助类，并拒绝符号链接逃逸）
		String rawCleanRoomFiles = readConfig("mutation.gate.cleanRoomTestFiles", "AI_MUTATION_GATE_CLEAN_ROOM_FILES", "");
		verifyCleanRoomSources(rawCleanRoomFiles, requireCleanRoom, testClasses, forbiddenFqcn, forbiddenPackages);

		List<VerificationProbe> probes = new ArrayList<>();
		if (!testClasses.isEmpty()) {
			probes.add(JUnit5ProbeRunner.forTestClasses(testClasses));
		}

		String rawModuleIds = readConfig("mutation.gate.acceptanceModuleIds", "AI_MUTATION_GATE_ACCEPTANCE_MODULES", "");
		AcceptanceRunMode acceptanceMode = AcceptanceRunMode.valueOf(
				readConfig("mutation.gate.acceptanceMode", "AI_MUTATION_GATE_ACCEPTANCE_MODE", "CONTRACT"));
		int maxMatrixRows = Integer.parseInt(
				readConfig("mutation.gate.maxMatrixRows", "AI_MUTATION_GATE_MAX_MATRIX_ROWS", "200"));
		if (maxMatrixRows <= 0) {
			throw new IllegalArgumentException("maxMatrixRows 必须为正整数: " + maxMatrixRows);
		}
		if (!rawModuleIds.isEmpty()) {
			for (String token : rawModuleIds.split(",")) {
				String midStr = token.trim();
				if (midStr.isEmpty()) {
					continue;
				}
				int moduleId = midStr.startsWith("0x") || midStr.startsWith("0X")
						? Integer.parseInt(midStr.substring(2), 16)
						: Integer.parseInt(midStr);
				probes.add(JUnit5ProbeRunner.forModuleAcceptanceSuite(moduleId, acceptanceMode, maxMatrixRows));
			}
		}

		Assertions.assertFalse(probes.isEmpty(),
				"EMPTY_MUTATION_PROBES: 必须至少配置 testClasses 或 acceptanceModuleIds");

		VerificationProbe combinedProbe = probes.size() == 1 ? probes.get(0) : JUnit5ProbeRunner.composite(probes);
		double minScore = Double.parseDouble(
				readConfig("mutation.gate.minScore", "AI_MUTATION_GATE_MIN_SCORE", "0.80"));
		boolean enforceZeroCritical = parseStrictBoolean(
				"mutation.gate.enforceZeroCritical / AI_MUTATION_GATE_ENFORCE_ZERO_CRITICAL",
				readConfig("mutation.gate.enforceZeroCritical", "AI_MUTATION_GATE_ENFORCE_ZERO_CRITICAL", "true"));
		long timeoutMs = Long.parseLong(
				readConfig("mutation.gate.perMutantTimeoutMs", "AI_MUTATION_GATE_TIMEOUT_MS", "2500"));
		int maxMutantsPerClass = Integer.parseInt(
				readConfig("mutation.gate.maxMutantsPerClass", "AI_MUTATION_GATE_MAX_MUTANTS_PER_CLASS", "0"));
		double maxTimedOutRatio = Double.parseDouble(
				readConfig(
						"mutation.gate.maxTimedOutRatio",
						"AI_MUTATION_GATE_MAX_TIMED_OUT_RATIO",
						String.valueOf(MutationGateConfig.DEFAULT_MAX_TIMED_OUT_RATIO)));

		Set<String> methodFilter = new LinkedHashSet<>();
		String rawMethods = readConfig("mutation.gate.targetMethods", "AI_MUTATION_GATE_TARGET_METHODS", "");
		if (!rawMethods.isEmpty()) {
			for (String m : rawMethods.split(",")) {
				if (!m.trim().isEmpty()) {
					methodFilter.add(m.trim());
				}
			}
		}

		String rawMinMutants = readConfig(
				"mutation.gate.minMutantsForTimedOutRatioGuard",
				"AI_MUTATION_GATE_MIN_MUTANTS_FOR_TIMED_OUT_RATIO_GUARD",
				"");
		int minMutantsForTimedOutGuard = rawMinMutants.isEmpty()
				? MutationGateConfig.STRICT_MIN_MUTANTS_FOR_TIMED_OUT_RATIO_GUARD
				: Integer.parseInt(rawMinMutants);
		MutationGateConfig cfg = new MutationGateConfig(
				targetClasses,
				combinedProbe,
				methodFilter,
				Set.of(MutationOperator.values()),
				minScore,
				enforceZeroCritical,
				timeoutMs,
				maxMutantsPerClass,
				true,
				maxTimedOutRatio,
				minMutantsForTimedOutGuard);

		MutationGateReport report = InJvmMutationEngine.execute(cfg);

		String reportPathProp = readConfig("mutation.gate.reportPath", "AI_MUTATION_GATE_REPORT_PATH", "");
		if (!reportPathProp.isEmpty()) {
			Path reportOut = Path.of(reportPathProp);
			if (reportOut.getParent() != null) {
				Files.createDirectories(reportOut.getParent());
			}
			ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
			mapper.writeValue(reportOut.toFile(), report.toCleanRoomSafeMap());
			log.info("已输出脱敏变异反证报告 path={}", reportOut.toAbsolutePath());
		}

		report.assertGatePassed();
	}

	/**
	 * 校验显式声明的净室测试文件、所有实际执行的 {@code testClasses} 对应源码（当 {@code requireCleanRoom=true} 时），
	 * 并通过 JavaParser AST（开启 Unicode 预解码）递归追踪同包兄弟类、通配导入、多级嵌套类与兄弟模块测试辅助类。
	 */
	static void verifyCleanRoomSources(
			String rawCleanRoomFiles,
			boolean requireCleanRoom,
			List<Class<?>> testClasses,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenPackages) throws IOException {
		verifyCleanRoomSourcesWithRoots(
				rawCleanRoomFiles,
				requireCleanRoom,
				testClasses,
				forbiddenFqcn,
				forbiddenPackages,
				resolveTestSourceRoots());
	}

	static void verifyCleanRoomSourcesWithRoot(
			String rawCleanRoomFiles,
			boolean requireCleanRoom,
			List<Class<?>> testClasses,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenPackages,
			Path testSourceRoot) throws IOException {
		verifyCleanRoomSourcesWithRoots(
				rawCleanRoomFiles,
				requireCleanRoom,
				testClasses,
				forbiddenFqcn,
				forbiddenPackages,
				testSourceRoot != null ? List.of(testSourceRoot) : List.of());
	}

	static void verifyCleanRoomSourcesWithRoots(
			String rawCleanRoomFiles,
			boolean requireCleanRoom,
			List<Class<?>> testClasses,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenPackages,
			List<Path> testSourceRoots) throws IOException {
		List<Path> normalizedRoots = normalizeExistingRoots(testSourceRoots);
		Set<Path> primaryFiles = new LinkedHashSet<>();

		if (rawCleanRoomFiles != null && !rawCleanRoomFiles.isEmpty()) {
			for (String fileToken : rawCleanRoomFiles.split(",")) {
				String trimmed = fileToken.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				Path testPath = Path.of(trimmed).toAbsolutePath().normalize();
				Path owningRoot = findOwningRoot(normalizedRoots, testPath);
				assertSafeNonSymlinkFile(testPath, owningRoot);
				primaryFiles.add(testPath);
			}
		}

		if (requireCleanRoom) {
			for (Class<?> testClass : testClasses) {
				Path resolved = resolveSourceFileAcrossRoots(normalizedRoots, testClass.getName());
				if (resolved == null || !Files.isRegularFile(resolved)) {
					Assertions.fail("MISSING_TEST_CLASS_SOURCE: requireCleanRoom=true 无法定位待执行测试类源码 "
							+ testClass.getName() + " (testSourceRoots=" + normalizedRoots + ")");
				}
				assertSafeNonSymlinkFile(resolved, findOwningRoot(normalizedRoots, resolved));
				primaryFiles.add(resolved.toAbsolutePath().normalize());
			}
			if (primaryFiles.isEmpty()) {
				Assertions.fail("MISSING_CLEAN_ROOM_TEST_FILES: 已开启 requireCleanRoom=true 但未传入任何可校验的净室测试源码文件或 testClasses");
			}
		} else if (primaryFiles.isEmpty()) {
			log.warn("[CLEAN_ROOM_CHECK_SKIPPED] 未提供 cleanRoomTestFiles，本次仅执行字节码热变异反证");
			return;
		}

		CleanRoomIsolationPolicy strictPolicy = CleanRoomIsolationPolicy.strictBlackbox(forbiddenFqcn, forbiddenPackages);
		CleanRoomIsolationPolicy helperPolicy = new CleanRoomIsolationPolicy(forbiddenFqcn, forbiddenPackages, true, false);

		Set<Path> audited = new LinkedHashSet<>();
		Queue<Path> helperQueue = new ArrayDeque<>();

		for (Path primary : primaryFiles) {
			if (audited.add(primary)) {
				List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifyFile(primary, strictPolicy);
				if (!violations.isEmpty()) {
					throw new AssertionError(CleanRoomIsolationVerifier.formatViolations(violations));
				}
				enqueueReferencedTestHelpers(primary, normalizedRoots, audited, helperQueue);
			}
		}

		while (!helperQueue.isEmpty()) {
			Path helperFile = helperQueue.poll();
			if (!audited.add(helperFile)) {
				continue;
			}
			CleanRoomIsolationPolicy effectivePolicy = declaresJUnitTestMethods(helperFile) ? strictPolicy : helperPolicy;
			List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifyFile(helperFile, effectivePolicy);
			if (!violations.isEmpty()) {
				throw new AssertionError(CleanRoomIsolationVerifier.formatViolations(violations));
			}
			enqueueReferencedTestHelpers(helperFile, normalizedRoots, audited, helperQueue);
		}
	}

	private static boolean declaresJUnitTestMethods(Path javaFile) throws IOException {
		String raw = Files.readString(javaFile, StandardCharsets.UTF_8);
		if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
			raw = raw.substring(1);
		}
		ParserConfiguration cfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)
				.setPreprocessUnicodeEscapes(true);
		ParseResult<CompilationUnit> parsed = new JavaParser(cfg).parse(raw);
		if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) {
			return true;
		}
		return parsed.getResult().get().findAll(com.github.javaparser.ast.body.MethodDeclaration.class).stream()
				.anyMatch(md -> md.getAnnotations().stream().anyMatch(a -> {
					String n = a.getNameAsString();
					int dot = n.lastIndexOf('.');
					String simple = dot >= 0 ? n.substring(dot + 1) : n;
					return "Test".equals(simple) || "ParameterizedTest".equals(simple) || "RepeatedTest".equals(simple);
				}));
	}

	/**
	 * 基于 JavaParser AST（开启 JLS §3.3 Unicode 预解码）发现全部跨文件测试辅助类（P0-2 / P1-3）：
	 * 涵盖同包兄弟源码、显式导入（不限 cn.game）、通配导入、多级嵌套类（{@code Outer.Mid.Helper}）与多模块源根引用。
	 */
	private static void enqueueReferencedTestHelpers(
			Path javaFile,
			List<Path> normalizedRoots,
			Set<Path> audited,
			Queue<Path> helperQueue) throws IOException {
		if (normalizedRoots.isEmpty()) {
			return;
		}

		// 1. 同包兄弟 *.java 文件（无需 import 即可互调，封堵同包 Helper 绕过）
		Path parentDir = javaFile.getParent();
		Path owningRoot = findOwningRoot(normalizedRoots, javaFile);
		if (parentDir != null && owningRoot != null) {
			enqueueDirectoryJavaFiles(parentDir, owningRoot, audited, helperQueue);
		}

		String raw = Files.readString(javaFile, StandardCharsets.UTF_8);
		if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
			raw = raw.substring(1);
		}
		ParserConfiguration cfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)
				.setPreprocessUnicodeEscapes(true);
		ParseResult<CompilationUnit> parsed = new JavaParser(cfg).parse(raw);
		if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) {
			Assertions.fail("CLEAN_ROOM_HELPER_PARSE_ERROR: 解析测试源码追踪跨文件辅助类失败 file="
					+ javaFile + " problems=" + parsed.getProblems());
		}
		CompilationUnit cu = parsed.getResult().get();

		// 2. 全部 import（含非 cn.game 包、通配导入、static 导入与多级嵌套类 Outer.Mid.Helper）
		for (ImportDeclaration imp : cu.getImports()) {
			String name = imp.getNameAsString();
			if (imp.isAsterisk()) {
				if (imp.isStatic()) {
					enqueueIfTestHelper(name, normalizedRoots, audited, helperQueue);
				} else {
					for (Path root : normalizedRoots) {
						Path pkgDir = root.resolve(name.replace('.', '/'));
						if (Files.isSymbolicLink(pkgDir)) {
							Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室通配导入目录不允许为符号链接: " + pkgDir);
						}
						if (Files.isDirectory(pkgDir)) {
							enqueueDirectoryJavaFiles(pkgDir, root, audited, helperQueue);
						}
					}
					// 也兼容 import pkg.Outer.*; 导入嵌套类
					enqueueIfTestHelper(name, normalizedRoots, audited, helperQueue);
				}
			} else {
				enqueueIfTestHelper(name, normalizedRoots, audited, helperQueue);
			}
		}

		// 3. 无 import 直接书写的全限定名类型与静态调用（含多级嵌套类 com.evil.Outer.Mid.Helper.hack()）
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String qn = cit.getNameWithScope();
			if (qn.contains(".")) {
				enqueueIfTestHelper(qn, normalizedRoots, audited, helperQueue);
			}
		}
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			if (call.getScope().isPresent()) {
				String scopeText = call.getScope().get().toString();
				if (scopeText.contains(".")) {
					enqueueIfTestHelper(scopeText, normalizedRoots, audited, helperQueue);
				}
			}
		}
		for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
			String scopeText = fae.getScope().toString();
			if (scopeText.contains(".")) {
				enqueueIfTestHelper(scopeText, normalizedRoots, audited, helperQueue);
			}
		}
	}

	private static void enqueueDirectoryJavaFiles(
			Path dir,
			Path owningRoot,
			Set<Path> audited,
			Queue<Path> helperQueue) throws IOException {
		if (Files.isSymbolicLink(dir)) {
			Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室测试目录不允许为符号链接: " + dir);
		}
		try (Stream<Path> entries = Files.list(dir)) {
			for (Path p : entries.toList()) {
				if (!p.getFileName().toString().endsWith(".java")) {
					continue;
				}
				if (Files.isSymbolicLink(p)) {
					Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室测试源码不允许为符号链接: " + p);
				}
				if (!Files.isRegularFile(p)) {
					continue;
				}
				Path norm = p.toAbsolutePath().normalize();
				assertWithinRealRoot(norm, owningRoot);
				String fqcn = toFqcnUnderRoot(owningRoot, norm);
				if (fqcn != null && isExemptPlatformInfraClass(fqcn)) {
					continue;
				}
				if (!audited.contains(norm) && !helperQueue.contains(norm)) {
					helperQueue.add(norm);
				}
			}
		}
	}

	/**
	 * 循环剥离尾部 {@code .Segment} 直至在任意测试源根下命中真实顶层 {@code .java} 文件（支持任意深度嵌套类 {@code Outer.Mid.Helper} 与静态成员导入）。
	 */
	private static void enqueueIfTestHelper(
			String candidateFqcn,
			List<Path> normalizedRoots,
			Set<Path> audited,
			Queue<Path> helperQueue) throws IOException {
		if (candidateFqcn == null || candidateFqcn.isBlank() || !candidateFqcn.contains(".")) {
			return;
		}
		String cursor = candidateFqcn.trim();
		while (cursor.contains(".")) {
			if (isExemptPlatformInfraClass(cursor)) {
				return;
			}
			for (Path root : normalizedRoots) {
				Path candidate = resolveSourceFileForClass(root, cursor);
				if (candidate != null) {
					assertSafeNonSymlinkFile(candidate, root);
					Path norm = candidate.toAbsolutePath().normalize();
					if (!audited.contains(norm) && !helperQueue.contains(norm)) {
						helperQueue.add(norm);
					}
					return;
				}
			}
			int lastDot = cursor.lastIndexOf('.');
			if (lastDot <= 0) {
				break;
			}
			cursor = cursor.substring(0, lastDot);
		}
	}

	private static void assertSafeNonSymlinkFile(Path file, Path owningRoot) throws IOException {
		if (Files.isSymbolicLink(file)) {
			Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室测试源码不允许为符号链接: " + file);
		}
		Assertions.assertTrue(Files.isRegularFile(file), "指定的净室测试源码文件不存在: " + file);
		if (owningRoot != null) {
			Path normRoot = owningRoot.toAbsolutePath().normalize();
			Path cursor = file.toAbsolutePath().normalize().getParent();
			while (cursor != null && cursor.startsWith(normRoot) && !cursor.equals(normRoot)) {
				if (Files.isSymbolicLink(cursor)) {
					Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室测试父目录不允许为符号链接: " + cursor);
				}
				cursor = cursor.getParent();
			}
			assertWithinRealRoot(file, normRoot);
		} else {
			Path parent = file.toAbsolutePath().normalize().getParent();
			if (parent != null && Files.isSymbolicLink(parent)) {
				Assertions.fail("SYMLINK_ESCAPE_REJECTED: 净室测试父目录不允许为符号链接: " + parent);
			}
		}
	}

	private static void assertWithinRealRoot(Path file, Path root) throws IOException {
		Path realFile = file.toRealPath();
		Path realRoot = root.toRealPath();
		if (!realFile.startsWith(realRoot)) {
			Assertions.fail("SOURCE_ROOT_ESCAPE_REJECTED: 净室测试文件真实路径逃逸出允许的测试源根 file=" + realFile + " root=" + realRoot);
		}
	}

	private static boolean isExemptPlatformInfraClass(String fqcn) {
		String topLevel = fqcn;
		int dollar = topLevel.indexOf('$');
		if (dollar > 0) {
			topLevel = topLevel.substring(0, dollar);
		}
		return PLATFORM_INFRA_FQCNS.contains(topLevel);
	}

	private static String toFqcnUnderRoot(Path root, Path javaFile) {
		if (!javaFile.startsWith(root)) {
			return null;
		}
		String rel = root.relativize(javaFile).toString().replace('\\', '/');
		if (!rel.endsWith(".java")) {
			return null;
		}
		return rel.substring(0, rel.length() - 5).replace('/', '.');
	}

	/**
	 * 扫描全仓多模块 {@code src/main/java} 中禁用包下的全部真实生产类注入 {@code forbiddenFqcn}，
	 * 并强制拦截符号链接与源根真实路径越界，彻底解决非 {@code game} 子模块与同包非标准后缀生产类漏扫问题（P1-1 / P2-9 / T3-04）。
	 */
	static void collectProductionClassesInPackages(
			Path mainSourceRoot,
			Set<String> forbiddenPackages,
			Set<String> forbiddenFqcn) throws IOException {
		collectProductionClassesInPackages(
				mainSourceRoot != null ? List.of(mainSourceRoot) : List.of(),
				forbiddenPackages,
				forbiddenFqcn,
				false);
	}

	static void collectProductionClassesInPackages(
			Path mainSourceRoot,
			Set<String> forbiddenPackages,
			Set<String> forbiddenFqcn,
			boolean failIfRootMissing) throws IOException {
		collectProductionClassesInPackages(
				mainSourceRoot != null ? List.of(mainSourceRoot) : List.of(),
				forbiddenPackages,
				forbiddenFqcn,
				failIfRootMissing);
	}

	static void collectProductionClassesInPackages(
			List<Path> mainSourceRoots,
			Set<String> forbiddenPackages,
			Set<String> forbiddenFqcn,
			boolean failIfRootMissing) throws IOException {
		if (forbiddenPackages == null || forbiddenPackages.isEmpty()) {
			return;
		}
		List<Path> normalizedRoots = normalizeExistingRoots(mainSourceRoots);
		if (normalizedRoots.isEmpty()) {
			if (failIfRootMissing) {
				Assertions.fail("MISSING_MAIN_SOURCE_ROOT: requireCleanRoom=true 但无法定位生产源码根以枚举禁用包全量生产类 roots=" + mainSourceRoots);
			}
			log.warn("[CLEAN_ROOM_MAIN_SCAN_SKIPPED] 无法定位生产源码根 {}，跳过禁包全量生产类枚举", mainSourceRoots);
			return;
		}
		for (String rawPkg : forbiddenPackages) {
			String pkg = rawPkg.trim();
			while (pkg.endsWith(".*") || pkg.endsWith(".")) {
				pkg = pkg.endsWith(".*") ? pkg.substring(0, pkg.length() - 2).trim() : pkg.substring(0, pkg.length() - 1).trim();
			}
			if (pkg.isEmpty()) {
				continue;
			}
			String relPkgPath = pkg.replace('.', '/');
			for (Path normalizedRoot : normalizedRoots) {
				Path pkgDir = normalizedRoot.resolve(relPkgPath);
				if (Files.isSymbolicLink(pkgDir)) {
					Assertions.fail("SYMLINK_ESCAPE_REJECTED: 生产源码禁包目录不允许为符号链接: " + pkgDir);
				}
				if (!Files.isDirectory(pkgDir)) {
					continue;
				}
				assertWithinRealRoot(pkgDir, normalizedRoot);
				try (Stream<Path> walk = Files.walk(pkgDir)) {
					for (Path p : walk.toList()) {
						if (Files.isSymbolicLink(p)) {
							Assertions.fail("SYMLINK_ESCAPE_REJECTED: 生产源码禁包内不允许存在符号链接: " + p);
						}
						if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java")) {
							Path norm = p.toAbsolutePath().normalize();
							assertWithinRealRoot(norm, normalizedRoot);
							String fqcn = toFqcnUnderRoot(normalizedRoot, norm);
							if (fqcn != null && !fqcn.isEmpty()) {
								forbiddenFqcn.add(fqcn);
							}
						}
					}
				}
			}
		}
	}

	private static List<Path> resolveMainSourceRoots() {
		Set<Path> roots = new LinkedHashSet<>();
		Path direct = Path.of("src/main/java");
		if (Files.isDirectory(direct)) {
			roots.add(direct.toAbsolutePath().normalize());
		}
		Path cwd = Path.of("").toAbsolutePath().normalize();
		Path repoRoot = Files.isDirectory(cwd.resolve("game/src/main/java"))
				? cwd
				: (cwd.getParent() != null && Files.isDirectory(cwd.getParent().resolve("game/src/main/java"))
						? cwd.getParent()
						: cwd);
		for (String mod : SIBLING_MODULES) {
			Path modMain = repoRoot.resolve(mod).resolve("src/main/java");
			if (Files.isDirectory(modMain)) {
				roots.add(modMain.toAbsolutePath().normalize());
			}
		}
		return List.copyOf(roots);
	}

	/**
	 * 发现当前模块及同仓所有兄弟模块的测试源码根（覆盖 {@code game/src/test/java}、{@code core/src/test/java} 等，P1-3）。
	 */
	private static List<Path> resolveTestSourceRoots() {
		Set<Path> roots = new LinkedHashSet<>();
		Path direct = Path.of("src/test/java");
		if (Files.isDirectory(direct)) {
			roots.add(direct.toAbsolutePath().normalize());
		}
		Path cwd = Path.of("").toAbsolutePath().normalize();
		Path repoRoot = Files.isDirectory(cwd.resolve("game/src/test/java"))
				? cwd
				: (cwd.getParent() != null && Files.isDirectory(cwd.getParent().resolve("game/src/test/java"))
						? cwd.getParent()
						: cwd);
		for (String mod : SIBLING_MODULES) {
			Path modTest = repoRoot.resolve(mod).resolve("src/test/java");
			if (Files.isDirectory(modTest)) {
				roots.add(modTest.toAbsolutePath().normalize());
			}
		}
		return List.copyOf(roots);
	}

	private static List<Path> normalizeExistingRoots(List<Path> rawRoots) {
		Set<Path> out = new LinkedHashSet<>();
		if (rawRoots != null) {
			for (Path r : rawRoots) {
				if (r != null && Files.isDirectory(r)) {
					out.add(r.toAbsolutePath().normalize());
				}
			}
		}
		return List.copyOf(out);
	}

	private static Path findOwningRoot(List<Path> normalizedRoots, Path file) {
		Path norm = file.toAbsolutePath().normalize();
		for (Path root : normalizedRoots) {
			if (norm.startsWith(root)) {
				return root;
			}
		}
		return null;
	}

	private static Path resolveSourceFileAcrossRoots(List<Path> normalizedRoots, String fqcn) {
		for (Path root : normalizedRoots) {
			Path found = resolveSourceFileForClass(root, fqcn);
			if (found != null) {
				return found;
			}
		}
		return null;
	}

	private static Path resolveSourceFileForClass(Path testSourceRoot, String fqcn) {
		if (testSourceRoot == null || fqcn == null || fqcn.isBlank()) {
			return null;
		}
		String topLevel = fqcn;
		int dollar = topLevel.indexOf('$');
		if (dollar > 0) {
			topLevel = topLevel.substring(0, dollar);
		}
		Path candidate = testSourceRoot.resolve(topLevel.replace('.', '/') + ".java");
		return (Files.isRegularFile(candidate) || Files.isSymbolicLink(candidate)) ? candidate : null;
	}

	private static String readConfig(String sysProp, String envName, String defaultValue) {
		String propVal = System.getProperty(sysProp);
		if (propVal != null && !propVal.trim().isEmpty()) {
			return propVal.trim();
		}
		String envVal = System.getenv(envName);
		if (envVal != null && !envVal.trim().isEmpty()) {
			return envVal.trim();
		}
		return defaultValue;
	}

	/**
	 * 严格解析布尔门禁配置，仅接受 {@code true}/{@code false}（大小写不敏感），
	 * 拒绝 {@code yes}/{@code 1}/{@code ture} 等非法值静默降级为 {@code false}（P1-5）。
	 */
	static boolean parseStrictBoolean(String keyName, String rawValue) {
		if (rawValue == null) {
			throw new IllegalArgumentException("INVALID_BOOLEAN_CONFIG: 门禁布尔配置 " + keyName + " 不能为空");
		}
		String trimmed = rawValue.trim();
		if ("true".equalsIgnoreCase(trimmed)) {
			return true;
		}
		if ("false".equalsIgnoreCase(trimmed)) {
			return false;
		}
		throw new IllegalArgumentException(
				"INVALID_BOOLEAN_CONFIG: 门禁布尔配置 " + keyName + " 仅允许 true/false，实际值='" + rawValue + "'");
	}
}
