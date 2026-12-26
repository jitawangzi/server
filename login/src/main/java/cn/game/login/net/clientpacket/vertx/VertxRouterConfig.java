package cn.game.login.net.clientpacket.vertx;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import cn.game.core.base.ServerContext;
import cn.game.core.net.vertx.VxHolder;
import cn.game.util.log.LogContext;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.CorsHandler;
import io.vertx.ext.web.handler.StaticHandler;

@Configuration
public class VertxRouterConfig {

	private static final Logger logger = LoggerFactory.getLogger(VertxRouterConfig.class);

	/** RoutingContext 中保存已解析账号 ID 的键名，供 endHandler 与 failureHandler 复用。 */
	public static final String CTX_ACCOUNT_ID = "accountId";

	/** RoutingContext 中保存已解析玩家 ID 的键名，供 endHandler 与 failureHandler 复用。 */
	public static final String CTX_PLAYER_ID = "playerId";

	/** 外部透传 X-Trace-Id 白名单，防止超长或特殊字符日志注入。 */
	private static final java.util.regex.Pattern SAFE_TRACE_ID_PATTERN = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

	/**
	 * 校验外部传入的 X-Trace-Id，不合法时重新生成安全追踪 ID。
	 *
	 * @param incomingTrace 原始请求头 X-Trace-Id
	 * @return 合法的追踪 ID
	 */
	static String sanitizeTraceId(String incomingTrace) {
		if (incomingTrace != null) {
			String trimmed = incomingTrace.trim();
			if (SAFE_TRACE_ID_PATTERN.matcher(trimmed).matches()) {
				return trimmed;
			}
		}
		return LogContext.newTraceId();
	}

	/**
	 * 绑定已解析的账号 ID 到当前线程日志上下文与 HTTP RoutingContext，避免后续异步回调/结束日志丢失 account_id。
	 *
	 * @param ctx       HTTP 路由上下文，可为空
	 * @param accountId 账号标识
	 */
	public static void bindAccount(RoutingContext ctx, String accountId) {
		if (accountId == null) {
			return;
		}
		String trimmed = accountId.trim();
		if (trimmed.isEmpty()) {
			return;
		}
		LogContext.updateAccount(trimmed);
		if (ctx != null) {
			ctx.put(CTX_ACCOUNT_ID, trimmed);
		}
	}

	/**
	 * 绑定已解析的玩家 ID 与账号 ID 到当前线程日志上下文与 HTTP RoutingContext，
	 * 供响应结束日志、失败日志及外层回调复用。
	 *
	 * @param ctx       HTTP 路由上下文，可为空
	 * @param playerId  玩家 ID，大于 0 时写入
	 * @param accountId 账号标识，非空时写入
	 */
	public static void bindPlayer(RoutingContext ctx, Long playerId, String accountId) {
		if (playerId != null && playerId > 0) {
			String pid = Long.toString(playerId);
			LogContext.updatePlayer(playerId, accountId, null);
			if (ctx != null) {
				ctx.put(CTX_PLAYER_ID, pid);
			}
		}
		bindAccount(ctx, accountId);
	}

	@Autowired
	private List<BaseVertxHandler> handlers;

	@Bean
	public Router configRouter() {
		Router router = Router.router(VxHolder.vertx);

		// ==================== 全局中间件配置 ====================
		// 1. 请求生命周期日志（第一个处理器）
		router.route().handler(createRequestLogger());

		// 2. 安全过滤器
		router.route().handler(wrapWithLogContext(new SecurityHandler()));

		// 3. Body处理器
		router.route()
				.handler(wrapWithLogContext(BodyHandler.create()
						.setHandleFileUploads(false)
						.setMergeFormAttributes(false)
						.setDeleteUploadedFilesOnEnd(true)
						.setBodyLimit(1024 * 1024))); // 1MB限制

		// 4. 后置Body解析验证
		router.route().handler(wrapWithLogContext(createBodyValidationHandler()));

		// ==================== 功能中间件 ====================
		configureCors(router);
		configureStatic(router);

		// ==================== 业务路由注册 ====================
		registerHandlers(router);

		// ==================== 错误处理 ====================
		router.route().failureHandler(createErrorHandler());

		return router;
	}

