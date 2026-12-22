package cn.game.games.net.game.module.func;

import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FuncModule extends BasePlayerModule {
	private static final Logger log = LoggerFactory.getLogger(FuncModule.class);
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.PLAYER_CREATE, EventTypeEnum.LevelUp,
			EventTypeEnum.LoginSuccess, EventTypeEnum.ChapterWin };
	Map<InitialUI, Boolean> funcOpenMap = new HashMap<>();

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {
		switch (event.getType()) {
		case LevelUp: {
			int exp = event.getIntParameter(0);
			if (exp == Asset.playerExp.ID) {
				refreshFuncOpen();
			}
			break;
		}
		case ChapterWin: {
			refreshFuncOpen();
			break;
		}
		case PLAYER_CREATE: {
			initFuncOpenData();
			break;
		}
		case LoginSuccess: {
			loginCheckNewFuncOpen();
			break;
		}
		}

	}

	public boolean isFuncOpen(InitialUI type) {
		if (funcOpenMap.containsKey(type)) {
			return funcOpenMap.get(type);
		}
		return true;
	}

	@Override
	public void buildPlayerAllInfo(Builder builder) {
		// TODO Auto-generated method stub

	}

	public void refreshFuncOpen() {
		int level = player.getLevel();
		int chapterId = player.getBattleModule().getMainBattleHighest();
		funcOpenMap.forEach((k, v) -> {
			if (v == false && k.DisplayLevel <= level) {
				if (k.FuncOpen.length <= 0) {
					// 单等级解锁
					setFuncOpen(k);
				} else {
					// 有2级条件 目前只处理主线 其余不管
					if (k.FuncOpen[0] == 9001) {
						if (k.FuncOpen[1] <= chapterId) {
							setFuncOpen(k);
						}
					} else {
						setFuncOpen(k);
					}
				}
			}
		});
	}

	public void initFuncOpenData() {
		InitialUI[] values = InitialUI.values();
		for (InitialUI initialUI : values) {
			funcOpenMap.put(initialUI, false);
		}
		refreshFuncOpen();
	}

	void setFuncOpen(InitialUI type) {
		if (funcOpenMap.containsKey(type) && funcOpenMap.get(type) == false) {
			funcOpenMap.put(type, true);
			player.fireAndHandleEvent(EventTypeEnum.FuncOpen, type);
		}
	}

	void loginCheckNewFuncOpen() {
		if (funcOpenMap.size() < InitialUI.values().length) {
			// 有新功能
			InitialUI[] values = InitialUI.values();
			int level = player.getLevel();
			int chapterId = player.getBattleModule().getMainBattleHighest();
			for (InitialUI initialUI : values) {
				if (!funcOpenMap.containsKey(initialUI)) {
					funcOpenMap.put(initialUI, false);
					if (initialUI.DisplayLevel <= level) {
						if (initialUI.FuncOpen.length <= 0) {
							// 单等级解锁
							setFuncOpen(initialUI);
						} else {
							// 有2级条件 目前只处理主线 其余不管
							if (initialUI.FuncOpen[0] == 9001) {
								if (initialUI.FuncOpen[1] <= chapterId) {
									setFuncOpen(initialUI);
								} else {
									funcOpenMap.put(initialUI, false);
								}
							} else {
								setFuncOpen(initialUI);
							}
						}
					} else {
						funcOpenMap.put(initialUI, false);
					}
				}
			}
		}

	}

	public void gmUnlockFunc(byte type) {
		if (type > 0) {
			setFuncOpen(InitialUI.get(type));
		} else {
			funcOpenMap.forEach((k, v) -> setFuncOpen(k));
		}
	}

	/**
	 * 精确解锁单个指定功能（规避 gmUnlockFunc(byte) 在 InitialUI.ID > 127 强转负数时误触发全解锁）
	 *
	 * @param type 目标功能枚举（不可为 null）
	 * @return true 表示本次新解锁，false 表示原本已解锁
	 */
	public boolean unlockFunc(InitialUI type) {
		if (type == null) {
			throw new IllegalArgumentException("InitialUI type cannot be null");
		}
		if (!funcOpenMap.containsKey(type)) {
			funcOpenMap.put(type, false);
		}
		if (Boolean.TRUE.equals(funcOpenMap.get(type))) {
			return false;
		}
		setFuncOpen(type);
		return Boolean.TRUE.equals(funcOpenMap.get(type));
	}

	/**
	 * 非生产测试用：确保所有功能条目均已登记并一键解锁全部功能，同时正常触发 FuncOpen 事件（单功能监听异常隔离，避免阻断后续功能解锁）
	 *
	 * @return 本次新解锁的功能数量
	 */
	public int gmUnlockAllFuncs() {
		int newlyUnlocked = 0;
		for (InitialUI initialUI : InitialUI.values()) {
			if (!funcOpenMap.containsKey(initialUI)) {
				funcOpenMap.put(initialUI, false);
			}
			if (Boolean.FALSE.equals(funcOpenMap.get(initialUI))) {
				try {
					setFuncOpen(initialUI);
				} catch (Throwable t) {
					cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("GM一键解锁功能触发架构不变量违背 func={}, playerId={}, code={}",
								initialUI, player != null ? player.getPlayerId() : 0L, invariant.getInvariantCode(), invariant);
						throw invariant;
					}
					log.warn("GM一键解锁功能触发FuncOpen监听异常 func={}, playerId={}", initialUI, player != null ? player.getPlayerId() : 0L, t);
				}
				newlyUnlocked++;
			}
		}
		return newlyUnlocked;
	}

	@Override
	public int processOrder() {
		return EVENT_PROCESS_ORDER_LOW;
	}
}
