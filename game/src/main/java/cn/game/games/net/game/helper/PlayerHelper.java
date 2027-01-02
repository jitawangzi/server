package cn.game.games.net.game.helper;

import cn.game.games.net.game.gm.RequestTraceService;

import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.module.quest.AbstractCondition;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongFunction;

import javax.security.auth.login.LoginException;

import cn.game.games.core.log.GameSSLogger;
import org.apache.commons.lang3.StringUtils;
import org.redisson.api.RFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson.JSON;
import com.google.protobuf.Message;
import com.google.protobuf.MessageLite.Builder;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.exception.LogicException;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.remote.RemoteLoginServerInterface;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.process.OffsetBatchQuery;
import cn.game.core.task.BatchProcessResult;
import cn.game.core.util.AsyncUtils;
import cn.game.core.util.BatchQueryUtil;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Hero;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.GoodsModule;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.cache.GameCacheService;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.log.GameLogger;
import cn.game.games.core.push.PushService;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.cross.guild.service.GuildServiceInterface;
import cn.game.games.net.data.mapper.EquiptowerHelpMapper;
import cn.game.games.net.data.mapper.ForbidAccountMapper;
import cn.game.games.net.data.mapper.FriendApplicationMapper;
import cn.game.games.net.data.mapper.FriendMapper;
import cn.game.games.net.data.mapper.GuildJoinMapper;
import cn.game.games.net.data.mapper.InviteMapper;
import cn.game.games.net.data.mapper.MailMapper;
import cn.game.games.net.data.mapper.PlayerDataMapper;
import cn.game.games.net.game.GameServer;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.db.DbTask;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.manager.PlayerNameManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.battle.BattleModule;
import cn.game.games.net.game.module.battle.LingShanWenChanBattle;
import cn.game.games.net.game.module.battle.PVEVPBattle;
import cn.game.games.net.game.module.battle.TowerBattle;
import cn.game.games.net.game.module.develop.AttrModule;
import cn.game.games.net.game.module.develop.equip.EquipModule;
import cn.game.games.net.game.module.develop.gem.GemModule;
import cn.game.games.net.game.module.develop.hero.HeroModule;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.games.net.game.module.shop.monthcard.MonthCardModule;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.BIHelper;
import cn.game.games.util.DAO;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.ConditionConfig;
import cn.game.protocol.generated.config.ConsumeConfig;
import cn.game.protocol.generated.config.ExpConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.HeroConfig;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.RandomGroupConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.ConditionTypeEnum;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.ConditionManager;
import cn.game.protocol.generated.manager.ConsumeManager;
import cn.game.protocol.generated.manager.FairyFriendFavorabilityManager;
import cn.game.protocol.generated.manager.FundPassUpgradeManager;
import cn.game.protocol.generated.manager.HeroBandBookManager;
import cn.game.protocol.generated.manager.QiankunMirrorLvManager;
import cn.game.protocol.generated.manager.RSGTreeLvManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.RandomGroupManager;
import cn.game.protocol.generated.manager.UserUpgradeManager;
import cn.game.protocol.generated.manager.VIPManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.BaseMsg.EquipInfo;
import cn.game.protocol.protobuf.BaseMsg.GemInfo;
import cn.game.protocol.protobuf.BaseMsg.HCHeroInfo;
import cn.game.protocol.protobuf.BaseMsg.HeroInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.BaseMsg.MergeEquipmentInfo;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginResponse_01000002;
import cn.game.protocol.protobuf.RewardMsg;
import cn.game.protocol.protobuf.RewardMsg.GoodsUpdatePush_55003501;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.RewardMsg.SpendPush_55001501;
import cn.game.protocol.protobuf.ServerMsg.GamePlayerPush_7d000100;
import cn.game.protocol.protobuf.ServerMsg.GamePlayerRequest_7d000015;
import cn.game.protocol.protobuf.ServerMsg.GamePlayerResponse_7d000016;
import cn.game.protocol.protobuf.ServerMsg.LoginPlayerDeleteRequest_7d000080;
import cn.game.util.ByteHelp;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.GameUtil;
import cn.game.util.JolExclusiveSizeAnalyzer;
import cn.game.util.JolExclusiveSizeAnalyzer.ModuleStat;
import cn.game.util.ai.annotation.AiExport;
import cn.game.util.JsonUtil;
import cn.game.util.RedisUtil;
import cn.game.util.Rnd;
import cn.game.util.ServerType;
import cn.game.util.SpringContextLoader;
import cn.game.util.reflect.MethodUtil;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

public class PlayerHelper {

	private static final Logger log = LoggerFactory.getLogger(PlayerHelper.class);
//	private static final Logger resourceDelLog = LoggerFactory.getLogger("resourceDelLog");
//	private static final Logger levellog = LoggerFactory.getLogger("levelLog");
//	private static final Logger loginlog = LoggerFactory.getLogger("loginLog");
	public static final int REFRESH_TYPE_DAY = 1;
	public static final int REFRESH_TYPE_WEEK = 2;
	public static final int REFRESH_TYPE_MONTH = 3;
	
	private static final int MB = 1024 * 1024;
	private static final int APPROX_WARN_BYTES = 8 * MB;  // 8 MB 预警

    /** 保存/退出维护的专用投递，不建立业务变更作用域；不得用于绕过普通业务写保护。 */
    public static <T> Future<T> submitRecovery(long id, java.util.function.Supplier<Future<T>> action) {
        return submitRecovery(ServerContext.getInstance().getProcessor(), id, action);
    }
    /** 真实processAsync桥接：保留开始前拒绝标记，并跟踪内部Future实际终态。 */
    static <T> Future<T> submitRecovery(cn.game.core.net.process.Processor processor, long id,
            java.util.function.Supplier<Future<T>> action) {
        Promise<T> result = Promise.promise();
        processor.processAsync(id, () -> action.get().onComplete(result), false).onFailure(result::tryFail);
        return result.future();
    }
    /** 独立保存巡检，不依赖玩家登录timer；业务邮箱只负责捕获，事务完成独立推进。 */
    public static long startSaveRiskMonitor() {
        return VxHolder.vertx.setPeriodic(1_000, timerId -> {
            if (!ServerContext.getInstance().isSinglePlayerTable()) { return; }
            sweepSaveRisks(PlayerSaveCoordinator.shared(), ServerContext.getInstance().getProcessor(),
                    PlayerManager.getInstance()::getPlayer, PlayerHelper::saveClientCache);
        });
    }

    /** 生产巡检回调的依赖接缝，按驻留对象而非连接状态恢复保存。 */
    static void sweepSaveRisks(PlayerSaveCoordinator saves, cn.game.core.net.process.Processor processor,
            LongFunction<Player> players, LongFunction<Future<?>> save) {
        saves.sweep((id, task) -> submitRecovery(processor, id, () -> task.get().mapEmpty()), (id, owner) -> {
            if (players.apply(id) != owner) { return Future.failedFuture("OWNER_CHANGED"); }
            return save.apply(id);
        });
    }

	/** 
	 * 判断某个id是不是机器人
	 * @param id
	 * @return
	 */
	public static boolean isRobot(long id) {
		return id < 10000;
	}

	/** 
	 * 判断玩家是否有足够的物品
	 * @param player
	 * @param list entry key:物品id,entry value:数量
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, Collection<? extends Entry<Integer, Integer>> list) {

		if (list == null || list.isEmpty()) {
			return true;
		}
		if (list.size() == 1) {
			Entry<Integer, Integer> only = list.iterator().next();
			return isEnough(player, only.getKey(), only.getValue());
		}
		// 聚合重复 ID 消耗量，防批量列表出现同 ID 重复项时逐项校验通过但扣费阶段半提交失败
		Map<Integer, Long> aggregated = new HashMap<>(list.size() * 2);
		for (Entry<Integer, Integer> entry : list) {
			Integer count = entry.getValue();
			if (count == null || count < 0) {
				return false;
			}
			if (count == 0) {
				continue;
			}
			long prev = aggregated.getOrDefault(entry.getKey(), 0L);
			if (prev > Long.MAX_VALUE - count) {
				return false;
			}
			aggregated.put(entry.getKey(), prev + count);
		}
		return isAggregatedEnough(player, aggregated);
	}

	/** 
	 * 判断玩家是否有足够的物品
	 * @param player
	 * @param map key:物品id, value:数量
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, Map<Integer, Integer> map) {
		if (map == null || map.isEmpty()) {
			return true;
		}
		return isEnough(player, map.entrySet());
	}

	/**
	 * or的关系判断,二维数组中有一个满足就可以,暂时不用了
	 * @param player
	 * @param list
	 * @return
	 */
	@Deprecated
	public static boolean isEnoughOr(Player player, int[][] list) {

		if (list == null || list.length == 0) {
			return true;
		}
		for (int i = 0; i < list.length; i++) {
			if (isEnough(player, list[i])) {
				return true;
			}
		}
		return false;
	}

	/** 
	 * 判断玩家是否有足够的物品
	 * @param player
	 * @param list ，数组0是id，1是数量
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, int[][] list) {

		if (list == null || list.length == 0) {
			return true;
		}
		if (list.length == 1) {
			return isEnough(player, list[0]);
		}
		Map<Integer, Long> aggregated = new HashMap<>(list.length * 2);
		for (int i = 0; i < list.length; i++) {
			int[] row = list[i];
			if (row == null || row.length == 0) {
				continue;
			}
			if ((row.length & 1) != 0) {
				return false;
			}
			for (int j = 0; j < row.length; j += 2) {
				int count = row[j + 1];
				if (count < 0) {
					return false;
				}
				if (count == 0) {
					continue;
				}
				long prev = aggregated.getOrDefault(row[j], 0L);
				if (prev > Long.MAX_VALUE - count) {
					return false;
				}
				aggregated.put(row[j], prev + count);
			}
		}
		return isAggregatedEnough(player, aggregated);
	}

	/** 
	 * 判断玩家是否有足够的物品
	 * @param player
	 * @param list ，数组0是id，1是数量，也可以向后扩展，例如 2是id，3是数量
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, int[] list) {
		if (list == null || list.length == 0) {
			return true;
		}
		if ((list.length & 1) != 0) {
			return false;
		}
		if (list.length == 2) {
			return isEnough(player, list[0], list[1]);
		}
		// 聚合重复 ID 消耗量，防批量数组出现重复键导致逐项检查通过但扣减半提交
		Map<Integer, Long> aggregated = new HashMap<>(list.length);
		for (int i = 0; i < list.length; i += 2) {
			int count = list[i + 1];
			if (count < 0) {
				return false;
			}
			if (count == 0) {
				continue;
			}
			long prev = aggregated.getOrDefault(list[i], 0L);
			if (prev > Long.MAX_VALUE - count) {
				return false;
			}
			aggregated.put(list[i], prev + count);
		}
		return isAggregatedEnough(player, aggregated);
	}

	private static boolean isAggregatedEnough(Player player, Map<Integer, Long> aggregated) {
		for (Entry<Integer, Long> entry : aggregated.entrySet()) {
			if (player.getGoodsModule(entry.getKey()).getCount(entry.getKey()) < entry.getValue()) {
				return false;
			}
		}
		return true;
	}

	/** 
	 * 判断玩家是否有足够的物品
	 * @param player
	 * @param id 物品id，可能是({@link Asset#ID}) 或者是({@link ItemConfig#ID}) ({@link HeroConfig#ID})等等的id
	 * 通过物品id的规则，计算出属于什么物品类型
	 * 所有物品类型 : {@link GoodsTypeEnum#getId()}
	 * @param count
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, int id, int count) {
		return player.getGoodsModule(id).isEnough(id, count);
	}

	/** 
	 * @param player
	 * @param consumeId : {@link ConsumeConfig#ID}
	 * @return
	 */
	@AiExport
	public static boolean isEnough(Player player, int consumeId) {

		if (consumeId == 0) {
			return true;
		}
		ConsumeConfig consumeConfig = ConsumeManager.instance().get(consumeId);

		return isEnough(player, consumeConfig.cost);
	}

