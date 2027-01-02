package cn.game.games.net.game.gm.acceptance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模块验收汇总报告对象
 *
 * @author shuyongqiang
 */
public class ModuleAcceptanceReport {

    private final int moduleId;
    private final String moduleKey;
    private final String title;
    private final AcceptanceRunMode mode;
    private final int totalCases;
    private final int passedCases;
    private final int failedCases;
    private final int provisionFailures;
    private final int fixtureDefects;
    private final int sutFailures;
    private final int assertionFailures;
    private final long elapsedMs;
    private final List<Map<String, Object>> branchCoverage;
    private final List<Map<String, Object>> failedItems;
    private final List<String> warnings;
    private final List<AcceptanceCaseResult> results;
    private final Map<String, Object> clusterTopology;

    public ModuleAcceptanceReport(int moduleId, String moduleKey, String title,
            AcceptanceRunMode mode, int totalCases, int passedCases, int failedCases,
            int provisionFailures, int fixtureDefects, int sutFailures, int assertionFailures,
            long elapsedMs, List<Map<String, Object>> branchCoverage,
            List<Map<String, Object>> failedItems, List<String> warnings) {
        this(moduleId, moduleKey, title, mode, totalCases, passedCases, failedCases,
                provisionFailures, fixtureDefects, sutFailures, assertionFailures, elapsedMs,
                branchCoverage, failedItems, warnings, Collections.emptyList(), Collections.emptyMap());
    }

    public ModuleAcceptanceReport(int moduleId, String moduleKey, String title,
            AcceptanceRunMode mode, int totalCases, int passedCases, int failedCases,
            int provisionFailures, int fixtureDefects, int sutFailures, int assertionFailures,
            long elapsedMs, List<Map<String, Object>> branchCoverage,
            List<Map<String, Object>> failedItems, List<String> warnings,
            List<AcceptanceCaseResult> results) {
        this(moduleId, moduleKey, title, mode, totalCases, passedCases, failedCases,
                provisionFailures, fixtureDefects, sutFailures, assertionFailures, elapsedMs,
                branchCoverage, failedItems, warnings, results, Collections.emptyMap());
    }

    public ModuleAcceptanceReport(int moduleId, String moduleKey, String title,
            AcceptanceRunMode mode, int totalCases, int passedCases, int failedCases,
            int provisionFailures, int fixtureDefects, int sutFailures, int assertionFailures,
            long elapsedMs, List<Map<String, Object>> branchCoverage,
            List<Map<String, Object>> failedItems, List<String> warnings,
            List<AcceptanceCaseResult> results, Map<String, Object> clusterTopology) {
        this.moduleId = moduleId;
        this.moduleKey = moduleKey == null ? "" : moduleKey;
        this.title = title == null ? "" : title;
        this.mode = mode == null ? AcceptanceRunMode.ALL : mode;
        this.totalCases = totalCases;
        this.passedCases = passedCases;
        this.failedCases = failedCases;
        this.provisionFailures = provisionFailures;
        this.fixtureDefects = fixtureDefects;
        this.sutFailures = sutFailures;
        this.assertionFailures = assertionFailures;
        this.elapsedMs = elapsedMs;
        this.branchCoverage = branchCoverage == null ? new ArrayList<>() : new ArrayList<>(branchCoverage);
        this.failedItems = failedItems == null ? new ArrayList<>() : new ArrayList<>(failedItems);
        this.warnings = warnings == null ? new ArrayList<>() : new ArrayList<>(warnings);
        this.results = results == null ? new ArrayList<>() : new ArrayList<>(results);
        this.clusterTopology = clusterTopology == null ? new LinkedHashMap<>() : new LinkedHashMap<>(clusterTopology);
    }

    public int getModuleId() {
        return moduleId;
    }

    public String getModuleKey() {
        return moduleKey;
    }

    public String getTitle() {
        return title;
    }

    public AcceptanceRunMode getMode() {
        return mode;
    }

    public int getTotalCases() {
        return totalCases;
    }

    public int getPassedCases() {
        return passedCases;
    }

    public int getFailedCases() {
        return failedCases;
    }

    public int getProvisionFailures() {
        return provisionFailures;
    }

    public int getFixtureDefects() {
        return fixtureDefects;
    }

    public int getSutFailures() {
        return sutFailures;
    }

