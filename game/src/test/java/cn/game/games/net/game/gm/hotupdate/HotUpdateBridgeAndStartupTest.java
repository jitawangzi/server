package cn.game.games.net.game.gm.hotupdate;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.game.core.base.ServerContext;
import cn.game.core.hotupdate.HotUpdateRuntimeState;
import cn.game.core.hotupdate.HotUpdateRuntimeState.AttachStatus;
import cn.game.core.runtime.RuntimeIdentityInventory;
import cn.game.util.HotUpdateAgent;

/**
 * 验证启动期无损降级、旧 util/HotUpdateAgent 清理以及 RuntimeIdentityInventory 单调代数撤销不污染后续测试 (A-002, A-003)。
 *
 * @author shuyongqiang
 */
@DisplayName("HotUpdateBridgeAndStartupTest 启动无损降级、旧代理清理与运行身份联动测试")
public class HotUpdateBridgeAndStartupTest {

	@TempDir
	Path tempDir;

	@AfterEach
	public void tearDown() {
		System.clearProperty(ServerContext.PROP_HOTUPDATE_ALLOW_DYNAMIC_ATTACH);
		HotUpdateRuntimeState.resetStatusForTest();
	}

	@Test
	@DisplayName("1. ServerContext.initHotUpdate 缺失 JAR 与 Attach 异常均无损降级，绝不触发 System.exit")
	public void testStartupDegradesGracefullyWithoutExit() {
		HotUpdateRuntimeState.resetStatusForTest();

		// 默认未配置 allowDynamicAttach 时直接置为 NOT_CONFIGURED
		ServerContext.getInstance().initHotUpdate();
		Assertions.assertEquals(AttachStatus.NOT_CONFIGURED, HotUpdateRuntimeState.getStatus());

		// 模拟 JAR 缺失 -> JAR_NOT_FOUND，绝不抛出致命异常或退出进程
		AttachStatus missingStatus = ServerContext.getInstance().runDynamicAttachSync(
				() -> null,
				(pid, path) -> Assertions.fail("JAR 缺失时不应调用 attacher"));
		Assertions.assertEquals(AttachStatus.JAR_NOT_FOUND, missingStatus);
		Assertions.assertEquals(AttachStatus.JAR_NOT_FOUND, HotUpdateRuntimeState.getStatus());
		Assertions.assertTrue(HotUpdateRuntimeState.getLastError().contains("hotupdate-1.0.jar"));

		// 模拟 VirtualMachine.attach 抛出异常 -> ATTACH_FAILED，绝不调用 handleStartFail/System.exit
		AttachStatus failedStatus = ServerContext.getInstance().runDynamicAttachSync(
				() -> "/fake/hotupdate-1.0.jar",
				(pid, path) -> {
					throw new IOException("Can not attach to current VM (JDK 21 self-attach disabled)");
				});
		Assertions.assertEquals(AttachStatus.ATTACH_FAILED, failedStatus);
		Assertions.assertEquals(AttachStatus.ATTACH_FAILED, HotUpdateRuntimeState.getStatus());
		Assertions.assertTrue(HotUpdateRuntimeState.getLastError().contains("self-attach disabled"));
	}

	@Test
	@DisplayName("2. RuntimeIdentityInventory 递增 redefineGeneration 后永久拒绝，且不污染后续新建实例")
	public void testRuntimeIdentityRevokedOnRedefineGenerationWithoutTestPollution() throws Exception {
		// 既有 assertHotUpdateDisabled 契约保持不变
		Assertions.assertThrows(IllegalStateException.class, () -> RuntimeIdentityInventory.assertHotUpdateDisabled(true));
		RuntimeIdentityInventory.assertHotUpdateDisabled(false);

		RuntimeIdentityInventory beforeHotUpdate = new RuntimeIdentityInventory(tempDir, false);
		long genBefore = HotUpdateRuntimeState.redefineGeneration();
		long genAfter = HotUpdateRuntimeState.incrementRedefineGeneration();
		Assertions.assertEquals(genBefore + 1, genAfter);

		IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class,
				() -> beforeHotUpdate.capture("game_test"));
		Assertions.assertEquals("RUNTIME_CODE_HOT_UPDATED", ex.getMessage());

