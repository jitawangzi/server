package cn.game.games.net.game.gm.repair.patch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.TypeDeclaration;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.web.OpsCustomPanelService;
import cn.game.protocol.manual.ErrorMsgEnum;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Opcodes;

/**
 * JDK 25 全内存热补丁源码编译器（支持 JRE 精简环境 Fail-Closed 降级引导上传预编译 JAR）：
 * <ul>
 *   <li>受 {@code gm.repair.sourceCompileEnabled}（默认 false）门禁保护，在独立虚拟线程执行编译；</li>
 *   <li>强制携带 {@code -proc:none --release 25 -encoding UTF-8 -g:lines,vars,source}，彻底阻断编译期注解处理器任意代码执行；</li>
 *   <li>使用 {@link SimpleJavaFileObject} + {@link ForwardingJavaFileManager} 全内存读写，不落临时源码或 .class 文件；</li>
 *   <li>编译期 classpath 自动兼容 IDE/Surefire 的 {@code java.class.path} 与 {@code game/package.xml} 生产解压目录（{@code classes + lib/*.jar}）；</li>
 *   <li>JavaParser AST + ASM9 双重校验包前缀、禁用危险 API 与 {@link HotRepairPatch} SPI 实现类，自动打包为紧凑内存 JAR（含可选 M3 面板 HTML）并计算 SHA-256。</li>
 * </ul>
 *
 * @author shuyongqiang
 */
public class HotRepairSourceCompiler {

	public static final String ERR_COMPILER_UNAVAILABLE = "JDK_COMPILER_UNAVAILABLE";
	public static final String ERR_COMPILE_TIMEOUT = "COMPILE_TIMEOUT";
	public static final long DEFAULT_COMPILE_TIMEOUT_MS = 30_000L;
	public static final String PROP_COMPILE_TIMEOUT_MS = "gm.repair.sourceCompileTimeoutMs";
	private static final String HOT_REPAIR_PATCH_INTERNAL =
			HotRepairPatch.class.getName().replace('.', '/');

	public static final List<String> MANDATORY_COMPILER_FLAGS = List.of(
			"-proc:none",
			"--release", "25",
			"-parameters",
			"-encoding", "UTF-8",
			"-g:lines,vars,source");

	private static volatile HotRepairSourceCompiler instance;

	private final Supplier<JavaCompiler> compilerSupplier;
	private final long compileTimeoutMs;

	public HotRepairSourceCompiler() {
		this(ToolProvider::getSystemJavaCompiler, 0L);
	}

	public HotRepairSourceCompiler(Supplier<JavaCompiler> compilerSupplier) {
		this(compilerSupplier, 0L);
	}

	public HotRepairSourceCompiler(Supplier<JavaCompiler> compilerSupplier, long compileTimeoutMs) {
		this.compilerSupplier = compilerSupplier != null ? compilerSupplier : ToolProvider::getSystemJavaCompiler;
		this.compileTimeoutMs = compileTimeoutMs;
	}

	public static HotRepairSourceCompiler getInstance() {
		HotRepairSourceCompiler current = instance;
		if (current == null) {
			synchronized (HotRepairSourceCompiler.class) {
				current = instance;
				if (current == null) {
					current = new HotRepairSourceCompiler();
					instance = current;
				}
			}
		}
		return current;
	}

