package cn.game.core.net.vertx;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.Config;
import com.ctrip.framework.apollo.ConfigService;

import cn.game.core.base.ServerContext;
import cn.game.core.execute.TimingMetrics;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.vertx.codec.CustomMessageCodec;
import cn.game.core.net.vertx.codec.ProtobufMessageCodec;
import cn.game.core.net.vertx.codec.ProtobufProtocolCodec;
import cn.game.core.net.vertx.codec.ProtocolCodec;
import cn.game.core.net.vertx.codec.UniversalMessageCodec;
import cn.game.core.util.AsyncUtils;
import cn.game.util.IpUtil;
import cn.game.util.LockUtil;
import cn.game.util.ServerType;
import cn.game.util.ZkHelper;
import cn.game.util.log.LogContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.vertx.core.Context;
import io.vertx.core.Deployable;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Verticle;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBusOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpResponseExpectation;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.internal.buffer.BufferInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.core.spi.cluster.ClusterManager;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.VertxJmxMetricsOptions;
import io.vertx.micrometer.VertxPrometheusOptions;
import io.vertx.spi.cluster.zookeeper.ZookeeperClusterManager;

/**
 * 方便获取进程内vertx实例，一般一个进程一个vertx实例 跨进程的通讯，一般也封装在这里
 * 2021年4月12日 上午10:27:07
 * @author SYQ
 */
public class VxHolder {

	private static final Logger log = LoggerFactory.getLogger(VxHolder.class);

	public static Vertx vertx;
	public static final ProtobufMessageCodec protobufMessageCodec = new ProtobufMessageCodec();
	public static final CustomMessageCodec customMessageCodec = new CustomMessageCodec();
	public static final ProtocolCodec<?> protocolCodec = new ProtocolCodec<IProtocol<?>>();
	public static final UniversalMessageCodec universalMessageCodec = new UniversalMessageCodec();
	/** 如果直接发protobuf类型的消息，需要指定这个 */
	public static final DeliveryOptions protobufOptions = new DeliveryOptions().setCodecName(protobufMessageCodec.name());
	public static final DeliveryOptions customOptions = new DeliveryOptions().setCodecName(customMessageCodec.name());
	/** IProtocol类型消息 */
	public static final DeliveryOptions protocolOptions = new DeliveryOptions().setCodecName(protocolCodec.name());
	public static final DeliveryOptions defaultOptions = new DeliveryOptions();

	public static final DeliveryOptions universalOptions = new DeliveryOptions().setCodecName(universalMessageCodec.name());
	private static List<Verticle> verticles;
	public static ZookeeperClusterManager zookeeperClusterManager;

	private static WebClient httpClient;
//	private static WebClientOptions webClientOption = new WebClientOptions().setSsl(true).setDefaultPort(443).setConnectTimeout(5000);
	private static WebClientOptions webClientOption = new WebClientOptions().setDefaultPort(80).setConnectTimeout(5000);

	private VxHolder() {
	};

