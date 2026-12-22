package cn.game.games.core.guard;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;

import cn.game.protocol.protobuf.RewardMsg.RewardInfo;

/**
 * 奖励账本归一化工具。
 * 严格对齐 {@code RewardMsg.proto} 中 {@link RewardInfo} 的全部 20 个奖励子字段，
 * 将权威入账奖励、推送抵扣与业务回包响应统一折算为可精确比对的多重集账本。
 */
public final class RewardLedgerNormalizer {

	/** RewardInfo 的 Protobuf 全限定名 */
	private static final String REWARD_INFO_FULL_NAME = RewardInfo.getDescriptor().getFullName();

	private RewardLedgerNormalizer() {
	}

	/**
	 * 将一组 {@link RewardInfo} 累加归一化至目标账本 Map。
	 *
	 * @param rewards 待归一化奖励列表
	 * @param targetLedger 目标账本映射（RewardKey -> 累计数量）
	 */
	public static void accumulate(Collection<RewardInfo> rewards, Map<String, Long> targetLedger) {
		if (rewards == null || rewards.isEmpty() || targetLedger == null) {
			return;
		}
		for (RewardInfo info : rewards) {
			accumulateSingle(info, targetLedger);
		}
	}

	/**
	 * 将单个 {@link RewardInfo} 归一化并累加至目标账本。
	 *
	 * @param info 单个奖励对象，为 null 时忽略
	 * @param targetLedger 目标账本映射
	 */
	public static void accumulateSingle(RewardInfo info, Map<String, Long> targetLedger) {
		if (info == null || targetLedger == null) {
			return;
		}
		if (info.hasAsset()) {
			add(targetLedger, "ASSET:" + info.getAsset().getId(), info.getAsset().getCount());
		}
		if (info.hasItem()) {
			add(targetLedger, "ITEM:" + info.getItem().getId(), info.getItem().getCount());
		}
		if (info.hasRole()) {
			add(targetLedger, "ROLE:" + info.getRole().getConfigId(), 1L);
		}
		if (info.hasEquip()) {
			add(targetLedger, "EQUIP:" + info.getEquip().getConfigId(), 1L);
		}
		if (info.hasFashion()) {
			add(targetLedger, "FASHION:" + info.getFashion().getConfigId(), 1L);
		}
		if (info.hasGem()) {
			add(targetLedger, "GEM:" + info.getGem().getConfigId(), 1L);
		}
		if (info.hasDragon()) {
			add(targetLedger, "DRAGON:" + info.getDragon().getId(), 1L);
		}
		if (info.hasDragonSkill()) {
			add(targetLedger, "DRAGON_SKILL:" + info.getDragonSkill().getId(), 1L);
		}
		if (info.hasSword()) {
			add(targetLedger, "SWORD:" + info.getSword().getConfigId(), 1L);
		}
		if (info.hasMergeEquip()) {
			add(targetLedger, "MERGE_EQUIP:" + info.getMergeEquip().getId(), 1L);
		}
		if (info.hasHcHero()) {
			add(targetLedger, "HC_HERO:" + info.getHcHero().getConfigId(), 1L);
		}
		if (info.getHead() > 0) {
			add(targetLedger, "HEAD:" + info.getHead(), 1L);
		}
		if (info.getHeroSkin() > 0) {
			add(targetLedger, "HERO_SKIN:" + info.getHeroSkin(), 1L);
		}
		if (info.hasPet()) {
			add(targetLedger, "PET:" + info.getPet().getId(), 1L);
		}
		if (info.hasSecretscript()) {
			add(targetLedger, "SECRETSCRIPT:" + info.getSecretscript().getId(), 1L);
		}
		if (info.getHeadPortrait() > 0) {
			add(targetLedger, "HEAD_PORTRAIT:" + info.getHeadPortrait(), 1L);
		}
		if (info.getFigure() > 0) {
			add(targetLedger, "FIGURE:" + info.getFigure(), 1L);
		}
		if (info.hasDefenceSkin()) {
			add(targetLedger, "DEFENCE_SKIN:" + info.getDefenceSkin().getConfigId(), 1L);
		}
		if (info.getTitle() > 0) {
			add(targetLedger, "TITLE:" + info.getTitle(), 1L);
		}
		if (info.getChatBox() > 0) {
			add(targetLedger, "CHAT_BOX:" + info.getChatBox(), 1L);
		}
	}

