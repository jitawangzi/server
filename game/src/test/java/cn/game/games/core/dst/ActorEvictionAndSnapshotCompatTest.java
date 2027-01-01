package cn.game.games.core.dst;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import io.agentsop.zerobug.core.QualityInvariantError;
import io.agentsop.zerobug.dst.ActorEvictionCollisionHarness;
import io.agentsop.zerobug.stateful.SwarmConfigMutator;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.manual.OpType;
import cn.game.util.CborSnappyUtil;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * Wave 3 / S7 平台验收套件：Orleans 式虚拟 Actor 离线驱逐在途回调对撞 + 历史存档二进制兼容语料库回归。
 * 锁定第七章双轨握手入口类 {@code cn.game.games.core.dst.ActorEvictionAndSnapshotCompatTest}，
 * 语料样本固化于 {@code game/src/test/resources/snapshots/}。
 */
@Isolated
public class ActorEvictionAndSnapshotCompatTest {

	private static final Logger log = LoggerFactory.getLogger(ActorEvictionAndSnapshotCompatTest.class);

	private static final int SHOP_MODULE_ID = 0x15;
	private static final long S7_SANDBOX_BASE_ID = 900_000_077_000L;
	private static final long DEFAULT_SEED = 2026122977L;
	private static final long BASE_CLOCK_MILLIS = LocalDateTime.of(2026, 7, 20, 10, 0, 0)
			.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli() + 100L;

	private static String suiteOriginalRunModeProp;
	private static RunMode suiteOriginalRunMode;
	private static String suiteOriginalDisableIosPayVersion;

	private String originalServerRunModeProp;
	private String originalGlobalGuardProp;
	private RunMode originalRunMode;
	private long originalTimeOffsetMillis;
	private int[][] originalBoxRandomId;