	/**
	 * 检查当前 JVM 是否具备 JDK JavaCompiler 能力（供前端工作台判断是否自动切换至上传预编译 JAR 降级通道）
	 */
	public boolean isJdkCompilerAvailable() {
		try {
			return compilerSupplier.get() != null;
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * 返回强制启用的编译器安全选项（含 {@code -proc:none}）
	 */
	public List<String> buildCompilerOptions(String classpath) {
		List<String> options = new ArrayList<>(MANDATORY_COMPILER_FLAGS);
		if (classpath != null && !classpath.isBlank()) {
			options.add("-classpath");
			options.add(classpath);
		}
		return Collections.unmodifiableList(options);
	}

	/**
	 * 编译单个或多个 Java 源码为内存 JAR 字节数组（独立虚拟线程执行）。
	 *
	 * @param artifactName 制品文件名（需以 .jar 结尾，自动归一化）
	 * @param sources Java 源码列表（至少 1 个）
	 * @param customPanels 可选 M3 自定义运维面板映射（panelId -> html）
	 * @return CompileResult
	 */
	public CompileResult compileToMemoryJar(
			String artifactName,
			List<String> sources,
			Map<String, String> customPanels) {

		if (!GmSecurityPolicy.isRepairSourceCompileEnabled()) {
			return CompileResult.fail("SOURCE_COMPILE_DISABLED",
					"JDK 25 在线源码编译开关未启用 (gm.repair.sourceCompileEnabled=false)", Collections.emptyList());
		}
		if (sources == null || sources.isEmpty()) {
			return CompileResult.fail("EMPTY_SOURCE", "Java 源码不能为空", Collections.emptyList());
		}

		JavaCompiler compiler = compilerSupplier.get();
		if (compiler == null) {
			return CompileResult.fail(ERR_COMPILER_UNAVAILABLE,
					"当前运行环境为精简 JRE（ToolProvider.getSystemJavaCompiler() 返回 null），不支持在线源码编译；"
							+ "请改用控制台「上传本地预编译 JAR 集群分发」通道 (/gm-console/api/ops/repair/patches/upload-and-deploy)",
					Collections.emptyList());
		}

		long timeoutMs = resolveCompileTimeoutMs();
		CompletableFuture<CompileResult> cf = new CompletableFuture<>();
		Thread worker = Thread.ofVirtual()
				.name("ops-patch-source-compile")
				.start(() -> {
					try {
						cf.complete(doCompileInternal(compiler, artifactName, sources, customPanels));
					} catch (LogicException le) {
						String msg = le.getErrorMessage() != null && !le.getErrorMessage().isBlank()
								? le.getErrorMessage() : le.getMessage();
						cf.complete(CompileResult.fail("SECURITY_OR_VALIDATION_FAILED", msg, Collections.emptyList()));
					} catch (Throwable t) {
						cf.complete(CompileResult.fail("COMPILE_EXCEPTION",
								"在线编译异常: " + t.getClass().getSimpleName() + ": " + t.getMessage(),
								Collections.emptyList()));
					}
				});
		try {
			return cf.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (TimeoutException te) {
			worker.interrupt();
			return CompileResult.fail(ERR_COMPILE_TIMEOUT,
					"JDK 25 在线编译超时（超过 " + timeoutMs + "ms），已尝试中断编译线程",
					Collections.emptyList());
		} catch (InterruptedException ie) {
			worker.interrupt();
			Thread.currentThread().interrupt();
			return CompileResult.fail("COMPILE_INTERRUPTED",
					"JDK 25 在线编译等待被中断",
					Collections.emptyList());
		} catch (ExecutionException ee) {
			Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
			return CompileResult.fail("COMPILE_EXCEPTION",
					"在线编译异常: " + cause.getClass().getSimpleName() + ": " + cause.getMessage(),
					Collections.emptyList());
		}
	}

	private long resolveCompileTimeoutMs() {
		if (compileTimeoutMs > 0L) {
			return compileTimeoutMs;
		}
		String prop = System.getProperty(PROP_COMPILE_TIMEOUT_MS);
		if (prop != null && !prop.isBlank()) {
			try {
				long parsed = Long.parseLong(prop.trim());
				if (parsed > 0L) {
					return parsed;
				}
			} catch (NumberFormatException ignored) {
			}
		}
		return DEFAULT_COMPILE_TIMEOUT_MS;
	}

	private CompileResult doCompileInternal(
			JavaCompiler compiler,
			String rawArtifactName,
			List<String> sources,
			Map<String, String> customPanels) throws IOException {

		String allowedPrefix = GmSecurityPolicy.resolveRepairPatchPackagePrefix();
		long artifactMaxBytes = GmSecurityPolicy.resolveRepairArtifactMaxBytes();

		// 1. AST 预解析：校验 package 前缀、提取编译单元主类名并执行 JavaParser 源码静态安全扫描
		List<InMemoryJavaSource> compilationUnits = new ArrayList<>(sources.size());
		Set<String> seenFqcns = new LinkedHashSet<>();
		ParserConfiguration parserCfg = new ParserConfiguration()
				.setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);

		for (int i = 0; i < sources.size(); i++) {
			String src = sources.get(i);
			String label = "Source#" + (i + 1);
			HotRepairStaticSecurityScanner.ScanReport astReport =
					HotRepairStaticSecurityScanner.scanJavaSource(label, src, allowedPrefix);
			if (!astReport.passed()) {
				return CompileResult.fail("STATIC_SECURITY_REJECTED",
						"源码 AST 静态安全扫描未通过: " + String.join("; ", astReport.violations()),
						astReport.violations());
			}
			ParseResult<CompilationUnit> parsed = new JavaParser(parserCfg).parse(src);
			if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) {
				return CompileResult.fail("PARSE_FAILED",
						"源码语法解析失败: " + parsed.getProblems(), Collections.emptyList());
			}
			CompilationUnit cu = parsed.getResult().get();
			String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
			if (pkg.isBlank() || !(pkg + ".").startsWith(allowedPrefix)) {
				return CompileResult.fail("INVALID_PACKAGE",
						"源码 package 越权: " + pkg + " (allowedPrefix=" + allowedPrefix + ")", Collections.emptyList());
			}
			String primaryTypeName = resolvePrimaryTypeName(cu);
			if (primaryTypeName == null || primaryTypeName.isBlank()) {
				return CompileResult.fail("MISSING_TYPE", "源码中未找到合法类/接口声明", Collections.emptyList());
			}
			String fqcn = pkg + "." + primaryTypeName;
			if (!seenFqcns.add(fqcn)) {
				return CompileResult.fail("DUPLICATE_CLASS", "重复声明编译单元类名: " + fqcn, Collections.emptyList());
			}
			compilationUnits.add(new InMemoryJavaSource(fqcn, src));
		}

		// 2. 校验可选 M3 自定义面板 HTML
		Map<String, byte[]> sanitizedPanelEntries = new LinkedHashMap<>();
		if (customPanels != null && !customPanels.isEmpty()) {
			for (Map.Entry<String, String> pe : customPanels.entrySet()) {
				String panelId = pe.getKey() != null ? pe.getKey().trim() : "";
				String html = pe.getValue() != null ? pe.getValue() : "";
				byte[] htmlBytes = html.getBytes(StandardCharsets.UTF_8);
				OpsCustomPanelService.validateAndDecodePanelHtml(panelId, htmlBytes);
				sanitizedPanelEntries.put(OpsCustomPanelService.PANEL_ENTRY_PREFIX + panelId + ".html", htmlBytes);
			}
		}

		// 3. 构造编译期 classpath 并执行全内存 javac（强制 -proc:none）
		String classpath = resolveCompileClasspath();
		List<String> options = buildCompilerOptions(classpath);
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		Map<String, ByteArrayOutputStream> compiledOutputs = new LinkedHashMap<>();

		try (StandardJavaFileManager stdFm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
				InMemoryFileManager memFm = new InMemoryFileManager(stdFm, compiledOutputs)) {
			JavaCompiler.CompilationTask task = compiler.getTask(
					null, memFm, diagnostics, options, null, compilationUnits);
			Boolean ok = task.call();
			List<String> diagMessages = formatDiagnostics(diagnostics);
			if (!Boolean.TRUE.equals(ok)) {
				return CompileResult.fail("JAVAC_COMPILE_FAILED",
						"JDK 25 在线编译失败: " + String.join(" | ", diagMessages), diagMessages);
			}
		}

		if (compiledOutputs.isEmpty()) {
			return CompileResult.fail("NO_CLASS_PRODUCED", "编译未产出任何 .class 字节码", Collections.emptyList());
		}

		// 4. 字节码双重包前缀检查 + ASM9 静态安全扫描 + 自动识别 HotRepairPatch SPI 实现类
		Map<String, byte[]> compiledClasses = new LinkedHashMap<>();
		List<String> spiClasses = new ArrayList<>();
		for (Map.Entry<String, ByteArrayOutputStream> entry : compiledOutputs.entrySet()) {
			String className = entry.getKey();
			byte[] classBytes = entry.getValue().toByteArray();
			if (!className.startsWith(allowedPrefix)) {
				return CompileResult.fail("INVALID_PACKAGE",
						"编译产出的字节码类名越权: " + className + " (allowedPrefix=" + allowedPrefix + ")",
						Collections.emptyList());
			}
			compiledClasses.put(className, classBytes);
			if (isConcreteHotRepairPatchClass(classBytes)) {
				spiClasses.add(className);
			}
		}

		HotRepairStaticSecurityScanner.ScanReport asmReport =
				HotRepairStaticSecurityScanner.scanClassMap(compiledClasses);
		if (!asmReport.passed()) {
			return CompileResult.fail("STATIC_SECURITY_REJECTED",
					"字节码 ASM9 静态安全扫描未通过: " + String.join("; ", asmReport.violations()),
					asmReport.violations());
		}
		if (spiClasses.isEmpty()) {
			return CompileResult.fail("MISSING_SPI_IMPL",
					"编译产物中未发现实现 HotRepairPatch 接口的具体非抽象类", Collections.emptyList());
		}

		// 5. 打包为紧凑内存 JAR 并校验体积上限与计算 SHA-256
		String normalizedArtifactName = normalizeArtifactName(rawArtifactName, spiClasses.get(0));
		byte[] jarBytes = buildMemoryJar(compiledClasses, spiClasses, sanitizedPanelEntries);
		if (jarBytes.length > artifactMaxBytes) {
			return CompileResult.fail("ARTIFACT_TOO_LARGE",
					"编译生成的内存 JAR 体积超限: size=" + jarBytes.length + ", max=" + artifactMaxBytes,
					Collections.emptyList());
		}
		String sha256 = computeSha256Hex(jarBytes);
		return CompileResult.ok(
				normalizedArtifactName,
				jarBytes,
				sha256,
				Collections.unmodifiableList(new ArrayList<>(compiledClasses.keySet())),
				Collections.unmodifiableList(spiClasses),
				Collections.unmodifiableList(new ArrayList<>(sanitizedPanelEntries.keySet())),
				options);
	}

	/**
	 * 构造编译期 classpath：自动兼容 IDE/Surefire 的 {@code java.class.path}
	 * 与 {@code game/package.xml} 生产解压部署目录（{@code classes} + {@code lib/*.jar}）。
	 */
	public static String resolveCompileClasspath() {
		Set<String> cpEntries = new LinkedHashSet<>();
		String sysCp = System.getProperty("java.class.path");
		if (sysCp != null && !sysCp.isBlank()) {
			for (String part : sysCp.split(File.pathSeparator)) {
				if (part != null && !part.isBlank()) {
					cpEntries.add(part.trim());
				}
			}
		}
		// 兼容 game/package.xml 解压结构（classes 目录 + 同级/上级 lib/*.jar）
		try {
			CodeSource cs = HotRepairPatch.class.getProtectionDomain().getCodeSource();
			if (cs != null && cs.getLocation() != null) {
				Path loc = Path.of(cs.getLocation().toURI()).toAbsolutePath().normalize();
				cpEntries.add(loc.toString());
				Path parent = Files.isDirectory(loc) ? loc.getParent() : loc.getParent();
				if (parent != null) {
					addJarsInDir(parent.resolve("lib"), cpEntries);
					if (parent.getParent() != null) {
						addJarsInDir(parent.getParent().resolve("lib"), cpEntries);
					}
				}
			}
		} catch (Throwable ignored) {
		}
		addJarsInDir(Path.of("lib").toAbsolutePath().normalize(), cpEntries);
		return String.join(File.pathSeparator, cpEntries);
	}

	private static void addJarsInDir(Path dir, Set<String> cpEntries) {
		if (dir == null || !Files.isDirectory(dir)) {
			return;
		}
		try (Stream<Path> stream = Files.list(dir)) {
			stream.filter(Files::isRegularFile)
					.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
					.forEach(p -> cpEntries.add(p.toAbsolutePath().normalize().toString()));
		} catch (IOException ignored) {
		}
	}

	private static String resolvePrimaryTypeName(CompilationUnit cu) {
		if (cu.getPrimaryTypeName().isPresent()) {
			return cu.getPrimaryTypeName().get();
		}
		for (TypeDeclaration<?> td : cu.getTypes()) {
			if (td.isPublic()) {
				return td.getNameAsString();
			}
		}
		if (!cu.getTypes().isEmpty()) {
			return cu.getTypes().get(0).getNameAsString();
		}
		return null;
	}

	private static boolean isConcreteHotRepairPatchClass(byte[] classBytes) {
		final boolean[] match = new boolean[1];
		ClassReader reader = new ClassReader(classBytes);
		reader.accept(new ClassVisitor(Opcodes.ASM9) {
			@Override
			public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
				boolean isConcrete = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) == 0;
				if (isConcrete && interfaces != null) {
					for (String iface : interfaces) {
						if (HOT_REPAIR_PATCH_INTERNAL.equals(iface)) {
							match[0] = true;
							break;
						}
					}
				}
			}
		}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return match[0];
	}

