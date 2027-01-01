package cn.game.games.net.game.gm;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.ConfigService;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.games.cache.entity.Player;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * GM统一安全策略基线，负责RunMode准入、0x77协议权限与HTTP运维配置读取
 *
 * @author shuyongqiang
 */
public final class GmSecurityPolicy {

	private static final Logger log = LoggerFactory.getLogger(GmSecurityPolicy.class);

	public static final String PROP_HTTP_ENABLED = "gm.http.enabled";
	public static final String PROP_HTTP_PORT = "gm.http.port";
	public static final String PROP_HTTP_HOST = "gm.http.host";
	public static final String PROP_REQUIRE_AUTH = "gm.http.requireAuth";
	public static final String PROP_OPS_TOKEN = "gm.http.opsToken";
	public static final String PROP_TOKEN = "gm.http.token";
	public static final String PROP_RBAC_TOKENS = "gm.http.rbacTokens";
	public static final String PROP_REPAIR_PATCH_ENABLED = "gm.repair.patchEnabled";
	public static final String PROP_REPAIR_PATCH_DIR = "gm.repair.patchDir";
	public static final String PROP_REPAIR_PATCH_PACKAGE_PREFIX = "gm.repair.patchPackagePrefix";
	public static final String PROP_REPAIR_PATCH_MAX_BYTES = "gm.repair.patchMaxBytes";
	public static final String PROP_HOTUPDATE_ENABLED = "gm.hotupdate.enabled";
	public static final String PROP_HOTUPDATE_DIR = "gm.hotupdate.dir";
	public static final String PROP_HOTUPDATE_ALLOWED_PACKAGES = "gm.hotupdate.allowedPackages";
	public static final String PROP_HOTUPDATE_MAX_BYTES = "gm.hotupdate.maxBytes";
	public static final String PROP_HOTUPDATE_MAX_HISTORY_PER_CLASS = "gm.hotupdate.maxHistoryPerClass";
	public static final String PROP_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES = "gm.hotupdate.maxSnapshotCacheBytes";
	public static final String PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH = "gm.hotupdate.allowDynamicAttach";
	public static final String PROP_OPS_SCREENING_ENABLED = "gm.ops.screeningEnabled";
	public static final String PROP_OPS_SCREENING_MAX_SCAN_ROWS = "gm.ops.screeningMaxScanRows";
	public static final String PROP_OPS_SCREENING_MAX_MATCHES = "gm.ops.screeningMaxMatches";
	public static final String PROP_OPS_SCREENING_MIN_THROTTLE_MS = "gm.ops.screeningMinThrottleMs";
	public static final String PROP_OPS_SCREENING_TIMEOUT_MS = "gm.ops.screeningTimeoutMs";
	public static final String PROP_REPAIR_RESOURCE_MAX_DELTA = "gm.repair.resourceMaxDelta";
	public static final String PROP_REPAIR_MEGA_JOB_MAX_PLAYERS = "gm.repair.megaJobMaxPlayers";
	public static final String PROP_HTTP_ALLOWED_ORIGINS = "gm.http.allowedOrigins";
	public static final String PROP_REPAIR_SOURCE_COMPILE_ENABLED = "gm.repair.sourceCompileEnabled";
	public static final String PROP_REPAIR_DUAL_APPROVAL_REQUIRED = "gm.repair.dualApprovalRequired";
	public static final String PROP_REPAIR_ARTIFACT_MAX_BYTES = "gm.repair.artifactMaxBytes";
	public static final String PROP_REPAIR_ARTIFACT_REDIS_TTL_MINUTES = "gm.repair.artifactRedisTtlMinutes";
	public static final String PROP_OPS_CUSTOM_PANEL_ENABLED = "gm.ops.customPanelEnabled";
	public static final String PROP_OPS_CUSTOM_PANEL_MAX_BYTES = "gm.ops.customPanelMaxBytes";
	public static final String ENV_HTTP_ENABLED = "GM_HTTP_ENABLED";
	public static final String ENV_HTTP_PORT = "GM_HTTP_PORT";
	public static final String ENV_HTTP_HOST = "GM_HTTP_HOST";
	public static final String ENV_REQUIRE_AUTH = "GM_HTTP_REQUIRE_AUTH";
	public static final String ENV_OPS_TOKEN = "GM_HTTP_OPS_TOKEN";
	public static final String ENV_TOKEN = "GM_HTTP_TOKEN";
	public static final String ENV_RBAC_TOKENS = "GM_HTTP_RBAC_TOKENS";
	public static final String ENV_REPAIR_PATCH_ENABLED = "GM_REPAIR_PATCH_ENABLED";
	public static final String ENV_REPAIR_PATCH_DIR = "GM_REPAIR_PATCH_DIR";
	public static final String ENV_REPAIR_PATCH_PACKAGE_PREFIX = "GM_REPAIR_PATCH_PACKAGE_PREFIX";
	public static final String ENV_REPAIR_PATCH_MAX_BYTES = "GM_REPAIR_PATCH_MAX_BYTES";
	public static final String ENV_HOTUPDATE_ENABLED = "GM_HOTUPDATE_ENABLED";
	public static final String ENV_HOTUPDATE_DIR = "GM_HOTUPDATE_DIR";
	public static final String ENV_HOTUPDATE_ALLOWED_PACKAGES = "GM_HOTUPDATE_ALLOWED_PACKAGES";
	public static final String ENV_HOTUPDATE_MAX_BYTES = "GM_HOTUPDATE_MAX_BYTES";
	public static final String ENV_HOTUPDATE_MAX_HISTORY_PER_CLASS = "GM_HOTUPDATE_MAX_HISTORY_PER_CLASS";
	public static final String ENV_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES = "GM_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES";
	public static final String ENV_HOTUPDATE_ALLOW_DYNAMIC_ATTACH = "GM_HOTUPDATE_ALLOW_DYNAMIC_ATTACH";
	public static final String ENV_OPS_SCREENING_ENABLED = "GM_OPS_SCREENING_ENABLED";
	public static final String ENV_OPS_SCREENING_MAX_SCAN_ROWS = "GM_OPS_SCREENING_MAX_SCAN_ROWS";
	public static final String ENV_OPS_SCREENING_MAX_MATCHES = "GM_OPS_SCREENING_MAX_MATCHES";
	public static final String ENV_OPS_SCREENING_MIN_THROTTLE_MS = "GM_OPS_SCREENING_MIN_THROTTLE_MS";
	public static final String ENV_OPS_SCREENING_TIMEOUT_MS = "GM_OPS_SCREENING_TIMEOUT_MS";
	public static final String ENV_REPAIR_RESOURCE_MAX_DELTA = "GM_REPAIR_RESOURCE_MAX_DELTA";
	public static final String ENV_REPAIR_MEGA_JOB_MAX_PLAYERS = "GM_REPAIR_MEGA_JOB_MAX_PLAYERS";
	public static final String ENV_HTTP_ALLOWED_ORIGINS = "GM_HTTP_ALLOWED_ORIGINS";
	public static final String ENV_REPAIR_SOURCE_COMPILE_ENABLED = "GM_REPAIR_SOURCE_COMPILE_ENABLED";
	public static final String ENV_REPAIR_DUAL_APPROVAL_REQUIRED = "GM_REPAIR_DUAL_APPROVAL_REQUIRED";
	public static final String ENV_REPAIR_ARTIFACT_MAX_BYTES = "GM_REPAIR_ARTIFACT_MAX_BYTES";
	public static final String ENV_REPAIR_ARTIFACT_REDIS_TTL_MINUTES = "GM_REPAIR_ARTIFACT_REDIS_TTL_MINUTES";
	public static final String ENV_OPS_CUSTOM_PANEL_ENABLED = "GM_OPS_CUSTOM_PANEL_ENABLED";
	public static final String ENV_OPS_CUSTOM_PANEL_MAX_BYTES = "GM_OPS_CUSTOM_PANEL_MAX_BYTES";

