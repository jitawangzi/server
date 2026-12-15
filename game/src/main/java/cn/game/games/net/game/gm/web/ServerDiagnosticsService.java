package cn.game.games.net.game.gm.web;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.execute.ActorMailbox;
import cn.game.core.execute.MailboxStats;
import cn.game.core.execute.TaskExecutorService;
import cn.game.core.execute.TimingMetrics;
import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.gm.ConfigQueryService;
import cn.game.games.net.game.gm.GmAuditLogService;
import cn.game.games.net.game.gm.GmDispatcher;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.RequestTraceService;
import cn.game.games.net.game.gm.VirtualClockService;
import cn.game.games.net.game.gm.acceptance.ModuleAcceptanceEngine;
import cn.game.games.net.game.gm.perf.PerfSqlInterceptor;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.util.DateUtil;
import cn.game.util.SpringContextLoader;
import cn.game.util.file.WatchServiceManager;
import cn.game.util.perf.PerfTelemetry;

/**
 * 服务端生产级只读运行态诊断服务：聚合 JVM 内存/GC/线程、在线客户端构成、配表版本与审计统计
 *
 * @author shuyongqiang
 */
public class ServerDiagnosticsService {

	private static final Logger log = LoggerFactory.getLogger(ServerDiagnosticsService.class);

	/**
	 * 采集当前服务器只读运行态健康快照
	 *
	 * @return 运行态健康指标 Map
	 */
	public Map<String, Object> buildHealthSnapshot() {
		RunMode mode = GmSecurityPolicy.currentRunMode();
		Map<String, Object> snapshot = new LinkedHashMap<>();
		snapshot.put("serverId", ServerContext.getInstance().getServerId());
		snapshot.put("runMode", mode.name());
		snapshot.put("production", mode.isProduction());
		snapshot.put("physicalTime", VirtualClockService.getInstance().getStatus().getPhysicalTimeText());
		snapshot.put("virtualClock", VirtualClockService.getInstance().getStatusMap());
		snapshot.put("resourceVersion", WatchServiceManager.getInstance().resourceVersion());

		// 1. JVM 与运行时指标
		RuntimeMXBean runtimeMx = ManagementFactory.getRuntimeMXBean();
		MemoryMXBean memMx = ManagementFactory.getMemoryMXBean();
		ThreadMXBean threadMx = ManagementFactory.getThreadMXBean();
		MemoryUsage heap = memMx.getHeapMemoryUsage();
		MemoryUsage nonHeap = memMx.getNonHeapMemoryUsage();

		Map<String, Object> jvm = new LinkedHashMap<>();
		jvm.put("uptimeMs", runtimeMx.getUptime());
		jvm.put("availableProcessors", Runtime.getRuntime().availableProcessors());
		jvm.put("heapUsedMb", toMb(heap.getUsed()));
		jvm.put("heapCommittedMb", toMb(heap.getCommitted()));
		jvm.put("heapMaxMb", heap.getMax() > 0 ? toMb(heap.getMax()) : -1L);
		jvm.put("nonHeapUsedMb", toMb(nonHeap.getUsed()));
		jvm.put("threadCount", threadMx.getThreadCount());
		jvm.put("peakThreadCount", threadMx.getPeakThreadCount());
		jvm.put("daemonThreadCount", threadMx.getDaemonThreadCount());

		List<Map<String, Object>> gcList = new ArrayList<>();
		for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			Map<String, Object> gcRow = new LinkedHashMap<>();
			gcRow.put("name", gc.getName());
			gcRow.put("count", gc.getCollectionCount());
			gcRow.put("timeMs", gc.getCollectionTime());
			gcList.add(gcRow);
		}
		jvm.put("gc", gcList);
		snapshot.put("jvm", jvm);

		// 2. 玩家与会话构成
		int totalManaged = 0;
		int onlineCount = 0;
		int realWsCount = 0;
		int virtualClientCount = 0;
		int logoutingCount = 0;
		for (Player p : PlayerManager.getInstance().getAllPlayer().values()) {
			if (p == null) {
				continue;
			}
			totalManaged++;
			if (p.isIslogouting()) {
				logoutingCount++;
			}
			if (p.isOnline() && !p.isIslogouting()) {
				onlineCount++;
				if (p.getGameClient() instanceof VirtualGameClient) {
					virtualClientCount++;
				} else if (p.getGameClient() != null) {
					realWsCount++;
				}
			}
		}
		Map<String, Object> playersSummary = new LinkedHashMap<>();
		playersSummary.put("managedCount", totalManaged);
		playersSummary.put("onlineCount", onlineCount);
		playersSummary.put("realWsClientCount", realWsCount);
		playersSummary.put("virtualClientCount", virtualClientCount);
		playersSummary.put("logoutingCount", logoutingCount);
		snapshot.put("players", playersSummary);

