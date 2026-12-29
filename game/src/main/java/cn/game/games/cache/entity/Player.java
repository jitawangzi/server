package cn.game.games.cache.entity;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import cn.game.core.base.ServerContext;
import cn.game.core.event.EventProcessor;
import cn.game.core.exception.LogicException;
import cn.game.util.DateUtil;
import cn.game.core.util.ExceptionHelper;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.task.SchedulerService;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.GoodsModule;
import cn.game.games.core.cache.GameCacheService;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.event.PlayerEventBus;
import cn.game.games.core.event.PlayerEventHandler;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.helper.ItemHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.GameConstants;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.games.net.game.module.activity.ActivityModule;
import cn.game.games.net.game.module.battle.BattleModule;
import cn.game.games.net.game.module.currency.CurrencyModule;
import cn.game.games.net.game.module.currency.MoneyRecoverModule;
import cn.game.games.net.game.module.develop.AttrModule;
import cn.game.games.net.game.module.develop.DevelopModule;
import cn.game.games.net.game.module.develop.dragon.DragonModule;
import cn.game.games.net.game.module.develop.equip.EquipModule;
import cn.game.games.net.game.module.develop.fairyfriend.FairyFriend;
import cn.game.games.net.game.module.develop.fairyfriend.FairyFriendModule;
import cn.game.games.net.game.module.develop.hccommon.HCCommonModule;
import cn.game.games.net.game.module.develop.hchero.HCHeroModule;
import cn.game.games.net.game.module.develop.hero.HeroModule;
import cn.game.games.net.game.module.develop.pet.PetModule;
import cn.game.games.net.game.module.develop.secretscript.SecretscriptModule;
import cn.game.games.net.game.module.develop.skill.DragonSkillModule;
import cn.game.games.net.game.module.draw.DrawModule;
import cn.game.games.net.game.module.func.FuncModule;
import cn.game.games.net.game.module.guarantee.GuaranteeModule;
import cn.game.games.net.game.module.guild.GuildModule;
import cn.game.games.net.game.module.invite.InviteModule;
import cn.game.games.net.game.module.item.ItemModule;
import cn.game.games.net.game.module.mail.MailModule;
import cn.game.games.net.game.module.player.CountingModule;
import cn.game.games.net.game.module.player.PlayerModule;
import cn.game.games.net.game.module.player.VarConstant;
import cn.game.games.net.game.module.player.VarModule;
import cn.game.games.net.game.module.player.pointreward.PointRewardModule;
import cn.game.games.net.game.module.pvp.OfflineBattleModule;
import cn.game.games.net.game.module.quest.QuestModule;
import cn.game.games.net.game.module.recharge.PayType;
import cn.game.games.net.game.module.shop.ShopHelper;
import cn.game.games.net.game.module.shop.ShopModule;
import cn.game.games.net.game.module.shop.monthcard.MonthCardModule;
import cn.game.games.net.game.module.vip.VipModule;
import cn.game.protocol.generated.config.FairyFriendFavorabilityConfig;
import cn.game.protocol.generated.config.MonthCardConfig;
import cn.game.protocol.generated.config.VIPConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.enume.WelfareTypeEnum;
import cn.game.protocol.generated.manager.FairyFriendFavorabilityManager;
import cn.game.protocol.generated.manager.MonthCardManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.GoodsTypeEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.SimplePlayerInfo;
import cn.game.protocol.protobuf.GmMsg.GmPlayerInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildSimpleInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.protocol.protobuf.PlayerMsg.PlayerInfo;
import cn.game.protocol.protobuf.ServerMsg;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.ServerType;
import cn.game.util.ai.annotation.AiExport;
import cn.game.util.reflect.ClassHelper;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;

//@JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@id")
public class Player {
	private static transient Logger log = LoggerFactory.getLogger(Player.class);

	private long playerId;
	/** 上次登出结算 gameTime 的时间戳（毫秒，仅内存态，避免登出落库失败重试时重复累加在线时长）。 */
	private transient long lastGameTimeAccountedMs;

	public long getLastGameTimeAccountedMs() {
		return lastGameTimeAccountedMs;
	}

