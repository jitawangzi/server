package cn.game.games.core.guard.stateful;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单步状态机动作执行返回结果。
 * 统一封装业务协议错误码、回包字典、是否跳过（无可用目标）与可读摘要，便于模型差分核对与反例报告输出。
 *
 * @author shuyongqiang
 */
public final class ActionOutcome {

    private final int errorCode;
    private final boolean skipped;
    private final String summary;
    private final Map<String, Object> response;
    private final Object payload;

    private ActionOutcome(int errorCode, boolean skipped, String summary, Map<String, Object> response, Object payload) {
        this.errorCode = errorCode;
        this.skipped = skipped;
        this.summary = summary != null ? summary : "";
        this.response = response != null
                ? PlayerStatefulContext.deepCopyUnmodifiableMap(response)
                : Collections.emptyMap();
        this.payload = payload;
    }

    /**
     * 构造普通成功结果（错误码为 0）。
     *
     * @param summary 执行摘要
     * @return 成功结果
     */
    public static ActionOutcome ok(String summary) {
        return new ActionOutcome(0, false, summary, Collections.emptyMap(), null);
    }

    /**
     * 构造携带载荷的成功结果。
     *
     * @param summary 执行摘要
     * @param payload 自定义返回值载荷
     * @return 成功结果
     */
    public static ActionOutcome ok(String summary, Object payload) {
        return new ActionOutcome(0, false, summary, Collections.emptyMap(), payload);
    }

    /**
     * 构造携带错误码的结果（0 表示成功，非 0 表示业务错误码）。
     *
     * @param errorCode 错误码
     * @param summary 执行摘要
     * @return 执行结果
     */
    public static ActionOutcome ofErrorCode(int errorCode, String summary) {
        return new ActionOutcome(errorCode, false, summary, Collections.emptyMap(), null);
    }

    /**
     * 从 {@code InProcessAcceptanceKit.invokeProto} 返回字典构造结果对象。
     *
     * @param protoResponse 协议模拟调用返回 Map
     * @return 封装结果
     */
    public static ActionOutcome fromProtocolResponse(Map<String, Object> protoResponse) {
        if (protoResponse == null) {
            return new ActionOutcome(-1, false, "null protocol response", Collections.emptyMap(), null);
        }
        int code = extractErrorCode(protoResponse);
        String msg = String.valueOf(protoResponse.getOrDefault("errorName", code == 0 ? "ok" : ("err=" + code)));
        return new ActionOutcome(code, false, "err=" + code + "(" + msg + ")", protoResponse, null);
    }

    /**
     * 构造跳过结果（如尚无历史协议可重放或无可用时间边界）。
     * <p>
     * <strong>契约约束</strong>：返回 {@code skipped} 的动作必须是严格无副作用的空操作（不得修改 SUT 或模型状态），
     * 引擎将跳过该步的状态差分与不变量核验且不计入有效步数。
     * </p>
     *
     * @param reason 跳过原因
     * @return 跳过结果
     */
    public static ActionOutcome skipped(String reason) {
        return new ActionOutcome(0, true, "SKIPPED: " + (reason != null ? reason : ""), Collections.emptyMap(), null);
    }

    public int getErrorCode() {
        return errorCode;
    }

    public boolean isSuccess() {
        return !skipped && errorCode == 0;
    }

    public boolean isSkipped() {
        return skipped;
    }

    public String getSummary() {
        return summary;
    }

    public Map<String, Object> getResponse() {
        return response;
    }

    @SuppressWarnings("unchecked")
    public <T> T getPayload() {
        return (T) payload;
    }

    /**
     * 从协议模拟返回字典提取数值错误码。
     *
     * @param res 返回字典
     * @return 错误码（缺失或无法解析时返回 -1）
     */
    public static int extractErrorCode(Map<String, Object> res) {
        if (res == null) {
            return -1;
        }
        Object raw = res.get("errorCode");
        if (raw instanceof Number n) {
            if (n instanceof Integer || n instanceof Short || n instanceof Byte || n instanceof AtomicInteger) {
                return n.intValue();
            }
            if (n instanceof Long || n instanceof AtomicLong) {
                long v = n.longValue();
                return (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) ? (int) v : -1;
            }
            if (n instanceof BigInteger bi) {
                try {
                    return bi.intValueExact();
                } catch (ArithmeticException ignored) {
                    return -1;
                }
            }
            if (n instanceof BigDecimal bd) {
                try {
                    return bd.intValueExact();
                } catch (ArithmeticException ignored) {
                    return -1;
                }
            }
            double d = n.doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                return -1;
            }
            return (int) d;
        }
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    @Override
    public String toString() {
        return summary.isEmpty() ? ("err=" + errorCode) : summary;
    }
}
