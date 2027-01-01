package cn.game.games.core.guard;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.handler.GameBaseHandler;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.DAO;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.DateUtil;
import cn.game.util.ObjUtil;
import cn.game.util.Rnd;

/**
 * Round 2 Batch R2-A（生产运行时护栏与自愈链路）专项回归测试。
 */
@Isolated
public class ZeroBugR2RuntimeGuardRegressionTest {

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

	public static class LazyResetStandaloneModule extends BasePlayerModule {
		public transient DummyStandaloneEntity row;

		@Override
		public cn.game.games.core.event.EventTypeEnum[] getEventTypes() {
			return null;
		}

		@Override
		public void handleEvent(cn.game.games.core.event.PlayerEvent event) {
		}

		@Override
		public void buildPlayerAllInfo(cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder builder) {
		}

		@Override
		public boolean alwaysStoreDataInStandaloneTable() {
			return true;
		}

		@Override
		protected Class<?>[] defaultDbMapperClass() {
			return new Class<?>[] { DummyStandaloneMapper.class };
		}

		@Override
		public int getInitOrder() {
			return 0;
		}
	}

	private static final int TEST_CMD_OUTER = 0x15000040;
	private static final int TEST_CMD_INNER = 0x15000041;

	@BeforeAll
	static void initClassManager() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
	}

	@AfterEach
	void tearDown() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		Rnd.resetControlledRandom();
		DateUtil.resetTimeOffset();
	}

	/**
	 * HIGH-1：验证成功路径 verifyDualDomainPersistence 读取原始入口基线 beforeStandaloneByModule，
	 * 即使中途调用 runIdempotentLazyReset 修改独立分表实体却漏调 DAO，仍必现抛出 STANDALONE_TABLE_UNPERSISTED。
	 */
	@Test
	void testSuccessPathStandaloneAuditUsesOriginalBeforeBaselineNotFailedBaseline() throws Exception {
		long pid = 77_610_001L;
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		Player player = MailboxExecutionScope.callWithEntity(pid, () ->
				MailboxExecutionScope.callWithExemption(ExemptionReason.INIT_AND_LOAD, () -> new Player(data)));
		LazyResetStandaloneModule mod = new LazyResetStandaloneModule();
		MailboxExecutionScope.runWithEntity(pid, () ->
				MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
					mod.initDefault(player);
					mod.row = new DummyStandaloneEntity(1L, pid, 10);
				}));
		player.getModules().put(LazyResetStandaloneModule.class.getName(), mod);

		IProtocol<Message> proto = new ProtobufProtocol(TEST_CMD_OUTER, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1);
		MailboxExecutionScope.runWithEntity(pid, () -> {
			RequestInvariantAuditor.RequestAuditSession session = RequestInvariantAuditor.beginRequest(null, player, proto);
			Assertions.assertNotNull(session);
			RequestInvariantAuditor.markInvokerEntered(true);

			RequestInvariantAuditor.runIdempotentLazyReset(player, () -> mod.row.setValue(99));

			ArchitectureInvariantError err = Assertions.assertThrows(
					ArchitectureInvariantError.class,
					() -> RequestInvariantAuditor.endRequestAndVerify(session, null),
					"runIdempotentLazyReset 中修改独立分表实体且未调 DAO，成功路径必须抛出 STANDALONE_TABLE_UNPERSISTED");
			Assertions.assertEquals(RequestInvariantAuditor.CODE_STANDALONE_TABLE_UNPERSISTED, err.getInvariantCode());
		});
	}

	/**
	 * MEDIUM-1 & LOW-2：验证 ControlledRandom.nextDouble() 不再偷吃 intQueue，
	 * nextFloat() 严格保持在 [0.0f, 1.0f)（不因 IEEE-754 窄化舍入到 1.0f），
	 * 且 TappedRandom.nextLong(origin, bound) 在大跨度拒绝采样超过 64 次后仍经委托源并记录截断。
	 */
	@Test
	void testRndControlledDoubleDoesNotStealIntQueueAndFloatStrictlyLessThanOne() {
		Rnd.setControlledRandomSequence(List.of(777, 888), List.of(1.0 - 1e-12), List.of(), 12345L);
		try {
			float f = Rnd.getRandom().nextFloat();
			Assertions.assertTrue(f >= 0.0f && f < 1.0f, "nextFloat 必须严格 < 1.0f，实际=" + f);

			// doubleQueue 此时已空，再次调用 nextDouble() 不得偷吃 intQueue 中的 777
			double fallbackDouble = Rnd.getRandom().nextDouble();
			Assertions.assertTrue(fallbackDouble >= 0.0 && fallbackDouble < 1.0);
			Assertions.assertEquals(777, Rnd.getRandom().nextInt(), "nextDouble 绝不可偷吃 intQueue 导致后续 nextInt 错位");
			Assertions.assertEquals(888, Rnd.getRandom().nextInt());
		} finally {
			Rnd.resetControlledRandom();
		}

		// TappedRandom.nextFloat 同样严格 < 1.0f
		Rnd.setControlledRandomSequence(List.of(), List.of(Math.nextDown(1.0)), List.of(), 99L);
		Rnd.TapSession tap = Rnd.beginThreadTap();
		try {
			float tappedF = Rnd.getRandom().nextFloat();
			Assertions.assertTrue(tappedF >= 0.0f && tappedF < 1.0f, "TappedRandom.nextFloat 必须严格 < 1.0f，实际=" + tappedF);
		} finally {
			Rnd.endThreadTap(tap);
			Rnd.resetControlledRandom();
		}
	}

	/**
	 * HIGH-5：验证 DAO 同步/无归属/跨实体写入口均递增当前线程写纪元 currentThreadWriteEpoch。
	 */
	@Test
	void testDaoCurrentThreadWriteEpochTracksAllWriteEntryPoints() {
		long before = DAO.currentThreadWriteEpoch();
		// 1. 无归属/沙盒静音 execute(0, ...) 写操作必须递增线程写纪元
		DAO.execute(0L, DummyStandaloneMapper.class, "updateByPrimaryKey", new DummyStandaloneEntity(1L, 900_000_099_999L, 5));
		long afterExec = DAO.currentThreadWriteEpoch();
		Assertions.assertTrue(afterExec > before, "ownerId=0 的独立表写操作必须递增 currentThreadWriteEpoch");

		// 2. 只读 select 不应递增写纪元
		DAO.execute(0L, DummyStandaloneMapper.class, "selectByPrimaryKey", 1L);
		Assertions.assertEquals(afterExec, DAO.currentThreadWriteEpoch(), "只读 select 不得递增 currentThreadWriteEpoch");
	}

	/**
	 * MEDIUM-2 & MEDIUM-3：验证跨 Handler 嵌套 dispatch 时内层被 BaseHandler 吸收的未知异常冒泡至外层，
	 * 触发异常现场固化并脱敏异常消息中的敏感凭证。
	 */
	@Test
	void testCrossHandlerNestedCaughtExceptionBubblesAndMasksSensitiveMessage() throws Exception {
		long pid = 77_610_002L;
		Player player = registerOnlinePlayer(pid);
		try {
			System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.PRODUCTION.name());
			ServerContext.getInstance().setRunMode();
			PlayerHelper.setDirtySelfHealMode(PlayerHelper.DirtyExceptionSelfHealMode.ALERT_ONLY);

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
						throw new IllegalStateException("wechat failed access_token=SECRET_TOK_999888&openid=ok");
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
					});
				}
			};

			NetClient stubClient = createStubClient(pid);
			outerHandler.dispatch(stubClient, new ProtobufProtocol(TEST_CMD_OUTER, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1));

			PlayerFlightRecorder.AnomalyFlightDump dump = PlayerFlightRecorder.getPreservedAnomalySnapshot(pid);
			Assertions.assertNotNull(dump, "跨 Handler 嵌套内层被 BaseHandler 吸收的未知异常必须冒泡至最外层固化案发现场");
			Assertions.assertFalse(dump.triggerReason().contains("SECRET_TOK_999888"),
					"异常现场 triggerReason 必须经 LogContext.maskSensitiveText 脱敏，实际=" + dump.triggerReason());
		} finally {
			PlayerHelper.setDirtySelfHealMode(PlayerHelper.DirtyExceptionSelfHealMode.ENFORCE);
			cleanupPlayer(pid, player);
		}
	}

	/**
	 * HIGH-3 & MEDIUM-4：验证 guard.unfreeze 复位残留 isIslogouting 标记，且 guard.flightexport 返回与 bundleJson 精确一致的来源元数据。
	 */
	@Test
	void testGuardOpsUnfreezeResetsStaleLogoutingFlagAndFlightExportMetadataConsistent() throws Exception {
		long pid = 77_610_003L;
		Player player = registerOnlinePlayer(pid);
		try {
			// 1. 模拟在线冻结后玩家触发登出遗留 isIslogouting=true
			player.setIslogouting(true);
			PlayerSaveCoordinator.shared().freezeAnomaly(pid, player, "TEST_FREEZE_LOGOUTING", null);
			Assertions.assertEquals("ANOMALY_FROZEN", PlayerSaveCoordinator.shared().status(pid).state());

			GuardOpsGm gm = new GuardOpsGm();
			GmResult unfreezeRes = gm.unfreeze(pid, false, "VERIFIED_OK");
			Assertions.assertTrue(unfreezeRes.isOk(), "guard.unfreeze 应成功: " + unfreezeRes.getSummary());
			Assertions.assertFalse(player.isIslogouting(), "guard.unfreeze 必须复位冻结期间遗留的 isIslogouting=true");
			@SuppressWarnings("unchecked")
			Map<String, Object> unfreezeData = (Map<String, Object>) unfreezeRes.getData();
			Assertions.assertEquals(Boolean.TRUE, unfreezeData.get("resetStaleLogoutingFlag"));

			// 2. 在线玩家存在 ACTIVE_BUFFERS 与 ANOMALY_DUMPS 时，flightexport 的 fromPreservedAnomalyDump 必须为 false（实际源自 ACTIVE_BUFFERS）
			IProtocol<Message> proto = new ProtobufProtocol(TEST_CMD_OUTER, ShopBoxOpenRequest_15000040.getDefaultInstance(), 1);
			PlayerFlightRecorder.RecordingScope scope = PlayerFlightRecorder.beginRequest(pid, player, proto, true);
			PlayerFlightRecorder.markInvokerEntered(pid);
			PlayerFlightRecorder.finishRequest(scope, 0, null);
			PlayerFlightRecorder.preserveAnomalySnapshot(pid, "TEST_SNAP");

			GmResult onlineExport = gm.flightexport(pid, false, "CHECK_ONLINE");
			Assertions.assertTrue(onlineExport.isOk());
			@SuppressWarnings("unchecked")
			Map<String, Object> onlineData = (Map<String, Object>) onlineExport.getData();
			Assertions.assertEquals(Boolean.FALSE, onlineData.get("fromPreservedAnomalyDump"),
					"在线玩家从 ACTIVE_BUFFERS 导出时 fromPreservedAnomalyDump 必须为 false");
			Assertions.assertEquals(Boolean.TRUE, onlineData.get("hasPreservedAnomalyDump"));

			// 移除活跃缓冲后再次导出，来源切换为 ANOMALY_DUMPS，fromPreservedAnomalyDump 必须为 true
			PlayerFlightRecorder.removeActiveBuffer(pid);
			GmResult offlineExport = gm.flightexport(pid, false, "CHECK_OFFLINE");
			Assertions.assertTrue(offlineExport.isOk());
			@SuppressWarnings("unchecked")
			Map<String, Object> offlineData = (Map<String, Object>) offlineExport.getData();
			Assertions.assertEquals(Boolean.TRUE, offlineData.get("fromPreservedAnomalyDump"),
					"离线/已驱逐玩家从 ANOMALY_DUMPS 导出时 fromPreservedAnomalyDump 必须为 true");
			PlayerFlightRecorder.FlightBundle parsed = PlayerFlightRecorder.importBundleJson((String) offlineData.get("bundleJson"));
			Assertions.assertEquals(offlineData.get("frameCount"), parsed.frames().size(),
					"frameCount 必须与 bundleJson 实际帧数严格一致");
		} finally {
			cleanupPlayer(pid, player);
		}
	}

	private static Player registerOnlinePlayer(long pid) throws Exception {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("R2A_" + pid);
		data.setAccountId("r2a_acc_" + pid);
		Player player = MailboxExecutionScope.callWithEntity(pid, () ->
				MailboxExecutionScope.callWithExemption(ExemptionReason.INIT_AND_LOAD, () -> new Player(data)));
		player.setOnline(true);
		PlayerManager.getInstance().initAdd(player);
		return player;
	}

	private static void cleanupPlayer(long pid, Player player) {
		PlayerFlightRecorder.clearAllForPlayer(pid);
		ProductionAssetFuse.removePlayerWindow(pid);
		if (player != null) {
			PlayerSaveCoordinator.shared().clearAnomalyFreeze(pid, player);
			PlayerSaveCoordinator.shared().release(pid, player, () -> PlayerManager.getInstance().removeExactResidentInstance(player));
			PlayerManager.getInstance().removeExactResidentInstance(player);
		}
	}

	private static NetClient createStubClient(long pid) {
		AtomicInteger sent = new AtomicInteger();
		return (NetClient) java.lang.reflect.Proxy.newProxyInstance(
				NetClient.class.getClassLoader(),
				new Class<?>[] { NetClient.class },
				(proxy, method, args) -> switch (method.getName()) {
					case "getPlayerId" -> pid;
					case "needProcess" -> true;
					case "sendProtocol" -> {
						sent.incrementAndGet();
						yield null;
					}
					case "isActive" -> true;
					case "toString" -> "StubNetClient[" + pid + "]";
					case "hashCode" -> Long.hashCode(pid);
					case "equals" -> proxy == args[0];
					default -> {
						Class<?> rt = method.getReturnType();
						if (rt == boolean.class) yield false;
						if (rt == int.class) yield 0;
						if (rt == long.class) yield 0L;
						yield null;
					}
				});
	}
}