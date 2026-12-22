package cn.game.games.core.guard;

/**
 * 独立外部测试写入器（非 {@code BasePlayerModule} 子类且非模块 Nestmate）。
 * 用于验证字节码串行域守卫可拦截外部类直接读写同包模块的非 {@code private} 业务字段。
 */
final class ExternalModuleFieldWriter {

	private ExternalModuleFieldWriter() {
	}

	/**
	 * 直接写入目标模块的包私有业务字段。
	 *
	 * @param module 目标测试模块
	 * @param value 写入值
	 */
	static void writePkgField(RuntimeArchitectureGuardTest.NestedTargetModule module, int value) {
		module.pkgField = value;
	}
}