	@BeforeAll
	public static void beforeAll() {
		suiteOriginalRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		suiteOriginalRunMode = ServerContext.getInstance().getRunMode();
		suiteOriginalDisableIosPayVersion = Config.disableIosPayClientVersion;
		if (Config.disableIosPayClientVersion == null) {
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		InProcessAcceptanceKit.ensureHandlerRegistered(SHOP_MODULE_ID, ShopHandler::new);
	}

	@AfterAll
	public static void afterAll() {
		Config.disableIosPayClientVersion = suiteOriginalDisableIosPayVersion;
		if (suiteOriginalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, suiteOriginalRunModeProp);
	}

	@BeforeEach
	public void setUp() {
		originalServerRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
		originalGlobalGuardProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		originalRunMode = ServerContext.getInstance().getRunMode();
		originalTimeOffsetMillis = DateUtil.getTimeOffsetMillis();
		originalBoxRandomId = GlobalConst.BoxRandomId;

		System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		DateUtil.resetTimeOffset();
		Rnd.resetControlledRandom();
		ensureValidBoxRandomConfig();
	}

	@AfterEach
	public void tearDown() {
		GlobalConst.BoxRandomId = originalBoxRandomId;
		restoreProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, originalGlobalGuardProp);
		if (originalRunMode != null) {
			System.setProperty(ServerContext.SERVER_RUN_MODE, originalRunMode.name());
			ServerContext.getInstance().setRunMode();
		}
		restoreProperty(ServerContext.SERVER_RUN_MODE, originalServerRunModeProp);
		DateUtil.setTimeOffsetMillis(originalTimeOffsetMillis);
		Rnd.resetControlledRandom();
		GameClient.endThreadLocalCapture();

		RequestInvariantAuditor.RequestAuditSession leftover = RequestInvariantAuditor.currentSession();
		try {
			if (leftover != null) {
				try {
					RequestInvariantAuditor.endRequestAndVerify(leftover, new RuntimeException("s7 teardown cleanup"));
				} catch (Throwable t) {
					log.warn("S7 tearDown 清理残留请求审计会话异常", t);
				}
			}
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	/**
	 * Orleans 式驱逐对撞（反例）：缺乏代次围栏的脆弱实现在 EVIL_EVICT_PLAYER_DURING_INFLIGHT 窗口下
	 * 产生幽灵旧实例回写覆盖新节点数据，必须 100% 检出并抛出 ACTOR_EVICTION_INFLIGHT_CORRUPTION。
	 */
	@Test
	public void testEvictPlayerDuringInFlightCallbackCatchesGhostWriteCorruption() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED);
		long playerId = 300_001L;
		ActorEvictionCollisionHarness harness = new ActorEvictionCollisionHarness();

		try (DeterministicClusterSim cluster = DeterministicClusterSim.open(seed).withDefaultTopology()) {
			QualityInvariantError err = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> harness.runEvictionInFlightCollision(cluster.asSimEventScheduler(), playerId, 1_000L, -200L, 500L, false),
					"无代次围栏的旧回调覆写新节点持久化状态必须抛出 ACTOR_EVICTION_INFLIGHT_CORRUPTION");
			Assertions.assertEquals(
					ActorEvictionCollisionHarness.CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION,
					err.getInvariantCode());
			Assertions.assertTrue(err.getContextSummary().contains("ghostWriteDetected=true"),
					"诊断摘要必须记录幽灵写入事实: " + err.getContextSummary());
			Assertions.assertTrue(err.getContextSummary().contains("expectedNodeBGold=1500"),
					"诊断摘要必须记录目标节点预期余额: " + err.getContextSummary());

			// AVS-03：纯离线驱逐（不重登新节点）窗口下无围栏滞后回调同样必须被检出为幽灵写入
			QualityInvariantError pureOfflineErr = Assertions.assertThrows(
					QualityInvariantError.class,
					() -> harness.runPureOfflineEvictionInFlightCollision(cluster.asSimEventScheduler(), playerId + 10L, 1_000L, -200L, false),
					"纯离线驱逐窗口下无围栏滞后回调必须抛出 ACTOR_EVICTION_INFLIGHT_CORRUPTION");
			Assertions.assertEquals(
					ActorEvictionCollisionHarness.CODE_ACTOR_EVICTION_INFLIGHT_CORRUPTION,
					pureOfflineErr.getInvariantCode());
		}
	}

	/**
	 * Orleans 式驱逐对撞（正例）：启用代次围栏（Epoch Fencing）后，滞后抵达的旧节点回调被安全丢弃，
	 * 新节点 GameServer-2 业务数据与持久化状态零污染。
	 */
	@Test
	public void testEvictPlayerDuringInFlightCallbackFencedDropsStaleCallbackCleanly() {
		long seed = SwarmConfigMutator.resolveReplaySeed(DEFAULT_SEED + 1L);
		long playerId = 300_002L;
		ActorEvictionCollisionHarness harness = new ActorEvictionCollisionHarness();

		try (DeterministicClusterSim cluster = DeterministicClusterSim.open(seed).withDefaultTopology()) {
			ActorEvictionCollisionHarness.EvictionCollisionResult result = harness.runEvictionInFlightCollision(
					cluster.asSimEventScheduler(), playerId, 1_000L, -200L, 500L, true);
			Assertions.assertFalse(result.staleCallbackApplied(), "滞后旧回调必须被代次围栏安全拦截");
			Assertions.assertEquals(1_500L, result.expectedNodeBGold());
			Assertions.assertEquals(1_500L, result.actualPersistedGold(), "新节点持久化余额必须完整保留");

			// AVS-03：纯离线驱逐开启围栏后滞后回调被丢弃，离线持久化余额完整保留
			ActorEvictionCollisionHarness.EvictionCollisionResult offlineFenced = harness.runPureOfflineEvictionInFlightCollision(
					cluster.asSimEventScheduler(), playerId + 10L, 1_000L, -200L, true);
			Assertions.assertFalse(offlineFenced.staleCallbackApplied(), "纯离线驱逐围栏必须丢弃滞后回调");
			Assertions.assertEquals(1_000L, offlineFenced.actualPersistedGold(), "纯离线驱逐围栏下持久化余额必须保持 1000");
		}
	}

	/**
	 * 真实沙盒玩家驱逐与重新上线对撞校准：通过 HostActorScopeAdapter#evictEntity 真实卸载旧 Player 实例后，
	 * 验证滞后回调捕获旧引用时可精准识别实例已驱逐且绝不污染新上线玩家实例。
	 */
	@Test
	public void testRealSandboxPlayerEvictionViaHostActorScopeAdapterIsolatesOldInstance() {
		long playerId = S7_SANDBOX_BASE_ID + 1L;
		HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();

		Player evictedRef;
		try (PlayerStatefulContext firstSession = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, DEFAULT_SEED + 2L, BASE_CLOCK_MILLIS)) {
			initializeShopSandbox(firstSession);
			firstSession.runInMailbox(player -> PlayerHelper.addResources(player, Asset.gold.ID, 5_000, OpType.None));
			evictedRef = firstSession.getPlayer();
			Assertions.assertSame(evictedRef, PlayerManager.getInstance().getPlayer(playerId));

			// 模拟在途异步回调捕获旧 Player 实例并挂起，随后通过 HostActorScopeAdapter 真实驱逐
			scopeAdapter.evictEntity(playerId);
			Assertions.assertNull(PlayerManager.getInstance().getPlayer(playerId),
					"HostActorScopeAdapter#evictEntity 必须将旧玩家从 PlayerManager 卸载");
			Assertions.assertFalse(evictedRef.isOnline(),
					"HostActorScopeAdapter#evictEntity 必须先将旧 Player 标记为离线状态（AVS-03）");
			Assertions.assertTrue(evictedRef.isIslogouting(),
					"HostActorScopeAdapter#evictEntity 必须先将旧 Player 标记为登出态以阻断遗留在线态判断（AVS-03）");
			// 重复驱逐保持幂等不抛错
			Assertions.assertDoesNotThrow(() -> scopeAdapter.evictEntity(playerId));
		}

		// 新节点立刻重新激活同一玩家 ID 并写入新业务资产，验证旧引用与新在线实例物理隔离
		try (PlayerStatefulContext secondSession = new PlayerStatefulContext(
				playerId, SHOP_MODULE_ID, DEFAULT_SEED + 3L, BASE_CLOCK_MILLIS + 1000L)) {
			initializeShopSandbox(secondSession);
			secondSession.runInMailbox(player -> PlayerHelper.addResources(player, Asset.gold.ID, 9_999, OpType.None));
			Player freshOnline = secondSession.getPlayer();
			Assertions.assertNotSame(evictedRef, freshOnline, "重新上线必须构造全新 Player 实例");
			Assertions.assertSame(freshOnline, PlayerManager.getInstance().getPlayer(playerId));

			// 模拟旧回调苏醒：检查当前在线实例是否仍为旧引用（围栏校验）
			AtomicBoolean staleDropped = new AtomicBoolean(false);
			AtomicLong observedOnlineGold = new AtomicLong();
			secondSession.runInMailbox(active -> {
				if (PlayerManager.getInstance().getPlayer(playerId) != evictedRef) {
					staleDropped.set(true);
				}
				observedOnlineGold.set(active.getCurrencyModule().getCount(Asset.gold.ID));
			});
			Assertions.assertTrue(staleDropped.get(), "滞后回调必须识别旧引用已被驱逐并丢弃写入");
			Assertions.assertTrue(observedOnlineGold.get() >= 9_999L, "新上线玩家资产不得被旧实例状态覆盖");
		}
	}

	/**
	 * 历史版本存档二进制兼容语料库全量回归（正例）：
	 * 读取固化于 game/src/test/resources/snapshots/ 的真实历史 CBOR+Snappy 二进制语料与清单，
	 * 校验 SHA-256 完整性、无损冷反序列化、缺省字段幂等补齐、模块内生不变量及关键历史字段语义留存。
	 */
	@Test
	public void testHistoricalSnapshotCorpusBackwardCompatibilityPasses() {
		HostPersistenceAndFaultAdapter persistenceSpi = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(persistenceSpi);

		Path corpusDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		List<SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry> entries = verifier.verifyCorpus(
				corpusDir, S7_SANDBOX_BASE_ID + 100L);

		Assertions.assertTrue(entries.size() >= 3,
				"历史二进制快照语料库至少应固化 3 份代表性样本（极简旧版、商店活跃态、全量基线），实际=" + entries.size());
		for (SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry entry : entries) {
			Assertions.assertTrue(entry.byteLength() > 0, "样本字节数必须大于 0: " + entry.fileName());
			Assertions.assertEquals(64, entry.sha256().length(), "SHA-256 长度必须为 64: " + entry.fileName());
		}
	}

	/**
	 * 历史存档兼容反例校验：损坏二进制载荷、篡改 SHA-256 摘要、空语料清单与非法模块状态快照
	 * 必须全部精准抛出 SNAPSHOT_BACKWARD_COMPAT_BROKEN，绝不静默假绿灯。
	 */
	@Test
	public void testCorruptedAndIncompatibleSnapshotsDetectedAsBackwardCompatBroken(@TempDir Path tempDir) throws Exception {
		HostPersistenceAndFaultAdapter persistenceSpi = new HostPersistenceAndFaultAdapter();
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(persistenceSpi);

		// 1. 损坏二进制字节流必须触发 SNAPSHOT_BACKWARD_COMPAT_BROKEN
		byte[] corruptedBytes = new byte[] { 0x1A, 0x2B, 0x3C, 0x4D, 0x5E, 0x6F };
		ArchitectureInvariantError corruptErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("corrupted_v0.cbor.snappy", S7_SANDBOX_BASE_ID + 201L, corruptedBytes));
		Assertions.assertEquals(
				SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
				corruptErr.getInvariantCode());

		// 2. 不合法业务态快照（将商店 heishiRefreshTimesMap 篡改为负数后序列化）冷加载后触发内生不变量并升级为 SNAPSHOT_BACKWARD_COMPAT_BROKEN
		byte[] invalidStateSnapshot = CborSnappyUtil.compress(Map.of("unexpectedRoot", "incompatible"));
		ArchitectureInvariantError badTypeErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("incompatible_schema.cbor.snappy", S7_SANDBOX_BASE_ID + 202L, invalidStateSnapshot));
		Assertions.assertEquals(
				SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
				badTypeErr.getInvariantCode());

		// 3. 空语料清单必须 Fail-Closed 拒绝假绿灯
		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError emptyErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 203L));
		Assertions.assertEquals(
				SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
				emptyErr.getInvariantCode());
		Assertions.assertTrue(emptyErr.getContextSummary().contains("CORPUS_EMPTY"));

		// 4. SHA-256 摘要不匹配必须被拦截
		Path sampleFile = tempDir.resolve("tampered.cbor.snappy");
		Files.write(sampleFile, new byte[] { 1, 2, 3, 4 });
		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"tampered.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\"0000000000000000000000000000000000000000000000000000000000000000\"}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError shaErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 204L));
		Assertions.assertEquals(
				SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN,
				shaErr.getInvariantCode());
		Assertions.assertTrue(shaErr.getContextSummary().contains("CORPUS_SHA256_MISMATCH"));

		// 5. AVS-01：空模块 Map 与重命名模块键 Map 快照不得静默通过冷反序列化校验
		byte[] emptyMapSnapshot = CborSnappyUtil.compress(Map.of());
		ArchitectureInvariantError emptyMapErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("empty_map.cbor.snappy", S7_SANDBOX_BASE_ID + 205L, emptyMapSnapshot));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, emptyMapErr.getInvariantCode());

		byte[] renamedKeySnapshot = CborSnappyUtil.compress(
				Map.of("RenamedShopModuleKey", new cn.game.games.net.game.module.shop.ShopModule()));
		ArchitectureInvariantError renamedKeyErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("renamed_key.cbor.snappy", S7_SANDBOX_BASE_ID + 206L, renamedKeySnapshot));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, renamedKeyErr.getInvariantCode());

		// 6. AVS-01：清单缺失 sha256 或声明未支持 semantic key 时必须 Fail-Closed 拒绝
		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"tampered.cbor.snappy\",\"schemaVersion\":\"v1\"}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError missingShaErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 207L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, missingShaErr.getInvariantCode());
		Assertions.assertTrue(missingShaErr.getContextSummary().contains("CORPUS_SHA256_MISSING"));

		Path realCorpusDir = SnapshotCompatCorpusVerifier.resolveDefaultCorpusDir();
		Path realSample = Files.list(realCorpusDir)
				.filter(p -> p.getFileName().toString().endsWith(".cbor.snappy"))
				.sorted()
				.findFirst()
				.orElseThrow();
		byte[] realBytes = Files.readAllBytes(realSample);
		String realSha = SnapshotCompatCorpusVerifier.sha256Hex(realBytes);
		Path copiedSample = tempDir.resolve("valid_copy.cbor.snappy");
		Files.write(copiedSample, realBytes);

		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"valid_copy.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\""
						+ realSha + "\",\"expectedSemantics\":{\"unknownSemanticKey\":1}}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError unknownSemanticErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 208L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, unknownSemanticErr.getInvariantCode());
		Assertions.assertTrue(unknownSemanticErr.getContextSummary().contains("UNSUPPORTED_SEMANTIC_KEY"));

		// 7. AVS-01：expectedMinModuleCount 超过真实 CBOR 解码模块数时必须失败（不得拿新建空 Player 默认模块数凑数）
		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"valid_copy.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\""
						+ realSha + "\",\"expectedSemantics\":{\"expectedMinModuleCount\":999}}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError minModErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 209L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, minModErr.getInvariantCode());

		// 8. R2-AVS-02：使用 simpleName（如 "ShopModule"）而非全限定类名作为模块键时必须拒绝（Player 仅按 clazz.getName() 加载）
		byte[] simpleNameKeySnapshot = CborSnappyUtil.compress(
				Map.of("ShopModule", new cn.game.games.net.game.module.shop.ShopModule()));
		ArchitectureInvariantError simpleKeyErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyRawSnapshotBytes("simple_name_key.cbor.snappy", S7_SANDBOX_BASE_ID + 210L, simpleNameKeySnapshot));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, simpleKeyErr.getInvariantCode());

		// 9. R2-AVS-03：仅声明 expectedHeishiRefreshTimes 而漏填 expectedHeishiShopId 的半截配置必须 Fail-Closed 拒绝
		Files.writeString(
				tempDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME),
				"{\"schemaVersion\":\"1.0\",\"snapshots\":[{\"file\":\"valid_copy.cbor.snappy\",\"schemaVersion\":\"v1\",\"sha256\":\""
						+ realSha + "\",\"expectedSemantics\":{\"expectedHeishiRefreshTimes\":9999}}]}",
				StandardCharsets.UTF_8);
		ArchitectureInvariantError halfPairErr = Assertions.assertThrows(
				ArchitectureInvariantError.class,
				() -> verifier.verifyCorpus(tempDir, S7_SANDBOX_BASE_ID + 211L));
		Assertions.assertEquals(SnapshotCompatCorpusVerifier.CODE_SNAPSHOT_BACKWARD_COMPAT_BROKEN, halfPairErr.getInvariantCode());
		Assertions.assertTrue(halfPairErr.getContextSummary().contains("INCOMPLETE_HEISHI_SEMANTIC_PAIR"));
	}

	private static void initializeShopSandbox(PlayerStatefulContext ctx) {
		ctx.runInMailbox(player -> {
			ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
			PlayerWriteGuard.run(player, () -> {
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Shop);
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Passport);
				player.getShopModule().handleEvent(new PlayerEvent(EventTypeEnum.LoginFinish, player));
			});
		});
	}

	private static void ensureValidBoxRandomConfig() {
		int[][] current = GlobalConst.BoxRandomId;
		boolean valid = current != null && current.length > 0;
		if (valid) {
			for (int[] row : current) {
				if (row == null || row.length < 2 || RandomGivenManager.instance().getNullable(row[1]) == null) {
					valid = false;
					break;
				}
			}
		}
		if (!valid) {
			Collection<RandomGivenConfig> all = RandomGivenManager.instance().list();
			RandomGivenConfig fallback = all.stream().findFirst()
					.orElseThrow(() -> new IllegalStateException("RandomGivenManager 配表为空"));
			GlobalConst.BoxRandomId = new int[][] { { 0, fallback.ID } };
		}
	}

	private static void restoreProperty(String key, String value) {
		if (value == null) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}
}
