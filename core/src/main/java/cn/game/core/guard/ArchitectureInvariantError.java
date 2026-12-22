package cn.game.core.guard;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 架构不变量违背错误。
 * 继承 {@link AssertionError} 以确保穿透业务层常规 {@code catch (Exception)}，
 * 避免严重架构缺陷被静默吞没或误转为业务错误码。
 */
public class ArchitectureInvariantError extends AssertionError {

	private static final long serialVersionUID = 1L;

	/** 架构不变量唯一标识码 */
	private final String invariantCode;
	/** 触发违背时的关联玩家或实体 ID，未知时为 0 */
	private final long playerId;
	/** 现场诊断上下文摘要 */
	private final String contextSummary;

	/**
	 * 构造架构不变量违背错误。
	 *
	 * @param invariantCode 不变量标识码，非空时原样保留
	 * @param playerId 关联玩家或实体 ID
	 * @param contextSummary 触发上下文摘要
	 */
	public ArchitectureInvariantError(String invariantCode, long playerId, String contextSummary) {
		this(invariantCode, playerId, contextSummary, null);
	}

	/**
	 * 构造携带原始根因的架构不变量违背错误。
	 *
	 * @param invariantCode 不变量标识码
	 * @param playerId 关联玩家或实体 ID
	 * @param contextSummary 触发上下文摘要
	 * @param cause 原始根因异常，可为 null
	 */
	public ArchitectureInvariantError(String invariantCode, long playerId, String contextSummary, Throwable cause) {
		super(formatMessage(invariantCode, playerId, contextSummary), cause);
		this.invariantCode = invariantCode != null ? invariantCode : "UNKNOWN_INVARIANT";
		this.playerId = playerId;
		this.contextSummary = contextSummary != null ? contextSummary : "";
	}

	/**
	 * 获取不变量标识码。
	 *
	 * @return 不变量标识码
	 */
	public String getInvariantCode() {
		return invariantCode;
	}

	/**
	 * 获取触发违背时的玩家或实体 ID。
	 *
	 * @return 实体 ID，未知时为 0
	 */
	public long getPlayerId() {
		return playerId;
	}

	/**
	 * 获取触发上下文摘要。
	 *
	 * @return 上下文摘要字符串
	 */
	public String getContextSummary() {
		return contextSummary;
	}

	/**
	 * 在异常因果链及 suppressed 异常树中检索首个 {@link ArchitectureInvariantError}。
	 * 使用基于对象身份的访问集合防止循环引用导致的无限递归。
	 *
	 * @param throwable 待检查的异常根节点，可为 null
	 * @return 命中的 {@link ArchitectureInvariantError}，未命中返回 null
	 */
	public static ArchitectureInvariantError findInChain(Throwable throwable) {
		if (throwable == null) {
			return null;
		}
		Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		return findInChainRecursive(throwable, visited);
	}

	private static ArchitectureInvariantError findInChainRecursive(Throwable current, Set<Throwable> visited) {
		if (current == null || !visited.add(current)) {
			return null;
		}
		if (current instanceof ArchitectureInvariantError invariantError) {
			return invariantError;
		}
		ArchitectureInvariantError inCause = findInChainRecursive(current.getCause(), visited);
		if (inCause != null) {
			return inCause;
		}
		for (Throwable suppressed : current.getSuppressed()) {
			ArchitectureInvariantError inSuppressed = findInChainRecursive(suppressed, visited);
			if (inSuppressed != null) {
				return inSuppressed;
			}
		}
		return null;
	}

	private static String formatMessage(String invariantCode, long playerId, String contextSummary) {
		String code = invariantCode != null ? invariantCode : "UNKNOWN_INVARIANT";
		String summary = contextSummary != null ? contextSummary : "";
		return "[ARCHITECTURE_INVARIANT_VIOLATION] code=" + code + ", playerId=" + playerId + ", context=" + summary;
	}
}
