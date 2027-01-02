package cn.game.games.core.guard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.event.PlayerEventHandler;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.award.RewardHelper;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.BaseMsg.AssetInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.DateUtil;
import cn.game.util.ObjUtil;
import cn.game.util.Rnd;
import io.vertx.core.Future;

/**
 * Round 3 Batch A（Domain 1 运行期护栏、冻结登出/解冻、RBAC 与核心助手）专项回归测试。
 */
@Isolated
public class ZeroBugR3RuntimeGuardRegressionTest {

	public interface DummyStandaloneMapper {
		int updateByPrimaryKey(Object entity);
	}

	public static class DummyStandaloneEntity implements DbEntity {
		private long id;
		private long playerId;
		private int value;

		public DummyStandaloneEntity() {}

		public DummyStandaloneEntity(long id, long playerId, int value) {
			this.id = id;
			this.playerId = playerId;
			this.value = value;
		}

		@Override
		public Object primaryKey() {
			return id;
		}

		@Override
		public Class<?> getMapperClass() {
			return DummyStandaloneMapper.class;
		}

		@Override
		public long ownerId() {
			return playerId;
		}

		public int getValue() {
			return value;
		}

		public void setValue(int value) {
			this.value = value;
		}
	}

	public static class DummyStandaloneResetModule extends BasePlayerModule {
		public transient DummyStandaloneEntity row;

		@Override
		public EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(PlayerEvent event) {}

		@Override
		public boolean alwaysStoreDataInStandaloneTable() {
			return true;
		}

		@Override
		protected Class<?>[] defaultDbMapperClass() {
			return new Class<?>[] { DummyStandaloneMapper.class };
		}

		@Override
		public void buildPlayerAllInfo(cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder builder) {}

		@Override
		public int getInitOrder() {
			return 0;
		}
	}

	private static Player createMinimalPlayer(long playerId) throws Exception {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(playerId);
		data.setUid(playerId);
		data.setName("r3_guard_" + playerId);
		data.setAccountId("r3_acc_" + playerId);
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
		ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
		ProductionAssetFuse.removeCustomThreshold(Asset.diamond.ID);
		Rnd.resetControlledRandom();
		DateUtil.resetTimeOffset();
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		System.clearProperty(GmSecurityPolicy.PROP_REQUIRE_AUTH);
	}

