package cn.game.games.net.game.gm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;

/**
 * 测试专用动态补丁 JAR 编译构建器：使用 JDK ToolProvider.getSystemJavaCompiler() 在 @TempDir 运行期生成补丁包，
 * 绝不向代码仓库提交二进制 .jar 文件。
 *
 * @author shuyongqiang
 */
public final class HotRepairPatchTestBuilder {

	private HotRepairPatchTestBuilder() {
	}

	public static BuiltJar buildPatchJar(
			Path workDir,
			Path targetJar,
			Map<String, String> javaSourcesByFqcn,
			List<String> spiClassNames,
			Map<String, byte[]> extraEntries) throws IOException {

		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) {
			throw new IllegalStateException("当前测试 JVM 缺少 JDK JavaCompiler（ToolProvider.getSystemJavaCompiler() 返回 null）");
		}

		Path srcRoot = workDir.resolve("src-" + System.nanoTime());
		Path classesRoot = workDir.resolve("classes-" + System.nanoTime());
		Files.createDirectories(srcRoot);
		Files.createDirectories(classesRoot);

		List<Path> sourceFiles = new ArrayList<>();
		for (Map.Entry<String, String> entry : javaSourcesByFqcn.entrySet()) {
			String fqcn = entry.getKey();
			Path rel = Path.of(fqcn.replace('.', '/') + ".java");
			Path srcFile = srcRoot.resolve(rel);
			Files.createDirectories(srcFile.getParent());
			Files.writeString(srcFile, entry.getValue(), StandardCharsets.UTF_8);
			sourceFiles.add(srcFile);
		}

		if (!sourceFiles.isEmpty()) {
			DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
			try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
				Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(sourceFiles);
				List<String> options = List.of(
						"-classpath", System.getProperty("java.class.path"),
						"-d", classesRoot.toAbsolutePath().toString());
				Boolean compiled = compiler.getTask(null, fm, diagnostics, options, null, units).call();
				if (!Boolean.TRUE.equals(compiled)) {
					StringBuilder sb = new StringBuilder("动态编译补丁源码失败:\n");
					for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
						sb.append(d.getKind()).append(": ").append(d.getMessage(null)).append('\n');
					}
					throw new IllegalStateException(sb.toString());
				}
			}
		}

		Files.createDirectories(targetJar.getParent());
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(targetJar))) {
			try (Stream<Path> walk = Files.walk(classesRoot)) {
				List<Path> classFiles = walk.filter(Files::isRegularFile).toList();
				for (Path cf : classFiles) {
					String entryName = classesRoot.relativize(cf).toString().replace('\\', '/');
					jos.putNextEntry(new JarEntry(entryName));
					jos.write(Files.readAllBytes(cf));
					jos.closeEntry();
				}
			}
			if (spiClassNames != null) {
				jos.putNextEntry(new JarEntry(HotRepairPatchRegistry.SPI_RESOURCE));
				String spiContent = String.join("\n", spiClassNames) + "\n";
				jos.write(spiContent.getBytes(StandardCharsets.UTF_8));
				jos.closeEntry();
			}
			if (extraEntries != null) {
				for (Map.Entry<String, byte[]> extra : extraEntries.entrySet()) {
					jos.putNextEntry(new JarEntry(extra.getKey()));
					jos.write(extra.getValue());
					jos.closeEntry();
				}
			}
		}

		String sha256 = HotRepairPatchRegistry.computeSha256Hex(targetJar, 0);
		return new BuiltJar(targetJar, targetJar.getFileName().toString(), sha256);
	}

	public static BuiltJar buildSimpleLevelPatchJar(
			Path workDir,
			Path targetJar,
			String classSimpleName,
			String repairId) throws IOException {
		String pkg = "cn.game.games.net.game.gm.repair.patch.impl";
		String fqcn = pkg + "." + classSimpleName;
		String src = """
				package %s;

				import java.util.List;
				import java.util.Map;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;

				public class %s implements HotRepairPatch {
				    @Override
				    public String repairId() {
				        return "%s";
				    }

				    @Override
				    public String description() {
				        return "动态热补丁修改玩家等级";
				    }

				    @Override
				    public List<String> requiredParams() {
				        return List.of("targetLevel");
				    }

				    @Override
				    public List<String> optionalParams() {
				        return List.of("note");
				    }

				    @Override
				    public List<String> affectedModules() {
				        return List.of("PlayerData");
				    }

				    @Override
				    public String apply(Player player, Map<String, Object> params) {
				        int oldLv = player.getData().getLevel();
				        Object raw = params.get("targetLevel");
				        int newLv = raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw));
				        if (newLv <= 0) {
				            throw new IllegalArgumentException("targetLevel must be > 0");
				        }
				        player.getData().setLevel(newLv);
				        return "patch level: " + oldLv + " -> " + newLv + " (hostPlayerCl=" + Player.class.getClassLoader().getClass().getName() + ")";
				    }
				}
				""".formatted(pkg, classSimpleName, repairId);
		Map<String, String> sources = new LinkedHashMap<>();
		sources.put(fqcn, src);
		return buildPatchJar(workDir, targetJar, sources, List.of(fqcn), null);
	}

	public record BuiltJar(Path jarPath, String fileName, String sha256) {
	}
}
