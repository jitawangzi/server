package cn.game.util.log;

import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.logging.log4j.ThreadContext;

/**
 * 统一结构化日志上下文工具，基于 Log4j2 {@link ThreadContext} 维护请求与玩家维度追踪字段。
 * 所有 {@code push*} 方法返回 {@link Scope}，在进入时无条件快照全部 6 个追踪键，
 * 在 {@code try-with-resources} 结束时精确恢复或清理旧值，避免虚拟线程、线程池复用或
 * 作用域内原地 {@code updatePlayer}/{@code updateAccount} 导致的串号污染。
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
	private static final int MAX_MDC_TEXT_LENGTH = 256;
	static final String SECRET_KEY_NAMES =
			"password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|"
			+ "secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|"
			+ "x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|"
			+ "aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|"
			+ "pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|"
			+ "js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?";
	// 三端统一使用显式 ASCII 空白类 [ \t\r\n\f\x0b] 消除 Python/Rust/Java 对 \s 的 Unicode 语义差异；
	// 普通引号值有意在 \r\n 处终止，防止未闭合引号误吞后续多行堆栈（多行私钥由 SECRET_PEM_KEY_PATTERN 专责兜底）；
	// 无引号值在 %26 处截断以兼容嵌套二次编码 query 参数分隔，同时在 %22/%27/%2522/%2527 处截断保留编码闭合引号，仅首字符排除 [ 以保留未闭合数组结构而不截断正文内 [。

	private static final Pattern SECRET_PEM_KEY_PATTERN = Pattern.compile("(?is)(-----BEGIN [A-Z0-9 _-]{0,64}PRIVATE KEY(?: BLOCK)?-----)[\\s\\S]*?(-----END [A-Z0-9 _-]{0,64}PRIVATE KEY(?: BLOCK)?-----|$)");
	private static final Pattern SECRET_URL_USERINFO_PATTERN = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.-]{0,15}:(?:\\\\{0,7}/\\\\{0,7}/)[^/ \\t\\r\\n\\f\\x0b:@\"'\\\\]{0,256}:)[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\]+(@)");
	private static final Pattern SECRET_ENCODED_URL_USERINFO_SINGLE_PATTERN = Pattern.compile("(?i)([a-z][a-z0-9+.-]{0,15}(?::|%(?:25)?3a)(?:\\\\{0,7}(?:/|%2f)){2}[^/ \\t\\r\\n\\f\\x0b:@\"'\\\\&%]{0,256}(?:(?:%[^234 \\t\\r\\n\\f\\x0b&]|%2[^36f \\t\\r\\n\\f\\x0b&]|%3[^af \\t\\r\\n\\f\\x0b&]|%4[^0 \\t\\r\\n\\f\\x0b&])[^/ \\t\\r\\n\\f\\x0b:@\"'\\\\&%]{0,64}){0,16}(?::|%(?:25)?3a))(?:[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]+(?:(?:%[^234 \\t\\r\\n\\f\\x0b&]|%2[^36f \\t\\r\\n\\f\\x0b&]|%3[^f \\t\\r\\n\\f\\x0b&]|%4[^0 \\t\\r\\n\\f\\x0b&])[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]*){0,128}|(?:(?:%[^234 \\t\\r\\n\\f\\x0b&]|%2[^36f \\t\\r\\n\\f\\x0b&]|%3[^f \\t\\r\\n\\f\\x0b&]|%4[^0 \\t\\r\\n\\f\\x0b&])[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]*){1,128})(@|%(?:25)?40)");
	private static final Pattern SECRET_ENCODED_URL_USERINFO_DOUBLE_PATTERN = Pattern.compile("(?i)([a-z][a-z0-9+.-]{0,15}(?::|%(?:25)?3a)(?:%252f){2}[^/ \\t\\r\\n\\f\\x0b:@\"'\\\\&%]{0,256}(?:(?:%[^234 \\t\\r\\n\\f\\x0b&]|%2[^356f \\t\\r\\n\\f\\x0b&]|%3[^af \\t\\r\\n\\f\\x0b&]|%4[^0 \\t\\r\\n\\f\\x0b&]|%25[^234 \\t\\r\\n\\f\\x0b&]|%252[^36f \\t\\r\\n\\f\\x0b&]|%253[^af \\t\\r\\n\\f\\x0b&]|%254[^0 \\t\\r\\n\\f\\x0b&])[^/ \\t\\r\\n\\f\\x0b:@\"'\\\\&%]{0,64}){0,16}(?::|%(?:25)?3a))(?:[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]+(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^5 \\t\\r\\n\\f\\x0b&]|%25[^234 \\t\\r\\n\\f\\x0b&]|%252[^36f \\t\\r\\n\\f\\x0b&]|%253[^f \\t\\r\\n\\f\\x0b&]|%254[^0 \\t\\r\\n\\f\\x0b&])[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]*){0,128}|(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^5 \\t\\r\\n\\f\\x0b&]|%25[^234 \\t\\r\\n\\f\\x0b&]|%252[^36f \\t\\r\\n\\f\\x0b&]|%253[^f \\t\\r\\n\\f\\x0b&]|%254[^0 \\t\\r\\n\\f\\x0b&])[^/?# \\t\\r\\n\\f\\x0b,\"'\\\\&%]*){1,128})(@|%(?:25)?40)");
	private static final Pattern SECRET_QUOTED_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:\\[|%5[bB])[ \\t\\r\\n]*\")[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}(?:\"[ \\t\\r\\n]*,[ \\t\\r\\n]*\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}){0,2048}(\"[ \\t\\r\\n]*(?:,[ \\t\\r\\n]*)?(?:\\]|%5[dD]))");
	private static final Pattern SECRET_ESCAPED_QUOTED_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*\\\\?\\[[ \\t\\r\\n]*\\\\{1,3}\"[ \\t\\r\\n]*)[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}(?:\\\\{1,3}\"[ \\t\\r\\n]*,[ \\t\\r\\n]*\\\\{1,3}\"[ \\t\\r\\n]*[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}){0,2048}(\\\\{1,3}\"[ \\t\\r\\n]*(?:,[ \\t\\r\\n]*)?\\\\?\\])");
	private static final Pattern SECRET_ESCAPED_SINGLE_QUOTED_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*\\\\?\\[[ \\t\\r\\n]*\\\\{1,3}'[ \\t\\r\\n]*)[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}(?:\\\\{1,3}'[ \\t\\r\\n]*,[ \\t\\r\\n]*\\\\{1,3}'[ \\t\\r\\n]*[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}){0,2048}(\\\\{1,3}'[ \\t\\r\\n]*(?:,[ \\t\\r\\n]*)?\\\\?\\])");
	private static final Pattern SECRET_PLAIN_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*\\\\?\\[)[ \\t\\r\\n]*(?:\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"(?:[ \\t\\r\\n]*,[ \\t\\r\\n]*\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"){0,2048}[ \\t\\r\\n]*,[ \\t\\r\\n]*(?:[^\\[\\] \\t\\r\\n,\"'\\\\]|\\\\'[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}\\\\'|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\")[^\\[\\]\\\\\\r\\n\"']*(?:(?:(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|\\\\'[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}\\\\')|\\\\\\]|\\[(?:\"[^\"\\r\\n]{0,64}\"|'[^'\\r\\n]{0,64}'|[^\\[\\]\"'\\r\\n]){0,64}\\]|\\\\|\\r?\\n)[^\\[\\]\\\\\\r\\n\"']*){0,512}|[^\\[\\] \\t\\r\\n\"'\\\\][^\\[\\]\\\\\\r\\n\"']*(?:(?:(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|\\\\'[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}\\\\')|\\\\\\]|\\[(?:\"[^\"\\r\\n]{0,64}\"|'[^'\\r\\n]{0,64}'|[^\\[\\]\"'\\r\\n]){0,64}\\]|\\\\|\\r?\\n)[^\\[\\]\\\\\\r\\n\"']*){0,512}|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'[^\\[\\]\\\\\\r\\n\"']*(?:(?:(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|\\\\'[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}\\\\')|\\\\\\]|\\[(?:\"[^\"\\r\\n]{0,64}\"|'[^'\\r\\n]{0,64}'|[^\\[\\]\"'\\r\\n]){0,64}\\]|\\\\|\\r?\\n)[^\\[\\]\\\\\\r\\n\"']*){0,512}|\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"(?:[ \\t\\r\\n]*,[ \\t\\r\\n]*\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"){0,2048}[ \\t\\r\\n]*,[ \\t\\r\\n]*(?:[^\\[\\] \\t\\r\\n\",']|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}')[^\\[\\]\\\\\\r\\n\"']*(?:(?:(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|\\\\'[^'\\\\\\r\\n]*(?:(?:\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])[^'\\\\\\r\\n]*){0,64}\\\\')|\\\\\\]|\\[(?:\"[^\"\\r\\n]{0,64}\"|'[^'\\r\\n]{0,64}'|[^\\[\\]\"'\\r\\n]){0,64}\\]|\\\\|\\r?\\n)[^\\[\\]\\\\\\r\\n\"']*){0,512})(\\\\?\\])");
	private static final Pattern SECRET_NESTED_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*\\\\?\\[)[ \\t\\r\\n]*(?:\\\\?\\[[^\\[\\]\\r\\n\"'\\\\]*(?:(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|\\\\[^\"'\\]\\r\\n])[^\\[\\]\\r\\n\"'\\\\]*){0,256}\\\\?\\](?:[ \\t\\r\\n]*,[ \\t\\r\\n]*(?:\\\\?\\[[^\\[\\]\\r\\n\"'\\\\]*(?:(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|\\\\[^\"'\\]\\r\\n])[^\\[\\]\\r\\n\"'\\\\]*){0,256}\\\\?\\]|(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|[^\\[\\], \\t\\r\\n\"'\\\\]{1,256}))){0,256}|(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|[^\\[\\], \\t\\r\\n\"'\\\\]{1,256})(?:[ \\t\\r\\n]*,[ \\t\\r\\n]*(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|[^\\[\\], \\t\\r\\n\"'\\\\]{1,256})){0,64}[ \\t\\r\\n]*,[ \\t\\r\\n]*\\\\?\\[[^\\[\\]\\r\\n\"'\\\\]*(?:(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|\\\\[^\"'\\]\\r\\n])[^\\[\\]\\r\\n\"'\\\\]*){0,256}\\\\?\\](?:[ \\t\\r\\n]*,[ \\t\\r\\n]*(?:\\\\?\\[[^\\[\\]\\r\\n\"'\\\\]*(?:(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|\\\\[^\"'\\]\\r\\n])[^\\[\\]\\r\\n\"'\\\\]*){0,256}\\\\?\\]|(?:\"[^\"\\\\\\r\\n]{0,256}\"|'[^'\\\\\\r\\n]{0,256}'|\\\\\"[^\"\\\\\\r\\n]{0,256}\\\\\"|\\\\'[^'\\\\\\r\\n]{0,256}\\\\'|[^\\[\\], \\t\\r\\n\"'\\\\]{1,256}))){0,256})[ \\t\\r\\n]*(?:,[ \\t\\r\\n]*)?(\\\\?\\])");
	private static final Pattern SECRET_DOUBLE_ENC_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*%255[bB])(?:[^&\\r\\n\\f\\x0b%]+(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^5\\r\\n\\f\\x0b&]|%25[^5\\r\\n\\f\\x0b&]|%255[^dD\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b%]*){0,64}|(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^5\\r\\n\\f\\x0b&]|%25[^5\\r\\n\\f\\x0b&]|%255[^dD\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b%]*){1,64})(%255[dD])");
	private static final Pattern SECRET_SINGLE_ENC_LIST_VALUE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*%5[bB])(?:[^&\\r\\n\\f\\x0b%]+(?:(?:%[^5\\r\\n\\f\\x0b&]|%5[^dD\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b%]*){0,64}|(?:(?:%[^5\\r\\n\\f\\x0b&]|%5[^dD\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b%]*){1,64})(%5[dD])");
	private static final Pattern SECRET_STRUCTURED_AUTH_PATTERN = Pattern.compile("(?i)((?:\\\\{0,3}[\"'])?authorization(?:\\\\{0,3}[\"'])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?(?:\\\\{0,3}[\"'])?(?:AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+|Digest|OAuth|MAC|Hawk)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))(?:SignedHeaders(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:[A-Za-z0-9_;-]+(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){0,64}|(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){1,64})|[A-Za-z0-9_.-]+(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|\\\\{3}\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\{3}\"|\\\\\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\\\\\"|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|%22[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%22|%2522[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^5 \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%2522|[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]+(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){0,64}|(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){1,64}))(?:(?:,|%(?:25)?2[cC])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:SignedHeaders(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:[A-Za-z0-9_;-]+(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){0,64}|(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){1,64})|[A-Za-z0-9_.-]+(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|\\\\{3}\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\{3}\"|\\\\\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\\\\\"|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|%22[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%22|%2522[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^5 \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%2522|[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]+(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){0,64}|(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){1,64}))|(?:;|%(?:25)?3[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*oauth_(?:SignedHeaders(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:[A-Za-z0-9_;-]+(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){0,64}|(?:%(?:25)?3[bB][A-Za-z0-9_;-]*){1,64})|[A-Za-z0-9_.-]+(?:[ \\t]|%(?:25)?(?:20|09))*(?:=|%(?:25)?3[dD])(?:[ \\t]|%(?:25)?(?:20|09))*(?:\"[^\"\\\\\\r\\n]*(?:\\\\[^\\r\\n][^\"\\\\\\r\\n]*){0,64}\"|\\\\{3}\"[^\"\\\\\\r\\n]*(?:(?:\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\{3}\"|\\\\\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\\\\\"|\\\\\"[^\"\\\\\\r\\n]*(?:(?:\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])[^\"\\\\\\r\\n]*){0,64}\\\\\"|'[^'\\\\\\r\\n]*(?:\\\\[^\\r\\n][^'\\\\\\r\\n]*){0,64}'|%22[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%22|%2522[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^5 \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^2 \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}%2522|[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]+(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){0,64}|(?:(?:%[^2 \\t\\r\\n\\f\\x0b&]|%2[^0256cC \\t\\r\\n\\f\\x0b&]|%25[^2 \\t\\r\\n\\f\\x0b&]|%252[^026cC \\t\\r\\n\\f\\x0b&])[^&, \\t\\r\\n\\f\\x0b;\"'\\\\\\[\\}\\)\\]%]*){1,64}))){0,32}");
	private static final Pattern SECRET_DEEP_ESCAPED_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\{4,16}[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\{4,16}[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\{4,16}\"(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])+");
	private static final Pattern SECRET_TRIPLE_ESCAPED_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\{3}[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\{3}[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\{3}\"(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^\"\\\\\\r\\n]|\\\\{7}\"|\\\\{5}\"|\\\\\\\\\\\\\\\\|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])+");
	private static final Pattern SECRET_MULTI_ESCAPED_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\\\\\[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\\\\\[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\\\\\\"(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^\"\\\\\\r\\n]|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])+");
	private static final Pattern SECRET_ESCAPED_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\\"(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^\"\\\\\\r\\n]|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\\"|\\\\\\\\[^\"\\\\\\r\\n]|\\\\[^\"\\\\\\r\\n])+");
	private static final Pattern SECRET_MULTI_COOKIE_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"'])?(?:set[-_]?)?cookie(?:\\\\?[\"'])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?)(?:(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*\"|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*')(?:[ \\t]{0,8};[ \\t;]{0,8}(?:(?:[A-Za-z0-9_.-]{1,32}|[A-Za-z0-9_.-]{1,32}[ \\t]*=[ \\t]*[^; \\t,\\r\\n\"'\\}\\)\\]]{1,32}[ \\t]+[^;,\\r\\n\"'\\}\\)\\]]{1,64})[ \\t]{0,8};[ \\t;]{0,8}){0,16}(?:Expires=(?:[A-Za-z]{3,9},[ \\t]{0,2})?[0-9]{1,2}[ \\t-][A-Za-z]{3}[ \\t-][0-9]{2,4}[ \\t]{1,2}[0-9]{1,2}:[0-9]{2}:[0-9]{2}[ \\t]{0,2}(?:(?:GMT|UTC)(?:[+-][0-9]{2}:?[0-9]{2})?|Z|[+-][0-9]{2}:?[0-9]{2})|[A-Za-z0-9_.-]+[ \\t]*=[ \\t]*(?:(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*\"|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*'|(?:[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\[\\}\\)\\]%][^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,128}|(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^bBdD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^bBdD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,127})))?)){1,64}|(?:[A-Za-z0-9_.-]+[ \\t]*=[ \\t]*(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*\"|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*'|(?:[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\[\\}\\)\\]%][^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,128}|(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^bBdD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^bBdD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,127}))|(?:[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\[\\}\\)\\]%][^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,128}|(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^bBdD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^bBdD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,127}))(?:[ \\t]{0,8};[ \\t;]{0,8}(?:(?:[A-Za-z0-9_.-]{1,32}|[A-Za-z0-9_.-]{1,32}[ \\t]*=[ \\t]*[^; \\t,\\r\\n\"'\\}\\)\\]]{1,32}[ \\t]+[^;,\\r\\n\"'\\}\\)\\]]{1,64})[ \\t]{0,8};[ \\t;]{0,8}){0,16}(?:Expires=(?:[A-Za-z]{3,9},[ \\t]{0,2})?[0-9]{1,2}[ \\t-][A-Za-z]{3}[ \\t-][0-9]{2,4}[ \\t]{1,2}[0-9]{1,2}:[0-9]{2}:[0-9]{2}[ \\t]{0,2}(?:(?:GMT|UTC)(?:[+-][0-9]{2}:?[0-9]{2})?|Z|[+-][0-9]{2}:?[0-9]{2})|[A-Za-z0-9_.-]+[ \\t]*=[ \\t]*(?:(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*\"|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*'|(?:[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\[\\}\\)\\]%][^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,128}|(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^bBdD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^bBdD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,127})))?)){0,64})");
	private static final Pattern SECRET_DOUBLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\"(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])+");
	private static final Pattern SECRET_DEEP_ESCAPED_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\{4,16}[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\{4,16}[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\{4,16}'(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])+");
	private static final Pattern SECRET_TRIPLE_ESCAPED_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\{3}[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\{3}[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\{3}'(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^'\\\\\\r\\n]|\\\\{7}'|\\\\{5}'|\\\\\\\\\\\\\\\\|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])+");
	private static final Pattern SECRET_MULTI_ESCAPED_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\\\\\[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\\\\\[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\\\\\'(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^'\\\\\\r\\n]|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])+");
	private static final Pattern SECRET_ESCAPED_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"'])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"'])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?\\\\'(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^'\\\\\\r\\n]|\\\\\\\\\\\\\\\\|\\\\\\\\\\\\'|\\\\\\\\[^'\\\\\\r\\n]|\\\\[^'\\\\\\r\\n])+");
	private static final Pattern SECRET_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?'(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])+");
	private static final Pattern SECRET_DOUBLE_ENC_DOUBLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?%2522(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]+(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^56\\r\\n\\f\\x0b&]|%25[^2\\r\\n\\f\\x0b&]|%252[^26\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}|(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^56\\r\\n\\f\\x0b&]|%25[^2\\r\\n\\f\\x0b&]|%252[^26\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){1,64})(%2522)");
	private static final Pattern SECRET_DOUBLE_ENC_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?%2527(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]+(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^56\\r\\n\\f\\x0b&]|%25[^2\\r\\n\\f\\x0b&]|%252[^67\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}|(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^56\\r\\n\\f\\x0b&]|%25[^2\\r\\n\\f\\x0b&]|%252[^67\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){1,64})(%2527)");
	private static final Pattern SECRET_SINGLE_ENC_DOUBLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?%22(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]+(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^26\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}|(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^26\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){1,64})(%22)");
	private static final Pattern SECRET_SINGLE_ENC_SINGLE_QUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?%27(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]+(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^67\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){0,64}|(?:(?:%[^2\\r\\n\\f\\x0b&]|%2[^67\\r\\n\\f\\x0b&])[^&\\r\\n\\f\\x0b;\"'\\\\\\}\\)\\]%]*){1,64})(%27)");
	private static final Pattern SECRET_UNQUOTED_KV_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"']|%(?:25)?2[27])?(?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:\\\\?[\"']|%(?:25)?2[27])?[A-Za-z0-9_. -]{0,64}(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD]))?(?:\\\\?[\"']|%(?:25)?2[27])?(?:\\\\?\\]|%(?:25)?5[dD])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?(?:%(?:25)?2[27])?(?:(?:Bearer|Basic|Digest|Token|ApiKey|Negotiate|NTLM|OAuth|MAC|Hawk|AWS4-HMAC-SHA256|WECHATPAY2-[A-Z0-9-]+)(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09)))?)(?:[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\[\\}\\)\\]%][^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,128}|(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^bBdD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^bBdD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*(?:(?:\\\\[^\"'\\\\ \\t\\r\\n\\f\\x0b&,;\\}\\)\\]]|%[^25 \\t\\r\\n\\f\\x0b&]|%2[^2567 \\t\\r\\n\\f\\x0b&]|%5[^dD \\t\\r\\n\\f\\x0b&]|%25[^25 \\t\\r\\n\\f\\x0b&]|%252[^267 \\t\\r\\n\\f\\x0b&]|%255[^dD \\t\\r\\n\\f\\x0b&])[^& \\t\\r\\n\\f\\x0b,;\"'\\\\\\}\\)\\]%]*){0,127})");
	private static final Pattern SECRET_GENERIC_AUTH_TAIL_PATTERN = Pattern.compile("(?i)((?:\\\\?[\"'])?authorization(?:\\\\?[\"'])?(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:[:=]|%(?:25)?3[aAdD])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*(?:(?:\\\\?\\[|%(?:25)?5[bB])(?:[ \\t\\f\\x0b]|%(?:25)?(?:20|09))*)?)\\*\\*\\*(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09))(?:(?:[A-Za-z]{0,64}[0-9._~+/-][A-Za-z0-9._~+/-]{4,}|[A-Za-z]{5,}[0-9._~+/-][A-Za-z0-9._~+/-]*)(?:={1,2})?|[A-Za-z]{8,}={1,2})([ \\t\\r\\n,;\"'\\}\\)\\]]|$)");
	private static final Pattern SECRET_BRACKET_PATTERN = Pattern.compile("(?i)((?:password|passwd|pwd|passphrase|jwt|tokens?|access[-_]?token|refresh[-_]?token|access[-_]?key(?:[-_]?id)?|secret|secret[-_]?access[-_]?key|secret[-_]?key|app[-_]?secret|mch[-_]?key|partner[-_]?key|x[-_]?api[-_]?key|api[-_]?key|api[-_]?v3[-_]?key|private[-_]?key|encoding[-_]?aes[-_]?key|aes[-_]?key|rsa[-_]?key|master[-_]?key|encryption[-_]?key|pay[-_]?sig(?:n)?|session[-_]?key|passport[-_]?session[-_]?id|session[-_]?id|js[-_]?code|jsapi[-_]?ticket|ticket|receipt(?:[-_]?data)?|credential|authorization|(?:set[-_]?)?cookies?)\\[)(?:[^\\]\\\\\\r\\n]|\\\\[^\\r\\n])+");
	private static final Pattern SECRET_JWT_PATTERN = Pattern.compile("((?:^|\\\\[nrt]|%(?:25)?(?:2[026789bBcCfF]|0[9adAD]|3[aAbBdDfF]|5[bBcC])|[^A-Za-z0-9_]))eyJ[A-Za-z0-9_-]{10,}(?:\\.|%(?:25)?2[eE])(?:[A-Za-z0-9_-]*(?:\\.|%(?:25)?2[eE])[A-Za-z0-9_-]*(?:\\.|%(?:25)?2[eE])[A-Za-z0-9_-]{8,}(?:\\.|%(?:25)?2[eE])[A-Za-z0-9_-]{8,}|(?:e30[A-Za-z0-9_-]*|e[yw][A-Za-z0-9_-]{5,})(?:\\.|%(?:25)?2[eE])(?:[A-Za-z0-9_-]{10,})?)");
	private static final Pattern SECRET_BARE_BEARER_PATTERN = Pattern.compile("(?i)((?:^|\\\\[nrt]|%(?:25)?(?:2[026789bBcCfF]|0[9adAD]|3[aAbBdDfF]|5[bBcC])|[^A-Za-z0-9_])Bearer(?:[ \\t\\f\\x0b]+|%(?:25)?(?:20|09|2[bB])|\\+))(?:[A-Za-z0-9._~+/=-]{12,}(?:%[0-9A-Fa-f]{2}[A-Za-z0-9._~+/=%-]*)?|[A-Za-z0-9._~+/=-]*%[0-9A-Fa-f]{2}[A-Za-z0-9._~+/=%-]{6,})");
	private static final Pattern SECRET_BARE_SESSION_KEY_PATTERN = Pattern.compile("(?i)((?:^|\\\\[nrt]|%(?:25)?(?:2[026789bBcCfF]|0[9adAD]|3[aAbBdDfF]|5[bBcC])|[^A-Za-z0-9_])(?:passport[_:-]?session[_:-]|session:))[A-Za-z0-9._:-]{8,}");

	private static final Snapshot EMPTY_SNAPSHOT = new Snapshot(null, null, null, null, null, null);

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
	 * 进入完整的请求级日志上下文作用域：无条件快照全部 6 个追踪键旧值，仅覆盖非空参数，
	 * 并在关闭时精确恢复原值（包括作用域内通过 {@code updatePlayer}/{@code updateAccount} 补充的字段）。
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
		Scope scope = Scope.captureCurrent();
		putIfNonNull(KEY_PLAYER_ID, normalizePositiveOrText(playerId));
		putIfNonNull(KEY_ACCOUNT_ID, normalizeText(accountId));
		putIfNonNull(KEY_SERVER_ID, normalizeText(serverId));
		putIfNonNull(KEY_TRACE_ID, normalizeText(traceId));
		putIfNonNull(KEY_MSG_ID, normalizeText(msgId));
		putIfNonNull(KEY_MSG_NAME, normalizeText(msgName));
		return scope;
	}

	/**
	 * 仅将正数玩家 ID 压入当前线程日志上下文；即使 {@code playerId <= 0} 仍快照全部 6 个键，
	 * 确保作用域内调用 {@link #updatePlayer} 或 {@link #updateAccount} 后在退出时能精确回收。
	 *
	 * @param playerId 实体或玩家 ID，大于 0 时写入
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope pushPlayer(long playerId) {
		Scope scope = Scope.captureCurrent();
		if (playerId > 0) {
			ThreadContext.put(KEY_PLAYER_ID, Long.toString(playerId));
		}
		return scope;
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
	 * 以全量覆盖语义进入顶层请求日志上下文：对全部 6 个追踪键执行 {@code setOrRemove}，
	 * 清除复用线程（如 Vert.x EventLoop / Netty IO）上可能残留的旧键值，退出时精确恢复。
	 *
	 * @param playerId  玩家 ID，为空或非正数时清除
	 * @param accountId 账号 ID，为空时清除
	 * @param serverId  逻辑区服 ID，为空时清除
	 * @param traceId   追踪 ID，为空时清除
	 * @param msgId     协议号，为空时清除
	 * @param msgName   协议名/方法名，为空时清除
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope replace(String playerId, String accountId, String serverId, String traceId, String msgId, String msgName) {
		Scope scope = Scope.captureCurrent();
		setOrRemove(KEY_PLAYER_ID, normalizePositiveOrText(playerId));
		setOrRemove(KEY_ACCOUNT_ID, normalizeText(accountId));
		setOrRemove(KEY_SERVER_ID, normalizeText(serverId));
		setOrRemove(KEY_TRACE_ID, normalizeText(traceId));
		setOrRemove(KEY_MSG_ID, normalizeText(msgId));
		setOrRemove(KEY_MSG_NAME, normalizeText(msgName));
		return scope;
	}

	/**
	 * 以全量覆盖语义从跨进程 Header 恢复顶层日志上下文，缺失 {@code traceId} 时生成新值并清除其余空键，
	 * 防止复用工作线程的残留 MDC 污染新请求。
	 *
	 * @param traceId   上游透传的 trace-id
	 * @param playerId  上游透传的 x-player-id
	 * @param accountId 上游透传的 x-account-id
	 * @param serverId  上游透传的 x-server-id
	 * @param msgId     当前协议号或方法标识
	 * @param msgName   当前协议名或 RPC 方法名
	 * @return 可自动恢复原上下文的作用域对象
	 */
	public static Scope replaceFromHeaders(String traceId, String playerId, String accountId, String serverId, String msgId, String msgName) {
		String effectiveTraceId = normalizeText(traceId);
		if (effectiveTraceId == null) {
			effectiveTraceId = newTraceId();
		}
		return replace(playerId, accountId, serverId, effectiveTraceId, msgId, msgName);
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
	 * 捕获当前线程的全部 6 个日志追踪键，生成可跨线程/异步回调透传的不可变快照。
	 *
	 * @return 当前线程日志上下文快照
	 */
	public static Snapshot capture() {
		return new Snapshot(
				ThreadContext.get(KEY_PLAYER_ID),
				ThreadContext.get(KEY_ACCOUNT_ID),
				ThreadContext.get(KEY_SERVER_ID),
				ThreadContext.get(KEY_TRACE_ID),
				ThreadContext.get(KEY_MSG_ID),
				ThreadContext.get(KEY_MSG_NAME));
	}

	/**
	 * 返回全部 6 个追踪键均为空的共享不可变快照；挂载后可清除工作线程残留的 MDC 字段并在退出时精确还原。
	 *
	 * @return 空日志上下文快照
	 */
	public static Snapshot emptySnapshot() {
		return EMPTY_SNAPSHOT;
	}

	/**
	 * 使用当前线程的日志上下文快照包装 {@link Runnable}，便于跨异步回调透传追踪字段。
	 *
	 * @param task 待包装任务
	 * @return 带有上下文恢复语义的包装任务
	 */
	public static Runnable wrap(Runnable task) {
		return capture().wrap(task);
	}

	/**
	 * 对敏感凭据做本地日志分段脱敏（8 位及以下掩码为 {@code ***}，9~15 位保留前 2 后 2 位，
	 * 16 位及以上保留前 4 后 4 位），避免明文落入应用磁盘文件或短密钥暴露比例过高。
	 *
	 * @param raw 原始凭据字符串
	 * @return 脱敏后的字符串
	 */
	public static String maskSecret(String raw) {
		if (raw == null || raw.isEmpty()) {
			return raw;
		}
		String sanitized = stripControlChars(raw);
		int len = sanitized.length();
		if (len == 0) {
			return "";
		}
		if (len <= 8) {
			return "***";
		}
		if (len <= 15) {
			return sanitized.substring(0, 2) + "***" + sanitized.substring(len - 2);
		}
		return sanitized.substring(0, 4) + "***" + sanitized.substring(len - 4);
	}

	/**
	 * 对协议体、错误文本或 JSON/KV/PEM/URL 片段做本地敏感字段脱敏，
	 * 与 Vector VRL / log-mcp 保持规则口径一致，避免凭据明文落入本地磁盘。
	 *
	 * @param text 原始日志文本
	 * @return 脱敏后的文本
	 */
	public static String maskSensitiveText(String text) {
		if (text == null || text.isEmpty() || !mayContainSensitiveData(text)) {
			return text;
		}
		String masked = SECRET_PEM_KEY_PATTERN.matcher(text).replaceAll("$1***$2");
		masked = SECRET_URL_USERINFO_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_ENCODED_URL_USERINFO_SINGLE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_ENCODED_URL_USERINFO_DOUBLE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_QUOTED_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_ESCAPED_QUOTED_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_ESCAPED_SINGLE_QUOTED_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_PLAIN_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_NESTED_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_DOUBLE_ENC_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_SINGLE_ENC_LIST_VALUE_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_STRUCTURED_AUTH_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_DEEP_ESCAPED_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_TRIPLE_ESCAPED_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_MULTI_ESCAPED_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_ESCAPED_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_MULTI_COOKIE_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_DOUBLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_DEEP_ESCAPED_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_TRIPLE_ESCAPED_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_MULTI_ESCAPED_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_ESCAPED_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_DOUBLE_ENC_DOUBLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_DOUBLE_ENC_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_SINGLE_ENC_DOUBLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_SINGLE_ENC_SINGLE_QUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_UNQUOTED_KV_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_GENERIC_AUTH_TAIL_PATTERN.matcher(masked).replaceAll("$1***$2");
		masked = SECRET_BRACKET_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_JWT_PATTERN.matcher(masked).replaceAll("$1***");
		masked = SECRET_BARE_BEARER_PATTERN.matcher(masked).replaceAll("$1***");
		return SECRET_BARE_SESSION_KEY_PATTERN.matcher(masked).replaceAll("$1***");
	}

	private static final int MAX_MASKED_STACK_CHARS = 16384;
	private static final int MAX_MASKED_STACK_BUFFER_CHARS = MAX_MASKED_STACK_CHARS * 2;

	/**
	 * 有界字符缓冲 {@link java.io.Writer}，在 {@link Throwable#printStackTrace(java.io.PrintWriter)} 展开期间
	 * 即硬封顶字符数，防止超大异常消息或超深 cause 链在脱敏前触发堆分配与正则 CPU 尖峰。
	 */
	private static final class BoundedStringWriter extends java.io.Writer {
		private final StringBuilder buf;
		private final int limit;
		private boolean truncated;

		BoundedStringWriter(int limit) {
			this.buf = new StringBuilder(Math.min(limit, 2048));
			this.limit = limit;
		}

		@Override
		public void write(char[] cbuf, int off, int len) {
			if (len <= 0 || truncated) {
				if (len > 0) {
					truncated = true;
				}
				return;
			}
			int remaining = limit - buf.length();
			if (remaining <= 0) {
				truncated = true;
				return;
			}
			if (len > remaining) {
				buf.append(cbuf, off, remaining);
				truncated = true;
			} else {
				buf.append(cbuf, off, len);
			}
		}

		@Override
		public void write(String str, int off, int len) {
			if (len <= 0 || truncated) {
				if (len > 0) {
					truncated = true;
				}
				return;
			}
			int remaining = limit - buf.length();
			if (remaining <= 0) {
				truncated = true;
				return;
			}
			if (len > remaining) {
				buf.append(str, off, off + remaining);
				truncated = true;
			} else {
				buf.append(str, off, off + len);
			}
		}

		@Override
		public void flush() {
		}

		@Override
		public void close() {
		}

		boolean isTruncated() {
			return truncated;
		}

		@Override
		public String toString() {
			return buf.toString();
		}
	}

	/**
	 * 将异常堆栈格式化并执行敏感信息脱敏，供含密钥 URL 的 HTTP/令牌刷新异常日志使用，
	 * 避免原始 {@link Throwable} 经 Log4j2 直接落盘明文凭据；同时限制最大输出长度，防止深层异常撑爆单条日志。
	 *
	 * @param throwable 异常对象
	 * @return 脱敏并控长后的堆栈文本
	 */
	public static String formatMaskedThrowable(Throwable throwable) {
		if (throwable == null) {
			return "";
		}
		BoundedStringWriter sw = new BoundedStringWriter(MAX_MASKED_STACK_BUFFER_CHARS);
		throwable.printStackTrace(new java.io.PrintWriter(sw));
		String masked = maskSensitiveText(sw.toString());
		if (masked.length() > MAX_MASKED_STACK_CHARS) {
			return masked.substring(0, MAX_MASKED_STACK_CHARS) + "\n... (truncated)";
		}
		if (sw.isTruncated()) {
			return masked + "\n... (truncated)";
		}
		return masked;
	}

	static boolean mayContainSensitiveData(String text) {
		if (text.indexOf("eyJ") >= 0
				|| containsIgnoreCase(text, "-----begin")
				|| containsIgnoreCase(text, "bearer")
				|| containsIgnoreCase(text, "sess")) {
			return true;
		}
		boolean hasKvDelim = false;
		boolean hasAt = false;
		boolean hasPct = false;
		int len = text.length();
		for (int i = 0; i < len; i++) {
			char c = text.charAt(i);
			if (c == ':' || c == '=' || c == '[') {
				hasKvDelim = true;
			} else if (c == '%') {
				hasKvDelim = true;
				hasPct = true;
			} else if (c == '@') {
				hasAt = true;
			}
		}
		if (hasAt && (text.indexOf(":/") >= 0 || text.indexOf(":\\") >= 0
				|| (hasPct && (containsIgnoreCase(text, ":%2f") || containsIgnoreCase(text, ":%252f")
						|| containsIgnoreCase(text, "%3a/") || containsIgnoreCase(text, "%3a\\")
						|| containsIgnoreCase(text, "%3a%2f") || containsIgnoreCase(text, "%3a%252f")
						|| containsIgnoreCase(text, "%253a/") || containsIgnoreCase(text, "%253a\\")
						|| containsIgnoreCase(text, "%253a%2f") || containsIgnoreCase(text, "%253a%252f"))))) {
			return true;
		}
		if (hasPct && (containsIgnoreCase(text, "%40") || containsIgnoreCase(text, "%2540"))) {
			return true;
		}
		if (!hasKvDelim) {
			return false;
		}
		return containsIgnoreCase(text, "pass")
				|| containsIgnoreCase(text, "pwd")
				|| containsIgnoreCase(text, "jwt")
				|| containsIgnoreCase(text, "tok")
				|| containsIgnoreCase(text, "sec")
				|| containsIgnoreCase(text, "key")
				|| containsIgnoreCase(text, "sig")
				|| containsIgnoreCase(text, "code")
				|| containsIgnoreCase(text, "tick")
				|| containsIgnoreCase(text, "rece")
				|| containsIgnoreCase(text, "cred")
				|| containsIgnoreCase(text, "auth")
				|| containsIgnoreCase(text, "cook");
	}

	private static boolean containsIgnoreCase(String text, String needle) {
		int max = text.length() - needle.length();
		for (int i = 0; i <= max; i++) {
			if (text.regionMatches(true, i, needle, 0, needle.length())) {
				return true;
			}
		}
		return false;
	}

	private static String stripControlChars(String raw) {
		int len = raw.length();
		StringBuilder sb = null;
		for (int i = 0; i < len; i++) {
			char c = raw.charAt(i);
			if (c < 0x20 || c == 0x7F) {
				if (sb == null) {
					sb = new StringBuilder(len);
					sb.append(raw, 0, i);
				}
			} else if (sb != null) {
				sb.append(c);
			}
		}
		return sb != null ? sb.toString() : raw;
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

	/**
	 * 读取当前线程的 msg_id。
	 *
	 * @return 当前 msg_id，未设置时返回 null
	 */
	public static String currentMsgId() {
		return normalizeText(ThreadContext.get(KEY_MSG_ID));
	}

	/**
	 * 读取当前线程的 msg_name。
	 *
	 * @return 当前 msg_name，未设置时返回 null
	 */
	public static String currentMsgName() {
		return normalizeText(ThreadContext.get(KEY_MSG_NAME));
	}

	private static void putIfNonNull(String key, String value) {
		if (value != null) {
			ThreadContext.put(key, value);
		}
	}

	private static void setOrRemove(String key, String value) {
		if (value == null) {
			if (ThreadContext.containsKey(key)) {
				ThreadContext.remove(key);
			}
		} else if (!value.equals(ThreadContext.get(key))) {
			ThreadContext.put(key, value);
		}
	}

	private static String normalizeText(String raw) {
		if (raw == null) {
			return null;
		}
		String sanitized = stripControlChars(raw).trim();
		if (sanitized.isEmpty()) {
			return null;
		}
		return sanitized.length() > MAX_MDC_TEXT_LENGTH ? sanitized.substring(0, MAX_MDC_TEXT_LENGTH) : sanitized;
	}

	private static String normalizePositiveOrText(String raw) {
		String text = normalizeText(raw);
		if (text == null || "0".equals(text)) {
			return null;
		}
		char first = text.charAt(0);
		if (first == '-' || first == '0' || first == '+') {
			try {
				if (Long.parseLong(text) <= 0) {
					return null;
				}
			} catch (NumberFormatException ignored) {
				// 非纯数字标识按文本保留
			}
		}
		return text;
	}

	/**
	 * 不可变的日志上下文快照，用于在异步回调或跨线程投递时精确还原全部 6 个追踪键。
	 */
	public static final class Snapshot {
		private final String playerId;
		private final String accountId;
		private final String serverId;
		private final String traceId;
		private final String msgId;
		private final String msgName;

		private Snapshot(String playerId, String accountId, String serverId, String traceId, String msgId, String msgName) {
			this.playerId = playerId;
			this.accountId = accountId;
			this.serverId = serverId;
			this.traceId = traceId;
			this.msgId = msgId;
			this.msgName = msgName;
		}

		/**
		 * 判断快照中的全部 6 个追踪键是否均为空。
		 *
		 * @return 全部为空返回 true，否则返回 false
		 */
		public boolean isEmpty() {
			return playerId == null
					&& accountId == null
					&& serverId == null
					&& traceId == null
					&& msgId == null
					&& msgName == null;
		}

		/**
		 * 将当前快照精确应用到调用线程（快照中为空的键会从当前线程清除，防止串号），
		 * 并在返回的作用域关闭时恢复调用线程原有的 6 个追踪键。
		 *
		 * @return 可自动恢复调用线程原上下文的作用域对象
		 */
		public Scope attach() {
			Scope scope = Scope.captureCurrent();
			setOrRemove(KEY_PLAYER_ID, playerId);
			setOrRemove(KEY_ACCOUNT_ID, accountId);
			setOrRemove(KEY_SERVER_ID, serverId);
			setOrRemove(KEY_TRACE_ID, traceId);
			setOrRemove(KEY_MSG_ID, msgId);
			setOrRemove(KEY_MSG_NAME, msgName);
			return scope;
		}

		/**
		 * 面向实体邮箱任务挂载快照：保留调用方的 trace_id/server_id/msg_id/msg_name 等追踪字段；
		 * 当 {@code entityId > 0} 时确保 {@code player_id} 为目标实体 ID（避免调用方 player_id 为空时
		 * 反向清空邮箱自带的 player_id，或跨玩家投递时把源玩家的 player_id/account_id 串号到目标实体）。
		 *
		 * @param entityId 目标实体/玩家 ID
		 * @return 可自动恢复调用线程原上下文的作用域对象
		 */
		public Scope attachForEntity(long entityId) {
			Scope scope = Scope.captureCurrent();
			String effectivePlayerId = entityId > 0 ? Long.toString(entityId) : playerId;
			String effectiveAccountId = (entityId > 0 && playerId != null && !playerId.equals(effectivePlayerId))
					? null : accountId;
			setOrRemove(KEY_PLAYER_ID, effectivePlayerId);
			setOrRemove(KEY_ACCOUNT_ID, effectiveAccountId);
			setOrRemove(KEY_SERVER_ID, serverId);
			setOrRemove(KEY_TRACE_ID, traceId);
			setOrRemove(KEY_MSG_ID, msgId);
			setOrRemove(KEY_MSG_NAME, msgName);
			return scope;
		}

		/**
		 * 包装 {@link Runnable}，执行期间挂载快照并在结束时恢复目标线程原上下文。
		 *
		 * @param task 待执行任务
		 * @return 包装后的任务
		 */
		public Runnable wrap(Runnable task) {
			return () -> {
				try (Scope scope = attach()) {
					task.run();
				}
			};
		}

		/**
		 * 包装 {@link Callable}，执行期间挂载快照并在结束时恢复目标线程原上下文。
		 *
		 * @param task 待执行任务
		 * @param <T>  返回值类型
		 * @return 包装后的任务
		 */
		public <T> Callable<T> wrapCallable(Callable<T> task) {
			return () -> {
				try (Scope scope = attach()) {
					return task.call();
				}
			};
		}

		/**
		 * 包装 {@link Consumer}，执行期间挂载快照并在结束时恢复目标线程原上下文。
		 *
		 * @param consumer 待执行回调
		 * @param <T>      回调参数类型
		 * @return 包装后的回调
		 */
		public <T> Consumer<T> wrapConsumer(Consumer<T> consumer) {
			return value -> {
				try (Scope scope = attach()) {
					consumer.accept(value);
				}
			};
		}

		/**
		 * 包装 {@link BiConsumer}，执行期间挂载快照并在结束时恢复目标线程原上下文。
		 *
		 * @param consumer 待执行双参回调
		 * @param <T>      第一参数类型
		 * @param <U>      第二参数类型
		 * @return 包装后的双参回调
		 */
		public <T, U> BiConsumer<T, U> wrapBiConsumer(BiConsumer<T, U> consumer) {
			return (first, second) -> {
				try (Scope scope = attach()) {
					consumer.accept(first, second);
				}
			};
		}

		/**
		 * 包装 {@link Function}，执行期间挂载快照并在结束时恢复目标线程原上下文（适配 Vert.x {@code Future.compose/map}）。
		 *
		 * @param function 待执行函数
		 * @param <T>      输入参数类型
		 * @param <R>      返回值类型
		 * @return 包装后的函数
		 */
		public <T, R> Function<T, R> wrapFunction(Function<T, R> function) {
			return value -> {
				try (Scope scope = attach()) {
					return function.apply(value);
				}
			};
		}
	}

	/**
	 * 可嵌套的 MDC 上下文作用域，使用定长字段快照全部 6 个追踪键，避免热路径 Map 扩容与节点分配。
	 */
	public static final class Scope implements AutoCloseable {
		private final String prevPlayerId;
		private final String prevAccountId;
		private final String prevServerId;
		private final String prevTraceId;
		private final String prevMsgId;
		private final String prevMsgName;
		private boolean closed;

		private Scope(String prevPlayerId, String prevAccountId, String prevServerId,
				String prevTraceId, String prevMsgId, String prevMsgName) {
			this.prevPlayerId = prevPlayerId;
			this.prevAccountId = prevAccountId;
			this.prevServerId = prevServerId;
			this.prevTraceId = prevTraceId;
			this.prevMsgId = prevMsgId;
			this.prevMsgName = prevMsgName;
		}

		private static Scope captureCurrent() {
			return new Scope(
					ThreadContext.get(KEY_PLAYER_ID),
					ThreadContext.get(KEY_ACCOUNT_ID),
					ThreadContext.get(KEY_SERVER_ID),
					ThreadContext.get(KEY_TRACE_ID),
					ThreadContext.get(KEY_MSG_ID),
					ThreadContext.get(KEY_MSG_NAME));
		}

		@Override
		public void close() {
			if (closed) {
				return;
			}
			closed = true;
			setOrRemove(KEY_PLAYER_ID, prevPlayerId);
			setOrRemove(KEY_ACCOUNT_ID, prevAccountId);
			setOrRemove(KEY_SERVER_ID, prevServerId);
			setOrRemove(KEY_TRACE_ID, prevTraceId);
			setOrRemove(KEY_MSG_ID, prevMsgId);
			setOrRemove(KEY_MSG_NAME, prevMsgName);
		}
	}
}
