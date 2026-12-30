package cn.game.games.core.guard;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Message;

import cn.game.core.net.protocol.IProtocol;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 玩家内存级「最近 32 包飞行记录仪（Per-Player Flight Recorder）」。
 * <p>
 * 为实现线上黑盒运行期出现未知异常、资产熔断或玩家报障时“无需人工看日志猜分支，由 AI 一键导出轨迹并在本地 1 秒确定性重放转 RED 用例”，
 * 对每个活跃玩家维护固定 32 槽位的环形缓冲区（单玩家内存开销约 2~4 KB）：
 * <ul>
 *   <li>记录最近 32 条非心跳业务请求的协议号、客户端序号、原始 Protobuf 字节载荷、入口服务端毫秒时间戳、本次请求消耗的随机样本序列、出站错误码与异常类名；</li>
 *   <li>当线上发生未知运行时异常或纳米级资产熔断时，自动将当前 32 包现场固化到有界异常快照池（{@link #preserveAnomalySnapshot}），即使玩家随后下线或被安全驱逐亦不丢失案发现场；</li>
 *   <li>支持连同玩家基准 CBOR 模块快照一键序列化为自包含 JSON（{@link #exportBundleJson}），直接喂给测试侧 {@code FlightRecordReplayHarness} 精确重放。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public final class PlayerFlightRecorder {

	private static final Logger log = LoggerFactory.getLogger(PlayerFlightRecorder.class);

	/** 每名活跃玩家固定保留的最近请求帧槽位数 */
	public static final int RING_CAPACITY = 32;
	/** 单帧捕获的最大请求 Protobuf 字节上限，超出时截断标记防大包撑爆内存 */
	public static final int MAX_FRAME_PAYLOAD_BYTES = 2048;
	/** 同时驻留内存的最大活跃玩家环形缓冲上限，防止异常未清理连接导致无界增长 */
	public static final int MAX_ACTIVE_PLAYER_BUFFERS = 20_000;
	/** 进程内保留的最近异常/熔断固化现场上限 */
	public static final int MAX_PRESERVED_ANOMALY_DUMPS = 256;

	private static final byte[] EMPTY_BYTES = new byte[0];
	private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
	private static final AtomicBoolean ENABLED = new AtomicBoolean(
			!"false".equalsIgnoreCase(System.getProperty("game.flight.recorder.enabled", "true")));
	private static final ConcurrentHashMap<Long, PlayerRingBuffer> ACTIVE_BUFFERS = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Long, AnomalyFlightDump> ANOMALY_DUMPS_BY_PLAYER = new ConcurrentHashMap<>();
	private static final ConcurrentLinkedDeque<Long> ANOMALY_FIFO_ORDER = new ConcurrentLinkedDeque<>();
	private static final ThreadLocal<RecordingScope> ACTIVE_SCOPE = new ThreadLocal<>();
	private static final ThreadLocal<Boolean> REPLAY_OBSERVATION_ENABLED = new ThreadLocal<>();
	private static final ThreadLocal<Throwable> REPLAY_OBSERVED_FAILURE = new ThreadLocal<>();

	private PlayerFlightRecorder() {
	}

	/**
	 * 单条业务请求的确定性飞行记录帧。
	 *
	 * @param frameOrder 玩家会话内单调递增帧序号（从 1 开始）
	 * @param msgId 协议消息 ID
	 * @param clientSeq 客户端请求序号
	 * @param requestBytes 原始请求 Protobuf 字节数组
	 * @param payloadTruncated 请求载荷是否因超过 {@link #MAX_FRAME_PAYLOAD_BYTES} 被截断
	 * @param serverTimestampMs 请求进入分发器时的服务端时间戳（毫秒）
	 * @param rngInts 本次请求期间 {@link Rnd} 产生的整型随机序列
	 * @param rngDoubles 本次请求期间 {@link Rnd} 产生的浮点随机序列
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
			int responseErrorCode,
			String exceptionType) {
	}

	/**
	 * 发生未知异常或资产熔断时自动固化的玩家案发现场快照。
	 *
	 * @param playerId 玩家 ID
	 * @param dumpedAtMs 固化时间戳（毫秒）
	 * @param triggerReason 触发固化的异常或熔断原因描述
	 * @param frames 触发时刻最近最多 32 条请求轨迹帧（按时间正序排列）
	 */
	public record AnomalyFlightDump(
			long playerId,
			long dumpedAtMs,
			String triggerReason,
			List<FlightFrame> frames) {
	}

	/**
	 * 可跨环境导出的自包含确定性重放包（可选基准 CBOR 模块快照 + 按序排列的协议轨迹帧）。
	 *
	 * @param schemaVersion 导出格式版本号
	 * @param playerId 原始玩家 ID
	 * @param exportedAtMs 导出时间戳
	 * @param triggerReason 导出原因描述
	 * @param baseCborModules 重放起点玩家模块 CBOR+Snappy 压缩快照（可为 null 表示从空新号起点重放）
	 * @param frames 待按序重放的请求帧列表
	 */
	public record FlightBundle(
			String schemaVersion,
			long playerId,
			long exportedAtMs,
			String triggerReason,
			byte[] baseCborModules,
			List<FlightFrame> frames) {
	}

	/**
	 * 单次最外层请求飞行录制句柄（由 {@code GameBaseHandler#dispatch} 在入口开启、{@code finally} 收口）。
	 */
	public static final class RecordingScope {
		private final long playerId;
		private final int msgId;
		private final int clientSeq;
		private final byte[] requestBytes;
		private final boolean truncated;
		private final long entryTimestampMs;
		private final Rnd.TapSession rndTap;
		private int outboundErrorCode;

		private RecordingScope(
				long playerId,
				int msgId,
				int clientSeq,
				byte[] requestBytes,
				boolean truncated,
				long entryTimestampMs,
				Rnd.TapSession rndTap) {
			this.playerId = playerId;
			this.msgId = msgId;
			this.clientSeq = clientSeq;
			this.requestBytes = requestBytes;
			this.truncated = truncated;
			this.entryTimestampMs = entryTimestampMs;
			this.rndTap = rndTap;
		}
	}

	private static final class PlayerRingBuffer {
		private final FlightFrame[] slots = new FlightFrame[RING_CAPACITY];
		private final AtomicLong seqGen = new AtomicLong(0L);
		private int head = 0;
		private int count = 0;

		private synchronized FlightFrame append(
				int msgId,
				int clientSeq,
				byte[] requestBytes,
				boolean truncated,
				long timestampMs,
				Rnd.TapSnapshot rngSnap,
				int errorCode,
				String exceptionType) {
			long order = seqGen.incrementAndGet();
			FlightFrame frame = new FlightFrame(
					order,
					msgId,
					clientSeq,
					requestBytes != null ? requestBytes : EMPTY_BYTES,
					truncated,
					timestampMs,
					rngSnap != null ? rngSnap.ints() : EMPTY_BYTES_INTS,
					rngSnap != null ? rngSnap.doubles() : EMPTY_DOUBLES,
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

	private static final int[] EMPTY_BYTES_INTS = new int[0];
	private static final double[] EMPTY_DOUBLES = new double[0];

	/**
	 * 判断飞行记录仪当前是否开启。
	 *
	 * @return true 表示启用记录
	 */
	public static boolean isEnabled() {
		return ENABLED.get();
	}

	/**
	 * 动态调整飞行记录仪开关状态（供运维或隔离测试控制）。
	 *
	 * @param enabled 是否启用
	 */
	public static void setEnabled(boolean enabled) {
		ENABLED.set(enabled);
	}

	/**
	 * 在最外层业务请求进入分发器时开启单次飞行录制（自动过滤心跳协议与无效玩家）。
	 *
	 * @param playerId 归属玩家 ID
	 * @param protocol 入站请求协议
	 * @param outermostDispatch 是否处于最外层协议分发（嵌套内部协议不重复记帧）
	 * @return 录制句柄；无需记录时返回 null
	 */
	public static RecordingScope beginRequest(long playerId, IProtocol<?> protocol, boolean outermostDispatch) {
		if (!outermostDispatch || !ENABLED.get() || playerId <= 0L || protocol == null) {
			return null;
		}
		cn.game.core.base.RunMode runMode = cn.game.core.base.ServerContext.getInstance().getRunMode();
		if (runMode == cn.game.core.base.RunMode.PRESSURE) {
			return null;
		}
		int msgId = protocol.getMsgID();
		if (msgId == PbProtocol.PlayerHeartbeatRequest_01000005 || ((msgId >>> 24) & 0xFF) == 0x7d) {
			return null;
		}
		if (!ACTIVE_BUFFERS.containsKey(playerId) && ACTIVE_BUFFERS.size() >= MAX_ACTIVE_PLAYER_BUFFERS) {
			return null;
		}
		byte[] rawBytes = EMPTY_BYTES;
		boolean truncated = false;
		Object data = protocol.getData();
		if (data instanceof Message msg) {
			byte[] serialized = msg.toByteArray();
			if (serialized.length > MAX_FRAME_PAYLOAD_BYTES) {
				rawBytes = Arrays.copyOf(serialized, MAX_FRAME_PAYLOAD_BYTES);
				truncated = true;
			} else {
				rawBytes = serialized;
			}
		} else if (data instanceof byte[] bytes) {
			if (bytes.length > MAX_FRAME_PAYLOAD_BYTES) {
				rawBytes = Arrays.copyOf(bytes, MAX_FRAME_PAYLOAD_BYTES);
				truncated = true;
			} else {
				rawBytes = bytes.clone();
			}
		}
		long entryMs = DateUtil.currentTimeMillis();
		Rnd.TapSession tap = Rnd.beginThreadTap();
		RecordingScope scope = new RecordingScope(playerId, msgId, protocol.getSeq(), rawBytes, truncated, entryMs, tap);
		ACTIVE_SCOPE.set(scope);
		return scope;
	}

	/**
	 * 记录业务处理器直接通过 {@code GameClient#sendProtocol} 下发的非零错误码（覆盖未抛 {@code LogicException} 的早退分支）。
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

	/**
	 * 开启本地重放单帧异常观测（用于捕获被 {@code BaseHandler} 内部兜底转错误推送的纯读路径未知异常）。
	 */
	public static void beginReplayFrameObservation() {
		REPLAY_OBSERVATION_ENABLED.set(Boolean.TRUE);
		REPLAY_OBSERVED_FAILURE.remove();
	}

	/**
	 * 由 {@code GameBaseHandler} 在最外层分发捕获到异常时回调，仅在开启了本地重放观测的作用域内记录异常引用。
	 *
	 * @param failure 分发期间观察到的异常
	 */
	public static void recordObservedDispatchFailure(Throwable failure) {
		if (failure != null && Boolean.TRUE.equals(REPLAY_OBSERVATION_ENABLED.get())) {
			REPLAY_OBSERVED_FAILURE.set(failure);
		}
	}

	/**
	 * 结束本地重放单帧异常观测并取出期间捕获到的异常（若无则返回 null）。
	 *
	 * @return 观察到的异常或 null
	 */
	public static Throwable endReplayFrameObservation() {
		Throwable observed = REPLAY_OBSERVED_FAILURE.get();
		REPLAY_OBSERVED_FAILURE.remove();
		REPLAY_OBSERVATION_ENABLED.remove();
		return observed;
	}

	/**
	 * 在最外层请求结束时收口随机采样并将本帧写入该玩家的 32 槽位环形缓冲区。
	 *
	 * @param scope 入口返回的录制句柄，为 null 时安全忽略
	 * @param errorCode 出站业务错误码
	 * @param thrown 请求抛出的未捕获异常（正常完成时为 null）
	 */
	public static void finishRequest(RecordingScope scope, int errorCode, Throwable thrown) {
		if (scope == null) {
			return;
		}
		try {
			Rnd.TapSnapshot rngSnap = Rnd.endThreadTap(scope.rndTap);
			int effectiveErr = errorCode != 0 ? errorCode : scope.outboundErrorCode;
			String exName = thrown != null ? thrown.getClass().getSimpleName() : null;
			PlayerRingBuffer ring = ACTIVE_BUFFERS.computeIfAbsent(scope.playerId, k -> new PlayerRingBuffer());
			ring.append(
					scope.msgId,
					scope.clientSeq,
					scope.requestBytes,
					scope.truncated,
					scope.entryTimestampMs,
					rngSnap,
					effectiveErr,
					exName);
		} finally {
			if (ACTIVE_SCOPE.get() == scope) {
				ACTIVE_SCOPE.remove();
			}
		}
	}

	/**
	 * 获取指定玩家当前环形缓冲区内按时间正序排列的最近请求帧（最多 32 条）。
	 *
	 * @param playerId 玩家 ID
	 * @return 最近请求帧只读列表
	 */
	public static List<FlightFrame> getRecentFrames(long playerId) {
		PlayerRingBuffer ring = ACTIVE_BUFFERS.get(playerId);
		if (ring == null) {
			AnomalyFlightDump dump = ANOMALY_DUMPS_BY_PLAYER.get(playerId);
			return dump != null ? dump.frames() : List.of();
		}
		return ring.snapshotOrdered();
	}

	/**
	 * 将指定玩家当前的最近 32 包飞行轨迹立即固化至异常案发现场保留池（容量上限 256 个玩家，FIFO 淘汰最老记录）。
	 * 供未知运行时异常驱逐前或纳米级资产异常熔断触发瞬间调用，确保玩家实例清理后仍可完整提取重放轨迹。
	 *
	 * @param playerId 玩家 ID
	 * @param triggerReason 异常或熔断原因标识
	 * @return 固化的现场快照；无任何已记录帧时返回 null
	 */
	public static AnomalyFlightDump preserveAnomalySnapshot(long playerId, String triggerReason) {
		if (playerId <= 0L) {
			return null;
		}
		PlayerRingBuffer ring = ACTIVE_BUFFERS.get(playerId);
		List<FlightFrame> frames = ring != null ? ring.snapshotOrdered() : List.of();
		if (frames.isEmpty()) {
			return null;
		}
		String reason = (triggerReason == null || triggerReason.isBlank()) ? "UNKNOWN_ANOMALY" : triggerReason;
		AnomalyFlightDump dump = new AnomalyFlightDump(playerId, DateUtil.currentTimeMillis(), reason, frames);
		boolean isNewKey = ANOMALY_DUMPS_BY_PLAYER.put(playerId, dump) == null;
		if (isNewKey) {
			ANOMALY_FIFO_ORDER.addLast(playerId);
			while (ANOMALY_DUMPS_BY_PLAYER.size() > MAX_PRESERVED_ANOMALY_DUMPS) {
				Long oldest = ANOMALY_FIFO_ORDER.pollFirst();
				if (oldest == null) {
					break;
				}
				ANOMALY_DUMPS_BY_PLAYER.remove(oldest);
			}
		}
		return dump;
	}

	/**
	 * 查询指定玩家最近一次因异常或熔断被固化的飞行现场快照。
	 *
	 * @param playerId 玩家 ID
	 * @return 异常现场快照，不存在时返回 null
	 */
	public static AnomalyFlightDump getPreservedAnomalySnapshot(long playerId) {
		return ANOMALY_DUMPS_BY_PLAYER.get(playerId);
	}

	/**
	 * 玩家正常登出或实例释放时移除活跃环形缓冲区（不影响已固化到 {@link #ANOMALY_DUMPS_BY_PLAYER} 的异常现场）。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void removeActiveBuffer(long playerId) {
		ACTIVE_BUFFERS.remove(playerId);
	}

	/**
	 * 清空指定玩家的活跃缓冲与异常快照（仅供单测隔离清理使用）。
	 *
	 * @param playerId 玩家 ID
	 */
	public static void clearAllForPlayer(long playerId) {
		ACTIVE_BUFFERS.remove(playerId);
		ANOMALY_DUMPS_BY_PLAYER.remove(playerId);
		ANOMALY_FIFO_ORDER.remove(playerId);
	}

	/**
	 * 将玩家当前（或最近固化的）32 包飞行轨迹连同基准模块 CBOR 快照打包导出为自包含 JSON 字符串。
	 *
	 * @param playerId 玩家 ID
	 * @param triggerReason 导出原因说明
	 * @param baseCborModules 重放起点玩家模块 CBOR+Snappy 字节快照（可为 null）
	 * @return 自包含 JSON 字符串，可直接由 {@link #importBundleJson(String)} 反序列化重放
	 */
	public static String exportBundleJson(long playerId, String triggerReason, byte[] baseCborModules) {
		List<FlightFrame> frames = getRecentFrames(playerId);
		FlightBundle bundle = new FlightBundle(
				"1.0",
				playerId,
				DateUtil.currentTimeMillis(),
				triggerReason != null ? triggerReason : "MANUAL_EXPORT",
				baseCborModules != null ? baseCborModules.clone() : null,
				frames);
		try {
			return JSON_MAPPER.writeValueAsString(bundle);
		} catch (IOException e) {
			log.warn("序列化玩家飞行记录重放包失败 playerId={}", playerId, e);
			throw new IllegalStateException("序列化玩家飞行记录重放包失败 playerId=" + playerId, e);
		}
	}

	/**
	 * 从导出的 JSON 字符串反序列化还原确定性重放包。
	 *
	 * @param json 导出的飞行记录 JSON
	 * @return 飞行记录重放包
	 */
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