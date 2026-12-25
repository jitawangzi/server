package cn.game.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.ConfigFile;
import com.ctrip.framework.apollo.ConfigService;
import com.ctrip.framework.apollo.core.enums.ConfigFileFormat;

/**
 * 初始化spring,将 apollo中的配置文件内容转换为本地的spring的配置文件并加载
 * 
 * 2021年11月9日 下午5:42:23
 * @author SYQ
 */
@Deprecated
public class LocalFileSpringApolloLoader extends SpringApolloLoader {

	private static Logger logger = LoggerFactory.getLogger(LocalFileSpringApolloLoader.class);
	private String fileName;

	@Override
	public void init() throws Exception {
		String[] args = ConfigService.getAppConfig().getArrayProperty("springArgs", ",", null);
		if (args == null) { 
			throw new IllegalArgumentException("spring 配置文件没有指定"); 
		}
		for (int i = 0; i < args.length; i++) {
			fileName = args[i];
			int dotIdx = fileName.indexOf('.');
			String namespace = dotIdx > 0 ? fileName.substring(0, dotIdx) : fileName;
			// 先把配置文件缓存到本地
			ConfigFile configFile = ConfigService.getConfigFile(namespace, ConfigFileFormat.XML);
			if (configFile == null) {
				throw new IllegalStateException("Apollo Spring XML config file not found: " + fileName);
			}
			String content = configFile.getContent();
			logger.debug("Loaded Spring XML config name={} length={}", fileName, content != null ? content.length() : 0);
			String pathName = getPathName();
			String xmlPath = prop2Xml(pathName);
			args[i] = xmlPath; // 转绝对路径
		}
		// 通过本地文件初始化spring
		SpringContextLoader.loadWithFile(args);
	}

	@Override
	public void load(String externalConfigFileLocation) throws Exception {
	}
	@Override
	protected String getFileName() {
		return fileName;
	}
}