		// 3. 平台组件就绪态与统计
		Map<String, Object> components = new LinkedHashMap<>();
		boolean springReady = SpringContextLoader.getContext() != null;
		boolean processorReady = false;
		if (springReady) {
			try {
				processorReady = ServerContext.getInstance().getProcessor() != null;
			} catch (Throwable t) {
				log.debug("检查Processor状态异常", t);
			}
		}
		components.put("springReady", springReady);
		components.put("vertxReady", VxHolder.vertx != null);
		components.put("processorReady", processorReady);
		components.put("gmActionCount", GmDispatcher.getInstance().getSchemaCatalog(mode).getActions().size());
		try {
			components.put("loadedConfigTableCount", new ConfigQueryService().listTables().size());
		} catch (Throwable t) {
			log.warn("统计已加载配置表数量异常", t);
			components.put("loadedConfigTableCount", 0);
		}
		components.put("acceptanceSuiteCount", ModuleAcceptanceEngine.getInstance().listSuiteSummaries().size());
		components.put("auditBufferedCount", GmAuditLogService.getInstance().bufferedCount());
		components.put("auditFile", GmAuditLogService.getInstance().resolveAuditFilePath().toString());
		snapshot.put("components", components);

		// 4. 非生产 Trace 状态摘要（生产模式保持短路仅展示关闭态）
		if (mode.isProduction()) {
			snapshot.put("trace", Map.of("enabled", false, "productionMuted", true));
		} else {
			snapshot.put("trace", RequestTraceService.getInstance().status());
		}