	public static final String DEFAULT_REPAIR_PATCH_DIR = "ops-repair-patches";
	public static final String DEFAULT_REPAIR_PATCH_PACKAGE_PREFIX = "cn.game.games.net.game.gm.repair.patch.impl.";
	public static final long DEFAULT_REPAIR_PATCH_MAX_BYTES = 16L * 1024L * 1024L;
	public static final String DEFAULT_HOTUPDATE_DIR = "ops-hotupdate";
	public static final String DEFAULT_HOTUPDATE_ALLOWED_PACKAGES = "cn.game.games.";
	public static final long DEFAULT_HOTUPDATE_MAX_BYTES = 16L * 1024L * 1024L;
	public static final int DEFAULT_HOTUPDATE_MAX_HISTORY_PER_CLASS = 5;
	public static final long DEFAULT_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES = 32L * 1024L * 1024L;
	public static final int DEFAULT_OPS_SCREENING_MAX_SCAN_ROWS = 50_000;
	public static final int DEFAULT_OPS_SCREENING_MAX_MATCHES = 10_000;
	public static final int HARD_MIN_OPS_SCREENING_THROTTLE_MS = 50;
	public static final long DEFAULT_OPS_SCREENING_TIMEOUT_MS = 60_000L;
	public static final long DEFAULT_REPAIR_RESOURCE_MAX_DELTA = 1_000_000L;
	public static final int DEFAULT_REPAIR_MEGA_JOB_MAX_PLAYERS = 50_000;
	public static final long DEFAULT_REPAIR_ARTIFACT_MAX_BYTES = 2L * 1024L * 1024L;
	public static final int DEFAULT_REPAIR_ARTIFACT_REDIS_TTL_MINUTES = 30;
	public static final long DEFAULT_OPS_CUSTOM_PANEL_MAX_BYTES = 512L * 1024L;

	public static final Set<String> FORBIDDEN_HOTUPDATE_PACKAGE_PREFIXES = Set.of(
			"java.",
			"javax.",
			"jdk.",
			"sun.",
			"com.sun.",
			"io.vertx.",
			"org.springframework.",
			"cn.game.core.",
			"cn.game.hotupdate.",
			"cn.syq.hot.",
			"cn.game.games.net.game.gm.",
			"cn.game.games.core.runtime.",
			"cn.game.games.net.game.remote.");

	private static final List<String> FORBIDDEN_HOTUPDATE_PROXY_MARKERS = List.of(
			"$Proxy",
			"$$ByteBuddy$$",
			"$$SpringCGLIB$$");

