package cn.game.games.net.game.gm.hotupdate;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import cn.game.core.exception.LogicException;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * 内存有界字节码热更新快照与 LIFO 批次历史管理器（由外层 {@link CodeHotUpdateManager} 的 {@code ReentrantLock} 串行保护）。
 * <p>
 * 核心不变量：
 * <ul>
 *   <li>每个目标类首次热更前捕获的原始字节码作为 {@code baseline} 永久锁定，绝不淘汰；</li>
 *   <li>按批次维护 LIFO 栈；单类中间历史版本超 {@code maxHistoryPerClass}（默认 5）或全局中间缓存超
 *       {@code maxSnapshotCacheBytes}（默认 32MB）时优先淘汰最旧中间版本，永不淘汰 {@code baseline}；</li>
 *   <li>{@code rollbackByTxId(txId)} 强制校验 {@code txId} 位于受影响全部类的栈顶（防止乱序覆盖更新事务）；</li>
 *   <li>回滚操作采用两阶段（{@code plan -> redefineClasses -> commit}）且不压入新的前向版本，杜绝 v1&lt;-&gt;v2 乒乓。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public class HotUpdateSnapshotStore {

	private final AtomicLong revisionCounter = new AtomicLong(0L);
	private final Map<String, ClassBaseline> baselines = new LinkedHashMap<>();
	private final Map<String, ClassCurrentState> currentStates = new LinkedHashMap<>();
	private final Deque<BatchRecord> batchStack = new ArrayDeque<>();
	private long intermediateCacheBytes = 0L;

	/**
	 * 永久锁定的类初始基线。
	 */
	public static final class ClassBaseline {
		private final String className;
		private final byte[] bytes;
		private final String sha256;
		private final long capturedAtEpochMs;

		ClassBaseline(String className, byte[] bytes, String sha256, long capturedAtEpochMs) {
			this.className = className;
			this.bytes = bytes.clone();
			this.sha256 = sha256;
			this.capturedAtEpochMs = capturedAtEpochMs;
		}

		public String getClassName() {
			return className;
		}

		public byte[] copyBytes() {
			return bytes.clone();
		}

		public String getSha256() {
			return sha256;
		}

		public long getCapturedAtEpochMs() {
			return capturedAtEpochMs;
		}
	}

	/**
	 * 当前在 JVM 中生效的类字节码状态（若已回滚至基线则与 baseline 一致）。
	 */
	private static final class ClassCurrentState {
		private byte[] bytes;
		private String sha256;
		private boolean modifiedFromBaseline;

		ClassCurrentState(byte[] bytes, String sha256, boolean modifiedFromBaseline) {
			this.bytes = bytes.clone();
			this.sha256 = sha256;
			this.modifiedFromBaseline = modifiedFromBaseline;
		}
	}

	/**
	 * 单批次中单个类的变更快照。
	 */
	public static final class ClassRevisionEntry {
		private final String className;
		private final byte[] previousBytes;
		private final String previousSha256;
		private final byte[] appliedBytes;
		private final String appliedSha256;

		public ClassRevisionEntry(
				String className,
				byte[] previousBytes,
				String previousSha256,
				byte[] appliedBytes,
				String appliedSha256) {
			this.className = className;
			this.previousBytes = previousBytes.clone();
			this.previousSha256 = previousSha256;
			this.appliedBytes = appliedBytes.clone();
			this.appliedSha256 = appliedSha256;
		}

		public String getClassName() {
			return className;
		}

		public byte[] copyPreviousBytes() {
			return previousBytes.clone();
		}

		public String getPreviousSha256() {
			return previousSha256;
		}

		public byte[] copyAppliedBytes() {
			return appliedBytes.clone();
		}

		public String getAppliedSha256() {
			return appliedSha256;
		}

		long estimatedBytes() {
			return (long) previousBytes.length + (long) appliedBytes.length;
		}
	}

	/**
	 * 单个热更新事务批次记录。
	 */
	public static final class BatchRecord {
		private final String txId;
		private final long revisionId;
		private final String artifactName;
		private final String artifactSha256;
		private final String operator;
		private final String reason;
		private final long appliedAtEpochMs;
		private final Map<String, ClassRevisionEntry> classes;

		BatchRecord(
				String txId,
				long revisionId,
				String artifactName,
				String artifactSha256,
				String operator,
				String reason,
				long appliedAtEpochMs,
				Map<String, ClassRevisionEntry> classes) {
			this.txId = txId;
			this.revisionId = revisionId;
			this.artifactName = artifactName;
			this.artifactSha256 = artifactSha256;
			this.operator = operator != null ? operator : "";
			this.reason = reason != null ? reason : "";
			this.appliedAtEpochMs = appliedAtEpochMs;
			this.classes = Collections.unmodifiableMap(new LinkedHashMap<>(classes));
		}

		public String getTxId() {
			return txId;
		}

		public long getRevisionId() {
			return revisionId;
		}

		public String getArtifactName() {
			return artifactName;
		}

		public String getArtifactSha256() {
			return artifactSha256;
		}

		public String getOperator() {
			return operator;
		}

		public String getReason() {
			return reason;
		}

		public long getAppliedAtEpochMs() {
			return appliedAtEpochMs;
		}

		public Map<String, ClassRevisionEntry> getClasses() {
			return classes;
		}

		long estimatedBytes() {
			long sum = 0L;
			for (ClassRevisionEntry e : classes.values()) {
				sum += e.estimatedBytes();
			}
			return sum;
		}

		public Map<String, Object> toMetadataMap() {
			Map<String, Object> map = new LinkedHashMap<>();
			map.put("txId", txId);
			map.put("revisionId", revisionId);
			map.put("artifactName", artifactName);
			map.put("artifactSha256", artifactSha256);
			map.put("operator", operator);
			map.put("reason", reason);
			map.put("appliedAtEpochMs", appliedAtEpochMs);
			map.put("classCount", classes.size());
			List<Map<String, Object>> clsList = new ArrayList<>(classes.size());
			for (ClassRevisionEntry entry : classes.values()) {
				Map<String, Object> cm = new LinkedHashMap<>();
				cm.put("className", entry.getClassName());
				cm.put("previousSha256", entry.getPreviousSha256());
				cm.put("appliedSha256", entry.getAppliedSha256());
				clsList.add(cm);
			}
			map.put("classes", clsList);
			return map;
		}
	}

	/**
	 * 回滚执行计划（仅在 {@code redefineClasses} 成功后调用 {@link #commitRollback(RollbackPlan)} 提交状态）。
	 */
	public static final class RollbackPlan {
		public enum Kind {
			TX, PREVIOUS, BASELINE
		}

		private final Kind kind;
		private final BatchRecord targetBatch;
		private final Map<String, byte[]> targetBytesByClass;
		private final Map<String, String> targetSha256ByClass;

		RollbackPlan(Kind kind, BatchRecord targetBatch, Map<String, byte[]> targetBytesByClass,
				Map<String, String> targetSha256ByClass) {
			this.kind = kind;
			this.targetBatch = targetBatch;
			this.targetBytesByClass = Collections.unmodifiableMap(targetBytesByClass);
			this.targetSha256ByClass = Collections.unmodifiableMap(targetSha256ByClass);
		}

		public Kind getKind() {
			return kind;
		}

		public BatchRecord getTargetBatch() {
			return targetBatch;
		}

		public Map<String, byte[]> getTargetBytesByClass() {
			return targetBytesByClass;
		}

		public Map<String, String> getTargetSha256ByClass() {
			return targetSha256ByClass;
		}
	}

	/**
	 * 若目标类尚未记录永久基线，则记录初始基线字节码（不会创建前向热更批次）。
	 */
	public void recordBaselineIfAbsent(String className, byte[] baselineBytes, String baselineSha256) {
		if (!baselines.containsKey(className)) {
			baselines.put(className, new ClassBaseline(className, baselineBytes, baselineSha256, System.currentTimeMillis()));
			currentStates.put(className, new ClassCurrentState(baselineBytes, baselineSha256, false));
		}
	}

	public boolean hasBaseline(String className) {
		return baselines.containsKey(className);
	}

	public ClassBaseline getBaseline(String className) {
		return baselines.get(className);
	}

	public byte[] getCurrentBytes(String className) {
		ClassCurrentState state = currentStates.get(className);
		return state != null ? state.bytes.clone() : null;
	}

	public String getCurrentSha256(String className) {
		ClassCurrentState state = currentStates.get(className);
		return state != null ? state.sha256 : null;
	}

	public boolean hasBatch(String txId) {
		if (txId == null || txId.isBlank()) {
			return false;
		}
		for (BatchRecord record : batchStack) {
			if (txId.equals(record.getTxId())) {
				return true;
			}
		}
		return false;
	}

	public int getActiveBatchCount() {
		return batchStack.size();
	}

	public long getIntermediateCacheBytes() {
		return intermediateCacheBytes;
	}

	public Set<String> getModifiedClassNames() {
		Set<String> result = new LinkedHashSet<>();
		for (Map.Entry<String, ClassCurrentState> entry : currentStates.entrySet()) {
			if (entry.getValue().modifiedFromBaseline) {
				result.add(entry.getKey());
			}
		}
		return result;
	}

	/**
	 * 获取指定类的当前历史深度（存在于批次栈中的中间版本条数）。
	 */
	public int getHistoryDepthForClass(String className) {
		int count = 0;
		for (BatchRecord record : batchStack) {
			if (record.getClasses().containsKey(className)) {
				count++;
			}
		}
		return count;
	}

	/**
	 * 记录已成功生效的热更新批次，并按单类深度上限与全局字节上限淘汰最旧中间批次（永不淘汰 baseline）。
	 */
	public BatchRecord recordAppliedBatch(
			String txId,
			String artifactName,
			String artifactSha256,
			String operator,
			String reason,
			Map<String, ClassRevisionEntry> appliedClasses) {
		long revId = revisionCounter.incrementAndGet();
		BatchRecord batch = new BatchRecord(
				txId,
				revId,
				artifactName,
				artifactSha256,
				operator,
				reason,
				System.currentTimeMillis(),
				appliedClasses);

		for (ClassRevisionEntry entry : appliedClasses.values()) {
			String cls = entry.getClassName();
			if (!baselines.containsKey(cls)) {
				baselines.put(cls, new ClassBaseline(cls, entry.copyPreviousBytes(), entry.getPreviousSha256(),
						System.currentTimeMillis()));
			}
			ClassBaseline base = baselines.get(cls);
			boolean modified = !base.getSha256().equals(entry.getAppliedSha256());
			currentStates.put(cls, new ClassCurrentState(entry.copyAppliedBytes(), entry.getAppliedSha256(), modified));
		}

		batchStack.addFirst(batch);
		intermediateCacheBytes += batch.estimatedBytes();
		enforceRetentionLimits();
		return batch;
	}

	private void enforceRetentionLimits() {
		int maxHistoryPerClass = GmSecurityPolicy.resolveCodeHotUpdateMaxHistoryPerClass();
		long maxCacheBytes = GmSecurityPolicy.resolveCodeHotUpdateMaxSnapshotCacheBytes();

		// 1. 按单类最大历史深度淘汰最旧中间批次（至少保留最新 1 批）
		for (String className : new ArrayList<>(baselines.keySet())) {
			while (getHistoryDepthForClass(className) > maxHistoryPerClass && batchStack.size() > 1) {
				if (!evictOldestBatchTouching(className)) {
					break;
				}
			}
		}

		// 2. 按全局中间缓存字节上限淘汰最旧中间批次（永不淘汰 baseline，且至少保留最新 1 批）
		while (intermediateCacheBytes > maxCacheBytes && batchStack.size() > 1) {
			BatchRecord oldest = batchStack.pollLast();
			if (oldest == null) {
				break;
			}
			intermediateCacheBytes = Math.max(0L, intermediateCacheBytes - oldest.estimatedBytes());
		}
	}

	private boolean evictOldestBatchTouching(String className) {
		Iterator<BatchRecord> desc = batchStack.descendingIterator();
		while (desc.hasNext()) {
			BatchRecord candidate = desc.next();
			// 永不淘汰栈顶最新批次
			if (candidate == batchStack.peekFirst()) {
				return false;
			}
			if (candidate.getClasses().containsKey(className)) {
				desc.remove();
				intermediateCacheBytes = Math.max(0L, intermediateCacheBytes - candidate.estimatedBytes());
				return true;
			}
		}
		return false;
	}

	/**
	 * 规划按 {@code txId} 的批次原子回滚（强校验该批次位于受影响全部类的栈顶）。
	 *
	 * @param txId 事务 ID
	 * @return 回滚计划；若本地不存在该批次返回 {@code null}
	 */
	public RollbackPlan planRollbackByTxId(String txId) {
		BatchRecord target = null;
		for (BatchRecord record : batchStack) {
			if (txId.equals(record.getTxId())) {
				target = record;
				break;
			}
		}
		if (target == null) {
			return null;
		}
		// 强校验：在 target 之前（更靠近栈顶）的任意批次不得修改 target 所涉及的任何类
		for (BatchRecord newer : batchStack) {
			if (newer == target) {
				break;
			}
			for (String affectedClass : target.getClasses().keySet()) {
				if (newer.getClasses().containsKey(affectedClass)) {
					throw new LogicException(ErrorMsgEnum.request_parameter_error.getId(),
							"ROLLBACK_ORDER_CONFLICT: 批次 txId=" + txId + " 不在类 " + affectedClass
									+ " 的栈顶（已被更新批次 txId=" + newer.getTxId() + " 覆盖），请先回滚更新批次或回滚至基线");
				}
			}
		}
		return buildBatchRollbackPlan(RollbackPlan.Kind.TX, target);
	}

	/**
	 * 规划回滚栈顶最近一批热更新（PREVIOUS）。
	 *
	 * @return 回滚计划；若栈为空返回 {@code null}
	 */
	public RollbackPlan planRollbackPrevious() {
		BatchRecord top = batchStack.peekFirst();
		if (top == null) {
			return null;
		}
		return buildBatchRollbackPlan(RollbackPlan.Kind.PREVIOUS, top);
	}

	/**
	 * 规划将所有曾被热更新修改的类一次性恢复至永久基线（BASELINE）。
	 *
	 * @return 回滚计划；若当前全部类均已处于基线返回 {@code null}
	 */
	public RollbackPlan planRollbackBaseline() {
		Map<String, byte[]> targetBytes = new TreeMap<>();
		Map<String, String> targetShas = new TreeMap<>();
		for (Map.Entry<String, ClassCurrentState> entry : currentStates.entrySet()) {
			String className = entry.getKey();
			ClassBaseline baseline = baselines.get(className);
			if (baseline != null && (entry.getValue().modifiedFromBaseline || !baseline.getSha256().equals(entry.getValue().sha256))) {
				targetBytes.put(className, baseline.copyBytes());
				targetShas.put(className, baseline.getSha256());
			}
		}
		if (targetBytes.isEmpty()) {
			return null;
		}
		return new RollbackPlan(RollbackPlan.Kind.BASELINE, null, targetBytes, targetShas);
	}

	private RollbackPlan buildBatchRollbackPlan(RollbackPlan.Kind kind, BatchRecord target) {
		Map<String, byte[]> targetBytes = new TreeMap<>();
		Map<String, String> targetShas = new TreeMap<>();
		for (ClassRevisionEntry entry : target.getClasses().values()) {
			targetBytes.put(entry.getClassName(), entry.copyPreviousBytes());
			targetShas.put(entry.getClassName(), entry.getPreviousSha256());
		}
		return new RollbackPlan(kind, target, targetBytes, targetShas);
	}

	/**
	 * 在 JVM {@code redefineClasses} 成功后提交回滚状态（不压入新的前向版本）。
	 */
	public void commitRollback(RollbackPlan plan) {
		if (plan == null) {
			return;
		}
		if (plan.getKind() == RollbackPlan.Kind.BASELINE) {
			batchStack.clear();
			intermediateCacheBytes = 0L;
			for (Map.Entry<String, byte[]> entry : plan.getTargetBytesByClass().entrySet()) {
				String cls = entry.getKey();
				String sha = plan.getTargetSha256ByClass().get(cls);
				currentStates.put(cls, new ClassCurrentState(entry.getValue(), sha, false));
			}
			return;
		}

		BatchRecord target = plan.getTargetBatch();
		if (target != null && batchStack.remove(target)) {
			intermediateCacheBytes = Math.max(0L, intermediateCacheBytes - target.estimatedBytes());
		}
		for (Map.Entry<String, byte[]> entry : plan.getTargetBytesByClass().entrySet()) {
			String cls = entry.getKey();
			String sha = plan.getTargetSha256ByClass().get(cls);
			ClassBaseline baseline = baselines.get(cls);
			boolean modified = baseline == null || !baseline.getSha256().equals(sha);
			currentStates.put(cls, new ClassCurrentState(entry.getValue(), sha, modified));
		}
	}

	/**
	 * 返回脱敏后的批次历史元数据列表（最新优先，不含原始字节码）。
	 */
	public List<Map<String, Object>> listBatchMetadata() {
		List<Map<String, Object>> list = new ArrayList<>(batchStack.size());
		for (BatchRecord record : batchStack) {
			list.add(record.toMetadataMap());
		}
		return list;
	}

	/**
	 * 返回当前已修改类的摘要映射（{@code className -> {baselineSha256, currentSha256}}），不含原始字节码。
	 */
	public Map<String, Map<String, Object>> listModifiedClassSummary() {
		Map<String, Map<String, Object>> out = new TreeMap<>();
		for (Map.Entry<String, ClassCurrentState> entry : currentStates.entrySet()) {
			if (!entry.getValue().modifiedFromBaseline) {
				continue;
			}
			String cls = entry.getKey();
			ClassBaseline base = baselines.get(cls);
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("baselineSha256", base != null ? base.getSha256() : "");
			item.put("currentSha256", entry.getValue().sha256);
			item.put("historyDepth", getHistoryDepthForClass(cls));
			out.put(cls, item);
		}
		return out;
	}

	/**
	 * 清空所有内存快照（仅供单元测试隔离）。
	 */
	public void clearForTest() {
		baselines.clear();
		currentStates.clear();
		batchStack.clear();
		intermediateCacheBytes = 0L;
		revisionCounter.set(0L);
	}
}