	// ==================== 中间件构造方法 ====================
	private Handler<RoutingContext> createRequestLogger() {
		return ctx -> {
			long startNs = System.nanoTime();
			String incomingTrace = ctx.request().getHeader("X-Trace-Id");
			String requestId = sanitizeTraceId(incomingTrace);
			String serverId = ServerContext.getInstance().getServerId();
			String safePath = sanitizeForLog(ctx.request().path());
			String msgName = ctx.request().method() + " " + safePath;

			// 将requestId与已消毒路径存入上下文，供下游业务路由与错误处理器复用
			ctx.put("requestId", requestId);
			ctx.put("safePath", safePath);
			ctx.response().putHeader("X-Trace-Id", requestId);

			try (LogContext.Scope logScope = LogContext.replace(null, null, serverId, requestId, null, msgName)) {
				// 记录请求开始
				logger.info("[{}] {} {} from {}", requestId, ctx.request().method(), safePath, ctx.request().remoteAddress());
			}

			// 响应结束回调
			ctx.response().endHandler(v -> {
				long duration = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
				String playerId = ctx.get(CTX_PLAYER_ID);
				String accountId = ctx.get(CTX_ACCOUNT_ID);
				try (LogContext.Scope logScope = LogContext.replace(playerId, accountId, serverId, requestId, null, msgName)) {
					logger.info("[{}] Response {} ({} ms) [Size: {}b]", requestId, ctx.response().getStatusCode(), duration,
							ctx.response().bytesWritten());
				}
			});

			ctx.next();
		};
	}

	private Handler<RoutingContext> createBodyValidationHandler() {
		return ctx -> {
			// 记录Body信息
			if (ctx.body() != null) {
				if (logger.isDebugEnabled()) {
					logger.debug("[{}] Body received: {} bytes", ctx.get("requestId"), ctx.body().length());
				}
			}
			ctx.next();
		};
	}

	private Handler<RoutingContext> createErrorHandler() {
		return ctx -> {
			Throwable error = ctx.failure();
			String requestId = ctx.get("requestId");
			String playerId = ctx.get(CTX_PLAYER_ID);
			String accountId = ctx.get(CTX_ACCOUNT_ID);
			String serverId = ServerContext.getInstance().getServerId();
			String cachedSafePath = ctx.get("safePath");
			String safePath = cachedSafePath != null ? cachedSafePath : sanitizeForLog(ctx.request().path());
			String msgName = ctx.request().method() + " " + safePath;

			try (LogContext.Scope logScope = LogContext.replace(playerId, accountId, serverId, requestId, null, msgName)) {
				String safeErrMsg = error != null && error.getMessage() != null
						? LogContext.maskSensitiveText(error.getMessage())
						: "unknown";
				if (error != null) {
					logger.error("[{}] Request failed: {} {} errClass={}\n{}", requestId, ctx.statusCode(), safeErrMsg,
							error.getClass().getName(), LogContext.formatMaskedThrowable(error));
				} else {
					logger.error("[{}] Request failed: {} {}", requestId, ctx.statusCode(), safeErrMsg);
				}
			}

			var runMode = ServerContext.getInstance().getRunMode();
			String clientError = (runMode != null && runMode.isProduction())
					? "Internal Server Error"
					: (error != null && error.getMessage() != null ? LogContext.maskSensitiveText(error.getMessage()) : "Internal Server Error");
			if (!ctx.response().ended() && !ctx.response().closed()) {
				ctx.response()
						.setStatusCode(ctx.statusCode() > 0 ? ctx.statusCode() : 500)
						.putHeader("Content-Type", "application/json")
						.end(new JsonObject().put("requestId", requestId).put("error", clientError).encode());
			}
		};
	}

	// ==================== 路由注册方法 ====================
	private void registerHandlers(Router router) {
		for (BaseVertxHandler handler : handlers) {
			// 优先使用注解方式
			VertxRoute route = handler.getClass().getAnnotation(VertxRoute.class);
			if (route != null) {
				// 注解方式注册路由
				registerAnnotationRoute(router, route, handler);
			} else if (handler.getPath() != null) {
				// 接口方式注册路由
				registerInterfaceRoute(router, handler);
			} else {
				throw new IllegalArgumentException("Handler配置错误: " + handler.getClass().getName());
			}
		}
	}

	private Handler<RoutingContext> wrapWithLogContext(Handler<RoutingContext> handler) {
		return ctx -> {
			String requestId = ctx.get("requestId");
			String playerId = ctx.get(CTX_PLAYER_ID);
			String accountId = ctx.get(CTX_ACCOUNT_ID);
			String serverId = ServerContext.getInstance().getServerId();
			String cachedSafePath = ctx.get("safePath");
			String safePath = cachedSafePath != null ? cachedSafePath : sanitizeForLog(ctx.request().path());
			String msgName = ctx.request().method() + " " + safePath;
			try (LogContext.Scope logScope = LogContext.replace(playerId, accountId, serverId, requestId, null, msgName)) {
				handler.handle(ctx);
			}
		};
	}

	private void registerAnnotationRoute(Router router, VertxRoute route, Handler<RoutingContext> handler) {
		logger.info("注册路由: {} {} -> {}", route.method(), route.value(), handler.getClass().getSimpleName());

//		router.route(route.value()).method(HttpMethod.valueOf(route.method())).handler(handler);
		router.route(route.value()).handler(wrapWithLogContext(handler));
	}

