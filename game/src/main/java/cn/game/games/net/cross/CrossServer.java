package cn.game.games.net.cross;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.apache.logging.log4j.LogManager;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.dst.RpcSimulationHook;
import cn.game.core.dst.RpcSimulationHooks;
import cn.game.core.id.IdUtil;
import cn.game.core.leader.LeaderStateListener;
import cn.game.core.net.process.Processor;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.net.rpc.vertx.VertxRPCService;
import cn.game.core.net.rpc.vertx.VertxRpcClient;
import cn.game.core.net.vertx.BusinessLogicVerticle;
import cn.game.core.net.vertx.MsgConsumerVerticle;
import cn.game.core.net.vertx.VxContextRegistry;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.util.AsyncUtils;
import io.vertx.core.Future;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.event.server.ServerEventBus;
import cn.game.games.net.common.module.activity.CrossGuildWarConfigValidator;
import cn.game.games.net.common.module.activity.CrossMineConfigValidator;
import cn.game.games.net.common.module.activity.CrossWorldBossConfigValidator;
import cn.game.games.net.cross.activity.service.CrossActivityService;
import cn.game.games.net.cross.data.CrossServerDataLoader;
import cn.game.games.net.cross.remote.CrossServerInterface;
import cn.game.games.net.cross.guild.GuildManager;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.init.GameIdManagerInitializer;
import cn.game.games.net.game.manager.ActivityStateManager;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.protocol.generated.helper.ManagerHelper;
import cn.game.protocol.generated.manager.ActivityCrossGuildWarManager;
import cn.game.protocol.generated.manager.ActivityCrossMineManager;
import cn.game.protocol.generated.manager.ActivityCrossWorldBossManager;
import cn.game.protocol.generated.manager.ActivityManager;
import cn.game.protocol.generated.manager.ItemManager;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.RandomGroupManager;
import cn.game.util.Config;
import cn.game.util.GameUtil;
import cn.game.util.KryoUtils;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringApolloLoader;
import cn.game.util.SpringContextLoader;
import cn.game.util.ZkHelper;
import cn.game.util.file.WatchServiceManager;
import cn.game.util.log.Log4j2ApolloLoader;
import cn.game.util.log.LoggerType;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.ThreadingModel;
import io.vertx.core.VertxOptions;

public class CrossServer {

//	private static Logger					log	= LoggerFactory.getLogger(CrossServer.class);

	/** 唯一实例 */
	private static CrossServer instance = new CrossServer();

	private CrossServer() {
	};
	public static CrossServer getInstance()
	{
		return instance;
	}
	
	public void start(String args[]) throws Exception {
		long start = System.currentTimeMillis();

		String serverId = GameUtil.parseServerId(args, ServerType.Cross);
		if ("apollo".equalsIgnoreCase(System.getProperty("log4j2.source"))) {
			cn.game.util.log.LoggerManager.prepareProperties(serverId, ServerType.Cross);
			cn.game.core.runtime.RuntimeStartup.verify(serverId);
			Log4j2ApolloLoader.getInstance().init();
		} else {
			cn.game.util.log.LoggerManager.init(serverId, ServerType.Cross);
			cn.game.core.runtime.RuntimeStartup.verify(serverId);
		}
		Thread.setDefaultUncaughtExceptionHandler(new cn.game.util.ThreadUncaughtExceptionHandler());
		LoggerType.Stdout.logger.debug(System.getProperty("java.class.path"));
		LoggerType.Stdout.logger.info("启动跨服。。");
		RedisUtil.init();
		ZkHelper.init(); 

		IdUtil.init(serverId);
		ActiveServerListManager.getInstance().start(ServerType.Cross);
		ServerContext.getInstance().init(serverId, ServerType.Cross);
		// init with apollo config
		Config.load();
		SpringApolloLoader springApolloLoader = new SpringApolloLoader();
		springApolloLoader.init();

		VxHolder.init();

		initVerticle();

		Runtime.getRuntime().addShutdownHook(new Thread() {
			@Override
			public void run() {
				shutdown();
			}
		});
		ServerContext.getInstance().markShutdownHookRegistered();
		// 初始化业务与生命周期管理器
		ServerContext.getInstance().setEventBus(ServerEventBus.getInstance());
		GameIdManagerInitializer.initialize();
		ClassManager.getInstance().init();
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
		ActivityStateManager.getInstance().start();
		GuildManager.getInstance().init();
		CrossActivityService.getInstance().init();
		
		initLeaderTask();

		new Thread(WatchServiceManager.getInstance().setWatchDirs("xml", "config"), "WatchServiceManager").start();
		LoggerType.Stdout.logger.info("跨服[{}]启动成功,耗时[{}]s", serverId, (System.currentTimeMillis() - start) / 1000);
		System.err.println("Cross Server startup complete");

	}


