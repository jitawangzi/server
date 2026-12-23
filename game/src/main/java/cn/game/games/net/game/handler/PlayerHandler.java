package cn.game.games.net.game.handler;

import cn.game.games.net.game.helper.PlayerWriteGuard;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import cn.game.core.base.ServerContext;
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.exception.LogicException;
import cn.game.core.id.IdUtil;
import cn.game.core.id.IdUtil.IdType;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.performance.DegradeStrategy;
import cn.game.core.performance.LoadLimitTypeEnum;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Item;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.GameServerStatus;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.data.mapper.PlayerDataMapper;
import cn.game.games.net.game.GameServer;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.manager.PlayerNameManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.battle.BattleModule;
import cn.game.games.net.game.module.battle.DaoHeartBattle;
import cn.game.games.net.game.module.battle.EquipTowerBattle;
import cn.game.games.net.game.module.battle.LingShanWenChanBattle;
import cn.game.games.net.game.module.battle.PVEVPBattle;
import cn.game.games.net.game.module.battle.ShiLuoZhenJingBattle;
import cn.game.games.net.game.module.battle.TowerBattle;
import cn.game.games.net.game.module.battle.WorldBossBattle;
import cn.game.games.net.game.module.battle.XiangYaoFuMoBattle;
import cn.game.games.net.game.module.currency.MoneyRecoverModule;
import cn.game.games.net.game.module.ginseng.GinsengTreeModule;
import cn.game.games.net.game.module.guild.GuildModule;
import cn.game.games.net.game.module.mail.MailModule;
import cn.game.games.net.game.module.player.IdConstant;
import cn.game.games.net.game.module.player.PlayerModule;
import cn.game.games.net.game.module.player.VarConstant;
import cn.game.games.net.game.module.player.figure.FigureModule;
import cn.game.games.net.game.module.player.pointreward.PointRewardModule;
import cn.game.games.net.game.module.player.pointreward.PointRewardType;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.AddressUtil;
import cn.game.games.util.DAO;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.BattleConfig;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.QuestionnaireConfig;
import cn.game.protocol.generated.config.WorldBossRewardConfig;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.BattleManager;
import cn.game.protocol.generated.manager.QuestionnaireManager;
import cn.game.protocol.generated.manager.WorldBossRewardManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg;
import cn.game.protocol.protobuf.PlayerMsg.ExpLevelInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAssetDataRequest_01000200;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAssetDataResponse_01000201;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAssetRecoverRequest_01000210;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAssetRecoverResponse_01000211;
import cn.game.protocol.protobuf.PlayerMsg.PlayerBriefInfoOtherRequest_01000009;
import cn.game.protocol.protobuf.PlayerMsg.PlayerBriefInfoRequest_01000007;
import cn.game.protocol.protobuf.PlayerMsg.PlayerCloudBoxRequest_01000042;
import cn.game.protocol.protobuf.PlayerMsg.PlayerCloudBoxResponse_01000043;
import cn.game.protocol.protobuf.PlayerMsg.PlayerFigureRequest_01000021;
import cn.game.protocol.protobuf.PlayerMsg.PlayerFigureResponse_01000022;
import cn.game.protocol.protobuf.PlayerMsg.PlayerFuncOpenRewardRequest_01000305;
import cn.game.protocol.protobuf.PlayerMsg.PlayerFuncOpenRewardResponse_01000306;
import cn.game.protocol.protobuf.PlayerMsg.PlayerGenderRequest_01000017;
import cn.game.protocol.protobuf.PlayerMsg.PlayerGenderResponse_01000018;
import cn.game.protocol.protobuf.PlayerMsg.PlayerGuideRequest_01000060;
import cn.game.protocol.protobuf.PlayerMsg.PlayerGuideResponse_01000061;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeadFrameRequest_01000015;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeadFrameResponse_01000016;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeadRequest_01000013;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeadResponse_01000014;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeartbeatResponse_01000006;
import cn.game.protocol.protobuf.PlayerMsg.PlayerImageRequest_01000019;
import cn.game.protocol.protobuf.PlayerMsg.PlayerImageResponse_0100001a;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLevelUpRequest_01000055;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLevelUpResponse_01000056;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginRequest_01000001;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginResponse_01000002;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLogoutResponse_01000004;
import cn.game.protocol.protobuf.PlayerMsg.PlayerNameRequest_01000011;
import cn.game.protocol.protobuf.PlayerMsg.PlayerNameResponse_01000012;
import cn.game.protocol.protobuf.PlayerMsg.PlayerPatrolInfoRequest_01000070;
import cn.game.protocol.protobuf.PlayerMsg.PlayerPatrolInfoResponse_01000071;
import cn.game.protocol.protobuf.PlayerMsg.PlayerQuestionnaireRequest_01000300;
import cn.game.protocol.protobuf.PlayerMsg.PlayerQuestionnaireResponse_01000301;
import cn.game.protocol.protobuf.PlayerMsg.PlayerQuestionnaireRewardRequest_01000302;
import cn.game.protocol.protobuf.PlayerMsg.PlayerQuestionnaireRewardResponse_01000303;
import cn.game.protocol.protobuf.PlayerMsg.PlayerReconnecRequest_01000065;
import cn.game.protocol.protobuf.PlayerMsg.PlayerReconnecResponse_01000066;
import cn.game.protocol.protobuf.PlayerMsg.PlayerRedPointRequest_01000075;
import cn.game.protocol.protobuf.PlayerMsg.PlayerRedPointResponse_01000076;
import cn.game.protocol.protobuf.PlayerMsg.PlayerSearchRequest_0100000b;
import cn.game.protocol.protobuf.PlayerMsg.PlayerSearchResponse_0100000c;
import cn.game.protocol.protobuf.PlayerMsg.PlayerShowRequest_01000039;
import cn.game.protocol.protobuf.PlayerMsg.PlayerShowResponse_0100003a;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.ServerMsg.GamePlayerLogoutRequest_7d000101;
import cn.game.protocol.protobuf.ServerMsg.LoginPlayerUidRequest_7d000018;
import cn.game.protocol.protobuf.ServerMsg.LoginPlayerUidResponse_7d000019;
import cn.game.util.BinarySearchUtil;
import cn.game.util.ConversionUtil;
import cn.game.util.DateUtil;
import cn.game.util.RedisUtil;
import cn.game.util.Rnd;
import cn.game.util.ServerType;
import cn.game.util.config.ConfigUtil;
import io.vertx.core.Future;

/**
 * 用户处理器
 */
@Component
public class PlayerHandler extends GameBaseHandler {

	@Override
	protected int getModule() {
		return 0x01;
	}

