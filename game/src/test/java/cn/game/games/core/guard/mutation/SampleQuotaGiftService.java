package cn.game.games.core.guard.mutation;

import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;

/**
 * 供变异引擎全算子校准的典型游戏服礼包购买业务服务夹具。
 * 浓缩本服高频业务指令：参数/限购前置 {@code player.fail} 拦截、写前跨天自愈重置、单价乘数量扣费、奖励发放与最新计数返回。
 */
public class SampleQuotaGiftService {

	/**
	 * 执行限购礼包购买主流程。
	 *
	 * @param player 购买玩家（须处于所属邮箱串行域内）
	 * @param module 玩家的限购状态模块
	 * @param currentDay 当前自然日标识
	 * @param buyCount 请求购买份数
	 * @param unitPrice 单份消耗货币价格
	 * @param maxDailyQuota 每日最大购买上限
	 * @param costAssetId 消耗货币配置 ID
	 * @param rewardAssetId 发放奖励资源配置 ID
	 * @param rewardUnitAmount 单份产出奖励数量
	 * @return 本次购买完成后当日累计已购份数
	 */
	public int buyGift(
			Player player,
			SampleQuotaGiftModule module,
			int currentDay,
			int buyCount,
			int unitPrice,
			int maxDailyQuota,
			int costAssetId,
			int rewardAssetId,
			int rewardUnitAmount) {
		if (buyCount <= 0) {
			player.fail(ErrorMsgEnum.request_parameter_error);
			return 0;
		}
		module.checkResetDaily(currentDay);
		if (module.getDailyBoughtCount() + buyCount > maxDailyQuota) {
			player.fail(ErrorMsgEnum.times_limit);
			return 0;
		}
		int totalCost = unitPrice * buyCount;
		PlayerHelper.delResources(player, costAssetId, (long) totalCost, OpType.GM);
		module.recordPurchase(buyCount);
		int totalReward = rewardUnitAmount * buyCount;
		PlayerHelper.addResources(player, rewardAssetId, totalReward, OpType.GM, false);
		return module.getDailyBoughtCount();
	}
}
