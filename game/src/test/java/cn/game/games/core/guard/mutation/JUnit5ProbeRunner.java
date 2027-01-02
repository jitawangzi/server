package cn.game.games.core.guard.mutation;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;

/**
 * 零外部 Launcher 依赖的轻量级 JUnit 5 与模块双轨验收探针构建器。
 * <p>
 * 行为契约：
 * <ul>
 *   <li>支持标准非 private 无参 {@code void @Test} 及完整生命周期（{@code @BeforeAll}/{@code @BeforeEach}/{@code @AfterEach}/{@code @AfterAll}）；</li>
 *   <li>遵循 JLS §8.4.8.1：实例重写方法按签名去重保留最派生实现；{@code private}、{@code static} 与跨包 package-private 方法各自保留不互相覆盖；</li>
 *   <li>递归检查元注解、类注解、字段与继承链，遇到 {@code @ExtendWith}/{@code @RegisterExtension}/{@code @TempDir}/组合注解/
 *       {@code @ParameterizedTest}/{@code @RepeatedTest}/{@code @TestFactory}/{@code @Nested}/接口默认测试/非 {@code void @Test}/
 *       带参或非法修饰符方法时立即 Fail-Fast 报错；</li>
 *   <li>{@code @Test} 主体先因断言失败结束时，在进入 {@code @AfterEach}/{@code @AfterAll} 前撤防未超时看门狗，彻底隔离清理阶段慢操作与真实主体超时；</li>
 *   <li>在多类、方法过滤或 {@link #composite(List)} 场景下，任一非禁用测试类无匹配方法或任一子探针执行 0 用例时立即报错。</li>
 * </ul>
 * </p>
 */
public final class JUnit5ProbeRunner {

	/** 当前轻量执行器不支持的高级 JUnit 5 类/方法注解类名集合（含元注解递归检查，遇到即快速失败） */
	private static final Set<String> UNSUPPORTED_JUNIT_ANNOTATIONS = Set.of(
			"org.junit.jupiter.params.ParameterizedTest",
			"org.junit.jupiter.api.RepeatedTest",
			"org.junit.jupiter.api.TestFactory",
			"org.junit.jupiter.api.TestTemplate",
			"org.junit.jupiter.api.Nested",
			"org.junit.jupiter.api.extension.ExtendWith");

	/** 当前轻量执行器不支持的字段注入/扩展注解类名集合（P2-7） */
	private static final Set<String> UNSUPPORTED_FIELD_ANNOTATIONS = Set.of(
			"org.junit.jupiter.api.extension.RegisterExtension",
			"org.junit.jupiter.api.io.TempDir");

	/** JUnit / OpenTest4J 假设跳过异常类名（不得计为变异被杀死） */
	private static final Set<String> ABORTED_EXCEPTION_NAMES = Set.of(
			"org.opentest4j.TestAbortedException",
			"org.opentest4j.TestSkippedException",
			"org.junit.AssumptionViolatedException");

	private JUnit5ProbeRunner() {
	}

	/**
	 * 基于单个或多个 JUnit 5 测试类创建首败短路变异验证探针。
	 *
	 * @param testClasses 待运行的 JUnit 5 测试类列表
	 * @return 组合验证探针
	 */
	public static VerificationProbe forTestClasses(List<Class<?>> testClasses) {
		return forTestClassesAndMethods(testClasses, Set.of());
	}

