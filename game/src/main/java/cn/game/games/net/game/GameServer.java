package cn.game.games.net.game;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import cn.game.games.core.log.GameSSLogger;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.logging.log4j.LogManager;
import org.redisson.api.RKeys;
import org.redisson.api.RLock;

import com.ctrip.framework.apollo.ConfigService;
import com.google.common.io.Files;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.base.ServerList;
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.event.ServerEventTypeEnum;
import cn.game.core.id.IdUtil;
import cn.game.core.id.IdUtil.IdRangeConfig;
import cn.game.core.id.IdUtil.IdType;
import cn.game.core.net.client.LogoutType;
import cn.game.core.net.process.Processor;
import cn.game.core.net.remote.RemoteCrossServerInterface;
import cn.game.core.net.remote.RemoteLoginServerInterface;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.net.rpc.vertx.VertxRPCService;
import cn.game.core.net.rpc.vertx.VertxRpcClient;
import cn.game.core.net.vertx.BusinessLogicVerticle;
import cn.game.core.net.vertx.MsgConsumerVerticle;
import cn.game.core.net.vertx.VxContextRegistry;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.performance.LoadManager;
import cn.game.core.performance.evaluation.LoadState;
import cn.game.core.task.SchedulerService;
import cn.game.core.task.TaskManager;
import cn.game.core.util.AsyncUtils;
import cn.game.core.zookeeper.ZkBackedCacheFactory;
import cn.game.core.zookeeper.ZkToolInitializer;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.GameServerStatus;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.collector.PlayerConcurrencyCollector;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.core.push.PushService;
import cn.game.games.core.vertx.WebSocketVerticle;
import cn.game.games.net.common.module.activity.CrossGuildWarConfigValidator;
import cn.game.games.net.common.module.activity.CrossMineConfigValidator;
import cn.game.games.net.common.module.activity.CrossWorldBossConfigValidator;
import cn.game.games.net.common.module.activity.GameActivityService;
import cn.game.games.net.cross.remote.CrossServerInterface;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.init.GameIdManagerInitializer;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.manager.DataFixManager;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.manager.PlayerNameManager;
import cn.game.games.net.game.manager.PressureTestManager;
import cn.game.games.net.game.module.rank.RankService;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.BIHelper;
import cn.game.protocol.generated.config.VirtualServerConfig;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.ActivityCrossGuildWarManager;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityCrossWorldBossManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.RandomGroupManager;
import cn.game.protocol.generated.manager.VirtualServerManager;
import cn.game.protocol.protobuf.ServerMsg.GameStatusPublish_7d000017;
import cn.game.util.Config;
import cn.game.util.GameUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringApolloLoader;
import cn.game.util.SpringContextLoader;
import cn.game.util.ThreadUncaughtExceptionHandler;
import cn.game.util.ZkHelper;
import cn.game.util.file.WatchServiceManager;
import cn.game.util.log.Log4j2ApolloLoader;
import cn.game.util.log.LoggerManager;
import cn.game.util.log.LoggerType;
import cn.game.util.quartz.QuartzInitializer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.jmx.JmxMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VertxOptions;
import io.vertx.micrometer.backends.BackendRegistries;

/**
 * vertx重构通讯
 * 2021年4月12日 上午10:17:27
 * @author SYQ
 */
public class GameServer implements GameServerMBean {

//	private final Logger log = LoggerFactory.getLogger(GameServer.class);
	private Properties initialProp;
	private QuartzInitializer quartzInitializer;
//	private String serverId;
	private static final GameServer instance = new GameServer();

	private String wsVerticle;

	private GameServer() {
	};

	public static GameServer getInstance() {
		return instance;
	}

	public static void main(String args[]) {
		try {
			instance.start(args);
		} catch (Throwable e) {
			ServerContext.getInstance().handleStartFail(e);
		}

	}

