package cn.game.games.core.guard.cleanroom;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 双盲净室测试源码 AST 隔离校验策略。
 *
 * @param forbiddenClasses 被物理隔离的业务实现类全限定名集合（如 {@code cn.game.games.net.game.module.shop.ShopModule}）
 * @param forbiddenPackagePrefixes 被物理隔离的业务实现包前缀集合（如 {@code cn.game.games.net.game.module.shop}）
 * @param enforceProtocolBlackbox 是否强制协议黑盒边界（仅豁免 {@code ensureHandlerRegistered(..., XxxHandler::new)}）
 * @param enforceNonEmptyAssertions 是否强制每个测试方法与契约用例块必须包含至少一处断言
 */
public record CleanRoomIsolationPolicy(
		Set<String> forbiddenClasses,
		Set<String> forbiddenPackagePrefixes,
		boolean enforceProtocolBlackbox,
		boolean enforceNonEmptyAssertions) {

	/** 合法 Java 包前缀校验正则（拒绝裸 "*"、中间通配符或非法字符导致静默失配，P3-1） */
	private static final Pattern VALID_PACKAGE_PREFIX =
			Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*$");

	/**
	 * 归一化防御性拷贝（自动裁剪空白并剥离包前缀尾部多余的 {@code .*} 或 {@code .}，拒绝裸 {@code "*"} 等非法包前缀）。
	 */
	public CleanRoomIsolationPolicy {
		forbiddenClasses = normalizeClasses(forbiddenClasses);
		forbiddenPackagePrefixes = normalizePackagePrefixes(forbiddenPackagePrefixes);
	}

	private static Set<String> normalizeClasses(Set<String> raw) {
		if (raw == null || raw.isEmpty()) {
			return Set.of();
		}
		Set<String> cleaned = new LinkedHashSet<>();
		for (String entry : raw) {
			if (entry == null) {
				continue;
			}
			String trimmed = entry.trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			if (!VALID_PACKAGE_PREFIX.matcher(trimmed).matches()) {
				throw new IllegalArgumentException("非法的净室禁读类 FQCN 配置（不得含通配符、空白或非法字符）: '" + entry + "'");
			}
			cleaned.add(trimmed);
		}
		return Set.copyOf(cleaned);
	}

	private static Set<String> normalizePackagePrefixes(Set<String> raw) {
		if (raw == null || raw.isEmpty()) {
			return Set.of();
		}
		Set<String> cleaned = new LinkedHashSet<>();
		for (String entry : raw) {
			if (entry == null) {
				continue;
			}
			String s = entry.trim();
			if (s.isEmpty()) {
				continue;
			}
			while (s.endsWith(".*") || s.endsWith(".")) {
				if (s.endsWith(".*")) {
					s = s.substring(0, s.length() - 2).trim();
				} else {
					s = s.substring(0, s.length() - 1).trim();
				}
			}
			if (s.isEmpty() || !VALID_PACKAGE_PREFIX.matcher(s).matches()) {
				throw new IllegalArgumentException("非法的净室禁读包前缀配置（不得为裸通配符或含非法字符）: '" + entry + "'");
			}
			cleaned.add(s);
		}
		return Set.copyOf(cleaned);
	}

	/**
	 * 构建标准严格双盲净室策略（开启协议黑盒边界与非空断言强校验）。
	 *
	 * @param forbiddenClasses 禁读业务类全限定名集合
	 * @param forbiddenPackagePrefixes 禁读业务包前缀集合
	 * @return 严格净室校验策略
	 */
	public static CleanRoomIsolationPolicy strictBlackbox(
			Set<String> forbiddenClasses,
			Set<String> forbiddenPackagePrefixes) {
		return new CleanRoomIsolationPolicy(
				forbiddenClasses,
				forbiddenPackagePrefixes,
				true,
				true);
	}
}