	@Override
	protected void inititialize() {

		putInvoker(PbProtocol.PlayerLoginRequest_01000001, this::login);
		putInvoker(PbProtocol.PlayerLogoutRequest_01000003, this::logout);
//		putInvoker(PbProtocol.PlayerCreateRequest_01000003, this::createPlayer);
		putInvoker(PbProtocol.PlayerHeartbeatRequest_01000005, this::heartbeat);
//		putInvoker(PbProtocol.PlayerPowerRequest_01000020, this::ap);
		putInvoker(PbProtocol.PlayerBriefInfoRequest_01000007, this::getPlayerBriefInfo);
		putInvoker(PbProtocol.PlayerBriefInfoOtherRequest_01000009, this::getPlayerOtherBriefInfo);
		putInvoker(PbProtocol.PlayerShowRequest_01000039, this::show);
//		putInvoker(PbProtocol.PlayerSpiritReceiveRequest_01000024, this::spiritReceive);

//		putInvoker(PbProtocol.ServerPlayerLoginRequest_01000001_01000051, this::pcLogin);
//		putInvoker(PbProtocol.PlayerCreateRequest_01000053, this::pcCreate);
//		putInvoker(PbProtocol.PlayerPlayerLoginRequest_01000001_01000055, this::pcChoose);
		putInvoker(PbProtocol.PlayerReconnecRequest_01000065, this::reconnect);
		putInvoker(PbProtocol.PlayerNameRequest_01000011, this::rename);
		putInvoker(PbProtocol.PlayerHeadRequest_01000013, this::head);
		putInvoker(PbProtocol.PlayerImageRequest_01000019, this::image);
		putInvoker(PbProtocol.PlayerHeadFrameRequest_01000015, this::headFrame);
		putInvoker(PbProtocol.PlayerGenderRequest_01000017, this::gender);
//		putInvoker(PbProtocol.ItemUseRequest_01000050, this::useItem);
		putInvoker(PbProtocol.PlayerCloudBoxRequest_01000042, this::cloudBox);
		putInvoker(PbProtocol.PlayerGuideRequest_01000060, this::guide);
		putInvoker(PbProtocol.PlayerPatrolInfoRequest_01000070, this::patrolInfo);
		putInvoker(PbProtocol.PlayerRedPointRequest_01000075, this::red);
		putInvoker(PbProtocol.PlayerSearchRequest_0100000b, this::searchPlayer);
		putInvoker(PbProtocol.PlayerAssetDataRequest_01000200, this::assetData);
		putInvoker(PbProtocol.PlayerQuestionnaireRequest_01000300, this::questionnaireInfo);
		putInvoker(PbProtocol.PlayerQuestionnaireRewardRequest_01000302, this::questionnaireReward);
		putInvoker(PbProtocol.PlayerFuncOpenRewardRequest_01000305, this::funcOpenReward);
		putInvoker(PbProtocol.PlayerLevelUpRequest_01000055, this::levelUp);
//		putInvoker(PbProtocol.PlayerDeleteRequest_01000070, this::delete);
		putInvoker(PbProtocol.PlayerFigureRequest_01000021, this::figure);

		putInvoker(PbProtocol.WechatSettingRequest_01100601, this::wechatSetting);
		putInvoker(PbProtocol.PlayerAssetRecoverRequest_01000210, this::assetRecover);
		putInvoker(PbProtocol.PlayerAdBIInfoRequest_01100603, this::biInfo);
		putInvoker(PbProtocol.PlayerTitleRequest_01000701, this::title);
		putInvoker(PbProtocol.PlayerChatBoxRequest_01000703, this::chatBox);
	}

	private void assetRecover(NetClient client, Object message) {
		PlayerAssetRecoverRequest_01000210 request = (PlayerAssetRecoverRequest_01000210) message;
		PlayerAssetRecoverResponse_01000211.Builder respBuilder = PlayerAssetRecoverResponse_01000211.newBuilder(); 
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		MoneyRecoverModule module = player.getModule(MoneyRecoverModule.class); 
		respBuilder.putAllAssetRecover(module.getIdUpdateTimeMap());
		client.sendProtocol(respBuilder.build());
	}
	private void biInfo(NetClient client, Object message) {
		PlayerMsg.PlayerAdBIInfoRequest_01100603 request = (PlayerMsg.PlayerAdBIInfoRequest_01100603) message;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		PlayerMsg.PlayerBIInfoResponse_01100604.Builder respBuilder = PlayerMsg.PlayerBIInfoResponse_01100604.newBuilder();
		client.sendProtocol(respBuilder.build());
		if(request.getAdBIinfoList().size()<11)
		{
			log.error("adwatching error,info size is not 11,info:{}，size:{}", request.getAdBIinfoList(),request.getAdBIinfoList().size());
			return;
		}
		GameLogger.adwatching(player, request.getAdBIinfoList());

	}

	private void figure(NetClient client, Object message) {
		PlayerFigureRequest_01000021 request = (PlayerFigureRequest_01000021) message;
		int id = request.getId();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		FigureModule module = player.getModule(FigureModule.class);
		if (module.getCount(id) <= 0) {
			client.sendProtocol(PlayerFigureResponse_01000022.getDefaultInstance(), ErrorMsgEnum.player_check_error.getId());
			return;
		}
		module.setFigure(id);
		client.sendProtocol(PlayerFigureResponse_01000022.getDefaultInstance());
	}

	private void wechatSetting(NetClient client, Object message) {
		PlayerMsg.WechatSettingRequest_01100601 request = (PlayerMsg.WechatSettingRequest_01100601) message;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		player.getVarModule().setVar(VarConstant.WECHAT_NOTIFY_ENERGY, request.getSetting().getIsOpenNotifyEnergy());
		player.getVarModule()
				.setVar(VarConstant.WECHAT_NOTIFY_FIRST_RECHARGE_REWARD, request.getSetting().getIsOpenNotifyFirstRechargeReward());
		player.getVarModule().setVar(VarConstant.WECHAT_NOTIFY_AOYOU_REWARD, request.getSetting().getIsOpenNotifyAoYouReward());
		player.getVarModule().setVar(VarConstant.WECHAT_NOTIFY_MONTH_SIGN_REWARD, request.getSetting().getIsOpenNotifyMonthSignReward());
		client.sendProtocol(PlayerMsg.WechatSettingResponse_01100602.newBuilder().build());
	}

	//	WechatSettingRequest_01100601
	private void levelUp(NetClient client, Object message) {
		PlayerLevelUpRequest_01000055 request = (PlayerLevelUpRequest_01000055) message;
		PlayerLevelUpResponse_01000056.Builder response = PlayerLevelUpResponse_01000056.newBuilder();
		int id = request.getId();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		int[] levelUp = PlayerHelper.levelUp(player, id, 0);
		response.setExpLevel(ExpLevelInfo.newBuilder().setId(id).setExp(levelUp[0]).setLevel(levelUp[1]).build());
		client.sendProtocol(response.build());
	}
	private void funcOpenReward(NetClient client, Object message) {
		PlayerFuncOpenRewardRequest_01000305 request = (PlayerFuncOpenRewardRequest_01000305) message;
		PlayerFuncOpenRewardResponse_01000306.Builder response = PlayerFuncOpenRewardResponse_01000306.newBuilder();
		int id = request.getId();

		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		Set<Integer> idsSet = player.getPlayerModule().getIdsSet(IdConstant.FUNC_OPEN_REWARD);
		if (idsSet.contains(id)) {
			client.sendProtocol(response, ErrorMsgEnum.repeat_request.getId());
			return;
		}
		if (InitialUI.get(id).FuncOpenReward.length == 0) {
			client.sendProtocol(response, ErrorMsgEnum.request_parameter_error.getId());
			return;
		}
		response.addAllRewards(PlayerHelper.addResources(player, InitialUI.get(id).FuncOpenReward, OpType.FuncOpen));
		idsSet.add(id);
		client.sendProtocol(response.build());
	}
	private void questionnaireReward(NetClient client, Object message) {
		PlayerQuestionnaireRewardRequest_01000302 request = (PlayerQuestionnaireRewardRequest_01000302) message;
		PlayerQuestionnaireRewardResponse_01000303.Builder response = PlayerQuestionnaireRewardResponse_01000303.newBuilder();
		int id = request.getId();

		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		Set<Integer> idsSet = player.getPlayerModule().getIdsSet(IdConstant.Questionnaire);
		if (idsSet.contains(id)) {
			client.sendProtocol(response, ErrorMsgEnum.repeat_request.getId());
			return;
		}
		QuestionnaireConfig questionnaireConfig = QuestionnaireManager.instance().get(id);
		if (!PlayerHelper.checkCondition(player, questionnaireConfig.Condition)) {
			client.sendProtocol(response, ErrorMsgEnum.condition_check_error.getId());
			return;
		}
		idsSet.add(id);
		response.addAllRewards(PlayerHelper.addResources(player, questionnaireConfig.Reward, OpType.Questionnaire));
		client.sendProtocol(response.build());
	}
	private void questionnaireInfo(NetClient client, Object message) {
		PlayerQuestionnaireRequest_01000300 request = (PlayerQuestionnaireRequest_01000300) message;
		PlayerQuestionnaireResponse_01000301.Builder response = PlayerQuestionnaireResponse_01000301.newBuilder();

		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		Collection<QuestionnaireConfig> list = QuestionnaireManager.instance().list();
		Set<Integer> idsSet = player.getPlayerModule().getIdsSet(IdConstant.Questionnaire);
		for (QuestionnaireConfig questionnaireConfig : list) {
			if (PlayerHelper.checkCondition(player, questionnaireConfig.Condition)) {
				if (idsSet.contains(questionnaireConfig.ID)) {
					response.putQuestionnaire(questionnaireConfig.ID, true);
				} else {
					response.putQuestionnaire(questionnaireConfig.ID, false);
				}
			}
		}
		client.sendProtocol(response.build());
	}
	private void assetData(NetClient client, Object message) {
		PlayerAssetDataRequest_01000200 request = (PlayerAssetDataRequest_01000200) message;
		PlayerAssetDataResponse_01000201.Builder response = PlayerAssetDataResponse_01000201.newBuilder();

		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

		response.putAllAssets(player.getCurrencyModule().getCurrencyMap().getMap());

		for (Item item : player.getItemModule().list()) {
			response.addItems(item.toItemInfo());
		}
		client.sendProtocol(response.build());
	}
	private void searchPlayer(NetClient client, Object message) {
		PlayerSearchRequest_0100000b request = (PlayerSearchRequest_0100000b) message;
		PlayerSearchResponse_0100000c.Builder resp = PlayerSearchResponse_0100000c.newBuilder();
		String playerName = request.getPlayerName();
		long playerId = StringUtils.isEmpty(request.getPlayerId()) ? 0 : Long.parseLong(request.getPlayerId());
		SimplePlayer simplePlayer = PlayerHelper.searchPlayer(playerName, playerId);
		if (simplePlayer == null) {
			client.sendProtocol(resp, ErrorMsgEnum.player_not_found.getId());
			return;
		}
		resp.setPlayer(simplePlayer.toSimplePlayerInfo());
		client.sendProtocol(resp);
	}

