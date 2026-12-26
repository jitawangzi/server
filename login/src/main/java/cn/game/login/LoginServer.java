package cn.game.login;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import cn.game.util.*;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.logging.log4j.LogManager;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.base.ServerListManager;
import cn.game.core.cache.CacheType;
import cn.game.core.id.IdUtil;
import cn.game.core.net.process.Processor;
import cn.game.core.net.remote.RemoteGameServerInterface;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.net.rpc.vertx.VertxRPCService;
import cn.game.core.net.rpc.vertx.VertxRpcClient;
import cn.game.core.net.vertx.BusinessLogicVerticle;
import cn.game.core.net.vertx.MsgConsumerVerticle;
import cn.game.core.net.vertx.VxContextRegistry;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.util.AsyncUtils;
import cn.game.login.mapper.UserMapper;
import cn.game.login.net.clientpacket.vertx.gm.IpWhitelistManger;
import cn.game.login.net.clientpacket.vertx.gm.NoticeManger;
import cn.game.login.net.clientpacket.vertx.wechat.IOSPayOrderProcessor;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.util.log.Log4j2ApolloLoader;
import cn.game.util.log.LoggerType;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VertxOptions;

/**
 * @Description
 * 2017年4月13日 下午7:21:32
 * @author SYQ
 */
public class LoginServer {
//	private static final Logger log = LoggerFactory.getLogger(LoginServer.class);

	private static LoginServer instance = new LoginServer();

	public static LoginServer getInstance() {
		return instance;
	}
	private LoginServer() {
	}

//	private RpcClient rpcClient;

	public void start(String[] args) throws Exception {
		long start = System.currentTimeMillis();
		String serverId = GameUtil.parseServerId(args, ServerType.Login);
		if ("apollo".equalsIgnoreCase(System.getProperty("log4j2.source"))) {
			cn.game.util.log.LoggerManager.prepareProperties(serverId, ServerType.Login);
			cn.game.core.runtime.RuntimeStartup.verify(serverId);
			Log4j2ApolloLoader.getInstance().init();
		} else {
			cn.game.util.log.LoggerManager.init(serverId, ServerType.Login);
			cn.game.core.runtime.RuntimeStartup.verify(serverId);
		}

		LoggerType.Stdout.logger.info("正在启动登录服...");
		
		Config.load();
		RedisUtil.init(); 
		ZkHelper.init(); 
//		RedisUtil.getInstance().init();
		ServerContext.getInstance().init(serverId, ServerType.Login);

//		serverId = config.getProperty("login.server.id", "");
//		LogbackConfig.init(config.getBooleanProperty("initLogback", false),
//				config.getProperty("logbackFile", "config/logback-loginServer.xml"));

		// 加载配置文件
		// initManager() ;
//		SpringContextLoader.main(args);

		VxHolder.init();
		IdUtil.init(serverId);

		SpringApolloLoader springApolloLoader = new SpringApolloLoader();
		springApolloLoader.init();


//		RedisUtil.main(new String[] { Config.vertxRedisUrl });
//		RedisUtil.setRedisUrl(Config.vertxRedisUrl);
//		VxHolder.deployVerticleSync(new RedisUtil());
		initVerticle();

		ServerListManager.getInstance().start();
		ActiveServerListManager.getInstance().start(ServerType.Game);
		GlobalConst.instance().load();

		//白名单管理 初始化
		IpWhitelistManger.getInstance().init();
		//公告管理初始化
        NoticeManger.getInstance().init();

		IOSPayOrderProcessor.startRefreshAccessTokenTask();

//		initPlayerMaxId();
		System.gc();

		long freeMem = (Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory()
				+ Runtime.getRuntime().freeMemory()) / 1048576;
		long totalMem = Runtime.getRuntime().maxMemory() / 1048576;
		LoggerType.Stdout.logger.info("LoginServer Started, free memory " + freeMem + " Mb of " + totalMem + " Mb");

		Runtime.getRuntime().addShutdownHook(new Thread() {
			@Override
			public void run() {
				shutdown();
			}
		});
		ServerContext.getInstance().markShutdownHookRegistered();

		LoggerType.Stdout.logger.info("登录服启动成功。耗时[{}]s", (System.currentTimeMillis() - start) / 1000);
		System.err.println("Login Server startup complete");

	}
	private volatile String restVerticleId;

