package cn.game.games.core.guard.mutation;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;

/**
 * 供变异引擎鉴别力校准使用的受控玩家每日限购礼包模块夹具。
 * 继承 {@link BasePlayerModule} 以同时受第一阶段 {@code ModuleFieldAccessTransformer} 串行域织入与主表 CBOR 序列化管辖。
 */
public class SampleQuotaGiftModule extends BasePlayerModule {

	/** 上次执行跨天重置的自然日编号 */
	private int lastResetDay;
	/** 当前自然日累计已购礼包份数 */
	private int dailyBoughtCount;

	public SampleQuotaGiftModule() {
	}

	@Override
	public void buildPlayerAllInfo(PlayerAllInfo.Builder builder) {
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return new EventTypeEnum[0];
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		// 测试夹具无需订阅外部事件
	}

	/**
	 * 检查并在跨自然日时重置今日已购计数。
	 *
	 * @param currentDay 当前自然日编号
	 */
	public void checkResetDaily(int currentDay) {
		if (this.lastResetDay != currentDay) {
			this.dailyBoughtCount = 0;
			this.lastResetDay = currentDay;
		}
	}

	/**
	 * 累加本次成功购买的礼包份数。
	 *
	 * @param count 购买份数
	 */
	public void recordPurchase(int count) {
		this.dailyBoughtCount = this.dailyBoughtCount + count;
	}

	/**
	 * 判断当前是否仍未触达每日购买上限。
	 *
	 * @param maxDailyQuota 每日最大可购份数
	 * @return true 表示仍可继续购买
	 */
	public boolean hasRemainingQuota(int maxDailyQuota) {
		return this.dailyBoughtCount < maxDailyQuota;
	}

	public int getLastResetDay() {
		return lastResetDay;
	}

	public int getDailyBoughtCount() {
		return dailyBoughtCount;
	}
}
