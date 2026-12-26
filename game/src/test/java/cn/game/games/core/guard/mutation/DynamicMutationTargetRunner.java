package cn.game.games.core.guard.mutation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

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
 */
@Isolated
public class DynamicMutationTargetRunner {

	private static final Logger log = LoggerFactory.getLogger(DynamicMutationTargetRunner.class);

	/**
	 * 独立 Surefire JVM 启动时初始化测试运行模式、类扫描注册表、正式配表与事件总线；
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

		// 净室 AST 协议黑盒与非空断言强校验（支持 requireCleanRoom 开关强制 Fail-Closed）
		String rawCleanRoomFiles = readConfig("mutation.gate.cleanRoomTestFiles", "AI_MUTATION_GATE_CLEAN_ROOM_FILES", "");
		boolean requireCleanRoom = Boolean.parseBoolean(
				readConfig("mutation.gate.requireCleanRoom", "AI_MUTATION_GATE_REQUIRE_CLEAN_ROOM", "false"));
		if (rawCleanRoomFiles.isEmpty()) {
			if (requireCleanRoom) {
				Assertions.fail("MISSING_CLEAN_ROOM_TEST_FILES: 已开启 requireCleanRoom=true 但未传入 cleanRoomTestFiles");
			}
			log.warn("[CLEAN_ROOM_CHECK_SKIPPED] 未提供 cleanRoomTestFiles，本次仅执行字节码热变异反证");
		} else {
			CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(forbiddenFqcn, forbiddenPackages);
			for (String fileToken : rawCleanRoomFiles.split(",")) {
				String trimmed = fileToken.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				Path testPath = Path.of(trimmed);
				Assertions.assertTrue(Files.isRegularFile(testPath), "指定的净室测试源码文件不存在: " + testPath);
				List<CleanRoomViolation> violations = CleanRoomIsolationVerifier.verifyFile(testPath, policy);
				if (!violations.isEmpty()) {
					throw new AssertionError(CleanRoomIsolationVerifier.formatViolations(violations));
				}
			}
		}

		List<VerificationProbe> probes = new ArrayList<>();
		String rawTestClasses = readConfig("mutation.gate.testClasses", "AI_MUTATION_GATE_TEST_CLASSES", "");
		if (!rawTestClasses.isEmpty()) {
			List<Class<?>> testClasses = new ArrayList<>();
			for (String token : rawTestClasses.split(",")) {
				String fqcn = token.trim();
				if (!fqcn.isEmpty()) {
					testClasses.add(Class.forName(fqcn));
				}
			}
			if (!testClasses.isEmpty()) {
				probes.add(JUnit5ProbeRunner.forTestClasses(testClasses));
			}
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
				true);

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
