package cn.game.core.base;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.apache.commons.lang.exception.ExceptionUtils;
import org.apache.curator.framework.recipes.leader.LeaderLatch;
import org.apache.curator.framework.recipes.leader.LeaderLatchListener;
import org.apache.curator.framework.recipes.leader.Participant;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.ConfigService;
import com.sun.tools.attach.VirtualMachine;

import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.CacheType;
import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.core.hotupdate.HotUpdateRuntimeState;
import cn.game.core.leader.LeaderStateListener;
import cn.game.core.event.AbstractEvent;
import cn.game.core.event.EventBus;
import cn.game.core.event.EventDispatcher;
import cn.game.core.event.EventHandler;
import cn.game.core.event.EventProcessor;
import cn.game.core.event.EventRegistry;
import cn.game.core.event.ServerEventTypeEnum;
import cn.game.core.net.process.Processor;
import cn.game.core.net.rpc.RpcClient;
import cn.game.core.net.rpc.vertx.VertxRpcClient;
import cn.game.core.zookeeper.ZkBackedCache;
import cn.game.core.zookeeper.ZkBackedCacheFactory;
import cn.game.core.zookeeper.ZkCacheRegistry;
import cn.game.core.zookeeper.ZkCacheType;
import cn.game.core.zookeeper.server.ValidServerService;
import cn.game.util.Config;
import cn.game.util.LockUtil;
import cn.game.util.MailUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringContextLoader;
import cn.game.util.ZkHelper;
import cn.game.util.log.LoggerType;
import cn.game.util.reflect.ClassHelper;

public class ServerContext {
	private static volatile Logger log;

	private static Logger logger() {
		Logger current = log;
		if (current == null) {
			current = LoggerFactory.getLogger(ServerContext.class);
			log = current;
		}
		return current;
	}

	private static final ServerContext instance = new ServerContext();
	static {
		// 仅注册惰性回调，不在类初始化期调用 getRunMode()，避免静态初始化顺序循环
		boolean registered = cn.game.util.dst.DstNonProdGuard.registerProductionChecker(() -> {
			try {
				RunMode current = instance.getRunMode();
				return current == null || current.isProduction() || current.isPressure();
			} catch (RuntimeException e) {
				logger().warn("读取 ServerContext 运行模式失败，按 Fail-Closed 视为受保护生产态", e);
				return true;
			}
		});
		if (!registered) {
			logger().warn("DstNonProdGuard 已预先注册其他运行模式检测回调，ServerContext 回调未覆盖");
		}
	}
	public static final String SERVER_RUN_MODE = "server.run.mode";
	/** POSIX 兼容的运行模式环境变量名（优先级高于旧键 {@link #SERVER_RUN_MODE}） */
	public static final String ENV_SERVER_RUN_MODE = "SERVER_RUN_MODE";
	private static final String LEADER_PATH = "/server/leader/";
	private boolean pressureDev = Boolean.getBoolean("pressureDev");
	/** 当前服务运行模式，未显式初始化前默认处于最安全的生产模式 */
	private volatile RunMode runMode = RunMode.PRODUCTION;
	/** 标记是否已从系统属性或环境变量完成过运行模式懒初始化 */
	private volatile boolean runModeInitialized;
	private RLock lock;
	private String serverId;
	private ServerType serverType = ServerType.Game; // 默认是游戏服务器类型;
	/** 是否是主节点 */
	private volatile boolean isLeader;
	private LeaderLatch leaderLatch;
	private final List<LeaderStateListener> leaderStateListeners = new CopyOnWriteArrayList<>();

	private Processor processor;

	private RpcClient rpcClient = new VertxRpcClient();

	private EventBus<?, ? extends AbstractEvent<?>> eventBus;

	private ZkCacheRegistry<ZkCacheType> zkCacheRegistry;

	private ValidServerService validGameService;

	private ServerContext() {
	};

	public static ServerContext getInstance() {
		return instance;
	}

	public String getServerId() {
		return serverId;
	}

	public void setServerId(String serverId) {
		this.serverId = serverId;
	}

	public ServerType getServerType() {
		return serverType;
	}

	public void setServerType(ServerType serverType) {
		this.serverType = serverType;
	}

	public RpcClient getRpcClient() {
		return rpcClient;
	}

	public void setRpcClient(RpcClient rpcClient) {
		this.rpcClient = rpcClient;
	}

	public Processor getProcessor() {
		if (processor == null) {
			processor = SpringContextLoader.getContext().getBean(Processor.class);
		}
		return processor;
	}

