package cn.game.games.net.game.gm.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchState;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * M3 生产沙箱 iframe 自定义 HTML 运维面板服务：
 * <ul>
 *   <li>与开发期 {@link GmConsolePanelLoader} 完全物理隔离，由独立 Fail-Closed 开关 {@code gm.ops.customPanelEnabled}（默认 false）控制；</li>
 *   <li>面板载荷随热补丁 JAR 的 {@code META-INF/ops-panels/<panelId>.html} 打包分发，受补丁 SHA-256 完整性保护；</li>
 *   <li>加载期执行严格静态净化：体积 &lt;= {@code gm.ops.customPanelMaxBytes}（默认 512KB），严禁外部脚本/样式/iframe/object/embed/base/meta refresh/javascript: URI 及外部 URL；</li>
 *   <li>签发 60s 短效一次性 Ticket（绑定 patchId + panelId + expectedPatchSha256 + operator + channelNonce + repairIds），
 *       消费时原子 {@code remove}（单次消费即失效）并注入双重严格 CSP（HTTP Header + HTML meta）。</li>
 * </ul>
 *
 * @author shuyongqiang
 */
public class OpsCustomPanelService {

	public static final String PANEL_ENTRY_PREFIX = "META-INF/ops-panels/";
	public static final Pattern PANEL_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");
	public static final long DEFAULT_TICKET_TTL_MS = 60_000L;
	private static final int MAX_RETAINED_TICKETS = 256;

	public static final String STRICT_CSP_POLICY =
			"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
					+ "img-src data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-ancestors 'self'";

