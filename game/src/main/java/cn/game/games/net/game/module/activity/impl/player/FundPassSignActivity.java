package cn.game.games.net.game.module.activity.impl.player;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.Message;

import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.PlayerActivityBase;
import cn.game.protocol.generated.config.FundPassRewardsConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.manager.FundPassRewardsManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ActivityMsg;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;

@ActivityType(type = ActivityTypeEnum.ActivityFundPassSign)
public class FundPassSignActivity extends PlayerActivityBase {
    private static transient EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.NewDay };
    private Map<Integer, FundPassSignActivityData> FundPassSignActivityData = new HashMap<>();
    private int loginday = 0;
    private final int Begin_Free = 10001;
    private final int Begin_30 = 11001;
    private final int Begin_60 = 12001;
    private final int Max_Day = 30;

    @Override
    public void afterStart() {
        loginday = 1;
        FundPassSignActivityData.clear();
        for (int i = Begin_60; i < Begin_60 + Max_Day; i++) {
            create(i, false);
        }
        for (int i = Begin_30; i < Begin_30 + Max_Day; i++) {
            create(i, false);
        }
        for (int i = Begin_Free; i < Begin_Free + Max_Day; i++) {
            create(i, true);
        }
    }

    @Override
    public void afterEnd() {
        loginday = 0;
        FundPassSignActivityData.clear();
        for (int i = Begin_60; i < Begin_60 + Max_Day; i++) {
            create(i, false);
        }
        for (int i = Begin_30; i < Begin_30 + Max_Day; i++) {
            create(i, false);
        }
        for (int i = Begin_Free; i < Begin_Free + Max_Day; i++) {
            create(i, true);
        }
    }

    @Override
    public void afterDestroy() {
        loginday = 0;
        FundPassSignActivityData.clear();
    }

    void create(int i, boolean unlock) {
        FundPassSignActivityData data = new FundPassSignActivityData();
        data.Id = i;
        data.day = i % 100;
        data.unlock = unlock;
        // 活动开启首日（day == 1）立即标记完成，可领取首日奖励
        if (data.day == 1) {
            data.finish = true;
        }
        FundPassSignActivityData.put(i, data);
    }

    public boolean isValidTierId(int passId) {
        return passId == 15 || passId == 16;
    }

    public boolean isTierUnlocked(int passId) {
        int probeKey = passId == 15 ? Begin_30 : (passId == 16 ? Begin_60 : -1);
        if (probeKey < 0) {
            return false;
        }
        FundPassSignActivityData firstSlot = FundPassSignActivityData.get(probeKey);
        return firstSlot != null && firstSlot.unlock;
    }

    public Message buy(int id) {
        if (id == 15) {
            for (int i = Begin_30; i < Begin_30 + Max_Day; i++) {
                FundPassSignActivityData slot = FundPassSignActivityData.get(i);
                if (slot != null) {
                    slot.unlock = true;
                }
            }
        } else if (id == 16) {
            for (int i = Begin_60; i < Begin_60 + Max_Day; i++) {
                FundPassSignActivityData slot = FundPassSignActivityData.get(i);
                if (slot != null) {
                    slot.unlock = true;
                }
            }
        }
        ActivityMsg.FundPassSignBuyResponse_11000302.Builder builder = ActivityMsg.FundPassSignBuyResponse_11000302.newBuilder();
        FundPassSignActivityData.values().forEach(data -> builder.addInfo(ActivityMsg.FundPassSignInfo.newBuilder()
                .setId(data.Id)
                .setDay(data.day)
                .setUnlock(data.unlock ? 1 : 0)
                .setFinish(data.finish ? 1 : 0)
                .setReward(data.reward ? 1 : 0)
                .build()));
        return builder.build();
    }

    @Override
    public Message buildActivityShowInfo() {
        ActivityMsg.FundPassSignAllResponse_11000304.Builder builder = ActivityMsg.FundPassSignAllResponse_11000304.newBuilder();
        FundPassSignActivityData.values().forEach(data -> builder.addInfo(ActivityMsg.FundPassSignInfo.newBuilder()
                .setId(data.Id)
                .setDay(data.day)
                .setUnlock(data.unlock ? 1 : 0)
                .setFinish(data.finish ? 1 : 0)
                .setReward(data.reward ? 1 : 0)
                .build()));
        return builder.build();
    }

    @Override
    public void handleEvent(PlayerEvent event) {
    }

    @Override
    public boolean newDay() {
        loginday++;
        // Begin_* 对应第 1 天，因此第 loginday 天的槽位偏移为 loginday - 1，避免跳过第 2 天或越界到第 31 天
        int offset = loginday - 1;
        if (offset >= 0 && offset < Max_Day) {
            FundPassSignActivityData slot30 = FundPassSignActivityData.get(Begin_30 + offset);
            if (slot30 != null) {
                slot30.finish = true;
            }
            FundPassSignActivityData slotFree = FundPassSignActivityData.get(Begin_Free + offset);
            if (slotFree != null) {
                slotFree.finish = true;
            }
            FundPassSignActivityData slot60 = FundPassSignActivityData.get(Begin_60 + offset);
            if (slot60 != null) {
                slot60.finish = true;
            }
        }
        return true;
    }

    @Override
    public List<RewardInfo> receive(int taskId) {
        FundPassSignActivityData data = FundPassSignActivityData.get(taskId);
        if (data == null || !data.unlock || !data.finish || data.reward) {
            return null;
        }
        FundPassRewardsConfig fundPassRewardsConfig = FundPassRewardsManager.instance().getNullable(taskId);
        if (fundPassRewardsConfig == null) {
            return null;
        }
        data.reward = true;
        return PlayerHelper.addResources(player, fundPassRewardsConfig.Reward, OpType.FundPassSignActivity);
    }

    @Override
    public EventTypeEnum[] getEventTypes() {
        return events;
    }

    /**
     * 只读校验 30 天活动登录通行证内生不变量：累计登录天数非负、槽位键与 ID/天数合法、已领奖必先解锁且已完成。
     */
    public void checkActivityInvariants() {
        if (loginday < 0) {
            throw new IllegalStateException("FundPassSignActivity.loginday 不能为负数: " + loginday);
        }
        if (FundPassSignActivityData == null) {
            throw new IllegalStateException("FundPassSignActivity.FundPassSignActivityData 不允许为 null");
        }
        for (Map.Entry<Integer, FundPassSignActivityData> entry : FundPassSignActivityData.entrySet()) {
            Integer key = entry.getKey();
            FundPassSignActivityData data = entry.getValue();
            if (key == null || data == null) {
                throw new IllegalStateException("FundPassSignActivity 存在 null 键值: key=" + key);
            }
            if (data.Id != key.intValue()) {
                throw new IllegalStateException("FundPassSignActivityData.Id 与索引不一致: key=" + key + ", id=" + data.Id);
            }
            if (data.day < 1 || data.day > Max_Day) {
                throw new IllegalStateException("FundPassSignActivityData.day 超出[1," + Max_Day + "]: id=" + data.Id + ", day=" + data.day);
            }
            if (data.reward && (!data.unlock || !data.finish)) {
                throw new IllegalStateException("FundPassSignActivityData 未解锁或未完成却已标记领奖: id=" + data.Id
                        + ", unlock=" + data.unlock + ", finish=" + data.finish);
            }
        }
    }

    public Map<Integer, FundPassSignActivityData> getSignDataMap() {
        return FundPassSignActivityData;
    }

    public int getLoginday() {
        return loginday;
    }

    public void setLoginday(int loginday) {
        this.loginday = loginday;
    }
}
