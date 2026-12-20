package cn.game.util.log;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.logging.log4j.ThreadContext;

/**
 * 统一结构化日志上下文工具，基于 Log4j2 {@link ThreadContext} 维护请求与玩家维度追踪字段。
 * 所有 {@code push*} 方法返回 {@link Scope}，在 {@code try-with-resources} 结束时精确恢复旧值，
 * 避免虚拟线程或线程池复用导致的串号污染。
 */
public final class LogContext {

	/** 玩家 ID MDC 键名。 */
	public static final String KEY_PLAYER_ID = "player_id";
	/** 账号 ID MDC 键名。 */
	public static final String KEY_ACCOUNT_ID = "account_id";
	/** 逻辑区服或节点区服 ID MDC 键名。 */
	public static final String KEY_SERVER_ID = "server_id";
	/** 请求链路追踪 ID MDC 键名。 */
	public static final String KEY_TRACE_ID = "trace_id";
	/** 协议号 MDC 键名。 */
	public static final String KEY_MSG_ID = "msg_id";
	/** 协议名或 HTTP/RPC 方法名 MDC 键名。 */
	public static final String KEY_MSG_NAME = "msg_name";

	/** EventBus 透传 traceId Header 名，复用既有约定。 */
	public static final String HDR_TRACE_ID = "trace-id";
	/** EventBus 透传玩家 ID Header 名。 */
	public static final String HDR_PLAYER_ID = "x-player-id";
	/** EventBus 透传账号 ID Header 名。 */
	public static final String HDR_ACCOUNT_ID = "x-account-id";
	/** EventBus 透传逻辑区服 ID Header 名。 */
	public static final String HDR_SERVER_ID = "x-server-id";

	private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

	private LogContext() {
	}

	/**
	 * 生成 16 位小写十六进制链路追踪 ID，使用 {@link ThreadLocalRandom} 避免锁竞争。
	 *
	 * @return 新的 traceId 字符串
	 */
	public static String newTraceId() {
		long value = ThreadLocalRandom.current().nextLong();
		char[] buf = new char[16];
		for (int i = 15; i >= 0; i--) {
			buf[i] = HEX_CHARS[(int) (value & 0xFL)];
			value >>>= 4;
		}
		return new String(buf);
	}

	/**
	 * 进入完整的请求级日志上下文作用域，仅覆盖非空参数并在关闭时恢复原值。
	 *
	 * @param playerId  玩家 ID，为空或非正数时不覆盖已有值
	 * @param accountId 账号 ID，为空时不覆盖已有值
	 * @param serverId  逻辑区服 ID，为空时不覆盖已有值
	 * @param traceId   追踪 ID，为空时不覆盖已有值
	 * @param msgId     协议号，为空时不覆盖已有值
	 * @param msgName   协议名/方法名，为空时不覆盖已有值
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope push(String playerId, String accountId, String serverId, String traceId, String msgId, String msgName) {
		Map<String, String> previous = null;
		previous = putIfPresent(previous, KEY_PLAYER_ID, normalizePositiveOrText(playerId));
		previous = putIfPresent(previous, KEY_ACCOUNT_ID, normalizeText(accountId));
		previous = putIfPresent(previous, KEY_SERVER_ID, normalizeText(serverId));
		previous = putIfPresent(previous, KEY_TRACE_ID, normalizeText(traceId));
		previous = putIfPresent(previous, KEY_MSG_ID, normalizeText(msgId));
		previous = putIfPresent(previous, KEY_MSG_NAME, normalizeText(msgName));
		return new Scope(previous);
	}

	/**
	 * 仅将正数玩家 ID 压入当前线程日志上下文。
	 *
	 * @param playerId 实体或玩家 ID，大于 0 时写入
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope pushPlayer(long playerId) {
		if (playerId <= 0) {
			return Scope.NOOP;
		}
		Map<String, String> previous = putIfPresent(null, KEY_PLAYER_ID, Long.toString(playerId));
		return new Scope(previous);
	}

	/**
	 * 从跨进程 Header 恢复日志上下文，缺失 {@code traceId} 时自动生成新值以便串联下游日志。
	 *
	 * @param traceId   上游透传的 trace-id
	 * @param playerId  上游透传的 x-player-id
	 * @param accountId 上游透传的 x-account-id
	 * @param serverId  上游透传的 x-server-id
	 * @param msgId     当前协议号或方法标识
	 * @param msgName   当前协议名或 RPC 方法名
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope pushFromHeaders(String traceId, String playerId, String accountId, String serverId, String msgId, String msgName) {
		String effectiveTraceId = normalizeText(traceId);
		if (effectiveTraceId == null) {
			effectiveTraceId = currentTraceId();
		}
		if (effectiveTraceId == null) {
			effectiveTraceId = newTraceId();
		}
		return push(playerId, accountId, serverId, effectiveTraceId, msgId, msgName);
	}

	/**
	 * 在登录或重连解析出真实玩家后原地更新当前作用域中的玩家上下文。
	 *
	 * @param playerId  玩家 ID，大于 0 时更新
	 * @param accountId 账号 ID，非空时更新
	 * @param serverId  逻辑区服 ID，非空时更新
	 */
	public static void updatePlayer(long playerId, String accountId, String serverId) {
		if (playerId > 0) {
			ThreadContext.put(KEY_PLAYER_ID, Long.toString(playerId));
		}
		String normAccount = normalizeText(accountId);
		if (normAccount != null) {
			ThreadContext.put(KEY_ACCOUNT_ID, normAccount);
		}
		String normServer = normalizeText(serverId);
		if (normServer != null) {
			ThreadContext.put(KEY_SERVER_ID, normServer);
		}
	}