	/**
	 * 根据现有的奖励，在给n倍的奖励
	 * @param player
	 * @param rewards
	 * @param multiple
	 * @return
	 */
	public static List<RewardInfo> multipleRewards(Player player, List<RewardInfo> rewards, int multiple) {
		if (rewards == null || rewards.isEmpty() || multiple <= 0) {
			return Collections.emptyList();
		}
		List<RewardInfo> ret = new ArrayList<>();
		Iterator<RewardInfo> iterator = rewards.iterator();
		while (iterator.hasNext()) {
			RewardInfo rewardInfo = (RewardInfo) iterator.next();
			if (rewardInfo.hasItem()) {
				ItemInfo item = rewardInfo.getItem();
				ret.addAll(addResources(player, item.getId(), clampPositiveLongMultiply(item.getCount(), multiple), OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasAsset()) {
				AssetInfo asset = rewardInfo.getAsset();
				ret.addAll(addResources(player, asset.getId(), clampPositiveLongMultiply(asset.getCount(), multiple), OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasGem()) {
				GemInfo asset = rewardInfo.getGem();
				ret.addAll(addResources(player, asset.getConfigId(), multiple, OpType.BattleEndMultipleReward));
			}else if (rewardInfo.hasEquip()) {
				EquipInfo asset = rewardInfo.getEquip();
				ret.addAll(addResources(player, asset.getConfigId(), multiple, OpType.BattleEndMultipleReward));
			}  else if (rewardInfo.hasRole()) {
				HeroInfo info = rewardInfo.getRole();
				ret.addAll(addResources(player, info.getConfigId(), multiple, OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasMergeEquip()) {
				MergeEquipmentInfo info = rewardInfo.getMergeEquip();
				ret.addAll(addResources(player, info.getId(), multiple, OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasHcHero()) {
				HCHeroInfo info = rewardInfo.getHcHero();
				ret.addAll(addResources(player, info.getConfigId(), multiple, OpType.BattleEndMultipleReward));
			}
		}
		return ret;
	}

	private static int clampPositiveLongMultiply(long count, int multiple) {
		if (count <= 0L || multiple <= 0) {
			return 0;
		}
		long maxAllowed = Integer.MAX_VALUE / (long) multiple;
		if (count > maxAllowed) {
			return Integer.MAX_VALUE;
		}
		return (int) (count * (long) multiple);
	}

	/** 
	 * 给某玩家增加物品
	 * @param player
	 * @param id 物品id，可能是({@link Asset#ID}) 或者是({@link ItemConfig#ID}) ({@link HeroConfig#ID})等等的id 
	 * @param value 增加数量
	 * @param opType  操作类型
	 * @param notify   增加后，是否通知客户端
	 * @return
	 */
	@AiExport
	public static List<RewardInfo> addResources(Player player, int id, int value, OpType opType, boolean notify) {
		return addResourcesInternal(player, id, value, opType, notify, false);
	}

	/**
	 * 供 {@code ItemModule} 自动开箱/转币或 {@code HeroModule} 同英雄转碎片等“返回值直接并入外层 {@link #addResources} 列表”的派生加资源入口调用。
	 * 始终经过 {@link cn.game.games.core.guard.ProductionAssetFuse} 与所有权守卫，仅避免外层合并返回列表时重复计账；
	 * 不压制事件监听器（如 {@code LevelUp} / {@code GetItem}）内独立发起的 {@link #addResources} 计账与推送。
	 */
	public static List<RewardInfo> addDerivedResources(Player player, int id, int value, OpType opType) {
		return addResourcesInternal(player, id, value, opType, false, true);
	}

	private static List<RewardInfo> addResourcesInternal(
			Player player,
			int id,
			int value,
			OpType opType,
			boolean notify,
			boolean derivedIntoOuterReturn) {
		cn.game.games.core.guard.ModuleFieldAccessGuard.verifyExplicitMutationOwnership(player, "PlayerHelper#addResources");
		if (value < 0) {
			return Collections.EMPTY_LIST;
		}
		cn.game.games.core.guard.ProductionAssetFuse.checkBeforeAdd(player, id, value, opType);
		List<RewardInfo> rewards = null;
		try {
			GoodsModule goodsModule = player.getGoodsModule(id);
			rewards = goodsModule.addReward(id, value, opType);
			if (!derivedIntoOuterReturn) {
				cn.game.games.core.guard.RequestInvariantAuditor.recordCreditedRewards(player.getPlayerId(), rewards, opType, notify);
			}
			log.info("player[{}] addReward  id[{}]count[{}]opType[{}]", player.getPlayerId(), id, value, opType);
			player.fireAndHandleEvent(EventTypeEnum.GetItem, id, value);
			BIHelper.resourceUpdate(player, id, value, opType, true);
			RequestTraceService.recordResourceEvent(player.getPlayerId(), id, value, true, opType != null ? opType.name() : "None");
			if (!derivedIntoOuterReturn && notify && !rewards.isEmpty()) {
				player.getGameClient().sendProtocol(PbBuilder.buildRewardPush(rewards));
			}
		} catch (cn.game.core.guard.ArchitectureInvariantError
				| cn.game.core.exception.LogicException
				| cn.game.games.core.guard.ProductionAssetFuse.AssetFuseTrippedException e) {
			throw e;
		} catch (Exception e) {
			throw new IllegalArgumentException("添加物品出现异常,id： " + id, e);
		}
		return rewards;
	}

	@AiExport
	public static List<RewardInfo> addResources(Player player, int id, int value, OpType opType) {
		return addResources(player, id, value, opType, false);
	}
	@AiExport
	public static List<RewardInfo> addResources(Player player, int id, int value) {
		return addResources(player, id, value, OpType.None, false);
	}

	/**
	 * 进行某操作时扣除资源，包括所有大类型
	 * @param player
	 * @param id 物品id，可能是({@link Asset#ID}) 或者是({@link ItemConfig#ID}) ({@link HeroConfig#ID})等等的id
	 * @param value
	 * @param mode 数值或当前百分比
	 * @param consumeType
	 * @return
	 */
	@Deprecated
	public static void delResources(Player player, int id, int value, int mode, OpType consumeType) {
		if (value < 0) {
			player.fail(ErrorMsgEnum.resource_not_enough);
		}
		if (value == 0) {
			return ; 
		}
		if (mode != 0) {
			if (value > 100) {
				return;
			}
			long playerValue = player.getGoodsModule(id).getCount(id);
			value = Math.round(playerValue * (100 - value) / 100f);
		}

		delResources(player, id, value, consumeType, true);
	}

	/**
	 * 扣除玩家的物品
	 *
	 * @param player
	 * @param id          物品id，可能是({@link Asset#ID}) 或者是({@link ItemConfig#ID}) ({@link HeroConfig#ID})等等的id
	 * @param value       减少的数量
	 * @param consumeType 消耗类型
	 */
	@AiExport
	public static void delResources(Player player, int id, long value, OpType consumeType) {
		delResources(player, id, value, consumeType, true);
	}

	/** 
	 * 通过消耗表的id，来扣除玩家的物品
	 * @param player
	 * @param consumeId 消耗表的id  {@link ConsumeConfig#ID}
	 * @param consumeType 消耗类型
	 * @return
	 */
	@AiExport
	public static void delResourcesWithConsume(Player player, int consumeId, OpType consumeType) {
		if (consumeId == 0) {
			return;
		}
		ConsumeConfig consumeConfig = ConsumeManager.instance().get(consumeId);
		delResources(player, consumeConfig.cost, consumeType);
	}

	/** 
	 * 通过消耗表的id，来扣除玩家的物品
	 * @param player
	 * @param consumeId 消耗表的id  {@link ConsumeConfig#ID}
	 * @param multiple 倍数
	 * @param consumeType 消耗类型
	 * @return
	 */
	@AiExport
	public static void delResourcesWithConsume(Player player, int consumeId, int multiple, OpType consumeType) {
		if (consumeId == 0) {
			return;
		}
		ConsumeConfig consumeConfig = ConsumeManager.instance().get(consumeId);
		int[][] arrayMultiple = GameUtil.arrayMultiple(consumeConfig.cost, multiple);
		delResources(player, arrayMultiple, consumeType);
	}

	/**
	 * 进行某操作时扣除资源，包括所有大类型
	 *
	 * @param player
	 * @param id          物品id，可能是({@link Asset#ID}) 或者是({@link ItemConfig#ID}) ({@link HeroConfig#ID})等等的id
	 * @param value       减少的数量
	 * @param consumeType 消耗类型
	 * @param notify      是否通知客户端  如果直接调用该方法不涉及合并问题则传true, 如果涉及合并则传false，合并后需要推送协议SpendPush_55001501
	 */
	@AiExport
	public static void delResources(Player player, int id, long value, OpType consumeType, boolean notify) {
		cn.game.games.core.guard.ModuleFieldAccessGuard.verifyExplicitMutationOwnership(player, "PlayerHelper#delResources");

		if (value < 0) {
			player.fail(ErrorMsgEnum.resource_not_enough);
		}
		if (value == 0) {
			return ; 
		}
		// 公会贡献度
		GoodsModule goodsModule = player.getGoodsModule(id);
		boolean ret = goodsModule.del(id, value, consumeType);
		if (ret) {
			cn.game.games.core.guard.RequestInvariantAuditor.recordDebitedResource(player.getPlayerId(), id, value, consumeType);
			player.fireAndHandleEvent(EventTypeEnum.CostItem, id, (int) value);
//			resourceDelLog.info("opType[resourceDel]playerId[{}]resourceId[{}]value[{}]consumeType[{}]", player.getPlayerId(), id, value,
//					consumeType == null ? "NO_DEFINE" : consumeType.getName());
			if (notify) {
				GoodsUpdatePush_55003501.Builder updatePush = GoodsUpdatePush_55003501.newBuilder();
				long curCount = goodsModule.getCount(id); 
				updatePush.addUpdate(PbBuilder.buildGoodsInfo(id, curCount));
				player.getGameClient().sendProtocol(updatePush.build());
				
//				SpendPush_55001501.Builder spendPush = SpendPush_55001501.newBuilder();
//				spendPush.addSpend(PbBuilder.buildGoodsInfo(id, value));
//				player.getGameClient().sendProtocol(spendPush.build());
			}
			BIHelper.resourceUpdate(player, id, value, consumeType, false);
			RequestTraceService.recordResourceEvent(player.getPlayerId(), id, value, false, consumeType != null ? consumeType.name() : "None");
			return;
		}
		player.fail(ErrorMsgEnum.resource_not_enough);
	}

	/**
	 * 进行某操作时扣除资源，包括所有大类型
	 * @param player 玩家
	 * @param list，entry key:物品id,entry value:数量
	 * @param consumeType 消耗类型
	 */
	@AiExport
	public static void delResources(Player player, Collection<? extends Entry<Integer, Integer>> list, OpType consumeType) {

		if (list == null || list.isEmpty()) {
			return;
		}

//		long curCount = goodsModule.getCount(id); 
//		updatePush.addUpdate(PbBuilder.buildGoodsInfo(id, curCount));
//		player.getGameClient().sendProtocol(updatePush.build());
		
		if (isEnough(player, list)) {
			
			GoodsUpdatePush_55003501.Builder updatePush = GoodsUpdatePush_55003501.newBuilder();
//			SpendPush_55001501.Builder spendPush = SpendPush_55001501.newBuilder();
			for (Entry<Integer, Integer> entry : list) {
				if (entry.getValue() <= 0) {
					continue;
				}
				delResources(player, entry.getKey(), entry.getValue(), consumeType, false);
				GoodsModule goodsModule = player.getGoodsModule(entry.getKey());
//				spendPush.addSpend(PbBuilder.buildGoodsInfo(entry.getKey(), entry.getValue()));
				updatePush.addUpdate(PbBuilder.buildGoodsInfo(entry.getKey(), goodsModule.getCount(entry.getKey())));
			}
			if (updatePush.getUpdateCount()> 0) {
				player.getGameClient().sendProtocol(updatePush.build());
			}
//			if (spendPush.getSpendCount() > 0) {
//				player.getGameClient().sendProtocol(spendPush.build());
//			}
			return;
		}
		player.fail(ErrorMsgEnum.resource_not_enough);
	}

	/**
	 * 进行某操作时扣除资源，包括所有大类型
	 * @param player
	 * @param map，key:物品id,value:数量
	 * @param consumeType 消耗类型
	 * @throws LogicException 当资源不足时，默认抛出异常中断当前流程，如果不想出现异常，需要先调用isEnough 方法进行判断
	 */
	@AiExport
	public static void delResources(Player player, Map<Integer, Integer> map, OpType consumeType) {

		if (map == null || map.isEmpty()) {
			return;
		}
		delResources(player, map.entrySet(), consumeType);
	}

	/** 
	 * 进行某操作时扣除资源，包括所有大类型
	 * @param player
	 * @param list ，数组0是id，1是数量
	 * @param consumeType
	 * @return
	 */
	@AiExport
	public static void delResources(Player player, int[][] list, OpType consumeType) {

		if (list == null || list.length == 0) {
			return;
		}
		if (isEnough(player, list)) {
			GoodsUpdatePush_55003501.Builder updatePush = GoodsUpdatePush_55003501.newBuilder();
//			SpendPush_55001501.Builder spendPush = SpendPush_55001501.newBuilder();
			for (int i = 0; i < list.length; i++) {
				for (int j = 0; j < list[i].length; j += 2) {
					if (list[i][j + 1] <= 0) {
						continue;
					}
					delResources(player, list[i][j], list[i][j + 1], consumeType, false);
//					spendPush.addSpend(PbBuilder.buildGoodsInfo(list[i][j], list[i][j + 1]));
					GoodsModule goodsModule = player.getGoodsModule(list[i][j]);
					updatePush.addUpdate(PbBuilder.buildGoodsInfo(list[i][j], goodsModule.getCount(list[i][j])));
				}
			}
//			if (spendPush.getSpendCount() > 0) {
//				player.getGameClient().sendProtocol(spendPush.build());
//			}
			if (updatePush.getUpdateCount() > 0) {
				player.getGameClient().sendProtocol(updatePush.build());
			}
			return;
		}
		player.fail(ErrorMsgEnum.resource_not_enough);
	}

	/** 
	 * 进行某操作时扣除资源，包括所有大类型
	 * @param player
	 * @param list ，数组0是id，1是数量,也可以向后扩展，例如 2是id，3是数量
	 * @param consumeType
	 * @throws LogicException 当资源不足时，默认抛出异常中断当前流程，如果不想出现异常，需要先调用isEnough 方法进行判断
	 */
	@AiExport
	public static void delResources(Player player, int[] list, OpType consumeType) {

		if (list == null || list.length == 0) {
			return;
		}
		if (isEnough(player, list)) {
//			SpendPush_55001501.Builder spendPush = SpendPush_55001501.newBuilder();
			GoodsUpdatePush_55003501.Builder updatePush = GoodsUpdatePush_55003501.newBuilder();
			for (int j = 0; j < list.length; j += 2) {
				if (list[j + 1] <= 0) {
					continue;
				}
				delResources(player, list[j], list[j + 1], consumeType, false);
//				spendPush.addSpend(PbBuilder.buildGoodsInfo(list[j], list[j + 1]));
				GoodsModule goodsModule = player.getGoodsModule(list[j]);
				updatePush.addUpdate(PbBuilder.buildGoodsInfo(list[j], goodsModule.getCount(list[j])));
			}
//			if (spendPush.getSpendCount() > 0) {
//				player.getGameClient().sendProtocol(spendPush.build());
//			}
			if (updatePush.getUpdateCount() > 0) {
				player.getGameClient().sendProtocol(updatePush.build());
			}
			return;
		}
		player.fail(ErrorMsgEnum.resource_not_enough);
	}

	/**
	 * 根据奖励id，增加所有物品
	 * @param player
	 * @param randomRewardId  {@link RandomGivenConfig#ID}
	 * @return
	 */
	@AiExport
	public static List<RewardInfo> addReward(Player player, int randomRewardId, OpType opType) {
		return addReward(player, randomRewardId, 0, opType);
	}

	/**
	 * 根据奖励id，增加所有物品,带加成
	 * @param player
	 * @param randomRewardId  {@link RandomGivenConfig#ID}
	 * @param additionValue,额外增加的数量加成， 除以10000
	 * @return
	 */
	@AiExport
	public static List<RewardInfo> addReward(Player player, int randomRewardId, int additionValue, OpType opType) {
		List<Goods> randomReward = randomReward(randomRewardId);
		if (additionValue > 0) {
			for (Goods goods : randomReward) {
				long baseCount = goods.getCount();
				if (baseCount > 0L) {
					long bonus = (long) Math.floor(((double) baseCount) * ((double) additionValue) / 10000.0d);
					long total = baseCount + Math.max(0L, bonus);
					goods.setCount(total >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total);
				}
			}
		}
		List<RewardInfo> resources = addGoods(player, randomReward, opType);
		return resources;
	}

	/**
	 * 只是随机出来具体的奖励，不加到玩家身上,较少直接用到
	 * @param randomRewardId {@link RandomGivenConfig#ID}
	 * @return
	 */
	@AiExport
	public static List<Goods> randomReward(int randomRewardId) {
		if (randomRewardId <= 0) {
			return Collections.EMPTY_LIST;
		}
		List<Goods> ret = new ArrayList<>();
		RandomGivenConfig randomGivenConfig = RandomGivenManager.instance().get(randomRewardId);
		for (int[] rewardInfo : randomGivenConfig.MustGiven) {
			for (int i = 0; i < rewardInfo.length; i += 2) {
				Goods goods = new Goods(rewardInfo[i], rewardInfo[i + 1]);
				ret.add(goods);
			}
		}
		if (randomGivenConfig.RandomNumber.length > 0) {
			int randomCount = 0;
			if (randomGivenConfig.RandomNumber.length == 1) {
				randomCount = randomGivenConfig.RandomNumber[0];
			} else if (randomGivenConfig.RandomNumber.length == 2) {
				randomCount = Rnd.get(randomGivenConfig.RandomNumber[0], randomGivenConfig.RandomNumber[1]);
			} else {
				throw new IllegalArgumentException("RandomGiven奖励数量貌似不对：  " + randomGivenConfig.ID);
			}
			for (int i = 0; i < randomCount; i++) {
				int randomIndex = Rnd.randomIndex(randomGivenConfig.RandomParameterWeight);
				int group = randomGivenConfig.RandomParameterGroupId[randomIndex];
				List<RandomGroupConfig> randomGroupIDList = RandomGroupManager.instance().getRandomGroupIDList(group);
				RandomGroupConfig groupConfig = Rnd.randomWeighableElement(randomGroupIDList);

				Goods goods = new Goods(groupConfig.AssetID, Rnd.randomInRange(groupConfig.Several));
				ret.add(goods);
			}
		}
		for (int i = 0; i < randomGivenConfig.FixedNumRandomDrop.length; i++) {
			int group = randomGivenConfig.FixedNumRandomDrop[i][0];
			int randomDropCount = randomGivenConfig.FixedNumRandomDrop[i][1];
			List<RandomGroupConfig> randomGroupIDList = RandomGroupManager.instance().getRandomGroupIDList(group);
			for (int j = 0; j < randomDropCount; j++) {
				RandomGroupConfig groupConfig = Rnd.randomWeighableElement(randomGroupIDList);
				Goods goods = new Goods(groupConfig.AssetID, Rnd.randomInRange(groupConfig.Several));
				ret.add(goods);
			}
		}
		return ret;
	}

	/**
	 * 上线时刷新数据
	 * @param player
	 */
	public static void refresh(Player player) {
		refreshDay(player);
		refreshFiveDay(player);
		refreshWeek(player);
		refreshMonth(player);
	}

	/**
	 * 初始化新角色数据，角色第一次创建时需要调用此方法
	 * @param player
	 */
	public static void initNewPlayerData(Player player) {
		Long playerId = player.getData().getPlayerId();
		log.info("首次初始化角色playerId={}", playerId);
		player.fireAndHandleEvent(EventTypeEnum.PLAYER_INIT);

		// 对模块数据初始化顺序有要求的，其他模块需要的， 一些基础数据尽量放到这里初始化。
		player.getPlayerModule().initLevel();

		player.fireAndHandleEvent(EventTypeEnum.PLAYER_CREATE);

		if (ServerContext.getInstance().getRunMode().isPressure()) {
			TestHelper.setMaxCurrency(player, OpType.PressureTest);
		}
		GameLogger.rolebuild(player);
		GameSSLogger.getInstance().teFlush();
	}

	/**
	 * 登陆后进行一些初始化操作，例如刷新离线数据、初始化定时任务等等,
	 * 创建新玩家后，也会执行此方法;
	 * @param player
	 */
	public static void initAfterLogin(Player player) {
        PlayerWriteGuard.run(player, () -> initAfterLoginGuarded(player));
    }
    /** 已进入玩家写入作用域的登录初始化。 */
    private static void initAfterLoginGuarded(Player player) {
		player.fireAndHandleEvent(EventTypeEnum.LoginStart);

		long playerId = player.getData().getPlayerId();
		player.getData().setLoginDate(DateUtil.getStringDate());

		PlayerHelper.refresh(player);

		// player 表，定时保存
//		OnLineTaskManager.getInstance().addScheduledTasksAtFixedRate(playerId, () -> {
//			PlayerHelper.addTask(playerId, r -> {
//				PlayerManager.getInstance().saveClientCache(playerId);
//			}) ;
//		}, Config.ONELINE_SAVE, Config.ONELINE_SAVE);
		player.setPeriodicTask(Config.ONLINE_SAVE * 1000, r -> {
			AttrModule attrModule = player.getAttrModule();
			attrModule.calcPower();
            // 独立表仍沿用原有定时保存；聚合表由独立风险巡检提前保存。
            if (!ServerContext.getInstance().isSinglePlayerTable()) {
                saveClientCache(player.getPlayerId()).onFailure(failure -> log.warn("独立表定时保存失败 playerId={}", playerId, failure));
            }
			PlayerHelper.saveSimplePlayerToRedis(player);
		});
		// 上线后生成自己的简单信息
//		try {
//			PlayerManager.getInstance().getAndLoadSimplePlayer(playerId);
//		} catch (Exception e) {
//			e.printStackTrace();
//		}
		player.fireAndHandleEvent(EventTypeEnum.LoginFinish);
		player.fireAndHandleEvent(EventTypeEnum.LoginSuccess);
		Collection<BasePlayerModule> allModule = player.getAllModule();
		for (BasePlayerModule basePlayerModule : allModule) {
			basePlayerModule.onLogin();
		}
		player.setIslogining(false);
		GameLogger.login(player);
		GameLogger.rolelogin(player);
		GameLogger.login_wxxcx(player);

//		levellog.info("opType[levelUp]playerId[{}]newLevel[{}]", player.getPlayerId(), player.getLevel());
//		loginlog.info("opType[gameLogin]playerId[{}]isCreate[{}]isLogin[{}]onlineTime[{}]", player.getPlayerId(), true, true, 0);
	}

	public static void refreshDay(Player player) {
		// int nowDay =
		// util.DateUtil.getDay(GlobalFormulaManager.getInstance().getInt("globalResetTime"));
		// 几点刷新天
		// int nowDay = util.DateUtil.getDay(5);
		int nowDay = DateUtil.getDay();
		if (nowDay == player.getData().getRefreshDay()) {
			return;
		}
		if (player.getData().getRefreshDay() > nowDay) {
			log.warn("检测到玩家跨天刷新日超前于当前虚拟时钟 playerId={}, playerRefreshDay={}, currentDay={}", player.getData().getPlayerId(), player.getData().getRefreshDay(), nowDay);
		}
		long playerId = player.getData().getPlayerId();
		log.info("new day refresh player:" + playerId);
		// 各个模块各自刷新（包裹幂等重置作用域，仅吸收干净模块的跨天重置且不洗白已有脏改）
		cn.game.games.core.guard.RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
			player.fireAndHandleEvent(EventTypeEnum.NewDay);
			player.getData().setRefreshDay(nowDay);
		});

		log.info("new day refresh player:" + playerId + " succ");
	}

	public static void refreshWeek(Player player) {
		// int nowDay =
		// util.DateUtil.getDay(GlobalFormulaManager.getInstance().getInt("globalResetTime"));
		// 几点刷新天
		int nowWeek = DateUtil.getWeek();
		if (nowWeek == player.getData().getRefreshWeek()) {
			return;
		}
		long playerId = player.getData().getPlayerId();
		log.info("new week refresh player:" + playerId);

		cn.game.games.core.guard.RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
			player.fireAndHandleEvent(EventTypeEnum.NewWeek);
			player.getData().setRefreshWeek(nowWeek);
		});

		log.info("new week refresh player:" + playerId + " succ");

	}

	public static void refreshMonth(Player player) {
		int nowMonth = DateUtil.getMonth();
		// 设置参数
		if (player.getData().getRefreshMonth() == 0) {
			cn.game.games.core.guard.RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
				player.getData().setRefreshMonth(nowMonth);
			});
			return;
		}
		if (nowMonth == player.getData().getRefreshMonth()) {
			return;
		}
		long playerId = player.getData().getPlayerId();
		log.info("new month refresh player:" + playerId);
		cn.game.games.core.guard.RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
			player.fireAndHandleEvent(EventTypeEnum.NewMonth);
			player.getData().setRefreshMonth(nowMonth);
		});
		log.info("new month refresh player:" + playerId + " succ");

	}