	@Test
	void testD1High01DerivedResourcesVsEventListenerAddResourcesAndFuseRethrow() throws Exception {
		long pid = 999_310_001L;
		Player player = createMinimalPlayer(pid);
		PlayerEventHandler listener = new PlayerEventHandler() {
			@Override
			public EventTypeEnum[] getEventTypes() {
				return new EventTypeEnum[] { EventTypeEnum.GetItem };
			}

			@Override
			public void handleEvent(PlayerEvent event) {
				int itemId = event.getIntParameter(0);
				if (itemId == Asset.gold.ID) {
					// 模拟升级或 GetItem 监听内独立发放额外奖励（含 notify=true）
					PlayerHelper.addResources(player, Asset.diamond.ID, 3, OpType.PlayerLevelUp, true);
				}
			}
		};
		try {
			player.registerEventHandler(listener);
			ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
			ProductionAssetFuse.configureThreshold(Asset.diamond.ID, 5L, 5L);

			IProtocol<Message> proto = new ProtobufProtocol(0x15000040, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1);
			MailboxExecutionScope.runWithEntity(pid, () -> {
				RequestInvariantAuditor.RequestAuditSession session = RequestInvariantAuditor.beginRequest(null, player, proto);
				Assertions.assertNotNull(session);
				RequestInvariantAuditor.markInvokerEntered(true);
				try {
					PlayerHelper.addResources(player, Asset.gold.ID, 10, OpType.None, false);
					// 验证 AssetFuseTrippedException 原样抛出，不被包装成 IllegalArgumentException
					Assertions.assertThrows(
							ProductionAssetFuse.AssetFuseTrippedException.class,
							() -> PlayerHelper.addResources(player, Asset.diamond.ID, 10, OpType.None, false),
							"AssetFuseTrippedException must propagate directly without IllegalArgumentException wrapping");
				} finally {
					// Listener 发出的 RewardPush_55000501 必须已在 totalCreditedLedger 记账，不应误报 REWARD_RESPONSE_EXCEEDS_LEDGER
					RequestInvariantAuditor.endRequestAndVerify(session, null);
				}
			});
		} finally {
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, player);
			ProductionAssetFuse.removePlayerWindow(pid);
			PlayerFlightRecorder.removeActiveBuffer(pid);
		}
	}

	@Test
	void testD1High02FrozenStrictEvictionLogoutFailsWhileSoftTimeoutSucceeds() throws Exception {
		long pid = 999_310_002L;
		Player player = createMinimalPlayer(pid);
		PlayerManager.getInstance().initAdd(player);
		PlayerSaveCoordinator.shared().freezeAnomaly(pid, player, "TEST_FROZEN_LOGOUT", null);
		try {
			Future<?> soft = GameClientManager.getInstance().logout(pid, LogoutType.Timeout);
			Assertions.assertTrue(soft.succeeded(), "Soft Timeout logout on frozen player remains disconnect-only succeededFuture");
			Assertions.assertFalse(player.isIslogouting(), "Frozen logout must not set isIslogouting=true");
			Assertions.assertSame(player, PlayerManager.getInstance().getPlayer(pid), "Frozen resident must stay retained");

			for (LogoutType strictType : new LogoutType[] { LogoutType.LoginOtherServer, LogoutType.GMKick, LogoutType.ServerClose }) {
				Future<?> strict = GameClientManager.getInstance().logout(pid, strictType);
				Assertions.assertTrue(strict.failed(),
						"Strict eviction logout " + strictType + " on frozen player must fail instead of returning false success");
				Assertions.assertInstanceOf(PlayerSaveCoordinator.SaveFailure.class, strict.cause());
				Assertions.assertFalse(player.isIslogouting());
			}
		} finally {
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, player);
			PlayerSaveCoordinator.shared().release(pid, player, () -> PlayerManager.getInstance().removeExactResidentInstance(player));
			PlayerManager.getInstance().removeExactResidentInstance(player);
		}
	}

	@Test
	void testD1High04FailedRequestStandaloneLazyResetUsesFailedBaseline() throws Exception {
		long pid = 999_310_004L;
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		Player player = MailboxExecutionScope.callWithEntity(pid, () ->
				MailboxExecutionScope.callWithExemption(ExemptionReason.INIT_AND_LOAD, () -> new Player(data)));
		DummyStandaloneResetModule mod = new DummyStandaloneResetModule();
		MailboxExecutionScope.runWithEntity(pid, () ->
				MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
					mod.initDefault(player);
					mod.row = new DummyStandaloneEntity(1L, pid, 10);
				}));
		player.getModules().put(DummyStandaloneResetModule.class.getName(), mod);

		IProtocol<Message> proto = new ProtobufProtocol(0x15000040, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1);
		MailboxExecutionScope.runWithEntity(pid, () -> {
			RequestInvariantAuditor.RequestAuditSession session = RequestInvariantAuditor.beginRequest(null, player, proto);
			Assertions.assertNotNull(session);
			RequestInvariantAuditor.markInvokerEntered(true);
			// 合法跨天懒重置更新独立表内存字段后，请求返回业务错误码不应误报 FAILED_REQUEST_PARTIAL_MUTATION
			RequestInvariantAuditor.runIdempotentLazyReset(player, () -> mod.row.setValue(20));
			Assertions.assertDoesNotThrow(() ->
					RequestInvariantAuditor.endRequestAndVerify(session, new LogicException(10001)),
					"Standalone memory updated inside runIdempotentLazyReset must not falsely trigger FAILED_REQUEST_PARTIAL_MUTATION");
		});
	}

	@Test
	void testD1Medium02GmWebParserAlignmentAndProductionFailClosedRbac() {
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested("guard.flightexport", null,
						Map.of("targetPlayerId", 10001L, "includeModules", "1")),
				"JSON args includeModules='1' must be recognized as true");
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested("guard.flightexport", null,
						Map.of("targetPlayerId", 10001L, "includeModules", 1)),
				"JSON args includeModules=1 must be recognized as true");
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested(null,
						"guard.flightexport targetPlayerId=10001 true", null),
				"Mixed named targetPlayerId + positional true must bind to includeModules");
		Assertions.assertTrue(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested(null,
						"guard.flightexport 10001 includeModules=false includeModules=true", null),
				"Duplicate named includeModules must honor last-wins matching GmDispatcher");
		Assertions.assertFalse(
				GmWebConsoleServer.isFlightExportIncludeModulesRequested(null,
						"guard.flightexport 10001 includeModules=true includeModules=false", null),
				"Duplicate named includeModules last-wins false must return false");

		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
		ServerContext.getInstance().setRunMode();
		OpsRepairService.clearAuthenticatedRole();
		GuardOpsGm gm = new GuardOpsGm();
		Assertions.assertFalse(gm.fusemode("OFF").isOk(), "guard.fusemode must fail-closed in PRODUCTION when callerRole is null");
		Assertions.assertFalse(gm.evictmode("OFF").isOk(), "guard.evictmode must fail-closed in PRODUCTION when callerRole is null");
		Assertions.assertFalse(gm.forceevict(10001L, "test").isOk(), "guard.forceevict must fail-closed in PRODUCTION when callerRole is null");
		Assertions.assertFalse(gm.flightexport(10001L, true, "test").isOk(),
				"guard.flightexport includeModules=true must fail-closed in PRODUCTION when callerRole is null");

		System.setProperty(GmSecurityPolicy.PROP_REQUIRE_AUTH, "false");
		Assertions.assertTrue(GmSecurityPolicy.isRequireAuth(),
				"GmSecurityPolicy.isRequireAuth() must remain true in PRODUCTION even when gm.http.requireAuth=false");

		OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
		Assertions.assertTrue(gm.fusemode("FREEZE_AND_ALERT").isOk());
	}

	@Test
	void testD1Medium05EvictionBeforeRemoveCleanupThrowStillReturnsEvicted() {
		long pid = 999_310_005L;
		Object owner = new Object();
		PlayerSaveCoordinator coordinator = PlayerSaveCoordinator.shared();
		coordinator.register(pid, owner, () -> {});
		coordinator.freezeAnomaly(pid, owner, "TEST_CLEANUP_THROW", null);
		AtomicBoolean removed = new AtomicBoolean(false);
		boolean evicted = coordinator.forceEvictFrozenAnomaly(
				pid,
				owner,
				"OPS_TEST",
				() -> {
					throw new IllegalStateException("simulated cleanup failure");
				},
				() -> {
					removed.set(true);
					return true;
				});
		Assertions.assertTrue(removed.get(), "Phase 3 removeAction must still run when beforeRemoveCleanup throws");
		Assertions.assertTrue(evicted, "forceEvictFrozenAnomaly must still return true so callers release Redis route lock");

		long pid2 = 999_310_006L;
		Object owner2 = new Object();
		coordinator.register(pid2, owner2, () -> {});
		AtomicBoolean removed2 = new AtomicBoolean(false);
		PlayerSaveCoordinator.UnexpectedFailureDisposition disp = coordinator.handleUnexpectedRequestFailure(
				pid2,
				owner2,
				true,
				-1L,
				new RuntimeException("boom"),
				() -> {
					throw new IllegalStateException("simulated cleanup failure 2");
				},
				() -> {
					removed2.set(true);
					return true;
				});
		Assertions.assertTrue(removed2.get());
		Assertions.assertEquals(PlayerSaveCoordinator.UnexpectedFailureDisposition.EVICTED_CLEAN_ROLLBACK, disp);
	}

	@Test
	void testD1Medium06AndLow01RndNaNFloatWeightAndRewardOverflowClamping() {
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> Rnd.setControlledRandomSequence(null, List.of(Double.NaN), null),
				"Double.NaN must be rejected by Rnd.setControlledRandomSequence");

		float[] fractionalWeights = new float[] { 0.2f, 0.3f, 0.5f };
		for (int i = 0; i < 50; i++) {
			int idx = Rnd.randomIndex(fractionalWeights);
			Assertions.assertTrue(idx >= 0 && idx < fractionalWeights.length,
					"Rnd.randomIndex(float[]) with fractional weights must return valid index, got " + idx);
		}

		List<RewardInfo> list = new ArrayList<>();
		list.add(RewardInfo.newBuilder()
				.setItem(ItemInfo.newBuilder().setId(200001).setCount(1_500_000_000).build())
				.build());
		list.add(RewardInfo.newBuilder()
				.setItem(ItemInfo.newBuilder().setId(200001).setCount(1_500_000_000).build())
				.build());
		list.add(RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(100001).setCount(Long.MAX_VALUE - 5).build())
				.build());
		list.add(RewardInfo.newBuilder()
				.setAsset(AssetInfo.newBuilder().setId(100001).setCount(100L).build())
				.build());
		RewardHelper.mergeRewards(list);
		for (RewardInfo r : list) {
			if (r.hasItem()) {
				Assertions.assertEquals(Integer.MAX_VALUE, r.getItem().getCount(),
						"Merged item count must saturate at Integer.MAX_VALUE instead of wrapping negative");
			} else if (r.hasAsset()) {
				Assertions.assertEquals(Long.MAX_VALUE, r.getAsset().getCount(),
						"Merged asset count must saturate at Long.MAX_VALUE instead of wrapping negative");
			}
		}
	}
}