	private void initVerticle() throws InterruptedException, ExecutionException, TimeoutException, Exception {
		int numVerticles = VertxOptions.DEFAULT_EVENT_LOOP_POOL_SIZE;
		VxContextRegistry.getInstance().init(numVerticles);
		for (int i = 0; i < numVerticles; i++) {
			BusinessLogicVerticle verticle = new BusinessLogicVerticle(i);
			VxHolder.deployVerticleSync(verticle);
		}

//		rpcClient = new VertxRpcClient();
		VxHolder.deployVerticleSync((VertxRpcClient) ServerContext.getInstance().getRpcClient());

		// 部署发布rest服务
		DeploymentOptions options = new DeploymentOptions();
		options.setInstances(numVerticles);
		options.setThreadingModel(ThreadingModel.VIRTUAL_THREAD);
		restVerticleId = VxHolder.deployVerticleSync(RestServer.class, options);

		String serverId = ServerContext.getInstance().getServerId();
		ServerType serverType = ServerContext.getInstance().getServerType();
		Processor processor = SpringContextLoader.getContext().getBean(Processor.class);
		MsgConsumerVerticle verticle = new MsgConsumerVerticle(serverId, serverType, processor);
		VxHolder.deployVerticleSync(verticle,new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD));
		VertxRPCService verticleRpc = new VertxRPCService(null, serverId, serverType, processor);
		VxHolder.deployVerticleSync(verticleRpc,new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD));
	}

	public static void main(String[] args) {
		// 设置异常处理类
		Thread.setDefaultUncaughtExceptionHandler(new cn.game.util.ThreadUncaughtExceptionHandler());
		// java.util.logging.Logger rootLogger =
		// LogManager.getLogManager().getLogger("");
		// Handler[] handlers = rootLogger.getHandlers();
		// for (Handler handler : handlers)
		// {
		// rootLogger.removeHandler(handler);
		// }
		// SLF4JBridgeHandler.install();
		try {
			LoginServer.getInstance().start(args);

		} catch (Throwable e) {
			ServerContext.getInstance().handleStartFail(e);
		}
	}

	public void initPlayerMaxId() {
		String key = CacheType.Player_MAX_ID.key();
//		key = "Player_MAX_IDPlayer_MAX_ID"; 
		Integer maxPlayerId = RedisUtil.get(key);
		if (maxPlayerId == null) {
			UserMapper userMapper = SpringContextLoader.getContext().getBean(UserMapper.class);
			Long selectMaxId = userMapper.selectMaxId();
			if (selectMaxId == null) {
				int[] createUID = GlobalConst.CreateUID;
				selectMaxId = (long) (createUID[0] + createUID[1]);
			} else {
				selectMaxId += 1;
			}
			RedisUtil.getRedis().getBucket(key).compareAndSet(null, selectMaxId.intValue());
		}
	}

	private final java.util.concurrent.atomic.AtomicBoolean shuttingDown = new java.util.concurrent.atomic.AtomicBoolean(false);

	public void shutdown() {
		if (!shuttingDown.compareAndSet(false, true)) {
			return;
		}
		final long shutdownDeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(50);
		StopWatch stopWatch = new StopWatch();
		stopWatch.start();
		try {
			LoggerType.Stdout.logger.info("Login Server Shutdown begin...");
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server Log4j2ApolloLoader prepareShutdown error", e);
			}
			try {
				cn.game.login.net.clientpacket.vertx.wechat.IOSPayOrderProcessor.stopRefreshAccessTokenTask();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server stopRefreshAccessTokenTask error", e);
			}
			try {
				if (VxHolder.vertx != null && restVerticleId != null) {
					long remSec = Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs));
					if (remSec > 0L) {
						AsyncUtils.await(VxHolder.vertx.undeploy(restVerticleId), remSec, java.util.concurrent.TimeUnit.SECONDS);
					}
				}
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server undeploy RestServer error", e);
			}
			try {
				cn.game.core.task.SchedulerService.getInstance().shutdown(Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server SchedulerService shutdown error", e);
			}
			try {
				long remSec = Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs));
				if (remSec > 0L) {
					cn.game.core.task.TaskManager.getInstance().shutdown(remSec);
				}
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server TaskManager shutdown error", e);
			}
			try {
				cn.game.core.net.vertx.VxContextRegistry.getInstance().shutdown(Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server VxContextRegistry shutdown error", e);
			}
			try {
				SpringContextLoader.close();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server close SpringContext error", e);
			}
			try {
				ServerContext.getInstance().shutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Login Server ServerContext shutdown error", e);
			}
			if (VxHolder.vertx != null) {
				try {
					long remSec = Math.min(15L, Math.max(2L, remainingShutdownSeconds(shutdownDeadlineNs)));
					AsyncUtils.await(VxHolder.vertx.close(), remSec, java.util.concurrent.TimeUnit.SECONDS);
				} catch (Throwable e) {
					LoggerType.Stdout.logger.error("Login Server close vertx error", e);
				}
			}
			stopWatch.stop();
			LoggerType.Stdout.logger.info("Login Server Shutdown success, use time: {}ms", stopWatch.getTime());
		} catch (Throwable e) {
			LoggerType.Stdout.logger.error("Login Server Shutdown error", e);
		} finally {
			try {
				cn.game.util.HttpHelp.shutdown();
			} catch (Throwable ignored) {
			}
			LogManager.shutdown(); // 确保无论停服是否异常都刷盘并关闭log4j2异步日志
		}
	}

	private static long remainingShutdownSeconds(long deadlineNs) {
		long remNs = deadlineNs - System.nanoTime();
		return remNs <= 0L ? 0L : Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(remNs));
	}

	/**
	 * 获取逻辑服远程调用接口
	 * @param serverId 逻辑服id,如果不是指定某个id的服务器,则传null
	 * @return
	 */
	public RemoteGameServerInterface getRemoteGameServerInterface(CallType callType, String serverId) {
		return RpcFactory.getImpl(RemoteGameServerInterface.class, ServerContext.getInstance().getRpcClient(), callType, serverId,
				ServerType.Game);
	}
}