	public static void refreshFiveDay(Player player) {
		// 每天早晨5点刷新
		long playerId = player.getData().getPlayerId();
		int fiveTime = (int) (DateUtil.getDayHourTimestamp(5) / 1000);

		if (player.getData().getRefreshFiveDay() >= fiveTime) {
			return;
		}

		int secord = fiveTime - player.getData().getRefreshFiveDay();

		long nowTime = DateUtil.currentTimeSeconds();

		// 判断必须要跨一天以上才可以刷
		int refTime = fiveTime;

		if (nowTime < fiveTime) {

			refTime = (int) (fiveTime - DateUtil.DAY_SECONDS);

			if (secord == DateUtil.DAY_SECONDS) {
				return;
			}
		}
		final int finalRefTime = refTime;
		cn.game.games.core.guard.RequestInvariantAuditor.runIdempotentLazyReset(player, () -> {
			player.fireAndHandleEvent(EventTypeEnum.NewDay5);
			player.getData().setRefreshFiveDay(finalRefTime);
		});

		log.info("new day five clock refresh player:" + playerId + " succ");
	}

	/**
	 * 一次性增加多个奖励
	 * @param player
	 * @param goods
	 * @return
	 */
	@AiExport
	public static List<RewardInfo> addResources(Player player, List<Goods> goods, OpType opType) {
		List<RewardInfo> rewardItems = new ArrayList<>();
		if (goods != null && goods.size() > 0) {
			for (Goods g : goods) {

				List<RewardInfo> rewardItem = addResources(player, g.getId(), g.getCount(), opType, false);
				rewardItems.addAll(rewardItem);
			}
//			PlayerHelper.sendProtocol(player.getPlayerId(), RewardMsg.RewardPush_55000501.newBuilder().addAllRewards(rewardItems));
		}
		return rewardItems;
	}

	@AiExport
	public static List<RewardInfo> addResources(Player player, int[][] rewards, OpType opType) {
		return addResources(player, rewards, opType, false);
	}
	@AiExport
	public static List<RewardInfo> addGoods(Player player, List<Goods> goods, OpType opType) {
		if (goods == null || goods.isEmpty()) {
			return Collections.EMPTY_LIST;
		}
		List<RewardInfo> ret = new ArrayList<>();
		for (Goods g : goods) {
			ret.addAll(addResources(player, g.getId(), g.getCount(), opType));
		}
		return ret;
	}
	@AiExport
	public static List<RewardInfo> addResources(Player player, int[][] rewards, OpType opType, boolean notify) {
		if (rewards != null && rewards.length > 0) {
			List<RewardInfo> rewardItems = new ArrayList<>();
			for (int i = 0; i < rewards.length; i++) {
				for (int j = 0; j < rewards[i].length; j += 2) {
					List<RewardInfo> rewardItem = addResources(player, rewards[i][j], rewards[i][j + 1], opType, false);
					rewardItems.addAll(rewardItem);
				}
			}
			if (notify) {
				player.getGameClient().sendProtocol(RewardMsg.RewardPush_55000501.newBuilder().addAllRewards(rewardItems));
			}
			return rewardItems;
		}
		return Collections.EMPTY_LIST;
	}

	@AiExport
	public static List<RewardInfo> addResources(Player player, int[] rewards, OpType opType) {

		if (rewards == null || rewards.length == 0) {
			return Collections.EMPTY_LIST;
		}
		if (rewards.length > 2) {
			List<RewardInfo> ret = new ArrayList<>();
			for (int i = 0; i < rewards.length - 1; i += 2) {
				ret.addAll(addResources(player, rewards[i], rewards[i + 1], opType));
			}
			return ret;
		}
		return addResources(player, rewards[0], rewards[1], opType);
	}

	/**
	 * 一次性增加多个奖励，增加完奖励后推送给客户端一次。
	 * @param player
	 * @param rewards
	 * @return
	 */
	@AiExport
	public static List<RewardInfo> addResources(Player player, Collection<? extends Entry<Integer, Integer>> rewards, OpType opType) {
		if (rewards != null && rewards.size() > 0) {
			List<RewardInfo> rewardItems = new ArrayList<>();
			for (Entry<Integer, Integer> pair : rewards) {
				List<RewardInfo> rewardItem = addResources(player, pair.getKey(), pair.getValue(), opType, false);
				rewardItems.addAll(rewardItem);
			}
			PlayerHelper.sendProtocol(player.getPlayerId(), RewardMsg.RewardPush_55000501.newBuilder().addAllRewards(rewardItems));
			return rewardItems;
		}
		return Collections.EMPTY_LIST;
	}

	@AiExport
	public static List<RewardInfo> addResources(Player player, Map<Integer, Integer> map, OpType opType) {
		if (map == null || map.isEmpty()) {
			return Collections.EMPTY_LIST;
		}
		return addResources(player, map.entrySet(), opType);
	}

	/**
	 * 主动给玩家发送消息
	 * @param playerId
	 * @param message
	 */
	@AiExport
	public static void sendProtocol(long playerId, Object message) {
		GameClient gameClientByPlayer = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (gameClientByPlayer != null) {
			gameClientByPlayer.sendProtocol(message);
		}
	}

	/** 
	 * 给玩家发消息，带错误码
	 * @param playerId
	 * @param message 消息
	 * @param errorCode 错误码
	 */
	@AiExport
	public static void sendProtocol(long playerId, Object message, int errorCode) {
		GameClient gameClientByPlayer = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (gameClientByPlayer != null) {
			gameClientByPlayer.sendProtocol(message, errorCode);
		}
	}