    public int getAssertionFailures() {
        return assertionFailures;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public List<Map<String, Object>> getBranchCoverage() {
        return branchCoverage;
    }

    public List<Map<String, Object>> getFailedItems() {
        return failedItems;
    }

    public List<String> getWarnings() {
        return warnings;
    }

    public List<AcceptanceCaseResult> getResults() {
        return results;
    }

    public Map<String, Object> getClusterTopology() {
        return clusterTopology;
    }

    /**
     * 判断本轮验收是否完全成功（用例数大于0且无失败用例，保持既有宽容口径向后兼容）。
     *
     * @return true表示全部通过
     */
    public boolean isSuccess() {
        return totalCases > 0 && failedCases == 0;
    }

    /**
     * 判断本轮验收报告中是否存在未覆盖的多态分支（{@code UNCOVERED_BRANCH} 告警或 {@code branchCoverage} 中存在未命中分支）。
     *
     * @return true表示存在未覆盖分支
     */
    public boolean hasUncoveredBranches() {
        for (String warning : warnings) {
            if (warning != null && warning.contains("UNCOVERED_BRANCH")) {
                return true;
            }
        }
        for (Map<String, Object> item : branchCoverage) {
            if (item == null) {
                continue;
            }
            Object covered = item.get("covered");
            if (Boolean.FALSE.equals(covered)) {
                return true;
            }
            Object hitCount = item.get("hitCount");
            if (hitCount instanceof Number num && num.intValue() <= 0) {
                return true;
            }
            Object total = item.get("total");
            if (total instanceof Number num && num.intValue() <= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断本轮配表矩阵扫描是否未执行任何矩阵行（{@code MATRIX_EMPTY}）。
     *
     * @return true表示矩阵扫描为空
     */
    public boolean isMatrixEmpty() {
        for (String warning : warnings) {
            if (warning != null && warning.contains("MATRIX_EMPTY")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断本轮全量配表矩阵扫描是否因预算上限触发了截断（{@code MATRIX_TRUNCATED}）。
     *
     * @return true表示矩阵扫描发生过截断
     */
    public boolean isMatrixTruncated() {
        for (String warning : warnings) {
            if (warning != null && warning.contains("MATRIX_TRUNCATED")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 严格 CI 验收裁决：在 {@link #isSuccess()} 基础上，对含矩阵扫描的模式（{@code ALL} / {@code MATRIX_SCAN}）
     * 强制要求零未覆盖分支、零空矩阵（{@code MATRIX_EMPTY}），且在未显式放行预算截断时拦截 {@code MATRIX_TRUNCATED}；
     * 纯 {@code CONTRACT} 模式不因未跑矩阵扫描而误判严格失败。
     *
     * @param allowMatrixTruncation 是否显式允许已声明预算上限的矩阵截断告警
     * @return true表示严格验收通过
     */
    public boolean isStrictSuccess(boolean allowMatrixTruncation) {
        if (mode == AcceptanceRunMode.CONTRACT) {
            return isSuccess();
        }
        return isSuccess() && !hasUncoveredBranches() && !isMatrixEmpty() && (allowMatrixTruncation || !isMatrixTruncated());
    }

    /**
     * 严格 CI 验收裁决（同时拒绝 {@code UNCOVERED_BRANCH}、{@code MATRIX_EMPTY} 与 {@code MATRIX_TRUNCATED}）。
     *
     * @return true表示严格验收通过
     */
    public boolean isStrictSuccess() {
        return isStrictSuccess(false);
    }

    /**
     * 输出结构化报告 Map，保证所有集合均为 List 结构，不暴露未定义裸 Map
     *
     * @return 结构化报告字典
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", isSuccess());
        map.put("strictSuccess", isStrictSuccess());
        map.put("hasUncoveredBranches", hasUncoveredBranches());
        map.put("matrixEmpty", isMatrixEmpty());
        map.put("matrixTruncated", isMatrixTruncated());
        map.put("moduleId", moduleId);
        map.put("moduleKey", moduleKey);
        map.put("title", title);
        map.put("mode", mode.name());
        map.put("totalCases", totalCases);
        map.put("passedCases", passedCases);
        map.put("failedCases", failedCases);
        map.put("elapsedMs", elapsedMs);

        Map<String, Object> statusCounts = new LinkedHashMap<>();
        statusCounts.put("passed", passedCases);
        statusCounts.put("provisionFailed", provisionFailures);
        statusCounts.put("fixtureDefect", fixtureDefects);
        statusCounts.put("sutFailure", sutFailures);
        statusCounts.put("assertionFailed", assertionFailures);
        map.put("statusCounts", statusCounts);

        map.put("branchCoverage", branchCoverage);
        map.put("failedItems", failedItems);
        map.put("warnings", warnings);
        if (!clusterTopology.isEmpty()) {
            map.put("clusterTopology", clusterTopology);
        }
        return map;
    }
}
