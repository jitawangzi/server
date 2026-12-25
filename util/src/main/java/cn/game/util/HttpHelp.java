package cn.game.util;

import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.util.log.LogContext;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;

public class HttpHelp {
	private static Logger log = LoggerFactory.getLogger(HttpHelp.class);
	private static volatile Vertx vertx;
	private static volatile WebClient sharedClient;
	private static volatile WebClient sharedNoKeepAliveClient;
	private static volatile boolean shuttingDown = false;
	private static final Object CLIENT_LOCK = new Object();

	private static Vertx getVertx() {
		if (shuttingDown) {
			throw new IllegalStateException("HttpHelp is shutting down");
		}
		Vertx v = vertx;
		if (v == null) {
			synchronized (CLIENT_LOCK) {
				if (shuttingDown) {
					throw new IllegalStateException("HttpHelp is shutting down");
				}
				v = vertx;
				if (v == null) {
					v = Vertx.vertx();
					vertx = v;
				}
			}
		}
		return v;
	}

	private static WebClient getSharedClient() {
		if (shuttingDown) {
			throw new IllegalStateException("HttpHelp is shutting down");
		}
		WebClient c = sharedClient;
		if (c == null) {
			synchronized (CLIENT_LOCK) {
				if (shuttingDown) {
					throw new IllegalStateException("HttpHelp is shutting down");
				}
				c = sharedClient;
				if (c == null) {
					c = WebClient.create(getVertx());
					sharedClient = c;
				}
			}
		}
		return c;
	}

	private static WebClient getNoKeepAliveClient() {
		if (shuttingDown) {
			throw new IllegalStateException("HttpHelp is shutting down");
		}
		WebClient c = sharedNoKeepAliveClient;
		if (c == null) {
			synchronized (CLIENT_LOCK) {
				if (shuttingDown) {
					throw new IllegalStateException("HttpHelp is shutting down");
				}
				c = sharedNoKeepAliveClient;
				if (c == null) {
					WebClientOptions options = new WebClientOptions().setUserAgent("My-App/1.2.3").setKeepAlive(false);
					c = WebClient.create(getVertx(), options);
					sharedNoKeepAliveClient = c;
				}
			}
		}
		return c;
	}

