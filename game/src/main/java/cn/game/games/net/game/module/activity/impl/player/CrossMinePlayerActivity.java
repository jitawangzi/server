package cn.game.games.net.game.module.activity.impl.player;

import java.util.Collections;
import java.util.Date;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.google.protobuf.Message;

import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.module.activity.ActivityType;
import cn.game.games.net.game.module.activity.PlayerActivityBase;
import cn.game.protocol.generated.config.ActivityConfig;
import cn.game.protocol.generated.config.ActivityCrossMineConfig;
import cn.game.protocol.generated.enume.ActivityTypeEnum;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.protobuf.ActivityMsg.ActivityCrossMineInfoResponse_11000602;
import cn.game.protocol.protobuf.ActivityMsg.ActivityInfo;
import cn.game.protocol.protobuf.ActivityMsg.ActivityState;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;

/**
 * 跨服矿脉争夺玩家侧活动模块。
 * <p>
 * 职责边界：在玩家私有存档快照内维护每日挑战/购买次数、自然日重置标识与本期累计积分镜像；
 * 严格遵循零同步跨服 RPC 红点与列表展示原则，所有跨服写操作前通过 {@link #ensureDailyReset()} 与
 * {@link #ensureCrossActivityBinding()} 完成防卫性自愈。
 * </p>
 *
 * @author shuyongqiang
 */
@ActivityType(type = ActivityTypeEnum.CrossMine)
@JsonIgnoreProperties(ignoreUnknown = true)
public class CrossMinePlayerActivity extends PlayerActivityBase {

	/** 跨服矿脉争夺玩家活动不订阅高频玩家事件，避免冗余转发跨服事件总线 */
	private static final EventTypeEnum[] EMPTY_EVENTS = new EventTypeEnum[0];

	/** 今日已使用免费/购买挑战次数 */
	protected int dailyUsedCount;
	/** 今日已购买额外挑战次数 */
	protected int dailyBoughtCount;
	/** 上次重置每日次数的自然日标识（{@link DateUtil#getDay()} 口径） */
	protected int lastResetDay;
	/** 本人本期累计采集积分镜像（供本地展示兜底使用） */
	protected long myTotalScore;

	/**
	 * 默认无参构造，兼容 CBOR/JSON 多态反序列化冷重载
	 */
	public CrossMinePlayerActivity() {
	}

	/**
	 * 防卫性自然日重置：核对当前日期，若已跨天或首次初始化则清零今日已用与已购次数
	 */
	public void ensureDailyReset() {
		int today = DateUtil.getDay();
		if (this.lastResetDay != today) {
			this.dailyUsedCount = 0;
			this.dailyBoughtCount = 0;
			this.lastResetDay = today;
		}
	}

	/**
	 * 跨天事件重置每日挑战次数与购买次数
	 *
	 * @return 固定返回 {@code true} 标识存在跨天状态维护
	 */
	@Override
	public boolean newDay() {
		ensureDailyReset();
		return true;
	}

	/**
	 * 初始化或从数据库冷重载恢复玩家活动实例
	 *
	 * @param id    活动配置 ID
	 * @param owner 所属玩家对象 {@link cn.game.games.cache.entity.Player}
	 * @param isNew 是否首次开启创建
	 */
	@Override
	public void init(int id, Object owner, boolean isNew) {
		super.init(id, owner, isNew);
		ensureDailyReset();
	}

	/**
	 * 构建下发给客户端活动列表的展示摘要，优先以 {@link ActivityStateManager} 实时周期状态覆盖本地陈旧状态
	 *
	 * @return 活动列表条目 {@link ActivityInfo}
	 */
	@Override
	public ActivityInfo buildActivityInfo() {
		ActivityStateManager stateManager = ActivityStateManager.getInstance();
		int mgrState = stateManager.getState(id);
		if (mgrState != ActivityState.NONE_VALUE) {
			return ActivityInfo.newBuilder()
					.setId(id)
					.setStateValue(mgrState)
					.setStartTime(stateManager.getOpenTimeRemaining(id))
					.setEndTime(stateManager.getDestroyTimeRemaining(id))
					.build();
		}
		if (this.destroyTime > 0L && DateUtil.currentTimeMillis() > this.destroyTime) {
			return ActivityInfo.newBuilder()
					.setId(id)
					.setStateValue(ActivityState.NONE_VALUE)
					.setEndTime(0)
					.build();
		}
		return super.buildActivityInfo();
	}