	public void start(String[] args) throws Exception {
		ServerType serverType = ServerType.Game;
		long start = System.currentTimeMillis();
		String serverId = GameUtil.parseServerId(args, serverType);
		if ("apollo".equalsIgnoreCase(System.getProperty("log4j2.source"))) {
			LoggerManager.prepareProperties(serverId, serverType);
			Log4j2ApolloLoader.getInstance().init();
			cn.game.games.core.runtime.RuntimeIdentity.prepare(serverId);
		} else {
			LoggerManager.init(serverId, serverType);
			cn.game.games.core.runtime.RuntimeIdentity.prepare(serverId);
		}
		LoggerType.Stdout.logger.debug(System.getProperty("java.class.path"));
		LoggerType.Stdout.logger.info("启动逻辑服。。");
		Config.load();
		RedisUtil.init(); 
		ZkHelper.init(); 
		
		ServerContext.getInstance().initBase(serverId, serverType);
		ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());

		Thread.setDefaultUncaughtExceptionHandler(new ThreadUncaughtExceptionHandler());
//		instance.log.info("启动逻辑服。。");
		VxHolder.init();
		IdUtil.init(serverId);
//		initAllServerPlayerId(serverId);

		ActiveServerListManager.getInstance().start(ServerType.values());
		ServerContext.getInstance().init();
		cn.game.games.net.game.gm.VirtualClockService.getInstance().initOnStartup();

//		util.SpringContextLoader.main(args);
		// init with apollo config
		SpringApolloLoader springApolloLoader = new SpringApolloLoader();
		springApolloLoader.init();
		initQuartz();
		initGameServerConfig();
		initVerticle();

//		initRemoteInterface();
//		DAO.listenPauseUpdateDb();
//		TreeWordFilter.init("filterWord.txt");
//		this.maxPlayerId = initialProp.getIntProperty("player.max.id", 0);
//		this.minPlayerId = initialProp.getIntProperty("player.min.id", 0);
//		int port = initialProp.getIntProperty("netty.port", 0);

		new Thread(WatchServiceManager.getInstance().setWatchDirs("xml", "config"), "WatchServiceManager").start();
		MBeanServer mBeanServer = ManagementFactory.getPlatformMBeanServer();
		mBeanServer.registerMBean(instance,
				new ObjectName("net.game:type=GameServer,name=GameServer_" + ServerContext.getInstance().getServerId()));
		Runtime.getRuntime().addShutdownHook(new Thread() {
			@Override
			public void run() {
				shutdown();
			}
		});
		ServerContext.getInstance().markShutdownHookRegistered();
		initScheduleTask();
//		initLoadManager();

		// ******************** 业务逻辑启动 **************************
		ManagerHelper.init();
		CrossWorldBossConfigValidator.validateAll();
		ActivityCrossWorldBossManager.instance().addReloadConsumer(CrossWorldBossConfigValidator::validateAll);
		CrossGuildWarConfigValidator.validateAll();
		ActivityCrossGuildWarManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		ActivityManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		MailManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		ItemManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		RandomGivenManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		RandomGroupManager.instance().addReloadConsumer(CrossGuildWarConfigValidator::validateAll);
		CrossMineConfigValidator.validateAll();
		ActivityCrossMineManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		ActivityManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		MailManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		ItemManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		RandomGivenManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		RandomGroupManager.instance().addReloadConsumer(CrossMineConfigValidator::validateAll);
		PlayerManager.getInstance().init2();
		ClassManager.getInstance().init();
		
		GameIdManagerInitializer.initialize();
		
		ActivityStateManager.getInstance().start();
		GameActivityService.getInstance(); 
//		ActivityStateManager.getInstance().initGlobal();
		PressureTestManager.getInstance().init();
		BIHelper.start();
		checkPlayerJsonStruct();
//		KeywordFilter.initializeFromFile();
		RankService.getInstance().initRewardTask();
		PushService.getInstance().init(PlayerHelper::sendProtocol);
		initSimplePlayers();
		initRobots(1000);
//		initAllSimplePlayers();
//		kickClientsAfterChangeTime();

		MailHelper.initLoadGlobalMail();

		DataFixManager.getInstance().init();