	/**
	 * 基于 JUnit 5 测试类与可选测试方法名过滤集合创建验证探针。
	 *
	 * @param testClasses 待运行的 JUnit 5 测试类列表
	 * @param allowedTestMethods 允许执行的测试方法名集合（为空表示执行类中全部未禁用 {@code @Test} 方法）
	 * @return 组合验证探针
	 */
	public static VerificationProbe forTestClassesAndMethods(
			List<Class<?>> testClasses,
			Set<String> allowedTestMethods) {
		if (testClasses == null || testClasses.isEmpty()) {
			throw new IllegalArgumentException("testClasses 不能为空");
		}
		List<Class<?>> copy = List.copyOf(testClasses);
		Set<String> methodFilter = allowedTestMethods == null ? Set.of() : Set.copyOf(allowedTestMethods);
		StringBuilder label = new StringBuilder("JUnit5[");
		for (int i = 0; i < copy.size(); i++) {
			if (i > 0) {
				label.append(',');
			}
			label.append(copy.get(i).getSimpleName());
		}
		label.append(']');

		return new VerificationProbe() {
			@Override
			public String getProbeName() {
				return label.toString();
			}

			@Override
			public ProbeExecutionResult execute() {
				int totalExecuted = 0;
				for (Class<?> testClass : copy) {
					if (testClass.isAnnotationPresent(Disabled.class)) {
						throw new UnsupportedOperationException(
								"DISABLED_TEST_CLASS: 变异门禁探针禁止对标注类级 @Disabled 的测试类静默跳过 " + testClass.getName());
					}
					ProbeExecutionResult single = runSingleTestClass(testClass, methodFilter);
					totalExecuted += single.executedCases();
					if (!single.passed()) {
						return ProbeExecutionResult.failure(
								totalExecuted,
								single.failingCaseName(),
								single.failureThrowable());
					}
					// P1-8: 基线阶段任一测试类实际执行 0 用例立即 Fail-Closed；变异评估阶段若某类被 Assumptions 跳过，仍继续跑后续测试类防误判 SURVIVED
					if (copy.size() > 1 && single.executedCases() <= 0 && !MutationExecutionWatchdog.isArmedForCurrentThread()) {
						throw new IllegalStateException(
								"EMPTY_TEST_CLASS_EXECUTED: 多类探针中的测试类 " + testClass.getName()
										+ " 实际执行用例数为 0（疑似全部被 Assumptions 中止），拒绝被其他测试类掩盖");
					}
					if (MutationExecutionWatchdog.isTimedOut()) {
						break;
					}
				}
				return ProbeExecutionResult.success(totalExecuted);
			}
		};
	}