	/**
	 * 首次绑定跨服活动实例钩子：清理可能残留的周期字段并同步本期状态与时间窗口
	 *
	 * @param activeUid 绑定成功的跨服活动实例 UID
	 */
	@Override
	protected void onCrossActivityBound(long activeUid) {
		clearPerPeriodState(ActivityState.START_VALUE);
	}

	/**
	 * 跨服活动换期钩子：清空上一周期的积分镜像，并同步新周期状态与时间窗口（保留自然日次数独立维护）
	 *
	 * @param oldUid 旧周期跨服活动 UID
	 * @param newUid 新周期跨服活动 UID
	 */
	@Override
	protected void onCrossPeriodChanged(long oldUid, long newUid) {
		clearPerPeriodState(ActivityState.START_VALUE);
	}

	/**
	 * 跨服活动彻底销毁且无新期接续时清理绑定并重置周期状态
	 *
	 * @param oldUid 已销毁的跨服活动 UID
	 */
	@Override
	protected void onCrossActivityExpired(long oldUid) {
		super.onCrossActivityExpired(oldUid);
		this.crossActivityUid = 0L;
		clearPerPeriodState(ActivityState.NONE_VALUE);
	}

	/**
	 * 清理跨周期持久字段并从 {@link ActivityStateManager} 同步当前周期状态与时间窗口（保留自然日次数独立维护）
	 *
	 * @param fallbackState 全局状态管理器为 {@link ActivityState#NONE_VALUE} 时采用的兜底状态
	 */
	private void clearPerPeriodState(int fallbackState) {
		this.myTotalScore = 0L;
		int mgrState = ActivityStateManager.getInstance().getState(id);
		this.state = (mgrState == ActivityState.START_VALUE
				|| mgrState == ActivityState.CLOSE_VALUE
				|| mgrState == ActivityState.VIEW_VALUE) ? mgrState : fallbackState;
		syncPeriodTimesFromStateManager();
	}

	/**
	 * 计算当前活动是否亮红点；严格纯本地只读判定，绝不发起同步跨服 RPC 也不修改持久化字段
	 *
	 * @return true 表示活动处于 START 期、满足开启等级且今日仍有剩余可用挑战次数
	 */
	@Override
	public boolean hasRed() {
		ActivityConfig actCfg = ActivityManager.instance().getNullable(id);
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().getNullable(id);
		if (actCfg == null || mineCfg == null || actCfg.disable) {
			return false;
		}
		if (actCfg.levelLimit > 0 && player != null && player.getLevel() < actCfg.levelLimit) {
			return false;
		}

		int effState = resolveLocalEffectiveState();
		if (effState != ActivityState.START_VALUE) {
			return false;
		}

		// 只读接口按当日口径同时归一化已用与已购次数，避免直接改写持久化字段
		int today = DateUtil.getDay();
		int effectiveUsed = (this.lastResetDay == today) ? this.dailyUsedCount : 0;
		int effectiveBought = (this.lastResetDay == today) ? this.dailyBoughtCount : 0;
		return effectiveUsed < mineCfg.dailyFreeTimes + effectiveBought;
	}

	/**
	 * 获取玩家事件订阅列表（返回空数组，防止自动向 Cross 广播无关个人事件）
	 *
	 * @return 空事件数组
	 */
	@Override
	public EventTypeEnum[] getEventTypes() {
		return EMPTY_EVENTS;
	}

	/**
	 * 空实现玩家事件处理，禁止基类或子类转发冗余跨服全局事件
	 *
	 * @param event 玩家事件
	 */
	@Override
	public void handleEvent(PlayerEvent event) {
	}

	/**
	 * 构建本地展示详情协议对象（不发起同步跨服 RPC；真实全量详情请走 {@code 11000601}）
	 *
	 * @return 基于本地持久化状态与 {@link ActivityStateManager} 组装的详情消息
	 */
	@Override
	public Message buildActivityShowInfo() {
		ensureDailyReset();
		ActivityCrossMineConfig mineCfg = ActivityCrossMineManager.instance().getNullable(id);
		int freeTimes = mineCfg != null ? mineCfg.dailyFreeTimes : 0;
		int remainingTimes = Math.max(0, freeTimes + this.dailyBoughtCount - this.dailyUsedCount);
		int effState = resolveLocalEffectiveState();
		if (effState == ActivityState.NONE_VALUE) {
			effState = this.state;
		}
		return ActivityCrossMineInfoResponse_11000602.newBuilder()
				.setActivityId(id)
				.setCrossActivityUid(crossActivityUid)
				.setState(effState)
				.setDailyUsedCount(dailyUsedCount)
				.setDailyBoughtCount(dailyBoughtCount)
				.setRemainingTimes(remainingTimes)
				.setMyTotalScore(myTotalScore)
				.setEndTime(endTime)
				.setDestroyTime(destroyTime)
				.build();
	}

