package cn.game.games.core.guard.arch;

import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.net.game.handler.GameBaseHandler;

/**
 * 静态字节码架构门禁测试套件（TC-AGP-01）。
 * 覆盖全工程 5 模块真实字节码冻结基线棘轮校验、五大确定性规则合成正反例、
 * 缺失/空目录 Fail-Closed、非法豁免注解与损坏通配基线拦截。
 */
public class ArchitectureGuardSuiteTest {

	private static final Logger log = LoggerFactory.getLogger(ArchitectureGuardSuiteTest.class);
	private static final ClassFile CF = ClassFile.of();

	/**
	 * 静态字节码架构门禁五大确定性规则、缺失目录 Fail-Closed 与冻结基线棘轮正反例验证。
	 *
	 * @throws Exception 临时文件读写或摘要计算异常
	 */
	@Test
	public void testFiveStaticRulesBaselineRatchetAndFailClosed() throws Exception {
		Path repoRoot = resolveRepoRoot();
		Path baselinePath = repoRoot.resolve("game/src/test/resources/arch-guard-baseline.json");
		Assertions.assertTrue(Files.isRegularFile(baselinePath), "受控冻结基线文件必须存在: " + baselinePath);
		String baselineHashBefore = sha256Hex(Files.readAllBytes(baselinePath));

		// 验证基线加载合法且不含任何通配符
		FrozenBaselineStore baseline = FrozenBaselineStore.load(baselinePath);
		for (FrozenBaselineStore.BaselineEntry entry : baseline.getEntries()) {
			Assertions.assertFalse(entry.ownerClass().contains("*"), "基线严禁通配符: " + entry.ownerClass());
			Assertions.assertTrue(entry.maxAllowedCount() >= 1, "基线 maxAllowedCount 必须 >= 1: " + entry.ownerClass());
		}

		// 执行全工程 5 模块真实 target/classes 静态扫描并校验零新增违规，同时确认前向 CFG 栈帧分析零中止
		ArchitectureBytecodeScanner.resetStackAbortCount();
		List<ArchViolation> realViolations = ArchitectureBytecodeScanner.scanDefaultModules(
				repoRoot, baseline.getApprovedExemptRulesByKey());
		Assertions.assertEquals(0, ArchitectureBytecodeScanner.getStackAbortCount(),
				"全仓前向 CFG 操作数栈分析不得发生步数超限或未支持指令静默中止");
		FrozenBaselineStore.ComparisonResult comparison = baseline.compare(realViolations);
		if (comparison.hasNewViolations()) {
			StringBuilder detail = new StringBuilder("检出超出冻结基线的新增架构违规:");
			for (FrozenBaselineStore.ViolationExcess excess : comparison.newViolations()) {
				ArchViolation v = excess.violation();
				detail.append("\n  [").append(v.ruleId()).append("] ")
						.append(v.ownerClass()).append(" ").append(v.memberSignature())
						.append(" -> ").append(v.targetSymbol())
						.append(" (actual=").append(excess.actualCount())
						.append(", allowed=").append(excess.maxAllowedCount())
						.append(") 提示: ").append(v.remediationHint());
			}
			Assertions.fail(detail.toString());
		}
		log.info("全工程 5 模块静态架构扫描通过 totalViolations={} baselineEntries={} shrinkable={}",
				realViolations.size(), baseline.getEntries().size(), comparison.shrinkableEntries().size());

		// 确认运行期扫描绝未修改冻结基线文件，且冻结基线不得残留已清零或可收紧的空余配额防借壳违例
		String baselineHashAfter = sha256Hex(Files.readAllBytes(baselinePath));
		Assertions.assertEquals(baselineHashBefore, baselineHashAfter, "静态扫描运行期严禁自动修改或扩容冻结基线");
		Assertions.assertTrue(comparison.shrinkableEntries().isEmpty(),
				() -> "冻结基线存在 " + comparison.shrinkableEntries().size()
						+ " 处已修复或可下调的空余配额，严禁保留空额供后续借壳新增违例；请执行 pwsh -NoProfile -File ./.ai-workspace/scripts/tighten-arch-baseline.ps1 单向收紧");

		// 验证缺失目录与空目录均严格 Fail-Closed
		Path tempDir = Files.createTempDirectory("arch-guard-test-");
		try {
			Path missingDir = tempDir.resolve("does-not-exist");
			Assertions.assertThrows(IllegalStateException.class,
					() -> ArchitectureBytecodeScanner.scanDirectories(List.of(missingDir), Map.of()),
					"缺失 target/classes 目录时必须 Fail-Closed 抛出 IllegalStateException");
			Path emptyDir = Files.createDirectories(tempDir.resolve("empty-classes"));
			Assertions.assertThrows(IllegalStateException.class,
					() -> ArchitectureBytecodeScanner.scanDirectories(List.of(emptyDir), Map.of()),
					"空 target/classes 目录时必须 Fail-Closed 抛出 IllegalStateException");

			// 合成五大规则正反例字节码样本（显式引用 GameBaseHandler 确认基类锚点真实存在）
			Assertions.assertNotNull(GameBaseHandler.class);
			Map<String, byte[]> samples = buildSyntheticRuleSamples();
			List<ArchViolation> sampleViolations = ArchitectureBytecodeScanner.scanInMemory(samples, Map.of());

			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "System", "currentTimeMillis"),
					"必须检出 ARCH_FORBIDDEN_API System.currentTimeMillis");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "java/util/Date", "<init>"),
					"必须检出 ARCH_FORBIDDEN_API new Date()");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "System", "out"),
					"必须检出 ARCH_FORBIDDEN_API System.out");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "printStackTrace", ""),
					"必须检出 ARCH_FORBIDDEN_API printStackTrace");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadJdkExceptionCaller", "IOException", "printStackTrace"),
					"必须检出 JDK 异常子类 java.io.IOException.printStackTrace");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "java/lang/Thread", "<init>"),
					"必须检出 ARCH_FORBIDDEN_API new Thread");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadApiModule", "CompletableFuture", "thenAccept"),
					"必须检出 ARCH_FORBIDDEN_API CompletableFuture.thenAccept");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.games.net.game.module.sample.BadExemptClass", "INVALID_EXEMPT", ""),
					"必须检出弱理由或未备案 @ArchitectureGuardExempt");

			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					"cn.game.games.net.game.handler.BadStatefulHandler", "MUTABLE_INSTANCE_FIELD", "tempCount"),
					"必须检出继承 GameBaseHandler 的可变实例字段单例违规 ARCH_STATELESS_SINGLETON");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					"cn.game.games.net.game.module.sample.BadSingletonService", "MUTABLE_INSTANCE_FIELD", "state"),
					"必须检出带 @Service 可变实例字段的 ARCH_STATELESS_SINGLETON");
			Assertions.assertFalse(hasClassViolation(sampleViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					"cn.game.games.net.game.module.sample.PlayerActivityManager"),
					"非单例多例类 PlayerActivityManager 不得被 ARCH_STATELESS_SINGLETON 误报");

			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.BadCrossCaller", "BadCrossManager", ""),
					"必须检出 ARCH_CROSS_BOUNDARY 引用跨服有状态单例");
			Assertions.assertFalse(hasClassViolation(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.gm.acceptance.OkAcceptanceCaller"),
					"gm.acceptance 包必须豁免 ARCH_CROSS_BOUNDARY");
			Assertions.assertFalse(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.OkCrossCaller", "OkCrossInterface", ""),
					"引用跨服接口必须放行");
			Assertions.assertFalse(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.OkCrossCaller", "OkCrossEnum", ""),
					"引用跨服枚举必须放行");
			Assertions.assertFalse(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.OkCrossCaller", "OkCrossRecord", ""),
					"引用跨服 Record 必须放行");
			Assertions.assertFalse(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.OkCrossCaller", "OkCrossDto", ""),
					"引用跨服纯数据 DTO 必须放行");
			Assertions.assertFalse(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.OkCrossCaller", "OkCrossFactoryDto", ""),
					"引用带参数静态工厂方法 success(String) 的跨服纯 DTO 必须放行");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_CROSS_BOUNDARY,
					"cn.game.games.net.game.module.sample.BadGenericCrossCaller", "BadCrossManager", ""),
					"字段泛型签名 List<BadCrossManager> 与数组跨界引用必须检出 ARCH_CROSS_BOUNDARY");

			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
					"cn.game.games.net.game.module.sample.NoDefaultCtorModule", "MISSING_NO_ARG_CTOR", ""),
					"必须检出缺无参构造的 ARCH_PERSISTENCE_WIRING");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
					"cn.game.games.cache.entity.BadMissingMapperEntity", "MISSING_GET_MAPPER_CLASS", ""),
					"必须检出未覆写 getMapperClass 的 ARCH_PERSISTENCE_WIRING");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
					"cn.game.games.cache.entity.BadNullMapperEntity", "NULL_GET_MAPPER_CLASS", ""),
					"必须检出恒返 null getMapperClass 的 ARCH_PERSISTENCE_WIRING");
			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
					"cn.game.games.net.game.module.sample.BadStandaloneModule", "GoodEntity", ""),
					"必须检出独立表 DbEntity 字段未标 transient/@JsonIgnore 的 ARCH_PERSISTENCE_WIRING");

			Assertions.assertTrue(hasRuleTarget(sampleViolations, GuardRuleId.ARCH_PROD_TEST_ISOLATION,
					"cn.game.games.net.game.module.sample.BadProdTestCaller", "GmDispatcher", ""),
					"必须检出生产类引用 GmDispatcher 的 ARCH_PROD_TEST_ISOLATION");
			Assertions.assertFalse(hasClassViolation(sampleViolations, GuardRuleId.ARCH_PROD_TEST_ISOLATION,
					"cn.game.games.net.game.helper.TestHelper"),
					"TestHelper 自身常量池引用不得产生 ARCH_PROD_TEST_ISOLATION 自我误报");

			// 验证棘轮超限必败与计数下降放行提示 [ARCH_BASELINE_SHRINKABLE]
			Path ratchetOverFile = tempDir.resolve("ratchet-over.json");
			Files.writeString(ratchetOverFile,
					"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_PROD_TEST_ISOLATION\","
							+ "\"ownerClass\":\"cn.game.Sample\",\"memberSignature\":\"<class>\","
							+ "\"targetSymbol\":\"cn.game.games.net.game.gm.GmDispatcher\","
							+ "\"maxAllowedCount\":1,\"reason\":\"历史存量测试基线超限校验样本\"}],\"approvedExempts\":[]}",
					StandardCharsets.UTF_8);
			FrozenBaselineStore overStore = FrozenBaselineStore.load(ratchetOverFile);
			ArchViolation dup = new ArchViolation(GuardRuleId.ARCH_PROD_TEST_ISOLATION, "cn.game.Sample",
					"<class>", "cn.game.games.net.game.gm.GmDispatcher", "禁止引用");
			Assertions.assertTrue(overStore.compare(List.of(dup, dup)).hasNewViolations(),
					"actualCount(2) > maxAllowedCount(1) 时必须判定超限失败");

			Path ratchetShrinkFile = tempDir.resolve("ratchet-shrink.json");
			Files.writeString(ratchetShrinkFile,
					"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_PROD_TEST_ISOLATION\","
							+ "\"ownerClass\":\"cn.game.Sample\",\"memberSignature\":\"<class>\","
							+ "\"targetSymbol\":\"cn.game.games.net.game.gm.GmDispatcher\","
							+ "\"maxAllowedCount\":3,\"reason\":\"历史存量测试基线可收紧提示样本\"}],\"approvedExempts\":[]}",
					StandardCharsets.UTF_8);
			FrozenBaselineStore shrinkStore = FrozenBaselineStore.load(ratchetShrinkFile);
			FrozenBaselineStore.ComparisonResult shrinkResult = shrinkStore.compare(List.of(dup));
			Assertions.assertFalse(shrinkResult.hasNewViolations(), "actualCount < maxAllowedCount 必须放行");
			Assertions.assertEquals(1, shrinkResult.shrinkableEntries().size(),
					"actualCount < maxAllowedCount 必须输出可收紧条目供 [ARCH_BASELINE_SHRINKABLE] 提示");

			// 验证通配符基线与损坏 JSON 均 Fail-Closed
			Path wildcardBaseline = tempDir.resolve("wildcard.json");
			Files.writeString(wildcardBaseline,
					"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\","
							+ "\"ownerClass\":\"cn.game.*\",\"memberSignature\":\"<class>\","
							+ "\"targetSymbol\":\"x\",\"maxAllowedCount\":1,\"reason\":\"禁止通配\"}],\"approvedExempts\":[]}",
					StandardCharsets.UTF_8);
			Assertions.assertThrows(IllegalStateException.class, () -> FrozenBaselineStore.load(wildcardBaseline),
					"含 * 通配符基线必须 Fail-Closed 抛出 IllegalStateException");

			Path corruptBaseline = tempDir.resolve("corrupt.json");
			Files.writeString(corruptBaseline, "{not-valid-json", StandardCharsets.UTF_8);
			Assertions.assertThrows(IllegalStateException.class, () -> FrozenBaselineStore.load(corruptBaseline),
					"损坏基线 JSON 必须 Fail-Closed 抛出 IllegalStateException");
		} finally {
			deleteDirectoryRecursively(tempDir);
		}
	}

	private static Map<String, byte[]> buildSyntheticRuleSamples() {
		Map<String, byte[]> map = new LinkedHashMap<>();

		// 提供基类与接口桩使内存索引可完整解析继承链
		map.put("cn/game/core/net/socket/handler/BaseHandler",
				CF.build(ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		map.put("cn/game/games/net/game/handler/GameBaseHandler",
				CF.build(ClassDesc.of("cn.game.games.net.game.handler.GameBaseHandler"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)
						.withSuperclass(ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler"))));
		map.put("cn/game/games/core/BasePlayerModule",
				CF.build(ClassDesc.of("cn.game.games.core.BasePlayerModule"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		map.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));

		// ARCH_FORBIDDEN_API 综合违规样本
		map.put("cn/game/games/net/game/module/sample/BadApiModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadApiModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.lang.System"), "currentTimeMillis", MethodTypeDesc.ofDescriptor("()J"));
						code.pop2();
						code.new_(ClassDesc.of("java.util.Date"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.Date"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.pop();
						code.getstatic(ClassDesc.of("java.lang.System"), "out", ClassDesc.of("java.io.PrintStream"));
						code.pop();
						code.new_(ClassDesc.of("java.lang.Throwable"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.lang.Throwable"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.invokevirtual(ClassDesc.of("java.lang.Throwable"), "printStackTrace", MethodTypeDesc.ofDescriptor("()V"));
						code.new_(ClassDesc.of("java.lang.Thread"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.lang.Thread"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.pop();
						code.aconst_null();
						code.aconst_null();
						code.invokevirtual(ClassDesc.of("java.util.concurrent.CompletableFuture"), "thenAccept",
								MethodTypeDesc.ofDescriptor("(Ljava/util/function/Consumer;)Ljava/util/concurrent/CompletableFuture;"));
						code.pop();
						code.return_();
					});
				}));

		// 非法 @ArchitectureGuardExempt 样本
		map.put("cn/game/games/net/game/module/sample/BadExemptClass",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadExemptClass"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"),
									List.of(
											AnnotationElement.of("rules", AnnotationValue.ofArray(AnnotationValue.ofString("ARCH_FORBIDDEN_API"))),
											AnnotationElement.of("reason", AnnotationValue.ofString("skip"))))));
				}));

		// ARCH_STATELESS_SINGLETON 违规与多例合规样本
		map.put("cn/game/games/net/game/handler/BadStatefulHandler",
				CF.build(ClassDesc.of("cn.game.games.net.game.handler.BadStatefulHandler"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.game.handler.GameBaseHandler"));
					cb.withField("tempCount", ClassDesc.ofDescriptor("I"), ClassFile.ACC_PRIVATE);
				}));
		map.put("cn/game/games/net/game/module/sample/BadSingletonService",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadSingletonService"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("state", ClassDesc.of("java.lang.String"), ClassFile.ACC_PRIVATE);
				}));
		map.put("cn/game/games/net/game/module/sample/PlayerActivityManager",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.PlayerActivityManager"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("activityState", ClassDesc.of("java.lang.String"), ClassFile.ACC_PRIVATE);
				}));

		// ARCH_CROSS_BOUNDARY 跨服目标与调用方样本
		map.put("cn/game/games/net/cross/BadCrossManager",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossManager"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("INSTANCE", ClassDesc.of("cn.game.games.net.cross.BadCrossManager"),
							ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
				}));
		map.put("cn/game/games/net/cross/OkCrossInterface",
				CF.build(ClassDesc.of("cn.game.games.net.cross.OkCrossInterface"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		map.put("cn/game/games/net/cross/OkCrossEnum",
				CF.build(ClassDesc.of("cn.game.games.net.cross.OkCrossEnum"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ENUM).withSuperclass(ClassDesc.of("java.lang.Enum"))));
		map.put("cn/game/games/net/cross/OkCrossRecord",
				CF.build(ClassDesc.of("cn.game.games.net.cross.OkCrossRecord"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL).withSuperclass(ClassDesc.of("java.lang.Record"))));
		map.put("cn/game/games/net/cross/OkCrossDto",
				CF.build(ClassDesc.of("cn.game.games.net.cross.OkCrossDto"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("id", ClassDesc.ofDescriptor("J"), ClassFile.ACC_PUBLIC);
				}));
		map.put("cn/game/games/net/game/module/sample/BadCrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadCrossCaller"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withMethodBody("call", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
							code.getstatic(ClassDesc.of("cn.game.games.net.cross.BadCrossManager"), "INSTANCE",
									ClassDesc.of("cn.game.games.net.cross.BadCrossManager"));
							code.pop();
							code.return_();
						})));
		map.put("cn/game/games/net/game/gm/acceptance/OkAcceptanceCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.gm.acceptance.OkAcceptanceCaller"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withMethodBody("call", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
							code.getstatic(ClassDesc.of("cn.game.games.net.cross.BadCrossManager"), "INSTANCE",
									ClassDesc.of("cn.game.games.net.cross.BadCrossManager"));
							code.pop();
							code.return_();
						})));
		map.put("cn/game/games/net/game/module/sample/OkCrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.OkCrossCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("iface", ClassDesc.of("cn.game.games.net.cross.OkCrossInterface"), ClassFile.ACC_PRIVATE);
					cb.withField("en", ClassDesc.of("cn.game.games.net.cross.OkCrossEnum"), ClassFile.ACC_PRIVATE);
					cb.withField("rec", ClassDesc.of("cn.game.games.net.cross.OkCrossRecord"), ClassFile.ACC_PRIVATE);
					cb.withField("dto", ClassDesc.of("cn.game.games.net.cross.OkCrossDto"), ClassFile.ACC_PRIVATE);
				}));

		// ARCH_PERSISTENCE_WIRING 三类子规则违规样本
		map.put("cn/game/games/net/game/module/sample/NoDefaultCtorModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.NoDefaultCtorModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("(I)V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		map.put("cn/game/games/cache/entity/BadMissingMapperEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.BadMissingMapperEntity"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"))));
		map.put("cn/game/games/cache/entity/BadNullMapperEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.BadNullMapperEntity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.aconst_null();
						code.areturn();
					});
				}));
		map.put("cn/game/games/cache/entity/GoodEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.GoodEntity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.ldc(ClassDesc.of("cn.game.games.net.data.mapper.GoodMapper"));
						code.areturn();
					});
				}));
		map.put("cn/game/games/net/game/module/sample/BadStandaloneModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadStandaloneModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withField("entity", ClassDesc.of("cn.game.games.cache.entity.GoodEntity"), ClassFile.ACC_PRIVATE);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
					cb.withMethodBody("defaultDbMapperClass", MethodTypeDesc.ofDescriptor("()[Ljava/lang/Class;"), ClassFile.ACC_PROTECTED, code -> {
						code.iconst_1();
						code.anewarray(ClassDesc.of("java.lang.Class"));
						code.dup();
						code.iconst_0();
						code.ldc(ClassDesc.of("cn.game.games.net.data.mapper.GoodMapper"));
						code.aastore();
						code.areturn();
					});
				}));

		// ARCH_PROD_TEST_ISOLATION 违规样本与 TestHelper 自引用合规样本
		map.put("cn/game/games/net/game/module/sample/BadProdTestCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadProdTestCaller"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withMethodBody("call", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
							code.invokestatic(ClassDesc.of("cn.game.games.net.game.gm.GmDispatcher"), "getInstance",
									MethodTypeDesc.ofDescriptor("()Lcn/game/games/net/game/gm/GmDispatcher;"));
							code.pop();
							code.return_();
						})));
		map.put("cn/game/games/net/game/helper/TestHelper",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.TestHelper"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withMethodBody("self", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> {
							code.ldc(ClassDesc.of("cn.game.games.net.game.helper.TestHelper"));
							code.pop();
							code.return_();
						})));

		// JDK 异常子类 printStackTrace 违规样本
		map.put("cn/game/games/net/game/module/sample/BadJdkExceptionCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadJdkExceptionCaller"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC)
						.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
							code.new_(ClassDesc.of("java.io.IOException"));
							code.dup();
							code.invokespecial(ClassDesc.of("java.io.IOException"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
							code.invokevirtual(ClassDesc.of("java.io.IOException"), "printStackTrace", MethodTypeDesc.ofDescriptor("()V"));
							code.return_();
						})));

		// 带参数静态工厂方法 success(String) 的跨服纯 DTO 合规样本
		map.put("cn/game/games/net/cross/OkCrossFactoryDto",
				CF.build(ClassDesc.of("cn.game.games.net.cross.OkCrossFactoryDto"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("success",
							MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)Lcn/game/games/net/cross/OkCrossFactoryDto;"),
							ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> {
								code.aconst_null();
								code.areturn();
							});
				}));

		// 字段泛型签名 List<BadCrossManager> 跨界违规样本
		map.put("cn/game/games/net/game/module/sample/BadGenericCrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadGenericCrossCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("managers", ClassDesc.of("java.util.List"), fb -> fb
							.withFlags(ClassFile.ACC_PRIVATE)
							.with(java.lang.classfile.attribute.SignatureAttribute.of(
									java.lang.classfile.Signature.parseFrom("Ljava/util/List<Lcn/game/games/net/cross/BadCrossManager;>;"))));
				}));

		return map;
	}

	/**
	 * 验证已备案静态豁免仅精确跳过声明规则、未备案豁免阻断以及 JDK 25 Signature 泛型签名 AST 解析。
	 */
	@Test
	public void testApprovedExemptRuleScopingAndGenericSignatureParsing() {
		Map<String, byte[]> samples = new LinkedHashMap<>();
		samples.put("cn/game/core/net/socket/handler/BaseHandler",
				CF.build(ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		samples.put("cn/game/games/net/game/handler/GameBaseHandler",
				CF.build(ClassDesc.of("cn.game.games.net.game.handler.GameBaseHandler"), cb -> cb
						.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)
						.withSuperclass(ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler"))));

		// 同一个类同时触发 ARCH_STATELESS_SINGLETON 与 ARCH_FORBIDDEN_API，但注解仅声明豁免 ARCH_STATELESS_SINGLETON
		samples.put("cn/game/games/net/game/handler/ScopedExemptHandler",
				CF.build(ClassDesc.of("cn.game.games.net.game.handler.ScopedExemptHandler"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.game.handler.GameBaseHandler"));
					cb.withField("tempCount", ClassDesc.ofDescriptor("I"), ClassFile.ACC_PRIVATE);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"),
									List.of(
											AnnotationElement.of("rules", AnnotationValue.ofArray(AnnotationValue.ofString("ARCH_STATELESS_SINGLETON"))),
											AnnotationElement.of("reason", AnnotationValue.ofString("历史兼容状态字段受控豁免且禁止扩大范围"))))));
					cb.withMethodBody("badApi", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.lang.System"), "currentTimeMillis", MethodTypeDesc.ofDescriptor("()J"));
						code.pop2();
						code.return_();
					});
				}));

		// 1) 在白名单精确绑定 ARCH_STATELESS_SINGLETON 规则后：仅跳过该规则，仍必须检出 ARCH_FORBIDDEN_API，且不产生 INVALID_EXEMPT
		List<ArchViolation> scopedViolations = ArchitectureBytecodeScanner.scanInMemory(
				samples, Map.of("cn.game.games.net.game.handler.ScopedExemptHandler|<class>", Set.of("ARCH_STATELESS_SINGLETON")));
		Assertions.assertFalse(hasRuleTarget(scopedViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "MUTABLE_INSTANCE_FIELD", "tempCount"),
				"已备案 @ArchitectureGuardExempt 必须精确跳过其声明的 ARCH_STATELESS_SINGLETON 规则");
		Assertions.assertTrue(hasRuleTarget(scopedViolations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "System", "currentTimeMillis"),
				"仅豁免 ARCH_STATELESS_SINGLETON 时不得连带绕过 ARCH_FORBIDDEN_API");
		Assertions.assertFalse(hasRuleTarget(scopedViolations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "INVALID_EXEMPT", ""),
				"合法且已备案的 @ArchitectureGuardExempt 不得报 INVALID_EXEMPT");

		// 1b) 基线仅批准其他规则而注解越权声明未批准规则时：必须报 INVALID_EXEMPT:unapprovedRule 且不跳过任何规则
		List<ArchViolation> unapprovedRuleViolations = ArchitectureBytecodeScanner.scanInMemory(
				samples, Map.of("cn.game.games.net.game.handler.ScopedExemptHandler|<class>", Set.of("ARCH_CROSS_BOUNDARY")));
		Assertions.assertTrue(hasRuleTarget(unapprovedRuleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "INVALID_EXEMPT:unapprovedRule", ""),
				"注解声明了基线未批准的豁免规则时必须报 INVALID_EXEMPT:unapprovedRule");
		Assertions.assertTrue(hasRuleTarget(unapprovedRuleViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "MUTABLE_INSTANCE_FIELD", "tempCount"),
				"越权声明未批准规则时不得跳过 ARCH_STATELESS_SINGLETON");

		// 1c) FrozenBaselineStore 加载缺失 rules 的 approvedExempts 条目必须 Fail-Closed
		Path badExemptBaseline = null;
		try {
			badExemptBaseline = Files.createTempFile("bad-exempt-baseline-", ".json");
			Files.writeString(badExemptBaseline,
					"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"cn.game.Sample\","
							+ "\"memberSignature\":\"<class>\",\"reason\":\"测试缺少批准规则集合应当失败\"}]}",
					StandardCharsets.UTF_8);
			Path finalBadExemptBaseline = badExemptBaseline;
			Assertions.assertThrows(IllegalStateException.class, () -> FrozenBaselineStore.load(finalBadExemptBaseline),
					"approvedExempts 条目缺少 rules 数组时必须 Fail-Closed 抛出 IllegalStateException");
		} catch (java.io.IOException e) {
			Assertions.fail("创建临时基线测试文件失败: " + e.getMessage());
		} finally {
			if (badExemptBaseline != null) {
				try {
					Files.deleteIfExists(badExemptBaseline);
				} catch (java.io.IOException e) {
					log.warn("清理临时基线测试文件失败 path={}", badExemptBaseline, e);
				}
			}
		}

		// 2) 未备案时：仍报 INVALID_EXEMPT:unregistered 且两条规则均不得被跳过
		List<ArchViolation> unregisteredViolations = ArchitectureBytecodeScanner.scanInMemory(samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(unregisteredViolations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "INVALID_EXEMPT:unregistered", ""),
				"未备案豁免注解必须报 INVALID_EXEMPT:unregistered");
		Assertions.assertTrue(hasRuleTarget(unregisteredViolations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.ScopedExemptHandler", "MUTABLE_INSTANCE_FIELD", "tempCount"),
				"未备案豁免注解不得跳过任何静态规则");

		// 3) JDK 25 Signature AST 解析：含大写 L 的类型参数名与泛型内部类不得产生误提取
		Set<String> methodTypes = new java.util.LinkedHashSet<>();
		ArchitectureBytecodeScanner.extractObjectTypesFromMethodSignature(
				"<LIST:Ljava/util/List<Lcn/game/games/net/cross/BadCrossManager;>;>(TLIST;)V", methodTypes);
		Assertions.assertTrue(methodTypes.contains("java/util/List"), "必须提取类型参数边界 java/util/List");
		Assertions.assertTrue(methodTypes.contains("cn/game/games/net/cross/BadCrossManager"),
				"必须提取类型参数泛型实参 BadCrossManager");
		Assertions.assertFalse(methodTypes.stream().anyMatch(t -> t.contains("IST") || t.contains(":")),
				"不得因类型参数名包含大写 L 而误提取碎片: " + methodTypes);

		Set<String> fieldTypes = new java.util.LinkedHashSet<>();
		ArchitectureBytecodeScanner.extractObjectTypesFromFieldSignature(
				"Lcn/game/Outer<Ljava/lang/String;>.Inner<Lcn/game/Foo;>;", fieldTypes);
		Assertions.assertTrue(fieldTypes.contains("cn/game/Outer$Inner"), "必须提取泛型嵌套内部类 cn/game/Outer$Inner: " + fieldTypes);
		Assertions.assertTrue(fieldTypes.contains("cn/game/Outer"), "必须提取外部类 cn/game/Outer: " + fieldTypes);
		Assertions.assertTrue(fieldTypes.contains("java/lang/String"), "必须提取外部类泛型实参 String: " + fieldTypes);
		Assertions.assertTrue(fieldTypes.contains("cn/game/Foo"), "必须提取内部类泛型实参 Foo: " + fieldTypes);

		// 4) 未知规则名必须报 INVALID_EXEMPT:unknownRule
		Map<String, byte[]> unknownRuleSamples = new LinkedHashMap<>(samples);
		unknownRuleSamples.put("cn/game/games/net/game/handler/UnknownRuleExemptHandler",
				CF.build(ClassDesc.of("cn.game.games.net.game.handler.UnknownRuleExemptHandler"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.game.handler.GameBaseHandler"));
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"),
									List.of(
											AnnotationElement.of("rules", AnnotationValue.ofArray(AnnotationValue.ofString("ARCH_UNKNOWN_TYPO"))),
											AnnotationElement.of("reason", AnnotationValue.ofString("测试拼写错误规则名应当被静态门禁拦截"))))));
				}));
		List<ArchViolation> unknownRuleViolations = ArchitectureBytecodeScanner.scanInMemory(
				unknownRuleSamples, Map.of("cn.game.games.net.game.handler.UnknownRuleExemptHandler|<class>", Set.of("ARCH_UNKNOWN_TYPO")));
		Assertions.assertTrue(hasRuleTarget(unknownRuleViolations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.UnknownRuleExemptHandler", "INVALID_EXEMPT:unknownRule", ""),
				"未知或拼写错误的豁免规则名必须报 INVALID_EXEMPT:unknownRule");

		// 5) 第三轮新增静态规则：CompletionStage、java.time.*.now、Math.random、非 private 模块字段、父类 DbEntity 与间接 Mapper 数组
		Map<String, byte[]> round3Samples = new LinkedHashMap<>();
		round3Samples.put("cn/game/games/core/BasePlayerModule",
				CF.build(ClassDesc.of("cn.game.games.core.BasePlayerModule"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		round3Samples.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		round3Samples.put("cn/game/games/cache/entity/Round3Entity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.Round3Entity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.ldc(ClassDesc.of("cn.game.games.net.data.mapper.Round3Mapper"));
						code.areturn();
					});
				}));
		round3Samples.put("cn/game/games/net/game/module/sample/AbstractRound3BaseModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.AbstractRound3BaseModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withField("inheritedEntity", ClassDesc.of("cn.game.games.cache.entity.Round3Entity"), ClassFile.ACC_PROTECTED);
				}));
		round3Samples.put("cn/game/games/net/game/module/sample/BadRound3Module",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.BadRound3Module"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.game.module.sample.AbstractRound3BaseModule"));
					cb.withField("pkgState", ClassDesc.ofDescriptor("I"), 0);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("cn.game.games.net.game.module.sample.AbstractRound3BaseModule"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
					// 通过返回 null/间接静态数组模拟无法直接提取 Class 字面量，应 Fail-Safe 回退全量匹配
					cb.withMethodBody("defaultDbMapperClass", MethodTypeDesc.ofDescriptor("()[Ljava/lang/Class;"), ClassFile.ACC_PROTECTED, code -> {
						code.aconst_null();
						code.areturn();
					});
					cb.withMethodBody("badCalls", MethodTypeDesc.ofDescriptor("(Ljava/util/concurrent/CompletionStage;)V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.time.LocalDateTime"), "now", MethodTypeDesc.ofDescriptor("()Ljava/time/LocalDateTime;"));
						code.pop();
						code.invokestatic(ClassDesc.of("java.lang.Math"), "random", MethodTypeDesc.ofDescriptor("()D"));
						code.pop2();
						code.aload(1);
						code.aconst_null();
						code.invokeinterface(ClassDesc.of("java.util.concurrent.CompletionStage"), "thenAccept",
								MethodTypeDesc.ofDescriptor("(Ljava/util/function/Consumer;)Ljava/util/concurrent/CompletionStage;"));
						code.pop();
						code.return_();
					});
				}));
		List<ArchViolation> round3Violations = ArchitectureBytecodeScanner.scanInMemory(round3Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round3Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.BadRound3Module", "LocalDateTime", "now"),
				"必须检出 java.time.LocalDateTime.now()");
		Assertions.assertTrue(hasRuleTarget(round3Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.BadRound3Module", "java/lang/Math", "random"),
				"必须检出 Math.random()");
		Assertions.assertTrue(hasRuleTarget(round3Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.BadRound3Module", "CompletionStage", "thenAccept"),
				"必须检出 CompletionStage.thenAccept");
		Assertions.assertTrue(hasRuleTarget(round3Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.BadRound3Module", "NON_PRIVATE_MODULE_FIELD", "pkgState"),
				"必须检出 BasePlayerModule 子类非 private 可变字段 pkgState");
		Assertions.assertTrue(hasRuleTarget(round3Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.BadRound3Module", "Round3Entity", "inheritedEntity"),
				"必须检出抽象父类中未标 transient/@JsonIgnore 的独立表 DbEntity 字段且间接 Mapper 返回时 Fail-Safe 生效");

		// 5) 第四轮回归：invokedynamic 方法引用逃逸、final 非线程安全容器、@Repository/Holder 单例、跨服枚举/静态容器、
		//    新时间/随机/线程池 API、局部槽中转恒 null/false、以及 FrozenBaselineStore 重复键/未知字段/非法 maxAllowedCount/占位词校验
		Map<String, byte[]> round4Samples = new LinkedHashMap<>();
		round4Samples.put("cn/game/games/net/game/module/sample/Round4BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round4BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.util.Calendar"), "getInstance", MethodTypeDesc.ofDescriptor("()Ljava/util/Calendar;"));
						code.pop();
						code.new_(ClassDesc.of("java.security.SecureRandom"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.security.SecureRandom"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.pop();
						code.invokestatic(ClassDesc.of("java.util.concurrent.ForkJoinPool"), "commonPool",
								MethodTypeDesc.ofDescriptor("()Ljava/util/concurrent/ForkJoinPool;"));
						code.pop();
						// 模拟 System::currentTimeMillis 方法引用（invokedynamic bootstrapArg 携带 DirectMethodHandleDesc）
						code.invokedynamic(java.lang.constant.DynamicCallSiteDesc.of(
								java.lang.constant.ConstantDescs.ofCallsiteBootstrap(
										ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
										"metafactory",
										ClassDesc.of("java.lang.invoke.CallSite")),
								"getAsLong",
								MethodTypeDesc.ofDescriptor("()Ljava/util/function/LongSupplier;"),
								MethodTypeDesc.ofDescriptor("()J"),
								java.lang.constant.MethodHandleDesc.ofMethod(
										java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
										ClassDesc.of("java.lang.System"),
										"currentTimeMillis",
										MethodTypeDesc.ofDescriptor("()J")),
								MethodTypeDesc.ofDescriptor("()J")));
						code.pop();
						code.return_();
					});
				}));
		round4Samples.put("cn/game/games/net/game/helper/Round4BadRepo",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round4BadRepo"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Repository"), List.of())));
					cb.withField("cache", ClassDesc.of("java.util.HashMap"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
				}));
		round4Samples.put("cn/game/games/net/cross/BadCrossMutableEnum",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossMutableEnum"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ENUM | ClassFile.ACC_FINAL);
					cb.withField("state", ClassDesc.of("java.util.Map"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
				}));
		round4Samples.put("cn/game/games/net/cross/BadCrossHolderTarget",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossHolderTarget"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC)));
		round4Samples.put("cn/game/games/net/cross/BadCrossHolderTarget$Holder",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossHolderTarget$Holder"), cb -> {
					cb.withFlags(ClassFile.ACC_STATIC);
					cb.withField("INSTANCE", ClassDesc.of("cn.game.games.net.cross.BadCrossHolderTarget"),
							ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
				}));
		round4Samples.put("cn/game/games/net/game/module/sample/Round4CrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round4CrossCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("e", ClassDesc.of("cn.game.games.net.cross.BadCrossMutableEnum"), ClassFile.ACC_PRIVATE);
					cb.withField("h", ClassDesc.of("cn.game.games.net.cross.BadCrossHolderTarget"), ClassFile.ACC_PRIVATE);
				}));
		round4Samples.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		round4Samples.put("cn/game/games/cache/entity/RelayNullEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.RelayNullEntity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.aconst_null();
						code.astore(1);
						code.aload(1);
						code.areturn();
					});
				}));
		List<ArchViolation> round4Violations = ArchitectureBytecodeScanner.scanInMemory(round4Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round4BadApis", "Calendar", "getInstance"),
				"必须检出 Calendar.getInstance()");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round4BadApis", "SecureRandom", "<init>"),
				"必须检出 new SecureRandom()");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round4BadApis", "ForkJoinPool", "commonPool"),
				"必须检出 ForkJoinPool.commonPool()");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round4BadApis", "System", "currentTimeMillis"),
				"必须检出 invokedynamic 方法引用 System::currentTimeMillis");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round4BadRepo", "FINAL_MUTABLE_UNSAFE_CONTAINER", "cache"),
				"必须检出 @Repository 非 *Manager/*Service 类上的 final HashMap");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round4CrossCaller", "BadCrossMutableEnum", ""),
				"必须拦截携带可变容器字段的跨服枚举");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round4CrossCaller", "BadCrossHolderTarget", ""),
				"必须拦截 Static Holder 模式跨服单例");
		Assertions.assertTrue(hasRuleTarget(round4Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.cache.entity.RelayNullEntity", "NULL_GET_MAPPER_CLASS", ""),
				"必须检出经局部变量中转的恒 null getMapperClass()");

		// 第五轮回归：接口型 final 容器（<init> new HashMap）、单例可变/unsafe static 字段、抽象父类字段豁免、GregorianCalendar(TimeZone)/SplittableRandom/RandomGenerator
		Map<String, byte[]> round5Samples = new LinkedHashMap<>();
		round5Samples.put("cn/game/games/net/game/module/sample/Round5BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round5BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.new_(ClassDesc.of("java.util.GregorianCalendar"));
						code.dup();
						code.aconst_null();
						code.invokespecial(ClassDesc.of("java.util.GregorianCalendar"), "<init>",
								MethodTypeDesc.ofDescriptor("(Ljava/util/TimeZone;)V"));
						code.pop();
						code.new_(ClassDesc.of("java.util.SplittableRandom"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.SplittableRandom"), "<init>",
								MethodTypeDesc.ofDescriptor("()V"));
						code.pop();
						code.invokestatic(ClassDesc.of("java.util.random.RandomGenerator"), "getDefault",
								MethodTypeDesc.ofDescriptor("()Ljava/util/random/RandomGenerator;"), true);
						code.pop();
						code.return_();
					});
				}));
		round5Samples.put("cn/game/games/net/game/helper/Round5BadSingleton",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round5BadSingleton"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("ifaceCache", ClassDesc.of("java.util.Map"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("staticCounter", ClassDesc.ofDescriptor("I"), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC);
					cb.withField("staticUnsafeMap", ClassDesc.of("java.util.HashMap"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.aload(0);
						code.new_(ClassDesc.of("java.util.HashMap"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.putfield(ClassDesc.of("cn.game.games.net.game.helper.Round5BadSingleton"),
								"ifaceCache", ClassDesc.of("java.util.Map"));
						code.return_();
					});
				}));
		// 抽象父类字段级豁免应能覆盖子类的独立表隔离检查（两遍全局豁免扫描回归）
		round5Samples.put("cn/game/games/core/BasePlayerModule",
				CF.build(ClassDesc.of("cn.game.games.core.BasePlayerModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		round5Samples.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		round5Samples.put("cn/game/games/cache/entity/Round5Entity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.Round5Entity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.ldc(ClassDesc.of("cn.game.games.cache.mapper.Round5Mapper"));
						code.areturn();
					});
				}));
		round5Samples.put("cn/game/games/net/game/module/sample/Round5ParentModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round5ParentModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withField("inheritedEntity", ClassDesc.of("cn.game.games.cache.entity.Round5Entity"), fb -> {
						fb.withFlags(ClassFile.ACC_PRIVATE);
						fb.with(RuntimeVisibleAnnotationsAttribute.of(
								Annotation.of(ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"), List.of(
										AnnotationElement.of("rules", AnnotationValue.ofArray(
												List.of(AnnotationValue.ofString("ARCH_PERSISTENCE_WIRING")))),
										AnnotationElement.of("reason", AnnotationValue.ofString("测试抽象父类字段级豁免生效逻辑"))))));
					});
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("cn.game.games.core.BasePlayerModule"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		round5Samples.put("cn/game/games/net/game/module/sample/Round5ChildModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round5ChildModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.game.module.sample.Round5ParentModule"));
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("cn.game.games.net.game.module.sample.Round5ParentModule"), "<init>",
								MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
					cb.withMethodBody("alwaysStoreDataInStandaloneTable", MethodTypeDesc.ofDescriptor("()Z"), ClassFile.ACC_PUBLIC, code -> {
						code.iconst_1();
						code.ireturn();
					});
				}));
		Map<String, Set<String>> round5Exempts = Map.of(
				"cn.game.games.net.game.module.sample.Round5ParentModule|inheritedEntity:Lcn/game/games/cache/entity/Round5Entity;",
				Set.of("ARCH_PERSISTENCE_WIRING"));
		List<ArchViolation> round5Violations = ArchitectureBytecodeScanner.scanInMemory(round5Samples, round5Exempts);
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round5BadApis", "GregorianCalendar", "<init>"),
				"必须检出 new GregorianCalendar(TimeZone)");
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round5BadApis", "SplittableRandom", "<init>"),
				"必须检出 new SplittableRandom()");
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round5BadApis", "RandomGenerator", "getDefault"),
				"必须检出 RandomGenerator.getDefault()");
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round5BadSingleton", "FINAL_MUTABLE_UNSAFE_CONTAINER", "ifaceCache"),
				"必须检出接口型 final Map 字段在 <init> 中赋值为 new HashMap()");
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round5BadSingleton", "MUTABLE_STATIC_FIELD", "staticCounter"),
				"必须检出单例非 final static 可变字段");
		Assertions.assertTrue(hasRuleTarget(round5Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round5BadSingleton", "FINAL_MUTABLE_UNSAFE_CONTAINER", "staticUnsafeMap"),
				"必须检出单例 static final HashMap 容器");
		Assertions.assertFalse(hasRuleTarget(round5Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.Round5ChildModule", "inheritedEntity", ""),
				"抽象父类声明的字段级合法豁免必须在子类独立表隔离检查中生效");

		// 第六轮回归：自定义异常 printStackTrace、public final 可变容器、SecureRandom/RandomGenerator 工厂、Record 静态可变态、局部变量中转容器
		Map<String, byte[]> round6Samples = new LinkedHashMap<>();
		round6Samples.put("cn/game/core/exception/Round6CustomException",
				CF.build(ClassDesc.of("cn.game.core.exception.Round6CustomException"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("java.lang.RuntimeException"));
				}));
		round6Samples.put("cn/game/games/net/game/module/sample/Round6BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round6BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("(Lcn/game/core/exception/Round6CustomException;)V"),
							ClassFile.ACC_PUBLIC, code -> {
								code.aload(1);
								code.invokevirtual(ClassDesc.of("cn.game.core.exception.Round6CustomException"),
										"printStackTrace", MethodTypeDesc.ofDescriptor("()V"));
								code.ldc("SHA1PRNG");
								code.invokestatic(ClassDesc.of("java.security.SecureRandom"), "getInstance",
										MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)Ljava/security/SecureRandom;"));
								code.pop();
								code.ldc("L64X128MixRandom");
								code.invokestatic(ClassDesc.of("java.util.random.RandomGenerator"), "of",
										MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)Ljava/util/random/RandomGenerator;"), true);
								code.pop();
								code.ldc("L64X128MixRandom");
								code.invokestatic(ClassDesc.of("java.util.random.RandomGeneratorFactory"), "of",
										MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)Ljava/util/random/RandomGeneratorFactory;"));
								code.pop();
								code.return_();
							});
				}));
		round6Samples.put("cn/game/games/core/BasePlayerModule",
				CF.build(ClassDesc.of("cn.game.games.core.BasePlayerModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		round6Samples.put("cn/game/games/net/game/module/sample/Round6PublicFinalMapModule",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round6PublicFinalMapModule"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withField("items", ClassDesc.of("java.util.Map"), ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("cn.game.games.core.BasePlayerModule"), "<init>",
								MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		round6Samples.put("cn/game/games/net/cross/BadCrossRecord",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossRecord"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
					cb.withSuperclass(ClassDesc.of("java.lang.Record"));
					cb.withField("CACHE", ClassDesc.of("java.util.Map"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
				}));
		round6Samples.put("cn/game/games/net/game/module/sample/Round6CrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round6CrossCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("rec", ClassDesc.of("cn.game.games.net.cross.BadCrossRecord"), ClassFile.ACC_PRIVATE);
				}));
		round6Samples.put("cn/game/games/net/game/helper/Round6RelaySingleton",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round6RelaySingleton"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("relayMap", ClassDesc.of("java.util.Map"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.new_(ClassDesc.of("java.util.HashMap"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.astore(1);
						code.aload(0);
						code.aload(1);
						code.putfield(ClassDesc.of("cn.game.games.net.game.helper.Round6RelaySingleton"),
								"relayMap", ClassDesc.of("java.util.Map"));
						code.return_();
					});
				}));
		List<ArchViolation> round6Violations = ArchitectureBytecodeScanner.scanInMemory(round6Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round6BadApis", "Round6CustomException", "printStackTrace"),
				"必须检出工程内自定义异常调用 printStackTrace()");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round6BadApis", "SecureRandom", "getInstance"),
				"必须检出 SecureRandom.getInstance()");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round6BadApis", "RandomGenerator", "of"),
				"必须检出 RandomGenerator.of()");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round6BadApis", "RandomGeneratorFactory", "of"),
				"必须检出 RandomGeneratorFactory.of()");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.Round6PublicFinalMapModule", "NON_PRIVATE_MODULE_FIELD", "items"),
				"必须检出 BasePlayerModule 子类上的 public final 可变容器字段");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round6CrossCaller", "BadCrossRecord", ""),
				"必须拦截携带静态可变容器字段的跨服 Record");
		Assertions.assertTrue(hasRuleTarget(round6Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round6RelaySingleton", "FINAL_MUTABLE_UNSAFE_CONTAINER", "relayMap"),
				"必须检出经局部变量中转赋值的 final HashMap");

		// 第七轮回归：注解属性值/方法参数注解绕过、BaseVertxHandler 跨服拦截、Timer/delayedExecutor/Random.from/Clock.tick*、
		// 单跳私有工厂返回 HashMap、非 final ThreadLocal、跨服静态数组/Atomic、多步中转恒 null getMapperClass
		Map<String, byte[]> round7Samples = new LinkedHashMap<>();
		round7Samples.put("cn/game/core/net/socket/handler/BaseHandler",
				CF.build(ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		round7Samples.put("cn/game/login/net/clientpacket/vertx/BaseVertxHandler",
				CF.build(ClassDesc.of("cn.game.login.net.clientpacket.vertx.BaseVertxHandler"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		round7Samples.put("cn/game/games/net/cross/BadCrossVertxHandler",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossVertxHandler"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.login.net.clientpacket.vertx.BaseVertxHandler"));
				}));
		round7Samples.put("cn/game/games/net/cross/BadCrossStaticArrayDto",
				CF.build(ClassDesc.of("cn.game.games.net.cross.BadCrossStaticArrayDto"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("ARR", ClassDesc.ofDescriptor("[Ljava/lang/String;"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
				}));
		round7Samples.put("cn/game/games/net/game/module/sample/Round7AnnValueCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round7AnnValueCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("cn.game.games.net.game.module.sample.SomeAnn"), List.of(
									AnnotationElement.of("value", AnnotationValue.ofClass(
											ClassDesc.of("cn.game.games.net.cross.BadCrossVertxHandler")))))));
					cb.withMethod("m", MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V"), ClassFile.ACC_PUBLIC, mb -> {
						mb.with(java.lang.classfile.attribute.RuntimeVisibleParameterAnnotationsAttribute.of(List.of(
								List.of(Annotation.of(ClassDesc.of("cn.game.games.net.game.module.sample.SomeAnn"), List.of(
										AnnotationElement.of("value", AnnotationValue.ofClass(
												ClassDesc.of("cn.game.games.net.cross.BadCrossStaticArrayDto")))))))));
						mb.withCode(code -> code.return_());
					});
				}));
		round7Samples.put("cn/game/games/net/game/module/sample/Round7BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round7BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.new_(ClassDesc.of("java.util.Timer"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.Timer"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.pop();
						code.lconst_0();
						code.aconst_null();
						code.invokestatic(ClassDesc.of("java.util.concurrent.CompletableFuture"), "delayedExecutor",
								MethodTypeDesc.ofDescriptor("(JLjava/util/concurrent/TimeUnit;)Ljava/util/concurrent/Executor;"));
						code.pop();
						code.aconst_null();
						code.invokestatic(ClassDesc.of("java.util.Random"), "from",
								MethodTypeDesc.ofDescriptor("(Ljava/util/random/RandomGenerator;)Ljava/util/Random;"));
						code.pop();
						code.aconst_null();
						code.invokestatic(ClassDesc.of("java.time.Clock"), "tickSeconds",
								MethodTypeDesc.ofDescriptor("(Ljava/time/ZoneId;)Ljava/time/Clock;"));
						code.pop();
						code.return_();
					});
				}));
		round7Samples.put("cn/game/games/net/game/helper/Round7FactorySingleton",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round7FactorySingleton"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("factoryCache", ClassDesc.of("java.util.Map"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("nonFinalTl", ClassDesc.of("java.lang.ThreadLocal"), ClassFile.ACC_PRIVATE);
					cb.withMethodBody("createCache", MethodTypeDesc.ofDescriptor("()Ljava/util/Map;"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
								code.bipush(16);
								code.invokestatic(ClassDesc.of("com.google.common.collect.Maps"),
										"newHashMapWithExpectedSize",
										MethodTypeDesc.ofDescriptor("(I)Ljava/util/HashMap;"));
								code.areturn();
							});
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.aload(0);
						code.invokestatic(ClassDesc.of("cn.game.games.net.game.helper.Round7FactorySingleton"),
								"createCache", MethodTypeDesc.ofDescriptor("()Ljava/util/Map;"));
						code.putfield(ClassDesc.of("cn.game.games.net.game.helper.Round7FactorySingleton"),
								"factoryCache", ClassDesc.of("java.util.Map"));
						code.return_();
					});
				}));
		round7Samples.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		round7Samples.put("cn/game/games/cache/entity/Round7DoubleRelayNullEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.Round7DoubleRelayNullEntity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.aconst_null();
						code.astore(1);
						code.aload(1);
						code.astore(2);
						code.aload(2);
						code.areturn();
					});
				}));
		List<ArchViolation> round7Violations = ArchitectureBytecodeScanner.scanInMemory(round7Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round7AnnValueCaller", "BadCrossVertxHandler", ""),
				"必须检出注解属性值中的跨服 BaseVertxHandler 引用");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round7AnnValueCaller", "BadCrossStaticArrayDto", ""),
				"必须检出方法参数注解属性值中的静态数组可变跨服 DTO 引用");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round7BadApis", "Timer", "<init>"),
				"必须检出 new Timer()");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round7BadApis", "CompletableFuture", "delayedExecutor"),
				"必须检出 CompletableFuture.delayedExecutor()");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round7BadApis", "Random", "from"),
				"必须检出 Random.from()");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round7BadApis", "Clock", "tickSeconds"),
				"必须检出 Clock.tickSeconds()");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round7FactorySingleton", "FINAL_MUTABLE_UNSAFE_CONTAINER", "factoryCache"),
				"必须检出单跳静态工厂返回的 Guava 非线程安全可变容器");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round7FactorySingleton", "MUTABLE_INSTANCE_FIELD", "nonFinalTl"),
				"必须检出单例非 final ThreadLocal 字段");
		Assertions.assertTrue(hasRuleTarget(round7Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.cache.entity.Round7DoubleRelayNullEntity", "NULL_GET_MAPPER_CLASS", ""),
				"必须检出多步局部槽中转的恒 null getMapperClass()");

		// 第八轮合成字节码回归：<clinit>/static 工厂 slot 0 局部变量中转、final 数组/StringBuilder/Guava 容器、
		// InstantSource.system / StructuredTaskScope.open / CompletableFuture.orTimeout & completeOnTimeout
		Map<String, byte[]> round8Samples = new LinkedHashMap<>();
		round8Samples.put("cn/game/games/net/game/helper/Round8Slot0AndContainers",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round8Slot0AndContainers"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("STATIC_CACHE", ClassDesc.of("java.util.Map"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
					cb.withField("factoryCache", ClassDesc.of("java.util.Map"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("counters", ClassDesc.ofDescriptor("[I"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("buffer", ClassDesc.of("java.lang.StringBuilder"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("multiMap", ClassDesc.of("com.google.common.collect.HashMultimap"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withMethodBody("<clinit>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_STATIC, code -> {
						code.new_(ClassDesc.of("java.util.HashMap"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.astore(0);
						code.aload(0);
						code.putstatic(ClassDesc.of("cn.game.games.net.game.helper.Round8Slot0AndContainers"),
								"STATIC_CACHE", ClassDesc.of("java.util.Map"));
						code.return_();
					});
					cb.withMethodBody("createCache", MethodTypeDesc.ofDescriptor("()Ljava/util/Map;"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
								code.new_(ClassDesc.of("java.util.HashMap"));
								code.dup();
								code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
								code.astore(0);
								code.aload(0);
								code.areturn();
							});
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.aload(0);
						code.invokestatic(ClassDesc.of("cn.game.games.net.game.helper.Round8Slot0AndContainers"),
								"createCache", MethodTypeDesc.ofDescriptor("()Ljava/util/Map;"));
						code.putfield(ClassDesc.of("cn.game.games.net.game.helper.Round8Slot0AndContainers"),
								"factoryCache", ClassDesc.of("java.util.Map"));
						code.return_();
					});
				}));
		round8Samples.put("cn/game/games/net/game/module/sample/Round8BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round8BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.time.InstantSource"), "system",
								MethodTypeDesc.ofDescriptor("()Ljava/time/InstantSource;"));
						code.pop();
						code.invokestatic(ClassDesc.of("java.util.concurrent.StructuredTaskScope"), "open",
								MethodTypeDesc.ofDescriptor("()Ljava/util/concurrent/StructuredTaskScope;"));
						code.pop();
						code.aconst_null();
						code.lconst_1();
						code.aconst_null();
						code.invokevirtual(ClassDesc.of("java.util.concurrent.CompletableFuture"), "orTimeout",
								MethodTypeDesc.ofDescriptor("(JLjava/util/concurrent/TimeUnit;)Ljava/util/concurrent/CompletableFuture;"));
						code.pop();
						code.aconst_null();
						code.aconst_null();
						code.lconst_1();
						code.aconst_null();
						code.invokevirtual(ClassDesc.of("java.util.concurrent.CompletableFuture"), "completeOnTimeout",
								MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;JLjava/util/concurrent/TimeUnit;)Ljava/util/concurrent/CompletableFuture;"));
						code.pop();
						code.return_();
					});
				}));
		List<ArchViolation> round8Violations = ArchitectureBytecodeScanner.scanInMemory(round8Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round8Slot0AndContainers", "FINAL_MUTABLE_UNSAFE_CONTAINER", "STATIC_CACHE"),
				"必须检出 <clinit> 通过 slot 0 中转赋值的 static final 非线程安全容器");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round8Slot0AndContainers", "FINAL_MUTABLE_UNSAFE_CONTAINER", "factoryCache"),
				"必须检出 static 工厂方法通过 slot 0 中转返回的非线程安全容器");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round8Slot0AndContainers", "FINAL_MUTABLE_UNSAFE_CONTAINER", "counters"),
				"必须检出单例实例 final 数组字段");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round8Slot0AndContainers", "FINAL_MUTABLE_UNSAFE_CONTAINER", "buffer"),
				"必须检出单例 final StringBuilder 字段");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round8Slot0AndContainers", "FINAL_MUTABLE_UNSAFE_CONTAINER", "multiMap"),
				"必须检出单例 final HashMultimap 字段");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round8BadApis", "InstantSource", "system"),
				"必须检出 InstantSource.system()");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round8BadApis", "StructuredTaskScope", "open"),
				"必须检出 StructuredTaskScope.open()");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round8BadApis", "CompletableFuture", "orTimeout"),
				"必须检出 CompletableFuture.orTimeout()");
		Assertions.assertTrue(hasRuleTarget(round8Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.Round8BadApis", "CompletableFuture", "completeOnTimeout"),
				"必须检出 CompletableFuture.completeOnTimeout()");

		// 第九轮合成字节码回归：if/else 分支汇合（不漏报 HashMap、不误报 getMapperClass）、
		// 跨服子类继承带静态可变状态的父类、BasePlayerModule 非 private final 数组/Guava 容器
		Map<String, byte[]> round9Samples = new LinkedHashMap<>();
		round9Samples.put("cn/game/games/cache/base/DbEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.base.DbEntity"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
		round9Samples.put("cn/game/games/core/BasePlayerModule",
				CF.build(ClassDesc.of("cn.game.games.core.BasePlayerModule"), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT)));
		round9Samples.put("cn/game/games/net/game/helper/Round9BranchMergeSingleton",
				CF.build(ClassDesc.of("cn.game.games.net.game.helper.Round9BranchMergeSingleton"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.with(RuntimeVisibleAnnotationsAttribute.of(
							Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"), List.of())));
					cb.withField("cache", ClassDesc.of("java.util.Map"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("(Z)V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("java.lang.Object"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						java.lang.classfile.Label elseLabel = code.newLabel();
						java.lang.classfile.Label endLabel = code.newLabel();
						code.iload(1);
						code.ifeq(elseLabel);
						code.new_(ClassDesc.of("java.util.HashMap"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.astore(2);
						code.goto_(endLabel);
						code.labelBinding(elseLabel);
						code.new_(ClassDesc.of("java.util.concurrent.ConcurrentHashMap"));
						code.dup();
						code.invokespecial(ClassDesc.of("java.util.concurrent.ConcurrentHashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.astore(2);
						code.labelBinding(endLabel);
						code.aload(0);
						code.aload(2);
						code.putfield(ClassDesc.of("cn.game.games.net.game.helper.Round9BranchMergeSingleton"),
								"cache", ClassDesc.of("java.util.Map"));
						code.return_();
					});
				}));
		round9Samples.put("cn/game/games/cache/entity/Round9ConditionalNullEntity",
				CF.build(ClassDesc.of("cn.game.games.cache.entity.Round9ConditionalNullEntity"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withInterfaceSymbols(ClassDesc.of("cn.game.games.cache.base.DbEntity"));
					cb.withMethodBody("getMapperClass", MethodTypeDesc.ofDescriptor("()Ljava/lang/Class;"), ClassFile.ACC_PUBLIC, code -> {
						code.ldc(ClassDesc.of("cn.game.games.net.data.mapper.PlayerDataMapper"));
						code.astore(1);
						java.lang.classfile.Label skipNull = code.newLabel();
						code.aload(0);
						code.ifnonnull(skipNull);
						code.aconst_null();
						code.astore(1);
						code.labelBinding(skipNull);
						code.aload(1);
						code.areturn();
					});
				}));
		round9Samples.put("cn/game/games/net/cross/Round9StatefulParent",
				CF.build(ClassDesc.of("cn.game.games.net.cross.Round9StatefulParent"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("CACHE", ClassDesc.of("java.util.Map"),
							ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
				}));
		round9Samples.put("cn/game/games/net/cross/Round9SubDto",
				CF.build(ClassDesc.of("cn.game.games.net.cross.Round9SubDto"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.net.cross.Round9StatefulParent"));
				}));
		round9Samples.put("cn/game/games/net/game/module/sample/Round9CrossCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round9CrossCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("dto", ClassDesc.of("cn.game.games.net.cross.Round9SubDto"), ClassFile.ACC_PRIVATE);
				}));
		round9Samples.put("cn/game/games/net/game/module/sample/Round9ModuleWithFinalArray",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.Round9ModuleWithFinalArray"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withSuperclass(ClassDesc.of("cn.game.games.core.BasePlayerModule"));
					cb.withField("stages", ClassDesc.ofDescriptor("[I"), ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
					cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(ClassDesc.of("cn.game.games.core.BasePlayerModule"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
						code.return_();
					});
				}));
		List<ArchViolation> round9Violations = ArchitectureBytecodeScanner.scanInMemory(round9Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(round9Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.helper.Round9BranchMergeSingleton", "FINAL_MUTABLE_UNSAFE_CONTAINER", "cache"),
				"if/else 汇合分支中一侧为 HashMap 另一侧为 ConcurrentHashMap 时不得漏报");
		Assertions.assertFalse(hasRuleTarget(round9Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.cache.entity.Round9ConditionalNullEntity", "NULL_GET_MAPPER_CLASS", ""),
				"仅条件分支赋 null 的 getMapperClass 不得误报 NULL_GET_MAPPER_CLASS");
		Assertions.assertTrue(hasRuleTarget(round9Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.Round9CrossCaller", "Round9SubDto", ""),
				"继承自含可变静态状态父类的跨服 DTO 子类不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleTarget(round9Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.Round9ModuleWithFinalArray", "NON_PRIVATE_MODULE_FIELD", "stages"),
				"BasePlayerModule 子类非 private final 数组字段必须检出 NON_PRIVATE_MODULE_FIELD");

		// Round 10 回归：
		// (1) defaultDbMapperClass() 调用 .clone() 不得击穿 Fail-Safe 回退
		// (2) 多层嵌套 Static Holder（Outer$Inner$Holder）阻断 ARCH_CROSS_BOUNDARY
		// (3) 链式赋值与单跳字段别名检出、直线死变量槽复用不误报
		// (4) EnumMap/BitSet/SimpleDateFormat、@Service record、StrictMath.random() 与 parallelStream()
		Map<String, byte[]> r10Samples = new LinkedHashMap<>();
		String r10EntityName = "cn/game/games/cache/entity/Round10Entity";
		String r10ModCloneName = "cn/game/games/net/game/module/sample/Round10CloneMapperModule";
		String r10OuterName = "cn/game/games/net/cross/sample/Round10Outer";
		String r10InnerName = "cn/game/games/net/cross/sample/Round10Outer$Inner";
		String r10HolderName = "cn/game/games/net/cross/sample/Round10Outer$Inner$Holder";
		String r10CrossCallerName = "cn/game/games/net/game/handler/sample/Round10CrossCaller";
		String r10ChainSingleton = "cn/game/games/net/game/handler/sample/Round10ChainAndAliasHandler";
		String r10RecordName = "cn/game/games/net/cross/sample/Round10ServiceRecord";
		String r10RecordCaller = "cn/game/games/net/game/handler/sample/Round10RecordCaller";
		String r10ForbiddenName = "cn/game/games/net/game/handler/sample/Round10ForbiddenApiHandler";
		String r10UnsafeContainerName = "cn/game/games/net/game/handler/sample/Round10UnsafeTypesHandler";

		r10Samples.put(r10EntityName, CF.build(ClassDesc.ofInternalName(r10EntityName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withInterfaceSymbols(List.of(ClassDesc.ofInternalName("cn/game/games/cache/base/DbEntity")));
			cb.withMethodBody("getMapperClass", MethodTypeDesc.of(ClassDesc.of("java.lang.Class")), ClassFile.ACC_PUBLIC, code -> {
				code.ldc(ClassDesc.ofInternalName("cn/game/games/net/data/mapper/Round10Mapper"));
				code.areturn();
			});
		}));
		r10Samples.put(r10ModCloneName, CF.build(ClassDesc.ofInternalName(r10ModCloneName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(ClassDesc.ofInternalName("cn/game/games/core/BasePlayerModule"));
			cb.withField("MAPPERS", ClassDesc.ofDescriptor("[Ljava/lang/Class;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
			cb.withField("entity", ClassDesc.ofInternalName(r10EntityName), ClassFile.ACC_PRIVATE);
			cb.withMethodBody("defaultDbMapperClass", MethodTypeDesc.of(ClassDesc.ofDescriptor("[Ljava/lang/Class;")), ClassFile.ACC_PUBLIC, code -> {
				code.getstatic(ClassDesc.ofInternalName(r10ModCloneName), "MAPPERS", ClassDesc.ofDescriptor("[Ljava/lang/Class;"));
				code.invokevirtual(ClassDesc.ofDescriptor("[Ljava/lang/Class;"), "clone", MethodTypeDesc.of(ClassDesc.of("java.lang.Object")));
				code.checkcast(ClassDesc.ofDescriptor("[Ljava/lang/Class;"));
				code.areturn();
			});
		}));
		r10Samples.put(r10OuterName, CF.build(ClassDesc.ofInternalName(r10OuterName), cb -> cb.withFlags(ClassFile.ACC_PUBLIC)));
		r10Samples.put(r10InnerName, CF.build(ClassDesc.ofInternalName(r10InnerName), cb -> cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC)));
		r10Samples.put(r10HolderName, CF.build(ClassDesc.ofInternalName(r10HolderName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC);
			cb.withField("INSTANCE", ClassDesc.ofInternalName(r10OuterName), ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r10Samples.put(r10CrossCallerName, CF.build(ClassDesc.ofInternalName(r10CrossCallerName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withField("ref", ClassDesc.ofInternalName(r10OuterName), ClassFile.ACC_PRIVATE);
		}));
		r10Samples.put(r10ChainSingleton, CF.build(ClassDesc.ofInternalName(r10ChainSingleton), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(ClassDesc.ofInternalName("cn/game/core/net/socket/handler/BaseHandler"));
			cb.withField("a", ClassDesc.ofDescriptor("Ljava/util/Map;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("b", ClassDesc.ofDescriptor("Ljava/util/Map;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("aliasCopy", ClassDesc.ofDescriptor("Ljava/util/Map;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("reusedSafe", ClassDesc.ofDescriptor("Ljava/util/Map;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0);
				code.invokespecial(ClassDesc.ofInternalName("cn/game/core/net/socket/handler/BaseHandler"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
				// this.a = this.b = new HashMap<>()
				code.aload(0);
				code.aload(0);
				code.new_(ClassDesc.of("java.util.HashMap"));
				code.dup();
				code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
				code.dup_x1();
				code.putfield(ClassDesc.ofInternalName(r10ChainSingleton), "b", ClassDesc.ofDescriptor("Ljava/util/Map;"));
				code.putfield(ClassDesc.ofInternalName(r10ChainSingleton), "a", ClassDesc.ofDescriptor("Ljava/util/Map;"));
				// this.aliasCopy = this.b
				code.aload(0);
				code.aload(0);
				code.getfield(ClassDesc.ofInternalName(r10ChainSingleton), "b", ClassDesc.ofDescriptor("Ljava/util/Map;"));
				code.putfield(ClassDesc.ofInternalName(r10ChainSingleton), "aliasCopy", ClassDesc.ofDescriptor("Ljava/util/Map;"));
				// 直线死变量槽复用：slot 1 先存 HashMap，后覆盖为 ConcurrentHashMap，再赋给 reusedSafe（不得误报）
				code.new_(ClassDesc.of("java.util.HashMap"));
				code.dup();
				code.invokespecial(ClassDesc.of("java.util.HashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
				code.astore(1);
				code.new_(ClassDesc.of("java.util.concurrent.ConcurrentHashMap"));
				code.dup();
				code.invokespecial(ClassDesc.of("java.util.concurrent.ConcurrentHashMap"), "<init>", MethodTypeDesc.ofDescriptor("()V"));
				code.astore(1);
				code.aload(0);
				code.aload(1);
				code.putfield(ClassDesc.ofInternalName(r10ChainSingleton), "reusedSafe", ClassDesc.ofDescriptor("Ljava/util/Map;"));
				code.return_();
			});
		}));
		r10Samples.put(r10RecordName, CF.build(ClassDesc.ofInternalName(r10RecordName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
			cb.withSuperclass(ClassDesc.of("java.lang.Record"));
			cb.with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
					java.lang.classfile.Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"))));
		}));
		r10Samples.put(r10RecordCaller, CF.build(ClassDesc.ofInternalName(r10RecordCaller), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withField("svc", ClassDesc.ofInternalName(r10RecordName), ClassFile.ACC_PRIVATE);
		}));
		r10Samples.put(r10UnsafeContainerName, CF.build(ClassDesc.ofInternalName(r10UnsafeContainerName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(ClassDesc.ofInternalName("cn/game/core/net/socket/handler/BaseHandler"));
			cb.withField("enums", ClassDesc.ofDescriptor("Ljava/util/EnumMap;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("bits", ClassDesc.ofDescriptor("Ljava/util/BitSet;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("sdf", ClassDesc.ofDescriptor("Ljava/text/SimpleDateFormat;"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
		}));
		r10Samples.put(r10ForbiddenName, CF.build(ClassDesc.ofInternalName(r10ForbiddenName), cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withMethodBody("badCalls", MethodTypeDesc.ofDescriptor("(Ljava/util/Collection;)V"), ClassFile.ACC_PUBLIC, code -> {
				code.invokestatic(ClassDesc.of("java.lang.StrictMath"), "random", MethodTypeDesc.ofDescriptor("()D"));
				code.pop2();
				code.aload(1);
				code.invokeinterface(ClassDesc.of("java.util.Collection"), "parallelStream", MethodTypeDesc.ofDescriptor("()Ljava/util/stream/Stream;"));
				code.pop();
				code.return_();
			});
		}));
		List<ArchViolation> r10Violations = ArchitectureBytecodeScanner.scanInMemory(r10Samples, Map.of());
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.Round10CloneMapperModule", "entity", "Round10Entity"),
				"defaultDbMapperClass().clone() 不得击穿 ARCH_PERSISTENCE_WIRING Fail-Safe 回退");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.handler.sample.Round10CrossCaller", "Round10Outer", ""),
				"多层嵌套 Outer$Inner$Holder 必须被 ARCH_CROSS_BOUNDARY 检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10ChainAndAliasHandler", "a:Ljava/util/Map;", ""),
				"链式赋值 this.a = this.b = new HashMap<>() 必须检出字段 a");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10ChainAndAliasHandler", "aliasCopy:Ljava/util/Map;", ""),
				"单跳字段别名 this.aliasCopy = this.b 必须检出");
		Assertions.assertFalse(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10ChainAndAliasHandler", "reusedSafe:Ljava/util/Map;", ""),
				"同基本块死变量槽覆盖为 ConcurrentHashMap 后不得误报");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.handler.sample.Round10RecordCaller", "Round10ServiceRecord", ""),
				"携带 @Service 注解的跨服 Record 必须被 ARCH_CROSS_BOUNDARY 检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10UnsafeTypesHandler", "enums:Ljava/util/EnumMap;", ""),
				"单例 final EnumMap 必须被检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10UnsafeTypesHandler", "bits:Ljava/util/BitSet;", ""),
				"单例 final BitSet 必须被检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round10UnsafeTypesHandler", "sdf:Ljava/text/SimpleDateFormat;", ""),
				"单例 final SimpleDateFormat 必须被检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.sample.Round10ForbiddenApiHandler", "StrictMath.random", ""),
				"StrictMath.random() 必须被 ARCH_FORBIDDEN_API 检出");
		Assertions.assertTrue(hasRuleTarget(r10Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.handler.sample.Round10ForbiddenApiHandler", "parallelStream", ""),
				"Collection.parallelStream() 必须被 ARCH_FORBIDDEN_API 检出");

		// FrozenBaselineStore 严格校验：缺失 approvedExempts / 重复键 / 未知字段 / 非法 maxAllowedCount / 未知规则 / 占位词理由 / INVALID_EXEMPT: 禁冻结 / memberSignature 禁通配符
		List<String> invalidBaselines = List.of(
				"{\"schemaVersion\":\"1.0\",\"entries\":[]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\",\"ownerClass\":\"cn.A\",\"memberSignature\":\"m*()V\",\"targetSymbol\":\"t\",\"maxAllowedCount\":1,\"reason\":\"must reject wildcard member\"}],\"approvedExempts\":[]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\",\"ownerClass\":\"cn.A\",\"memberSignature\":\"m()V\",\"targetSymbol\":\"INVALID_EXEMPT:unregistered\",\"maxAllowedCount\":1,\"reason\":\"must reject invalid exempt\"}],\"approvedExempts\":[]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\",\"ownerClass\":\"cn.A\",\"memberSignature\":\"m()V\",\"targetSymbol\":\"t\",\"maxAllowedCount\":1,\"maxAllowedCount\":2,\"reason\":\"dup key\"}],\"approvedExempts\":[]}",
				"{\"schemaVersion\":\"1.0\",\"unknownField\":123,\"entries\":[],\"approvedExempts\":[]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\",\"ownerClass\":\"cn.A\",\"memberSignature\":\"m()V\",\"targetSymbol\":\"t\",\"maxAllowedCount\":0,\"reason\":\"zero count\"}],\"approvedExempts\":[]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"cn.A\",\"memberSignature\":\"<class>\",\"rules\":[\"NO_SUCH_RULE\"],\"reason\":\"valid long enough technical reason\"}]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"cn.A\",\"memberSignature\":\"<class>\",\"rules\":[\"ARCH_FORBIDDEN_API\"],\"reason\":\"skip\"}]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"cn.A\",\"memberSignature\":\"<class>\",\"rules\":[\"ARCH_FORBIDDEN_API\"],\"reason\":\"skip skip skip\"}]}",
				"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"cn.A\",\"memberSignature\":\"<class>\",\"rules\":[\"ARCH_FORBIDDEN_API\"],\"reason\":\"0000000000\"}]}");
		for (String json : invalidBaselines) {
			Path tmpJson = null;
			try {
				tmpJson = Files.createTempFile("invalid-baseline-", ".json");
				Files.writeString(tmpJson, json, StandardCharsets.UTF_8);
				Path target = tmpJson;
				Assertions.assertThrows(IllegalStateException.class, () -> FrozenBaselineStore.load(target),
						"非法基线 JSON 必须 Fail-Closed: " + json);
			} catch (java.io.IOException e) {
				Assertions.fail("写入非法基线样本失败: " + e.getMessage());
			} finally {
				if (tmpJson != null) {
					try {
						Files.deleteIfExists(tmpJson);
					} catch (java.io.IOException e) {
						log.warn("清理非法基线样本失败 path={}", tmpJson, e);
					}
				}
			}
		}
	}

	@Test
	void testRound11And12ScannerRegressions() {
		Map<String, byte[]> classes = new LinkedHashMap<>();
		ClassDesc handlerBase = ClassDesc.of("cn.game.core.net.socket.handler.BaseHandler");
		ClassDesc mapDesc = ClassDesc.of("java.util.Map");
		ClassDesc navMapDesc = ClassDesc.of("java.util.NavigableMap");
		ClassDesc multimapDesc = ClassDesc.of("com.google.common.collect.Multimap");
		ClassDesc hashMapDesc = ClassDesc.of("java.util.HashMap");
		ClassDesc concMapDesc = ClassDesc.of("java.util.concurrent.ConcurrentHashMap");
		ClassDesc intArrDesc = ClassDesc.ofDescriptor("[I");
		ClassDesc stringBufDesc = ClassDesc.of("java.lang.StringBuffer");
		ClassDesc enumMapDesc = ClassDesc.of("java.util.EnumMap");
		ClassDesc objectDesc = ClassDesc.of("java.lang.Object");
		ClassDesc classDesc = ClassDesc.of("java.lang.Class");
		ClassDesc dbEntityDesc = ClassDesc.of("cn.game.games.cache.base.DbEntity");
		ClassDesc baseModuleDesc = ClassDesc.of("cn.game.games.core.BasePlayerModule");

		// 1) static final 数组、StringBuffer、NavigableMap/Multimap 接口容器字段
		ClassDesc r12Handler = ClassDesc.of("cn.game.games.net.game.handler.sample.Round12StaticHandler");
		classes.put("cn/game/games/net/game/handler/sample/Round12StaticHandler", CF.build(r12Handler, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(handlerBase);
			cb.withField("ARR_CACHE", intArrDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
			cb.withField("BUF", stringBufDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("NAV_MAP", navMapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("GUAVA_MM", multimapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("TERNARY_MAP", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("EH_MAP", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("DEAD_SLOT_SAFE", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("<clinit>", MethodTypeDesc.of(ConstantDescs.CD_void),
					ClassFile.ACC_STATIC, code -> {
						code.bipush(4);
						code.newarray(java.lang.classfile.TypeKind.INT);
						code.putstatic(r12Handler, "ARR_CACHE", intArrDesc);
						code.return_();
					});
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean),
					ClassFile.ACC_PUBLIC, code -> {
						code.aload(0);
						code.invokespecial(handlerBase, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.aload(0);
						code.new_(stringBufDesc).dup().invokespecial(stringBufDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.putfield(r12Handler, "BUF", stringBufDesc);
						code.aload(0);
						code.new_(ClassDesc.of("java.util.TreeMap")).dup().invokespecial(ClassDesc.of("java.util.TreeMap"), "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.putfield(r12Handler, "NAV_MAP", navMapDesc);
						code.aload(0);
						code.invokestatic(ClassDesc.of("com.google.common.collect.HashMultimap"), "create",
								MethodTypeDesc.of(ClassDesc.of("com.google.common.collect.HashMultimap")));
						code.putfield(r12Handler, "GUAVA_MM", multimapDesc);
						// 三元表达式：flag ? new HashMap<>() : Map.of()
						java.lang.classfile.Label tFalse = code.newLabel();
						java.lang.classfile.Label tMerge = code.newLabel();
						code.aload(0);
						code.iload(1);
						code.ifeq(tFalse);
						code.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.goto_(tMerge);
						code.labelBinding(tFalse);
						code.invokestatic(mapDesc, "of", MethodTypeDesc.of(mapDesc));
						code.labelBinding(tMerge);
						code.putfield(r12Handler, "TERNARY_MAP", mapDesc);
						// try/catch 边界：try 前为 HashMap，try 内为 ConcurrentHashMap，抛异常进入 catch 使用 m
						java.lang.classfile.Label lTryStart = code.newLabel();
						java.lang.classfile.Label lTryEnd = code.newLabel();
						java.lang.classfile.Label lCatch = code.newLabel();
						java.lang.classfile.Label lAfterEh = code.newLabel();
						code.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.astore(2);
						code.labelBinding(lTryStart);
						code.new_(concMapDesc).dup().invokespecial(concMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.astore(2);
						code.new_(ClassDesc.of("java.lang.RuntimeException")).dup()
								.invokespecial(ClassDesc.of("java.lang.RuntimeException"), "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.athrow();
						code.labelBinding(lTryEnd);
						code.labelBinding(lCatch);
						code.astore(3);
						code.aload(0);
						code.aload(2);
						code.putfield(r12Handler, "EH_MAP", mapDesc);
						code.labelBinding(lAfterEh);
						code.exceptionCatch(lTryStart, lTryEnd, lCatch, ClassDesc.of("java.lang.Exception"));
						// 死槽复用：先用 slot 4 存 ConcurrentHashMap 并赋值，后复用 slot 4 存临时 HashMap 不应误报
						code.new_(concMapDesc).dup().invokespecial(concMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.astore(4);
						code.aload(0);
						code.aload(4);
						code.putfield(r12Handler, "DEAD_SLOT_SAFE", mapDesc);
						code.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						code.astore(4);
						code.return_();
					});
		}));

		// 2) 匿名 HashMap 子类绕过测试
		ClassDesc anonSub = ClassDesc.of("cn.game.games.net.game.handler.sample.Round12AnonHandler$1");
		ClassDesc anonOwner = ClassDesc.of("cn.game.games.net.game.handler.sample.Round12AnonHandler");
		classes.put("cn/game/games/net/game/handler/sample/Round12AnonHandler$1", CF.build(anonSub, cb -> {
			cb.withFlags(ClassFile.ACC_FINAL);
			cb.withSuperclass(hashMapDesc);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0);
				code.invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.return_();
			});
		}));
		classes.put("cn/game/games/net/game/handler/sample/Round12AnonHandler", CF.build(anonOwner, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(handlerBase);
			cb.withField("ANON_MAP", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0);
				code.invokespecial(handlerBase, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.aload(0);
				code.new_(anonSub).dup().invokespecial(anonSub, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.putfield(anonOwner, "ANON_MAP", mapDesc);
				code.return_();
			});
		}));

		// 3) 跨服接口含 static final EnumMap 不可绕过 ARCH_CROSS_BOUNDARY
		ClassDesc badCrossIf = ClassDesc.of("cn.game.games.net.cross.sample.BadCrossMutableInterface");
		classes.put("cn/game/games/net/cross/sample/BadCrossMutableInterface", CF.build(badCrossIf, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
			cb.withField("CACHE", enumMapDesc, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		ClassDesc crossCaller = ClassDesc.of("cn.game.games.net.game.module.sample.CrossIfCaller");
		classes.put("cn/game/games/net/game/module/sample/CrossIfCaller", CF.build(crossCaller, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("ref", badCrossIf, ClassFile.ACC_PRIVATE);
		}));

		// 4) 仅抛异常的 getMapperClass() 必须被 ARCH_PERSISTENCE_WIRING 拦截
		ClassDesc throwEntity = ClassDesc.of("cn.game.games.cache.entity.ThrowOnlyMapperEntity");
		classes.put("cn/game/games/cache/entity/ThrowOnlyMapperEntity", CF.build(throwEntity, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withInterfaceSymbols(dbEntityDesc);
			cb.withMethodBody("getMapperClass", MethodTypeDesc.of(classDesc), ClassFile.ACC_PUBLIC, code -> {
				code.new_(ClassDesc.of("java.lang.UnsupportedOperationException")).dup()
						.invokespecial(ClassDesc.of("java.lang.UnsupportedOperationException"), "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.athrow();
			});
		}));

		// 5) @JsonIgnore(false) 不得豁免独立表字段隔离
		ClassDesc validEntity = ClassDesc.of("cn.game.games.cache.entity.ValidJsonIgnoreTestEntity");
		ClassDesc validMapper = ClassDesc.of("cn.game.games.cache.mapper.ValidSampleMapper");
		classes.put("cn/game/games/cache/entity/ValidJsonIgnoreTestEntity", CF.build(validEntity, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withInterfaceSymbols(dbEntityDesc);
			cb.withMethodBody("getMapperClass", MethodTypeDesc.of(classDesc), ClassFile.ACC_PUBLIC, code -> {
				code.ldc(validMapper);
				code.areturn();
			});
		}));
		ClassDesc badJsonIgnoreMod = ClassDesc.of("cn.game.games.net.game.module.sample.BadJsonIgnoreFalseModule");
		classes.put("cn/game/games/net/game/module/sample/BadJsonIgnoreFalseModule", CF.build(badJsonIgnoreMod, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(baseModuleDesc);
			cb.withField("entity", validEntity, fb -> {
				fb.withFlags(ClassFile.ACC_PRIVATE);
				fb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(
						ClassDesc.of("com.fasterxml.jackson.annotation.JsonIgnore"),
						AnnotationElement.ofBoolean("value", false))));
			});
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0);
				code.invokespecial(baseModuleDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.return_();
			});
			cb.withMethodBody("alwaysStoreDataInStandaloneTable", MethodTypeDesc.of(ConstantDescs.CD_boolean), ClassFile.ACC_PUBLIC, code -> {
				code.iconst_1();
				code.ireturn();
			});
		}));

		List<ArchViolation> violations = ArchitectureBytecodeScanner.scanInMemory(classes, Collections.emptyMap());
		String cls1 = "cn.game.games.net.game.handler.sample.Round12StaticHandler";
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "ARR_CACHE", ""),
				"static final 数组字段必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "BUF", ""),
				"final StringBuffer 字段必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "NAV_MAP", ""),
				"final NavigableMap 赋 TreeMap 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "GUAVA_MM", ""),
				"final Multimap 赋 HashMultimap.create 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "TERNARY_MAP", ""),
				"三元表达式 flag ? new HashMap<>() : Map.of() 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "EH_MAP", ""),
				"try/catch 异常处理器路径上的 HashMap 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertFalse(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON, cls1, "DEAD_SLOT_SAFE", ""),
				"赋值后死变量槽复用为 HashMap 不得误报 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.Round12AnonHandler", "ANON_MAP", ""),
				"匿名 HashMap 子类必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.CrossIfCaller", "BadCrossMutableInterface", ""),
				"跨服接口含 static final EnumMap 必须被 ARCH_CROSS_BOUNDARY 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.cache.entity.ThrowOnlyMapperEntity", "NULL_GET_MAPPER_CLASS", ""),
				"仅抛异常的 getMapperClass() 必须被 ARCH_PERSISTENCE_WIRING 检出");
		Assertions.assertTrue(hasRuleTarget(violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.BadJsonIgnoreFalseModule", "ValidJsonIgnoreTestEntity", ""),
				"@JsonIgnore(false) 不得豁免独立表字段隔离检查");

		// Round 13 回归：
		// 1) 三元式 alwaysStoreDataInStandaloneTable() 不得被误判恒返 false 而跳过独立表隔离
		// 2) 三元式 getMapperClass() (flag ? RealMapper : null) 不得误报 NULL_GET_MAPPER_CLASS
		// 3) 多分支 getMapperClass() (flag ? FooMapper : BarMapper) 必须触发全量 Fail-Safe
		// 4) this.a = local = new HashMap<>() 与汇合标签后 CHECKCAST 必须被 ARCH_STATELESS_SINGLETON 检出
		// 5) 非 final protected ThreadLocal 必须被 ARCH_PERSISTENCE_WIRING 检出
		// 6) 方法级 ARCH_CROSS_BOUNDARY 豁免必须精确放行标注方法且不放行同类未标注方法
		Map<String, byte[]> r13 = new LinkedHashMap<>();
		ClassDesc fooMapper = ClassDesc.of("cn.game.games.cache.mapper.R13FooMapper");
		ClassDesc barMapper = ClassDesc.of("cn.game.games.cache.mapper.R13BarMapper");
		ClassDesc condNullEntity = ClassDesc.of("cn.game.games.cache.entity.R13CondNullEntity");
		ClassDesc dualMapperEntity = ClassDesc.of("cn.game.games.cache.entity.R13DualMapperEntity");
		ClassDesc condStandaloneMod = ClassDesc.of("cn.game.games.net.game.module.sample.R13CondStandaloneModule");
		ClassDesc r13Singleton = ClassDesc.of("cn.game.games.net.game.handler.sample.R13SingletonHandler");
		ClassDesc r13MemberExempt = ClassDesc.of("cn.game.games.net.game.module.sample.R13MemberExempt");
		ClassDesc r13TlMod = ClassDesc.of("cn.game.games.net.game.module.sample.R13NonFinalTlModule");

		r13.put("cn/game/games/cache/entity/R13CondNullEntity", CF.build(condNullEntity, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withInterfaceSymbols(dbEntityDesc);
			cb.withMethodBody("getMapperClass", MethodTypeDesc.of(classDesc), ClassFile.ACC_PUBLIC, code -> {
				java.lang.classfile.Label lNull = code.newLabel();
				java.lang.classfile.Label lRet = code.newLabel();
				code.aload(0);
				code.ifnull(lNull);
				code.ldc(fooMapper);
				code.goto_(lRet);
				code.labelBinding(lNull);
				code.aconst_null();
				code.labelBinding(lRet);
				code.areturn();
			});
		}));
		r13.put("cn/game/games/cache/entity/R13DualMapperEntity", CF.build(dualMapperEntity, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withInterfaceSymbols(dbEntityDesc);
			cb.withMethodBody("getMapperClass", MethodTypeDesc.of(classDesc), ClassFile.ACC_PUBLIC, code -> {
				java.lang.classfile.Label lBar = code.newLabel();
				java.lang.classfile.Label lRet = code.newLabel();
				code.aload(0);
				code.ifnull(lBar);
				code.ldc(fooMapper);
				code.goto_(lRet);
				code.labelBinding(lBar);
				code.ldc(barMapper);
				code.labelBinding(lRet);
				code.areturn();
			});
		}));
		r13.put("cn/game/games/net/game/module/sample/R13CondStandaloneModule", CF.build(condStandaloneMod, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(baseModuleDesc);
			cb.withField("entity", dualMapperEntity, ClassFile.ACC_PRIVATE);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(baseModuleDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_();
			});
			cb.withMethodBody("alwaysStoreDataInStandaloneTable", MethodTypeDesc.of(ConstantDescs.CD_boolean), ClassFile.ACC_PUBLIC, code -> {
				java.lang.classfile.Label lFalse = code.newLabel();
				java.lang.classfile.Label lRet = code.newLabel();
				code.aload(0).ifnull(lFalse).iconst_1().goto_(lRet).labelBinding(lFalse).iconst_0().labelBinding(lRet).ireturn();
			});
		}));
		r13.put("cn/game/games/net/game/handler/sample/R13SingletonHandler", CF.build(r13Singleton, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(handlerBase);
			cb.withField("CHAIN_LOCAL", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("CAST_MERGE", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(handlerBase, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				// this.CHAIN_LOCAL = local = new HashMap<>()
				code.aload(0);
				code.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.dup().astore(2);
				code.putfield(r13Singleton, "CHAIN_LOCAL", mapDesc);
				// 汇合标签后跟 CHECKCAST
				java.lang.classfile.Label lSafe = code.newLabel();
				java.lang.classfile.Label lMerge = code.newLabel();
				code.aload(0).iload(1).ifeq(lSafe);
				code.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.goto_(lMerge);
				code.labelBinding(lSafe);
				code.invokestatic(mapDesc, "of", MethodTypeDesc.of(mapDesc));
				code.labelBinding(lMerge);
				code.checkcast(mapDesc);
				code.putfield(r13Singleton, "CAST_MERGE", mapDesc);
				code.return_();
			});
		}));
		r13.put("cn/game/games/net/game/module/sample/R13NonFinalTlModule", CF.build(r13TlMod, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(baseModuleDesc);
			cb.withField("tl", ClassDesc.of("java.lang.ThreadLocal"), ClassFile.ACC_PROTECTED);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(baseModuleDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_();
			});
		}));
		ClassDesc r13CrossMgr = ClassDesc.of("cn.game.games.net.cross.sample.R13CrossSingletonManager");
		r13.put("cn/game/games/net/cross/sample/R13CrossSingletonManager", CF.build(r13CrossMgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r13CrossMgr), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
					code -> code.aconst_null().areturn());
		}));
		r13.put("cn/game/games/net/game/module/sample/R13MemberExempt", CF.build(r13MemberExempt, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethod("bad", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, mb -> {
				mb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(
						ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"),
						AnnotationElement.ofArray("rules", AnnotationValue.ofString("ARCH_CROSS_BOUNDARY")),
						AnnotationElement.ofString("reason", "测试方法级声明跨服边界豁免应精确放行标注方法"))));
				mb.withCode(code -> code.invokestatic(r13CrossMgr, "getInstance", MethodTypeDesc.of(r13CrossMgr)).pop().return_());
			});
			cb.withMethod("bad2", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, mb -> {
				mb.withCode(code -> code.invokestatic(r13CrossMgr, "getInstance", MethodTypeDesc.of(r13CrossMgr)).pop().return_());
			});
		}));

		List<ArchViolation> r13Violations = ArchitectureBytecodeScanner.scanInMemory(r13,
				Map.of("cn.game.games.net.game.module.sample.R13MemberExempt|bad()V", Set.of("ARCH_CROSS_BOUNDARY")));
		Assertions.assertFalse(hasRuleTarget(r13Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.cache.entity.R13CondNullEntity", "NULL_GET_MAPPER_CLASS", ""),
				"三元式 getMapperClass (flag ? FooMapper : null) 不得误报 NULL_GET_MAPPER_CLASS");
		Assertions.assertTrue(hasRuleTarget(r13Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.R13CondStandaloneModule", "R13DualMapperEntity", ""),
				"条件式 alwaysStoreDataInStandaloneTable() 与多分支 getMapperClass() 必须触发独立表字段隔离检查");
		Assertions.assertTrue(hasRuleTarget(r13Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.R13SingletonHandler", "CHAIN_LOCAL", ""),
				"this.a = local = new HashMap<>() 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(r13Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.handler.sample.R13SingletonHandler", "CAST_MERGE", ""),
				"汇合标签后跟 CHECKCAST 必须被 ARCH_STATELESS_SINGLETON 检出");
		Assertions.assertTrue(hasRuleTarget(r13Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.R13NonFinalTlModule", "NON_PRIVATE_MODULE_FIELD", "tl"),
				"非 final protected ThreadLocal 必须被 ARCH_PERSISTENCE_WIRING 检出");
		// 方法级 ARCH_CROSS_BOUNDARY 豁免：不得产生任何 INVALID_EXEMPT，仅放行 bad()V，未标注的 bad2()V 仍必须拦截
		Assertions.assertFalse(hasRuleTarget(r13Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R13MemberExempt", "INVALID_EXEMPT", ""),
				"合法成员级 ARCH_CROSS_BOUNDARY 豁免不得产生任何 INVALID_EXEMPT");
		Assertions.assertFalse(hasRuleMemberTarget(r13Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R13MemberExempt", "bad()V", "R13CrossSingletonManager"),
				"标注合法成员级豁免的 bad()V 必须放行 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r13Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R13MemberExempt", "bad2()V", "R13CrossSingletonManager"),
				"同一类未标注豁免的 bad2()V 仍必须被 ARCH_CROSS_BOUNDARY 拦截");
		// Round 14 #2: 抽象父类可变字段必须按声明父类去重检出（不在子类重复报告）
		Map<String, byte[]> r14Parent = new LinkedHashMap<>();
		ClassDesc absMgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R14AbstractManager");
		ClassDesc subMgr1 = ClassDesc.of("cn.game.games.net.game.manager.sample.R14FirstSubManager");
		ClassDesc subMgr2 = ClassDesc.of("cn.game.games.net.game.manager.sample.R14SecondSubManager");
		r14Parent.put("cn/game/games/net/game/manager/sample/R14AbstractManager", CF.build(absMgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
			cb.withSuperclass(objectDesc);
			cb.withField("sharedState", mapDesc, ClassFile.ACC_PROTECTED);
		}));
		r14Parent.put("cn/game/games/net/game/manager/sample/R14FirstSubManager", CF.build(subMgr1, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(absMgr);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(subMgr1), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
		}));
		r14Parent.put("cn/game/games/net/game/manager/sample/R14SecondSubManager", CF.build(subMgr2, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(absMgr);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(subMgr2), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
		}));
		List<ArchViolation> r14ParentViolations = ArchitectureBytecodeScanner.scanInMemory(r14Parent, Map.of());
		long parentCount = r14ParentViolations.stream()
				.filter(v -> v.ruleId() == GuardRuleId.ARCH_STATELESS_SINGLETON
						&& v.ownerClass().equals("cn.game.games.net.game.manager.sample.R14AbstractManager")
						&& v.memberSignature().startsWith("sharedState:"))
				.count();
		Assertions.assertEquals(1, parentCount, "抽象父类可变字段必须被检出且按声明父类去重仅报 1 次");
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> ArchitectureBytecodeScanner.main(new String[] { "--export=target/tmp.json", "--allow-expnd" }),
				"未知 CLI 参数必须 Fail-Closed 抛出 IllegalArgumentException");

		// Round 15: P1-4 子类类级豁免不短路未豁免抽象父类；P1-5 Stream.parallel() 与 RandomGeneratorFactory.all()；
		// P2-8a Properties/Vector/Stack/HashMultiset；P2-8b 跨服父接口可变静态字段
		Map<String, byte[]> r15Samples = new LinkedHashMap<>();
		ClassDesc r15AbsMgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R15AbstractManager");
		ClassDesc r15ExemptSub = ClassDesc.of("cn.game.games.net.game.manager.sample.R15ExemptSubManager");
		r15Samples.put("cn/game/games/net/game/manager/sample/R15AbstractManager", CF.build(r15AbsMgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT);
			cb.withField("parentMutable", ClassDesc.ofDescriptor("I"), ClassFile.ACC_PRIVATE);
		}));
		r15Samples.put("cn/game/games/net/game/manager/sample/R15ExemptSubManager", CF.build(r15ExemptSub, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(r15AbsMgr);
			cb.withField("subMutable", ClassDesc.ofDescriptor("I"), ClassFile.ACC_PRIVATE);
			cb.with(RuntimeVisibleAnnotationsAttribute.of(
					Annotation.of(ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"), List.of(
							AnnotationElement.ofArray("rules", AnnotationValue.ofString("ARCH_STATELESS_SINGLETON")),
							AnnotationElement.ofString("reason", "回归验证合法类级豁免仅豁免子类自身字段")))));
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r15ExemptSub), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
					code -> code.aconst_null().areturn());
		}));
		r15Samples.put("cn/game/games/net/game/module/sample/R15BadApis",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.R15BadApis"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withMethodBody("bad", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC, code -> {
						code.invokestatic(ClassDesc.of("java.util.random.RandomGeneratorFactory"), "all",
								MethodTypeDesc.ofDescriptor("()Ljava/util/stream/Stream;"));
						code.invokeinterface(ClassDesc.of("java.util.stream.Stream"), "parallel",
								MethodTypeDesc.ofDescriptor("()Ljava/util/stream/Stream;"));
						code.pop();
						code.return_();
					});
				}));
		r15Samples.put("cn/game/games/net/game/manager/sample/R15BadContainersManager",
				CF.build(ClassDesc.of("cn.game.games.net.game.manager.sample.R15BadContainersManager"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("props", ClassDesc.of("java.util.Properties"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("vec", ClassDesc.of("java.util.Vector"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("stk", ClassDesc.of("java.util.Stack"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("ms", ClassDesc.of("com.google.common.collect.HashMultiset"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withMethodBody("getInstance",
							MethodTypeDesc.of(ClassDesc.of("cn.game.games.net.game.manager.sample.R15BadContainersManager")),
							ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
				}));
		ClassDesc r15SuperIface = ClassDesc.of("cn.game.games.net.cross.R15MutableSuperIface");
		ClassDesc r15SubIface = ClassDesc.of("cn.game.games.net.cross.R15SubIface");
		r15Samples.put("cn/game/games/net/cross/R15MutableSuperIface", CF.build(r15SuperIface, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
			cb.withField("SHARED_ARR", ClassDesc.ofDescriptor("[Ljava/lang/String;"),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r15Samples.put("cn/game/games/net/cross/R15SubIface", CF.build(r15SubIface, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
			cb.withInterfaceSymbols(r15SuperIface);
		}));
		r15Samples.put("cn/game/games/net/game/module/sample/R15CrossIfaceCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.R15CrossIfaceCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("ref", r15SubIface, ClassFile.ACC_PRIVATE);
				}));
		Map<String, Set<String>> r15Approved = Map.of(
				"cn.game.games.net.game.manager.sample.R15ExemptSubManager|<class>", Set.of("ARCH_STATELESS_SINGLETON"));
		List<ArchViolation> r15Violations = ArchitectureBytecodeScanner.scanInMemory(r15Samples, r15Approved);
		Assertions.assertFalse(hasRuleTarget(r15Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.manager.sample.R15ExemptSubManager", "INVALID_EXEMPT", ""),
				"R15ExemptSubManager 豁免注解必须合法生效，不得因 INVALID_EXEMPT 空转通过");
		Assertions.assertFalse(hasRuleTarget(r15Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R15ExemptSubManager", "subMutable", ""),
				"合法类级豁免必须放行子类自身声明的 subMutable 字段");
		Assertions.assertTrue(hasRuleTarget(r15Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R15AbstractManager", "parentMutable", ""),
				"子类类级豁免不得短路未豁免抽象父类的可变字段检查");
		Assertions.assertTrue(hasRuleTarget(r15Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R15BadApis", "RandomGeneratorFactory", "all"),
				"必须拦截 RandomGeneratorFactory.all()");
		Assertions.assertTrue(hasRuleTarget(r15Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R15BadApis", "Stream", "parallel"),
				"必须拦截 Stream.parallel()");
		for (String fieldName : List.of("props", "vec", "stk", "ms")) {
			Assertions.assertTrue(hasRuleTarget(r15Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					"cn.game.games.net.game.manager.sample.R15BadContainersManager", fieldName, ""),
					"必须拦截单例上的非线程安全容器字段: " + fieldName);
		}
		Assertions.assertTrue(hasRuleTarget(r15Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R15CrossIfaceCaller", "R15SubIface", ""),
				"跨服目标父接口包含可变静态数组时必须拦截");

		// Round 16/17: 全部 5 个 JDK 可变容器类型、跨服枚举父接口可变静态数组、公开嵌套测试类隔离、FrozenBaselineStore '|' 与重复 rules 校验
		Map<String, byte[]> r16Samples = new LinkedHashMap<>();
		r16Samples.put("cn/game/games/net/game/manager/sample/R16JdkContainersManager",
				CF.build(ClassDesc.of("cn.game.games.net.game.manager.sample.R16JdkContainersManager"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("cal", ClassDesc.of("java.util.GregorianCalendar"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("list", ClassDesc.of("java.util.AbstractList"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("set", ClassDesc.of("java.util.AbstractSet"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("queue", ClassDesc.of("java.util.AbstractQueue"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withField("col", ClassDesc.of("java.util.AbstractCollection"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
					cb.withMethodBody("getInstance",
							MethodTypeDesc.of(ClassDesc.of("cn.game.games.net.game.manager.sample.R16JdkContainersManager")),
							ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
				}));
		ClassDesc r16MutableIface = ClassDesc.of("cn.game.games.net.cross.R16MutableIface");
		ClassDesc r16CrossEnum = ClassDesc.of("cn.game.games.net.cross.R16CrossEnum");
		r16Samples.put("cn/game/games/net/cross/R16MutableIface", CF.build(r16MutableIface, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
			cb.withField("ARR", ClassDesc.ofDescriptor("[Ljava/lang/String;"),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r16Samples.put("cn/game/games/net/cross/R16CrossEnum", CF.build(r16CrossEnum, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
			cb.withInterfaceSymbols(r16MutableIface);
		}));
		r16Samples.put("cn/game/games/net/game/module/sample/R16CrossEnumAndNestedCaller",
				CF.build(ClassDesc.of("cn.game.games.net.game.module.sample.R16CrossEnumAndNestedCaller"), cb -> {
					cb.withFlags(ClassFile.ACC_PUBLIC);
					cb.withField("e", r16CrossEnum, ClassFile.ACC_PRIVATE);
					cb.withField("nested",
							ClassDesc.of("cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit$InlineSandboxProcessor"),
							ClassFile.ACC_PRIVATE);
				}));
		List<ArchViolation> r16Violations = ArchitectureBytecodeScanner.scanInMemory(r16Samples, Map.of());
		for (String f : List.of("cal", "list", "set", "queue", "col")) {
			Assertions.assertTrue(hasRuleTarget(r16Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					"cn.game.games.net.game.manager.sample.R16JdkContainersManager", f, ""),
					"必须拦截单例上的 final JDK 可变容器字段: " + f);
		}
		Assertions.assertTrue(hasRuleTarget(r16Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R16CrossEnumAndNestedCaller", "R16CrossEnum", ""),
				"跨服枚举实现带可变静态字段的接口时必须拦截");
		Assertions.assertTrue(hasRuleTarget(r16Violations, GuardRuleId.ARCH_PROD_TEST_ISOLATION,
				"cn.game.games.net.game.module.sample.R16CrossEnumAndNestedCaller", "InlineSandboxProcessor", ""),
				"生产代码引用禁止测试/沙盒类的公开嵌套类必须拦截");

		// Round 17/18: FrozenBaselineStore 拒绝 entries '|' 与 approvedExempts 重复 rules（补齐 schemaVersion 并断言具体错误消息防假绿）
		try {
			Path tmpDir = Files.createTempDirectory("agp-r17-baseline");
			try {
				Path badEntryPipe = tmpDir.resolve("bad-entry-pipe.json");
				Files.writeString(badEntryPipe,
						"{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\",\"ownerClass\":\"a|b\",\"memberSignature\":\"m()V\",\"targetSymbol\":\"t\",\"maxAllowedCount\":1,\"reason\":\"valid reason for test\"}],\"approvedExempts\":[]}");
				IllegalStateException pipeErr = Assertions.assertThrows(IllegalStateException.class,
						() -> FrozenBaselineStore.load(badEntryPipe),
						"entries 键字段包含 '|' 必须拒绝");
				Assertions.assertTrue(pipeErr.getMessage().contains("|"),
						"异常消息必须命中 '|' 分隔符校验，实际: " + pipeErr.getMessage());
				Path dupRule = tmpDir.resolve("dup-rule.json");
				Files.writeString(dupRule,
						"{\"schemaVersion\":\"1.0\",\"entries\":[],\"approvedExempts\":[{\"ownerClass\":\"a.B\",\"memberSignature\":\"<class>\",\"rules\":[\"ARCH_FORBIDDEN_API\",\"ARCH_FORBIDDEN_API\"],\"reason\":\"valid reason for test\"}]}");
				IllegalStateException dupErr = Assertions.assertThrows(IllegalStateException.class,
						() -> FrozenBaselineStore.load(dupRule),
						"approvedExempts.rules 包含重复项必须拒绝");
				Assertions.assertTrue(dupErr.getMessage().contains("重复项"),
						"异常消息必须命中重复项校验，实际: " + dupErr.getMessage());
			} finally {
				deleteDirectoryRecursively(tmpDir);
			}
		} catch (java.io.IOException e) {
			throw new RuntimeException("创建 Round 17 临时基线测试文件失败", e);
		}

		// Round 18 & 19: 8 个缺失可变容器接口(S-1)、跨服 enum 单例/注解/Holder(S-2)、非 final/非 long serialVersionUID(S-3) 与 5 个原子数组/版本引用静态类型
		Map<String, byte[]> r19 = new LinkedHashMap<>();
		ClassDesc r19CrossNavMap = ClassDesc.of("cn.game.games.net.cross.sample.R19CrossNavMapDto");
		ClassDesc r19CrossAtomicArr = ClassDesc.of("cn.game.games.net.cross.sample.R19CrossAtomicArrayDto");
		ClassDesc r19CrossServiceEnum = ClassDesc.of("cn.game.games.net.cross.sample.R19CrossServiceEnum");
		ClassDesc r19CrossGetterEnum = ClassDesc.of("cn.game.games.net.cross.sample.R19CrossGetterEnum");
		ClassDesc r19CrossPlainEnum = ClassDesc.of("cn.game.games.net.cross.sample.R19CrossPlainEnum");
		ClassDesc r19GameCaller = ClassDesc.of("cn.game.games.net.game.module.sample.R19CrossCaller");
		ClassDesc r19SerialSingleton = ClassDesc.of("cn.game.games.net.game.manager.sample.R19SerialUidManager");
		ClassDesc r19PubNavMod = ClassDesc.of("cn.game.games.net.game.module.sample.R19PublicNavMapModule");
		r19.put("cn/game/games/net/cross/sample/R19CrossNavMapDto", CF.build(r19CrossNavMap, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("STATE", ClassDesc.of("java.util.NavigableMap"),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r19.put("cn/game/games/net/cross/sample/R19CrossAtomicArrayDto", CF.build(r19CrossAtomicArr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("ARR", ClassDesc.of("java.util.concurrent.atomic.AtomicIntegerArray"),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r19.put("cn/game/games/net/cross/sample/R19CrossServiceEnum", CF.build(r19CrossServiceEnum, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
			cb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"))));
			cb.withField("INSTANCE", r19CrossServiceEnum,
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
		}));
		r19.put("cn/game/games/net/cross/sample/R19CrossGetterEnum", CF.build(r19CrossGetterEnum, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
			cb.withField("A", r19CrossGetterEnum,
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r19CrossGetterEnum),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
		}));
		r19.put("cn/game/games/net/cross/sample/R19CrossPlainEnum", CF.build(r19CrossPlainEnum, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
			cb.withField("NORMAL", r19CrossPlainEnum,
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
		}));
		r19.put("cn/game/games/net/game/module/sample/R19CrossCaller", CF.build(r19GameCaller, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("useNavMap", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r19CrossNavMap, "STATE", ClassDesc.of("java.util.NavigableMap")).pop().return_());
			cb.withMethodBody("useAtomicArr", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r19CrossAtomicArr, "ARR", ClassDesc.of("java.util.concurrent.atomic.AtomicIntegerArray")).pop().return_());
			cb.withMethodBody("useServiceEnum", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r19CrossServiceEnum, "INSTANCE", r19CrossServiceEnum).pop().return_());
			cb.withMethodBody("useGetterEnum", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.invokestatic(r19CrossGetterEnum, "getInstance", MethodTypeDesc.of(r19CrossGetterEnum)).pop().return_());
			cb.withMethodBody("usePlainEnum", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r19CrossPlainEnum, "NORMAL", r19CrossPlainEnum).pop().return_());
		}));
		r19.put("cn/game/games/net/game/manager/sample/R19SerialUidManager", CF.build(r19SerialSingleton, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("serialVersionUID", ConstantDescs.CD_long, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r19SerialSingleton),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
		}));
		r19.put("cn/game/games/net/game/module/sample/R19PublicNavMapModule", CF.build(r19PubNavMod, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(baseModuleDesc);
			cb.withField("navMap", ClassDesc.of("java.util.NavigableMap"), ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.aload(0).invokespecial(baseModuleDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
		}));
		List<ArchViolation> r19Violations = ArchitectureBytecodeScanner.scanInMemory(r19, Map.of());
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R19CrossCaller", "useNavMap()V", "R19CrossNavMapDto"),
				"跨服 static final NavigableMap 不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R19CrossCaller", "useAtomicArr()V", "R19CrossAtomicArrayDto"),
				"跨服 static final AtomicIntegerArray 不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R19CrossCaller", "useServiceEnum()V", "R19CrossServiceEnum"),
				"标注 @Service 的跨服 enum 不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R19CrossCaller", "useGetterEnum()V", "R19CrossGetterEnum"),
				"带 getInstance() 单例工厂的跨服 enum 不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertFalse(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R19CrossCaller", "usePlainEnum()V", "R19CrossPlainEnum"),
				"纯无状态跨服枚举常量必须合法放行");
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R19SerialUidManager", "serialVersionUID:J", "serialVersionUID"),
				"非 final 的 serialVersionUID 不得绕过 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r19Violations, GuardRuleId.ARCH_PERSISTENCE_WIRING,
				"cn.game.games.net.game.module.sample.R19PublicNavMapModule", "navMap:", "NON_PRIVATE_MODULE_FIELD"),
				"模块 public final NavigableMap 字段必须命中 NON_PRIVATE_MODULE_FIELD");

		// Round 20: ACC_INTERFACE 单例/跨服静态字段、ACC_ENUM 常量体($1)可变字段、ByteBuffer/BlockingQueue、
		//           Objects.requireNonNull(new HashMap<>())、OffsetTime.now()、Arrays.parallelSort 与非字符串 rules 豁免拒绝
		Map<String, byte[]> r20 = new LinkedHashMap<>();
		ClassDesc r20CrossImpl = ClassDesc.of("cn.game.games.net.cross.sample.R20CrossCheatImpl");
		ClassDesc r20CrossIface = ClassDesc.of("cn.game.games.net.cross.sample.R20CrossCheatIface");
		ClassDesc r20CrossEnum = ClassDesc.of("cn.game.games.net.cross.sample.R20CrossMutEnum");
		ClassDesc r20CrossEnumSub = ClassDesc.of("cn.game.games.net.cross.sample.R20CrossMutEnum$1");
		ClassDesc r20CrossCaller = ClassDesc.of("cn.game.games.net.game.module.sample.R20CrossCaller");
		ClassDesc r20Singleton = ClassDesc.of("cn.game.games.net.game.manager.sample.R20UnsafeManager");
		ClassDesc r20BadExempt = ClassDesc.of("cn.game.games.net.game.module.sample.R20NonStringRulesExempt");
		r20.put("cn/game/games/net/cross/sample/R20CrossCheatImpl", CF.build(r20CrossImpl, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(ClassDesc.of("org.springframework.stereotype.Service"))));
		}));
		r20.put("cn/game/games/net/cross/sample/R20CrossCheatIface", CF.build(r20CrossIface, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
			cb.withSuperclass(objectDesc);
			cb.withField("INSTANCE", r20CrossImpl, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
		}));
		r20.put("cn/game/games/net/cross/sample/R20CrossMutEnum", CF.build(r20CrossEnum, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT | ClassFile.ACC_ENUM);
			cb.withSuperclass(ClassDesc.of("java.lang.Enum"));
			cb.withField("A", r20CrossEnum, ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
		}));
		r20.put("cn/game/games/net/cross/sample/R20CrossMutEnum$1", CF.build(r20CrossEnumSub, cb -> {
			cb.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_ENUM);
			cb.withSuperclass(r20CrossEnum);
			cb.withField("counter", ConstantDescs.CD_int, ClassFile.ACC_PRIVATE);
		}));
		r20.put("cn/game/games/net/game/module/sample/R20CrossCaller", CF.build(r20CrossCaller, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("useIface", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r20CrossIface, "INSTANCE", r20CrossImpl).pop().return_());
			cb.withMethodBody("useMutEnum", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code ->
					code.getstatic(r20CrossEnum, "A", r20CrossEnum).pop().return_());
			cb.withMethodBody("useForbiddenApis", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.invokestatic(ClassDesc.of("java.time.OffsetTime"), "now",
						MethodTypeDesc.of(ClassDesc.of("java.time.OffsetTime"))).pop();
				code.aconst_null().invokestatic(ClassDesc.of("java.util.Arrays"), "parallelSort",
						MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int.arrayType()));
				code.return_();
			});
		}));
		r20.put("cn/game/games/net/game/manager/sample/R20UnsafeManager", CF.build(r20Singleton, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("buf", ClassDesc.of("java.nio.ByteBuffer"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("wrapped", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r20Singleton),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				code.aload(0)
						.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
						.invokestatic(ClassDesc.of("java.util.Objects"), "requireNonNull",
								MethodTypeDesc.of(objectDesc, objectDesc))
						.checkcast(mapDesc)
						.putfield(r20Singleton, "wrapped", mapDesc);
				code.return_();
			});
		}));
		r20.put("cn/game/games/net/game/module/sample/R20NonStringRulesExempt", CF.build(r20BadExempt, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.with(RuntimeVisibleAnnotationsAttribute.of(Annotation.of(
					ClassDesc.of("cn.game.core.guard.ArchitectureGuardExempt"),
					AnnotationElement.ofArray("rules",
							AnnotationValue.ofString("ARCH_FORBIDDEN_API"),
							AnnotationValue.ofInt(123)),
					AnnotationElement.ofString("reason", "测试非字符串 rules 元素必须被判定为非法豁免"))));
		}));
		List<ArchViolation> r20Violations = ArchitectureBytecodeScanner.scanInMemory(
				r20, Map.of("cn.game.games.net.game.module.sample.R20NonStringRulesExempt|<class>", Set.of("ARCH_FORBIDDEN_API")));
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R20CrossCaller", "useIface()V", "R20CrossCheatIface"),
				"跨服接口静态持有 @Service 实现不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R20CrossCaller", "useMutEnum()V", "R20CrossMutEnum"),
				"跨服枚举常量体($1)含可变字段不得绕过 ARCH_CROSS_BOUNDARY");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R20CrossCaller", "useForbiddenApis()V", "OffsetTime.now"),
				"OffsetTime.now() 必须命中 ARCH_FORBIDDEN_API");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R20CrossCaller", "useForbiddenApis()V", "Arrays.parallelSort"),
				"Arrays.parallelSort 必须命中 ARCH_FORBIDDEN_API");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R20UnsafeManager", "buf:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"单例 final ByteBuffer 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R20UnsafeManager", "wrapped:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Objects.requireNonNull(new HashMap<>()) 必须透传并命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r20Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.module.sample.R20NonStringRulesExempt", "<class>", "INVALID_EXEMPT:emptyRules"),
				"rules 数组包含非字符串元素必须触发 INVALID_EXEMPT");

		// Round 21: Objects.requireNonNull 2 参多指令表达式（getMsg()）、requireNonNullElse、JsonObject/EnumSet 与 java.time.chrono.now()
		Map<String, byte[]> r21 = new LinkedHashMap<>();
		ClassDesc r21Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R21ReqNonNullManager");
		ClassDesc stringDesc = ClassDesc.of("java.lang.String");
		r21.put("cn/game/games/net/game/manager/sample/R21ReqNonNullManager", CF.build(r21Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("twoArgMulti", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("elseMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("jsonState", ClassDesc.of("io.vertx.core.json.JsonObject"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r21Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			cb.withMethodBody("getMsg", MethodTypeDesc.of(stringDesc), ClassFile.ACC_PRIVATE, code -> code.ldc("err").areturn());
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				// Objects.requireNonNull(new HashMap<>(), this.getMsg()) — 第 2 参数占 2 条指令 (aload_0 + invokevirtual)
				code.aload(0)
						.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
						.aload(0).invokevirtual(r21Mgr, "getMsg", MethodTypeDesc.of(stringDesc))
						.invokestatic(ClassDesc.of("java.util.Objects"), "requireNonNull",
								MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
						.checkcast(mapDesc)
						.putfield(r21Mgr, "twoArgMulti", mapDesc);
				// Objects.requireNonNullElse(Map.of(), new HashMap<>())
				code.aload(0)
						.invokestatic(mapDesc, "of", MethodTypeDesc.of(mapDesc))
						.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
						.invokestatic(ClassDesc.of("java.util.Objects"), "requireNonNullElse",
								MethodTypeDesc.of(objectDesc, objectDesc, objectDesc))
						.checkcast(mapDesc)
						.putfield(r21Mgr, "elseMap", mapDesc);
				code.return_();
			});
			cb.withMethodBody("chronoNow", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.invokestatic(ClassDesc.of("java.time.chrono.JapaneseDate"), "now",
						MethodTypeDesc.of(ClassDesc.of("java.time.chrono.JapaneseDate"))).pop().return_();
			});
		}));
		List<ArchViolation> r21Violations = ArchitectureBytecodeScanner.scanInMemory(r21, Map.of());
		Assertions.assertTrue(hasRuleMemberTarget(r21Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R21ReqNonNullManager", "twoArgMulti:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Objects.requireNonNull(new HashMap<>(), this.getMsg()) 多指令第 2 参数必须按栈平衡回溯命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r21Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R21ReqNonNullManager", "elseMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Objects.requireNonNullElse(..., new HashMap<>()) 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r21Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R21ReqNonNullManager", "jsonState:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"单例 final Vert.x JsonObject 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r21Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				"cn.game.games.net.game.manager.sample.R21ReqNonNullManager", "chronoNow()V", "JapaneseDate.now"),
				"java.time.chrono.*.now() 必须命中 ARCH_FORBIDDEN_API");

		// Round 22: requireNonNullElseGet(Supplier)、三元第2参栈回退、EnumSet/Arrays.asList/Collectors/JsonArray/fastjson、跨类静态工厂、inst/holder、基线弱 reason
		Map<String, byte[]> r22 = new LinkedHashMap<>();
		ClassDesc r22Factory = ClassDesc.of("cn.game.games.net.game.manager.sample.R22MapFactory");
		r22.put("cn/game/games/net/game/manager/sample/R22MapFactory", CF.build(r22Factory, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("createMap", MethodTypeDesc.of(mapDesc),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code
							.new_(hashMapDesc).dup()
							.invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
							.areturn());
		}));
		ClassDesc r22Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R22ScannerRegressionManager");
		ClassDesc setDesc = ClassDesc.of("java.util.Set");
		ClassDesc listDesc = ClassDesc.of("java.util.List");
		ClassDesc enumSetDesc = ClassDesc.of("java.util.EnumSet");
		ClassDesc supplierDesc = ClassDesc.of("java.util.function.Supplier");
		ClassDesc objectsDesc = ClassDesc.of("java.util.Objects");
		ClassDesc streamDesc = ClassDesc.of("java.util.stream.Stream");
		ClassDesc collectorDesc = ClassDesc.of("java.util.stream.Collector");
		ClassDesc collectorsDesc = ClassDesc.of("java.util.stream.Collectors");
		ClassDesc arraysDesc = ClassDesc.of("java.util.Arrays");
		r22.put("cn/game/games/net/game/manager/sample/R22ScannerRegressionManager", CF.build(r22Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("supplierMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("ternaryUnsafe", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("ternarySafe", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("enumSetIface", setDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("enumSetDirect", enumSetDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("arraysList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("streamList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("crossFactoryMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("jsonArr", ClassDesc.of("io.vertx.core.json.JsonArray"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("fj1", ClassDesc.of("com.alibaba.fastjson.JSONObject"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("fj2", ClassDesc.of("com.alibaba.fastjson2.JSONArray"), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r22Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean),
					ClassFile.ACC_PUBLIC, code -> {
						code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						// Objects.requireNonNullElseGet(null, HashMap::new)
						java.lang.constant.DirectMethodHandleDesc metafactory = java.lang.constant.MethodHandleDesc.ofMethod(
								java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
								ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
								"metafactory",
								MethodTypeDesc.of(
										ClassDesc.of("java.lang.invoke.CallSite"),
										ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
										stringDesc,
										ClassDesc.of("java.lang.invoke.MethodType"),
										ClassDesc.of("java.lang.invoke.MethodType"),
										ClassDesc.of("java.lang.invoke.MethodHandle"),
										ClassDesc.of("java.lang.invoke.MethodType")));
						java.lang.constant.DirectMethodHandleDesc hashMapCtor = java.lang.constant.MethodHandleDesc.ofConstructor(hashMapDesc);
						java.lang.constant.DynamicCallSiteDesc supplierCallSite = java.lang.constant.DynamicCallSiteDesc.of(
								metafactory,
								"get",
								MethodTypeDesc.of(supplierDesc),
								MethodTypeDesc.of(objectDesc),
								hashMapCtor,
								MethodTypeDesc.of(hashMapDesc));
						code.aload(0)
								.aconst_null()
								.invokedynamic(supplierCallSite)
								.invokestatic(objectsDesc, "requireNonNullElseGet",
										MethodTypeDesc.of(objectDesc, objectDesc, supplierDesc))
								.checkcast(mapDesc)
								.putfield(r22Mgr, "supplierMap", mapDesc);
						// Objects.requireNonNull(new HashMap<>(), flag ? "a" : "b")
						java.lang.classfile.Label falseLbl1 = code.newLabel();
						java.lang.classfile.Label endLbl1 = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(1).ifeq(falseLbl1).ldc("a").goto_(endLbl1)
								.labelBinding(falseLbl1).ldc("b")
								.labelBinding(endLbl1)
								.invokestatic(objectsDesc, "requireNonNull",
										MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc)
								.putfield(r22Mgr, "ternaryUnsafe", mapDesc);
						// Objects.requireNonNull(Map.of(), flag ? "a" : "b") — 安全基线零误报
						java.lang.classfile.Label falseLbl2 = code.newLabel();
						java.lang.classfile.Label endLbl2 = code.newLabel();
						code.aload(0)
								.invokestatic(mapDesc, "of", MethodTypeDesc.of(mapDesc))
								.iload(1).ifeq(falseLbl2).ldc("a").goto_(endLbl2)
								.labelBinding(falseLbl2).ldc("b")
								.labelBinding(endLbl2)
								.invokestatic(objectsDesc, "requireNonNull",
										MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc)
								.putfield(r22Mgr, "ternarySafe", mapDesc);
						// EnumSet.noneOf(...)
						code.aload(0)
								.ldc(ClassDesc.of("java.lang.Thread$State"))
								.invokestatic(enumSetDesc, "noneOf",
										MethodTypeDesc.of(enumSetDesc, ClassDesc.of("java.lang.Class")))
								.putfield(r22Mgr, "enumSetIface", setDesc);
						// Arrays.asList(...)
						code.aload(0)
								.iconst_0().anewarray(stringDesc)
								.invokestatic(arraysDesc, "asList",
										MethodTypeDesc.of(listDesc, ClassDesc.ofDescriptor("[Ljava/lang/Object;")))
								.putfield(r22Mgr, "arraysList", listDesc);
						// Stream.empty().collect(Collectors.toList())
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc)
								.putfield(r22Mgr, "streamList", listDesc);
						// R22MapFactory.createMap() 跨类静态工厂
						code.aload(0)
								.invokestatic(r22Factory, "createMap", MethodTypeDesc.of(mapDesc))
								.putfield(r22Mgr, "crossFactoryMap", mapDesc);
						code.return_();
					});
		}));
		ClassDesc r22CrossHolder = ClassDesc.of("cn.game.games.net.cross.sample.R22InstSingleton");
		r22.put("cn/game/games/net/cross/sample/R22InstSingleton", CF.build(r22CrossHolder, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("inst", MethodTypeDesc.of(r22CrossHolder),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
		}));
		ClassDesc r22CrossCaller = ClassDesc.of("cn.game.games.net.game.module.sample.R22CrossCaller");
		r22.put("cn/game/games/net/game/module/sample/R22CrossCaller", CF.build(r22CrossCaller, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("call", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.invokestatic(r22CrossHolder, "inst", MethodTypeDesc.of(r22CrossHolder)).pop().return_();
			});
		}));
		List<ArchViolation> r22Violations = ArchitectureBytecodeScanner.scanInMemory(r22, Map.of());
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "supplierMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Objects.requireNonNullElseGet(null, HashMap::new) 必须检出第 2 参数 Supplier 返回非线程安全容器");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "ternaryUnsafe:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Objects.requireNonNull(new HashMap<>(), flag ? \"a\" : \"b\") 必须穿透三元第 2 参数命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertFalse(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "ternarySafe:", ""),
				"Objects.requireNonNull(Map.of(), flag ? \"a\" : \"b\") 安全不可变容器不得误报");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "enumSetIface:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"EnumSet.noneOf 赋值给 final Set 接口字段必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "enumSetDirect:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"final EnumSet 字段必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "arraysList:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Arrays.asList 赋值给 final List 字段必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "streamList:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Stream.collect(Collectors.toList()) 赋值给 final List 字段必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "crossFactoryMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"项目内跨类静态工厂返回 new HashMap<>() 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "jsonArr:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"单例 final Vert.x JsonArray 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "fj1:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"单例 final fastjson JSONObject 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R22ScannerRegressionManager", "fj2:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"单例 final fastjson2 JSONArray 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r22Violations, GuardRuleId.ARCH_CROSS_BOUNDARY,
				"cn.game.games.net.game.module.sample.R22CrossCaller", "call()V", "R22InstSingleton"),
				"跨服无参 inst() 单例获取器必须命中 ARCH_CROSS_BOUNDARY");
		// FrozenBaselineStore: entries[].reason 同样拒绝弱占位理由
		String weakEntryReasonJson = "{\"schemaVersion\":\"1.0\",\"entries\":[{\"ruleId\":\"ARCH_FORBIDDEN_API\","
				+ "\"ownerClass\":\"cn.game.Sample\",\"memberSignature\":\"m()V\",\"targetSymbol\":\"System.currentTimeMillis\","
				+ "\"maxAllowedCount\":1,\"reason\":\"skip\"}],\"approvedExempts\":[]}";
		try {
			Path weakReasonFile = Files.createTempFile("weak-entry-reason-", ".json");
			try {
				Files.writeString(weakReasonFile, weakEntryReasonJson, java.nio.charset.StandardCharsets.UTF_8);
				Assertions.assertThrows(IllegalStateException.class,
						() -> FrozenBaselineStore.load(weakReasonFile),
						"FrozenBaselineStore 必须拒绝 entries 中的弱占位 reason");
			} finally {
				Files.deleteIfExists(weakReasonFile);
			}
		} catch (java.io.IOException e) {
			log.warn("写入临时基线文件失败", e);
			Assertions.fail("写入临时基线文件失败", e);
		}

		// Round 23: 多参三元栈回退(needed>=2)、cn/game/util 跨模块静态工厂、局部变量 Collector/Supplier、collectingAndThen 与 3 参 Stream.collect
		Map<String, byte[]> r23 = new LinkedHashMap<>();
		ClassDesc r23UtilFactory = ClassDesc.of("cn.game.util.sample.R23UtilMapFactory");
		r23.put("cn/game/util/sample/R23UtilMapFactory", CF.build(r23UtilFactory, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withMethodBody("createMap", MethodTypeDesc.of(mapDesc),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code
							.new_(hashMapDesc).dup()
							.invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
							.areturn());
		}));
		ClassDesc r23Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R23ScannerRegressionManager");
		ClassDesc biConsumerDesc = ClassDesc.of("java.util.function.BiConsumer");
		ClassDesc functionDesc = ClassDesc.of("java.util.function.Function");
		r23.put("cn/game/games/net/game/manager/sample/R23ScannerRegressionManager", CF.build(r23Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("multiArgTernary", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("utilFactoryMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("localCollectorList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("collectingAndThenList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("threeArgCollectMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("localSupplierMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r23Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			cb.withMethodBody("fmt", MethodTypeDesc.of(stringDesc, stringDesc, stringDesc),
					ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> code.aload(0).areturn());
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean),
					ClassFile.ACC_PUBLIC, code -> {
						code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						java.lang.constant.DirectMethodHandleDesc metafactory = java.lang.constant.MethodHandleDesc.ofMethod(
								java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
								ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
								"metafactory",
								MethodTypeDesc.of(
										ClassDesc.of("java.lang.invoke.CallSite"),
										ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
										stringDesc,
										ClassDesc.of("java.lang.invoke.MethodType"),
										ClassDesc.of("java.lang.invoke.MethodType"),
										ClassDesc.of("java.lang.invoke.MethodHandle"),
										ClassDesc.of("java.lang.invoke.MethodType")));
						java.lang.constant.DirectMethodHandleDesc hashMapCtor = java.lang.constant.MethodHandleDesc.ofConstructor(hashMapDesc);
						java.lang.constant.DynamicCallSiteDesc supplierCallSite = java.lang.constant.DynamicCallSiteDesc.of(
								metafactory,
								"get",
								MethodTypeDesc.of(supplierDesc),
								MethodTypeDesc.of(objectDesc),
								hashMapCtor,
								MethodTypeDesc.of(hashMapDesc));
						// 1. Objects.requireNonNull(new HashMap<>(), fmt("x", flag ? "a" : "b")) — needed==2 处含三元合流点
						java.lang.classfile.Label falseLbl = code.newLabel();
						java.lang.classfile.Label endLbl = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.ldc("x")
								.iload(1).ifeq(falseLbl).ldc("a").goto_(endLbl)
								.labelBinding(falseLbl).ldc("b")
								.labelBinding(endLbl)
								.invokestatic(r23Mgr, "fmt", MethodTypeDesc.of(stringDesc, stringDesc, stringDesc))
								.invokestatic(objectsDesc, "requireNonNull",
										MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc)
								.putfield(r23Mgr, "multiArgTernary", mapDesc);
						// 2. 跨模块 cn/game/util 静态工厂
						code.aload(0)
								.invokestatic(r23UtilFactory, "createMap", MethodTypeDesc.of(mapDesc))
								.putfield(r23Mgr, "utilFactoryMap", mapDesc);
						// 3. 局部变量 Collector 中转
						code.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.astore(2)
								.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.aload(2)
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc)
								.putfield(r23Mgr, "localCollectorList", listDesc);
						// 4. Collectors.collectingAndThen(Collectors.toList(), Function.identity())
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokestatic(functionDesc, "identity", MethodTypeDesc.of(functionDesc))
								.invokestatic(collectorsDesc, "collectingAndThen",
										MethodTypeDesc.of(collectorDesc, collectorDesc, functionDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc)
								.putfield(r23Mgr, "collectingAndThenList", listDesc);
						// 5. 3 参 Stream.collect(HashMap::new, null, null)
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.invokedynamic(supplierCallSite)
								.aconst_null()
								.aconst_null()
								.invokeinterface(streamDesc, "collect",
										MethodTypeDesc.of(objectDesc, supplierDesc, biConsumerDesc, biConsumerDesc))
								.checkcast(mapDesc)
								.putfield(r23Mgr, "threeArgCollectMap", mapDesc);
						// 6. 局部变量 Supplier 中转至 requireNonNullElseGet
						code.invokedynamic(supplierCallSite)
								.astore(3)
								.aload(0)
								.aconst_null()
								.aload(3)
								.invokestatic(objectsDesc, "requireNonNullElseGet",
										MethodTypeDesc.of(objectDesc, objectDesc, supplierDesc))
								.checkcast(mapDesc)
								.putfield(r23Mgr, "localSupplierMap", mapDesc);
						code.return_();
					});
		}));
		List<ArchViolation> r23Violations = ArchitectureBytecodeScanner.scanInMemory(r23, Map.of());
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "multiArgTernary:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"多参内嵌三元表达式 fmt(\"x\", flag ? \"a\" : \"b\") 必须按 needed>=2 栈回退命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "utilFactoryMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"cn/game/util 跨模块静态工厂返回 new HashMap<>() 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "localCollectorList:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"局部变量中转的 Collectors.toList() 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "collectingAndThenList:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"Collectors.collectingAndThen(Collectors.toList(), ...) 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "threeArgCollectMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"3 参 Stream.collect(HashMap::new, ...) 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r23Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R23ScannerRegressionManager", "localSupplierMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"局部变量中转的 HashMap::new Supplier 传入 requireNonNullElseGet 必须命中 ARCH_STATELESS_SINGLETON");

		// Round 24: 共享汇合标签嵌套三元(else/true 两种嵌套)、三元 Collector、静态字段常量 Supplier、collectingAndThen(unmodifiableList) 零误报
		Map<String, byte[]> r24 = new LinkedHashMap<>();
		ClassDesc r24Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R24ScannerRegressionManager");
		ClassDesc collectionsDesc = ClassDesc.of("java.util.Collections");
		r24.put("cn/game/games/net/game/manager/sample/R24ScannerRegressionManager", CF.build(r24Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("MAP_SUP", supplierDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
			cb.withField("nestedElseTernary", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("nestedTrueTernary", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("ternaryCollectorList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("fieldSupplierMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("safeCollectingAndThen", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r24Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			java.lang.constant.DirectMethodHandleDesc metafactory = java.lang.constant.MethodHandleDesc.ofMethod(
					java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
					ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
					"metafactory",
					MethodTypeDesc.of(
							ClassDesc.of("java.lang.invoke.CallSite"),
							ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
							stringDesc,
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodHandle"),
							ClassDesc.of("java.lang.invoke.MethodType")));
			java.lang.constant.DirectMethodHandleDesc hashMapCtor = java.lang.constant.MethodHandleDesc.ofConstructor(hashMapDesc);
			java.lang.constant.DynamicCallSiteDesc supplierCallSite = java.lang.constant.DynamicCallSiteDesc.of(
					metafactory, "get", MethodTypeDesc.of(supplierDesc),
					MethodTypeDesc.of(objectDesc), hashMapCtor, MethodTypeDesc.of(hashMapDesc));
			java.lang.constant.DirectMethodHandleDesc unmodListHandle = java.lang.constant.MethodHandleDesc.ofMethod(
					java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
					collectionsDesc, "unmodifiableList", MethodTypeDesc.of(listDesc, listDesc));
			java.lang.constant.DynamicCallSiteDesc unmodFnCallSite = java.lang.constant.DynamicCallSiteDesc.of(
					metafactory, "apply", MethodTypeDesc.of(functionDesc),
					MethodTypeDesc.of(objectDesc, objectDesc), unmodListHandle, MethodTypeDesc.of(listDesc, listDesc));
			cb.withMethodBody("<clinit>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_STATIC, code -> {
				code.invokedynamic(supplierCallSite).putstatic(r24Mgr, "MAP_SUP", supplierDesc).return_();
			});
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean, ConstantDescs.CD_boolean),
					ClassFile.ACC_PUBLIC, code -> {
						code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						// 1. 共享汇合标签 else 嵌套三元: flag1 ? "a" : (flag2 ? "b" : "c")
						java.lang.classfile.Label e1L1 = code.newLabel();
						java.lang.classfile.Label e1L2 = code.newLabel();
						java.lang.classfile.Label e1End = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(1).ifeq(e1L1).ldc("a").goto_(e1End)
								.labelBinding(e1L1).iload(2).ifeq(e1L2).ldc("b").goto_(e1End)
								.labelBinding(e1L2).ldc("c")
								.labelBinding(e1End)
								.invokestatic(objectsDesc, "requireNonNull", MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc)
								.putfield(r24Mgr, "nestedElseTernary", mapDesc);
						// 2. 共享汇合标签 true 嵌套三元: flag1 ? (flag2 ? "a" : "b") : "c"
						java.lang.classfile.Label t1L1 = code.newLabel();
						java.lang.classfile.Label t1L2 = code.newLabel();
						java.lang.classfile.Label t1End = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(1).ifeq(t1L2)
								.iload(2).ifeq(t1L1).ldc("a").goto_(t1End)
								.labelBinding(t1L1).ldc("b").goto_(t1End)
								.labelBinding(t1L2).ldc("c")
								.labelBinding(t1End)
								.invokestatic(objectsDesc, "requireNonNull", MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc)
								.putfield(r24Mgr, "nestedTrueTernary", mapDesc);
						// 3. 三元 Collector: flag1 ? Collectors.toList() : Collectors.toUnmodifiableList()
						java.lang.classfile.Label cL1 = code.newLabel();
						java.lang.classfile.Label cEnd = code.newLabel();
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.iload(1).ifeq(cL1)
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc)).goto_(cEnd)
								.labelBinding(cL1)
								.invokestatic(collectorsDesc, "toUnmodifiableList", MethodTypeDesc.of(collectorDesc))
								.labelBinding(cEnd)
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc)
								.putfield(r24Mgr, "ternaryCollectorList", listDesc);
						// 4. 静态字段常量 Supplier: Objects.requireNonNullElseGet(null, MAP_SUP)
						code.aload(0)
								.aconst_null()
								.getstatic(r24Mgr, "MAP_SUP", supplierDesc)
								.invokestatic(objectsDesc, "requireNonNullElseGet", MethodTypeDesc.of(objectDesc, objectDesc, supplierDesc))
								.checkcast(mapDesc)
								.putfield(r24Mgr, "fieldSupplierMap", mapDesc);
						// 5. 安全 collectingAndThen(Collectors.toList(), Collections::unmodifiableList) — 零误报
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokedynamic(unmodFnCallSite)
								.invokestatic(collectorsDesc, "collectingAndThen",
										MethodTypeDesc.of(collectorDesc, collectorDesc, functionDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc)
								.putfield(r24Mgr, "safeCollectingAndThen", listDesc);
						code.return_();
					});
		}));
		List<ArchViolation> r24Violations = ArchitectureBytecodeScanner.scanInMemory(r24, Map.of());
		Assertions.assertTrue(hasRuleMemberTarget(r24Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R24ScannerRegressionManager", "nestedElseTernary:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"共享汇合标签 else 嵌套三元必须穿透回溯命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r24Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R24ScannerRegressionManager", "nestedTrueTernary:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"共享汇合标签 true 嵌套三元必须穿透回溯命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r24Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R24ScannerRegressionManager", "ternaryCollectorList:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"三元分支中的 Collectors.toList() 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertTrue(hasRuleMemberTarget(r24Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R24ScannerRegressionManager", "fieldSupplierMap:", "FINAL_MUTABLE_UNSAFE_CONTAINER"),
				"静态字段常量 MAP_SUP=HashMap::new 传入 requireNonNullElseGet 必须命中 ARCH_STATELESS_SINGLETON");
		Assertions.assertFalse(hasRuleMemberTarget(r24Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
				"cn.game.games.net.game.manager.sample.R24ScannerRegressionManager", "safeCollectingAndThen:", ""),
				"Collectors.collectingAndThen(Collectors.toList(), Collections::unmodifiableList) 不可变包装不得误报");

		// Round 25 回归：前向 CFG 操作数栈（&& 短路布尔、带副作用前缀嵌套三元、DUP2/POP2）、Collectors.{mapping,filtering,flatMapping}、
		// 静态 Collector 工厂、自定义 HashMap 子类字段、Optional.{orElse,orElseGet} 以及 Chronology.dateNow()
		Map<String, byte[]> r25 = new LinkedHashMap<>();
		ClassDesc r25CustomMap = ClassDesc.of("cn.game.games.net.game.manager.sample.R25CustomHashMap");
		ClassDesc r25Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R25ScannerRegressionManager");
		ClassDesc optionalDesc = ClassDesc.of("java.util.Optional");
		ClassDesc isoChronoDesc = ClassDesc.of("java.time.chrono.IsoChronology");
		ClassDesc localDateDesc = ClassDesc.of("java.time.LocalDate");
		ClassDesc predicateDesc = ClassDesc.of("java.util.function.Predicate");
		r25.put("cn/game/games/net/game/manager/sample/R25CustomHashMap", CF.build(r25CustomMap, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(hashMapDesc);
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC,
					code -> code.aload(0).invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
		}));
		r25.put("cn/game/games/net/game/manager/sample/R25ScannerRegressionManager", CF.build(r25Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("customSubMap", r25CustomMap, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("shortCircuitAndMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("sideEffectPrefixTernaryMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("dup2Pop2Map", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("mappingList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("filteringList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("flatMappingList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("helperCollectorList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("optionalOrElseMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("optionalOrElseGetMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r25Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			cb.withMethodBody("sideEffectPrefix", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
					code -> code.return_());
			cb.withMethodBody("buildUnsafeCollector", MethodTypeDesc.of(collectorDesc),
					ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
					code -> code.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc)).areturn());
			cb.withMethodBody("badChronoDateNow", MethodTypeDesc.of(localDateDesc), ClassFile.ACC_PUBLIC,
					code -> code.getstatic(isoChronoDesc, "INSTANCE", isoChronoDesc)
							.invokevirtual(isoChronoDesc, "dateNow", MethodTypeDesc.of(localDateDesc))
							.areturn());
			java.lang.constant.DirectMethodHandleDesc r25Meta = java.lang.constant.MethodHandleDesc.ofMethod(
					java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
					ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
					"metafactory",
					MethodTypeDesc.of(
							ClassDesc.of("java.lang.invoke.CallSite"),
							ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
							stringDesc,
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodHandle"),
							ClassDesc.of("java.lang.invoke.MethodType")));
			java.lang.constant.DynamicCallSiteDesc r25HashMapSup = java.lang.constant.DynamicCallSiteDesc.of(
					r25Meta, "get", MethodTypeDesc.of(supplierDesc),
					MethodTypeDesc.of(objectDesc),
					java.lang.constant.MethodHandleDesc.ofConstructor(hashMapDesc),
					MethodTypeDesc.of(hashMapDesc));
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_boolean, ConstantDescs.CD_boolean), ClassFile.ACC_PUBLIC,
					code -> {
						code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
						// 1. 自定义 HashMap 子类 final 字段
						code.aload(0).new_(r25CustomMap).dup()
								.invokespecial(r25CustomMap, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.putfield(r25Mgr, "customSubMap", r25CustomMap);
						// 2. Objects.requireNonNull(new HashMap<>(), (b1 && b2) ? "a" : "b")
						java.lang.classfile.Label andFalse = code.newLabel();
						java.lang.classfile.Label andEnd = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(1).ifeq(andFalse)
								.iload(2).ifeq(andFalse)
								.ldc("a").goto_(andEnd)
								.labelBinding(andFalse).ldc("b")
								.labelBinding(andEnd)
								.invokestatic(objectsDesc, "requireNonNull", MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc).putfield(r25Mgr, "shortCircuitAndMap", mapDesc);
						// 3. Objects.requireNonNull(new HashMap<>(), b1 ? (sideEffectPrefix(); b2 ? "a" : "b") : "c")
						java.lang.classfile.Label seOuterFalse = code.newLabel();
						java.lang.classfile.Label seInnerFalse = code.newLabel();
						java.lang.classfile.Label seEnd = code.newLabel();
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(1).ifeq(seOuterFalse)
								.invokestatic(r25Mgr, "sideEffectPrefix", MethodTypeDesc.of(ConstantDescs.CD_void))
								.iload(2).ifeq(seInnerFalse)
								.ldc("a").goto_(seEnd)
								.labelBinding(seInnerFalse).ldc("b").goto_(seEnd)
								.labelBinding(seOuterFalse).ldc("c")
								.labelBinding(seEnd)
								.invokestatic(objectsDesc, "requireNonNull", MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc).putfield(r25Mgr, "sideEffectPrefixTernaryMap", mapDesc);
						// 4. Objects.requireNonNull(new HashMap<>(), <含 long DUP2/POP2 计算后生成的字符串>)
						code.aload(0)
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.lconst_1().dup2().pop2().pop2()
								.ldc("after-dup2-pop2")
								.invokestatic(objectsDesc, "requireNonNull", MethodTypeDesc.of(objectDesc, objectDesc, stringDesc))
								.checkcast(mapDesc).putfield(r25Mgr, "dup2Pop2Map", mapDesc);
						// 5. Collectors.mapping / filtering / flatMapping / static collector helper
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.aconst_null()
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokestatic(collectorsDesc, "mapping", MethodTypeDesc.of(collectorDesc, functionDesc, collectorDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc).putfield(r25Mgr, "mappingList", listDesc);
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.aconst_null()
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokestatic(collectorsDesc, "filtering", MethodTypeDesc.of(collectorDesc, predicateDesc, collectorDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc).putfield(r25Mgr, "filteringList", listDesc);
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.aconst_null()
								.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
								.invokestatic(collectorsDesc, "flatMapping", MethodTypeDesc.of(collectorDesc, functionDesc, collectorDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc).putfield(r25Mgr, "flatMappingList", listDesc);
						code.aload(0)
								.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
								.invokestatic(r25Mgr, "buildUnsafeCollector", MethodTypeDesc.of(collectorDesc))
								.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
								.checkcast(listDesc).putfield(r25Mgr, "helperCollectorList", listDesc);
						// 6. Optional.orElse(new HashMap<>()) 与 Optional.orElseGet(HashMap::new)
						code.aload(0)
								.invokestatic(optionalDesc, "empty", MethodTypeDesc.of(optionalDesc))
								.new_(hashMapDesc).dup().invokespecial(hashMapDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
								.invokevirtual(optionalDesc, "orElse", MethodTypeDesc.of(objectDesc, objectDesc))
								.checkcast(mapDesc).putfield(r25Mgr, "optionalOrElseMap", mapDesc);
						code.aload(0)
								.invokestatic(optionalDesc, "empty", MethodTypeDesc.of(optionalDesc))
								.invokedynamic(r25HashMapSup)
								.invokevirtual(optionalDesc, "orElseGet", MethodTypeDesc.of(objectDesc, supplierDesc))
								.checkcast(mapDesc).putfield(r25Mgr, "optionalOrElseGetMap", mapDesc);
						code.return_();
					});
		}));
		List<ArchViolation> r25Violations = ArchitectureBytecodeScanner.scanInMemory(r25, Map.of());
		String r25Owner = "cn.game.games.net.game.manager.sample.R25ScannerRegressionManager";
		for (String expectedField : List.of(
				"customSubMap:", "shortCircuitAndMap:", "sideEffectPrefixTernaryMap:", "dup2Pop2Map:",
				"mappingList:", "filteringList:", "flatMappingList:", "helperCollectorList:",
				"optionalOrElseMap:", "optionalOrElseGetMap:")) {
			Assertions.assertTrue(hasRuleMemberTarget(r25Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					r25Owner, expectedField, "FINAL_MUTABLE_UNSAFE_CONTAINER"),
					"Round 25 静态扫描必须检出字段 " + expectedField + "，实际=" + r25Violations);
		}
		Assertions.assertTrue(hasRuleTarget(r25Violations, GuardRuleId.ARCH_FORBIDDEN_API,
				r25Owner, "IsoChronology.dateNow", ""),
				"java.time.chrono.IsoChronology.dateNow() 必须命中 ARCH_FORBIDDEN_API");

		// Round 26 P2-8 回归：IntStream 3 参 collect、Collector.of(HashMap::new, ...)、Collectors.teeing 与 Collectors.groupingByConcurrent
		Map<String, byte[]> r26 = new LinkedHashMap<>();
		ClassDesc r26Mgr = ClassDesc.of("cn.game.games.net.game.manager.sample.R26ScannerRegressionManager");
		ClassDesc intStreamDesc = ClassDesc.of("java.util.stream.IntStream");
		ClassDesc objIntConsumerDesc = ClassDesc.of("java.util.function.ObjIntConsumer");
		ClassDesc binaryOperatorDesc = ClassDesc.of("java.util.function.BinaryOperator");
		ClassDesc biFunctionDesc = ClassDesc.of("java.util.function.BiFunction");
		ClassDesc charArrayDesc = ClassDesc.of("java.util.stream.Collector$Characteristics").arrayType();
		r26.put("cn/game/games/net/game/manager/sample/R26ScannerRegressionManager", CF.build(r26Mgr, cb -> {
			cb.withFlags(ClassFile.ACC_PUBLIC);
			cb.withSuperclass(objectDesc);
			cb.withField("intStreamMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("collectorOfMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("teeingList", listDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("groupingConcurrentMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withField("groupingConcurrent1ArgMap", mapDesc, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
			cb.withMethodBody("getInstance", MethodTypeDesc.of(r26Mgr),
					ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> code.aconst_null().areturn());
			java.lang.constant.DirectMethodHandleDesc r26Meta = java.lang.constant.MethodHandleDesc.ofMethod(
					java.lang.constant.DirectMethodHandleDesc.Kind.STATIC,
					ClassDesc.of("java.lang.invoke.LambdaMetafactory"),
					"metafactory",
					MethodTypeDesc.of(
							ClassDesc.of("java.lang.invoke.CallSite"),
							ClassDesc.of("java.lang.invoke.MethodHandles$Lookup"),
							stringDesc,
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodType"),
							ClassDesc.of("java.lang.invoke.MethodHandle"),
							ClassDesc.of("java.lang.invoke.MethodType")));
			java.lang.constant.DynamicCallSiteDesc r26HashMapSup = java.lang.constant.DynamicCallSiteDesc.of(
					r26Meta, "get", MethodTypeDesc.of(supplierDesc),
					MethodTypeDesc.of(objectDesc),
					java.lang.constant.MethodHandleDesc.ofConstructor(hashMapDesc),
					MethodTypeDesc.of(hashMapDesc));
			cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, code -> {
				code.aload(0).invokespecial(objectDesc, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
				// 1. IntStream.empty().collect(HashMap::new, acc, comb)
				code.aload(0)
						.invokestatic(intStreamDesc, "empty", MethodTypeDesc.of(intStreamDesc))
						.invokedynamic(r26HashMapSup)
						.aconst_null()
						.aconst_null()
						.invokeinterface(intStreamDesc, "collect",
								MethodTypeDesc.of(objectDesc, supplierDesc, objIntConsumerDesc, biConsumerDesc))
						.checkcast(mapDesc).putfield(r26Mgr, "intStreamMap", mapDesc);
				// 2. Stream.empty().collect(Collector.of(HashMap::new, acc, comb, new Characteristics[0]))
				code.aload(0)
						.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
						.invokedynamic(r26HashMapSup)
						.aconst_null()
						.aconst_null()
						.aconst_null()
						.invokestatic(collectorDesc, "of",
								MethodTypeDesc.of(collectorDesc, supplierDesc, biConsumerDesc, binaryOperatorDesc, charArrayDesc))
						.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
						.checkcast(mapDesc).putfield(r26Mgr, "collectorOfMap", mapDesc);
				// 3. Stream.empty().collect(Collectors.teeing(Collectors.toList(), Collectors.toUnmodifiableList(), merger))
				code.aload(0)
						.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
						.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
						.invokestatic(collectorsDesc, "toUnmodifiableList", MethodTypeDesc.of(collectorDesc))
						.aconst_null()
						.invokestatic(collectorsDesc, "teeing",
								MethodTypeDesc.of(collectorDesc, collectorDesc, collectorDesc, biFunctionDesc))
						.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
						.checkcast(listDesc).putfield(r26Mgr, "teeingList", listDesc);
				// 4. Stream.empty().collect(Collectors.groupingByConcurrent(fn, Collectors.toList()))
				code.aload(0)
						.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
						.aconst_null()
						.invokestatic(collectorsDesc, "toList", MethodTypeDesc.of(collectorDesc))
						.invokestatic(collectorsDesc, "groupingByConcurrent",
								MethodTypeDesc.of(collectorDesc, functionDesc, collectorDesc))
						.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
						.checkcast(mapDesc).putfield(r26Mgr, "groupingConcurrentMap", mapDesc);
				// 5. Round 27 P2-1: 1 参 Stream.empty().collect(Collectors.groupingByConcurrent(fn))（默认 ArrayList 下游）
				code.aload(0)
						.invokestatic(streamDesc, "empty", MethodTypeDesc.of(streamDesc))
						.aconst_null()
						.invokestatic(collectorsDesc, "groupingByConcurrent",
								MethodTypeDesc.of(collectorDesc, functionDesc))
						.invokeinterface(streamDesc, "collect", MethodTypeDesc.of(objectDesc, collectorDesc))
						.checkcast(mapDesc).putfield(r26Mgr, "groupingConcurrent1ArgMap", mapDesc);
				code.return_();
			});
		}));
		List<ArchViolation> r26Violations = ArchitectureBytecodeScanner.scanInMemory(r26, Map.of());
		String r26Owner = "cn.game.games.net.game.manager.sample.R26ScannerRegressionManager";
		for (String expectedField : List.of("intStreamMap:", "collectorOfMap:", "teeingList:", "groupingConcurrentMap:", "groupingConcurrent1ArgMap:")) {
			Assertions.assertTrue(hasRuleMemberTarget(r26Violations, GuardRuleId.ARCH_STATELESS_SINGLETON,
					r26Owner, expectedField, "FINAL_MUTABLE_UNSAFE_CONTAINER"),
					"Round 26/27 静态扫描必须检出字段 " + expectedField + "，实际=" + r26Violations);
		}
	}

	/**
	 * 验证冻结基线单向不可逆棘轮收紧（{@link FrozenBaselineStore#tightenToActual}）：
	 * 清零项物理删除、部分减少项下调至实测值、存在超限违例时严禁反向扩容。
	 *
	 * @throws Exception 临时文件读写异常
	 */
	@Test
	public void testBaselineMonotonicTightenRemovesZeroLowersPartialAndBlocksExpansion() throws Exception {
		Path tempDir = Files.createTempDirectory("arch-ratchet-tighten-");
		try {
			Path baselineFile = tempDir.resolve("baseline.json");
			String initJson = """
					{
					  "schemaVersion": "1.0",
					  "entries": [
					    {
					      "ruleId": "ARCH_FORBIDDEN_API",
					      "ownerClass": "cn.game.demo.Alpha",
					      "memberSignature": "work()V",
					      "targetSymbol": "java/lang/System.currentTimeMillis:()J",
					      "maxAllowedCount": 3,
					      "reason": "历史存量冻结，禁止扩容"
					    },
					    {
					      "ruleId": "ARCH_FORBIDDEN_API",
					      "ownerClass": "cn.game.demo.Beta",
					      "memberSignature": "legacy()V",
					      "targetSymbol": "java/lang/System.out",
					      "maxAllowedCount": 2,
					      "reason": "历史存量冻结，禁止扩容"
					    }
					  ],
					  "approvedExempts": []
					}
					""";
			Files.writeString(baselineFile, initJson, StandardCharsets.UTF_8);
			FrozenBaselineStore store = FrozenBaselineStore.load(baselineFile);

			// Alpha 仅出现 1 次（应从 3 下调为 1），Beta 出现 0 次（应物理删除）
			ArchViolation oneAlpha = new ArchViolation(
					GuardRuleId.ARCH_FORBIDDEN_API,
					"cn.game.demo.Alpha",
					"work()V",
					"java/lang/System.currentTimeMillis:()J",
					"use DateUtil");
			FrozenBaselineStore.RatchetTightenResult res = store.tightenToActual(List.of(oneAlpha), baselineFile);
			Assertions.assertEquals(2, res.entriesBefore());
			Assertions.assertEquals(1, res.entriesAfter());
			Assertions.assertEquals(1, res.removedZeroEntries());
			Assertions.assertEquals(1, res.loweredEntries());

			FrozenBaselineStore reloaded = FrozenBaselineStore.load(baselineFile);
			Assertions.assertEquals(1, reloaded.getEntries().size());
			Assertions.assertEquals(1, reloaded.getEntries().get(0).maxAllowedCount());

			// 若违例数回升到 2（大于收紧后的 1），收紧器必须拒绝反向扩容
			IllegalStateException expandErr = Assertions.assertThrows(IllegalStateException.class,
					() -> reloaded.tightenToActual(List.of(oneAlpha, oneAlpha), baselineFile));
			Assertions.assertTrue(expandErr.getMessage().contains("RATCHET_EXPANSION_FORBIDDEN"),
					"存在超限新增违例时必须拒绝扩容: " + expandErr.getMessage());
		} finally {
			deleteDirectoryRecursively(tempDir);
		}
	}

	private static boolean hasRuleMemberTarget(
			List<ArchViolation> violations,
			GuardRuleId ruleId,
			String ownerClass,
			String memberSubstr,
			String targetSubstr) {
		for (ArchViolation v : violations) {
			if (v.ruleId() == ruleId
					&& v.ownerClass().equals(ownerClass)
					&& (memberSubstr.isEmpty() || v.memberSignature().contains(memberSubstr))
					&& (targetSubstr.isEmpty() || v.targetSymbol().contains(targetSubstr))) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasRuleTarget(
			List<ArchViolation> violations,
			GuardRuleId ruleId,
			String ownerClass,
			String targetSubstr1,
			String targetSubstr2) {
		for (ArchViolation v : violations) {
			if (v.ruleId() == ruleId
					&& v.ownerClass().equals(ownerClass)
					&& (v.targetSymbol().contains(targetSubstr1) || v.memberSignature().contains(targetSubstr1))
					&& (targetSubstr2.isEmpty() || v.targetSymbol().contains(targetSubstr2) || v.memberSignature().contains(targetSubstr2))) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasClassViolation(List<ArchViolation> violations, GuardRuleId ruleId, String ownerClass) {
		for (ArchViolation v : violations) {
			if (v.ruleId() == ruleId && v.ownerClass().equals(ownerClass)) {
				return true;
			}
		}
		return false;
	}

	private static Path resolveRepoRoot() {
		Path cursor = Path.of(".").toAbsolutePath().normalize();
		while (cursor != null) {
			if (Files.isDirectory(cursor.resolve("game")) && Files.isDirectory(cursor.resolve("core"))) {
				return cursor;
			}
			cursor = cursor.getParent();
		}
		return Path.of(".").toAbsolutePath().normalize();
	}

	private static String sha256Hex(byte[] bytes) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		return HexFormat.of().formatHex(digest.digest(bytes));
	}

	private static void deleteDirectoryRecursively(Path dir) {
		if (dir == null || !Files.exists(dir)) {
			return;
		}
		try (var stream = Files.walk(dir)) {
			stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				} catch (Exception e) {
					log.warn("清理测试临时文件失败 path={}", p, e);
				}
			});
		} catch (Exception e) {
			log.warn("遍历清理测试临时目录失败 dir={}", dir, e);
		}
	}
}
