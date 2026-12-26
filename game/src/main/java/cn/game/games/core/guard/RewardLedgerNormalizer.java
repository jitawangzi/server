package cn.game.games.core.guard;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;

import cn.game.protocol.protobuf.RewardMsg.RewardInfo;

/**
 * 奖励账本归一化工具。
 * 严格对齐 {@code RewardMsg.proto} 中 {@link RewardInfo} 的全部 20 个奖励子字段，
 * 将权威入账奖励、推送抵扣与业务回包响应统一折算为可精确比对的多重集账本。
 */
public final class RewardLedgerNormalizer {

	private static final Logger log = LoggerFactory.getLogger(RewardLedgerNormalizer.class);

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
		accumulate(rewards, targetLedger, null);
	}

	/**
	 * 将一组 {@link RewardInfo} 累加归一化至目标账本 Map，并将负数奖励数量回调给调用方统一裁决。
	 *
	 * @param rewards 待归一化奖励列表
	 * @param targetLedger 目标账本映射（RewardKey -> 累计数量）
	 * @param negativeHandler 负数奖励回调（rewardKey, negativeCount），可为 null
	 */
	public static void accumulate(
			Collection<RewardInfo> rewards,
			Map<String, Long> targetLedger,
			BiConsumer<String, Long> negativeHandler) {
		if (rewards == null || rewards.isEmpty() || targetLedger == null) {
			return;
		}
		for (RewardInfo info : rewards) {
			accumulateSingle(info, targetLedger, negativeHandler);
		}
	}

	/**
	 * 将单个 {@link RewardInfo} 归一化并累加至目标账本。
	 *
	 * @param info 单个奖励对象，为 null 时忽略
	 * @param targetLedger 目标账本映射
	 */
	public static void accumulateSingle(RewardInfo info, Map<String, Long> targetLedger) {
		accumulateSingle(info, targetLedger, null);
	}

	/**
	 * 将单个 {@link RewardInfo} 归一化并累加至目标账本，并将负数奖励数量回调给调用方统一裁决。
	 *
	 * @param info 单个奖励对象，为 null 时忽略
	 * @param targetLedger 目标账本映射
	 * @param negativeHandler 负数奖励回调（rewardKey, negativeCount），可为 null
	 */
	public static void accumulateSingle(
			RewardInfo info,
			Map<String, Long> targetLedger,
			BiConsumer<String, Long> negativeHandler) {
		accumulateSingleInternal(info, targetLedger, null, negativeHandler);
	}

	private static void reportNegative(BiConsumer<String, Long> negativeHandler, String key, long count) {
		if (negativeHandler != null) {
			negativeHandler.accept(key, count);
		} else {
			log.warn("奖励标量 ID 为负数但未绑定违规回调，已忽略 rewardKey={}, count={}", key, count);
		}
	}

	/**
	 * 递归提取任意 Protobuf 消息中的全部 {@link RewardInfo} 字段并归一化为新账本 Map。
	 *
	 * @param message 待解析的 Protobuf 响应或推送消息
	 * @return 归一化奖励账本映射
	 */
	public static Map<String, Long> extractFromMessage(Message message) {
		return extractFromMessage(message, null);
	}

	/**
	 * 递归提取任意 Protobuf 消息中的全部 {@link RewardInfo} 字段并归一化为新账本 Map，
	 * 并将负数奖励数量回调给调用方统一裁决。
	 *
	 * @param message 待解析的 Protobuf 响应或推送消息
	 * @param negativeHandler 负数奖励回调（rewardKey, negativeCount），可为 null
	 * @return 归一化奖励账本映射
	 */
	public static Map<String, Long> extractFromMessage(Message message, BiConsumer<String, Long> negativeHandler) {
		Map<String, Long> ledger = new LinkedHashMap<>();
		if (message == null) {
			return ledger;
		}
		extractRecursive(message, ledger, null, negativeHandler);
		return ledger;
	}

	/**
	 * 递归提取任意 Protobuf 消息中的全部 {@link RewardInfo} 字段至目标账本并维护精确 {@link java.math.BigInteger} 溢出映射。
	 *
	 * @param message 待解析的 Protobuf 响应或推送消息
	 * @param targetLedger 目标长整型账本
	 * @param overflowExact 仅在溢出时写入的精确映射（可为 null）
	 * @param negativeHandler 负数奖励回调（rewardKey, negativeCount），可为 null
	 */
	public static void extractFromMessageWithExact(
			Message message,
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> overflowExact,
			BiConsumer<String, Long> negativeHandler) {
		if (message == null || targetLedger == null) {
			return;
		}
		extractRecursive(message, targetLedger, overflowExact, negativeHandler);
	}

	/** 按 Protobuf 描述符缓存是否包含 RewardInfo 字段（避免非生产高并发/矩阵扫描重复全图 DFS） */
	private static final java.util.concurrent.ConcurrentHashMap<Descriptors.Descriptor, Boolean> HAS_REWARD_INFO_FIELD_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();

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
		return HAS_REWARD_INFO_FIELD_CACHE.computeIfAbsent(descriptor,
				d -> hasAnyRewardInfoFieldRecursive(d, new java.util.HashSet<>()));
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
		deductExact(targetLedger, null, deduction, null);
	}

	/**
	 * 带精确 {@link java.math.BigInteger} 溢出追踪的账本抵扣，防止入账或抵扣超过 {@link Long#MAX_VALUE} 时饱和钳制掩盖真实漏填。
	 *
	 * @param targetLedger 待抵扣饱和长整型账本
	 * @param targetOverflowExact 待抵扣账本溢出时的精确值映射（可为 null）
	 * @param deduction 抵扣项账本
	 * @param deductionOverflowExact 抵扣项溢出时的精确值映射（可为 null）
	 */
	public static void deductExact(
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> targetOverflowExact,
			Map<String, Long> deduction,
			Map<String, java.math.BigInteger> deductionOverflowExact) {
		if (targetLedger == null || targetLedger.isEmpty() || deduction == null || deduction.isEmpty()) {
			return;
		}
		for (Map.Entry<String, Long> entry : deduction.entrySet()) {
			String key = entry.getKey();
			long deductCount = entry.getValue() != null ? entry.getValue() : 0L;
			java.math.BigInteger exactDeduct = deductionOverflowExact != null ? deductionOverflowExact.get(key) : null;
			if (exactDeduct == null && deductCount <= 0L) {
				continue;
			}
			Long existing = targetLedger.get(key);
			if (existing == null) {
				continue;
			}
			java.math.BigInteger exactExisting = targetOverflowExact != null ? targetOverflowExact.get(key) : null;
			if (exactExisting != null || exactDeduct != null) {
				java.math.BigInteger lhs = exactExisting != null ? exactExisting : java.math.BigInteger.valueOf(existing);
				java.math.BigInteger rhs = exactDeduct != null ? exactDeduct : java.math.BigInteger.valueOf(deductCount);
				java.math.BigInteger rem = lhs.subtract(rhs);
				if (rem.signum() <= 0) {
					targetLedger.remove(key);
					if (targetOverflowExact != null) {
						targetOverflowExact.remove(key);
					}
				} else if (rem.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) <= 0) {
					targetLedger.put(key, rem.longValue());
					if (targetOverflowExact != null) {
						targetOverflowExact.remove(key);
					}
				} else {
					targetLedger.put(key, Long.MAX_VALUE);
					if (targetOverflowExact != null) {
						targetOverflowExact.put(key, rem);
					}
				}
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

	private static final int MAX_EXTRACT_DEPTH = 32;

	private static void extractRecursive(
			Message message,
			Map<String, Long> ledger,
			Map<String, java.math.BigInteger> overflowExact,
			BiConsumer<String, Long> negativeHandler) {
		extractRecursive(message, ledger, overflowExact, negativeHandler, 0);
	}

	private static void extractRecursive(
			Message message,
			Map<String, Long> ledger,
			Map<String, java.math.BigInteger> overflowExact,
			BiConsumer<String, Long> negativeHandler,
			int depth) {
		if (message == null) {
			return;
		}
		if (depth > MAX_EXTRACT_DEPTH) {
			log.warn("奖励协议递归提取超过最大深度上限 depth={} type={}", depth, message.getDescriptorForType().getFullName());
			return;
		}
		if (message instanceof RewardInfo rewardInfo) {
			accumulateSingleInternal(rewardInfo, ledger, overflowExact, negativeHandler);
			return;
		}
		if (REWARD_INFO_FULL_NAME.equals(message.getDescriptorForType().getFullName())) {
			try {
				accumulateSingleInternal(RewardInfo.parseFrom(message.toByteArray()), ledger, overflowExact, negativeHandler);
			} catch (com.google.protobuf.InvalidProtocolBufferException e) {
				log.warn("解析 DynamicMessage 形态的 RewardInfo 失败", e);
			}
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
						extractRecursive(nested, ledger, overflowExact, negativeHandler, depth + 1);
					}
				}
			} else if (value instanceof Message nested) {
				extractRecursive(nested, ledger, overflowExact, negativeHandler, depth + 1);
			}
		}
	}

	/**
	 * 将源账本（含可选 {@link java.math.BigInteger} 精确溢出表）全部精确合并到目标账本。
	 *
	 * @param targetLedger 目标饱和长整型账本
	 * @param targetOverflowExact 目标精确溢出映射
	 * @param deltaLedger 增量长整型账本
	 * @param deltaOverflowExact 增量精确溢出映射（可为 null）
	 */
	public static void mergeAllExact(
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> targetOverflowExact,
			Map<String, Long> deltaLedger,
			Map<String, java.math.BigInteger> deltaOverflowExact) {
		if (targetLedger == null || deltaLedger == null || deltaLedger.isEmpty()) {
			return;
		}
		for (Map.Entry<String, Long> entry : deltaLedger.entrySet()) {
			String key = entry.getKey();
			java.math.BigInteger exactDelta = deltaOverflowExact != null ? deltaOverflowExact.get(key) : null;
			if (exactDelta != null) {
				if (exactDelta.signum() <= 0) {
					continue;
				}
				java.math.BigInteger existingExact = targetOverflowExact != null ? targetOverflowExact.get(key) : null;
				java.math.BigInteger prev = existingExact != null
						? existingExact
						: java.math.BigInteger.valueOf(targetLedger.getOrDefault(key, 0L));
				java.math.BigInteger sum = prev.add(exactDelta);
				if (targetOverflowExact != null) {
					targetOverflowExact.put(key, sum);
				}
				targetLedger.put(key, Long.MAX_VALUE);
			} else {
				long delta = entry.getValue() != null ? entry.getValue() : 0L;
				mergeExact(targetLedger, targetOverflowExact, key, delta);
			}
		}
	}

	/**
	 * 饱和加法：防止超大额 {@code AssetInfo.count} 累加溢出回绕为负数而反转奖励守恒判定。
	 *
	 * @param a 加数 a
	 * @param b 加数 b
	 * @return 饱和后的非负长整型和
	 */
	public static long saturatedSum(long a, long b) {
		if (a > 0L && b > Long.MAX_VALUE - a) {
			return Long.MAX_VALUE;
		}
		if (a < 0L && b < Long.MIN_VALUE - a) {
			return Long.MIN_VALUE;
		}
		return a + b;
	}

	/**
	 * 精确累加奖励账本：常规非溢出路径零额外分配；一旦某键发生 {@code long} 上溢，
	 * 将精确值写入 {@code overflowExact} 供守恒校验器避免 {@code Long.MAX_VALUE} 钳制掩盖真实超发。
	 *
	 * @param ledger 目标饱和长整型账本
	 * @param overflowExact 仅在溢出时写入的精确 BigInteger 映射
	 * @param key 奖励归一化键
	 * @param delta 非负增量
	 */
	public static void mergeExact(
			Map<String, Long> ledger,
			Map<String, java.math.BigInteger> overflowExact,
			String key,
			long delta) {
		if (ledger == null || key == null || delta <= 0L) {
			return;
		}
		java.math.BigInteger existingExact = overflowExact != null ? overflowExact.get(key) : null;
		if (existingExact != null) {
			overflowExact.put(key, existingExact.add(java.math.BigInteger.valueOf(delta)));
			ledger.put(key, Long.MAX_VALUE);
			return;
		}
		Long prevObj = ledger.get(key);
		long prev = prevObj != null ? prevObj : 0L;
		if (prev > 0L && delta > Long.MAX_VALUE - prev) {
			if (overflowExact != null) {
				overflowExact.put(key, java.math.BigInteger.valueOf(prev).add(java.math.BigInteger.valueOf(delta)));
			}
			ledger.put(key, Long.MAX_VALUE);
		} else {
			ledger.put(key, prev + delta);
		}
	}

	/**
	 * 累加一组 {@link RewardInfo} 至目标账本，并在发生 {@code long} 上溢时维护精确 {@link java.math.BigInteger} 账本。
	 *
	 * @param rewards 待归一化奖励列表
	 * @param targetLedger 目标长整型账本
	 * @param overflowExact 仅在溢出时写入的精确映射
	 * @param negativeHandler 负数回调
	 */
	public static void accumulateWithExact(
			Collection<RewardInfo> rewards,
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> overflowExact,
			BiConsumer<String, Long> negativeHandler) {
		if (rewards == null || rewards.isEmpty() || targetLedger == null) {
			return;
		}
		for (RewardInfo info : rewards) {
			accumulateSingleInternal(info, targetLedger, overflowExact, negativeHandler);
		}
	}

	private static void accumulateSingleInternal(
			RewardInfo info,
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> overflowExact,
			BiConsumer<String, Long> negativeHandler) {
		if (info == null || targetLedger == null) {
			return;
		}
		if (info.hasAsset()) {
			int assetId = info.getAsset().getId();
			if (assetId < 0) {
				reportNegative(negativeHandler, "ASSET:" + assetId, assetId);
			} else {
				addExact(targetLedger, overflowExact, "ASSET:" + assetId, info.getAsset().getCount(), negativeHandler);
			}
		}
		if (info.hasItem()) {
			int itemId = info.getItem().getId();
			if (itemId < 0) {
				reportNegative(negativeHandler, "ITEM:" + itemId, itemId);
			} else {
				addExact(targetLedger, overflowExact, "ITEM:" + itemId, info.getItem().getCount(), negativeHandler);
			}
		}
		if (info.hasRole()) {
			addEntityReward(targetLedger, overflowExact, "ROLE", info.getRole().getConfigId(), negativeHandler);
		}
		if (info.hasEquip()) {
			addEntityReward(targetLedger, overflowExact, "EQUIP", info.getEquip().getConfigId(), negativeHandler);
		}
		if (info.hasFashion()) {
			addEntityReward(targetLedger, overflowExact, "FASHION", info.getFashion().getConfigId(), negativeHandler);
		}
		if (info.hasGem()) {
			addEntityReward(targetLedger, overflowExact, "GEM", info.getGem().getConfigId(), negativeHandler);
		}
		if (info.hasDragon()) {
			addEntityReward(targetLedger, overflowExact, "DRAGON", info.getDragon().getId(), negativeHandler);
		}
		if (info.hasDragonSkill()) {
			addEntityReward(targetLedger, overflowExact, "DRAGON_SKILL", info.getDragonSkill().getId(), negativeHandler);
		}
		if (info.hasSword()) {
			addEntityReward(targetLedger, overflowExact, "SWORD", info.getSword().getConfigId(), negativeHandler);
		}
		if (info.hasMergeEquip()) {
			addEntityReward(targetLedger, overflowExact, "MERGE_EQUIP", info.getMergeEquip().getId(), negativeHandler);
		}
		if (info.hasHcHero()) {
			addEntityReward(targetLedger, overflowExact, "HC_HERO", info.getHcHero().getConfigId(), negativeHandler);
		}
		if (info.getHead() > 0) {
			addExact(targetLedger, overflowExact, "HEAD:" + info.getHead(), 1L, negativeHandler);
		} else if (info.getHead() < 0) {
			reportNegative(negativeHandler, "HEAD:" + info.getHead(), info.getHead());
		}
		if (info.getHeroSkin() > 0) {
			addExact(targetLedger, overflowExact, "HERO_SKIN:" + info.getHeroSkin(), 1L, negativeHandler);
		} else if (info.getHeroSkin() < 0) {
			reportNegative(negativeHandler, "HERO_SKIN:" + info.getHeroSkin(), info.getHeroSkin());
		}
		if (info.hasPet()) {
			addEntityReward(targetLedger, overflowExact, "PET", info.getPet().getId(), negativeHandler);
		}
		if (info.hasSecretscript()) {
			addEntityReward(targetLedger, overflowExact, "SECRETSCRIPT", info.getSecretscript().getId(), negativeHandler);
		}
		if (info.getHeadPortrait() > 0) {
			addExact(targetLedger, overflowExact, "HEAD_PORTRAIT:" + info.getHeadPortrait(), 1L, negativeHandler);
		} else if (info.getHeadPortrait() < 0) {
			reportNegative(negativeHandler, "HEAD_PORTRAIT:" + info.getHeadPortrait(), info.getHeadPortrait());
		}
		if (info.getFigure() > 0) {
			addExact(targetLedger, overflowExact, "FIGURE:" + info.getFigure(), 1L, negativeHandler);
		} else if (info.getFigure() < 0) {
			reportNegative(negativeHandler, "FIGURE:" + info.getFigure(), info.getFigure());
		}
		if (info.hasDefenceSkin()) {
			addEntityReward(targetLedger, overflowExact, "DEFENCE_SKIN", info.getDefenceSkin().getConfigId(), negativeHandler);
		}
		if (info.getTitle() > 0) {
			addExact(targetLedger, overflowExact, "TITLE:" + info.getTitle(), 1L, negativeHandler);
		} else if (info.getTitle() < 0) {
			reportNegative(negativeHandler, "TITLE:" + info.getTitle(), info.getTitle());
		}
		if (info.getChatBox() > 0) {
			addExact(targetLedger, overflowExact, "CHAT_BOX:" + info.getChatBox(), 1L, negativeHandler);
		} else if (info.getChatBox() < 0) {
			reportNegative(negativeHandler, "CHAT_BOX:" + info.getChatBox(), info.getChatBox());
		}
	}

	private static void addEntityReward(
			Map<String, Long> targetLedger,
			Map<String, java.math.BigInteger> overflowExact,
			String prefix,
			long entityConfigId,
			BiConsumer<String, Long> negativeHandler) {
		String key = prefix + ":" + entityConfigId;
		if (entityConfigId < 0L) {
			reportNegative(negativeHandler, key, entityConfigId);
			return;
		}
		addExact(targetLedger, overflowExact, key, 1L, negativeHandler);
	}

	private static void addExact(
			Map<String, Long> ledger,
			Map<String, java.math.BigInteger> overflowExact,
			String key,
			long count,
			BiConsumer<String, Long> negativeHandler) {
		if (count == 0L) {
			return;
		}
		if (count < 0L) {
			if (negativeHandler != null) {
				negativeHandler.accept(key, count);
			} else {
				log.warn("奖励数量为负数但未绑定违规回调，已忽略 rewardKey={}, count={}", key, count);
			}
			return;
		}
		mergeExact(ledger, overflowExact, key, count);
	}
}
