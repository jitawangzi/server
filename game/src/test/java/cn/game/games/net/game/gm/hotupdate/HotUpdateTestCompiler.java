package cn.game.games.net.game.gm.hotupdate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import cn.game.core.hotupdate.ClassRedefiner;

/**
 * 三期代码热更新单元测试公共夹具：JDK 21 运行期 {@code javac} 编译器与内存 Fake {@link ClassRedefiner}。
 *
 * @author shuyongqiang
 */
final class HotUpdateTestCompiler {

	private HotUpdateTestCompiler() {
	}

	/**
	 * 使用当前 JDK 21 编译器在指定目录现场编译一个或多个源码文件并返回全部产出的 {@code internalName -> bytes}。
	 */
	static Map<String, byte[]> compile(Path workDir, Map<String, String> fqcnToSource) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) {
			throw new IllegalStateException("JDK JavaCompiler 不可用");
		}
		Path srcDir = workDir.resolve("src");
		Path outDir = workDir.resolve("out");
		Files.createDirectories(srcDir);
		Files.createDirectories(outDir);

		List<Path> sourceFiles = new ArrayList<>();
		for (Map.Entry<String, String> entry : fqcnToSource.entrySet()) {
			Path javaFile = srcDir.resolve(entry.getKey().replace('.', '/') + ".java");
			Files.createDirectories(javaFile.getParent());
			Files.writeString(javaFile, entry.getValue(), StandardCharsets.UTF_8);
			sourceFiles.add(javaFile);
		}

		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
			Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(sourceFiles);
			List<String> options = List.of("--release", "21", "-d", outDir.toAbsolutePath().toString());
			Boolean ok = compiler.getTask(null, fm, diagnostics, options, null, units).call();
			if (!Boolean.TRUE.equals(ok)) {
				StringBuilder sb = new StringBuilder("编译测试样本失败:\n");
				for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
					sb.append(d.getKind()).append(": ").append(d.getMessage(null)).append('\n');
				}
				throw new IllegalStateException(sb.toString());
			}
		}

		Map<String, byte[]> result = new LinkedHashMap<>();
		try (var walk = Files.walk(outDir)) {
			for (Path p : walk.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
				String rel = outDir.relativize(p).toString().replace('\\', '/');
				String internalName = rel.substring(0, rel.length() - 6);
				result.put(internalName, Files.readAllBytes(p));
			}
		}
		return result;
	}

	static byte[] compileSingle(Path workDir, String fqcn, String source) throws IOException {
		Map<String, byte[]> all = compile(workDir, Map.of(fqcn, source));
		String internalName = fqcn.replace('.', '/');
		byte[] bytes = all.get(internalName);
		if (bytes == null) {
			throw new IllegalStateException("未找到编译产物: " + internalName);
		}
		return bytes;
	}

	static byte[] buildZipBytes(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			for (Map.Entry<String, byte[]> e : entries.entrySet()) {
				zos.putNextEntry(new ZipEntry(e.getKey()));
				zos.write(e.getValue());
				zos.closeEntry();
			}
		}
		return baos.toByteArray();
	}

	/**
	 * 在隔离 {@link URLClassLoader} 中加载指定输出目录的测试类（便于单测中作为模拟宿主类加载器）。
	 */
	static URLClassLoader createIsolatedLoader(Path classesOutDir) throws IOException {
		return new URLClassLoader(new URL[] { classesOutDir.toUri().toURL() }, HotUpdateTestCompiler.class.getClassLoader());
	}

	/**
	 * 可注入内存 Fake {@link ClassRedefiner}（无需 {@code -javaagent} 即可在 Surefire 下完整验证基线捕获、原子重定义与回滚）。
	 */
	static final class FakeClassRedefiner implements ClassRedefiner {
		private final Map<Class<?>, byte[]> liveBytecode = new ConcurrentHashMap<>();
		private final AtomicInteger redefineCallCount = new AtomicInteger(0);
		private final AtomicInteger lastBatchDefinitionCount = new AtomicInteger(0);
		private volatile boolean available = true;
		private volatile boolean retransformSupported = true;
		private volatile boolean failOnRedefine = false;
		private volatile String failMessage = "simulated redefineClasses failure";
		private volatile boolean failOnCapture = false;

		void registerLoadedClass(Class<?> clazz, byte[] initialBytecode) {
			liveBytecode.put(clazz, initialBytecode.clone());
		}

		byte[] getLiveBytecode(Class<?> clazz) {
			byte[] b = liveBytecode.get(clazz);
			return b != null ? b.clone() : null;
		}

		String getLiveSha256(Class<?> clazz) {
			byte[] b = liveBytecode.get(clazz);
			return b != null ? HotUpdateArtifactLoader.sha256Hex(b) : null;
		}

		int getRedefineCallCount() {
			return redefineCallCount.get();
		}

		int getLastBatchDefinitionCount() {
			return lastBatchDefinitionCount.get();
		}

		void setAvailable(boolean available) {
			this.available = available;
		}

		void setRetransformSupported(boolean retransformSupported) {
			this.retransformSupported = retransformSupported;
		}

		void setFailOnRedefine(boolean fail, String message) {
			this.failOnRedefine = fail;
			if (message != null) {
				this.failMessage = message;
			}
		}

		void setFailOnCapture(boolean failOnCapture) {
			this.failOnCapture = failOnCapture;
		}

		@Override
		public boolean isAvailable() {
			return available;
		}

		@Override
		public String getAttachMode() {
			return available ? "PREMAIN" : "NONE";
		}

		@Override
		public String getStatusDetail() {
			return available ? "FakeClassRedefiner(ACTIVE)" : "FakeClassRedefiner(INACTIVE)";
		}

		@Override
		public boolean isRetransformSupported() {
			return retransformSupported;
		}

		@Override
		public boolean isModifiableClass(Class<?> clazz) {
			return available && clazz != null && liveBytecode.containsKey(clazz);
		}

		@Override
		public Class<?>[] getAllLoadedClasses() {
			return liveBytecode.keySet().toArray(new Class<?>[0]);
		}

		@Override
		public byte[] captureCurrentBytecode(Class<?> targetClass, ClassLoader expectedLoader) throws Exception {
			if (!available || !retransformSupported || failOnCapture) {
				throw new IllegalStateException("Simulated captureCurrentBytecode failure");
			}
			if (targetClass.getClassLoader() != expectedLoader) {
				throw new IllegalStateException("ClassLoader mismatch");
			}
			byte[] b = liveBytecode.get(targetClass);
			if (b == null) {
				throw new IllegalStateException("Class not registered in fake redefiner: " + targetClass.getName());
			}
			return b.clone();
		}

		@Override
		public void redefineClasses(ClassDefinition... definitions) throws Exception {
			if (!available) {
				throw new IllegalStateException("Agent not available");
			}
			if (failOnRedefine) {
				throw new UnsupportedOperationException(failMessage);
			}
			redefineCallCount.incrementAndGet();
			lastBatchDefinitionCount.set(definitions.length);
			// 原子替换内存字节码
			for (ClassDefinition def : definitions) {
				liveBytecode.put(def.getDefinitionClass(), Arrays.copyOf(def.getDefinitionClassFile(), def.getDefinitionClassFile().length));
			}
		}
	}
}