	public static synchronized void init() throws Exception {

		String serverId = ServerContext.getInstance().getServerId();
		ServerType serverType = ServerContext.getInstance().getServerType();
		EventBusOptions eventBusOptions = new EventBusOptions().setHost(IpUtil.defaultAddress());
		// 设置集群节点元数据
		eventBusOptions.setClusterNodeMetadata(new JsonObject().put("serverId", serverId).put("serverType", serverType.name()));

		Config zkConfig = ConfigService.getConfig("zookeeper");
		String content = zkConfig.getProperty("zk", null);
		JsonObject conf = new JsonObject(content);

		zookeeperClusterManager = new ZookeeperClusterManager(conf);

		VertxOptions options = new VertxOptions().setEventBusOptions(eventBusOptions);
		//
//		options.setMetricsOptions(new DropwizardMetricsOptions().setEnabled(true).setJmxEnabled(true).setJmxDomain("vertx-metrics"));
		options.setMetricsOptions(new MicrometerMetricsOptions()
				// 启用 JMX
				.setJmxMetricsOptions(new VertxJmxMetricsOptions().setEnabled(true).setStep(10) // 指标刷新间隔
				)
				// 启用 Prometheus（按需开启）
				.setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true)
						.setStartEmbeddedServer(true) // 启动内置 HTTP 服务器
						.setEmbeddedServerOptions(
								new HttpServerOptions().setPort(cn.game.util.Config.VERTX_PROMETHEU_HTTP_PORT).setHost("0.0.0.0"))
						.setEmbeddedServerEndpoint("/metrics"))
				.setEnabled(false));

		if (!ServerContext.getInstance().getRunMode().isProduction()) {
			options.setBlockedThreadCheckInterval(Integer.MAX_VALUE);
		}
		options.setInternalBlockingPoolSize(32);
		options.setWorkerPoolSize(options.getEventLoopPoolSize() * 2);

		Future<Vertx> clusteredVertxFuture = Vertx.builder().with(options).withClusterManager(zookeeperClusterManager).buildClustered();

		vertx = clusteredVertxFuture.toCompletionStage().toCompletableFuture().get(3000, TimeUnit.SECONDS);
		vertx.exceptionHandler(e -> {
			try (LogContext.Scope logScope = LogContext.emptySnapshot().attach()) {
				log.error("vertx uncaptured exception: {}\n{}",
						e != null ? LogContext.maskSensitiveText(e.getMessage()) : "",
						LogContext.formatMaskedThrowable(e));
			}
		});
		if (ServerContext.getInstance().getRunMode().isTest()) {
			EventBusMessageInterceptor.register(vertx);
			EventLoopBlockingDetector.detectBlocking(vertx); 
			EventLoopHealthChecker.startChecking(vertx); 
		}
		httpClient = WebClient.create(vertx, webClientOption);

		vertx.eventBus().registerDefaultCodec(ProtobufProtocol.class, new ProtobufProtocolCodec());
		vertx.eventBus().registerCodec(protobufMessageCodec);
		vertx.eventBus().registerCodec(protocolCodec);
		vertx.eventBus().registerCodec(customMessageCodec);

		vertx.eventBus().registerCodec(universalMessageCodec);

		deployVerticles();
	}

	
	@Deprecated
	private static void startClusterHealthCheck() {
	    // 每30s检查一次集群健康状态
	    vertx.setPeriodic(30000, id -> {
	        try {
	            ClusterManager cm = ((VertxInternal) vertx).clusterManager();
	            if (cm != null && cm instanceof ZookeeperClusterManager) {
	                boolean isActive = cm.isActive();
	                List<String> nodes = cm.getNodes(); 
	                int nodeCount = nodes.size();
	                log.info("集群健康检查: active={}, nodesCount={}, nodes={}", isActive, nodeCount,nodes);
	                
	                if (!isActive || nodeCount < 2) {
	                    log.warn("集群状态异常: active={}, nodesCount={}, nodes={}", isActive, nodeCount,nodes);
	                }
	            }
	        } catch (Exception e) {
	            log.error("集群健康检查失败", e);
	        }
	    });
	}
	private static void deployVerticles() throws Exception {

		if (verticles != null) {

			for (Verticle verticle : verticles) {
				deployVerticleSync(verticle);
			}
		}
	}

	/**
	 * 同步部署Verticle，只在服务器启动时使用
	 * @param verticle
	 * @return
	 * @throws InterruptedException
	 * @throws TimeoutException
	 * @throws ExecutionException
	 */
	public static String deployVerticleSync(Verticle verticle) throws Exception {
		return deployVerticleSync(verticle, new DeploymentOptions()) ;
	}
	public static String deployVerticleSync(Deployable verticle, DeploymentOptions options) throws Exception {
		String string = vertx.deployVerticle(verticle,options)
				.toCompletionStage()
				.toCompletableFuture()
				.get(getDeployVerticleWaitTime(), TimeUnit.SECONDS);
		log.info("部署Verticle[{}]成功： ", verticle);
		return string;
	}

	public static String deployVerticleSync(Class<? extends Verticle> verticleClass, DeploymentOptions options)
			throws InterruptedException, ExecutionException, TimeoutException {
		String string = vertx.deployVerticle(verticleClass, options)
				.toCompletionStage()
				.toCompletableFuture()
				.get(getDeployVerticleWaitTime(), TimeUnit.SECONDS);
		log.info("部署Verticle[{}]成功： ", verticleClass);
		return string;
	}

	public static String deployVerticleSync(Verticle verticle, DeploymentOptions options)
			throws InterruptedException, ExecutionException, TimeoutException {
		String string = vertx.deployVerticle(verticle, options)
				.toCompletionStage()
				.toCompletableFuture()
				.get(getDeployVerticleWaitTime(), TimeUnit.SECONDS);
		log.info("部署Verticle[{}]成功： ", verticle.getClass().getSimpleName());
		return string;
	}

	public static void deployVerticle(Verticle verticle) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		Future<String> deployVerticle = vertx.deployVerticle(verticle);
		deployVerticle.onSuccess(r -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				log.info("部署Verticle[{}]成功： ", verticle);
			}
		}).onFailure(e -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				log.error("部署Verticle[{}]失败: {}\n{}", verticle,
						e != null ? LogContext.maskSensitiveText(e.getMessage()) : "",
						LogContext.formatMaskedThrowable(e));
			}
		});
	}

	private static int getDeployVerticleWaitTime() {
		if (ServerContext.getInstance().getRunMode().isProduction()) {
			return 10;
		}
		return 300;
	}

	public static Future<String> deployVerticleFuture(Verticle verticle) {
		Future<String> deployVerticle = vertx.deployVerticle(verticle);
		return deployVerticle;
	}

	public static void setVerticles(List<Verticle> verticles) {
		VxHolder.verticles = verticles;
	}

	/** 
	 * 给某类服务器发送消息，消息会负载到某个节点中。 
	 * @param <T>
	 * @param serverType
	 * @param message 实际的消息，目前支持protobuf的Message和IProtocol两种类型
	 * IProtocol 的类型注意设置msgId
	 * @return
	 */
	public static <T> Future<T> requestRemoteServer(ServerType serverType, Object message) {
		return requestRemoteServer(serverType.name(), message);
	}

	/**
	 * 基于给定选项克隆一份并注入当前线程 {@link LogContext} 的跨进程追踪头，绝不修改共享的静态 {@link DeliveryOptions}。
	 *
	 * @param base 基础投递选项，为空时按 universalOptions 克隆
	 * @return 携带 trace-id 及玩家/账号/区服透传头的新投递选项
	 */
	public static DeliveryOptions withTraceHeaders(DeliveryOptions base) {
		String traceId = LogContext.currentTraceId();
		String playerId = LogContext.currentPlayerId();
		String accountId = LogContext.currentAccountId();
		String serverId = LogContext.currentServerId();
		if (traceId == null && playerId == null && accountId == null && serverId == null) {
			return base != null ? base : universalOptions;
		}
		DeliveryOptions options = base != null ? new DeliveryOptions(base) : new DeliveryOptions(universalOptions);
		if (traceId != null && (options.getHeaders() == null || !options.getHeaders().contains(LogContext.HDR_TRACE_ID))) {
			options.addHeader(LogContext.HDR_TRACE_ID, traceId);
		}
		if (playerId != null && (options.getHeaders() == null || !options.getHeaders().contains(LogContext.HDR_PLAYER_ID))) {
			options.addHeader(LogContext.HDR_PLAYER_ID, playerId);
		}
		if (accountId != null && (options.getHeaders() == null || !options.getHeaders().contains(LogContext.HDR_ACCOUNT_ID))) {
			options.addHeader(LogContext.HDR_ACCOUNT_ID, accountId);
		}
		if (serverId != null && (options.getHeaders() == null || !options.getHeaders().contains(LogContext.HDR_SERVER_ID))) {
			options.addHeader(LogContext.HDR_SERVER_ID, serverId);
		}
		return options;
	}

	/** 
	 * 给某地址的服务器发送消息。 
	 * @param <T>
	 * @param serverId 服务器地址
	 * @param message 实际的消息，目前支持protobuf的Message和IProtocol类型
	 * IProtocol 的类型注意设置msgId
	 * @return
	 */
	public static <T> Future<T> requestRemoteServer(String serverId, Object message) {
		if (message instanceof com.google.protobuf.MessageLite.Builder) {
			message = ((com.google.protobuf.MessageLite.Builder) message).build();
		}
		if (message instanceof com.google.protobuf.Message || message instanceof IProtocol) {
			return vertx.eventBus().request(serverId, message, withTraceHeaders(universalOptions)).map(msg -> convertResponseObject(msg.body()));
		} else {
			throw new IllegalArgumentException("不支持的vertx消息类型：" + message.getClass().getName());
		}
	}

	/** 
	 * 发送消息到远程服务器，不需要返回消息
	 * @param serverType
	 * @param message
	 */
	public static void sendRemoteServer(ServerType serverType, Object message) {
		sendRemoteServer(serverType.name(), message);
	}

	/** 
	 * 发送消息到远程服务器，不需要返回消息
	 * @param serverId
	 * @param message
	 */
	public static void sendRemoteServer(String serverId, Object message) {
		if (message instanceof com.google.protobuf.MessageLite.Builder) {
			message = ((com.google.protobuf.MessageLite.Builder) message).build();
		}
		if (message instanceof com.google.protobuf.Message || message instanceof IProtocol) {
			vertx.eventBus().send(serverId, message, withTraceHeaders(universalOptions));
		} else {
			throw new IllegalArgumentException("不支持的vertx消息类型：" + message.getClass().getName());
		}
	}

	private static <T> T convertResponseObject(Object body) {
		if (body instanceof com.google.protobuf.Message) {
			return (T) body;
		}
		if (body instanceof IProtocol) {
			return (T) ((IProtocol) body).getData();
		}
		throw new UnsupportedOperationException("Unsupported ResponseObject message type: " + body);
	}

	/**
	 * 给某类服务器广播消息
	 * 
	 * @param serverType
	 * @param message 实际的消息，目前支持protobuf的Message和IProtocol类型
	 * IProtocol 的类型注意设置msgId
	 */
	public static void broadcastRemoteServer(ServerType serverType, Object message) {
		String serverAddr = serverType.name();
		if (message instanceof com.google.protobuf.MessageLite.Builder) {
			message = ((com.google.protobuf.MessageLite.Builder) message).build();
		}
		vertx.eventBus().publish(serverAddr, message, withTraceHeaders(universalOptions));
	}

	public static Buffer toBuffer(int msgId, byte[] byteArray) {
		CompositeByteBuf compositeBuffer = Unpooled.compositeBuffer(2);
		ByteBuf headerBuf = Unpooled.buffer(4);
		headerBuf.writeInt(msgId);
		ByteBuf bodyBuf = Unpooled.wrappedBuffer(byteArray);
		compositeBuffer.addComponents(headerBuf, bodyBuf);
		compositeBuffer.writerIndex(headerBuf.readableBytes() + bodyBuf.readableBytes());
		return BufferInternal.buffer(compositeBuffer);
//		return Buffer.buffer(compositeBuffer);
	}

	public static String rpcServiceAddr(String serverId) {
		return serverId + ".rpc.service";
	}

	public static String rpcServiceAddr(ServerType serverType) {
		return serverType.name() + ".rpc.service";
	}

	/** 
	 * http 请求
	 * @param method
	 * @param requestURI
	 * @param body
	 * @param successHandler
	 * @param failedHandler
	 */
	public static void request(HttpMethod method, String requestURI, JsonObject param, Handler<JsonObject> successHandler,
			Handler<Throwable> failedHandler) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		HttpRequest<Buffer> request = httpClient.requestAbs(method, requestURI);
