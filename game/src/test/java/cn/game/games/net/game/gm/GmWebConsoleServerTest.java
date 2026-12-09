package cn.game.games.net.game.gm;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.web.GmConsolePanelLoader;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.command.PlayerGm;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.ObjUtil;
import io.vertx.core.Vertx;

/**
 * Web控制台与多重安全门禁测试 (TC-B08, TC-B09, TC-B10)
 *
 * @author shuyongqiang
 */
public class GmWebConsoleServerTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static Vertx vertx;
	private static HttpClient httpClient;

	private Path testPanelsDir;
	private GmWebConsoleServer server;
	private int listenPort;

	@BeforeAll
	public static void beforeAll() {
		ClassManager.getInstance().init();
		GmDispatcher dispatcher = GmDispatcher.getInstance();
		if (!dispatcher.hasCommand("player.time.status")) {
			dispatcher.registerBean(new PlayerGm());
		}
		vertx = Vertx.vertx();
		httpClient = HttpClient.newHttpClient();
		if (ServerContext.getInstance().getEventBus() == null) {
			ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		}
	}

	@AfterAll
	public static void afterAll() {
		if (vertx != null) {
			vertx.close();
		}
	}

	@BeforeEach
	public void setUp() throws Exception {
		testPanelsDir = Path.of("target", "test-panels-" + System.currentTimeMillis());
		Files.createDirectories(testPanelsDir);
		System.setProperty(GmConsolePanelLoader.PROP_PANELS_DIR, testPanelsDir.toAbsolutePath().toString());

		// 确保处于非生产模式
		System.setProperty(ServerContext.SERVER_RUN_MODE, "DEV");
		ServerContext.getInstance().setRunMode();
		System.clearProperty(GmSecurityPolicy.PROP_REQUIRE_AUTH);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_TOKEN);

		server = new GmWebConsoleServer(vertx);
		// 绑定端口 0 获得随机空闲端口
		listenPort = server.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();
	}

	@AfterEach
	public void tearDown() throws Exception {
		if (server != null) {
			server.stop().toCompletionStage().toCompletableFuture().get();
		}
		System.clearProperty(GmConsolePanelLoader.PROP_PANELS_DIR);
		System.clearProperty(GmSecurityPolicy.PROP_HTTP_PORT);
		System.clearProperty(GmSecurityPolicy.PROP_HTTP_HOST);
		System.clearProperty(GmSecurityPolicy.PROP_REQUIRE_AUTH);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_TOKEN);
		System.clearProperty(GmSecurityPolicy.PROP_RBAC_TOKENS);
		System.setProperty(ServerContext.SERVER_RUN_MODE, "DEV");
		ServerContext.getInstance().setRunMode();

		if (Files.exists(testPanelsDir)) {
			Files.walk(testPanelsDir)
					.sorted(Comparator.reverseOrder())
					.map(Path::toFile)
					.forEach(File::delete);
		}
	}

	@Test
	public void testWebConsoleApiBootstrapAndExecute() throws Exception {
		// 1. GET /gm-console/api/bootstrap
		HttpRequest bootstrapReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/api/bootstrap"))
				.GET()
				.build();
		HttpResponse<String> bootstrapResp = httpClient.send(bootstrapReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, bootstrapResp.statusCode());

		JsonNode root = MAPPER.readTree(bootstrapResp.body());
		Assertions.assertTrue(root.path("ok").asBoolean());
		JsonNode data = root.path("data");
		Assertions.assertFalse(data.path("production").asBoolean());
		Assertions.assertTrue(data.has("virtualClock"));
		Assertions.assertTrue(data.has("schema"));
		Assertions.assertTrue(data.path("schema").has("actions"));
		Assertions.assertTrue(data.has("panels"));

		// 2. POST /gm-console/api/execute (action)
		String actionPayload = "{\"action\": \"time.status\"}";
		HttpRequest execActionReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/api/execute"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(actionPayload, StandardCharsets.UTF_8))
				.build();
		HttpResponse<String> execActionResp = httpClient.send(execActionReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, execActionResp.statusCode());
		JsonNode actionResult = MAPPER.readTree(execActionResp.body());
		Assertions.assertTrue(actionResult.path("ok").asBoolean());
		Assertions.assertTrue(actionResult.path("data").has("virtualTime"));

		// 3. POST /gm-console/api/execute (cmd)
		String cmdPayload = "{\"cmd\": \"time.status\"}";
		HttpRequest execCmdReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/api/execute"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(cmdPayload, StandardCharsets.UTF_8))
				.build();
		HttpResponse<String> execCmdResp = httpClient.send(execCmdReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, execCmdResp.statusCode());
		JsonNode cmdResult = MAPPER.readTree(execCmdResp.body());
		Assertions.assertTrue(cmdResult.path("ok").asBoolean());

		// 4. POST 非法 JSON 请求体
		HttpRequest malformedReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/api/execute"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("{invalid_json", StandardCharsets.UTF_8))
				.build();
		HttpResponse<String> malformedResp = httpClient.send(malformedReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(400, malformedResp.statusCode());
		JsonNode malformedResult = MAPPER.readTree(malformedResp.body());
		Assertions.assertFalse(malformedResult.path("ok").asBoolean());
		Assertions.assertEquals(ErrorMsgEnum.request_parameter_error.getId(), malformedResult.path("errorCode").asInt());

		// 5. GET /gm-console 首页资源可访问
		HttpRequest indexReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console"))
				.GET()
				.build();
		HttpResponse<String> indexResp = httpClient.send(indexReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, indexResp.statusCode());
		String indexBody = indexResp.body();
		Assertions.assertTrue(indexBody.contains("GM Console"));
		Assertions.assertTrue(indexBody.contains("quickOffset('+1h')"));
		Assertions.assertTrue(indexBody.contains("<option value=''>-- 全部分组 --"));
		Assertions.assertTrue(indexBody.contains("switchTab('tabSchema')"));
		Assertions.assertTrue(indexBody.contains("player.time."));
		Assertions.assertFalse(indexBody.contains("quickOffset(\"+1h\")"));
		Assertions.assertFalse(indexBody.contains("<option value=\"\">-- 全部分组 --"));
	}

	@Test
	public void testPanelHotReloadAndPathTraversalSecurity() throws Exception {
		// 0. 验证面板目录解析容错
		Path resolvedPanelsDir = GmConsolePanelLoader.resolvePanelsDir();
		Assertions.assertNotNull(resolvedPanelsDir);
		Assertions.assertTrue(Files.exists(resolvedPanelsDir));

		// 1. 创建测试自定义面板
		Path panelFile = testPanelsDir.resolve("custom-test.html");
		Files.writeString(panelFile, "<div>Initial Panel V1</div>", StandardCharsets.UTF_8);

		// 2. GET /gm-console/api/panels 应能扫描到该面板
		HttpRequest listReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/api/panels"))
				.GET()
				.build();
		HttpResponse<String> listResp = httpClient.send(listReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, listResp.statusCode());
		JsonNode listNode = MAPPER.readTree(listResp.body());
		Assertions.assertTrue(listNode.path("ok").asBoolean());
		JsonNode panels = listNode.path("data");
		Assertions.assertTrue(panels.isArray());
		Assertions.assertEquals(1, panels.size());
		Assertions.assertEquals("custom-test.html", panels.get(0).path("file").asText());

		// 3. GET /gm-console/panels/custom-test.html 读取内容
		HttpRequest getPanelReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/panels/custom-test.html"))
				.GET()
				.build();
		HttpResponse<String> getPanelResp = httpClient.send(getPanelReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, getPanelResp.statusCode());
		Assertions.assertTrue(getPanelResp.body().contains("Initial Panel V1"));
		Assertions.assertEquals("no-store", getPanelResp.headers().firstValue("Cache-Control").orElse(""));

		// 4. 热重载测试：修改文件内容，免重启再次请求
		Files.writeString(panelFile, "<div>Updated Panel V2 Hot Reloaded</div>", StandardCharsets.UTF_8);
		HttpResponse<String> getPanelV2Resp = httpClient.send(getPanelReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(200, getPanelV2Resp.statusCode());
		Assertions.assertTrue(getPanelV2Resp.body().contains("Updated Panel V2 Hot Reloaded"));

		// 5. 路径穿越与非法文件名防护
		HttpRequest traversalReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/panels/..%2F..%2Fpom.xml"))
				.GET()
				.build();
		HttpResponse<String> traversalResp = httpClient.send(traversalReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(400, traversalResp.statusCode());

		HttpRequest invalidNameReq = HttpRequest.newBuilder()
				.uri(URI.create("http://127.0.0.1:" + listenPort + "/gm-console/panels/invalid$name.html"))
				.GET()
				.build();
		HttpResponse<String> invalidNameResp = httpClient.send(invalidNameReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		Assertions.assertEquals(400, invalidNameResp.statusCode());
	}

	@Test
	public void testProductionModeSecurityAndTokenAuth() throws Exception {
		// 1. 端口 17011 冲突保护
		System.setProperty(GmSecurityPolicy.PROP_HTTP_PORT, "17011");
		Assertions.assertThrows(IllegalArgumentException.class, () -> {
			GmSecurityPolicy.resolveHttpPort();
		});
		System.clearProperty(GmSecurityPolicy.PROP_HTTP_PORT);

		// 2. 生产模式网络强制收敛为 127.0.0.1
		System.setProperty(GmSecurityPolicy.PROP_HTTP_HOST, "0.0.0.0");
		String resolvedProdHost = GmSecurityPolicy.resolveHttpHost(RunMode.PRODUCTION);
		Assertions.assertEquals("127.0.0.1", resolvedProdHost);
		System.clearProperty(GmSecurityPolicy.PROP_HTTP_HOST);

		// 3. 生产模式下启动独立生产测试实例
		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		System.setProperty(GmSecurityPolicy.PROP_OPS_TOKEN, "secret-token-123456");

		GmWebConsoleServer prodServer = new GmWebConsoleServer(vertx);
		int prodPort = prodServer.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();

		try {
			// 4. 未带 Token 访问 bootstrap 返回 401
			HttpRequest noTokenReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/api/bootstrap"))
					.GET()
					.build();
			HttpResponse<String> noTokenResp = httpClient.send(noTokenReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(401, noTokenResp.statusCode());
			JsonNode noTokenResult = MAPPER.readTree(noTokenResp.body());
			Assertions.assertFalse(noTokenResult.path("ok").asBoolean());
			Assertions.assertEquals(ErrorMsgEnum.gm_not.getId(), noTokenResult.path("errorCode").asInt());

			// 5. 错误 Token 访问返回 401
			HttpRequest wrongTokenReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/api/bootstrap"))
					.header("X-GM-Token", "wrong-token")
					.GET()
					.build();
			HttpResponse<String> wrongTokenResp = httpClient.send(wrongTokenReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(401, wrongTokenResp.statusCode());

			// 6. 正确 Token 访问放行 (通过 Authorization: Bearer 或 X-GM-Token)
			HttpRequest authReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/api/bootstrap"))
					.header("X-GM-Token", "secret-token-123456")
					.GET()
					.build();
			HttpResponse<String> authResp = httpClient.send(authReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, authResp.statusCode());
			JsonNode prodBootstrap = MAPPER.readTree(authResp.body());
			Assertions.assertTrue(prodBootstrap.path("ok").asBoolean());
			Assertions.assertTrue(prodBootstrap.path("data").path("production").asBoolean());

			// 7. 生产模式 Schema 物理裁剪断言：不含 DEV_TEST_ONLY (例如 time.offset)
			JsonNode actions = prodBootstrap.path("data").path("schema").path("actions");
			boolean hasDevTestOnly = false;
			for (JsonNode action : actions) {
				if ("time.offset".equals(action.path("id").asText()) || "DEV_TEST_ONLY".equals(action.path("security").asText())) {
					hasDevTestOnly = true;
					break;
				}
			}
			Assertions.assertFalse(hasDevTestOnly, "生产模式Schema必须物理裁剪DEV_TEST_ONLY动作");

			// 8. 生产模式自定义面板接口硬阻断
			HttpRequest prodPanelsReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/api/panels"))
					.header("X-GM-Token", "secret-token-123456")
					.GET()
					.build();
			HttpResponse<String> prodPanelsResp = httpClient.send(prodPanelsReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, prodPanelsResp.statusCode());
			JsonNode prodPanelsNode = MAPPER.readTree(prodPanelsResp.body());
			Assertions.assertEquals(0, prodPanelsNode.path("data").size());

			HttpRequest prodGetPanelReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/panels/custom-test.html"))
					.header("X-GM-Token", "secret-token-123456")
					.GET()
					.build();
			HttpResponse<String> prodGetPanelResp = httpClient.send(prodGetPanelReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(403, prodGetPanelResp.statusCode());
			JsonNode prodGetPanelResult = MAPPER.readTree(prodGetPanelResp.body());
			Assertions.assertFalse(prodGetPanelResult.path("ok").asBoolean());
			Assertions.assertEquals(ErrorMsgEnum.production_gm_not_allow.getId(), prodGetPanelResult.path("errorCode").asInt());

			// 9. 生产模式执行 DEV_TEST_ONLY 动作硬阻断
			String devActionPayload = "{\"action\": \"time.offset\", \"args\": {\"offset\": \"+1d\"}}";
			HttpRequest prodExecReq = HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + prodPort + "/gm-console/api/execute"))
					.header("X-GM-Token", "secret-token-123456")
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(devActionPayload, StandardCharsets.UTF_8))
					.build();
			HttpResponse<String> prodExecResp = httpClient.send(prodExecReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, prodExecResp.statusCode());
			JsonNode prodExecResult = MAPPER.readTree(prodExecResp.body());
			Assertions.assertFalse(prodExecResult.path("ok").asBoolean());
			Assertions.assertEquals(ErrorMsgEnum.production_gm_not_allow.getId(), prodExecResult.path("errorCode").asInt());

		} finally {
			prodServer.stop().toCompletionStage().toCompletableFuture().get();
		}
	}

	@Test
	public void testOpsRepairHttpRbacTypeSafetyAndBatchEndpoints() throws Exception {
		long testPid = 900_000_077_501L;
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(testPid);
		data.setUid(testPid);
		data.setName("RepairHttpTester");
		data.setServerId("game_http_test");
		data.setLevel(12);
		data.setFightPower(8888);
		Player testPlayer = new Player(data);
		testPlayer.setOnline(true);
		PlayerManager.getInstance().initAdd(testPlayer);

		GmAuditLogService.getInstance().clearMemoryForTest();
		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		System.setProperty(GmSecurityPolicy.PROP_RBAC_TOKENS,
				"alice:READONLY:tok_ro, bob:OPERATOR:tok_op, carol:REPAIR:tok_rep, dave:ADMIN:tok_adm");

		GmWebConsoleServer prodServer = new GmWebConsoleServer(vertx);
		int prodPort = prodServer.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();
		String base = "http://127.0.0.1:" + prodPort;

		try {
			// 1. 校验首页包含在线修数子页签与联动入口
			HttpResponse<String> idxResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console")).GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, idxResp.statusCode());
			Assertions.assertTrue(idxResp.body().contains("data-ops-tab=\"repair\""));
			Assertions.assertTrue(idxResp.body().contains("opsRenderRepairView"));
			Assertions.assertTrue(idxResp.body().contains("opsJumpToRepair"));
			Assertions.assertTrue(idxResp.body().contains("/gm-console/api/ops/repair/execute"));

			// 2. READONLY 允许查询算子与修数审计，拒绝 execute / batch / cancel (403 + 审计落盘)
			HttpResponse<String> opsResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/operators"))
							.header("X-GM-Token", "tok_ro").GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, opsResp.statusCode());
			JsonNode opsNode = MAPPER.readTree(opsResp.body());
			Assertions.assertTrue(opsNode.path("ok").asBoolean());
			Assertions.assertEquals(9, opsNode.path("data").path("operators").size());

			HttpResponse<String> auditResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/audit?limit=10"))
							.header("X-GM-Token", "tok_ro").GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, auditResp.statusCode());

			String dryPayload = "{\"repairId\":\"tdlv\",\"playerId\":" + testPid + ",\"params\":{\"level\":15},\"reason\":\"http dryrun\",\"dryRun\":true}";
			HttpResponse<String> roExecResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_ro").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(dryPayload, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(403, roExecResp.statusCode());

			HttpResponse<String> opExecResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_op").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(dryPayload, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(403, opExecResp.statusCode());

			HttpResponse<String> roBatchResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch"))
							.header("X-GM-Token", "tok_ro").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString("{\"repairId\":\"tdlv\",\"playerIds\":[" + testPid + "],\"reason\":\"ro batch\",\"dryRun\":true}", StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(403, roBatchResp.statusCode());

			HttpResponse<String> roCancelResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch/batch-none/cancel"))
							.header("X-GM-Token", "tok_ro").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(403, roCancelResp.statusCode());

			// 验证 403 已写入 GmAuditLogService
			var denyAudit = GmAuditLogService.getInstance().query("alice", "rbac.deny", null, true, 20);
			Assertions.assertTrue(((java.util.List<?>) denyAudit.get("records")).size() >= 3,
					"READONLY 越权调用必须写入 GmAuditLogService");

			// 3. REPAIR 角色调用单人 DryRun 放行并返回 Diff，且真实玩家未变
			int beforeTdLv = testPlayer.getDevelopModule().getHeavenlyDaoLevel();
			HttpResponse<String> repExecResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(dryPayload, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, repExecResp.statusCode());
			JsonNode repExecNode = MAPPER.readTree(repExecResp.body());
			Assertions.assertTrue(repExecNode.path("ok").asBoolean(), repExecResp.body());
			Assertions.assertTrue(repExecNode.path("dryRun").asBoolean());
			Assertions.assertTrue(repExecNode.path("diff").isArray() && repExecNode.path("diff").size() > 0);
			Assertions.assertEquals(beforeTdLv, testPlayer.getDevelopModule().getHeavenlyDaoLevel());

			// 4. JSON 字段类型不匹配防护：必须返回 HTTP 400 并记录审计（绝不抛 ClassCastException 返回 500）
			String badBoolExec = "{\"repairId\":\"tdlv\",\"playerId\":" + testPid + ",\"dryRun\":\"not_bool\",\"reason\":\"type guard\"}";
			HttpResponse<String> badBoolResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(badBoolExec, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(400, badBoolResp.statusCode(), "dryRun 非布尔必须返回 HTTP 400 而非 500");

			String badKickExec = "{\"repairId\":\"tdlv\",\"playerId\":" + testPid + ",\"kickAfterRepair\":123,\"reason\":\"type guard\"}";
			HttpResponse<String> badKickResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(badKickExec, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(400, badKickResp.statusCode(), "kickAfterRepair 非布尔必须返回 HTTP 400 而非 500");

			String badIntBatch = "{\"repairId\":\"tdlv\",\"playerIds\":[" + testPid + "],\"throttleMs\":\"abc\",\"reason\":\"type guard\"}";
			HttpResponse<String> badIntResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(badIntBatch, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(400, badIntResp.statusCode(), "throttleMs 非整数必须返回 HTTP 400 而非 500");

			String badFailFastBatch = "{\"repairId\":\"tdlv\",\"playerIds\":[" + testPid + "],\"failFast\":\"yes\",\"reason\":\"type guard\"}";
			HttpResponse<String> badFailFastResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(badFailFastBatch, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(400, badFailFastResp.statusCode(), "failFast 非布尔必须返回 HTTP 400 而非 500");

			var typeErrAudit = GmAuditLogService.getInstance().query("carol", "/gm-console/api/ops/repair/", null, true, 20);
			long typeErrCount = ((java.util.List<?>) typeErrAudit.get("records")).stream()
					.filter(java.util.Map.class::isInstance)
					.filter(r -> String.valueOf(((java.util.Map<?, ?>) r).get("summary")).contains("必须为"))
					.count();
			Assertions.assertTrue(typeErrCount >= 4,
					"JSON 类型不匹配拦截必须写入 GmAuditLogService, actual=" + typeErrCount);

			// 5. dataFix playerId=0 一致性：普通算子拒绝 0 (400)，dataFix 允许 0 路由进入 OpsRepairService
			HttpResponse<String> zeroTdlvResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString("{\"repairId\":\"tdlv\",\"playerId\":0,\"reason\":\"zero check\"}", StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(400, zeroTdlvResp.statusCode());

			HttpResponse<String> zeroDataFixResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/execute"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString("{\"repairId\":\"dataFix\",\"playerId\":0,\"params\":{\"methodName\":\"noSuchMethod\"},\"reason\":\"dataFix zero\"}", StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, zeroDataFixResp.statusCode());
			JsonNode zeroDataFixNode = MAPPER.readTree(zeroDataFixResp.body());
			Assertions.assertFalse(zeroDataFixNode.path("ok").asBoolean());
			Assertions.assertTrue(zeroDataFixNode.path("summary").asText().contains("DataFixManager"));

			// 6. 批量 DryRun 提交 + READONLY 轮询进度完成
			String batchPayload = "{\"repairId\":\"tdlv\",\"playerIds\":[" + testPid + "," + testPid + "],\"params\":{\"level\":18},\"reason\":\"http batch dryrun\",\"dryRun\":true,\"throttleMs\":0}";
			HttpResponse<String> batchResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch"))
							.header("X-GM-Token", "tok_rep").header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(batchPayload, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, batchResp.statusCode());
			JsonNode batchNode = MAPPER.readTree(batchResp.body());
			Assertions.assertTrue(batchNode.path("ok").asBoolean(), batchResp.body());
			String batchId = batchNode.path("data").path("batchId").asText();
			Assertions.assertFalse(batchId.isBlank());

			JsonNode finalBatchStatus = null;
			long deadline = System.currentTimeMillis() + 5000;
			while (System.currentTimeMillis() < deadline) {
				HttpResponse<String> statusResp = httpClient.send(
						HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/ops/repair/batch/" + batchId))
								.header("X-GM-Token", "tok_ro").GET().build(),
						HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
				Assertions.assertEquals(200, statusResp.statusCode());
				finalBatchStatus = MAPPER.readTree(statusResp.body()).path("data");
				if (finalBatchStatus.path("terminal").asBoolean()) {
					break;
				}
				Thread.sleep(30);
			}
			Assertions.assertNotNull(finalBatchStatus);
			Assertions.assertEquals("COMPLETED", finalBatchStatus.path("status").asText());
			Assertions.assertEquals(1, finalBatchStatus.path("successCount").asInt());
			Assertions.assertEquals(1, finalBatchStatus.path("duplicateRemovedCount").asInt());
		} finally {
			prodServer.stop().toCompletionStage().toCompletableFuture().get();
			testPlayer.cancelAllTimer();
			try {
				PlayerManager.getInstance().deletePlayer(testPlayer);
			} catch (Throwable ignored) {
			}
		}
	}

	@Test
	public void testProductionCorsTighteningAndBodyLimitEnforcement() throws Exception {
		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		System.setProperty(GmSecurityPolicy.PROP_OPS_TOKEN, "cors-test-token");
		System.clearProperty(GmSecurityPolicy.PROP_HTTP_ALLOWED_ORIGINS);

		GmWebConsoleServer prodServer = new GmWebConsoleServer(vertx);
		int port = prodServer.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();
		String base = "http://127.0.0.1:" + port;
		try {
			// 1. PRODUCTION 未配置 allowedOrigins 时绝不输出 Access-Control-Allow-Origin: *
			HttpResponse<String> noWhitelistResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/bootstrap"))
							.header("X-GM-Token", "cors-test-token")
							.header("Origin", "https://evil.example.com")
							.GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, noWhitelistResp.statusCode());
			Assertions.assertTrue(noWhitelistResp.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
					"PRODUCTION 默认同源绝不可输出 Access-Control-Allow-Origin");

			// 2. 配置精确白名单（忽略含 * 的非法项）：合法 Origin 精确回写 + Vary: Origin，非法 Origin 拒绝回写
			System.setProperty(GmSecurityPolicy.PROP_HTTP_ALLOWED_ORIGINS, "https://ops.game.internal, *");
			HttpResponse<String> allowedResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/bootstrap"))
							.header("X-GM-Token", "cors-test-token")
							.header("Origin", "https://ops.game.internal")
							.GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, allowedResp.statusCode());
			Assertions.assertEquals("https://ops.game.internal",
					allowedResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
			Assertions.assertEquals("Origin",
					allowedResp.headers().firstValue("Vary").orElse(""));

			HttpResponse<String> disallowedResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/bootstrap"))
							.header("X-GM-Token", "cors-test-token")
							.header("Origin", "https://attacker.example.com")
							.GET().build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(200, disallowedResp.statusCode());
			Assertions.assertTrue(disallowedResp.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
					"未命中白名单的 Origin 绝不可回写 Access-Control-Allow-Origin");

			// 3. 普通 API 超过 4MB BodyHandler 上限返回 413
			String oversized = "{\"reason\":\"" + "x".repeat(4 * 1024 * 1024 + 2048) + "\"}";
			HttpResponse<String> tooLargeResp = httpClient.send(
					HttpRequest.newBuilder().uri(URI.create(base + "/gm-console/api/execute"))
							.header("X-GM-Token", "cors-test-token")
							.header("Content-Type", "application/json")
							.POST(HttpRequest.BodyPublishers.ofString(oversized, StandardCharsets.UTF_8)).build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			Assertions.assertEquals(413, tooLargeResp.statusCode(), "超过 4MB 的普通 API 请求体必须返回 413");
		} finally {
			System.clearProperty(GmSecurityPolicy.PROP_HTTP_ALLOWED_ORIGINS);
			System.clearProperty(GmSecurityPolicy.PROP_OPS_TOKEN);
			prodServer.stop().toCompletionStage().toCompletableFuture().get();
		}
	}
}