	private void red(NetClient client, Object message) {
		PlayerRedPointRequest_01000075 request = (PlayerRedPointRequest_01000075) message;
		PlayerRedPointResponse_01000076.Builder resp = PlayerRedPointResponse_01000076.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		List<Integer> typeList = request.getTypeList();
		List<Boolean> redList = new ArrayList<>();
		for (Integer i : typeList) {
			redList.add(false);
		}
		int errorCode = 0;
		for (int i = 0; i < typeList.size(); i++) {
			int type = typeList.get(i);
			InitialUI func = InitialUI.get(type);
			boolean ret = false;
			if (player.isFuncOpen(func)) {
				switch (func) {
				case DaoXinLLiLian: {
					BattleModule battleModule = player.getBattleModule();
					DaoHeartBattle daoHeartBattle = battleModule.getBattle(DungeonTypeEnum.DaoHeart);
					if (daoHeartBattle == null) {
						continue;
					}
					List<Integer> rewardBattleIds = daoHeartBattle.getRewardBattleIds();
					int completeBattleId = daoHeartBattle.getCompleteBattleId();
					if (completeBattleId == 0) {
						continue;
					}
					BattleConfig battleConfig = BattleManager.instance().get(completeBattleId);

					while (battleConfig != null) {
						if (!rewardBattleIds.contains(battleConfig.ID)) {
							ret = true;
							break;
						}
						battleConfig = BattleManager.instance().getNullable(battleConfig.preBattle);
					}
					break;
				}
				case XinMoShiLian: {
					BattleModule battleModule = player.getBattleModule();
					DaoHeartBattle daoHeartBattle = battleModule.getBattle(DungeonTypeEnum.XinMo);
					if (daoHeartBattle == null) {
						continue;
					}
					List<Integer> rewardBattleIds = daoHeartBattle.getRewardBattleIds();
					int completeBattleId = daoHeartBattle.getCompleteBattleId();
					if (completeBattleId == 0) {
						continue;
					}
					BattleConfig battleConfig = BattleManager.instance().get(completeBattleId);

					while (battleConfig != null) {
						if (!rewardBattleIds.contains(battleConfig.ID)) {
							ret = true;
							break;
						}
						battleConfig = BattleManager.instance().getNullable(battleConfig.preBattle);
					}
					break;
				}
				case YaoWangBiePao: {
					BattleModule battleModule = player.getBattleModule();
					DaoHeartBattle daoHeartBattle = battleModule.getBattle(DungeonTypeEnum.YaoWang);
					if (daoHeartBattle == null) {
						continue;
					}
					List<Integer> rewardBattleIds = daoHeartBattle.getRewardBattleIds();
					int completeBattleId = daoHeartBattle.getCompleteBattleId();
					if (completeBattleId == 0) {
						continue;
					}
					BattleConfig battleConfig = BattleManager.instance().get(completeBattleId);

					while (battleConfig != null) {
						if (!rewardBattleIds.contains(battleConfig.ID)) {
							ret = true;
							break;
						}
						battleConfig = BattleManager.instance().getNullable(battleConfig.preBattle);
					}
					break;
				}
				case ShiLuoZhenJing: {
					BattleModule battleModule = player.getModule(BattleModule.class);
					ShiLuoZhenJingBattle battle = battleModule.getBattle(DungeonTypeEnum.ShiLuoZhenJing);

					if (!battle.isCanReward()) {
						continue;
					}
					if (battle.isHistoryMaxReward()) {
						continue;
					}
					if (battle.getHistoryMaxBattleId() == 0) {
						continue;
					}
//					int startBattleId = battle.getStartBattleId();
//
//					if (startBattleId == 0) {
//						continue;
//					}
					ret = true;
					break;
				}
				case WorldBoss: {
					BattleModule battleModule = player.getModule(BattleModule.class);
					WorldBossBattle battle = battleModule.getBattle(DungeonTypeEnum.WorldBoss);
					long maxDamageToday = battle.getMaxDamageToday();
					List<WorldBossRewardConfig> list = WorldBossRewardManager.instance().list();
					int canRewardIndex = BinarySearchUtil.findIndexLastLessThanOrEqual(list, maxDamageToday, r -> r.BoxCondition);

					if (canRewardIndex < 0) {
						continue;
					}
					WorldBossRewardConfig rewardConfig = list.get(canRewardIndex);
					if (battle.getRewardId() >= rewardConfig.ID) {
						continue;
					}
					int rewardIndex = BinarySearchUtil.findElementIndexByField(list, battle.getRewardId(), r -> r.ID, (r1, r2) -> r1 - r2);
					if (rewardIndex != canRewardIndex) {
						ret = true;
					}
					break;
				}
				case Lingshan: {
					BattleModule battleModule = player.getModule(BattleModule.class);
					LingShanWenChanBattle battle = battleModule.getBattle(DungeonTypeEnum.LingShanWenChan);
					ret = battle.hasRed(); 
					break;
				}
				case DemonsBoss: {
					BattleModule battleModule = player.getModule(BattleModule.class);
					XiangYaoFuMoBattle battle = battleModule.getBattle(DungeonTypeEnum.XiangYaoFuMo);
					ret = battle.hasRed(); 
					break;
				}
				case SpiritBattle: {
					PointRewardModule pointRewardModule = player.getPointRewardModule();
					ret = pointRewardModule.canReward(PointRewardType.LingPo, 0, 0, true,-1);
					break;
				}
				case NightmareRealm: {
					BattleModule battleModule = player.getBattleModule();

					ret = false;
					break;
				}
				case Letter: {
					MailModule module = player.getMailModule();
					ret = module.hasNoRead();
					break;
				}
				case CardBook: {
					ret = false;
					break;
				}
				case Shop: {
					if (!player.isFuncOpen(InitialUI.Shop)) {
						continue;
					}
					ShopModule shopModule = player.getShopModule();
					ret = shopModule.hasHeishiRed(); 
					break;
				}
				case RSGTree: {
					GinsengTreeModule module = player.getModule(GinsengTreeModule.class);
					ret = module.hasRed(); 
					break;
				}
				case Guild: {
					GuildModule module = player.getModule(GuildModule.class);
					ret = module.hasRed(); 
					break;
				}
				case DragonTreasure: {
					BattleModule module = player.getBattleModule() ;
					TowerBattle battle = module.getBattle(DungeonTypeEnum.GemTower);
					ret = battle.hasRed();
					break;
				}
				case DaSheng: {
					BattleModule module = player.getBattleModule() ;
					PVEVPBattle battle = module.getBattle(DungeonTypeEnum.PVEVPBattle);
					ret = battle.hasRed();
					break;
				}
					case EquipTower: {
						BattleModule module = player.getBattleModule() ;
						EquipTowerBattle battle = module.getBattle(DungeonTypeEnum.EquipTower);
						ret = battle.hasRed();
						break;
					}
				default:
					errorCode = ErrorMsgEnum.red_point_not_support.getId();
					break; 
				}
			}
			redList.set(i, ret);
//			redList.add(ret);
		}
		resp.addAllIsRed(redList);
		client.sendProtocol(resp, errorCode);
	}