	/**
	 * 递归提取任意 Protobuf 消息中的全部 {@link RewardInfo} 字段并归一化为新账本 Map。
	 *
	 * @param message 待解析的 Protobuf 响应或推送消息
	 * @return 归一化奖励账本映射
	 */
	public static Map<String, Long> extractFromMessage(Message message) {
		Map<String, Long> ledger = new LinkedHashMap<>();
		if (message == null) {
			return ledger;
		}
		extractRecursive(message, ledger);
		return ledger;
	}

	/**
	 * 判断给定 Protobuf 响应消息的顶层字段中是否明确定义了 {@link RewardInfo} 字段。
	 *
	 * @param descriptor 响应消息描述符
	 * @return true 表示存在至少一个顶层 RewardInfo 字段
	 */
	public static boolean hasTopLevelRewardInfoField(Descriptors.Descriptor descriptor) {
		if (descriptor == null) {
			return false;
		}
		for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
			if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE
					&& REWARD_INFO_FULL_NAME.equals(field.getMessageType().getFullName())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 递归判断给定 Protobuf 消息定义（含嵌套子消息字段）中是否包含至少一个 {@link RewardInfo} 字段。
	 *
	 * @param descriptor 响应消息描述符
	 * @return true 表示顶层或任意嵌套子消息包含 RewardInfo 字段
	 */
	public static boolean hasAnyRewardInfoField(Descriptors.Descriptor descriptor) {
		if (descriptor == null) {
			return false;
		}
		return hasAnyRewardInfoFieldRecursive(descriptor, new java.util.HashSet<>());
	}

	private static boolean hasAnyRewardInfoFieldRecursive(Descriptors.Descriptor descriptor, java.util.Set<String> visited) {
		String fullName = descriptor.getFullName();
		if (REWARD_INFO_FULL_NAME.equals(fullName)) {
			return true;
		}
		if (!visited.add(fullName)) {
			return false;
		}
		for (Descriptors.FieldDescriptor field : descriptor.getFields()) {
			if (field.getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
				continue;
			}
			Descriptors.Descriptor child = field.getMessageType();
			if (REWARD_INFO_FULL_NAME.equals(child.getFullName())) {
				return true;
			}
			if (hasAnyRewardInfoFieldRecursive(child, visited)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 从 {@code targetLedger} 中按项抵扣 {@code deduction}，扣至小于等于 0 的条目直接移除。
	 *
	 * @param targetLedger 待抵扣账本
	 * @param deduction 抵扣项账本
	 */
	public static void deduct(Map<String, Long> targetLedger, Map<String, Long> deduction) {
		if (targetLedger == null || targetLedger.isEmpty() || deduction == null || deduction.isEmpty()) {
			return;
		}
		for (Map.Entry<String, Long> entry : deduction.entrySet()) {
			String key = entry.getKey();
			long deductCount = entry.getValue() != null ? entry.getValue() : 0L;
			if (deductCount <= 0L) {
				continue;
			}
			Long existing = targetLedger.get(key);
			if (existing == null) {
				continue;
			}
			long remaining = existing - deductCount;
			if (remaining <= 0L) {
				targetLedger.remove(key);
			} else {
				targetLedger.put(key, remaining);
			}
		}
	}

	private static void extractRecursive(Message message, Map<String, Long> ledger) {
		if (message == null) {
			return;
		}
		if (message instanceof RewardInfo rewardInfo) {
			accumulateSingle(rewardInfo, ledger);
			return;
		}
		Map<Descriptors.FieldDescriptor, Object> allFields = message.getAllFields();
		for (Map.Entry<Descriptors.FieldDescriptor, Object> entry : allFields.entrySet()) {
			Descriptors.FieldDescriptor fd = entry.getKey();
			if (fd.getJavaType() != Descriptors.FieldDescriptor.JavaType.MESSAGE) {
				continue;
			}
			Object value = entry.getValue();
			if (fd.isRepeated() && value instanceof List<?> list) {
				for (Object elem : list) {
					if (elem instanceof Message nested) {
						extractRecursive(nested, ledger);
					}
				}
			} else if (value instanceof Message nested) {
				extractRecursive(nested, ledger);
			}
		}
	}

	private static void add(Map<String, Long> ledger, String key, long count) {
		if (count <= 0L) {
			return;
		}
		ledger.merge(key, count, Long::sum);
	}
}
