package cn.game.games.net.game.gm;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.gm.repair.patch.HotRepairSourceCompiler;
import cn.game.games.net.game.gm.repair.patch.HotRepairSourceCompiler.CompileResult;

/**
 * M2 JDK 21 内存编译器（强制 -proc:none、AST+字节码包前缀校验、JRE 无 javac Fail-Closed 降级与可选面板打包）测试 (A-005, A-011)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("HotRepairSourceCompilerTest JDK21在线编译与JRE降级测试")
public class HotRepairSourceCompilerTest {

	@BeforeEach
	public void setUp() {
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED, "true");
		System.setProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED, "true");
	}

	@AfterEach
	public void tearDown() {
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_PATCH_ENABLED);
		System.clearProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED);
		HotRepairPatchRegistry.getInstance().clearForTest();
	}

	@Test
	@DisplayName("1. 正常源码内存编译生成带 SPI 内存 JAR + SHA-256 且强制启用 -proc:none")
	public void testInMemoryCompileWithProcNoneAndLoadBytes() throws Exception {
		String src = """
				package cn.game.games.net.game.gm.repair.patch.impl;

				import java.util.List;
				import java.util.Map;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;

				public class MemCompileValidPatch implements HotRepairPatch {
				    @Override public String repairId() { return "patchMemCompileValid"; }
				    @Override public String description() { return "内存编译测试补丁"; }
				    @Override public List<String> requiredParams() { return List.of("targetLevel"); }
				    @Override public List<String> optionalParams() { return List.of(); }
				    @Override public List<String> affectedModules() { return List.of("PlayerData"); }
				    @Override public Map<String, Object> uiSchema() {
				        return Map.of("title", "在线编译测试", "fields", List.of(
				                Map.of("name", "targetLevel", "label", "目标等级", "type", "number", "required", true)));
				    }
				    @Override public String apply(Player player, Map<String, Object> params) {
				        Runnable safeCb = () -> player.getData().setLevel(((Number) params.get("targetLevel")).intValue());
				        safeCb.run();
				        return "compiled ok";
				    }
				}
				""";

		HotRepairSourceCompiler compiler = new HotRepairSourceCompiler();
		Assertions.assertTrue(compiler.isJdkCompilerAvailable());

		String safePanel = "<div><h3>Safe Inline Panel</h3><script>console.log('ok');</script></div>";
		CompileResult res = compiler.compileToMemoryJar(
				"mem-compile-01.jar", List.of(src), Map.of("default", safePanel));
		Assertions.assertTrue(res.ok(), res.message());
		Assertions.assertTrue(res.compilerOptions().contains("-proc:none"), "必须强制启用 -proc:none 禁用注解处理器");
		Assertions.assertTrue(res.compilerOptions().contains("--release") && res.compilerOptions().contains("21"));
		Assertions.assertEquals(64, res.sha256().length());
		Assertions.assertTrue(res.jarBytes().length > 0);
		Assertions.assertEquals(List.of("cn.game.games.net.game.gm.repair.patch.impl.MemCompileValidPatch"), res.spiClasses());
		Assertions.assertEquals(List.of("META-INF/ops-panels/default.html"), res.panelEntries());

		// 内存 JAR 直接加载到 HotRepairPatchRegistry（零磁盘 stagingJar）
		HotRepairPatchBundle bundle = HotRepairPatchRegistry.getInstance().loadPatchFromBytes(
				res.artifactName(), res.jarBytes(), res.sha256(), "dave", HotRepairPatchBundle.SOURCE_COMPILE);
		Assertions.assertNull(bundle.getStagingJar(), "内存加载不得落临时磁盘 stagingJar");
		Assertions.assertTrue(bundle.getClassLoader().isInMemoryMode());
		Assertions.assertEquals(HotRepairPatchBundle.SOURCE_COMPILE, bundle.getSourceType());
		Assertions.assertEquals(List.of("default"), bundle.getPanelIds());
		Assertions.assertFalse(bundle.getOperator("patchMemCompileValid").getUiSchema().isEmpty());
	}

	@Test
	@DisplayName("2. Mock 精简 JRE（JavaCompiler==null）Fail-Closed 返回 JDK_COMPILER_UNAVAILABLE 降级指引")
	public void testJreCompilerUnavailableFailClosed() {
		HotRepairSourceCompiler jreCompiler = new HotRepairSourceCompiler(() -> null);
		Assertions.assertFalse(jreCompiler.isJdkCompilerAvailable());

		CompileResult res = jreCompiler.compileToMemoryJar("jre.jar", List.of("package x; class A {}"), null);
		Assertions.assertFalse(res.ok());
		Assertions.assertEquals(HotRepairSourceCompiler.ERR_COMPILER_UNAVAILABLE, res.errorCode());
		Assertions.assertTrue(res.message().contains("upload-and-deploy"), "应明确引导至上传 JAR 降级通道");
	}

	@Test
	@DisplayName("3. 开关关闭与越权包名拒绝编译")
	public void testDisabledAndForbiddenPackageRejected() {
		String badPkgSrc = """
				package com.attacker.evil;
				import java.util.*;
				import cn.game.games.cache.entity.Player;
				import cn.game.games.net.game.gm.repair.patch.HotRepairPatch;
				public class BadPkgPatch implements HotRepairPatch {
				    public String repairId() { return "badPkg"; }
				    public String description() { return "bad"; }
				    public List<String> requiredParams() { return List.of(); }
				    public List<String> optionalParams() { return List.of(); }
				    public List<String> affectedModules() { return List.of("PlayerData"); }
				    public String apply(Player p, Map<String, Object> params) { return "no"; }
				}
				""";
		HotRepairSourceCompiler compiler = new HotRepairSourceCompiler();
		CompileResult badPkgRes = compiler.compileToMemoryJar("bad-pkg.jar", List.of(badPkgSrc), null);
		Assertions.assertFalse(badPkgRes.ok());
		Assertions.assertTrue(badPkgRes.message().contains("越权"), badPkgRes.message());

		System.setProperty(GmSecurityPolicy.PROP_REPAIR_SOURCE_COMPILE_ENABLED, "false");
		CompileResult disabledRes = compiler.compileToMemoryJar("disabled.jar", List.of(badPkgSrc), null);
		Assertions.assertFalse(disabledRes.ok());
		Assertions.assertEquals("SOURCE_COMPILE_DISABLED", disabledRes.errorCode());
	}
}
