package cn.game.games.core.guard.stateful;

import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.util.DateUtil;

/**
 * 专供第三阶段灵敏度校准与路径坍缩测试使用的缺陷注入子类（与纯净 {@link SampleStatefulGiftModule} 解耦）。
 *
 * @author shuyongqiang
 */
public class BuggyStatefulGiftModule extends SampleStatefulGiftModule {

    /** 受控缺陷注入模式 */
    public enum BugMode {
        /** 缺陷 1：今日已购次数误标 transient 仅存内存，刷盘冷重载后静默清零 */
        UNPERSISTED_TRANSIENT_COUNT,
        /** 缺陷 2：00:00 自然日与 05:00 业务日口径混用，跨 00:00 未到 05:00 就提前重置限购 */
        DAY0_INSTEAD_OF_DAY5_CONFUSION,
        /** 缺陷 3：仅在查询接口/事件回调重置，写接口忘记懒重置（跨 05:00 未查询直接买被误拦） */
        MISSING_LAZY_RESET_ON_WRITE,
        /** 缺陷 4：活动结束时间戳边界 <= 与 < 差一错误（精确在 T 毫秒仍允许购买） */
        BOUNDARY_OFF_BY_ONE_LE,
        /** 缺陷 5：一次性欢迎礼未正确锁死防重，连续重发协议导致重复发奖 */
        REPLAY_DOUBLE_CLAIM,
        /** 缺陷 6：深层多步组合缺陷（买满限购 -> 跨 00:00 未跨 05:00 -> 再买时异常放行 1 次） */
        DEEP_MULTI_STEP_QUOTA_BYPASS
    }

    private BugMode bugMode = BugMode.UNPERSISTED_TRANSIENT_COUNT;
    private int lastResetNaturalDay;
    private transient int transientShadowBoughtCount;

    public BuggyStatefulGiftModule() {
    }

    public void configureWithBug(long activityEndMillis, BugMode bugMode) {
        super.configure(activityEndMillis);
        this.lastResetNaturalDay = DateUtil.getDay();
        this.bugMode = bugMode != null ? bugMode : BugMode.UNPERSISTED_TRANSIENT_COUNT;
        this.transientShadowBoughtCount = 0;
    }

    @Override
    public int queryDailyBoughtCount() {
        resetIfBusinessDayChanged();
        return getDailyBoughtCount();
    }

    @Override
    public int buyGift(Player targetPlayer, int count, int unitDiamondCost, int unitGoldReward, int maxDailyQuota) {
        if (count <= 0) {
            return ErrorMsgEnum.request_parameter_error.getId();
        }
        long now = DateUtil.currentTimeMillis();
        if (bugMode == BugMode.BOUNDARY_OFF_BY_ONE_LE) {
            if (now > activityEndMillis) {
                return ErrorMsgEnum.not_open.getId();
            }
        } else {
            if (now >= activityEndMillis) {
                return ErrorMsgEnum.not_open.getId();
            }
        }

        if (bugMode == BugMode.DAY0_INSTEAD_OF_DAY5_CONFUSION) {
            int today0 = DateUtil.getDay();
            if (this.lastResetNaturalDay != today0) {
                this.dailyBoughtCount = 0;
                this.transientShadowBoughtCount = 0;
                this.lastResetNaturalDay = today0;
                this.lastResetDay5 = DateUtil.getDayCustom();
            }
        } else if (bugMode != BugMode.MISSING_LAZY_RESET_ON_WRITE) {
            resetIfBusinessDayChanged();
        }

        int currentCount = getDailyBoughtCount();
        boolean deepBypass = bugMode == BugMode.DEEP_MULTI_STEP_QUOTA_BYPASS
                && currentCount >= maxDailyQuota
                && DateUtil.getDay() > this.lastResetNaturalDay
                && DateUtil.getDayCustom() == this.lastResetDay5;

        if (!deepBypass && (long) currentCount + count > maxDailyQuota) {
            return ErrorMsgEnum.times_limit.getId();
        }

        long totalCost = (long) unitDiamondCost * count;
        int totalGoldReward = Math.multiplyExact(unitGoldReward, count);
        if (targetPlayer.getCurrencyModule().getCount(Asset.diamond.ID) < totalCost) {
            return ErrorMsgEnum.resource_not_enough.getId();
        }

        PlayerHelper.delResources(targetPlayer, Asset.diamond.ID, totalCost, OpType.ShopTrade);
        PlayerHelper.addResources(targetPlayer, Asset.gold.ID, totalGoldReward, OpType.ShopTrade);

        if (bugMode == BugMode.UNPERSISTED_TRANSIENT_COUNT) {
            this.transientShadowBoughtCount += count;
        } else {
            this.dailyBoughtCount = this.dailyBoughtCount + count;
        }
        this.totalBoughtCount = this.totalBoughtCount + count;
        return 0;
    }

    @Override
    public int claimWelcomeOnce(Player targetPlayer, int goldReward) {
        if (this.welcomeClaimed && bugMode != BugMode.REPLAY_DOUBLE_CLAIM) {
            return ErrorMsgEnum.repeat_request.getId();
        }
        PlayerHelper.addResources(targetPlayer, Asset.gold.ID, goldReward, OpType.ShopTrade);
        this.welcomeClaimed = true;
        return 0;
    }

    @Override
    public void resetIfBusinessDayChanged() {
        int currentDay5 = DateUtil.getDayCustom();
        if (this.lastResetDay5 != currentDay5) {
            this.dailyBoughtCount = 0;
            this.transientShadowBoughtCount = 0;
            this.lastResetDay5 = currentDay5;
            this.lastResetNaturalDay = DateUtil.getDay();
        }
    }

    @Override
    public int getDailyBoughtCount() {
        return bugMode == BugMode.UNPERSISTED_TRANSIENT_COUNT
                ? this.transientShadowBoughtCount
                : this.dailyBoughtCount;
    }
}
