package cn.game.games.net.game.gm;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
import cn.game.core.exception.LogicException;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClassLoader;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchState;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.net.game.gm.web.OpsCustomPanelService;
import io.vertx.core.Vertx;

/**
 * M1 uiSchema 净化防 Metaspace 泄漏 + M3 生产沙箱 iframe 自定义 HTML 运维面板完整安全验证：
 * <ul>
 *   <li>uiSchema 非法非 JDK 自定义类型拒绝加载，合法 uiSchema 卸载后 ClassLoader 可被 GC；</li>
 *   <li>PRODUCTION 下既有 /gm-console/api/panels 与 /gm-console/panels/* 继续硬禁用零回归；</li>
 *   <li>gm.ops.customPanelEnabled 默认关闭 Fail-Closed；开启后非 ADMIN 403；</li>
 *   <li>短效一次性 ticket 单次消费即失效（二次复用 403）、响应含完整 HTTP CSP + meta CSP + nosniff + no-referrer + no-store；</li>
 *   <li>恶意外部 script/link/iframe/refresh/javascript: HTML 在加载阶段被拦截；</li>
 *   <li>Node.js vm 行为测试验证 index.html 沙箱属性（无 allow-same-origin）、channelNonce 校验、repairIds 越权拦截、
 *       宿主强制锁定 expectedPatchSha256 与非 DryRun 强二次确认弹窗。</li>
 * </ul>
 * (A-004, A-007, A-014, A-015, A-016)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsCustomPanelServiceTest M3沙箱面板、一次性Ticket、双重CSP与uiSchema净化测试")
public class OpsCustomPanelServiceTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@TempDir
	Path tempRoot;

	private Vertx vertx;
	private GmWebConsoleServer server;
	private HttpClient httpClient;
	private String baseUrl;
	private Path buildDir;

	@BeforeEach
	public void setUp() throws Exception {
		ClassManager.getInstance().init();
		buildDir = tempRoot.resolve("build");
		Files.createDirectories(buildDir);

		HotRepairPatchRegistry.getInstance().clearForTest();
		OpsCustomPanelService.getInstance().clearForTest();

		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		System.setProperty(GmSecurityPolicy.PROP_RBAC_TOKENS,
				"alice:READONLY:tok_ro, carol:REPAIR:tok_rep, dave:ADMIN:tok_adm");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.clearProperty(GmSecurityPolicy.PROP_OPS_CUSTOM_PANEL_ENABLED);

		vertx = Vertx.vertx();
		httpClient = HttpClient.newHttpClient();
		server = new GmWebConsoleServer(vertx);
		int port = server.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get();
		baseUrl = "http://127.0.0.1:" + port;
	}

	@AfterEach
	public void tearDown() throws Exception {
		if (server != null) {
			server.stop().toCompletionStage().toCompletableFuture().get();
		}
		if (vertx != null) {
			vertx.close().toCompletionStage().toCompletableFuture().get();
		}
		HotRepairPatchRegistry.getInstance().clearForTest();
		OpsCustomPanelService.getInstance().clearForTest();
		System.clearProperty(ServerContext.SERVER_RUN_MODE);
		System.clearProperty(GmSecurityPolicy.PROP_RBAC_TOKENS);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_OPS_CUSTOM_PANEL_ENABLED);
		Field modeField = ServerContext.class.getDeclaredField("runMode");
		modeField.setAccessible(true);
		modeField.set(ServerContext.getInstance(), RunMode.DEV);
	}

	@Test
	@DisplayName("1. HotRepairPatch.uiSchema() 非 JDK 自定义类型拒绝加载 + 合法 uiSchema 卸载后 ClassLoader 可被 GC")
	public void testUiSchemaSanitizationAndGc() throws Exception {
		// 1a) 返回补丁自定义类实例 -> 加载阶段直接拒绝防 Metaspace 泄漏
		String badFqcn = "cn.game.games.net.game.gm.repair.patch.impl.BadUiSchemaPatch";
		String badSrc = """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.*;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class BadUiSchemaPatch implements HotRepairPatch {
				    public static class CustomLeakyMarker {}
				    @Override public String repairId() { return "patchBadUiSchema"; }
				    @Override public String description() { return "bad uiSchema"; }
				    @Override public List<String> requiredParams() { return List.of(); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public Map<String, Object> uiSchema() {
				        return Map.of("leaky", new CustomLeakyMarker());
				    }
				    @Override public String apply(Player p, Map<String, Object> params) { return "ok"; }
				}
				""";
		BuiltJar badJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, tempRoot.resolve("bad-ui.jar"), Map.of(badFqcn, badSrc), List.of(badFqcn), null);
		byte[] badBytes = Files.readAllBytes(badJar.jarPath());
		Assertions.assertThrows(LogicException.class,
				() -> HotRepairPatchRegistry.getInstance().loadPatchFromBytes(badJar.fileName(), badBytes, badJar.sha256(), "dave"),
				"uiSchema 返回非 JDK 自定义类必须被拒绝");

		// 1b) 合法纯 JDK uiSchema 加载成功，卸载后 ClassLoader 可被 GC
		String goodFqcn = "cn.game.games.net.game.gm.repair.patch.impl.GoodUiSchemaPatch";
		String goodSrc = """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.*;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class GoodUiSchemaPatch implements HotRepairPatch {
				    @Override public String repairId() { return "patchGoodUiSchema"; }
				    @Override public String description() { return "good uiSchema"; }
				    @Override public List<String> requiredParams() { return List.of("cnt"); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public Map<String, Object> uiSchema() {
				        return Map.of("title", "测试表单", "fields", List.of(
				                Map.of("name", "cnt", "label", "数量", "type", "number", "required", true, "default", 10)));
				    }
				    @Override public String apply(Player p, Map<String, Object> params) { return "ok"; }
				}
				""";
		BuiltJar goodJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, tempRoot.resolve("good-ui.jar"), Map.of(goodFqcn, goodSrc), List.of(goodFqcn), null);
		byte[] goodBytes = Files.readAllBytes(goodJar.jarPath());
		HotRepairPatchBundle bundle = HotRepairPatchRegistry.getInstance()
				.loadPatchFromBytes(goodJar.fileName(), goodBytes, goodJar.sha256(), "dave");
		WeakReference<HotRepairPatchClassLoader> clRef = new WeakReference<>(bundle.getClassLoader());
		Assertions.assertEquals("测试表单", bundle.getOperator("patchGoodUiSchema").getUiSchema().get("title"));

		HotRepairPatchRegistry.getInstance().unloadLocalPatch(bundle.getPatchId(), "dave");
		long deadline = System.currentTimeMillis() + 5000;
		while (bundle.getState() != HotRepairPatchState.UNLOADED && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		bundle = null;
		for (int i = 0; i < 20 && clRef.get() != null; i++) {
			System.gc();
			Thread.sleep(30);
		}
		Assertions.assertNull(clRef.get(), "带合法 uiSchema 的补丁卸载后 ClassLoader 必须可被 GC 回收");
	}

	@Test
	@DisplayName("2. M3 生产沙箱面板：开关默认关闭、非ADMIN 403、一次性Ticket单消费、双重CSP、恶意HTML拦截与开发期面板零回归")
	public void testSandboxPanelTicketCspValidationAndDevPanelIsolation() throws Exception {
		// 2a) 恶意 HTML（外链 script/link/iframe/meta refresh/javascript:）在加载阶段被拒
		List<String> maliciousHtmls = List.of(
				"<script src=\"https://evil.com/x.js\"></script>",
				"<link rel=\"stylesheet\" href=\"https://evil.com/a.css\">",
				"<iframe src=\"about:blank\"></iframe>",
				"<meta http-equiv=\"refresh\" content=\"0;url=https://evil.com\">",
				"<a href=\"javascript:alert(1)\">click</a>");
		for (String badHtml : maliciousHtmls) {
			Assertions.assertThrows(LogicException.class,
					() -> OpsCustomPanelService.validatePanelHtmlContent("bad", badHtml),
					"恶意 HTML 必须被静态拒绝: " + badHtml);
		}

		// 2b) 构造携带安全自定义面板的热补丁并加载
		String fqcn = "cn.game.games.net.game.gm.repair.patch.impl.PanelHostPatch";
		String src = """
				package cn.game.games.net.game.gm.repair.patch.impl;
				import java.util.*;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class PanelHostPatch implements HotRepairPatch {
				    @Override public String repairId() { return "patchWithPanel"; }
				    @Override public String description() { return "带沙箱面板的热补丁"; }
				    @Override public List<String> requiredParams() { return List.of(); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public String apply(Player p, Map<String, Object> params) { return "ok"; }
				}
				""";
		String safePanelHtml = "<!DOCTYPE html><html><head><title>Ops Panel</title></head><body><h1>Safe Ops Panel</h1><script>window.addEventListener('message', e => {});</script></body></html>";
		BuiltJar panelJar = HotRepairPatchTestBuilder.buildPatchJar(
				buildDir, tempRoot.resolve("with-panel.jar"), Map.of(fqcn, src), List.of(fqcn),
				Map.of("META-INF/ops-panels/main.html", safePanelHtml.getBytes(StandardCharsets.UTF_8)));
		HotRepairPatchBundle bundle = HotRepairPatchRegistry.getInstance().loadPatchFromBytes(
				panelJar.fileName(), Files.readAllBytes(panelJar.jarPath()), panelJar.sha256(), "dave");
		String patchId = bundle.getPatchId();

		// 2c) 开关默认 false 时拒绝签发 ticket（403）
		Assertions.assertFalse(GmSecurityPolicy.isOpsCustomPanelEnabled());
		HttpResponse<String> disabledResp = sendPost("/gm-console/api/ops/panels/" + patchId + "/main/ticket", "tok_adm", "{}");
		Assertions.assertEquals(403, disabledResp.statusCode());

		// 2d) 开启开关后：非 ADMIN (READONLY / REPAIR) 返回 403
		System.setProperty(GmSecurityPolicy.PROP_OPS_CUSTOM_PANEL_ENABLED, "true");
		Assertions.assertEquals(403, sendPost("/gm-console/api/ops/panels/" + patchId + "/main/ticket", "tok_ro", "{}").statusCode());
		Assertions.assertEquals(403, sendPost("/gm-console/api/ops/panels/" + patchId + "/main/ticket", "tok_rep", "{}").statusCode());

		// 2e) 开发期 /gm-console/api/panels 与 /gm-console/panels/* 在 PRODUCTION 下继续保持硬禁用无回归
		HttpResponse<String> devPanelsList = sendGet("/gm-console/api/panels", "tok_adm");
		Assertions.assertEquals(200, devPanelsList.statusCode());
		Assertions.assertEquals(0, MAPPER.readTree(devPanelsList.body()).path("data").size());
		HttpResponse<String> devPanelFile = sendGet("/gm-console/panels/anything.html", "tok_adm");
		Assertions.assertEquals(403, devPanelFile.statusCode());

		// 2f) ADMIN 签发短效一次性 ticket -> 不带 X-GM-Token 访问 GET /gm-console/ops-panels/:patchId/:panelId?ticket=... 成功且响应含双重严格 CSP
		HttpResponse<String> ticketResp = sendPost("/gm-console/api/ops/panels/" + patchId + "/main/ticket", "tok_adm", "{}");
		Assertions.assertEquals(200, ticketResp.statusCode(), ticketResp.body());
		JsonNode td = MAPPER.readTree(ticketResp.body()).path("data");
		String panelUrl = td.path("panelUrl").asText();
		String channelNonce = td.path("channelNonce").asText();
		Assertions.assertFalse(panelUrl.contains(channelNonce), "URL 查询串绝不可暴露 channelNonce");
		Assertions.assertFalse(panelUrl.contains("tok_adm"), "URL 查询串绝不可暴露 X-GM-Token");

		// 第一次消费成功
		HttpResponse<String> panelResp = sendGet(panelUrl, null);
		Assertions.assertEquals(200, panelResp.statusCode(), panelResp.body());
		Assertions.assertEquals(OpsCustomPanelService.STRICT_CSP_POLICY,
				panelResp.headers().firstValue("Content-Security-Policy").orElse(""));
		Assertions.assertEquals("nosniff", panelResp.headers().firstValue("X-Content-Type-Options").orElse(""));
		Assertions.assertEquals("no-referrer", panelResp.headers().firstValue("Referrer-Policy").orElse(""));
		Assertions.assertEquals("no-store", panelResp.headers().firstValue("Cache-Control").orElse(""));
		Assertions.assertTrue(panelResp.body().contains("<meta http-equiv=\"Content-Security-Policy\""), "HTML 必须注入 meta CSP");
		Assertions.assertTrue(panelResp.body().contains("default-src 'none'"));
		Assertions.assertTrue(panelResp.body().contains("connect-src 'none'"));

		// 第二次复用同一 ticket 必须 403 拒绝（一次性消费）
		HttpResponse<String> replayResp = sendGet(panelUrl, null);
		Assertions.assertEquals(403, replayResp.statusCode(), "一次性 ticket 二次复用必须返回 403");
	}

	@Test
	@DisplayName("3. 前端契约与 Node.js vm 行为测试：无 allow-same-origin、channelNonce/repairIds/SHA 绑定与强二次确认门禁")
	public void testIndexHtmlSandboxIframeAndPostMessageProxyContract() throws Exception {
		HttpResponse<String> htmlResp = sendGet("/gm-console", null);
		Assertions.assertEquals(200, htmlResp.statusCode());
		String html = htmlResp.body();

		Assertions.assertTrue(html.contains("sandbox=\"allow-scripts\""), "必须强制使用 sandbox=\"allow-scripts\"");
		Assertions.assertFalse(html.contains("allow-same-origin\" src=\"${escapeHtmlInline(td.panelUrl)}"),
				"沙箱 iframe 绝不可包含 allow-same-origin");
		// 确认 opsCustomPanelFrame 的 sandbox 属性中不含 allow-same-origin
		int iframeIdx = html.indexOf("id=\"opsCustomPanelFrame\"");
		Assertions.assertTrue(iframeIdx > 0);
		String iframeSnippet = html.substring(iframeIdx, Math.min(html.length(), iframeIdx + 260));
		Assertions.assertTrue(iframeSnippet.contains("sandbox=\"allow-scripts\""));
		Assertions.assertFalse(iframeSnippet.contains("allow-same-origin"));
		Assertions.assertFalse(iframeSnippet.contains("allow-forms"));
		Assertions.assertFalse(iframeSnippet.contains("allow-popups"));
		Assertions.assertFalse(iframeSnippet.contains("allow-top-navigation"));

		// 在 Node.js vm 中直接运行 index.html 的 postMessage 代理函数做行为级安全断言
		int startIdx = html.indexOf("const opsRepairState = {");
		int endIdx = html.indexOf("function opsRenderAuditView()");
		Assertions.assertTrue(startIdx > 0 && endIdx > startIdx);
		String repairScript = html.substring(startIdx, endIdx);

		Path jsFile = tempRoot.resolve("verify-m3-proxy.mjs");
		String harness = """
			import vm from 'node:vm';
			import assert from 'node:assert/strict';

			const SHA_LOCKED = 'b'.repeat(64);
			const NONCE = 'nonce_secret_123456';
			const fakeFrameWin = { messages: [], postMessage(m) { this.messages.push(m); } };
			const apiCalls = [];
			let confirmReturn = false;
			const confirmPrompts = [];

			const sandbox = {
			  console,
			  bootstrapData: { principal: { role: 'ADMIN', operator: 'dave' } },
			  activeOpsSubTab: 'repair',
			  window: {
			    confirm: (msg) => { confirmPrompts.push(String(msg)); return confirmReturn; },
			    prompt: () => 'reason'
			  },
			  document: { getElementById: () => null, querySelectorAll: () => [] },
			  escapeHtmlInline: (s) => String(s ?? ''),
			  showToast() {},
			  switchOpsSubTab() {},
			  async apiRequest(url, method = 'GET', body = null) {
			    apiCalls.push({ url, method, body });
			    return { ok: true, data: {} };
			  }
			};
			vm.createContext(sandbox);
			vm.runInContext(SCRIPT_SOURCE, sandbox);

			sandbox.__activePanel = {
			  contentWindow: fakeFrameWin,
			  patchId: 'demo.jar@bbbbbbbbbbbb',
			  panelId: 'main',
			  channelNonce: NONCE,
			  expectedPatchSha256: SHA_LOCKED,
			  repairIds: ['patchAllowedOp']
			};
			vm.runInContext('opsRepairState.activeCustomPanel = __activePanel;', sandbox);

			// 1) 非法 source 拒绝
			const r1 = await sandbox.opsHandleCustomPanelMessage({ source: {}, data: { channelNonce: NONCE, action: 'repair.dryRun' } });
			assert.equal(r1.error, 'SOURCE_MISMATCH');

			// 2) 非法 channelNonce 拒绝
			const r2 = await sandbox.opsHandleCustomPanelMessage({ source: fakeFrameWin, data: { channelNonce: 'wrong', action: 'repair.dryRun' } });
			assert.equal(r2.error, 'INVALID_CHANNEL_NONCE');

			// 3) 非法 action 拒绝
			const r3 = await sandbox.opsHandleCustomPanelMessage({ source: fakeFrameWin, data: { channelNonce: NONCE, action: 'gm.execRaw' } });
			assert.equal(r3.error, 'FORBIDDEN_ACTION');

			// 4) 越界 repairId 拒绝
			const r4 = await sandbox.opsHandleCustomPanelMessage({
			  source: fakeFrameWin,
			  data: { channelNonce: NONCE, action: 'repair.dryRun', repairId: 'tdlv', playerId: 1001, reason: 'x' }
			});
			assert.equal(r4.error, 'REPAIR_ID_OUT_OF_PATCH_SCOPE');

			// 5) 非 DryRun 写操作缺少 reason 拒绝
			const r5 = await sandbox.opsHandleCustomPanelMessage({
			  source: fakeFrameWin,
			  data: { channelNonce: NONCE, action: 'repair.execute', repairId: 'patchAllowedOp', playerId: 1001, reason: '  ' }
			});
			assert.equal(r5.error, 'MISSING_REASON');

			// 6) 非 DryRun 写操作弹窗取消 -> 阻止调用后端
			confirmReturn = false;
			const r6 = await sandbox.opsHandleCustomPanelMessage({
			  source: fakeFrameWin,
			  data: { channelNonce: NONCE, action: 'repair.execute', repairId: 'patchAllowedOp', playerId: 1001, reason: '工单#1', expectedPatchSha256: 'c'.repeat(64) }
			});
			assert.equal(r6.error, 'USER_CANCELLED_CONFIRMATION');
			assert.equal(apiCalls.length, 0, '取消确认弹窗绝不可触发后端写请求');

			// 7) 确认弹窗放行 -> 宿主强行覆写 expectedPatchSha256 为锁定值，绝不信任 iframe 传入的篡改 SHA
			confirmReturn = true;
			const r7 = await sandbox.opsHandleCustomPanelMessage({
			  source: fakeFrameWin,
			  data: { channelNonce: NONCE, action: 'repair.execute', repairId: 'patchAllowedOp', playerId: 1001, reason: '工单#1', expectedPatchSha256: 'c'.repeat(64) }
			});
			assert.equal(r7.ok, true);
			assert.equal(apiCalls.length, 1);
			assert.equal(apiCalls[0].body.expectedPatchSha256, SHA_LOCKED, '宿主必须强制覆写锁定 expectedPatchSha256');
			assert.equal(confirmPrompts.length, 2);
			assert.ok(confirmPrompts[1].includes(SHA_LOCKED), '二次确认弹窗必须展示锁定 SHA-256');
			console.log('M3_PROXY_CONTRACT_PASS');
			""".replace("SCRIPT_SOURCE", MAPPER.writeValueAsString(repairScript));

		Files.writeString(jsFile, harness, StandardCharsets.UTF_8);
		Process proc = new ProcessBuilder("node", jsFile.toAbsolutePath().toString())
				.redirectErrorStream(true)
				.start();
		String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		int code = proc.waitFor();
		Assertions.assertEquals(0, code, "Node.js M3 代理契约测试失败: " + out);
		Assertions.assertTrue(out.contains("M3_PROXY_CONTRACT_PASS"), out);
	}

	private HttpResponse<String> sendGet(String path, String token) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).GET();
		if (token != null) b.header("X-GM-Token", token);
		return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private HttpResponse<String> sendPost(String path, String token, String body) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder()
				.uri(URI.create(baseUrl + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
		if (token != null) b.header("X-GM-Token", token);
		return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}
}
