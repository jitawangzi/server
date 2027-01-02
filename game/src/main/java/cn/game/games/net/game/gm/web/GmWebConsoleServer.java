package cn.game.games.net.game.gm.web;

import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.client.GameClient.GameClientState;
import cn.game.games.net.game.gm.GmActionSchema;
import cn.game.games.net.game.gm.GmAuditLogService;
import cn.game.games.net.game.gm.GmAuthPrincipal;
import cn.game.games.net.game.gm.GmCommandTokenizer;
import cn.game.games.net.game.gm.GmDispatcher;
import cn.game.games.net.game.gm.GmResult;
import cn.game.games.net.game.gm.GmRole;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.GmSecurityTier;
import cn.game.games.net.game.gm.VirtualClockService;
import cn.game.games.net.game.gm.acceptance.AcceptanceRunMode;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceReport;
import cn.game.games.net.game.gm.proto.ProtocolSimulationService;
import cn.game.games.net.game.gm.proto.ProtocolSimulationService.ProtoInvokeRequest;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.gm.hotupdate.CodeHotUpdateManager;
import cn.game.games.net.game.gm.hotupdate.HotUpdateClusterCoordinator;
import cn.game.games.net.game.gm.hotupdate.HotUpdateClusterCoordinator.HotUpdateConflictException;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningConflictException;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningFilter;
import cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.ScreeningMode;
import cn.game.games.net.game.gm.repair.OpsRepairBatchManager;
import cn.game.games.net.game.gm.repair.OpsRepairMegaJobManager;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClusterCoordinator;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchConflictException;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairSourceCompiler;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.ObjUtil;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;

/**
 * GameServer纯前端JSON驱动Web控制台服务 (DC-12)
 *
 * @author shuyongqiang
 */
public class GmWebConsoleServer {

	private static final Logger log = LoggerFactory.getLogger(GmWebConsoleServer.class);
	private static final ObjectMapper MAPPER = new ObjectMapper();

	public static final String PROP_STATIC_DIR = "gm.http.staticDir";
	public static final String ENV_STATIC_DIR = "GM_HTTP_STATIC_DIR";

	private static volatile GmWebConsoleServer instance;

	private final Vertx vertx;
	private final boolean externalVertx;

	private HttpServer server;
	private int activePort;

	public GmWebConsoleServer() {
		this(null);
	}

	public GmWebConsoleServer(Vertx vertx) {
		this.vertx = vertx;
		this.externalVertx = (vertx != null);
	}

	public static GmWebConsoleServer getInstance() {
		GmWebConsoleServer current = instance;
		if (current == null) {
			synchronized (GmWebConsoleServer.class) {
				current = instance;
				if (current == null) {
					current = new GmWebConsoleServer();
					instance = current;
				}
			}
		}
		return current;
	}

	/**
	 * 启动HTTP Web控制台服务器
	 *
	 * @param host 监听主机
	 * @param port 监听端口（0由OS动态分配）
	 * @return 包含实际监听端口的Future
	 */
	public synchronized Future<Integer> start(String host, int port) {
		Vertx effectiveVertx = (this.vertx != null) ? this.vertx : (VxHolder.vertx != null ? VxHolder.vertx : Vertx.vertx());
		Router router = buildRouter(effectiveVertx);
		HttpServerOptions options = new HttpServerOptions().setHost(host).setPort(port);
		this.server = effectiveVertx.createHttpServer(options);

		return this.server.requestHandler(router)
				.listen(port, host)
				.map(HttpServer::actualPort)
				.onSuccess(p -> {
					this.activePort = p;
					log.info("GM Web Console 启动成功, listening on http://{}:{}", host, p);
				})
				.onFailure(err -> {
					log.error("GM Web Console 启动失败 on http://{}:{}", host, port, err);
				});
	}

	/**
	 * 停止HTTP Web控制台服务
	 *
	 * @return 停止完成Future
	 */
	public synchronized Future<Void> stop() {
		if (server != null) {
			HttpServer s = server;
			server = null;
			activePort = 0;
			return s.close().onSuccess(v -> log.info("GM Web Console 已停止"));
		}
		return Future.succeededFuture();
	}

	/**
	 * 在服务器启动时根据安全策略判断并挂载启动
	 */
	public synchronized void startIfEnabled() {
		RunMode mode = GmSecurityPolicy.currentRunMode();
		if (!GmSecurityPolicy.isHttpGmEnabled(mode)) {
			log.info("GM HTTP 控制台未启用 (runMode={})", mode);
			return;
		}
		if (server != null) {
			log.warn("GM HTTP 控制台已处于运行状态, activePort={}", activePort);
			return;
		}
		try {
			int port = GmSecurityPolicy.resolveHttpPort();
			String host = GmSecurityPolicy.resolveHttpHost(mode);
			start(host, port);
		} catch (Throwable e) {
			log.error("启动 GM Web 控制台服务失败", e);
		}
	}

	public int getActivePort() {
		return activePort;
	}