	/**
	 * 通用领奖抽象方法安全兜底实现（跨服矿脉争夺收获/撤离统一通过 {@code 11000605} 入口处理）
	 *
	 * @param id 子奖励标识
	 * @return 固定返回不可变空奖励列表
	 */
	@Override
	public List<RewardInfo> receive(int id) {
		return Collections.emptyList();
	}

	/**
	 * 解析本地只读展示有效状态；全局状态为 NONE 且回退本地状态时校验销毁时间，兼容 {@code destroyTime <= 0L}
	 *
	 * @return 本地生效状态值
	 */
	private int resolveLocalEffectiveState() {
		int mgrState = ActivityStateManager.getInstance().getState(id);
		if (mgrState != ActivityState.NONE_VALUE) {
			return mgrState;
		}
		if (this.state != ActivityState.NONE_VALUE
				&& (this.destroyTime <= 0L || DateUtil.currentTimeMillis() <= this.destroyTime)) {
			return this.state;
		}
		return ActivityState.NONE_VALUE;
	}

	/**
	 * 从 {@link ActivityStateManager} 同步当前周期的起止与销毁时间戳，防止换期沿用旧期过期时间
	 */
	private void syncPeriodTimesFromStateManager() {
		ActivityStateManager stateManager = ActivityStateManager.getInstance();
		Date startDate = stateManager.getStartDate(id);
		if (startDate != null) {
			this.startTime = startDate.getTime();
		} else if (this.startTime <= 0L) {
			this.startTime = DateUtil.currentTimeMillis();
		}
		long mgrEndTime = stateManager.getEndTime(id);
		if (mgrEndTime > 0L) {
			this.endTime = mgrEndTime;
		} else {
			this.endTime = calcEndTime();
		}
		long mgrDestroyTime = stateManager.getDestroyTime(id);
		if (mgrDestroyTime > 0L) {
			this.destroyTime = mgrDestroyTime;
		} else {
			this.destroyTime = calcDestroyTime();
		}
	}

	/**
	 * 获取今日已使用挑战次数
	 *
	 * @return 今日已用次数
	 */
	public int getDailyUsedCount() {
		return dailyUsedCount;
	}

	/**
	 * 设置今日已使用挑战次数
	 *
	 * @param dailyUsedCount 今日已用次数
	 */
	public void setDailyUsedCount(int dailyUsedCount) {
		this.dailyUsedCount = dailyUsedCount;
	}

	/**
	 * 获取今日已购买额外挑战次数
	 *
	 * @return 今日已购次数
	 */
	public int getDailyBoughtCount() {
		return dailyBoughtCount;
	}

	/**
	 * 设置今日已购买额外挑战次数
	 *
	 * @param dailyBoughtCount 今日已购次数
	 */
	public void setDailyBoughtCount(int dailyBoughtCount) {
		this.dailyBoughtCount = dailyBoughtCount;
	}

	/**
	 * 获取上次每日重置的自然日标识
	 *
	 * @return 自然日整数（如 20261203）
	 */
	public int getLastResetDay() {
		return lastResetDay;
	}

	/**
	 * 设置上次每日重置的自然日标识
	 *
	 * @param lastResetDay 自然日整数
	 */
	public void setLastResetDay(int lastResetDay) {
		this.lastResetDay = lastResetDay;
	}

	/**
	 * 获取本人本期累计采集积分镜像
	 *
	 * @return 累计采集积分
	 */
	public long getMyTotalScore() {
		return myTotalScore;
	}

	/**
	 * 设置本人本期累计采集积分镜像
	 *
	 * @param myTotalScore 累计采集积分
	 */
	public void setMyTotalScore(long myTotalScore) {
		this.myTotalScore = myTotalScore;
	}
}
