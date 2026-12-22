package cn.game.util.log;

import java.io.File;
import java.net.URL;

import cn.game.util.ServerType;
import cn.game.util.config.ConfigUtil;

/**
 * 基于本地 log4j2.xml 文件的日志管理器，统一 Game/Cross/Login 三类服务的日志初始化与结构化属性注入。
 */
public class LoggerManager {

	private static volatile boolean initialized = false;

	/**
	 * 供同包内 {@link Log4j2ApolloLoader} 初始化完成后标记日志系统已就绪，避免重复初始化。
	 */
	static void markInitialized() {
		initialized = true;
	}

	/**
	 * 使用默认节点信息初始化日志管理器，兼容既有无参调用。
	 *
	 * @throws Exception 找不到配置文件或路径解析失败时抛出
	 */
	public static void init() throws Exception {
		init(null, null);
	}

	/**
	 * 初始化日志管理器，在 Log4j2 读取配置前注入节点与结构化日志系统属性。
	 *
	 * @param nodeId     物理节点 ID（如 game_test / cross_test / login_test），可为空
	 * @param serverType 服务类型，用于区分是否预热 BI 流水日志
	 * @throws Exception 找不到配置文件或路径解析失败时抛出
	 */
	public static synchronized void init(String nodeId, ServerType serverType) throws Exception {
		if (initialized) {
			return;
		}
		prepareProperties(nodeId, serverType);

		// 配置log4j2配置文件路径
		configureLog4j2();

		// 仅游戏服需要预热 BI 流水文件，避免 LoginServer/CrossServer 向 Root 和 app.jsonl 刷出大量 null 行。
		if (serverType == null || serverType == ServerType.Game) {
			flushBiLoggers();
		}
		initialized = true;
		System.out.println("LoggerManager initialized successfully.");
	}

	/**
	 * 统一注入 Log4j2 与 JsonTemplateLayout 所需的默认系统属性（外部已显式传入 -D 时保留原值）。
	 * 供本地配置加载与 Apollo 配置加载两条启动路径复用，避免出现 unknown/app/dev 回落。
	 *
	 * @param nodeId     物理节点 ID，可为空
	 * @param serverType 服务类型，可为空
	 */
	public static void prepareProperties(String nodeId, ServerType serverType) {
		// 提前设置异步 Logger 上下文选择器，避免 configureLog4j2() 之后的本地/单测首次初始化落回同步模式
		setDefaultProperty("Log4jContextSelector", "org.apache.logging.log4j.core.async.AsyncLoggerContextSelector");

		String logPath = ConfigUtil.getConfig("SEVER_PATH");
		if (logPath == null) {
			logPath = "..";
		}
		System.setProperty("SEVER_PATH", logPath);

		// 保留外部脚本显式传入的 SEVER_PATH_CYLOG，避免覆盖 ops 启动脚本指定的节点级目录。
		String existingCylog = ConfigUtil.getConfig("SEVER_PATH_CYLOG");
		if (existingCylog == null || existingCylog.isBlank()) {
			String cylog = ConfigUtil.getConfig("CYLOG_PATH");
			if (cylog == null || cylog.isBlank()) {
				cylog = logPath + "/logs/cylog";
			}
			String serverid = nodeId != null && !nodeId.isBlank() ? nodeId : ConfigUtil.getConfig("game.server.id");
			if (serverid != null && !serverid.isBlank()) {
				cylog += "/" + serverid;
			}
			System.setProperty("SEVER_PATH_CYLOG", cylog);
		}

		// 为 JsonTemplateLayout 注入环境、服务角色与节点标识，已显式指定 -D 参数时保持原值。
		setDefaultProperty("LOG_NODE_ID", firstNonBlank(nodeId, ConfigUtil.getConfig("game.server.id"), "unknown"));
		setDefaultProperty("LOG_SERVICE", resolveDefaultService(serverType));
		setDefaultProperty("LOG_ENV", firstNonBlank(ConfigUtil.getConfig("server.run.mode"), ConfigUtil.getConfig("env"), "dev"));
		setDefaultProperty("STRUCTURED_LOG_LEVEL", "INFO");
	}

	/**
	 * 将服务类型映射为与 ops 脚本（serverctl.sh / Vector）一致的默认 LOG_SERVICE 值。
	 *
	 * @param serverType 服务类型，为空时回退为 "app"
	 * @return 统一的服务名标识
	 */
	static String resolveDefaultService(ServerType serverType) {
		if (serverType == null) {
			return "app";
		}
		return switch (serverType) {
			case Game -> "gameserver";
			case Cross -> "crossserver";
			case Login -> "loginserver";
			default -> serverType.name().toLowerCase() + "server";
		};
	}

	private static void setDefaultProperty(String key, String value) {
		String existing = System.getProperty(key);
		if (existing == null || existing.isBlank()) {
			System.setProperty(key, value);
		}
	}

	private static String firstNonBlank(String... candidates) {
		for (String candidate : candidates) {
			if (candidate != null && !candidate.isBlank()) {
				return candidate.trim();
			}
		}
		return "";
	}

	/**
	 * 配置log4j2配置文件路径
	 * 优先级：系统变量指定路径 > classpath文件路径 > classpath资源
	 */
	private static void configureLog4j2() throws Exception {
		String configPath = null;
		String loadMethod = null;

		// 1. 优先检查系统变量指定的路径
		String customConfigPath = ConfigUtil.getConfig("log4j2.config.path");
		if (customConfigPath != null) {
			File customFile = new File(customConfigPath);
			if (customFile.exists() && customFile.isFile()) {
				configPath = customFile.getAbsolutePath();
				loadMethod = "系统变量指定路径（支持热更新）";
			} else {
				System.err.println("警告: 系统变量指定的log4j2配置文件不存在: " + customConfigPath);
			}
		}

		// 2. 如果系统变量未设置或文件不存在，尝试从classpath获取文件路径
		if (configPath == null) {
			URL configUrl = LoggerManager.class.getClassLoader().getResource("log4j2.xml");
			if (configUrl != null && "file".equals(configUrl.getProtocol())) {
				// 如果是文件协议，优先用 URI 转 Path，避免 URLDecoder 将路径中的合法 '+' 误转为空格
				try {
					configPath = java.nio.file.Paths.get(configUrl.toURI()).toString();
				} catch (Exception ignored) {
					configPath = java.net.URLDecoder.decode(configUrl.getFile(), "UTF-8");
				}
				loadMethod = "classpath文件路径（支持热更新）";
			} else if (configUrl != null) {
				// 如果找到配置文件但不是文件协议（比如在jar包中），使用classpath方式
				configPath = "classpath:log4j2.xml";
				loadMethod = "classpath资源（不支持热更新）";
			} else {
				// 如果classpath中没有找到配置文件，抛出异常
				throw new Exception("log4j2.xml not found in classpath");
			}
		}

		// 设置配置文件路径
		System.setProperty("log4j.configurationFile", configPath);
		System.out.println("Log4j2配置加载方式: " + loadMethod);
		System.out.println("Log4j2配置文件路径: " + configPath);
	}

	/**
	 * 预热所有非加性（additivity=false）BI 流水文件，供本地配置与 Apollo 配置初始化路径共用。
	 */
	static void flushBiLoggers() {
		for (LoggerType loggerType : LoggerType.values()) {
			if (!loggerType.isBiLog()) {
				continue;
			}
			if (loggerType.logger instanceof org.apache.logging.log4j.core.Logger coreLogger && coreLogger.isAdditive()) {
				continue;
			}
			loggerType.logger.info("null");
		}
	}
}