	/** 
	 * 给玩家发默认的错误消息，带错误码
	 * @param playerId
	 * @param errorCode 	    错误码
	 */
	@AiExport
	public static void sendErrorProtocol(long playerId, int errorCode) {
		GameClient gameClientByPlayer = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (gameClientByPlayer != null) {
			gameClientByPlayer.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), errorCode);
		}
	}

	/**
	 * 给某玩家发送一个待处理的消息
	 * @param playerId
	 * @param message
	 * @param discardWhenOffline true，如果玩家不在线，就丢弃消息。 false，玩家离线也需要处理，一般是记录下来上线处理
	 * @return Future,如果发到别的服务器处理，null，不用后续处理。
	 */
	@Deprecated
	public static Future<GamePlayerResponse_7d000016> sendRemotePlayer(long playerId, Object message, boolean discardWhenOffline) {
		if (!PlayerManager.getInstance().isOnline(playerId) && discardWhenOffline) {
			return null;
		}
		if (PlayerManager.getInstance().isOnline(playerId)) {
			// 发给所在服务器处理。
			String serverId = PlayerManager.getInstance().getServerId(playerId);
			if (StringUtils.isEmpty(serverId)) {
				serverId = ServerContext.getInstance().getServerId();
			}
			Message m = null;
			if (message instanceof Message) {
				m = (Message) message;
			} else if (message instanceof Builder) {
				m = (Message) ((Builder) message).build();
			} else {
				throw new IllegalArgumentException("not support message ：" + message);
			}

			int msgId = PbProtocol.getInstance().getMsgId(message.getClass().getSimpleName());
			GamePlayerRequest_7d000015 gamePlayerRequest_7d000015 = GamePlayerRequest_7d000015.newBuilder()
					.setPlayerId(playerId)
					.setId(msgId)
					.setData(m.toByteString())
					.build();
			Future<GamePlayerResponse_7d000016> requestRemoteServer = VxHolder.requestRemoteServer(serverId, gamePlayerRequest_7d000015);
			requestRemoteServer.onSuccess(resp -> {
				int errorCode = resp.getErrorCode();
				if (errorCode == ErrorMsgEnum.not_online.getId()) {
					PlayerManager.getInstance().resetOnline(playerId);
				}
			}).onFailure(e -> {
				log.error("sendRemotePlayer to server: " + playerId, e);
			});
			return requestRemoteServer;

		} else {
			// TODO 当前server保存任务到db,加分布式锁。
			return null;
		}
	}

	/**
	 * 给某在线玩家推送一个消息，如果玩家不在线，可以丢弃消息。
	 * 玩家不一定在某个服务器。 
	 * @param playerId 	    玩家id
	 * @param message 	    消息
	 */
	public static void sendOnlinePlayer(long playerId, Object message) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		// 在当前服务器
		if (player != null) {
			GameClient gameClient = player.getGameClient();
			if (gameClient != null) {
				gameClient.sendProtocol(message);
			}
			return;
		}

		// 发给所在服务器处理。
		String serverId = PlayerManager.getInstance().getServerId(playerId);
		if (StringUtils.isEmpty(serverId)) {
			// 玩家不在线
			return;
		}
		Message m = null;
		if (message instanceof Message) {
			m = (Message) message;
		} else if (message instanceof Builder) {
			m = (Message) ((Builder) message).build();
		} else {
			throw new IllegalArgumentException("not support message ：" + message);
		}

		sendToRemotePlayer(playerId, serverId, m);

	}

	/**
	 * 将消息发送给指定服务器的玩家，不需要返回消息
	 * @param playerId
	 *            目标玩家id
	 * @param message
	 * @param serverId
	 *            目标服务器id
	 */
	@AiExport
	public static void sendToRemotePlayer(long playerId, String serverId, Message message) {
		int msgId = PbProtocol.getInstance().getMsgId(message.getClass().getSimpleName());
		GamePlayerPush_7d000100.Builder builder = GamePlayerPush_7d000100.newBuilder();

		builder.setData(message.toByteString());
		builder.setId(msgId);
		builder.setPlayerId(playerId);

		VxHolder.sendRemoteServer(serverId, builder.build());

	}

	/**
	 * 将消息广播给跨服玩家（单向发送，不分配 EventBus 应答处理器与超时定时器）。
	 * @param message
	 * @param playerIds
	 * @param serverIds
	 */
	@AiExport
	public static void sendToRemotePlayers(Message message, List<Long> playerIds, List<String> serverIds) {
		int msgId = PbProtocol.getInstance().getMsgId(message.getClass().getSimpleName());

		for (int i = 0; i < playerIds.size(); i++) {
			GamePlayerPush_7d000100.Builder builder = GamePlayerPush_7d000100.newBuilder();

			builder.setData(message.toByteString());
			builder.setId(msgId);
			builder.setPlayerId(playerIds.get(i));
			VxHolder.sendRemoteServer(serverIds.get(i), builder.build());
		}
	}

	/**
	 * 是否满足所有条件
	 * @param player
	 * @param conditions 待检查条件，  {@link ConditionConfig#ID}
	 * @return
	 */
	@AiExport
	public static boolean checkCondition(Player player, int... conditions) {

		return checkCondition(player, false, conditions);
	}

	/**
	 * 是否满足所有条件
	 * @param player
	 * @param conditions 待检查条件，  {@link ConditionConfig#ID}
	 * @param or 是否满足任意条件即可
	 *            
	 * @return true,如果满足任意条件
	 */
	@AiExport
	public static boolean checkCondition(Player player, boolean or, int... conditions) {

		if (conditions == null || conditions.length == 0) {
			return true;
		}
		if (or) {
			for (Integer e : conditions) {
				if (checkCondition(player, e)) {
					return true;
				}
			}
		} else {
			for (Integer e : conditions) {
				if (!checkCondition(player, e)) {
					return false;
				}
			}
			return true;
		}
		return false;
	}

	/**
	 * 基础的条件检查
	 * @param player
	 * @param condition 待检查条件，  {@link ConditionConfig#ID}
	 * @return
	 */
	@AiExport
	public static boolean checkCondition(Player player, int condition) {
		if (condition == 0) { // 一般认为没有配置条件，默认符合。
			return true;
		}
		if (player != null && cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isConditionBypassEnabled(player.getPlayerId())) {
			return true;
		}
		ConditionConfig conditionConfig = ConditionManager.instance().get(condition);
		long conditionCount = getConditionCount(player, condition); 
		return operator(conditionCount, conditionConfig.numParam, conditionConfig.operator) ; 
	}

	/**
	 * 获取某条件的计数，一般是根据当前数据直接可以获得的，或者是累计计数等，不需要额外条件的。
	 * @param player
	 * @param condition 待检查条件，  {@link ConditionConfig#ID}
	 * @return
	 */
	@AiExport
	public static long getConditionCount(Player player, int condition) {
		if (condition == 0) {
			return 0;
		}
		ConditionConfig conditionConfig = ConditionManager.instance().get(condition);

		ConditionTypeEnum type = ConditionTypeEnum.get(conditionConfig.type);
		if (type.countType == 0) {
			throw new IllegalArgumentException(condition + " 计数类型是0，只能从任务处获取数据");
		}
		
		AbstractCondition conditionInstance = ClassManager.getInstance().getCachedConditionClassInstance(type.ID);
		if (conditionInstance != null) {
			return conditionInstance.getValue(player, conditionConfig);
		}

		if (type.countType == 2) {
			// 默认从通用计数中获取
			return player.getCountingModule().getCount(condition);
		}
		throw new IllegalArgumentException(" not suport condition  " + type);
	}

	public static boolean operator(long value, long configValue, int operator) {
		return switch (operator) {
		case 0 -> value >= configValue;
		case 1 -> value <= configValue;
		case 2 -> value > configValue;
		case 3 -> value < configValue;
		case 4 -> value == configValue;
		case 5 -> value != configValue;
		default -> false;
		};
	}

	/**
	 * 重连（强制校验会话解析出的账号 {@code userId} 与目标在线角色归属一致，杜绝任意会话劫持）。
	 *
	 * @param newGameClient 新连接
	 * @param reconnect 客户端传递的参数，是否是重连
	 * @param playerId 角色 ID
	 * @param account 账号上下文
	 * @param userId 经登录服验签得到的账号 UID
	 * @return 是否重连成功
	 */
	public static boolean reconnect(GameClient newGameClient, boolean reconnect, long playerId, Account account, long userId) {
		if (playerId <= 0L) {
			return false;
		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return false;
		}
		// 统一切入目标玩家串行邮箱执行重连，杜绝匿名邮箱池线程并发改写玩家连接/账号状态
		return PlayerWriteGuard.callInPlayerMailbox(player, () -> {
			if (PlayerManager.getInstance().getPlayer(playerId) != player) {
				return false;
			}
			return reconnectGuarded(newGameClient, reconnect, playerId, account, userId, player);
		});
	}

	/** 已检查写保护的重连流程，必须由玩家邮箱调用。 */
	private static boolean reconnectGuarded(GameClient newGameClient, boolean reconnect, long playerId, Account account, long userId, Player player) {
		if (player.getData() == null || userId <= 0L || player.getData().getUid() != userId) {
			log.warn("拒绝非法重连/顶号：账号归属不匹配 playerId={}, reqUid={}, ownerUid={}",
					playerId, userId, player.getData() != null ? player.getData().getUid() : -1L);
			throw new LogicException(ErrorMsgEnum.player_check_error);
		}
		if (PlayerManager.getInstance().isForbidAccount(player.getPlayerId())) {
			throw new LogicException(ErrorMsgEnum.login_forbidden);
		}
		GameClient oldGameClient = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (oldGameClient == null) {
			log.warn("reconnect warn, oldGameClient is null playerId:" + playerId);
			newGameClient.setPlayerId(playerId);
		} else {
			if (oldGameClient != newGameClient) {
				// 可能不同设备登录同一账号,应该退出老的GameClient
				if (reconnect) {
					newGameClient.copy(oldGameClient);
				} else {
					newGameClient.copyClintLoign(oldGameClient);
				}
				GameClientManager.getInstance().removeGameClient(oldGameClient, LogoutType.Reconnect);
			}
		}
		GameClientManager.getInstance().addGameClientSession(newGameClient);
		GameClientManager.getInstance().addGameClientPlayer(newGameClient);

		player.setAccount(account);
		player.setGameClient((GameClient) newGameClient);
		player.setIslogouting(false);
		player.setOnline(true);
		if (reconnect) {
			player.fireAndHandleEvent(EventTypeEnum.Reconnect);
		} else {
			player.fireAndHandleEvent(EventTypeEnum.Relogin);
			player.fireAndHandleEvent(EventTypeEnum.LoginSuccess);
		}
		PlayerLoginResponse_01000002.Builder resp2 = PlayerLoginResponse_01000002.newBuilder();
		resp2.setReconnect(reconnect);
		resp2.setInfo(PbBuilder.buildPlayerInfo(player));
		resp2.setTime(DateUtil.currentTimeMillis() + "");
		newGameClient.sendProtocol(resp2);
		return true;
	}

	/**
	 * 旧重连协议入口（强制校验账号归属与封禁状态）。
	 *
	 * @param newGameClient 新连接
	 * @param reconnect 是否断线重连
	 * @param playerId 角色 ID
	 * @param userId 经登录服验签得到的账号 UID
	 * @return 是否重连成功
	 */
	public static boolean reconnectNew(GameClient newGameClient, boolean reconnect, long playerId, long userId) {
		if (playerId <= 0L) {
			return false;
		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return false;
		}
		return PlayerWriteGuard.callInPlayerMailbox(player, () -> {
			if (PlayerManager.getInstance().getPlayer(playerId) != player) {
				return false;
			}
			return reconnectNewGuarded(newGameClient, reconnect, playerId, userId, player);
		});
	}

	/** 已检查写保护的旧重连协议实现，只能在玩家邮箱内调用。 */
	private static boolean reconnectNewGuarded(GameClient newGameClient, boolean reconnect, long playerId, long userId, Player player) {
		if (player.getData() == null || userId <= 0L || player.getData().getUid() != userId) {
			log.warn("拒绝非法旧协议重连：账号归属不匹配 playerId={}, reqUid={}, ownerUid={}",
					playerId, userId, player.getData() != null ? player.getData().getUid() : -1L);
			throw new LogicException(ErrorMsgEnum.player_check_error);
		}
		if (PlayerManager.getInstance().isForbidAccount(player.getPlayerId())) {
			throw new LogicException(ErrorMsgEnum.login_forbidden);
		}
		GameClient oldGameClient = GameClientManager.getInstance().getGameClientByPlayer(playerId);
		if (oldGameClient == null) {
			log.warn("reconnect warn, oldGameClient is null playerId:" + playerId);
			newGameClient.setPlayerId(playerId);
		} else {
			if (oldGameClient != newGameClient) {
				// 可能不同设备登录同一账号,应该退出老的GameClient
				if (reconnect) {
					newGameClient.copy(oldGameClient);
				} else {
					newGameClient.copyClintLoign(oldGameClient);
				}
				GameClientManager.getInstance().removeGameClient(oldGameClient, LogoutType.Reconnect);
			}
		}
		GameClientManager.getInstance().addGameClientSession(newGameClient);
		GameClientManager.getInstance().addGameClientPlayer(newGameClient);
		
		player.setGameClient((GameClient) newGameClient);
		player.setIslogouting(false);
		player.setOnline(true);
		if (reconnect) {
			player.fireAndHandleEvent(EventTypeEnum.Reconnect);
		} else {
			player.fireAndHandleEvent(EventTypeEnum.Relogin);
			player.fireAndHandleEvent(EventTypeEnum.LoginSuccess);
		}
		PlayerLoginResponse_01000002.Builder resp2 = PlayerLoginResponse_01000002.newBuilder();
		resp2.setReconnect(reconnect);
		resp2.setInfo(PbBuilder.buildPlayerInfo(player));
		resp2.setTime(DateUtil.currentTimeMillis() + "");
		newGameClient.sendProtocol(resp2);
		return true;
	}

	public static Future<Player> startLoadPlayerFromDb(GameClient gameClient, PlayerData dbPlayer, Account account) {
		Player player = createPlayer(dbPlayer, account, gameClient);
		return selectPlayerModuleData(player).compose(PlayerHelper::initPlayerData);
	}

	/** 
	 * 只是查询构造出来player对象，不做任何初始化操作
	 * 注意这里将Player加入到PlayerManager中，某些模块初始化会用到
	 * 如果查询出来Player不在使用，需要手动移除 @link PlayerHelper#clearPlayer(long playerId) 
	 * @param playerData
	 * @return
	 */
	public static Future<Player> loadPlayerFromDb(PlayerData playerData) {
		GameClient gameClient = new GameClient(null); // 临时的
		Player player = new Player(playerData);
		player.setGameClient(gameClient);
		player.setOnline(false);
        return initializeOfflinePlayer(player, PlayerManager.getInstance()::initAdd,
                PlayerHelper::selectPlayerModuleData, PlayerManager.getInstance()::getPlayer);
	}

    /** 登记成功后的初始化失败必须携带原对象，登记竞争失败不能推断当前同 ID 对象有问题。
     * @param player 本次构造的离线对象 @param register 权威登记动作 @param initialize 需要邮箱的异步模块初始化
     * @param owners 权威查询，用于区分同步登记失败与登记后失败 @return 初始化完成的原对象或带身份的失败 */
    static Future<Player> initializeOfflinePlayer(Player player, Consumer<Player> register,
            Function<Player, Future<Player>> initialize, LongFunction<Player> owners) {
        try {
            register.accept(player);
            return initialize.apply(player).recover(failure -> {
                log.warn("离线模块初始化失败，保留原实例身份 playerId={}", player.getPlayerId(), failure);
                return Future.failedFuture(new OfflinePlayerInitializationFailure(player, failure));
            });
        } catch (Exception failure) {
            log.warn("离线对象登记或初始化启动失败 playerId={}", player.getPlayerId(), failure);
            return Future.failedFuture(owners.apply(player.getPlayerId()) == player
                    ? new OfflinePlayerInitializationFailure(player, failure) : failure);
        }
    }

	/** 
	 * 从数据库中查询并构造出player对象，一般在操作玩家离线数据时使用
	 * 确保在玩家不在线的时候调用，包括当前服务器和其他服务器
	 * 例如gm修改资源，充值补单等等，正常游戏中不要使用。 
	 * 一般查询出来，修改后，保存player到数据库，之后手动移除 @link PlayerHelper#clearPlayer(long playerId)
	 * @param playerId
	 * @return
	 */
	public static Future<Player> loadPlayerFromDb(long playerId) {

		return getPlayerDistributedLock(playerId)
				.compose(rr -> DAO.flushAsync(playerId))
				.compose(flushed -> {
					return DAO.<PlayerData>execute(PlayerDataMapper.class, MapperConstant.selectByPrimaryKey, playerId)
							.recover(err -> {
								deletePlayerServerIdRouteIfOwnedBySelf(playerId);
								return Future.failedFuture(err);
							})
							.compose(r -> {
								if (r == null) {
									deletePlayerServerIdRouteIfOwnedBySelf(playerId);
									return Future.failedFuture(ErrorMsgEnum.player_not_exist.getId() + "");
								}
								return loadPlayerFromDb(r);
							});
				});
	}

	/** 
	 * 构造Player实例
	 * @param playerData
	 * @param account
	 * @param client
	 * @return
	 */
	public static Player createPlayer(PlayerData playerData, Account account, GameClient client) {
		client.setPlayerId(playerData.getPlayerId());
		GameClientManager.getInstance().addGameClientPlayer((GameClient) client);
		GameClientManager.getInstance().addGameClientSession((GameClient) client);

		Player player = new Player(playerData);
		player.setGameClient((GameClient) client);
		player.setAccount(account);

		PlayerManager.getInstance().initAdd(player);
		return player;
	}

	public static Future<Player> initPlayerData(Player player) {


		// 这个地方可能有异步操作，所以先特殊处理一下
		return ServerContext.getInstance().getProcessor().process(player.getPlayerId(), () -> {
            PlayerWriteGuard.run(player, () -> {
		if (player.getData().isNew()) {
			// 初始的资源
			PlayerHelper.addResources(player, GlobalConst.initItems, OpType.Init);
			PlayerHelper.initNewPlayerData(player);
		}
            });
			PlayerHelper.initAfterLogin(player);
			return player; 
		},null);
	}

	/**
	 * 获取某个玩家id的分布式锁
	 * @param playerId
	 * @return
	 */
	@Deprecated
	public static RFuture<Boolean> trySetServerId(long playerId) {
		RFuture<Boolean> playerLockFuture = RedisUtil.trySetAsync(CacheType.PLAYER_SERVER_ID.key(playerId),
				ServerContext.getInstance().getServerId(), 5, TimeUnit.MINUTES);
		return playerLockFuture;
	}

	@Deprecated
	public static RFuture<Void> setServerId(long playerId) {
		RFuture<Void> playerLockFuture = RedisUtil.setAsync(CacheType.PLAYER_SERVER_ID.key(playerId),
				ServerContext.getInstance().getServerId(), 5, TimeUnit.MINUTES);
		return playerLockFuture;
	}

	public static Future<Void> saveSimplePlayerToRedis(Player player) {
		saveSimplePlayerToRedisSync(player);
		return Future.succeededFuture();
	}

	/**
	 * 同步保存玩家简要快照至本地二级缓存与 Redis。
	 *
	 * @param player 玩家实例
	 */
	public static void saveSimplePlayerToRedisSync(Player player) {
		String key = CacheType.PLAYER_SIMPLE.key(player.getData().getPlayerId());
		RedisLocalCache.getInstance().put(key, new SimplePlayer(player));
	}

	public static Future<Player> saveSimplePlayer(Player player) {
		saveSimplePlayerToRedisSync(player);
		return Future.succeededFuture(player);
	}

	public static Player updateUserServerSync(Player player) {
		PlayerData data = player.getData();
		RemoteLoginServerInterface remoteLoginInterfaceProxy = ServerHelper.getRemoteLoginInterfaceProxy();
		remoteLoginInterfaceProxy.updateUserServer(data.getServerId(), data.getUid(), data.getPlayerId(), data.getName(), player.getLevel());
		return player;
	}

	public static Future<Player> updateUserServer(Player player) {
		try {
			return Future.succeededFuture(updateUserServerSync(player));
		} catch (Throwable t) {
			return Future.failedFuture(t);
		}
	}

	/** 
	 * 创建新玩家，在其串行执行上下文封存参数后提交数据库。
	 * @param player 已初始化模块的玩家，捕获期间不得并发修改
	 * @return 成功返回原玩家；失败保留原因；超时不代表写入停止，同玩家写入按提交顺序执行
	 */
	public static Future<Player> savePlayerToDb(Player player) {
		return savePlayerToDb(player, PlayerSaveCoordinator.shared());
	}

	/** @param player 已初始化玩家 @param saves 统一保存通道 @return 绑定本代真实提交的原玩家 */
	static Future<Player> savePlayerToDb(Player player, PlayerSaveCoordinator saves) {
		PlayerSaveCoordinator.Capture capture = saves.preparing(player, player.getPlayerId());
		return savePlayerToDb(player, data -> saves.submit(player, data, true, capture).result().map(receipt -> (Object) receipt));
	}

	/**
	 * 在原玩家调用线程准备创建参数，由指定提交器执行持久化。
	 * @param player 已完成模块初始化的玩家
	 * @param insert 接收本次参数的插入提交器，返回数据库调用结果
	 * @return 成功返回原玩家，失败保留原原因
	 */
	static Future<Player> savePlayerToDb(Player player, Function<PlayerData, Future<Object>> insert) {
		PlayerData data = PlayerDataSnapshot.capture(player);

		Promise<Player> promise = Promise.promise();
		insert.apply(data)
				.onSuccess(r -> promise.complete(player))
				.onFailure(t -> promise.fail(t));
		return promise.future();
	}

	/** 
	 * 获取某玩家分布式锁
	 * @param playerId
	 * @return
	 */
	public static Future<Void> getPlayerDistributedLock(long playerId) {
		if (!ServerContext.getInstance().getRunMode().isProduction()) {
			// 方便测试，强制关闭服务器后快速登陆账号使用,强制设置serverId
			return VxHolder.toVertxFuture(setServerId(playerId));
		}
		return VxHolder.toVertxFuture(IdCache.trySetServerIdAsync(DistributedObjectType.PLAYER, playerId)).compose(locked -> {
			if (!locked) {
				return Future.failedFuture(ErrorMsgEnum.player_lock.getId() + "");
			}
			return Future.succeededFuture();
		});
	}

	/**
	 * 同步获取玩家分布式锁（非生产环境直接设置节点归属方便快速重登，生产环境执行 CAS 抢占）。
	 *
	 * @param playerId 玩家或账号路由 ID
	 */
	public static void acquirePlayerDistributedLockSync(long playerId) {
		AsyncUtils.checkEventLoop();
		if (RedisUtil.getRedis() == null) {
			return;
		}
		if (!ServerContext.getInstance().getRunMode().isProduction()) {
			RedisUtil.set(CacheType.PLAYER_SERVER_ID.key(playerId), ServerContext.getInstance().getServerId(), 5, TimeUnit.MINUTES);
			return;
		}
		Boolean locked = AsyncUtils.await(VxHolder.toVertxFuture(IdCache.trySetServerIdAsync(DistributedObjectType.PLAYER, playerId)));
		if (!Boolean.TRUE.equals(locked)) {
			throw new LogicException(ErrorMsgEnum.player_lock.getId());
		}
	}

	/**
	 * 同步创建新玩家并等待统一保存通道确切落盘。
	 *
	 * @param player 已初始化模块的新玩家
	 * @return 落盘确认后的原玩家实例
	 */
	public static Player savePlayerToDbSync(Player player) {
		AsyncUtils.checkEventLoop();
		return AsyncUtils.await(savePlayerToDb(player));
	}

	/**
	 * 同步加载玩家独立表模块数据并在目标玩家邮箱内完成初始化。
	 *
	 * @param player 已登记的玩家对象
	 * @return 初始化完毕的玩家对象
	 */
	public static Player selectPlayerModuleDataSync(Player player) {
		AsyncUtils.checkEventLoop();
		// 先排空该玩家在途独立表异步写，避免从 DB 装载独立表模块时读到旧行
		DAO.flushSync(player.getPlayerId());
		List<DbTask> dbTasks = initDbTasks(player);
		List<Object> results = DAO.executeDbTaskListSync(dbTasks);
		return PlayerWriteGuard.callInPlayerMailbox(player, () -> applyPlayerModuleFromDb(
				player, results, ServerContext.getInstance().isSinglePlayerTable()));
	}

	/**
	 * 同步构造并从数据库完整加载已有玩家对象。
	 *
	 * @param gameClient 客户端连接
	 * @param dbPlayer 主表数据
	 * @param account 账号上下文
	 * @return 已完成模块装载与登录后初始化的玩家实例
	 */
	public static Player startLoadPlayerFromDbSync(GameClient gameClient, PlayerData dbPlayer, Account account) {
		Player player = createPlayer(dbPlayer, account, gameClient);
		selectPlayerModuleDataSync(player);
		return initPlayerDataSync(player);
	}

	/**
	 * 在目标玩家串行邮箱内同步完成新角色初始资源发放与登录后钩子。
	 *
	 * @param player 玩家对象
	 * @return 原玩家对象
	 */
	public static Player initPlayerDataSync(Player player) {
		if (PlayerWriteGuard.isInPlayerMailbox(player.getPlayerId())) {
			PlayerWriteGuard.run(player, () -> {
				if (player.getData().isNew()) {
					PlayerHelper.addResources(player, GlobalConst.initItems, OpType.Init);
					PlayerHelper.initNewPlayerData(player);
				}
			});
			PlayerHelper.initAfterLogin(player);
			return player;
		}
		AsyncUtils.checkEventLoop();
		return AsyncUtils.await(initPlayerData(player));
	}

	private static Player applyPlayerModuleFromDb(Player player, List<Object> list, boolean single) {
		ListIterator<?> listIterator = list.listIterator();
		if (single) {
			for (BasePlayerModule module : player.getModuleSorted()) {
				if (module.alwaysStoreDataInStandaloneTable()) {
					module.loadFromDb(listIterator);
				} else {
					module.initFromDbAfter();
				}
			}
		} else {
			for (BasePlayerModule module : player.getModuleSorted()) {
				module.loadFromDb(listIterator);
			}
		}
		return player;
	}

	/** 
	 * 从数据库中查询玩家除了PlayerData表的其他表数据
	 * 独立的表存储的玩家模块数据
	 * @param player
	 * @return 
	 */
	public static Future<Player> selectPlayerModuleData(Player player) {
		List<DbTask> dbTasks = initDbTasks(player);
		return DAO.flushAsync(player.getPlayerId())
				.compose(flushed -> DAO.executeDbTaskList(dbTasks))
				.compose(r -> initPlayerModuleFromDb(player, r));
	}

	/** 
	 * 初始化玩家数据库查询任务
	 * @param player
	 * @return
	 */
	public static List<DbTask> initDbTasks(Player player) {
		List<DbTask> dbTasks = new ArrayList<>();
		for (BasePlayerModule module : player.getModuleSorted()) {
			if (!ServerContext.getInstance().isSinglePlayerTable() || module.alwaysStoreDataInStandaloneTable()) {
				module.initDbTasks(dbTasks);
			}
		}
		return dbTasks;
	}

	public static Future<Player> initPlayerModuleFromDb(Player player, List<Object> list) {
        return initPlayerModuleFromDb(player, list, ServerContext.getInstance().isSinglePlayerTable(), PlayerWriteGuard::submitValue);
    }
    /** 纯行读取之后的初始化hook也可能变化；统一在实际执行时建立业务作用域。 */
    static Future<Player> initPlayerModuleFromDb(Player player, List<Object> list, boolean single,
            java.util.function.BiFunction<Player, java.util.function.Supplier<Player>, Future<Player>> dispatch) {
        return dispatch.apply(player, () -> {

		ListIterator<?> listIterator = list.listIterator();
		if (single) {
			for (BasePlayerModule module : player.getModuleSorted()) {
				if (module.alwaysStoreDataInStandaloneTable()) {
					module.loadFromDb(listIterator);
				} else {
					module.initFromDbAfter();
				}
			}
		} else {
			for (BasePlayerModule module : player.getModuleSorted()) {
				module.loadFromDb(listIterator);
			}
		}
		return player;
        });
	}

	/**
	 * 主动给客户端推送错误
	 * @param playerId
	 * @param code 错误码
	 */
	public static void pushError(long playerId, int code) {
		sendProtocol(playerId, PlayerErrorPush_01000099.newBuilder(), code);
	}

	/** 
	 * 执行关于某个玩家的任务
	 * @param playerId
	 * @param action
	 */
	public static void addTask(long playerId, Runnable task) {
//		GameClient gameClient = GameClientManager.getInstance().getGameClientByPlayer(playerId);
//		if (gameClient != null) {
//			gameClient.getContext().runOnContext(action);
//		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);
        if (player == null) { throw new IllegalStateException("业务任务玩家不存在 playerId=" + playerId); }
        PlayerWriteGuard.submit(player, task).onFailure(failure -> log.warn("玩家业务任务未完成 playerId={}", playerId, failure));
	}

	/**
	 * 玩家下线与跨服迁出统一落库清理：
	 * 在虚拟线程（玩家邮箱）内直接并行发起聚合主表快照提交与独立表有序异步写队列排空（{@link DAO#flushAsync(long)}），
	 * 同步阻塞当前虚拟线程直到两者 100% 确切落盘后，才清理本节点内存并最终释放 Redis 玩家归属路由键，彻底杜绝半下线窗口期插队改内存或跨节点读旧库。
	 *
	 * @param playerId 玩家 ID
	 * @return 已完成的落库清理结果 Future（兼容既有提交器签名）
	 */
	public static Future<Object> logout(long playerId) {
		return logout(playerId, 0L, null);
	}

	/**
	 * 玩家下线与跨服迁出统一两阶段落库清理：
	 * <ul>
	 *   <li>第一阶段（落盘确认与内存摘除守门）：并行等待主表快照 {@link #saveClientCache(long)} 与独立表有序写通道 {@link DAO#flushAsync(long)} 落盘，随后执行 {@link #clearPlayer(Player)}；此阶段任何失败或超时均立刻中止清理，保留内存脏对象与 Redis {@code PLAYER_SERVER_ID} 归属锁；</li>
	 *   <li>第二阶段（摘除后辅链路容错与归属锁必释）：一旦 {@code clearPlayer(player)} 返回 {@code true}（数据已确切落盘且内存对象已摘除），后续缓存同步与登录服通知各自独立容错，并在 {@code finally} 中无条件释放 {@code PLAYER_SERVER_ID}，彻底杜绝因 LoginServer 抖动导致的永久路由锁死；</li>
	 *   <li>若由 EventLoop 线程触发，自动卸载至虚拟线程执行，杜绝 EventLoop 调用同步缓存/RPC 守卫崩溃。</li>
	 * </ul>
	 *
	 * @param playerId 玩家 ID
	 * @param saveTimeout 最大持久化等待时长（<= 0 时采用默认等待上限）
	 * @param timeoutUnit 时间单位
	 * @return 落库清理终态凭证
	 */
	private static cn.game.core.net.process.Processor tryGetProcessorIfSpringReady() {
		if (cn.game.util.SpringContextLoader.getContext() == null) {
			return null;
		}
		try {
			return ServerContext.getInstance().getProcessor();
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static final ThreadLocal<Boolean> LOGOUT_FAIL_IF_FROZEN = new ThreadLocal<>();

	public static Future<Object> logout(long playerId, long saveTimeout, TimeUnit timeoutUnit, boolean failIfFrozen) {
		Boolean previous = LOGOUT_FAIL_IF_FROZEN.get();
		LOGOUT_FAIL_IF_FROZEN.set(failIfFrozen);
		try {
			return logout(playerId, saveTimeout, timeoutUnit);
		} finally {
			if (previous == null) {
				LOGOUT_FAIL_IF_FROZEN.remove();
			} else {
				LOGOUT_FAIL_IF_FROZEN.set(previous);
			}
		}
	}

	public static Future<Object> logout(long playerId, long saveTimeout, TimeUnit timeoutUnit) {
		final boolean failIfFrozen = Boolean.TRUE.equals(LOGOUT_FAIL_IF_FROZEN.get());
		cn.game.core.net.process.Processor processor = tryGetProcessorIfSpringReady();
		if (processor != null && (AsyncUtils.isEventLoopThread() || !PlayerWriteGuard.isInPlayerMailbox(playerId))) {
			return submitRecovery(processor, playerId, () -> {
				try {
					logoutSyncInternal(playerId, saveTimeout, timeoutUnit, failIfFrozen);
					return Future.succeededFuture();
				} catch (Throwable t) {
					return Future.failedFuture(t);
				}
			});
		}
		if (AsyncUtils.isEventLoopThread()) {
			Promise<Object> promise = Promise.promise();
			final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
			Thread.ofVirtual().name("player-logout-" + playerId).start(() -> {
				try (cn.game.util.log.LogContext.Scope ignored = logSnap != null ? logSnap.attachForEntity(playerId) : null) {
					logoutSyncInternal(playerId, saveTimeout, timeoutUnit, failIfFrozen);
					promise.tryComplete();
				} catch (Throwable t) {
					promise.tryFail(t);
				}
			});
			return promise.future();
		}
		try {
			logoutSyncInternal(playerId, saveTimeout, timeoutUnit, failIfFrozen);
			return Future.succeededFuture();
		} catch (Throwable e) {
			return Future.failedFuture(e);
		}
	}

	/**
	 * 基于内存检查点增量累加本次登出期间的在线时长，避免登出落库失败重试时重复累加 {@code now - loginDate}。
	 */
	private static void accumulateLogoutGameTime(Player player, PlayerData data) {
		long nowMs = DateUtil.currentTimeMillis();
		data.setOfflineTime(nowMs);
		long baselineMs = player.getLastGameTimeAccountedMs();
		if (baselineMs <= 0L && StringUtils.isNotBlank(data.getLoginDate())) {
			java.util.Date loginDate = DateUtil.parseDate(data.getLoginDate());
			if (loginDate != null) {
				baselineMs = loginDate.getTime();
			}
		}
		if (baselineMs > 0L && nowMs > baselineMs) {
			data.setGameTime(data.getGameTime() + (int) ((nowMs - baselineMs) / 1000L));
			player.setLastGameTimeAccountedMs(nowMs);
		}
	}

	/**
	 * 供运维 {@code guard.unfreeze} 在确认无异常且玩家已无活跃连接时，补齐冻结期间延后统计的 {@code offlineTime} 与 {@code gameTime}。
	 *
	 * @param resident 已解冻且当前无活跃连接的驻留玩家实例
	 */
	public static void accumulateDisconnectedLogoutMeta(Player resident) {
		if (resident == null || resident.getData() == null) {
			return;
		}
		accumulateLogoutGameTime(resident, resident.getData());
	}

	private static void logoutSyncInternal(long playerId, long saveTimeout, TimeUnit timeoutUnit, boolean failIfFrozen) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return;
		}
		if (PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(playerId)) {
			log.warn("Frozen player logoutSyncInternal deferred: disconnect only without mutating offlineTime/gameTime or persisting playerId={} failIfFrozen={}",
					playerId, failIfFrozen);
			if (player.isIslogouting()) {
				player.setIslogouting(false);
			}
			player.setOnline(false);
			GameClient boundClient = GameClientManager.getInstance().getGameClientByPlayer(playerId);
			if (boundClient != null) {
				GameClientManager.getInstance().removeGameClient(boundClient, LogoutType.Unknown);
			}
			if (failIfFrozen) {
				throw PlayerSaveCoordinator.shared().createFrozenLogoutFailure(playerId);
			}
			return;
		}
		player.setOnline(false);
		PlayerData data = player.getData();
		accumulateLogoutGameTime(player, data);

		try {
			Future<List<Object>> mainSaveFuture = saveClientCache(playerId);
			Future<Void> standaloneFlushFuture = DAO.flushAsync(playerId);
			Future<?> combined = Future.all(mainSaveFuture, standaloneFlushFuture);
			if (saveTimeout > 0L && timeoutUnit != null) {
				AsyncUtils.await(combined, saveTimeout, timeoutUnit);
			} else {
				AsyncUtils.await(combined);
			}
			if (!clearPlayer(player)) {
				throw new IllegalStateException("保存仍有风险或玩家身份已变，禁止退出清理");
			}
		} catch (Throwable e) {
			log.error("Error during logout persistence phase for playerId: {}", playerId, e);
			if (e instanceof RuntimeException re) {
				throw re;
			}
			throw new RuntimeException("Logout persistence failed for playerId=" + playerId, e);
		}

		completePostClearLogoutSideEffectsAndReleaseRouteLock(player);
	}

	/**
	 * 仅在 {@link #clearPlayer(Player)} 返回 {@code true} 后调用：各辅助通知与二级缓存同步独立容错，{@code finally} 无条件删除 Redis 节点归属锁。
	 */
	static void completePostClearLogoutSideEffectsAndReleaseRouteLock(Player player) {
		long playerId = player.getPlayerId();
		try {
			try {
				player.addWechatOfflineNotifyTask();
			} catch (Throwable t) {
				log.warn("logout addWechatOfflineNotifyTask failed: playerId={}", playerId, t);
			}
			try {
				GameLogger.logout(player);
			} catch (Throwable t) {
				log.warn("logout GameLogger failed: playerId={}", playerId, t);
			}
			try {
				PushService.getInstance().delPlayerTags(playerId);
				GameCacheService.getInstance().onPlayerLogout(playerId);
			} catch (Throwable t) {
				log.warn("logout local tag/cache cleanup failed: playerId={}", playerId, t);
			}
			try {
				PlayerHelper.saveSimplePlayerToRedisSync(player);
			} catch (Throwable t) {
				log.warn("logout saveSimplePlayerToRedisSync failed: playerId={}", playerId, t);
			}
			try {
				PlayerHelper.updateUserServerSync(player);
			} catch (Throwable t) {
				log.warn("logout updateUserServerSync failed (route lock will still release): playerId={}", playerId, t);
			}
		} finally {
			deletePlayerServerIdRouteIfOwnedBySelf(playerId);
		}
	}

	/**
	 * 退出并输出各阶段耗时诊断日志（统一在虚拟线程内完成两阶段落库清理与归属锁必释）。
	 *
	 * @param playerId 玩家 ID
	 * @return 落库清理终态凭证
	 */
	public static Future<Object> logoutDebug(long playerId) {
		cn.game.core.net.process.Processor processor = tryGetProcessorIfSpringReady();
		if (processor != null && (AsyncUtils.isEventLoopThread() || !PlayerWriteGuard.isInPlayerMailbox(playerId))) {
			return submitRecovery(processor, playerId, () -> logoutDebug(playerId));
		}
		if (AsyncUtils.isEventLoopThread()) {
			Promise<Object> promise = Promise.promise();
			final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
			Thread.ofVirtual().name("player-logout-debug-" + playerId).start(() -> {
				try (cn.game.util.log.LogContext.Scope ignored = logSnap != null ? logSnap.attachForEntity(playerId) : null) {
					AsyncUtils.await(logoutDebug(playerId));
					promise.tryComplete();
				} catch (Throwable t) {
					promise.tryFail(t);
				}
			});
			return promise.future();
		}

		final long t0 = System.nanoTime();
		long tGetPlayerEnd = 0L;
		long tPrepareDataEnd = 0L;
		long tSaveClientCacheEnd = 0L;
		long tClearPlayerEnd = 0L;
		long tWechatNotifyEnd = 0L;
		long tGameLoggerEnd = 0L;
		long tDelTagsEnd = 0L;
		long tSaveSimplePlayerEnd = 0L;
		long tDeleteRedisKeyEnd = 0L;

		Player player = PlayerManager.getInstance().getPlayer(playerId);
		tGetPlayerEnd = System.nanoTime();
		if (player == null) {
			long done = System.nanoTime();
			log.info(String.format(
					"logout timing | playerId=%d | getPlayer=%dms | total=%dms | note=player not found",
					playerId, ms(t0, tGetPlayerEnd), ms(t0, done)));
			return Future.succeededFuture();
		}
		if (PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(playerId)) {
			log.warn("Frozen player logoutDebug deferred: disconnect only without mutating offlineTime/gameTime or persisting playerId={}",
					playerId);
			if (player.isIslogouting()) {
				player.setIslogouting(false);
			}
			player.setOnline(false);
			GameClient boundClient = GameClientManager.getInstance().getGameClientByPlayer(playerId);
			if (boundClient != null) {
				GameClientManager.getInstance().removeGameClient(boundClient, LogoutType.Unknown);
			}
			return Future.succeededFuture();
		}

		player.setOnline(false);
		PlayerData data = player.getData();
		accumulateLogoutGameTime(player, data);
		tPrepareDataEnd = System.nanoTime();

		try {
			AsyncUtils.await(Future.all(saveClientCache(playerId), DAO.flushAsync(playerId)));
			tSaveClientCacheEnd = System.nanoTime();
			if (!clearPlayer(player)) {
				throw new IllegalStateException("保存仍有风险或玩家身份已变，禁止退出清理");
			}
			tClearPlayerEnd = System.nanoTime();
		} catch (Throwable e) {
			long errNow = System.nanoTime();
			log.error(String.format(
					"logout error | playerId=%d | err=%s | getPlayer=%dms | prepareData=%dms | saveClientCache=%dms | clearPlayer=%dms | elapsed=%dms",
					playerId, String.valueOf(e), safeMs(t0, tGetPlayerEnd), safeMs(tGetPlayerEnd, tPrepareDataEnd),
					safeMs(tPrepareDataEnd, tSaveClientCacheEnd), safeMs(tSaveClientCacheEnd, tClearPlayerEnd), ms(t0, errNow)), e);
			return Future.failedFuture(e);
		}

		try {
			try {
				player.addWechatOfflineNotifyTask();
			} catch (Throwable t) {
				log.warn("logoutDebug wechatNotify failed: playerId={}", playerId, t);
			}
			tWechatNotifyEnd = System.nanoTime();
			try {
				GameLogger.logout(player);
			} catch (Throwable t) {
				log.warn("logoutDebug GameLogger failed: playerId={}", playerId, t);
			}
			tGameLoggerEnd = System.nanoTime();
			try {
				PushService.getInstance().delPlayerTags(playerId);
				GameCacheService.getInstance().onPlayerLogout(playerId);
			} catch (Throwable t) {
				log.warn("logoutDebug tag/cache cleanup failed: playerId={}", playerId, t);
			}
			tDelTagsEnd = System.nanoTime();
			try {
				PlayerHelper.saveSimplePlayerToRedisSync(player);
			} catch (Throwable t) {
				log.warn("logoutDebug saveSimplePlayer failed: playerId={}", playerId, t);
			}
			tSaveSimplePlayerEnd = System.nanoTime();
			try {
				PlayerHelper.updateUserServerSync(player);
			} catch (Throwable t) {
				log.warn("logoutDebug updateUserServerSync failed: playerId={}", playerId, t);
			}
		} finally {
			deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			tDeleteRedisKeyEnd = System.nanoTime();
		}

		log.info(String.format(
				"logout timing summary | playerId=%d | getPlayer=%dms | prepareData=%dms | saveClientCache=%dms | clearPlayer=%dms | wechatNotify=%dms | gameLogger=%dms | delTags=%dms | saveSimplePlayer=%dms | deleteRedisKey=%dms | total=%dms",
				playerId,
				ms(t0, tGetPlayerEnd),
				ms(tGetPlayerEnd, tPrepareDataEnd),
				ms(tPrepareDataEnd, tSaveClientCacheEnd),
				ms(tSaveClientCacheEnd, tClearPlayerEnd),
				ms(tClearPlayerEnd, tWechatNotifyEnd),
				ms(tWechatNotifyEnd, tGameLoggerEnd),
				ms(tGameLoggerEnd, tDelTagsEnd),
				ms(tDelTagsEnd, tSaveSimplePlayerEnd),
				ms(tSaveSimplePlayerEnd, tDeleteRedisKeyEnd),
				ms(t0, tDeleteRedisKeyEnd)));
		return Future.succeededFuture();
	}

	// 将纳秒差转换为毫秒
	private static long ms(long startNano, long endNano) {
	    return (endNano - startNano) / 1_000_000L;
	}

	// 容错版本：若某一步尚未记录时间（为0），返回-1 以便日志可读
	private static long safeMs(long startNano, long endNano) {
	    if (startNano == 0L || endNano == 0L) return -1L;
	    return ms(startNano, endNano);
	}

	/** 
	 * 清除玩家缓存数据
	 */
	public static void clearPlayer(long playerId) {
		clearPlayer(PlayerManager.getInstance().getPlayer(playerId));
	}

	/** @param expected 原玩家身份 @return 仅原对象健康且移除成功时为 true；风险对象继续驻留 */
	public static boolean clearPlayer(Player expected) {
		if (expected == null) { return false; }
		Player removed = PlayerManager.getInstance().deletePlayer(expected);
		if (removed == null) { return false; }
		removed.cancelAllTimer();
		cn.game.games.core.guard.PlayerFlightRecorder.removeActiveBuffer(removed.getPlayerId());
		cn.game.games.core.guard.ProductionAssetFuse.removePlayerWindow(removed.getPlayerId());
		return true;
	}

	/**
	 * 判断请求分发期间捕获到的异常是否属于非预期的未知代码运行时异常
	 * （排除正常业务错误 {@link LogicException}、非生产架构不变量断言、保存风险拒绝、资产异常熔断以及 JVM 虚拟机致命错误）。
	 *
	 * @param failure 待判定异常
	 * @return true 表示属于未知运行时代码缺陷（如空指针、数组越界、非法状态等）
	 */
	public static boolean isUnexpectedRuntimeAnomaly(Throwable failure) {
		if (failure == null) {
			return false;
		}
		java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Throwable cur = failure; cur != null && visited.add(cur); cur = cur.getCause()) {
			if (cur instanceof VirtualMachineError) {
				return false;
			}
		}
		if (cn.game.core.guard.ArchitectureInvariantError.findInChain(failure) != null) {
			return false;
		}
		if (cn.game.core.util.ExceptionHelper.findCause(failure, LogicException.class) != null) {
			return false;
		}
		if (cn.game.core.util.ExceptionHelper.findCause(failure, PlayerSaveCoordinator.SaveFailure.class) != null) {
			return false;
		}
		if (cn.game.core.util.ExceptionHelper.findCause(
				failure, cn.game.games.core.guard.ProductionAssetFuse.AssetFuseTrippedException.class) != null) {
			return false;
		}
		return true;
	}

	/**
	 * 在最外层业务协议因未知运行时异常中断且写作用域已全部关闭后，对可能处于半截脏改态的在线玩家实例执行分级自愈：
	 * 若请求进入前无任何未确认历史脏改且无在途保存，则直接原子摘除该脏内存实例并断开旧连接，强制下次重连从数据库冷读干净快照；
	 * 若请求进入前已存在未落盘合法变更、在途写入或支付冻结，则保留内存对象并立即激活单账号写保护冻结，防止脏快照自动落库覆盖。
	 *
	 * @param existingPlayer 请求入口锁定的权威玩家实例
	 * @param client 当前请求连接（可为 null）
	 * @param cleanBeforeRequest 请求进入前该玩家是否处于完全无未落盘变更的干净状态
	 * @param failure 捕获到的未知运行时异常
	 * @return 最终处置动作枚举
	 */
	/** 系统属性键：控制未知协议异常触发脏内存自愈（驱逐/冻结）的运行模式（ENFORCE / ALERT_ONLY / OFF） */
	public static final String PROP_DIRTY_EVICT_MODE = "game.dirty.evict.mode";

	/**
	 * 未知运行时异常触发脏内存实例分级自愈的运行模式。
	 */
	public enum DirtyExceptionSelfHealMode {
		/** 默认强制保护：请求前干净则原子驱逐回滚，请求前有未确认变更则单玩家写保护冻结 */
		ENFORCE,
		/** 灰度观测模式：仅输出 ERROR 诊断与飞行记录固化，不执行内存驱逐或写保护冻结 */
		ALERT_ONLY,
		/** 关闭未知异常脏实例自愈处置 */
		OFF
	}

	private static final java.util.concurrent.atomic.AtomicReference<DirtyExceptionSelfHealMode> DIRTY_SELF_HEAL_MODE =
			new java.util.concurrent.atomic.AtomicReference<>(
					parseDirtySelfHealMode(System.getProperty(PROP_DIRTY_EVICT_MODE)));

	private static DirtyExceptionSelfHealMode parseDirtySelfHealMode(String raw) {
		if (raw == null || raw.isBlank()) {
			return DirtyExceptionSelfHealMode.ENFORCE;
		}
		String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
		for (DirtyExceptionSelfHealMode candidate : DirtyExceptionSelfHealMode.values()) {
			if (candidate.name().equals(upper)) {
				return candidate;
			}
		}
		return DirtyExceptionSelfHealMode.ENFORCE;
	}

	public static DirtyExceptionSelfHealMode getDirtySelfHealMode() {
		return DIRTY_SELF_HEAL_MODE.get();
	}

	public static void setDirtySelfHealMode(DirtyExceptionSelfHealMode mode) {
		DIRTY_SELF_HEAL_MODE.set(java.util.Objects.requireNonNull(mode, "dirty self-heal mode must not be null"));
	}

	public static void resetDirtySelfHealModeFromProperty() {
		DIRTY_SELF_HEAL_MODE.set(parseDirtySelfHealMode(System.getProperty(PROP_DIRTY_EVICT_MODE)));
	}

	public static PlayerSaveCoordinator.UnexpectedFailureDisposition handleUnexpectedProtocolException(
			Player existingPlayer,
			cn.game.core.net.client.NetClient client,
			boolean cleanBeforeRequest,
			Throwable failure) {
		return handleUnexpectedProtocolException(existingPlayer, client, cleanBeforeRequest, -1L, failure);
	}

	public static PlayerSaveCoordinator.UnexpectedFailureDisposition handleUnexpectedProtocolException(
			Player existingPlayer,
			cn.game.core.net.client.NetClient client,
			boolean cleanBeforeRequest,
			long initialConfirmedVersion,
			Throwable failure) {
		if (existingPlayer == null) {
			return PlayerSaveCoordinator.UnexpectedFailureDisposition.IGNORED;
		}
		long playerId = existingPlayer.getPlayerId();
		if (playerId <= 0L || PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
			return PlayerSaveCoordinator.UnexpectedFailureDisposition.IGNORED;
		}
		DirtyExceptionSelfHealMode mode = DIRTY_SELF_HEAL_MODE.get();
		if (mode == DirtyExceptionSelfHealMode.OFF) {
			return PlayerSaveCoordinator.UnexpectedFailureDisposition.IGNORED;
		}
		if (mode == DirtyExceptionSelfHealMode.ALERT_ONLY) {
			log.error("[DIRTY_PLAYER_SELF_HEAL_ALERT_ONLY] 未知运行时异常命中灰度仅告警模式，未驱逐亦未冻结玩家实例 playerId={} cleanBeforeRequest={}",
					playerId, cleanBeforeRequest, failure);
			return PlayerSaveCoordinator.UnexpectedFailureDisposition.IGNORED;
		}
		boolean effectiveClean = cleanBeforeRequest && !DAO.hasPendingWrites(playerId);
		PlayerSaveCoordinator.UnexpectedFailureDisposition disposition =
				PlayerSaveCoordinator.shared().handleUnexpectedRequestFailure(
						playerId,
						existingPlayer,
						effectiveClean,
						initialConfirmedVersion,
						failure,
						() -> prepareEvictedDirtyResidentBeforeRemoval(existingPlayer),
						() -> PlayerManager.getInstance().removeExactResidentInstance(existingPlayer));
		if (disposition == PlayerSaveCoordinator.UnexpectedFailureDisposition.EVICTED_CLEAN_ROLLBACK) {
			try {
				deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			} finally {
				disconnectEvictedGameClients(existingPlayer, client);
			}
			log.error("[DIRTY_PLAYER_EVICTED_ON_UNEXPECTED_EXCEPTION] 请求前无未落盘脏改，已安全驱逐被未知异常污染的内存实例以强制下次从数据库冷读恢复 playerId={}",
					playerId, failure);
		} else if (disposition == PlayerSaveCoordinator.UnexpectedFailureDisposition.FROZEN_WRITE_PROTECTED) {
			log.error("[DIRTY_PLAYER_FROZEN_ON_UNEXPECTED_EXCEPTION] 请求前存在未确认状态或在途写入，已保留内存实例并激活单玩家写保护冻结防脏快照覆盖落库 playerId={}",
					playerId, failure);
		}
		return disposition;
	}

	/**
	 * 供受信运维（{@code guard.forceevict}）强制丢弃并清理已处于 {@code ANOMALY_FROZEN} 的脏内存玩家实例，
	 * 使玩家无需等待整服重启即可重新登录从数据库冷读最后一次已确认存档。
	 *
	 * @param playerId 目标玩家 ID
	 * @param operatorReason 运维审批原因
	 * @return true 表示成功摘除脏实例并完成在线态与路由锁清理
	 */
	public static boolean forceEvictFrozenAnomalyPlayer(long playerId, String operatorReason) {
		if (playerId <= 0L) {
			return false;
		}
		Player resident = PlayerManager.getInstance().getPlayer(playerId);
		if (resident == null) {
			return false;
		}
		GameClient boundClient = resident.getGameClient();
		boolean evicted = PlayerSaveCoordinator.shared().forceEvictFrozenAnomaly(
				playerId,
				resident,
				operatorReason,
				() -> prepareEvictedDirtyResidentBeforeRemoval(resident),
				() -> PlayerManager.getInstance().removeExactResidentInstance(resident));
		if (evicted) {
			try {
				deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			} finally {
				disconnectEvictedGameClients(resident, boundClient);
			}
		}
		return evicted;
	}

	/**
	 * 供运维 {@code guard.unfreeze} 在成功补救落盘后，对“冻结期间已断连登出但被冻结拦下的离线僵尸驻留实例”完成收尾清理与 Redis 路由锁释放。
	 *
	 * @param resident 已解冻且刚刚落盘确认的无连接离线玩家实例
	 * @return true 表示已安全摘除并释放路由锁
	 */
	public static boolean finalizeDisconnectedResidentAfterUnfreezeSave(Player resident) {
		if (resident == null) {
			return false;
		}
		long playerId = resident.getPlayerId();
		if (GameClientManager.getInstance().getGameClientByPlayer(playerId) != null || resident.isOnline()) {
			return false;
		}
		if (!clearPlayer(resident)) {
			return false;
		}
		if (StringUtils.isNotEmpty(ServerContext.getInstance().getServerId())) {
			try {
				GameClientManager.getInstance().broadcastOnlineToOtherServer(playerId, false, null);
			} catch (Throwable t) {
				log.warn("解冻补救清理后广播跨服下线通知异常 playerId={}", playerId, t);
			}
		}
		completePostClearLogoutSideEffectsAndReleaseRouteLock(resident);
		return true;
	}

	/**
	 * 在内存实例仍占位于 {@code PlayerManager}（且 {@code isIslogouting=true} 阻断并发同服重登）期间，
	 * 先行完成定时器取消、飞行/熔断缓冲清理、跨服下线广播与二级缓存清理；
	 * Redis {@code PLAYER_SERVER_ID} 路由锁严格延后至 Phase 3 摘除内存实例与保存通道后再释放，
	 * 彻底阻断匿名登录线程在 Phase 2 与 Phase 3 窗口间抢占 Redis 锁后遭遇旧实例残留导致路由锁孤儿泄漏。
	 */
	private static void prepareEvictedDirtyResidentBeforeRemoval(Player evictedPlayer) {
		long playerId = evictedPlayer.getPlayerId();
		evictedPlayer.setOnline(false);
		evictedPlayer.setIslogouting(true);
		try {
			evictedPlayer.cancelAllTimer();
		} catch (Throwable t) {
			log.warn("脏实例驱逐前取消玩家定时器异常 playerId={}", playerId, t);
		}
		cn.game.games.core.guard.PlayerFlightRecorder.removeActiveBuffer(playerId);
		cn.game.games.core.guard.ProductionAssetFuse.removePlayerWindow(playerId);
		if (StringUtils.isNotEmpty(ServerContext.getInstance().getServerId())) {
			try {
				GameClientManager.getInstance().broadcastOnlineToOtherServer(playerId, false, null);
			} catch (Throwable t) {
				log.warn("脏实例驱逐前广播跨服下线通知异常 playerId={}", playerId, t);
			}
		}
		try {
			PushService.getInstance().delPlayerTags(playerId);
			GameCacheService.getInstance().onPlayerLogout(playerId);
		} catch (Throwable t) {
			log.warn("脏实例驱逐前清理本地推送标签与二级缓存异常 playerId={}", playerId, t);
		}
	}

	/**
	 * 在内存实例与 Redis 路由锁均已彻底释放后，再断开旧客户端连接通知重连冷读。
	 */
	private static void disconnectEvictedGameClients(Player evictedPlayer, cn.game.core.net.client.NetClient requestClient) {
		evictedPlayer.setIslogouting(false);
		GameClient boundClient = evictedPlayer.getGameClient();
		if (requestClient instanceof GameClient gameClient) {
			GameClientManager.getInstance().removeGameClient(gameClient, LogoutType.Unknown);
		}
		if (boundClient != null && boundClient != requestClient) {
			GameClientManager.getInstance().removeGameClient(boundClient, LogoutType.Unknown);
		}
	}

	/**
	 * 在玩家所属串行执行上下文保存 PlayerManager 中的权威在线数据。
	 * 单表分支提交独立参数并进入统一串行通道，捕获期间不得并发修改。
	 * @param playerId 需要保存的玩家 ID
	 * @return 本次保存结果；缺失、不活跃或空任务明确失败，不能当作已持久化
	 */
	public static Future<List<Object>> saveClientCache(long playerId) {
		return saveClientCache(playerId, PlayerManager.getInstance()::getPlayer,
				ServerContext.getInstance()::isSinglePlayerTable, PlayerSaveCoordinator.shared(), DAO::executeDbTaskList);
	}

	/** @param playerId 玩家 @param players 权威查找 @param singlePlayerTable 模式 @param saves 统一通道 @param standalone 原独立表执行器 @return 本次保存结果 */
	static Future<List<Object>> saveClientCache(long playerId, LongFunction<Player> players,
			BooleanSupplier singlePlayerTable, PlayerSaveCoordinator saves,
			Function<List<DbTask>, Future<List<Object>>> standalone) {
		Player player = players.apply(playerId);
		boolean single = player != null && player.isActive() && singlePlayerTable.getAsBoolean();
		PlayerSaveCoordinator.Capture capture = single ? saves.preparing(player, playerId) : null;
		return saveClientCache(playerId, id -> player, () -> single, tasks -> {
			PlayerData data = (PlayerData) tasks.getFirst().getArg();
			return saves.submit(player, data, false, capture).result().map(receipt -> List.of((Object) receipt));
		}, standalone);
	}

	/**
	 * 沿用玩家查找及存储模式分支，在调用线程准备任务后交给提交器。
	 * @param playerId 需要保存的玩家 ID
	 * @param players 权威玩家查找入口
	 * @param singlePlayerTable 是否使用玩家聚合表，仅对活跃玩家读取
	 * @param execute 接收数据库任务的提交器，提交后不得改写参数
	 * @return 原批量保存结果；玩家缺失、不活跃或没有任务时明确失败
	 */
	static Future<List<Object>> saveClientCache(long playerId, LongFunction<Player> players,
			BooleanSupplier singlePlayerTable,
			Function<List<DbTask>, Future<List<Object>>> execute) {
		return saveClientCache(playerId, players, singlePlayerTable, execute, execute);
	}

	/** @param playerId 玩家 @param players 权威查找 @param singlePlayerTable 模式 @param execute 单表提交 @param standalone 独立表提交 @return 本次保存结果 */
	private static Future<List<Object>> saveClientCache(long playerId, LongFunction<Player> players,
			BooleanSupplier singlePlayerTable, Function<List<DbTask>, Future<List<Object>>> execute,
			Function<List<DbTask>, Future<List<Object>>> standalone) {
		Player player = players.apply(playerId);
		if (player == null) {
			return Future.failedFuture(new PlayerSaveCoordinator.SaveFailure("PLAYER_MISSING", playerId, 0, null));
		}
		if (player.isActive()) {
			if (singlePlayerTable.getAsBoolean()) {
				PlayerData data = PlayerDataSnapshot.capture(player);
				debugModuleSize(player, data.getModules());
				List<DbTask> dbTasks = new ArrayList<>(1);
				dbTasks.add(new DbTask(data.getMapperClass(), MapperConstant.updateByPrimaryKey, data));
				return execute.apply(dbTasks);
			}
			// 下面暂时用不到
			List<DbEntity> entities = new ArrayList<>();

			for (BasePlayerModule module : player.getAllModule()) {
				module.autoSaveTasks(entities);
			}
			List<DbTask> dbTasks = new ArrayList<>(entities.size());
			for (DbEntity dbEntity : entities) {
				dbEntity.beforeSave();
//				dbTasks.add(new DbTask(dbEntity.getMapperClass(), MapperConstant.updateByPrimaryKeySelective, dbEntity));
				// 暂时去掉可选方法
				dbTasks.add(new DbTask(dbEntity.getMapperClass(), MapperConstant.updateByPrimaryKey, dbEntity));
			}
			if (!dbTasks.isEmpty()) {
				Future<List<Object>> updateFuture = standalone.apply(dbTasks);
				return updateFuture;
			}
		}
		return Future.failedFuture(new PlayerSaveCoordinator.SaveFailure("SAVE_SKIPPED", playerId, 0, null));
	}
	private static void debugModuleSize(Player player, byte[] compressedBytes) {
	    if (ServerContext.getInstance().getRunMode().isDev()) {
	        Map<String, ModuleStat> stats;
	        try {
	            stats = cn.game.core.guard.MailboxExecutionScope.callWithExemption(
	                    cn.game.core.guard.ExemptionReason.SAVE_SNAPSHOT,
	                    () -> JolExclusiveSizeAnalyzer.analyzeExclusive(player.getModules(), null));
	        } catch (RuntimeException | Error e) {
	            throw e;
	        } catch (Exception e) {
	            log.warn("统计模块内存占用异常 playerId={}", player.getPlayerId(), e);
	            throw new RuntimeException("统计模块内存占用异常", e);
	        }
	        log.info("=== Player[{}] Module Memory Report (exclusive only; shared not counted) ===", player.getPlayerId());

	        long totalExclusiveBytes = 0;

	        // 按 exclusiveBytes 降序
	        List<ModuleStat> sortedStats = new ArrayList<>(stats.values());
	        sortedStats.sort(Comparator.comparingLong((ModuleStat s) -> s.exclusiveBytes).reversed());

	        for (ModuleStat s : sortedStats) {
	            totalExclusiveBytes += s.exclusiveBytes;
	            double kb = s.exclusiveBytes / 1024.0;
	            // 使用格式化保留两位小数
	            String kbStr = String.format("%.2f", kb);

	            log.info("Module={}, exclusiveObjects={}, exclusiveSize={} KB",
	                    s.name, s.exclusiveObjectCount, kbStr);
	        }

	        double totalMb = totalExclusiveBytes / (1024.0 * 1024.0);
	        log.info("Player[{}] Modules Total exclusiveSize=[{}] MB",
	                player.getPlayerId(), String.format("%.2f", totalMb));

	        int sizeBytes = compressedBytes == null ? 0 : compressedBytes.length;
	        if (sizeBytes >= APPROX_WARN_BYTES) {
	            double mb = sizeBytes / 1024.0 / 1024.0;
	            log.warn("saveClientCache warn: playerId={}, modules size={} bytes ({} MB)",
	                    player.getPlayerId(), sizeBytes, String.format("%.2f", mb));
	        } else {
	            double kb = sizeBytes / 1024.0;
	            log.info("saveClientCache: playerId={}, modules approx size={} KB",
	                    player.getPlayerId(), String.format("%.2f", kb));
	        }
	    }
	}
	/** 
	 * 通用的升级逻辑
	 * @param expId 经验id
	 * @param id 	具体升级的配置id，比如仙友id
	 * @param curLevel 当前等级
	 * @param curExp	当前经验
	 * @param count		增加的经验数量
	 * @return  新的经验、等级
	 */
	public static int[] addExp(int expId, int id, int curLevel, int curExp, int count) {
		int newLevel = curLevel;
		int newExp = curExp + count;
		ExpConfig expConfig = getExpConfig(expId, curLevel, id);
		ExpConfig nextExpConfig = getExpConfig(expId, curLevel + 1, id);
		while (expConfig != null && newExp >= expConfig.experience && nextExpConfig != null) {
			newExp -= expConfig.experience;
			newLevel++;
			expConfig = getExpConfig(expId, newLevel, id);
			nextExpConfig = getExpConfig(expId, newLevel + 1, id);
		}
		// 不能升了，设置经验为最大
		if (expConfig != null && newExp > expConfig.experience) {
			newExp = expConfig.experience;
		}
		return new int[] { newExp, newLevel };
	}

	/** 
	 * 手动升级，对于一个玩家只有一种等级的，例如玩家等级，vip等级 等等
	 * @param expId 经验id
	 * @param subId	子id，如果同一类型下有多个配置，用这个区分。
	 * @return
	 */
	public static int[] levelUp(Player player, int expId, int subId) {
		Asset expAsset = Asset.get(expId);
		if (expAsset.Type != 2) {
			throw new IllegalArgumentException("不是经验id");
		}
		int curExp = (int) player.getCurrencyModule().get(expAsset);
		int curLevel = player.getLevel(expAsset);
		ExpConfig expConfig = getExpConfig(expId, curLevel, subId);
		ExpConfig nextExpConfig = getExpConfig(expId, curLevel + 1, subId);
		if (expConfig != null && curExp >= expConfig.experience && nextExpConfig != null) {
			curExp -= expConfig.experience;
			curLevel++;
			player.getPlayerModule().getExpLevelMap().add(expId);
			player.getCurrencyModule().setCount(expId, curExp);
		}
		return new int[] { curExp, curLevel };
	}

	/** 
	 * 获取某个升级配置。 
	 * @param id  经验id
	 * @param level 等级
	 * @param subId	子id，如果同一类型下有多个配置，用这个区分。
	 * @return
	 */
	@AiExport
	public static ExpConfig getExpConfig(int id, int level, int subId) {
		if (id == Asset.playerExp.ID) {
			return UserUpgradeManager.instance().getNullable(level);
		} else if (id == Asset.FundPass.ID) {
			return FundPassUpgradeManager.instance().getUIExpTypeLv(id, level);
		} else if (id == Asset.BrawlPoint.ID) {
			return FundPassUpgradeManager.instance().getUIExpTypeLv(id, level);
		} else if (id == Asset.QiankunMirrorExp.ID) {
			return QiankunMirrorLvManager.instance().getNullable(level);
		} else if (id == Asset.Favorability.ID) {
			return FairyFriendFavorabilityManager.instance().getUIFairyListIDLV(subId, level);
		} else if (id == Asset.VIPExp.ID) {
			return VIPManager.instance().getNullable(level);
		} else if (id == Asset.CatalogPoints.ID) {
			return HeroBandBookManager.instance().getNullable(level);
		} else if (id == Asset.RSGTreeExp.ID) {
			return RSGTreeLvManager.instance().getNullable(level);
		}
		throw new IllegalArgumentException("没有实现的经验id： " + id);
	}

	/** 
	 * 获取玩家的逻辑服务器id
	 * @param playerId
	 * @return
	 */
	@AiExport
	public static String getServerId(long playerId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player != null) {
			return player.getServerId();
		}
		SimplePlayer simplePlayer = getSimplePlayer(playerId);
		return simplePlayer != null ? simplePlayer.getServerId() : null;
	}

	/** 
	 * 从数据库中载入所有玩家数据，逐个执行修正逻辑，发生异常继续处理，不中断。 
	 * @param function  修正方法，返回true为数据修正了，需要保存，false为数据没有修改，不需要保存
	 */
	public static void loadAndProcessPlayers(Function<Player, Boolean> function) {
		PlayerDataMapper mapper = SpringContextLoader.getContext().getBean(PlayerDataMapper.class);
		OffsetBatchQuery<PlayerData> batchQuery = (offset, limit) -> mapper.getBatchOffset(offset, limit);
		Consumer<PlayerData> processor = playerData -> {
			PlayerHelper.loadPlayerFromDb(playerData).compose(player -> {
				return modifyPlayerOffline(function, player);
			}).onFailure(r -> {
				cleanupFailedOfflineInit(playerData.getPlayerId(), r);
				log.error("loadAndProcessPlayers error, playerId: {}", playerData.getPlayerId(), r);
			}).toCompletionStage().toCompletableFuture().join();
		};
		BatchProcessResult processBatchParallel = BatchQueryUtil.processBatchParallel(batchQuery, processor, true);
		log.info("loadAndProcessPlayers result: {}", processBatchParallel);
	}

	@Deprecated
	public static Future<?> modifyPlayerNew(long playerId, Function<Player, Boolean> function) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		boolean online = player != null;
		if (player == null) {
			String serverId = PlayerManager.getInstance().getServerId(playerId);
			if (StringUtils.isEmpty(serverId)) {
				return PlayerHelper.loadPlayerFromDb(playerId).compose(playerDb -> {
					log.debug("modifyPlayer from db in current server, playerId: {}, serverId: {}",
							playerId, ServerContext.getInstance().getServerId());
					return modifyPlayerFinal(function, playerDb, online);
				}).onFailure(e -> {
					cleanupFailedOfflineInit(playerId, e);
					log.error("modifyPlayer error, playerId: {}", playerId, e);
				});
			} else {
				log.debug("modifyPlayer in other server, playerId: {}, serverId: {}", playerId, serverId);
				Optional<Method> currentMethod = MethodUtil.getCurrentMethod(PlayerHelper.class);
				return runCurrentMethodInOtherServer(serverId, currentMethod.get(), playerId, function);
			}
		} else {
			log.debug("modifyPlayer in current server, playerId: {}, serverId: {}", playerId, ServerContext.getInstance().getServerId());
			return modifyPlayerFinal(function, player, online);
		}
	}

	@Deprecated
	private static Future<?> runCurrentMethodInOtherServer(String serverId, Method method, Object... methodArgs) {
		GameServerInterface gameServerInterface = GameServer.getInstance().getGameServerInterface(CallType.PointToPoint, serverId);
		Class<?> thisClass = method.getDeclaringClass();
		if (method.getModifiers() == Modifier.STATIC) {
			return (Future<?>) gameServerInterface.invokeStatic(thisClass, method.getName(), method.getParameterTypes(), methodArgs);
		} else {
			return (Future<?>) gameServerInterface.invoke2(thisClass.getName(), method.getName(), method.getParameterTypes(), methodArgs);
		}
	}

	public static Future<?> modifyPlayer(long playerId, Function<Player, Boolean> function) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		boolean online = player != null;
		if (player == null) {
			return PlayerHelper.loadPlayerFromDb(playerId).compose(playerDb -> {
				return modifyPlayerFinal(function, playerDb, online);
			}).onFailure(e -> {
				cleanupFailedOfflineInit(playerId, e);
				log.error("modifyPlayer error, playerId: {}", playerId, e);
			});
		} else {
			return modifyPlayerFinal(function, player, online);
		}
	}

	private static final Object ONLINE_STALE_FALLBACK = new Object();

	private static Future<?> modifyPlayerFinal(Function<Player, Boolean> function, Player player, boolean online) {
		Player modify = player;
		if (online) {
			GameClient gameClient = player.getGameClient();
			if (gameClient == null) {
				log.error("modifyPlayer gameClient is null, playerId: {}", player.getPlayerId());
				return Future.failedFuture("modifyPlayer gameClient is null, playerId: " + player.getPlayerId());
			}
			long pid = modify.getPlayerId();
			return ServerContext.getInstance().getProcessor().process(pid, () -> {
				// 入箱后二次校验玩家是否仍在内存且未进入登出态，防止并发登出导致写入落在已游离对象上静默丢失
				if (PlayerManager.getInstance().getPlayer(pid) != modify || modify.isIslogouting()) {
					return ONLINE_STALE_FALLBACK;
				}
				return PlayerWriteGuard.call(modify, () -> function.apply(modify));
			}, null).compose(res -> {
				if (res == ONLINE_STALE_FALLBACK) {
					log.info("modifyPlayer 在线实例已登出或失效，自动切回离线加载修改链路: playerId={}", pid);
					return PlayerHelper.loadPlayerFromDb(pid)
							.compose(playerDb -> modifyPlayerOffline(function, playerDb))
							.map(v -> (Object) v)
							.onFailure(e -> {
								cleanupFailedOfflineInit(pid, e);
								log.error("modifyPlayer offline fallback error, playerId: {}", pid, e);
							});
				}
				return Future.<Object>succeededFuture(res);
			});
		} else {
			return modifyPlayerOffline(function, modify);
		}
	}

	private static Future<?> modifyPlayerOffline(Function<Player, Boolean> function, Player player) {
		long playerId = player.getPlayerId();
		return ServerContext.getInstance().getProcessor().process(playerId, () -> {
			boolean modified;
			try {
				modified = Boolean.TRUE.equals(PlayerWriteGuard.call(player, () -> function.apply(player)));
			} catch (Throwable t) {
				// 离线回调抛异常且未发生持久化时，清理临时脏标记并安全释放离线桩与本服路由锁；若存在未决保存则 clearPlayer 返回 false 自动保留防覆盖保护
				PlayerSaveCoordinator.shared().clearUnpersistedOfflineTempDirty(playerId, player);
				if (PlayerHelper.clearPlayer(player)) {
					deletePlayerServerIdRouteIfOwnedBySelf(playerId);
				}
				throw t;
			}
			if (modified) {
				// 在该玩家串行虚拟线程邮箱内直接等待主表快照与独立表有序写通道 100% 落盘，随后摘除对象并释放路由锁，彻底消除邮箱外半落盘并发插队窗口
				AsyncUtils.await(Future.all(PlayerHelper.saveClientCache(playerId), DAO.flushAsync(playerId)));
			} else {
				// 只读离线扫描回调返回 false，不触发主表全量落盘，仅排空可能存在的独立表异步写并清除 beginMutation 留下的未落盘临时脏标
				AsyncUtils.await(DAO.flushAsync(playerId));
				PlayerSaveCoordinator.shared().clearUnpersistedOfflineTempDirty(playerId, player);
			}
			if (!PlayerHelper.clearPlayer(player)) {
				throw new IllegalStateException("玩家保存未决，保留离线对象与路由 playerId=" + playerId);
			}
			deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			return Future.succeededFuture();
		}, result -> result);
	}

	private static void cleanupFailedOfflineInit(long playerId, Throwable failure) {
		OfflinePlayerInitializationFailure initFailure = null;
		Throwable cur = failure;
		while (cur != null) {
			if (cur instanceof OfflinePlayerInitializationFailure found) {
				initFailure = found;
				break;
			}
			cur = cur.getCause();
		}
		if (initFailure != null && initFailure.player() != null) {
			Player failedTemp = initFailure.player();
			PlayerSaveCoordinator.shared().clearUnpersistedOfflineTempDirty(playerId, failedTemp);
			if (clearPlayer(failedTemp)) {
				deletePlayerServerIdRouteIfOwnedBySelf(playerId);
			}
		}
	}

	/**
	 * 仅当 Redis 中 {@code PLAYER_SERVER_ID} 归属当前节点时才通过 Redis Lua CAS 原子删除，
	 * 彻底消除 {@code GET + DEL} 之间的 TOCTOU 窗口，避免误删已迁移至其他节点的在线路由锁。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void deletePlayerServerIdRouteIfOwnedBySelf(long playerId) {
		if (playerId <= 0L || RedisUtil.getRedis() == null) {
			return;
		}
		try {
			String currentServerId = ServerContext.getInstance().getServerId();
			if (StringUtils.isEmpty(currentServerId)) {
				return;
			}
			String key = CacheType.PLAYER_SERVER_ID.key(playerId);
			if (AsyncUtils.isEventLoopThread()) {
				cn.game.util.LuaScriptUtil.deleteIfMatchDefaultCodecAsync(key, currentServerId)
						.exceptionally(err -> {
							log.error("CRITICAL: async CAS delete PLAYER_SERVER_ID failed: playerId={}", playerId, err);
							return false;
						});
				return;
			}
			cn.game.util.LuaScriptUtil.deleteIfMatchDefaultCodec(key, currentServerId);
		} catch (Throwable t) {
			log.error("CRITICAL: failed to CAS delete PLAYER_SERVER_ID owned by self: playerId={}", playerId, t);
		}
	}

	/**
	 * 按角色名或角色 ID 同步查找玩家简要信息。
	 *
	 * @param playerName 角色名（playerId <= 0 时生效）
	 * @param playerId 角色 ID
	 * @return 玩家简要信息（未找到时返回 null）
	 */
	public static SimplePlayer searchPlayer(String playerName, long playerId) {
		if (playerId > 0) {
			return searchPlayer(playerId);
		} else if (playerName != null) {
			long playerId2 = PlayerNameManager.getInstance().getPlayerId(playerName);
			if (playerId2 <= 0) {
				return null;
			}
			return searchPlayer(playerId2);
		}
		throw new IllegalArgumentException("playerName and playerId can not both be empty");
	}

	/**
	 * 按角色 ID 同步获取玩家简要信息（在线走远端同步代理快照，离线走二级缓存）。
	 *
	 * @param playerId 角色 ID
	 * @return 玩家简要信息
	 */
	public static SimplePlayer searchPlayer(long playerId) {
		if (playerId <= 0) {
			return null;
		}
		if (PlayerManager.getInstance().isOnlineInCurrentServer(playerId)) {
			Player local = PlayerManager.getInstance().getPlayer(playerId);
			if (local != null) {
				return new SimplePlayer(local);
			}
		}
		if (PlayerManager.getInstance().isOnline(playerId)) {
			try {
				GameServerInterface playerProxy = ServerHelper.getPlayerNodeProxy(playerId);
				return playerProxy.getSimplePlayer(playerId);
			} catch (Exception e) {
				log.warn("searchPlayer online RPC fallback to Redis cache: playerId={}", playerId, e);
			}
		}
		return PlayerHelper.getSimplePlayer(playerId);
	}

	/**
	 * 在虚拟线程中同步校验玩家文本内容是否合法（底层等待微信异步 HTTP 接口返回）。
	 *
	 * @param player 发起玩家
	 * @param msg 待校验文本
	 * @return true 表示合法可发送，false 表示违规或校验失败
	 */
	public static boolean checkContextDataSync(Player player, String msg) {
		AsyncUtils.checkEventLoop();
		try {
			return Boolean.TRUE.equals(AsyncUtils.await(checkContextData(player, msg)));
		} catch (Exception e) {
			log.warn("checkContextDataSync failed: playerId={}", player != null ? player.getPlayerId() : 0L, e);
			return false;
		}
	}

	/**
	 * https://developers.weixin.qq.com/miniprogram/dev/OpenApiDoc/sec-center/sec-check/msgSecCheck.html#HTTPS-%E8%B0%83%E7%94%A8
	 * 检查玩家 的文本消息是否非法
	 * @param player
	 * @param msg
	 * @return true 可以发送， false 不可以发送
	 */
	public static Future<Boolean> checkContextData(Player player, String msg) {
		Promise<Boolean> promise = Promise.promise();
		if (Config.wechatAccessToken == null || Config.DISABLE_WECHAT_CONTENT_CHECK
				|| (player != null && PlayerSaveCoordinator.isSandboxPlayerId(player.getPlayerId()))) {
			return Future.succeededFuture(true);
		}
		String url = String.format("https://api.weixin.qq.com/wxa/msg_sec_check?access_token=%s", Config.wechatAccessToken);
		Map<String, Object> data = new HashMap<>();
		data.put("content", msg);
		data.put("version", 2);
		data.put("scene", 2);
		data.put("openid", player.getOpenId());
		VxHolder.post(url, response -> {
			if (response != null) {
				int errcode = response.getInteger("errcode");
				if (errcode == 0) {
					JsonObject dataResult = response.getJsonObject("result");
					if (dataResult.getInteger("label") == 100) {
						promise.complete(true);
						return;
					}
				}
			}
			promise.complete(false);
		}, err -> {
			log.warn("WeChat msg_sec_check HTTP error", err);
			promise.fail(err);
		}, data);
		return promise.future();
	}

	public static SimplePlayer getSimplePlayer(long playerId) {
		String key = CacheType.PLAYER_SIMPLE.key(playerId);
		SimplePlayer simplePlayer = null;
		try {
			simplePlayer = RedisLocalCache.getInstance().get(key);
		} catch (Exception e) {
			log.warn("getSimplePlayer from cache failed for playerId: {}", playerId, e);
		}
		if (simplePlayer == null) {
			Player p = PlayerManager.getInstance().getPlayer(playerId);
			if (p != null) {
				return new SimplePlayer(p);
			}
			if (PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
				SimplePlayer fallback = new SimplePlayer();
				fallback.setId(playerId);
				fallback.setName("Sandbox_" + playerId);
				fallback.setLevel(100);
				fallback.setOnline(true);
				fallback.setServerId(ServerContext.getInstance().getServerId() != null ? ServerContext.getInstance().getServerId() : "1");
				return fallback;
			}
			log.warn("getSimplePlayer from redis is null, playerId: {}", playerId);
		}
		return simplePlayer;
	}
}
