package cn.game.games.core.guard.mutation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内存热变异反证结构化报告与门禁裁决结果。
 * 支持输出面向双盲净室测试 Agent 的脱敏行为盲区报告（不含业务源码片段），防止源码同源污染。
 */
public final class MutationGateReport {

	/** 启用 TIMED_OUT 异常占比守卫的最小变异点基数，避免针对单点看门狗夹具（1~2 个变异点）误报。 */
	public static final int MIN_MUTANTS_FOR_TIMED_OUT_RATIO_GUARD = 3;

	private final String probeName;
	private final int baselineExecutedCases;
	private final long baselineDurationMillis;
	private final List<MutantOutcome> outcomes;
	private final int totalMutants;
	private final int killedCount;
	private final int timedOutCount;
	private final int survivedCount;
	private final int archGuardKilledCount;
	private final List<MutantOutcome> survivors;
	private final List<MutantOutcome> criticalSurvivors;
	private final double mutationScore;
	private final double minMutationScore;
	private final double timedOutRatio;
	private final double maxTimedOutRatio;
	private final boolean timedOutRatioOk;
	private final boolean enforceZeroCriticalSurvivors;
	private final boolean bytecodeRestoredCleanly;
	private final boolean gatePassed;

	/**
	 * 汇总构造变异门禁报告并执行守恒不变量（{@code INV-03}/{@code INV-04}）自检。
	 *
	 * @param config 门禁配置
	 * @param baselineExecutedCases 基线运行用例数
	 * @param baselineDurationMillis 基线耗时（毫秒）
	 * @param outcomes 全部变异点实测结果
	 * @param bytecodeRestoredCleanly 收尾字节码是否已 100% 恢复
	 */
	public MutationGateReport(
			MutationGateConfig config,
			int baselineExecutedCases,
			long baselineDurationMillis,
			List<MutantOutcome> outcomes,
			boolean bytecodeRestoredCleanly) {
		this.probeName = config.probe().getProbeName();
		this.baselineExecutedCases = baselineExecutedCases;
		this.baselineDurationMillis = baselineDurationMillis;
		this.outcomes = List.copyOf(outcomes);
		this.totalMutants = this.outcomes.size();

		int killed = 0;
		int timedOut = 0;
		int survived = 0;
		int archKills = 0;
		List<MutantOutcome> allSurvivors = new ArrayList<>();
		List<MutantOutcome> critSurvivors = new ArrayList<>();

		for (MutantOutcome o : this.outcomes) {
			switch (o.status()) {
				case KILLED -> {
					killed++;
					if (o.killedByArchGuard()) {
						archKills++;
					}
				}
				case TIMED_OUT -> timedOut++;
				case SURVIVED -> {
					survived++;
					allSurvivors.add(o);
					if (o.point().operator().isCritical()) {
						critSurvivors.add(o);
					}
				}
			}
		}

		if (killed + timedOut + survived != this.totalMutants) {
			throw new IllegalStateException("变异统计账本不守恒 (INV-03): total=" + this.totalMutants);
		}

		this.killedCount = killed;
		this.timedOutCount = timedOut;
		this.survivedCount = survived;
		this.archGuardKilledCount = archKills;
		this.survivors = List.copyOf(allSurvivors);
		this.criticalSurvivors = List.copyOf(critSurvivors);
		this.mutationScore = this.totalMutants == 0
				? 0.0
				: ((double) (killed + timedOut)) / ((double) this.totalMutants);
		this.minMutationScore = config.minMutationScore();
		this.timedOutRatio = this.totalMutants == 0
				? 0.0
				: ((double) timedOut) / ((double) this.totalMutants);
		this.maxTimedOutRatio = config.maxTimedOutRatio();
		this.timedOutRatioOk = this.totalMutants < MIN_MUTANTS_FOR_TIMED_OUT_RATIO_GUARD
				|| this.timedOutRatio <= this.maxTimedOutRatio + 1e-9;
		this.enforceZeroCriticalSurvivors = config.enforceZeroCriticalSurvivors();
		this.bytecodeRestoredCleanly = bytecodeRestoredCleanly;

		boolean nonZeroCheck = !config.failOnZeroMutants() || this.totalMutants > 0;
		boolean scoreOk = (this.totalMutants == 0 && !config.failOnZeroMutants())
				|| (this.mutationScore + 1e-9 >= this.minMutationScore);
		boolean criticalOk = !this.enforceZeroCriticalSurvivors || this.criticalSurvivors.isEmpty();
		this.gatePassed = bytecodeRestoredCleanly && nonZeroCheck && scoreOk && criticalOk && this.timedOutRatioOk;
	}

	public String getProbeName() {
		return probeName;
	}

	public int getBaselineExecutedCases() {
		return baselineExecutedCases;
	}

	public long getBaselineDurationMillis() {
		return baselineDurationMillis;
	}

	public List<MutantOutcome> getOutcomes() {
		return outcomes;
	}

	public int getTotalMutants() {
		return totalMutants;
	}

	public int getKilledCount() {
		return killedCount;
	}

	public int getTimedOutCount() {
		return timedOutCount;
	}

