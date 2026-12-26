package cn.game.games.core.guard.cleanroom;

import java.util.LinkedHashSet;
import java.util.Set;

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

	/**
	 * 归一化防御性拷贝（自动裁剪空白并剥离包前缀尾部多余的 {@code .*} 或 {@code .}，防止静默失配）。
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
			if (!trimmed.isEmpty()) {
				cleaned.add(trimmed);
			}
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
			while (s.endsWith(".*") || s.endsWith(".")) {
				if (s.endsWith(".*")) {
					s = s.substring(0, s.length() - 2).trim();
				} else {
					s = s.substring(0, s.length() - 1).trim();
				}
			}
			if (!s.isEmpty()) {
				cleaned.add(s);
			}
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
