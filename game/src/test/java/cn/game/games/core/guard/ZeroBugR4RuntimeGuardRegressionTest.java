package cn.game.games.core.guard;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.entity.Item;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.develop.hero.HeroModule;
import cn.game.games.net.game.module.develop.hero.skin.HeroSkinModule;
import cn.game.games.net.game.module.player.headportrait.HeadPortraitModule;
import cn.game.protocol.generated.config.DayCardConfig;
import cn.game.protocol.generated.config.HeadPortraitConfig;
import cn.game.protocol.generated.config.HeroSkinConfig;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.DayCardManager;
import cn.game.protocol.generated.manager.HeadPortraitManager;
import cn.game.protocol.generated.manager.HeroSkinManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.DateUtil;
import cn.game.util.ObjUtil;
import io.vertx.core.Future;

/**
 * Round 4 Batch 2（Domain 1 运行期护栏、冻结登出竞态、资产派生与溢出、GM/运维修数与 DateUtil）专项回归测试。
 */
@Isolated
public class ZeroBugR4RuntimeGuardRegressionTest {

	private static final int TEST_CMD_OUTER = 0x1500F401;
	private static final int TEST_CMD_INNER = 0x1500F402;

	private static Player createMinimalPlayer(long playerId) throws Exception {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(playerId);
		data.setUid(playerId);
		data.setName("r4_guard_" + playerId);
		data.setAccountId("r4_acc_" + playerId);
		Player player = MailboxExecutionScope.callWithEntity(playerId, () ->
				MailboxExecutionScope.callWithExemption(ExemptionReason.INIT_AND_LOAD, () -> new Player(data)));
		VirtualGameClient client = new VirtualGameClient(playerId);
		MailboxExecutionScope.runWithEntity(playerId, () ->
				MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> player.setGameClient(client)));
		return player;
	}

	@BeforeAll
	static void initRuntime() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		ManagerHelper.init();
	}

	@AfterEach
	void tearDown() {
		OpsRepairService.clearAuthenticatedRole();
		OpsRepairService.clearAuthenticatedOperator();
		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
		ProductionAssetFuse.removeCustomThreshold(Asset.diamond.ID);
		PlayerHelper.setDirtySelfHealMode(PlayerHelper.DirtyExceptionSelfHealMode.ENFORCE);
	}

	@Test
	void testD1High01FrozenLogoutRaceResetsLogoutingAndStrictEvictionFails() throws Exception {
		long playerId = 940001L;
		Player player = createMinimalPlayer(playerId);
		PlayerManager.getInstance().initAdd(player);
		try {
			MailboxExecutionScope.runWithEntity(playerId, () -> {
				player.setOnline(true);
				player.setIslogouting(true);
				player.getData().setOfflineTime(12345L);
				player.getData().setGameTime(67);
			});
			PlayerSaveCoordinator.shared().freezeAnomaly(playerId, player, "R4_D1_HIGH_01_TEST", null);

			// 1. 严格驱逐路径（failIfFrozen=true）即使在异步投递前已被标记 isIslogouting=true，也必须复位并失败
			Future<Object> strictFuture = PlayerHelper.logout(playerId, 0L, null, true);
			Assertions.assertTrue(strictFuture.failed(), "严格驱逐冻结态登出必须返回失败 Future");
			Assertions.assertInstanceOf(PlayerSaveCoordinator.SaveFailure.class, strictFuture.cause());
			Assertions.assertFalse(player.isIslogouting(), "冻结态登出中止后必须复位残留的 isIslogouting=true");
			Assertions.assertEquals(12345L, player.getData().getOfflineTime(), "冻结态不得改写 offlineTime");
			Assertions.assertEquals(67, player.getData().getGameTime(), "冻结态不得改写 gameTime");
			Assertions.assertSame(player, PlayerManager.getInstance().getPlayer(playerId), "冻结态不得摘除驻留实例");

			// 2. 柔性登出路径（failIfFrozen=false）同样复位残留 isIslogouting 并返回成功
			MailboxExecutionScope.runWithEntity(playerId, () -> player.setIslogouting(true));
			Future<Object> softFuture = PlayerHelper.logout(playerId, 0L, null, false);
			Assertions.assertTrue(softFuture.succeeded(), "柔性冻结登出应仅断连并返回成功");
			Assertions.assertFalse(player.isIslogouting(), "柔性冻结登出也必须复位残留的 isIslogouting");

			// 3. GameClientManager 严格驱逐 GMKick 对冻结驻留玩家必须失败（且 OpsRepairService.performPostRepairKick 复用该路径）
			Future<?> gmKickFuture = GameClientManager.getInstance().logout(playerId, LogoutType.GMKick);
			Assertions.assertTrue(gmKickFuture.failed(), "GMKick 冻结驻留玩家必须返回失败 Future");
		} finally {
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(playerId, player);
			PlayerSaveCoordinator.shared().release(playerId, player, () -> PlayerManager.getInstance().removeExactResidentInstance(player));
			PlayerManager.getInstance().removeExactResidentInstance(player);
		}
	}

	@Test
	void testD1High02HeadPortraitAndHeroSkinAddRepeatedUseDerivedResourcesAndNullGuard() throws Exception {
		long playerId = 940002L;
		Player player = createMinimalPlayer(playerId);
		HeadPortraitModule hpModule = player.getModule(HeadPortraitModule.class);
		HeroSkinModule skinModule = player.getModule(HeroSkinModule.class);

		Collection<HeadPortraitConfig> hpConfigs = HeadPortraitManager.instance().list();
		Assertions.assertFalse(hpConfigs.isEmpty(), "测试环境应存在 HeadPortraitConfig 配表");
		HeadPortraitConfig hpCfg = null;
		int hpDecompCount = 0;
		for (HeadPortraitConfig candidate : hpConfigs) {
			Integer v = cn.game.protocol.generated.config.GlobalConst.AvatarDecomposition != null
					? cn.game.protocol.generated.config.GlobalConst.AvatarDecomposition.get(candidate.Quality)
					: null;
			if (v != null && v > 0) {
				hpCfg = candidate;
				hpDecompCount = v;
				break;
			}
		}
		Assertions.assertNotNull(hpCfg, "测试环境应存在配置了非零分解钻石数量的 HeadPortraitConfig");
		final HeadPortraitConfig finalHpCfg = hpCfg;
		final int finalHpDecompCount = hpDecompCount;

		Collection<HeroSkinConfig> skinConfigs = HeroSkinManager.instance().list();
		Assertions.assertFalse(skinConfigs.isEmpty(), "测试环境应存在 HeroSkinConfig 配表");
		HeroSkinConfig skinCfg = skinConfigs.iterator().next();

		try {
			// 正常重复分解走 addDerivedResources 且受 ProductionAssetFuse 监控（设置严格低于分解数量的阈值应拦截）
			long threshold = Math.max(1L, finalHpDecompCount - 1L);
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, threshold, threshold);
			ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
			MailboxExecutionScope.runWithEntity(playerId, () -> {
				Assertions.assertThrows(ProductionAssetFuse.AssetFuseTrippedException.class,
						() -> {
							hpModule.addRepeated(finalHpCfg.ID);
							if (finalHpDecompCount <= 1) {
								hpModule.addRepeated(finalHpCfg.ID);
							}
						},
						"HeadPortraitModule.addRepeated 必须经由 PlayerHelper.addDerivedResources 接受熔断校验");
			});
			ProductionAssetFuse.removeCustomThreshold(Asset.diamond.ID);
			ProductionAssetFuse.removePlayerWindow(playerId);
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(playerId, player);

			// 正常阈值下重复分解应加钻且不抛 NPE（所有模块读写均须在 MailboxExecutionScope 内）
			MailboxExecutionScope.runWithEntity(playerId, () -> {
				long beforeDiamond = player.getCurrencyModule().getCount(Asset.diamond.ID);
				Item hpResult = hpModule.addRepeated(finalHpCfg.ID);
				Item skinResult = skinModule.addRepeated(skinCfg.ID);
				long afterDiamond = player.getCurrencyModule().getCount(Asset.diamond.ID);
				Assertions.assertEquals(beforeDiamond + hpResult.getCount() + skinResult.getCount(), afterDiamond,
						"头像与皮肤重复分解应通过 addDerivedResources 准确增加对应钻石");
			});
		} finally {
			ProductionAssetFuse.removeCustomThreshold(Asset.diamond.ID);
			ProductionAssetFuse.removePlayerWindow(playerId);
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(playerId, player);
			PlayerFlightRecorder.removeActiveBuffer(playerId);
		}
	}

	@Test
	void testD1High03HeroModuleRefreshFreeDayHeroUsesSuperAddWithoutDuplicateConversion() throws Exception {
		long playerId = 940003L;
		Player player = createMinimalPlayer(playerId);
		HeroModule heroModule = player.getHeroModule();
		DayCardConfig dayCard = DayCardManager.instance().getNullable(1);
		if (dayCard == null) {
			dayCard = DayCardManager.instance().get(999);
		}
		Assertions.assertNotNull(dayCard, "应存在 DayCardConfig");
		Assertions.assertTrue(dayCard.Hero.length >= 3, "DayCardConfig 应至少配置 3 个日租英雄");

		java.lang.reflect.Field serverInfoField = cn.game.games.core.GameServerStatus.class.getDeclaredField("serverInfo");
		serverInfoField.setAccessible(true);
		Object prevServerInfo = serverInfoField.get(cn.game.games.core.GameServerStatus.getInstance());
		try {
			cn.game.core.base.ServerList dummyServer = new cn.game.core.base.ServerList();
			dummyServer.setServerOpenTime(DateUtil.getStringDate());
			serverInfoField.set(cn.game.games.core.GameServerStatus.getInstance(), dummyServer);

			// 预先让玩家拥有全部候选日租英雄，确保刷新日租卡 100% 命中已拥有英雄
			final DayCardConfig finalDayCard = dayCard;
			MailboxExecutionScope.runWithEntity(playerId, () -> {
				for (int heroConfigId : finalDayCard.Hero) {
					heroModule.add(heroConfigId, OpType.None);
				}
				int beforeSize = heroModule.list().size();
				// 不得抛 ClassCastException，且应新增 3 条免费日租英雄实例
				Assertions.assertDoesNotThrow(heroModule::refreshFreeDayHero,
						"已拥有英雄参与刷新免费日租卡时必须直接走 super.add，不得触发重复转碎片导致 ClassCastException");
				Assertions.assertEquals(3, heroModule.getFreeDayHeros().size(), "应成功添加 3 个免费日租英雄 ID");
				Assertions.assertEquals(beforeSize + 3, heroModule.list().size(), "应新增 3 个英雄实例");
			});
		} finally {
			serverInfoField.set(cn.game.games.core.GameServerStatus.getInstance(), prevServerInfo);
		}
	}

	@Test
	void testD1High04AndMed03OpsRepairOwnedRouteDeleteAndFatalInvariantRethrow() throws Exception {
		AtomicInteger ownedDeleteCalls = new AtomicInteger();
		AtomicInteger unconditionalDeleteCalls = new AtomicInteger();

		OpsRepairService service = new OpsRepairService() {
			@Override
			public boolean acquireOfflineLock(long playerId) {
				return true;
			}

			@Override
			public void releaseOfflineLock(long playerId) {}

			@Override
			protected boolean isOnlineInCurrentServer(long playerId) {
				return false;
			}

			@Override
			protected String resolveRemoteOnlineServerId(long playerId) {
				return null;
			}

			@Override
			protected Player loadOfflinePlayer(long playerId) {
				try {
					return createMinimalPlayer(playerId);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}

			@Override
			protected boolean clearOfflinePlayer(Player player) {
				return true;
			}

			@Override
			protected boolean clearUnpersistedOfflineTempDirty(long playerId, Player player) {
				return true;
			}

			@Override
			protected void deletePlayerServerIdRoute(long playerId) {
				unconditionalDeleteCalls.incrementAndGet();
			}

			@Override
			protected void deletePlayerServerIdRouteIfOwnedBySelf(long playerId) {
				ownedDeleteCalls.incrementAndGet();
			}
		};

		// 1. 清理离线临时玩家必须只调用按本服归属原子删除，不调用无条件删除
		Method cleanupMethod = OpsRepairService.class.getDeclaredMethod(
				"cleanupFailedOrDryRunOfflinePlayer", long.class, Player.class, boolean.class);
		cleanupMethod.setAccessible(true);
		cleanupMethod.invoke(service, 940004L, createMinimalPlayer(940004L), true);
		Assertions.assertEquals(1, ownedDeleteCalls.get(), "必须调用 deletePlayerServerIdRouteIfOwnedBySelf");
		Assertions.assertEquals(0, unconditionalDeleteCalls.get(), "不得调用无条件 deletePlayerServerIdRoute");

		// 2. executeOffline 遇到 ArchitectureInvariantError 与 VirtualMachineError 必须原样重抛
		OpsRepairService.RepairOperator invariantOp = new OpsRepairService.RepairOperator(
				"r4_inv_test", "test", List.of(), List.of(), true, List.of(),
				(p, params) -> {
					throw new ArchitectureInvariantError("R4_TEST_INVARIANT", p.getPlayerId(), "must rethrow");
				});
		Method executeOfflineMethod = OpsRepairService.class.getDeclaredMethod(
				"executeOffline",
				OpsRepairService.RepairOperator.class, long.class, Map.class, String.class,
				boolean.class, String.class, boolean.class, String.class,
				cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle.class);
		executeOfflineMethod.setAccessible(true);
		Throwable ex1 = Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
				() -> MailboxExecutionScope.callWithEntity(940005L, () ->
						executeOfflineMethod.invoke(service, invariantOp, 940005L, Map.of(), "test", true, "op", false, "t1", null)));
		Assertions.assertInstanceOf(ArchitectureInvariantError.class, ex1.getCause(),
				"executeOffline 不得吞没 ArchitectureInvariantError");

		OpsRepairService.RepairOperator vmeOp = new OpsRepairService.RepairOperator(
				"r4_vme_test", "test", List.of(), List.of(), true, List.of(),
				(p, params) -> {
					throw new OutOfMemoryError("R4_TEST_OOM");
				});
		Throwable ex2 = Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
				() -> MailboxExecutionScope.callWithEntity(940006L, () ->
						executeOfflineMethod.invoke(service, vmeOp, 940006L, Map.of(), "test", true, "op", false, "t2", null)));
		Assertions.assertInstanceOf(OutOfMemoryError.class, ex2.getCause(),
				"executeOffline 不得吞没 VirtualMachineError");
	}

	@Test
	void testD1Low02ClampPositiveLongMultiplyExactBoundary() throws Exception {
		Method clampMethod = PlayerHelper.class.getDeclaredMethod("clampPositiveLongMultiply", long.class, int.class);
		clampMethod.setAccessible(true);

		int exactHalf = Integer.MAX_VALUE / 2; // 1073741823 -> * 2 = 2147483646 (Integer.MAX_VALUE - 1)
		int resultExact = (int) clampMethod.invoke(null, (long) exactHalf, 2);
		Assertions.assertEquals(Integer.MAX_VALUE - 1, resultExact,
				"count == Integer.MAX_VALUE / multiple 时不应被提前钳位成 Integer.MAX_VALUE");

		int resultOverflow = (int) clampMethod.invoke(null, (long) exactHalf + 1L, 2);
		Assertions.assertEquals(Integer.MAX_VALUE, resultOverflow,
				"count > Integer.MAX_VALUE / multiple 时应饱和到 Integer.MAX_VALUE");

		// D1-HIGH-05: PlayerHelper.addReward(player, id, additionValue, opType) 百分比加成大倍率不得 int 溢出成负数
		RandomGivenConfig targetCfg = null;
		int targetAssetId = 0;
		for (RandomGivenConfig cfg : RandomGivenManager.instance().list()) {
			if (cfg != null && cfg.MustGiven != null && cfg.MustGiven.length == 1 && cfg.MustGiven[0].length == 2
					&& (cfg.RandomNumber == null || cfg.RandomNumber.length == 0)
					&& (cfg.FixedNumRandomDrop == null || cfg.FixedNumRandomDrop.length == 0)
					&& cfg.MustGiven[0][0] == Asset.gold.ID && cfg.MustGiven[0][1] > 0) {
				targetCfg = cfg;
				targetAssetId = cfg.MustGiven[0][0];
				break;
			}
		}
		if (targetCfg != null) {
			long playerId = 940009L;
			Player player = createMinimalPlayer(playerId);
			ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.OFF);
			final int cfgId = targetCfg.ID;
			final int assetId = targetAssetId;
			MailboxExecutionScope.runWithEntity(playerId, () -> {
				long before = player.getCurrencyModule().getCount(assetId);
				PlayerHelper.addReward(player, cfgId, Integer.MAX_VALUE, OpType.None);
				long after = player.getCurrencyModule().getCount(assetId);
				Assertions.assertTrue(after > before,
						"超大 additionValue 百分比加成必须饱和为正数，不得 int 溢出为负值导致扣币或丢奖励");
			});
		}
	}

	@Test
	void testD1Med01AndMed02GuardOpsUnfreezeRbacAndGmWebParserAlignment() throws Exception {
		// 1. GuardOpsGm.unfreeze 必须校验 REPAIR 及以上权限
		GuardOpsGm gm = new GuardOpsGm();
		OpsRepairService.setAuthenticatedRole(GmRole.READONLY);
		GmResult deniedViewer = gm.unfreeze(940007L, false, "test");
		Assertions.assertFalse(deniedViewer.isOk(), "READONLY 不得调用 guard.unfreeze");
		Assertions.assertEquals(ErrorMsgEnum.gm_not.ID, deniedViewer.getErrorCode());

		OpsRepairService.clearAuthenticatedRole();
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
		ServerContext.getInstance().setRunMode();
		Assertions.assertTrue(GmSecurityPolicy.currentRunMode().isProduction());
		GmResult deniedProdUnauth = gm.unfreeze(940007L, false, "test");
		Assertions.assertFalse(deniedProdUnauth.isOk(), "生产模式未认证调用不得执行 guard.unfreeze");
		Assertions.assertEquals(ErrorMsgEnum.gm_not.ID, deniedProdUnauth.getErrorCode());
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();

		// 2. GmWebConsoleServer.isFlightExportIncludeModulesRequested 精确大小写键优先于小写欺骗键
		Map<String, Object> spoofedArgs = new LinkedHashMap<>();
		spoofedArgs.put("includeModules", Boolean.TRUE);
		spoofedArgs.put("includemodules", Boolean.FALSE);
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested("guard.flightexport", null, spoofedArgs),
				"精确大小写 includeModules=true 必须优先于后置小写键 includemodules=false");

		// 3. 文本模式未知 k=v 不应被吞掉，而是与 GmDispatcher 一致作为位置参数
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested(
						null, "guard.flightexport targetPlayerId=10001 true", null),
				"targetPlayerId 按名绑定后剩余首位置参数 true 应识别为 includeModules=true");
		Assertions.assertFalse(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested(
						null, "guard.flightexport unknown=10001 false", null),
				"未知 k=v 作为位置参数 0 时，位置参数 1 为 false 应识别为 false");

		// 4. extractTargetRepairId 精确大小写键优先，且文本模式未知 k=v 作为首位置参数
		GmWebConsoleServer web = new GmWebConsoleServer();
		Method extractMethod = GmWebConsoleServer.class.getDeclaredMethod(
				"extractTargetRepairId", String.class, String.class, Map.class);
		extractMethod.setAccessible(true);

		Map<String, Object> repairArgs = new LinkedHashMap<>();
		repairArgs.put("repairId", "real_repair_id");
		repairArgs.put("repairid", "decoy_id");
		Assertions.assertEquals("real_repair_id",
				extractMethod.invoke(web, "ops.repair", null, repairArgs),
				"精确大小写 repairId 必须优先于后置小写键");
		Assertions.assertEquals("foo=bar",
				extractMethod.invoke(web, null, "ops.repair foo=bar 10001", null),
				"未知 k=v 必须与 GmDispatcher 一致保留为首位置参数");
	}

	@Test
	void testD1Low01AndLow03BubbledInnerAnomalyOverOuterLogicExceptionAndDateUtilOverflow() throws Exception {
		// 1. DateUtil.diffDays / diff 大跨度溢出保护 + changeDateByPeriod2 long 乘法防溢出
		int hugeDiffDays = DateUtil.diffDays(
				LocalDate.of(-5000000, 1, 1), LocalDate.of(5000000, 1, 1), ChronoUnit.DAYS);
		Assertions.assertEquals(Integer.MAX_VALUE, hugeDiffDays, "超大天数差必须饱和到 Integer.MAX_VALUE");

		int hugeDiffNanos = DateUtil.diff(
				LocalDateTime.of(2020, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 0), ChronoUnit.NANOS);
		Assertions.assertEquals(Integer.MAX_VALUE, hugeDiffNanos, "超大纳秒差必须饱和到 Integer.MAX_VALUE，不得截断为负值");

		Date shifted = new DateUtil().changeDateByPeriod2(new Date(0L), 86400, 30000);
		Assertions.assertEquals(86400L * 30000L * 1000L, shifted.getTime(),
				"changeDateByPeriod2 的 period * periodPass 必须先提升为 long，避免 int 乘法溢出");

		// 2. 嵌套 Handler 内层吸收未知运行时异常、外层抛出预期 LogicException 时，仍须固化案发现场快照
		long playerId = 940008L;
		Player player = createMinimalPlayer(playerId);
		PlayerManager.getInstance().initAdd(player);
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerHelper.setDirtySelfHealMode(PlayerHelper.DirtyExceptionSelfHealMode.ALERT_ONLY);

			AtomicBoolean innerExecuted = new AtomicBoolean(false);
			GameBaseHandler innerHandler = new GameBaseHandler() {
				{
					inititialize();
				}

				@Override
				protected int getModule() {
					return 0x15;
				}

				@Override
				public boolean checkExt(NetClient client, IProtocol<?> protocol) {
					return true;
				}

				@Override
				protected void inititialize() {
					putInvoker(TEST_CMD_INNER, (client, msg) -> {
						innerExecuted.set(true);
						throw new IllegalStateException("R4_INNER_UNEXPECTED_BOOM");
					});
				}
			};
			GameBaseHandler outerHandler = new GameBaseHandler() {
				{
					inititialize();
				}

				@Override
				protected int getModule() {
					return 0x15;
				}

				@Override
				public boolean checkExt(NetClient client, IProtocol<?> protocol) {
					return true;
				}

				@Override
				protected void inititialize() {
					putInvoker(TEST_CMD_OUTER, (client, msg) -> {
						innerHandler.dispatch(client, new ProtobufProtocol(TEST_CMD_INNER, ShopBoxOpenRequest_15000040.getDefaultInstance(), 2));
						throw new LogicException(ErrorMsgEnum.illegal_request.ID, "outer expected logic error");
					});
				}
			};

			VirtualGameClient client = (VirtualGameClient) player.getGameClient();
			outerHandler.dispatch(client, new ProtobufProtocol(TEST_CMD_OUTER, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1));
			Assertions.assertTrue(innerExecuted.get());
			Assertions.assertNotNull(PlayerFlightRecorder.getPreservedAnomalySnapshot(playerId),
					"外层抛出预期 LogicException 不得掩盖内层冒泡的未知运行时异常案发现场固化");
		} finally {
			PlayerHelper.setDirtySelfHealMode(PlayerHelper.DirtyExceptionSelfHealMode.ENFORCE);
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
			ServerContext.getInstance().setRunMode();
			PlayerFlightRecorder.removeActiveBuffer(playerId);
			PlayerManager.getInstance().removeExactResidentInstance(player);
		}
	}
}