	public void setLastGameTimeAccountedMs(long lastGameTimeAccountedMs) {
		this.lastGameTimeAccountedMs = lastGameTimeAccountedMs;
	}
	private transient static Set<Class<? extends BasePlayerModule>> allModuleClass;
	static {
		allModuleClass = ClassHelper.findSubclasses("cn.game.games", BasePlayerModule.class);
		Iterator<Class<? extends BasePlayerModule>> iterator = allModuleClass.iterator();
		while (iterator.hasNext()) {
			Class<? extends cn.game.games.core.BasePlayerModule> c = (Class<? extends cn.game.games.core.BasePlayerModule>) iterator.next();
			if (Modifier.isAbstract(c.getModifiers())) {
				iterator.remove();
				continue;
			}
			BasePlayerModule instance = null;
			try {
				instance = c.getDeclaredConstructor().newInstance();
			} catch (InstantiationException | IllegalAccessException | IllegalArgumentException | InvocationTargetException
					| NoSuchMethodException | SecurityException e) {
				e.printStackTrace();
			}
			if (!instance.isComplete()) {
				iterator.remove();
				continue;
			}
		}
	}
	private Map<String, BasePlayerModule> modules = new HashMap<>();
	private transient Map<Integer, GoodsModule<? extends Item>> goodsModules = new HashMap<>();
	/* ******************** 内存数据 ******************** */
	private transient PlayerEventBus eventBus = new PlayerEventBus();
	/** TODO 长时间闲置设置false，先不清数据,暂停定时存库 */
	private volatile boolean isActive = true;
	/** 是否正在退出 */
	private volatile boolean islogouting;
	/** 是否正在登陆 */
	private volatile boolean islogining = true;
	/** 玩家基本数据 */
	private PlayerData data;
	private Account account;
	/** 玩家的网络连接 */
	private transient GameClient gameClient;
	private List<Long> timerTask = new ArrayList<>();
    /** 取消timer后，已经进入邮箱但尚未开始的旧回调也必须失效。 */
    private final java.util.concurrent.atomic.AtomicLong timerEpoch = new java.util.concurrent.atomic.AtomicLong();
    /** 单个timer取消标记，延期后的回调也检查同一标记。 */
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicBoolean> timerTokens = new java.util.concurrent.ConcurrentHashMap<>();
	private boolean isOnline = true;

	@AiExport
	public <T extends BasePlayerModule> T getModule(Class<T> clazz) {
		return clazz.cast(this.modules.get(clazz.getName()));
	}

	/** 
	 * 周期性的运行某一任务
	 * @param delay 间隔时间（ms）
	 * @param handler
	 * @return
	 */
	@AiExport
	public long setPeriodicTask(long delay, Handler<Player> handler) {
        long epoch = timerEpoch.get();
        var token = new java.util.concurrent.atomic.AtomicBoolean(true);
		long timer = VxHolder.vertx.setPeriodic(delay, r -> {
			ServerContext.getInstance().getProcessor().process(playerId, () -> {
				runBusinessTimer(epoch, token, handler, false);
			}, false);
		});
		timerTokens.put(timer, token);
        timerTask.add(timer);
		return timer;
	}

	/** 
	 * 延迟一段时间后，执行一个任务
	 * @param delay 延迟时间（ms）
	 * @param handler
	 * @return
	 */
	@AiExport
	public long setTimerTask(long delay, Handler<Player> handler) {
        long epoch = timerEpoch.get();
        var token = new java.util.concurrent.atomic.AtomicBoolean(true);
		if (delay <= 0) {
			ServerContext.getInstance().getProcessor().process(playerId,()-> runBusinessTimer(epoch, token, handler, true), false);
		} else {
			if (VxHolder.vertx == null && ServerContext.getInstance().getRunMode() != null && !ServerContext.getInstance().getRunMode().isProduction()) {
				return 0;
			}
			long timer = VxHolder.vertx.setTimer(delay, r -> {
				ServerContext.getInstance().getProcessor().process(playerId, () -> {
					runBusinessTimer(epoch, token, handler, true);
				}, false);
			});
			timerTokens.put(timer, token);
        timerTask.add(timer);
			return timer;
		}
		return 0;
	}

//	public long setPeriodicTaskAfter(long delay, Handler<Long> handler, long period) {
//		return setTimerTask(delay, r -> {
//			setPeriodicTask(period, handler);
//		});
//	}

	@AiExport
	public void cancelTimer(long id) {
        var token = timerTokens.remove(id); if (token != null) { token.set(false); }
//		log.info("player : " + playerId + "取消定时器：" + id);
		timerTask.remove(id);
		if (VxHolder.vertx != null) {
			VxHolder.vertx.cancelTimer(id);
		}
	}
    /** 在实际执行时同时校验取消代次；一次性动作可因写保护延期。 */
    private void runBusinessTimer(long epoch, java.util.concurrent.atomic.AtomicBoolean token, Handler<Player> handler, boolean once) {
        if (timerEpoch.get() != epoch || !token.get()) { return; }
        Runnable action = () -> { if (timerEpoch.get() == epoch && token.get()) { handler.handle(this); } };
        if (once) { PlayerWriteGuard.runTimer(this, action); }
        else { PlayerWriteGuard.run(this, action); }
    }

    @AiExport
	public void cancelAllTimer() {
        timerEpoch.incrementAndGet();
        timerTokens.values().forEach(token -> token.set(false)); timerTokens.clear();
        cn.game.games.net.game.helper.PlayerSaveCoordinator.shared().cancelDeferredTimers(playerId, this);
		for (Long id : timerTask) {
//			log.info("player : " + playerId + "取消定时器：" + id);
			VxHolder.vertx.cancelTimer(id);
		}
		timerTask.clear();
	}