	private static byte[] buildMemoryJar(
			Map<String, byte[]> compiledClasses,
			List<String> spiClasses,
			Map<String, byte[]> panelEntries) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (JarOutputStream jos = new JarOutputStream(baos)) {
			for (Map.Entry<String, byte[]> e : compiledClasses.entrySet()) {
				String entryName = e.getKey().replace('.', '/') + ".class";
				jos.putNextEntry(new JarEntry(entryName));
				jos.write(e.getValue());
				jos.closeEntry();
			}
			jos.putNextEntry(new JarEntry(HotRepairPatchRegistry.SPI_RESOURCE));
			jos.write((String.join("\n", spiClasses) + "\n").getBytes(StandardCharsets.UTF_8));
			jos.closeEntry();
			for (Map.Entry<String, byte[]> pe : panelEntries.entrySet()) {
				jos.putNextEntry(new JarEntry(pe.getKey()));
				jos.write(pe.getValue());
				jos.closeEntry();
			}
		}
		return baos.toByteArray();
	}

	private static String normalizeArtifactName(String rawName, String fallbackClassFqcn) {
		String candidate = rawName != null ? rawName.trim() : "";
		if (candidate.isEmpty()) {
			int dot = fallbackClassFqcn.lastIndexOf('.');
			String simple = dot >= 0 ? fallbackClassFqcn.substring(dot + 1) : fallbackClassFqcn;
			candidate = simple + ".jar";
		}
		if (!candidate.endsWith(".jar")) {
			candidate = candidate + ".jar";
		}
		if (!HotRepairPatchRegistry.JAR_NAME_PATTERN.matcher(candidate).matches()) {
			throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(), "非法制品文件名: " + candidate);
		}
		return candidate;
	}

	private static List<String> formatDiagnostics(DiagnosticCollector<JavaFileObject> diagnostics) {
		List<String> list = new ArrayList<>();
		for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
			if (d.getKind() == Diagnostic.Kind.ERROR || d.getKind() == Diagnostic.Kind.MANDATORY_WARNING) {
				String src = d.getSource() != null ? d.getSource().getName() : "";
				list.add(d.getKind() + " [" + src + ":" + d.getLineNumber() + "] " + d.getMessage(Locale.ROOT));
			}
		}
		return list;
	}

	public static String computeSha256Hex(byte[] bytes) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(md.digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
		}
	}

	private static final class InMemoryJavaSource extends SimpleJavaFileObject {
		private final String sourceCode;

		InMemoryJavaSource(String fqcn, String sourceCode) {
			super(URI.create("string:///" + fqcn.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
			this.sourceCode = sourceCode;
		}

		@Override
		public CharSequence getCharContent(boolean ignoreEncodingErrors) {
			return sourceCode;
		}
	}

	private static final class InMemoryClassOutput extends SimpleJavaFileObject {
		private final ByteArrayOutputStream baos;

		InMemoryClassOutput(String className, ByteArrayOutputStream baos) {
			super(URI.create("mem:///" + className.replace('.', '/') + Kind.CLASS.extension), Kind.CLASS);
			this.baos = baos;
		}

		@Override
		public OutputStream openOutputStream() {
			return baos;
		}
	}

	private static final class InMemoryFileManager extends ForwardingJavaFileManager<JavaFileManager> {
		private final Map<String, ByteArrayOutputStream> outputs;

		InMemoryFileManager(JavaFileManager fileManager, Map<String, ByteArrayOutputStream> outputs) {
			super(fileManager);
			this.outputs = outputs;
		}

		@Override
		public JavaFileObject getJavaFileForOutput(
				Location location, String className, JavaFileObject.Kind kind, FileObject sibling) throws IOException {
			if (kind == JavaFileObject.Kind.CLASS) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				outputs.put(className, baos);
				return new InMemoryClassOutput(className, baos);
			}
			return super.getJavaFileForOutput(location, className, kind, sibling);
		}
	}

	/**
	 * 编译结果封装。
	 */
	public record CompileResult(
			boolean ok,
			String errorCode,
			String message,
			String artifactName,
			byte[] jarBytes,
			String sha256,
			List<String> compiledClasses,
			List<String> spiClasses,
			List<String> panelEntries,
			List<String> compilerOptions,
			List<String> diagnostics) {

		public static CompileResult ok(
				String artifactName,
				byte[] jarBytes,
				String sha256,
				List<String> compiledClasses,
				List<String> spiClasses,
				List<String> panelEntries,
				List<String> compilerOptions) {
			return new CompileResult(true, "", "ok", artifactName, jarBytes, sha256,
					compiledClasses, spiClasses, panelEntries, compilerOptions, Collections.emptyList());
		}

		public static CompileResult fail(String errorCode, String message, List<String> diagnostics) {
			return new CompileResult(false, errorCode, message, "", null, "",
					Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
					Collections.emptyList(), diagnostics != null ? diagnostics : Collections.emptyList());
		}
	}
}
