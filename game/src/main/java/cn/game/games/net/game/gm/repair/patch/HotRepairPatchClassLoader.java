package cn.game.games.net.game.gm.repair.patch;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 隔离热补丁专用类加载器：严格 Parent-First + 白名单包前缀隔离。
 * 优先由父加载器加载全部 JDK、框架与宿主游戏类，仅当父加载器未找到且类名以允许的白名单包前缀开头时才由子加载器定义，
 * 杜绝 Child-First 引发的 LinkageError / ClassCastException 与越权覆写宿主类。
 * 支持基于磁盘 stagingJar（URLClassLoader）以及基于内存字节码 Map（零磁盘落盘）两种加载模式。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchClassLoader extends URLClassLoader {

	private final String allowedPackagePrefix;
	private final Map<String, byte[]> memoryClasses;

	public HotRepairPatchClassLoader(URL[] urls, ClassLoader parent, String allowedPackagePrefix) {
		super(urls, parent);
		if (allowedPackagePrefix == null || allowedPackagePrefix.isBlank() || !allowedPackagePrefix.endsWith(".")) {
			throw new IllegalArgumentException("allowedPackagePrefix 非法: " + allowedPackagePrefix);
		}
		this.allowedPackagePrefix = allowedPackagePrefix;
		this.memoryClasses = null;
	}

	/**
	 * 内存字节码隔离类加载器构造器（用于在线编译 / HTTP 上传 JAR / Redis 制品槽免拷分发，零磁盘文件）
	 *
	 * @param memoryClasses 类名(a.b.C) -> .class 字节数组
	 * @param parent 父加载器
	 * @param allowedPackagePrefix 允许加载的白名单包前缀（以 '.' 结尾）
	 */
	public HotRepairPatchClassLoader(Map<String, byte[]> memoryClasses, ClassLoader parent, String allowedPackagePrefix) {
		super(new URL[0], parent);
		if (allowedPackagePrefix == null || allowedPackagePrefix.isBlank() || !allowedPackagePrefix.endsWith(".")) {
			throw new IllegalArgumentException("allowedPackagePrefix 非法: " + allowedPackagePrefix);
		}
		this.allowedPackagePrefix = allowedPackagePrefix;
		this.memoryClasses = new ConcurrentHashMap<>();
		if (memoryClasses != null) {
			for (Map.Entry<String, byte[]> entry : memoryClasses.entrySet()) {
				if (entry.getKey() != null && entry.getValue() != null) {
					this.memoryClasses.put(entry.getKey(), entry.getValue());
				}
			}
		}
	}

	public String getAllowedPackagePrefix() {
		return allowedPackagePrefix;
	}

	public boolean isInMemoryMode() {
		return memoryClasses != null;
	}

	@Override
	protected Class<?> findClass(String name) throws ClassNotFoundException {
		if (memoryClasses != null) {
			byte[] bytes = memoryClasses.get(name);
			if (bytes == null) {
				throw new ClassNotFoundException("内存热补丁类加载器未找到类: " + name);
			}
			return defineClass(name, bytes, 0, bytes.length);
		}
		return super.findClass(name);
	}

	@Override
	public void close() throws IOException {
		try {
			super.close();
		} finally {
			if (memoryClasses != null) {
				memoryClasses.clear();
			}
		}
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