	/**
	 * 注册事件处理器
	 */
	@AiExport
	public void registerEventHandler(PlayerEventHandler handler) {
		eventBus.register(handler);
	}
	@AiExport
	public void registerEventHandler(EventTypeEnum eventType, EventProcessor<PlayerEvent> handler) {
		eventBus.register(eventType, handler);
	}

	@AiExport
	public void fireAndHandleEvent(EventTypeEnum eventType) {
		cn.game.games.core.guard.RequestInvariantAuditor.enterEventDispatch();
		try {
			eventBus.dispatch(new PlayerEvent(eventType, this));
		} finally {
			cn.game.games.core.guard.RequestInvariantAuditor.exitEventDispatch();
		}
	}
	@AiExport
	public void fireAndHandleEvent(EventTypeEnum eventType, Object... params) {
		cn.game.games.core.guard.RequestInvariantAuditor.enterEventDispatch();
		try {
			eventBus.dispatch(new PlayerEvent(eventType, this, params));
		} finally {
			cn.game.games.core.guard.RequestInvariantAuditor.exitEventDispatch();
		}
	}

	@AiExport
	public PlayerEventBus getPlayerEventBus() {
		return eventBus;
	}

	public PlayerModule getPlayerModule() {
		return getModule(PlayerModule.class);
	}

	public HeroModule getHeroModule() {
		return getModule(HeroModule.class);
	}
	public EquipModule getEquipModule() {
		return getModule(EquipModule.class);
	}

	public HCHeroModule getHCHeroModule() {
		return getModule(HCHeroModule.class);
	}

	public HCCommonModule getHCCommonModule() {
		return getModule(HCCommonModule.class);
	}

	public DragonModule getDragonModule() {
		return getModule(DragonModule.class);
	}
	public DrawModule getDrawModule() {
		return getModule(DrawModule.class);
	}
	public DragonSkillModule getDragonSkillModule() {
		return getModule(DragonSkillModule.class);
	}

	public ItemModule getItemModule() {
		return getModule(ItemModule.class);
	}

	public ShopModule getShopModule() {
		return getModule(ShopModule.class);
	}

	public VarModule getVarModule() {
		return getModule(VarModule.class);
	}

	public MailModule getMailModule() {
		return getModule(MailModule.class);
	}

	public QuestModule getQuestModule() {
		return getModule(QuestModule.class);
	}
	public CountingModule getCountingModule() {
		return getModule(CountingModule.class);
	}

	public CurrencyModule getCurrencyModule() {
		return getModule(CurrencyModule.class);
	}

	public ActivityModule getActivityModule() {
		return getModule(ActivityModule.class);
	}

	public FuncModule getFuncModule() {
		return getModule(FuncModule.class);
	}

	public AttrModule getAttrModule() {
		return getModule(AttrModule.class);
	}

	public BattleModule getBattleModule() {
		return getModule(BattleModule.class);
	}

	public PointRewardModule getPointRewardModule() {
		return getModule(PointRewardModule.class);
	}

	public PetModule getPetModule() {
		return getModule(PetModule.class);
	}

	public DevelopModule getDevelopModule() {
		return getModule(DevelopModule.class);
	}

	public VipModule getVipModule() {
		return getModule(VipModule.class);
	}

	public GuaranteeModule getGuaranteeModule() {
		return getModule(GuaranteeModule.class);
	}

	public GuildModule getGuildModule() {
		return getModule(GuildModule.class);
	}

	public Player() {
	}

	public Player(PlayerData data) {
		this.data = data;
		this.playerId = data.getPlayerId();
		initPlayerModule();
	}

	@SuppressWarnings("unchecked")
	public void initPlayerModule() {
		if (cn.game.core.guard.MailboxExecutionScope.shouldBind()) {
			cn.game.core.guard.MailboxExecutionScope.runWithExemption(cn.game.core.guard.ExemptionReason.INIT_AND_LOAD,
					this::initPlayerModuleInternal);
		} else {
			initPlayerModuleInternal();
		}
	}

	@SuppressWarnings("unchecked")
	private void initPlayerModuleInternal() {
		HashMap<String, BasePlayerModule> modules = null;
		byte[] modules2 = getData().getModules();
		if (modules2 != null && modules2.length > 0) {
			modules = CborSnappyUtil.decompress(modules2);
		}
		initModule(modules);
	}

	public void initModule(HashMap<String, BasePlayerModule> modulesFromDb) {
		if (cn.game.core.guard.MailboxExecutionScope.shouldBind()) {
			cn.game.core.guard.MailboxExecutionScope.runWithExemption(cn.game.core.guard.ExemptionReason.INIT_AND_LOAD,
					() -> initModuleInternal(modulesFromDb));
		} else {
			initModuleInternal(modulesFromDb);
		}
	}