//				.expect(ResponsePredicate.JSON),
//				.expect(ResponsePredicate.SC_SUCCESS);

		Future<HttpResponse<Buffer>> responseFutrue = null;
		if (method == HttpMethod.GET) {
			if (param != null && !param.isEmpty()) {
				param.stream().forEach(entry -> request.addQueryParam(entry.getKey(), entry.getValue().toString()));
			}
			responseFutrue = request.send();
		} else if (method == HttpMethod.POST) {
			responseFutrue = request.sendJsonObject(param);
		} else {
			throw new IllegalArgumentException("没有实现的http方法:  " + method);
		}
		responseFutrue = responseFutrue.expecting(HttpResponseExpectation.SC_SUCCESS);
		responseFutrue.onSuccess(response -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (successHandler != null) {
					successHandler.handle(response.bodyAsJsonObject());
				}
			}
		}).onFailure(err -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (failedHandler != null) {
					failedHandler.handle(err);
				} else {
					log.error("HTTP {} request failed: {} errClass={} err={}\n{}", method, sanitizeRequestUri(requestURI),
							err != null ? err.getClass().getName() : "",
							err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
							LogContext.formatMaskedThrowable(err));
				}
			}
		});
	}

	/** 
	 * 发送http get 请求
	 * @param requestURI     请求地址
	 * @param successHandler 成功后的处理器
	 * @param failedHandler  失败的处理器
	 */
	public static void get(String requestURI, Handler<JsonObject> successHandler, Handler<Throwable> failedHandler) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		httpClient.getAbs(requestURI)
