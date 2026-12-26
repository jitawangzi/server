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
		for (Entry<Integer, Integer> entry : list) {
			if (!isEnough(player, entry.getKey(), entry.getValue())) {
				return false;
			}
		}
		return true;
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
		for (int i = 0; i < list.length; i++) {
			if (!isEnough(player, list[i])) {
				return false;
			}
		}
		return true;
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
		for (int i = 0; i < list.length; i += 2) {
			if (!isEnough(player, list[i], list[i + 1])) {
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
		List<RewardInfo> ret = new ArrayList<>();
		Iterator<RewardInfo> iterator = rewards.iterator();
		while (iterator.hasNext()) {
			RewardInfo rewardInfo = (RewardInfo) iterator.next();
			if (rewardInfo.hasItem()) {
				ItemInfo item = rewardInfo.getItem();
				ret.addAll(addResources(player, item.getId(), item.getCount() * multiple, OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasAsset()) {
				AssetInfo asset = rewardInfo.getAsset();
				ret.addAll(addResources(player, asset.getId(), (int) asset.getCount() * multiple, OpType.BattleEndMultipleReward));
			} else if (rewardInfo.hasGem()) {
				GemInfo asset = rewardInfo.getGem();
				ret.addAll(addResources(player, asset.getConfigId(), (int) 1 * multiple, OpType.BattleEndMultipleReward));
			}else if (rewardInfo.hasEquip()) {
				EquipInfo asset = rewardInfo.getEquip();
				ret.addAll(addResources(player, asset.getConfigId(), 1 * multiple, OpType.BattleEndMultipleReward));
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
		cn.game.games.core.guard.ModuleFieldAccessGuard.verifyExplicitMutationOwnership(player, "PlayerHelper#addResources");
		if (value < 0) {
			return Collections.EMPTY_LIST;
		}
		List<RewardInfo> rewards = null;
		try {
			GoodsModule goodsModule = player.getGoodsModule(id);
			rewards = goodsModule.addReward(id, value, opType);
			cn.game.games.core.guard.RequestInvariantAuditor.recordCreditedRewards(player.getPlayerId(), rewards, opType, notify);
			log.info("player[{}] addReward  id[{}]count[{}]opType[{}]", player.getPlayerId(), id, value, opType);
			player.fireAndHandleEvent(EventTypeEnum.GetItem, id, value);
			BIHelper.resourceUpdate(player, id, value, opType, true);
			RequestTraceService.recordResourceEvent(player.getPlayerId(), id, value, true, opType != null ? opType.name() : "None");
			if (notify && !rewards.isEmpty()) {
				player.getGameClient().sendProtocol(PbBuilder.buildRewardPush(rewards));
			}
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
				goods.setCount((goods.getCount() + (int) (goods.getCount() * additionValue / 10000f)));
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
		// 各个模块各自刷新
		player.fireAndHandleEvent(EventTypeEnum.NewDay);

		player.getData().setRefreshDay(nowDay);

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

		player.fireAndHandleEvent(EventTypeEnum.NewWeek);

		player.getData().setRefreshWeek(nowWeek);

		log.info("new week refresh player:" + playerId + " succ");

	}

	public static void refreshMonth(Player player) {
		int nowMonth = DateUtil.getMonth();
		// 设置参数
		if (player.getData().getRefreshMonth() == 0) {
			player.getData().setRefreshMonth(nowMonth);
			return;
		}
		if (nowMonth == player.getData().getRefreshMonth()) {
			return;
		}
		long playerId = player.getData().getPlayerId();
		log.info("new month refresh player:" + playerId);
		player.fireAndHandleEvent(EventTypeEnum.NewMonth);

		player.getData().setRefreshMonth(nowMonth);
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
		player.fireAndHandleEvent(EventTypeEnum.NewDay5);

		player.getData().setRefreshFiveDay(refTime);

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
			player.getGameClient().sendProtocol(message);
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
	 * 将消息广播给跨服玩家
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
			VxHolder.requestRemoteServer(serverIds.get(i), builder.build());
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
	 * 重连
	 * @param newGameClient
	 * @param reconnect 客户端传递的参数，是否是重连
	 * @param playerId
	 * @return  是否重连了
	 */
	public static boolean reconnect(GameClient newGameClient, boolean reconnect, long playerId, Account account){
		if (playerId == 0) {
			return false;
		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return false;
		}
        return PlayerWriteGuard.call(player, () -> reconnectGuarded(newGameClient, reconnect, playerId, account, player));
    }
    /** 已检查写保护的重连流程，必须由玩家邮箱调用。 */
    private static boolean reconnectGuarded(GameClient newGameClient, boolean reconnect, long playerId, Account account, Player player) {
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
//		PlayerHelper.refresh(player);
		if (reconnect) {
			player.fireAndHandleEvent(EventTypeEnum.Reconnect);
		} else {
			player.fireAndHandleEvent(EventTypeEnum.Relogin);
			player.fireAndHandleEvent(EventTypeEnum.LoginSuccess);
		}
		PlayerLoginResponse_01000002.Builder resp2 = PlayerLoginResponse_01000002.newBuilder();
		resp2.setReconnect(reconnect);
		resp2.setInfo(PbBuilder.buildPlayerInfo(player));
		resp2.setTime(System.currentTimeMillis() + "");
		newGameClient.sendProtocol(resp2);
		return true;
	}
	public static boolean reconnectNew(GameClient newGameClient,boolean reconnect, long playerId) {
		if (playerId == 0) {
			return false;
		}
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return false;
		}
        return PlayerWriteGuard.call(player, () -> reconnectNewGuarded(newGameClient, reconnect, playerId, player));
    }
    /** 已检查写保护的旧重连协议实现，只能在玩家邮箱内调用。 */
    private static boolean reconnectNewGuarded(GameClient newGameClient, boolean reconnect, long playerId, Player player) {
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
		
//		player.setAccount(account);
		player.setGameClient((GameClient) newGameClient);
//		PlayerHelper.refresh(player);
		if (reconnect) {
			player.fireAndHandleEvent(EventTypeEnum.Reconnect);
		} else {
			player.fireAndHandleEvent(EventTypeEnum.Relogin);
			player.fireAndHandleEvent(EventTypeEnum.LoginSuccess);
		}
		PlayerLoginResponse_01000002.Builder resp2 = PlayerLoginResponse_01000002.newBuilder();
		resp2.setReconnect(reconnect);
		resp2.setInfo(PbBuilder.buildPlayerInfo(player));
		resp2.setTime(System.currentTimeMillis() + "");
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

		return getPlayerDistributedLock(playerId).compose(rr -> {
			return DAO.<PlayerData>execute(PlayerDataMapper.class, MapperConstant.selectByPrimaryKey, playerId).compose(r -> {
				if (r == null) {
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
		String key = CacheType.PLAYER_SIMPLE.key(player.getData().getPlayerId());
		return RedisLocalCache.getInstance().putAsync(key, new SimplePlayer(player));
	}

	/** 
	 * 同步保存，一般只在初始化时使用
	 * @param player
	 */
	public static void saveSimplePlayerToRedisSync(Player player) {
		String key = CacheType.PLAYER_SIMPLE.key(player.getData().getPlayerId());
		RedisLocalCache.getInstance().put(key, new SimplePlayer(player));
	}

	public static Future<Player> saveSimplePlayer(Player player) {
		Future<Void> future = saveSimplePlayerToRedis(player);
		return future.map(player);
	}
	public static Future<Player> updateUserServer(Player player) {
		PlayerData data = player.getData(); 
		RemoteLoginServerInterface remoteLoginInterfaceProxy = ServerHelper.getRemoteLoginInterfaceProxy(); 
		Future<Void> future = remoteLoginInterfaceProxy.updateUserServer(data.getServerId(), data.getUid(), data.getPlayerId(), data.getName(),player.getLevel()); 
		return future.map(player);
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
	 * 从数据库中查询玩家除了PlayerData表的其他表数据
	 * 独立的表存储的玩家模块数据
	 * @param player
	 * @return 
	 */
	public static Future<Player> selectPlayerModuleData(Player player) {
		List<DbTask> dbTasks = initDbTasks(player);
		return DAO.executeDbTaskList(dbTasks).compose(r -> initPlayerModuleFromDb(player, r));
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
	 * 退出，数据存库
	 * @param playerId
	 * @return 
	 */
	public static Future<Object> logout(long playerId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return Future.succeededFuture();
		}
		player.setOnline(false);
		PlayerData data = player.getData();
		data.setOfflineTime(System.currentTimeMillis());
		data.setGameTime(data.getGameTime() + (int) ((data.getOfflineTime() - DateUtil.parseDate(data.getLoginDate()).getTime()) / 1000));

		return saveClientCache(playerId).compose(r -> {
			if (!clearPlayer(player)) { throw new IllegalStateException("保存仍有风险或玩家身份已变，禁止退出清理"); }

			// 推送玩家离线的微信通知
			player.addWechatOfflineNotifyTask();

			GameLogger.logout(player);
			PushService.getInstance().delPlayerTags(playerId);
			return Future.succeededFuture();
		}).compose(v -> {
			RFuture<Boolean> deleteAsync = RedisUtil.deleteAsync(CacheType.PLAYER_SERVER_ID.key(playerId));
			return Future.fromCompletionStage(deleteAsync);
		}).compose(v -> {
			// 保存SimplePlayer 到redis。
			return PlayerHelper.saveSimplePlayerToRedis(player);
		}).compose(v -> {
			// 更新最近的服务器
			return PlayerHelper.updateUserServer(player);
		}).mapEmpty().recover(e -> {
			log.error("Error during logout cache process for playerId: " + playerId, e);
			return Future.failedFuture(e);
		});
		
	}
	
	/**
	 * 退出，数据存库 —— 增加步骤耗时打印
	 * @param playerId
	 * @return
	 */
	public static Future<Object> logoutDebug(long playerId) {
	    final long t0 = System.nanoTime();

	    // 用于收集各阶段耗时与数据
	    class LogoutTiming {
	        long tStart = t0;

	        long tGetPlayerEnd;
	        long tPrepareDataEnd;
	        long tSaveClientCacheEnd;
	        long tClearPlayerEnd;
	        long tWechatNotifyEnd;
	        long tGameLoggerEnd;
	        long tDelTagsEnd;
	        long tDeleteRedisKeyEnd;
	        long tSaveSimplePlayerEnd;
	        long tAllDone;

	        Player player;
	    }

	    LogoutTiming timing = new LogoutTiming();

	    // 步骤1：获取玩家
	    Player player = PlayerManager.getInstance().getPlayer(playerId);
	    timing.tGetPlayerEnd = System.nanoTime();

	    if (player == null) {
	        long done = System.nanoTime();
	        log.info(String.format(
	                "logout timing | playerId=%d | getPlayer=%dms | total=%dms | note=player not found",
	                playerId,
	                ms(timing.tStart, timing.tGetPlayerEnd),
	                ms(timing.tStart, done)
	        ));
	        return Future.succeededFuture();
	    }

	    timing.player = player;

	    // 步骤2：本地数据准备（标记离线、累计在线时长）
	    player.setOnline(false);
	    PlayerData data = player.getData();
	    data.setOfflineTime(System.currentTimeMillis());
	    data.setGameTime(data.getGameTime() + (int) ((data.getOfflineTime() - DateUtil.parseDate(data.getLoginDate()).getTime()) / 1000));
	    timing.tPrepareDataEnd = System.nanoTime();

	    // 步骤3：保存客户端缓存
	    return saveClientCache(playerId).compose(r -> {
	        timing.tSaveClientCacheEnd = System.nanoTime();

	        // 步骤4：清理玩家
	        if (!clearPlayer(player)) { throw new IllegalStateException("保存仍有风险或玩家身份已变，禁止退出清理"); }
	        timing.tClearPlayerEnd = System.nanoTime();

	        // 步骤5：推送玩家离线微信通知
	        player.addWechatOfflineNotifyTask();
	        timing.tWechatNotifyEnd = System.nanoTime();

	        // 步骤6：登出日志
	        GameLogger.logout(player);
	        timing.tGameLoggerEnd = System.nanoTime();

	        // 步骤7：删除推送标签
	        PushService.getInstance().delPlayerTags(playerId);
	        timing.tDelTagsEnd = System.nanoTime();

	        log.info(String.format(
	                "logout timing (after saveClientCache block) | playerId=%d | getPlayer=%dms | prepareData=%dms | saveClientCache=%dms | clearPlayer=%dms | wechatNotify=%dms | gameLogger=%dms | delTags=%dms | elapsed=%dms",
	                playerId,
	                ms(timing.tStart, timing.tGetPlayerEnd),
	                ms(timing.tGetPlayerEnd, timing.tPrepareDataEnd),
	                ms(timing.tPrepareDataEnd, timing.tSaveClientCacheEnd),
	                ms(timing.tSaveClientCacheEnd, timing.tClearPlayerEnd),
	                ms(timing.tClearPlayerEnd, timing.tWechatNotifyEnd),
	                ms(timing.tWechatNotifyEnd, timing.tGameLoggerEnd),
	                ms(timing.tGameLoggerEnd, timing.tDelTagsEnd),
	                ms(timing.tStart, timing.tDelTagsEnd)
	        ));
	        return Future.succeededFuture();
	    }).compose(v -> {
	        // 步骤8：删除 Redis 中的 PLAYER_SERVER_ID
	        RFuture<Boolean> deleteAsync = RedisUtil.deleteAsync(CacheType.PLAYER_SERVER_ID.key(playerId));
	        return Future.fromCompletionStage(deleteAsync).onSuccess(x -> {
	            timing.tDeleteRedisKeyEnd = System.nanoTime();
	        });
	    }).compose(v -> {
	        // 步骤9：保存 SimplePlayer 到 Redis
	        return PlayerHelper.saveSimplePlayerToRedis(timing.player).onSuccess(x -> {
	            timing.tSaveSimplePlayerEnd = System.nanoTime();

	            timing.tAllDone = timing.tSaveSimplePlayerEnd;
	            log.info(String.format(
	                    "logout timing summary | playerId=%d | getPlayer=%dms | prepareData=%dms | saveClientCache=%dms | clearPlayer=%dms | wechatNotify=%dms | gameLogger=%dms | delTags=%dms | deleteRedisKey=%dms | saveSimplePlayer=%dms | total=%dms",
	                    playerId,
	                    ms(timing.tStart, timing.tGetPlayerEnd),
	                    ms(timing.tGetPlayerEnd, timing.tPrepareDataEnd),
	                    ms(timing.tPrepareDataEnd, timing.tSaveClientCacheEnd),
	                    // 注意：clear/wechat/log/delTags 在同一个 onSuccess 里顺序执行
	                    ms(timing.tSaveClientCacheEnd, timing.tClearPlayerEnd),
	                    ms(timing.tClearPlayerEnd, timing.tWechatNotifyEnd),
	                    ms(timing.tWechatNotifyEnd, timing.tGameLoggerEnd),
	                    ms(timing.tGameLoggerEnd, timing.tDelTagsEnd),
	                    ms(timing.tDelTagsEnd, timing.tDeleteRedisKeyEnd),
	                    ms(timing.tDeleteRedisKeyEnd, timing.tSaveSimplePlayerEnd),
	                    ms(timing.tStart, timing.tAllDone)
	            ));
	        });
	    }).mapEmpty().recover(e -> {
	        long errNow = System.nanoTime();
	        // 尽可能输出已采集的各阶段耗时
	        log.error(String.format(
	                "logout error | playerId=%d | err=%s | getPlayer=%dms | prepareData=%dms | saveClientCache=%dms | clearPlayer=%dms | wechatNotify=%dms | gameLogger=%dms | delTags=%dms | deleteRedisKey=%dms | saveSimplePlayer=%dms | elapsed=%dms",
	                playerId,
	                String.valueOf(e),
	                safeMs(timing.tStart, timing.tGetPlayerEnd),
	                safeMs(timing.tGetPlayerEnd, timing.tPrepareDataEnd),
	                safeMs(timing.tPrepareDataEnd, timing.tSaveClientCacheEnd),
	                safeMs(timing.tSaveClientCacheEnd, timing.tClearPlayerEnd),
	                safeMs(timing.tClearPlayerEnd, timing.tWechatNotifyEnd),
	                safeMs(timing.tWechatNotifyEnd, timing.tGameLoggerEnd),
	                safeMs(timing.tGameLoggerEnd, timing.tDelTagsEnd),
	                safeMs(timing.tDelTagsEnd, timing.tDeleteRedisKeyEnd),
	                safeMs(timing.tDeleteRedisKeyEnd, timing.tSaveSimplePlayerEnd),
	                ms(timing.tStart, errNow)
	        ), e);
	        return Future.failedFuture(e);
	    });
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
		return true;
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
			nextExpConfig = getExpConfig(expId, newLevel, id);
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
	 * 异步获取某玩家虚拟的服务器id
	 * @param playerId
	 * @return
	 */
	public static Future<String> getServerIdAsync(long playerId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player != null) {
			return Future.succeededFuture(player.getServerId());
		}
		Future<SimplePlayer> simplePlayer = RedisLocalCache.getInstance().getAsync(CacheType.PLAYER_SIMPLE.key(playerId));
		return simplePlayer.map(SimplePlayer::getServerId);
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
		return simplePlayer.getServerId();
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
				log.error("loadAndProcessPlayers error, playerId: " + playerData.getPlayerId());
			}).toCompletionStage().toCompletableFuture().join();
		};
		BatchProcessResult processBatchParallel = BatchQueryUtil.processBatchParallel(batchQuery, processor, true);
		log.info("loadAndProcessPlayers result: " + processBatchParallel);
	}

	@Deprecated
	public static Future<?> modifyPlayerNew(long playerId, Function<Player, Boolean> function) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		boolean online = player != null;
		if (player == null) { // 不在本服or不在线
			String serverId = PlayerManager.getInstance().getServerId(playerId);
			if (StringUtils.isEmpty(serverId)) { // 不在线，从数据库中载入
				return PlayerHelper.loadPlayerFromDb(playerId).compose(playerDb -> {
					log.debug("modifyPlayer from db in current server, playerId: " + playerId + ", serverId: "
							+ ServerContext.getInstance().getServerId());
					return modifyPlayerFinal(function, playerDb, online);
				}).onFailure(e -> {
					log.error("modifyPlayer error, playerId: " + playerId);
				});
			} else {
				// 在其他服务器，转到其他服务器处理。
				log.debug("modifyPlayer in other server, playerId: " + playerId + ", serverId: " + serverId);
				Optional<Method> currentMethod = MethodUtil.getCurrentMethod(PlayerHelper.class);
				return runCurrentMethodInOtherServer(serverId, currentMethod.get(), playerId, function);
			}
		} else {
			log.debug("modifyPlayer in current server, playerId: " + playerId + ", serverId: " + ServerContext.getInstance().getServerId());
			// 本服在线，直接处理
			return modifyPlayerFinal(function, player, online);
		}
	}

	/** 
	 * 在其他服务器上执行当前方法
	 * @param serverId  服务器id
	 * @param methodArgs	方法参数
	 * @return
	 */
	@Deprecated
	private static Future<?> runCurrentMethodInOtherServer(String serverId, Method method, Object... methodArgs) {
		GameServerInterface gameServerInterface = GameServer.getInstance().getGameServerInterface(CallType.PointToPoint, serverId);
		Class<?> thisClass = method.getDeclaringClass();
		if (method.getModifiers() == Modifier.STATIC) {
			// 当前方法是静态方法， 调用
			return (Future<?>) gameServerInterface.invokeStatic(thisClass, method.getName(), method.getParameterTypes(), methodArgs);
		} else {
			// 如果当前方法是实例方法
			return (Future<?>) gameServerInterface.invoke2(thisClass.getName(), method.getName(), method.getParameterTypes(), methodArgs);
		}
	}

	/** 
	 * 
	 * 修改玩家数据, 允许在服务器运行时修改
	 * 如果玩家在线，直接修改内存数据，否则从数据库中加载数据修改
	 * 如果玩家在其他服务器，先抛出异常，后续完善,因为Function 不能被序列化到远程服务器
	 * 需要保证被修改的玩家不在线，或者在本服务器在线。 可以借助远程接口代理实现
	 * 特殊的修改逻辑，只能预先定义远程接口方法。 
	 * 
	 * @param playerId
	 * @param function 修改数据的方法，结果true表示数据修改了， false表示数据没有修改
	 */
	public static Future<?> modifyPlayer(long playerId, Function<Player, Boolean> function) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		boolean online = player != null;
		if (player == null) {
			// 先不处理在其他服务器在线的情况， 后续再处理，如果发生先失败
			return PlayerHelper.loadPlayerFromDb(playerId).compose(playerDb -> {
				return modifyPlayerFinal(function, playerDb, online);
			}).onFailure(e -> {
				log.error("modifyPlayer error, playerId: " + playerId);
			});
		} else {
			return modifyPlayerFinal(function, player, online);
		}
	}

	private static Future<?> modifyPlayerFinal(Function<Player, Boolean> function, Player player, boolean online) {
		Player modify = player;
		if (online) {
			GameClient gameClient = player.getGameClient();
			if (gameClient == null) {
				log.error("modifyPlayer gameClient is null, playerId: " + player.getPlayerId());
				return Future.failedFuture("modifyPlayer gameClient is null, playerId: " + player.getPlayerId());
			}
			return ServerContext.getInstance().getProcessor().process(modify.getPlayerId(), () -> PlayerWriteGuard.call(modify, () -> function.apply(modify)), null);
		} else {
			return modifyPlayerOffline(function, modify);
		}
	}

	private static Future<?> modifyPlayerOffline(Function<Player, Boolean> function, Player player) {
        return ServerContext.getInstance().getProcessor().process(player.getPlayerId(), () -> {
            PlayerWriteGuard.call(player, () -> function.apply(player));
            // 保守作用域即使业务返回false也可能有变化，统一保存后才能释放离线对象。
            return PlayerHelper.saveClientCache(player.getPlayerId());
        }, result -> result).compose(v -> {
			// 修改完玩家数据后，需要从缓存中清除数据
			if (!PlayerHelper.clearPlayer(player)) { return Future.failedFuture("玩家保存未决，保留离线对象与路由"); }
			RedisUtil.delete(CacheType.PLAYER_SERVER_ID.key(player.getPlayerId()));
			return Future.succeededFuture();
		});
	}

	/** 
	 * 按照名字或者id查找玩家
	 * @param playerName
	 * @param playerId
	 * @return
	 */
	public static SimplePlayer searchPlayer(String playerName, long playerId) {
		if (playerId > 0) {
			return AsyncUtils.await(searchPlayer(playerId)) ; 
		} else if (playerName != null) {
			long playerId2 = PlayerNameManager.getInstance().getPlayerId(playerName); 
			Future<SimplePlayer> searchPlayer = searchPlayer(playerId2);
			return AsyncUtils.await(searchPlayer) ;
		}
		throw new IllegalArgumentException("playerName and playerId can not both be empty") ;
	}
	public static Future<SimplePlayer> searchPlayer(long playerId) {
		if (PlayerManager.getInstance().isOnline(playerId)) {
			GameServerInterface playerProxy = ServerHelper.getPlayerProxy(playerId); 
			return playerProxy.getSimplePlayer(playerId); 
		}
		return PlayerHelper.getSimplePlayerAsync(playerId);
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
		/*{
			"content": "毛泽东你好",
				"version":2,
				"scene":2,
				"openid": "odN8m7fO2xG_3qneoOMxeWeOcmwQ"
		
		}*/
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
//							label	number	命中标签枚举值，100 正常；10001 广告；20001 时政；20002 色情；20003 辱骂；20006 违法犯罪；20008 欺诈；20012 低俗；20013 版权；21000 其他
					if (dataResult.getInteger("label") == 100) {
						promise.complete(true);
						return;
					}
				}
			}
			promise.complete(false);
		}, err -> {
			err.printStackTrace();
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
			log.warn("getSimplePlayer from cache failed for playerId: " + playerId, e);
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
			log.warn("getSimplePlayer from redis is null, playerId: " + playerId);
		}
		return simplePlayer; 
	}
	public static Future<SimplePlayer> getSimplePlayerAsync(long playerId) {
		String key = CacheType.PLAYER_SIMPLE.key(playerId);
		return RedisLocalCache.getInstance().getAsync(key);
	}
}