	public static void postAsync(int port, String host, String url, String body, Consumer<Object> success, Consumer<Object> fail) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		getNoKeepAliveClient().post(port, host, url).sendBuffer(Buffer.buffer(body)).onComplete(ar -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (ar.succeeded()) {
					io.vertx.ext.web.client.HttpResponse<Buffer> result = ar.result();
					if (success != null) {
						success.accept(result.body());
					}
				} else {
					Throwable err = ar.cause();
					if (fail != null) {
						fail.accept(err);
					}
					log.error("HTTP postAsync failed host={}:{} errClass={} err={}\n{}", host, port,
							err != null ? err.getClass().getName() : "",
							err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
							LogContext.formatMaskedThrowable(err));
				}
			}
		});

	}

	private static String sanitizeUrlForLog(String url) {
		if (url == null || url.isEmpty()) {
			return "";
		}
		int qIdx = url.indexOf('?');
		int fIdx = url.indexOf('#');
		int cut = (qIdx >= 0 && fIdx >= 0) ? Math.min(qIdx, fIdx) : Math.max(qIdx, fIdx);
		String base = cut >= 0 ? url.substring(0, cut) : url;
		int schemeEnd = base.indexOf("://");
		if (schemeEnd >= 0) {
			int authStart = schemeEnd + 3;
			int pathStart = base.indexOf('/', authStart);
			int authEnd = pathStart >= 0 ? pathStart : base.length();
			String auth = base.substring(authStart, authEnd);
			int atIdx = auth.lastIndexOf('@');
			if (atIdx >= 0) {
				base = base.substring(0, authStart) + "***@" + auth.substring(atIdx + 1) + base.substring(authEnd);
			} else {
				String lowerAuth = auth.toLowerCase(java.util.Locale.ROOT);
				int pct2540 = lowerAuth.lastIndexOf("%2540");
				int pct40 = lowerAuth.lastIndexOf("%40");
				if (pct2540 >= 0 && pct2540 >= pct40) {
					base = base.substring(0, authStart) + "***" + auth.substring(pct2540) + base.substring(authEnd);
				} else if (pct40 >= 0) {
					base = base.substring(0, authStart) + "***" + auth.substring(pct40) + base.substring(authEnd);
				}
			}
		}
		if (cut >= 0) {
			base = LogContext.maskTrailingTruncatedUrlUserinfo(base);
		}
		return LogContext.maskSensitiveText(base);
	}

	/**
	 * 关闭懒创建的独立 Vert.x 与 WebClient 资源（未初始化时零开销短路）。
	 */
	public static void shutdown() {
		WebClient c1;
		WebClient c2;
		Vertx v;
		synchronized (CLIENT_LOCK) {
			shuttingDown = true;
			c1 = sharedClient;
			c2 = sharedNoKeepAliveClient;
			v = vertx;
			sharedClient = null;
			sharedNoKeepAliveClient = null;
			vertx = null;
		}
		if (c1 != null) {
			try {
				c1.close();
			} catch (Throwable ignored) {
			}
		}
		if (c2 != null) {
			try {
				c2.close();
			} catch (Throwable ignored) {
			}
		}
		if (v != null) {
			try {
				v.close().toCompletionStage().toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS);
			} catch (InterruptedException ie) {
				Thread.currentThread().interrupt();
				log.warn("HttpHelp vertx close interrupted");
			} catch (Throwable e) {
				log.warn("HttpHelp vertx close warning: {}", LogContext.maskSensitiveText(e.getMessage()));
			}
		}
	}

	public static void postJSonUrl( String url, Object body,Consumer<String> successFun , Consumer<Exception> failFun) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		try {
			Future<HttpResponse<Buffer>> reslutFuture = getSharedClient().postAbs(url)
//				.putHeader("Content-Type", "charset=utf-8")
					.sendJson(body);
			reslutFuture
					.onSuccess(
							result -> {
								try (LogContext.Scope logScope = logSnap.attach()) {
									if (result != null && successFun != null) {
										successFun.accept(result.bodyAsString());
									}
								}
							})
					.onFailure(
							err -> {
								try (LogContext.Scope logScope = logSnap.attach()) {
									log.error("HTTP postJSonUrl failed url={} err={}\n{}", sanitizeUrlForLog(url),
											err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
											LogContext.formatMaskedThrowable(err));
									if (failFun != null) {
										failFun.accept(new RuntimeException(err));
									}
								}
							});
		} catch (Exception e) {
			log.error("HTTP postJSonUrl failed url={} err={}\n{}", sanitizeUrlForLog(url),
					LogContext.maskSensitiveText(e.getMessage()), LogContext.formatMaskedThrowable(e));
			if (failFun != null){
				failFun.accept(e);
			}
			throw e;
		}
	}

	public static void sendForm() {
		final LogContext.Snapshot logSnap = LogContext.capture();
		MultiMap multiMap = MultiMap.caseInsensitiveMultiMap();
		multiMap.add("name", "yitian");
		multiMap.add("age", "25");
		getNoKeepAliveClient().post("httpbin.org", "/post").sendForm(multiMap).onComplete(ar -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (ar.succeeded()) {
					io.vertx.ext.web.client.HttpResponse<Buffer> response = ar.result();
					log.debug("sendForm response received len={}", response.body() != null ? response.body().length() : 0);
				} else {
					Throwable err = ar.cause();
					log.error("Failed to send form errClass={} err={}\n{}",
							err != null ? err.getClass().getName() : "",
							err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
							LogContext.formatMaskedThrowable(err));
				}
			}
		});
	}

	public enum HttpMethodType {
		GET, POST
	}

	public static void main(String args[]) {
		postAsync(13333, "127.0.0.1", "/index.html", "a=b", System.out::print, null);
	}
}
