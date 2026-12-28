package cn.game.games.core.guard.stateful;

import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 有状态属性测试失败与路径坍缩（Shrink）反例报告。
 * 包含 64 位精确重放种子、原始步数、坍缩后最短步数、故障阶段与逐步骤重放清单。
 *
 * @author shuyongqiang
 */
public final class StatefulFailureReport {

    /** 故障捕获阶段分类 */
    public enum FailurePhase {
        /** 业务或恶魔动作在真实系统执行期抛出非预期异常 */
        SUT_EXECUTION,
        /** 单步返回错误码或结果与影子模型预期不一致 */
        OUTCOME_MISMATCH,
        /** 真实系统状态快照与影子模型状态快照不一致（Differential Oracle 偏差） */
        STATE_PARITY,
        /** 全局业务守恒不变量（INV-*）被破坏 */
        INVARIANT_VIOLATION,
        /** 触发第一阶段 ArchitectureInvariantError（串行域越界/持久化漏存/奖励账本不守恒） */
        ARCH_GUARD_ERROR,
        /** 试验结束强制冷重载后状态与影子模型不一致 */
        FINAL_COLD_RELOAD
    }

    private final long masterSeed;
    private final long failingTrialSeed;
    private final int failingTrialIndex;
    private final int originalStepCount;
    private final int shrunkStepCount;
    private final int shrinkEvaluations;
    private final FailurePhase failurePhase;
    private final String failureKey;
    private final String failureMessage;
    private final List<RecordedStep> minimalSteps;
    private final Throwable rootCause;
    private final long baseClockEpochMillis;
    private final String zoneId;
    private final int maxSteps;
    private final int maxShrinkAttempts;

    public StatefulFailureReport(long masterSeed, long failingTrialSeed, int failingTrialIndex,
                                 int originalStepCount, int shrunkStepCount, int shrinkEvaluations,
                                 FailurePhase failurePhase, String failureKey, String failureMessage,
                                 List<RecordedStep> minimalSteps, Throwable rootCause) {
        this(masterSeed, failingTrialSeed, failingTrialIndex, originalStepCount, shrunkStepCount, shrinkEvaluations,
                failurePhase, failureKey, failureMessage, minimalSteps, rootCause,
                StatefulRunConfig.DEFAULT_BASE_CLOCK_EPOCH_MILLIS, ZoneId.systemDefault().getId(),
                StatefulRunConfig.DEFAULT_MAX_STEPS, StatefulRunConfig.DEFAULT_MAX_SHRINK_ATTEMPTS);
    }

    public StatefulFailureReport(long masterSeed, long failingTrialSeed, int failingTrialIndex,
                                 int originalStepCount, int shrunkStepCount, int shrinkEvaluations,
                                 FailurePhase failurePhase, String failureKey, String failureMessage,
                                 List<RecordedStep> minimalSteps, Throwable rootCause,
                                 long baseClockEpochMillis, String zoneId) {
        this(masterSeed, failingTrialSeed, failingTrialIndex, originalStepCount, shrunkStepCount, shrinkEvaluations,
                failurePhase, failureKey, failureMessage, minimalSteps, rootCause,
                baseClockEpochMillis, zoneId,
                StatefulRunConfig.DEFAULT_MAX_STEPS, StatefulRunConfig.DEFAULT_MAX_SHRINK_ATTEMPTS);
    }

    public StatefulFailureReport(long masterSeed, long failingTrialSeed, int failingTrialIndex,
                                 int originalStepCount, int shrunkStepCount, int shrinkEvaluations,
                                 FailurePhase failurePhase, String failureKey, String failureMessage,
                                 List<RecordedStep> minimalSteps, Throwable rootCause,
                                 long baseClockEpochMillis, String zoneId,
                                 int maxSteps, int maxShrinkAttempts) {
        this.masterSeed = masterSeed;
        this.failingTrialSeed = failingTrialSeed;
        this.failingTrialIndex = failingTrialIndex;
        this.originalStepCount = originalStepCount;
        this.shrunkStepCount = shrunkStepCount;
        this.shrinkEvaluations = shrinkEvaluations;
        this.failurePhase = Objects.requireNonNull(failurePhase, "failurePhase");
        this.failureKey = failureKey != null ? failureKey : failurePhase.name();
        this.failureMessage = failureMessage != null ? failureMessage : "";
        this.minimalSteps = minimalSteps != null ? Collections.unmodifiableList(minimalSteps) : Collections.emptyList();
        this.rootCause = rootCause;
        this.baseClockEpochMillis = baseClockEpochMillis;
        this.zoneId = zoneId != null && !zoneId.isBlank() ? zoneId : ZoneId.systemDefault().getId();
        this.maxSteps = maxSteps;
        this.maxShrinkAttempts = maxShrinkAttempts;
    }

    public long getBaseClockEpochMillis() {
        return baseClockEpochMillis;
    }

    public String getZoneId() {
        return zoneId;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public int getMaxShrinkAttempts() {
        return maxShrinkAttempts;
    }

    public long getMasterSeed() {
        return masterSeed;
    }

    public long getFailingTrialSeed() {
        return failingTrialSeed;
    }

    public int getFailingTrialIndex() {
        return failingTrialIndex;
    }

    public int getOriginalStepCount() {
        return originalStepCount;
    }

    public int getShrunkStepCount() {
        return shrunkStepCount;
    }

    public int getShrinkEvaluations() {
        return shrinkEvaluations;
    }

    public FailurePhase getFailurePhase() {
        return failurePhase;
    }

    public String getFailureKey() {
        return failureKey;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    public List<RecordedStep> getMinimalSteps() {
        return minimalSteps;
    }

    public Throwable getRootCause() {
        return rootCause;
    }

    /**
     * 格式化面向开发与 AI 自动修复的完整结构化反例报告。
     *
     * @return 多行反例报告文本
     */
    public String formatReport() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("[STATEFUL_PBT_FAIL] phase=").append(failurePhase)
                .append(" key=").append(sanitizeHeaderToken(failureKey))
                .append(" trial=#").append(failingTrialIndex)
                .append(" failingTrialSeed=").append(failingTrialSeed)
                .append(" masterSeed=").append(masterSeed)
                .append(" zone=").append(sanitizeHeaderToken(zoneId))
                .append(" baseClockEpochMillis=").append(baseClockEpochMillis)
                .append(" steps=").append(originalStepCount).append("->").append(shrunkStepCount)
                .append(" shrinkEvals=").append(shrinkEvaluations).append('\n');
        sb.append("Reason: ").append(failureMessage).append('\n');
        sb.append("Replay: -D").append(StatefulRunConfig.PROP_SEED).append('=').append(failingTrialSeed);
        if (maxSteps != StatefulRunConfig.DEFAULT_MAX_STEPS) {
            sb.append(" -D").append(StatefulRunConfig.PROP_MAX_STEPS).append('=').append(maxSteps);
        }
        if (maxShrinkAttempts != StatefulRunConfig.DEFAULT_MAX_SHRINK_ATTEMPTS) {
            sb.append(" -D").append(StatefulRunConfig.PROP_MAX_SHRINK).append('=').append(maxShrinkAttempts);
        }
        sb.append('\n');
        sb.append("Minimal Counterexample Sequence (").append(minimalSteps.size()).append(" steps):").append('\n');
        for (RecordedStep step : minimalSteps) {
            sb.append("  ").append(step.formatLine()).append('\n');
        }
        return sb.toString();
    }

    private static String sanitizeHeaderToken(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("\r", "\\r").replace("\n", "\\n");
    }
}
