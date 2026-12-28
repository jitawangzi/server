package cn.game.games.core.guard.stateful;

import cn.game.games.cache.entity.Player;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.util.DateUtil;

/**
 * 供第三阶段有状态属性测试与第二阶段内存热变异协同验证使用的纯净限购礼包模块夹具（零死分支、0 缺陷实现）。
 * <p>
 * 完整覆盖：05:00 业务日懒重置与 {@code NewDay5} 事件同步、活动截止时间半开区间 {@code [start, activityEndMillis)}、
 * 钻石扣费与金币发奖守恒、一次性欢迎礼幂等与 CBOR 完整持久化。
 * </p>
 *
 * @author shuyongqiang
 */
public class SampleStatefulGiftModule extends BasePlayerModule {

    /** 上次重置对应的 05:00 业务日编号 */
    protected int lastResetDay5;
    /** 当前业务日累计已购份数（持久化主字段） */
    protected int dailyBoughtCount;
    /** 历史累计成功购买总份数 */
    protected int totalBoughtCount;
    /** 活动结束时间戳（毫秒，语义为严格半开区间 [start, activityEndMillis)） */
    protected long activityEndMillis;
    /** 一次性欢迎礼领取标记 */
    protected boolean welcomeClaimed;

    public SampleStatefulGiftModule() {
    }

    /**
     * 初始化活动截止时间边界与周期重置锚点。
     *
     * @param activityEndMillis 活动结束毫秒时间戳
     */
    public void configure(long activityEndMillis) {
        this.activityEndMillis = activityEndMillis;
        this.lastResetDay5 = DateUtil.getDayCustom();
    }

    @Override
    public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
    }

    @Override
    public EventTypeEnum[] getEventTypes() {
        return new EventTypeEnum[] { EventTypeEnum.NewDay5 };
    }

    @Override
    public void handleEvent(PlayerEvent event) {
        if (event != null && event.getType() == EventTypeEnum.NewDay5) {
            resetIfBusinessDayChanged();
        }
    }

    /**
     * 查询接口触发的 05:00 周期检查与当前已购数读取。
     *
     * @return 当前业务日已购份数
     */
    public int queryDailyBoughtCount() {
        resetIfBusinessDayChanged();
        return this.dailyBoughtCount;
    }

    /**
     * 购买每日 05:00 限购礼包（扣钻石、发金币奖励、推进限购计数）。
     *
     * @param targetPlayer 目标玩家
     * @param count 购买份数
     * @param unitDiamondCost 单份钻石价格
     * @param unitGoldReward 单份金币产出
     * @param maxDailyQuota 每日限购上限
     * @return 0 表示成功；否则返回对应 {@link ErrorMsgEnum} 错误码
     */
    public int buyGift(Player targetPlayer, int count, int unitDiamondCost, int unitGoldReward, int maxDailyQuota) {
        if (count <= 0) {
            return ErrorMsgEnum.request_parameter_error.getId();
        }
        if (DateUtil.currentTimeMillis() >= activityEndMillis) {
            return ErrorMsgEnum.not_open.getId();
        }
        resetIfBusinessDayChanged();
        if ((long) this.dailyBoughtCount + count > maxDailyQuota) {
            return ErrorMsgEnum.times_limit.getId();
        }
        long totalCost = (long) unitDiamondCost * count;
        int totalGoldReward = Math.multiplyExact(unitGoldReward, count);
        if (targetPlayer.getCurrencyModule().getCount(Asset.diamond.ID) < totalCost) {
            return ErrorMsgEnum.resource_not_enough.getId();
        }

        PlayerHelper.delResources(targetPlayer, Asset.diamond.ID, totalCost, OpType.ShopTrade);
        PlayerHelper.addResources(targetPlayer, Asset.gold.ID, totalGoldReward, OpType.ShopTrade);

        this.dailyBoughtCount = this.dailyBoughtCount + count;
        this.totalBoughtCount = this.totalBoughtCount + count;
        return 0;
    }

    /**
     * 领取一次性欢迎礼（验证协议连续重发时的防重幂等保护）。
     *
     * @param targetPlayer 目标玩家
     * @param goldReward 欢迎礼金币数量
     * @return 0 表示领取成功；重复领取返回 {@link ErrorMsgEnum#repeat_request}
     */
    public int claimWelcomeOnce(Player targetPlayer, int goldReward) {
        if (this.welcomeClaimed) {
            return ErrorMsgEnum.repeat_request.getId();
        }
        PlayerHelper.addResources(targetPlayer, Asset.gold.ID, goldReward, OpType.ShopTrade);
        this.welcomeClaimed = true;
        return 0;
    }

    /**
     * 05:00 业务日懒重置辅助方法。
     */
    public void resetIfBusinessDayChanged() {
        int currentDay5 = DateUtil.getDayCustom();
        if (this.lastResetDay5 != currentDay5) {
            this.dailyBoughtCount = 0;
            this.lastResetDay5 = currentDay5;
        }
    }

    public int getDailyBoughtCount() {
        return dailyBoughtCount;
    }

    public int getTotalBoughtCount() {
        return totalBoughtCount;
    }

    public int getLastResetDay5() {
        return lastResetDay5;
    }

    public boolean isWelcomeClaimed() {
        return welcomeClaimed;
    }

    public long getActivityEndMillis() {
        return activityEndMillis;
    }
}
