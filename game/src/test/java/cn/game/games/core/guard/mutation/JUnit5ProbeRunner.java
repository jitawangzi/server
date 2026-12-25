package cn.game.games.core.guard.mutation;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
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
 * 支持标准 JUnit 5 生命周期（{@code @BeforeAll}/{@code @BeforeEach}/{@code @Test}/{@code @AfterEach}/{@code @AfterAll}）、
 * 首败快速短路（一旦某条测试杀死变异立即停止后续测试，极大缩短全类变异总耗时）以及 {@link ModuleAcceptanceEngine} 契约模式桥接。
 */
public final class JUnit5ProbeRunner {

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
					int ran = Math.max(1, report.getTotalCases());
					if (!report.isSuccess() || report.getFailedCases() > 0) {
						String failDetail = probeName + " failedCases=" + report.getFailedCases();
						return ProbeExecutionResult.failure(
								ran,
								failDetail,
								new AssertionError("模块验收套件断言失败: " + report.toMap()));
					}
					return ProbeExecutionResult.success(ran);
				} catch (Throwable t) {
					return ProbeExecutionResult.failure(1, probeName, unwrapInvocationException(t));
				}
			}
		};
	}

	/**
	 * 将多个验证探针串联为首败短路复合探针。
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
				}
				return ProbeExecutionResult.success(totalRan);
			}
		};
	}

	private static VerificationProbe.ProbeExecutionResult runSingleTestClass(Class<?> testClass, Set<String> methodFilter) {
		boolean perClassLifecycle = isPerClassLifecycle(testClass);
		List<Method> beforeAllMethods = collectAnnotatedMethods(testClass, BeforeAll.class, true);
		List<Method> beforeEachMethods = collectAnnotatedMethods(testClass, BeforeEach.class, true);
		List<Method> testMethods = collectTestMethods(testClass, methodFilter);
		List<Method> afterEachMethods = collectAnnotatedMethods(testClass, AfterEach.class, false);
		List<Method> afterAllMethods = collectAnnotatedMethods(testClass, AfterAll.class, false);

		if (testMethods.isEmpty()) {
			return VerificationProbe.ProbeExecutionResult.success(0);
		}

		Object sharedInstance = null;
		int executed = 0;
		try {
			if (perClassLifecycle) {
				sharedInstance = instantiateTestClass(testClass);
			}
			for (Method m : beforeAllMethods) {
				invokeLifecycleOrTestMethod(m, Modifier.isStatic(m.getModifiers()) ? null : sharedInstance);
			}

			for (Method testMethod : testMethods) {
				String caseLabel = testClass.getSimpleName() + "#" + testMethod.getName();
				Object instance = perClassLifecycle ? sharedInstance : instantiateTestClass(testClass);
				executed++;
				Throwable testFailure = null;
				try {
					for (Method bm : beforeEachMethods) {
						invokeLifecycleOrTestMethod(bm, instance);
					}
					invokeLifecycleOrTestMethod(testMethod, instance);
				} catch (Throwable t) {
					testFailure = unwrapInvocationException(t);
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
					return VerificationProbe.ProbeExecutionResult.failure(executed, caseLabel, testFailure);
				}
			}
			return VerificationProbe.ProbeExecutionResult.success(executed);
		} catch (Throwable lifecycleErr) {
			Throwable unwrapped = unwrapInvocationException(lifecycleErr);
			return VerificationProbe.ProbeExecutionResult.failure(
					Math.max(1, executed),
					testClass.getSimpleName() + "#<lifecycle>",
					unwrapped);
		} finally {
			for (Method aam : afterAllMethods) {
				try {
					invokeLifecycleOrTestMethod(aam, Modifier.isStatic(aam.getModifiers()) ? null : sharedInstance);
				} catch (Throwable ignoredAfterAll) {
					// AfterAll 清理异常在首败短路返回时不再覆盖主断言结论
				}
			}
		}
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
		List<Method> hierarchy = collectAllDeclaredMethodsTopDown(testClass);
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
			Class<? extends java.lang.annotation.Annotation> annotationType,
			boolean parentFirst) {
		List<Method> hierarchy = collectAllDeclaredMethodsTopDown(testClass);
		if (!parentFirst) {
			java.util.Collections.reverse(hierarchy);
		}
		List<Method> result = new ArrayList<>();
		for (Method m : hierarchy) {
			if (m.isAnnotationPresent(annotationType) && m.getParameterCount() == 0) {
				result.add(m);
			}
		}
		return result;
	}

	private static List<Method> collectAllDeclaredMethodsTopDown(Class<?> leaf) {
		List<Class<?>> classes = new ArrayList<>();
		for (Class<?> c = leaf; c != null && c != Object.class; c = c.getSuperclass()) {
			classes.add(c);
		}
		java.util.Collections.reverse(classes);
		List<Method> all = new ArrayList<>();
		for (Class<?> c : classes) {
			Method[] declared = c.getDeclaredMethods();
			List<Method> sorted = new ArrayList<>(List.of(declared));
			sorted.sort(Comparator.comparing(Method::getName));
			all.addAll(sorted);
		}
		return all;
	}

	private static Throwable unwrapInvocationException(Throwable t) {
		Throwable cursor = t;
		while (cursor instanceof InvocationTargetException ite && ite.getTargetException() != null) {
			cursor = ite.getTargetException();
		}
		return cursor;
	}
}
