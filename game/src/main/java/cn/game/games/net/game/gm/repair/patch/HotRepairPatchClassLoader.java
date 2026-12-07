package cn.game.games.net.game.gm.repair.patch;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * 隔离热补丁专用类加载器：严格 Parent-First + 白名单包前缀隔离。
 * 优先由父加载器加载全部 JDK、框架与宿主游戏类，仅当父加载器未找到且类名以允许的白名单包前缀开头时才由子加载器定义，
 * 杜绝 Child-First 引发的 LinkageError / ClassCastException 与越权覆写宿主类。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchClassLoader extends URLClassLoader {

	private final String allowedPackagePrefix;

	public HotRepairPatchClassLoader(URL[] urls, ClassLoader parent, String allowedPackagePrefix) {
		super(urls, parent);
		if (allowedPackagePrefix == null || allowedPackagePrefix.isBlank() || !allowedPackagePrefix.endsWith(".")) {
			throw new IllegalArgumentException("allowedPackagePrefix 非法: " + allowedPackagePrefix);
		}
		this.allowedPackagePrefix = allowedPackagePrefix;
	}

	public String getAllowedPackagePrefix() {
		return allowedPackagePrefix;
	}

	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
		synchronized (getClassLoadingLock(name)) {
			Class<?> loaded = findLoadedClass(name);
			if (loaded != null) {
				if (resolve) {
					resolveClass(loaded);
				}
				return loaded;
			}
			ClassLoader parent = getParent();
			if (parent != null) {
				try {
					Class<?> parentLoaded = parent.loadClass(name);
					if (resolve) {
						resolveClass(parentLoaded);
					}
					return parentLoaded;
				} catch (ClassNotFoundException ignored) {
					// 父加载器未找到，继续校验白名单前缀
				}
			}
			if (!name.startsWith(allowedPackagePrefix)) {
				throw new ClassNotFoundException("热补丁隔离类加载器拒绝加载白名单前缀之外的类: " + name
						+ " (allowedPrefix=" + allowedPackagePrefix + ")");
			}
			Class<?> found = findClass(name);
			if (resolve) {
				resolveClass(found);
			}
			return found;
		}
	}
}
