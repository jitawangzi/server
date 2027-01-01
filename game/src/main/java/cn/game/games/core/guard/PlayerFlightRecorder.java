package cn.game.games.core.guard;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Message;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.net.protocol.IProtocol;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 玩家内存级「最近 32 包飞行记录仪（Per-Player Flight Recorder）」。
 * <p>
 * 对每名驻留在线玩家维护固定 32 槽位环形缓冲区，捕获进入业务 {@code Invoker} 的非敏感协议帧、服务端毫秒时钟及随机抽样序列：
 * <ul>
 *   <li>支持请求中途触发熔断时的「触发帧延迟固化（{@code pendingAnomalyReason}）」，确保引发异常/熔断的当前第 {@code N} 帧 100% 包含在案发现场快照末尾；</li>
 *   <li>自动跳过被 {@code GameClient#needProcess} 去重或限流挡回、未进入业务体的重发包，防止重放时重复执行；</li>
 *   <li>默认排除登录认证、重连凭证、心跳、登出及内部跨服/GM 协议，杜绝敏感凭证落入内存快照，并使用 {@code getSerializedSize()} 预判阻断超限大包整块分配；</li>
 *   <li>对活跃玩家缓冲池提供离线实例回收与最老时间戳淘汰，对异常固化池采用单锁有界时间戳淘汰，零泄漏零竞态。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class PlayerFlightRecorder {

	private static final Logger log = LoggerFactory.getLogger(PlayerFlightRecorder.class);

	/** 每名活跃玩家固定保留的最近请求帧槽位数 */
	public static final int RING_CAPACITY = 32;
	/** 单帧捕获的最大请求 Protobuf 字节上限，超出时直接免分配标记截断防大包冲击内存 */
	public static final int MAX_FRAME_PAYLOAD_BYTES = 2048;
	/** 同时驻留内存的最大活跃玩家环形缓冲上限 */
	public static final int MAX_ACTIVE_PLAYER_BUFFERS = 20_000;
	/** 进程内保留的最近异常/熔断固化现场上限 */
	public static final int MAX_PRESERVED_ANOMALY_DUMPS = 256;
	/** 活跃缓冲池满载时单次批量回收目标数 */
	private static final int EVICT_BATCH_TARGET = 256;
	/** 活跃缓冲池满载全表清扫最小冷却间隔（毫秒） */
	private static final long EVICT_SWEEP_COOLDOWN_NS = 1_000_000_000L;

	/** 明确排除在飞行记录之外的生命周期与含敏感认证凭证协议集合 */
	private static final Set<Integer> EXCLUDED_OR_SENSITIVE_MSG_IDS = Set.of(
			PbProtocol.PlayerHeartbeatRequest_01000005,
			PbProtocol.PlayerLoginRequest_01000001,
			PbProtocol.PlayerReconnecRequest_01000065,
			PbProtocol.PlayerLogoutRequest_01000003);

	private static final byte[] EMPTY_BYTES = new byte[0];
	private static final int[] EMPTY_INTS = new int[0];
	private static final double[] EMPTY_DOUBLES = new double[0];
	private static final long[] EMPTY_LONGS = new long[0];

	private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
	private static final AtomicBoolean ENABLED = new AtomicBoolean(
			!"false".equalsIgnoreCase(System.getProperty("game.flight.recorder.enabled", "true")));
	private static final ConcurrentHashMap<Long, PlayerRingBuffer> ACTIVE_BUFFERS = new ConcurrentHashMap<>();
	private static final AtomicLong LAST_BUFFER_SWEEP_NS = new AtomicLong(Long.MIN_VALUE);
	private static final ConcurrentHashMap<Long, AnomalyFlightDump> ANOMALY_DUMPS_BY_PLAYER = new ConcurrentHashMap<>();
	private static final Object ANOMALY_DUMP_LOCK = new Object();
	private static final ThreadLocal<RecordingScope> ACTIVE_SCOPE = new ThreadLocal<>();
	private static final ThreadLocal<java.util.ArrayDeque<Throwable[]>> REPLAY_OBSERVATION_STACK = new ThreadLocal<>();

	private PlayerFlightRecorder() {
	}

	/**
	 * 单条业务请求的确定性飞行记录帧。
	 *
	 * @param frameOrder 玩家会话内单调递增帧序号（从 1 开始）
	 * @param msgId 协议消息 ID
	 * @param clientSeq 客户端请求序号
	 * @param requestBytes 原始请求 Protobuf 字节数组（超限时为空数组并置 {@code payloadTruncated=true}）
	 * @param payloadTruncated 请求载荷是否因超过 {@link #MAX_FRAME_PAYLOAD_BYTES} 被截断
	 * @param serverTimestampMs 请求进入分发器时的服务端时间戳（毫秒）
	 * @param rngInts 本次请求期间 {@link Rnd} 产生的整型随机序列
	 * @param rngDoubles 本次请求期间 {@link Rnd} 产生的浮点随机序列
	 * @param rngLongs 本次请求期间 {@link Rnd} 产生的 64 位长整型随机序列
	 * @param rngTruncated 本次请求随机采样数量是否超过 {@link Rnd#MAX_TAP_SAMPLES} 发生截断
	 * @param invokerEntered 本次请求是否实际通过去重与前置门禁进入业务 {@code Invoker}
	 * @param responseErrorCode 最终返回错误码（0 表示成功）
	 * @param exceptionType 捕获到的异常简单类名（正常完成时为 null）
	 */
	public record FlightFrame(
			long frameOrder,
			int msgId,
			int clientSeq,
			byte[] requestBytes,
			boolean payloadTruncated,
			long serverTimestampMs,
			int[] rngInts,
			double[] rngDoubles,
			long[] rngLongs,
			boolean rngTruncated,
			boolean invokerEntered,
			int responseErrorCode,
			String exceptionType) {
	}

	/**
	 * 玩家主表关键标量基准字段快照（独立于 {@code modules} CBOR 字节之外的等级、跨天刷新锚点与区服信息）。
	 *
	 * @param level 玩家等级
	 * @param exp 当前经验
	 * @param vipExpTotal 累计 VIP 经验
	 * @param refreshDay 自然日刷新标记
	 * @param refreshFiveDay 凌晨 5 点业务日刷新标记
	 * @param refreshWeek 自然周刷新标记
	 * @param refreshMonth 自然月刷新标记
	 * @param serverId 逻辑区服 ID
	 */
	public record PlayerScalarBaseline(
			int level,
			int exp,
			int vipExpTotal,
			int refreshDay,
			int refreshFiveDay,
			int refreshWeek,
			int refreshMonth,
			String serverId) {
	}

	/**
	 * 发生未知异常或资产熔断时自动固化的玩家案发现场快照。
	 *
	 * @param playerId 玩家 ID
	 * @param dumpedAtMs 固化时间戳（毫秒）
	 * @param triggerReason 触发固化的异常或熔断原因描述
	 * @param playerBaseline 固化时刻捕获的玩家关键标量基准字段（可为 null）
	 * @param frames 触发时刻最近最多 32 条请求轨迹帧（含触发帧本身，按时间正序排列）
	 */
	public record AnomalyFlightDump(
			long playerId,
			long dumpedAtMs,
			String triggerReason,
			PlayerScalarBaseline playerBaseline,
			List<FlightFrame> frames) {
	}

	/**
	 * 可跨环境导出的自包含确定性重放包（可选玩家标量快照 + 基准 CBOR 模块快照 + 按序排列的协议轨迹帧）。
	 *
	 * @param schemaVersion 导出格式版本号
	 * @param playerId 原始玩家 ID
	 * @param exportedAtMs 导出时间戳
	 * @param triggerReason 导出原因描述
	 * @param playerBaseline 重放起点玩家标量字段快照（可为 null）
	 * @param baseCborModules 重放起点玩家模块 CBOR+Snappy 压缩快照（可为 null）
	 * @param frames 待按序重放的请求帧列表
	 */
	public record FlightBundle(
			String schemaVersion,
			long playerId,
			long exportedAtMs,
			String triggerReason,
			PlayerScalarBaseline playerBaseline,
			byte[] baseCborModules,
			List<FlightFrame> frames) {
	}

	/**
	 * 单次最外层请求飞行录制句柄（支持栈式恢复以防御极端嵌套调用）。
	 */
	public static final class RecordingScope {
		private final RecordingScope previous;
		private final long playerId;
		private final int msgId;
		private final int clientSeq;
		private Object deferredRawProtocolData;
		private byte[] requestBytes;
		private boolean truncated;
		private boolean payloadCaptured;
		private final long entryTimestampMs;
		private final Rnd.TapSession rndTap;
		private int outboundErrorCode;
		private boolean invokerEntered;
		private String pendingAnomalyReason;

		private RecordingScope(
				RecordingScope previous,
				long playerId,
				int msgId,
				int clientSeq,
				Object deferredRawProtocolData,
				long entryTimestampMs,
				Rnd.TapSession rndTap) {
			this.previous = previous;
			this.playerId = playerId;
			this.msgId = msgId;
			this.clientSeq = clientSeq;
			this.deferredRawProtocolData = deferredRawProtocolData;
			this.requestBytes = EMPTY_BYTES;
			this.entryTimestampMs = entryTimestampMs;
			this.rndTap = rndTap;
		}

		private void capturePayloadIfNeeded() {
			if (payloadCaptured) {
				return;
			}
			payloadCaptured = true;
			Object data = deferredRawProtocolData;
			deferredRawProtocolData = null;
			if (data instanceof Message msg) {
				int serializedSize = msg.getSerializedSize();
				if (serializedSize > MAX_FRAME_PAYLOAD_BYTES) {
					truncated = true;
				} else if (serializedSize > 0) {
					requestBytes = msg.toByteArray();
				}
			} else if (data instanceof byte[] bytes) {
				if (bytes.length > MAX_FRAME_PAYLOAD_BYTES) {
					truncated = true;
				} else if (bytes.length > 0) {
					requestBytes = bytes.clone();
				}
			}
		}
	}

	private static final class PlayerRingBuffer {
		private final FlightFrame[] slots = new FlightFrame[RING_CAPACITY];
		private final AtomicLong seqGen = new AtomicLong(0L);
		private volatile long lastTouchedMs;
		private int head = 0;
		private int count = 0;

		private PlayerRingBuffer(long nowMs) {
			this.lastTouchedMs = nowMs;
		}

		private synchronized FlightFrame append(
				int msgId,
				int clientSeq,
				byte[] requestBytes,
				boolean truncated,
				long timestampMs,
				Rnd.TapSnapshot rngSnap,
				boolean invokerEntered,
				int errorCode,
				String exceptionType) {
			this.lastTouchedMs = timestampMs;
			long order = seqGen.incrementAndGet();
			FlightFrame frame = new FlightFrame(
					order,
					msgId,
					clientSeq,
					requestBytes != null ? requestBytes : EMPTY_BYTES,
					truncated,
					timestampMs,
					rngSnap != null ? rngSnap.ints() : EMPTY_INTS,
					rngSnap != null ? rngSnap.doubles() : EMPTY_DOUBLES,
					rngSnap != null ? rngSnap.longs() : EMPTY_LONGS,
					rngSnap != null && rngSnap.truncated(),
					invokerEntered,
					errorCode,
					exceptionType);
			slots[head] = frame;
			head = (head + 1) & (RING_CAPACITY - 1);
			if (count < RING_CAPACITY) {
				count++;
			}
			return frame;
		}

		private synchronized List<FlightFrame> snapshotOrdered() {
			if (count == 0) {
				return List.of();
			}
			List<FlightFrame> result = new ArrayList<>(count);
			int start = (count == RING_CAPACITY) ? head : 0;
			for (int i = 0; i < count; i++) {
				int idx = (start + i) & (RING_CAPACITY - 1);
				FlightFrame f = slots[idx];
				if (f != null) {
					result.add(f);
				}
			}
			return Collections.unmodifiableList(result);
		}
	}

	public static boolean isEnabled() {
		return ENABLED.get();
	}

	public static void setEnabled(boolean enabled) {
		ENABLED.set(enabled);
	}

	public static int getActiveBufferCount() {
		return ACTIVE_BUFFERS.size();
	}

	public static int getPreservedAnomalyDumpCount() {
		return ANOMALY_DUMPS_BY_PLAYER.size();
	}

	/**
	 * 判断协议是否属于需要排除录制的生命周期、内部管理或含敏感凭证协议。
	 *
	 * @param msgId 协议号
	 * @return true 表示应排除在飞行记录之外
	 */
	public static boolean isSensitiveOrExcludedProtocol(int msgId) {
		if (msgId == 0 || EXCLUDED_OR_SENSITIVE_MSG_IDS.contains(msgId)) {
			return true;
		}
		int moduleId = (msgId >>> 24) & 0xFF;
		// 0x7d=ServerHandler 跨服与支付内部通知，0x77=GM 指令，0x6f=测试协议
		return moduleId == 0x7d || moduleId == 0x77 || moduleId == 0x6f;
	}

	/**
	 * 从玩家实体提取轻量标量基准字段快照。
	 *
	 * @param player 玩家对象（可为 null）
	 * @return 标量基准快照；玩家或 PlayerData 为空时返回 null
	 */
	public static PlayerScalarBaseline capturePlayerBaseline(Player player) {
		if (player == null || player.getData() == null) {
			return null;
		}
		PlayerData d = player.getData();
		return new PlayerScalarBaseline(
				d.getLevel(),
				d.getExp(),
				d.getVipExpTotal(),
				d.getRefreshDay(),
				d.getRefreshFiveDay(),
				d.getRefreshWeek(),
				d.getRefreshMonth(),
				d.getServerId());
	}

	/**
	 * 在最外层业务请求进入分发器时开启单次飞行录制（仅对已驻留在线玩家与非敏感业务协议生效）。
	 *
	 * @param playerId 归属玩家 ID
	 * @param protocol 入站请求协议
	 * @param outermostDispatch 是否处于全局最外层协议分发
	 * @return 录制句柄；无需记录时返回 null
	 */
	public static RecordingScope beginRequest(long playerId, IProtocol<?> protocol, boolean outermostDispatch) {
		return beginRequest(playerId, PlayerManager.getInstance().getPlayer(playerId), protocol, outermostDispatch);
	}

	/**
	 * 在最外层业务请求进入分发器时开启单次飞行录制（支持传入已解析的权威玩家实例，兼容注入型 Handler 单测）。
	 *
	 * @param playerId 归属玩家 ID
	 * @param resolvedPlayer 当前权威玩家对象（为 null 时表示玩家未驻留，跳过录制防非驻留 ID 泄漏）
	 * @param protocol 入站请求协议
	 * @param outermostDispatch 是否处于全局最外层协议分发
	 * @return 录制句柄；无需记录时返回 null
	 */
	public static RecordingScope beginRequest(
			long playerId,
			Player resolvedPlayer,
			IProtocol<?> protocol,
			boolean outermostDispatch) {
		if (!outermostDispatch || !ENABLED.get() || playerId <= 0L || resolvedPlayer == null || protocol == null) {
			return null;
		}
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == RunMode.PRESSURE) {
			return null;
		}
		int msgId = protocol.getMsgID();
		if (isSensitiveOrExcludedProtocol(msgId)) {
			return null;
		}
		long entryMs = DateUtil.currentTimeMillis();
		if (!ACTIVE_BUFFERS.containsKey(playerId) && ACTIVE_BUFFERS.size() >= MAX_ACTIVE_PLAYER_BUFFERS) {
			evictOfflineOrOldestActiveBuffersBatch(entryMs);
			if (ACTIVE_BUFFERS.size() >= MAX_ACTIVE_PLAYER_BUFFERS) {
				return null;
			}
		}

		// 延迟到 beforeInvokerInvoke 确认通过去重与前置门禁后再执行 msg.toByteArray()，避免被去重/拒收包浪费热路径序列化开销
		Rnd.TapSession tap = Rnd.beginThreadTap();
		RecordingScope prev = ACTIVE_SCOPE.get();
		RecordingScope scope = new RecordingScope(prev, playerId, msgId, protocol.getSeq(), protocol.getData(), entryMs, tap);
		ACTIVE_SCOPE.set(scope);
		return scope;
	}

	private static void evictOfflineOrOldestActiveBuffersBatch(long nowMs) {
		long nowNs = System.nanoTime();
		long lastSweep = LAST_BUFFER_SWEEP_NS.get();
		if (lastSweep != Long.MIN_VALUE && (nowNs - lastSweep) < EVICT_SWEEP_COOLDOWN_NS) {
			return;
		}
		if (!LAST_BUFFER_SWEEP_NS.compareAndSet(lastSweep, nowNs)) {
			return;
		}
		int evicted = 0;
		for (Map.Entry<Long, PlayerRingBuffer> entry : ACTIVE_BUFFERS.entrySet()) {
			Long pid = entry.getKey();
			PlayerRingBuffer buf = entry.getValue();
			if (pid == null || buf == null) {
				continue;
			}
			if (PlayerManager.getInstance().getPlayer(pid) == null) {
				if (ACTIVE_BUFFERS.remove(pid, buf)) {
					evicted++;
				}
			}
		}
		if (evicted >= EVICT_BATCH_TARGET && ACTIVE_BUFFERS.size() < MAX_ACTIVE_PLAYER_BUFFERS) {
			return;
		}
		int limit = Math.min(EVICT_BATCH_TARGET, Math.max(1, ACTIVE_BUFFERS.size()));
		long[] oldestTimes = new long[limit];
		long[] oldestPids = new long[limit];
		int filled = 0;
		long worstInTop = Long.MIN_VALUE;
		int worstIdx = 0;
		for (Map.Entry<Long, PlayerRingBuffer> entry : ACTIVE_BUFFERS.entrySet()) {
			Long pid = entry.getKey();
			PlayerRingBuffer buf = entry.getValue();
			if (pid == null || buf == null) {
				continue;
			}
			long touched = buf.lastTouchedMs;
			if (filled < limit) {
				oldestTimes[filled] = touched;
				oldestPids[filled] = pid;
				if (touched > worstInTop) {
					worstInTop = touched;
					worstIdx = filled;
				}
				filled++;
			} else if (touched < worstInTop) {
				oldestTimes[worstIdx] = touched;
				oldestPids[worstIdx] = pid;
				worstInTop = oldestTimes[0];
				worstIdx = 0;
				for (int i = 1; i < limit; i++) {
					if (oldestTimes[i] > worstInTop) {
						worstInTop = oldestTimes[i];
						worstIdx = i;
					}
				}
			}
		}
		for (int i = 0; i < filled; i++) {
			ACTIVE_BUFFERS.remove(oldestPids[i]);
		}
	}

	/**
	 * 标记当前请求已实际通过 {@code GameClient#needProcess} 去重与 {@code checkExt} 前置门禁进入业务 {@code Invoker}，
	 * 并在此刻按需完成请求载荷字节捕获（被去重/前置拦截的包零序列化开销）。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void markInvokerEntered(long playerId) {
		RecordingScope scope = ACTIVE_SCOPE.get();
		if (scope != null && scope.playerId == playerId) {
			scope.invokerEntered = true;
			scope.capturePayloadIfNeeded();
		}
	}

	/**
	 * 记录业务处理器直接通过 {@code GameClient#sendProtocol} 下发的非零错误码。
	 *
	 * @param playerId 玩家 ID
	 * @param errorCode 出站错误码
	 */
	public static void recordOutboundErrorCode(long playerId, int errorCode) {
		if (errorCode == 0) {
			return;
		}
		RecordingScope scope = ACTIVE_SCOPE.get();
		if (scope != null && scope.playerId == playerId) {
			scope.outboundErrorCode = errorCode;
		}
	}

	public static void beginReplayFrameObservation() {
		java.util.ArrayDeque<Throwable[]> stack = REPLAY_OBSERVATION_STACK.get();
		if (stack == null) {
			stack = new java.util.ArrayDeque<>(4);
			REPLAY_OBSERVATION_STACK.set(stack);
		}
		stack.push(new Throwable[1]);
	}

	public static void recordObservedDispatchFailure(Throwable failure) {
		if (failure == null) {
			return;
		}
		java.util.ArrayDeque<Throwable[]> stack = REPLAY_OBSERVATION_STACK.get();
		if (stack != null && !stack.isEmpty()) {
			Throwable[] top = stack.peek();
			if (top[0] == null) {
				top[0] = failure;
			}
		}
	}

	public static Throwable endReplayFrameObservation() {
		java.util.ArrayDeque<Throwable[]> stack = REPLAY_OBSERVATION_STACK.get();
		if (stack == null || stack.isEmpty()) {
			REPLAY_OBSERVATION_STACK.remove();
			return null;
		}
		Throwable[] frame = stack.pop();
		if (stack.isEmpty()) {
			REPLAY_OBSERVATION_STACK.remove();
		}
		return frame[0];
	}

	/**
	 * 在最外层请求结束时收口随机采样、过滤未进业务的去重包、追加有效业务帧并完成任何挂起的触发帧现场固化。
	 *
	 * @param scope 入口返回的录制句柄，为 null 时安全忽略
	 * @param errorCode 出站业务错误码
	 * @param thrown 请求捕获到的异常（正常完成时为 null）
	 */
	public static void finishRequest(RecordingScope scope, int errorCode, Throwable thrown) {
		if (scope == null) {
			return;
		}
		try {
			Rnd.TapSnapshot rngSnap = Rnd.endThreadTap(scope.rndTap);
			// 被 needProcess 去重或前置门禁挡回且无未知崩溃/挂起熔断的请求不写入环形缓冲，防止重放时误执行重发包
			if (!scope.invokerEntered && thrown == null && scope.pendingAnomalyReason == null) {
				scope.deferredRawProtocolData = null;
				return;
			}
			scope.capturePayloadIfNeeded();
			int effectiveErr = errorCode != 0 ? errorCode : scope.outboundErrorCode;
			String exName = thrown != null ? thrown.getClass().getSimpleName() : null;
			PlayerRingBuffer ring = ACTIVE_BUFFERS.get(scope.playerId);
			if (ring == null) {
				if (ACTIVE_BUFFERS.size() >= MAX_ACTIVE_PLAYER_BUFFERS) {
					evictOfflineOrOldestActiveBuffersBatch(scope.entryTimestampMs);
				}
				if (ACTIVE_BUFFERS.size() >= MAX_ACTIVE_PLAYER_BUFFERS && scope.pendingAnomalyReason == null && thrown == null) {
					return;
				}
				ring = ACTIVE_BUFFERS.computeIfAbsent(
						scope.playerId, k -> new PlayerRingBuffer(scope.entryTimestampMs));
			}
			ring.append(
					scope.msgId,
					scope.clientSeq,
					scope.requestBytes,
					scope.truncated,
					scope.entryTimestampMs,
					rngSnap,
					scope.invokerEntered,
					effectiveErr,
					exName);
			if (scope.pendingAnomalyReason != null) {
				commitAnomalySnapshotNow(scope.playerId, scope.pendingAnomalyReason);
			}
		} finally {
			if (ACTIVE_SCOPE.get() == scope) {
				if (scope.previous == null) {
					ACTIVE_SCOPE.remove();
				} else {
					ACTIVE_SCOPE.set(scope.previous);
				}
			}
		}
	}

	/** 单次原子采集的飞行帧快照及其精确来源标识（消除多次读取 ACTIVE_BUFFERS / ANOMALY_DUMPS 的竞态与误导元数据）。 */
	public record RecentFramesSnapshot(
			List<FlightFrame> frames,
			boolean fromPreservedAnomalyDump,
			AnomalyFlightDump preservedDump) {
	}

	public static RecentFramesSnapshot snapshotRecentFrames(long playerId) {
		AnomalyFlightDump dump = ANOMALY_DUMPS_BY_PLAYER.get(playerId);
		PlayerRingBuffer ring = ACTIVE_BUFFERS.get(playerId);
		if (ring == null) {
			return new RecentFramesSnapshot(
					dump != null && dump.frames() != null ? dump.frames() : List.of(),
					dump != null,
					dump);
		}
		return new RecentFramesSnapshot(ring.snapshotOrdered(), false, dump);
	}

	public static List<FlightFrame> getRecentFrames(long playerId) {
		return snapshotRecentFrames(playerId).frames();
	}

	/**
	 * 固化指定玩家最近 32 包飞行轨迹现场。
	 * 若当前线程正处于该玩家的活跃请求录制作用域内（例如在 {@code PlayerHelper#addResources} 中途触发资产熔断），
	 * 自动挂载 {@code pendingAnomalyReason} 交由 {@link #finishRequest} 在当前触发帧入环后立即补齐完整固化，绝不漏掉触发帧本身。
	 *
	 * @param playerId 玩家 ID
	 * @param triggerReason 异常或熔断原因标识
	 * @return 当前已固化的现场快照（若处于首包中途挂起态，在请求收尾 {@link #finishRequest} 后即可通过 {@link #getPreservedAnomalySnapshot} 读取含首包的完整快照）
	 */
	public static AnomalyFlightDump preserveAnomalySnapshot(long playerId, String triggerReason) {
		if (playerId <= 0L) {
			return null;
		}
		String reason = (triggerReason == null || triggerReason.isBlank()) ? "UNKNOWN_ANOMALY" : triggerReason;
		RecordingScope active = ACTIVE_SCOPE.get();
		if (active != null && active.playerId == playerId) {
			active.pendingAnomalyReason = reason;
		}
		return commitAnomalySnapshotNow(playerId, reason);
	}

	private static AnomalyFlightDump commitAnomalySnapshotNow(long playerId, String reason) {
		PlayerRingBuffer ring = ACTIVE_BUFFERS.get(playerId);
		List<FlightFrame> frames = ring != null ? ring.snapshotOrdered() : List.of();
		if (frames.isEmpty()) {
			return ANOMALY_DUMPS_BY_PLAYER.get(playerId);
		}
		PlayerScalarBaseline baseline = capturePlayerBaseline(PlayerManager.getInstance().getPlayer(playerId));
		AnomalyFlightDump dump = new AnomalyFlightDump(playerId, DateUtil.currentTimeMillis(), reason, baseline, frames);
		synchronized (ANOMALY_DUMP_LOCK) {
			ANOMALY_DUMPS_BY_PLAYER.put(playerId, dump);
			while (ANOMALY_DUMPS_BY_PLAYER.size() > MAX_PRESERVED_ANOMALY_DUMPS) {
				Long oldestKey = null;
				long oldestTime = Long.MAX_VALUE;
				for (Map.Entry<Long, AnomalyFlightDump> entry : ANOMALY_DUMPS_BY_PLAYER.entrySet()) {
					if (Objects.equals(entry.getKey(), playerId)) {
						continue;
					}
					AnomalyFlightDump candidate = entry.getValue();
					if (candidate != null && candidate.dumpedAtMs() < oldestTime) {
						oldestTime = candidate.dumpedAtMs();
						oldestKey = entry.getKey();
					}
				}
				if (oldestKey == null) {
					break;
				}
				ANOMALY_DUMPS_BY_PLAYER.remove(oldestKey);
			}
		}
		return dump;
	}

	public static AnomalyFlightDump getPreservedAnomalySnapshot(long playerId) {
		return ANOMALY_DUMPS_BY_PLAYER.get(playerId);
	}

	public static void removeActiveBuffer(long playerId) {
		ACTIVE_BUFFERS.remove(playerId);
	}

	public static void clearAllForPlayer(long playerId) {
		ACTIVE_BUFFERS.remove(playerId);
		synchronized (ANOMALY_DUMP_LOCK) {
			ANOMALY_DUMPS_BY_PLAYER.remove(playerId);
		}
	}

	public static String exportBundleJson(long playerId, String triggerReason, byte[] baseCborModules) {
		Player online = PlayerManager.getInstance().getPlayer(playerId);
		PlayerScalarBaseline baseline = capturePlayerBaseline(online);
		if (baseline == null) {
			AnomalyFlightDump preserved = ANOMALY_DUMPS_BY_PLAYER.get(playerId);
			if (preserved != null) {
				baseline = preserved.playerBaseline();
			}
		}
		return exportBundleJson(playerId, triggerReason, baseline, baseCborModules);
	}

	public static String exportBundleJson(
			long playerId,
			String triggerReason,
			PlayerScalarBaseline playerBaseline,
			byte[] baseCborModules) {
		return exportBundleJsonFromFrames(playerId, triggerReason, playerBaseline, baseCborModules, getRecentFrames(playerId));
	}

	public static String exportBundleJsonFromFrames(
			long playerId,
			String triggerReason,
			PlayerScalarBaseline playerBaseline,
			byte[] baseCborModules,
			List<FlightFrame> frames) {
		PlayerScalarBaseline effectiveBaseline = playerBaseline;
		if (effectiveBaseline == null) {
			Player online = PlayerManager.getInstance().getPlayer(playerId);
			effectiveBaseline = capturePlayerBaseline(online);
			if (effectiveBaseline == null) {
				AnomalyFlightDump preserved = ANOMALY_DUMPS_BY_PLAYER.get(playerId);
				if (preserved != null) {
					effectiveBaseline = preserved.playerBaseline();
				}
			}
		}
		FlightBundle bundle = new FlightBundle(
				"1.1",
				playerId,
				DateUtil.currentTimeMillis(),
				triggerReason != null ? triggerReason : "MANUAL_EXPORT",
				effectiveBaseline,
				baseCborModules != null ? baseCborModules.clone() : null,
				frames != null ? frames : List.of());
		try {
			return JSON_MAPPER.writeValueAsString(bundle);
		} catch (IOException e) {
			log.warn("序列化玩家飞行记录重放包失败 playerId={}", playerId, e);
			throw new IllegalStateException("序列化玩家飞行记录重放包失败 playerId=" + playerId, e);
		}
	}

	public static FlightBundle importBundleJson(String json) {
		Objects.requireNonNull(json, "flight bundle json must not be null");
		try {
			return JSON_MAPPER.readValue(json, FlightBundle.class);
		} catch (IOException e) {
			log.warn("反序列化玩家飞行记录重放包失败", e);
			throw new IllegalArgumentException("无效的玩家飞行记录重放包 JSON", e);
		}
	}
}