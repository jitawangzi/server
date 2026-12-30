package cn.game.games.net.game.module.rank;

import java.util.Collection;
import java.util.Map;

import cn.game.games.cache.entity.Hero;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.net.game.helper.BattleHelper;
import cn.game.games.net.game.module.battle.BattleModule;
import cn.game.games.net.game.module.battle.EquipTowerBattle;
import cn.game.games.net.game.module.battle.IBattleHandler;
import cn.game.games.net.game.module.battle.LingShanWenChanBattle;
import cn.game.games.net.game.module.battle.TowerBattle;
import cn.game.games.net.game.module.battle.XiangYaoFuMoBattle;
import cn.game.games.net.game.module.develop.AttrModule;
import cn.game.games.net.game.module.develop.hero.HeroModule;
import cn.game.protocol.generated.config.RankConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.RankManager;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.util.IntMapWrapper;

public class RankModule extends BasePlayerModule {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.ChapterFirstWin, EventTypeEnum.LevelUp };

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {

		case LevelUp: {
			int type = event.getIntParameter(0);
			int level = event.getIntParameter(1);
			if (type == Asset.playerExp.ID) {
				RankConfig rankConfig = RankManager.instance().getNullable(RankType.Level.ID);
				if (rankConfig != null && level >= rankConfig.Request) {
					RankService.getInstance().setScoreAsync(player.getServerId(), RankType.Level, playerId, level);
				}
			}
			break;
		}
		case ChapterFirstWin: {
			RankConfig rankConfig = RankManager.instance().getNullable(RankType.Battle.ID);
			int battleId = event.getIntParameter(0);

			if (rankConfig != null && BattleHelper.isPreBattle(battleId, rankConfig.Request)) {
				RankService.getInstance().setScoreAsync(player.getServerId(), RankType.Battle, playerId, battleId);
			}
			break;
		}
		}
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
		// TODO Auto-generated method stub

	}

	/** 
	 * 1、已上阵神将排行榜 = 已上阵5个神将养成（升级+突破+图鉴）+所有外围养成
	2、最强神将战力榜 = Max（最强神将，仅算升级+突破）--先算上阵的。 
	 */
	public void updateHeroCombatRank() {
		AttrModule attrModule = player.getAttrModule();
		long calcPower = attrModule.calcPower(); 
//		
//		RankConfig rankConfig = RankManager.instance().get(RankType.HeroCombat.ID);
//		if (maxHeroCombat >= rankConfig.Request) {
//			RankService.getInstance().updateMaxValueAsync(player.getServerId(), RankType.HeroCombat, playerId, maxHeroCombat);
//		}
		RankConfig rankConfig = RankManager.instance().getNullable(RankType.CurrentHeroCombat.ID);
		if (rankConfig != null && calcPower >= rankConfig.Request) {
			RankService.getInstance().updateMaxValueAsyncRScript(player.getServerId(), RankType.CurrentHeroCombat, playerId, calcPower);
		}
	}

	/** 
	 * 获取某排行榜的当前排行分值
	 * 如果当前分值不是直接保存在排行榜，在玩家身上的话
	 * 需要在这里计算获取
	 * @param rankType
	 * @return
	 */
	public String getScore(RankType rankType) {
		if (rankType == null) {
			return "0";
		}
		long score = 0;
		switch (rankType) {
		case Battle:
		case BattleServerOpenActivity: {
			score = player.getBattleModule().getMainBattleHighest();
			break;
		}
		case Level:
		case LevelServerOpenActivity: {
			score = player.getLevel();
			break;
		}
		case CurrentHeroCombat:
		case HeroCombat: {
			AttrModule attrModule = player.getAttrModule();
			if (attrModule != null) {
				score = attrModule.getPower();
			}
			break;
		}
		case LingShanWenChan:
		case LingShanWenChanServerOpenActivity: {
			LingShanWenChanBattle battle = player.getBattleModule().getBattle(DungeonTypeEnum.LingShanWenChan);
			if (battle != null) {
				score = battle.getLastCompleteFloor();
			}
			break;
		}
		case GemTowerMain:
		case GemTowerMainServerOpenActivity: {
			score = getTowerCurFloor(DungeonTypeEnum.GemTower.getId());
			break;
		}
		case GemTowerIce: {
			score = getTowerCurFloor(DungeonTypeEnum.GemTowerIce.getId());
			break;
		}
		case GemTowerThunder: {
			score = getTowerCurFloor(DungeonTypeEnum.GemTowerThunder.getId());
			break;
		}
		case GemTowerFire: {
			score = getTowerCurFloor(DungeonTypeEnum.GemTowerFire.getId());
			break;
		}
		case GemTowerPoison: {
			score = getTowerCurFloor(DungeonTypeEnum.GemTowerPoison.getId());
			break;
		}
		case XiangYaoFuMo:
		case XiangYaoFuMoServerOpenActivity: {
			XiangYaoFuMoBattle battle = player.getBattleModule().getBattle(DungeonTypeEnum.XiangYaoFuMo);
			if (battle != null) {
				score = battle.getLastCompleteBattleId();
			}
			break;
		}
		case EquipTower:
		case EquipTowerServerOpenActivity:
		case DaShengLeiTaiDay:
		case DaShengLeiTaiSeason:
		case DaShengLeiTaiServerOpenActivity:
		case TotalServerOpenActivity:
		case WorldBoss:
		case BaiGuJing:
		case DaDaoZhengFengDay:
		case DaDaoZhengFengSeason:
		case ShiLuoZhenJing:
		case Guild:
		case PatrollMountain1:
		case PatrollMountain2:
		case PatrollMountain3:
		case PatrollMountain4:
		case PatrollMountain5:
		default: {
			break;
		}
		}
		return score + "";
	}

	private int getTowerCurFloor(int dungeonId) {
		BattleModule module = player.getModule(BattleModule.class);
		if (module == null) {
			return 0;
		}
		TowerBattle battle = module.getBattle(DungeonTypeEnum.GemTower);
		if (battle == null || battle.getCurFloor() == null) {
			return 0;
		}
		Integer floor = battle.getCurFloor().get(dungeonId);
		return floor != null ? floor : 0;
	}

	/**
	 * 只读内生不变量校验：校验所属玩家绑定一致性，以及所有已定义 RankType 只读分值视图均合法非负且零异常。
	 */
	@Override
	public void checkModuleInvariants() {
		if (player == null || player.getData() == null) {
			throw new IllegalStateException("RankModule player/data must not be null");
		}
		if (playerId != player.getPlayerId()) {
			throw new IllegalStateException("RankModule owner mismatch playerId=" + playerId
					+ ", actual=" + player.getPlayerId());
		}
		for (RankType rt : RankType.values()) {
			String s = getScore(rt);
			if (s == null || s.isEmpty()) {
				throw new IllegalStateException("RankModule.getScore returned empty for rankType=" + rt);
			}
			long parsed;
			try {
				parsed = Long.parseLong(s);
			} catch (NumberFormatException e) {
				throw new IllegalStateException("RankModule.getScore non-numeric for rankType=" + rt + ", val=" + s, e);
			}
			if (parsed < 0L) {
				throw new IllegalStateException("RankModule.getScore negative for rankType=" + rt + ", val=" + parsed);
			}
		}
	}
}
