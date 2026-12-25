package cn.game.games.core.guard.cleanroom;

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
	 * 归一化防御性拷贝。
	 */
	public CleanRoomIsolationPolicy {
		forbiddenClasses = forbiddenClasses == null ? Set.of() : Set.copyOf(forbiddenClasses);
		forbiddenPackagePrefixes = forbiddenPackagePrefixes == null ? Set.of() : Set.copyOf(forbiddenPackagePrefixes);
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