	/** 
	 * 
	 * @throws Exception
	 */
	public void init() throws Exception {
		initHotUpdate();
		startLeaderTask();
		waitOtherNodeStartup();
		initZkCacheRegistry();
		initValidServerService();
	}

	private void initValidServerService() {
		validGameService = new ValidServerService(zkCacheRegistry.get(ZkCacheType.VIRTUAL_SERVER_LIST), null);
		validGameService.addOpenListener(s -> {
			fireEvent(ServerEventTypeEnum.VirtualServerOpen, s.ID);
		});
		validGameService.initFromSnapshot();
	}

	private void initZkCacheRegistry() throws Exception {
		ZkBackedCache<String, VirtualServerView> virtualServerCache = ZkBackedCacheFactory.createVirtualServerCache();
		this.zkCacheRegistry = new ZkCacheRegistry<>(ZkCacheType.class);
		zkCacheRegistry.register(ZkCacheType.VIRTUAL_SERVER_LIST, virtualServerCache);
		zkCacheRegistry.startAllAndWarmup();
	}

	/** 
	 * 直接初始化，一般测试时使用，待优化。 
	 * @param serverId
	 * @param serverType
	 * @throws Exception
	 */
	public void init(String serverId, ServerType serverType) throws Exception {
		initBase(serverId, serverType);
		init();
	}

	public void initBase(String serverId, ServerType serverType) throws Exception {
		setServerId(serverId);
		setServerType(serverType);
		setRunMode();
		checkServerId(serverId);
	}

	private volatile RuntimeException runModeInitError;

	public RunMode getRunMode() {
		if (!runModeInitialized) {
			synchronized (this) {
				if (!runModeInitialized) {
					initRunModeFromEnvironment();
				}
			}
		}
		RuntimeException initError = runModeInitError;
		if (initError != null) {
			throw initError;
		}
		return runMode;
	}

	public void setRunMode() {
		synchronized (this) {
			initRunModeFromEnvironment();
		}
	}

	private void initRunModeFromEnvironment() {
		String mode = System.getProperty(SERVER_RUN_MODE);
		if (mode == null || mode.trim().isBlank()) {
			String envMode = System.getenv(ENV_SERVER_RUN_MODE);
			if (envMode != null && !envMode.trim().isBlank()) {
				mode = envMode;
			}
		}
		if (mode == null || mode.trim().isBlank()) {
			String legacyEnvMode = System.getenv(SERVER_RUN_MODE);
			if (legacyEnvMode != null && !legacyEnvMode.trim().isBlank()) {
				mode = legacyEnvMode;
			}
		}
		// 跳过空白字符串以防误抛 IllegalArgumentException；未配置时维持既有运行模式（启动默认 PRODUCTION）
		try {
			if (mode != null && !mode.trim().isBlank()) {
				this.runMode = RunMode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
			}
			this.runModeInitError = null;
			this.runModeInitialized = true;
		} catch (IllegalArgumentException e) {
			this.runModeInitError = e;
			this.runModeInitialized = true;
			throw e;
		}
	}

	public boolean isPressureDev() {
		return pressureDev;
	}

	public void checkServerId(String serverId) {
		if (getRunMode().isProduction()) {
			lock = LockUtil.tryLockNoExpiredNoWaitSync(CacheType.SERVER_ID_LOCK.key(serverId));
			if (lock == null) {
				throw new RuntimeException(serverId + " Server启动失败，可能有其他服务器使用这个id了，或者这个id的服务器关闭和启动的间隔太短，可以等待30秒后在试");
			}
		}
	}

	private final java.util.concurrent.atomic.AtomicBoolean shuttingDown = new java.util.concurrent.atomic.AtomicBoolean(false);
	private final java.util.concurrent.atomic.AtomicBoolean shutdownHookRegistered = new java.util.concurrent.atomic.AtomicBoolean(false);

	public void markShutdownHookRegistered() {
		shutdownHookRegistered.set(true);
	}

	public void shutdown() {
		if (!shuttingDown.compareAndSet(false, true)) {
			return;
		}
		RLock currentLock = this.lock;
		this.lock = null;
		LeaderLatch currentLeaderLatch = this.leaderLatch;
		this.leaderLatch = null;
		ZkCacheRegistry<ZkCacheType> currentZkCacheRegistry = this.zkCacheRegistry;
		this.zkCacheRegistry = null;
		Processor currentProcessor = this.processor;
		this.processor = null;
		if (currentLock != null) {
			try {
				currentLock.forceUnlock();
			} catch (Throwable e) {
				logger().error("serverId lock forceUnlock error", e);
			}
		}
		if (currentLeaderLatch != null) {
			try {
				currentLeaderLatch.close();
			} catch (Throwable e) {
				logger().error("leaderLatch close error", e);
			}
		}
		if (currentZkCacheRegistry != null) {
			try {
				currentZkCacheRegistry.close();
			} catch (Throwable e) {
				logger().error("zkCacheRegistry close error", e);
			}
		}
		if (currentProcessor != null) {
			try {
				currentProcessor.close();
			} catch (Throwable e) {
				logger().error("processor close error", e);
			}
		}
	}