	public static void main(String args[]) {
		try {
			instance.start(args);
		} catch (Throwable e) {
			ServerContext.getInstance().handleStartFail(e);
		}
	}

	private final java.util.concurrent.atomic.AtomicBoolean shuttingDown = new java.util.concurrent.atomic.AtomicBoolean(false);

	private void shutdown() {
		if (!shuttingDown.compareAndSet(false, true)) {
			LoggerType.Stdout.logger.info("CrossServer shutdown already in progress, skipping duplicate invocation.");
			return;
		}
		final long shutdownDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(50); // 预留 10s 给 finally 刷盘
		StopWatch stopWatch = new StopWatch();
		stopWatch.start();
		try {
			LoggerType.Stdout.logger.info("CrossServer shutdown start");

			try {
				long vxBudgetSec = Math.max(1L, Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs)));
				cn.game.core.net.vertx.VxContextRegistry.getInstance().shutdown(vxBudgetSec);
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to shutdown VxContextRegistry on CrossServer shutdown", e);
			}
			// 先同步阻塞完成跨服活动与公会数据落库保存
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Log4j2ApolloLoader prepareShutdown error on CrossServer", e);
			}
			try {
				CrossActivityService.getInstance().saveAll(true);
			} catch (Exception e) {
				LoggerType.Stdout.logger.error("Failed to saveAll cross activity", e);
			}
			try {
				Future<Void> guildSaveFuture = GuildManager.getInstance().saveAllGuildData(true);
				if (guildSaveFuture != null) {
					long remSec = Math.min(35L, remainingShutdownSeconds(shutdownDeadlineNs));
					if (remSec > 0L) {
						AsyncUtils.await(guildSaveFuture, remSec, TimeUnit.SECONDS);
					}
				}
			} catch (Exception e) {
				LoggerType.Stdout.logger.error("Failed to saveAll guild data", e);
			}
			try {
				cn.game.games.util.DAO.flushAll(Math.max(1L, Math.min(15L, remainingShutdownSeconds(shutdownDeadlineNs))), TimeUnit.SECONDS);
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to flush DAO lanes on CrossServer shutdown", e);
			}

			// 数据落库完成后再清除路由缓存
			try {
				IdCache.clearAllCurrentServerId();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to clear IdCache on CrossServer shutdown", e);
			}
			try {
				cn.game.core.task.SchedulerService.getInstance().shutdown(Math.min(5L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to shutdown SchedulerService on CrossServer", e);
			}
			try {
				cn.game.core.task.TaskManager.getInstance().shutdown(Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to shutdown TaskManager on CrossServer", e);
			}
			try {
				VxContextRegistry.getInstance().shutdown(Math.min(10L, remainingShutdownSeconds(shutdownDeadlineNs)));
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to shutdown VxContextRegistry on CrossServer", e);
			}

			// 关闭系统服务
			try {
				SpringContextLoader.close();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to close SpringContext on CrossServer shutdown", e);
			}
			try {
				ServerContext.getInstance().shutdown();
			} catch (Throwable e) {
				LoggerType.Stdout.logger.error("Failed to shutdown ServerContext on CrossServer shutdown", e);
			}
			if (VxHolder.vertx != null) {
				try {
					long remSec = Math.min(15L, Math.max(2L, remainingShutdownSeconds(shutdownDeadlineNs)));
					AsyncUtils.await(VxHolder.vertx.close(), remSec, TimeUnit.SECONDS); // 受共享 50s deadline 约束，至少保留 2s 等待防止与 LogManager.shutdown() 竞态
				} catch (Throwable e) {
					LoggerType.Stdout.logger.error("Failed to close vertx on CrossServer shutdown", e);
				}
			}

			stopWatch.stop();
			LoggerType.Stdout.logger.info("CrossServer shutdown complete, elapsed time: {} ms", stopWatch.getTime());
		} catch (Throwable e) {
			LoggerType.Stdout.logger.error("CrossServer shutdown error", e);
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
		if (remNs <= 0L) {
			return 0L;
		}
		return Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(remNs));
	}

	private void initVerticle() throws Exception {

		VxHolder.deployVerticleSync((VertxRpcClient) ServerContext.getInstance().getRpcClient());

		int numVerticles = VertxOptions.DEFAULT_EVENT_LOOP_POOL_SIZE;
		VxContextRegistry.getInstance().init(numVerticles);
		for (int i = 0; i < numVerticles; i++) {
			BusinessLogicVerticle verticle = new BusinessLogicVerticle(i);
			VxHolder.deployVerticleSync(verticle);
		}
		String serverId = ServerContext.getInstance().getServerId();
		ServerType serverType = ServerContext.getInstance().getServerType();
		Processor processor = SpringContextLoader.getContext().getBean(Processor.class);
		
		DeploymentOptions options = new DeploymentOptions().setInstances(1);
		options.setThreadingModel(ThreadingModel.VIRTUAL_THREAD);
		
		VxHolder.deployVerticleSync(new MsgConsumerVerticle(serverId, serverType, processor),options);

		VertxRPCService verticle = new VertxRPCService(null, serverId, serverType, processor);
		VxHolder.deployVerticleSync(verticle,options);

	}

	private void initLeaderTask() {
		ServerContext.getInstance().addLeaderStateListener(new LeaderStateListener() {
			@Override
			public void onLeaderChanged(boolean isLeader) {
				if (isLeader) {
					loadCrossDistributedObject();
					CrossActivityService.getInstance().onLeaderScheduleCheck();
				}
			}
		});
		if (ServerContext.getInstance().isLeader()) {
			loadCrossDistributedObject();
			CrossActivityService.getInstance().onLeaderScheduleCheck();
		}
	}

	private void loadCrossDistributedObject() {

		CrossServerDataLoader bean = SpringContextLoader.getContext().getBean(CrossServerDataLoader.class);
		bean.load();
//		bean.reload();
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

	public CrossServerInterface getCrossServerInterface() {
		return RpcFactory.getImpl(CrossServerInterface.class, ServerContext.getInstance().getRpcClient(), CallType.LoadBalancer, null,
				ServerType.Cross);
	}

	public CrossServerInterface getCrossServerInterface(long targetId) {
		return RpcFactory.getImpl(CrossServerInterface.class, ServerContext.getInstance().getRpcClient(), CallType.LoadBalancer, null,
				ServerType.Cross, targetId);
	}

	public CrossServerInterface getCrossServerInterface(String serverId) {
		return getCrossServerInterface(serverId, 0);
	}

	public CrossServerInterface getCrossServerInterface(String serverId, long targetId) {
		return RpcFactory.getImpl(CrossServerInterface.class, ServerContext.getInstance().getRpcClient(), CallType.PointToPoint, serverId,
				ServerType.Cross, targetId);
	}

	/** 
	 * 获取所有跨服远程调用接口，一般是请求所有服务器并需要返回值的情况下使用
	 * @return
	 */
	public List<CrossServerInterface> getAllCrossServerInterface() {
		return ServerHelper.getAllServerInterface(ServerType.Cross, CrossServerInterface.class); 
	}
	/**
	 * 获取处理某类型对象的跨服远程调用接口
	 * @param DistributedObjectType 什么类型的对象
	 * @param targetId  对象的唯一id
	 * @return
	 */
	public CrossServerInterface getCrossServerInterface(DistributedObjectType objectType, long targetId) {
		RpcSimulationHook dst = RpcSimulationHooks.current();
		if (dst != null) {
			String simServerId = dst.resolveObjectServerId(objectType, targetId);
			CallType callType = StringUtils.isEmpty(simServerId) ? CallType.LoadBalancer : CallType.PointToPoint;
			return dst.resolveProxy(CrossServerInterface.class, callType, simServerId, ServerType.Cross, targetId);
		}
		String serverId = IdCache.getManager(objectType).getServerId(targetId);
		if (StringUtils.isEmpty(serverId) || serverId.equals(ServerContext.getInstance().getServerId())) {
			// 对象不在线，或者在当前服务器，直接由当前服务器处理
			return (CrossServerInterface) SpringContextLoader.getContext().getBean("crossRemote");
		}
		// 其他服务器在线，通过远程调用
		return RpcFactory.getImpl(CrossServerInterface.class, ServerContext.getInstance().getRpcClient(), CallType.PointToPoint, serverId,
				ServerType.Cross, targetId);

	}

	/** 
	 * 给初始化对象分配服务器
	 * @param objectType
	 * @param targetId
	 * @return
	 */
	public CrossServerInterface getCrossServerInterfaceForInit(DistributedObjectType objectType, long targetId) {
		RpcSimulationHook dst = RpcSimulationHooks.current();
		if (dst != null) {
			String simServerId = dst.resolveObjectServerId(objectType, targetId);
			if (!StringUtils.isEmpty(simServerId)) {
				LoggerType.Stdout.logger.warn("对象[{}]id[{}]已经初始化过了", objectType, targetId);
				return null;
			}
			return dst.resolveProxy(CrossServerInterface.class, CallType.LoadBalancer, null, ServerType.Cross, 0L);
		}

		String serverId = IdCache.getManager(objectType).selectServerId(targetId);
		if (!StringUtils.isEmpty(serverId)) {
			// 该对象可能已经初始化过了,或者redis中没有正常释放id数据
			LoggerType.Stdout.logger.warn("对象[{}]id[{}]已经初始化过了", objectType, targetId);
			return null;
		}
		return RpcFactory.getImpl(CrossServerInterface.class, ServerContext.getInstance().getRpcClient(), CallType.LoadBalancer, null,
				ServerType.Cross);
	}

}
