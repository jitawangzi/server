package cn.game.games.core.dst;

/**
 * 确定性仿真轨迹单条事件记录。
 *
 * @param seq 严格单调递增序号
 * @param virtualTimeMs 事件发生时的虚拟毫秒时间
 * @param nodeId 所属逻辑节点标识
 * @param category 事件类别
 * @param detail 确定性可读明细
 */
public record SimTraceEvent(long seq, long virtualTimeMs, String nodeId, String category, String detail) {

	/**
	 * 格式化为稳定单行文本（用于 SHA-256 摘要与失败诊断报告）。
	 *
	 * @return 格式化单行字符串
	 */
	public String toCanonicalLine() {
		return "#" + seq + " @t=" + virtualTimeMs + "ms [" + nodeId + "] " + category + ": " + detail;
	}
}