		// 后续新建实例在未再次热更前不会被静态布尔位污染（不会抛 RUNTIME_CODE_HOT_UPDATED，而是走正常的下一项校验）
		RuntimeIdentityInventory freshInstance = new RuntimeIdentityInventory(tempDir, false);
		IllegalArgumentException argEx = Assertions.assertThrows(IllegalArgumentException.class,
				() -> freshInstance.capture("invalid target id with spaces"));
		Assertions.assertEquals("RUNTIME_TARGET_INVALID", argEx.getMessage());
	}

	@Test
	@DisplayName("3. 旧 util/HotUpdateAgent 已废弃且移除 WatchDir 与 fileToBytes 危险方法")
	public void testLegacyUtilHotUpdateAgentCleaned() throws Exception {
		Assertions.assertTrue(HotUpdateAgent.class.isAnnotationPresent(Deprecated.class));
		Set<String> methodNames = Arrays.stream(HotUpdateAgent.class.getDeclaredMethods())
				.map(Method::getName)
				.collect(Collectors.toSet());
		Assertions.assertFalse(methodNames.contains("fileToBytes"), "旧 fileToBytes(in.available()) 必须已删除");
		Assertions.assertFalse(methodNames.contains("redefineClasses"), "旧无鉴权 redefineClasses(Path) 必须已删除");
		Assertions.assertTrue(methodNames.contains("premain"));
		Assertions.assertTrue(methodNames.contains("agentmain"));
		Assertions.assertTrue(methodNames.contains("getInstrumentation"));
		Assertions.assertTrue(methodNames.contains("isActive"));

		// 源码静态核查无 WatchDir 触发路径与截断读取调用（剔除块注释后检查可执行代码）
		Path legacySrc = Path.of("..", "util", "src", "main", "java", "cn", "game", "util", "HotUpdateAgent.java")
				.toAbsolutePath().normalize();
		if (Files.exists(legacySrc)) {
			String src = Files.readString(legacySrc);
			String codeOnly = src.replaceAll("(?s)/\\*.*?\\*/", "");
			Assertions.assertFalse(codeOnly.contains("WatchDir"), "旧 HotUpdateAgent 严禁引用或启动 WatchDir");
			Assertions.assertFalse(codeOnly.contains("available("), "旧 HotUpdateAgent 严禁存在 available() 截断读取");
			Assertions.assertFalse(codeOnly.contains("FileInputStream"), "旧 HotUpdateAgent 严禁存在未保护的文件流读取");
		}
	}

	@Test
	@DisplayName("4. hotupdate-1.0.jar 零第三方依赖且 Manifest 四项核心属性完整 (A-001)")
	public void testHotUpdateAgentJarManifestAndZeroThirdPartyClasses() throws Exception {
		Path agentJar = Path.of("..", "hotupdate-agent", "target", "hotupdate-1.0.jar").toAbsolutePath().normalize();
		if (!Files.exists(agentJar)) {
			agentJar = Path.of("hotupdate-agent", "target", "hotupdate-1.0.jar").toAbsolutePath().normalize();
		}
		Assertions.assertTrue(Files.exists(agentJar), "请先构建 hotupdate-agent: " + agentJar);
		try (JarFile jar = new JarFile(agentJar.toFile())) {
			Manifest manifest = jar.getManifest();
			Assertions.assertNotNull(manifest, "hotupdate-1.0.jar 必须包含 MANIFEST.MF");
			Attributes attrs = manifest.getMainAttributes();
			Assertions.assertEquals("cn.game.hotupdate.agent.HotUpdateAgent", attrs.getValue("Premain-Class"));
			Assertions.assertEquals("cn.game.hotupdate.agent.HotUpdateAgent", attrs.getValue("Agent-Class"));
			Assertions.assertEquals("true", attrs.getValue("Can-Redefine-Classes"));
			Assertions.assertEquals("true", attrs.getValue("Can-Retransform-Classes"));

			int classCount = 0;
			Enumeration<JarEntry> entries = jar.entries();
			while (entries.hasMoreElements()) {
				JarEntry entry = entries.nextElement();
				String name = entry.getName();
				if (name.endsWith(".class")) {
					classCount++;
					Assertions.assertTrue(name.startsWith("cn/game/hotupdate/agent/"),
							"hotupdate-1.0.jar 严禁打包任何第三方类: " + name);
				}
			}
			Assertions.assertTrue(classCount >= 1, "hotupdate-1.0.jar 应包含 HotUpdateAgent.class");
		}
	}
}
