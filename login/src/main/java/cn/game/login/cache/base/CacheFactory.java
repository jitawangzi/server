package cn.game.login.cache.base;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class CacheFactory {

	private static final Logger log = LoggerFactory.getLogger(CacheFactory.class);
	private static Map<Class<? extends BaseCache>, BaseCache> caches = new HashMap<>();
	
	public static <T> T getCache(Class<? extends BaseCache> cacheClass){
		if (cacheClass == null) {
			log.error("Failed to initialize cache: cacheClass is null");
			return null;
		}
		BaseCache c = caches.get(cacheClass);
		if(c == null){
			try {
				c = cacheClass.newInstance();
				c.init();
				caches.put(cacheClass, c);
			} catch (InstantiationException | IllegalAccessException e) {
				log.error("Failed to initialize cache: {}", cacheClass != null ? cacheClass.getName() : "null", e);
				return null;
			}
		}
		return (T)c;
	}
}
