package cn.game.games.net.game.gm.hotupdate;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.game.games.net.game.gm.hotupdate.ClassFileCompatibilityChecker.ClassStructureFingerprint;
import cn.game.games.net.game.gm.hotupdate.ClassFileCompatibilityChecker.CompatibilityReport;

/**
 * JDK 21 (ClassFile v65) 字节码结构兼容预检器正负样本测试 (A-004)。
 *
 * @author shuyongqiang
 */
@DisplayName("ClassFileCompatibilityCheckerTest JDK21 字节码结构兼容预检测试")
public class ClassFileCompatibilityCheckerTest {

	@TempDir
	Path tempDir;

	private final ClassFileCompatibilityChecker checker = new ClassFileCompatibilityChecker();

	@Test
	@DisplayName("1. 正向：普通类、内部类、Record、Sealed 类及保持签名的 Lambda 仅改方法体全部通过")
	public void testCompatibleMethodBodyChangesPass() throws Exception {
		// 1) 普通类 + 内部类 + 稳定 Lambda
		String fqcn = "cn.game.games.sample.NormalCalc";
		String srcV1 = """
				package cn.game.games.sample;
				import java.util.function.IntUnaryOperator;
				public class NormalCalc {
					public static final int CONST = 10;
					private int factor = 2;
					public int compute(int x) {
						IntUnaryOperator fn = v -> v + 1;
						return fn.applyAsInt(x) * factor;
					}
					public static class Inner {
						public String tag() { return "v1"; }
					}
				}
				""";
		String srcV2 = """
				package cn.game.games.sample;
				import java.util.function.IntUnaryOperator;
				public class NormalCalc {
					public static final int CONST = 10;
					private int factor = 2;
					public int compute(int x) {
						IntUnaryOperator fn = v -> v + 2;
						return fn.applyAsInt(x) * factor + 100;
					}
					public static class Inner {
						public String tag() { return "v2"; }
					}
				}
				""";
		Map<String, byte[]> v1 = HotUpdateTestCompiler.compile(tempDir.resolve("normal_v1"), Map.of(fqcn, srcV1));
		Map<String, byte[]> v2 = HotUpdateTestCompiler.compile(tempDir.resolve("normal_v2"), Map.of(fqcn, srcV2));

		ClassStructureFingerprint fp = checker.parse(v1.get("cn/game/games/sample/NormalCalc"));
		Assertions.assertEquals(65, fp.getMajorVersion());

		CompatibilityReport outerReport = checker.checkCompatibility(
				v1.get("cn/game/games/sample/NormalCalc"), v2.get("cn/game/games/sample/NormalCalc"));
		Assertions.assertTrue(outerReport.isCompatible(), "仅改方法体应兼容: " + outerReport.getErrors());
		Assertions.assertTrue(outerReport.getWarnings().stream().anyMatch(w -> w.contains("栈帧")));
		Assertions.assertFalse(outerReport.getWarnings().stream().anyMatch(w -> w.contains("CLINIT_CHANGED")));

		CompatibilityReport innerReport = checker.checkCompatibility(
				v1.get("cn/game/games/sample/NormalCalc$Inner"), v2.get("cn/game/games/sample/NormalCalc$Inner"));
		Assertions.assertTrue(innerReport.isCompatible(), "内部类仅改方法体应兼容: " + innerReport.getErrors());

		// 2) JDK 21 Record 仅改方法体
		String recName = "cn.game.games.sample.RewardRecord";
		byte[] recV1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("rec_v1"), recName, """
				package cn.game.games.sample;
				public record RewardRecord(int id, long count) {
					public long total() { return count; }
				}
				""");
		byte[] recV2 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("rec_v2"), recName, """
				package cn.game.games.sample;
				public record RewardRecord(int id, long count) {
					public long total() { return count * 2L; }
				}
				""");
		CompatibilityReport recReport = checker.checkCompatibility(recV1, recV2);
		Assertions.assertTrue(recReport.isCompatible(), "Record 仅改方法体应兼容: " + recReport.getErrors());

		// 3) JDK 21 Sealed 类仅改方法体
		String sealedName = "cn.game.games.sample.BaseSkill";
		String subName = "cn.game.games.sample.FireSkill";
		Map<String, byte[]> sealedV1 = HotUpdateTestCompiler.compile(tempDir.resolve("sealed_v1"), Map.of(
				sealedName, """
						package cn.game.games.sample;
						public sealed class BaseSkill permits FireSkill {
							public int power() { return 10; }
						}
						""",
				subName, """
						package cn.game.games.sample;
						public final class FireSkill extends BaseSkill {
						}
						"""));
		Map<String, byte[]> sealedV2 = HotUpdateTestCompiler.compile(tempDir.resolve("sealed_v2"), Map.of(
				sealedName, """
						package cn.game.games.sample;
						public sealed class BaseSkill permits FireSkill {
							public int power() { return 99; }
						}
						""",
				subName, """
						package cn.game.games.sample;
						public final class FireSkill extends BaseSkill {
						}
						"""));
		CompatibilityReport sealedReport = checker.checkCompatibility(
				sealedV1.get("cn/game/games/sample/BaseSkill"), sealedV2.get("cn/game/games/sample/BaseSkill"));
		Assertions.assertTrue(sealedReport.isCompatible(), "Sealed 类仅改方法体应兼容: " + sealedReport.getErrors());
	}

	@Test
	@DisplayName("2. 负向：魔数非法、超前主版本、未启用预览次版本 65535 全部精确拒绝")
	public void testHeaderValidationRejectsMalformedClassFiles() throws Exception {
		byte[] valid = HotUpdateTestCompiler.compileSingle(tempDir.resolve("hdr"), "cn.game.games.sample.Hdr", """
				package cn.game.games.sample;
				public class Hdr { public int a() { return 1; } }
				""");

		// 非法魔数
		byte[] badMagic = valid.clone();
		badMagic[0] = (byte) 0xDE;
		badMagic[1] = (byte) 0xAD;
		IllegalArgumentException magicEx = Assertions.assertThrows(IllegalArgumentException.class, () -> checker.parse(badMagic));
		Assertions.assertTrue(magicEx.getMessage().contains("INVALID_CLASSFILE_MAGIC"));

		// 超前主版本 (max + 1)
		byte[] futureMajor = valid.clone();
		int tooNew = checker.getMaxSupportedMajorVersion() + 1;
		futureMajor[6] = (byte) ((tooNew >>> 8) & 0xFF);
		futureMajor[7] = (byte) (tooNew & 0xFF);
		IllegalArgumentException majorEx = Assertions.assertThrows(IllegalArgumentException.class, () -> checker.parse(futureMajor));
		Assertions.assertTrue(majorEx.getMessage().contains("UNSUPPORTED_CLASSFILE_MAJOR_VERSION"));

		// 未启用 preview 时拒绝 minorVersion=65535
		byte[] previewBytes = valid.clone();
		previewBytes[4] = (byte) 0xFF;
		previewBytes[5] = (byte) 0xFF;
		ClassFileCompatibilityChecker strictNoPreview = new ClassFileCompatibilityChecker(65, false);
		IllegalArgumentException previewEx = Assertions.assertThrows(IllegalArgumentException.class,
				() -> strictNoPreview.parse(previewBytes));
		Assertions.assertTrue(previewEx.getMessage().contains("UNSUPPORTED_CLASSFILE_PREVIEW"));
	}

	@Test
	@DisplayName("3. 负向：增删字段/方法、改签名/修饰符、改父类/接口、改 Nest/Sealed/Record 及 Lambda 合成方法变化全部拒绝")
	public void testStructuralChangesRejected() throws Exception {
		String fqcn = "cn.game.games.sample.TargetSvc";
		byte[] base = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_base"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc implements Runnable {
					private int a;
					public void run() {}
					public int calc(int x) { return x + a; }
				}
				""");

		// 新增字段
		byte[] addField = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_add_f"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc implements Runnable {
					private int a;
					private int b;
					public void run() {}
					public int calc(int x) { return x + a + b; }
				}
				""");
		assertRejectedWith(base, addField, "FIELD_ADDED");

		// 删除字段
		byte[] delField = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_del_f"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc implements Runnable {
					public void run() {}
					public int calc(int x) { return x; }
				}
				""");
		assertRejectedWith(base, delField, "FIELD_REMOVED");

		// 修改方法签名
		byte[] sigChange = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_sig"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc implements Runnable {
					private int a;
					public void run() {}
					public long calc(int x) { return x + a; }
				}
				""");
		assertRejectedWith(base, sigChange, "METHOD_ADDED");

		// 修改方法修饰符
		byte[] modChange = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_mod"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc implements Runnable {
					private int a;
					public void run() {}
					protected int calc(int x) { return x + a; }
				}
				""");
		assertRejectedWith(base, modChange, "METHOD_ACCESS_CHANGED");

		// 修改接口
		byte[] ifaceChange = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_iface"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc {
					private int a;
					public void run() {}
					public int calc(int x) { return x + a; }
				}
				""");
		assertRejectedWith(base, ifaceChange, "INTERFACES_CHANGED");

		// 修改父类
		byte[] superChange = HotUpdateTestCompiler.compileSingle(tempDir.resolve("s_super"), fqcn, """
				package cn.game.games.sample;
				public class TargetSvc extends Thread implements Runnable {
					private int a;
					public void run() {}
					public int calc(int x) { return x + a; }
				}
				""");
		assertRejectedWith(base, superChange, "SUPERCLASS_CHANGED");

		// NestMembers 变化（新增内部类）
		byte[] nestV1 = HotUpdateTestCompiler.compile(tempDir.resolve("nest1"), Map.of("cn.game.games.sample.NestBox", """
				package cn.game.games.sample;
				public class NestBox {
					public static class A {}
				}
				""")).get("cn/game/games/sample/NestBox");
		byte[] nestV2 = HotUpdateTestCompiler.compile(tempDir.resolve("nest2"), Map.of("cn.game.games.sample.NestBox", """
				package cn.game.games.sample;
				public class NestBox {
					public static class A {}
					public static class B {}
				}
				""")).get("cn/game/games/sample/NestBox");
		assertRejectedWith(nestV1, nestV2, "NEST_MEMBERS_CHANGED");

		// PermittedSubclasses 变化（Sealed 类新增子类）
		byte[] sealV1 = HotUpdateTestCompiler.compile(tempDir.resolve("sp1"), Map.of(
				"cn.game.games.sample.SealBase", "package cn.game.games.sample; public sealed class SealBase permits SubA {}",
				"cn.game.games.sample.SubA", "package cn.game.games.sample; public final class SubA extends SealBase {}"))
				.get("cn/game/games/sample/SealBase");
		byte[] sealV2 = HotUpdateTestCompiler.compile(tempDir.resolve("sp2"), Map.of(
				"cn.game.games.sample.SealBase", "package cn.game.games.sample; public sealed class SealBase permits SubA, SubB {}",
				"cn.game.games.sample.SubA", "package cn.game.games.sample; public final class SubA extends SealBase {}",
				"cn.game.games.sample.SubB", "package cn.game.games.sample; public final class SubB extends SealBase {}"))
				.get("cn/game/games/sample/SealBase");
		assertRejectedWith(sealV1, sealV2, "PERMITTED_SUBCLASSES_CHANGED");

		// RecordComponents 变化
		byte[] rec1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("rc1"), "cn.game.games.sample.PairRec",
				"package cn.game.games.sample; public record PairRec(int a, int b) {}");
		byte[] rec2 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("rc2"), "cn.game.games.sample.PairRec",
				"package cn.game.games.sample; public record PairRec(int a, int b, int c) {}");
		assertRejectedWith(rec1, rec2, "RECORD_COMPONENTS_CHANGED");

		// Lambda 捕获变化导致合成方法签名变化
		byte[] lam1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("lam1"), "cn.game.games.sample.LamBox", """
				package cn.game.games.sample;
				import java.util.function.IntUnaryOperator;
				public class LamBox {
					public int apply(int x, int y) {
						IntUnaryOperator op = v -> v + 1;
						return op.applyAsInt(x);
					}
				}
				""");
		byte[] lam2 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("lam2"), "cn.game.games.sample.LamBox", """
				package cn.game.games.sample;
				import java.util.function.IntUnaryOperator;
				public class LamBox {
					public int apply(int x, int y) {
						IntUnaryOperator op = v -> v + y;
						return op.applyAsInt(x);
					}
				}
				""");
		assertRejectedWith(lam1, lam2, "LAMBDA_SYNTHETIC_METHOD");
	}

	@Test
	@DisplayName("4. 语义告警：static final 常量值变更与 <clinit> 变更精准告警")
	public void testConstantAndClinitWarnings() throws Exception {
		String fqcn = "cn.game.games.sample.ConstAndClinit";
		byte[] v1 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("cw1"), fqcn, """
				package cn.game.games.sample;
				public class ConstAndClinit {
					public static final int LIMIT = 100;
					public static int DYNAMIC;
					static { DYNAMIC = 1; }
					public int read() { return DYNAMIC; }
				}
				""");
		byte[] v2 = HotUpdateTestCompiler.compileSingle(tempDir.resolve("cw2"), fqcn, """
				package cn.game.games.sample;
				public class ConstAndClinit {
					public static final int LIMIT = 200;
					public static int DYNAMIC;
					static { DYNAMIC = 2; }
					public int read() { return DYNAMIC + 10; }
				}
				""");
		CompatibilityReport report = checker.checkCompatibility(v1, v2);
		Assertions.assertTrue(report.isCompatible(), "仅常量值与方法体/clinit 变化在结构上兼容: " + report.getErrors());
		Assertions.assertTrue(report.getWarnings().stream().anyMatch(w -> w.contains("STATIC_FINAL_CONSTANT_CHANGED")));
		Assertions.assertTrue(report.getWarnings().stream().anyMatch(w -> w.contains("CLINIT_CHANGED")));
		Assertions.assertTrue(report.getWarnings().stream().anyMatch(w -> w.contains("栈帧")));
	}

	private void assertRejectedWith(byte[] base, byte[] candidate, String expectedErrorToken) {
		CompatibilityReport report = checker.checkCompatibility(base, candidate);
		Assertions.assertFalse(report.isCompatible(), "应拒绝包含 " + expectedErrorToken + " 的不兼容字节码");
		Assertions.assertTrue(
				report.getErrors().stream().anyMatch(e -> e.contains(expectedErrorToken)),
				"期望错误包含 " + expectedErrorToken + "，实际=" + report.getErrors());
	}
}