	/** 
	 * 服务器启动失败
	 * @param e
	 */
	public void handleStartFail(Throwable e) {
		String typeName = serverType != null ? serverType.name() : "UNKNOWN";
		String maskedStack = cn.game.util.log.LogContext.formatMaskedThrowable(e);
		System.err.println("服务器启动失败 serverType=" + typeName + " serverId=" + serverId + "\n" + maskedStack);
		try {
			MailUtil.reportException(typeName + "服务器【 " + serverId + " 】启动失败", maskedStack);
		} catch (Exception e1) {
			logger().error("发送邮件失败", e1);
		}
		logger().error("服务器启动失败 serverType={} serverId={}", typeName, serverId, e);
		if (!shutdownHookRegistered.get()) {
			try {
				cn.game.util.log.Log4j2ApolloLoader.prepareShutdown();
			} catch (Throwable ignored) {
			}
			try {
				org.apache.logging.log4j.LogManager.shutdown();
			} catch (Throwable ignored) {
			}
		}
		System.exit(1);
	}

	public static final String HOTUPDATE_AGENT_JAR = "hotupdate-1.0.jar";
	public static final String PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH = "gm.hotupdate.allowDynamicAttach";
	public static final String ENV_HOTUPDATE_ALLOW_DYNAMIC_ATTACH = "GM_HOTUPDATE_ALLOW_DYNAMIC_ATTACH";

	/**
	 * 受控动态 Attach 执行器抽象（便于单元测试注入模拟异常而无需触发真实 JVM 自附加）。
	 */
	@FunctionalInterface
	public interface DynamicAgentAttacher {
		void attachAndLoad(String pid, String agentPath) throws Exception;
	}

	/**
	 * 初始化代码热更新代理（无损降级，绝不因代理缺失或 Attach 异常调用 {@link #handleStartFail(Throwable)} / {@code System.exit(1)}）。
	 */
	public void initHotUpdate() {
		if (HotUpdateInstrumentationBridge.detectPremain()) {
			logger().info("检测到 HotUpdateAgent 已通过启动参数挂载 (mode={}, agent={})，跳过动态 VirtualMachine.attach",
					HotUpdateRuntimeState.getAttachMode(), HotUpdateRuntimeState.getAgentClassName());
			return;
		}
		if (!isDynamicAttachEnabled()) {
			HotUpdateRuntimeState.markNotConfigured();
			return;
		}

		HotUpdateRuntimeState.markAttaching("正在异步执行受控动态 Attach: " + HOTUPDATE_AGENT_JAR);
		logger().warn("未检测到 -javaagent 启动挂载，正在回退尝试受控动态 VirtualMachine.attach ({})；"
				+ "JDK 25 自附加需配置 -Djdk.attach.allowAttachSelf=true，生产环境强烈推荐改用 -javaagent:{}",
				HOTUPDATE_AGENT_JAR, HOTUPDATE_AGENT_JAR);

		Thread attachThread = new Thread(() -> runDynamicAttachSync(
				() -> ClassHelper.findJarPath(HOTUPDATE_AGENT_JAR),
				ServerContext::defaultDynamicAttach), "CodeHotUpdateThread");
		// 严禁在 UncaughtExceptionHandler 中调用 handleStartFail / System.exit(1)
		attachThread.setUncaughtExceptionHandler((t, e) -> {
			String err = e.getClass().getSimpleName() + ": " + e.getMessage();
			HotUpdateRuntimeState.markAttachFailed(err);
			logger().error("受控动态 Attach 线程未捕获异常，已无损降级放行服务启动", e);
		});
		attachThread.setDaemon(true);
		attachThread.start();
	}

