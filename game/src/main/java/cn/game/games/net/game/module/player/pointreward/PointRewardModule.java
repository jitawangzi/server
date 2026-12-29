package cn.game.games.net.game.module.player.pointreward;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.ResultObject;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.protocol.generated.enume.QuestTypeEnum;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.GameUtil;

/**    
 * 积分领宝箱， 七日任务， 每日挑战积分等等
 * 2024年5月27日 上午11:16:05
 * @author SYQ
 */
public class PointRewardModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.ResourceRemove, EventTypeEnum.NewDay };

	/** 任务积分宝箱活跃奖励领取情况 type: subType : 领过的奖励index */
	private Map<PointRewardType, Map<Integer, List<Integer>>> activeRewardMap = new HashMap<PointRewardType, Map<Integer, List<Integer>>>();

	public Map<Integer, List<Integer>> getActiveRewardTypeMap(PointRewardType type) {
		Map<Integer, List<Integer>> map = activeRewardMap.get(type);
		if (map == null) {
			map = new HashMap<Integer, List<Integer>>();
			activeRewardMap.put(type, map);
		}
		return map;
	}

	public List<Integer> getActiveRewardList(PointRewardType type, int subId) {
		Map<Integer, List<Integer>> map = activeRewardMap.get(type);
		if (map == null) {
			map = new HashMap<Integer, List<Integer>>();
			activeRewardMap.put(type, map);
		}
		List<Integer> list = map.get(subId);
		if (list == null) {
			list = new ArrayList<>();
			map.put(subId, list);
		}
		return list;
	}

	public List<Integer> getActiveRewardList(PointRewardType type) {
		return getActiveRewardList(type, 0);
	}

	public void clearActiveRewardList(PointRewardType type, int subType) {
		List<Integer> activeRewardList = getActiveRewardList(type, subType);
		activeRewardList.clear();
	}

	public void clearActiveRewardList(PointRewardType type) {
		Map<Integer, List<Integer>> map = activeRewardMap.get(type);
		if (map != null) {
			map.clear();
		}
	}

	public ResultObject<List<RewardInfo>> addReward(PointRewardType type, int subType, int... index) {
		return addReward(type, subType, 0, true, index);
	}

	public ResultObject<List<RewardInfo>> addReward(PointRewardType type, int subType, boolean isLocalPoint, int... index) {
		return addReward(type, subType, 0, isLocalPoint, index);
	}

	/**
	 * 领取任务积分宝箱奖励，达到xx积分，领取xx奖励的逻辑
	 *
	 * @param type  区分玩法的类型
	 * @param subType  某些玩法可能有多条这种奖励，一般用对应表的id来区分。 如果一个玩法只有一条这种奖励，则传0
	 * @param index  多个奖励，领取哪个奖励的索引，-1领取所有能领的奖励
	 * @param count 积分数值，一般是从player获取，如果没有在Asset里定义的，可以直接从这里传过来。大多用不到这个参数,例如伤害值
	 * @param isLocalPoint  是否是本地积分，如果是本地积分 则为true，目前只有 公会的任务积分奖励为false 存储在公会。
	 * @return
	 */
	public ResultObject<List<RewardInfo>> addReward(PointRewardType type, int subType, long count, boolean isLocalPoint, int... index) {
		// 先于 canReward 校验非 -1 请求索引是否重复，保留 repeat_request 业务错误码且避免半截发奖
		if (index != null && index.length > 1 && index[0] != -1) {
			java.util.Set<Integer> seenIndices = new java.util.HashSet<>(index.length);
			for (int ix : index) {
				if (!seenIndices.add(ix)) {
					return ResultObject.fail(ErrorMsgEnum.repeat_request.getId());
				}
			}
		}

		if (!canReward(type, subType, count, isLocalPoint, index)) {
			return ResultObject.fail(ErrorMsgEnum.request_parameter_error.getId());
		}

		PointRewardData data = PointRewardData.valueOf(player, type, subType);
		int[] conditionStage = data.conditionStage;
		int[] randomRewardStage = data.randomRewardStage;
		int[][] fixRewardStage = data.fixRewardStage;
		int pointType = data.pointType;
		OpType opType = data.opType;
		int welfareValue = 0;
		if (type == PointRewardType.LingPo) {
			welfareValue = player.getWelfareValue(WelfareTypeEnum.LingPoBattleBox);
		}

		List<Integer> activeRewardList = getActiveRewardList(type, subType);

		List<RewardInfo> totalRewards = new ArrayList<>();

		if (index[0] == -1) {
			if (randomRewardStage == null && fixRewardStage == null) {
				throw new IllegalArgumentException(
						MessageFormat.format("Invalid reward type,type[{}]subType[{}]index[{}]", type, subType, index));
			}
			for (int i = 0; i < conditionStage.length; i++) {
				if (activeRewardList.contains(i)) {
					continue;
				}
				if (fixRewardStage != null && i >= fixRewardStage.length) {
					continue;
				}
				if (randomRewardStage != null && i >= randomRewardStage.length) {
					continue;
				}
				long point = count > 0 ? count : player.getCurrencyModule().getCount(pointType);
				int needPoint = conditionStage[i];
				if (point >= needPoint) {
					List<RewardInfo> reward;
					if (randomRewardStage != null) {
						reward = PlayerHelper.addReward(player, randomRewardStage[i], welfareValue, opType);
					} else {
						reward = PlayerHelper.addResources(player, GameUtil.arrayAddition(fixRewardStage[i], welfareValue), opType);
					}
					totalRewards.addAll(reward);
					activeRewardList.add(i);
				}
			}
		} else {
			for (int ix : index) {
				List<RewardInfo> reward = null;
				if (randomRewardStage != null) {
					reward = PlayerHelper.addReward(player, randomRewardStage[ix], welfareValue, opType);
				} else if (fixRewardStage != null) {
					reward = PlayerHelper.addResources(player, GameUtil.arrayAddition(fixRewardStage[ix], welfareValue), opType);
				} else {
					throw new IllegalArgumentException(
							MessageFormat.format("Invalid reward type,type[{}]subType[{}]index[{}]", type, subType, index));
				}
				totalRewards.addAll(reward);
				activeRewardList.add(ix);
			}
		}

		return ResultObject.success(totalRewards);
	}

	/** 
	 * 是否能领取积分奖励
	 * @param type
	 * @param subType
	 * @param count
	 * @param index
	 * @return
	 */
	public boolean canReward(PointRewardType type, int subType, long count, boolean isLocalPoint, int... index) {
		if (index == null || index.length == 0) {
			return false;
		}
		PointRewardData data = PointRewardData.valueOf(player, type, subType);
		int[] conditionStage = data.conditionStage;
		int[] randomRewardStage = data.randomRewardStage;
		int[][] fixRewardStage = data.fixRewardStage;
		int pointType = data.pointType;

		// 阶段奖励配置缺失时与 addReward 保持同口径拒绝领奖，防止 canReward 返回 true 后 addReward 抛 IllegalArgumentException
		if (randomRewardStage == null && fixRewardStage == null) {
			return false;
		}
		List<Integer> activeRewardList = getActiveRewardList(type, subType);

		// -1 表示一键领取所有满足条件的未领档位：须仅传单个 -1，且存在至少一个未越界、满足积分条件的未领档位
		if (index[0] == -1) {
			if (index.length != 1) {
				return false;
			}
			boolean hasClaimable = false;
			for (int i = 0; i < conditionStage.length; i++) {
				if (activeRewardList.contains(i)) {
					continue;
				}
				if (fixRewardStage != null && i >= fixRewardStage.length) {
					continue;
				}
				if (randomRewardStage != null && i >= randomRewardStage.length) {
					continue;
				}
				long point = count > 0 ? count : player.getCurrencyModule().getCount(pointType);
				int needPoint = conditionStage[i];
				// 与 addReward(-1) 保持严格同口径：避免 isLocalPoint=false 且 count=0 时预检放行但实际返回空奖励
				if (point >= needPoint) {
					hasClaimable = true;
					break;
				}
			}
			return hasClaimable;
		}
		java.util.Set<Integer> seenIndices = new java.util.HashSet<>(index.length);
		for (int ix : index) {
			if (!seenIndices.add(ix)) {
				return false;
			}
			if (ix < 0 || ix >= conditionStage.length) {
				return false;
			}
			if (fixRewardStage != null && ix >= fixRewardStage.length) {
				return false;
			}
			if (randomRewardStage != null && ix >= randomRewardStage.length) {
				return false;
			}
		}

		for (int ix : index) {
			if (activeRewardList.contains(ix)) {
				return false;
			}
			if (isLocalPoint) {
				long point = count > 0 ? count : player.getCurrencyModule().getCount(pointType);
				int needPoint = conditionStage[ix];
				if (point < needPoint) {
					return false;
				}
			}
		}
		return true;
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case FuncOpen: {
			break;
		}
		case NewDay: {
			clearActiveRewardList(PointRewardType.DAY_CHALLENGE);
			clearActiveRewardList(PointRewardType.LingPo);
			clearActiveRewardList(PointRewardType.WorldBoss);
			break;
		}
		}
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	protected int getInitOrder() {
		return INIT_PRIORITY_LOW;
	}

	/**
	 * 只读校验积分宝箱领取记录内生不变量：容器非空、无负索引且同一分组内无重复领取索引。
	 */
	@Override
	public void checkModuleInvariants() {
		if (activeRewardMap == null) {
			throw new IllegalStateException("PointRewardModule.activeRewardMap 不允许为 null");
		}
		for (Map.Entry<PointRewardType, Map<Integer, List<Integer>>> typeEntry : activeRewardMap.entrySet()) {
			if (typeEntry.getKey() == null || typeEntry.getValue() == null) {
				throw new IllegalStateException("PointRewardModule 顶层映射存在 null 键值");
			}
			for (Map.Entry<Integer, List<Integer>> subEntry : typeEntry.getValue().entrySet()) {
				if (subEntry.getKey() == null || subEntry.getValue() == null) {
					throw new IllegalStateException("PointRewardModule 子分组存在 null 键值: type=" + typeEntry.getKey());
				}
				java.util.Set<Integer> seen = new java.util.HashSet<>(subEntry.getValue().size());
				for (Integer idx : subEntry.getValue()) {
					if (idx == null || idx < 0) {
						throw new IllegalStateException("PointRewardModule 已领索引非法: type=" + typeEntry.getKey()
								+ ", subType=" + subEntry.getKey() + ", idx=" + idx);
					}
					if (!seen.add(idx)) {
						throw new IllegalStateException("PointRewardModule 存在重复已领索引: type=" + typeEntry.getKey()
								+ ", subType=" + subEntry.getKey() + ", idx=" + idx);
					}
				}
			}
		}
	}

}
