package cn.game.games.net.game.gm.hotupdate;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.games.net.game.gm.GmAuditLogService;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.hotupdate.HotUpdateTestCompiler.FakeClassRedefiner;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import io.vertx.core.Vertx;

/**
 * GM Web 控制台代码热更新 HTTP API 安全门禁、RBAC 403、参数/跳步/篡改 400、状态脱敏与持久化审计测试 (A-007, A-009)。
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("HotUpdateWebConsoleSecurityTest 控制台热更新 API 安全门禁与脱敏集成测试")
public class HotUpdateWebConsoleSecurityTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@TempDir
	Path tempRoot;

	private Vertx vertx;
	private GmWebConsoleServer server;
	private HttpClient httpClient;
	private String baseUrl;
	private Path hotUpdateDir;
	private Path auditFile;
	private URLClassLoader hostLoader;
	private ClassLoader previousManagerLoader;

	@BeforeEach
	public void setUp() throws Exception {
		hotUpdateDir = tempRoot.resolve("secret-hotupdate-dir");
		auditFile = tempRoot.resolve("hotupdate-web-audit.jsonl");
		Files.createDirectories(hotUpdateDir);

		GmAuditLogService.getInstance().clearMemoryForTest();
		CodeHotUpdateManager.getInstance().clearForTest();
		HotUpdateClusterCoordinator.getInstance().clearTokensForTest();

		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		ServerContext.getInstance().setServerId("game_hu_web_test");
		System.setProperty(GmSecurityPolicy.PROP_RBAC_TOKENS,
				"alice:READONLY:tok_ro, bob:OPERATOR:tok_op, carol:REPAIR:tok_rep, dave:ADMIN:tok_adm");
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR, hotUpdateDir.toAbsolutePath().toString());
		System.setProperty(GmAuditLogService.PROP_AUDIT_FILE, auditFile.toAbsolutePath().toString());
		// 默认保持 gm.hotupdate.enabled 未启用以测试 Fail-Closed
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED);

		vertx = Vertx.vertx();
		httpClient = HttpClient.newHttpClient();
		server = new GmWebConsoleServer(vertx);
		int port = server.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();
		baseUrl = "http://127.0.0.1:" + port;
	}

	@AfterEach
	public void tearDown() throws Exception {
		HotUpdateInstrumentationBridge.setOverrideForTest(null);
		if (previousManagerLoader != null) {
			setManagerHostLoader(previousManagerLoader);
			previousManagerLoader = null;
		}
		if (hostLoader != null) {
			hostLoader.close();
		}
		if (server != null) {
			server.stop().toCompletionStage().toCompletableFuture().get();
		}
		if (vertx != null) {
			vertx.close().toCompletionStage().toCompletableFuture().get();
		}
		CodeHotUpdateManager.getInstance().clearForTest();
		HotUpdateClusterCoordinator.getInstance().clearTokensForTest();
		System.clearProperty(ServerContext.SERVER_RUN_MODE);
		System.clearProperty(GmSecurityPolicy.PROP_RBAC_TOKENS);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_HOTUPDATE_DIR);
		System.clearProperty(GmAuditLogService.PROP_AUDIT_FILE);
		Field modeField = ServerContext.class.getDeclaredField("runMode");
		modeField.setAccessible(true);
		modeField.set(ServerContext.getInstance(), RunMode.DEV);
	}

	private void setManagerHostLoader(ClassLoader loader) throws Exception {
		Field f = CodeHotUpdateManager.class.getDeclaredField("hostClassLoader");
		f.setAccessible(true);
		f.set(CodeHotUpdateManager.getInstance(), loader);
	}

	@Test
	@DisplayName("1. 默认关闭 400、非 ADMIN 403、缺 reason/跳步/篡改 SHA 400、/status 脱敏与完整 HTTP 热更回滚审计闭环")
	public void testFullSecurityGatesDesensitizationAndAudit() throws Exception {
		// 0) 校验前端工作台包含独立代码热更新子页签与全部关键 API 路径
		HttpResponse<String> htmlResp = sendGet("/gm-console", null);
		Assertions.assertEquals(200, htmlResp.statusCode());
		String html = htmlResp.body();
		Assertions.assertTrue(html.contains("data-ops-tab=\"hotupdate\""));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/status"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/available"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/dryrun"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/apply"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/rollback"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/hotupdate/audit"));

		// 1) 未带 Token -> 401
		Assertions.assertEquals(401, sendGet("/gm-console/api/ops/hotupdate/status?cluster=false", null).statusCode());

		// 2) READONLY 允许访问 GET /status 且严格脱敏不泄露本地物理路径
		HttpResponse<String> statusResp = sendGet("/gm-console/api/ops/hotupdate/status?cluster=false", "tok_ro");
		Assertions.assertEquals(200, statusResp.statusCode());
		Assertions.assertFalse(statusResp.body().contains("secret-hotupdate-dir"), "GET /status 不得泄露物理目录路径");
		JsonNode statusJson = MAPPER.readTree(statusResp.body());
		Assertions.assertEquals("GAME_CLUSTER", statusJson.path("data").path("scope").asText());
		Assertions.assertFalse(statusJson.path("data").path("enabled").asBoolean());

		// 3) 非 ADMIN 角色调用高危接口 -> 403
		for (String nonAdminToken : new String[] { "tok_ro", "tok_op", "tok_rep" }) {
			Assertions.assertEquals(403, sendGet("/gm-console/api/ops/hotupdate/available", nonAdminToken).statusCode());
			Assertions.assertEquals(403, sendPost("/gm-console/api/ops/hotupdate/dryrun", nonAdminToken,
					"{\"artifactName\":\"a.zip\",\"expectedSha256\":\"" + "a".repeat(64) + "\",\"reason\":\"test\"}").statusCode());
			Assertions.assertEquals(403, sendPost("/gm-console/api/ops/hotupdate/apply", nonAdminToken,
					"{\"artifactName\":\"a.zip\",\"expectedSha256\":\"" + "a".repeat(64) + "\",\"dryRunToken\":\"t\",\"reason\":\"test\"}").statusCode());
			Assertions.assertEquals(403, sendPost("/gm-console/api/ops/hotupdate/rollback", nonAdminToken,
					"{\"mode\":\"PREVIOUS\",\"reason\":\"test\"}").statusCode());
		}

		// 4) 开关默认关闭时 ADMIN 调用 dryrun / apply -> 400
		String validDummyBody = "{\"artifactName\":\"a.zip\",\"expectedSha256\":\"" + "a".repeat(64) + "\",\"dryRunToken\":\"t\",\"reason\":\"test\"}";
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/hotupdate/dryrun", "tok_adm", validDummyBody).statusCode());
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/hotupdate/apply", "tok_adm", validDummyBody).statusCode());

		// 5) 开启开关 + 注入 FakeClassRedefiner 完成完整 HTTP 链路验证
		System.setProperty(GmSecurityPolicy.PROP_HOTUPDATE_ENABLED, "true");
		String fqcn = "cn.game.games.demo.WebHotTarget";
		String relPath = "cn/game/games/demo/WebHotTarget.class";
		Path compileV0 = tempRoot.resolve("web_v0");
		byte[] v0 = HotUpdateTestCompiler.compileSingle(compileV0, fqcn,
				"package cn.game.games.demo; public class WebHotTarget { public int x() { return 1; } }");
		byte[] v1 = HotUpdateTestCompiler.compileSingle(tempRoot.resolve("web_v1"), fqcn,
				"package cn.game.games.demo; public class WebHotTarget { public int x() { return 2; } }");
		byte[] zipV1 = HotUpdateTestCompiler.buildZipBytes(Map.of(relPath, v1));
		Files.write(hotUpdateDir.resolve("web-v1.zip"), zipV1);
		String zipSha = HotUpdateArtifactLoader.sha256Hex(zipV1);

		hostLoader = HotUpdateTestCompiler.createIsolatedLoader(compileV0.resolve("out"));
		Class<?> targetClass = hostLoader.loadClass(fqcn);
		FakeClassRedefiner fake = new FakeClassRedefiner();
		fake.registerLoadedClass(targetClass, v0);
		HotUpdateInstrumentationBridge.setOverrideForTest(fake);

		Field loaderField = CodeHotUpdateManager.class.getDeclaredField("hostClassLoader");
		loaderField.setAccessible(true);
		previousManagerLoader = (ClassLoader) loaderField.get(CodeHotUpdateManager.getInstance());
		setManagerHostLoader(hostLoader);

		// 缺少 reason -> 400
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/hotupdate/dryrun", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + zipSha + "\",\"reason\":\"\"}").statusCode());

		// 跳步直接 Apply（无有效 token）-> 400
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/hotupdate/apply", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + zipSha + "\",\"dryRunToken\":\"fake-token\",\"reason\":\"skip dryrun\"}").statusCode());

		// ADMIN 扫描受控目录
		HttpResponse<String> availResp = sendGet("/gm-console/api/ops/hotupdate/available", "tok_adm");
		Assertions.assertEquals(200, availResp.statusCode());
		Assertions.assertTrue(availResp.body().contains("web-v1.zip"));
		Assertions.assertTrue(availResp.body().contains(zipSha));

		// Phase 1 DryRun 成功签发 token
		HttpResponse<String> drResp = sendPost("/gm-console/api/ops/hotupdate/dryrun", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + zipSha + "\",\"reason\":\"ticket-1001\"}");
		Assertions.assertEquals(200, drResp.statusCode(), drResp.body());
		String dryRunToken = MAPPER.readTree(drResp.body()).path("data").path("dryRunToken").asText();
		Assertions.assertFalse(dryRunToken.isBlank());

		// 篡改 expectedSha256 后提交 Apply -> 400（且消耗该令牌）
		HttpResponse<String> tamperResp = sendPost("/gm-console/api/ops/hotupdate/apply", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + "b".repeat(64)
						+ "\",\"dryRunToken\":\"" + dryRunToken + "\",\"reason\":\"tamper\"}");
		Assertions.assertEquals(400, tamperResp.statusCode());

		// 重新 DryRun -> 正常 Apply -> Rollback(BASELINE)
		HttpResponse<String> drResp2 = sendPost("/gm-console/api/ops/hotupdate/dryrun", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + zipSha + "\",\"reason\":\"ticket-1002\"}");
		Assertions.assertEquals(200, drResp2.statusCode());
		String token2 = MAPPER.readTree(drResp2.body()).path("data").path("dryRunToken").asText();

		HttpResponse<String> apResp = sendPost("/gm-console/api/ops/hotupdate/apply", "tok_adm",
				"{\"artifactName\":\"web-v1.zip\",\"expectedSha256\":\"" + zipSha
						+ "\",\"dryRunToken\":\"" + token2 + "\",\"reason\":\"ticket-1002 apply\"}");
		Assertions.assertEquals(200, apResp.statusCode(), apResp.body());
		Assertions.assertEquals(HotUpdateArtifactLoader.sha256Hex(v1), fake.getLiveSha256(targetClass));

		HttpResponse<String> rbResp = sendPost("/gm-console/api/ops/hotupdate/rollback", "tok_adm",
				"{\"mode\":\"BASELINE\",\"reason\":\"ticket-1002 rollback\"}");
		Assertions.assertEquals(200, rbResp.statusCode(), rbResp.body());
		Assertions.assertEquals(HotUpdateArtifactLoader.sha256Hex(v0), fake.getLiveSha256(targetClass));

		// 查询审计接口并校验落盘 JSONL 包含完整 hotupdate.* 记录
		HttpResponse<String> auditResp = sendGet("/gm-console/api/ops/hotupdate/audit?limit=50", "tok_ro");
		Assertions.assertEquals(200, auditResp.statusCode());
		Assertions.assertTrue(auditResp.body().contains("hotupdate.dryrun"));
		Assertions.assertTrue(auditResp.body().contains("hotupdate.apply"));
		Assertions.assertTrue(auditResp.body().contains("hotupdate.rollback"));
		Assertions.assertTrue(Files.exists(auditFile));
		String diskAudit = Files.readString(auditFile, StandardCharsets.UTF_8);
		Assertions.assertTrue(diskAudit.contains("hotupdate.apply"));
		Assertions.assertTrue(diskAudit.contains("ticket-1002 rollback"));
	}

	private HttpResponse<String> sendGet(String path, String token) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
		if (token != null) {
			builder.header("X-GM-Token", token);
		}
		return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private HttpResponse<String> sendPost(String path, String token, String body) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
		if (token != null) {
			builder.header("X-GM-Token", token);
		}
		return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}
}
