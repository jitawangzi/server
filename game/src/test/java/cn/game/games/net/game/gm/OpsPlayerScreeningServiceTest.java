package cn.game.games.net.game.gm;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningConflictException;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningFilter;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningMode;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.util.JsonUtil;
import cn.game.util.ObjUtil;
import io.vertx.core.Future;

/**
 * M1 两阶段受控全服只读筛查单元测试（MyBatis XML 零 modules BLOB 断言、单主库单飞互斥 409、
 * throttleMs>=50 钳位、扫描/命中上限截断、手动取消与跨服在线去重聚合）(A-002, A-009)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsPlayerScreeningServiceTest 全服只读筛查与单主库保护测试")
public class OpsPlayerScreeningServiceTest {

	@BeforeEach
	public void setUp() {
		System.setProperty(GmSecurityPolicy.PROP_OPS_SCREENING_ENABLED, "true");
	}

	@AfterEach
	public void tearDown() {
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_MAX_SCAN_ROWS);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_MAX_MATCHES);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_MIN_THROTTLE_MS);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_TIMEOUT_MS);
	}

	@Test
	@DisplayName("1. MyBatis PlayerDataMapper.xml 静态 SQL 断言：仅投影 Base_Column_List，零 modules BLOB 且零 executeSql")
	public void testMapperXmlZeroBlobAndPrimaryKeyWindow() throws Exception {
		Path xmlPath = Path.of("src/main/resources/mapping/PlayerDataMapper.xml");
		if (!Files.exists(xmlPath)) {
			xmlPath = Path.of("game/src/main/resources/mapping/PlayerDataMapper.xml");
		}
		String xml = Files.readString(xmlPath, StandardCharsets.UTF_8);

		String step1 = extractSelectBlock(xml, "selectNextPlayerIdWindow");
		Assertions.assertFalse(step1.isEmpty(), "应包含 selectNextPlayerIdWindow SQL");
		Assertions.assertTrue(step1.contains("player_id"), step1);
		Assertions.assertFalse(step1.contains("modules"), "Step 1 不得读取 modules");
		Assertions.assertFalse(step1.contains("Blob_Column_List"), "Step 1 不得引用 Blob_Column_List");
		Assertions.assertFalse(step1.contains("${"), "严禁 ${} 拼接");

		String step2 = extractSelectBlock(xml, "selectSummaryByIdWindow");
		Assertions.assertFalse(step2.isEmpty(), "应包含 selectSummaryByIdWindow SQL");
		Assertions.assertTrue(step2.contains("Base_Column_List"), "Step 2 必须投影 Base_Column_List");
		Assertions.assertTrue(step2.contains("minId") && step2.contains("maxId"), "Step 2 必须限定物理主键区间 [minId, maxId]");
		Assertions.assertFalse(step2.contains("Blob_Column_List"), "Step 2 严禁包含 Blob_Column_List");
		Assertions.assertFalse(step2.contains("modules"), "Step 2 严禁读取 modules BLOB");
		Assertions.assertFalse(step2.contains("${"), "Step 2 严禁 ${} 原生拼接");
	}

	@Test
	@DisplayName("2. 单主库 DB 筛查：默认关闭 Fail-Closed、单飞锁并发冲突 409、throttleMs>=50 钳位与 maxScanRows/maxMatches 截断")
	public void testDbCursorSingleFlightThrottleAndLimits() throws Exception {
		// 2a) 开关默认关闭 Fail-Closed
		System.clearProperty(GmSecurityPolicy.PROP_OPS_SCREENING_ENABLED);
		OpsPlayerScreeningService disabledSvc = new OpsPlayerScreeningService();
		Assertions.assertThrows(IllegalStateException.class,
				() -> disabledSvc.startScreening(ScreeningMode.DB_CURSOR, new ScreeningFilter(), 200, 50, 1000, 100, 5000, "op"));

		// 2b) 并发单飞互斥锁测试（第二个并发 DB 筛查抛出 ScreeningConflictException -> HTTP 409）
		System.setProperty(GmSecurityPolicy.PROP_OPS_SCREENING_ENABLED, "true");
		CountDownLatch pageEntered = new CountDownLatch(1);
		CountDownLatch releasePage = new CountDownLatch(1);
		AtomicLong observedThrottleMs = new AtomicLong();

		OpsPlayerScreeningService svc = new OpsPlayerScreeningService() {
			@Override
			protected boolean isRedisInitialized() {
				return false;
			}

			@Override
			protected List<Long> selectNextPlayerIdWindow(long lastId, int windowSize) {
				pageEntered.countDown();
				try {
					releasePage.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				List<Long> ids = new ArrayList<>();
				for (int i = 1; i <= windowSize; i++) {
					ids.add(lastId + i);
				}
				return ids;
			}

			@Override
			protected List<PlayerData> selectSummaryByIdWindow(long minId, long maxId, ScreeningFilter f) {
				List<PlayerData> list = new ArrayList<>();
				for (long id = minId; id <= maxId; id++) {
					PlayerData pd = new PlayerData();
					ObjUtil.setDefaultValue(pd);
					pd.setPlayerId(id);
					pd.setLevel(50);
					pd.setServerId("game_1");
					list.add(pd);
				}
				return list;
			}

			@Override
			protected void sleepPageThrottle(long ms) throws InterruptedException {
				observedThrottleMs.set(ms);
				Thread.sleep(5);
			}
		};

		// 传入非法 throttleMs=10 应被硬钳位至 >= 50ms
		Map<String, Object> first = svc.startScreening(ScreeningMode.DB_CURSOR, new ScreeningFilter(), 100, 10, 250, 1000, 10_000, "dave");
		Assertions.assertEquals(50, first.get("throttleMs"), "DB 筛查节流必须硬钳位 >= 50ms");
		Assertions.assertTrue(pageEntered.await(3, TimeUnit.SECONDS));

		// 第二个并发 DB 筛查立即被单飞锁拒绝
		Assertions.assertThrows(ScreeningConflictException.class,
				() -> svc.startScreening(ScreeningMode.DB_CURSOR, new ScreeningFilter(), 100, 50, 250, 1000, 10_000, "dave"));

		releasePage.countDown();
		String screenId = String.valueOf(first.get("screenId"));
		Map<String, Object> done = waitForScreeningTerminal(svc, screenId, 5000);
		Assertions.assertEquals("COMPLETED", done.get("status"));
		Assertions.assertEquals(250L, ((Number) done.get("scannedRows")).longValue());
		Assertions.assertEquals(250, ((Number) done.get("matchedCount")).intValue());
		Assertions.assertEquals(Boolean.TRUE, done.get("truncated"));
		Assertions.assertEquals("MAX_SCAN_ROWS", done.get("truncateReason"));
		Assertions.assertTrue(observedThrottleMs.get() >= 50L, "实际页间节流参数应 >= 50ms");

		// 验证分页与提取去重 playerIds（带剔除列表）
		Map<String, Object> page = svc.getScreeningStatus(screenId, 10, 20);
		Assertions.assertEquals(20, ((List<?>) page.get("items")).size());
		List<Long> extracted = svc.extractMatchedPlayerIds(screenId, List.of(1L, 2L, 3L));
		Assertions.assertEquals(247, extracted.size());
		Assertions.assertFalse(extracted.contains(1L));
	}

	@Test
	@DisplayName("3. 手动取消立即中断页间节流 + 跨服在线内存摘要去重聚合")
	public void testCancelAndOnlineClusterDeduplicatedAggregation() throws Exception {
		AtomicInteger pageCount = new AtomicInteger();
		CountDownLatch enteredThrottle = new CountDownLatch(1);
		OpsPlayerScreeningService cancelSvc = new OpsPlayerScreeningService() {
			@Override
			protected boolean isRedisInitialized() {
				return false;
			}

			@Override
			protected List<Long> selectNextPlayerIdWindow(long lastId, int windowSize) {
				pageCount.incrementAndGet();
				List<Long> ids = new ArrayList<>();
				for (int i = 1; i <= windowSize; i++) ids.add(lastId + i);
				return ids;
			}

			@Override
			protected List<PlayerData> selectSummaryByIdWindow(long minId, long maxId, ScreeningFilter f) {
				return List.of();
			}

			@Override
			protected void sleepPageThrottle(long ms) throws InterruptedException {
				enteredThrottle.countDown();
				Thread.sleep(5000);
			}
		};

		Map<String, Object> started = cancelSvc.startScreening(ScreeningMode.DB_CURSOR, new ScreeningFilter(), 50, 5000, 10_000, 1000, 30_000, "carol");
		String scrId = String.valueOf(started.get("screenId"));
		Assertions.assertTrue(enteredThrottle.await(3, TimeUnit.SECONDS));
		cancelSvc.cancelScreening(scrId, "carol");
		Map<String, Object> cancelledSnap = waitForScreeningTerminal(cancelSvc, scrId, 3000);
		Assertions.assertEquals("CANCELLED", cancelledSnap.get("status"));
		Assertions.assertEquals(1, pageCount.get(), "取消后应在当前页间休眠立即中断，不继续扫下一页");

		// 跨服在线聚合去重（game_1 本地 + game_2 远端 RPC 含重叠 playerId=5001）
		Player localP1 = makePlayer(5001L, 30, "game_1");
		Player localP2 = makePlayer(5002L, 10, "game_1"); // 不满足 minLevel=20
		GameServerInterface remoteProxy = (GameServerInterface) Proxy.newProxyInstance(
				GameServerInterface.class.getClassLoader(),
				new Class<?>[] { GameServerInterface.class },
				(proxy, method, args) -> {
					if ("screenOnlinePlayers".equals(method.getName())) {
						Map<String, Object> resp = Map.of(
								"serverId", "game_2",
								"ok", true,
								"scannedRows", 2,
								"truncated", false,
								"items", List.of(
										Map.of("playerId", 5001L, "level", 30, "serverId", "game_2", "online", true, "source", "ONLINE_MEMORY"),
										Map.of("playerId", 5003L, "level", 45, "serverId", "game_2", "online", true, "source", "ONLINE_MEMORY")));
						return Future.succeededFuture(JsonUtil.toJsonString(resp));
					}
					return null;
				});

		OpsPlayerScreeningService onlineSvc = new OpsPlayerScreeningService() {
			@Override
			protected String getCurrentServerId() {
				return "game_1";
			}

			@Override
			protected List<String> resolveActiveGameServerIds() {
				return List.of("game_1", "game_2");
			}

			@Override
			protected Collection<Player> getLocalOnlinePlayers() {
				return List.of(localP1, localP2);
			}

			@Override
			protected GameServerInterface getRemoteGameServerProxy(String serverId) {
				return remoteProxy;
			}
		};

		ScreeningFilter filter = ScreeningFilter.fromMap(Map.of("minLevel", 20));
		Map<String, Object> onlineStart = onlineSvc.startScreening(ScreeningMode.ONLINE_CLUSTER, filter, 200, 50, 5000, 1000, 10_000, "dave");
		Map<String, Object> onlineDone = waitForScreeningTerminal(onlineSvc, String.valueOf(onlineStart.get("screenId")), 5000);
		Assertions.assertEquals("COMPLETED", onlineDone.get("status"));
		Assertions.assertEquals(2, onlineDone.get("matchedCount"), "去重后应命中 5001 与 5003 共 2 人");
		List<Long> matchedIds = onlineSvc.extractMatchedPlayerIds(String.valueOf(onlineStart.get("screenId")), null);
		Assertions.assertEquals(List.of(5001L, 5003L), matchedIds);
	}

	private static Player makePlayer(long pid, int level, String serverId) {
		PlayerData pd = new PlayerData();
		ObjUtil.setDefaultValue(pd);
		pd.setPlayerId(pid);
		pd.setUid(pid);
		pd.setLevel(level);
		pd.setServerId(serverId);
		pd.setName("P_" + pid);
		Player p = new Player(pd);
		p.setOnline(true);
		return p;
	}

	private static String extractSelectBlock(String xml, String id) {
		String startTag = "<select id=\"" + id + "\"";
		int start = xml.indexOf(startTag);
		if (start < 0) return "";
		int end = xml.indexOf("</select>", start);
		return end > start ? xml.substring(start, end + 9) : "";
	}

	private Map<String, Object> waitForScreeningTerminal(OpsPlayerScreeningService svc, String screenId, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		Map<String, Object> snap = svc.getScreeningStatus(screenId, 0, 50);
		while (snap != null && !Boolean.TRUE.equals(snap.get("terminal")) && System.currentTimeMillis() < deadline) {
			Thread.sleep(15);
			snap = svc.getScreeningStatus(screenId, 0, 50);
		}
		Assertions.assertNotNull(snap);
		Assertions.assertEquals(Boolean.TRUE, snap.get("terminal"), "筛查未在超时内完成: " + snap);
		return snap;
	}
}
