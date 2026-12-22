package cn.game.games.core.guard.arch;

/**
 * 单条静态字节码架构违规记录。
 *
 * @param ruleId 命中的架构规则标识
 * @param ownerClass 违规所属类全限定名
 * @param memberSignature 违规所在方法或字段签名
 * @param targetSymbol 违规引用的目标符号或说明
 * @param remediationHint 本工程标准替代方案与修复提示
 */
public record ArchViolation(
		GuardRuleId ruleId,
		String ownerClass,
		String memberSignature,
		String targetSymbol,
		String remediationHint) {

	/**
	 * 生成用于冻结基线精确匹配的四元组唯一键。
	 *
	 * @return 规范化指纹键
	 */
	public String fingerprintKey() {
		return ruleId.name() + "|" + ownerClass + "|" + memberSignature + "|" + targetSymbol;
	}
}
