package cn.game.login;

import org.apache.commons.lang.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.core.net.vertx.VxHolder;
import cn.game.login.net.clientpacket.vertx.wechat.IOSPayOrderProcessor;
import cn.game.util.Config;
import cn.game.util.MailUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringApolloLoader;
import cn.game.util.SpringContextLoader;
import cn.game.util.ThreadUncaughtExceptionHandler;
import cn.game.util.log.Log4j2ApolloLoader;
import io.vertx.core.DeploymentOptions;

public class CenterServer {

	private static CenterServer instance = new CenterServer();

	public static CenterServer getInstance() {
		return instance;
	}

	private CenterServer() {
	}

	private static Logger logger() {
		return LoggerFactory.getLogger(CenterServer.class);
	}

	private String serverId;
	private volatile String restVerticleId;

	public void start(String[] args) throws Exception {
		long start = System.currentTimeMillis();
		serverId = parseServerId(args, ServerType.Center);
		if ("apollo".equalsIgnoreCase(System.getProperty("log4j2.source"))) {
			cn.game.util.log.LoggerManager.prepareProperties(serverId, ServerType.Center);
			Log4j2ApolloLoader.getInstance().init();
		} else {
			cn.game.util.log.LoggerManager.init(serverId, ServerType.Center);
		}

		logger().info("正在启动中心服...");

		Config.load();
//		RedisUtil.getInstance().init();
		ServerContext.getInstance().setServerId(serverId);
		ServerContext.getInstance().setServerType(ServerType.Center);

//		IdUtil.init();
//		SpringApolloLoader springApolloLoader = new SpringApolloLoader();
//		springApolloLoader.init();

		VxHolder.init();
		
		SpringApolloLoader springApolloLoader = new SpringApolloLoader();
		springApolloLoader.init();
		
		DeploymentOptions options = new DeploymentOptions();
		options.setInstances(4);
		restVerticleId = VxHolder.deployVerticleSync(CenterRestServer.class, options);

		System.gc();

		long freeMem = (Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory())
				/ 1048576;
		long totalMem = Runtime.getRuntime().maxMemory() / 1048576;
		logger().info("CenterServer Started, free memory " + freeMem + " Mb of " + totalMem + " Mb");

		Runtime.getRuntime().addShutdownHook(new Thread() {
			@Override
			public void run() {
				shutdown();
			}
		});

		logger().info("中心服启动成功。耗时[{}]s", (System.currentTimeMillis() - start) / 1000);
		System.err.println("Center Server startup complete");
	}

	public static void main(String[] args) {
		// 设置异常处理类
		Thread.setDefaultUncaughtExceptionHandler(new ThreadUncaughtExceptionHandler());
		try {
			CenterServer.getInstance().start(args);
		} catch (Throwable e) {
			try {
				MailUtil.reportException("Center服务器【 " + instance.serverId + " 】启动失败",
						cn.game.util.log.LogContext.formatMaskedThrowable(e));
			} catch (Exception e1) {
				logger().error("发送中心服启动失败邮件异常", e1);
			}
			logger().error("中心服启动失败", e);
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable ignored) {
			}
			try {
				org.apache.logging.log4j.LogManager.shutdown();
			} catch (Throwable ignored) {
			}
			System.exit(1);
		}
	}

	private final java.util.concurrent.atomic.AtomicBoolean shuttingDown = new java.util.concurrent.atomic.AtomicBoolean(false);

	public void shutdown() {
		if (!shuttingDown.compareAndSet(false, true)) {
			return;
		}
		final long shutdownDeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(50);
		try {
			logger().info("Center Server Shutdown...");
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable e) {
				logger().error("Center Server Log4j2ApolloLoader prepareShutdown error", e);
			}
			try {
				if (VxHolder.vertx != null && restVerticleId != null) {
					long remSec = Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs));
					if (remSec > 0L) {
						cn.game.core.util.AsyncUtils.await(VxHolder.vertx.undeploy(restVerticleId), remSec, java.util.concurrent.TimeUnit.SECONDS);
					}
				}
			} catch (Throwable e) {
				logger().error("Center Server undeploy CenterRestServer error", e);
			}
			try {
				SpringContextLoader.close();
			} catch (Throwable e) {
				logger().error("Center Server close SpringContext error", e);
			}
			try {
				ServerContext.getInstance().shutdown();
			} catch (Throwable e) {
				logger().error("Center Server ServerContext shutdown error", e);
			}
			if (VxHolder.vertx != null) {
				try {
					long remSec = Math.min(15L, Math.max(2L, remainingShutdownSeconds(shutdownDeadlineNs)));
					cn.game.core.util.AsyncUtils.await(VxHolder.vertx.close(), remSec, java.util.concurrent.TimeUnit.SECONDS);
				} catch (Throwable e) {
					logger().error("Center Server close vertx error", e);
				}
			}
			logger().info("Center Server Shutdown success...");
		} catch (Throwable e) {
			logger().error("Center Server Shutdown error", e);
		} finally {
			try {
				cn.game.util.HttpHelp.shutdown();
			} catch (Throwable ignored) {
			}
			org.apache.logging.log4j.LogManager.shutdown();
		}
	}

	private static long remainingShutdownSeconds(long deadlineNs) {
		long remNs = deadlineNs - System.nanoTime();
		return remNs <= 0L ? 0L : Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(remNs));
	}

	private String parseServerId(String[] args, ServerType serverType) {
		String serverId = null;
		String serverIdKey = serverType.getServerIdKey();
		if (args.length == 0) {
			serverId = System.getProperty(serverIdKey);
			if (serverId == null) {
				serverId = System.getenv(serverIdKey);
			}
		} else {
			serverId = args[0];
		}
		if (serverId == null) {
			throw new IllegalArgumentException("没有设置 serverId");
		}
		System.setProperty(serverIdKey, serverId);

		return serverId;
	}

}