//				.expect(ResponsePredicate.JSON)
				.send()
				.expecting(HttpResponseExpectation.SC_SUCCESS)
				.onSuccess(response -> {
					try (LogContext.Scope logScope = logSnap.attach()) {
						if (successHandler != null) {
							successHandler.handle(response.bodyAsJsonObject());
						}
					}
				})
				.onFailure(err -> {
					try (LogContext.Scope logScope = logSnap.attach()) {
						if (failedHandler != null) {
							failedHandler.handle(err);
						} else {
							log.error("HTTP GET request failed: {} errClass={} err={}\n{}", sanitizeRequestUri(requestURI),
									err != null ? err.getClass().getName() : "",
									err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
									LogContext.formatMaskedThrowable(err));
						}
					}
				});
	}

	public static Future<HttpResponse<Buffer>> get(String requestURI) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		return httpClient.getAbs(requestURI)
				.send()
				.expecting(HttpResponseExpectation.SC_SUCCESS)
				.expecting(HttpResponseExpectation.JSON)
				.onFailure(err -> {
					try (LogContext.Scope logScope = logSnap.attach()) {
						log.error("HTTP GET request failed: {} errClass={} err={}\n{}", sanitizeRequestUri(requestURI),
								err != null ? err.getClass().getName() : "",
								err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
								LogContext.formatMaskedThrowable(err));
					}
				});
	}

	/** 
	 * 发送http post 请求
	 * @param requestURI     请求地址
	 * @param successHandler 成功后的处理器
	 * @param failedHandler  失败的处理器
	 */
	public static void post(String requestURI, Handler<JsonObject> successHandler, Handler<Throwable> failedHandler, Object body) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		httpClient.postAbs(requestURI)
