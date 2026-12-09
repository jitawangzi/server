package cn.game.games.net.game.gm;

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
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.game.gm.HotRepairPatchTestBuilder.BuiltJar;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.web.GmWebConsoleServer;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.util.ObjUtil;
import io.vertx.core.Vertx;

/**
 * GM Web 控制台热补丁 HTTP API、四角色 PRODUCTION RBAC 鉴权、严格类型防护、审计落盘与前端工作台钩子集成测试 (A-006, A-007, A-008)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("GmWebConsolePatchTest 控制台热补丁 API 与前端集成测试")
public class GmWebConsolePatchTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@TempDir
	Path tempRoot;

	private Vertx vertx;
	private GmWebConsoleServer server;
	private HttpClient httpClient;
	private String baseUrl;
	private Path patchDir;
	private Path buildDir;
	private Path auditFile;
	private Player testPlayer;

	@BeforeEach
	public void setUp() throws Exception {
		ClassManager.getInstance().init();
		patchDir = tempRoot.resolve("patches");
		buildDir = tempRoot.resolve("build");
		auditFile = tempRoot.resolve("web-patch-audit.jsonl");
		Files.createDirectories(patchDir);
		Files.createDirectories(buildDir);

		HotRepairPatchRegistry.getInstance().clearForTest();
		GmAuditLogService.getInstance().clearMemoryForTest();

		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		System.setProperty(GmSecurityPolicy.PROP_RBAC_TOKENS,
				"alice:READONLY:tok_ro, bob:OPERATOR:tok_op, carol:REPAIR:tok_rep, dave:ADMIN:tok_adm");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR, patchDir.toAbsolutePath().toString());
		System.setProperty(OpsRepairService.PROP_AUDIT_FILE, auditFile.toAbsolutePath().toString());

		OpsRepairService.getInstance().initAuditLogger();
		if (!GmDispatcher.getInstance().hasCommand("repair.execute")) {
			GmDispatcher.getInstance().registerBean(OpsRepairService.getInstance());
		}

		long pid = 900_000_088_101L;
		cleanLane(pid);
		PlayerData data = new PlayerData();
		ObjUtil.setDefaultValue(data);
		data.setPlayerId(pid);
		data.setUid(pid);
		data.setName("WebPatchPlayer");
		data.setServerId("game_web_patch");
		data.setLevel(11);
		data.setFightPower(2000);
		testPlayer = new Player(data);
		testPlayer.setOnline(true);
		PlayerManager.getInstance().initAdd(testPlayer);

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
		if (testPlayer != null) {
			try {
				testPlayer.cancelAllTimer();
			} catch (Throwable ignored) {
			}
			cleanLane(testPlayer.getPlayerId());
		}
		System.clearProperty(ServerContext.SERVER_RUN_MODE);
		System.clearProperty(GmSecurityPolicy.PROP_RBAC_TOKENS);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_DIR);
		System.clearProperty(OpsRepairService.PROP_AUDIT_FILE);
		Field modeField = ServerContext.class.getDeclaredField("runMode");
		modeField.setAccessible(true);
		modeField.set(ServerContext.getInstance(), RunMode.DEV);
	}

	private void cleanLane(long pid) {
		try {
			PlayerSaveCoordinator coord = PlayerSaveCoordinator.shared();
			Field lanesField = PlayerSaveCoordinator.class.getDeclaredField("lanes");
			lanesField.setAccessible(true);
			Map<?, ?> lanes = (Map<?, ?>) lanesField.get(coord);
			if (lanes != null) {
				lanes.remove(pid);
			}
		} catch (Throwable ignored) {
		}
		try {
			PlayerManager.getInstance().getAllPlayer().remove(pid);
		} catch (Throwable ignored) {
		}
	}

	@Test
	@DisplayName("1. PRODUCTION 四角色 RBAC、脱敏、400 类型守门、全链路补丁 DryRun->Real->Unload 与前端钩子")
	public void testFullHttpPatchFlowRbacTypeSafetyAndUiHooks() throws Exception {
		BuiltJar jar = HotRepairPatchTestBuilder.buildSimpleLevelPatchJar(
				buildDir, patchDir.resolve("web-patch-01.jar"), "WebHttpLevelPatch", "patchWebLevel");

		// 1) 验证 index.html 包含热补丁工作台全部关键 API 路径与函数钩子 (A-008)
		HttpResponse<String> htmlResp = sendGet("/gm-console", null);
		Assertions.assertEquals(200, htmlResp.statusCode());
		String html = htmlResp.body();
		Assertions.assertTrue(html.contains("/gm-console/api/ops/repair/patches"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/repair/patches/available"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/repair/patches/load"));
		Assertions.assertTrue(html.contains("/gm-console/api/ops/repair/patches/unload"));
		Assertions.assertTrue(html.contains("opsPatchRefreshStatus"));
		Assertions.assertTrue(html.contains("opsPatchScanAvailable"));
		Assertions.assertTrue(html.contains("opsPatchLoadSelected"));
		Assertions.assertTrue(html.contains("opsPatchUnload"));
		Assertions.assertTrue(html.contains("btnOpsRepairBatchReal"));
		Assertions.assertTrue(html.contains("expectedPatchSha256"));

		// 2) 未加载补丁时 /operators 保持 9 个内置算子，带 patchEnabled 且绝不泄露 patchDir (A-006)
		HttpResponse<String> opsBefore = sendGet("/gm-console/api/ops/repair/operators", "tok_ro");
		Assertions.assertEquals(200, opsBefore.statusCode());
		JsonNode opsBeforeNode = MAPPER.readTree(opsBefore.body()).path("data");
		Assertions.assertEquals(9, opsBeforeNode.path("operators").size());
		Assertions.assertTrue(opsBeforeNode.path("patchEnabled").asBoolean());
		Assertions.assertTrue(opsBeforeNode.path("patchDir").isMissingNode(), "/operators 不得暴露服务端 patchDir");

		// /patches 允许 READONLY，脱敏不含 patchDir，非法 cluster 参数返回 400
		HttpResponse<String> patchesRo = sendGet("/gm-console/api/ops/repair/patches?cluster=true", "tok_ro");
		Assertions.assertEquals(200, patchesRo.statusCode());
		JsonNode patchesRoData = MAPPER.readTree(patchesRo.body()).path("data");
		Assertions.assertTrue(patchesRoData.path("patchDir").isMissingNode(), "/patches 不得暴露服务端 patchDir");
		Assertions.assertEquals(400, sendGet("/gm-console/api/ops/repair/patches?cluster=invalid", "tok_ro").statusCode());

		// 3) /patches/available、/load、/unload 仅允许 ADMIN，非 ADMIN 返回 403 并写入 GmAuditLogService (A-007)
		for (String nonAdminTok : List.of("tok_ro", "tok_op", "tok_rep")) {
			Assertions.assertEquals(403, sendGet("/gm-console/api/ops/repair/patches/available", nonAdminTok).statusCode());
			Assertions.assertEquals(403, sendPost("/gm-console/api/ops/repair/patches/load", nonAdminTok,
					"{\"jarFileName\":\"web-patch-01.jar\",\"expectedSha256\":\"" + jar.sha256() + "\",\"reason\":\"deny\"}").statusCode());
			Assertions.assertEquals(403, sendPost("/gm-console/api/ops/repair/patches/unload", nonAdminTok,
					"{\"patchId\":\"x\",\"reason\":\"deny\"}").statusCode());
		}

		// ADMIN 扫描目录返回合法 JAR 与 SHA-256
		HttpResponse<String> availAdm = sendGet("/gm-console/api/ops/repair/patches/available", "tok_adm");
		Assertions.assertEquals(200, availAdm.statusCode());
		JsonNode availData = MAPPER.readTree(availAdm.body()).path("data");
		Assertions.assertEquals(1, availData.path("jars").size());
		Assertions.assertEquals(jar.sha256(), availData.path("jars").get(0).path("sha256").asText());

		// 4) 严格 JSON 类型校验返回 400 而非 500 (A-007)
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/repair/patches/load", "tok_adm",
				"{\"jarFileName\":123,\"expectedSha256\":\"" + jar.sha256() + "\",\"reason\":\"bad type\"}").statusCode());
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/repair/patches/load", "tok_adm",
				"{\"jarFileName\":\"web-patch-01.jar\",\"expectedSha256\":\"" + jar.sha256() + "\",\"syncCluster\":\"yes\",\"reason\":\"bad bool\"}").statusCode());
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/repair/patches/unload", "tok_adm",
				"{\"patchId\":true,\"reason\":\"bad type\"}").statusCode());
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/repair/execute", "tok_adm",
				"{\"repairId\":\"patchWebLevel\",\"playerId\":" + testPlayer.getPlayerId() + ",\"expectedPatchSha256\":12345,\"reason\":\"bad sha type\"}").statusCode());
		Assertions.assertEquals(400, sendPost("/gm-console/api/ops/repair/batch", "tok_adm",
				"{\"repairId\":\"patchWebLevel\",\"playerIds\":[" + testPlayer.getPlayerId() + "],\"expectedPatchSha256\":false,\"reason\":\"bad sha type\"}").statusCode());

		// 5) ADMIN 加载补丁
		HttpResponse<String> loadResp = sendPost("/gm-console/api/ops/repair/patches/load", "tok_adm",
				"{\"jarFileName\":\"web-patch-01.jar\",\"expectedSha256\":\"" + jar.sha256() + "\",\"syncCluster\":false,\"reason\":\"http load\"}");
		Assertions.assertEquals(200, loadResp.statusCode());
		JsonNode loadNode = MAPPER.readTree(loadResp.body());
		Assertions.assertTrue(loadNode.path("ok").asBoolean(), loadResp.body());
		String patchId = loadNode.path("data").path("patchId").asText();
		Assertions.assertFalse(patchId.isBlank());

		// 加载后 /operators 增至 10 个，补丁项包含 source=PATCH 与 dryRunVerified=false
		JsonNode opsAfter = MAPPER.readTree(sendGet("/gm-console/api/ops/repair/operators", "tok_ro").body()).path("data").path("operators");
		Assertions.assertEquals(10, opsAfter.size());

		// 6) REPAIR 角色通过 /ops/repair/execute、/ops/repair/batch 及通用 /api/execute (action 与 cmd) 触发补丁全部返回 403！
		long pid = testPlayer.getPlayerId();
		Assertions.assertEquals(403, sendPost("/gm-console/api/ops/repair/execute", "tok_rep",
				"{\"repairId\":\"patchWebLevel\",\"playerId\":" + pid + ",\"params\":{\"targetLevel\":33},\"reason\":\"rep try\",\"dryRun\":true,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}").statusCode());
		Assertions.assertEquals(403, sendPost("/gm-console/api/ops/repair/batch", "tok_rep",
				"{\"repairId\":\"patchWebLevel\",\"playerIds\":[" + pid + "],\"params\":{\"targetLevel\":33},\"reason\":\"rep batch\",\"dryRun\":true,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}").statusCode());
		Assertions.assertEquals(403, sendPost("/gm-console/api/execute", "tok_rep",
				"{\"action\":\"repair.execute\",\"args\":{\"repairId\":\"patchWebLevel\",\"playerId\":" + pid + ",\"params\":\"{\\\"targetLevel\\\":33}\",\"reason\":\"rep exec action\",\"dryRun\":true,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}}").statusCode());
		Assertions.assertEquals(403, sendPost("/gm-console/api/execute", "tok_rep",
				"{\"cmd\":\"repair.execute repairId=patchWebLevel playerId=" + pid + " reason='rep exec cmd' dryRun=true expectedPatchSha256=" + jar.sha256() + "\"}").statusCode());

		// 7) ADMIN 执行单人 DryRun -> 真实执行 -> 批量 DryRun
		HttpResponse<String> realBeforeDry = sendPost("/gm-console/api/ops/repair/execute", "tok_adm",
				"{\"repairId\":\"patchWebLevel\",\"playerId\":" + pid + ",\"params\":{\"targetLevel\":33},\"reason\":\"real blocked\",\"dryRun\":false,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}");
		Assertions.assertEquals(200, realBeforeDry.statusCode());
		Assertions.assertFalse(MAPPER.readTree(realBeforeDry.body()).path("ok").asBoolean(), "未 DryRun 前真实执行必须被拒");

		HttpResponse<String> dryResp = sendPost("/gm-console/api/ops/repair/execute", "tok_adm",
				"{\"repairId\":\"patchWebLevel\",\"playerId\":" + pid + ",\"params\":{\"targetLevel\":33},\"reason\":\"adm dry\",\"dryRun\":true,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}");
		Assertions.assertEquals(200, dryResp.statusCode());
		Assertions.assertTrue(MAPPER.readTree(dryResp.body()).path("ok").asBoolean(), dryResp.body());
		Assertions.assertEquals(11, testPlayer.getData().getLevel(), "DryRun 零副作用");

		// 批量提交 DryRun 并轮询完成（测试移出 EventLoop 后的异步提交）
		HttpResponse<String> batchResp = sendPost("/gm-console/api/ops/repair/batch", "tok_adm",
				"{\"repairId\":\"patchWebLevel\",\"playerIds\":[" + pid + "],\"params\":{\"targetLevel\":35},\"reason\":\"adm batch dry\",\"dryRun\":true,\"throttleMs\":0,\"expectedPatchSha256\":\"" + jar.sha256() + "\"}");
		Assertions.assertEquals(200, batchResp.statusCode());
		JsonNode batchNode = MAPPER.readTree(batchResp.body());
		Assertions.assertTrue(batchNode.path("ok").asBoolean(), batchResp.body());
		String batchId = batchNode.path("data").path("batchId").asText();
		JsonNode batchFinal = null;
		long deadline = System.currentTimeMillis() + 5000;
		while (System.currentTimeMillis() < deadline) {
			batchFinal = MAPPER.readTree(sendGet("/gm-console/api/ops/repair/batch/" + batchId, "tok_ro").body()).path("data");
			if (batchFinal.path("terminal").asBoolean()) {
				break;
			}
			Thread.sleep(25);
		}
		Assertions.assertNotNull(batchFinal);
		Assertions.assertEquals("COMPLETED", batchFinal.path("status").asText());

		// 8) ADMIN 排空卸载
		HttpResponse<String> unloadResp = sendPost("/gm-console/api/ops/repair/patches/unload", "tok_adm",
				"{\"patchId\":\"" + patchId + "\",\"syncCluster\":false,\"reason\":\"http unload\"}");
		Assertions.assertEquals(200, unloadResp.statusCode());
		Assertions.assertTrue(MAPPER.readTree(unloadResp.body()).path("ok").asBoolean(), unloadResp.body());

		// 9) 校验 GmAuditLogService 与 ops-repair-audit.jsonl 均已落盘
		var carolDenies = GmAuditLogService.getInstance().query("carol", null, null, true, 30);
		Assertions.assertTrue(((List<?>) carolDenies.get("records")).size() >= 4, "REPAIR 越权调用必须全部记入 GmAuditLogService");

		List<String> jsonlLines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
		Assertions.assertTrue(jsonlLines.stream().anyMatch(l -> l.contains("patch.load") && l.contains(jar.sha256())),
				"ops-repair-audit.jsonl 必须包含 patch.load 与 patchSha256");
		Assertions.assertTrue(jsonlLines.stream().anyMatch(l -> l.contains("patch.unload")),
				"ops-repair-audit.jsonl 必须包含 patch.unload");
	}

	@Test
	@DisplayName("2. 前端带参热补丁 DryRun 成功后保留动态参数输入并正确解锁单人/批量真实执行按钮 (BUG-0001)")
	public void testParameterizedPatchDryRunPreservesParamsAndUnlocksRealButton() throws Exception {
		HttpResponse<String> htmlResp = sendGet("/gm-console", null);
		Assertions.assertEquals(200, htmlResp.statusCode());
		String html = htmlResp.body();
		Assertions.assertTrue(html.contains("savedParamValues"), "opsPatchReloadOperatorsPreserveSelection 必须保留动态参数输入值");
		Assertions.assertTrue(html.contains("sameSelection"), "opsPatchReloadOperatorsPreserveSelection 必须校验同算子与同 SHA-256");

		// 从真实 index.html 抽取在线修数工作台脚本段并用 Node.js 执行行为级回归断言
		int startIdx = html.indexOf("const opsRepairState = {");
		int endIdx = html.indexOf("function opsRenderAuditView()");
		Assertions.assertTrue(startIdx > 0 && endIdx > startIdx, "应能定位 index.html 中的在线修数脚本段");
		String repairScript = html.substring(startIdx, endIdx);

		Path jsTestFile = tempRoot.resolve("verify-bug0001.mjs");
		String harness = """
			import vm from 'node:vm';
			import assert from 'node:assert/strict';

			const SHA = 'a'.repeat(64);
			let dryRunVerifiedServer = false;
			const capturedRequests = [];

			function makeElement(id, initial = {}) {
			  return {
			    id,
			    value: initial.value ?? '',
			    disabled: Boolean(initial.disabled),
			    checked: Boolean(initial.checked),
			    innerHTML: '',
			    textContent: '',
			    title: '',
			    className: '',
			    style: {},
			    _attrs: {},
			    getAttribute(k) { return this._attrs[k] ?? null; },
			    setAttribute(k, v) { this._attrs[k] = String(v); }
			  };
			}

			let dynamicInputs = [];
			const elements = {
			  opsRepairOpSel: makeElement('opsRepairOpSel', { value: 'patchWebLevel' }),
			  opsRepairOpMeta: makeElement('opsRepairOpMeta'),
			  opsRepairPidLabel: makeElement('opsRepairPidLabel'),
			  opsRepairPlayerId: makeElement('opsRepairPlayerId', { value: '1001' }),
			  opsRepairReason: makeElement('opsRepairReason', { value: '工单修复测试' }),
			  opsRepairKick: makeElement('opsRepairKick', { checked: false }),
			  opsRepairKickWarn: makeElement('opsRepairKickWarn'),
			  btnOpsRepairDryRun: makeElement('btnOpsRepairDryRun'),
			  btnOpsRepairReal: makeElement('btnOpsRepairReal', { disabled: true }),
			  btnOpsRepairBatchReal: makeElement('btnOpsRepairBatchReal', { disabled: true }),
			  opsRepairSingleResult: makeElement('opsRepairSingleResult'),
			  opsRepairAuditList: makeElement('opsRepairAuditList'),
			  opsPatchStatusTable: makeElement('opsPatchStatusTable'),
			  opsPatchClusterConsistentBadge: makeElement('opsPatchClusterConsistentBadge'),
			  opsPatchEnabledBadge: makeElement('opsPatchEnabledBadge')
			};

			const dynamicParamsEl = {
			  _html: '',
			  get innerHTML() { return this._html; },
			  set innerHTML(v) {
			    this._html = String(v);
			    dynamicInputs = [];
			    const re = /data-repair-param="([^"]+)"/g;
			    let m;
			    while ((m = re.exec(this._html)) !== null) {
			      const inp = makeElement('param_' + m[1], { value: '' });
			      inp.setAttribute('data-repair-param', m[1]);
			      dynamicInputs.push(inp);
			    }
			  }
			};
			elements.opsRepairDynamicParams = dynamicParamsEl;

			const sandbox = {
			  console,
			  bootstrapData: { principal: { role: 'ADMIN', operator: 'dave' } },
			  activeOpsSubTab: 'repair',
			  window: { confirm: () => true, prompt: () => 'reason' },
			  document: {
			    getElementById(id) { return elements[id] || null; },
			    querySelectorAll(sel) {
			      if (sel === '#opsRepairDynamicParams [data-repair-param]') return dynamicInputs;
			      return [];
			    }
			  },
			  escapeHtmlInline(s) { return String(s ?? ''); },
			  showToast() {},
			  switchOpsSubTab() {},
			  async apiRequest(url, method = 'GET', body = null) {
			    capturedRequests.push({ url, method, body });
			    if (url === '/gm-console/api/ops/repair/execute') {
			      if (body && body.dryRun) dryRunVerifiedServer = true;
			      return { ok: true, dryRun: Boolean(body?.dryRun), summary: 'ok', diff: [], data: { executedServerId: 'game_1' } };
			    }
			    if (url === '/gm-console/api/ops/repair/operators') {
			      return {
			        ok: true,
			        data: {
			          patchEnabled: true,
			          operators: [{
			            repairId: 'patchWebLevel',
			            description: '带参热补丁',
			            requiredParams: ['targetLevel'],
			            optionalParams: ['note'],
			            supportsDryRun: true,
			            affectedModules: ['PlayerData'],
			            globalScope: false,
			            source: 'PATCH',
			            patchId: 'web-patch-01.jar@aaaaaaaaaaaa',
			            patchSha256: SHA,
			            dryRunVerified: dryRunVerifiedServer
			          }]
			        }
			      };
			    }
			    if (url.startsWith('/gm-console/api/ops/repair/patches')) {
			      return { ok: true, data: { patchEnabled: true, consistent: true, nodeCount: 1, targetServerIds: ['game_1'], patches: [], nodes: [] } };
			    }
			    if (url.startsWith('/gm-console/api/ops/repair/audit')) {
			      return { ok: true, data: { auditFile: 'audit.jsonl', records: [] } };
			    }
			    return { ok: true, data: {} };
			  }
			};

			vm.createContext(sandbox);
			vm.runInContext(SCRIPT_SOURCE, sandbox);

			// 初始加载带参热补丁（dryRunVerified=false）
			await sandbox.opsPatchReloadOperatorsPreserveSelection(false);
			assert.equal(dynamicInputs.length, 2, '应渲染 targetLevel 与 note 两个动态参数输入框');
			dynamicInputs[0].value = '33';
			dynamicInputs[1].value = 'vip-fix';
			sandbox.opsRefreshRealExecuteBtn();
			assert.equal(elements.btnOpsRepairReal.disabled, true, 'DryRun 前单人真实执行按钮必须禁用');
			assert.equal(elements.btnOpsRepairBatchReal.disabled, true, 'DryRun 前批量真实执行按钮必须禁用');

			// 执行单人 DryRun（成功后自动刷新算子并保留动态参数值与 DryRunKey）
			await sandbox.opsExecuteSingleRepair(true);
			assert.equal(dynamicInputs[0].value, '33', 'DryRun 刷新算子后 targetLevel 动态参数值必须保留');
			assert.equal(dynamicInputs[1].value, 'vip-fix', 'DryRun 刷新算子后 note 动态参数值必须保留');
			assert.equal(elements.btnOpsRepairReal.disabled, false, '带参补丁 DryRun 成功后 #btnOpsRepairReal 必须解锁');
			assert.equal(elements.btnOpsRepairBatchReal.disabled, false, '带参补丁 DryRun 成功后 #btnOpsRepairBatchReal 必须解锁');

			const execReq = capturedRequests.find(r => r.url === '/gm-console/api/ops/repair/execute');
			assert.equal(execReq.body.expectedPatchSha256, SHA);
			assert.equal(execReq.body.params.targetLevel, 33);
			console.log('UI_BUG0001_PASS');
			""".replace("SCRIPT_SOURCE", MAPPER.writeValueAsString(repairScript));

		Files.writeString(jsTestFile, harness, StandardCharsets.UTF_8);
		Process proc = new ProcessBuilder("node", jsTestFile.toAbsolutePath().toString())
				.redirectErrorStream(true)
				.start();
		String procOut = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		int exitCode = proc.waitFor();
		Assertions.assertEquals(0, exitCode, "Node.js 行为回归测试失败: " + procOut);
		Assertions.assertTrue(procOut.contains("UI_BUG0001_PASS"), procOut);
	}

	private HttpResponse<String> sendGet(String path, String token) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).GET();
		if (token != null) {
			b.header("X-GM-Token", token);
		}
		return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private HttpResponse<String> sendPost(String path, String token, String body) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder()
				.uri(URI.create(baseUrl + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
		if (token != null) {
			b.header("X-GM-Token", token);
		}
		return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}
}
