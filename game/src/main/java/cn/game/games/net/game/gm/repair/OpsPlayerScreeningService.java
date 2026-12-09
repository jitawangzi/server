package cn.game.games.net.game.gm.repair;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.data.mapper.PlayerDataMapper;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.DAO;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringContextLoader;
import io.vertx.core.Future;

/**
 * 两阶段受控全服只读筛查服务：
 * <ul>
 *   <li>阶段 1A：集群多节点在线内存轻量摘要聚合（PointToPoint RPC 虚拟线程并行扇出、超时降级、按 playerId 去重）；</li>
 *   <li>阶段 1B：单主库两步固定物理主键窗口切片游标（严格仅投影 Base_Column_List，绝不读 modules BLOB、绝不暴露 executeSql），
 *       强制单飞互斥锁（进程锁 + Redis 分布式单飞锁，冲突抛 {@link ScreeningConflictException} 映射 HTTP 409）、
 *       windowSize &lt;= 200、页间节流 &gt;= 50ms、扫描上限/命中上限/硬超时/随时取消与分页预览。</li>
 * </ul>
 *
 * @author shuyongqiang
 */
public class OpsPlayerScreeningService {

	private static final Logger log = LoggerFactory.getLogger(OpsPlayerScreeningService.class);

	public static final String REDIS_DB_SINGLE_FLIGHT_LOCK_KEY = "ops:screening:db:lock";
	public static final int HARD_MAX_WINDOW_SIZE = 200;
	public static final long DEFAULT_ONLINE_RPC_TIMEOUT_MS = 5_000L;
	private static final int MAX_RETAINED_SCREENS = 64;
	private static final int DEFAULT_PAGE_LIMIT = 50;
	private static final int HARD_MAX_PAGE_LIMIT = 200;

	private static volatile OpsPlayerScreeningService instance;

	private final AtomicBoolean dbSingleFlightActive = new AtomicBoolean(false);
	private final ConcurrentHashMap<String, ScreeningTask> tasks = new ConcurrentHashMap<>();
	private final ConcurrentLinkedDeque<String> taskOrder = new ConcurrentLinkedDeque<>();