	/**
	 * 同步执行一次受控动态 Attach（供后台线程及单元测试复用，任何失败均无损降级为状态记录）。
	 *
	 * @param jarPathSupplier Agent JAR 路径提供器
	 * @param attacher 动态挂载执行器
	 * @return 挂载后的状态
	 */
	public HotUpdateRuntimeState.AttachStatus runDynamicAttachSync(
			Supplier<String> jarPathSupplier,
			DynamicAgentAttacher attacher) {
		try {
			if (HotUpdateInstrumentationBridge.detectPremain()) {
				return HotUpdateRuntimeState.getStatus();
			}
			String agentPath = jarPathSupplier != null ? jarPathSupplier.get() : null;
			if (agentPath == null || agentPath.isBlank()) {
				String msg = "Agent JAR not found: " + HOTUPDATE_AGENT_JAR;
				HotUpdateRuntimeState.markJarNotFound(msg);
				logger().warn("未找到 {}，代码热更新功能降级为未挂载状态，服务继续正常启动", HOTUPDATE_AGENT_JAR);
				return HotUpdateRuntimeState.getStatus();
			}
			String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
			String pid = runtimeName.split("@")[0];
			attacher.attachAndLoad(pid, agentPath);
			if (!HotUpdateInstrumentationBridge.syncAfterDynamicAttach()) {
				String err = "Dynamic attach finished but Instrumentation probe returned absent";
				HotUpdateRuntimeState.markAttachFailed(err);
				log.warn("受控动态 Attach 后未能探测到有效 Instrumentation，已标记为 ATTACH_FAILED, pid={}", pid);
				return HotUpdateRuntimeState.getStatus();
			}
			logger().info("受控动态 Attach 热更新代理成功, pid={}, mode={}, agent={}",
					pid, HotUpdateRuntimeState.getAttachMode(), HotUpdateRuntimeState.getAgentClassName());
			LoggerType.Stdout.logger.info("hotUpdate agent loaded (dynamic attach), pid: " + pid);
			return HotUpdateRuntimeState.getStatus();
		} catch (Throwable e) {
			String err = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
			HotUpdateRuntimeState.markAttachFailed(err);
			logger().error("受控动态 Attach {} 失败，已降级放行服务启动（生产请使用 -javaagent:{}，JDK 25 自附加需 -Djdk.attach.allowAttachSelf=true）",
					HOTUPDATE_AGENT_JAR, HOTUPDATE_AGENT_JAR, e);
			return HotUpdateRuntimeState.getStatus();
		}
	}

	private static void defaultDynamicAttach(String pid, String agentPath) throws Exception {
		VirtualMachine vm = null;
		try {
			vm = VirtualMachine.attach(pid);
			vm.loadAgent(agentPath);
		} finally {
			if (vm != null) {
				try {
					vm.detach();
				} catch (IOException e) {
					logger().warn("Failed to detach from VM after hotUpdate attach", e);
				}
			}
		}
	}

	private static boolean isDynamicAttachEnabled() {
		String sys = System.getProperty(PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH);
		if (sys != null && !sys.isBlank()) {
			return Boolean.parseBoolean(sys.trim());
		}
		String env = System.getenv(ENV_HOTUPDATE_ALLOW_DYNAMIC_ATTACH);
		if (env != null && !env.isBlank()) {
			return Boolean.parseBoolean(env.trim());
		}
		if (isApolloConfiguredForHotUpdate()) {
			try {
				String apolloVal = ConfigService.getAppConfig().getProperty(PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH, null);
				if (apolloVal != null && !apolloVal.isBlank()) {
					return Boolean.parseBoolean(apolloVal.trim());
				}
			} catch (Throwable e) {
				logger().debug("读取 Apollo {} 失败，回退默认 false", PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH, e);
			}
		}
		return Config.hotUpdate;
	}

	private static boolean isApolloConfiguredForHotUpdate() {
		String meta = System.getProperty("apollo.meta");
		String svc = System.getProperty("apollo.configService");
		String env = System.getProperty("env");
		String envMeta = System.getenv("APOLLO_META");
		return (meta != null && !meta.isBlank())
				|| (svc != null && !svc.isBlank())
				|| (env != null && !env.isBlank())
				|| (envMeta != null && !envMeta.isBlank());
	}

	/** 
	 * 是否用一张表存储玩家所有数据-----暂时用不到了
	 * @return
	 */
	public boolean isSinglePlayerTable() {
//		return false ; 
		return ConfigService.getAppConfig().getBooleanProperty("player_db_single_table", true);
	}

	private void startLeaderTask() throws Exception {
		String latchPath = LEADER_PATH + serverType.name().toLowerCase();
		logger().info("Starting leader election for node: {}, path: {}", serverId, latchPath);

		leaderLatch = new LeaderLatch(ZkHelper.curator, latchPath, serverId);

		leaderLatch.addListener(new LeaderLatchListener() {
			@Override
			public void isLeader() {
				isLeader = true;
				logger().info("I am leader: {}", serverId);
				notifyLeaderChanged(true);
			}

			@Override
			public void notLeader() {
				isLeader = false;
				logger().info("I am not leader: {}", serverId);
				notifyLeaderChanged(false);
			}
		});
		try {
			leaderLatch.start();
//			leaderLatch.await(30,TimeUnit.SECONDS); 
			logger().info("LeaderLatch started successfully");
		} catch (Exception e) {
			logger().error("Failed to start LeaderLatch", e);
			throw e;
		}
		logger().info("Leader elected: {}", leaderLatch.getLeader());
	}

