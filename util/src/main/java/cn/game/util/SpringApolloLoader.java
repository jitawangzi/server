package cn.game.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ctrip.framework.apollo.ConfigFile;
import com.ctrip.framework.apollo.ConfigService;
import com.ctrip.framework.apollo.core.enums.ConfigFileFormat;

/**    
 * 使用Appllo中的配置来初始化Spring
 * 2024年11月7日 14:29:42
 * @author SYQ
 */
public class SpringApolloLoader extends ApolloLoader {

	private static Logger logger = LoggerFactory.getLogger(SpringApolloLoader.class);
	private String fileName;

	@Override
	public void init() throws Exception {
		String[] args = ConfigService.getAppConfig().getArrayProperty("springArgs", ",", null);
		if (args == null) { 
			throw new IllegalArgumentException("spring 配置文件没有指定"); 
		}
		String[] contents = new String[args.length];
		for (int i = 0; i < args.length; i++) {
			String name = args[i];
			int dotIdx = name.indexOf('.');
			String namespace = dotIdx > 0 ? name.substring(0, dotIdx) : name;
			ConfigFile configFile = ConfigService.getConfigFile(namespace, ConfigFileFormat.XML);
			if (configFile == null) {
				throw new IllegalStateException("Apollo Spring XML config file not found: " + name);
			}
			String content = configFile.getContent();
			logger.debug("Loaded Spring XML config name={} length={}", name, content != null ? content.length() : 0);
			contents[i] = content;
		}
		SpringContextLoader.loadWithContent(contents);
	}

	@Override
	public void load(String externalConfigFileLocation) throws Exception {
	}
	@Override
	protected String getFileName() {
		return fileName;
	}
}
