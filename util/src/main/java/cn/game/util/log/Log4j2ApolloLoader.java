package cn.game.util.log;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.xml.XmlConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import com.ctrip.framework.apollo.ConfigFile;
import com.ctrip.framework.apollo.ConfigFileChangeListener;
import com.ctrip.framework.apollo.ConfigService;
import com.ctrip.framework.apollo.core.enums.ConfigFileFormat;
import com.ctrip.framework.apollo.model.ConfigFileChangeEvent;

import cn.game.util.ApolloLoader;

/**
 * 通过Apollo初始化log4j2
 */
public class Log4j2ApolloLoader extends ApolloLoader {

	private static final String NAMESPACE = "log4j2";
	private static final String FILE_NAME = NAMESPACE + ".xml";

	private static Log4j2ApolloLoader instance = new Log4j2ApolloLoader();
	private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
	private final AtomicBoolean initialized = new AtomicBoolean(false);
	private final Object reloadLock = new Object();
	private volatile boolean shuttingDown = false;
	private volatile ConfigFileChangeListener registeredListener;

	private Log4j2ApolloLoader() {
		// 私有构造函数，确保单例
	}

	private static Logger logger() {
		return LoggerFactory.getLogger(Log4j2ApolloLoader.class);
	}

	public static Log4j2ApolloLoader getInstance() {
		return instance;
	}

	/**
	 * 停服前注销 Apollo 热更新监听器并等待在途重载结束，避免与 LogManager.shutdown() 竞态复活 LoggerContext。
	 */
	public static void prepareShutdown() {
		Log4j2ApolloLoader loader = instance;
		if (loader == null) {
			return;
		}
		loader.shuttingDown = true;
		ConfigFileChangeListener listener = loader.registeredListener;
		if (listener != null) {
			try {
				ConfigFile configFile = ConfigService.getConfigFile(NAMESPACE, ConfigFileFormat.XML);
				if (configFile != null) {
					configFile.removeChangeListener(listener);
				}
			} catch (Throwable ignored) {
				// 停服阶段忽略 Apollo 注销异常
			}
			loader.registeredListener = null;
		}
		synchronized (loader.reloadLock) {
			// 等待在途 Apollo reload 完成或中止后再返回给 LogManager.shutdown()
		}
	}

	@Override
	protected void load(String externalConfigFileLocation) throws Exception {
		if (shuttingDown) {
			return;
		}
		registerConfigChangeListener();
		synchronized (reloadLock) {
			if (shuttingDown) {
				return;
			}
			// 从Apollo直接读取内存中的 log4j2.xml，不再依赖父类写入本地 /opt/data 缓存文件
			ConfigFile configFile = ConfigService.getConfigFile(NAMESPACE, ConfigFileFormat.XML);
			if (configFile == null) {
				logger().warn("Null log4j2 ConfigFile from Apollo, keeping base configuration");
				return;
			}
			String configContent = configFile.getContent();

			if (configContent == null || configContent.trim().isEmpty()) {
				logger().warn("Empty log4j2 configuration from Apollo, keeping base configuration");
				return;
			}

			if (!(LogManager.getContext(false) instanceof LoggerContext context)) {
				logger().warn("LogManager context is not a Log4j2 LoggerContext, skipping Apollo reload");
				return;
			}
			if (shuttingDown || context.isStopping() || context.isStopped()) {
				logger().warn("Log4j2 LoggerContext is stopping/stopped, skipping Apollo reload");
				return;
			}
			Configuration newConfig = buildValidatedConfiguration(context, configContent);
			if (newConfig == null) {
				logger().warn("Invalid or empty-appender log4j2 configuration from Apollo, keeping existing configuration");
				return;
			}
			if (shuttingDown || context.isStopping() || context.isStopped()) {
				newConfig.stop();
				logger().warn("Log4j2 LoggerContext stopped during Apollo reload, discarding new configuration");
				return;
			}
			try {
				context.start(newConfig);
			} catch (Throwable t) {
				if (context.getConfiguration() != newConfig) {
					try {
						newConfig.stop();
					} catch (Throwable stopErr) {
						t.addSuppressed(stopErr);
					}
				}
				throw t;
			}
			if (shuttingDown) {
				return;
			}

			logger().info("Log4j2 configuration updated from Apollo");
		}
	}

