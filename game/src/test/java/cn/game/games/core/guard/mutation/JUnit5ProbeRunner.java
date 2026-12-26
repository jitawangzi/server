package cn.game.games.core.guard.mutation;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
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
 *   <li>支持标准非 private 无参 {@code @Test} 及完整生命周期（{@code @BeforeAll}/{@code @BeforeEach}/{@code @AfterEach}/{@code @AfterAll}）；</li>
 *   <li>按方法签名去重继承重写方法（保留最派生实现），避免父子类同名方法双跑；</li>
 *   <li>遇到 {@code @ParameterizedTest}/{@code @RepeatedTest}/{@code @TestFactory}/{@code @Nested}（含父类与深层嵌套）、
 *       接口默认 {@code @Test}/生命周期方法、带参 {@code @Test}/生命周期方法或 {@code private} 测试/生命周期方法时立即快速失败，绝不静默丢弃用例；</li>
 *   <li>在多类、方法过滤或 {@link #composite(List)} 场景下，任一非禁用测试类无匹配方法或任一子探针执行 0 用例时立即报错，防止被其他探针掩盖；</li>
 *   <li>仅将顶层直接抛出的 {@code TestAbortedException} 记为跳过（不误判业务异常链内嵌套）；{@code @AfterAll} 抛出异常时在无主失败场景下显式返回失败。</li>
 * </ul>
 * </p>
 */
public final class JUnit5ProbeRunner {

	/** 当前轻量执行器不支持的高级 JUnit 5 注解类名集合（遇到即快速失败，防止静默漏跑） */
	private static final Set<String> UNSUPPORTED_JUNIT_ANNOTATIONS = Set.of(
			"org.junit.jupiter.params.ParameterizedTest",
			"org.junit.jupiter.api.RepeatedTest",
			"org.junit.jupiter.api.TestFactory",
			"org.junit.jupiter.api.TestTemplate",
			"org.junit.jupiter.api.Nested");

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
						continue;
					}
					ProbeExecutionResult single = runSingleTestClass(testClass, methodFilter);
					totalExecuted += single.executedCases();
					if (!single.passed()) {
						return ProbeExecutionResult.failure(
								totalExecuted,
								single.failingCaseName(),
								single.failureThrowable());
					}
				}
				return ProbeExecutionResult.success(totalExecuted);
			}
		};
	}

	/**
	 * 基于本服进程内双轨验收引擎（{@link ModuleAcceptanceEngine}）创建模块契约探针。
	 * 直接透传真实执行用例数 {@code report.getTotalCases()}，防止 0 用例套件绕过 {@code ZERO_TESTS_EXECUTED} 门禁。
	 *
	 * @param moduleId 模块十六进制协议号（如 {@code 0x15} 商店、{@code 0x0b} 道具）
	 * @param runMode 验收轨道模式（默认推荐 {@link AcceptanceRunMode#CONTRACT} 或 {@link AcceptanceRunMode#ALL}）
	 * @param maxMatrixRows 配表矩阵扫描最大行数预算
	 * @return 模块验收验证探针
	 */
	public static VerificationProbe forModuleAcceptanceSuite(
			int moduleId,
			AcceptanceRunMode runMode,
			int maxMatrixRows) {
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
							.runSuite(moduleId, effectiveMode, "", Math.max(1, maxMatrixRows), false);
					int ran = report.getTotalCases();
					if (!report.isSuccess() || report.getFailedCases() > 0) {
						String failDetail = probeName + " failedCases=" + report.getFailedCases();
						return ProbeExecutionResult.failure(
								ran,
								failDetail,
								new AssertionError("模块验收套件断言失败: " + report.toMap()));
					}
					return ProbeExecutionResult.success(ran);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(0, probeName, unwrapInvocationException(t));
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
					if (res.executedCases() <= 0) {
						throw new IllegalStateException(
								"EMPTY_SUB_PROBE_EXECUTED: 复合探针中的子探针 " + probe.getProbeName() + " 实际执行用例数为 0，拒绝被其他探针掩盖");
					}
				}
				return ProbeExecutionResult.success(totalRan);
			}
		};
	}

	private static VerificationProbe.ProbeExecutionResult runSingleTestClass(Class<?> testClass, Set<String> methodFilter) {
		rejectUnsupportedJUnitConstructs(testClass);

		boolean perClassLifecycle = isPerClassLifecycle(testClass);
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
					}
				} finally {
					for (Method am : afterEachMethods) {
						try {
							invokeLifecycleOrTestMethod(am, instance);
						} catch (Throwable afterErr) {
							Throwable unwrapped = unwrapInvocationException(afterErr);
							if (testFailure == null) {
								testFailure = unwrapped;
							} else {
								testFailure.addSuppressed(unwrapped);
							}
						}
					}
				}
				if (testFailure != null) {
					primaryFailure = testFailure;
					primaryFailLabel = caseLabel;
					break;
				}
			}
		} catch (Throwable lifecycleErr) {
			primaryFailure = unwrapInvocationException(lifecycleErr);
			primaryFailLabel = testClass.getSimpleName() + "#<lifecycle>";
		} finally {
			if (beforeAllCompleted) {
				for (Method aam : afterAllMethods) {
					try {
						invokeLifecycleOrTestMethod(aam, Modifier.isStatic(aam.getModifiers()) ? null : sharedInstance);
					} catch (Throwable afterAllErr) {
						Throwable unwrapped = unwrapInvocationException(afterAllErr);
						if (primaryFailure == null) {
							primaryFailure = unwrapped;
							primaryFailLabel = testClass.getSimpleName() + "#@AfterAll";
						} else {
							primaryFailure.addSuppressed(unwrapped);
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
	 * 递归检查整个继承链（含父类、深层嵌套类与全部实现接口）上不支持的 JUnit 5 语法、带参测试/生命周期方法与 private 测试/生命周期方法，
	 * 遇不支持特性立即 Fail-Fast 报错，杜绝静默丢弃用例或与标准 JUnit 5 语义不一致。
	 */
	private static void rejectUnsupportedJUnitConstructs(Class<?> testClass) {
		Set<Class<?>> visitedNested = new HashSet<>();
		Set<Class<?>> visitedInterfaces = new HashSet<>();
		Queue<Class<?>> interfaceQueue = new ArrayDeque<>();

		for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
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
				checkUnsupportedMethodConstructs(c, m, false);
			}
		}

		while (!interfaceQueue.isEmpty()) {
			Class<?> iface = interfaceQueue.poll();
			for (Class<?> superIface : iface.getInterfaces()) {
				if (visitedInterfaces.add(superIface)) {
					interfaceQueue.add(superIface);
				}
			}
			for (Method m : iface.getDeclaredMethods()) {
				if (m.isBridge() || m.isSynthetic() || m.isAnnotationPresent(Disabled.class)) {
					continue;
				}
				checkUnsupportedMethodConstructs(iface, m, true);
			}
		}
	}

	private static void rejectNestedClassesRecursively(Class<?> owner, Set<Class<?>> visited) {
		for (Class<?> nested : owner.getDeclaredClasses()) {
			if (!visited.add(nested)) {
				continue;
			}
			for (Annotation ann : nested.getAnnotations()) {
				if (UNSUPPORTED_JUNIT_ANNOTATIONS.contains(ann.annotationType().getName())) {
					throw new UnsupportedOperationException(
							"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持 @Nested 嵌套测试类 "
									+ nested.getName() + "，请拆分为独立顶层无参 @Test 测试类");
				}
			}
			rejectNestedClassesRecursively(nested, visited);
		}
	}

	private static void checkUnsupportedMethodConstructs(Class<?> owner, Method m, boolean fromInterface) {
		for (Annotation ann : m.getAnnotations()) {
			String annName = ann.annotationType().getName();
			if (UNSUPPORTED_JUNIT_ANNOTATIONS.contains(annName)) {
				throw new UnsupportedOperationException(
						"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持 @"
								+ ann.annotationType().getSimpleName() + " 方法 "
								+ owner.getSimpleName() + "#" + m.getName() + "，请改写为无参 @Test 方法");
			}
		}
		boolean isTestOrLifecycle = m.isAnnotationPresent(Test.class)
				|| m.isAnnotationPresent(BeforeAll.class)
				|| m.isAnnotationPresent(BeforeEach.class)
				|| m.isAnnotationPresent(AfterEach.class)
				|| m.isAnnotationPresent(AfterAll.class);
		if (!isTestOrLifecycle) {
			return;
		}
		if (fromInterface) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持接口默认/静态测试或生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName() + "，请声明在测试类继承链中");
		}
		if (Modifier.isPrivate(m.getModifiers())) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: 标准 JUnit 5 会忽略 private 测试或生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName() + "，请改为 package-private 或 public");
		}
		if (m.getParameterCount() > 0) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_JUNIT5_CONSTRUCT: JUnit5ProbeRunner 暂不支持带参数注入的测试/生命周期方法 "
							+ owner.getSimpleName() + "#" + m.getName());
		}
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
	 * 自顶向下收集类继承链声明方法，并按非 private 方法签名 {@code (name, parameterTypes)} 去重保留最派生重写实现，
	 * 彻底避免子类重写 {@code @Test}/{@code @BeforeEach}/{@code @AfterEach} 后父子重复执行。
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
				String key = Modifier.isPrivate(m.getModifiers())
						? (c.getName() + "#" + sig)
						: sig;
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