		return snapshot;
	}

	/**
	 * 重置并开启/关闭进程内性能遥测窗口（仅允许非生产环境调用）。
	 *
	 * @param enabled 是否开启采样统计窗口
	 * @return 重置后的最新快照
	 */
	public Map<String, Object> resetPerfWindow(boolean enabled) {
		PerfSqlInterceptor.ensureInstalledFromSpring();
		TimingMetrics.reset(enabled);
		PerfTelemetry.reset(enabled);
		return buildPerfSnapshot();
	}

	/**
	 * 采集服务端性能与云 DB / Redis 客户端侧遥测快照（支持压测窗口期 I/O 放大系数分析）。
	 *
	 * @return 性能诊断快照 Map
	 */
	@SuppressWarnings("unchecked")
	public Map<String, Object> buildPerfSnapshot() {
		PerfSqlInterceptor.ensureInstalledFromSpring();
		RunMode mode = GmSecurityPolicy.currentRunMode();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("serverId", ServerContext.getInstance().getServerId());
		out.put("runMode", mode.name());
		out.put("capturedAtMs", DateUtil.currentTimeMillis());

		// 1. TimingMetrics 阶段分位快照（REQUEST / MAILBOX_QUEUE / EXECUTION / SQL / CONNECTION / RPC_WAIT / SNAPSHOT 等）
		TimingMetrics.Snapshot tm = TimingMetrics.current().snapshot();
		long windowRequests = 0L;
		List<Map<String, Object>> timingRows = new ArrayList<>();
		for (TimingMetrics.Row r : tm.rows()) {
			if (r.stage() == TimingMetrics.Stage.REQUEST) {
				windowRequests += r.count();
			}
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("stage", r.stage().name());
			row.put("route", r.route().name());
			row.put("outcome", r.outcome().name());
			row.put("count", r.count());
			row.put("dropped", r.dropped());
			row.put("over10ms", r.over10ms());
			row.put("maxMs", round2(r.maxNanos() / 1_000_000.0));
			row.put("p50UpperMicros", r.p50UpperMicros());
			row.put("p95UpperMicros", r.p95UpperMicros());
			row.put("p99UpperMicros", r.p99UpperMicros());
			timingRows.add(row);
		}
		Map<String, Object> tmMap = new LinkedHashMap<>();
		tmMap.put("enabled", tm.enabled());
		tmMap.put("dropped", tm.dropped());
		tmMap.put("failures", tm.failures());
		tmMap.put("rows", timingRows);
		out.put("timingMetrics", tmMap);

		// 2. SQL / Redis / RPC 客户端侧明细统计
		Map<String, Object> ioStats = PerfTelemetry.snapshot(15);
		out.put("ioStats", ioStats);

		// 3. 单请求 I/O 放大系数（云 RDS / 云 Redis 核心诊断指标）
		long sqlCount = extractCount(ioStats.get("sql"));
		long redisCount = extractCount(ioStats.get("redis"));
		long rpcCount = extractCount(ioStats.get("rpc"));
		Map<String, Object> amp = new LinkedHashMap<>();
		amp.put("windowRequests", windowRequests);
		amp.put("sqlCount", sqlCount);
		amp.put("redisCount", redisCount);
		amp.put("rpcCount", rpcCount);
		amp.put("sqlPerRequest", windowRequests > 0 ? round3(sqlCount / (double) windowRequests) : 0.0);
		amp.put("redisPerRequest", windowRequests > 0 ? round3(redisCount / (double) windowRequests) : 0.0);
		amp.put("rpcPerRequest", windowRequests > 0 ? round3(rpcCount / (double) windowRequests) : 0.0);
		out.put("amplification", amp);

		// 4. HikariCP 连接池实时状态
		out.put("hikariPool", collectHikariPoolStats());

		// 5. 虚拟线程实体邮箱队列积压快照
		out.put("mailboxes", collectMailboxStats());

		return out;
	}

	private Map<String, Object> collectHikariPoolStats() {
		try {
			if (SpringContextLoader.getContext() == null) {
				return null;
			}
			var factories = SpringContextLoader.getContext().getBeansOfType(SqlSessionFactory.class, false, false);
			if (factories == null || factories.isEmpty()) {
				return null;
			}
			for (SqlSessionFactory f : factories.values()) {
				if (f.getConfiguration() == null || f.getConfiguration().getEnvironment() == null) {
					continue;
				}
				DataSource ds = f.getConfiguration().getEnvironment().getDataSource();
				HikariDataSource hikari = unwrapHikari(ds);
				if (hikari != null && hikari.getHikariPoolMXBean() != null) {
					HikariPoolMXBean mx = hikari.getHikariPoolMXBean();
					Map<String, Object> m = new LinkedHashMap<>();
					m.put("poolName", hikari.getPoolName());
					m.put("maximumPoolSize", hikari.getMaximumPoolSize());
					m.put("activeConnections", mx.getActiveConnections());
					m.put("idleConnections", mx.getIdleConnections());
					m.put("totalConnections", mx.getTotalConnections());
					m.put("threadsAwaitingConnection", mx.getThreadsAwaitingConnection());
					return m;
				}
			}
		} catch (Throwable t) {
			log.debug("采集 HikariCP 连接池状态异常", t);
		}
		return null;
	}

	private HikariDataSource unwrapHikari(DataSource ds) {
		if (ds == null) {
			return null;
		}
		if (ds instanceof HikariDataSource h) {
			return h;
		}
		try {
			if (ds.isWrapperFor(HikariDataSource.class)) {
				return ds.unwrap(HikariDataSource.class);
			}
		} catch (Throwable ignore) {
		}
		return null;
	}

	private Map<String, Object> collectMailboxStats() {
		try {
			TaskExecutorService exec = TaskExecutorService.getInstance();
			if (exec == null || exec.getMailboxes() == null) {
				return null;
			}
			int active = 0;
			int processingCount = 0;
			long totalQueued = 0L;
			int maxDepth = 0;
			long completed = 0L;
			long failed = 0L;
			long timedOut = 0L;
			long rejected = 0L;
			List<ActorMailbox> nonEmpty = new ArrayList<>();

			for (ActorMailbox mb : exec.getMailboxes().values()) {
				active++;
				if (mb.isProcessing()) {
					processingCount++;
				}
				int q = mb.getQueueSize();
				totalQueued += q;
				if (q > maxDepth) {
					maxDepth = q;
				}
				if (q > 0) {
					nonEmpty.add(mb);
				}
				MailboxStats st = mb.getStats();
				if (st != null) {
					completed += st.completedTasks.get();
					failed += st.failedTasks.get();
					timedOut += st.timeoutTasks.get();
					rejected += st.rejectedTasks.get();
				}
			}

			nonEmpty.sort(Comparator.comparingInt(ActorMailbox::getQueueSize).reversed());
			List<Map<String, Object>> topBacklogged = new ArrayList<>();
			for (int i = 0; i < Math.min(10, nonEmpty.size()); i++) {
				ActorMailbox mb = nonEmpty.get(i);
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("entityId", mb.getEntityId());
				row.put("queueSize", mb.getQueueSize());
				row.put("processing", mb.isProcessing());
				topBacklogged.add(row);
			}

			Map<String, Object> out = new LinkedHashMap<>();
			out.put("activeMailboxes", active);
			out.put("processingMailboxes", processingCount);
			out.put("totalQueuedTasks", totalQueued);
			out.put("maxQueueDepth", maxDepth);
			out.put("totalCompletedTasks", completed);
			out.put("totalFailedTasks", failed);
			out.put("totalTimeoutTasks", timedOut);
			out.put("totalRejectedTasks", rejected);
			out.put("topBacklogged", topBacklogged);
			return out;
		} catch (Throwable t) {
			log.debug("采集实体邮箱队列统计异常", t);
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private static long extractCount(Object section) {
		if (section instanceof Map<?, ?> m) {
			Object c = m.get("count");
			if (c instanceof Number n) {
				return n.longValue();
			}
		}
		return 0L;
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}

	private static double round3(double v) {
		return Math.round(v * 1000.0) / 1000.0;
	}

	private long toMb(long bytes) {
		return Math.max(0L, bytes / (1024L * 1024L));
	}
}