	private void registerInterfaceRoute(Router router, BaseVertxHandler handler) {
		logger.info("注册路由: {} -> {}", handler.getPath(), handler.getClass().getSimpleName());
		router.route(handler.getPath()).handler(wrapWithLogContext(handler));
	}

	// ==================== 静态资源配置 ====================
	private void configureStatic(Router router) {

		StaticHandler staticHandler = StaticHandler.create()
//				.setAllowRootFileSystemAccess(false)
				.setCachingEnabled(true)
				.setFilesReadOnly(true)
				.setMaxAgeSeconds(24 * 60 * 60) // 24小时缓存
				.setDirectoryListing(false); // 禁止目录浏览

		router.route("/*").handler(wrapWithLogContext(staticHandler));

		logger.info("静态资源路由已配置");
	}

	// ==================== CORS配置 ====================
	private void configureCors(Router router) {

		Set<String> allowedHeaders = new HashSet<>();
		allowedHeaders.add("x-requested-with");
		allowedHeaders.add("Access-Control-Allow-Origin");
		allowedHeaders.add("origin");
		allowedHeaders.add("Content-Type");
		allowedHeaders.add("accept");
		allowedHeaders.add("X-Trace-Id");

		Set<HttpMethod> allowedMethods = new HashSet<>();
		allowedMethods.add(HttpMethod.GET);
		allowedMethods.add(HttpMethod.POST);
		allowedMethods.add(HttpMethod.OPTIONS);

		router.route().handler(wrapWithLogContext(CorsHandler.create()
				.allowedHeaders(allowedHeaders)
				.exposedHeader("X-Trace-Id")
				.allowedMethods(allowedMethods)));

		logger.info("CORS策略已配置");
	}

	public static String sanitizeForLog(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		String masked = LogContext.maskSensitiveText(raw);
		StringBuilder sb = new StringBuilder(Math.min(masked.length(), 256));
		for (int i = 0; i < masked.length() && sb.length() < 256; i++) {
			char c = masked.charAt(i);
			if (c < 0x20 || (c >= 0x7F && c <= 0x9F) || c == '\u2028' || c == '\u2029') {
				sb.append(' ');
			} else {
				sb.append(c);
			}
		}
		if (masked.length() > 256) {
			sb.append("...(truncated)");
		}
		return sb.toString();
	}
}

// ==================== 安全处理器增强版 ====================
class SecurityHandler implements Handler<RoutingContext> {
	private static final Logger logger = LoggerFactory.getLogger(SecurityHandler.class);

	@Override
	public void handle(RoutingContext ctx) {
		try {
			String path = URLDecoder.decode(ctx.request().path(), StandardCharsets.UTF_8);
			String requestId = ctx.get("requestId");

			// 路径安全检查
			if (isInvalidPath(path)) {
				logger.warn("[{}] 拦截危险路径: {}", requestId, VertxRouterConfig.sanitizeForLog(path));
				sendBlockResponse(ctx, 400, "Invalid path");
				return;
			}

			// HTTPS重定向检查（可选）
			if (!ctx.request().isSSL() && "http".equals(ctx.request().scheme())) {
				logger.info("[{}] 非安全HTTP请求", requestId);
				// 这里可以添加重定向逻辑
			}

			ctx.next();
		} catch (IllegalArgumentException e) {
			logger.warn("拦截非法URL编码路径: err={}", VertxRouterConfig.sanitizeForLog(e.getMessage()));
			sendBlockResponse(ctx, 400, "Invalid path encoding");
		} catch (Exception e) {
			logger.error("安全检测异常: errClass={} err={}\n{}", e.getClass().getName(),
					VertxRouterConfig.sanitizeForLog(e.getMessage()),
					LogContext.formatMaskedThrowable(e));
			sendBlockResponse(ctx, 500, "Security check failed");
		}
	}

	private boolean isInvalidPath(String decodedPath) {
		return decodedPath.contains("../") || decodedPath.contains("..\\") || decodedPath.contains("%2e%2e%2f")
				|| decodedPath.contains("%2e%2e/") || decodedPath.contains("..%2f") || !decodedPath.matches("^[a-zA-Z0-9/._-]+$");
	}

	private void sendBlockResponse(RoutingContext ctx, int code, String message) {
		if (ctx == null || ctx.response().ended() || ctx.response().headWritten()) {
			return;
		}
		ctx.response()
				.setStatusCode(code)
				.putHeader("Content-Type", "application/json")
				.end(new JsonObject().put("requestId", ctx.get("requestId")).put("error", message).encode());
	}
}