	/**
	 * 基于本服进程内双轨验收引擎（{@link ModuleAcceptanceEngine}）创建模块契约探针。
	 * 直接透传真实执行用例数 {@code report.getTotalCases()}，并对非法 {@code maxMatrixRows <= 0} 立即 Fail-Fast（P3-5）。
	 *
	 * @param moduleId 模块十六进制协议号（如 {@code 0x15} 商店、{@code 0x0b} 道具）
	 * @param runMode 验收轨道模式（默认推荐 {@link AcceptanceRunMode#CONTRACT} 或 {@link AcceptanceRunMode#ALL}）
	 * @param maxMatrixRows 配表矩阵扫描最大行数预算（必须为正整数）
	 * @return 模块验收验证探针
	 */
	public static VerificationProbe forModuleAcceptanceSuite(
			int moduleId,
			AcceptanceRunMode runMode,
			int maxMatrixRows) {
		if (maxMatrixRows <= 0) {
			throw new IllegalArgumentException("maxMatrixRows 必须为正整数: " + maxMatrixRows);
		}
		AcceptanceRunMode effectiveMode = runMode != null ? runMode : AcceptanceRunMode.CONTRACT;
		String probeName = "ModuleAcceptance[0x" + Integer.toHexString(moduleId) + ":" + effectiveMode.name() + "]";
		return new VerificationProbe() {
			@Override
			public String getProbeName() {
				return probeName;
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					ModuleAcceptanceReport report = ModuleAcceptanceEngine.getInstance()
							.runSuite(moduleId, effectiveMode, "", maxMatrixRows, false);
					int ran = report.getTotalCases();
					if (!report.isSuccess() || report.getFailedCases() > 0) {
						String failDetail = probeName + " failedCases=" + report.getFailedCases();
						Throwable primaryCause = null;
						List<Throwable> extraCauses = new ArrayList<>();
						if (report.getResults() != null) {
							for (cn.game.games.net.game.gm.acceptance.AcceptanceCaseResult cr : report.getResults()) {
								if (cr != null && cr.getFailureThrowable() != null) {
									if (primaryCause == null) {
										primaryCause = cr.getFailureThrowable();
									} else {
										extraCauses.add(cr.getFailureThrowable());
									}
								}
							}
						}
						AssertionError wrapped = new AssertionError("模块验收套件断言失败: " + report.toMap(), primaryCause);
						for (Throwable extra : extraCauses) {
							if (extra != primaryCause) {
								wrapped.addSuppressed(extra);
							}
						}
						return ProbeExecutionResult.failure(ran, failDetail, wrapped);
					}
					return ProbeExecutionResult.success(ran);
				} catch (Throwable t) {
					Throwable unwrapped = unwrapInvocationException(t);
					if ((unwrapped instanceof VirtualMachineError && !(unwrapped instanceof StackOverflowError))
							|| unwrapped instanceof LinkageError) {
						throw (Error) unwrapped;
					}
					return ProbeExecutionResult.failure(0, probeName, unwrapped);
				}
			}
		};
	}

	/**
	 * 将多个验证探针串联为首败短路复合探针；任一子探针静默返回 0 执行用例时立即 Fail-Fast，防止被其他子探针掩盖。
	 *
	 * @param probes 子探针列表
	 * @return 复合验证探针
	 */
	public static VerificationProbe composite(List<VerificationProbe> probes) {
		if (probes == null || probes.isEmpty()) {
			throw new IllegalArgumentException("probes 不能为空");
		}
		List<VerificationProbe> copy = List.copyOf(probes);
		return new VerificationProbe() {
			@Override
			public String getProbeName() {
				List<String> names = new ArrayList<>(copy.size());
				for (VerificationProbe p : copy) {
					names.add(p.getProbeName());
				}
				return String.join("+", names);
			}

			@Override
			public ProbeExecutionResult execute() {
				int totalRan = 0;
				for (VerificationProbe probe : copy) {
					ProbeExecutionResult res = probe.execute();
					totalRan += res.executedCases();
					if (!res.passed()) {
						return ProbeExecutionResult.failure(totalRan, res.failingCaseName(), res.failureThrowable());
					}
					if (res.executedCases() <= 0 && !MutationExecutionWatchdog.isArmedForCurrentThread()) {
						throw new IllegalStateException(
								"EMPTY_SUB_PROBE_EXECUTED: 复合探针中的子探针 " + probe.getProbeName() + " 实际执行用例数为 0，拒绝被其他探针掩盖");
					}
					if (MutationExecutionWatchdog.isTimedOut()) {
						break;
					}
				}
				return ProbeExecutionResult.success(totalRan);
			}
		};
	}

	private static VerificationProbe.ProbeExecutionResult runSingleTestClass(Class<?> testClass, Set<String> methodFilter) {
		boolean perClassLifecycle = isPerClassLifecycle(testClass);
		rejectUnsupportedJUnitConstructs(testClass, perClassLifecycle);

		List<Method> beforeAllMethods = collectAnnotatedMethods(testClass, BeforeAll.class, true);
		List<Method> beforeEachMethods = collectAnnotatedMethods(testClass, BeforeEach.class, true);
		List<Method> testMethods = collectTestMethods(testClass, methodFilter);
		List<Method> afterEachMethods = collectAnnotatedMethods(testClass, AfterEach.class, false);
		List<Method> afterAllMethods = collectAnnotatedMethods(testClass, AfterAll.class, false);

		if (testMethods.isEmpty()) {
			throw new IllegalStateException(
					"NO_MATCHING_TEST_METHODS: 测试类 " + testClass.getName()
							+ " 未匹配到任何可执行无参 @Test 方法 filter=" + methodFilter);
		}

		Object sharedInstance = null;
		int executed = 0;
		Throwable primaryFailure = null;
		String primaryFailLabel = null;
		boolean beforeAllCompleted = false;

		try {
			if (perClassLifecycle) {
				sharedInstance = instantiateTestClass(testClass);
			}
			for (Method m : beforeAllMethods) {
				invokeLifecycleOrTestMethod(m, Modifier.isStatic(m.getModifiers()) ? null : sharedInstance);
			}
			beforeAllCompleted = true;

			for (Method testMethod : testMethods) {
				String caseLabel = testClass.getSimpleName() + "#" + testMethod.getName();
				Object instance = perClassLifecycle ? sharedInstance : instantiateTestClass(testClass);
				Throwable testFailure = null;
				boolean testInvoked = false;
				try {
					for (Method bm : beforeEachMethods) {
						invokeLifecycleOrTestMethod(bm, instance);
					}
					testInvoked = true;
					executed++;
					invokeLifecycleOrTestMethod(testMethod, instance);
				} catch (Throwable t) {
					Throwable unwrapped = unwrapInvocationException(t);
					if (isTestAbortedException(unwrapped)) {
						// Assumptions.assumeTrue(false) 触发的中止属于跳过，既不计入已执行用例数也不得算作杀死变异
						if (testInvoked) {
							executed--;
						}
					} else {
						testFailure = unwrapped;
						// P1-5: 测试主体在看门狗到期前已捕获真实失败时，先撤防再执行清理，避免 teardown 慢操作误将 KILLED 翻转为 TIMED_OUT
						MutationExecutionWatchdog.disarmBeforeTeardownIfNotTimedOut();
					}
				} finally {
					if (testFailure != null || MutationExecutionWatchdog.isTimedOut()) {
						MutationExecutionWatchdog.pauseTimerKeepTimedOutLatch();
					}
					for (Method am : afterEachMethods) {
						try {
							invokeLifecycleOrTestMethod(am, instance);
						} catch (Throwable afterErr) {
							Throwable unwrapped = unwrapInvocationException(afterErr);
							if (!isTestAbortedException(unwrapped)) {
								if (testFailure == null) {
									testFailure = unwrapped;
									MutationExecutionWatchdog.disarmBeforeTeardownIfNotTimedOut();
									MutationExecutionWatchdog.pauseTimerKeepTimedOutLatch();
								} else {
									testFailure.addSuppressed(unwrapped);
								}
							}
						}
					}
				}
				if (testFailure != null) {
					primaryFailure = testFailure;
					primaryFailLabel = caseLabel;
					break;
				}
				if (MutationExecutionWatchdog.isTimedOut()) {
					break;
				}
			}
		} catch (Throwable lifecycleErr) {
			Throwable unwrapped = unwrapInvocationException(lifecycleErr);
			if (!isTestAbortedException(unwrapped)) {
				primaryFailure = unwrapped;
				primaryFailLabel = testClass.getSimpleName() + "#<lifecycle>";
				MutationExecutionWatchdog.disarmBeforeTeardownIfNotTimedOut();
			}
		} finally {
			if (primaryFailure != null || MutationExecutionWatchdog.isTimedOut()) {
				MutationExecutionWatchdog.pauseTimerKeepTimedOutLatch();
			}
			if (beforeAllCompleted) {
				for (Method aam : afterAllMethods) {
					try {
						invokeLifecycleOrTestMethod(aam, Modifier.isStatic(aam.getModifiers()) ? null : sharedInstance);
					} catch (Throwable afterAllErr) {
						Throwable unwrapped = unwrapInvocationException(afterAllErr);
						if (!isTestAbortedException(unwrapped)) {
							if (primaryFailure == null) {
								primaryFailure = unwrapped;
								primaryFailLabel = testClass.getSimpleName() + "#@AfterAll";
								MutationExecutionWatchdog.disarmBeforeTeardownIfNotTimedOut();
								MutationExecutionWatchdog.pauseTimerKeepTimedOutLatch();
							} else {
								primaryFailure.addSuppressed(unwrapped);
							}
						}
					}
				}
			}
		}

		if (primaryFailure != null) {
			return VerificationProbe.ProbeExecutionResult.failure(executed, primaryFailLabel, primaryFailure);
		}
		return VerificationProbe.ProbeExecutionResult.success(executed);
	}

	/**
	 * 递归检查整个继承链（含类注解、字段注解、父类、深层嵌套类与全部实现接口）上不支持的 JUnit 5 语法、扩展机制、
	 * 组合元注解、非 {@code void @Test} 以及带参/private/非法 static 修饰符方法。
	 */
	private static void rejectUnsupportedJUnitConstructs(Class<?> testClass, boolean perClassLifecycle) {
		Set<Class<?>> visitedNested = new HashSet<>();
		Set<Class<?>> visitedInterfaces = new HashSet<>();
		Queue<Class<?>> interfaceQueue = new ArrayDeque<>();

		for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
			String classUnsupported = findUnsupportedAnnotationRecursive(c, UNSUPPORTED_JUNIT_ANNOTATIONS);
			if (classUnsupported != null) {
				throw new UnsupportedOperationException(
						"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持类级 @" + classUnsupported
								+ " 扩展机制 " + c.getName());
			}
			for (Field f : c.getDeclaredFields()) {
				String fieldUnsupported = findUnsupportedAnnotationRecursive(f, UNSUPPORTED_FIELD_ANNOTATIONS);
				if (fieldUnsupported != null) {
					throw new UnsupportedOperationException(
							"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持字段级 @" + fieldUnsupported
									+ " 扩展注入 " + c.getSimpleName() + "#" + f.getName());
				}
			}
			rejectNestedClassesRecursively(c, visitedNested);
			for (Class<?> iface : c.getInterfaces()) {
				if (visitedInterfaces.add(iface)) {
					interfaceQueue.add(iface);
				}
			}
			for (Method m : c.getDeclaredMethods()) {
				if (m.isBridge() || m.isSynthetic() || m.isAnnotationPresent(Disabled.class)) {
					continue;
				}
				checkUnsupportedMethodConstructs(c, m, false, perClassLifecycle);
			}
		}

		while (!interfaceQueue.isEmpty()) {
			Class<?> iface = interfaceQueue.poll();
			String ifaceUnsupported = findUnsupportedAnnotationRecursive(iface, UNSUPPORTED_JUNIT_ANNOTATIONS);
			if (ifaceUnsupported != null) {
				throw new UnsupportedOperationException(
						"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持接口级 @" + ifaceUnsupported
								+ " 扩展机制 " + iface.getName());
			}
			for (Class<?> superIface : iface.getInterfaces()) {
				if (visitedInterfaces.add(superIface)) {
					interfaceQueue.add(superIface);
				}
			}
			for (Method m : iface.getDeclaredMethods()) {
				if (m.isBridge() || m.isSynthetic() || m.isAnnotationPresent(Disabled.class)) {
					continue;
				}
				checkUnsupportedMethodConstructs(iface, m, true, perClassLifecycle);
			}
		}
	}

	private static void rejectNestedClassesRecursively(Class<?> owner, Set<Class<?>> visited) {
		for (Class<?> nested : owner.getDeclaredClasses()) {
			if (!visited.add(nested)) {
				continue;
			}
			String unsupported = findUnsupportedAnnotationRecursive(nested, UNSUPPORTED_JUNIT_ANNOTATIONS);
			if (unsupported != null) {
				throw new UnsupportedOperationException(
						"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持 @" + unsupported
								+ " 嵌套测试类 " + nested.getName() + "，请拆分为独立顶层无参 @Test 测试类");
			}
			rejectNestedClassesRecursively(nested, visited);
		}
	}

	private static void checkUnsupportedMethodConstructs(
			Class<?> owner,
			Method m,
			boolean fromInterface,
			boolean perClassLifecycle) {
		String unsupported = findUnsupportedAnnotationRecursive(m, UNSUPPORTED_JUNIT_ANNOTATIONS);
		if (unsupported != null) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持 @" + unsupported
							+ " 方法 " + owner.getSimpleName() + "#" + m.getName() + "，请改写为无参 @Test 方法");
		}
		boolean directTest = m.isAnnotationPresent(Test.class);
		boolean directBeforeAll = m.isAnnotationPresent(BeforeAll.class);
		boolean directBeforeEach = m.isAnnotationPresent(BeforeEach.class);
		boolean directAfterEach = m.isAnnotationPresent(AfterEach.class);
		boolean directAfterAll = m.isAnnotationPresent(AfterAll.class);
		boolean isDirectTestOrLifecycle = directTest || directBeforeAll || directBeforeEach || directAfterEach || directAfterAll;
		if (!isDirectTestOrLifecycle && hasMetaAnnotatedJUnitLifecycleOrTest(m)) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持组合元注解测试/生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName() + "，请直接使用标准 @Test/@Before*/@After*");
		}
		if (!isDirectTestOrLifecycle) {
			return;
		}
		if (fromInterface) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持接口默认/静态测试或生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName() + "，请声明在测试类继承链中");
		}
		int mod = m.getModifiers();
		if (Modifier.isPrivate(mod)) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: 标准 JUnit 5 会忽略 private 测试或生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName() + "，请改为 package-private 或 public");
		}
		if (directTest && m.getReturnType() != void.class) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: 标准 JUnit 5 要求 @Test 方法返回类型必须为 void: "
							+ owner.getSimpleName() + "#" + m.getName() + " -> " + m.getReturnType().getSimpleName());
		}
		if ((directTest || directBeforeEach || directAfterEach) && Modifier.isStatic(mod)) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: @Test/@BeforeEach/@AfterEach 不允许声明为 static 方法 "
							+ owner.getSimpleName() + "#" + m.getName());
		}
		if ((directBeforeAll || directAfterAll) && !perClassLifecycle && !Modifier.isStatic(mod)) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: PER_METHOD 生命周期下 @BeforeAll/@AfterAll 必须声明为 static 方法 "
							+ owner.getSimpleName() + "#" + m.getName());
		}
		if (m.getParameterCount() > 0) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持带参数注入的测试/生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName());
		}
	}

	private static String findUnsupportedAnnotationRecursive(AnnotatedElement element, Set<String> forbiddenNames) {
		Set<Class<? extends Annotation>> visited = new HashSet<>();
		Queue<Annotation> queue = new ArrayDeque<>(List.of(element.getAnnotations()));
		while (!queue.isEmpty()) {
			Annotation ann = queue.poll();
			Class<? extends Annotation> type = ann.annotationType();
			if (!visited.add(type) || type.getName().startsWith("java.lang.annotation.")) {
				continue;
			}
			if (forbiddenNames.contains(type.getName())) {
				return type.getSimpleName();
			}
			queue.addAll(List.of(type.getAnnotations()));
		}
		return null;
	}

	private static boolean hasMetaAnnotatedJUnitLifecycleOrTest(Method m) {
		Set<Class<? extends Annotation>> visited = new HashSet<>();
		Queue<Annotation> queue = new ArrayDeque<>();
		for (Annotation direct : m.getAnnotations()) {
			Class<? extends Annotation> type = direct.annotationType();
			if (visited.add(type) && !type.getName().startsWith("java.lang.annotation.")) {
				queue.addAll(List.of(type.getAnnotations()));
			}
		}
		while (!queue.isEmpty()) {
			Annotation ann = queue.poll();
			Class<? extends Annotation> type = ann.annotationType();
			if (!visited.add(type) || type.getName().startsWith("java.lang.annotation.")) {
				continue;
			}
			if (Test.class.equals(type)
					|| BeforeAll.class.equals(type)
					|| BeforeEach.class.equals(type)
					|| AfterEach.class.equals(type)
					|| AfterAll.class.equals(type)) {
				return true;
			}
			queue.addAll(List.of(type.getAnnotations()));
		}
		return false;
	}

	/**
	 * 仅识别顶层直接抛出的假设中止异常（与标准 JUnit 5 行为一致，避免业务异常包装了中止异常后被误跳过）。
	 */
	private static boolean isTestAbortedException(Throwable t) {
		return t != null && ABORTED_EXCEPTION_NAMES.contains(t.getClass().getName());
	}

	private static boolean isPerClassLifecycle(Class<?> testClass) {
		TestInstance ti = testClass.getAnnotation(TestInstance.class);
		return ti != null && ti.value() == TestInstance.Lifecycle.PER_CLASS;
	}

	private static Object instantiateTestClass(Class<?> testClass) throws Exception {
		Constructor<?> ctor = testClass.getDeclaredConstructor();
		ctor.setAccessible(true);
		return ctor.newInstance();
	}

	private static void invokeLifecycleOrTestMethod(Method method, Object target) throws Throwable {
		method.setAccessible(true);
		method.invoke(target);
	}

	private static List<Method> collectTestMethods(Class<?> testClass, Set<String> methodFilter) {
		List<Method> hierarchy = collectDeduplicatedDeclaredMethodsTopDown(testClass);
		List<Method> result = new ArrayList<>();
		for (Method m : hierarchy) {
			if (!m.isAnnotationPresent(Test.class) || m.isAnnotationPresent(Disabled.class)) {
				continue;
			}
			if (m.getParameterCount() != 0) {
				continue;
			}
			if (!methodFilter.isEmpty() && !methodFilter.contains(m.getName())) {
				continue;
			}
			result.add(m);
		}
		result.sort(Comparator.comparing(Method::getName));
		return result;
	}

	private static List<Method> collectAnnotatedMethods(
			Class<?> testClass,
			Class<? extends Annotation> annotationType,
			boolean parentFirst) {
		List<Method> hierarchy = collectDeduplicatedDeclaredMethodsTopDown(testClass);
		if (!parentFirst) {
			Collections.reverse(hierarchy);
		}
		List<Method> result = new ArrayList<>();
		for (Method m : hierarchy) {
			if (m.isAnnotationPresent(annotationType) && m.getParameterCount() == 0) {
				result.add(m);
			}
		}
		return result;
	}

	/**
	 * 严格遵循 JLS §8.4.8.1 自顶向下收集类继承链声明方法：
	 * <ul>
	 *   <li>{@code public}/{@code protected} 实例重写方法按签名去重保留最派生实现；</li>
	 *   <li>{@code private} 与 {@code static} 方法按声明类保留（避免子类同名 {@code static @BeforeAll/@AfterAll} 覆盖父类）；</li>
	 *   <li>package-private 方法按 {@code packageName + "#" + sig} 去重（同包重写去重，跨包不构成重写各自保留，P2-6）。</li>
	 * </ul>
	 */
	private static List<Method> collectDeduplicatedDeclaredMethodsTopDown(Class<?> leaf) {
		List<Class<?>> classes = new ArrayList<>();
		for (Class<?> c = leaf; c != null && c != Object.class; c = c.getSuperclass()) {
			classes.add(c);
		}
		Collections.reverse(classes);

		Map<String, Method> dedup = new LinkedHashMap<>();
		for (Class<?> c : classes) {
			Method[] declared = c.getDeclaredMethods();
			List<Method> sorted = new ArrayList<>(List.of(declared));
			sorted.sort(Comparator.comparing(Method::getName));
			for (Method m : sorted) {
				if (m.isBridge() || m.isSynthetic()) {
					continue;
				}
				String sig = m.getName() + Arrays.toString(m.getParameterTypes());
				int mod = m.getModifiers();
				String key;
				if (Modifier.isPrivate(mod) || Modifier.isStatic(mod)) {
					key = c.getName() + "#" + sig;
				} else if (!Modifier.isPublic(mod) && !Modifier.isProtected(mod)) {
					key = c.getPackageName() + "#" + sig;
				} else {
					key = sig;
					// T3-02: 同包父类 package-private 方法被子类提升为 public/protected 重写时，按 JLS §8.4.8.1 移除同包旧键防双跑
					dedup.remove(c.getPackageName() + "#" + sig);
				}
				dedup.put(key, m);
			}
		}
		return new ArrayList<>(dedup.values());
	}

	private static Throwable unwrapInvocationException(Throwable t) {
		Throwable cursor = t;
		while (cursor instanceof InvocationTargetException ite && ite.getTargetException() != null) {
			cursor = ite.getTargetException();
		}
		return cursor;
	}
}
