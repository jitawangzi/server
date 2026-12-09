package cn.game.games.net.game.gm.repair.patch;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle.PatchOperatorEntry;
import cn.game.games.net.game.gm.web.OpsCustomPanelService;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.RedisUtil;

/**
 * 热补丁本地受控扫描、SHA-256 常量时间校验、JAR 安全预扫描、隔离加载、非阻塞排空卸载与 DryRun 演练凭证注册表。
 *
 * @author shuyongqiang
 */
public class HotRepairPatchRegistry {

	private static final Logger log = LoggerFactory.getLogger(HotRepairPatchRegistry.class);

	public static final String SPI_RESOURCE = "META-INF/services/cn.game.games.net.game.gm.repair.patch.HotRepairPatch";
	public static final Pattern JAR_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+\\.jar$");
	public static final Pattern REPAIR_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");
	public static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
	private static final Pattern JAVA_CLASS_NAME_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_$]*(\\.[a-zA-Z_][a-zA-Z0-9_$]*)*$");

	public static final int MAX_JAR_ENTRIES = 1024;
	public static final long MAX_JAR_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L;
	public static final String DRYRUN_KEY_PREFIX = "ops:repair:patch:dryrun:";
	public static final int DRYRUN_TTL_HOURS = 24;

	private static volatile HotRepairPatchRegistry instance;

	private final ReentrantLock registryLock = new ReentrantLock();
	private final Map<String, HotRepairPatchBundle> activeBundles = new ConcurrentHashMap<>();
	private final Map<String, HotRepairPatchBundle> activeByRepairId = new ConcurrentHashMap<>();
	private final Map<String, HotRepairPatchBundle> drainingBundles = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, Map<String, Object>> localDryRunCredentials = new ConcurrentHashMap<>();
	private final Path stagingDir;

	public HotRepairPatchRegistry() {
		this(Path.of(System.getProperty("java.io.tmpdir"), "ops-repair-patch-staging"));
	}

	public HotRepairPatchRegistry(Path stagingDir) {
		this.stagingDir = stagingDir.toAbsolutePath().normalize();
		initAndCleanupStaleStaging();
	}

	public static HotRepairPatchRegistry getInstance() {
		HotRepairPatchRegistry current = instance;
		if (current == null) {
			synchronized (HotRepairPatchRegistry.class) {
				current = instance;
				if (current == null) {
					current = new HotRepairPatchRegistry();
					instance = current;
				}
			}
		}
		return current;
	}

	public Path getStagingDir() {
		return stagingDir;
	}

	private void initAndCleanupStaleStaging() {
		try {
			Files.createDirectories(stagingDir);
			try (Stream<Path> stream = Files.list(stagingDir)) {
				stream.filter(Files::isRegularFile)
						.filter(p -> p.getFileName().toString().endsWith(".jar"))
						.forEach(p -> {
							try {
								Files.deleteIfExists(p);
							} catch (IOException ignored) {
								// 其他进程或当前活跃句柄可能正在使用，忽略即可
							}
						});
			}
		} catch (IOException e) {
			log.warn("初始化热补丁暂存目录失败 dir={}", stagingDir, e);
		}
	}

	/**
	 * 只读扫描本地受控补丁目录中的合法 JAR 文件并计算 SHA-256（不创建 ClassLoader）
	 *
	 * @return 合法 JAR 元数据列表
	 */
	public List<Map<String, Object>> listAvailableJars() {
		Path patchDir = GmSecurityPolicy.resolveRepairPatchDir();
		if (!Files.exists(patchDir) || !Files.isDirectory(patchDir)) {
			return Collections.emptyList();
		}
		final Path rootReal;
		try {
			rootReal = patchDir.toRealPath();
		} catch (IOException e) {
			log.warn("解析补丁目录真实路径失败 dir={}", patchDir, e);
			return Collections.emptyList();
		}
		long maxBytes = GmSecurityPolicy.resolveRepairPatchMaxBytes();
		List<Map<String, Object>> results = new ArrayList<>();
		try (Stream<Path> stream = Files.list(patchDir)) {
			List<Path> entries = stream.toList();
			for (Path entry : entries) {
				String fileName = entry.getFileName().toString();
				if (!JAR_NAME_PATTERN.matcher(fileName).matches()) {
					continue;
				}
				try {
					Path realPath = entry.toRealPath();
					if (!realPath.startsWith(rootReal) || realPath.equals(rootReal)) {
						log.warn("忽略补丁目录内疑似符号链接逃逸文件 file={}, realPath={}", fileName, realPath);
						continue;
					}
					if (!Files.isRegularFile(realPath)) {
						continue;
					}
					long sizeBytes = Files.size(realPath);
					if (sizeBytes <= 0 || sizeBytes > maxBytes) {
						log.warn("忽略体积超限或为空的补丁 JAR file={}, sizeBytes={}, maxBytes={}", fileName, sizeBytes, maxBytes);
						continue;
					}
					String sha256 = computeSha256Hex(realPath, maxBytes);
					Map<String, Object> item = new LinkedHashMap<>();
					item.put("fileName", fileName);
					item.put("sizeBytes", sizeBytes);
					item.put("lastModified", Files.getLastModifiedTime(realPath).toMillis());
					item.put("sha256", sha256);
					results.add(item);
				} catch (Exception e) {
					log.warn("扫描补丁 JAR 异常并跳过 file={}", fileName, e);
				}
			}
		} catch (IOException e) {
			log.error("扫描补丁目录失败 dir={}", patchDir, e);
			return Collections.emptyList();
		}
		results.sort(Comparator.comparing(m -> String.valueOf(m.getOrDefault("fileName", ""))));
		return results;
	}

	/**
	 * 安全校验并加载本地预编译补丁 JAR（单次流式复制到隔离 stagingJar 并常量时间校验 SHA-256，预扫描防越权类/Multi-Release/ZipBomb）
	 *
	 * @param jarFileName JAR 文件名（仅允许白名单字符，禁止路径分隔符）
	 * @param expectedSha256 预期 64 位小写十六进制 SHA-256
	 * @param operator 操作人标识
	 * @return 加载成功后的 HotRepairPatchBundle
	 */
	public HotRepairPatchBundle loadLocalPatch(String jarFileName, String expectedSha256, String operator) {
		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow.getId(),
					"热补丁修数开关未启用 (gm.repair.patchEnabled=false)");
		}
		if (jarFileName == null || jarFileName.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "jarFileName 不能为空");
		}
		String trimmedFileName = jarFileName.trim();
		if (!JAR_NAME_PATTERN.matcher(trimmedFileName).matches()
				|| trimmedFileName.contains("..")
				|| trimmedFileName.contains("/")
				|| trimmedFileName.contains("\\")) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法补丁文件名: " + trimmedFileName);
		}
		if (expectedSha256 == null || !SHA256_HEX_PATTERN.matcher(expectedSha256.trim()).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"expectedSha256 必须为 64 位小写十六进制字符串");
		}
		String normalizedSha = expectedSha256.trim();
		byte[] expectedDigest = HexFormat.of().parseHex(normalizedSha);

		String allowedPrefix;
		long maxBytes;
		try {
			allowedPrefix = GmSecurityPolicy.resolveRepairPatchPackagePrefix();
			maxBytes = GmSecurityPolicy.resolveRepairPatchMaxBytes();
		} catch (IllegalArgumentException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
		}

		Path patchDir = GmSecurityPolicy.resolveRepairPatchDir();
		if (!Files.exists(patchDir) || !Files.isDirectory(patchDir)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁目录不存在");
		}

		Path rootReal;
		Path candidate = patchDir.resolve(trimmedFileName).normalize();
		if (!candidate.startsWith(patchDir)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "路径穿越非法访问: " + trimmedFileName);
		}
		if (!Files.exists(candidate)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁 JAR 文件不存在: " + trimmedFileName);
		}

		Path realSource;
		try {
			rootReal = patchDir.toRealPath();
			realSource = candidate.toRealPath();
		} catch (IOException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "解析补丁文件路径失败: " + e.getMessage());
		}
		if (!realSource.startsWith(rootReal) || realSource.equals(rootReal)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁文件符号链接越界逃逸，拒绝加载: " + trimmedFileName);
		}
		if (!Files.isRegularFile(realSource)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁目标不是常规文件: " + trimmedFileName);
		}

		try {
			long fileSize = Files.size(realSource);
			if (fileSize <= 0) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁 JAR 文件为空: " + trimmedFileName);
			}
			if (fileSize > maxBytes) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 JAR 文件超出体积上限: size=" + fileSize + ", max=" + maxBytes);
			}
		} catch (IOException e) {
			throw new LogicException(ErrorMsgEnum.unknown.getId(), "读取补丁文件大小失败: " + e.getMessage());
		}

		Path stagingJar = null;
		HotRepairPatchClassLoader patchClassLoader = null;
		boolean registered = false;
		try {
			Files.createDirectories(stagingDir);
			stagingJar = stagingDir.resolve(UUID.randomUUID() + ".jar");

			// 单次流式复制至隔离 stagingJar 并计算 SHA-256（防 TOCTOU 与 Windows 源目录文件锁）
			byte[] actualDigest = copyToStagingAndDigest(realSource, stagingJar, maxBytes);
			if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
				String actualHex = HexFormat.of().formatHex(actualDigest);
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 JAR SHA-256 摘要校验失败: expected=" + normalizedSha + ", actual=" + actualHex);
			}

			// 严格预扫描暂存 JAR（条目上限、解压总字节上限、ZipSlip、Multi-Release、module-info、越权包名、自定义面板校验与非法 SPI）
			PrescanResult prescan = prescanJarFile(stagingJar, allowedPrefix);

			// 全路径零旁路：对本地磁盘 patchDir 路径同样执行 ASM9 字节码静态安全扫描
			HotRepairStaticSecurityScanner.scanJarFile(stagingJar).throwIfFailed(trimmedFileName);

			// 创建隔离 Parent-First + 白名单前缀 URLClassLoader 并加载实例化全部 SPI
			URL stagingUrl = stagingJar.toUri().toURL();
			patchClassLoader = new HotRepairPatchClassLoader(
					new URL[] { stagingUrl },
					HotRepairPatch.class.getClassLoader(),
					allowedPrefix);

			Map<String, PatchOperatorEntry> loadedOps = instantiateAndValidateSpis(patchClassLoader, prescan.spiClassNames());

			String patchId = trimmedFileName + "@" + normalizedSha.substring(0, 12);
			HotRepairPatchBundle bundle = new HotRepairPatchBundle(
					patchId,
					trimmedFileName,
					normalizedSha,
					stagingJar,
					HotRepairPatchBundle.SOURCE_LOCAL_DIR,
					patchClassLoader,
					loadedOps,
					prescan.customPanels(),
					operator);

			// 在注册锁下执行强碰撞检查、清理历史 DryRun 凭证并原子上架
			registerBundleAtomic(bundle);
			registered = true;

			log.info("热补丁包加载成功 patchId={}, sha256={}, sourceType={}, repairIds={}, panelIds={}, operator={}",
					bundle.getPatchId(), bundle.getSha256(), bundle.getSourceType(),
					bundle.getRepairIds(), bundle.getPanelIds(), bundle.getLoadedBy());
			return bundle;
		} catch (LogicException le) {
			throw le;
		} catch (Throwable t) {
			log.error("加载热补丁 JAR 失败 file={}", trimmedFileName, t);
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"加载热补丁失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
		} finally {
			if (!registered) {
				closeQuietly(patchClassLoader);
				deleteQuietly(stagingJar);
			}
		}
	}

	/**
	 * 从内存 JAR 字节流直接加载热补丁（兼容 4 参签名，默认 sourceType=UPLOAD_JAR）
	 */
	public HotRepairPatchBundle loadPatchFromBytes(String artifactName, byte[] jarBytes, String expectedSha256, String operator) {
		return loadPatchFromBytes(artifactName, jarBytes, expectedSha256, operator, HotRepairPatchBundle.SOURCE_UPLOAD_JAR);
	}

	/**
	 * 零磁盘内存加载热补丁 JAR 字节流（用于 JDK 21 在线源码编译、HTTP 上传预编译 JAR 及 Redis 制品槽集群免拷分发）。
	 * 复用完整体积/SHA-256 常量时间校验、ZipSlip/ZipBomb/Multi-Release/module-info/自定义面板预检、
	 * ASM9 字节码静态安全扫描、内存隔离 ClassLoader、uiSchema 纯 JDK 深拷贝净化与原子排空卸载状态机。
	 */
	public HotRepairPatchBundle loadPatchFromBytes(
			String artifactName,
			byte[] jarBytes,
			String expectedSha256,
			String operator,
			String sourceType) {

		if (!GmSecurityPolicy.isRepairPatchEnabled()) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow.getId(),
					"热补丁修数开关未启用 (gm.repair.patchEnabled=false)");
		}
		if (artifactName == null || artifactName.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "artifactName 不能为空");
		}
		String trimmedName = artifactName.trim();
		if (!JAR_NAME_PATTERN.matcher(trimmedName).matches()
				|| trimmedName.contains("..")
				|| trimmedName.contains("/")
				|| trimmedName.contains("\\")) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法补丁制品名: " + trimmedName);
		}
		if (jarBytes == null || jarBytes.length == 0) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁 JAR 字节流不能为空");
		}
		if (expectedSha256 == null || !SHA256_HEX_PATTERN.matcher(expectedSha256.trim()).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"expectedSha256 必须为 64 位小写十六进制字符串");
		}
		String normalizedSha = expectedSha256.trim();
		byte[] expectedDigest = HexFormat.of().parseHex(normalizedSha);

		String allowedPrefix;
		long maxArtifactBytes;
		try {
			allowedPrefix = GmSecurityPolicy.resolveRepairPatchPackagePrefix();
			maxArtifactBytes = GmSecurityPolicy.resolveRepairArtifactMaxBytes();
		} catch (IllegalArgumentException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
		}
		if (jarBytes.length > maxArtifactBytes) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"内存补丁 JAR 体积超出上限: size=" + jarBytes.length + ", max=" + maxArtifactBytes);
		}

		// 常量时间比对 SHA-256
		byte[] actualDigest = computeSha256Digest(jarBytes);
		if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
			String actualHex = HexFormat.of().formatHex(actualDigest);
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"内存补丁 JAR SHA-256 摘要校验失败: expected=" + normalizedSha + ", actual=" + actualHex);
		}

		HotRepairPatchClassLoader patchClassLoader = null;
		boolean registered = false;
		try {
			PrescanResult prescan = prescanJarBytes(jarBytes, allowedPrefix);

			// ASM9 字节码静态安全扫描
			HotRepairStaticSecurityScanner.scanClassMap(prescan.memoryClasses()).throwIfFailed(trimmedName);

			// 创建零磁盘内存隔离 ClassLoader
			patchClassLoader = new HotRepairPatchClassLoader(
					prescan.memoryClasses(),
					HotRepairPatch.class.getClassLoader(),
					allowedPrefix);

			Map<String, PatchOperatorEntry> loadedOps = instantiateAndValidateSpis(patchClassLoader, prescan.spiClassNames());

			String patchId = trimmedName + "@" + normalizedSha.substring(0, 12);
			HotRepairPatchBundle bundle = new HotRepairPatchBundle(
					patchId,
					trimmedName,
					normalizedSha,
					null,
					sourceType,
					patchClassLoader,
					loadedOps,
					prescan.customPanels(),
					operator);

			registerBundleAtomic(bundle);
			registered = true;

			log.info("内存热补丁包加载成功 patchId={}, sha256={}, sourceType={}, repairIds={}, panelIds={}, operator={}",
					bundle.getPatchId(), bundle.getSha256(), bundle.getSourceType(),
					bundle.getRepairIds(), bundle.getPanelIds(), bundle.getLoadedBy());
			return bundle;
		} catch (LogicException le) {
			throw le;
		} catch (Throwable t) {
			log.error("加载内存热补丁 JAR 失败 artifact={}", trimmedName, t);
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"加载内存热补丁失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
		} finally {
			if (!registered) {
				closeQuietly(patchClassLoader);
			}
		}
	}

	private Map<String, PatchOperatorEntry> instantiateAndValidateSpis(
			HotRepairPatchClassLoader patchClassLoader,
			List<String> spiClassNames) throws Exception {
		Map<String, PatchOperatorEntry> loadedOps = new LinkedHashMap<>();
		Set<String> lowerIdsInJar = new HashSet<>();
		for (String clsName : spiClassNames) {
			Class<?> cls = patchClassLoader.loadClass(clsName);
			if (cls.getClassLoader() != patchClassLoader) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 SPI 类未由隔离类加载器加载（禁止复用/劫持父加载器类）: " + clsName);
			}
			if (!HotRepairPatch.class.isAssignableFrom(cls)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 SPI 类未实现 HotRepairPatch 接口: " + clsName);
			}
			HotRepairPatch patch = (HotRepairPatch) cls.getDeclaredConstructor().newInstance();
			PatchOperatorEntry entry = validateAndWrapPatch(patch, clsName);
			String lowerId = entry.getRepairId().toLowerCase(Locale.ROOT);
			if (!lowerIdsInJar.add(lowerId)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"同一补丁 JAR 内声明了重复 repairId: " + entry.getRepairId());
			}
			loadedOps.put(entry.getRepairId(), entry);
		}
		return loadedOps;
	}

	private void registerBundleAtomic(HotRepairPatchBundle bundle) {
		registryLock.lock();
		try {
			validateNoCollisionsLocked(bundle);
			for (String rid : bundle.getRepairIds()) {
				clearDryRunCredential(rid, bundle.getSha256());
			}
			activeBundles.put(bundle.getPatchId(), bundle);
			for (String rid : bundle.getRepairIds()) {
				activeByRepairId.put(rid, bundle);
			}
		} finally {
			registryLock.unlock();
		}
	}

	private static byte[] computeSha256Digest(byte[] bytes) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			return md.digest(bytes);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
		}
	}

	private byte[] copyToStagingAndDigest(Path source, Path staging, long maxBytes) throws IOException {
		MessageDigest md;
		try {
			md = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
		}
		long total = 0L;
		byte[] buf = new byte[8192];
		try (InputStream in = Files.newInputStream(source);
				OutputStream out = Files.newOutputStream(staging)) {
			int read;
			while ((read = in.read(buf)) != -1) {
				total += read;
				if (total > maxBytes) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"补丁 JAR 实际流体积超出上限: max=" + maxBytes);
				}
				md.update(buf, 0, read);
				out.write(buf, 0, read);
			}
		}
		if (total <= 0) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "补丁 JAR 内容为空");
		}
		return md.digest();
	}

	private record PrescanResult(
			List<String> spiClassNames,
			Map<String, byte[]> memoryClasses,
			Map<String, String> customPanels) {
	}

	private PrescanResult prescanJarFile(Path stagingJar, String allowedPrefix) throws IOException {
		Set<String> spiClasses = new LinkedHashSet<>();
		Map<String, String> customPanels = new LinkedHashMap<>();
		boolean foundSpiFile = false;
		int entryCount = 0;
		long totalUncompressed = 0L;
		byte[] drainBuf = new byte[8192];

		try (JarFile jarFile = new JarFile(stagingJar.toFile(), false)) {
			Enumeration<JarEntry> entries = jarFile.entries();
			while (entries.hasMoreElements()) {
				JarEntry entry = entries.nextElement();
				entryCount++;
				if (entryCount > MAX_JAR_ENTRIES) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"补丁 JAR 条目数量超限 (max=" + MAX_JAR_ENTRIES + ")");
				}
				String name = entry.getName();
				validateJarEntryNameAndType(name, entry.isDirectory(), allowedPrefix);
				String upper = name.toUpperCase(Locale.ROOT);
				if (upper.startsWith("META-INF/SERVICES/") && !entry.isDirectory()) {
					foundSpiFile = true;
				}
				if (!entry.isDirectory()) {
					if (SPI_RESOURCE.equals(name)) {
						try (InputStream is = jarFile.getInputStream(entry)) {
							byte[] spiBytes = readBoundedEntry(is, MAX_JAR_UNCOMPRESSED_BYTES - totalUncompressed);
							totalUncompressed += spiBytes.length;
							parseSpiClasses(spiBytes, allowedPrefix, spiClasses);
						}
					} else if (isCustomPanelEntry(name)) {
						String panelId = extractCustomPanelId(name);
						try (InputStream is = jarFile.getInputStream(entry)) {
							byte[] panelBytes = readBoundedEntry(is, MAX_JAR_UNCOMPRESSED_BYTES - totalUncompressed);
							totalUncompressed += panelBytes.length;
							String html = OpsCustomPanelService.validateAndDecodePanelHtml(panelId, panelBytes);
							customPanels.put(panelId, html);
						}
					} else {
						try (InputStream is = jarFile.getInputStream(entry)) {
							int n;
							while ((n = is.read(drainBuf)) != -1) {
								totalUncompressed += n;
								if (totalUncompressed > MAX_JAR_UNCOMPRESSED_BYTES) {
									throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
											"补丁 JAR 解压总字节超限 (max=" + MAX_JAR_UNCOMPRESSED_BYTES + ")");
								}
							}
						}
					}
				}
			}
		}

		if (!foundSpiFile || spiClasses.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 JAR 缺少有效 SPI 声明文件或未声明任何 HotRepairPatch 实现类: " + SPI_RESOURCE);
		}
		return new PrescanResult(new ArrayList<>(spiClasses), Collections.emptyMap(), customPanels);
	}

	private PrescanResult prescanJarBytes(byte[] jarBytes, String allowedPrefix) throws IOException {
		Set<String> spiClasses = new LinkedHashSet<>();
		Map<String, byte[]> memoryClasses = new LinkedHashMap<>();
		Map<String, String> customPanels = new LinkedHashMap<>();
		boolean foundSpiFile = false;
		int entryCount = 0;
		long totalUncompressed = 0L;
		byte[] drainBuf = new byte[8192];

		try (JarInputStream jis = new JarInputStream(new ByteArrayInputStream(jarBytes), false)) {
			JarEntry entry;
			while ((entry = jis.getNextJarEntry()) != null) {
				entryCount++;
				if (entryCount > MAX_JAR_ENTRIES) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"补丁 JAR 条目数量超限 (max=" + MAX_JAR_ENTRIES + ")");
				}
				String name = entry.getName();
				validateJarEntryNameAndType(name, entry.isDirectory(), allowedPrefix);
				String upper = name.toUpperCase(Locale.ROOT);
				if (upper.startsWith("META-INF/SERVICES/") && !entry.isDirectory()) {
					foundSpiFile = true;
				}
				if (!entry.isDirectory()) {
					if (SPI_RESOURCE.equals(name)) {
						byte[] spiBytes = readBoundedEntry(jis, MAX_JAR_UNCOMPRESSED_BYTES - totalUncompressed);
						totalUncompressed += spiBytes.length;
						parseSpiClasses(spiBytes, allowedPrefix, spiClasses);
					} else if (name.endsWith(".class")) {
						String className = name.substring(0, name.length() - 6).replace('/', '.');
						byte[] clsBytes = readBoundedEntry(jis, MAX_JAR_UNCOMPRESSED_BYTES - totalUncompressed);
						totalUncompressed += clsBytes.length;
						memoryClasses.put(className, clsBytes);
					} else if (isCustomPanelEntry(name)) {
						String panelId = extractCustomPanelId(name);
						byte[] panelBytes = readBoundedEntry(jis, MAX_JAR_UNCOMPRESSED_BYTES - totalUncompressed);
						totalUncompressed += panelBytes.length;
						String html = OpsCustomPanelService.validateAndDecodePanelHtml(panelId, panelBytes);
						customPanels.put(panelId, html);
					} else {
						int n;
						while ((n = jis.read(drainBuf)) != -1) {
							totalUncompressed += n;
							if (totalUncompressed > MAX_JAR_UNCOMPRESSED_BYTES) {
								throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
										"补丁 JAR 解压总字节超限 (max=" + MAX_JAR_UNCOMPRESSED_BYTES + ")");
							}
						}
					}
				}
			}
		}

		if (!foundSpiFile || spiClasses.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 JAR 缺少有效 SPI 声明文件或未声明任何 HotRepairPatch 实现类: " + SPI_RESOURCE);
		}
		if (memoryClasses.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"内存补丁 JAR 中不包含任何 .class 文件");
		}
		return new PrescanResult(new ArrayList<>(spiClasses), memoryClasses, customPanels);
	}

	private void validateJarEntryNameAndType(String name, boolean isDirectory, String allowedPrefix) {
		if (name == null || name.isEmpty()
				|| name.startsWith("/") || name.startsWith("\\")
				|| name.contains("\\") || containsPathTraversalSegment(name)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 JAR 包含非法路径条目: " + name);
		}
		String upper = name.toUpperCase(Locale.ROOT);
		if (upper.startsWith("META-INF/VERSIONS/")) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"禁止 Multi-Release JAR 条目 (META-INF/versions): " + name);
		}
		if ("module-info.class".equals(name) || name.endsWith("/module-info.class")) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"禁止包含 module-info.class: " + name);
		}
		if (upper.startsWith("META-INF/SERVICES/") && !isDirectory) {
			if (!SPI_RESOURCE.equals(name)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"禁止声明非目标 HotRepairPatch SPI 服务文件: " + name);
			}
		}
		if (name.endsWith(".class") && !isDirectory) {
			String className = name.substring(0, name.length() - 6).replace('/', '.');
			if (!className.startsWith(allowedPrefix)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 JAR 包含白名单前缀之外的越权类: " + className + " (allowedPrefix=" + allowedPrefix + ")");
			}
		}
	}

	private boolean isCustomPanelEntry(String entryName) {
		return entryName != null
				&& entryName.startsWith(OpsCustomPanelService.PANEL_ENTRY_PREFIX)
				&& entryName.endsWith(".html")
				&& entryName.indexOf('/', OpsCustomPanelService.PANEL_ENTRY_PREFIX.length()) < 0;
	}

	private String extractCustomPanelId(String entryName) {
		return entryName.substring(OpsCustomPanelService.PANEL_ENTRY_PREFIX.length(), entryName.length() - 5);
	}

	private void parseSpiClasses(byte[] spiBytes, String allowedPrefix, Set<String> spiClasses) throws IOException {
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(new ByteArrayInputStream(spiBytes), StandardCharsets.UTF_8))) {
			String line;
			boolean firstLine = true;
			while ((line = reader.readLine()) != null) {
				if (firstLine && line.startsWith("\uFEFF")) {
					line = line.substring(1);
				}
				firstLine = false;
				int commentIdx = line.indexOf('#');
				if (commentIdx >= 0) {
					line = line.substring(0, commentIdx);
				}
				String trimmed = line.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				if (!JAVA_CLASS_NAME_PATTERN.matcher(trimmed).matches()
						|| !trimmed.startsWith(allowedPrefix)) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"SPI 文件声明了非法或越权类名: " + trimmed + " (allowedPrefix=" + allowedPrefix + ")");
				}
				spiClasses.add(trimmed);
			}
		}
	}

	private boolean containsPathTraversalSegment(String entryName) {
		String[] segments = entryName.split("/");
		for (String seg : segments) {
			if ("..".equals(seg)) {
				return true;
			}
		}
		return false;
	}

	private byte[] readBoundedEntry(InputStream is, long maxRemaining) throws IOException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		long total = 0;
		int n;
		while ((n = is.read(buf)) != -1) {
			total += n;
			if (total > maxRemaining) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 JAR 解压总字节超限 (max=" + MAX_JAR_UNCOMPRESSED_BYTES + ")");
			}
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	private PatchOperatorEntry validateAndWrapPatch(HotRepairPatch patch, String clsName) {
		String rawId = patch.repairId();
		if (rawId == null || rawId.isBlank() || !REPAIR_ID_PATTERN.matcher(rawId.trim()).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 repairId 非法（须匹配 ^[a-zA-Z0-9._-]{1,64}$）: " + rawId + " in " + clsName);
		}
		String repairId = rawId.trim();
		if (OpsRepairService.isBuiltInRepairId(repairId)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 repairId 禁止与内置修数算子或历史别名重名: " + repairId);
		}
		List<String> affected = sanitizeStringList(patch.affectedModules());
		if (affected.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁算子 affectedModules() 不能为空（防止快照采集退化为全模块扫描）: " + repairId);
		}
		List<String> requiredParams = sanitizeStringList(patch.requiredParams());
		List<String> optionalParams = sanitizeStringList(patch.optionalParams());
		String description = patch.description() != null ? patch.description().trim() : "";
		Map<String, Object> sanitizedUiSchema = sanitizeUiSchema(patch.uiSchema(), repairId);
		return new PatchOperatorEntry(repairId, description, requiredParams, optionalParams, affected, sanitizedUiSchema, patch);
	}

	private static final int MAX_UI_SCHEMA_DEPTH = 8;
	private static final int MAX_UI_SCHEMA_NODES = 256;

	/**
	 * 递归深拷贝并严格类型校验 uiSchema() 返回值：仅允许纯 JDK 不可变基础类型
	 * （Map&lt;String, ?&gt;、List&lt;?&gt;、String、Number、Boolean、null），严禁补丁自定义类进入宿主缓存钉死 Metaspace。
	 */
	public static Map<String, Object> sanitizeUiSchema(Map<String, Object> rawSchema, String repairId) {
		if (rawSchema == null || rawSchema.isEmpty()) {
			return Collections.emptyMap();
		}
		int[] nodeCounter = new int[] { 0 };
		Object sanitized = sanitizeUiSchemaValue(rawSchema, 0, nodeCounter, repairId);
		if (!(sanitized instanceof Map<?, ?>)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 uiSchema() 根节点必须为 Map: " + repairId);
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> result = (Map<String, Object>) sanitized;
		return result;
	}

	private static Object sanitizeUiSchemaValue(Object val, int depth, int[] nodeCounter, String repairId) {
		if (depth > MAX_UI_SCHEMA_DEPTH) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 uiSchema() 嵌套层级超出上限(" + MAX_UI_SCHEMA_DEPTH + "): " + repairId);
		}
		if (++nodeCounter[0] > MAX_UI_SCHEMA_NODES) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"补丁 uiSchema() 节点总数超出上限(" + MAX_UI_SCHEMA_NODES + "): " + repairId);
		}
		if (val == null) {
			return null;
		}
		if (val instanceof String s) {
			return s;
		}
		if (val instanceof Boolean b) {
			return b;
		}
		// 仅允许标准 JDK 数值基础包装类（拒绝补丁自定义 Number 子类！）
		if (val.getClass() == Integer.class
				|| val.getClass() == Long.class
				|| val.getClass() == Double.class
				|| val.getClass() == Float.class
				|| val.getClass() == Short.class
				|| val.getClass() == Byte.class) {
			return val;
		}
		// 拒绝非 JDK 引导类加载器加载的自定义 Map/List 实现，避免类加载器逃逸；只复制标准数据并重建纯 LinkedHashMap/ArrayList
		if (val instanceof Map<?, ?> map) {
			if (map.getClass().getClassLoader() != null) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 uiSchema() 禁止返回非 JDK 自定义 Map 类型（防 Metaspace 泄漏）: "
								+ map.getClass().getName() + " in " + repairId);
			}
			Map<String, Object> copy = new LinkedHashMap<>(map.size());
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				if (!(entry.getKey() instanceof String k)) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"补丁 uiSchema() Map 的键必须为 String 类型: " + entry.getKey() + " in " + repairId);
				}
				copy.put(k, sanitizeUiSchemaValue(entry.getValue(), depth + 1, nodeCounter, repairId));
			}
			return Collections.unmodifiableMap(copy);
		}
		if (val instanceof List<?> list) {
			if (list.getClass().getClassLoader() != null) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 uiSchema() 禁止返回非 JDK 自定义 List 类型（防 Metaspace 泄漏）: "
								+ list.getClass().getName() + " in " + repairId);
			}
			List<Object> copy = new ArrayList<>(list.size());
			for (Object item : list) {
				copy.add(sanitizeUiSchemaValue(item, depth + 1, nodeCounter, repairId));
			}
			return Collections.unmodifiableList(copy);
		}
		throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
				"补丁 uiSchema() 包含非法的非 JDK 基础类型（防 Metaspace 泄漏）: "
						+ val.getClass().getName() + " in " + repairId);
	}

	private List<String> sanitizeStringList(List<String> raw) {
		if (raw == null || raw.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> cleaned = new ArrayList<>(raw.size());
		for (String item : raw) {
			if (item != null && !item.isBlank()) {
				cleaned.add(item.trim());
			}
		}
		return cleaned;
	}

	private void validateNoCollisionsLocked(HotRepairPatchBundle incoming) {
		for (String rid : incoming.getRepairIds()) {
			if (OpsRepairService.isBuiltInRepairId(rid)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁 repairId 禁止与内置修数算子或历史别名重名: " + rid);
			}
		}
		checkBundleCollisionAgainst(incoming, activeBundles.values(), "ACTIVE");
		checkBundleCollisionAgainst(incoming, drainingBundles.values(), "DRAINING");
	}

	private void checkBundleCollisionAgainst(
			HotRepairPatchBundle incoming,
			Iterable<HotRepairPatchBundle> existingBundles,
			String stateLabel) {
		for (HotRepairPatchBundle existing : existingBundles) {
			if (existing.getPatchId().equalsIgnoreCase(incoming.getPatchId())) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"补丁包 patchId 已处于 " + stateLabel + " 状态，禁止重复加载: " + incoming.getPatchId());
			}
			for (String inId : incoming.getRepairIds()) {
				for (String exId : existing.getRepairIds()) {
					if (inId.equalsIgnoreCase(exId)) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"补丁算子 repairId 与当前 " + stateLabel + " 补丁(" + existing.getPatchId() + ")重名冲突: " + inId);
					}
				}
			}
		}
	}

	/**
	 * 尝试获取指定补丁算子的在途执行租约（校验 ACTIVE 状态与 expectedSha256 常量时间一致，并发保护 inFlight）
	 *
	 * @param repairId 算子 ID
	 * @param expectedSha256 预期补丁 SHA-256
	 * @return AcquireResult（成功时调用方必须在 finally 中调用 release）
	 */
	public AcquireResult tryAcquire(String repairId, String expectedSha256) {
		if (repairId == null || repairId.isBlank()) {
			return AcquireResult.fail(ErrorMsgEnum.request_parameter_error, "repairId 不能为空");
		}
		String trimmedId = repairId.trim();
		HotRepairPatchBundle bundle = activeByRepairId.get(trimmedId);
		if (bundle == null) {
			if (isRepairIdDraining(trimmedId)) {
				return AcquireResult.fail(ErrorMsgEnum.request_parameter_error,
						"补丁算子正在排空卸载中 (DRAINING)，拒绝新执行: " + trimmedId);
			}
			return AcquireResult.notFound("未知具名修数算子: " + trimmedId);
		}
		if (expectedSha256 == null || expectedSha256.isBlank()) {
			return AcquireResult.fail(ErrorMsgEnum.request_parameter_error,
					"执行热补丁算子必须显式提供 expectedPatchSha256: " + trimmedId);
		}
		String trimmedExpected = expectedSha256.trim().toLowerCase(Locale.ROOT);
		if (!MessageDigest.isEqual(
				trimmedExpected.getBytes(StandardCharsets.UTF_8),
				bundle.getSha256().getBytes(StandardCharsets.UTF_8))) {
			return AcquireResult.fail(ErrorMsgEnum.request_parameter_error,
					"热补丁 SHA-256 版本不一致: repairId=" + trimmedId
							+ ", expected=" + trimmedExpected + ", actual=" + bundle.getSha256());
		}

		bundle.inFlight.incrementAndGet();
		if (bundle.state.get() != HotRepairPatchState.ACTIVE) {
			if (bundle.inFlight.decrementAndGet() == 0) {
				tryScheduleAsyncCloseIfDrained(bundle);
			}
			return AcquireResult.fail(ErrorMsgEnum.request_parameter_error,
					"补丁算子已进入排空卸载状态 (DRAINING)，拒绝新执行: " + trimmedId);
		}
		PatchOperatorEntry entry = bundle.getOperator(trimmedId);
		if (entry == null || entry.getInstance() == null) {
			release(bundle);
			return AcquireResult.fail(ErrorMsgEnum.unknown, "补丁算子实例不可用: " + trimmedId);
		}
		return AcquireResult.ok(bundle, entry);
	}

	/**
	 * 释放补丁算子的在途执行计数；若已进入 DRAINING 且在途数归零，异步触发关闭 ClassLoader 与清理暂存文件
	 *
	 * @param bundle 补丁包句柄
	 */
	public void release(HotRepairPatchBundle bundle) {
		if (bundle == null) {
			return;
		}
		int remaining = bundle.inFlight.decrementAndGet();
		if (remaining == 0 && bundle.state.get() == HotRepairPatchState.DRAINING) {
			tryScheduleAsyncCloseIfDrained(bundle);
		}
	}

	/**
	 * 非阻塞排空卸载本地补丁包：原子 CAS ACTIVE -&gt; DRAINING，摘除路由并清除 DryRun 凭证；
	 * 若当前无在途执行立即异步调度关闭，否则等待最后一条在途执行 release 归零后自动关闭。
	 *
	 * @param patchIdOrSha256 patchId 或完整 SHA-256
	 * @param operator 操作人
	 * @return 卸载结果快照（绝不在调用线程等待排空完成）
	 */
	public UnloadResult unloadLocalPatch(String patchIdOrSha256, String operator) {
		if (patchIdOrSha256 == null || patchIdOrSha256.isBlank()) {
			return UnloadResult.fail("patchId 不能为空");
		}
		String key = patchIdOrSha256.trim();
		HotRepairPatchBundle target = null;
		HotRepairPatchBundle alreadyDraining = null;

		registryLock.lock();
		try {
			for (HotRepairPatchBundle b : activeBundles.values()) {
				if (b.getPatchId().equals(key) || b.getSha256().equalsIgnoreCase(key)) {
					target = b;
					break;
				}
			}
			if (target != null) {
				target.markUnloadedBy(operator);
				// 先于 ACTIVE -> DRAINING 发布到 drainingBundles，建立 happens-before 顺序，
				// 避免并发 tryAcquire/release 观测到 DRAINING 后先执行 drainingBundles.remove 导致 UNLOADED 句柄残留
				drainingBundles.put(target.getPatchId(), target);
				if (target.state.compareAndSet(HotRepairPatchState.ACTIVE, HotRepairPatchState.DRAINING)) {
					activeBundles.remove(target.getPatchId(), target);
					for (String rid : target.getRepairIds()) {
						activeByRepairId.remove(rid, target);
					}
					for (String rid : target.getRepairIds()) {
						clearDryRunCredential(rid, target.getSha256());
					}
				} else {
					drainingBundles.remove(target.getPatchId(), target);
					target = null;
				}
			} else {
				for (HotRepairPatchBundle b : drainingBundles.values()) {
					if (b.getPatchId().equals(key) || b.getSha256().equalsIgnoreCase(key)) {
						alreadyDraining = b;
						break;
					}
				}
			}
		} finally {
			registryLock.unlock();
		}

		if (target == null) {
			if (alreadyDraining != null) {
				int inFlight = alreadyDraining.getInFlightCount();
				if (inFlight == 0) {
					tryScheduleAsyncCloseIfDrained(alreadyDraining);
				}
				return UnloadResult.ok(alreadyDraining, true, "补丁包已在排空卸载中");
			}
			return UnloadResult.notFound("未找到匹配的活跃补丁包: " + key);
		}

		int inFlight = target.getInFlightCount();
		if (inFlight == 0) {
			tryScheduleAsyncCloseIfDrained(target);
		}
		log.info("热补丁包已进入排空卸载 patchId={}, inFlight={}, operator={}",
				target.getPatchId(), inFlight, target.getUnloadedBy());
		return UnloadResult.ok(target, false, inFlight == 0 ? "已触发异步排空关闭" : "已进入 DRAINING 等待在途执行完成");
	}

	private void tryScheduleAsyncCloseIfDrained(HotRepairPatchBundle bundle) {
		if (bundle.state.get() != HotRepairPatchState.DRAINING) {
			return;
		}
		if (bundle.inFlight.get() != 0) {
			return;
		}
		if (!bundle.closeScheduled.compareAndSet(false, true)) {
			return;
		}
		Thread.ofVirtual()
				.name("ops-patch-close-" + bundle.getPatchId())
				.start(() -> {
					try {
						HotRepairPatchClassLoader cl = bundle.getClassLoader();
						closeQuietly(cl);
						bundle.clearReferences();
						deleteQuietly(bundle.getStagingJar());
						bundle.markUnloadedCompleted();
						log.info("热补丁包排空关闭与暂存文件清理完成 patchId={}", bundle.getPatchId());
					} catch (Throwable t) {
						log.error("热补丁包异步关闭异常 patchId={}", bundle.getPatchId(), t);
						bundle.markUnloadedCompleted();
					} finally {
						drainingBundles.remove(bundle.getPatchId(), bundle);
					}
				});
	}

	/**
	 * 查询当前活跃的补丁包（只读快照）
	 *
	 * @param repairId 算子 ID
	 * @return 活跃补丁包，未找到返回 null
	 */
	public HotRepairPatchBundle findActiveBundleByRepairId(String repairId) {
		if (repairId == null || repairId.isBlank()) {
			return null;
		}
		return activeByRepairId.get(repairId.trim());
	}

	/**
	 * 判断指定 repairId 是否正在 DRAINING 排空卸载中
	 *
	 * @param repairId 算子 ID
	 * @return true 表示正在排空
	 */
	public boolean isRepairIdDraining(String repairId) {
		if (repairId == null || repairId.isBlank()) {
			return false;
		}
		String trimmed = repairId.trim();
		for (HotRepairPatchBundle b : drainingBundles.values()) {
			for (String rid : b.getRepairIds()) {
				if (rid.equals(trimmed)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * 按 patchId 查活跃或排空中的补丁包
	 *
	 * @param patchId 补丁包 ID
	 * @return 补丁包或 null
	 */
	public HotRepairPatchBundle findBundle(String patchId) {
		if (patchId == null || patchId.isBlank()) {
			return null;
		}
		HotRepairPatchBundle active = activeBundles.get(patchId.trim());
		return active != null ? active : drainingBundles.get(patchId.trim());
	}

	/**
	 * 返回所有当前 ACTIVE 的补丁算子元数据（供 OpsRepairService.list() 增量追加）
	 *
	 * @return 补丁算子元数据列表
	 */
	public List<Map<String, Object>> listActiveOperators() {
		if (activeBundles.isEmpty()) {
			return Collections.emptyList();
		}
		List<HotRepairPatchBundle> bundles = new ArrayList<>(activeBundles.values());
		bundles.sort(Comparator.comparing(HotRepairPatchBundle::getPatchId));
		List<Map<String, Object>> list = new ArrayList<>();
		for (HotRepairPatchBundle bundle : bundles) {
			if (bundle.getState() != HotRepairPatchState.ACTIVE) {
				continue;
			}
			for (PatchOperatorEntry entry : bundle.getOperators().values()) {
				Map<String, Object> map = new LinkedHashMap<>();
				map.put("repairId", entry.getRepairId());
				map.put("description", entry.getDescription());
				map.put("requiredParams", entry.getRequiredParams());
				map.put("optionalParams", entry.getOptionalParams());
				map.put("supportsDryRun", true);
				map.put("affectedModules", entry.getAffectedModules());
				map.put("uiSchema", entry.getUiSchema());
				map.put("globalScope", false);
				map.put("source", "PATCH");
				map.put("sourceType", bundle.getSourceType());
				map.put("patchId", bundle.getPatchId());
				map.put("patchSha256", bundle.getSha256());
				map.put("jarFileName", bundle.getJarFileName());
				map.put("panelIds", bundle.getPanelIds());
				map.put("dryRunVerified", isDryRunVerified(entry.getRepairId(), bundle.getSha256()));
				map.put("patchState", bundle.getState().name());
				list.add(map);
			}
		}
		return list;
	}

	/**
	 * 构造本节点补丁状态快照（供 listOpsRepairPatches RPC 与 HTTP /patches 使用，不含物理 patchDir）
	 *
	 * @param serverId 当前节点 ID
	 * @return 状态快照 Map
	 */
	public Map<String, Object> buildLocalStatusSnapshot(String serverId) {
		Map<String, HotRepairPatchBundle> dedup = new LinkedHashMap<>();
		for (HotRepairPatchBundle b : activeBundles.values()) {
			dedup.put(b.getPatchId(), b);
		}
		for (HotRepairPatchBundle b : drainingBundles.values()) {
			dedup.put(b.getPatchId(), b);
		}
		List<HotRepairPatchBundle> all = new ArrayList<>(dedup.values());
		all.sort(Comparator.comparing(HotRepairPatchBundle::getPatchId));
		List<Map<String, Object>> patchList = new ArrayList<>(all.size());
		int activeCnt = 0;
		int drainingCnt = 0;
		for (HotRepairPatchBundle bundle : all) {
			HotRepairPatchState st = bundle.getState();
			if (st == HotRepairPatchState.UNLOADED) {
				continue;
			}
			if (st == HotRepairPatchState.ACTIVE) {
				activeCnt++;
			} else if (st == HotRepairPatchState.DRAINING) {
				drainingCnt++;
			}
			patchList.add(toBundleSummaryMap(bundle));
		}
		Map<String, Object> snapshot = new LinkedHashMap<>();
		snapshot.put("serverId", serverId != null ? serverId : "");
		snapshot.put("ok", true);
		snapshot.put("patchEnabled", GmSecurityPolicy.isRepairPatchEnabled());
		snapshot.put("activeCount", activeCnt);
		snapshot.put("drainingCount", drainingCnt);
		snapshot.put("patches", patchList);
		return snapshot;
	}

	public Map<String, Object> toBundleSummaryMap(HotRepairPatchBundle bundle) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("patchId", bundle.getPatchId());
		map.put("jarFileName", bundle.getJarFileName());
		map.put("sha256", bundle.getSha256());
		map.put("sourceType", bundle.getSourceType());
		map.put("state", bundle.getState().name());
		map.put("inFlight", bundle.getInFlightCount());
		map.put("repairIds", bundle.getRepairIds());
		map.put("panelIds", bundle.getPanelIds());
		map.put("loadedAt", bundle.getLoadedAt());
		map.put("loadedAtMs", bundle.getLoadedAtMs());
		map.put("loadedBy", bundle.getLoadedBy());
		Map<String, Boolean> dryRunMap = new LinkedHashMap<>();
		boolean allVerified = !bundle.getRepairIds().isEmpty();
		for (String rid : bundle.getRepairIds()) {
			boolean verified = bundle.getState() == HotRepairPatchState.ACTIVE && isDryRunVerified(rid, bundle.getSha256());
			dryRunMap.put(rid, verified);
			if (!verified) {
				allVerified = false;
			}
		}
		map.put("dryRunVerifiedByRepairId", dryRunMap);
		map.put("dryRunVerified", allVerified);
		return map;
	}

	// ==================== 同 SHA-256 DryRun 演练凭证门禁 ====================

	public static String dryRunCredentialKey(String repairId, String sha256) {
		return DRYRUN_KEY_PREFIX + repairId.trim() + ":" + sha256.trim().toLowerCase(Locale.ROOT);
	}

	/**
	 * 签发同 SHA-256 DryRun 演练凭证：仅当 bundle 仍处于 ACTIVE 状态时才记账，防止卸载过渡期旧 DryRun 回写凭证
	 *
	 * @param bundle 活跃补丁包
	 * @param repairId 算子 ID
	 * @param operator 操作人
	 * @param samplePlayerId 演练样本玩家 ID
	 * @param executedServerId 实际执行节点 ID
	 * @return true 表示成功记录凭证
	 */
	public boolean recordDryRunVerified(
			HotRepairPatchBundle bundle,
			String repairId,
			String operator,
			long samplePlayerId,
			String executedServerId) {
		if (bundle == null || repairId == null || repairId.isBlank()) {
			return false;
		}
		if (bundle.state.get() != HotRepairPatchState.ACTIVE) {
			log.info("忽略非 ACTIVE 补丁包的 DryRun 凭证回写 patchId={}, state={}", bundle.getPatchId(), bundle.getState());
			return false;
		}
		String key = dryRunCredentialKey(repairId, bundle.getSha256());
		Map<String, Object> record = new LinkedHashMap<>();
		record.put("repairId", repairId.trim());
		record.put("patchId", bundle.getPatchId());
		record.put("sha256", bundle.getSha256());
		record.put("verifiedBy", (operator != null && !operator.isBlank()) ? operator.trim() : "system");
		record.put("verifiedAt", DateUtil.nowDateTime().format(DateUtil.formatter));
		record.put("verifiedAtMs", DateUtil.currentTimeMillis());
		record.put("samplePlayerId", samplePlayerId);
		record.put("executedServerId", executedServerId != null ? executedServerId : "");

		if (isRedisInitialized()) {
			try {
				writeRedisDryRunCredential(key, JsonUtil.toJsonString(record));
			} catch (Throwable t) {
				log.error("写入热补丁 DryRun 凭证到 Redis 失败 key={}", key, t);
				if (GmSecurityPolicy.currentRunMode().isProduction()) {
					return false;
				}
			}
		}
		localDryRunCredentials.put(key, record);
		// 二次确认：若并发期间已触发卸载进入 DRAINING/UNLOADED，立即撤回刚写入的凭证
		if (bundle.state.get() != HotRepairPatchState.ACTIVE) {
			clearDryRunCredential(repairId, bundle.getSha256());
			return false;
		}
		return true;
	}

	/**
	 * 校验指定 (repairId, sha256) 是否已通过 DryRun 演练门禁（Redis 可用时优先查 Redis，PRODUCTION 读异常 Fail-Closed）
	 *
	 * @param repairId 算子 ID
	 * @param sha256 补丁 SHA-256
	 * @return true 表示已通过同 SHA-256 演练
	 */
	public boolean isDryRunVerified(String repairId, String sha256) {
		if (repairId == null || repairId.isBlank() || sha256 == null || sha256.isBlank()) {
			return false;
		}
		String key = dryRunCredentialKey(repairId, sha256);
		if (isRedisInitialized()) {
			try {
				Object val = readRedisDryRunCredential(key);
				return val != null && !String.valueOf(val).isBlank();
			} catch (Throwable t) {
				log.error("读取热补丁 DryRun Redis 凭证异常 key={}", key, t);
				if (GmSecurityPolicy.currentRunMode().isProduction()) {
					return false;
				}
			}
		}
		return localDryRunCredentials.containsKey(key);
	}

	/**
	 * 清除指定 (repairId, sha256) 的本地与 Redis DryRun 演练凭证
	 *
	 * @param repairId 算子 ID
	 * @param sha256 补丁 SHA-256
	 */
	public void clearDryRunCredential(String repairId, String sha256) {
		if (repairId == null || repairId.isBlank() || sha256 == null || sha256.isBlank()) {
			return;
		}
		String key = dryRunCredentialKey(repairId, sha256);
		localDryRunCredentials.remove(key);
		if (isRedisInitialized()) {
			try {
				deleteRedisDryRunCredential(key);
			} catch (Throwable t) {
				log.warn("清理热补丁 DryRun Redis 凭证异常 key={}", key, t);
			}
		}
	}

	/**
	 * 供测试清理所有活跃/排空补丁与凭证（同步关闭 ClassLoader 并清理 staging 文件）
	 */
	public void clearForTest() {
		List<HotRepairPatchBundle> all = new ArrayList<>();
		registryLock.lock();
		try {
			all.addAll(activeBundles.values());
			all.addAll(drainingBundles.values());
			activeBundles.clear();
			activeByRepairId.clear();
			drainingBundles.clear();
			localDryRunCredentials.clear();
		} finally {
			registryLock.unlock();
		}
		for (HotRepairPatchBundle b : all) {
			b.state.set(HotRepairPatchState.DRAINING);
			b.closeScheduled.set(true);
			closeQuietly(b.getClassLoader());
			b.clearReferences();
			deleteQuietly(b.getStagingJar());
			b.markUnloadedCompleted();
		}
	}

	// ==================== 受保护测试接缝（隔离 Redis 依赖） ====================

	protected boolean isRedisInitialized() {
		try {
			return RedisUtil.getRedis() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	protected void writeRedisDryRunCredential(String key, String jsonValue) {
		RedisUtil.set(key, jsonValue, DRYRUN_TTL_HOURS, TimeUnit.HOURS);
	}

	protected Object readRedisDryRunCredential(String key) {
		return RedisUtil.get(key);
	}

	protected void deleteRedisDryRunCredential(String key) {
		RedisUtil.delete(key);
	}

	public static String computeSha256Hex(Path file, long maxBytes) throws IOException {
		MessageDigest md;
		try {
			md = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
		}
		long total = 0L;
		byte[] buf = new byte[8192];
		try (InputStream in = Files.newInputStream(file)) {
			int n;
			while ((n = in.read(buf)) != -1) {
				total += n;
				if (maxBytes > 0 && total > maxBytes) {
					throw new IOException("文件大小超过限制: " + maxBytes);
				}
				md.update(buf, 0, n);
			}
		}
		return HexFormat.of().formatHex(md.digest());
	}

	private static void closeQuietly(HotRepairPatchClassLoader cl) {
		if (cl != null) {
			try {
				cl.close();
			} catch (Throwable t) {
				log.warn("关闭热补丁隔离 ClassLoader 异常", t);
			}
		}
	}

	private static void deleteQuietly(Path path) {
		if (path != null) {
			try {
				Files.deleteIfExists(path);
			} catch (Throwable t) {
				log.warn("删除热补丁暂存文件失败 path={}", path, t);
			}
		}
	}

	/**
	 * 补丁租约获取结果
	 */
	public static final class AcquireResult {
		private final boolean ok;
		private final boolean notFound;
		private final ErrorMsgEnum error;
		private final String message;
		private final HotRepairPatchBundle bundle;
		private final PatchOperatorEntry entry;

		private AcquireResult(boolean ok, boolean notFound, ErrorMsgEnum error, String message,
				HotRepairPatchBundle bundle, PatchOperatorEntry entry) {
			this.ok = ok;
			this.notFound = notFound;
			this.error = error;
			this.message = message;
			this.bundle = bundle;
			this.entry = entry;
		}

		public static AcquireResult ok(HotRepairPatchBundle bundle, PatchOperatorEntry entry) {
			return new AcquireResult(true, false, null, "ok", bundle, entry);
		}

		public static AcquireResult notFound(String message) {
			return new AcquireResult(false, true, ErrorMsgEnum.gm_cmd_not_exist, message, null, null);
		}

		public static AcquireResult fail(ErrorMsgEnum error, String message) {
			return new AcquireResult(false, false, error, message, null, null);
		}

		public boolean isOk() {
			return ok;
		}

		public boolean isNotFound() {
			return notFound;
		}

		public ErrorMsgEnum getError() {
			return error != null ? error : ErrorMsgEnum.unknown;
		}

		public String getMessage() {
			return message;
		}

		public HotRepairPatchBundle getBundle() {
			return bundle;
		}

		public PatchOperatorEntry getEntry() {
			return entry;
		}
	}

	/**
	 * 非阻塞排空卸载结果
	 */
	public static final class UnloadResult {
		private final boolean ok;
		private final boolean notFound;
		private final boolean alreadyDraining;
		private final String message;
		private final HotRepairPatchBundle bundle;

		private UnloadResult(boolean ok, boolean notFound, boolean alreadyDraining, String message, HotRepairPatchBundle bundle) {
			this.ok = ok;
			this.notFound = notFound;
			this.alreadyDraining = alreadyDraining;
			this.message = message;
			this.bundle = bundle;
		}

		public static UnloadResult ok(HotRepairPatchBundle bundle, boolean alreadyDraining, String message) {
			return new UnloadResult(true, false, alreadyDraining, message, bundle);
		}

		public static UnloadResult notFound(String message) {
			return new UnloadResult(false, true, false, message, null);
		}

		public static UnloadResult fail(String message) {
			return new UnloadResult(false, false, false, message, null);
		}

		public boolean isOk() {
			return ok;
		}

		public boolean isNotFound() {
			return notFound;
		}

		public boolean isAlreadyDraining() {
			return alreadyDraining;
		}

		public String getMessage() {
			return message;
		}

		public HotRepairPatchBundle getBundle() {
			return bundle;
		}

		public Map<String, Object> toResultMap(String serverId) {
			Map<String, Object> map = new LinkedHashMap<>();
			map.put("serverId", serverId != null ? serverId : "");
			map.put("ok", ok);
			map.put("notFound", notFound);
			map.put("alreadyDraining", alreadyDraining);
			map.put("message", message);
			if (bundle != null) {
				map.put("patchId", bundle.getPatchId());
				map.put("jarFileName", bundle.getJarFileName());
				map.put("sha256", bundle.getSha256());
				map.put("state", bundle.getState().name());
				map.put("inFlight", bundle.getInFlightCount());
				map.put("repairIds", bundle.getRepairIds());
			}
			return map;
		}
	}

	/**
	 * 统一提取补丁与集群异常的可读诊断文本（优先读取 LogicException.getErrorMessage()，避免仅返回错误码数字）
	 *
	 * @param t 异常对象
	 * @return 可读错误文本
	 */
	public static String describeThrowable(Throwable t) {
		if (t == null) {
			return "unknown error";
		}
		Throwable cur = t;
		for (int i = 0; i < 8 && cur != null; i++) {
			if (cur instanceof LogicException le) {
				String errMsg = le.getErrorMessage();
				if (errMsg != null && !errMsg.isBlank()) {
					return errMsg;
				}
				return "LogicException(code=" + le.getErrorCode() + ")";
			}
			cur = cur.getCause();
		}
		String msg = t.getMessage();
		return (msg != null && !msg.isBlank()) ? msg : t.getClass().getSimpleName();
	}
}