	private static final Pattern PATCH_PACKAGE_PREFIX_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*(\\.[a-zA-Z_][a-zA-Z0-9_]*)*\\.$");
	private static final Set<String> FORBIDDEN_PATCH_PACKAGE_ROOTS = Set.of(
			"java.", "javax.", "sun.", "com.sun.", "jdk.",
			"io.vertx.", "org.springframework.", "cn.game.core.");
	private static final Set<String> FORBIDDEN_BROAD_HOST_PACKAGES = Set.of(
			"cn.game.",
			"cn.game.games.",
			"cn.game.games.net.",
			"cn.game.games.net.game.",
			"cn.game.games.net.game.gm.",
			"cn.game.games.net.game.gm.repair.",
			"cn.game.games.net.game.gm.repair.patch.");

	private static final Set<String> READONLY_WHITELIST_ACTIONS = Set.of(
			"config.tables", "config.list", "config.get",
			"gm.inspect", "gm.schema", "gm.help", "gm.audit.list",
			"time.status", "player.time.status", "activity.status",
			"guard.status", "guard.flightexport");
	private static final Set<String> ADMIN_ONLY_ACTIONS = Set.of(
			"guard.fusemode",
			"guard.evictmode",
			"guard.forceevict");
	public static final int DEFAULT_HTTP_PORT = 18080;
	public static final int RESERVED_IDENTITY_PORT = 17011;

	private GmSecurityPolicy() {
	}

	/**
	 * 获取当前运行模式（若未初始化则Fail-Closed回退为PRODUCTION）
	 *
	 * @return 运行模式
	 */
	public static RunMode currentRunMode() {
		RunMode mode = ServerContext.getInstance().getRunMode();
		return mode != null ? mode : RunMode.PRODUCTION;
	}

	/**
	 * 判断指定安全等级在给定运行模式下是否允许暴露与执行
	 *
	 * @param runMode 当前运行模式
	 * @param tier 指令安全等级
	 * @return true表示允许
	 */
	public static boolean isActionAllowed(RunMode runMode, GmSecurityTier tier) {
		if (tier == null) {
			return false;
		}
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		if (!effectiveMode.isProduction()) {
			return true;
		}
		return tier == GmSecurityTier.OPS_SAFE || tier == GmSecurityTier.OPS_REPAIR;
	}