	private void waitOtherNodeStartup() throws Exception {
		if (Config.ExpectedNodeCount <= 1 || !isLeader) {
			return;
		}
		Set<String> serverSet = ActiveServerListManager.getInstance().getServerSet(serverType);
		if (serverSet.size() < Config.ExpectedNodeCount) {
			int waitCount = 0;
			while (serverSet.size() < Config.ExpectedNodeCount) {
				logger().info("等待[{}]节点数达到预期数量[{}],当前节点{}", serverType, Config.ExpectedNodeCount, serverSet);
				Thread.sleep(3000);
				serverSet = ActiveServerListManager.getInstance().getServerSet(serverType);
				waitCount++;
				if (waitCount > 100) {
					throw new RuntimeException(
							serverType.name() + "预期节点数未达到，当前节点数：" + serverSet.size() + "，预期节点数：" + Config.ExpectedNodeCount);
				}
			}
			logger().info("节点数达到预期值: {},当前节点数量: {}", Config.ExpectedNodeCount, serverSet.size());
		}
	}

	/** 
	 * 同步获取当前leader的id
	 * 尽量使用异步方法。 
	 * @return
	 * @throws Exception
	 */
	public String getCurrentLeader() throws Exception {
		Participant leader = leaderLatch.getLeader();
		return leader.getId();
	}

	/** 
	 * 异步获取当前leader的id
	 * @return
	 * @throws Exception
	 */
	public CompletionStage<String> getCurrentLeaderAsync() {
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		return CompletableFuture.supplyAsync(() -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				return getCurrentLeader();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});

	}

	/** 
	 * 当前节点是否是主节点
	 * @return
	 */
	public boolean isLeader() {
		return isLeader;
	}

	public void setLeader(boolean isLeader) {
		if (runMode != null && runMode.isProduction()) {
			throw new IllegalStateException("Cannot manually setLeader in production mode");
		}
		this.isLeader = isLeader;
		notifyLeaderChanged(isLeader);
	}

	public void addLeaderStateListener(LeaderStateListener listener) {
		if (listener != null) {
			leaderStateListeners.add(listener);
		}
	}

	public void removeLeaderStateListener(LeaderStateListener listener) {
		if (listener != null) {
			leaderStateListeners.remove(listener);
		}
	}

	private void notifyLeaderChanged(boolean isLeader) {
		for (LeaderStateListener listener : leaderStateListeners) {
			try {
				listener.onLeaderChanged(isLeader);
			} catch (Exception e) {
				logger().error("Error executing leader state listener", e);
			}
		}
	}

	public EventBus<?, ? extends AbstractEvent<?>> getEventBus() {
		return eventBus;
	}

	public void setEventBus(EventBus<?, ? extends AbstractEvent<?>> eventBus) {
		this.eventBus = eventBus;
	}

	public ZkCacheRegistry<ZkCacheType> getZkCacheRegistry() {
		return zkCacheRegistry;
	}

	public ValidServerService getValidGameService() {
		return validGameService;
	}

	@SuppressWarnings("unchecked")
	public <T, E extends AbstractEvent<T>> void registerEventHandler(EventHandler<T, E> handler) {
		// 强制类型转换
		EventRegistry<T, E> registration = (EventRegistry<T, E>) eventBus;
		registration.register(handler);
	}

	@SuppressWarnings("unchecked")
	public <T, E extends AbstractEvent<T>> void registerEventHandler(T eventType, EventProcessor<E> processor) {
		// 强制类型转换
		EventRegistry<T, E> registration = (EventRegistry<T, E>) eventBus;
		registration.register(eventType, processor);
	}

	@SuppressWarnings("unchecked")
	public <T, E extends AbstractEvent<T>> void unregisterEventHandler(EventHandler<T, E> handler) {
		// 强制类型转换
		EventRegistry<T, E> registration = (EventRegistry<T, E>) eventBus;
		registration.unregister(handler);
	}

	public <T, E extends AbstractEvent<T>> void fireEvent(T eventType, Object... params) {
		@SuppressWarnings("unchecked")
		EventDispatcher<T, E> dispatcher = (EventDispatcher<T, E>) eventBus;
		dispatcher.dispatch(eventType, params);
	}
}