	/**
	 * 校验并预初始化来自 Apollo 的 XML 配置，阻止损坏 XML 或无 Appender 的空配置覆盖现网日志上下文。
	 *
	 * @param context       目标 Log4j2 上下文
	 * @param configContent XML 配置文本
	 * @return 校验通过且包含至少一个 Appender 的配置；否则返回 null
	 * @throws Exception XML 语法非法或解析失败时抛出
	 */
	static Configuration buildValidatedConfiguration(LoggerContext context, String configContent) throws Exception {
		if (configContent == null || configContent.trim().isEmpty()) {
			return null;
		}
		DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
		dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		try {
			dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
		} catch (Exception ignored) {
			// 非 Xerces 实现可能不支持该特性
		}
		try {
			dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
			dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
		} catch (IllegalArgumentException ignored) {
			// 非 JDK 默认 XML 解析器可能不支持外部访问属性
		}
		dbf.setXIncludeAware(false);
		dbf.setExpandEntityReferences(false);
		DocumentBuilder builder = dbf.newDocumentBuilder();
		Document doc = builder.parse(new InputSource(new StringReader(configContent)));
		Element root = doc.getDocumentElement();
		if (root == null || !"Configuration".equalsIgnoreCase(root.getTagName())) {
			return null;
		}
		if (!hasNonEmptyChildSection(root, "Appenders") || !hasNonEmptyChildSection(root, "Loggers")) {
			return null;
		}

		ByteArrayInputStream configInputStream = new ByteArrayInputStream(configContent.getBytes(StandardCharsets.UTF_8));
		ConfigurationSource source = new ConfigurationSource(configInputStream);
		XmlConfiguration newConfig = new XmlConfiguration(context, source);
		try {
			newConfig.initialize();
		} catch (Throwable t) {
			try {
				newConfig.stop();
			} catch (Throwable suppressed) {
				t.addSuppressed(suppressed);
			}
			throw t;
		}
		if (newConfig.getAppenders() == null || newConfig.getAppenders().isEmpty()) {
			newConfig.stop();
			return null;
		}
		return newConfig;
	}

	private static boolean hasNonEmptyChildSection(Element root, String sectionName) {
		org.w3c.dom.NodeList children = root.getChildNodes();
		for (int i = 0; i < children.getLength(); i++) {
			org.w3c.dom.Node child = children.item(i);
			if (child instanceof Element el && sectionName.equalsIgnoreCase(el.getTagName())) {
				org.w3c.dom.NodeList grandChildren = el.getChildNodes();
				for (int j = 0; j < grandChildren.getLength(); j++) {
					if (grandChildren.item(j) instanceof Element) {
						return true;
					}
				}
			}
		}
		return false;
	}

	@Override
	public synchronized void init() throws Exception {
		if (!initialized.compareAndSet(false, true)) {
			return;
		}
		try {
			// 设置必要的系统属性
			setupLogProperties();
			// 先幂等注册配置变更监听器，避免首次拉取抖动失败时永久失去热更新能力
			registerConfigChangeListener();
			// 直接基于 Apollo 内存内容加载，脱离父类 ApolloLoader 对 /opt/data 的磁盘转写依赖
			load(null);

			synchronized (reloadLock) {
				if (shuttingDown) {
					return;
				}
				// 刷新所有日志（仅游戏服/未指定服务类型时预热 BI 流水文件，避免 LoginServer/CrossServer 误刷）
				if (shouldFlushBiLogs(System.getProperty("LOG_SERVICE"))) {
					LoggerManager.flushBiLoggers();
				}
				LoggerManager.markInitialized();
			}
		} catch (Throwable t) {
			initialized.set(false);
			throw t;
		}
	}

	static boolean shouldFlushBiLogs(String logService) {
		return logService == null || logService.isBlank() || "gameserver".equals(logService) || "app".equals(logService);
	}

	private void setupLogProperties() {
		LoggerManager.prepareProperties(null, null);
	}

	private void registerConfigChangeListener() {
		if (shuttingDown || !listenerRegistered.compareAndSet(false, true)) {
			return;
		}
		try {
			ConfigFile configFile = ConfigService.getConfigFile(NAMESPACE, ConfigFileFormat.XML);
			if (configFile == null) {
				listenerRegistered.set(false);
				logger().warn("Null log4j2 ConfigFile from Apollo when registering change listener");
				return;
			}
			ConfigFileChangeListener listener = new ConfigFileChangeListener() {
				@Override
				public void onChange(ConfigFileChangeEvent changeEvent) {
					if (shuttingDown) {
						return;
					}
					try {
						logger().info("Detected log4j2.xml changes from Apollo, reloading configuration...");
						load(null);
					} catch (Exception e) {
						logger().error("Failed to reload log4j2 configuration", e);
					} catch (Error err) {
						logger().error("Fatal error reloading log4j2 configuration", err);
						throw err;
					}
				}
			};
			if (shuttingDown) {
				listenerRegistered.set(false);
				return;
			}
			registeredListener = listener;
			configFile.addChangeListener(listener);
			if (shuttingDown) {
				try {
					configFile.removeChangeListener(listener);
				} catch (Throwable ignored) {
				}
				registeredListener = null;
				listenerRegistered.set(false);
			}
		} catch (Throwable t) {
			registeredListener = null;
			listenerRegistered.set(false);
			throw t;
		}
	}

	@Override
	protected String getFileName() {
		return FILE_NAME;
	}
}