//				.expect(ResponsePredicate.JSON)
				.sendJson(body)
				.expecting(HttpResponseExpectation.SC_SUCCESS)
				.onSuccess(response -> {
					try (LogContext.Scope logScope = logSnap.attach()) {
						if (successHandler != null) {
							successHandler.handle(response.bodyAsJsonObject());
						}
					}
				})
				.onFailure(err -> {
					try (LogContext.Scope logScope = logSnap.attach()) {
						if (failedHandler != null) {
							failedHandler.handle(err);
						} else {
							log.error("HTTP POST request failed: {} errClass={} err={}\n{}", sanitizeRequestUri(requestURI),
									err != null ? err.getClass().getName() : "",
									err != null ? LogContext.maskSensitiveText(err.getMessage()) : "",
									LogContext.formatMaskedThrowable(err));
						}
					}
				});
	}

	/**
	 * 剥离请求 URI 中的 query/fragment 与内嵌凭据，防止敏感参数明文落盘。
	 *
	 * @param requestURI 原始请求地址
	 * @return 脱敏后的基础 URI
	 */
	public static String sanitizeRequestUri(String requestURI) {
		if (requestURI == null || requestURI.isEmpty()) {
			return requestURI;
		}
		int cut = requestURI.indexOf('?');
		int hash = requestURI.indexOf('#');
		if (hash >= 0 && (cut < 0 || hash < cut)) {
			cut = hash;
		}
		String base = cut >= 0 ? requestURI.substring(0, cut) : requestURI;
		int schemeEnd = base.indexOf("://");
		if (schemeEnd >= 0) {
			int authStart = schemeEnd + 3;
			int pathStart = base.indexOf('/', authStart);
			int authorityEnd = pathStart >= 0 ? pathStart : base.length();
			int atIdx = base.lastIndexOf('@', authorityEnd - 1);
			if (atIdx >= authStart) {
				base = base.substring(0, authStart) + "***@" + base.substring(atIdx + 1);
			}
		}
		if (cut >= 0) {
			base = LogContext.maskTrailingTruncatedUrlUserinfo(base);
		}
		return LogContext.maskSensitiveText(base);
	}

	public static ZookeeperClusterManager getZookeeperClusterManager() {
		return zookeeperClusterManager;
	}

	/** 
	 * 获取Redisson分布式锁，进行后续的逻辑，可以用compose方法组合多个Future
	 * 如果是在eventloop线程调用方法，则逻辑运行在当前eventloop线程。 
	 * 如果是在其他线程调用方法，则逻辑运行在某个eventloop线程。
	 * @param <T>
	 * @param waitTime 获取锁的等待时间
	 * @param leaseTime	锁最大持有时间
	 * @param unit
	 * @param operations  获取锁后的业务逻辑，使用Future类型，是为了可以支持多个异步操作的组合。
	 * @param lockKeys 锁的key，支持多个key。
	 * @return 最终的结果Future，不过不要在这个Future上使用onComplete方法处理逻辑，因为onComplete方法会在Redisson的线程中执行。
	 */
	public static <T> Future<T> runWithLock(long waitTime, long leaseTime, TimeUnit unit, Callable<Future<T>> operations,
			String... lockKeys) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		RLock lock = LockUtil.initLock(lockKeys);
		Context context = VxHolder.vertx.getOrCreateContext();
		long threadId = Thread.currentThread().getId();
		java.util.concurrent.atomic.AtomicBoolean acquired = new java.util.concurrent.atomic.AtomicBoolean(false);
		return Future.<Boolean>future(promise -> lock.tryLockAsync(waitTime, leaseTime, unit).whenComplete((locked, throwable) -> {
			// 这里可能在redisson的线程中执行
			try (LogContext.Scope logScope = logSnap.attach()) {
				if (throwable != null) {
					log.error("Error acquiring lock: " + cn.game.util.RedisUtil.maskKeys(lockKeys), throwable);
					promise.fail(throwable);
				} else if (!Boolean.TRUE.equals(locked)) {
					log.warn("Failed to acquire lock: " + cn.game.util.RedisUtil.maskKeys(lockKeys));
					promise.fail("Failed to acquire lock");
				} else {
					acquired.set(true);
					promise.complete(true);
				}
			}
		})).compose(locked -> {
			// 检查是否已经在正确的Context上
			if (Context.isOnVertxThread() && context.equals(Vertx.currentContext())) {
				// 已经在正确的context上，直接执行
				try (LogContext.Scope logScope = logSnap.attach()) {
					if (log.isDebugEnabled()) {
						log.debug("Lock acquired for keys: {}", cn.game.util.RedisUtil.maskKeys(lockKeys));
					}
					return operations.call();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			} else {
				// 需要切换context
				return AsyncUtils.runOnContextAuto(context, logSnap.wrapCallable(() -> {
					if (log.isDebugEnabled()) {
						log.debug("Lock acquired for keys: {}", cn.game.util.RedisUtil.maskKeys(lockKeys));
					}
					return operations.call();
				}));
			}
		}).onComplete(result -> {
			if (acquired.get()) {
				releaseLock(lock, threadId, logSnap, lockKeys);
			}
		});
	}

	/** 
	 * 
	 * 在Redisson的异步操作完成后，执行后续的业务逻辑。
	 * 
	 * 由于redisson的异步回调，是在redisson的线程中执行的，
	 * 如果需要redis的结果，进行后续的业务操作，需要后续的业务操作在正确的Vertx eventloop上。
	 * 所以需要使用这个方法来处理。
	 * 需要在eventloop线程中调用，redis结束后会切换回eventloop线程执行业务逻辑
	 * @param <R>
	 * @param <T>
	 * @param operations  需要执行的业务逻辑
	 * @param rFuture  redis操作的结果RFuture
	 * @return
	 */
	public static <R, T> Future<T> runAfterRedisAsyncOperation(Function<R, Future<T>> operations, RFuture<R> rFuture) {
		final LogContext.Snapshot logSnap = LogContext.capture();
		Context context = VxHolder.vertx.getOrCreateContext();
		return Future.fromCompletionStage(rFuture).compose(r -> {
			// 检查是否已经在正确的Context上
			if (Context.isOnVertxThread() && context.equals(Vertx.currentContext())) {
				// 已经在正确的context上，直接执行
				try (LogContext.Scope logScope = logSnap.attach()) {
					return operations.apply(r);
				}
			} else {
				// 需要切换context
				return AsyncUtils.runOnContextAuto(context, logSnap.wrapCallable(() -> operations.apply(r)));
			}
		}).onFailure(e -> {
			try (LogContext.Scope logScope = logSnap.attach()) {
				log.error("Error in runAfterRedisAsyncOperation", e);
			}
		});
	}

	/** 
	 * 重载方法，使用默认的等待时间和租约时间
	 * @param <T>
	 * @param operations
	 * @param lockKey
	 * @return
	 */
	public static <T> Future<T> runWithLock(Callable<Future<T>> operations, String... lockKey) {
		return runWithLock(5, 30, TimeUnit.SECONDS, operations, lockKey);
	}

	private static void releaseLock(RLock lock, long threadId, LogContext.Snapshot logSnap, String... lockKeys) {
		lock.unlockAsync(threadId).whenComplete((unlocked, unlockThrowable) -> {
			if (unlockThrowable != null) {
				try (LogContext.Scope logScope = logSnap.attach()) {
					log.error("Error unlocking for keys: " + cn.game.util.RedisUtil.maskKeys(lockKeys), unlockThrowable);
				}
			}
		});
	}

	public static <T> Future<T> toVertxFuture(CompletionStage<T> future) {
		return Future.fromCompletionStage(future);
	}

	/** 
	 * worker线程池中执行阻塞代码，带超时
	 * @param <T>
	 * @param blockingCode 阻塞逻辑
	 * @param timeoutMs 超时时间（ms）
	 * @param ordered 是否按顺序执行，一般为false
	 * @return 异步执行结果
	 */
	public static <T> Future<T> executeBlockingWithTimeout(Callable<T> blockingCodeHandler, long timeoutMs, boolean ordered) {

		return executeBlockingWithTimeoutInternal(blockingCodeHandler, timeoutMs, ordered);
	}

	/** 
	 * 默认30秒超时，执行阻塞逻辑
	 * @param <T>
	 * @param blockingCode
	 * @param ordered
	 * @return
	 */
	public static <T> Future<T> executeBlockingWithTimeout(Callable<T> blockingCodeHandler) {
		return executeBlockingWithTimeout(blockingCodeHandler, 30000, false);
	}

	/** 
	 * 对executeBlocking的超时封装
	 * @param <T>
	 * @param blockingHandler
	 * @param timeoutMs
	 * @param ordered
	 * @return
	 */
	private static <T> Future<T> executeBlockingWithTimeoutInternal(Callable<T> blockingCodeHandler, long timeoutMs, boolean ordered) {
		// 捕获当前线程日志上下文，透传至异步 DB worker 线程
		final LogContext.Snapshot logSnap = LogContext.capture();
		// 执行阻塞操作
		TimingMetrics.Span queued = TimingMetrics.start(TimingMetrics.Stage.DB_WORKER_QUEUE);
		TimingMetrics.Span wait = TimingMetrics.start(TimingMetrics.Stage.DB_WAIT);
		Future<T> actual;
		boolean submitted = false;
		try {
		actual = vertx.executeBlocking(() -> {
			queued.end(TimingMetrics.Outcome.SUCCESS);
			TimingMetrics.Span work = TimingMetrics.start(TimingMetrics.Stage.DB_WORKER);
			boolean success = false;
			try (LogContext.Scope logScope = logSnap.attach()) {
				T result = blockingCodeHandler.call();
				success = true;
				return result;
			} finally {
				work.end(success ? TimingMetrics.Outcome.SUCCESS : TimingMetrics.Outcome.FAILURE);
			}
		}, ordered);
		submitted = true;
		} finally {
			if (!submitted) { queued.end(TimingMetrics.Outcome.REJECTED); wait.end(TimingMetrics.Outcome.REJECTED); }
		}
		actual.onFailure(failure -> queued.end(TimingMetrics.Outcome.REJECTED));
		Future<T> waited = actual.timeout(timeoutMs, TimeUnit.MILLISECONDS);
		wait.observe(actual, waited);
		return waited;
	}
	
	public static int getClusterNodeCount() {
		try {
			// 获取集群节点数
			if (vertx instanceof VertxInternal) {
				ClusterManager cm = VxHolder.zookeeperClusterManager;
				if (cm != null) {
					return cm.getNodes().size();
				}
			}
		} catch (Exception e) {
			log.debug("无法获取集群节点数", e);
		}
		return -1;
	}
}
