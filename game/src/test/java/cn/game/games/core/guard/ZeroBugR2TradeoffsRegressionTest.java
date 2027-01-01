package cn.game.games.core.guard;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.dst.DeterministicRandomStream;
import cn.game.games.core.dst.DeterministicRpcTransport;
import cn.game.games.core.dst.DeterministicScheduler;
import cn.game.games.core.dst.DeterministicSimClock;
import cn.game.games.core.dst.SimChaosPolicy;
import cn.game.games.core.dst.SimNode;
import cn.game.games.core.dst.SimTraceRecorder;
import cn.game.games.core.dst.SnapshotCompatCorpusVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationPolicy;
import cn.game.games.core.guard.cleanroom.CleanRoomIsolationVerifier;
import cn.game.games.core.guard.cleanroom.CleanRoomViolation;
import cn.game.games.core.guard.cleanroom.CleanRoomViolationKind;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.GmSecurityTier;
import cn.game.games.net.game.gm.command.GuardOpsGm;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.config.ItemConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.util.DateUtil;
import cn.game.util.ObjUtil;
import cn.game.util.ServerType;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import io.agentsop.zerobug.stateful.ActionKind;
import io.agentsop.zerobug.stateful.ActionOutcome;
import io.agentsop.zerobug.stateful.ShadowModel;
import io.agentsop.zerobug.stateful.StatefulActionFactory;
import io.agentsop.zerobug.stateful.StatefulPropertyReport;
import io.agentsop.zerobug.stateful.StatefulRunConfig;

/**
 * Round 2 清单 A（P1 宿主机 3 项 + P2 宿主机 5 项 + #13 Fail-Fast）定向回归测试。
 */
@Isolated
public class ZeroBugR2TradeoffsRegressionTest {

	public interface UnsupportedStageRpcService {
		CompletableFuture<String> queryAsync(long id);

		CompletionStage<Integer> countStage(long id);
	}

	private LongSupplier installedClock;

