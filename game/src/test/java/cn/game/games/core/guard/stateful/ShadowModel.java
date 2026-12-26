package cn.game.games.core.guard.stateful;

import java.util.Map;

/**
 * 极简影子参考模型（Shadow Oracle）契约接口。
 * 业务测试仅需用最直白的 {@code Map} / 计数器 / 算术加减表达批准设计契约的数学语义（约 50~80 行），
 * 不碰缓存、持久化、红点或异步框架；引擎在每步业务动作与环境恶魔动作后同步驱动模型并逐字段比对 {@link #snapshotState()}。
 *
 * @author shuyongqiang
 */
public interface ShadowModel {

    /**
     * 导出当前影子参考模型的确定性可观测状态快照（用于与真实系统 {@code extractSutState} 全等校验）。
     *
     * @return 键值对状态快照
     */
    Map<String, Object> snapshotState();

    /**
     * 当内置恶魔动作推进了虚拟时钟时回调（不论是否同时触发刷新事件）。
     * 用于更新影子模型感知的“当前虚拟时间戳 / 自然日 / 业务日”。
     *
     * @param oldEpochMillis 推进前虚拟毫秒时间戳
     * @param newEpochMillis 推进后虚拟毫秒时间戳
     * @param oldNaturalDay 推进前自然日编号（{@code DateUtil.getDay()}）
     * @param newNaturalDay 推进后自然日编号
     * @param oldBusinessDay5 推进前 05:00 业务日编号（{@code DateUtil.getDayCustom()}）
     * @param newBusinessDay5 推进后 05:00 业务日编号
     */
    default void onClockAdvanced(long oldEpochMillis, long newEpochMillis,
                                 int oldNaturalDay, int newNaturalDay,
                                 int oldBusinessDay5, int newBusinessDay5) {
    }

    /**
     * 当真实系统执行了 {@code PlayerHelper.refreshDay}（派发 {@code EventTypeEnum.NewDay}）时回调。
     *
     * @param newNaturalDay 刷新后的自然日编号
     */
    default void onNaturalDayRefreshed(int newNaturalDay) {
    }

    /**
     * 当真实系统执行了 {@code PlayerHelper.refreshFiveDay}（派发 {@code EventTypeEnum.NewDay5}）时回调。
     *
     * @param newBusinessDay5 刷新后的 05:00 业务日编号
     */
    default void onBusinessDay5Refreshed(int newBusinessDay5) {
    }

    /**
     * 当真实系统执行了刷盘冷重载（{@code CborSnappyUtil.compress -> decompress} 替换 {@code Player} 实例）后回调。
     * 正确实现的游戏模块冷重载前后业务语义必须完全一致，故默认空实现。
     */
    default void onColdReloaded() {
    }

    /**
     * 当真实系统模拟断线重登（触发 {@code PlayerHelper.refresh} + {@code LoginFinish} + {@code onLogin}）时回调。
     *
     * @param currentNaturalDay 重登时自然日编号
     * @param currentBusinessDay5 重登时 05:00 业务日编号
     * @param naturalDayChanged 重登是否实际触发了跨自然日刷新
     * @param businessDay5Changed 重登是否实际触发了跨 05:00 业务日刷新
     */
    default void onRelogin(int currentNaturalDay, int currentBusinessDay5,
                           boolean naturalDayChanged, boolean businessDay5Changed) {
        if (naturalDayChanged) {
            onNaturalDayRefreshed(currentNaturalDay);
        }
        if (businessDay5Changed) {
            onBusinessDay5Refreshed(currentBusinessDay5);
        }
    }

    /**
     * 当内置恶魔动作“连续重发上一条业务协议”执行完成时回调，供影子模型同步演进重复请求的预期状态与错误码断言。
     * 若未覆写，默认通过原业务动作自身的 {@link StatefulAction#applyToModelAndVerifyOutcome} 演进。
     *
     * @return 是否由模型接管自定义重放核对（默认 {@code false}，交由原动作逻辑处理）
     */
    default boolean handlesCustomProtocolReplay() {
        return false;
    }
}