		RankService.getInstance().setNpcToRank();
		initLeaderTask();
		GameSSLogger.getInstance().init();
		// 最后在启动websocket服务器,防止服务器还没完全启动，客户端就重连了，导致某些问题
		cn.game.games.net.game.helper.PlayerHelper.startSaveRiskMonitor();
		initWebsocketVerticle();
		cn.game.games.core.runtime.RuntimeIdentity.ready();
		cn.game.games.net.game.gm.web.GmWebConsoleServer.getInstance().startIfEnabled();
//		log.info("max player id :" + dbMaxPlayerId);
//		log.info("逻辑服[{}]启动成功,耗时[{}]s", serverId, (System.currentTimeMillis() - start) / 1000);
		LoggerType.Stdout.logger.info(String.format("逻辑服[%s]启动成功,耗时[%s]s", ServerContext.getInstance().getServerId(),
				(System.currentTimeMillis() - start) / 1000));
		System.err.println("Game Server startup complete");
	}

	/** 
	 * 如果redis中清空数据了，则重新把数据库中的数据同步到redis
	 * 同步SimplePlayer和名字
	 */
	private void initSimplePlayers() {
		boolean acquire = LockUtil.acquire("initSimplePlayers", 30, TimeUnit.MINUTES);
		if (acquire == false) {
			return;
		}
		try {
			RKeys keys = RedisUtil.getRedis().getKeys();
			boolean found = false;

			Stream<String> keyStream = keys.getKeysStreamByPattern(CacheType.PLAYER_SIMPLE.name() + "*");
			if (keyStream.count() > 0) {
				found = true;
			}
			if (!found) {
				Function<Player, Boolean> function = player -> {
					PlayerHelper.saveSimplePlayerToRedisSync(player);
					// 初始化名字，名字--id
					PlayerNameManager.getInstance().addExistingUsername(player.getData().getName());
					PlayerNameManager.getInstance().saveName2IdSync(player.getData().getName(), player.getData().getPlayerId());
					return false;
				};
				PlayerHelper.loadAndProcessPlayers(function);
			}
		} catch (Exception e) {
			throw e;
		} 
	}
	private void refreshSimplePlayers() {
		try {
			Function<Player, Boolean> function = player -> {
				PlayerHelper.saveSimplePlayerToRedisSync(player);
				// 初始化名字，名字--id
				PlayerNameManager.getInstance().addExistingUsername(player.getData().getName());
				PlayerNameManager.getInstance().saveName2IdSync(player.getData().getName(), player.getData().getPlayerId());
				return false;
			};
			PlayerHelper.loadAndProcessPlayers(function);
		
		} catch (Exception e) {
			throw e;
		} finally {
		}
	}
	
	/** 
	 * 初始化1000个机器人，给某些玩法使用
	 */
	private void initRobots(int count) {
		boolean acquire = LockUtil.acquire(CacheType.GAME_SERVER_LOCK.name(), 30, TimeUnit.MINUTES);
		if (acquire == false) {
			return;
		}
		try {
			SimplePlayer robotCheck = RedisUtil.get(CacheType.PLAYER_SIMPLE.key(count)); 
			if (robotCheck != null) {
				return; // 已经存在了
			}
			for (int i = 1; i <= count; i++) {
				SimplePlayer robot = new SimplePlayer();
				robot.id = i ; 
				robot.name = "猴子" + i;
				robot.isRobot = true; 
				RedisUtil.set(CacheType.PLAYER_SIMPLE.key(i), robot);
			}
			
		} catch (Exception e) {
			throw e;
		} 
	}

	private void initAllSimplePlayers() {
		try {
			Function<Player, Boolean> function = player -> {
				PlayerHelper.saveSimplePlayerToRedisSync(player);
				// 初始化名字，名字--id
				PlayerNameManager.getInstance().addExistingUsername(player.getData().getName());
				PlayerNameManager.getInstance().saveName2IdSync(player.getData().getName(), player.getData().getPlayerId());
				return false;
			};
			PlayerHelper.loadAndProcessPlayers(function);

		} catch (Exception e) {
			throw e;
		} finally {
		}
	}

	/** 
	 * 当修改时间测试某些和时间相关的功能时，如果时间往后调了超过一个小时，则自动踢出客户端
	 * 主要方便测试跨天的一些逻辑。 
	 */
	private void kickClientsAfterChangeTime() {
		if (ServerContext.getInstance().getRunMode().isProduction()) {
			return; // 非测试模式不需要
		}
		AtomicLong lastCheckTime = new AtomicLong(System.currentTimeMillis());
		SchedulerService.getInstance().scheduleAtFixedRate(() -> {
			long now = System.currentTimeMillis();
			if (Math.abs(now - lastCheckTime.get()) > 60 * 60 * 1000) {
				GameClientManager.getInstance().logoutAll(LogoutType.TimeChange);
			}
			lastCheckTime.set(now);

		}, 1, TimeUnit.SECONDS);
	}

	/** 
	 * 检查 player 模块数据 结构是否有变化
	 * @throws Exception
	 */
	private void checkPlayerJsonStruct() throws Exception {
		String fileNameString = "player.json";
		File file = new File(fileNameString);
		if (file.exists()) {
//			String json = FileUtils.readFileToString(file, Charset.defaultCharset());
			String json = Files.readFirstLine(file, Charset.defaultCharset());

			Player player = null;
			try {
				player = JsonUtil.parseObjectWithType(json);
			} catch (Exception e) {
				throw new RuntimeException(
						"Player结构有变化，json反序列化失败，修正数据兼容后重试。" + " ---- 如果十分肯定是开发过程中的正常调整，不会影响到线上数据，可以删除" + fileNameString + "文件后重新启动", e); // 反序列化失败，

			}
			Files.write(JsonUtil.toJsonStringWithType(player), file, Charset.defaultCharset());
//			FileUtils.writeStringToFile(file, JsonUtil.toJsonString(player), Charset.defaultCharset());
		} else {
			Player player = new Player();
			player.initModuleCheck(null);
			Files.write(JsonUtil.toJsonStringWithType(player), file, Charset.defaultCharset());
//			FileUtils.writeStringToFile(file, JsonUtil.toJsonString(player), Charset.defaultCharset());
		}
	}

	private void initGameServerConfig() throws Exception {
		GameServerStatus.getInstance().start().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
		if (GameServerStatus.getInstance().getServerInfo() == null) {
			throw new IllegalArgumentException(
					"GameServerInfo is null，cant find serverId from zookeeper ,serverId " + ServerContext.getInstance().getServerId());
		}
	}

	private void initScheduleTask() {
		SchedulerService.getInstance().scheduleAtFixedRate(() -> {
			VxHolder.broadcastRemoteServer(ServerType.Login,
					GameStatusPublish_7d000017.newBuilder()
							.setServerId(ServerContext.getInstance().getServerId())
							.setOnlinePlayerCount(PlayerManager.getInstance().getOnlineCount())
							.build());
		}, 1, TimeUnit.MINUTES);
	}

	private void initVerticle() throws Exception {
		VxHolder.deployVerticleSync((VertxRpcClient) ServerContext.getInstance().getRpcClient());

		int numVerticles = VertxOptions.DEFAULT_EVENT_LOOP_POOL_SIZE;
		VxContextRegistry.getInstance().init(numVerticles);
		for (int i = 0; i < numVerticles; i++) {
			BusinessLogicVerticle verticle = new BusinessLogicVerticle(i);
//			VxHolder.deployVerticleSync(verticle, new DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD));
			VxHolder.deployVerticleSync(verticle);
		}
//		DeploymentOptions options = new DeploymentOptions().setInstances(numVerticles);
//		options.setThreadingModel(ThreadingModel.VIRTUAL_THREAD);
//		wsVerticle = VxHolder.deployVerticleSync(WebSocketVerticle.class, options);

		String serverId = ServerContext.getInstance().getServerId();
		ServerType serverType = ServerContext.getInstance().getServerType();
		Processor processor = SpringContextLoader.getContext().getBean(Processor.class);
		VxHolder.deployVerticleSync(new MsgConsumerVerticle(serverId, serverType, processor));
		VertxRPCService verticle = new VertxRPCService(null, serverId, serverType, processor);
		VxHolder.deployVerticleSync(verticle);

	}
	private void initWebsocketVerticle() throws Exception {
		int numVerticles = VertxOptions.DEFAULT_EVENT_LOOP_POOL_SIZE;
		DeploymentOptions options = new DeploymentOptions().setInstances(numVerticles);
		options.setThreadingModel(ThreadingModel.VIRTUAL_THREAD);
		wsVerticle = VxHolder.deployVerticleSync(WebSocketVerticle.class, options);
	}

	private void initQuartz() throws IOException {
		com.ctrip.framework.apollo.Config initialProp = ConfigService.getAppConfig();// config instance is singleton
		String configFile = initialProp.getProperty("quartzConfig", null);
		if (configFile != null) {
			ClassLoader loader = Thread.currentThread().getContextClassLoader();
			Properties properties = new Properties();
			properties.load(loader.getResourceAsStream(configFile));
			quartzInitializer = new QuartzInitializer(properties);
			quartzInitializer.Initializer();
		}
	}

	private final java.util.concurrent.atomic.AtomicBoolean shuttingDown = new java.util.concurrent.atomic.AtomicBoolean(false);

	public void shutdown() {
		if (!shuttingDown.compareAndSet(false, true)) {
			LoggerType.Stdout.logger.info("Game Server shutdown already in progress, skipping duplicate invocation.");
			return;
		}
		final long shutdownDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(50); // 预留 10s 给 finally 刷盘，避免触发外部 SHUTDOWN_TIMEOUT_SEC(60s) SIGKILL
		StopWatch stopWatch = new StopWatch();
		stopWatch.start();
		LoggerType.Stdout.logger.info("Game Server starts to shutdown ...");
		// 关闭模式下，缩短远程调用的超时时间
		Config.remoteCallTimeOut = 5;
		try {
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Log4j2ApolloLoader prepareShutdown fail", e);
			}
			try {
				cn.game.games.core.runtime.RuntimeIdentity.stop();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("RuntimeIdentity stop fail", e);
			}
			try {
				io.vertx.core.Future<Void> gmStopFuture = cn.game.games.net.game.gm.web.GmWebConsoleServer.getInstance().stop();
				if (gmStopFuture != null) {
					long remSec = Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs));
					if (remSec > 0L) {
						AsyncUtils.await(gmStopFuture, remSec, TimeUnit.SECONDS);
					}
				}
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("GmWebConsoleServer stop fail", e);
			}
			// 通知玩家退出
			try {
				GameClientManager.getInstance().notifyLogoutAllClients();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("notifyLogoutAllClients fail", e);
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("Game Server notifyLogoutAllClients complete, use time {} ms", stopWatch.getSplitTime());
			try {
				// 关闭websocket服务
				if (VxHolder.vertx != null && wsVerticle != null) {
					long remSec = Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs));
					if (remSec > 0L) {
						AsyncUtils.await(VxHolder.vertx.undeploy(wsVerticle), remSec, TimeUnit.SECONDS);
					}
				}
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("undeploy wsVerticle fail", e);
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("Game Server undeploy wsVerticle complete, use time {} ms", stopWatch.getSplitTime());
			// 先停止定时任务调度（standby 阻断新触发并有界等待在途任务），避免与 storeAllPlayers/DAO.flushAll 并发写库
			try {
				if (quartzInitializer != null) {
					quartzInitializer.destroyed();
				}
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("destroy quartzInitializer fail on shutdown", e);
			}

			LoggerType.Stdout.logger.info("start storeAllPlayers on shutdown");
			// 先同步存储并登出所有玩家（期间 PlayerHelper 会提交离线微信通知，须在关闭 SchedulerService/TaskManager/VxContextRegistry 之前完成）
			try {
				long remSec = remainingShutdownSeconds(shutdownDeadlineNs);
				if (remSec <= 0L) {
					LoggerType.Stdout.logger.warn("storeAllPlayers: shared shutdown budget exhausted before store, fallback to 1s best-effort");
				}
				long storeBudgetSec = remSec > 5L
						? Math.min(Config.shutdownWaitTimeSeconds, Math.min(25L, remSec - 5L))
						: Math.min(Config.shutdownWaitTimeSeconds, Math.max(1L, remSec));
				GameClientManager.getInstance().storeAllPlayers(storeBudgetSec);
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("storeAllPlayers fail on shutdown", e);
			}
			try {
				cn.game.games.util.DAO.flushAll(Math.max(1L, Math.min(15L, remainingShutdownSeconds(shutdownDeadlineNs))), TimeUnit.SECONDS);
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("DAO.flushAll fail on shutdown", e);
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("Game Server storeAllPlayers complete, use time {} ms", stopWatch.getSplitTime());
			// 这里也先清除下所有id
			try {
				IdCache.clearAllCurrentServerId();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("IdCache.clearAllCurrentServerId fail on shutdown", e);
			}

			try {
				cn.game.core.task.SchedulerService.getInstance().shutdown(Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("SchedulerService shutdown fail", e);
			}
			try {
				TaskManager.getInstance().shutdown(Math.min(15L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("TaskManager shutdown fail", e);
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("TaskManager shutdown complete, use time {} ms", stopWatch.getSplitTime());

			try {
				VxContextRegistry.getInstance().shutdown(Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("VxContextRegistry shutdown fail", e);
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("VxContextRegistry shutdown complete, use time {} ms", stopWatch.getSplitTime());
			
			// 排空关服阶段残余异步写库任务（空队列时毫秒级返回）
			try {
				cn.game.games.util.DAO.flushAll(Math.max(1L, Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs))), TimeUnit.SECONDS);
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("DAO.flushAll tail drain fail on shutdown", e);
			}

			// 关闭系统服务
			try {
				SpringContextLoader.close();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("close SpringContext fail on shutdown", e);
			}

			try {
				ServerContext.getInstance().shutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("ServerContext shutdown fail", e);
			}
			LoggerType.Stdout.logger.info("start close vertx on shutdown");
			if (VxHolder.vertx != null) {
				try {
					long remSec = Math.min(20L, Math.max(2L, remainingShutdownSeconds(shutdownDeadlineNs)));
					AsyncUtils.await(VxHolder.vertx.close(), remSec, TimeUnit.SECONDS); // 受共享 50s deadline 约束，至少保留 2s 等待防止与 LogManager.shutdown() 竞态
				} catch (Throwable e) {
					LoggerType.Stdout.logger.error("close vertx fail on shutdown", e);
				}
			}
			stopWatch.split();
			LoggerType.Stdout.logger.info("close vertx complete, use time {} ms", stopWatch.getSplitTime());

			stopWatch.stop();
			LoggerType.Stdout.logger.info("Game Server  safe  shutdown, use time {} ms ", stopWatch.getTime());

		} catch (Throwable e) {
			LoggerType.Stdout.logger.error("Game Server Shutdown err ", e);
		} finally {
			try {
				cn.game.util.HttpHelp.shutdown();
			} catch (Throwable ignored) {
			}
			try {
				GameSSLogger.getInstance().teFlush();
				GameSSLogger.getInstance().teClose();
			} catch (Throwable flushErr) {
				LoggerType.Stdout.logger.error("GameSSLogger flush/close err", flushErr);
			}
			LogManager.shutdown(); // 确保无论停服是否异常都刷盘并关闭log4j2异步日志
		}

	}

	private static long remainingShutdownSeconds(long deadlineNs) {
		long remNs = deadlineNs - System.nanoTime();
		if (remNs <= 0L) {
			return 0L;
		}
		return Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(remNs));
	}

	/**
	 * 获取逻辑服远程调用接口
	 * @param serverId 逻辑服id,如果不是指定某个id的服务器,则传null
	 * @return
	 */
	public GameServerInterface getGameServerInterface(CallType callType, String serverId) {
		return RpcFactory.getImpl(GameServerInterface.class, ServerContext.getInstance().getRpcClient(), callType, serverId,
				ServerType.Game);
	}

	/**
	 * 获取处理某类型对象的逻辑服远程调用接口
	 * @param @DistributedObjectType 什么类型的对象
	 * @param targetId  对象的唯一id
	 * @return
	 */
	public GameServerInterface getGameServerInterface(DistributedObjectType objectType, long targetId) {
		return ServerHelper.getRemoteInterfaceProxy(ServerType.Game, GameServerInterface.class, objectType, targetId);
	}

	/**
	 * 获取处理某类型对象的跨服远程调用接口
	 * @param @DistributedObjectType 什么类型的对象
	 * @param targetId  对象的唯一id
	 * @return
	 */
	public CrossServerInterface getCrossServerInterface(DistributedObjectType objectType, long targetId) {
		return  getRemoteCrossServerInterface(CrossServerInterface.class, objectType, targetId);
	}
	public <T> T getRemoteCrossServerInterface(Class<T> remoteInterface, DistributedObjectType objectType, long targetId) {
		return ServerHelper.getRemoteInterfaceProxy(ServerType.Cross, remoteInterface, objectType, targetId);
	}
	/** 
	 * 获取所有跨服的远程接口，用于点对点通讯。 
	 * @return
	 */
	public <T extends RemoteCrossServerInterface> List<T> getAllCrossServerInterface(Class<T> clazz) {
		return ServerHelper.getAllServerInterface(ServerType.Cross, clazz) ; 
	}

	/** 
	 * 获取登陆远程通讯接口，一般不需要指定具体的登陆服id，也就是不使用 PointToPoint 方式
	 * @param callType
	 * @return
	 */
	public RemoteLoginServerInterface getRemoteLoginServerInterface(CallType callType) {
		return RpcFactory.getImpl(RemoteLoginServerInterface.class, ServerContext.getInstance().getRpcClient(), callType, null,
				ServerType.Login);

	}

//	public void requestDataServer(Message message, RequestCallback callback) {
//		RocketMQRpcClient.request(getServerId(ServerType.Data), message, callback);
//	}
	
	private void initAllServerPlayerId(String serverId) throws Exception {
		Map<IdType, List<IdRangeConfig>> redisConfigs = new HashMap<IdUtil.IdType, List<IdRangeConfig>>(); 
		List<VirtualServerView> validServerList = ServerContext.getInstance().getValidGameService().getValidServerList();
		for (int i = 0; i < validServerList.size() - 1; i++) {
			VirtualServerView current = validServerList.get(i); 
			VirtualServerView next = validServerList.get(i + 1); 
			if (current.startId + current.playerMaxCount >= next.startId) {
				throw new RuntimeException("player id error, Server ： "+ current.seq + " startId : "+ current.startId +  " maxCount : "+ current.playerMaxCount+ " nextStartId: "+ next.startId ) ; 
			}
		}
		List<IdRangeConfig> rangeConfigs = new ArrayList<>();
		for (VirtualServerView virtualServerView : validServerList) {
			IdRangeConfig config = new IdRangeConfig(virtualServerView.ID,virtualServerView.startId,virtualServerView.playerMaxCount); 
			rangeConfigs.add(config); 
		}
		redisConfigs.put(IdType.PLAYER, rangeConfigs); 
		IdUtil.init(serverId, RedisUtil.getRedis(), redisConfigs);
	}
	private void initLeaderTask() throws Exception {
		if (!ServerContext.getInstance().isLeader()) {
			return;
		}
		initZkVirtualServer();
	}

	private void initZkVirtualServer() throws Exception {
		ZkToolInitializer<String,VirtualServerView> zkToolInitializer = new ZkToolInitializer<String, VirtualServerView>(ZkBackedCacheFactory.createVirtualServerBuilder());
		Collection<VirtualServerConfig> list = VirtualServerManager.instance().list(); 
		List<VirtualServerView> views = new ArrayList<>();
		for (VirtualServerConfig config : list) {
			VirtualServerView view = new VirtualServerView(config.ID, config.name,config.startId, config.playerMaxCount,
					config.seq,config.openTime);
			views.add(view);
		}
		zkToolInitializer.initOnce(views); 
	}

	// 初始化负载管理器
	private void initLoadManager() throws Exception {
		if (!SystemUtils.IS_OS_LINUX) {
			return;
		}
		LoadManager loadManager = LoadManager.getInstance();
		loadManager.init(VxHolder.vertx);

		// 调整某些指标的权重
		loadManager.setMetricWeight("vertx.eventloop", 0.3); // 提高事件循环监控的权重

		// 注册应用特定的自定义收集器（
		loadManager.registerCollector(new PlayerConcurrencyCollector());

		// 系统启动时，先尝试恢复到正常状态
		GameServerStatus.getInstance()
				.updateServerStatus(ServerContext.getInstance().getServerId(), ServerList.STATUS_OVERLOAD, ServerList.STATUS_RUN);

		// 监听负载状态变化，写入到zk中
		ServerContext.getInstance().registerEventHandler(ServerEventTypeEnum.ServerLoad, event -> {
			LoadState oldState = event.getParameter(0);
			LoadState newState = event.getParameter(1);
			try {
				if (newState == LoadState.CRITICAL) {
					GameServerStatus.getInstance()
							.updateServerStatus(ServerContext.getInstance().getServerId(), ServerList.STATUS_RUN,
									ServerList.STATUS_OVERLOAD);
				} else if (newState == LoadState.NORMAL || newState == LoadState.WARNING) {
					GameServerStatus.getInstance()
							.updateServerStatus(ServerContext.getInstance().getServerId(), ServerList.STATUS_OVERLOAD,
									ServerList.STATUS_RUN);
				}
			} catch (Exception e) {
				LoggerType.Stdout.logger.error("LoadState update to zookeeper failed oldState={} newState={} currentScore={}", oldState,
						newState, loadManager.getCurrentScore(), e);
			}

		});

		// 监听状态变化，只是记录日志
		VxHolder.vertx.setPeriodic(5000, id -> {
			LoadState currentState = loadManager.getCurrentState();
			int score = loadManager.getCurrentScore();
			LoggerType.Monitor.logger.info("Current system state: {}, score: {}", currentState, score);
			LoggerType.Monitor.logger.info("Metric:{}", loadManager.showMetrics());
		});

		// 在应用关闭时
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			loadManager.shutdown();
		}));

		// 获取默认注册表
		MeterRegistry registry = BackendRegistries.getDefaultNow();
		// 检查注册表类型，并根据不同类型进行相应配置
		if (registry instanceof PrometheusMeterRegistry) {
			// Prometheus 特定配置
			PrometheusMeterRegistry prometheusRegistry = (PrometheusMeterRegistry) registry;
			prometheusRegistry.config().meterFilter(new MeterFilter() {
				@Override
				public Meter.Id map(Meter.Id id) {
					// 统一路由指标标签
					if (id.getName().startsWith("http.server.requests")) {
						return id.withTag(Tag.of("uri", getNormalizedUri(id)));
					}
					return id;
				}

				private String getNormalizedUri(Meter.Id id) {
					// 根据实际路由逻辑返回统一 URI
					return id.getTag("uri"); // 或自定义映射逻辑
				}
			});
		} else if (registry instanceof JmxMeterRegistry) {
			// JMX 特定配置（如果需要）
			JmxMeterRegistry jmxRegistry = (JmxMeterRegistry) registry;
			// 可以添加JMX特定配置，如果有需要的话
			System.out.println("JMX registry detected, no special configuration needed");
		} else if (registry != null) {
			// 其他类型注册表的通用配置
			registry.config().meterFilter(new MeterFilter() {
				@Override
				public Meter.Id map(Meter.Id id) {
					// 通用的标签处理
					if (id.getName().startsWith("http.server.requests")) {
						return id.withTag(Tag.of("uri", id.getTag("uri")));
					}
					return id;
				}
			});
		} else {
			// 没有找到注册表
			System.err.println("Warning: No metrics registry found");
		}
	}
}
