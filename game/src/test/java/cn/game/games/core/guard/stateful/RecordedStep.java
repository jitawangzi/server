package cn.game.games.core.guard.stateful;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单步已执行动作轨迹记录，用于故障反例报告与确定性重放诊断。
 *
 * @author shuyongqiang
 */
public final class RecordedStep {

    private final int stepNumber;
    private final String actionName;
    private final ActionKind actionKind;
    private final String actionDescription;
    private final String outcomeSummary;
    private final Map<String, Object> modelSnapshotAfter;

    public RecordedStep(int stepNumber, String actionName, ActionKind actionKind,
                        String actionDescription, String outcomeSummary,
                        Map<String, Object> modelSnapshotAfter) {
        this.stepNumber = stepNumber;
        this.actionName = actionName != null ? actionName : "";
        this.actionKind = actionKind != null ? actionKind : ActionKind.BUSINESS;
        this.actionDescription = actionDescription != null ? actionDescription : "";
        this.outcomeSummary = outcomeSummary != null ? outcomeSummary : "";
        this.modelSnapshotAfter = modelSnapshotAfter != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(modelSnapshotAfter))
                : Collections.emptyMap();
    }

    public int getStepNumber() {
        return stepNumber;
    }

    public String getActionName() {
        return actionName;
    }

    public ActionKind getActionKind() {
        return actionKind;
    }

    public String getActionDescription() {
        return actionDescription;
    }

    public String getOutcomeSummary() {
        return outcomeSummary;
    }

    public Map<String, Object> getModelSnapshotAfter() {
        return modelSnapshotAfter;
    }

    /**
     * 格式化单行可读步骤描述。
     *
     * @return 单行轨迹文本
     */
    public String formatLine() {
        return String.format("[%02d][%s] %s -> %s", stepNumber, actionKind.name(), actionDescription, outcomeSummary);
    }
}