	@BeforeAll
	static void initRuntime() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		ManagerHelper.init();
	}

	@AfterEach
	void resetGlobalState() {
		OpsRepairService.clearAuthenticatedRole();
		OpsRepairService.clearAuthenticatedOperator();
		if (installedClock != null) {
			DateUtil.clearFixedClock(installedClock);
			installedClock = null;
		}
		ProductionAssetFuse.removeCustomThreshold(Asset.gold.ID);
		ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
	}

	/**
	 * P1-1：验证 GuardOpsGm RBAC 权限收敛（fusemode/evictmode/forceevict 仅限 ADMIN；
	 * unfreeze/fusethreshold 保留给 REPAIR/ADMIN；flightexport 传 includeModules=true 二次校验 REPAIR/ADMIN）。
	 */
	@Test
	void testGuardOpsRbacConvergenceAndFlightExportIncludeModulesSecondaryCheck() throws Exception {
		// 1. GmSecurityPolicy 静态策略矩阵
		for (String adminAction : List.of("guard.fusemode", "guard.evictmode", "guard.forceevict")) {
			Assertions.assertTrue(GmSecurityPolicy.isAdminOnlyAction(adminAction));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.READONLY, GmSecurityTier.OPS_REPAIR, adminAction));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.OPERATOR, GmSecurityTier.OPS_REPAIR, adminAction));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, adminAction));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.ADMIN, GmSecurityTier.OPS_REPAIR, adminAction));
		}
		for (String repairAction : List.of("guard.unfreeze", "guard.fusethreshold")) {
			Assertions.assertFalse(GmSecurityPolicy.isAdminOnlyAction(repairAction));
			Assertions.assertFalse(GmSecurityPolicy.isRoleAllowedForAction(GmRole.OPERATOR, GmSecurityTier.OPS_REPAIR, repairAction));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.REPAIR, GmSecurityTier.OPS_REPAIR, repairAction));
			Assertions.assertTrue(GmSecurityPolicy.isRoleAllowedForAction(GmRole.ADMIN, GmSecurityTier.OPS_REPAIR, repairAction));
		}

		// 2. GmWebConsoleServer 参数探测：JSON args / key=value 文本 / 位置参数均能识别 includeModules=true
		Assertions.assertFalse(GmWebConsoleServer.isFlightExportIncludeModulesRequested(
				"guard.flightexport", null, Map.of("targetPlayerId", 10001)));
		Assertions.assertTrue(GmWebConsoleServer.isFlightExportIncludeModulesRequested(
				"guard.flightexport", null, Map.of("targetPlayerId", 10001, "includeModules", true)));
		Assertions.assertTrue(GmWebConsoleServer.isFlightExportIncludeModulesRequested(
				null, "guard.flightexport targetPlayerId=10001 includeModules=true", null));
		Assertions.assertTrue(GmWebConsoleServer.isFlightExportIncludeModulesRequested(
				null, "guard.flightexport 10001 true", null));
		Assertions.assertFalse(GmWebConsoleServer.isFlightExportIncludeModulesRequested(
				null, "guard.flightexport 10001 false", null));

		// 3. GuardOpsGm 纵深防御：认证角色绑定后纵使绕过 HTTP 层也拦截越权调用
		GuardOpsGm gm = new GuardOpsGm();
		long pid = 77_620_001L;
		Player player = registerOnlinePlayer(pid);
		try {
			OpsRepairService.setAuthenticatedRole(GmRole.READONLY);
			GmResult safeExport = gm.flightexport(pid, false, "READONLY_SAFE");
			Assertions.assertTrue(safeExport.isOk(), "READONLY 导出 includeModules=false 应放行");
			GmResult deniedModulesExport = gm.flightexport(pid, true, "READONLY_MODULES");
			Assertions.assertFalse(deniedModulesExport.isOk(), "READONLY 导出 includeModules=true 必须拒绝");

			OpsRepairService.setAuthenticatedRole(GmRole.OPERATOR);
			Assertions.assertFalse(gm.flightexport(pid, true, "OP_MODULES").isOk(), "OPERATOR 导出 includeModules=true 必须拒绝");

			OpsRepairService.setAuthenticatedRole(GmRole.REPAIR);
			GmResult repairModulesExport = gm.flightexport(pid, true, "REPAIR_MODULES");
			Assertions.assertTrue(repairModulesExport.isOk(), "REPAIR 导出 includeModules=true 应放行: " + repairModulesExport.getSummary());
			Assertions.assertFalse(gm.fusemode("ALERT_ONLY").isOk(), "REPAIR 切换 guard.fusemode 必须拒绝");
			Assertions.assertFalse(gm.evictmode("ALERT_ONLY").isOk(), "REPAIR 切换 guard.evictmode 必须拒绝");
			Assertions.assertFalse(gm.forceevict(pid, "TEST").isOk(), "REPAIR 执行 guard.forceevict 必须拒绝");

			OpsRepairService.setAuthenticatedRole(GmRole.ADMIN);
			Assertions.assertTrue(gm.fusemode("ALERT_ONLY").isOk(), "ADMIN 切换 guard.fusemode 应放行");
		} finally {
			cleanupPlayer(pid, player);
		}
	}

	/**
	 * P1-2：验证冻结态（ANOMALY_FROZEN）玩家登出/超时仅断连、不置 isIslogouting、不改写 offlineTime/gameTime、不落盘；
	 * 待 guard.unfreeze 确认合法且无活跃连接时再补齐下线元数据。
	 */
	@Test
	void testFrozenPlayerLogoutDefersStateMutationAndUnfreezeAccumulatesOfflineMeta() throws Exception {
		long pid = 77_620_002L;
		long loginAt = 1_760_000_000_000L;
		AtomicLong nowMs = new AtomicLong(loginAt);
		installedClock = nowMs::get;
		DateUtil.setFixedClock(installedClock);
		Player player = registerOnlinePlayer(pid);
		try {
			player.getData().setOfflineTime(0L);
			player.getData().setGameTime(100);
			player.setLastGameTimeAccountedMs(loginAt);

			VirtualGameClient vClient = new VirtualGameClient(pid);
			player.setGameClient(vClient);
			GameClientManager.getInstance().addGameClientSession(vClient);
			GameClientManager.getInstance().addGameClientPlayer(vClient);

			PlayerSaveCoordinator.shared().freezeAnomaly(pid, player, "TEST_FROZEN_LOGOUT", null);
			Assertions.assertTrue(PlayerSaveCoordinator.shared().isAnomalyFrozen(pid));
			Assertions.assertTrue(PlayerSaveCoordinator.shared().isAnomalyOrPaymentFrozen(pid));

			// 推进时间 60 秒后触发超时登出
			nowMs.set(loginAt + 60_000L);
			GameClientManager.getInstance().logout(vClient, LogoutType.Timeout);

			Assertions.assertSame(player, PlayerManager.getInstance().getPlayer(pid), "冻结态登出不得驱逐或清理内存玩家");
			Assertions.assertNull(GameClientManager.getInstance().getGameClientByPlayer(pid), "冻结态登出应断开连接路由");
			Assertions.assertFalse(player.isOnline(), "冻结态登出应标记 online=false");
			Assertions.assertFalse(player.isIslogouting(), "冻结态登出不得置 isIslogouting=true");
			Assertions.assertEquals(0L, player.getData().getOfflineTime(), "冻结态登出不得改写 offlineTime");
			Assertions.assertEquals(100, player.getData().getGameTime(), "冻结态登出不得改写 gameTime");

			// 直调 PlayerHelper.logout 同样被冻结态兜底拦截且不改写下线元数据
			PlayerHelper.logout(pid, 0L, null);
			Assertions.assertEquals(0L, player.getData().getOfflineTime());
			Assertions.assertEquals(100, player.getData().getGameTime());

			// 运维核验无异常后调用 accumulateDisconnectedLogoutMeta（与 guard.unfreeze 断连补救一致），此时才补齐下线时间与在线时长
			PlayerHelper.accumulateDisconnectedLogoutMeta(player);
			Assertions.assertEquals(loginAt + 60_000L, player.getData().getOfflineTime());
			Assertions.assertEquals(160, player.getData().getGameTime());
		} finally {
			cleanupPlayer(pid, player);
		}
	}

	/**
	 * P1-3：验证 HostProtocolAndViewAdapter#sendProtocolConcurrentAcrossEntities 支持不同玩家真并发齐发（探测跨玩家共享实体 TOCTOU），
	 * 同时单玩家 sendProtocolConcurrent 仍保持严格串行。
	 */
	@Test
	void testHostProtocolAdapterCrossEntityConcurrentDispatchVsSingleEntitySerialized() throws Exception {
		long pidA = 900_000_091_001L;
		long pidB = 900_000_091_002L;
		Player playerA = registerOnlinePlayer(pidA);
		Player playerB = registerOnlinePlayer(pidB);
		try {
			playerA.setGameClient(new VirtualGameClient(pidA));
			playerB.setGameClient(new VirtualGameClient(pidB));

			CountDownLatch bothEntered = new CountDownLatch(2);
			AtomicBoolean overlapped = new AtomicBoolean(false);
			AtomicInteger inFlightSingle = new AtomicInteger(0);
			AtomicInteger maxInFlightSingle = new AtomicInteger(0);

			DispatcherImpl probeDispatcher = new DispatcherImpl() {
				@Override
				@SuppressWarnings("rawtypes")
				public void dispatch(cn.game.core.net.client.NetClient client, cn.game.core.net.protocol.IProtocol protocol) {
					if (client.getPlayerId() == pidA || client.getPlayerId() == pidB) {
						if (bothEntered.getCount() > 0) {
							bothEntered.countDown();
							try {
								if (bothEntered.await(3, TimeUnit.SECONDS)) {
									overlapped.set(true);
								}
							} catch (InterruptedException ie) {
								Thread.currentThread().interrupt();
							}
						} else {
							int cur = inFlightSingle.incrementAndGet();
							maxInFlightSingle.accumulateAndGet(cur, Math::max);
							try {
								Thread.sleep(15L);
							} catch (InterruptedException ie) {
								Thread.currentThread().interrupt();
							} finally {
								inFlightSingle.decrementAndGet();
							}
						}
					}
				}
			};

			HostProtocolAndViewAdapter<String> adapter = new HostProtocolAndViewAdapter<>(
					null,
					new HostActorScopeAdapter(),
					probeDispatcher,
					p -> PlayerAllInfo.getDefaultInstance(),
					(allInfo, spi) -> "ok",
					null,
					null);

			ShopBoxOpenRequest_15000040 req = ShopBoxOpenRequest_15000040.getDefaultInstance();
			List<ProtocolDispatchResult> crossResults = adapter.sendProtocolConcurrentAcrossEntities(
					List.of(pidA, pidB), PbProtocol.ShopBoxOpenRequest_15000040, req);
			Assertions.assertEquals(2, crossResults.size());
			Assertions.assertTrue(overlapped.get(), "不同 playerId 并发齐发必须真实并行交叠进入分发器");

			List<ProtocolDispatchResult> singleResults = adapter.sendProtocolConcurrent(
					pidA, PbProtocol.ShopBoxOpenRequest_15000040, req, 4);
			Assertions.assertEquals(4, singleResults.size());
			Assertions.assertEquals(1, maxInFlightSingle.get(), "单玩家并发齐发仍须受单实体锁保护保持严格串行");
		} finally {
			cleanupPlayer(pidA, playerA);
			cleanupPlayer(pidB, playerB);
		}
	}

	/**
	 * P2-5：验证 ItemModule Type 6/5 道具转化加币走 PlayerHelper.addResources 后受 ProductionAssetFuse 熔断监管，不再旁路逃逸。
	 */
	@Test
	void testItemModuleConvertedGoldTriggersProductionAssetFuse() throws Exception {
		ItemConfig patrolGoldItem = null;
		for (ItemConfig cfg : ItemManager.instance().list()) {
			if (cfg != null && cfg.ItemType == 6 && cfg.Para != null && cfg.Para.length > 0 && cfg.Para[0] > 0) {
				patrolGoldItem = cfg;
				break;
			}
		}
		Assertions.assertNotNull(patrolGoldItem, "正式配表应存在 ItemType=6 挂机金币道具");

		long pid = 77_620_005L;
		Player player = registerOnlinePlayer(pid);
		try {
			ProductionAssetFuse.setMode(ProductionAssetFuse.FuseMode.FREEZE_AND_ALERT);
			ProductionAssetFuse.configureThreshold(Asset.gold.ID, 1L, 1L);
			final int patrolItemId = patrolGoldItem.ID;
			Throwable thrown = Assertions.assertThrows(Throwable.class, () ->
					MailboxExecutionScope.runWithEntity(pid, () ->
							PlayerHelper.addResources(player, patrolItemId, 1, OpType.None, false)));
			Assertions.assertTrue(
					PlayerSaveCoordinator.shared().isAnomalyFrozen(pid)
							|| String.valueOf(thrown.getMessage()).contains("熔断")
							|| thrown.getClass().getSimpleName().contains("LogicException"),
					"通过 ItemModule Type=6 转化金币必须触发 ProductionAssetFuse，实际异常=" + thrown);
		} finally {
			cleanupPlayer(pid, player);
		}
	}

	/**
	 * P2-6：验证 CleanRoomIsolationVerifier 豁免合法 cache::lookup / DocumentBuilderFactory::newInstance 方法引用，
	 * 仍拦截 MethodHandles::lookup / Class::newInstance，且拦截空 try {} catch { fail(); } 空壳绕过。
	 */
	@Test
	void testCleanRoomMethodRefContextualExemptionAndEmptyTryCatchFailBlocked() {
		CleanRoomIsolationPolicy policy = CleanRoomIsolationPolicy.strictBlackbox(
				Set.of("cn.game.games.net.game.module.shop.ShopModule"),
				Set.of("cn.game.games.net.game.module.shop"));

		String validMethodRefsSrc = """
				package cn.game.demo;
				import java.util.function.Function;
				import java.util.function.Supplier;
				import javax.xml.parsers.DocumentBuilderFactory;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class ValidMethodRefTest {
					static class LocalCache {
						String lookup(String key) { return key; }
					}
					@Test
					void ok() {
						LocalCache cache = new LocalCache();
						Function<String, String> fn = cache::lookup;
						Supplier<DocumentBuilderFactory> factory = DocumentBuilderFactory::newInstance;
						Assertions.assertEquals("a", fn.apply("a"));
						Assertions.assertNotNull(factory.get());
					}
				}
				""";
		List<CleanRoomViolation> validViolations = CleanRoomIsolationVerifier.verifySource(
				"ValidMethodRefTest.java", validMethodRefsSrc, policy);
		Assertions.assertTrue(validViolations.isEmpty(),
				"合法 cache::lookup 与 DocumentBuilderFactory::newInstance 不应被误杀，实际违规=" + validViolations);

		String evilMethodRefsSrc = """
				package cn.game.demo;
				import java.lang.invoke.MethodHandles;
				import java.util.function.Supplier;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class EvilMethodRefTest {
					@Test
					void bad() {
						Supplier<Object> s = MethodHandles::lookup;
						Assertions.assertNotNull(s);
					}
				}
				""";
		List<CleanRoomViolation> evilMethodRefViolations = CleanRoomIsolationVerifier.verifySource(
				"EvilMethodRefTest.java", evilMethodRefsSrc, policy);
		Assertions.assertTrue(
				evilMethodRefViolations.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.REFLECTION_BACKDOOR),
				"MethodHandles::lookup 必须继续被 REFLECTION_BACKDOOR 拦截");

		String emptyTryCatchFailSrc = """
				package cn.game.demo;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class EmptyTryCatchFailTest {
					@Test
					void fake() {
						try {
							int x = 1;
						} catch (Exception e) {
							Assertions.fail("never reached");
						}
					}
				}
				""";
		List<CleanRoomViolation> emptyTryViolations = CleanRoomIsolationVerifier.verifySource(
				"EmptyTryCatchFailTest.java", emptyTryCatchFailSrc, policy);
		Assertions.assertTrue(
				emptyTryViolations.stream().anyMatch(v -> v.kind() == CleanRoomViolationKind.VACUOUS_TEST_NO_ASSERTION),
				"无真实调用的 try {} catch { fail(); } 必须被拦截为 VACUOUS_TEST_NO_ASSERTION");

		String realTryCatchFailSrc = """
				package cn.game.demo;
				import org.junit.jupiter.api.Assertions;
				import org.junit.jupiter.api.Test;
				public class RealTryCatchFailTest {
					private void invokeBusiness() {}
					@Test
					void ok() {
						try {
							invokeBusiness();
						} catch (Exception e) {
							Assertions.fail("unexpected", e);
						}
					}
				}
				""";
		List<CleanRoomViolation> realTryViolations = CleanRoomIsolationVerifier.verifySource(
				"RealTryCatchFailTest.java", realTryCatchFailSrc, policy);
		Assertions.assertTrue(realTryViolations.isEmpty(),
				"含真实业务调用的 try { invokeBusiness(); } catch { fail(); } 应放行，实际违规=" + realTryViolations);
	}

	/**
	 * P2-7：验证 PlayerStatefulTestBase.PlayerStatefulAction#replayOnSut 允许自定义 ActionOutcome payload 动作覆写重放。
	 */
	@Test
	void testStatefulPbtCustomReplayOnSutPreservesCustomPayload() {
		AtomicInteger replayHookCalls = new AtomicInteger(0);
		AtomicInteger verifiedPayloadCalls = new AtomicInteger(0);

		class MiniModel implements ShadowModel {
			@Override
			public Map<String, Object> snapshotState() {
				return Map.of("ok", true);
			}
		}

		class CustomReplaySuite extends PlayerStatefulTestBase<MiniModel> {
			@Override
			protected int targetModuleId() {
				return 0x15;
			}

			@Override
			protected long sandboxPlayerId() {
				return 900_000_092_007L;
			}

			@Override
			protected void prepareSandboxPlayer(PlayerStatefulContext sut) {
			}

			@Override
			protected MiniModel createInitialModel(PlayerStatefulContext sut) {
				return new MiniModel();
			}

			@Override
			protected void registerBusinessActions(StatefulActionFactory.ActionRegistry<PlayerStatefulContext, MiniModel> registry) {
				registry.register("CustomPayloadAction", ActionKind.BUSINESS, 1.0, (rng, model) ->
						new PlayerStatefulAction<MiniModel>() {
							@Override
							public String name() {
								return "CustomPayloadAction";
							}

							@Override
							public ActionKind kind() {
								return ActionKind.BUSINESS;
							}

							@Override
							public String describe() {
								return "CustomPayloadAction";
							}

							@Override
							public ActionOutcome applyToSut(PlayerStatefulContext sut) {
								return ActionOutcome.ok("applied", Map.of("customTag", "INITIAL"));
							}

							@Override
							public ActionOutcome replayOnSut(PlayerStatefulContext sut, PlayerStatefulContext.LastProtocolCall lastCall) {
								replayHookCalls.incrementAndGet();
								return ActionOutcome.ok("replayed", Map.of("customTag", "REPLAYED"));
							}

							@Override
							public void applyToModelAndVerifyOutcome(MiniModel model, ActionOutcome sutOutcome) {
								Map<?, ?> payload = sutOutcome.getPayload();
								Assertions.assertNotNull(payload, "自定义 payload 在初始与重放路径均不得丢失");
								Assertions.assertTrue(
										"INITIAL".equals(payload.get("customTag")) || "REPLAYED".equals(payload.get("customTag")));
								verifiedPayloadCalls.incrementAndGet();
							}
						});
			}

			@Override
			protected Map<String, Object> extractSutState(PlayerStatefulContext sut) {
				return Map.of("ok", true);
			}

			StatefulPropertyReport execute(StatefulRunConfig cfg) {
				return runStatefulProperty(cfg);
			}
		}

		StatefulRunConfig cfg = StatefulRunConfig.builder()
				.tries(3)
				.stepRange(8, 12)
				.masterSeed(20270102L)
				.enableEvilMidnight(false)
				.enableEvilDay5(false)
				.enableEvilBoundaryMillis(false)
				.enableEvilColdReload(false)
				.enableEvilRelogin(false)
				.enableEvilReplayLastProtocol(true)
				.evilActionWeightScale(2.0)
				.verifyFinalColdReload(false)
				.honorSystemPropertyOverrides(false)
				.build();

		StatefulPropertyReport report = new CustomReplaySuite().execute(cfg);
		Assertions.assertNotNull(report);
		Assertions.assertTrue(replayHookCalls.get() > 0, "EvilReplayLastProtocol 必须回调 PlayerStatefulAction#replayOnSut");
		Assertions.assertTrue(verifiedPayloadCalls.get() >= replayHookCalls.get());
	}

	/**
	 * P2-8：验证 HostPersistenceAndFaultAdapter#decodeAndRebuildSnapshot 与 SnapshotCompatCorpusVerifier 单次解压合并路径。
	 */
	@Test
	void testSnapshotCompatSinglePassDecodeAndRebuildMatchesCorpus() {
		HostPersistenceAndFaultAdapter adapter = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(adapter);
		Path corpusDir = Path.of("src/test/resources/snapshots");
		List<SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry> verified = verifier.verifyCorpus(corpusDir, 900_000_092_000L);
		Assertions.assertFalse(verified.isEmpty(), "历史快照语料库应至少包含 1 个已验证样本");

		long pid = 900_000_092_008L;
		try {
			Player player = registerOnlinePlayer(pid);
			try {
				byte[] raw = adapter.encodeSnapshot(pid);
				HostPersistenceAndFaultAdapter.DecodedSnapshot decoded = adapter.decodeAndRebuildSnapshot(pid, raw);
				try {
					Assertions.assertNotNull(decoded.rebuiltPlayer());
					Assertions.assertFalse(decoded.rawDecodedModuleKeys().isEmpty(), "rawDecodedModuleKeys 不应为空");
					Assertions.assertTrue(
							decoded.rawDecodedModuleKeys().stream().anyMatch(k -> k.endsWith(".ShopModule")),
							"rawDecodedModuleKeys 应包含 ShopModule");
				} finally {
					decoded.rebuiltPlayer().cancelAllTimer();
				}
			} finally {
				cleanupPlayer(pid, player);
			}
		} catch (Exception e) {
			Assertions.fail("单次快照解压重建校验不应抛异常", e);
		}
	}

	/**
	 * P3-13：验证 DeterministicRpcTransport 遇到 JDK CompletionStage / CompletableFuture 返回类型立即 Fail-Fast 抛 UnsupportedOperationException。
	 */
	@Test
	void testDeterministicRpcTransportFailsFastOnCompletionStage() {
		DeterministicSimClock clock = new DeterministicSimClock(1_760_000_000_000L);
		SimTraceRecorder trace = new SimTraceRecorder(42L, clock);
		DeterministicScheduler scheduler = new DeterministicScheduler(42L, clock, new DeterministicRandomStream(42L), trace);
		DeterministicRpcTransport transport = new DeterministicRpcTransport(
				scheduler, new DeterministicRandomStream(43L), trace, SimChaosPolicy.clean());

		SimNode gameNode = new SimNode("game-1", ServerType.Game);
		SimNode crossNode = new SimNode("cross-1", ServerType.Cross);
		crossNode.registerService(UnsupportedStageRpcService.class, new UnsupportedStageRpcService() {
			@Override
			public CompletableFuture<String> queryAsync(long id) {
				return CompletableFuture.completedFuture("ok");
			}

			@Override
			public CompletionStage<Integer> countStage(long id) {
				return CompletableFuture.completedFuture(1);
			}
		});
		transport.registerNode(gameNode);
		transport.registerNode(crossNode);

		UnsupportedStageRpcService proxy = transport.resolveProxy(
				UnsupportedStageRpcService.class, CallType.PointToPoint, "cross-1", ServerType.Cross, 1L);

		UnsupportedOperationException ex1 = Assertions.assertThrows(
				UnsupportedOperationException.class,
				() -> transport.runAsNode(gameNode, () -> proxy.queryAsync(1L)));
		Assertions.assertTrue(ex1.getMessage().contains("DST_RPC_UNSUPPORTED_COMPLETION_STAGE"));

		UnsupportedOperationException ex2 = Assertions.assertThrows(
				UnsupportedOperationException.class,
				() -> transport.runAsNode(gameNode, () -> proxy.countStage(1L)));
		Assertions.assertTrue(ex2.getMessage().contains("DST_RPC_UNSUPPORTED_COMPLETION_STAGE"));
	}

	private static Player registerOnlinePlayer(long pid) throws Exception {
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("R2T_" + pid);
		data.setAccountId("r2t_acc_" + pid);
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
}
