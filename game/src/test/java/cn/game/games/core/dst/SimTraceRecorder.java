package cn.game.games.core.dst;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 确定性仿真事件轨迹记录器。
 * 负责记录全链路虚拟时间事件、计算比特级 SHA-256 轨迹摘要，并在不变量违背时生成包含
 * 失败种子、时序轨迹与一键重放命令的结构化诊断报告。
 */
public final class SimTraceRecorder {

	private static final Logger log = LoggerFactory.getLogger(SimTraceRecorder.class);

	/** 本次仿真种子 */
	private final long seed;
	/** 关联虚拟时钟 */
	private final DeterministicSimClock clock;
	/** 顺序事件表 */
	private final List<SimTraceEvent> events = new ArrayList<>();
	/** 递增事件序号 */
	private long nextSeq = 1L;

	/**
	 * 构造轨迹记录器。
	 *
	 * @param seed 仿真 64 位种子
	 * @param clock 确定性虚拟时钟
	 */
	public SimTraceRecorder(long seed, DeterministicSimClock clock) {
		this.seed = seed;
		this.clock = clock;
	}

	/**
	 * 登记一条确定性轨迹事件。
	 *
	 * @param nodeId 所属节点 ID
	 * @param category 事件类别
	 * @param detail 事件明细
	 * @return 已登记的事件对象
	 */
	public synchronized SimTraceEvent record(String nodeId, String category, String detail) {
		SimTraceEvent event = new SimTraceEvent(
				nextSeq++,
				clock.nowMillis(),
				nodeId == null ? "CLUSTER" : nodeId,
				category == null ? "EVENT" : category,
				detail == null ? "" : detail);
		events.add(event);
		return event;
	}

	/**
	 * 返回当前只读轨迹事件快照。
	 *
	 * @return 事件列表只读视图
	 */
	public synchronized List<SimTraceEvent> snapshot() {
		return Collections.unmodifiableList(new ArrayList<>(events));
	}

	/**
	 * 提取按序排列的虚拟时间戳列表，供同种子重放一致性断言使用。
	 *
	 * @return 虚拟时间戳列表
	 */
	public synchronized List<Long> virtualTimestamps() {
		List<Long> timestamps = new ArrayList<>(events.size());
		for (SimTraceEvent event : events) {
			timestamps.add(event.virtualTimeMs());
		}
		return Collections.unmodifiableList(timestamps);
	}

	/**
	 * 计算全轨迹的确定性 SHA-256 十六进制摘要（每字段写入 4 字节大端长度前缀，根除换行符或分隔符注入碰撞）。
	 *
	 * @return 64 位小写十六进制 SHA-256 摘要
	 */
	public synchronized String traceDigest() {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			for (SimTraceEvent event : events) {
				updateLong(md, event.seq());
				updateLong(md, event.virtualTimeMs());
				updateLengthPrefixedString(md, event.nodeId());
				updateLengthPrefixedString(md, event.category());
				updateLengthPrefixedString(md, event.detail());
			}
			byte[] digest = md.digest();
			StringBuilder sb = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
				sb.append(Character.forDigit(b & 0xF, 16));
			}
			return sb.toString();
		} catch (NoSuchAlgorithmException e) {
			log.error("计算 DST 轨迹 SHA-256 摘要失败，JVM 缺少标准摘要算法", e);
			throw new IllegalStateException("SHA-256 algorithm unavailable", e);
		}
	}

	private static void updateLong(MessageDigest md, long value) {
		byte[] buf = new byte[8];
		for (int i = 7; i >= 0; i--) {
			buf[i] = (byte) (value & 0xFFL);
			value >>>= 8;
		}
		md.update(buf);
	}

	private static void updateLengthPrefixedString(MessageDigest md, String value) {
		byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
		int len = bytes.length;
		md.update((byte) ((len >>> 24) & 0xFF));
		md.update((byte) ((len >>> 16) & 0xFF));
		md.update((byte) ((len >>> 8) & 0xFF));
		md.update((byte) (len & 0xFF));
		md.update(bytes);
	}

	/**
	 * 生成面向 AI 自动修复的结构化不变量违背诊断报告（附一键重放命令）。
	 *
	 * @param invariantId 违背的不变量编号
	 * @param summary 违背摘要说明
	 * @param stateDiff 节点/总账状态差异说明
	 * @return 结构化诊断报告全文
	 */
	public synchronized String formatFailureReport(String invariantId, String summary, String stateDiff) {
		StringBuilder sb = new StringBuilder();
		sb.append("=== DST INVARIANT VIOLATION ===\n");
		sb.append("seed=").append(seed).append('\n');
		sb.append("invariant=").append(invariantId).append('\n');
		sb.append("summary=").append(summary).append('\n');
		if (stateDiff != null && !stateDiff.isBlank()) {
			sb.append("stateDiff=").append(stateDiff).append('\n');
		}
		sb.append("traceDigest=").append(traceDigest()).append('\n');
		sb.append("replayCommand=pwsh -NoProfile -File ./.ai-workspace/scripts/run-dst-gate.ps1 -Seed ")
				.append(seed).append('\n');
		sb.append("timeline(").append(events.size()).append(" events):\n");
		int total = events.size();
		if (total <= 50) {
			for (int i = 0; i < total; i++) {
				sb.append("  ").append(events.get(i).toCanonicalLine()).append('\n');
			}
		} else {
			for (int i = 0; i < 10; i++) {
				sb.append("  ").append(events.get(i).toCanonicalLine()).append('\n');
			}
			sb.append("  ... omitted ").append(total - 50).append(" events ...\n");
			for (int i = total - 40; i < total; i++) {
				sb.append("  ").append(events.get(i).toCanonicalLine()).append('\n');
			}
		}
		return sb.toString();
	}
}
