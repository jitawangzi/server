package cn.game.games.net.game.gm.hotupdate;

import java.lang.reflect.Proxy;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.hotupdate.HotUpdateClusterCoordinator.HotUpdateConflictException;
import cn.game.games.net.game.gm.hotupdate.HotUpdateTestCompiler.FakeClassRedefiner;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.util.JsonUtil;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 3 节点 GameServer 集群两阶段热更新协议、超时补偿回滚、墓碑防分裂、拓扑变更与单飞冲突测试 (A-007, A-008)。
 *
 * @author shuyongqiang
 */
@DisplayName("HotUpdateClusterCoordinatorTest 集群两阶段与补偿回滚协调器测试")
public class HotUpdateClusterCoordinatorTest {

	@TempDir
	Path tempDir;

	private Path hotUpdateDir;
	private URLClassLoader hostLoader;
	private Class<?> targetClass;
	private String fqcn = "cn.game.games.demo.ClusterTarget";
	private String relPath = "cn/game/games/demo/ClusterTarget.class";
	private byte[] bytesV0;
	private byte[] bytesV1;
	private String shaV0;
	private String shaV1;
	private String zipV1Sha;

	private FakeClassRedefiner redefiner1;
	private FakeClassRedefiner redefiner2;
	private FakeClassRedefiner redefiner3;
	private CodeHotUpdateManager mgr1;
	private CodeHotUpdateManager mgr2;
	private CodeHotUpdateManager mgr3;

	@BeforeEach
	public void setUp() throws Exception {
		hotUpdateDir = tempDir.resolve("cluster-hotupdate");
		Files.createDirectories(hotUpdateDir);
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR, hotUpdateDir.toAbsolutePath().toString());