	private void initModuleInternal(HashMap<String, BasePlayerModule> modulesFromDb) {
		for (Class<? extends BasePlayerModule> clazz : allModuleClass) {
			try {
				BasePlayerModule instance = createBasePlayerModuleInstance(clazz, modulesFromDb);
				if (!instance.isComplete()) {
					continue;
				}
				instance.initDefault(this);
				modules.put(clazz.getName(), instance);
				if (instance instanceof GoodsModule) {
					GoodsModule goodsModule = (GoodsModule) instance;
					GoodsTypeEnum goodsTypeEnum = goodsModule.getGoodsTypeEnum();
					goodsModules.put(goodsTypeEnum.getId(), goodsModule);
				}
			} catch (Exception e) {
				cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
				if (invariant != null) {
					log.error("初始化玩家模块触发架构不变量违背 module={} code={}", clazz.getName(), invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.error("初始化玩家模块失败 module={}", clazz.getName(), e);
				throw new RuntimeException(e);
			}
		}
	}
	public void initModuleCheck(HashMap<String, BasePlayerModule> modulesFromDb) {
		if (cn.game.core.guard.MailboxExecutionScope.shouldBind()) {
			cn.game.core.guard.MailboxExecutionScope.runWithExemption(cn.game.core.guard.ExemptionReason.INIT_AND_LOAD,
					() -> initModuleCheckInternal(modulesFromDb));
		} else {
			initModuleCheckInternal(modulesFromDb);
		}
	}

	private void initModuleCheckInternal(HashMap<String, BasePlayerModule> modulesFromDb) {
		for (Class<? extends BasePlayerModule> clazz : allModuleClass) {
			try {
				BasePlayerModule instance = createBasePlayerModuleInstance(clazz, modulesFromDb);
				modules.put(clazz.getName(), instance);
				if (instance instanceof GoodsModule) {
					GoodsModule goodsModule = (GoodsModule) instance;
					GoodsTypeEnum goodsTypeEnum = goodsModule.getGoodsTypeEnum();
					goodsModules.put(goodsTypeEnum.getId(), goodsModule);
				}
			} catch (Exception e) {
				cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
				if (invariant != null) {
					log.error("校验初始化玩家模块触发架构不变量违背 module={} code={}", clazz.getName(), invariant.getInvariantCode(), invariant);
					throw invariant;
				}
				log.error("校验初始化玩家模块失败 module={}", clazz.getName(), e);
				throw new RuntimeException(e);
			}
		}
	}

	public BasePlayerModule createBasePlayerModuleInstance(Class<? extends BasePlayerModule> clazz,
			HashMap<String, BasePlayerModule> modulesFromDb) throws InstantiationException, IllegalAccessException,
			IllegalArgumentException, InvocationTargetException, NoSuchMethodException, SecurityException {
		String name = clazz.getName();
		if (modulesFromDb != null) {
			BasePlayerModule basePlayerModule = modulesFromDb.get(name);
			if (basePlayerModule != null) {
				return basePlayerModule;
			}
		}
		return clazz.getDeclaredConstructor().newInstance();
	}

	public List<BasePlayerModule> getModuleSorted() {
		List<BasePlayerModule> ret = new ArrayList<BasePlayerModule>(modules.values());
		Collections.sort(ret);
		return ret;
	}

	@AiExport
	public boolean isEnough(int id, int count) {
		return getGoodsModule(id).isEnough(id, count);
	}

	public Collection<BasePlayerModule> getAllModule() {
		return modules.values();
	}

	public Map<String, BasePlayerModule> getModules() {
		return modules;
	}

	public List<Long> getTimerTask() {
		return timerTask;
	}

	public void setModules(Map<String, BasePlayerModule> modules) {
		this.modules = modules;
	}

	/** 
	 * 获取处理这个id的物品模块
	 * @param id 配置表id
	 * @return
	 */
	public GoodsModule<? extends Item> getGoodsModule(int id) {
		int goodsType = ItemHelper.getGoodsType(id);
		return this.goodsModules.get(goodsType);
	}
	public Collection<GoodsModule<? extends Item>> getAllGoodsModule() {
		return this.goodsModules.values();
	}

	public PlayerInfo toProto() {
		PlayerInfo.Builder builder = PlayerInfo.newBuilder();
		builder.setId((int) getData().getPlayerId());
		builder.setName(getData().getName());
//		builder.setLevel(getData().getLevel());
//		builder.setExp(getData().getExp());
		builder.setHead(getData().getHead());
		builder.setHeadFrame(getData().getHeadFrame());
		builder.setImage(getData().getImage());
		builder.setIsMan(getData().getGender());
//		builder.setVipLevel(getData().getVipLevel());
//		builder.setVipExp(getData().getVipExpTotal());
//		builder.setPowerRecoverTime(PlayerHelper.recoverPower(this) * 1000 + "");
//		builder.setSpiritReceiveInfo(getData().getSpiritReceiveInfo());
//		builder.setActionPower(getData().getActionPower());
//		builder.setActionPowerRecoverTime(PlayerHelper.recoverActionPower(this));
		builder.setOfflineTime(getData().getOfflineTime() + "");
		builder.setServerId(getData().getServerId());
		builder.setServerName(ServerHelper.getServerName(getData().getServerId()));
		return builder.build();
	}

	public GmPlayerInfo toGmProto() {
		if (!cn.game.core.guard.MailboxExecutionScope.shouldBind()) {
			return toGmProtoInternal();
		}
		try {
			return cn.game.core.guard.MailboxExecutionScope.callWithExemption(
					cn.game.core.guard.ExemptionReason.GM_AND_INSPECT,
					this::toGmProtoInternal);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Exception e) {
			log.warn("构建 GM 玩家信息异常 playerId={}", getPlayerId(), e);
			throw new RuntimeException("构建 GM 玩家信息异常", e);
		}
	}

	private GmPlayerInfo toGmProtoInternal() {
		GmPlayerInfo.Builder builder = GmPlayerInfo.newBuilder();
		builder.setPlayerId(String.valueOf(getData().getPlayerId()));
		builder.setChannel(getData().getChannelId());
		builder.setServerId(getData().getServerId());
		builder.setPlantform("未知");
		builder.setName(getData().getName());
		builder.setLevel(getLevel());
		builder.putAllAssets(getCurrencyModule().getCurrencyMap().getMap());
		builder.setUnionId("不存在");
		builder.setUnionName("不存在");
		builder.setIsOnline(getGameClient() != null);
		builder.setCreateTime((int) (DateUtil.parseDate(getData().getCreateDate()).getTime() / 1000));
		builder.setLastLoginTime((int) (DateUtil.parseDate(getData().getLoginDate()).getTime() / 1000));
		BattleModule battleModule = getBattleModule();

		builder.setCurBattleId(battleModule.getFightMainBattleId());
		builder.setPower((int)getAttrModule().getPower());

		return builder.build();
	}

	/** 
	 * 支付，有可能支付普通货币，也有可能支付rmb
	 * 一般普通货币支付的，尽量不要调用这个方法，这个方法尽量处理rmb支付的。 
	 * 
	 * @param payType  支付类型，购买的什么类型的东西
	 * @param id   针对支付类型的id，例如购买月卡，id就是月卡id
	 * @param cost   费用，第一个是支付类型，第二个是支付的id，第三个是支付的数量
	 * @param otherId   其他id,例如活动id等
	 * @return
	 */ 
	@AiExport
	public Future<Boolean> pay(PayType payType, int id, int[] cost, int... otherId) {
		if (cost == null || cost.length == 0 || (cost.length == 1 && cost[0] == 0)) {
			return Future.succeededFuture(true);
		}
		int costType = cost[0];

		Promise<Boolean> promise = Promise.promise();

		if (costType == ShopHelper.COST_TYPE_RESOURCE) {
			if (PlayerHelper.isEnough(this, cost[1], cost[2])) {
				PlayerHelper.delResources(this, cost[1], cost[2], OpType.BuyGoods);
				promise.complete(true);
			} else {
				PlayerHelper.sendErrorProtocol(getPlayerId(), ErrorMsgEnum.resource_not_enough.getId());
				promise.tryComplete(false);
			}
		} else if (costType == ShopHelper.COST_TYPE_RECHARGE) {
			if (Boolean.getBoolean("DisableRecharge")) {
				fireAndHandleEvent(EventTypeEnum.Charge, cost[1]);
				return Future.succeededFuture(true);
			}
//			String platform = "Android";
//			if (getAccount().getPlatform() == 1 || getAccount().getPlatform() == 3){
//				platform = "IOS";
//			}
			String system = getAccount().sdkPayChannel.equals("0010") ? "Android" : "IOS";
			if (system.equals("IOS") && getAccount().version.equals(cn.game.util.Config.disableIosPayClientVersion)) {
				fail(ErrorMsgEnum.disable_ios_pay);
			}
			final int rmbCost = Boolean.getBoolean("AllRecharge1") ? 1 : cost[1];
			final int chargeItemId = Boolean.getBoolean("AllRecharge1") ? 1007 : cost[2];
			// 有代金券用代金券，不用支付
			long vouchersCount = getCurrencyModule().get(Asset.Vouchers);
			if (vouchersCount >= rmbCost) {
				PlayerHelper.delResources(this, Asset.Vouchers.ID, rmbCost, OpType.BuyGoods);
				fireAndHandleEvent(EventTypeEnum.Charge, rmbCost);
				return Future.succeededFuture(true);
			}

			// 现金订单必须先确认关联落库，才允许向客户端发布可支付订单。
			return cn.game.games.net.game.helper.PaymentOrderPublisher.create(this, payType, id, rmbCost, chargeItemId, otherId);
		} else if (costType == ShopHelper.COST_TYPE_ADVERTISE) {
			fireAndHandleEvent(EventTypeEnum.WatchAds);
			promise.complete(true);
		}
		return promise.future();
	}
	/** 
	 * 包含广告和普通货币的购买，不涉及到rmb支付
	 * @param cost
	 * @return
	 */
	@AiExport
	public void pay(int[] cost,OpType opType) {
		if (cost == null || cost.length == 0 || (cost.length == 1 && cost[0] == 0)) {
			return;
		}
		int costType = cost[0];

		if (costType == ShopHelper.COST_TYPE_RESOURCE) {
			PlayerHelper.delResources(this, cost[1], cost[2], OpType.BuyGoods);
		} else if (costType == ShopHelper.COST_TYPE_ADVERTISE) {
			fireAndHandleEvent(EventTypeEnum.WatchAds);
		} else {
			throw new LogicException(ErrorMsgEnum.unknown.getId(), "未知的支付类型：" + costType);
		}
	}

	/** 
	 * 获取福利的加成值
	 * @param type
	 * @return
	 */
	@AiExport
	public int getWelfareValue(WelfareTypeEnum type) {
		int ret = 0;
		// 月卡加成
		MonthCardModule monthCardModule = getModule(MonthCardModule.class);
		Set<Integer> keySet = monthCardModule.getMonthCards().keySet();
		for (Integer id : keySet) {
			MonthCardConfig monthCardConfig = MonthCardManager.instance().get(id);
			if (monthCardConfig.Benefit1.containsKey(type.ID)) {
				ret += monthCardConfig.Benefit1.get(type.ID);
			}
		}

		// Vip加成
		VipModule vipModule = getVipModule();
		VIPConfig curVipConfig = vipModule.getCurVipConfig();
		if (curVipConfig != null && curVipConfig.Benefit.containsKey(type.ID)) {
			ret += curVipConfig.Benefit.get(type.ID);
		}
		// 仙友加成
		FairyFriendModule fairyFriendModule = getModule(FairyFriendModule.class);
		Collection<FairyFriend> list = fairyFriendModule.list();
		for (FairyFriend fairyFriend : list) {
			FairyFriendFavorabilityConfig favorabilityConfig = FairyFriendFavorabilityManager.instance()
					.getUIFairyListIDLV(fairyFriend.getConfigId(), fairyFriend.getLevel());
			if (favorabilityConfig == null) {
				continue;
			}
			if (favorabilityConfig.FavorabilityAward.containsKey(type.ID)) {
				ret += favorabilityConfig.FavorabilityAward.get(type.ID);
			}
		}

		return ret;
	}

	/** 
	 * 是否有某种福利
	 * @param type
	 * @return
	 */
	@AiExport
	public boolean hasWelfare(WelfareTypeEnum type) {
		return getWelfareValue(type) > 0;
	}

	/** 
	 * 某个功能是否开启了
	 * @param type
	 * @return
	 */
	@AiExport
	public boolean isFuncOpen(InitialUI type) {
		if (type == null) {
			return true;
		}
		return getFuncModule().isFuncOpen(type);
	}

	public SimplePlayerInfo buildSimplePlayerInfo() {

		Long playerId = getData().getPlayerId();
		SimplePlayerInfo.Builder builder = SimplePlayerInfo.newBuilder();
		builder.setId(playerId + "");
		builder.setLevel(getData().getLevel());
		builder.setVipLevel(getVipLevel()); 
		builder.setName(getData().getName());
		builder.setOnline(true);
		builder.setOfflineTime(0);
		builder.setHead(getData().getHead());
		builder.setHeadFrame(getData().getHeadFrame());
		builder.setServerId(getData().getServerId());
		builder.setServerName(ServerHelper.getServerName(getData().getServerId()));
		builder.setTiandaoLevel(getDevelopModule().getHeavenlyDaoLevel());
		builder.setCombatEffectiveness((int)getAttrModule().getPower());

		return builder.build();

	}

	/** 
	 * 获取玩家等级
	 * @return
	 */
	@AiExport
	public int getLevel() {
		return getLevel(Asset.playerExp);
	}

	/** 
	 * 获取某种等级
	 * @param exp 代表经验的id
	 * @return
	 */
	public int getLevel(Asset exp) {
		return getPlayerModule().getExpLevelMap().getValue(exp.ID);
	}

	@AiExport
	public void handleFail(Throwable t) {
		handleFail(PlayerErrorPush_01000099.getDefaultInstance(), t);
	}

	/** 
	 * 处理客户端请求出现的异常 ，发送默认错误返回并记录异常日志。 
	 * 一般用在异步调用的异常处理
	 * @param response 发生错误时的返回消息
	 * @param t  异常
	 */
	@AiExport
	public void handleFail(Message response, Throwable t) {
		cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
		if (invariant != null) {
			// 架构不变量违背属于致命契约缺陷，严禁降级为通用错误码回包掩盖根因
			log.error("玩家请求失败处理捕获到架构不变量违背，原样重抛 playerId={} code={}",
					getPlayerId(), invariant.getInvariantCode(), invariant);
			throw invariant;
		}
		LogicException logicException = (t instanceof LogicException) ? (LogicException) t : ExceptionHelper.findCause(t, LogicException.class);
		// 逻辑错误，非法逻辑
		if (logicException != null) {
			getGameClient().sendProtocol(response, logicException.getErrorCode());
			return;
		}
		// 一般是vertx主动生成的错误码错误
		if (t != null && t.getMessage() != null && StringUtils.isNumeric(t.getMessage())) {
			getGameClient().sendProtocol(response, Integer.parseInt(t.getMessage()));
			return;
		}
		// 未知异常，记录日志
		getGameClient().sendProtocol(response, ErrorMsgEnum.unknown.getId());
		log.error("", t);
	}

	/**
	 * 处理function类型的异步调用异常
	 * @param t 异常
	 * @return null
	 */
	@AiExport
	public <T> T handleFailFunction(Throwable t) {
		handleFail(t);
		return null;
	}

	/** 
	 * 主动抛出一个错误，中断当前流程。 
	 * @param errorMsgEnum
	 */
	@AiExport
	public void fail(ErrorMsgEnum errorMsgEnum) {
		throw new LogicException(errorMsgEnum.ID);
	}
	/** 
	 * 主动抛出一个错误，中断当前流程。 
	 * @param errorMsgEnum
	 * @param errorMsg
	 */
	public void fail(ErrorMsgEnum errorMsgEnum,String errorMsg) {
		throw new LogicException(errorMsgEnum.ID,errorMsg);
	}

	/** 
	 * 检查客户端输入的数量范围，是否在合法范围内
	 * @param count
	 */
	@AiExport
	public void checkClientRequestCount(int count) {
        if (count < 0 || count > GameConstants.REQUEST_COUNT_MAX) {
            fail(ErrorMsgEnum.request_parameter_error);
        }
	}
	
	public long getPlayerId() {
		return playerId;
	}

	public void setPlayerId(long playerId) {
		this.playerId = playerId;
	}

	@AiExport
	public PlayerData getData() {
		return data;
	}

	public boolean isActive() {
		return isActive;
	}

	public void setActive(boolean isActive) {
		this.isActive = isActive;
	}

	public boolean isIslogouting() {
		return islogouting;
	}

	public void setIslogouting(boolean islogouting) {
		this.islogouting = islogouting;
	}

	@AiExport
	public GameClient getGameClient() {
		return gameClient;
	}

	public void setGameClient(GameClient gameClient) {
		this.gameClient = gameClient;
	}

	public boolean isIslogining() {
		return islogining;
	}

	public void setIslogining(boolean islogining) {
		this.islogining = islogining;
	}

	@AiExport
	public Account getAccount() {
		return account == null ? getPlayerModule().getAccount() : account;
	}

	public void setAccount(Account account) {
		this.account = account;
		if (data != null && !StringUtils.isEmpty(account.deviceId)) {
			data.setDeviceId(account.deviceId);
		}
	}

	public boolean isOnline() {
		return isOnline;
	}

	public void setOnline(boolean isOnline) {
		this.isOnline = isOnline;
	}

	public int getVipLevel() {
		return getPlayerModule().getExpLevelMap().getValue(Asset.VIPExp.ID);
	}

	public OfflineBattleModule getOfflineBattleModule() {
		return getModule(OfflineBattleModule.class);
	}

	public SecretscriptModule getSecretscriptModule() {
		return getModule(SecretscriptModule.class);
	}

	public String getServerId() {
		return getData().getServerId();
	}

	public long getLastLoginTimer() {
		String loginDate = getData().getLoginDate();
		if (StringUtils.isEmpty(loginDate)) {
			return DateUtil.currentTimeMillis();
		}
		return DateUtil.parseDate(loginDate).getTime();
	}

	public long getCreateTimer() {
		String createDate = getData().getCreateDate();
		if (StringUtils.isEmpty(createDate)) {
			return DateUtil.currentTimeMillis();
		}
		return DateUtil.parseDate(createDate).getTime();
	}

	public String getOpenId() {
		return getAccount().openid;
	}
	public String getUnionId() {
		return getAccount().unionid;
	}
	public String getDeviceId() {
		return getAccount().deviceId;
	}

	public InviteModule getInviteModule() {
		return getModule(InviteModule.class);
	}
	

	public void addWechatOfflineNotifyTask() {
		log.info(String.format("开始启动离线微信推送消息任务 pid:%s", playerId));
		// 体力恢复通知
		addEnergyNotifyTask();
		// 每日签到通知
//		addMonthSignNotifyTask();
		// 遨游12小时通知
		addAoYouRewardNotifyTask();
	}

	private void addAoYouRewardNotifyTask() {
		if (!getVarModule().getBoolVar(VarConstant.WECHAT_NOTIFY_AOYOU_REWARD)) {
			return;
		}
		long beginTimer = DateUtil.DAY_MILLIS / 2;
		long cycleTimer = DateUtil.DAY_MILLIS / 2;
		try {
			PlayerManager.getInstance().addOfflineScheduleTask(playerId, SchedulerService.getInstance().scheduleAtFixedRate(() -> {
				// 玩家已经在线，则取消所有离线任务执行
				if (checkDelScheduleTask())
					return;
				Map<String, String> jsonData = new HashMap<>();
				jsonData.put("thing1", "遨游");
				jsonData.put("thing3", "遨游奖励已积累12小时，快来领取吧！");
				notifyWechatMessage("cid_jVD3G3GHZwViuad1R2pMCymtEjWUO1rRM-GsM88", jsonData);
			}, beginTimer, cycleTimer, TimeUnit.MILLISECONDS));
		} catch (org.springframework.core.task.TaskRejectedException e) {
			log.warn("addAoYouRewardNotifyTask skipped due to scheduler shutdown, pid={}", playerId);
		}
	}

	private void addMonthSignNotifyTask() {
		if (!getVarModule().getBoolVar(VarConstant.WECHAT_NOTIFY_MONTH_SIGN_REWARD)) {
			return;
		}
		long now = System.currentTimeMillis();
		long beginTimer = DateUtil.getDayHourTimestamp(DateUtil.toLocalDate(DateUtil.nextDayStartTime(1)), 9) - now;
		long cycleTimer = DateUtil.DAY_MILLIS;
		try {
			PlayerManager.getInstance().addOfflineScheduleTask(playerId, SchedulerService.getInstance().scheduleAtFixedRate(() -> {
				// 玩家已经在线，则取消所有离线任务执行
				if (checkDelScheduleTask())
					return;
				Map<String, String> jsonData = new HashMap<>();
				jsonData.put("thing1", "月签到活动");
				jsonData.put("thing2", "签到就送10连抽，快来玩呀~");
				notifyWechatMessage("dCPC6flZ2WKHQkIYmbB9idIB55qwPDMxq-Tw54AOCyQ", jsonData);
			}, beginTimer, cycleTimer, TimeUnit.MILLISECONDS));
		} catch (org.springframework.core.task.TaskRejectedException e) {
			log.warn("addMonthSignNotifyTask skipped due to scheduler shutdown, pid={}", playerId);
		}
	}

	private boolean checkDelScheduleTask() {
		if (PlayerManager.getInstance().isOnline(playerId)) {
			PlayerManager.getInstance().delOfflineScheduleTask(playerId);
			log.info(String.format("checkDelScheduleTask 玩家已经在线，取消推送消息 pid:%s", playerId));
			return true;
		}
		return false;
	}

	private void addEnergyNotifyTask() {
		if (!getVarModule().getBoolVar(VarConstant.WECHAT_NOTIFY_ENERGY)) {
			return;
		}
		MoneyRecoverModule recoverModule = getModule(MoneyRecoverModule.class);
		long fullEnergyTimer = recoverModule.getOfflineRecoveryTimer(Asset.playerEnergy);
		if (fullEnergyTimer <= 0) {
			return;
		}
		int recoverMax = recoverModule.getRecoverMax(Asset.playerEnergy.ID);
		try {
			PlayerManager.getInstance().addOfflineScheduleTask(playerId, SchedulerService.getInstance().scheduleTask(() -> {
				// 玩家已经在线，则取消所有离线任务执行
				if (checkDelScheduleTask())
					return;
				Map<String, String> jsonData = new HashMap<>();
				jsonData.put("thing7", "体力恢复");
				jsonData.put("thing15", "体力已恢复至" + recoverMax + "点，来！再战！");
				notifyWechatMessage("Gm2S04eEGITHXFnSiKF9k17FY33SXON5UN1zJWGFJZE", jsonData);
			}, fullEnergyTimer, TimeUnit.MILLISECONDS));
		} catch (org.springframework.core.task.TaskRejectedException e) {
			log.warn("addEnergyNotifyTask skipped due to scheduler shutdown, pid={}", playerId);
		}
	}

	private void notifyWechatMessage(String templateId, Map<String, String> jsonData) {
		String openid = getOpenId();
		ServerMsg.NotifyWechatSubscribeMessageRequest_7d000043.Builder req = ServerMsg.NotifyWechatSubscribeMessageRequest_7d000043
				.newBuilder();
		req.setOpenid(openid);
		req.setTemplateId(templateId);
		req.putAllJsonData(jsonData);
		log.info(String.format("notifyWechatMessage:%s", req));
		VxHolder.requestRemoteServer(ServerType.Login, req.build());
	}

	public long getGuildId() {
		return getGuildModule().getGuildId(); 
	}
	public String getGuildName() {
		long guildId = getGuildModule().getGuildId(); 
		if (guildId > 0) {
			GuildSimpleInfo guildSimpleInfo = GameCacheService.getInstance().getGuildSimpleInfo(guildId); 
			if (guildSimpleInfo != null) {
				return guildSimpleInfo.getName();
			}
		}
		return "";
	}

	public String getPlayerName() {
		return data.getName();
	}
}