	private Router buildRouter(Vertx effectiveVertx) {
		Router router = Router.router(effectiveVertx);

		// 全局 LogContext MDC 中间件：统一为所有 GM/运维端点注入 trace_id / server_id / 脱敏 msg_name
		router.route("/gm-console/*").handler(ctx -> {
			String rawTrace = ctx.request().getHeader(cn.game.util.log.LogContext.HDR_TRACE_ID);
			String trimmedTrace = rawTrace != null ? rawTrace.trim() : "";
			String traceId = trimmedTrace.matches("^[A-Za-z0-9_-]{1,64}$") ? trimmedTrace : cn.game.util.log.LogContext.newTraceId();
			String safePath = sanitizeForLog(ctx.request().path());
			String msgName = ctx.request().method() + " " + safePath;
			String serverId = ServerContext.getInstance().getServerId();
			ctx.put("traceId", traceId);
			ctx.put("safePath", safePath);
			try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
					null, null, serverId, traceId, null, msgName)) {
				ctx.next();
			}
		});

		// 跨域支持：非生产保持兼容；PRODUCTION 严禁通配符 *，默认仅同源，仅精确命中 gm.http.allowedOrigins 时回写单源 + Vary: Origin
		router.route("/gm-console/*").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (!mode.isProduction()) {
				ctx.response().putHeader("Access-Control-Allow-Origin", "*");
				ctx.response().putHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
				ctx.response().putHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, X-GM-Token");
			} else {
				String origin = ctx.request().getHeader("Origin");
				if (origin != null && !origin.isBlank()) {
					java.util.Set<String> allowedOrigins = GmSecurityPolicy.resolveAllowedOrigins();
					if (allowedOrigins.contains(origin.trim())) {
						ctx.response().putHeader("Access-Control-Allow-Origin", origin.trim());
						ctx.response().putHeader("Vary", "Origin");
						ctx.response().putHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
						ctx.response().putHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, X-GM-Token");
					}
				}
			}
			if (ctx.request().method() == HttpMethod.OPTIONS) {
				ctx.response().setStatusCode(204).end();
				return;
			}
			ctx.next();
		});

		// 分级请求体体积上限（互斥单次分发，防大包 OOM 且绝不误杀合法 2MB Base64 JAR 上传）
		final long standardBodyLimit = 4L * 1024L * 1024L;
		final long uploadBodyLimit = Math.max(
				(long) (GmSecurityPolicy.resolveRepairArtifactMaxBytes() * 1.5) + 524_288L,
				8L * 1024L * 1024L);
		final BodyHandler standardBodyHandler = BodyHandler.create().setBodyLimit(standardBodyLimit);
		final BodyHandler uploadBodyHandler = BodyHandler.create().setBodyLimit(uploadBodyLimit);
		router.route("/gm-console/api/*").handler(ctx -> {
			String path = ctx.request().path();
			if ("/gm-console/api/ops/repair/patches/upload-and-deploy".equals(path)
					|| "/gm-console/api/ops/repair/patches/compile-and-deploy".equals(path)) {
				uploadBodyHandler.handle(ctx);
			} else {
				standardBodyHandler.handle(ctx);
			}
		});

		// 安全与鉴权拦截器（注意：/gm-console/ops-panels/:patchId/:panelId 独立挂载于 handleAuth 之外，通过一次性 ticket 鉴权）
		// BodyHandler 异步读取请求体恢复后会脱离首层中间件的 try-with-resources，此处重新挂载 MDC 并覆盖后续同步路由与审计日志
		router.route("/gm-console/api/*").handler(wrapWithLogContext(this::handleAuth));
		router.route("/gm-console/panels/*").handler(wrapWithLogContext(this::handleAuth));

		// 1. GET /gm-console/api/bootstrap
		router.get("/gm-console/api/bootstrap").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			GmAuthPrincipal principal = getPrincipal(ctx);
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("serverId", ServerContext.getInstance().getServerId());
			data.put("runMode", mode.name());
			data.put("production", mode.isProduction());
			data.put("requireAuth", GmSecurityPolicy.isRequireAuth(mode));
			data.put("principal", principal.toViewMap());
			data.put("virtualClock", VirtualClockService.getInstance().getStatusMap());
			data.put("schema", GmDispatcher.getInstance().getSchemaCatalog(mode));
			data.put("panels", GmConsolePanelLoader.listPanels(mode));
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 2. POST /gm-console/api/execute
		router.post("/gm-console/api/execute").handler(ctx -> {
			JsonObject json;
			try {
				json = ctx.body().asJsonObject();
			} catch (Exception e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "请求体非合法JSON: " + e.getMessage()));
				return;
			}
			if (json == null) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "请求体不能为空"));
				return;
			}
			String action = json.getString("action");
			String cmd = json.getString("cmd");
			long playerId = json.getLong("playerId", 0L);
			String traceId = json.getString("traceId");
			boolean dryRun = json.getBoolean("dryRun", false);
			JsonObject argsObj = json.getJsonObject("args");
			Map<String, Object> args = argsObj != null ? argsObj.getMap() : Collections.emptyMap();
			GmAuthPrincipal principal = getPrincipal(ctx);

			// RBAC 细粒度动作鉴权拦截（支持未识别命令 fail-closed）
			String resolvedActionKey = resolveActionKey(action, cmd);
			GmActionSchema actionSchema = resolvedActionKey != null ? GmDispatcher.getInstance().getActionSchema(resolvedActionKey) : null;
			if (actionSchema != null) {
				if (!GmSecurityPolicy.isRoleAllowedForAction(principal.getRole(), actionSchema.getSecurity(),
						actionSchema.getId(), actionSchema.isReadOnly())) {
					String denyMsg = "当前角色 [" + principal.getRole().name() + "] 无权执行动作: " + actionSchema.getId();
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute", actionSchema.getId(),
							playerId, dryRun, args, false, ErrorMsgEnum.gm_not.getId(), denyMsg, 0, 0L);
					ctx.response().setStatusCode(403);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, denyMsg));
					return;
				}
			} else if (principal.getRole() != GmRole.ADMIN) {
				String denyMsg = "当前角色 [" + principal.getRole().name() + "] 无权执行未注册或不可识别指令: "
						+ (resolvedActionKey != null ? resolvedActionKey : "");
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute",
						resolvedActionKey != null ? resolvedActionKey : "unknown.cmd",
						playerId, dryRun, Map.of("cmd", cmd != null ? cmd : ""), false, ErrorMsgEnum.gm_not.getId(), denyMsg, 0, 0L);
				ctx.response().setStatusCode(403);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, denyMsg));
				return;
			}

			final Object auditArgs = (action != null && !action.isBlank()) ? args : Map.of("cmd", cmd != null ? cmd : "");
			final String auditActionName = actionSchema != null ? actionSchema.getId()
					: (resolvedActionKey != null ? resolvedActionKey : "");

			// 生产环境下通过通用 /execute 入口触发非内置热补丁修数算子强制校验 ADMIN（防 REPAIR/OPERATOR 绕过）
			if (actionSchema != null
					&& ("repair.execute".equalsIgnoreCase(actionSchema.getId())
							|| "repair.submitBatch".equalsIgnoreCase(actionSchema.getId()))
					&& GmSecurityPolicy.currentRunMode().isProduction()
					&& principal.getRole() != GmRole.ADMIN) {
				String targetRepairId = extractTargetRepairId(action, cmd, args);
				if (targetRepairId != null && !targetRepairId.isBlank() && !OpsRepairService.isBuiltInRepairId(targetRepairId)) {
					String denyMsg = "生产环境执行热补丁修数算子 [" + targetRepairId + "] 强制要求 ADMIN 角色权限，当前角色=" + principal.getRole().name();
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute", auditActionName,
							playerId, dryRun, auditArgs, false, ErrorMsgEnum.gm_not.getId(), denyMsg, 0, 0L);
					ctx.response().setStatusCode(403);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, denyMsg));
					return;
				}
			}

			// guard.flightexport 默认 includeModules=false 对 OPS_SAFE 开放；显式抓取玩家完整 CBOR 模块快照须 REPAIR 或 ADMIN 角色
			if (actionSchema != null
					&& "guard.flightexport".equalsIgnoreCase(actionSchema.getId())
					&& isFlightExportIncludeModulesRequested(action, cmd, args)
					&& !principal.getRole().atLeast(GmRole.REPAIR)) {
				String denyMsg = "guard.flightexport 传 includeModules=true 抓取玩家完整模块快照要求 REPAIR 或 ADMIN 角色权限，当前角色="
						+ principal.getRole().name();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute", auditActionName,
						playerId, dryRun, auditArgs, false, ErrorMsgEnum.gm_not.getId(), denyMsg, 0, 0L);
				ctx.response().setStatusCode(403);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, denyMsg));
				return;
			}

			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				OpsRepairService.setAuthenticatedOperator(principal.getOperator());
				OpsRepairService.setAuthenticatedRole(principal.getRole());
				try {
					GmResult result;
					if (action != null && !action.isBlank()) {
						result = GmDispatcher.getInstance().dispatchAction(action.trim(), playerId, args, traceId, dryRun);
					} else if (cmd != null && !cmd.isBlank()) {
						result = GmDispatcher.getInstance().dispatchHttpText(playerId, cmd.trim(), traceId, dryRun);
					} else {
						result = GmResult.fail(ErrorMsgEnum.request_parameter_error, "action 与 cmd 不能同时为空");
					}
					return result;
				} finally {
					OpsRepairService.clearAuthenticatedRole();
					OpsRepairService.clearAuthenticatedOperator();
				}
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					GmResult res = ar.result();
					int diffCnt = res.getDiff() instanceof Collection<?> c ? c.size()
							: (res.getDiff() instanceof Map<?, ?> m ? m.size() : 0);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute", auditActionName,
							playerId, dryRun, auditArgs, res.isOk(), res.getErrorCode(), res.getSummary(), diffCnt, res.getElapsedMs());
					sendJson(ctx, res);
				} else {
					log.error("执行GM HTTP请求异常 action={}, cmd={}", sanitizeForLog(action), sanitizeForLog(cmd), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/execute", auditActionName,
							playerId, dryRun, auditArgs, false, ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "内部执行异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 3. GET /gm-console/api/panels
		router.get("/gm-console/api/panels").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			sendJson(ctx, GmResult.success("ok", GmConsolePanelLoader.listPanels(mode)));
		});

		// 4. GET /gm-console/panels/:panelFile
		router.get("/gm-console/panels/:panelFile").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			String panelFile = ctx.pathParam("panelFile");
			try {
				String html = GmConsolePanelLoader.loadPanelContent(panelFile, mode);
				ctx.response().putHeader("Content-Type", "text/html; charset=utf-8");
				ctx.response().putHeader("Cache-Control", "no-store");
				ctx.response().end(html);
			} catch (LogicException e) {
				int status = 400;
				if (e.getErrorCode() == ErrorMsgEnum.production_gm_not_allow.getId()) {
					status = 403;
				} else if (e.getErrorCode() == ErrorMsgEnum.gm_cmd_not_exist.getId()) {
					status = 404;
				}
				ctx.response().setStatusCode(status);
				sendJson(ctx, GmResult.fail(e.getErrorCode(), "ERROR_" + e.getErrorCode(), e.getMessage()));
			} catch (Exception e) {
				ctx.response().setStatusCode(500);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, e.getMessage()));
			}
		});

		// 6. GET /gm-console/api/workbench/modules
		router.get("/gm-console/api/workbench/modules").handler(ctx -> {
			String keyword = ctx.request().getParam("keyword");
			if (keyword == null) {
				keyword = ctx.request().getParam("k");
			}
			final String finalKeyword = keyword;
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				FeatureWorkbenchService service = new FeatureWorkbenchService();
				return service.buildCatalog(finalKeyword);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("构建工作台模块目录异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "构建工作台模块目录异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 7. GET /gm-console/api/workbench/players
		router.get("/gm-console/api/workbench/players").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				Map<String, Object> data = new LinkedHashMap<>();
				data.put("simulationEnabled", false);
				data.put("players", Collections.emptyList());
				sendJson(ctx, GmResult.success("ok", data));
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				List<Map<String, Object>> players = new ArrayList<>();
				for (Player p : PlayerManager.getInstance().getAllPlayer().values()) {
					if (p != null && !p.isIslogouting() && p.isOnline()) {
						Map<String, Object> pInfo = new LinkedHashMap<>();
						pInfo.put("playerId", p.getPlayerId());
						pInfo.put("name", p.getData() != null ? p.getData().getName() : "");
						pInfo.put("level", p.getData() != null ? p.getData().getLevel() : 0);
						pInfo.put("hasRealWsClient", p.getGameClient() != null && !(p.getGameClient() instanceof VirtualGameClient));
						pInfo.put("isVirtualClient", p.getGameClient() instanceof VirtualGameClient);
						players.add(pInfo);
					}
				}
				players.sort(Comparator.comparingLong(m -> (long) m.get("playerId")));
				Map<String, Object> data = new LinkedHashMap<>();
				data.put("simulationEnabled", true);
				data.put("players", players);
				return data;
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("获取在线玩家列表异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "获取在线玩家列表异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 8. POST /gm-console/api/proto/invoke
		router.post("/gm-console/api/proto/invoke").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止执行协议模拟调用"));
				return;
			}
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}

			ProtoInvokeRequest req = new ProtoInvokeRequest();
			req.setPlayerId(json.getLong("playerId", 0L));
			req.setMsgId(json.getInteger("msgId", 0));
			req.setMsgName(json.getString("msgName"));
			req.setSeq(json.getInteger("seq", 0));
			req.setMirrorToRealClient(json.getBoolean("mirrorToRealClient", false));
			req.setWithTrace(json.getBoolean("withTrace", true));
			req.setWithDiff(json.getBoolean("withDiff", true));
			req.setTimeoutMs(json.getInteger("timeoutMs", 5000));
			JsonObject payloadObj = json.getJsonObject("payload");
			if (payloadObj != null) {
				req.setPayload(payloadObj.getMap());
			}
			JsonArray diffMods = json.getJsonArray("diffModules");
			if (diffMods != null) {
				List<String> dList = new ArrayList<>();
				for (Object d : diffMods) {
					dList.add(String.valueOf(d));
				}
				req.setDiffModules(dList);
			}

			GmAuthPrincipal principal = getPrincipal(ctx);
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return ProtocolSimulationService.getInstance().invoke(req);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					Map<String, Object> outcome = ar.result();
					boolean ok = Boolean.TRUE.equals(outcome.get("ok"));
					int errCode = outcome.get("errorCode") instanceof Number n ? n.intValue() : 0;
					long elapsed = outcome.get("elapsedMs") instanceof Number n ? n.longValue() : 0L;
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/proto/invoke",
							req.getMsgName() != null ? req.getMsgName() : String.valueOf(req.getMsgId()),
							req.getPlayerId(), false, req.getPayload(), ok, errCode,
							String.valueOf(outcome.getOrDefault("errorName", ok ? "ok" : "failed")), 0, elapsed);
					sendJson(ctx, outcome);
				} else {
					log.error("执行协议模拟请求异常 msgId={}", req.getMsgId(), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/proto/invoke",
							req.getMsgName() != null ? req.getMsgName() : String.valueOf(req.getMsgId()),
							req.getPlayerId(), false, req.getPayload(), false, ErrorMsgEnum.unknown.getId(),
							ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "执行协议模拟异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 9. POST /gm-console/api/workbench/test-login
		router.post("/gm-console/api/workbench/test-login").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止执行测试登录"));
				return;
			}
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);

			long playerId = json.getLong("playerId", 0L);
			String accountId = json.getString("accountId");
			if (accountId == null || accountId.isBlank()) {
				accountId = json.getString("account");
			}
			if (accountId != null) {
				accountId = accountId.trim();
			}
			String serverId = json.getString("serverId");
			if (serverId == null || serverId.isBlank()) {
				serverId = ServerContext.getInstance().getServerId() != null ? ServerContext.getInstance().getServerId() : "game_1";
			}

			// 优先根据 accountId 检索已有的角色对象
			Player targetPlayer = null;
			if (accountId != null && !accountId.isEmpty()) {
				for (Player p : PlayerManager.getInstance().getAllPlayer().values()) {
					if (p.getData() != null) {
						if (accountId.equalsIgnoreCase(p.getData().getAccountId())
								|| accountId.equalsIgnoreCase(p.getData().getName())) {
							targetPlayer = p;
							break;
						}
					}
				}
			}

			// 若未通过账号匹配到，且指定了有效 playerId，则直接根据 playerId 获取
			if (targetPlayer == null && playerId > 0) {
				targetPlayer = PlayerManager.getInstance().getPlayer(playerId);
			}

			// 若角色已存在，先检查是否存在活跃真实连接；仅对非活跃真实连接恢复在线态并按需挂载 VirtualGameClient
			if (targetPlayer != null) {
				boolean hasActiveRealClient = targetPlayer.getGameClient() != null
						&& !(targetPlayer.getGameClient() instanceof VirtualGameClient)
						&& targetPlayer.getGameClient().isActive();
				if (!hasActiveRealClient) {
					targetPlayer.setOnline(true);
					targetPlayer.setIslogouting(false);
					if (targetPlayer.getGameClient() == null || !targetPlayer.getGameClient().isActive()) {
						targetPlayer.setGameClient(new VirtualGameClient(targetPlayer.getPlayerId()));
					}
				}
				Map<String, Object> data = new LinkedHashMap<>();
				data.put("ok", true);
				data.put("reused", true);
				data.put("playerId", targetPlayer.getPlayerId());
				data.put("name", targetPlayer.getData() != null ? targetPlayer.getData().getName() : "");
				data.put("level", targetPlayer.getData() != null ? targetPlayer.getData().getLevel() : 1);
				data.put("accountId", targetPlayer.getData() != null ? targetPlayer.getData().getAccountId() : "");
				data.put("isVirtualClient", targetPlayer.getGameClient() instanceof VirtualGameClient);
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/test-login",
						"workbench.testLogin", targetPlayer.getPlayerId(), false,
						Map.of("reused", true, "hasActiveRealClient", hasActiveRealClient), true, 0, "ok", 0, 0L);
				sendJson(ctx, GmResult.success("ok", data));
				return;
			}

			// 若角色不存在，在非生产测试环境下自闭环快速创建测试角色并挂载 VirtualGameClient
			// 自动分配的纯内存虚拟玩家直接落入沙盒免落盘号段，避免未入库 5 分钟后触发 PlayerSaveCoordinator 写保护锁死
			long allocatedPid = playerId > 0 ? playerId : 0L;
			if (allocatedPid <= 0) {
				if (accountId != null && !accountId.isEmpty()) {
					long base = cn.game.games.net.game.helper.PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + 100_000L;
					long hashPid = base + (Math.abs((long) accountId.hashCode()) % 900_000L);
					while (PlayerManager.getInstance().getPlayer(hashPid) != null) {
						hashPid++;
					}
					allocatedPid = hashPid;
				} else {
					long autoPid = cn.game.games.net.game.helper.PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + 200_001L;
					while (PlayerManager.getInstance().getPlayer(autoPid) != null) {
						autoPid++;
					}
					allocatedPid = autoPid;
				}
			}

			String effectiveAccount = (accountId != null && !accountId.isEmpty()) ? accountId : "test_" + allocatedPid;
			String effectiveName = effectiveAccount;

			PlayerData data = new PlayerData();
			ObjUtil.setDefaultValue(data);
			data.setPlayerId(allocatedPid);
			data.setUid(allocatedPid);
			data.setAccountId(effectiveAccount);
			data.setName(effectiveName);
			data.setServerId(serverId);
			data.setLevel(1);

			Player newPlayer = new Player(data);
			newPlayer.setOnline(true);
			newPlayer.setIslogouting(false);
			VirtualGameClient vClient = new VirtualGameClient(allocatedPid);
			newPlayer.setGameClient(vClient);

			if (allocatedPid < cn.game.games.net.game.helper.PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN) {
				cn.game.games.net.game.helper.PlayerSaveCoordinator.markMemoryOnlySandboxPlayer(allocatedPid);
			}
			try {
				if (newPlayer.getModules().isEmpty()) {
					newPlayer.initModule(new java.util.HashMap<String, cn.game.games.core.BasePlayerModule>());
				}
				PlayerManager.getInstance().initAdd(newPlayer);
				if (newPlayer.getPlayerModule() != null) {
					newPlayer.getPlayerModule().initLevel();
				}
				if (newPlayer.getFuncModule() != null) {
					newPlayer.getFuncModule().initFuncOpenData();
				}
			} catch (Throwable t) {
				log.warn("初始化测试玩家基础模块告警: pid={}", allocatedPid, t);
			}

			Map<String, Object> respData = new LinkedHashMap<>();
			respData.put("ok", true);
			respData.put("reused", false);
			respData.put("playerId", allocatedPid);
			respData.put("name", effectiveName);
			respData.put("level", 1);
			respData.put("accountId", effectiveAccount);
			respData.put("isVirtualClient", true);
			GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/test-login",
					"workbench.testLogin", allocatedPid, false,
					Map.of("reused", false, "accountId", effectiveAccount), true, 0, "created", 0, 0L);
			sendJson(ctx, GmResult.success("ok", respData));
		});

		// 10. GET /gm-console/workbench.js
		router.get("/gm-console/workbench.js").handler(ctx -> {
			String js = loadWorkbenchJs();
			ctx.response()
					.putHeader("Content-Type", "application/javascript; charset=utf-8")
					.putHeader("Cache-Control", "no-store")
					.end(js);
		});

		// 11. GET /gm-console/api/workbench/acceptance/suites
		router.get("/gm-console/api/workbench/acceptance/suites").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止访问模块验收套件"));
				return;
			}
			sendJson(ctx, GmResult.success("ok", Map.of("suites", ModuleAcceptanceEngine.getInstance().listSuiteSummaries())));
		});

		// 12. POST /gm-console/api/workbench/acceptance/run
		router.post("/gm-console/api/workbench/acceptance/run").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止执行模块自动化验收"));
				return;
			}
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);

			Object modIdObj = json.getValue("moduleId");
			int moduleId = 0;
			if (modIdObj instanceof Number) {
				moduleId = ((Number) modIdObj).intValue();
			} else if (modIdObj instanceof String) {
				String s = ((String) modIdObj).trim();
				try {
					if (s.startsWith("0x") || s.startsWith("0X")) {
						moduleId = Integer.parseInt(s.substring(2), 16);
					} else {
						moduleId = Integer.parseInt(s);
					}
				} catch (Exception e) {
					log.warn("解析 moduleId 参数失败: {}", s, e);
					moduleId = 0;
				}
			}
			if (moduleId <= 0) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "moduleId 必须大于0"));
				return;
			}
			if (ModuleAcceptanceEngine.getInstance().getSuite(moduleId) == null) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "该模块尚未注册自动化验收套件: " + moduleId));
				return;
			}

			String modeStr = json.getString("mode", "ALL");
			AcceptanceRunMode runMode = AcceptanceRunMode.ALL;
			try {
				runMode = AcceptanceRunMode.valueOf(modeStr.toUpperCase());
			} catch (Exception e) {
				log.warn("未知验收运行模式 mode={}，降级使用 ALL", modeStr, e);
				runMode = AcceptanceRunMode.ALL;
			}
			String caseId = json.getString("caseId", "");
			int maxMatrixRows = json.getInteger("maxMatrixRows", 2000);
			Boolean reqLiveObj = json.getBoolean("requireLiveCluster");
			boolean requireLiveCluster = (reqLiveObj != null) ? reqLiveObj : ModuleAcceptanceEngine.getInstance().isLiveServerRuntime();

			final int targetModuleId = moduleId;
			final AcceptanceRunMode targetMode = runMode;
			final String targetCaseId = caseId;
			final int targetMaxRows = maxMatrixRows;
			final boolean targetRequireLive = requireLiveCluster;

			final cn.game.util.log.LogContext.Snapshot acceptLogSnap = cn.game.util.log.LogContext.capture();
			final String acceptTraceId = ctx.get("traceId");
			final String acceptSafePath = ctx.get("safePath");
			final String acceptMsgName = acceptSafePath != null ? (ctx.request().method() + " " + acceptSafePath) : null;
			final String acceptServerId = ServerContext.getInstance().getServerId();
			Thread.startVirtualThread(() -> {
				try (cn.game.util.log.LogContext.Scope logScope = !acceptLogSnap.isEmpty()
						? acceptLogSnap.attach()
						: cn.game.util.log.LogContext.replace(null, null, acceptServerId, acceptTraceId, null, acceptMsgName)) {
					try {
						ModuleAcceptanceReport report = ModuleAcceptanceEngine.getInstance().runSuite(
								targetModuleId, targetMode, targetCaseId, targetMaxRows, targetRequireLive);
						GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/acceptance/run",
								"workbench.acceptance.run", 0L, false, Map.of("moduleId", targetModuleId, "mode", targetMode.name()),
								true, 0, "ok", 0, 0L);
						ctx.vertx().runOnContext(v -> sendJson(ctx, GmResult.success("ok", report.toMap())));
					} catch (LogicException le) {
						log.warn("执行自动化验收业务异常: moduleId={}", targetModuleId, le);
						GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/acceptance/run",
								"workbench.acceptance.run", 0L, false, Map.of("moduleId", targetModuleId),
								false, le.getErrorCode(), le.getMessage(), 0, 0L);
						ctx.vertx().runOnContext(v -> sendJson(ctx, GmResult.fail(le.getErrorCode(), "LOGIC_ERROR", "执行自动化验收异常: " + le.getMessage())));
					} catch (IllegalArgumentException iae) {
						log.warn("执行自动化验收参数异常: moduleId={}", targetModuleId, iae);
						GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/acceptance/run",
								"workbench.acceptance.run", 0L, false, Map.of("moduleId", targetModuleId),
								false, ErrorMsgEnum.request_parameter_error.getId(), iae.getMessage(), 0, 0L);
						ctx.vertx().runOnContext(v -> sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "执行自动化验收参数异常: " + iae.getMessage())));
					} catch (IllegalStateException ise) {
						log.warn("执行自动化验收集群拓扑未就绪: moduleId={}", targetModuleId, ise);
						GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/acceptance/run",
								"workbench.acceptance.run", 0L, false, Map.of("moduleId", targetModuleId),
								false, ErrorMsgEnum.condition_check_error.getId(), ise.getMessage(), 0, 0L);
						ctx.vertx().runOnContext(v -> sendJson(ctx, GmResult.fail(ErrorMsgEnum.condition_check_error.getId(), "CLUSTER_TOPOLOGY_NOT_READY", "集群拓扑未就绪: " + ise.getMessage())));
					} catch (Throwable t) {
						log.warn("执行自动化验收失败: moduleId={}", targetModuleId, t);
						GmAuditLogService.getInstance().record(principal, "/gm-console/api/workbench/acceptance/run",
								"workbench.acceptance.run", 0L, false, Map.of("moduleId", targetModuleId),
								false, ErrorMsgEnum.unknown.getId(), t.getMessage(), 0, 0L);
						ctx.vertx().runOnContext(v -> sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "执行自动化验收异常: " + t.getMessage())));
					}
				}
			});
		});

		// 13. GET /gm-console/api/workbench/goods-catalog
		router.get("/gm-console/api/workbench/goods-catalog").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				Map<String, Object> prodData = new LinkedHashMap<>();
				prodData.put("simulationEnabled", false);
				prodData.put("categories", Collections.emptyList());
				prodData.put("items", Collections.emptyList());
				sendJson(ctx, GmResult.success("ok", prodData));
				return;
			}
			String typeIdParam = ctx.request().getParam("typeId");
			Integer parsedTypeId = null;
			if (typeIdParam != null && !typeIdParam.isBlank()) {
				try {
					parsedTypeId = Integer.parseInt(typeIdParam.trim());
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "typeId 必须为整数: " + typeIdParam));
					return;
				}
			}
			String keywordParam = ctx.request().getParam("keyword");
			if (keywordParam == null) {
				keywordParam = ctx.request().getParam("k");
			}
			String limitParam = ctx.request().getParam("limit");
			Integer parsedLimit = null;
			if (limitParam != null && !limitParam.isBlank()) {
				try {
					parsedLimit = Integer.parseInt(limitParam.trim());
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "limit 必须为整数: " + limitParam));
					return;
				}
			}
			final Integer finalTypeId = parsedTypeId;
			final String finalKeyword = keywordParam;
			final Integer finalLimit = parsedLimit;
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				GoodsCatalogService service = new GoodsCatalogService();
				return service.queryCatalog(finalTypeId, finalKeyword, finalLimit);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("查询物品目录异常 typeId={}", finalTypeId, ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "查询物品目录异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 14. POST /gm-console/api/proto/invoke-concurrent (并发连发幂等防刷压测)
		router.post("/gm-console/api/proto/invoke-concurrent").handler(ctx -> {
			RunMode mode = GmSecurityPolicy.currentRunMode();
			if (mode.isProduction()) {
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止执行并发协议连发测试"));
				return;
			}
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			ProtoInvokeRequest req = new ProtoInvokeRequest();
			req.setPlayerId(json.getLong("playerId", 0L));
			req.setMsgId(json.getInteger("msgId", 0));
			req.setMsgName(json.getString("msgName"));
			req.setSeq(json.getInteger("seq", 1));
			req.setMirrorToRealClient(json.getBoolean("mirrorToRealClient", false));
			req.setWithTrace(json.getBoolean("withTrace", true));
			req.setWithDiff(false);
			req.setTimeoutMs(json.getInteger("timeoutMs", 5000));
			JsonObject payloadObj = json.getJsonObject("payload");
			if (payloadObj != null) {
				req.setPayload(payloadObj.getMap());
			}
			JsonArray diffMods = json.getJsonArray("diffModules");
			if (diffMods != null) {
				List<String> dList = new ArrayList<>();
				for (Object d : diffMods) {
					dList.add(String.valueOf(d));
				}
				req.setDiffModules(dList);
			}
			int concurrency = json.getInteger("concurrency", 5);
			GmAuthPrincipal principal = getPrincipal(ctx);

			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return ProtocolSimulationService.getInstance().invokeConcurrent(req, concurrency);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					Map<String, Object> outcome = ar.result();
					boolean ok = Boolean.TRUE.equals(outcome.get("ok"));
					int diffCnt = outcome.get("diffCount") instanceof Number n ? n.intValue() : 0;
					long elapsed = outcome.get("elapsedMs") instanceof Number n ? n.longValue() : 0L;
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/proto/invoke-concurrent",
							String.valueOf(outcome.getOrDefault("msgName", req.getMsgName())), req.getPlayerId(), false,
							Map.of("concurrency", concurrency), ok, 0,
							"success=" + outcome.getOrDefault("successCount", 0) + ", fail=" + outcome.getOrDefault("failCount", 0),
							diffCnt, elapsed);
					ctx.response().putHeader("Content-Type", "application/json; charset=utf-8");
					try {
						ctx.response().end(MAPPER.writeValueAsString(outcome));
					} catch (Exception e) {
						log.error("序列化并发协议测试响应失败", e);
						ctx.response().setStatusCode(500).end("{\"ok\":false,\"message\":\"JSON serialization error\"}");
					}
				} else {
					log.error("执行并发协议模拟请求异常 msgId={}", req.getMsgId(), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/proto/invoke-concurrent",
							req.getMsgName() != null ? req.getMsgName() : String.valueOf(req.getMsgId()),
							req.getPlayerId(), false, Map.of("concurrency", concurrency), false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "执行并发协议模拟异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 15. GET /gm-console/api/ops/audit
		router.get("/gm-console/api/ops/audit").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String operator = ctx.request().getParam("operator");
			String keyword = ctx.request().getParam("keyword");
			String pidStr = ctx.request().getParam("playerId");
			String onlyFailedStr = ctx.request().getParam("onlyFailed");
			String limitStr = ctx.request().getParam("limit");
			Long playerId = null;
			if (pidStr != null && !pidStr.isBlank()) {
				try {
					playerId = Long.parseLong(pidStr.trim());
				} catch (NumberFormatException e) {
					log.warn("审计日志查询 playerId 参数非整数: {}", pidStr, e);
				}
			}
			boolean onlyFailed = "true".equalsIgnoreCase(onlyFailedStr);
			int limit = 50;
			if (limitStr != null && !limitStr.isBlank()) {
				try {
					limit = Integer.parseInt(limitStr.trim());
				} catch (NumberFormatException e) {
					log.warn("审计日志查询 limit 参数非整数: {}", limitStr, e);
				}
			}
			Map<String, Object> data = GmAuditLogService.getInstance().query(operator, keyword, playerId, onlyFailed, limit);
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 16. GET /gm-console/api/ops/health
		router.get("/gm-console/api/ops/health").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ServerDiagnosticsService().buildHealthSnapshot();
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("采集服务端健康快照异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "采集运行态健康快照异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 16b. GET /gm-console/api/ops/perf (只读采集服务端 I/O 放大系数、SQL/Redis/RPC、HikariCP 与邮箱积压快照)
		router.get("/gm-console/api/ops/perf").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ServerDiagnosticsService().buildPerfSnapshot();
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("采集服务端性能遥测快照异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "采集性能遥测快照异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 16c. POST /gm-console/api/ops/perf/reset (非生产专用：重置并开启/关闭压测遥测窗口)
		router.post("/gm-console/api/ops/perf/reset").handler(ctx -> {
			if (GmSecurityPolicy.currentRunMode().isProduction()) {
				ctx.response().setStatusCode(403);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止动态重置性能采样窗口"));
				return;
			}
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			JsonObject body = null;
			try {
				body = ctx.body() != null ? ctx.body().asJsonObject() : null;
			} catch (Exception ignore) {
			}
			boolean enabled = body == null || !body.containsKey("enabled") || body.getBoolean("enabled", true);
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ServerDiagnosticsService().resetPerfWindow(enabled);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("perf window reset (enabled=" + enabled + ")", ar.result()));
				} else {
					log.error("重置服务端性能遥测窗口异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "重置性能遥测窗口异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 17. GET /gm-console/api/ops/players/search
		router.get("/gm-console/api/ops/players/search").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String kw = ctx.request().getParam("keyword");
			if (kw == null) {
				kw = ctx.request().getParam("k");
			}
			String limitStr = ctx.request().getParam("limit");
			int limit = 30;
			if (limitStr != null && !limitStr.isBlank()) {
				try {
					limit = Integer.parseInt(limitStr.trim());
				} catch (NumberFormatException e) {
					log.warn("玩家检索 limit 参数非整数: {}", limitStr, e);
				}
			}
			final String finalKw = kw;
			final int finalLimit = limit;
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new OpsPlayerQueryService().searchPlayers(finalKw, finalLimit);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("检索运维玩家列表异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "检索玩家异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 18. GET /gm-console/api/ops/players/:playerId/detail
		router.get("/gm-console/api/ops/players/:playerId/detail").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			long playerId;
			try {
				playerId = Long.parseLong(ctx.pathParam("playerId"));
			} catch (Exception e) {
				log.warn("玩家详单接口 playerId 非法: {}", sanitizeForLog(ctx.pathParam("playerId")), e);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 必须为整数"));
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new OpsPlayerQueryService().getPlayerDetail(playerId);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("获取玩家只读详情异常 playerId={}", playerId, ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "获取玩家详情异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 19. POST /gm-console/api/ops/players/:playerId/mail
		router.post("/gm-console/api/ops/players/:playerId/mail").handler(ctx -> {
			if (!requireRole(ctx, GmRole.OPERATOR)) {
				return;
			}
			long playerId;
			try {
				playerId = Long.parseLong(ctx.pathParam("playerId"));
			} catch (Exception e) {
				log.warn("运维补偿邮件接口 playerId 非法: {}", sanitizeForLog(ctx.pathParam("playerId")), e);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 必须为整数"));
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			String title = json.getString("title", "系统补偿邮件");
			String content = json.getString("content", "");
			int itemId = json.getInteger("itemId", 0);
			int count = json.getInteger("count", 0);
			GmAuthPrincipal principal = getPrincipal(ctx);

			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new OpsPlayerQueryService().sendOpsMail(playerId, title, content, itemId, count);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					Map<String, Object> mailRes = ar.result();
					boolean ok = Boolean.TRUE.equals(mailRes.get("ok"));
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/players/" + playerId + "/mail",
							"ops.player.mail", playerId, false, Map.of("title", title, "itemId", itemId, "count", count),
							ok, ok ? 0 : ErrorMsgEnum.unknown.getId(), String.valueOf(mailRes.getOrDefault("message", "ok")), 0, 0L);
					if (ok) {
						sendJson(ctx, GmResult.success("邮件发送成功", mailRes));
					} else {
						sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, String.valueOf(mailRes.getOrDefault("message", "邮件发送失败"))));
					}
				} else {
					log.error("运维补偿邮件发送异常 playerId={}", playerId, ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/players/" + playerId + "/mail",
							"ops.player.mail", playerId, false, Map.of("title", title, "itemId", itemId, "count", count),
							false, ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "邮件发送异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 20. GET /gm-console/api/ops/config/summary
		router.get("/gm-console/api/ops/config/summary").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ConfigHealthService().getSummary();
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("查询配表目录摘要异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "查询配表目录摘要异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 21. POST /gm-console/api/ops/config/reload
		router.post("/gm-console/api/ops/config/reload").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, false);
			if (json == null) {
				return;
			}
			String rawTable = json.getString("table", "");
			if (rawTable.isBlank() && ctx.request().getParam("table") != null) {
				rawTable = ctx.request().getParam("table");
			}
			final String table = rawTable;
			GmAuthPrincipal principal = getPrincipal(ctx);
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ConfigHealthService().reloadTables(table);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					Map<String, Object> res = ar.result();
					boolean ok = Boolean.TRUE.equals(res.get("ok"));
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/config/reload",
							"ops.config.reload", 0L, false, Map.of("table", table != null ? table : "ALL"),
							ok, ok ? 0 : ErrorMsgEnum.unknown.getId(),
							"success=" + res.getOrDefault("successCount", 0) + ", fail=" + res.getOrDefault("failCount", 0), 0, 0L);
					sendJson(ctx, GmResult.success("ok", res));
				} else {
					log.error("配表热重载异常 table={}", sanitizeForLog(table), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/config/reload",
							"ops.config.reload", 0L, false, Map.of("table", table != null ? table : "ALL"),
							false, ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "配表热重载异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 22. GET /gm-console/api/ops/config/validate
		router.get("/gm-console/api/ops/config/validate").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new ConfigHealthService().validateIntegrity();
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("配表静态完整性体检异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "配表体检异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 23. GET /gm-console/api/ops/cluster
		router.get("/gm-console/api/ops/cluster").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new CrossClusterDiagnosticsService().getClusterOverview();
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("获取跨服集群概览异常", ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "获取跨服概览异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 24. POST /gm-console/api/ops/cluster/action
		router.post("/gm-console/api/ops/cluster/action").handler(ctx -> {
			GmAuthPrincipal principal = getPrincipal(ctx);
			if (GmSecurityPolicy.currentRunMode().isProduction()) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/cluster/action",
						"ops.cluster.action", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.production_gm_not_allow.getId(), "生产环境禁止执行跨服调试动作", 0, 0L);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, "生产环境禁止执行跨服调试动作"));
				return;
			}
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			String op = json.getString("op", "");
			JsonObject paramsObj = json.getJsonObject("params");
			Map<String, Object> params = paramsObj != null ? paramsObj.getMap() : Collections.emptyMap();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return new CrossClusterDiagnosticsService().executeDevAction(op, params);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					Map<String, Object> res = ar.result();
					boolean ok = Boolean.TRUE.equals(res.get("ok"));
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/cluster/action",
							"ops.cluster." + (op != null ? op : ""), 0L, false, sanitizeAuditArgs(json), ok,
							ok ? 0 : ErrorMsgEnum.unknown.getId(), String.valueOf(res.getOrDefault("message", ok ? "ok" : "failed")), 0, 0L);
					sendJson(ctx, GmResult.success("ok", res));
				} else {
					log.error("执行跨服联调动作异常 op={}", sanitizeForLog(op), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/cluster/action",
							"ops.cluster." + (op != null ? op : ""), 0L, false, sanitizeAuditArgs(json), false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, 0L);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "执行跨服联调异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 25. GET /gm-console/api/ops/repair/operators (受控具名修数算子元数据，不暴露服务端物理 patchDir)
		router.get("/gm-console/api/ops/repair/operators").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			RunMode mode = GmSecurityPolicy.currentRunMode();
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("operators", OpsRepairService.getInstance().list());
			data.put("maxBatchSize", OpsRepairBatchManager.resolveEffectiveMaxBatchSize());
			data.put("megaJobMaxPlayers", GmSecurityPolicy.resolveRepairMegaJobMaxPlayers());
			data.put("serverId", ServerContext.getInstance().getServerId());
			data.put("runMode", mode.name());
			data.put("sandboxNotice", OpsRepairService.SANDBOX_NOTICE);
			data.put("patchEnabled", GmSecurityPolicy.isRepairPatchEnabled());
			data.put("screeningEnabled", GmSecurityPolicy.isOpsScreeningEnabled());
			data.put("sourceCompileEnabled", GmSecurityPolicy.isRepairSourceCompileEnabled());
			data.put("compilerAvailable", HotRepairSourceCompiler.getInstance().isJdkCompilerAvailable());
			data.put("dualApprovalRequired", GmSecurityPolicy.isRepairDualApprovalRequired());
			data.put("customPanelEnabled", GmSecurityPolicy.isOpsCustomPanelEnabled());
			data.put("artifactMaxBytes", GmSecurityPolicy.resolveRepairArtifactMaxBytes());
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 26. POST /gm-console/api/ops/repair/execute (单人受控具名修数：DryRun / 真实执行 / 可选踢重连 / 热补丁 SHA-256 校验)
		router.post("/gm-console/api/ops/repair/execute").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
						"repair.execute", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String repairId;
			final long playerId;
			final String paramsJson;
			final String reason;
			final boolean dryRun;
			final boolean kickAfterRepair;
			final String expectedPatchSha256;
			try {
				repairId = parseStrictString(json, "repairId", "");
				playerId = parseStrictLong(json, "playerId", 0L);
				paramsJson = parseParamsAsJsonString(json, "params");
				reason = parseStrictString(json, "reason", "");
				dryRun = parseStrictBoolean(json, "dryRun", false);
				kickAfterRepair = parseStrictBoolean(json, "kickAfterRepair", false);
				expectedPatchSha256 = parseStrictString(json, "expectedPatchSha256", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
						"repair.execute", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("repairId", repairId);
			auditArgs.put("playerId", playerId);
			auditArgs.put("reason", reason);
			auditArgs.put("dryRun", dryRun);
			auditArgs.put("kickAfterRepair", kickAfterRepair);
			if (!expectedPatchSha256.isBlank()) {
				auditArgs.put("expectedPatchSha256", expectedPatchSha256);
			}

			if (repairId.isBlank()) {
				String errMsg = "repairId 不能为空";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
						"repair.execute", playerId, dryRun, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}
			if (!OpsRepairService.isBuiltInRepairId(repairId) && GmSecurityPolicy.currentRunMode().isProduction()) {
				if (!requireRole(ctx, GmRole.ADMIN)) {
					return;
				}
			}
			if (reason.isBlank()) {
				String errMsg = "修数原因 reason 不能为空";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
						"repair." + repairId, playerId, dryRun, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}
			boolean isDataFix = "dataFix".equals(repairId);
			if ((!isDataFix && playerId <= 0) || (isDataFix && playerId < 0)) {
				String errMsg = isDataFix ? "dataFix 的 playerId 不能为负数" : "playerId 必须大于 0";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
						"repair." + repairId, playerId, dryRun, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				OpsRepairService.setAuthenticatedOperator(principal.getOperator());
				OpsRepairService.setAuthenticatedRole(principal.getRole());
				try {
					return OpsRepairService.getInstance().execute(
							repairId, playerId, paramsJson, reason, dryRun, principal.getOperator(),
							kickAfterRepair, expectedPatchSha256, null);
				} finally {
					OpsRepairService.clearAuthenticatedRole();
					OpsRepairService.clearAuthenticatedOperator();
				}
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					GmResult res = ar.result();
					res.withElapsedMs(elapsedMs);
					int diffCnt = res.getDiff() instanceof Collection<?> c ? c.size()
							: (res.getDiff() instanceof Map<?, ?> m ? m.size() : 0);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
							"repair." + repairId, playerId, dryRun, auditArgs, res.isOk(),
							res.getErrorCode(), res.getSummary(), diffCnt, elapsedMs);
					sendJson(ctx, res);
				} else {
					log.error("执行在线修数 HTTP 请求异常 repairId={}, playerId={}", sanitizeForLog(repairId), playerId, ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/execute",
							"repair." + repairId, playerId, dryRun, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "在线修数执行异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 27. POST /gm-console/api/ops/repair/batch (异步提交受控批量修数任务，移出 EventLoop 执行)
		router.post("/gm-console/api/ops/repair/batch").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch",
						"repair.submitBatch", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String repairId;
			final List<Long> playerIds;
			final String paramsJson;
			final String reason;
			final boolean dryRun;
			final boolean kickAfterRepair;
			final int throttleMs;
			final boolean failFast;
			final int failFastThreshold;
			final String expectedPatchSha256;
			try {
				repairId = parseStrictString(json, "repairId", "");
				playerIds = parseStrictPlayerIds(json, "playerIds");
				paramsJson = parseParamsAsJsonString(json, "params");
				reason = parseStrictString(json, "reason", "");
				dryRun = parseStrictBoolean(json, "dryRun", false);
				kickAfterRepair = parseStrictBoolean(json, "kickAfterRepair", false);
				throttleMs = parseStrictInt(json, "throttleMs", OpsRepairBatchManager.DEFAULT_THROTTLE_MS);
				failFast = parseStrictBoolean(json, "failFast", false);
				failFastThreshold = parseStrictInt(json, "failFastThreshold", OpsRepairBatchManager.DEFAULT_FAIL_FAST_THRESHOLD);
				expectedPatchSha256 = parseStrictString(json, "expectedPatchSha256", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch",
						"repair.submitBatch", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("repairId", repairId);
			auditArgs.put("playerCount", playerIds.size());
			auditArgs.put("reason", reason);
			auditArgs.put("dryRun", dryRun);
			auditArgs.put("kickAfterRepair", kickAfterRepair);
			auditArgs.put("throttleMs", throttleMs);
			auditArgs.put("failFast", failFast);
			auditArgs.put("failFastThreshold", failFastThreshold);
			if (!expectedPatchSha256.isBlank()) {
				auditArgs.put("expectedPatchSha256", expectedPatchSha256);
			}

			if (!repairId.isBlank() && !OpsRepairService.isBuiltInRepairId(repairId) && GmSecurityPolicy.currentRunMode().isProduction()) {
				if (!requireRole(ctx, GmRole.ADMIN)) {
					return;
				}
			}

			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				OpsRepairService.setAuthenticatedOperator(principal.getOperator());
				OpsRepairService.setAuthenticatedRole(principal.getRole());
				try {
					return OpsRepairBatchManager.getInstance().submitBatch(
							repairId, playerIds, paramsJson, reason, dryRun, principal.getOperator(),
							kickAfterRepair, throttleMs, failFast, failFastThreshold, expectedPatchSha256);
				} finally {
					OpsRepairService.clearAuthenticatedRole();
					OpsRepairService.clearAuthenticatedOperator();
				}
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					GmResult res = ar.result();
					res.withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch",
							"repair.submitBatch", 0L, dryRun, auditArgs, res.isOk(),
							res.getErrorCode(), res.getSummary(), 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					log.error("提交批量修数任务异常 repairId={}", sanitizeForLog(repairId), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch",
							"repair.submitBatch", 0L, dryRun, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "提交批量修数异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 28. GET /gm-console/api/ops/repair/batch/:batchId (查询批量修数进度与明细，支持可选 offset/limit 分页)
		router.get("/gm-console/api/ops/repair/batch/:batchId").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String batchId = ctx.pathParam("batchId");
			String offsetParam = ctx.request().getParam("offset");
			String limitParam = ctx.request().getParam("limit");
			Map<String, Object> status;
			if ((offsetParam != null && !offsetParam.isBlank()) || (limitParam != null && !limitParam.isBlank())) {
				int offset = 0;
				int limit = 50;
				try {
					if (offsetParam != null && !offsetParam.isBlank()) {
						offset = Integer.parseInt(offsetParam.trim());
					}
					if (limitParam != null && !limitParam.isBlank()) {
						limit = Integer.parseInt(limitParam.trim());
					}
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "offset/limit 必须为整数"));
					return;
				}
				status = OpsRepairBatchManager.getInstance().getBatchStatus(batchId, offset, limit);
			} else {
				status = OpsRepairBatchManager.getInstance().getBatchStatus(batchId);
			}
			if (status == null) {
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "批量修数任务不存在: " + batchId));
				return;
			}
			sendJson(ctx, GmResult.success("ok", status));
		});

		// 29. POST /gm-console/api/ops/repair/batch/:batchId/cancel (中止在途批量修数任务)
		router.post("/gm-console/api/ops/repair/batch/:batchId/cancel").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			String batchId = ctx.pathParam("batchId");
			Map<String, Object> status = OpsRepairBatchManager.getInstance().cancelBatch(batchId, principal.getOperator());
			if (status == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch/" + batchId + "/cancel",
						"repair.cancelBatch", 0L, false, Map.of("batchId", batchId != null ? batchId : ""),
						false, ErrorMsgEnum.request_parameter_error.getId(), "批量修数任务不存在: " + batchId, 0, 0L);
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "批量修数任务不存在: " + batchId));
				return;
			}
			GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/batch/" + batchId + "/cancel",
					"repair.cancelBatch", 0L, false, Map.of("batchId", batchId), true, 0, "已中止批量任务", 0, 0L);
			sendJson(ctx, GmResult.success("已请求中止批量修数任务", status));
		});

		// 30. GET /gm-console/api/ops/repair/audit (查询受控修数专用审计日志)
		router.get("/gm-console/api/ops/repair/audit").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			long playerId = 0L;
			int limit = 50;
			String pidStr = ctx.request().getParam("playerId");
			if (pidStr != null && !pidStr.isBlank()) {
				try {
					playerId = Long.parseLong(pidStr.trim());
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "playerId 必须为整数"));
					return;
				}
			}
			String limitStr = ctx.request().getParam("limit");
			if (limitStr != null && !limitStr.isBlank()) {
				try {
					limit = Integer.parseInt(limitStr.trim());
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "limit 必须为整数"));
					return;
				}
			}
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("records", OpsRepairService.getInstance().auditLog(playerId, limit));
			data.put("auditFile", OpsRepairService.getInstance().resolveAuditFilePath().toString());
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 31. GET /gm-console/api/ops/repair/patches (查询本服/集群热补丁状态与一致性矩阵，脱敏不暴露 patchDir)
		router.get("/gm-console/api/ops/repair/patches").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String clusterParam = ctx.request().getParam("cluster");
			final boolean cluster;
			if (clusterParam == null || clusterParam.isBlank()) {
				cluster = false;
			} else if ("true".equalsIgnoreCase(clusterParam.trim())) {
				cluster = true;
			} else if ("false".equalsIgnoreCase(clusterParam.trim())) {
				cluster = false;
			} else {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "cluster 参数必须为 true 或 false: " + clusterParam));
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance().queryClusterPatchStatus(cluster);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("查询热补丁状态异常 cluster={}", cluster, ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "查询热补丁状态异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 32. GET /gm-console/api/ops/repair/patches/available (ADMIN 只读扫描本地 gm.repair.patchDir)
		router.get("/gm-console/api/ops/repair/patches/available").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				Map<String, Object> data = new LinkedHashMap<>();
				data.put("patchEnabled", GmSecurityPolicy.isRepairPatchEnabled());
				data.put("patchDir", GmSecurityPolicy.resolveRepairPatchDir().toString());
				data.put("packagePrefix", GmSecurityPolicy.resolveRepairPatchPackagePrefix());
				data.put("maxBytes", GmSecurityPolicy.resolveRepairPatchMaxBytes());
				data.put("jars", HotRepairPatchRegistry.getInstance().listAvailableJars());
				return data;
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> resData = ar.result();
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/available",
							"repair.patch.available", 0L, false, Collections.emptyMap(), true, 0,
							"jars=" + ((Collection<?>) resData.get("jars")).size(), 0, elapsedMs);
					sendJson(ctx, GmResult.success("ok", resData));
				} else {
					log.error("扫描本地热补丁目录异常", ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/available",
							"repair.patch.available", 0L, false, Collections.emptyMap(), false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "扫描本地热补丁目录异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 33. POST /gm-console/api/ops/repair/patches/load (ADMIN 校验 SHA-256 并同步集群加载热补丁)
		router.post("/gm-console/api/ops/repair/patches/load").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/load",
						"repair.patch.load", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String jarFileName;
			final String expectedSha256;
			final boolean syncCluster;
			final String reason;
			try {
				jarFileName = parseStrictString(json, "jarFileName", "");
				expectedSha256 = parseStrictString(json, "expectedSha256", "");
				syncCluster = parseStrictBoolean(json, "syncCluster", true);
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/load",
						"repair.patch.load", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("jarFileName", jarFileName);
			auditArgs.put("expectedSha256", expectedSha256);
			auditArgs.put("syncCluster", syncCluster);
			auditArgs.put("reason", reason);

			if (jarFileName.isBlank() || expectedSha256.isBlank() || reason.isBlank()) {
				String errMsg = "jarFileName、expectedSha256 与 reason 均不能为空";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/load",
						"repair.patch.load", 0L, false, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance().loadPatchCluster(
						jarFileName, expectedSha256, syncCluster, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/load",
							"repair.patch.load", 0L, false, auditArgs, ok,
							ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					if (ar.cause() instanceof HotRepairPatchConflictException) {
						ctx.response().setStatusCode(409);
					}
					log.error("加载热补丁异常 jarFileName={}", sanitizeForLog(jarFileName), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/load",
							"repair.patch.load", 0L, false, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "加载热补丁异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34. POST /gm-console/api/ops/repair/patches/unload (ADMIN 集群非阻塞排空卸载热补丁)
		router.post("/gm-console/api/ops/repair/patches/unload").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/unload",
						"repair.patch.unload", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String patchId;
			final boolean syncCluster;
			final String reason;
			try {
				patchId = parseStrictString(json, "patchId", "");
				syncCluster = parseStrictBoolean(json, "syncCluster", true);
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/unload",
						"repair.patch.unload", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("patchId", patchId);
			auditArgs.put("syncCluster", syncCluster);
			auditArgs.put("reason", reason);

			if (patchId.isBlank() || reason.isBlank()) {
				String errMsg = "patchId 与 reason 不能为空";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/unload",
						"repair.patch.unload", 0L, false, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance().unloadPatchCluster(
						patchId, syncCluster, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/unload",
							"repair.patch.unload", 0L, false, auditArgs, ok,
							ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					if (ar.cause() instanceof HotRepairPatchConflictException) {
						ctx.response().setStatusCode(409);
					}
					log.error("卸载热补丁异常 patchId={}", sanitizeForLog(patchId), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/unload",
							"repair.patch.unload", 0L, false, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "卸载热补丁异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34a. POST /gm-console/api/ops/screening (M1 受控全服只读筛查启动：在线聚合 / 单主库单飞切片游标)
		router.post("/gm-console/api/ops/screening").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			if (!GmSecurityPolicy.isOpsScreeningEnabled()) {
				String err = "全服只读筛查开关未启用 (gm.ops.screeningEnabled=false)";
				ctx.response().setStatusCode(403);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, err));
				return;
			}
			JsonObject json = parseJsonBody(ctx, false);
			if (json == null) {
				return;
			}
			final ScreeningMode mode;
			final ScreeningFilter filter;
			final int windowSize;
			final int throttleMs;
			final int maxScanRows;
			final int maxMatches;
			final long timeoutMs;
			try {
				mode = ScreeningMode.parse(parseStrictString(json, "mode", "ONLINE_CLUSTER"));
				JsonObject filterObj = json.getJsonObject("filter");
				Map<String, Object> filterMap = filterObj != null ? filterObj.getMap() : json.getMap();
				filter = ScreeningFilter.fromMap(filterMap);
				windowSize = parseStrictInt(json, "windowSize", OpsPlayerScreeningService.HARD_MAX_WINDOW_SIZE);
				throttleMs = parseStrictInt(json, "throttleMs", GmSecurityPolicy.resolveOpsScreeningMinThrottleMs());
				maxScanRows = parseStrictInt(json, "maxScanRows", GmSecurityPolicy.resolveOpsScreeningMaxScanRows());
				maxMatches = parseStrictInt(json, "maxMatches", GmSecurityPolicy.resolveOpsScreeningMaxMatches());
				timeoutMs = parseStrictLong(json, "timeoutMs", GmSecurityPolicy.resolveOpsScreeningTimeoutMs());
			} catch (IllegalArgumentException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, e.getMessage()));
				return;
			}

			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return OpsPlayerScreeningService.getInstance().startScreening(
						mode, filter, windowSize, throttleMs, maxScanRows, maxMatches, timeoutMs, principal.getOperator());
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> snap = ar.result();
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/screening",
							"ops.screening.start", 0L, true, Map.of("mode", mode.name(), "screenId", snap.getOrDefault("screenId", "")),
							true, 0, "ok", 0, elapsedMs);
					sendJson(ctx, GmResult.success("全服只读筛查任务已启动", snap));
				} else if (ar.cause() instanceof ScreeningConflictException) {
					ctx.response().setStatusCode(409);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/screening",
							"ops.screening.start", 0L, true, Map.of("mode", mode.name()),
							false, ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, ar.cause().getMessage()));
				} else if (ar.cause() instanceof IllegalStateException) {
					ctx.response().setStatusCode(403);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/screening",
							"ops.screening.start", 0L, true, Map.of("mode", mode.name()),
							false, ErrorMsgEnum.production_gm_not_allow.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, ar.cause().getMessage()));
				} else {
					log.error("启动全服只读筛查异常", ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/screening",
							"ops.screening.start", 0L, true, Map.of("mode", mode.name()),
							false, ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "启动筛查失败: " + ar.cause().getMessage()));
				}
			});
		});

		// 34b. GET /gm-console/api/ops/screening/:screenId (分页查询筛查进度与命中摘要)
		router.get("/gm-console/api/ops/screening/:screenId").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String screenId = ctx.pathParam("screenId");
			int offset = 0;
			int limit = 50;
			try {
				String offStr = ctx.request().getParam("offset");
				String limStr = ctx.request().getParam("limit");
				if (offStr != null && !offStr.isBlank()) offset = Integer.parseInt(offStr.trim());
				if (limStr != null && !limStr.isBlank()) limit = Integer.parseInt(limStr.trim());
			} catch (NumberFormatException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "offset/limit 必须为整数"));
				return;
			}
			Map<String, Object> snap = OpsPlayerScreeningService.getInstance().getScreeningStatus(screenId, offset, limit);
			if (snap == null) {
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "筛查任务不存在: " + screenId));
				return;
			}
			sendJson(ctx, GmResult.success("ok", snap));
		});

		// 34c. POST /gm-console/api/ops/screening/:screenId/cancel (主动取消在途筛查任务)
		router.post("/gm-console/api/ops/screening/:screenId/cancel").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			String screenId = ctx.pathParam("screenId");
			Map<String, Object> snap = OpsPlayerScreeningService.getInstance().cancelScreening(screenId, principal.getOperator());
			if (snap == null) {
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "筛查任务不存在: " + screenId));
				return;
			}
			GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/screening/" + screenId + "/cancel",
					"ops.screening.cancel", 0L, true, Map.of("screenId", screenId), true, 0, "cancelled", 0, 0L);
			sendJson(ctx, GmResult.success("已请求取消筛查任务", snap));
		});

		// 34d. POST /gm-console/api/ops/repair/mega-batch (M1 万级自动分批串行修数提交)
		router.post("/gm-console/api/ops/repair/mega-batch").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			final String repairId;
			final List<Long> playerIds;
			final String screenId;
			final List<Long> excludePlayerIds;
			final String paramsJson;
			final String reason;
			final boolean dryRun;
			final boolean kickAfterRepair;
			final int sliceSize;
			final int throttleMs;
			final int batchIntervalMs;
			final boolean failFast;
			final int failFastThreshold;
			final boolean abortOnBatchCircuitOpen;
			final int maxTotalFailures;
			final String expectedPatchSha256;
			try {
				repairId = parseStrictString(json, "repairId", "");
				playerIds = parseStrictPlayerIds(json, "playerIds");
				screenId = parseStrictString(json, "screenId", "");
				excludePlayerIds = parseStrictPlayerIds(json, "excludePlayerIds");
				paramsJson = parseParamsAsJsonString(json, "params");
				reason = parseStrictString(json, "reason", "");
				dryRun = parseStrictBoolean(json, "dryRun", false);
				kickAfterRepair = parseStrictBoolean(json, "kickAfterRepair", false);
				sliceSize = parseStrictInt(json, "sliceSize", OpsRepairMegaJobManager.DEFAULT_SLICE_SIZE);
				throttleMs = parseStrictInt(json, "throttleMs", OpsRepairBatchManager.DEFAULT_THROTTLE_MS);
				batchIntervalMs = parseStrictInt(json, "batchIntervalMs", OpsRepairMegaJobManager.DEFAULT_BATCH_INTERVAL_MS);
				failFast = parseStrictBoolean(json, "failFast", false);
				failFastThreshold = parseStrictInt(json, "failFastThreshold", OpsRepairBatchManager.DEFAULT_FAIL_FAST_THRESHOLD);
				abortOnBatchCircuitOpen = parseStrictBoolean(json, "abortOnBatchCircuitOpen", true);
				maxTotalFailures = parseStrictInt(json, "maxTotalFailures", 0);
				expectedPatchSha256 = parseStrictString(json, "expectedPatchSha256", "");
			} catch (IllegalArgumentException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, e.getMessage()));
				return;
			}

			if (!repairId.isBlank() && !OpsRepairService.isBuiltInRepairId(repairId) && GmSecurityPolicy.currentRunMode().isProduction()) {
				if (!requireRole(ctx, GmRole.ADMIN)) {
					return;
				}
			}

			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				OpsRepairService.setAuthenticatedOperator(principal.getOperator());
				OpsRepairService.setAuthenticatedRole(principal.getRole());
				try {
					return OpsRepairMegaJobManager.getInstance().submitMegaJob(
							repairId, playerIds, screenId, excludePlayerIds, paramsJson, reason,
							dryRun, principal.getOperator(), kickAfterRepair,
							sliceSize, throttleMs, batchIntervalMs,
							failFast, failFastThreshold, abortOnBatchCircuitOpen, maxTotalFailures,
							expectedPatchSha256);
				} finally {
					OpsRepairService.clearAuthenticatedRole();
					OpsRepairService.clearAuthenticatedOperator();
				}
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					GmResult res = ar.result();
					res.withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/mega-batch",
							"repair.megaBatch.submit", 0L, dryRun,
							Map.of("repairId", repairId, "playerCount", playerIds.size(), "screenId", screenId, "reason", reason),
							res.isOk(), res.getErrorCode(), res.getSummary(), 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					log.error("提交超大规模分批修数作业异常 repairId={}", sanitizeForLog(repairId), ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "提交万级分批修数异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34e. GET /gm-console/api/ops/repair/mega-batch/:jobId (分页查询万级作业汇总与子批摘要)
		router.get("/gm-console/api/ops/repair/mega-batch/:jobId").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String jobId = ctx.pathParam("jobId");
			int batchPage = 1;
			int batchPageSize = 20;
			try {
				String pStr = ctx.request().getParam("batchPage");
				String sStr = ctx.request().getParam("batchPageSize");
				if (pStr != null && !pStr.isBlank()) batchPage = Integer.parseInt(pStr.trim());
				if (sStr != null && !sStr.isBlank()) batchPageSize = Integer.parseInt(sStr.trim());
			} catch (NumberFormatException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "batchPage/batchPageSize 必须为整数"));
				return;
			}
			Map<String, Object> snap = OpsRepairMegaJobManager.getInstance().getJobStatus(jobId, batchPage, batchPageSize);
			if (snap == null) {
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "万级分批修数作业不存在: " + jobId));
				return;
			}
			sendJson(ctx, GmResult.success("ok", snap));
		});

		// 34f. POST /gm-console/api/ops/repair/mega-batch/:jobId/cancel (紧急一键中止万级分批作业)
		router.post("/gm-console/api/ops/repair/mega-batch/:jobId/cancel").handler(ctx -> {
			if (!requireRole(ctx, GmRole.REPAIR)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			String jobId = ctx.pathParam("jobId");
			Map<String, Object> snap = OpsRepairMegaJobManager.getInstance().cancelJob(jobId, principal.getOperator());
			if (snap == null) {
				ctx.response().setStatusCode(404);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "万级分批修数作业不存在: " + jobId));
				return;
			}
			GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/mega-batch/" + jobId + "/cancel",
					"repair.megaBatch.cancel", 0L, false, Map.of("jobId", jobId), true, 0, "已请求中止万级作业", 0, 0L);
			sendJson(ctx, GmResult.success("已请求中止万级分批修数作业", snap));
		});

		// 34g. POST /gm-console/api/ops/repair/patches/compile-and-deploy (M2 ADMIN 在线 JDK 25 内存编译并免拷分发/落草稿)
		router.post("/gm-console/api/ops/repair/patches/compile-and-deploy").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			final String artifactName;
			final List<String> sources;
			final Map<String, String> customPanels;
			final boolean syncCluster;
			final String reason;
			try {
				artifactName = parseStrictString(json, "artifactName", "");
				sources = parseSourceList(json);
				customPanels = parseCustomPanelsMap(json);
				syncCluster = parseStrictBoolean(json, "syncCluster", true);
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, e.getMessage()));
				return;
			}
			if (sources.isEmpty() || reason.isBlank()) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "sourceCode/sources 与 reason 均不能为空"));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance().compileAndDeployCluster(
						artifactName, sources, customPanels, syncCluster, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/compile-and-deploy",
							"repair.patch.compileAndDeploy", 0L, false,
							Map.of("artifactName", artifactName, "syncCluster", syncCluster, "reason", reason),
							ok, ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					if (ar.cause() instanceof HotRepairPatchConflictException) {
						ctx.response().setStatusCode(409);
					}
					log.error("在线编译并分发热补丁异常 artifactName={}", sanitizeForLog(artifactName), ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "在线编译分发异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34h. POST /gm-console/api/ops/repair/patches/upload-and-deploy (M2 ADMIN 上传预编译 JAR 免拷分发/JRE 降级通道)
		router.post("/gm-console/api/ops/repair/patches/upload-and-deploy").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				return;
			}
			final String artifactName;
			final byte[] jarBytes;
			final String expectedSha256;
			final boolean syncCluster;
			final String reason;
			try {
				artifactName = parseStrictString(json, "artifactName", parseStrictString(json, "jarFileName", ""));
				String jarBase64 = parseStrictString(json, "jarBase64", "");
				if (jarBase64.isBlank()) {
					throw new IllegalArgumentException("jarBase64 不能为空");
				}
				jarBytes = java.util.Base64.getDecoder().decode(jarBase64);
				expectedSha256 = parseStrictString(json, "expectedSha256", "");
				syncCluster = parseStrictBoolean(json, "syncCluster", true);
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "上传参数非法: " + e.getMessage()));
				return;
			}
			if (artifactName.isBlank() || reason.isBlank()) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "artifactName 与 reason 均不能为空"));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance().deployPatchBytesCluster(
						artifactName, jarBytes, expectedSha256, HotRepairPatchBundle.SOURCE_UPLOAD_JAR,
						"", syncCluster, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/upload-and-deploy",
							"repair.patch.uploadAndDeploy", 0L, false,
							Map.of("artifactName", artifactName, "sizeBytes", jarBytes.length, "syncCluster", syncCluster, "reason", reason),
							ok, ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					sendJson(ctx, res);
				} else {
					if (ar.cause() instanceof HotRepairPatchConflictException) {
						ctx.response().setStatusCode(409);
					}
					log.error("上传预编译 JAR 并分发异常 artifactName={}", sanitizeForLog(artifactName), ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "上传分发异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34i. GET /gm-console/api/ops/repair/patches/drafts (M2 ADMIN 查询待双人复核热补丁草稿)
		router.get("/gm-console/api/ops/repair/patches/drafts").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("dualApprovalRequired", GmSecurityPolicy.isRepairDualApprovalRequired());
			data.put("drafts", HotRepairPatchClusterCoordinator.getInstance().listPendingDrafts());
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 34j. POST /gm-console/api/ops/repair/patches/drafts/:draftId/approve (M2 ADMIN 异人审批并分发草稿)
		router.post("/gm-console/api/ops/repair/patches/drafts/:draftId/approve").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			String draftId = ctx.pathParam("draftId");
			JsonObject json = parseJsonBody(ctx, false);
			if (json == null) {
				return;
			}
			final String reason;
			try {
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, e.getMessage()));
				return;
			}
			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotRepairPatchClusterCoordinator.getInstance()
						.approveDraft(draftId, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/drafts/" + draftId + "/approve",
							"repair.patch.draft.approve", 0L, false, Map.of("draftId", draftId, "reason", reason),
							ok, ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					sendJson(ctx, res);
				} else if (ar.cause() instanceof LogicException le) {
					int status = le.getErrorCode() == ErrorMsgEnum.gm_not.getId() ? 403 : 400;
					String msg = le.getErrorMessage() != null && !le.getErrorMessage().isBlank() ? le.getErrorMessage() : le.getMessage();
					ctx.response().setStatusCode(status);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/repair/patches/drafts/" + draftId + "/approve",
							"repair.patch.draft.approve", 0L, false, Map.of("draftId", draftId),
							false, le.getErrorCode(), msg, 0, elapsedMs);
					sendJson(ctx, GmResult.fail(le.getErrorCode(), "ERROR_" + le.getErrorCode(), msg));
				} else if (ar.cause() instanceof HotRepairPatchConflictException) {
					ctx.response().setStatusCode(409);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, ar.cause().getMessage()));
				} else {
					log.error("审批热补丁草稿异常 draftId={}", sanitizeForLog(draftId), ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "审批热补丁草稿异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 34k. POST /gm-console/api/ops/panels/:patchId/:panelId/ticket (M3 ADMIN 签发短效一次性自定义沙箱面板访问票据)
		router.post("/gm-console/api/ops/panels/:patchId/:panelId/ticket").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			String patchId = ctx.pathParam("patchId");
			String panelId = ctx.pathParam("panelId");
			try {
				Map<String, Object> ticketData = OpsCustomPanelService.getInstance()
						.issueTicket(patchId, panelId, principal.getOperator());
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/panels/" + patchId + "/" + panelId + "/ticket",
						"ops.customPanel.ticket", 0L, true, Map.of("patchId", patchId, "panelId", panelId),
						true, 0, "ticket issued", 0, 0L);
				sendJson(ctx, GmResult.success("ok", ticketData));
			} catch (LogicException le) {
				int status = le.getErrorCode() == ErrorMsgEnum.production_gm_not_allow.getId()
						|| le.getErrorCode() == ErrorMsgEnum.gm_not.getId() ? 403 : 400;
				String msg = le.getErrorMessage() != null && !le.getErrorMessage().isBlank() ? le.getErrorMessage() : le.getMessage();
				ctx.response().setStatusCode(status);
				sendJson(ctx, GmResult.fail(le.getErrorCode(), "ERROR_" + le.getErrorCode(), msg));
			} catch (Exception e) {
				ctx.response().setStatusCode(500);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, e.getMessage()));
			}
		});

		// 34l. GET /gm-console/ops-panels/:patchId/:panelId?ticket=<ticket> (M3 独立挂载在 handleAuth 之外，原子消费一次性 ticket 并输出双重严格 CSP)
		router.get("/gm-console/ops-panels/:patchId/:panelId").handler(ctx -> {
			String patchId = ctx.pathParam("patchId");
			String panelId = ctx.pathParam("panelId");
			String ticket = ctx.request().getParam("ticket");
			try {
				OpsCustomPanelService.RenderedPanel rendered = OpsCustomPanelService.getInstance()
						.consumeTicketAndRender(patchId, panelId, ticket);
				ctx.response()
						.putHeader("Content-Type", "text/html; charset=utf-8")
						.putHeader("Content-Security-Policy", rendered.cspHeader())
						.putHeader("X-Content-Type-Options", "nosniff")
						.putHeader("Referrer-Policy", "no-referrer")
						.putHeader("Cache-Control", "no-store")
						.end(rendered.html());
			} catch (LogicException le) {
				String msg = le.getErrorMessage() != null && !le.getErrorMessage().isBlank() ? le.getErrorMessage() : le.getMessage();
				ctx.response().setStatusCode(403)
						.putHeader("Cache-Control", "no-store")
						.putHeader("X-Content-Type-Options", "nosniff");
				sendJson(ctx, GmResult.fail(le.getErrorCode(), "ERROR_" + le.getErrorCode(), msg));
			} catch (Exception e) {
				ctx.response().setStatusCode(500);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, e.getMessage()));
			}
		});

		// 35. GET /gm-console/api/ops/hotupdate/status (READONLY 查询本服/集群代码热更新脱敏状态，不泄露物理目录路径与原始字节码)
		router.get("/gm-console/api/ops/hotupdate/status").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String clusterParam = ctx.request().getParam("cluster");
			final boolean cluster;
			if (clusterParam == null || clusterParam.isBlank()) {
				cluster = true;
			} else if ("true".equalsIgnoreCase(clusterParam.trim())) {
				cluster = true;
			} else if ("false".equalsIgnoreCase(clusterParam.trim())) {
				cluster = false;
			} else {
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "cluster 参数必须为 true 或 false: " + clusterParam));
				return;
			}
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotUpdateClusterCoordinator.getInstance().queryClusterStatus(cluster);
			}, false).onComplete(ar -> {
				if (ar.succeeded()) {
					sendJson(ctx, GmResult.success("ok", ar.result()));
				} else {
					log.error("查询代码热更新状态异常 cluster={}", cluster, ar.cause());
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "查询代码热更新状态异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 36. GET /gm-console/api/ops/hotupdate/available (ADMIN 只读扫描受控目录候选 .class/.zip/.jar 与 SHA-256)
		router.get("/gm-console/api/ops/hotupdate/available").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				Map<String, Object> data = new LinkedHashMap<>();
				data.put("scope", HotUpdateClusterCoordinator.SCOPE_GAME_CLUSTER);
				data.put("enabled", GmSecurityPolicy.isCodeHotUpdateEnabled());
				data.put("hotUpdateDir", GmSecurityPolicy.resolveCodeHotUpdateDir().toString());
				data.put("allowedPackages", GmSecurityPolicy.resolveCodeHotUpdateAllowedPackages());
				data.put("maxBytes", GmSecurityPolicy.resolveCodeHotUpdateMaxBytes());
				data.put("artifacts", CodeHotUpdateManager.getInstance().listAvailableArtifacts());
				return data;
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> resData = ar.result();
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/available",
							"hotupdate.available", 0L, false, Collections.emptyMap(), true, 0,
							"artifacts=" + ((Collection<?>) resData.get("artifacts")).size(), 0, elapsedMs);
					sendJson(ctx, GmResult.success("ok", resData));
				} else {
					log.error("扫描代码热更新受控目录异常", ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/available",
							"hotupdate.available", 0L, false, Collections.emptyMap(), false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "扫描代码热更新受控目录异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 37. POST /gm-console/api/ops/hotupdate/dryrun (ADMIN + 非空 reason 全集群结构预检并签发一次性 dryRunToken)
		router.post("/gm-console/api/ops/hotupdate/dryrun").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
						"hotupdate.dryrun", 0L, true, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String artifactName;
			final String expectedSha256;
			final String reason;
			try {
				artifactName = parseStrictString(json, "artifactName", "");
				expectedSha256 = parseStrictString(json, "expectedSha256", "");
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
						"hotupdate.dryrun", 0L, true, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("artifactName", artifactName);
			auditArgs.put("expectedSha256", expectedSha256);
			auditArgs.put("reason", reason);

			if (!GmSecurityPolicy.isCodeHotUpdateEnabled()) {
				String errMsg = "代码热更新开关未启用 (gm.hotupdate.enabled=false)";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
						"hotupdate.dryrun", 0L, true, auditArgs, false,
						ErrorMsgEnum.production_gm_not_allow.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, errMsg));
				return;
			}
			if (artifactName.isBlank() || expectedSha256.isBlank() || reason.isBlank()) {
				String errMsg = "artifactName、expectedSha256 与 reason 均不能为空";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
						"hotupdate.dryrun", 0L, true, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotUpdateClusterCoordinator.getInstance().dryRunCluster(
						artifactName, expectedSha256, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withDryRun(true).withElapsedMs(elapsedMs);
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
							"hotupdate.dryrun", 0L, true, auditArgs, ok,
							ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					if (!ok) {
						ctx.response().setStatusCode(400);
					}
					sendJson(ctx, res);
				} else if (ar.cause() instanceof HotUpdateConflictException conflict) {
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
							"hotupdate.dryrun", 0L, true, auditArgs, false,
							ErrorMsgEnum.request_parameter_error.getId(), conflict.getMessage(), 0, elapsedMs);
					ctx.response().setStatusCode(409);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, conflict.getMessage()));
				} else {
					log.error("代码热更新 DryRun 异常 artifact={}", sanitizeForLog(artifactName), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/dryrun",
							"hotupdate.dryrun", 0L, true, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "代码热更新 DryRun 异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 38. POST /gm-console/api/ops/hotupdate/apply (ADMIN + 非空 reason + 有效 dryRunToken 全集群应用与失败自动补偿回滚)
		router.post("/gm-console/api/ops/hotupdate/apply").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
						"hotupdate.apply", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String artifactName;
			final String expectedSha256;
			final String dryRunToken;
			final String reason;
			try {
				artifactName = parseStrictString(json, "artifactName", "");
				expectedSha256 = parseStrictString(json, "expectedSha256", "");
				dryRunToken = parseStrictString(json, "dryRunToken", "");
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
						"hotupdate.apply", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("artifactName", artifactName);
			auditArgs.put("expectedSha256", expectedSha256);
			auditArgs.put("hasDryRunToken", !dryRunToken.isBlank());
			auditArgs.put("reason", reason);

			if (!GmSecurityPolicy.isCodeHotUpdateEnabled()) {
				String errMsg = "代码热更新开关未启用 (gm.hotupdate.enabled=false)";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
						"hotupdate.apply", 0L, false, auditArgs, false,
						ErrorMsgEnum.production_gm_not_allow.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.production_gm_not_allow, errMsg));
				return;
			}
			if (artifactName.isBlank() || expectedSha256.isBlank() || dryRunToken.isBlank() || reason.isBlank()) {
				String errMsg = "artifactName、expectedSha256、dryRunToken 与 reason 均不能为空（禁止跳过 DryRun 直接应用）";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
						"hotupdate.apply", 0L, false, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotUpdateClusterCoordinator.getInstance().applyCluster(
						artifactName, expectedSha256, dryRunToken, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String status = String.valueOf(report.getOrDefault("status", ""));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					auditArgs.put("txId", report.getOrDefault("txId", ""));
					auditArgs.put("consistent", report.getOrDefault("consistent", true));
					auditArgs.put("rolledBack", report.getOrDefault("rolledBack", false));
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
							"hotupdate.apply", 0L, false, auditArgs, ok,
							ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					if (!ok && isClientValidationHotUpdateStatus(status)) {
						ctx.response().setStatusCode(400);
					}
					sendJson(ctx, res);
				} else if (ar.cause() instanceof HotUpdateConflictException conflict) {
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
							"hotupdate.apply", 0L, false, auditArgs, false,
							ErrorMsgEnum.request_parameter_error.getId(), conflict.getMessage(), 0, elapsedMs);
					ctx.response().setStatusCode(409);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, conflict.getMessage()));
				} else {
					log.error("代码热更新 Apply 异常 artifact={}", sanitizeForLog(artifactName), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/apply",
							"hotupdate.apply", 0L, false, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "代码热更新 Apply 异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 39. POST /gm-console/api/ops/hotupdate/rollback (ADMIN + 非空 reason，支持 mode=TX|PREVIOUS|BASELINE)
		router.post("/gm-console/api/ops/hotupdate/rollback").handler(ctx -> {
			if (!requireRole(ctx, GmRole.ADMIN)) {
				return;
			}
			GmAuthPrincipal principal = getPrincipal(ctx);
			JsonObject json = parseJsonBody(ctx, true);
			if (json == null) {
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
						"hotupdate.rollback", 0L, false, Collections.emptyMap(), false,
						ErrorMsgEnum.request_parameter_error.getId(), "请求体为空或非合法JSON", 0, 0L);
				return;
			}
			final String mode;
			final String txId;
			final String reason;
			try {
				mode = parseStrictString(json, "mode", "PREVIOUS");
				txId = parseStrictString(json, "txId", "");
				reason = parseStrictString(json, "reason", "");
			} catch (IllegalArgumentException e) {
				String errMsg = e.getMessage();
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
						"hotupdate.rollback", 0L, false, sanitizeAuditArgs(json), false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			Map<String, Object> auditArgs = new LinkedHashMap<>();
			auditArgs.put("mode", mode);
			auditArgs.put("txId", txId);
			auditArgs.put("reason", reason);

			if (reason.isBlank() || ("TX".equalsIgnoreCase(mode) && txId.isBlank())) {
				String errMsg = reason.isBlank() ? "回滚原因 reason 不能为空" : "mode=TX 回滚必须指定 txId";
				GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
						"hotupdate.rollback", 0L, false, auditArgs, false,
						ErrorMsgEnum.request_parameter_error.getId(), errMsg, 0, 0L);
				ctx.response().setStatusCode(400);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, errMsg));
				return;
			}

			String traceId = UUID.randomUUID().toString();
			long startNs = System.nanoTime();
			executeBlockingWithLogContext(effectiveVertx, ctx, () -> {
				return HotUpdateClusterCoordinator.getInstance().rollbackCluster(
						mode, txId, principal.getOperator(), reason, traceId);
			}, false).onComplete(ar -> {
				long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				if (ar.succeeded()) {
					Map<String, Object> report = ar.result();
					boolean ok = Boolean.TRUE.equals(report.get("ok"));
					String status = String.valueOf(report.getOrDefault("status", ""));
					String summary = String.valueOf(report.getOrDefault("summary", ok ? "ok" : "failed"));
					GmResult res = ok ? GmResult.success(summary, report)
							: GmResult.fail(ErrorMsgEnum.request_parameter_error, summary);
					res.setData(report);
					res.withTraceId(traceId).withElapsedMs(elapsedMs);
					auditArgs.put("consistent", report.getOrDefault("consistent", true));
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
							"hotupdate.rollback", 0L, false, auditArgs, ok,
							ok ? 0 : res.getErrorCode(), summary, 0, elapsedMs);
					if (!ok && isClientValidationHotUpdateStatus(status)) {
						ctx.response().setStatusCode(400);
					}
					sendJson(ctx, res);
				} else if (ar.cause() instanceof HotUpdateConflictException conflict) {
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
							"hotupdate.rollback", 0L, false, auditArgs, false,
							ErrorMsgEnum.request_parameter_error.getId(), conflict.getMessage(), 0, elapsedMs);
					ctx.response().setStatusCode(409);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, conflict.getMessage()));
				} else {
					log.error("代码热更新 Rollback 异常 mode={}, txId={}", sanitizeForLog(mode), sanitizeForLog(txId), ar.cause());
					GmAuditLogService.getInstance().record(principal, "/gm-console/api/ops/hotupdate/rollback",
							"hotupdate.rollback", 0L, false, auditArgs, false,
							ErrorMsgEnum.unknown.getId(), ar.cause().getMessage(), 0, elapsedMs);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.unknown, "代码热更新 Rollback 异常: " + ar.cause().getMessage()));
				}
			});
		});

		// 40. GET /gm-console/api/ops/hotupdate/audit (READONLY 过滤 hotupdate.* 持久化审计记录)
		router.get("/gm-console/api/ops/hotupdate/audit").handler(ctx -> {
			if (!requireRole(ctx, GmRole.READONLY)) {
				return;
			}
			String operator = ctx.request().getParam("operator");
			String onlyFailedParam = ctx.request().getParam("onlyFailed");
			Boolean onlyFailed = "true".equalsIgnoreCase(onlyFailedParam) ? Boolean.TRUE : null;
			int limit = 50;
			String limitStr = ctx.request().getParam("limit");
			if (limitStr != null && !limitStr.isBlank()) {
				try {
					limit = Integer.parseInt(limitStr.trim());
				} catch (NumberFormatException e) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "limit 必须为整数"));
					return;
				}
			}
			Map<String, Object> data = GmAuditLogService.getInstance().query(operator, "hotupdate.", null, onlyFailed, limit);
			sendJson(ctx, GmResult.success("ok", data));
		});

		// 5. 静态首页单页控制台
		Handler<RoutingContext> indexHandler = ctx -> {
			String html = loadIndexHtml();
			ctx.response()
					.putHeader("Content-Type", "text/html; charset=utf-8")
					.putHeader("Cache-Control", "no-store")
					.end(html);
		};
		router.get("/gm-console").handler(indexHandler);
		router.get("/gm-console/").handler(indexHandler);
		router.get("/gm-console/index.html").handler(indexHandler);

		return router;
	}

	private static boolean isClientValidationHotUpdateStatus(String status) {
		return "HOTUPDATE_DISABLED".equals(status)
				|| "INVALID_PARAMS".equals(status)
				|| "INVALID_OR_EXPIRED_DRYRUN_TOKEN".equals(status)
				|| "DRYRUN_TOKEN_MISMATCH".equals(status)
				|| "CLUSTER_TOPOLOGY_CHANGED".equals(status)
				|| "INVALID_ROLLBACK_MODE".equals(status)
				|| "INVALID_TX_ID".equals(status);
	}

	private static final String CTX_PRINCIPAL_KEY = "gmPrincipal";

	private void handleAuth(RoutingContext ctx) {
		RunMode mode = GmSecurityPolicy.currentRunMode();
		String remoteIp = ctx.request().remoteAddress() != null ? ctx.request().remoteAddress().hostAddress() : "";
		if (GmSecurityPolicy.isRequireAuth(mode)) {
			String authHeader = ctx.request().getHeader("Authorization");
			String gmTokenHeader = ctx.request().getHeader("X-GM-Token");
			String token = GmSecurityPolicy.extractToken(authHeader, gmTokenHeader);
			GmAuthPrincipal principal = GmSecurityPolicy.authenticateToken(token, remoteIp);
			if (principal == null) {
				GmAuditLogService.getInstance().record(new GmAuthPrincipal("anonymous", GmRole.READONLY, remoteIp, false),
						ctx.request().path(), "auth.deny", 0L, false, Collections.emptyMap(),
						false, ErrorMsgEnum.gm_not.getId(), "GM HTTP 鉴权未通过", 0, 0L);
				ctx.response().setStatusCode(401);
				sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, "GM HTTP 鉴权未通过"));
				return;
			}
			ctx.put(CTX_PRINCIPAL_KEY, principal);
		} else {
			ctx.put(CTX_PRINCIPAL_KEY, GmAuthPrincipal.anonymousDev(remoteIp));
		}
		ctx.next();
	}

	private GmAuthPrincipal getPrincipal(RoutingContext ctx) {
		Object p = ctx.get(CTX_PRINCIPAL_KEY);
		if (p instanceof GmAuthPrincipal principal) {
			return principal;
		}
		String remoteIp = ctx.request().remoteAddress() != null ? ctx.request().remoteAddress().hostAddress() : "";
		return GmAuthPrincipal.anonymousDev(remoteIp);
	}

	private boolean requireRole(RoutingContext ctx, GmRole required) {
		GmAuthPrincipal principal = getPrincipal(ctx);
		if (principal.getRole().atLeast(required)) {
			return true;
		}
		String msg = "当前角色 [" + principal.getRole().name() + "] 权限不足，需要 [" + required.name() + "] 及以上权限";
		GmAuditLogService.getInstance().record(principal, ctx.request().path(), "rbac.deny", 0L, false,
				Collections.emptyMap(), false, ErrorMsgEnum.gm_not.getId(), msg, 0, 0L);
		ctx.response().setStatusCode(403);
		sendJson(ctx, GmResult.fail(ErrorMsgEnum.gm_not, msg));
		return false;
	}

	private JsonObject parseJsonBody(RoutingContext ctx, boolean required) {
		try {
			String raw = ctx.body() != null ? ctx.body().asString() : null;
			if (raw == null || raw.isBlank()) {
				if (required) {
					ctx.response().setStatusCode(400);
					sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "请求体不能为空"));
					return null;
				}
				return new JsonObject();
			}
			JsonObject json = new JsonObject(raw);
			return json;
		} catch (Exception e) {
			log.warn("解析 HTTP 请求体 JSON 失败: path={}", sanitizeForLog(ctx.request().path()), e);
			ctx.response().setStatusCode(400);
			sendJson(ctx, GmResult.fail(ErrorMsgEnum.request_parameter_error, "请求体非合法JSON: " + e.getMessage()));
			return null;
		}
	}

	private String parseStrictString(JsonObject json, String key, String defaultValue) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return defaultValue;
		}
		if (raw instanceof String s) {
			return s.trim();
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为字符串类型");
	}

	private boolean parseStrictBoolean(JsonObject json, String key, boolean defaultValue) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return defaultValue;
		}
		if (raw instanceof Boolean b) {
			return b;
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为布尔类型");
	}

	private int parseStrictInt(JsonObject json, String key, int defaultValue) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return defaultValue;
		}
		if (raw instanceof Integer i) {
			return i;
		}
		if (raw instanceof Long l) {
			if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("字段 " + key + " 超出整数范围: " + l);
			}
			return l.intValue();
		}
		if (raw instanceof Number n) {
			double d = n.doubleValue();
			if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("字段 " + key + " 必须为整数类型");
			}
			return n.intValue();
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为整数类型");
	}

	private long parseStrictLong(JsonObject json, String key, long defaultValue) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return defaultValue;
		}
		if (raw instanceof Integer i) {
			return i.longValue();
		}
		if (raw instanceof Long l) {
			return l;
		}
		if (raw instanceof Number n) {
			double d = n.doubleValue();
			if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
				throw new IllegalArgumentException("字段 " + key + " 必须为长整数类型");
			}
			return n.longValue();
		}
		if (raw instanceof String s) {
			String trimmed = s.trim();
			if (trimmed.isEmpty()) {
				return defaultValue;
			}
			try {
				return Long.parseLong(trimmed);
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("字段 " + key + " 必须为合法整数: " + raw);
			}
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为长整数类型");
	}

	@SuppressWarnings("unchecked")
	private String parseParamsAsJsonString(JsonObject json, String key) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return "{}";
		}
		if (raw instanceof JsonObject obj) {
			return obj.encode();
		}
		if (raw instanceof Map<?, ?> map) {
			return new JsonObject((Map<String, Object>) map).encode();
		}
		if (raw instanceof String s) {
			return s.trim().isEmpty() ? "{}" : s.trim();
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为 JSON 对象或 JSON 字符串");
	}

	private List<String> parseSourceList(JsonObject json) {
		List<String> out = new ArrayList<>();
		Object single = json.getValue("sourceCode");
		if (single != null) {
			if (!(single instanceof String s)) {
				throw new IllegalArgumentException("字段 sourceCode 必须为字符串类型");
			}
			if (!s.isBlank()) {
				out.add(s);
			}
		}
		Object multi = json.getValue("sources");
		if (multi != null) {
			if (multi instanceof JsonArray arr) {
				for (int i = 0; i < arr.size(); i++) {
					Object item = arr.getValue(i);
					if (item instanceof String s && !s.isBlank()) {
						out.add(s);
					} else {
						throw new IllegalArgumentException("sources[" + i + "] 必须为非空字符串");
					}
				}
			} else if (multi instanceof JsonObject obj) {
				for (String key : obj.fieldNames()) {
					Object val = obj.getValue(key);
					if (val instanceof String s && !s.isBlank()) {
						out.add(s);
					} else {
						throw new IllegalArgumentException("sources[" + key + "] 必须为非空字符串");
					}
				}
			} else {
				throw new IllegalArgumentException("字段 sources 必须为字符串数组或对象");
			}
		}
		return out;
	}

	private Map<String, String> parseCustomPanelsMap(JsonObject json) {
		Object raw = json.getValue("customPanels");
		Map<String, String> panels = new LinkedHashMap<>();
		if (raw != null) {
			if (!(raw instanceof JsonObject obj)) {
				throw new IllegalArgumentException("字段 customPanels 必须为 JSON 对象 (panelId -> html)");
			}
			for (String panelId : obj.fieldNames()) {
				Object val = obj.getValue(panelId);
				if (!(val instanceof String html)) {
					throw new IllegalArgumentException("customPanels[" + panelId + "] 必须为 HTML 字符串");
				}
				panels.put(panelId, html);
			}
		}
		Object singlePanelId = json.getValue("panelId");
		Object singlePanelHtml = json.getValue("panelHtml");
		if (singlePanelHtml != null) {
			if (!(singlePanelHtml instanceof String html)) {
				throw new IllegalArgumentException("字段 panelHtml 必须为字符串");
			}
			if (!html.isBlank()) {
				String pid = singlePanelId instanceof String s && !s.isBlank() ? s.trim() : "default";
				panels.put(pid, html);
			}
		}
		return panels;
	}

	private List<Long> parseStrictPlayerIds(JsonObject json, String key) {
		Object raw = json.getValue(key);
		if (raw == null) {
			return Collections.emptyList();
		}
		if (raw instanceof String s) {
			return OpsRepairBatchManager.parsePlayerIdsText(s);
		}
		if (raw instanceof JsonArray arr) {
			List<Long> ids = new ArrayList<>(arr.size());
			for (int i = 0; i < arr.size(); i++) {
				Object item = arr.getValue(i);
				if (item instanceof Integer iv) {
					ids.add(iv.longValue());
				} else if (item instanceof Long lv) {
					ids.add(lv);
				} else if (item instanceof Number nv) {
					double d = nv.doubleValue();
					if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
						throw new IllegalArgumentException("playerIds[" + i + "] 必须为整数: " + item);
					}
					ids.add(nv.longValue());
				} else if (item instanceof String sv && !sv.isBlank()) {
					try {
						ids.add(Long.parseLong(sv.trim()));
					} catch (NumberFormatException e) {
						throw new IllegalArgumentException("playerIds[" + i + "] 非合法整数: " + item);
					}
				} else {
					throw new IllegalArgumentException("playerIds[" + i + "] 必须为整数或数字字符串");
				}
			}
			return ids;
		}
		throw new IllegalArgumentException("字段 " + key + " 必须为数组或分隔文本");
	}

	private String resolveActionKey(String action, String cmd) {
		if (action != null && !action.isBlank()) {
			return action.trim();
		}
		if (cmd != null && !cmd.isBlank()) {
			List<String> tokens;
			try {
				tokens = GmCommandTokenizer.tokenize(cmd);
			} catch (IllegalArgumentException e) {
				log.warn("解析 GM 文本命令分词失败: cmd={}", sanitizeForLog(cmd), e);
				return null;
			}
			if (tokens.isEmpty()) {
				return null;
			}
			if (tokens.size() >= 2) {
				String composite = tokens.get(0) + "." + tokens.get(1);
				if (GmDispatcher.getInstance().hasCommand(composite)) {
					return composite;
				}
			}
			return tokens.get(0);
		}
		return null;
	}

	private static boolean parseGmBooleanArg(Object val) {
		if (val == null) {
			return false;
		}
		if (val instanceof Boolean b) {
			return b;
		}
		if (val instanceof Number n) {
			return n.longValue() != 0L;
		}
		String s = String.valueOf(val).trim();
		return "true".equalsIgnoreCase(s) || "1".equals(s);
	}

	private static java.util.Set<String> resolveDeclaredParamNames(String commandKey, java.util.Set<String> fallback) {
		try {
			GmActionSchema schema = GmDispatcher.getInstance().getActionSchema(commandKey);
			if (schema != null && schema.getParams() != null && !schema.getParams().isEmpty()) {
				java.util.Set<String> names = new java.util.LinkedHashSet<>();
				for (cn.game.games.net.game.gm.GmParamSchema param : schema.getParams()) {
					if (param != null && param.getName() != null && !param.getName().isBlank()) {
						names.add(param.getName().trim().toLowerCase(Locale.ROOT));
					}
				}
				if (!names.isEmpty()) {
					return names;
				}
			}
		} catch (Throwable ignored) {
			// 单测隔离环境可能未初始化完整 GmDispatcher
		}
		return fallback;
	}

	private static Object lookupNamedArg(Map<String, Object> args, String exactName) {
		if (args == null) {
			return null;
		}
		if (args.containsKey(exactName)) {
			return args.get(exactName);
		}
		String normalized = exactName.toLowerCase(Locale.ROOT);
		Object matched = null;
		for (Map.Entry<String, Object> entry : args.entrySet()) {
			if (entry.getKey() != null && normalized.equals(entry.getKey().trim().toLowerCase(Locale.ROOT))) {
				matched = entry.getValue();
			}
		}
		return matched;
	}

	private String extractTargetRepairId(String action, String cmd, Map<String, Object> args) {
		if (action != null && !action.isBlank() && args != null) {
			Object raw = lookupNamedArg(args, "repairId");
			return raw != null ? String.valueOf(raw).trim() : null;
		}
		if (cmd != null && !cmd.isBlank()) {
			List<String> tokens;
			try {
				tokens = GmCommandTokenizer.tokenize(cmd);
			} catch (IllegalArgumentException e) {
				return null;
			}
			if (tokens.size() < 2) {
				return null;
			}
			int startIdx = 1;
			String cmdKey = tokens.get(0);
			if (tokens.size() >= 2 && GmDispatcher.getInstance().hasCommand(tokens.get(0) + "." + tokens.get(1))) {
				cmdKey = tokens.get(0) + "." + tokens.get(1);
				startIdx = 2;
			}
			java.util.Set<String> declaredNames = resolveDeclaredParamNames(cmdKey,
					java.util.Set.of("repairid", "targetplayerid", "paramsjson", "reason", "kickafterrepair"));
			String lastNamedRepairId = null;
			String firstPositional = null;
			for (int i = startIdx; i < tokens.size(); i++) {
				String token = tokens.get(i);
				int eq = token.indexOf('=');
				if (eq > 0) {
					String k = token.substring(0, eq).trim().toLowerCase(Locale.ROOT);
					if (declaredNames.contains(k)) {
						if ("repairid".equals(k)) {
							lastNamedRepairId = token.substring(eq + 1).trim();
						}
						continue;
					}
				}
				if (firstPositional == null && !token.isBlank()) {
					firstPositional = token.trim();
				}
			}
			return lastNamedRepairId != null ? lastNamedRepairId : firstPositional;
		}
		return null;
	}

	public static boolean isFlightExportIncludeModulesRequested(String action, String cmd, Map<String, Object> args) {
		if (action != null && !action.isBlank() && args != null) {
			Object raw = lookupNamedArg(args, "includeModules");
			return raw != null && parseGmBooleanArg(raw);
		}
		if (cmd != null && !cmd.isBlank()) {
			List<String> tokens;
			try {
				tokens = GmCommandTokenizer.tokenize(cmd);
			} catch (IllegalArgumentException e) {
				return cmd.toLowerCase(Locale.ROOT).contains("includemodules");
			}
			if (tokens.size() < 2) {
				return false;
			}
			int startIdx = 1;
			String cmdKey = tokens.get(0);
			if (tokens.size() >= 2 && GmDispatcher.getInstance().hasCommand(tokens.get(0) + "." + tokens.get(1))) {
				cmdKey = tokens.get(0) + "." + tokens.get(1);
				startIdx = 2;
			}
			java.util.Set<String> declaredNames = resolveDeclaredParamNames(cmdKey,
					java.util.Set.of("targetplayerid", "includemodules", "reason"));
			Boolean lastNamedIncludeModules = null;
			boolean targetPlayerIdBoundByName = false;
			List<String> positionalTokens = new ArrayList<>();
			for (int i = startIdx; i < tokens.size(); i++) {
				String token = tokens.get(i);
				int eq = token.indexOf('=');
				if (eq > 0) {
					String k = token.substring(0, eq).trim().toLowerCase(Locale.ROOT);
					if (declaredNames.contains(k)) {
						if ("includemodules".equals(k)) {
							lastNamedIncludeModules = parseGmBooleanArg(token.substring(eq + 1).trim());
						} else if ("targetplayerid".equals(k)) {
							targetPlayerIdBoundByName = true;
						}
						continue;
					}
				}
				if (!token.isBlank()) {
					positionalTokens.add(token.trim());
				}
			}
			if (lastNamedIncludeModules != null) {
				return lastNamedIncludeModules;
			}
			// 与 GmDispatcher.bindMethodArguments 对齐：当 targetPlayerId 已按名绑定时，第 0 个剩余位置参数即绑定到 includeModules
			int includePosIdx = targetPlayerIdBoundByName ? 0 : 1;
			if (positionalTokens.size() > includePosIdx) {
				return parseGmBooleanArg(positionalTokens.get(includePosIdx));
			}
		}
		return false;
	}

	private void sendJson(RoutingContext ctx, Object obj) {
		try {
			String json = MAPPER.writeValueAsString(obj);
			ctx.response()
					.putHeader("Content-Type", "application/json; charset=utf-8")
					.end(json);
		} catch (Exception e) {
			log.error("序列化JSON响应失败", e);
			ctx.response().setStatusCode(500).end("{\"ok\":false,\"message\":\"JSON serialization error\"}");
		}
	}

	/**
	 * 实时读取控制台首页 HTML（免内存缓存，优先磁盘直读，支持全运行模式免重启热生效）
	 *
	 * @return index.html 内容
	 */
	private String loadIndexHtml() {
		return loadStaticConsoleAsset("index.html",
				"<!DOCTYPE html><html><head><title>GM Console</title></head><body><h1>GM Console</h1><p>Ready</p></body></html>");
	}

	/**
	 * 实时读取协议工作台脚本 workbench.js（免内存缓存，优先磁盘直读，支持全运行模式免重启热生效）
	 *
	 * @return workbench.js 内容
	 */
	private String loadWorkbenchJs() {
		return loadStaticConsoleAsset("workbench.js", "/* gm workbench.js not found */");
	}

	/**
	 * 按“自定义静态目录 -> 源码资源目录 -> 运行目录外置 gm-console -> classpath（禁缓存）”顺序实时加载前端静态文件
	 *
	 * @param fileName 固定白名单静态文件名（如 index.html / workbench.js）
	 * @param fallback 全部来源均缺失时的兜底内容
	 * @return 文件文本内容
	 */
	private String loadStaticConsoleAsset(String fileName, String fallback) {
		List<Path> candidates = resolveStaticAssetCandidates(fileName);
		for (Path candidate : candidates) {
			if (candidate != null && Files.isRegularFile(candidate)) {
				try {
					return Files.readString(candidate, StandardCharsets.UTF_8);
				} catch (Exception e) {
					log.warn("从磁盘热加载 GM 控制台静态文件失败: path={}", candidate, e);
				}
			}
		}
		try {
			URL resource = getClass().getClassLoader().getResource("gm-console/" + fileName);
			if (resource != null) {
				URLConnection conn = resource.openConnection();
				conn.setUseCaches(false);
				try (InputStream in = conn.getInputStream()) {
					return new String(in.readAllBytes(), StandardCharsets.UTF_8);
				}
			}
		} catch (Exception e) {
			log.warn("读取 classpath gm-console/{} 失败", fileName, e);
		}
		return fallback;
	}

	/**
	 * 解析静态资源磁盘候选路径列表（按优先级排序）
	 *
	 * @param fileName 静态文件名
	 * @return 候选磁盘路径列表
	 */
	private List<Path> resolveStaticAssetCandidates(String fileName) {
		List<Path> candidates = new ArrayList<>(5);
		String configured = System.getProperty(PROP_STATIC_DIR);
		if (configured == null || configured.isBlank()) {
			configured = System.getenv(ENV_STATIC_DIR);
		}
		if (configured != null && !configured.isBlank()) {
			candidates.add(Path.of(configured.trim()).resolve(fileName).toAbsolutePath().normalize());
		}
		candidates.add(Path.of("game", "src", "main", "resources", "gm-console", fileName).toAbsolutePath().normalize());
		candidates.add(Path.of("src", "main", "resources", "gm-console", fileName).toAbsolutePath().normalize());
		candidates.add(Path.of("gm-console", fileName).toAbsolutePath().normalize());
		candidates.add(Path.of("..", "gm-console", fileName).toAbsolutePath().normalize());
		return candidates;
	}

	private static String sanitizeForLog(String value) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(value.length());
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c < 0x20 || (c >= 0x7F && c <= 0x9F) || c == '\u2028' || c == '\u2029') {
				sb.append(' ');
			} else {
				sb.append(c);
			}
		}
		String masked = cn.game.util.log.LogContext.maskSensitiveText(sb.toString());
		return cn.game.util.log.LogContext.truncateSafely(masked, 256, "...", true);
	}

	private static Handler<RoutingContext> wrapWithLogContext(Handler<RoutingContext> delegate) {
		return ctx -> {
			String traceId = ctx.get("traceId");
			String safePath = ctx.get("safePath");
			if (traceId == null || traceId.isEmpty()) {
				String rawTrace = ctx.request().getHeader(cn.game.util.log.LogContext.HDR_TRACE_ID);
				String trimmedTrace = rawTrace != null ? rawTrace.trim() : "";
				traceId = trimmedTrace.matches("^[A-Za-z0-9_-]{1,64}$") ? trimmedTrace : cn.game.util.log.LogContext.newTraceId();
				ctx.put("traceId", traceId);
			}
			if (safePath == null) {
				safePath = sanitizeForLog(ctx.request().path());
				ctx.put("safePath", safePath);
			}
			String msgName = ctx.request().method() + " " + safePath;
			String serverId = ServerContext.getInstance().getServerId();
			try (cn.game.util.log.LogContext.Scope logScope = cn.game.util.log.LogContext.replace(
					null, null, serverId, traceId, null, msgName)) {
				delegate.handle(ctx);
			}
		};
	}

	private static <T> io.vertx.core.Future<T> executeBlockingWithLogContext(
			Vertx vertx, RoutingContext ctx, java.util.concurrent.Callable<T> callable, boolean ordered) {
		final cn.game.util.log.LogContext.Snapshot snap = cn.game.util.log.LogContext.capture();
		final String traceId = ctx != null ? ctx.get("traceId") : null;
		final String safePath = ctx != null ? ctx.get("safePath") : null;
		final String msgName = (ctx != null && safePath != null) ? (ctx.request().method() + " " + safePath) : null;
		final String serverId = ServerContext.getInstance().getServerId();
		io.vertx.core.Promise<T> promise = io.vertx.core.Promise.promise();
		vertx.executeBlocking(() -> {
			try (cn.game.util.log.LogContext.Scope s = !snap.isEmpty()
					? snap.attach()
					: cn.game.util.log.LogContext.replace(null, null, serverId, traceId, null, msgName)) {
				return callable.call();
			}
		}, ordered).onComplete(ar -> {
			try (cn.game.util.log.LogContext.Scope s = !snap.isEmpty()
					? snap.attach()
					: cn.game.util.log.LogContext.replace(null, null, serverId, traceId, null, msgName)) {
				if (ar.succeeded()) {
					promise.complete(ar.result());
				} else {
					promise.fail(ar.cause());
				}
			}
		});
		return promise.future();
	}

	private static boolean isSensitiveAuditKey(String key) {
		String low = key.toLowerCase(Locale.ROOT);
		return low.contains("token") || low.contains("secret") || low.contains("password") || low.contains("passwd")
				|| low.contains("pwd") || low.contains("passphrase") || low.contains("jwt")
				|| low.contains("apikey") || low.contains("api_key") || low.contains("api-key")
				|| low.contains("accesskey") || low.contains("access_key") || low.contains("access-key")
				|| low.contains("privatekey") || low.contains("private_key") || low.contains("private-key")
				|| low.contains("master_key") || low.contains("master-key")
				|| low.contains("encryption_key") || low.contains("encryption-key")
				|| low.contains("signing_key") || low.contains("signing-key")
				|| low.contains("mch_key") || low.contains("mch-key")
				|| low.contains("pay_sig") || low.contains("pay-sig")
				|| low.contains("ticket") || low.contains("receipt")
				|| low.contains("credential") || low.contains("authorization")
				|| low.contains("cookie") || low.contains("session");
	}

	private static Map<String, Object> sanitizeAuditArgs(JsonObject json) {
		if (json == null) {
			return new LinkedHashMap<>();
		}
		return sanitizeAuditMap(json.getMap(), 0);
	}

	private static Map<String, Object> sanitizeAuditMap(Map<?, ?> raw, int depth) {
		Map<String, Object> safe = new LinkedHashMap<>();
		if (raw == null || depth > 8) {
			return safe;
		}
		for (Map.Entry<?, ?> entry : raw.entrySet()) {
			if (entry.getKey() == null) {
				continue;
			}
			String key = String.valueOf(entry.getKey());
			if (key.isEmpty()) {
				continue;
			}
			Object val = entry.getValue();
			if (isSensitiveAuditKey(key)) {
				safe.put("has" + Character.toUpperCase(key.charAt(0)) + key.substring(1),
						val != null && !String.valueOf(val).isBlank());
			} else {
				safe.put(key, sanitizeAuditValue(val, depth + 1));
			}
		}
		return safe;
	}

	private static Object sanitizeAuditValue(Object val, int depth) {
		if (val == null || depth > 8) {
			return val == null ? null : "...(max-depth)";
		}
		if (val instanceof String s) {
			return cn.game.util.log.LogContext.maskSensitiveText(s);
		}
		if (val instanceof JsonObject jo) {
			return sanitizeAuditMap(jo.getMap(), depth);
		}
		if (val instanceof Map<?, ?> m) {
			return sanitizeAuditMap(m, depth);
		}
		if (val instanceof io.vertx.core.json.JsonArray ja) {
			return sanitizeAuditCollection(ja.getList(), depth);
		}
		if (val instanceof Collection<?> col) {
			return sanitizeAuditCollection(col, depth);
		}
		return val;
	}

	private static List<Object> sanitizeAuditCollection(Collection<?> col, int depth) {
		List<Object> list = new ArrayList<>(Math.min(col.size(), 64));
		int count = 0;
		for (Object item : col) {
			if (count++ >= 64) {
				list.add("...(truncated)");
				break;
			}
			list.add(sanitizeAuditValue(item, depth + 1));
		}
		return list;
	}
}