	/**
	 * 校验聊天框GM文本入口执行权限，生产环境严格校验玩家GM白名单（null玩家默认拒绝）
	 *
	 * @param player 触发玩家
	 * @param runMode 当前运行模式
	 * @param tier 目标动作安全等级
	 */
	public static void checkChatGmAccess(Player player, RunMode runMode, GmSecurityTier tier) {
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		if (!isActionAllowed(effectiveMode, tier)) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow);
		}
		if (effectiveMode.isProduction() && (player == null || player.getData() == null || !player.getData().getIsGm())) {
			throw new LogicException(ErrorMsgEnum.gm_not);
		}
	}

	/**
	 * 校验0x77协议入口访问权限，生产环境严格校验player.getData().getIsGm()（null玩家默认拒绝）
	 *
	 * @param player 请求所属玩家
	 * @param runMode 当前运行模式
	 * @return true表示放行
	 */
	public static boolean check0x77Access(Player player, RunMode runMode) {
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		if (!effectiveMode.isProduction()) {
			return true;
		}
		if (player == null || player.getData() == null || !player.getData().getIsGm()) {
			throw new LogicException(ErrorMsgEnum.gm_not);
		}
		return true;
	}

	/**
	 * 判断HTTP GM网关是否启用（非生产默认启用，生产默认关闭除非显式开启）
	 *
	 * @param runMode 运行模式
	 * @return true表示允许启用
	 */
	public static boolean isHttpGmEnabled(RunMode runMode) {
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		String explicit = readConfigValue(PROP_HTTP_ENABLED, ENV_HTTP_ENABLED);
		if (explicit != null && !explicit.isBlank()) {
			return Boolean.parseBoolean(explicit.trim());
		}
		return !effectiveMode.isProduction();
	}

	/**
	 * 判断HTTP GM接口是否强制要求鉴权（生产环境始终建议开启，未配置Apollo时安全回退）
	 *
	 * @return true表示需要Token鉴权
	 */
	public static boolean isRequireAuth() {
		String explicit = readConfigValue(PROP_REQUIRE_AUTH, ENV_REQUIRE_AUTH);
		if (explicit != null && !explicit.isBlank()) {
			return Boolean.parseBoolean(explicit.trim());
		}
		return currentRunMode().isProduction();
	}

	/**
	 * 读取HTTP运维鉴权Token
	 *
	 * @return 配置的Token字符串，未配置时返回null
	 */
	public static String getOpsToken() {
		String val = readConfigValue(PROP_OPS_TOKEN, ENV_OPS_TOKEN);
		if (val == null || val.isBlank()) {
			val = readConfigValue(PROP_TOKEN, ENV_TOKEN);
		}
		return val != null && !val.isBlank() ? val.trim() : null;
	}

	/**
	 * 解析HTTP GM网关监听端口，若配置为17011或非法端口范围则抛出异常以硬阻断冲突 (EX-07)
	 *
	 * @return 监听端口号（允许0供测试动态分配）
	 */
	public static int resolveHttpPort() {
		String val = readConfigValue(PROP_HTTP_PORT, ENV_HTTP_PORT);
		int port = DEFAULT_HTTP_PORT;
		if (val != null && !val.isBlank()) {
			try {
				port = Integer.parseInt(val.trim());
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("HTTP GM控制台端口配置非法: " + val, e);
			}
		}
		if (port == RESERVED_IDENTITY_PORT) {
			throw new IllegalArgumentException("HTTP GM控制台端口不能为 17011 (已被 RuntimeIdentity 预留)");
		}
		if (port < 0 || port > 65535) {
			throw new IllegalArgumentException("HTTP GM控制台端口超出有效范围 [0, 65535]: " + port);
		}
		return port;
	}

	/**
	 * 解析HTTP GM网关监听主机地址，生产模式下强制收敛绑定回环地址 127.0.0.1 (EX-08)
	 *
	 * @param runMode 当前运行模式
	 * @return 监听主机IP
	 */
	public static String resolveHttpHost(RunMode runMode) {
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		String configured = readConfigValue(PROP_HTTP_HOST, ENV_HTTP_HOST);
		if (effectiveMode.isProduction()) {
			if (configured == null || configured.isBlank()
					|| "0.0.0.0".equals(configured.trim())
					|| (!"127.0.0.1".equals(configured.trim()) && !"localhost".equalsIgnoreCase(configured.trim()))) {
				log.warn("生产模式下GM HTTP控制台强制收敛绑定回环地址 127.0.0.1 (原配置={})", configured);
				return "127.0.0.1";
			}
			return configured.trim();
		}
		return (configured != null && !configured.isBlank()) ? configured.trim() : "0.0.0.0";
	}

	/**
	 * 判断指定运行模式下HTTP GM接口是否强制要求鉴权
	 *
	 * @param runMode 当前运行模式
	 * @return true表示需要Token鉴权
	 */
	public static boolean isRequireAuth(RunMode runMode) {
		RunMode effectiveMode = runMode != null ? runMode : currentRunMode();
		if (effectiveMode.isProduction()) {
			return true;
		}
		String explicit = readConfigValue(PROP_REQUIRE_AUTH, ENV_REQUIRE_AUTH);
		if (explicit != null && !explicit.isBlank()) {
			return Boolean.parseBoolean(explicit.trim());
		}
		return false;
	}

	/**
	 * 常量时间校验请求携带的Token并返回鉴权主体与 RBAC 角色（优先匹配 rbacTokens，兼容旧 opsToken 默认 ADMIN）
	 *
	 * @param providedToken 请求端传入的Token
	 * @param remoteIp 来源IP
	 * @return 鉴权成功返回主体信息，失败返回 null
	 */
	public static GmAuthPrincipal authenticateToken(String providedToken, String remoteIp) {
		if (providedToken == null || providedToken.isBlank()) {
			return null;
		}
		byte[] providedBytes = providedToken.trim().getBytes(StandardCharsets.UTF_8);

		// 1. 优先匹配多账号 RBAC Token（格式：operator:ROLE:token,operator2:ROLE2:token2）
		String rbacSpec = readConfigValue(PROP_RBAC_TOKENS, ENV_RBAC_TOKENS);
		if (rbacSpec != null && !rbacSpec.isBlank()) {
			String[] entries = rbacSpec.split("[,;]");
			for (String rawEntry : entries) {
				if (rawEntry == null || rawEntry.isBlank()) {
					continue;
				}
				String[] parts = rawEntry.trim().split(":", 3);
				if (parts.length != 3) {
					log.warn("忽略格式非法的 rbacTokens 配置条目（格式应为 operator:ROLE:token）");
					continue;
				}
				String operator = parts[0].trim();
				GmRole role = GmRole.parseOrNull(parts[1]);
				String entryToken = parts[2].trim();
				if (operator.isEmpty() || role == null || entryToken.isEmpty()) {
					log.warn("忽略无效的 rbacTokens 条目: operator={}, rawRole={}", operator, parts[1]);
					continue;
				}
				if (MessageDigest.isEqual(entryToken.getBytes(StandardCharsets.UTF_8), providedBytes)) {
					return new GmAuthPrincipal(operator, role, remoteIp, true);
				}
			}
		}

		// 2. 兼容既有单一运维 opsToken（授予 ADMIN 角色，仍受 RunMode 约束）
		String serverToken = getOpsToken();
		if (serverToken != null && !serverToken.isBlank()) {
			if (MessageDigest.isEqual(serverToken.getBytes(StandardCharsets.UTF_8), providedBytes)) {
				return new GmAuthPrincipal("ops_token", GmRole.ADMIN, remoteIp, true);
			}
		}
		if ((rbacSpec == null || rbacSpec.isBlank()) && (serverToken == null || serverToken.isBlank())) {
			log.warn("服务端未配置GM HTTP鉴权Token (gm.http.opsToken / gm.http.rbacTokens), 拒绝访问");
		}
		return null;
	}

	/**
	 * 判断指定 RBAC 角色是否有权执行目标安全等级与动作 ID 的 GM 指令
	 *
	 * @param role 角色
	 * @param tier 动作安全等级
	 * @param actionId 动作规范 ID
	 * @return true表示允许
	 */
	public static boolean isRoleAllowedForAction(GmRole role, GmSecurityTier tier, String actionId) {
		return isRoleAllowedForAction(role, tier, actionId, false);
	}

	/**
	 * 判断动作是否属于仅限 ADMIN 角色的高危全局控制/驱逐指令。
	 *
	 * @param actionId 动作规范 ID
	 * @return true 表示仅限 ADMIN 角色
	 */
	public static boolean isAdminOnlyAction(String actionId) {
		if (actionId == null || actionId.isBlank()) {
			return false;
		}
		return ADMIN_ONLY_ACTIONS.contains(actionId.trim().toLowerCase(Locale.ROOT));
	}

	/**
	 * 判断指定 RBAC 角色是否有权执行目标安全等级、动作 ID 及显式只读标记的 GM 指令
	 *
	 * @param role 角色
	 * @param tier 动作安全等级
	 * @param actionId 动作规范 ID
	 * @param readOnly `@GmAction(readOnly = true)` 显式只读标记
	 * @return true表示允许
	 */
	public static boolean isRoleAllowedForAction(GmRole role, GmSecurityTier tier, String actionId, boolean readOnly) {
		if (role == null || tier == null) {
			return false;
		}
		if (role == GmRole.ADMIN) {
			return true;
		}
		String norm = actionId != null ? actionId.trim().toLowerCase(Locale.ROOT) : "";
		if (ADMIN_ONLY_ACTIONS.contains(norm)) {
			return false;
		}
		if (role == GmRole.REPAIR) {
			return tier == GmSecurityTier.OPS_SAFE || tier == GmSecurityTier.OPS_REPAIR;
		}
		if (role == GmRole.OPERATOR) {
			return tier == GmSecurityTier.OPS_SAFE;
		}
		// READONLY：仅放行显式 readOnly=true 或明确只读白名单/后缀的 OPS_SAFE 动作
		if (tier != GmSecurityTier.OPS_SAFE) {
			return false;
		}
		if (readOnly) {
			return true;
		}
		if (READONLY_WHITELIST_ACTIONS.contains(norm)) {
			return true;
		}
		return norm.endsWith(".list")
				|| norm.endsWith(".get")
				|| norm.endsWith(".status")
				|| norm.endsWith(".tables")
				|| norm.endsWith(".inspect")
				|| norm.endsWith(".schema")
				|| norm.endsWith(".help");
	}

	/**
	 * 常量时间校验请求携带的Token是否与配置的服务端Token一致 (DR-06)
	 *
	 * @param providedToken 请求端传入的Token
	 * @return true表示鉴权通过
	 */
	public static boolean validateToken(String providedToken) {
		return authenticateToken(providedToken, "") != null;
	}

	/**
	 * 从HTTP请求头提取Token (支持 X-GM-Token 与 Authorization: Bearer <token>)
	 *
	 * @param authHeader Authorization请求头
	 * @param gmTokenHeader X-GM-Token请求头
	 * @return 提取到的Token或null
	 */
	public static String extractToken(String authHeader, String gmTokenHeader) {
		if (gmTokenHeader != null && !gmTokenHeader.isBlank()) {
			return gmTokenHeader.trim();
		}
		if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
			return authHeader.substring(7).trim();
		}
		return null;
	}

	/**
	 * 判断是否启用热补丁修数机制（默认 Fail-Closed 关闭）
	 *
	 * @return true 表示显式启用
	 */
	public static boolean isRepairPatchEnabled() {
		String val = readConfigValue(PROP_REPAIR_PATCH_ENABLED, ENV_REPAIR_PATCH_ENABLED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 解析受控本地热补丁 JAR 存放目录
	 *
	 * @return 规范化绝对路径
	 */
	public static Path resolveRepairPatchDir() {
		String val = readConfigValue(PROP_REPAIR_PATCH_DIR, ENV_REPAIR_PATCH_DIR);
		String raw = (val != null && !val.isBlank()) ? val.trim() : DEFAULT_REPAIR_PATCH_DIR;
		return Path.of(raw).toAbsolutePath().normalize();
	}

	/**
	 * 解析并强校验热补丁隔离类加载器允许的白名单包前缀
	 *
	 * @return 合法的包前缀（以 '.' 结尾）
	 */
	public static String resolveRepairPatchPackagePrefix() {
		String val = readConfigValue(PROP_REPAIR_PATCH_PACKAGE_PREFIX, ENV_REPAIR_PATCH_PACKAGE_PREFIX);
		String prefix = (val != null && !val.isBlank()) ? val.trim() : DEFAULT_REPAIR_PATCH_PACKAGE_PREFIX;
		validateRepairPatchPackagePrefix(prefix);
		return prefix;
	}

	/**
	 * 校验热补丁白名单包前缀合法性（拒绝非标准包名、JDK/框架前缀及宽泛宿主根包）
	 *
	 * @param prefix 待校验包前缀
	 */
	public static void validateRepairPatchPackagePrefix(String prefix) {
		if (prefix == null || prefix.isBlank()) {
			throw new IllegalArgumentException("热补丁包白名单前缀不能为空");
		}
		if (!prefix.endsWith(".") || !PATCH_PACKAGE_PREFIX_PATTERN.matcher(prefix).matches()) {
			throw new IllegalArgumentException("热补丁包白名单前缀格式非法（必须为标准 Java 包名且以 '.' 结尾）: " + prefix);
		}
		String lower = prefix.toLowerCase(Locale.ROOT);
		for (String forbidden : FORBIDDEN_PATCH_PACKAGE_ROOTS) {
			if (lower.startsWith(forbidden)) {
				throw new IllegalArgumentException("热补丁包白名单前缀禁止指向受保护系统或核心框架包: " + prefix);
			}
		}
		if (FORBIDDEN_BROAD_HOST_PACKAGES.contains(lower)) {
			throw new IllegalArgumentException("热补丁包白名单前缀过于宽泛，禁止指向宿主根包: " + prefix);
		}
	}

	/**
	 * 解析热补丁 JAR 文件体积上限字节数（默认 16 MB）
	 *
	 * @return 最大允许字节数
	 */
	public static long resolveRepairPatchMaxBytes() {
		String val = readConfigValue(PROP_REPAIR_PATCH_MAX_BYTES, ENV_REPAIR_PATCH_MAX_BYTES);
		if (val == null || val.isBlank()) {
			return DEFAULT_REPAIR_PATCH_MAX_BYTES;
		}
		long parsed;
		try {
			parsed = Long.parseLong(val.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("热补丁最大体积配置 gm.repair.patchMaxBytes 非法: " + val, e);
		}
		if (parsed <= 0) {
			throw new IllegalArgumentException("热补丁最大体积配置 gm.repair.patchMaxBytes 必须大于 0: " + parsed);
		}
		return parsed;
	}

	/**
	 * 判断是否启用三期受控 JVM 字节码方法体热更新（默认 Fail-Closed 关闭）
	 *
	 * @return true 表示显式启用
	 */
	public static boolean isCodeHotUpdateEnabled() {
		String val = readConfigValue(PROP_HOTUPDATE_ENABLED, ENV_HOTUPDATE_ENABLED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 判断是否允许在未通过 {@code -javaagent} 挂载时尝试受控动态 Attach 回退（默认 false）
	 *
	 * @return true 表示显式允许
	 */
	public static boolean isCodeHotUpdateAllowDynamicAttach() {
		String val = readConfigValue(PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH, ENV_HOTUPDATE_ALLOW_DYNAMIC_ATTACH);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 解析受控本地字节码热更新制品目录（默认 {@code ops-hotupdate}）
	 *
	 * @return 规范化绝对路径
	 */
	public static Path resolveCodeHotUpdateDir() {
		String val = readConfigValue(PROP_HOTUPDATE_DIR, ENV_HOTUPDATE_DIR);
		String raw = (val != null && !val.isBlank()) ? val.trim() : DEFAULT_HOTUPDATE_DIR;
		return Path.of(raw).toAbsolutePath().normalize();
	}

	/**
	 * 解析并强校验允许热更新的包前缀列表（逗号分隔，默认 {@code cn.game.games.}；不可覆盖硬黑名单）
	 *
	 * @return 合法且去重后的包前缀列表（均以 '.' 结尾）
	 */
	public static List<String> resolveCodeHotUpdateAllowedPackages() {
		String val = readConfigValue(PROP_HOTUPDATE_ALLOWED_PACKAGES, ENV_HOTUPDATE_ALLOWED_PACKAGES);
		String raw = (val != null && !val.isBlank()) ? val.trim() : DEFAULT_HOTUPDATE_ALLOWED_PACKAGES;
		Set<String> result = new LinkedHashSet<>();
		for (String part : raw.split(",")) {
			if (part == null || part.isBlank()) {
				continue;
			}
			String prefix = part.trim();
			validateCodeHotUpdatePackagePrefix(prefix);
			result.add(prefix);
		}
		if (result.isEmpty()) {
			throw new IllegalArgumentException("代码热更新允许包前缀配置 gm.hotupdate.allowedPackages 不能为空");
		}
		return Collections.unmodifiableList(new ArrayList<>(result));
	}

	/**
	 * 校验单个代码热更新白名单包前缀格式及硬黑名单拦截
	 *
	 * @param prefix 包前缀（必须为标准包名且以 '.' 结尾）
	 */
	public static void validateCodeHotUpdatePackagePrefix(String prefix) {
		if (prefix == null || prefix.isBlank()) {
			throw new IllegalArgumentException("代码热更新包前缀不能为空");
		}
		if (!prefix.endsWith(".") || !PATCH_PACKAGE_PREFIX_PATTERN.matcher(prefix).matches()) {
			throw new IllegalArgumentException("代码热更新包前缀格式非法（必须为标准 Java 包名且以 '.' 结尾）: " + prefix);
		}
		String lower = prefix.toLowerCase(Locale.ROOT);
		for (String forbidden : FORBIDDEN_HOTUPDATE_PACKAGE_PREFIXES) {
			if (lower.startsWith(forbidden)) {
				throw new IllegalArgumentException("代码热更新包前缀命中不可覆盖的硬黑名单: " + prefix);
			}
		}
	}

	/**
	 * 判断目标全限定类名是否命中不可覆盖的硬黑名单包或动态代理类标识
	 *
	 * @param className 全限定类名（如 {@code cn.game.games.module.Foo}）
	 * @return true 表示被硬拦截
	 */
	public static boolean isHotUpdateTargetForbidden(String className) {
		if (className == null || className.isBlank()) {
			return true;
		}
		String trimmed = className.trim();
		String lower = trimmed.toLowerCase(Locale.ROOT);
		for (String forbidden : FORBIDDEN_HOTUPDATE_PACKAGE_PREFIXES) {
			if (lower.startsWith(forbidden)) {
				return true;
			}
		}
		for (String marker : FORBIDDEN_HOTUPDATE_PROXY_MARKERS) {
			if (trimmed.contains(marker)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 校验目标全限定类名是否同时满足：不在硬黑名单/代理类中，且命中至少一个已配置的白名单包前缀
	 *
	 * @param className 目标全限定类名
	 * @param allowedPackages 允许的包前缀列表
	 */
	public static void validateHotUpdateTargetClassName(String className, List<String> allowedPackages) {
		if (className == null || className.isBlank()) {
			throw new IllegalArgumentException("目标类名不能为空");
		}
		String trimmed = className.trim();
		if (isHotUpdateTargetForbidden(trimmed)) {
			throw new IllegalArgumentException("目标类命中不可覆盖的受保护包黑名单或动态代理类拦截规则: " + trimmed);
		}
		List<String> effectiveAllowed = (allowedPackages != null && !allowedPackages.isEmpty())
				? allowedPackages
				: resolveCodeHotUpdateAllowedPackages();
		for (String prefix : effectiveAllowed) {
			if (trimmed.startsWith(prefix)) {
				return;
			}
		}
		throw new IllegalArgumentException("目标类不在允许热更新的包白名单内: " + trimmed + " (allowedPackages=" + effectiveAllowed + ")");
	}

	/**
	 * 解析代码热更新单个制品文件体积上限字节数（默认 16 MB）
	 *
	 * @return 最大允许字节数
	 */
	public static long resolveCodeHotUpdateMaxBytes() {
		return parsePositiveLongConfig(PROP_HOTUPDATE_MAX_BYTES, ENV_HOTUPDATE_MAX_BYTES, DEFAULT_HOTUPDATE_MAX_BYTES);
	}

	/**
	 * 解析单类最大保留中间版本历史快照数（默认 5，永久基线不计入淘汰）
	 *
	 * @return 单类历史快照上限
	 */
	public static int resolveCodeHotUpdateMaxHistoryPerClass() {
		long val = parsePositiveLongConfig(PROP_HOTUPDATE_MAX_HISTORY_PER_CLASS,
				ENV_HOTUPDATE_MAX_HISTORY_PER_CLASS, DEFAULT_HOTUPDATE_MAX_HISTORY_PER_CLASS);
		if (val > 100) {
			throw new IllegalArgumentException("代码热更新单类快照上限 gm.hotupdate.maxHistoryPerClass 超出合理范围 [1, 100]: " + val);
		}
		return (int) val;
	}

	/**
	 * 解析全局热更新快照缓存最大字节数（默认 32 MB）
	 *
	 * @return 快照缓存字节上限
	 */
	public static long resolveCodeHotUpdateMaxSnapshotCacheBytes() {
		return parsePositiveLongConfig(PROP_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES,
				ENV_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES, DEFAULT_HOTUPDATE_MAX_SNAPSHOT_CACHE_BYTES);
	}

	/**
	 * 判断是否启用受控全服只读筛查（默认 Fail-Closed 关闭）
	 */
	public static boolean isOpsScreeningEnabled() {
		String val = readConfigValue(PROP_OPS_SCREENING_ENABLED, ENV_OPS_SCREENING_ENABLED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 单次 DB 筛查物理扫描行数硬上限（默认 50,000）
	 */
	public static int resolveOpsScreeningMaxScanRows() {
		long val = parsePositiveLongConfig(PROP_OPS_SCREENING_MAX_SCAN_ROWS,
				ENV_OPS_SCREENING_MAX_SCAN_ROWS, DEFAULT_OPS_SCREENING_MAX_SCAN_ROWS);
		return (int) Math.min(val, Integer.MAX_VALUE);
	}

	/**
	 * 单次筛查最大命中人数硬上限（默认 10,000）
	 */
	public static int resolveOpsScreeningMaxMatches() {
		long val = parsePositiveLongConfig(PROP_OPS_SCREENING_MAX_MATCHES,
				ENV_OPS_SCREENING_MAX_MATCHES, DEFAULT_OPS_SCREENING_MAX_MATCHES);
		return (int) Math.min(val, Integer.MAX_VALUE);
	}

	/**
	 * DB 筛查页间最小节流毫秒数（硬钳位 >= 50ms）
	 */
	public static int resolveOpsScreeningMinThrottleMs() {
		long val = parsePositiveLongConfig(PROP_OPS_SCREENING_MIN_THROTTLE_MS,
				ENV_OPS_SCREENING_MIN_THROTTLE_MS, HARD_MIN_OPS_SCREENING_THROTTLE_MS);
		return (int) Math.max(HARD_MIN_OPS_SCREENING_THROTTLE_MS, Math.min(val, 60_000L));
	}

	/**
	 * 单次筛查硬超时毫秒数（默认 60,000ms）
	 */
	public static long resolveOpsScreeningTimeoutMs() {
		return parsePositiveLongConfig(PROP_OPS_SCREENING_TIMEOUT_MS,
				ENV_OPS_SCREENING_TIMEOUT_MS, DEFAULT_OPS_SCREENING_TIMEOUT_MS);
	}

	/**
	 * adjustResourceOrItem 单次单玩家绝对数量上限（硬钳位 <= Integer.MAX_VALUE，默认 1,000,000）
	 */
	public static long resolveRepairResourceMaxDelta() {
		long val = parsePositiveLongConfig(PROP_REPAIR_RESOURCE_MAX_DELTA,
				ENV_REPAIR_RESOURCE_MAX_DELTA, DEFAULT_REPAIR_RESOURCE_MAX_DELTA);
		return Math.min(val, Integer.MAX_VALUE);
	}

	/**
	 * OpsRepairMegaJobManager 单作业去重后最大玩家数（默认 50,000）
	 */
	public static int resolveRepairMegaJobMaxPlayers() {
		long val = parsePositiveLongConfig(PROP_REPAIR_MEGA_JOB_MAX_PLAYERS,
				ENV_REPAIR_MEGA_JOB_MAX_PLAYERS, DEFAULT_REPAIR_MEGA_JOB_MAX_PLAYERS);
		return (int) Math.min(val, Integer.MAX_VALUE);
	}

	/**
	 * PRODUCTION 下允许的精确跨域 Origin 白名单（逗号分隔）；为空时仅同源，严禁通配符 *
	 */
	public static Set<String> resolveAllowedOrigins() {
		String raw = readConfigValue(PROP_HTTP_ALLOWED_ORIGINS, ENV_HTTP_ALLOWED_ORIGINS);
		if (raw == null || raw.isBlank()) {
			return Collections.emptySet();
		}
		Set<String> origins = new LinkedHashSet<>();
		for (String part : raw.split(",")) {
			if (part == null || part.isBlank()) {
				continue;
			}
			String trimmed = part.trim();
			if ("*".equals(trimmed) || trimmed.contains("*")) {
				log.warn("忽略非法跨域 Origin 通配符白名单项: {}", trimmed);
				continue;
			}
			origins.add(trimmed);
		}
		return Collections.unmodifiableSet(origins);
	}

	/**
	 * 判断是否启用 JDK 25 在线源码编译（默认 Fail-Closed 关闭）
	 */
	public static boolean isRepairSourceCompileEnabled() {
		String val = readConfigValue(PROP_REPAIR_SOURCE_COMPILE_ENABLED, ENV_REPAIR_SOURCE_COMPILE_ENABLED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 判断是否开启热补丁双人复核开关（PRODUCTION 默认 false；为 true 时强制不同 ADMIN 审批）
	 */
	public static boolean isRepairDualApprovalRequired() {
		String val = readConfigValue(PROP_REPAIR_DUAL_APPROVAL_REQUIRED, ENV_REPAIR_DUAL_APPROVAL_REQUIRED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 在线编译/上传 JAR 制品最大字节数（默认 2MB，硬钳位 <= patchMaxBytes）
	 */
	public static long resolveRepairArtifactMaxBytes() {
		long val = parsePositiveLongConfig(PROP_REPAIR_ARTIFACT_MAX_BYTES,
				ENV_REPAIR_ARTIFACT_MAX_BYTES, DEFAULT_REPAIR_ARTIFACT_MAX_BYTES);
		return Math.min(val, resolveRepairPatchMaxBytes());
	}

	/**
	 * Redis 制品槽与审批草稿槽 TTL（分钟，默认 30）
	 */
	public static int resolveRepairArtifactRedisTtlMinutes() {
		long val = parsePositiveLongConfig(PROP_REPAIR_ARTIFACT_REDIS_TTL_MINUTES,
				ENV_REPAIR_ARTIFACT_REDIS_TTL_MINUTES, DEFAULT_REPAIR_ARTIFACT_REDIS_TTL_MINUTES);
		return (int) Math.min(val, 24L * 60L);
	}

	/**
	 * 判断是否启用 M3 生产沙箱 iframe 自定义 HTML 运维面板（默认 Fail-Closed 关闭）
	 */
	public static boolean isOpsCustomPanelEnabled() {
		String val = readConfigValue(PROP_OPS_CUSTOM_PANEL_ENABLED, ENV_OPS_CUSTOM_PANEL_ENABLED);
		return val != null && "true".equalsIgnoreCase(val.trim());
	}

	/**
	 * 单个自定义 HTML 面板体积硬上限（默认 512KB）
	 */
	public static long resolveOpsCustomPanelMaxBytes() {
		return parsePositiveLongConfig(PROP_OPS_CUSTOM_PANEL_MAX_BYTES,
				ENV_OPS_CUSTOM_PANEL_MAX_BYTES, DEFAULT_OPS_CUSTOM_PANEL_MAX_BYTES);
	}

	private static long parsePositiveLongConfig(String propKey, String envKey, long defaultValue) {
		String val = readConfigValue(propKey, envKey);
		if (val == null || val.isBlank()) {
			return defaultValue;
		}
		long parsed;
		try {
			parsed = Long.parseLong(val.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("安全配置 " + propKey + " 非法: " + val, e);
		}
		if (parsed <= 0) {
			throw new IllegalArgumentException("安全配置 " + propKey + " 必须大于 0: " + parsed);
		}
		return parsed;
	}

	private static String readConfigValue(String propKey, String envKey) {
		String sys = System.getProperty(propKey);
		if (sys != null) {
			return sys;
		}
		String env = System.getenv(envKey);
		if (env != null) {
			return env;
		}
		if (!isApolloConfigured()) {
			return null;
		}
		try {
			return ConfigService.getAppConfig().getProperty(propKey, null);
		} catch (Throwable e) {
			log.warn("读取Apollo GM安全配置失败, key={}", propKey, e);
			return null;
		}
	}

	private static boolean isApolloConfigured() {
		return hasText(System.getProperty("apollo.meta"))
				|| hasText(System.getProperty("apollo.configService"))
				|| hasText(System.getProperty("env"))
				|| hasText(System.getenv("APOLLO_META"));
	}

	private static boolean hasText(String s) {
		return s != null && !s.isBlank();
	}
}