	/**
	 * 在登录服或认证回调中解析出账号标识后原地更新当前作用域中的账号上下文。
	 *
	 * @param accountId 账号标识，非空时更新
	 */
	public static void updateAccount(String accountId) {
		String normAccount = normalizeText(accountId);
		if (normAccount != null) {
			ThreadContext.put(KEY_ACCOUNT_ID, normAccount);
		}
	}

	/**
	 * 读取当前线程的 trace_id。
	 *
	 * @return 当前 trace_id，未设置时返回 null
	 */
	public static String currentTraceId() {
		return normalizeText(ThreadContext.get(KEY_TRACE_ID));
	}

	/**
	 * 读取当前线程的 player_id。
	 *
	 * @return 当前 player_id，未设置时返回 null
	 */
	public static String currentPlayerId() {
		return normalizeText(ThreadContext.get(KEY_PLAYER_ID));
	}

	/**
	 * 读取当前线程的 account_id。
	 *
	 * @return 当前 account_id，未设置时返回 null
	 */
	public static String currentAccountId() {
		return normalizeText(ThreadContext.get(KEY_ACCOUNT_ID));
	}

	/**
	 * 读取当前线程的 server_id。
	 *
	 * @return 当前 server_id，未设置时返回 null
	 */
	public static String currentServerId() {
		return normalizeText(ThreadContext.get(KEY_SERVER_ID));
	}

	private static Map<String, String> putIfPresent(Map<String, String> previous, String key, String value) {
		if (value == null) {
			return previous;
		}
		if (previous == null) {
			previous = new HashMap<>(4);
		}
		previous.put(key, ThreadContext.get(key));
		ThreadContext.put(key, value);
		return previous;
	}

	private static String normalizeText(String raw) {
		if (raw == null) {
			return null;
		}
		String trimmed = raw.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	private static String normalizePositiveOrText(String raw) {
		String text = normalizeText(raw);
		if (text == null || "0".equals(text)) {
			return null;
		}
		return text;
	}

	/**
	 * 可嵌套的 MDC 上下文作用域，关闭时仅恢复本次写入过的键。
	 */
	public static final class Scope implements AutoCloseable {
		static final Scope NOOP = new Scope(null);
		private final Map<String, String> previous;
		private boolean closed;

		private Scope(Map<String, String> previous) {
			this.previous = previous;
		}

		@Override
		public void close() {
			if (closed || previous == null) {
				return;
			}
			closed = true;
			for (Map.Entry<String, String> entry : previous.entrySet()) {
				String oldValue = entry.getValue();
				if (oldValue == null) {
					ThreadContext.remove(entry.getKey());
				} else {
					ThreadContext.put(entry.getKey(), oldValue);
				}
			}
		}
	}
}