	private void guide(NetClient client, Object message) {
		PlayerGuideRequest_01000060 request = (PlayerGuideRequest_01000060) message;
		PlayerGuideResponse_01000061.Builder resp = PlayerGuideResponse_01000061.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		PlayerModule playerModule = player.getPlayerModule();
		Map<Integer, Integer> guideMap = playerModule.getGuideMap();
		guideMap.put(request.getType(), request.getStep());
		client.sendProtocol(resp);
		GameLogger.newstages(player, request.getType(), request.getStep());
		if (request.getType() == 1001 && request.getStep() == 2) {
			GameLogger.serverEvent(player, 10020);
		}
	}

	private void patrolInfo(NetClient client, Object message) {
		PlayerPatrolInfoRequest_01000070 request = (PlayerPatrolInfoRequest_01000070) message;
		PlayerPatrolInfoResponse_01000071.Builder resp = PlayerPatrolInfoResponse_01000071.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		BattleModule battleModule = player.getBattleModule();
		resp.setPatrol(battleModule.buildPatrolInfo());
		client.sendProtocol(resp);
	}

	private void cloudBox(NetClient client, Object message) {
		PlayerCloudBoxRequest_01000042 request = (PlayerCloudBoxRequest_01000042) message;
		PlayerCloudBoxResponse_01000043.Builder resp = PlayerCloudBoxResponse_01000043.newBuilder();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		PlayerModule playerModule = player.getPlayerModule();
		List<Goods> cloudBox = playerModule.getCloudBox();
		if (cloudBox == null || cloudBox.isEmpty()) {
			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
			return;
		}
		player.fireAndHandleEvent(EventTypeEnum.WatchAds);
		List<RewardInfo> goods = PlayerHelper.addGoods(player, cloudBox, OpType.CloudBox);
		resp.addAllRewards(goods);
		client.sendProtocol(resp);
		playerModule.setCloudBox(null);
	}

//	private void useItem(NetClient client, Object message) {
//		ItemUseRequest_01000050 request = (ItemUseRequest_01000050) message;
//		ItemUseResponse_01000051.Builder resp = ItemUseResponse_01000051.newBuilder();
//		int id = request.getId();
//		int param = request.getParam();
//
//		ItemConfig item = ItemManager.instance().get(id);
//		if (item == null) {
//			client.sendProtocol(resp, ErrorMsgEnum.config_data_not_found.getId());
//			return;
//		}
//		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
//		ItemModule itemModule = player.getItemModule();
//		if (!itemModule.isEnough(id)) {
//			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
//			return;
//		}
//		List<RewardInfo> ret = new ArrayList<>();
//		if (item.ItemType == 4) {
//			HeroConfig heroConfig = HeroManager.instance().get(param);
//			if (heroConfig.InitialQuality != item.Para) {
//				client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.getId());
//				return;
//			}
////			List<RewardInfo> reward = player.getHeroModule().addReward(param, 1, OpType.None);
////			ret.addAll(reward);
//		} else {
//			client.sendProtocol(resp, ErrorMsgEnum.player_check_error.getId());
//			return;
//		}
//
//		itemModule.del(id, 1);
//
//		resp.addAllReward(ret);
//		client.sendProtocol(resp);
//	}

//	private void delete(NetClient client, Object message) {
//		PlayerDeleteRequest_01000070 req = (PlayerDeleteRequest_01000070) message;
//		PlayerDeleteResponse_01000071.Builder resp = PlayerDeleteResponse_01000071.newBuilder();
//		long playerId = req.getId();
//		boolean hasCache = PlayerManager.getInstance().hasCache(playerId);
//		if (hasCache) {
//			PlayerManager.getInstance().logoutCache(playerId, false);
//		}
//		// TODO 暂时删player表，后续删除其他表
//		DAO.delete(PlayerMapper.class, playerId);
//		client.sendProtocol(resp.build());
//	}

//	private void pcLogin(NetClient client, Object message) {
//		ServerPlayerLoginRequest_01000001_01000051 req = (ServerPlayerLoginRequest_01000001_01000051) message;
//		String passportSessionId = req.getSessionId();
//		ServerLoginResponse_01000052.Builder resp = ServerLoginResponse_01000052.newBuilder();
//
//		GameClient oldGameClient = GameClientManager.getInstance().getGameClient(passportSessionId);
//		GameClient newGameClient = (GameClient) client;
//		// 防止前端登录两次,只用新sessionId
//		String sessionId2 = newGameClient.getSessionId();
//		if (sessionId2 != null) {
//			GameClientManager.getInstance().removeGameClientSession(newGameClient);
//		}
//		newGameClient.setSessionId(passportSessionId);
//
//		if (oldGameClient != null) {// 在线，重连,还是老的sessionId
//			newGameClient.copyClintLoign(oldGameClient);
//			GameClientManager.getInstance().removeGameClient(oldGameClient);
//		}
//		GameClientManager.getInstance().addGameClientSession(newGameClient);
//
//		Future<Long> uidFuture = GameServer.getInstance().getLoginGameServerInterface()
//				.getUid2(passportSessionId);
//		uidFuture.compose(uid -> GameServer.getInstance().getDataGameServerInterface().execAsync(PlayerMapper.class,
//				"selectPlayersByUid", uid)).onSuccess(p -> {
//					List<Player> list = (List<Player>) p;
//					resp.addAllArchives(PbBuilder.buildPlayerArchiveInfos(list));
//					resp.setTime(System.currentTimeMillis() + "");
//					client.sendProtocol(resp.build());
//
//				}).onFailure(p -> {
//					log.error("pc player session  " + passportSessionId + " login error ", p);
//					client.sendProtocol(resp.build(), ErrorMsgEnum.unknown.getId());
//				});
//
//	}

//	private void pcCreate(NetClient client, Object message) {
//		PlayerCreateRequest_01000053 req = (PlayerCreateRequest_01000053) message;
//		PlayerCreateResponse_01000054.Builder resp = PlayerCreateResponse_01000054.newBuilder();
//		String sessionId = req.getSessionId();
//		String name = req.getName();
//
//		Future<Long> uidFuture = GameServer.getInstance().getLoginGameServerInterface()
//				.getUid2(sessionId);
//		uidFuture.compose(uid -> GameServer.getInstance().getDataGameServerInterface().execAsync(PlayerMapper.class,
//				"selectPlayersByUid", uid)).onSuccess(p -> {
//					List<Player> list = (List<Player>) p;
//					for (Player player : list) {
//						if (player.getData().getName().equalsIgnoreCase(name)) {
//							client.sendProtocol(resp.build(), ErrorMsgEnum.player_name_repeat.getId());
//							return;
//						}
//					}
//					createPlayer(client, message);
//
//				}).onFailure(p -> {
//					log.error("pc player session  " + sessionId + " login error ", p);
//					client.sendProtocol(resp.build(), ErrorMsgEnum.unknown.getId());
//				});
//
//	}

//	private void pcChoose(NetClient client, Object message) {
//		PlayerPlayerLoginRequest_01000001_01000055 req = (PlayerPlayerLoginRequest_01000001_01000055) message;
//		PlayerLoginResponse_01000056.Builder resp = PlayerLoginResponse_01000056.newBuilder();
//		String passportSessionId = req.getSessionId();
//		long id = req.getId();
//		boolean hasCache = PlayerManager.getInstance().hasCache(id);
//		client.setPlayerId(id);
//		if (hasCache) {
//
//			Player player = PlayerManager.getInstance().getPlayer(id);
////			player.getData().setLoginDate(DateUtil.getStringDate());
////			DAO.update(PlayerMapper.class, player);
//
//			resp.setPlayerInfo(PbBuilder.buildPlayerInfo(player));
//			resp.setConfigFileVersion(PlayerHelper.getServerConfigVersion());
//
//			client.sendProtocol(resp.build());
//			GameClientManager.getInstance().addGameClientPlayer((GameClient) client);
//			return;
//		}
//
//		// 查看有没有其他的存档，如果有的话退出。
//		Future<?> loginFutrue = loginFutrue(client, passportSessionId, id);
//
//		Future<Long> uidFuture = GameServer.getInstance().getLoginGameServerInterface()
//				.getUid2(passportSessionId);
//		uidFuture.compose(uid -> GameServer.getInstance().getDataGameServerInterface().execAsync(PlayerMapper.class,
//				"selectPlayersByUid", uid)).onSuccess(p -> {
//					List<Player> list = (List<Player>) p;
//					for (Player player : list) {
//						if (player.getData().getPlayerId() != id) {
//							if (PlayerManager.getInstance().hasCache(player.getData().getPlayerId())) {
//								PlayerManager.getInstance().logoutCache(player.getData().getPlayerId());
//							}
//						}
//					}
//				}).compose(u -> loginFutrue);
//	}

	
	private void reconnect(NetClient client, Object message) {
		PlayerReconnecRequest_01000065 req = (PlayerReconnecRequest_01000065) message;
		PlayerReconnecResponse_01000066.Builder resp = PlayerReconnecResponse_01000066.newBuilder();
		String passportSessionId = req.getSessionId();
		long playerId = req.getPlayerId();
		Player player = findPlayer(playerId);
		if (player == null) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.reconnect_fail.getId());
			return;
		}
        submitPlayerMutation(player, () -> {
		boolean reconnect = PlayerHelper.reconnectNew((GameClient)client, true, playerId); 
		if (!reconnect) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.reconnect_fail.getId());
			return;
		}
		resp.setPlayerInfo(PbBuilder.buildPlayerInfo(player));
		resp.setTime(System.currentTimeMillis() + "");
		client.sendProtocol(resp);
        }).onFailure(failure -> { log.warn("重连因玩家保存风险或调度失败被拒绝 playerId={}", playerId, failure);
            client.sendProtocol(resp.build(), ErrorMsgEnum.reconnect_fail.getId()); });
	}
	/**
		private void spiritReceive(NetClient client, Object message) {
			PlayerSpiritReceiveResponse_01000025.Builder resp = PlayerSpiritReceiveResponse_01000025.newBuilder();
			long playerId = client.getPlayerId(); Player player = PlayerManager.getInstance().getPlayer(playerId);
			Player player = PlayerManager.getInstance().getPlayer(playerId);
			// 体力领取时间段
			List<String> spiritReceiveTime = GlobalConst.spiritReceiveTime;
			boolean ret = false;
			for (int i = 0; i < spiritReceiveTime.size(); i++) {
				String[] split = spiritReceiveTime.get(i).split("~");
				if (split == null || split.length < 2) {
					client.sendProtocol(resp, ErrorMsgEnum.config_data_not_found.getId());
					return;
				}
				LocalTime localDate = LocalTime.now();
				LocalTime start = LocalTime.of(Integer.parseInt(split[0].split(":")[0]),
						Integer.parseInt(split[0].split(":")[1]), 0);
				LocalTime end = LocalTime.of(Integer.parseInt(split[1].split(":")[0]),
						Integer.parseInt(split[1].split(":")[1]), 0);
				if (localDate.isAfter(start) && localDate.isBefore(end)) {
					ret = true;
					boolean one = ByteHelp.isOne(player.getData().getSpiritReceiveInfo(), i);
					if (one) {
						client.sendProtocol(resp, ErrorMsgEnum.reward_have_received.getId());
						return;
					}
					// 领取体力
					player.getData().setSpiritReceiveInfo((byte) ByteHelp.modifyBit(player.getData().getSpiritReceiveInfo(), i));
					PlayerHelper.addResources(player.getData().getPlayerId(), ResourceEnum.Brawn.getId(), GlobalConst.spiritReceive);
					client.sendProtocol(resp);
				}
	
			}
			if (!ret) {
				client.sendProtocol(resp, ErrorMsgEnum.spirit_receivetime_notfit.getId());
				return;
			}
		}
		*/

	protected void heartbeat(NetClient client, Object message) {

		PlayerHeartbeatResponse_01000006.Builder resp = PlayerHeartbeatResponse_01000006.newBuilder();
		resp.setTime(System.currentTimeMillis() + "");
		client.sendProtocol(resp.build());
	}

	protected void getPlayerBriefInfo(NetClient client, Object message) {
		PlayerBriefInfoRequest_01000007 request = (PlayerBriefInfoRequest_01000007) message;
		List<Long> playerIds = ConversionUtil.toLongList(request.getPlayerIdsList());
	}

	protected void getPlayerOtherBriefInfo(NetClient client, Object message) {
		PlayerBriefInfoOtherRequest_01000009 request = (PlayerBriefInfoOtherRequest_01000009) message;
		List<String> playerStringIds = request.getPlayerIdsList();
		List<String> servers = new ArrayList<>(request.getServerIdsList());
		List<Long> playerIds = ConversionUtil.toLongList(playerStringIds);
	}

	protected void show(NetClient client, Object message) {
		PlayerShowRequest_01000039 request = (PlayerShowRequest_01000039) message;
		PlayerShowResponse_0100003a.Builder resp = PlayerShowResponse_0100003a.newBuilder();
		String playerName = request.getPlayerName();
		long playerId = StringUtils.isEmpty(request.getPlayerId()) ? 0 : Long.parseLong(request.getPlayerId());
		SimplePlayer simplePlayer = PlayerHelper.searchPlayer(playerName,playerId); 
		if (simplePlayer == null) {
			client.sendProtocol(resp, ErrorMsgEnum.player_not_found.getId());
			return;
		}
		resp.setPlayer(simplePlayer.toShowInfo());
		client.sendProtocol(resp);
	}

	protected void head(NetClient client, Object message) {

		PlayerHeadRequest_01000013 request = (PlayerHeadRequest_01000013) message;
		PlayerHeadResponse_01000014.Builder resp = PlayerHeadResponse_01000014.newBuilder();
		int head = request.getHead();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

		player.getData().setHead(head);
		client.sendProtocol(resp);
	}

	protected void headFrame(NetClient client, Object message) {

		PlayerHeadFrameRequest_01000015 request = (PlayerHeadFrameRequest_01000015) message;
		PlayerHeadFrameResponse_01000016.Builder resp = PlayerHeadFrameResponse_01000016.newBuilder();
		int headFrame = request.getHeadFrame();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

		player.getData().setHeadFrame(headFrame);
		client.sendProtocol(resp);
	}

	protected void image(NetClient client, Object message) {

		PlayerImageRequest_01000019 request = (PlayerImageRequest_01000019) message;
		PlayerImageResponse_0100001a resp = PlayerImageResponse_0100001a.getDefaultInstance();
		int image = request.getImage();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

		player.getData().setImage(image);
		client.sendProtocol(resp);
	}

	protected void rename(NetClient client, Object message) {

		PlayerNameRequest_01000011 request = (PlayerNameRequest_01000011) message;
		PlayerNameResponse_01000012.Builder resp = PlayerNameResponse_01000012.newBuilder();
		String newName = request.getName();
		if (StringUtils.isBlank(newName)) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.request_parameter_error.ID);
			return;
		}
		long playerId = client.getPlayerId();
		Player player = PlayerManager.getInstance().getPlayer(playerId);

		int renameCount = player.getVarModule().getVar(VarConstant.RANAME_COUNT);
		int[] cost = renameCount >= GlobalConst.PlayerName.length - 1 ? GlobalConst.PlayerName[GlobalConst.PlayerName.length - 1]
				: GlobalConst.PlayerName[renameCount];
		if (!PlayerHelper.isEnough(player, cost)) {
			client.sendProtocol(resp.build(), ErrorMsgEnum.resource_not_enough.ID);
			return;
		}

		GameServerInterface gameServerInterface = GameServer.getInstance().getGameServerInterface(DistributedObjectType.PLAYER, playerId);
		Future<?> renameFuture = gameServerInterface.rename(playerId, newName);
		renameFuture.compose(r -> submitPlayerMutation(player, () -> {
			PlayerHelper.delResources(player, cost, OpType.Rename);
			player.getVarModule().addVar(VarConstant.RANAME_COUNT);
			client.sendProtocol(resp);

		})).onFailure(e -> player.handleFail(e));
	}

	protected void gender(NetClient client, Object message) {

		PlayerGenderRequest_01000017 request = (PlayerGenderRequest_01000017) message;
		PlayerGenderResponse_01000018.Builder resp = PlayerGenderResponse_01000018.newBuilder();
		boolean isMan = request.getIsMan();
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());

		int var = player.getVarModule().getVar(VarConstant.GENDER_COUNT);
		if (var > 0) {
			// 检查消耗的资源TODO
//			player.isEnough(var, var); 
		}
		if (var == 0) {
			player.getVarModule().addVar(VarConstant.GENDER_COUNT);
		}
		player.getData().setGender(isMan);
		client.sendProtocol(resp);
	}

	protected void oldlogin(NetClient client, Object message) {

		if (DegradeStrategy.isLimited(LoadLimitTypeEnum.Login)) {
			client.sendProtocol(PlayerLoginResponse_01000002.getDefaultInstance(), ErrorMsgEnum.system_overload.ID);
			return;
		}
		PlayerMsg.PlayerLoginRequest_01000001 req = (PlayerLoginRequest_01000001) message;
		String passportSessionId = req.getSessionId();
//		String serverId = req.getServerId();
		boolean reconnect = req.getReconnect();
		log.info("passportSessionId : " + cn.game.util.log.LogContext.maskSecret(passportSessionId) + " start login");
		int canLogin = GameServerStatus.getInstance().canLogin(req.getVerstion());
		if (canLogin > 0) {
//			handleLoginFailure(null, ErrorMsgEnum.version_mismatch.ID, (GameClient) client, passportSessionId);
//			return;
		}
		GameClient oldGameClient = GameClientManager.getInstance().getGameClient(passportSessionId);
		GameClient newGameClient = (GameClient) client;

		Account account = new Account(req);
		cn.game.util.log.LogContext.updatePlayer(
				reconnect && oldGameClient != null ? oldGameClient.getPlayerId() : 0L,
				account.accountId,
				account.serverId);
		LoginPlayerUidResponse_7d000019 uidResponse = AsyncUtils.await(getPlayerUid(passportSessionId)); 
		long uid = uidResponse.getUid();
		if (PlayerManager.getInstance().isForbidAccount(newGameClient.getPlayerId())) {
			handleLoginFailure(null, ErrorMsgEnum.login_forbidden.getId(), (GameClient) client, passportSessionId);
			return ;
		}
		// 使用sdk登陆，这两个参数都从客户端传递，不使用Login中获取的了
//		account.accountId = uidResponse.getAccountId();
//		account.deviceId = uidResponse.getDeviceId();

		newGameClient.setSessionId(passportSessionId);
		if (reconnect) { // 客户端主动重连
			boolean isReallyReconnect = PlayerHelper.reconnect(newGameClient, reconnect,
					oldGameClient == null ? 0 : oldGameClient.getPlayerId(), account);
			if (!isReallyReconnect) {
				client.sendProtocol(PlayerLoginResponse_01000002.getDefaultInstance(), ErrorMsgEnum.reconnect_fail.getId());
				GameClientManager.getInstance().removeGameClient(newGameClient, LogoutType.WrongReconnection);
			}
			return ;
		} else {
			// 客户端新登陆
			boolean isReallyReconnect = PlayerHelper.reconnect(newGameClient, reconnect, uid, account);
			if (!isReallyReconnect) {
				java.util.concurrent.atomic.AtomicReference<cn.game.util.log.LogContext.Snapshot> activeSnap =
						new java.util.concurrent.atomic.AtomicReference<>(cn.game.util.log.LogContext.capture());
				checkOtherServer(uid).compose(r -> {
					try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
						return loadOrCreatePlayerData(uid, account, newGameClient);
					}
				})
						.compose(playerData -> {
							try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
								if (playerData != null) {
									cn.game.util.log.LogContext.updatePlayer(playerData.getPlayerId(), account.accountId, playerData.getServerId());
									activeSnap.set(cn.game.util.log.LogContext.capture());
								}
								return handlePlayerData(playerData, account, newGameClient);
							}
						})
//						.compose(PlayerHelper::saveSimplePlayer)
						.compose(r -> {
							try (cn.game.util.log.LogContext.Scope outerScope = activeSnap.get().attach()) {
								return ServerContext.getInstance().getProcessor().process(r.getPlayerId(), () -> {
									// 这里可能有阻塞操作
									try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
										cn.game.util.log.LogContext.updatePlayer(
												r.getPlayerId(),
												account.accountId,
												r.getData() != null ? r.getData().getServerId() : account.serverId);
										PlayerWriteGuard.run(r, () -> handleLoginSuccess(newGameClient, r));
									}
									return null;
								}, null);
							}
						})
						.onFailure(t -> {
							try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
								handleLoginFailure(t, 0, newGameClient, passportSessionId);
							}
						});
			}
		}
