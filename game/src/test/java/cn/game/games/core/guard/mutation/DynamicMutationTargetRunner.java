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

		// P1-1: 扫描 src/main/java 中禁用包下的全部真实生产类注入 forbiddenFqcn（封堵 ItemUse/Backpack 等非标准后缀漏扫）
		collectProductionClassesInPackages(resolveMainSourceRoot(), forbiddenPackages, forbiddenFqcn);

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

		// 净室 AST 协议黑盒与非空断言强校验（requireCleanRoom=true 时反查绑定全部 testClasses 源码并基于 AST 递归扫跨文件辅助类）
		String rawCleanRoomFiles = readConfig("mutation.gate.cleanRoomTestFiles", "AI_MUTATION_GATE_CLEAN_ROOM_FILES", "");
		boolean requireCleanRoom = Boolean.parseBoolean(
				readConfig("mutation.gate.requireCleanRoom", "AI_MUTATION_GATE_REQUIRE_CLEAN_ROOM", "false"));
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
		boolean enforceZeroCritical = Boolean.parseBoolean(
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
				maxTimedOutRatio);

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
	 * 并通过 JavaParser AST（开启 Unicode 预解码）递归追踪同包兄弟类、通配导入、非 {@code cn.game} 导入与无 import 全限定名辅助类。
	 */
	static void verifyCleanRoomSources(
			String rawCleanRoomFiles,
			boolean requireCleanRoom,
			List<Class<?>> testClasses,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenPackages) throws IOException {
		verifyCleanRoomSourcesWithRoot(
				rawCleanRoomFiles,
				requireCleanRoom,
				testClasses,
				forbiddenFqcn,
				forbiddenPackages,
				resolveTestSourceRoot());
	}

	static void verifyCleanRoomSourcesWithRoot(
			String rawCleanRoomFiles,
			boolean requireCleanRoom,
			List<Class<?>> testClasses,
			Set<String> forbiddenFqcn,
			Set<String> forbiddenPackages,
			Path testSourceRoot) throws IOException {
		Set<Path> primaryFiles = new LinkedHashSet<>();

		if (rawCleanRoomFiles != null && !rawCleanRoomFiles.isEmpty()) {
			for (String fileToken : rawCleanRoomFiles.split(",")) {
				String trimmed = fileToken.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				Path testPath = Path.of(trimmed).toAbsolutePath().normalize();
				Assertions.assertTrue(Files.isRegularFile(testPath), "指定的净室测试源码文件不存在: " + testPath);
				primaryFiles.add(testPath);
			}
		}

		if (requireCleanRoom) {
			for (Class<?> testClass : testClasses) {
				Path resolved = resolveSourceFileForClass(testSourceRoot, testClass.getName());
				if (resolved == null || !Files.isRegularFile(resolved)) {
					Assertions.fail("MISSING_TEST_CLASS_SOURCE: requireCleanRoom=true 无法定位待执行测试类源码 "
							+ testClass.getName() + " (testSourceRoot=" + testSourceRoot + ")");
				}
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
		// 跨文件测试辅助类不含 @Test 方法，但同样必须满足协议黑盒、零反射后门与禁止吞断言约束
		CleanRoomIsolationPolicy helperPolicy = new CleanRoomIsolationPolicy(forbiddenFqcn, forbiddenPackages, true, false);

		Set<Path> audited = new LinkedHashSet<>();
		Queue<Path> helperQueue = new ArrayDeque<>();

		for (Path primary : primaryFiles) {
			if (audited.add(primary)) {
				List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifyFile(primary, strictPolicy);
				if (!violations.isEmpty()) {
					throw new AssertionError(CleanRoomIsolationVerifier.formatViolations(violations));
				}
				enqueueReferencedTestHelpers(primary, testSourceRoot, audited, helperQueue);
			}
		}

		while (!helperQueue.isEmpty()) {
			Path helperFile = helperQueue.poll();
			if (!audited.add(helperFile)) {
				continue;
			}
			List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifyFile(helperFile, helperPolicy);
			if (!violations.isEmpty()) {
				throw new AssertionError(CleanRoomIsolationVerifier.formatViolations(violations));
			}
			enqueueReferencedTestHelpers(helperFile, testSourceRoot, audited, helperQueue);
		}
	}

	/**
	 * 基于 JavaParser AST（开启 JLS §3.3 Unicode 预解码）发现全部跨文件测试辅助类（P0-2）：
	 * 涵盖同包兄弟源码、显式导入（不限 cn.game）、通配导入与无 import 的全限定名引用，且仅豁免精确平台框架类。
	 */
	private static void enqueueReferencedTestHelpers(
			Path javaFile,
			Path testSourceRoot,
			Set<Path> audited,
			Queue<Path> helperQueue) throws IOException {
		if (testSourceRoot == null || !Files.isDirectory(testSourceRoot)) {
			return;
		}
		Path normalizedRoot = testSourceRoot.toAbsolutePath().normalize();

		// 1. 同包兄弟 *.java 文件（无需 import 即可互调，封堵同包 Helper 绕过）
		Path parentDir = javaFile.getParent();
		if (parentDir != null && parentDir.toAbsolutePath().normalize().startsWith(normalizedRoot)) {
			enqueueDirectoryJavaFiles(parentDir, normalizedRoot, audited, helperQueue);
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
			return;
		}
		CompilationUnit cu = parsed.getResult().get();

		// 2. 全部 import（含非 cn.game 包、通配导入与 static 导入）
		for (ImportDeclaration imp : cu.getImports()) {
			String name = imp.getNameAsString();
			if (imp.isAsterisk()) {
				if (imp.isStatic()) {
					enqueueIfTestHelper(name, normalizedRoot, audited, helperQueue);
				} else {
					Path pkgDir = normalizedRoot.resolve(name.replace('.', '/'));
					if (Files.isDirectory(pkgDir)) {
						enqueueDirectoryJavaFiles(pkgDir, normalizedRoot, audited, helperQueue);
					}
				}
			} else {
				enqueueIfTestHelper(name, normalizedRoot, audited, helperQueue);
				int lastDot = name.lastIndexOf('.');
				if (lastDot > 0) {
					enqueueIfTestHelper(name.substring(0, lastDot), normalizedRoot, audited, helperQueue);
				}
			}
		}

		// 3. 无 import 直接书写的全限定名类型与静态调用（如 com.evil.WhiteboxHelper.peek(player)）
		for (ClassOrInterfaceType cit : cu.findAll(ClassOrInterfaceType.class)) {
			String qn = cit.getNameWithScope();
			if (qn.contains(".")) {
				enqueueIfTestHelper(qn, normalizedRoot, audited, helperQueue);
			}
		}
		for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
			if (call.getScope().isPresent()) {
				String scopeText = call.getScope().get().toString();
				if (scopeText.contains(".")) {
					enqueueIfTestHelper(scopeText, normalizedRoot, audited, helperQueue);
				}
			}
		}
		for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
			String scopeText = fae.getScope().toString();
			if (scopeText.contains(".")) {
				enqueueIfTestHelper(scopeText, normalizedRoot, audited, helperQueue);
			}
		}
	}

	private static void enqueueDirectoryJavaFiles(
			Path dir,
			Path normalizedRoot,
			Set<Path> audited,
			Queue<Path> helperQueue) throws IOException {
		try (Stream<Path> entries = Files.list(dir)) {
			for (Path p : entries.toList()) {
				if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".java")) {
					continue;
				}
				Path norm = p.toAbsolutePath().normalize();
				String fqcn = toFqcnUnderRoot(normalizedRoot, norm);
				if (fqcn != null && isExemptPlatformInfraClass(fqcn)) {
					continue;
				}
				if (!audited.contains(norm) && !helperQueue.contains(norm)) {
					helperQueue.add(norm);
				}
			}
		}
	}

	private static void enqueueIfTestHelper(
			String candidateFqcn,
			Path normalizedRoot,
			Set<Path> audited,
			Queue<Path> helperQueue) {
		if (candidateFqcn == null || candidateFqcn.isBlank() || !candidateFqcn.contains(".")) {
			return;
		}
		if (isExemptPlatformInfraClass(candidateFqcn)) {
			return;
		}
		Path candidate = resolveSourceFileForClass(normalizedRoot, candidateFqcn);
		if (candidate != null && Files.isRegularFile(candidate)) {
			Path norm = candidate.toAbsolutePath().normalize();
			if (!audited.contains(norm) && !helperQueue.contains(norm)) {
				helperQueue.add(norm);
			}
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
	 * 扫描 {@code src/main/java} 中禁用包下的全部真实生产类注入 {@code forbiddenFqcn}，
	 * 彻底解决同包下非标准后缀生产类（如 {@code ItemUse}/{@code Backpack}/{@code Account}）的漏扫问题（P1-1）。
	 */
	static void collectProductionClassesInPackages(
			Path mainSourceRoot,
			Set<String> forbiddenPackages,
			Set<String> forbiddenFqcn) throws IOException {
		if (mainSourceRoot == null || !Files.isDirectory(mainSourceRoot) || forbiddenPackages == null || forbiddenPackages.isEmpty()) {
			return;
		}
		Path normalizedRoot = mainSourceRoot.toAbsolutePath().normalize();
		for (String rawPkg : forbiddenPackages) {
			String pkg = rawPkg.trim();
			while (pkg.endsWith(".*") || pkg.endsWith(".")) {
				pkg = pkg.endsWith(".*") ? pkg.substring(0, pkg.length() - 2).trim() : pkg.substring(0, pkg.length() - 1).trim();
			}
			if (pkg.isEmpty()) {
				continue;
			}
			Path pkgDir = normalizedRoot.resolve(pkg.replace('.', '/'));
			if (!Files.isDirectory(pkgDir)) {
				continue;
			}
			try (Stream<Path> walk = Files.walk(pkgDir)) {
				for (Path p : walk.toList()) {
					if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java")) {
						String fqcn = toFqcnUnderRoot(normalizedRoot, p.toAbsolutePath().normalize());
						if (fqcn != null && !fqcn.isEmpty()) {
							forbiddenFqcn.add(fqcn);
						}
					}
				}
			}
		}
	}

	private static Path resolveMainSourceRoot() {
		Path direct = Path.of("src/main/java");
		if (Files.isDirectory(direct)) {
			return direct.toAbsolutePath().normalize();
		}
		Path fromRepoRoot = Path.of("game/src/main/java");
		if (Files.isDirectory(fromRepoRoot)) {
			return fromRepoRoot.toAbsolutePath().normalize();
		}
		return direct.toAbsolutePath().normalize();
	}

	private static Path resolveTestSourceRoot() {
		Path direct = Path.of("src/test/java");
		if (Files.isDirectory(direct)) {
			return direct.toAbsolutePath().normalize();
		}
		Path fromRepoRoot = Path.of("game/src/test/java");
		if (Files.isDirectory(fromRepoRoot)) {
			return fromRepoRoot.toAbsolutePath().normalize();
		}
		return direct.toAbsolutePath().normalize();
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
		return Files.isRegularFile(candidate) ? candidate : null;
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
}