	private static final Pattern SCRIPT_SRC_PATTERN = Pattern.compile(
			"<\\s*script\\b[^>]*\\bsrc\\s*=", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern LINK_TAG_PATTERN = Pattern.compile(
			"<\\s*link\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern FORBIDDEN_TAG_PATTERN = Pattern.compile(
			"<\\s*(iframe|frame|frameset|object|embed|applet|base|portal)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern META_REFRESH_PATTERN = Pattern.compile(
			"<\\s*meta\\b[^>]*http-equiv\\s*=\\s*['\"]?\\s*refresh\\b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern JAVASCRIPT_URI_PATTERN = Pattern.compile(
			"\\b(javascript|vbscript)\\s*:", Pattern.CASE_INSENSITIVE);
	private static final Pattern EXTERNAL_ATTR_URL_PATTERN = Pattern.compile(
			"\\b(src|href|action|formaction|poster|data|srcdoc)\\s*=\\s*['\"]?\\s*(https?:|//|ftp:|ws:|wss:)",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern CSS_EXTERNAL_URL_PATTERN = Pattern.compile(
			"url\\s*\\(\\s*['\"]?\\s*(https?:|//)", Pattern.CASE_INSENSITIVE);
	private static final Pattern HEAD_OPEN_PATTERN = Pattern.compile("<\\s*head\\b[^>]*>", Pattern.CASE_INSENSITIVE);
	private static final Pattern HTML_OPEN_PATTERN = Pattern.compile("<\\s*html\\b[^>]*>", Pattern.CASE_INSENSITIVE);

	private static volatile OpsCustomPanelService instance;

	private final SecureRandom secureRandom = new SecureRandom();
	private final ConcurrentHashMap<String, PanelTicket> tickets = new ConcurrentHashMap<>();
	private final HotRepairPatchRegistry customRegistry;
	private final long ticketTtlMs;

	public OpsCustomPanelService() {
		this(null, DEFAULT_TICKET_TTL_MS);
	}

	public OpsCustomPanelService(HotRepairPatchRegistry registry, long ticketTtlMs) {
		this.customRegistry = registry;
		this.ticketTtlMs = ticketTtlMs > 0 ? ticketTtlMs : DEFAULT_TICKET_TTL_MS;
	}

	public static OpsCustomPanelService getInstance() {
		OpsCustomPanelService current = instance;
		if (current == null) {
			synchronized (OpsCustomPanelService.class) {
				current = instance;
				if (current == null) {
					current = new OpsCustomPanelService();
					instance = current;
				}
			}
		}
		return current;
	}

	protected HotRepairPatchRegistry getPatchRegistry() {
		return customRegistry != null ? customRegistry : HotRepairPatchRegistry.getInstance();
	}

	/**
	 * 静态校验自定义面板 ID 与 HTML 载荷（用于 JAR 预扫描与在线源码编译打包阶段）
	 *
	 * @param panelId 面板 ID（不含 .html 后缀）
	 * @param htmlBytes UTF-8 字节数组
	 * @return 校验通过后的 HTML 文本
	 */
	public static String validateAndDecodePanelHtml(String panelId, byte[] htmlBytes) {
		if (panelId == null || panelId.isBlank() || !PANEL_ID_PATTERN.matcher(panelId.trim()).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"非法自定义运维面板 panelId（须匹配 ^[a-zA-Z0-9._-]{1,64}$）: " + panelId);
		}
		if (htmlBytes == null || htmlBytes.length == 0) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板 HTML 不能为空: " + panelId);
		}
		long maxBytes = GmSecurityPolicy.resolveOpsCustomPanelMaxBytes();
		if (htmlBytes.length > maxBytes) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板体积超出上限: panelId=" + panelId + ", size=" + htmlBytes.length + ", max=" + maxBytes);
		}
		String html = new String(htmlBytes, StandardCharsets.UTF_8);
		validatePanelHtmlContent(panelId.trim(), html);
		return html;
	}

	/**
	 * 对 HTML 文本执行严格静态安全检查（禁止外链脚本、外部样式、嵌套 iframe/object/embed/base、meta refresh 与 javascript: URI）
	 */
	public static void validatePanelHtmlContent(String panelId, String html) {
		if (html == null || html.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "自定义运维面板内容为空: " + panelId);
		}
		byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
		long maxBytes = GmSecurityPolicy.resolveOpsCustomPanelMaxBytes();
		if (bytes.length > maxBytes) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板体积超出上限: panelId=" + panelId + ", size=" + bytes.length + ", max=" + maxBytes);
		}
		if (SCRIPT_SRC_PATTERN.matcher(html).find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止引用外部脚本 (<script src=...>): " + panelId);
		}
		if (LINK_TAG_PATTERN.matcher(html).find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止使用 <link> 加载外部资源: " + panelId);
		}
		Matcher forbiddenTag = FORBIDDEN_TAG_PATTERN.matcher(html);
		if (forbiddenTag.find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止包含危险标签 <" + forbiddenTag.group(1) + ">: " + panelId);
		}
		if (META_REFRESH_PATTERN.matcher(html).find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止使用 <meta http-equiv=\"refresh\">: " + panelId);
		}
		if (JAVASCRIPT_URI_PATTERN.matcher(html).find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止包含 javascript:/vbscript: URI: " + panelId);
		}
		if (EXTERNAL_ATTR_URL_PATTERN.matcher(html).find() || CSS_EXTERNAL_URL_PATTERN.matcher(html).find()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"自定义运维面板禁止引用外部 HTTP/HTTPS/协议相对 URL（仅允许内联与 data: 图片）: " + panelId);
		}
	}

	/**
	 * 签发 60s 短效一次性面板访问 Ticket（仅 ADMIN 路由调用；绝不将 channelNonce 或 X-GM-Token 拼入 URL）
	 */
	public Map<String, Object> issueTicket(String patchId, String panelId, String operator) {
		if (!GmSecurityPolicy.isOpsCustomPanelEnabled()) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow.getId(),
					"生产沙箱自定义运维面板开关未启用 (gm.ops.customPanelEnabled=false)");
		}
		if (patchId == null || patchId.isBlank() || panelId == null || panelId.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "patchId 与 panelId 不能为空");
		}
		String cleanPatchId = patchId.trim();
		String cleanPanelId = panelId.trim();
		if (!PANEL_ID_PATTERN.matcher(cleanPanelId).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法 panelId: " + cleanPanelId);
		}

		HotRepairPatchBundle bundle = getPatchRegistry().findBundle(cleanPatchId);
		if (bundle == null || bundle.getState() != HotRepairPatchState.ACTIVE) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"目标热补丁不存在或未处于 ACTIVE 状态: " + cleanPatchId);
		}
		String panelHtml = bundle.getCustomPanelHtml(cleanPanelId);
		if (panelHtml == null) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"热补丁 " + cleanPatchId + " 未包含自定义面板: " + cleanPanelId);
		}

		pruneExpiredTickets();
		String ticketId = generateHexToken(24);
		String channelNonce = generateHexToken(24);
		long now = System.currentTimeMillis();
		long expiresAt = now + ticketTtlMs;
		String cleanOp = (operator != null && !operator.isBlank()) ? operator.trim() : "system";

		PanelTicket ticket = new PanelTicket(
				ticketId,
				bundle.getPatchId(),
				cleanPanelId,
				bundle.getSha256(),
				cleanOp,
				channelNonce,
				bundle.getRepairIds(),
				expiresAt);
		tickets.put(ticketId, ticket);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("ticket", ticketId);
		result.put("panelUrl", "/gm-console/ops-panels/" + bundle.getPatchId() + "/" + cleanPanelId + "?ticket=" + ticketId);
		result.put("patchId", bundle.getPatchId());
		result.put("panelId", cleanPanelId);
		result.put("expectedPatchSha256", bundle.getSha256());
		result.put("channelNonce", channelNonce);
		result.put("repairIds", bundle.getRepairIds());
		result.put("expiresAtEpochMs", expiresAt);
		result.put("ttlMs", ticketTtlMs);
		return result;
	}

	/**
	 * 原子消费一次性 Ticket 并渲染注入严格 meta CSP 的自定义面板 HTML。
	 * 任何开关关闭、ticket 不存在/已消费/已过期、patchId/panelId 不匹配、补丁不再 ACTIVE 或 SHA-256 漂移均抛出拒绝异常（HTTP 403）。
	 */
	public RenderedPanel consumeTicketAndRender(String patchId, String panelId, String ticketId) {
		if (!GmSecurityPolicy.isOpsCustomPanelEnabled()) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow.getId(),
					"生产沙箱自定义运维面板开关未启用 (gm.ops.customPanelEnabled=false)");
		}
		if (ticketId == null || ticketId.isBlank() || patchId == null || patchId.isBlank() || panelId == null || panelId.isBlank()) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "缺少有效的自定义面板一次性访问 ticket");
		}
		// 原子消费（getAndDelete）：同一 ticket 绝对不可被使用第二次
		PanelTicket ticket = tickets.remove(ticketId.trim());
		if (ticket == null) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "自定义面板 ticket 无效或已被消费");
		}
		if (System.currentTimeMillis() > ticket.expiresAtEpochMs()) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "自定义面板 ticket 已过期，请重新签发");
		}
		if (!ticket.patchId().equals(patchId.trim()) || !ticket.panelId().equals(panelId.trim())) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "自定义面板 ticket 与目标 patchId/panelId 不匹配");
		}

		HotRepairPatchBundle bundle = getPatchRegistry().findBundle(ticket.patchId());
		if (bundle == null || bundle.getState() != HotRepairPatchState.ACTIVE) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "目标热补丁已卸载或不再 ACTIVE，拒绝渲染面板");
		}
		if (!MessageDigest.isEqual(
				ticket.expectedPatchSha256().getBytes(StandardCharsets.UTF_8),
				bundle.getSha256().getBytes(StandardCharsets.UTF_8))) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "目标热补丁 SHA-256 已漂移，拒绝渲染面板");
		}
		String rawHtml = bundle.getCustomPanelHtml(ticket.panelId());
		if (rawHtml == null) {
			throw new LogicException(ErrorMsgEnum.gm_not.getId(), "目标自定义面板不存在: " + ticket.panelId());
		}
		// 二次防御性静态校验
		validatePanelHtmlContent(ticket.panelId(), rawHtml);
		String wrappedHtml = injectMetaCsp(rawHtml);
		return new RenderedPanel(wrappedHtml, STRICT_CSP_POLICY, ticket.patchId(), ticket.panelId(), bundle.getSha256());
	}

	/**
	 * 安全探测或补全 {@code <head>} 并注入严格 {@code <meta http-equiv="Content-Security-Policy">}
	 */
	public static String injectMetaCsp(String rawHtml) {
		String metaTag = "<meta http-equiv=\"Content-Security-Policy\" content=\"" + STRICT_CSP_POLICY + "\">";
		Matcher headMatcher = HEAD_OPEN_PATTERN.matcher(rawHtml);
		if (headMatcher.find()) {
			return rawHtml.substring(0, headMatcher.end()) + "\n" + metaTag + "\n" + rawHtml.substring(headMatcher.end());
		}
		Matcher htmlMatcher = HTML_OPEN_PATTERN.matcher(rawHtml);
		if (htmlMatcher.find()) {
			return rawHtml.substring(0, htmlMatcher.end())
					+ "\n<head><meta charset=\"UTF-8\">" + metaTag + "</head>\n"
					+ rawHtml.substring(htmlMatcher.end());
		}
		return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">" + metaTag + "</head><body>\n"
				+ rawHtml + "\n</body></html>";
	}

	public void clearForTest() {
		tickets.clear();
	}

	private void pruneExpiredTickets() {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<String, PanelTicket>> it = tickets.entrySet().iterator();
		while (it.hasNext()) {
			if (it.next().getValue().expiresAtEpochMs() <= now) {
				it.remove();
			}
		}
		if (tickets.size() >= MAX_RETAINED_TICKETS) {
			Iterator<String> keys = tickets.keySet().iterator();
			while (tickets.size() >= MAX_RETAINED_TICKETS && keys.hasNext()) {
				keys.next();
				keys.remove();
			}
		}
	}

	private String generateHexToken(int numBytes) {
		byte[] bytes = new byte[numBytes];
		secureRandom.nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}

	public record PanelTicket(
			String ticketId,
			String patchId,
			String panelId,
			String expectedPatchSha256,
			String operator,
			String channelNonce,
			List<String> repairIds,
			long expiresAtEpochMs) {
	}

	public record RenderedPanel(
			String html,
			String cspHeader,
			String patchId,
			String panelId,
			String patchSha256) {
	}
}