	/**
	 * 单主库筛查单飞互斥冲突异常（HTTP 层映射 409 Conflict）。
	 */
	public static final class ScreeningConflictException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public ScreeningConflictException(String message) {
			super(message);
		}
	}

	/**
	 * 筛查模式。
	 */
	public enum ScreeningMode {
		ONLINE_CLUSTER,
		DB_CURSOR,
		BOTH;

		public static ScreeningMode parse(String raw) {
			if (raw == null || raw.isBlank()) {
				return ONLINE_CLUSTER;
			}
			String upper = raw.trim().toUpperCase(Locale.ROOT);
			return switch (upper) {
			case "ONLINE", "ONLINE_CLUSTER" -> ONLINE_CLUSTER;
			case "DB", "DB_CURSOR" -> DB_CURSOR;
			case "BOTH", "HYBRID", "ALL" -> BOTH;
			default -> throw new IllegalArgumentException("不支持的筛查模式: " + raw + " (允许 ONLINE_CLUSTER / DB_CURSOR / BOTH)");
			};
		}
	}

	/**
	 * 结构化白名单标量筛查条件（严禁任意 SQL）。
	 */
	public static final class ScreeningFilter {
		public String serverId;
		public Integer minLevel;
		public Integer maxLevel;
		public Integer minVipLevel;
		public Integer maxVipLevel;
		public Integer minFightPower;
		public Integer maxFightPower;
		public String createDateFrom;
		public String createDateTo;
		public String loginDateFrom;
		public String loginDateTo;
		public Long offlineTimeFrom;
		public Long offlineTimeTo;
		public Long unionId;
		public String channelId;
		public long startAfterPlayerId;

		public static ScreeningFilter fromMap(Map<String, Object> raw) {
			ScreeningFilter f = new ScreeningFilter();
			if (raw == null || raw.isEmpty()) {
				return f;
			}
			f.serverId = asTrimmedString(raw.get("serverId"));
			f.minLevel = asInteger(raw.get("minLevel"), "minLevel");
			f.maxLevel = asInteger(raw.get("maxLevel"), "maxLevel");
			f.minVipLevel = asInteger(raw.get("minVipLevel"), "minVipLevel");
			f.maxVipLevel = asInteger(raw.get("maxVipLevel"), "maxVipLevel");
			f.minFightPower = asInteger(raw.get("minFightPower"), "minFightPower");
			f.maxFightPower = asInteger(raw.get("maxFightPower"), "maxFightPower");
			f.createDateFrom = asTrimmedString(raw.get("createDateFrom"));
			f.createDateTo = asTrimmedString(raw.get("createDateTo"));
			f.loginDateFrom = asTrimmedString(raw.get("loginDateFrom"));
			f.loginDateTo = asTrimmedString(raw.get("loginDateTo"));
			f.offlineTimeFrom = asLong(raw.get("offlineTimeFrom"), "offlineTimeFrom");
			f.offlineTimeTo = asLong(raw.get("offlineTimeTo"), "offlineTimeTo");
			f.unionId = asLong(raw.get("unionId"), "unionId");
			f.channelId = asTrimmedString(raw.get("channelId"));
			Long startAfter = asLong(raw.get("startAfterPlayerId"), "startAfterPlayerId");
			f.startAfterPlayerId = startAfter != null && startAfter > 0 ? startAfter : 0L;
			validateRanges(f);
			return f;
		}

		private static void validateRanges(ScreeningFilter f) {
			if (f.minLevel != null && f.maxLevel != null && f.minLevel > f.maxLevel) {
				throw new IllegalArgumentException("minLevel 不能大于 maxLevel");
			}
			if (f.minVipLevel != null && f.maxVipLevel != null && f.minVipLevel > f.maxVipLevel) {
				throw new IllegalArgumentException("minVipLevel 不能大于 maxVipLevel");
			}
			if (f.minFightPower != null && f.maxFightPower != null && f.minFightPower > f.maxFightPower) {
				throw new IllegalArgumentException("minFightPower 不能大于 maxFightPower");
			}
			if (f.offlineTimeFrom != null && f.offlineTimeTo != null && f.offlineTimeFrom > f.offlineTimeTo) {
				throw new IllegalArgumentException("offlineTimeFrom 不能大于 offlineTimeTo");
			}
		}

		public Map<String, Object> toMap() {
			Map<String, Object> map = new LinkedHashMap<>();
			if (serverId != null) map.put("serverId", serverId);
			if (minLevel != null) map.put("minLevel", minLevel);
			if (maxLevel != null) map.put("maxLevel", maxLevel);
			if (minVipLevel != null) map.put("minVipLevel", minVipLevel);
			if (maxVipLevel != null) map.put("maxVipLevel", maxVipLevel);
			if (minFightPower != null) map.put("minFightPower", minFightPower);
			if (maxFightPower != null) map.put("maxFightPower", maxFightPower);
			if (createDateFrom != null) map.put("createDateFrom", createDateFrom);
			if (createDateTo != null) map.put("createDateTo", createDateTo);
			if (loginDateFrom != null) map.put("loginDateFrom", loginDateFrom);
			if (loginDateTo != null) map.put("loginDateTo", loginDateTo);
			if (offlineTimeFrom != null) map.put("offlineTimeFrom", offlineTimeFrom);
			if (offlineTimeTo != null) map.put("offlineTimeTo", offlineTimeTo);
			if (unionId != null) map.put("unionId", unionId);
			if (channelId != null) map.put("channelId", channelId);
			if (startAfterPlayerId > 0) map.put("startAfterPlayerId", startAfterPlayerId);
			return map;
		}

		public boolean matches(PlayerData d) {
			if (d == null) {
				return false;
			}
			if (serverId != null && !serverId.equals(d.getServerId())) {
				return false;
			}
			int lv = d.getLevel();
			if (minLevel != null && lv < minLevel) {
				return false;
			}
			if (maxLevel != null && lv > maxLevel) {
				return false;
			}
			int vip = d.getVipLevel();
			if (minVipLevel != null && vip < minVipLevel) {
				return false;
			}
			if (maxVipLevel != null && vip > maxVipLevel) {
				return false;
			}
			int power = d.getFightPower();
			if (minFightPower != null && power < minFightPower) {
				return false;
			}
			if (maxFightPower != null && power > maxFightPower) {
				return false;
			}
			String cd = d.getCreateDate();
			if (createDateFrom != null && (cd == null || cd.compareTo(createDateFrom) < 0)) {
				return false;
			}
			if (createDateTo != null && (cd == null || cd.compareTo(createDateTo) > 0)) {
				return false;
			}
			String ld = d.getLoginDate();
			if (loginDateFrom != null && (ld == null || ld.compareTo(loginDateFrom) < 0)) {
				return false;
			}
			if (loginDateTo != null && (ld == null || ld.compareTo(loginDateTo) > 0)) {
				return false;
			}
			long off = d.getOfflineTime();
			if (offlineTimeFrom != null && off < offlineTimeFrom) {
				return false;
			}
			if (offlineTimeTo != null && off > offlineTimeTo) {
				return false;
			}
			if (unionId != null && d.getUnionId() != unionId) {
				return false;
			}
			if (channelId != null && !channelId.equals(d.getChannelId())) {
				return false;
			}
			return true;
		}
	}

	public static OpsPlayerScreeningService getInstance() {
		OpsPlayerScreeningService current = instance;
		if (current == null) {
			synchronized (OpsPlayerScreeningService.class) {
				current = instance;
				if (current == null) {
					current = new OpsPlayerScreeningService();
					instance = current;
				}
			}
		}
		return current;
	}

	/**
	 * 异步启动一次受控全服只读筛查任务（立返 screenId，实际扫描在独立虚拟线程运行）。
	 * DB 模式强制在提交入口立即抢占单飞锁，冲突时直接抛出 {@link ScreeningConflictException} (HTTP 409)。
	 */
	public Map<String, Object> startScreening(
			ScreeningMode mode,
			ScreeningFilter filter,
			int requestedWindowSize,
			int requestedThrottleMs,
			int requestedMaxScanRows,
			int requestedMaxMatches,
			long requestedTimeoutMs,
			String operator) {

		if (!GmSecurityPolicy.isOpsScreeningEnabled()) {
			throw new IllegalStateException("全服只读筛查开关未启用 (gm.ops.screeningEnabled=false)");
		}
		ScreeningMode effectiveMode = mode != null ? mode : ScreeningMode.ONLINE_CLUSTER;
		ScreeningFilter effectiveFilter = filter != null ? filter : new ScreeningFilter();

		int policyMaxScanRows = GmSecurityPolicy.resolveOpsScreeningMaxScanRows();
		int policyMaxMatches = GmSecurityPolicy.resolveOpsScreeningMaxMatches();
		int policyMinThrottleMs = GmSecurityPolicy.resolveOpsScreeningMinThrottleMs();
		long policyTimeoutMs = GmSecurityPolicy.resolveOpsScreeningTimeoutMs();

		int windowSize = requestedWindowSize > 0
				? Math.min(requestedWindowSize, HARD_MAX_WINDOW_SIZE)
				: HARD_MAX_WINDOW_SIZE;
		int throttleMs = Math.max(requestedThrottleMs, policyMinThrottleMs);
		int maxScanRows = requestedMaxScanRows > 0
				? Math.min(requestedMaxScanRows, policyMaxScanRows)
				: policyMaxScanRows;
		int maxMatches = requestedMaxMatches > 0
				? Math.min(requestedMaxMatches, policyMaxMatches)
				: policyMaxMatches;
		long timeoutMs = requestedTimeoutMs > 0
				? Math.min(requestedTimeoutMs, policyTimeoutMs)
				: policyTimeoutMs;

		boolean needsDb = (effectiveMode == ScreeningMode.DB_CURSOR || effectiveMode == ScreeningMode.BOTH);
		RLock distributedLock = null;
		boolean localLockHeld = false;
		if (needsDb) {
			if (!dbSingleFlightActive.compareAndSet(false, true)) {
				throw new ScreeningConflictException("已有进行中的单主库只读筛查任务，单飞锁拒绝并发扫库，请稍后重试或先取消在途任务");
			}
			localLockHeld = true;
			try {
				distributedLock = tryAcquireDistributedDbLock(timeoutMs + 15_000L);
				if (distributedLock == null && isRedisInitialized()) {
					dbSingleFlightActive.set(false);
					localLockHeld = false;
					throw new ScreeningConflictException("集群中已有其他节点正在执行单主库只读筛查（分布式单飞锁冲突），请稍后重试");
				}
			} catch (ScreeningConflictException sce) {
				throw sce;
			} catch (Throwable t) {
				dbSingleFlightActive.set(false);
				localLockHeld = false;
				throw new ScreeningConflictException("获取单主库筛查分布式单飞锁失败: " + t.getMessage());
			}
		}

		String screenId = "scr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String effectiveOp = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
		ScreeningTask task = new ScreeningTask(
				screenId,
				effectiveMode,
				effectiveFilter,
				windowSize,
				throttleMs,
				maxScanRows,
				maxMatches,
				timeoutMs,
				effectiveOp);
		registerTask(task);

		final RLock finalDistLock = distributedLock;
		final boolean finalNeedsDb = needsDb;
		try {
			Thread worker = Thread.ofVirtual()
					.name("ops-screening-" + screenId)
					.start(() -> runScreeningTask(task, finalNeedsDb, finalDistLock));
			task.workerThread.set(worker);
		} catch (Throwable t) {
			if (localLockHeld) {
				releaseDistributedDbLock(finalDistLock);
				dbSingleFlightActive.set(false);
			}
			task.status = "FAILED";
			task.message = "启动筛查虚拟线程失败: " + t.getMessage();
			task.finishedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
			throw t;
		}
		return task.toPagedSnapshot(0, DEFAULT_PAGE_LIMIT);
	}

	/**
	 * 分页查询筛查任务进度与命中摘要（严禁全量一次性返回大结果集）。
	 */
	public Map<String, Object> getScreeningStatus(String screenId, int offset, int limit) {
		if (screenId == null || screenId.isBlank()) {
			return null;
		}
		ScreeningTask task = tasks.get(screenId.trim());
		if (task == null) {
			return null;
		}
		int safeOffset = Math.max(0, offset);
		int safeLimit = limit > 0 ? Math.min(limit, HARD_MAX_PAGE_LIMIT) : DEFAULT_PAGE_LIMIT;
		return task.toPagedSnapshot(safeOffset, safeLimit);
	}

	/**
	 * 主动取消在途筛查任务（立即置取消位并中断页间休眠）。
	 */
	public Map<String, Object> cancelScreening(String screenId, String operator) {
		if (screenId == null || screenId.isBlank()) {
			return null;
		}
		ScreeningTask task = tasks.get(screenId.trim());
		if (task == null) {
			return null;
		}
		if (task.cancelled.compareAndSet(false, true)) {
			task.cancelledBy = (operator != null && !operator.isBlank()) ? operator.trim() : "system";
			Thread w = task.workerThread.get();
			if (w != null && w.isAlive()) {
				w.interrupt();
			}
			log.info("全服筛查任务收到取消指令 screenId={}, operator={}", screenId, task.cancelledBy);
		}
		return task.toPagedSnapshot(0, DEFAULT_PAGE_LIMIT);
	}

	/**
	 * 从指定筛查任务提取去重保序的命中 playerIds（支持排除勾选剔除的 ID），供批量/万级修数任务直接导入。
	 */
	public List<Long> extractMatchedPlayerIds(String screenId, Collection<Long> excludePlayerIds) {
		if (screenId == null || screenId.isBlank()) {
			return null;
		}
		ScreeningTask task = tasks.get(screenId.trim());
		if (task == null) {
			return null;
		}
		Set<Long> excludeSet = (excludePlayerIds != null && !excludePlayerIds.isEmpty())
				? new HashSet<>(excludePlayerIds)
				: Collections.emptySet();
		List<Long> out = new ArrayList<>();
		synchronized (task.matchedList) {
			for (Map<String, Object> row : task.matchedList) {
				Object pidObj = row.get("playerId");
				if (pidObj instanceof Number n) {
					long pid = n.longValue();
					if (pid > 0 && !excludeSet.contains(pid)) {
						out.add(pid);
					}
				}
			}
		}
		return out;
	}

	/**
	 * 本服在线内存轻量摘要筛查（供 GameServerImpl.screenOnlinePlayers 在虚拟线程直接调用，绝不读 BLOB、绝不写状态）。
	 */
	public String screenLocalOnlinePlayers(String filterJson, String traceId) {
		String serverId = getCurrentServerId();
		Map<String, Object> resp = new LinkedHashMap<>();
		resp.put("serverId", serverId);
		resp.put("traceId", traceId != null ? traceId : "");
		try {
			Map<String, Object> filterMap = parseFilterJson(filterJson);
			ScreeningFilter filter = ScreeningFilter.fromMap(filterMap);
			int maxMatches = GmSecurityPolicy.resolveOpsScreeningMaxMatches();
			if (filterMap.get("maxMatches") instanceof Number n && n.intValue() > 0) {
				maxMatches = Math.min(n.intValue(), maxMatches);
			}
			List<Map<String, Object>> matches = new ArrayList<>();
			int scanned = 0;
			boolean truncated = false;
			for (Player p : getLocalOnlinePlayers()) {
				if (p == null || p.getData() == null) {
					continue;
				}
				scanned++;
				PlayerData d = p.getData();
				if (!filter.matches(d)) {
					continue;
				}
				if (matches.size() >= maxMatches) {
					truncated = true;
					break;
				}
				matches.add(toSummaryMap(d, p.isOnline() && !p.isIslogouting(), "ONLINE_MEMORY"));
			}
			resp.put("ok", true);
			resp.put("scannedRows", scanned);
			resp.put("truncated", truncated);
			resp.put("items", matches);
		} catch (Throwable t) {
			resp.put("ok", false);
			resp.put("error", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
			resp.put("items", Collections.emptyList());
		}
		return JsonUtil.toJsonString(resp);
	}

	public void clearForTest() {
		tasks.clear();
		taskOrder.clear();
		dbSingleFlightActive.set(false);
	}

	private void runScreeningTask(ScreeningTask task, boolean holdsDbLock, RLock distributedLock) {
		task.status = "RUNNING";
		task.startedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(task.timeoutMs);
		try {
			if (task.mode == ScreeningMode.ONLINE_CLUSTER || task.mode == ScreeningMode.BOTH) {
				executeOnlineClusterStage(task, deadlineNs);
			}
			if ((task.mode == ScreeningMode.DB_CURSOR || task.mode == ScreeningMode.BOTH)
					&& !task.cancelled.get()
					&& !task.truncated.get()
					&& !task.timedOut.get()) {
				executeDbCursorStage(task, deadlineNs);
			}

			if (task.cancelled.get()) {
				task.status = "CANCELLED";
				if (task.message == null || task.message.isBlank()) {
					task.message = "筛查任务已手动取消";
				}
			} else if (task.timedOut.get()) {
				task.status = "TIMED_OUT";
				if (task.message == null || task.message.isBlank()) {
					task.message = "筛查任务达到硬超时上限 (" + task.timeoutMs + "ms)，已截断返回已命中结果";
				}
			} else {
				task.status = "COMPLETED";
				if (task.message == null || task.message.isBlank()) {
					task.message = task.truncated.get()
							? "筛查完成（已触发上限截断: " + task.truncateReason + "）"
							: "筛查完成";
				}
			}
		} catch (Throwable t) {
			log.error("全服只读筛查任务执行异常 screenId={}", task.screenId, t);
			task.status = "FAILED";
			task.message = "筛查执行异常: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
		} finally {
			task.finishedAt = DateUtil.nowDateTime().format(DateUtil.formatter);
			if (holdsDbLock) {
				releaseDistributedDbLock(distributedLock);
				dbSingleFlightActive.set(false);
			}
		}
	}

	private void executeOnlineClusterStage(ScreeningTask task, long deadlineNs) {
		String selfServerId = getCurrentServerId();
		List<String> servers = resolveActiveGameServerIds();
		Map<String, Object> filterPayload = new LinkedHashMap<>(task.filter.toMap());
		filterPayload.put("maxMatches", task.maxMatches);
		String filterJson = JsonUtil.toJsonString(filterPayload);

		Map<String, CompletableFuture<Map<String, Object>>> futures = new LinkedHashMap<>();
		for (String sid : servers) {
			boolean local = isLocalServer(sid, selfServerId);
			CompletableFuture<Map<String, Object>> cf = new CompletableFuture<>();
			futures.put(sid, cf);
			Thread.ofVirtual()
					.name("ops-screening-online-" + sid)
					.start(() -> {
						if (local) {
							String json = screenLocalOnlinePlayers(filterJson, task.screenId);
							cf.complete(parseNodeScreeningResult(sid, json));
						} else {
							cf.complete(invokeRemoteOnlineScreening(sid, filterJson, task.screenId));
						}
					});
		}

		for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : futures.entrySet()) {
			String sid = entry.getKey();
			if (task.cancelled.get()) {
				break;
			}
			if (System.nanoTime() >= deadlineNs) {
				task.timedOut.set(true);
				task.truncated.set(true);
				task.truncateReason = "HARD_TIMEOUT";
				break;
			}
			Map<String, Object> nodeRes = entry.getValue().join();
			if (!Boolean.TRUE.equals(nodeRes.get("ok"))) {
				task.failedServers.add(sid + ":" + nodeRes.getOrDefault("error", "unknown"));
				continue;
			}
			Object scannedObj = nodeRes.get("scannedRows");
			if (scannedObj instanceof Number n) {
				task.scannedRows.addAndGet(n.longValue());
			}
			if (Boolean.TRUE.equals(nodeRes.get("truncated"))) {
				task.truncated.set(true);
				if (task.truncateReason.isEmpty()) {
					task.truncateReason = "ONLINE_NODE_MATCH_LIMIT";
				}
			}
			if (nodeRes.get("items") instanceof List<?> list) {
				for (Object itemObj : list) {
					if (itemObj instanceof Map<?, ?> rawMap) {
						Map<String, Object> row = copyStringKeyMap(rawMap);
						if (!addMatchIfUnderLimit(task, row)) {
							task.truncated.set(true);
							task.truncateReason = "MAX_MATCHES";
							break;
						}
					}
				}
			}
		}
	}

	private void executeDbCursorStage(ScreeningTask task, long deadlineNs) {
		long lastId = task.filter.startAfterPlayerId;
		while (true) {
			if (task.cancelled.get()) {
				return;
			}
			if (System.nanoTime() >= deadlineNs) {
				task.timedOut.set(true);
				task.truncated.set(true);
				task.truncateReason = "HARD_TIMEOUT";
				return;
			}
			long alreadyScanned = task.scannedRows.get();
			if (alreadyScanned >= task.maxScanRows) {
				task.truncated.set(true);
				task.truncateReason = "MAX_SCAN_ROWS";
				return;
			}
			if (task.matchedIds.size() >= task.maxMatches) {
				task.truncated.set(true);
				task.truncateReason = "MAX_MATCHES";
				return;
			}

			int remainingScanBudget = (int) Math.min(task.windowSize, task.maxScanRows - alreadyScanned);
			if (remainingScanBudget <= 0) {
				task.truncated.set(true);
				task.truncateReason = "MAX_SCAN_ROWS";
				return;
			}

			// Step 1：主键覆盖索引严格窗口切片（最多读取 remainingScanBudget 条主键）
			List<Long> windowIds = selectNextPlayerIdWindow(lastId, remainingScanBudget);
			if (windowIds == null || windowIds.isEmpty()) {
				return;
			}
			long minId = windowIds.get(0);
			long maxId = windowIds.get(windowIds.size() - 1);
			for (Long id : windowIds) {
				if (id != null) {
					if (id < minId) minId = id;
					if (id > maxId) maxId = id;
				}
			}
			lastId = maxId;
			task.lastCursorPlayerId.set(lastId);
			task.pagesScanned.incrementAndGet();
			long totalScannedNow = task.scannedRows.addAndGet(windowIds.size());

			// Step 2：在固定物理主键窗口 [minId, maxId] 内仅投影 Base_Column_List 并应用白名单标量过滤
			List<PlayerData> matchedRows = selectSummaryByIdWindow(minId, maxId, task.filter);
			if (matchedRows != null) {
				for (PlayerData row : matchedRows) {
					if (row == null) {
						continue;
					}
					if (!addMatchIfUnderLimit(task, toSummaryMap(row, false, "DB_CURSOR"))) {
						task.truncated.set(true);
						task.truncateReason = "MAX_MATCHES";
						return;
					}
				}
			}

			if (windowIds.size() < remainingScanBudget) {
				// 已触达表尾，无需继续
				return;
			}
			if (totalScannedNow >= task.maxScanRows) {
				task.truncated.set(true);
				task.truncateReason = "MAX_SCAN_ROWS";
				return;
			}
			if (task.matchedIds.size() >= task.maxMatches) {
				task.truncated.set(true);
				task.truncateReason = "MAX_MATCHES";
				return;
			}
			if (System.nanoTime() >= deadlineNs) {
				task.timedOut.set(true);
				task.truncated.set(true);
				task.truncateReason = "HARD_TIMEOUT";
				return;
			}

			// 页间硬节流保护单主库 IOPS，可被 cancelScreening 立即 interrupt()
			long remainingTimeMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
			if (remainingTimeMs <= 0) {
				task.timedOut.set(true);
				task.truncated.set(true);
				task.truncateReason = "HARD_TIMEOUT";
				return;
			}
			try {
				sleepPageThrottle(Math.min(task.throttleMs, remainingTimeMs));
			} catch (InterruptedException ie) {
				if (task.cancelled.get()) {
					return;
				}
				Thread.currentThread().interrupt();
				task.cancelled.set(true);
				task.message = "筛查线程被中断";
				return;
			}
		}
	}

	private boolean addMatchIfUnderLimit(ScreeningTask task, Map<String, Object> row) {
		Object pidObj = row.get("playerId");
		if (!(pidObj instanceof Number n)) {
			return true;
		}
		long pid = n.longValue();
		if (pid <= 0) {
			return true;
		}
		synchronized (task.matchedList) {
			if (task.matchedIds.contains(pid)) {
				return true;
			}
			if (task.matchedList.size() >= task.maxMatches) {
				return false;
			}
			task.matchedIds.add(pid);
			task.matchedList.add(row);
			return true;
		}
	}

	private Map<String, Object> invokeRemoteOnlineScreening(String serverId, String filterJson, String traceId) {
		Map<String, Object> fallback = new LinkedHashMap<>();
		fallback.put("serverId", serverId);
		fallback.put("ok", false);
		fallback.put("items", Collections.emptyList());
		try {
			GameServerInterface proxy = getRemoteGameServerProxy(serverId);
			Future<String> fut = proxy.screenOnlinePlayers(filterJson, traceId);
			String json = AsyncUtils.await(fut, getOnlineRpcTimeoutMs(), TimeUnit.MILLISECONDS);
			return parseNodeScreeningResult(serverId, json);
		} catch (Throwable t) {
			boolean timedOut = isTimeoutCause(t);
			fallback.put("error", (timedOut ? "RPC超时: " : "RPC异常: ") + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
			return fallback;
		}
	}

	private Map<String, Object> parseNodeScreeningResult(String serverId, String json) {
		Map<String, Object> res = new LinkedHashMap<>();
		res.put("serverId", serverId);
		if (json == null || json.isBlank()) {
			res.put("ok", false);
			res.put("error", "远端返回空响应");
			res.put("items", Collections.emptyList());
			return res;
		}
		try {
			Map<String, Object> parsed = JsonUtil.parseObject(json, new TypeReference<Map<String, Object>>() {});
			if (parsed == null) {
				res.put("ok", false);
				res.put("error", "响应反序列化为 null");
				res.put("items", Collections.emptyList());
				return res;
			}
			res.putAll(parsed);
			res.put("serverId", serverId);
			return res;
		} catch (Throwable t) {
			res.put("ok", false);
			res.put("error", "解析响应失败: " + t.getMessage());
			res.put("items", Collections.emptyList());
			return res;
		}
	}

	private void registerTask(ScreeningTask task) {
		tasks.put(task.screenId, task);
		taskOrder.addLast(task.screenId);
		int maxChecks = taskOrder.size();
		int checked = 0;
		while (taskOrder.size() > MAX_RETAINED_SCREENS && checked < maxChecks) {
			checked++;
			String oldest = taskOrder.pollFirst();
			if (oldest == null) {
				break;
			}
			if (oldest.equals(task.screenId)) {
				taskOrder.addLast(oldest);
				continue;
			}
			ScreeningTask candidate = tasks.get(oldest);
			if (candidate == null || candidate.isTerminal()) {
				tasks.remove(oldest);
			} else {
				taskOrder.addLast(oldest);
			}
		}
	}

	// ==================== 受保护测试接缝 ====================

	protected List<Long> selectNextPlayerIdWindow(long lastId, int windowSize) {
		if (!isDbAvailable()) {
			throw new IllegalStateException("数据库 Spring 上下文未就绪，无法执行主库切片筛查");
		}
		@SuppressWarnings("unchecked")
		List<Long> ids = (List<Long>) DAO.executeSync(
				PlayerDataMapper.class, "selectNextPlayerIdWindow", lastId, windowSize);
		return ids != null ? ids : Collections.emptyList();
	}

	protected List<PlayerData> selectSummaryByIdWindow(long minId, long maxId, ScreeningFilter f) {
		if (!isDbAvailable()) {
			throw new IllegalStateException("数据库 Spring 上下文未就绪，无法执行主库切片筛查");
		}
		@SuppressWarnings("unchecked")
		List<PlayerData> rows = (List<PlayerData>) DAO.executeSync(
				PlayerDataMapper.class, "selectSummaryByIdWindow",
				minId, maxId,
				f.serverId, f.minLevel, f.maxLevel, f.minVipLevel, f.maxVipLevel,
				f.minFightPower, f.maxFightPower,
				f.createDateFrom, f.createDateTo,
				f.loginDateFrom, f.loginDateTo,
				f.offlineTimeFrom, f.offlineTimeTo,
				f.unionId, f.channelId);
		return rows != null ? rows : Collections.emptyList();
	}

	protected Collection<Player> getLocalOnlinePlayers() {
		return PlayerManager.getInstance().getAllPlayer().values();
	}

	protected String getCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return sid != null ? sid : "";
		} catch (Throwable t) {
			return "";
		}
	}

	protected List<String> resolveActiveGameServerIds() {
		Set<String> snapshot = new LinkedHashSet<>();
		for (int attempt = 0; attempt < 3; attempt++) {
			snapshot.clear();
			try {
				Set<String> raw = ActiveServerListManager.getInstance().getServerSet(ServerType.Game);
				if (raw != null) {
					for (String sid : raw) {
						if (sid != null && !sid.isBlank()) {
							snapshot.add(sid.trim());
						}
					}
				}
				break;
			} catch (ConcurrentModificationException cme) {
				log.warn("读取 ActiveServerListManager Game 活跃节点集并发修改，第 {} 次重试", attempt + 1);
			} catch (Throwable t) {
				break;
			}
		}
		String selfId = getCurrentServerId();
		if (selfId != null && !selfId.isBlank()) {
			snapshot.add(selfId.trim());
		} else if (snapshot.isEmpty()) {
			snapshot.add("local");
		}
		List<String> sorted = new ArrayList<>(snapshot);
		Collections.sort(sorted);
		return sorted;
	}

	protected GameServerInterface getRemoteGameServerProxy(String serverId) {
		return ServerHelper.getGameServerProxy(serverId);
	}

	protected long getOnlineRpcTimeoutMs() {
		return DEFAULT_ONLINE_RPC_TIMEOUT_MS;
	}

	protected boolean isDbAvailable() {
		try {
			return SpringContextLoader.getContext() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	protected boolean isRedisInitialized() {
		try {
			return RedisUtil.getRedis() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	protected RLock tryAcquireDistributedDbLock(long leaseTimeMs) {
		if (!isRedisInitialized()) {
			return null;
		}
		int leaseSec = (int) Math.max(15L, (leaseTimeMs + 999L) / 1000L);
		return LockUtil.tryLockNoWait(leaseSec, REDIS_DB_SINGLE_FLIGHT_LOCK_KEY);
	}

	protected void releaseDistributedDbLock(RLock lock) {
		if (lock == null) {
			return;
		}
		try {
			if (lock.isHeldByCurrentThread()) {
				LockUtil.unlock(lock);
			} else {
				lock.forceUnlock();
			}
		} catch (Throwable t) {
			log.warn("释放单主库筛查分布式单飞锁异常", t);
		}
	}

	protected void sleepPageThrottle(long ms) throws InterruptedException {
		if (ms > 0) {
			Thread.sleep(ms);
		}
	}

	// ==================== 内部工具方法 ====================

	private boolean isLocalServer(String serverId, String currentServerId) {
		if (currentServerId == null || currentServerId.isBlank()) {
			return "local".equals(serverId) || serverId == null || serverId.isBlank();
		}
		return currentServerId.equals(serverId);
	}

	private static boolean isTimeoutCause(Throwable t) {
		Throwable cur = t;
		for (int i = 0; i < 12 && cur != null; i++) {
			if (cur instanceof TimeoutException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	private static Map<String, Object> parseFilterJson(String filterJson) {
		if (filterJson == null || filterJson.isBlank()) {
			return Collections.emptyMap();
		}
		Map<String, Object> parsed = JsonUtil.parseObject(filterJson, new TypeReference<Map<String, Object>>() {});
		return parsed != null ? parsed : Collections.emptyMap();
	}

	private static Map<String, Object> copyStringKeyMap(Map<?, ?> raw) {
		Map<String, Object> copy = new LinkedHashMap<>();
		for (Map.Entry<?, ?> e : raw.entrySet()) {
			if (e.getKey() != null) {
				copy.put(String.valueOf(e.getKey()), e.getValue());
			}
		}
		return copy;
	}

	private static Map<String, Object> toSummaryMap(PlayerData d, boolean online, String source) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("playerId", d.getPlayerId());
		map.put("uid", d.getUid());
		map.put("accountId", d.getAccountId() != null ? d.getAccountId() : "");
		map.put("name", d.getName() != null ? d.getName() : "");
		map.put("serverId", d.getServerId() != null ? d.getServerId() : "");
		map.put("channelId", d.getChannelId() != null ? d.getChannelId() : "");
		map.put("level", d.getLevel());
		map.put("vipLevel", d.getVipLevel());
		map.put("fightPower", d.getFightPower());
		map.put("unionId", d.getUnionId());
		map.put("createDate", d.getCreateDate() != null ? d.getCreateDate() : "");
		map.put("loginDate", d.getLoginDate() != null ? d.getLoginDate() : "");
		map.put("offlineTime", d.getOfflineTime());
		map.put("online", online);
		map.put("source", source);
		return map;
	}

	private static String asTrimmedString(Object raw) {
		if (raw == null) {
			return null;
		}
		String s = String.valueOf(raw).trim();
		return s.isEmpty() ? null : s;
	}

	private static Integer asInteger(Object raw, String field) {
		if (raw == null) {
			return null;
		}
		if (raw instanceof Number n) {
			return n.intValue();
		}
		String s = String.valueOf(raw).trim();
		if (s.isEmpty()) {
			return null;
		}
		try {
			return Integer.parseInt(s);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("筛查参数 " + field + " 必须为整数: " + raw);
		}
	}

	private static Long asLong(Object raw, String field) {
		if (raw == null) {
			return null;
		}
		if (raw instanceof Number n) {
			return n.longValue();
		}
		String s = String.valueOf(raw).trim();
		if (s.isEmpty()) {
			return null;
		}
		try {
			return Long.parseLong(s);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("筛查参数 " + field + " 必须为长整数: " + raw);
		}
	}

	private static final class ScreeningTask {
		final String screenId;
		final ScreeningMode mode;
		final ScreeningFilter filter;
		final int windowSize;
		final int throttleMs;
		final int maxScanRows;
		final int maxMatches;
		final long timeoutMs;
		final String operator;
		final String createdAt;

		final Set<Long> matchedIds = new LinkedHashSet<>();
		final List<Map<String, Object>> matchedList = new ArrayList<>();
		final List<String> failedServers = Collections.synchronizedList(new ArrayList<>());
		final AtomicLong scannedRows = new AtomicLong();
		final AtomicInteger pagesScanned = new AtomicInteger();
		final AtomicLong lastCursorPlayerId = new AtomicLong();
		final AtomicBoolean truncated = new AtomicBoolean(false);
		final AtomicBoolean timedOut = new AtomicBoolean(false);
		final AtomicBoolean cancelled = new AtomicBoolean(false);
		final AtomicReference<Thread> workerThread = new AtomicReference<>();

		volatile String status = "PENDING";
		volatile String truncateReason = "";
		volatile String message = "";
		volatile String startedAt = "";
		volatile String finishedAt = "";
		volatile String cancelledBy = "";

		ScreeningTask(
				String screenId,
				ScreeningMode mode,
				ScreeningFilter filter,
				int windowSize,
				int throttleMs,
				int maxScanRows,
				int maxMatches,
				long timeoutMs,
				String operator) {
			this.screenId = screenId;
			this.mode = mode;
			this.filter = filter;
			this.windowSize = windowSize;
			this.throttleMs = throttleMs;
			this.maxScanRows = maxScanRows;
			this.maxMatches = maxMatches;
			this.timeoutMs = timeoutMs;
			this.operator = operator;
			this.createdAt = DateUtil.nowDateTime().format(DateUtil.formatter);
		}

		boolean isTerminal() {
			String s = this.status;
			return "COMPLETED".equals(s) || "CANCELLED".equals(s) || "TIMED_OUT".equals(s) || "FAILED".equals(s);
		}

		Map<String, Object> toPagedSnapshot(int offset, int limit) {
			List<Map<String, Object>> pageItems;
			int totalMatched;
			synchronized (matchedList) {
				totalMatched = matchedList.size();
				if (offset >= totalMatched) {
					pageItems = Collections.emptyList();
				} else {
					int end = Math.min(totalMatched, offset + limit);
					pageItems = new ArrayList<>(matchedList.subList(offset, end));
				}
			}
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("screenId", screenId);
			snap.put("mode", mode.name());
			snap.put("status", status);
			snap.put("terminal", isTerminal());
			snap.put("operator", operator);
			snap.put("filter", filter.toMap());
			snap.put("windowSize", windowSize);
			snap.put("throttleMs", throttleMs);
			snap.put("maxScanRows", maxScanRows);
			snap.put("maxMatches", maxMatches);
			snap.put("timeoutMs", timeoutMs);
			snap.put("scannedRows", scannedRows.get());
			snap.put("pagesScanned", pagesScanned.get());
			snap.put("lastCursorPlayerId", lastCursorPlayerId.get());
			snap.put("matchedCount", totalMatched);
			snap.put("truncated", truncated.get());
			snap.put("truncateReason", truncateReason);
			snap.put("timedOut", timedOut.get());
			snap.put("cancelled", cancelled.get());
			snap.put("cancelledBy", cancelledBy);
			snap.put("failedServers", new ArrayList<>(failedServers));
			snap.put("message", message);
			snap.put("createdAt", createdAt);
			snap.put("startedAt", startedAt);
			snap.put("finishedAt", finishedAt);
			snap.put("offset", offset);
			snap.put("limit", limit);
			snap.put("totalItems", totalMatched);
			snap.put("items", pageItems);
			return snap;
		}
	}
}
