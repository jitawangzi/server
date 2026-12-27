package cn.game.games.core.guard.stateful;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 四阶段确定性自动路径坍缩器（Delta-Debugging Sequence Shrinker）。
 * 将 30~50 步随机状态机失败序列自动压缩为最短 2~5 步确定性必现反例：
 * <ol>
 *   <li>前缀截断：移除故障点之后的所有冗余动作；</li>
 *   <li>Delta-Debugging ({@code ddmin}) 分块删除：二分分块删除无关片段；</li>
 *   <li>逆向逐项精简：自后向前尝试删除每一个剩余单步直至不动点；</li>
 *   <li>动作参数坍缩：尝试 {@link StatefulAction#shrinkCandidates()} 中更简化的参数组合。</li>
 * </ol>
 * 每次候选序列均在全新干净的 {@code (SUT, MODEL)} 环境中重放确认，严格受 {@code maxShrinkAttempts} 预算约束。
 *
 * @author shuyongqiang
 */
public final class SequenceShrinker {

    /**
     * 单次候选序列重放评估结果。
     */
    public static final class ReplayResult {
        private final boolean failed;
        private final StatefulFailureReport.FailurePhase failurePhase;
        private final String failureKey;
        private final String failureMessage;
        private final List<RecordedStep> recordedSteps;
        private final Throwable rootCause;
        /** 候选动作序列中实际触发失败的 0-based 下标（-1 表示尚未进入步骤执行或调用方未提供下标） */
        private final int lastCandidateIndex;

        private ReplayResult(boolean failed, StatefulFailureReport.FailurePhase failurePhase, String failureKey,
                             String failureMessage, List<RecordedStep> recordedSteps, Throwable rootCause,
                             int lastCandidateIndex) {
            this.failed = failed;
            this.failurePhase = failurePhase;
            this.failureKey = failureKey;
            this.failureMessage = failureMessage;
            this.recordedSteps = recordedSteps;
            this.rootCause = rootCause;
            this.lastCandidateIndex = lastCandidateIndex;
        }

        public static ReplayResult passed(List<RecordedStep> recordedSteps) {
            return new ReplayResult(false, null, null, "", recordedSteps, null, -1);
        }

        public static ReplayResult failed(StatefulFailureReport.FailurePhase failurePhase, String failureKey,
                                          String failureMessage, List<RecordedStep> recordedSteps, Throwable rootCause) {
            return new ReplayResult(true, failurePhase, failureKey, failureMessage, recordedSteps, rootCause, -1);
        }

        public static ReplayResult failed(StatefulFailureReport.FailurePhase failurePhase, String failureKey,
                                          String failureMessage, List<RecordedStep> recordedSteps, Throwable rootCause,
                                          int lastCandidateIndex) {
            return new ReplayResult(true, failurePhase, failureKey, failureMessage, recordedSteps, rootCause, lastCandidateIndex);
        }

        public ReplayResult withLastCandidateIndex(int index) {
            return new ReplayResult(failed, failurePhase, failureKey, failureMessage, recordedSteps, rootCause, index);
        }

        public boolean isFailed() {
            return failed;
        }

        public StatefulFailureReport.FailurePhase getFailurePhase() {
            return failurePhase;
        }

        public String getFailureKey() {
            return failureKey;
        }

        public String getFailureMessage() {
            return failureMessage;
        }

        public List<RecordedStep> getRecordedSteps() {
            return recordedSteps;
        }

        public Throwable getRootCause() {
            return rootCause;
        }

        public int getLastCandidateIndex() {
            return lastCandidateIndex;
        }

        /**
         * 判断候选失败是否与原始故障属于同一等价类，避免坍缩期间漂移到无关异常。
         *
         * @param baseline 原始失败结果
         * @return true 表示属于同一等价故障
         */
        public boolean matchesFailureClass(ReplayResult baseline) {
            if (!this.failed || baseline == null || !baseline.failed) {
                return false;
            }
            if (this.failurePhase != baseline.failurePhase) {
                return false;
            }
            if (!Objects.equals(this.failureKey, baseline.failureKey)) {
                return false;
            }
            if (this.failurePhase == StatefulFailureReport.FailurePhase.SUT_EXECUTION) {
                Class<?> thisCauseClass = this.rootCause != null ? this.rootCause.getClass() : null;
                Class<?> baseCauseClass = baseline.rootCause != null ? baseline.rootCause.getClass() : null;
                if (!Objects.equals(thisCauseClass, baseCauseClass)) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * 候选序列全新重放评估函数。
     *
     * @param <S> 被测系统上下文类型
     * @param <M> 影子模型类型
     */
    @FunctionalInterface
    public interface CandidateEvaluator<S, M> {
        ReplayResult evaluate(List<StatefulAction<S, M>> candidateActions);
    }

    /**
     * 路径坍缩最终产物。
     *
     * @param <S> 被测系统上下文类型
     * @param <M> 影子模型类型
     */
    public static final class ShrinkResult<S, M> {
        private final List<StatefulAction<S, M>> minimalActions;
        private final ReplayResult confirmedFailure;
        private final int evaluations;

        public ShrinkResult(List<StatefulAction<S, M>> minimalActions, ReplayResult confirmedFailure, int evaluations) {
            this.minimalActions = minimalActions;
            this.confirmedFailure = confirmedFailure;
            this.evaluations = evaluations;
        }

        public List<StatefulAction<S, M>> getMinimalActions() {
            return minimalActions;
        }

        public ReplayResult getConfirmedFailure() {
            return confirmedFailure;
        }

        public int getEvaluations() {
            return evaluations;
        }
    }

    private SequenceShrinker() {
    }

    /**
     * 对触发失败的动作前缀执行有界确定性路径坍缩。
     *
     * @param failingPrefix 原始触发失败的动作前缀（最后一个元素即为故障触发步）
     * @param initialFailure 原始失败结果
     * @param maxAttempts 最大重放评估次数预算
     * @param evaluator 干净环境重放评估器
     * @param <S> 被测系统上下文类型
     * @param <M> 影子模型类型
     * @return 经过真实重放确认的最短反例序列与诊断结果
     */
    public static <S, M> ShrinkResult<S, M> shrink(List<StatefulAction<S, M>> failingPrefix,
                                                    ReplayResult initialFailure,
                                                    int maxAttempts,
                                                    CandidateEvaluator<S, M> evaluator) {
        Objects.requireNonNull(failingPrefix, "failingPrefix");
        Objects.requireNonNull(initialFailure, "initialFailure");
        Objects.requireNonNull(evaluator, "evaluator");

        List<StatefulAction<S, M>> bestActions = new ArrayList<>(failingPrefix);
        ReplayResult bestFailure = initialFailure;
        int evaluations = 0;

        if (maxAttempts <= 0 || bestActions.isEmpty()) {
            return new ShrinkResult<>(bestActions, bestFailure, evaluations);
        }

        // 阶段 1：确认完整前缀本身可干净重放（按实际候选动作下标修剪尾巴，严禁用 recordedSteps.size() 避免 SKIPPED 误切失败步）
        if (evaluations < maxAttempts) {
            ReplayResult replayed = evaluator.evaluate(bestActions);
            evaluations++;
            if (replayed.matchesFailureClass(initialFailure)) {
                bestFailure = replayed;
                bestActions = trimToActualSteps(bestActions, replayed);
            } else {
                // 若非确定性无法在干净态重现，保留原始失败现场不强行裁剪
                return new ShrinkResult<>(bestActions, bestFailure, evaluations);
            }
        }

        // 阶段 2：Delta-Debugging (ddmin) 分块删除
        int granularity = 2;
        while (bestActions.size() > 1 && evaluations < maxAttempts) {
            int n = bestActions.size();
            int chunkSize = Math.max(1, (n + granularity - 1) / granularity);
            boolean reduced = false;

            // 先尝试仅保留单个分块（快速大幅收缩）
            for (int start = 0; start < n && evaluations < maxAttempts; start += chunkSize) {
                int end = Math.min(n, start + chunkSize);
                if (end - start == n) {
                    continue;
                }
                List<StatefulAction<S, M>> slice = new ArrayList<>(bestActions.subList(start, end));
                ReplayResult r = evaluator.evaluate(slice);
                evaluations++;
                if (r.matchesFailureClass(initialFailure)) {
                    bestActions = trimToActualSteps(slice, r);
                    bestFailure = r;
                    granularity = 2;
                    reduced = true;
                    break;
                }
            }
            if (reduced) {
                continue;
            }

            // 再尝试删除单个分块（保留补集）
            for (int start = 0; start < n && evaluations < maxAttempts; start += chunkSize) {
                int end = Math.min(n, start + chunkSize);
                if (start == 0 && end == n) {
                    continue;
                }
                List<StatefulAction<S, M>> complement = new ArrayList<>(n - (end - start));
                complement.addAll(bestActions.subList(0, start));
                complement.addAll(bestActions.subList(end, n));
                if (complement.isEmpty()) {
                    continue;
                }
                ReplayResult r = evaluator.evaluate(complement);
                evaluations++;
                if (r.matchesFailureClass(initialFailure)) {
                    bestActions = trimToActualSteps(complement, r);
                    bestFailure = r;
                    granularity = Math.max(2, granularity - 1);
                    reduced = true;
                    break;
                }
            }
            if (reduced) {
                continue;
            }

            if (granularity >= n) {
                break;
            }
            granularity = Math.min(n, granularity * 2);
        }

        // 阶段 3：逆向逐项精简直至不动点
        boolean improved = true;
        while (improved && bestActions.size() > 1 && evaluations < maxAttempts) {
            improved = false;
            for (int i = bestActions.size() - 1; i >= 0 && evaluations < maxAttempts; i--) {
                List<StatefulAction<S, M>> withoutOne = new ArrayList<>(bestActions.size() - 1);
                withoutOne.addAll(bestActions.subList(0, i));
                withoutOne.addAll(bestActions.subList(i + 1, bestActions.size()));
                if (withoutOne.isEmpty()) {
                    continue;
                }
                ReplayResult r = evaluator.evaluate(withoutOne);
                evaluations++;
                if (r.matchesFailureClass(initialFailure)) {
                    bestActions = trimToActualSteps(withoutOne, r);
                    bestFailure = r;
                    improved = true;
                    break;
                }
            }
        }

        // 阶段 4：动作参数坍缩（如将购买数量 50 收缩为 1）
        for (int i = 0; i < bestActions.size() && evaluations < maxAttempts; i++) {
            StatefulAction<S, M> current = bestActions.get(i);
            List<StatefulAction<S, M>> simplerCandidates = current.shrinkCandidates();
            if (simplerCandidates == null || simplerCandidates.isEmpty()) {
                continue;
            }
            for (StatefulAction<S, M> simpler : simplerCandidates) {
                if (evaluations >= maxAttempts) {
                    break;
                }
                if (simpler == null) {
                    continue;
                }
                List<StatefulAction<S, M>> mutated = new ArrayList<>(bestActions);
                mutated.set(i, simpler);
                ReplayResult r = evaluator.evaluate(mutated);
                evaluations++;
                if (r.matchesFailureClass(initialFailure)) {
                    bestActions = trimToActualSteps(mutated, r);
                    bestFailure = r;
                    break;
                }
            }
        }

        return new ShrinkResult<>(bestActions, bestFailure, evaluations);
    }

    private static <S, M> List<StatefulAction<S, M>> trimToActualSteps(List<StatefulAction<S, M>> candidate, ReplayResult r) {
        int lastIdx = r.getLastCandidateIndex();
        if (lastIdx >= 0 && lastIdx + 1 < candidate.size()) {
            return new ArrayList<>(candidate.subList(0, lastIdx + 1));
        }
        return candidate;
    }
}
