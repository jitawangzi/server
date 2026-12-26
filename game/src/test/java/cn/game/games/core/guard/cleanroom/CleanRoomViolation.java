package cn.game.games.core.guard.cleanroom;

/**
 * 双盲净室测试源码静态审计发现的单条违规记录。
 *
 * @param kind 违规分类
 * @param sourceName 源码文件名或逻辑标识
 * @param enclosingMethod 违规所在测试方法名（类级违规为 {@code <class>}）
 * @param lineNumber 源码行号
 * @param offendingSymbol 触发违规的符号或代码摘要
 * @param message 修复说明
 */
public record CleanRoomViolation(
		CleanRoomViolationKind kind,
		String sourceName,
		String enclosingMethod,
		int lineNumber,
		String offendingSymbol,
		String message) {
}