	public int getSurvivedCount() {
		return survivedCount;
	}

	public int getArchGuardKilledCount() {
		return archGuardKilledCount;
	}

	public List<MutantOutcome> getSurvivors() {
		return survivors;
	}

	public List<MutantOutcome> getCriticalSurvivors() {
		return criticalSurvivors;
	}

	public double getMutationScore() {
		return mutationScore;
	}

	public double getTimedOutRatio() {
		return timedOutRatio;
	}

	public double getMaxTimedOutRatio() {
		return maxTimedOutRatio;
	}

	public boolean isTimedOutRatioOk() {
		return timedOutRatioOk;
	}

	public boolean isBytecodeRestoredCleanly() {
		return bytecodeRestoredCleanly;
	}

	public boolean isGatePassed() {
		return gatePassed;
	}

	/**
	 * 断言变异反证门禁通过；若存在高危领域变异存活、超时占比异常或总杀死率未达标，立即抛出带脱敏盲区清单的 {@link AssertionError}。
	 */
	public void assertGatePassed() {
		if (!gatePassed) {
			throw new AssertionError(formatCleanRoomDiagnosticReport());
		}
	}

	/**
	 * 生成面向双盲净室测试补强的脱敏诊断报告（仅输出契约维度盲区指引，绝不打印业务实现源码文本）。
	 *
	 * @return 格式化的脱敏变异门禁报告
	 */
	public String formatCleanRoomDiagnosticReport() {
		StringBuilder sb = new StringBuilder();
		sb.append(String.format(
				Locale.ROOT,
				"[MUTATION_GATE_%s] probe=%s score=%.2f%% (required>=%.2f%%) total=%d killed=%d(archGuard=%d) timedOut=%d(%.2f%%%s%.2f%%) survived=%d(critical=%d) restored=%s",
				gatePassed ? "PASS" : "FAIL",
				probeName,
				mutationScore * 100.0,
				minMutationScore * 100.0,
				totalMutants,
				killedCount,
				archGuardKilledCount,
				timedOutCount,
				timedOutRatio * 100.0,
				timedOutRatioOk ? "<=" : ">",
				maxTimedOutRatio * 100.0,
				survivedCount,
				criticalSurvivors.size(),
				bytecodeRestoredCleanly));
		if (!timedOutRatioOk) {
			sb.append(String.format(
					Locale.ROOT,
					"\n  超时占比异常阻断：timedOut=%d/%d (%.2f%% > 上限 %.2f%%)，疑似 perMutantTimeoutMillis 过短或测试探针阻塞，拒绝按高分放行。",
					timedOutCount,
					totalMutants,
					timedOutRatio * 100.0,
					maxTimedOutRatio * 100.0));
		}
		if (!criticalSurvivors.isEmpty()) {
			sb.append("\n  高危游戏领域存活变异（CRITICAL，零容忍阻断）：");
			for (MutantOutcome o : criticalSurvivors) {
				sb.append("\n    - ").append(o.point().mutantId()).append(" -> ").append(o.point().blindSpotHint());
			}
		}
		for (MutantOutcome o : survivors) {
			if (!o.point().operator().isCritical()) {
				sb.append("\n    - ").append(o.point().mutantId()).append(" -> ").append(o.point().blindSpotHint());
			}
		}
		return sb.toString();
	}

	/**
	 * 导出结构化脱敏字典（供 JSON 落盘与脚本机检消费）。
	 *
	 * @return 脱敏摘要 Map
	 */
	public Map<String, Object> toCleanRoomSafeMap() {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("gatePassed", gatePassed);
		map.put("probeName", probeName);
		map.put("baselineExecutedCases", baselineExecutedCases);
		map.put("baselineDurationMillis", baselineDurationMillis);
		map.put("totalMutants", totalMutants);
		map.put("killedCount", killedCount);
		map.put("archGuardKilledCount", archGuardKilledCount);
		map.put("timedOutCount", timedOutCount);
		map.put("timedOutRatio", timedOutRatio);
		map.put("maxTimedOutRatio", maxTimedOutRatio);
		map.put("timedOutRatioOk", timedOutRatioOk);
		map.put("survivedCount", survivedCount);
		map.put("criticalSurvivorCount", criticalSurvivors.size());
		map.put("mutationScore", mutationScore);
		map.put("minMutationScore", minMutationScore);
		map.put("enforceZeroCriticalSurvivors", enforceZeroCriticalSurvivors);
		map.put("bytecodeRestoredCleanly", bytecodeRestoredCleanly);
		List<Map<String, Object>> blindSpots = new ArrayList<>();
		for (MutantOutcome survivor : survivors) {
			MutationPoint p = survivor.point();
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("mutantId", p.mutantId());
			item.put("targetClass", p.targetClassName());
			item.put("methodName", p.methodName());
			item.put("lineNumber", p.lineNumber());
			item.put("operator", p.operator().name());
			item.put("severity", p.operator().getSeverity().name());
			item.put("blindSpotHint", p.blindSpotHint());
			blindSpots.add(item);
		}
		map.put("survivingBlindSpots", blindSpots);
		return map;
	}
}