//		uidFuture.map(uid -> {}).onFailure(t -> handleLoginFailure(t, 0, newGameClient, passportSessionId));
	}

	protected void login(NetClient client, Object message) {

		if (DegradeStrategy.isLimited(LoadLimitTypeEnum.Login)) {
			client.sendProtocol(PlayerLoginResponse_01000002.getDefaultInstance(), ErrorMsgEnum.system_overload.ID);
			return;
		}
		PlayerMsg.PlayerLoginRequest_01000001 req = (PlayerLoginRequest_01000001) message;
		String passportSessionId = req.getSessionId();
		boolean reconnect = req.getReconnect();
		log.info("passportSessionId : " + cn.game.util.log.LogContext.maskSecret(passportSessionId) + " start login");
		int canLogin = GameServerStatus.getInstance().canLogin(req.getVerstion());
		if (canLogin > 0) {
//			handleLoginFailure(null, ErrorMsgEnum.version_mismatch.ID, (GameClient) client, passportSessionId);
//			return;
		}
		long playerId = StringUtils.isEmpty(req.getPlayerId()) ? 0 : Long.parseLong(req.getPlayerId()); 
//		GameClient oldGameClient = GameClientManager.getInstance().getGameClient(passportSessionId);
//		long playerId = oldGameClient == null ? 0 : oldGameClient.getPlayerId();
		GameClient newGameClient = (GameClient) client;

		Account account = new Account(req);
		cn.game.util.log.LogContext.updatePlayer(playerId, account.accountId, account.serverId);
		String sererId = account.serverId; 
		if (!StringUtils.isEmpty(sererId)) {
			boolean checkValidServer = ServerContext.getInstance().getValidGameService().checkValidServer(sererId); 
			if (!checkValidServer) {
				throw new LogicException(ErrorMsgEnum.server_not_found);
			}
		}
		LoginPlayerUidResponse_7d000019 uidResponse = AsyncUtils.await(getPlayerUid(passportSessionId));
		long userId = uidResponse.getUid();
		// 使用sdk登陆，这两个参数都从客户端传递，不使用Login中获取的了
//		account.accountId = uidResponse.getAccountId();
//		account.deviceId = uidResponse.getDeviceId();

		try {
			newGameClient.setSessionId(passportSessionId);
			if (reconnect) { // 客户端主动重连
				boolean isReallyReconnect = PlayerHelper.reconnect(newGameClient, reconnect, playerId, account);
//			if (!isReallyReconnect) {
//				client.sendProtocol(PlayerLoginResponse_01000002.getDefaultInstance(), ErrorMsgEnum.reconnect_fail.getId());
//				GameClientManager.getInstance().removeGameClient(newGameClient, LogoutType.WrongReconnection);
//			}
				if (isReallyReconnect) {
					return;
				}
			}
			// 客户端新登陆,或者主动重连失败，都重新加载
			boolean isReallyReconnect = PlayerHelper.reconnect(newGameClient, false, playerId, account);
			if (!isReallyReconnect) {
				java.util.concurrent.atomic.AtomicReference<cn.game.util.log.LogContext.Snapshot> activeSnap =
						new java.util.concurrent.atomic.AtomicReference<>(cn.game.util.log.LogContext.capture());
				checkOtherServer(playerId).compose(r -> {
					try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
						return loadOrCreatePlayerData(userId, account, newGameClient);
					}
				})
						.compose(playerData -> {
							try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
								if (playerData != null) {
									cn.game.util.log.LogContext.updatePlayer(playerData.getPlayerId(), account.accountId, playerData.getServerId());
									activeSnap.set(cn.game.util.log.LogContext.capture());
								}
								return handlePlayerData(playerData, account, newGameClient);
							}
						})
//					.compose(PlayerHelper::saveSimplePlayer)
						.compose(r -> {
							try (cn.game.util.log.LogContext.Scope outerScope = activeSnap.get().attach()) {
								return ServerContext.getInstance().getProcessor().process(r.getPlayerId(), () -> {
									// 这里可能有阻塞操作
									try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
										cn.game.util.log.LogContext.updatePlayer(
												r.getPlayerId(),
												account.accountId,
												r.getData() != null ? r.getData().getServerId() : account.serverId);
										PlayerWriteGuard.run(r, () -> handleLoginSuccess(newGameClient, r));
									}
									return null;
								}, null);
							}
						})
						.onFailure(t -> {
							try (cn.game.util.log.LogContext.Scope logScope = activeSnap.get().attach()) {
								handleLoginFailure(t, 0, newGameClient, passportSessionId);
							}
						});
			}
		} catch (Exception e) {
			handleLoginFailure(e, 0, (GameClient) client, passportSessionId);
		}
	}

	private Future<LoginPlayerUidResponse_7d000019> getPlayerUid(String passportSessionId) {
		return VxHolder.requestRemoteServer(ServerType.Login, LoginPlayerUidRequest_7d000018.newBuilder().setPassportSessionId(passportSessionId).build());
	}

	private Future<PlayerData> loadOrCreatePlayerData(long userId, Account account, GameClient client) {
		cn.game.util.log.LogContext.Snapshot snap = cn.game.util.log.LogContext.capture();
		return PlayerHelper.getPlayerDistributedLock(userId)
				.compose(snap.wrapFunction(r -> DAO.execute(PlayerDataMapper.class, "selectByUkUidServerid", userId, account.serverId)))
				.compose(snap.wrapFunction(playerData -> {
					if (playerData == null) {
						return createNewPlayer(userId, account, client);
					}
					return Future.succeededFuture((PlayerData) playerData);
				}));
	}

	private Future<PlayerData> createNewPlayer(long userId, Account account, GameClient client) {
		cn.game.util.log.LogContext.Snapshot snap = cn.game.util.log.LogContext.capture();
		return PlayerNameManager.getInstance()
				.createUserName()
				.compose(snap.wrapFunction(name -> createPlayerData(account, client, userId, name, true, 0)))
				.compose(snap.wrapFunction(PlayerNameManager.getInstance()::saveName2Id));
	}

	private Future<Player> handleExistingPlayer(PlayerData player, Account account, GameClient client) {
		return loadPlayerFromDb(player, account, client);
	}

	private Future<Player> handlePlayerData(PlayerData playerData, Account account, GameClient client) {
		cn.game.util.log.LogContext.Snapshot snap = cn.game.util.log.LogContext.capture();
		if (playerData.isNew()) {
			Player player = PlayerHelper.createPlayer(playerData, account, client);
			return PlayerHelper.initPlayerData(player)
					.compose(snap.wrapFunction(PlayerHelper::savePlayerToDb))
					.compose(snap.wrapFunction(PlayerHelper::saveSimplePlayer))
					.compose(snap.wrapFunction(PlayerHelper::updateUserServer))
					;
		}
		if (PlayerManager.getInstance().isForbidAccount(playerData.getPlayerId())) {
			return Future.failedFuture(new LogicException(ErrorMsgEnum.login_forbidden)); 
		}
		return handleExistingPlayer(playerData, account, client);
	}

	private Future<LoginPlayerUidResponse_7d000019> checkPlayerUnlock(LoginPlayerUidResponse_7d000019 uidResponse) {
		boolean checkUnlock = PlayerManager.getInstance().checkUnlock(uidResponse.getUid());
		if (!checkUnlock) {
			return Future.failedFuture(ErrorMsgEnum.login_forbidden.getId() + "");
		}
		return Future.succeededFuture(uidResponse);
	}

	/** 
	 * 如果玩家在其他服务器，先通知其他服务器退出该玩家。 
	 * @param playerId
	 * @return
	 */
	private Future<Void> checkOtherServer(long playerId) {
		if (playerId <= 0) {
			return Future.succeededFuture();
		}
		cn.game.util.log.LogContext.Snapshot snap = cn.game.util.log.LogContext.capture();
		return VxHolder.toVertxFuture(RedisUtil.<String>getAsync(CacheType.PLAYER_SERVER_ID.key(playerId)))
				.compose(snap.wrapFunction(serverId -> {
					if (serverId != null && !serverId.equalsIgnoreCase(ServerContext.getInstance().getServerId())) {
						return notifyOtherServerLogout(serverId, playerId);
					}
					return Future.succeededFuture();
				}));
	}

	private Future<Void> notifyOtherServerLogout(String serverId, long playerId) {
		return VxHolder.requestRemoteServer(serverId, GamePlayerLogoutRequest_7d000101.newBuilder().setPlayerId(playerId).build()).mapEmpty();
	}

	private Future<Player> loadPlayerFromDb(PlayerData player, Account account, GameClient client) {
		return PlayerHelper.startLoadPlayerFromDb(client, player, account);
	}

	private void handleLoginFailure(Throwable throwable, int errorCode, GameClient client, String passportSessionId) {

		log.error("player session  " + cn.game.util.log.LogContext.maskSecret(passportSessionId) + " login error ", throwable);
		// 没有手动指定错误码
		if (errorCode <= 0) {
			if (throwable instanceof LogicException) {
				LogicException logicException = (LogicException) throwable;
				errorCode = logicException.getErrorCode();
			} else if (throwable != null && StringUtils.isNumeric(throwable.getMessage())) {
				errorCode = Integer.parseInt(throwable.getMessage());
			}
		}
		if (errorCode <= 0) {
			errorCode = ErrorMsgEnum.unknown.getId();
		}
		client.sendProtocol(PlayerLoginResponse_01000002.getDefaultInstance(), errorCode);
		GameClientManager.getInstance().removeGameClient((GameClient) client, LogoutType.ClientLoginFail);
		if (client.getPlayerId() > 0) {
			Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
			// 旧连接的失败回调不得清理新连接玩家；未知创建结果时也不能提前回收角色名。
			if (player != null && player.getGameClient() == client && PlayerHelper.clearPlayer(player)) {
				PlayerData data = player.getData();
				if (data != null && data.isNew()) { PlayerNameManager.getInstance().removeName(data.getName()); }
			}
		}
	}

	private void handleLoginSuccess(GameClient client, Player player) {
		cn.game.util.log.LogContext.updatePlayer(
				player.getPlayerId(),
				player.getAccount() != null ? player.getAccount().accountId : null,
				player.getData() != null ? player.getData().getServerId() : null);
		PlayerLoginResponse_01000002.Builder builder = PlayerLoginResponse_01000002.newBuilder();
		builder.setInfo(PbBuilder.buildPlayerInfo(player));
		client.sendProtocol(builder.build());
		GameClientManager.getInstance().broadcastOnlineToOtherServer(player.getPlayerId(), true, null);
		GameLogger.serverEvent(player, 10016);
	}

	protected void logout(NetClient client, Object message) {
//		PlayerMsg.PlayerLogoutRequest_01000003 req = (PlayerLogoutRequest_01000003) message;
//		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		// 保存数据
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		Future<?> logout = GameClientManager.getInstance().logout((GameClient) client, LogoutType.ClientRequest);
		logout.onComplete(r -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				client.sendProtocol(PlayerLogoutResponse_01000004.getDefaultInstance());
			}
		});
		if (ServerContext.getInstance().getRunMode().isPressure()) {
			log.warn(" client PlayerLogoutRequest_01000003 : " + client.getPlayerId());
		}
	}

	public Future<PlayerData> createPlayerData(Account account, NetClient client, long userId, String name, boolean isMan, int head) {
		PlayerData playerData = new PlayerData();

		// 轻微阻塞
//		long playerId = IdUtil.getIdByRedis(playerData.getServerId(), IdType.PLAYER);
		long playerId = IdUtil.getIdBySegment(IdType.PLAYER);
//		if (id == 0) {
//			log.error("创建角色数量到达限制：" + passportSessionId);
//			client.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), ErrorMsgEnum.unknown.getId());
//			return;
//		}
		// TODO check 敏感词
		// if (!TreeWordFilter.check(create.getName())) {
		// log.error("名字包含敏感词：" + create.getName());
		// builder.setResult(false);
		// client.sendProtocol(builder);
		// return;
		// }

//		Player ofName = PlayerManager.getInstance().getOfName(create.getName());
//		if (ofName != null) {
//			log.error(" 名字重复了：" + create.getName());
//			client.sendProtocol(builder, ErrorMsgEnum.player_name_repeat.getId());
//			return;
//		}
		// player.getData().setSeq(seq) ;
		// 这里先按照开服时间来设置区服，后续会改成按人数。
		// 玩家选服了
		if (!StringUtils.isEmpty(account.serverId)) {
			playerData.setServerId(account.serverId);
		}else {
			if (ConfigUtil.getBooleanConfig("randomPlayerServer")) {
				playerData.setServerId("server"+Rnd.get(1,40));
			}else {
				playerData.setServerId(ServerHelper.getServerIdLatestAsync());
			}
		}
		playerData.setPlayerId(playerId);
		playerData.setUid(userId);
		playerData.setGender(isMan);
		playerData.setCreateDate(DateUtil.getStringDate());
//		player.getData().setName(create.getName());
		// 随机一个名字
//		name = randomName();
//		if (StringUtils.isEmpty(name)) {
//			playerData.setName(id + "");
//		} else {
//			playerData.setName(name);
//		}
		playerData.setName(name);
		playerData.setAccountId(account.accountId);
		playerData.setDeviceId(account.deviceId);
//		playerData.setHead(Rnd.randomOne(HeadPortraitManager.instance().list()).ID);
//		playerData.setHeadFrame(Rnd.randomOne(HeadBoxManager.instance().list()).ID);
//		playerData.setImage(Rnd.randomOne(HeadBoxManager.instance().list()).ID);
		playerData.setRegion(AddressUtil.getCityInfo(client.getIp()));
		playerData.setLoginDate(DateUtil.getStringDate());
		// 先设置一个下线时间，避免异常情况没有保存下线时间
		playerData.setOfflineTime(System.currentTimeMillis());
		playerData.setVipExpTotal(0);// 废弃待删除
		playerData.setVipLevel(1); // 废弃待删除
		playerData.setRefreshDay(DateUtil.getDay());
		playerData.setRefreshFiveDay(DateUtil.getDayCustom());
		playerData.setRefreshWeek(DateUtil.getWeek());
		playerData.setRefreshMonth(DateUtil.getMonth());
		playerData.setNew(true);
		playerData.setModules(null);

//		ObjUtil.setDefaultValue(playerData);
		/*	
		// 这里先不插入数据库，等完全初始化之后后再插入,防止初始化失败，造成数据不一致
		Promise<PlayerData> promise = Promise.promise();
			DAO.execute(PlayerDataMapper.class, MapperConstant.insert, playerData).onSuccess(r -> promise.complete(playerData)).onFailure(t -> promise.fail(t));
				return promise.future();*/
		return Future.succeededFuture(playerData);
	}

	protected void title(NetClient client, Object message) {
		PlayerMsg.PlayerTitleRequest_01000701 req = (PlayerMsg.PlayerTitleRequest_01000701) message;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		PlayerMsg.PlayerTitleResponse_01000702.Builder resp = PlayerMsg.PlayerTitleResponse_01000702.newBuilder();
		int title = req.getTitle();
		player.getData().setTitle(title);
		client.sendProtocol(resp);
	}
	protected void chatBox(NetClient client, Object message) {
		PlayerMsg.PlayerChatBoxRequest_01000703 req = (PlayerMsg.PlayerChatBoxRequest_01000703) message;
		Player player = PlayerManager.getInstance().getPlayer(client.getPlayerId());
		PlayerMsg.PlayerChatBoxResponse_01000704.Builder resp = PlayerMsg.PlayerChatBoxResponse_01000704.newBuilder();
		int chatbox = req.getChatbox();
		player.getData().setChatBox(chatbox);
		client.sendProtocol(resp);
	}
}
