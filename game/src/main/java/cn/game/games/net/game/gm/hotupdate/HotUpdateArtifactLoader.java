package cn.game.games.net.game.gm.hotupdate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.hotupdate.ClassFileCompatibilityChecker.ClassStructureFingerprint;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * 受控字节码制品安全扫描与防 TOCTOU 加载器。
 * <p>
 * 复刻二期 {@code HotRepairPatchRegistry} 的目录安全范式：
 * <ul>
 *   <li>使用 {@link Path#toRealPath(java.nio.file.LinkOption...)} 严格拦截路径穿越与符号链接逃逸；</li>
 *   <li>单次流式读入内存（受 {@code gm.hotupdate.maxBytes} 硬限制）并同步计算 64 位小写 SHA-256，常量时间比对防 TOCTOU 与 Windows 文件锁；</li>
 *   <li>同时支持单 {@code .class} 文件（允许包路径或安全文件名，支持内部类 {@code $}）与 {@code .zip}/{@code .jar} 多类原子热更包；</li>
 *   <li>对归档包复刻 ZipSlip、ZipBomb（解压总字节上限 + 高压缩比拦截）、重复类条目碰撞、{@code META-INF/versions/} 与 {@code module-info.class} 拦截。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public class HotUpdateArtifactLoader {

	private static final Logger log = LoggerFactory.getLogger(HotUpdateArtifactLoader.class);

	public static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
	private static final Pattern SAFE_SEGMENT_PATTERN = Pattern.compile("^[a-zA-Z0-9._$-]{1,200}$");

	public static final int MAX_SCAN_DEPTH = 16;
	public static final int MAX_ARCHIVE_ENTRIES = 1024;
	public static final long MAX_ARCHIVE_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L;
	public static final long ZIP_BOMB_RATIO_CHECK_THRESHOLD_BYTES = 1024L * 1024L;
	public static final int MAX_COMPRESSION_RATIO = 100;

	private final ClassFileCompatibilityChecker checker;
	private final Path overrideDir;
	private final long overrideMaxUncompressedBytes;

	public HotUpdateArtifactLoader() {
		this(new ClassFileCompatibilityChecker(), null, MAX_ARCHIVE_UNCOMPRESSED_BYTES);
	}

	public HotUpdateArtifactLoader(ClassFileCompatibilityChecker checker) {
		this(checker, null, MAX_ARCHIVE_UNCOMPRESSED_BYTES);
	}

	public HotUpdateArtifactLoader(ClassFileCompatibilityChecker checker, Path overrideDir, long maxUncompressedBytes) {
		this.checker = checker != null ? checker : new ClassFileCompatibilityChecker();
		this.overrideDir = overrideDir != null ? overrideDir.toAbsolutePath().normalize() : null;
		this.overrideMaxUncompressedBytes = maxUncompressedBytes > 0 ? maxUncompressedBytes : MAX_ARCHIVE_UNCOMPRESSED_BYTES;
	}

	public Path resolveHotUpdateDir() {
		return overrideDir != null ? overrideDir : GmSecurityPolicy.resolveCodeHotUpdateDir();
	}

	/**
	 * 单个已校验的类字节码条目。
	 */
	public record LoadedClassEntry(
			String className,
			String internalName,
			byte[] bytecode,
			String bytecodeSha256,
			ClassStructureFingerprint fingerprint) {
	}

	/**
	 * 已完成 SHA-256、归档安全与包白/黑名单校验的热更新制品。
	 */
	public record LoadedArtifact(
			String artifactName,
			String artifactType,
			String artifactSha256,
			long sizeBytes,
			List<LoadedClassEntry> classes) {
	}

	/**
	 * 只读扫描受控目录内合法的 {@code .class} / {@code .zip} / {@code .jar} 候选制品并计算 SHA-256。
	 *
	 * @return 按相对路径排序的候选制品元数据列表
	 */
	public List<Map<String, Object>> listAvailableArtifacts() {
		Path baseDir = resolveHotUpdateDir();
		if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
			return Collections.emptyList();
		}
		final Path rootReal;
		try {
			rootReal = baseDir.toRealPath();
		} catch (IOException e) {
			log.warn("解析代码热更新目录真实路径失败 dir={}", baseDir, e);
			return Collections.emptyList();
		}
		long maxBytes = GmSecurityPolicy.resolveCodeHotUpdateMaxBytes();
		List<Map<String, Object>> results = new ArrayList<>();
		try (Stream<Path> walk = Files.walk(rootReal, MAX_SCAN_DEPTH)) {
			List<Path> candidates = walk.filter(p -> !p.equals(rootReal)).toList();
			for (Path entry : candidates) {
				if (Files.isSymbolicLink(entry) || Files.isDirectory(entry)) {
					continue;
				}
				String relPath = rootReal.relativize(entry).toString().replace('\\', '/');
				String type = detectArtifactType(relPath);
				if (type == null || !isSafeRelativeArtifactPath(relPath)) {
					continue;
				}
				try {
					Path realPath = entry.toRealPath();
					if (!realPath.startsWith(rootReal) || realPath.equals(rootReal) || !Files.isRegularFile(realPath)) {
						log.warn("忽略热更新目录中疑似逃逸或非普通文件 path={}", relPath);
						continue;
					}
					long sizeBytes = Files.size(realPath);
					if (sizeBytes <= 0 || sizeBytes > maxBytes) {
						log.warn("忽略体积为空或超限的热更新制品 path={}, size={}, max={}", relPath, sizeBytes, maxBytes);
						continue;
					}
					ReadResult read = readBoundedAndDigest(realPath, maxBytes);
					Map<String, Object> item = new LinkedHashMap<>();
					item.put("artifactName", relPath);
					item.put("type", type);
					item.put("sizeBytes", read.bytes.length);
					item.put("lastModified", Files.getLastModifiedTime(realPath).toMillis());
					item.put("sha256", read.sha256Hex);
					results.add(item);
				} catch (Exception e) {
					log.warn("扫描热更新制品异常并跳过 path={}", relPath, e);
				}
			}
		} catch (IOException e) {
			log.error("扫描热更新目录失败 dir={}", baseDir, e);
			return Collections.emptyList();
		}
		results.sort(Comparator.comparing(m -> String.valueOf(m.getOrDefault("artifactName", ""))));
		return results;
	}

	/**
	 * 安全加载并校验指定热更新制品（支持单 {@code .class} 或多类 {@code .zip}/{@code .jar}）。
	 *
	 * @param artifactName 相对受控目录的制品路径（使用 {@code /} 分隔，禁止穿越与非法字符）
	 * @param expectedSha256 预期 64 位小写 SHA-256
	 * @return 校验通过后的制品与全部类字节码
	 */
	public LoadedArtifact loadArtifact(String artifactName, String expectedSha256) {
		if (artifactName == null || artifactName.isBlank()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "artifactName 不能为空");
		}
		String normalizedName = artifactName.trim();
		if (!isSafeRelativeArtifactPath(normalizedName)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法热更新制品路径: " + normalizedName);
		}
		String artifactType = detectArtifactType(normalizedName);
		if (artifactType == null) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"仅支持 .class、.zip 或 .jar 热更新制品: " + normalizedName);
		}
		if (expectedSha256 == null || !SHA256_HEX_PATTERN.matcher(expectedSha256.trim()).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"expectedSha256 必须为 64 位小写十六进制字符串");
		}
		String normalizedSha = expectedSha256.trim();
		byte[] expectedDigest = HexFormat.of().parseHex(normalizedSha);

		List<String> allowedPackages;
		long maxBytes;
		try {
			allowedPackages = GmSecurityPolicy.resolveCodeHotUpdateAllowedPackages();
			maxBytes = GmSecurityPolicy.resolveCodeHotUpdateMaxBytes();
		} catch (IllegalArgumentException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
		}

		Path baseDir = resolveHotUpdateDir();
		if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "受控代码热更新目录不存在");
		}

		Path candidate = baseDir.resolve(normalizedName).normalize();
		if (!candidate.startsWith(baseDir) || candidate.equals(baseDir)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "路径穿越非法访问: " + normalizedName);
		}
		if (!Files.exists(candidate)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "热更新制品文件不存在: " + normalizedName);
		}
		if (Files.isSymbolicLink(candidate)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "禁止加载符号链接热更新制品: " + normalizedName);
		}

		Path rootReal;
		Path realSource;
		try {
			rootReal = baseDir.toRealPath();
			realSource = candidate.toRealPath();
		} catch (IOException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "解析热更新制品真实路径失败: " + e.getMessage());
		}
		if (!realSource.startsWith(rootReal) || realSource.equals(rootReal)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"热更新制品符号链接越界逃逸，拒绝加载: " + normalizedName);
		}
		if (!Files.isRegularFile(realSource)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "热更新制品不是常规文件: " + normalizedName);
		}
		// 逐级检查中间目录，防止父目录为符号链接
		checkNoIntermediateSymlink(baseDir, candidate);

		ReadResult read;
		try {
			long fileSize = Files.size(realSource);
			if (fileSize <= 0) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "热更新制品文件为空: " + normalizedName);
			}
			if (fileSize > maxBytes) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"热更新制品超出体积上限: size=" + fileSize + ", max=" + maxBytes);
			}
			// 单次流式读取至内存并同步计算 SHA-256（防 TOCTOU 与 Windows 文件锁）
			read = readBoundedAndDigest(realSource, maxBytes);
		} catch (LogicException le) {
			throw le;
		} catch (IOException e) {
			throw new LogicException(ErrorMsgEnum.unknown.getId(), "读取热更新制品失败: " + e.getMessage());
		}

		if (!MessageDigest.isEqual(read.digest, expectedDigest)) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"热更新制品 SHA-256 校验失败: expected=" + normalizedSha + ", actual=" + read.sha256Hex);
		}

		List<LoadedClassEntry> classes;
		if ("CLASS".equals(artifactType)) {
			classes = List.of(parseAndValidateSingleClass(normalizedName, read.bytes, allowedPackages));
		} else {
			classes = parseAndValidateArchive(normalizedName, read.bytes, allowedPackages);
		}

		return new LoadedArtifact(normalizedName, artifactType, normalizedSha, read.bytes.length, classes);
	}

	private void checkNoIntermediateSymlink(Path baseDir, Path candidate) {
		Path rel = baseDir.relativize(candidate);
		Path cur = baseDir;
		for (Path part : rel) {
			cur = cur.resolve(part);
			if (Files.isSymbolicLink(cur)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"热更新制品路径包含符号链接，拒绝加载: " + rel.toString().replace('\\', '/'));
			}
		}
	}

	private LoadedClassEntry parseAndValidateSingleClass(
			String artifactName,
			byte[] classBytes,
			List<String> allowedPackages) {
		ClassStructureFingerprint fp;
		try {
			fp = checker.parse(classBytes);
		} catch (IllegalArgumentException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
		}
		String internalName = fp.getInternalName();
		String className = fp.getClassName();

		// 校验文件路径与 ClassFile 内部名一致
		String withoutExt = artifactName.substring(0, artifactName.length() - 6);
		if (withoutExt.contains("/")) {
			if (!withoutExt.equals(internalName)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"CLASS_PATH_MISMATCH: .class 相对包路径与字节码内部名不一致 path=" + withoutExt + ", internalName=" + internalName);
			}
		} else {
			int lastSlash = internalName.lastIndexOf('/');
			String expectedSimple = lastSlash >= 0 ? internalName.substring(lastSlash + 1) : internalName;
			if (!withoutExt.equals(expectedSimple)) {
				throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
						"CLASS_PATH_MISMATCH: .class 文件名与字节码类名不一致 file=" + withoutExt + ", expected=" + expectedSimple);
			}
		}

		try {
			GmSecurityPolicy.validateHotUpdateTargetClassName(className, allowedPackages);
		} catch (IllegalArgumentException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
		}

		return new LoadedClassEntry(className, internalName, classBytes, sha256Hex(classBytes), fp);
	}

	private List<LoadedClassEntry> parseAndValidateArchive(
			String artifactName,
			byte[] archiveBytes,
			List<String> allowedPackages) {
		Map<String, LoadedClassEntry> byClassName = new LinkedHashMap<>();
		int entryCount = 0;
		long totalUncompressed = 0L;
		byte[] buf = new byte[8192];

		try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(archiveBytes))) {
			ZipEntry entry;
			while ((entry = zis.getNextEntry()) != null) {
				entryCount++;
				if (entryCount > MAX_ARCHIVE_ENTRIES) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"热更新归档条目数超限 (max=" + MAX_ARCHIVE_ENTRIES + ")");
				}
				String name = entry.getName();
				if (name == null || name.isEmpty()
						|| name.startsWith("/") || name.startsWith("\\")
						|| name.contains("\\") || containsPathTraversalSegment(name)) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"ZIP_SLIP_DETECTED: 归档包含非法路径条目: " + name);
				}
				String upper = name.toUpperCase(Locale.ROOT);
				if (upper.startsWith("META-INF/VERSIONS/")) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"MULTI_RELEASE_FORBIDDEN: 禁止 Multi-Release JAR 条目 (META-INF/versions): " + name);
				}
				if ("module-info.class".equals(name) || name.endsWith("/module-info.class")) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"MODULE_INFO_FORBIDDEN: 禁止包含 module-info.class: " + name);
				}
				if (entry.isDirectory()) {
					continue;
				}

				ByteArrayOutputStream entryOut = name.endsWith(".class") ? new ByteArrayOutputStream() : null;
				int n;
				while ((n = zis.read(buf)) != -1) {
					totalUncompressed += n;
					if (totalUncompressed > overrideMaxUncompressedBytes) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"ZIP_BOMB_DETECTED: 归档解压总字节超限 (max=" + overrideMaxUncompressedBytes + ")");
					}
					if (totalUncompressed > ZIP_BOMB_RATIO_CHECK_THRESHOLD_BYTES
							&& totalUncompressed > (long) archiveBytes.length * MAX_COMPRESSION_RATIO) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"ZIP_BOMB_DETECTED: 归档压缩比异常 (uncompressed=" + totalUncompressed
										+ ", compressed=" + archiveBytes.length + ", maxRatio=" + MAX_COMPRESSION_RATIO + ")");
					}
					if (entryOut != null) {
						entryOut.write(buf, 0, n);
					}
				}

				if (entryOut != null) {
					byte[] classBytes = entryOut.toByteArray();
					ClassStructureFingerprint fp;
					try {
						fp = checker.parse(classBytes);
					} catch (IllegalArgumentException e) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"归档类条目解析失败 entry=" + name + ": " + e.getMessage());
					}
					String expectedInternal = name.substring(0, name.length() - 6);
					if (!expectedInternal.equals(fp.getInternalName())) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"CLASS_PATH_MISMATCH: 归档条目路径与字节码内部名不一致 entry=" + name
										+ ", internalName=" + fp.getInternalName());
					}
					String className = fp.getClassName();
					try {
						GmSecurityPolicy.validateHotUpdateTargetClassName(className, allowedPackages);
					} catch (IllegalArgumentException e) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), e.getMessage());
					}
					if (byClassName.containsKey(className)) {
						throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
								"DUPLICATE_CLASS_ENTRY: 归档包含重复类条目: " + className);
					}
					byClassName.put(className, new LoadedClassEntry(
							className, fp.getInternalName(), classBytes, sha256Hex(classBytes), fp));
				}
			}
		} catch (LogicException le) {
			throw le;
		} catch (IOException e) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"热更新归档读取失败 artifact=" + artifactName + ": " + e.getMessage());
		}

		if (byClassName.isEmpty()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
					"热更新归档中未包含任何有效 .class 文件: " + artifactName);
		}
		List<LoadedClassEntry> list = new ArrayList<>(byClassName.values());
		list.sort(Comparator.comparing(LoadedClassEntry::className));
		return Collections.unmodifiableList(list);
	}

	public static boolean isSafeRelativeArtifactPath(String path) {
		if (path == null || path.isBlank() || path.length() > 512) {
			return false;
		}
		if (path.startsWith("/") || path.endsWith("/") || path.contains("\\") || path.contains("//")) {
			return false;
		}
		String[] segments = path.split("/");
		if (segments.length == 0) {
			return false;
		}
		for (String seg : segments) {
			if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || seg.contains("..")) {
				return false;
			}
			if (!SAFE_SEGMENT_PATTERN.matcher(seg).matches()) {
				return false;
			}
		}
		return true;
	}

	private static boolean containsPathTraversalSegment(String entryName) {
		for (String seg : entryName.split("/")) {
			if ("..".equals(seg)) {
				return true;
			}
		}
		return false;
	}

	private static String detectArtifactType(String path) {
		String lower = path.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".class")) {
			return "CLASS";
		}
		if (lower.endsWith(".zip")) {
			return "ZIP";
		}
		if (lower.endsWith(".jar")) {
			return "JAR";
		}
		return null;
	}

	private record ReadResult(byte[] bytes, byte[] digest, String sha256Hex) {
	}

	private static ReadResult readBoundedAndDigest(Path file, long maxBytes) throws IOException {
		MessageDigest md = sha256Digest();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		long total = 0L;
		try (InputStream in = Files.newInputStream(file)) {
			int n;
			while ((n = in.read(buf)) != -1) {
				total += n;
				if (total > maxBytes) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"热更新制品实际流体积超出上限: max=" + maxBytes);
				}
				md.update(buf, 0, n);
				out.write(buf, 0, n);
			}
		}
		if (total <= 0) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "热更新制品内容为空");
		}
		byte[] digest = md.digest();
		return new ReadResult(out.toByteArray(), digest, HexFormat.of().formatHex(digest));
	}

	public static String sha256Hex(byte[] bytes) {
		MessageDigest md = sha256Digest();
		return HexFormat.of().formatHex(md.digest(bytes));
	}

	private static MessageDigest sha256Digest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
		}
	}
}
