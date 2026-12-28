package cn.game.games.core.guard.stateful;

import java.util.Objects;

/**
 * 有状态属性测试失败断言异常，携带经过自动路径坍缩后的 {@link StatefulFailureReport}。
 *
 * @author shuyongqiang
 */
public final class StatefulPropertyAssertionError extends AssertionError {

    private static final long serialVersionUID = 1L;

    private final StatefulFailureReport report;

    public StatefulPropertyAssertionError(StatefulFailureReport report) {
        super(Objects.requireNonNull(report, "report").formatReport(), report.getRootCause());
        this.report = report;
    }

    public StatefulFailureReport getReport() {
        return report;
    }
}