		Path compileV0 = tempDir.resolve("c_v0");
		bytesV0 = HotUpdateTestCompiler.compileSingle(compileV0, fqcn,
				"package cn.game.games.demo; public class ClusterTarget { public int score() { return 0; } }");
		bytesV1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("c_v1"), fqcn,
				"package cn.game.games.demo; public class ClusterTarget { public int score() { return 42; } }");
		shaV0 = HotUpdateArtifactLoader.sha256Hex(bytesV0);
		shaV1 = HotUpdateArtifactLoader.sha256Hex(bytesV1);

		byte[] zipV1 = HotUpdateTestCompiler.buildZipBytes(Map.of(relPath, bytesV1));
		Files.write(hotUpdateDir.resolve("patch-v1.zip"), zipV1);
		zipV1Sha = HotUpdateArtifactLoader.sha256Hex(zipV1);

		hostLoader = HotUpdateTestCompiler.createIsolatedLoader(compileV0.resolve("out"));
		targetClass = hostLoader.loadClass(fqcn);

		redefiner1 = new FakeClassRedefiner();
		redefiner2 = new FakeClassRedefiner();
		redefiner3 = new FakeClassRedefiner();
		redefiner1.registerLoadedClass(targetClass, bytesV0);
		redefiner2.registerLoadedClass(targetClass, bytesV0);
		redefiner3.registerLoadedClass(targetClass, bytesV0);

		HotUpdateArtifactLoader loader = new HotUpdateArtifactLoader(new ClassFileCompatibilityChecker(), hotUpdateDir,
				HotUpdateArtifactLoader.MAX_ARCHIVE_UNCOMPRESSED_BYTES);
		mgr1 = new CodeHotUpdateManager(redefiner1, loader, new ClassFileCompatibilityChecker(), new HotUpdateSnapshotStore(), hostLoader, 60_000L);
		mgr2 = new CodeHotUpdateManager(redefiner2, loader, new ClassFileCompatibilityChecker(), new HotUpdateSnapshotStore(), hostLoader, 60_000L);
		mgr3 = new CodeHotUpdateManager(redefiner3, loader, new ClassFileCompatibilityChecker(), new HotUpdateSnapshotStore(), hostLoader, 60_000L);
	}

	@AfterEach
	public void tearDown() throws Exception {
		if (hostLoader != null) {
			hostLoader.close();
		}
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR);
	}

	private static final class StubClusterCoordinator extends HotUpdateClusterCoordinator {
		private List<String> activeServers;
		private final Map<String, GameServerInterface> remoteProxies;
		private long applyTimeoutMs = 2000L;

		StubClusterCoordinator(CodeHotUpdateManager localMgr, List<String> activeServers,
				Map<String, GameServerInterface> remoteProxies) {
			super(localMgr);
			this.activeServers = new ArrayList<>(activeServers);
			this.remoteProxies = remoteProxies;
		}

		void setActiveServers(List<String> activeServers) {
			this.activeServers = new ArrayList<>(activeServers);
		}

		void setApplyTimeoutMs(long applyTimeoutMs) {
			this.applyTimeoutMs = applyTimeoutMs;
		}

		@Override
		protected String getCurrentServerId() {
			return "game-1";
		}

		@Override
		protected List<String> resolveActiveGameServerIds() {
			return List.copyOf(activeServers);
		}

		@Override
		protected GameServerInterface getRemoteGameServerProxy(String serverId) {
			GameServerInterface proxy = remoteProxies.get(serverId);
			if (proxy == null) {
				throw new IllegalStateException("No proxy for " + serverId);
			}
			return proxy;
		}

		@Override
		protected long getApplyTimeoutMs() {
			return applyTimeoutMs;
		}
	}

	private GameServerInterface createRemoteNodeProxy(
			String serverId,
			CodeHotUpdateManager nodeManager,
			CountDownLatch applyDelayGate,
			CountDownLatch lateApplyFinishedLatch) {
		return (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					String name = method.getName();
					Promise<String> promise = Promise.promise();
					Thread.ofVirtual().name("stub-rpc-" + serverId + "-" + name).start(() -> {
						try {
							if ("dryRunCodeHotUpdate".equals(name)) {
								Map<String, Object> req = parseMap((String) args[0]);
								Map<String, Object> res = nodeManager.dryRun(
										str(req.get("artifactName")), str(req.get("expectedSha256")),
										str(req.get("operator")), str(req.get("reason")));
								res.put("serverId", serverId);
								promise.complete(JsonUtil.toJsonString(res));
							} else if ("applyCodeHotUpdate".equals(name)) {
								if (applyDelayGate != null) {
									applyDelayGate.await(5, TimeUnit.SECONDS);
								}
								Map<String, Object> req = parseMap((String) args[0]);
								Map<String, String> baseMap = toStringMap(req.get("expectedClassCurrentSha256Map"));
								Map<String, Object> res = nodeManager.apply(
										str(req.get("txId")), str(req.get("artifactName")), str(req.get("expectedSha256")),
										baseMap, str(req.get("operator")), str(req.get("reason")));
								res.put("serverId", serverId);
								if (lateApplyFinishedLatch != null) {
									lateApplyFinishedLatch.countDown();
								}
								promise.complete(JsonUtil.toJsonString(res));
							} else if ("rollbackCodeHotUpdate".equals(name)) {
								Map<String, Object> req = parseMap((String) args[0]);
								Map<String, Object> res = nodeManager.rollback(
										str(req.get("mode")), str(req.get("txId")),
										str(req.get("operator")), str(req.get("reason")));
								res.put("serverId", serverId);
								promise.complete(JsonUtil.toJsonString(res));
							} else if ("queryCodeHotUpdateStatus".equals(name)) {
								Map<String, Object> snap = nodeManager.buildLocalStatusSnapshot(serverId);
								promise.complete(JsonUtil.toJsonString(snap));
							} else {
								promise.fail("Unsupported stub RPC method: " + name);
							}
						} catch (Throwable t) {
							promise.fail(t);
						}
					});
					return promise.future();
				});
	}

	private static Map<String, Object> parseMap(String json) {
		Map<String, Object> m = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
		return m != null ? m : new LinkedHashMap<>();
	}

	private static Map<String, String> toStringMap(Object raw) {
		Map<String, String> out = new LinkedHashMap<>();
		if (raw instanceof Map<?, ?> m) {
			m.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
		}
		return out;
	}

	private static String str(Object o) {
		return o != null ? String.valueOf(o) : "";
	}

	@Test
	@DisplayName("1. 3 节点全集群 DryRun -> Apply 成功，重放 dryRunToken 与拓扑变更均被拒绝，重启节点回滚标记 ALREADY_AT_BASELINE")
	public void testHappyPathTokenReplayTopologyChangeAndRestartedRollback() {
		Map<String, GameServerInterface> proxies = Map.of(
				"game-2", createRemoteNodeProxy("game-2", mgr2, null, null),
				"game-3", createRemoteNodeProxy("game-3", mgr3, null, null));
		StubClusterCoordinator coord = new StubClusterCoordinator(mgr1, List.of("game-1", "game-2", "game-3"), proxies);

		// DryRun
		Map<String, Object> dr = coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "cluster upgrade", "t1");
		Assertions.assertTrue(Boolean.TRUE.equals(dr.get("ok")), "DryRun 应全集群通过: " + dr);
		String token = String.valueOf(dr.get("dryRunToken"));
		Assertions.assertFalse(token.isBlank());

		// 拓扑变更拦截（先做一次 DryRun 拿到 tokenA，再改变节点集）
		Map<String, Object> drTopo = coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "topo check", "t-topo");
		String tokenTopo = String.valueOf(drTopo.get("dryRunToken"));
		coord.setActiveServers(List.of("game-1", "game-2", "game-3", "game-4"));
		Map<String, Object> topoDenied = coord.applyCluster("patch-v1.zip", zipV1Sha, tokenTopo, "admin", "topo apply", "t-topo2");
		Assertions.assertFalse(Boolean.TRUE.equals(topoDenied.get("ok")));
		Assertions.assertEquals("CLUSTER_TOPOLOGY_CHANGED", topoDenied.get("status"));
		coord.setActiveServers(List.of("game-1", "game-2", "game-3"));

		// Apply 成功
		Map<String, Object> ap = coord.applyCluster("patch-v1.zip", zipV1Sha, token, "admin", "cluster apply", "t2");
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("ok")), "Apply 应全集群成功: " + ap);
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("consistent")));
		Assertions.assertEquals("GAME_CLUSTER", ap.get("scope"));
		String txId = String.valueOf(ap.get("txId"));

		Assertions.assertEquals(shaV1, redefiner1.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV1, redefiner2.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV1, redefiner3.getLiveSha256(targetClass));

		// 重放已消费的 dryRunToken 必须拒绝
		Map<String, Object> replay = coord.applyCluster("patch-v1.zip", zipV1Sha, token, "admin", "replay", "t3");
		Assertions.assertFalse(Boolean.TRUE.equals(replay.get("ok")));
		Assertions.assertEquals("INVALID_OR_EXPIRED_DRYRUN_TOKEN", replay.get("status"));

		// 模拟 game-3 重启（内存快照清空，字节码已在基线）后全集群回滚，仍判定 consistent=true
		mgr3.clearForTest();
		redefiner3.registerLoadedClass(targetClass, bytesV0);
		Map<String, Object> rb = coord.rollbackCluster("TX", txId, "admin", "rollback after restart", "t4");
		Assertions.assertTrue(Boolean.TRUE.equals(rb.get("ok")));
		Assertions.assertTrue(Boolean.TRUE.equals(rb.get("consistent")));
		Assertions.assertEquals(1, rb.get("alreadyAtBaselineCount"));
		Assertions.assertEquals(shaV0, redefiner1.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner2.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner3.getLiveSha256(targetClass));
	}

	@Test
	@DisplayName("2. 3 节点中 1 节点 Apply 失败，自动向已成功节点并发补偿回滚恢复至 v0")
	public void testPartialApplyFailureTriggersAutoCompensatingRollback() {
		Map<String, GameServerInterface> proxies = Map.of(
				"game-2", createRemoteNodeProxy("game-2", mgr2, null, null),
				"game-3", createRemoteNodeProxy("game-3", mgr3, null, null));
		StubClusterCoordinator coord = new StubClusterCoordinator(mgr1, List.of("game-1", "game-2", "game-3"), proxies);

		Map<String, Object> dr = coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "prepare", "t-fail-1");
		Assertions.assertTrue(Boolean.TRUE.equals(dr.get("ok")));
		String token = String.valueOf(dr.get("dryRunToken"));

		// 模拟 game-2 在 Apply 阶段 redefineClasses 抛异常
		redefiner2.setFailOnRedefine(true, "JVMTI redefine failed on game-2");
		Map<String, Object> ap = coord.applyCluster("patch-v1.zip", zipV1Sha, token, "admin", "apply with fail", "t-fail-2");
		Assertions.assertFalse(Boolean.TRUE.equals(ap.get("ok")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("rolledBack")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("rollbackAllClean")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("consistent")));

		// 全部 3 个节点都必须洁净回到 v0 基线
		Assertions.assertEquals(shaV0, redefiner1.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner2.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner3.getLiveSha256(targetClass));
	}

	@Test
	@DisplayName("3. 3 节点中 1 节点 Apply RPC 超时，自动补偿成功节点与超时节点，且墓碑拦截迟到的 Apply 防止集群分裂")
	public void testRpcTimeoutCompensatesAndTombstoneBlocksLateApply() throws Exception {
		CountDownLatch delayGate = new CountDownLatch(1);
		CountDownLatch lateApplyDone = new CountDownLatch(1);
		Map<String, GameServerInterface> proxies = Map.of(
				"game-2", createRemoteNodeProxy("game-2", mgr2, null, null),
				"game-3", createRemoteNodeProxy("game-3", mgr3, delayGate, lateApplyDone));
		StubClusterCoordinator coord = new StubClusterCoordinator(mgr1, List.of("game-1", "game-2", "game-3"), proxies);
		coord.setApplyTimeoutMs(300L);

		Map<String, Object> dr = coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "prepare timeout", "t-to-1");
		Assertions.assertTrue(Boolean.TRUE.equals(dr.get("ok")));
		String token = String.valueOf(dr.get("dryRunToken"));

		Map<String, Object> ap = coord.applyCluster("patch-v1.zip", zipV1Sha, token, "admin", "apply timeout", "t-to-2");
		Assertions.assertFalse(Boolean.TRUE.equals(ap.get("ok")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("rolledBack")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("rollbackAllClean")));
		Assertions.assertTrue(Boolean.TRUE.equals(ap.get("consistent")));
		String txId = String.valueOf(ap.get("txId"));

		// 此时 game-3 已被补偿回滚写入 abortedTxIds 墓碑
		Assertions.assertTrue(mgr3.isTxTombstoned(txId), "超时节点 game-3 必须已写入墓碑");

		// 放行 game-3 上迟到的 apply(txId) RPC
		delayGate.countDown();
		Assertions.assertTrue(lateApplyDone.await(5, TimeUnit.SECONDS));

		// 即使迟到的 apply 到达 game-3，也必须被墓碑拦截，全部 3 节点保持 v0 零分裂
		Assertions.assertEquals(shaV0, redefiner1.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner2.getLiveSha256(targetClass));
		Assertions.assertEquals(shaV0, redefiner3.getLiveSha256(targetClass));
	}

	@Test
	@DisplayName("4. 协调器单飞锁：并发提交直接抛出 HotUpdateConflictException")
	public void testSingleFlightLockRejectsConcurrentSubmission() throws Exception {
		CountDownLatch inFlightStarted = new CountDownLatch(1);
		CountDownLatch releaseFirst = new CountDownLatch(1);
		GameServerInterface slowProxy = (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					Promise<String> p = Promise.promise();
					Thread.ofVirtual().start(() -> {
						inFlightStarted.countDown();
						try {
							releaseFirst.await(5, TimeUnit.SECONDS);
						} catch (InterruptedException ignored) {
						}
						p.complete(JsonUtil.toJsonString(mgr2.buildLocalStatusSnapshot("game-2")));
					});
					return p.future();
				});

		StubClusterCoordinator coord = new StubClusterCoordinator(mgr1, List.of("game-1", "game-2"), Map.of("game-2", slowProxy));
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			FutureTask<Map<String, Object>> first = new FutureTask<>(
					() -> coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "first", "t-c1"));
			pool.submit(first);
			Assertions.assertTrue(inFlightStarted.await(5, TimeUnit.SECONDS));

			Assertions.assertThrows(HotUpdateConflictException.class,
					() -> coord.dryRunCluster("patch-v1.zip", zipV1Sha, "admin", "second concurrent", "t-c2"));

			releaseFirst.countDown();
			first.get(5, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
	}
}
