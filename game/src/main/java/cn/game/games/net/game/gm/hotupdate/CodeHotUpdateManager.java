package cn.game.games.net.game.gm.hotupdate;

import java.lang.instrument.ClassDefinition;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.hotupdate.ClassRedefiner;
import cn.game.core.hotupdate.HotUpdateInstrumentationBridge;
import cn.game.core.hotupdate.HotUpdateRuntimeState;
import cn.game.games.net.game.GameServer;
import cn.game.games.net.game.gm.GmSecurityPolicy;
import cn.game.games.net.game.gm.hotupdate.ClassFileCompatibilityChecker.CompatibilityReport;
import cn.game.games.net.game.gm.hotupdate.HotUpdateArtifactLoader.LoadedArtifact;
import cn.game.games.net.game.gm.hotupdate.HotUpdateArtifactLoader.LoadedClassEntry;
import cn.game.games.net.game.gm.hotupdate.HotUpdateSnapshotStore.BatchRecord;
import cn.game.games.net.game.gm.hotupdate.HotUpdateSnapshotStore.ClassRevisionEntry;
import cn.game.games.net.game.gm.hotupdate.HotUpdateSnapshotStore.RollbackPlan;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchClassLoader;
import cn.game.protocol.manual.ErrorMsgEnum;

/**
 * 单节点受控 JVM 字节码方法体热更新串行状态机。
 * <p>
 * 使用同一把 {@link ReentrantLock} 严格串行化 {@code dryRun}、{@code apply} 与 {@code rollback}：
 * <ul>
 *   <li>严格在宿主 {@code GameServer.class.getClassLoader()} 中通过 {@code getAllLoadedClasses()} 查找目标类（禁止 {@code Class.forName} 触发 {@code <clinit>}，排除二期 {@link HotRepairPatchClassLoader}）；</li>
 *   <li>首次热更前通过 {@code captureCurrentBytecode} 捕获并永久锁定 {@code baseline}（捕获失败直接 Fail-Closed 拒绝，严禁读取磁盘回退）；</li>
 *   <li>维护有界 TTL {@code abortedTxIds} 墓碑集（默认 10 分钟、上限 1024 条）：若超时补偿 {@code rollback(txId)} 先于迟到 {@code apply(txId)} 到达，立即登记墓碑并拦截迟到应用，彻底杜绝静默集群分裂。</li>
 * </ul>
 * </p>
 *
 * @author shuyongqiang
 */
public class CodeHotUpdateManager {

	private static final Logger log = LoggerFactory.getLogger(CodeHotUpdateManager.class);

	public static final long DEFAULT_TOMBSTONE_TTL_MS = 10L * 60L * 1000L;
	public static final int MAX_TOMBSTONE_ENTRIES = 1024;

	private static volatile CodeHotUpdateManager instance;

	private final ReentrantLock stateLock = new ReentrantLock();
	private final ClassRedefiner customRedefiner;
	private final HotUpdateArtifactLoader artifactLoader;
	private final ClassFileCompatibilityChecker compatibilityChecker;
	private final HotUpdateSnapshotStore snapshotStore;
	private final ClassLoader hostClassLoader;
	private final long tombstoneTtlMs;
	private final LinkedHashMap<String, Long> abortedTxIds = new LinkedHashMap<>();

	public CodeHotUpdateManager() {
		this(null, null, null, null, GameServer.class.getClassLoader(), DEFAULT_TOMBSTONE_TTL_MS);
	}

	public CodeHotUpdateManager(
			ClassRedefiner customRedefiner,
			HotUpdateArtifactLoader artifactLoader,
			ClassFileCompatibilityChecker compatibilityChecker,
			HotUpdateSnapshotStore snapshotStore,
			ClassLoader hostClassLoader,
			long tombstoneTtlMs) {
		this.customRedefiner = customRedefiner;
		this.compatibilityChecker = compatibilityChecker != null ? compatibilityChecker : new ClassFileCompatibilityChecker();
		this.artifactLoader = artifactLoader != null ? artifactLoader : new HotUpdateArtifactLoader(this.compatibilityChecker);
		this.snapshotStore = snapshotStore != null ? snapshotStore : new HotUpdateSnapshotStore();
		this.hostClassLoader = hostClassLoader != null ? hostClassLoader : GameServer.class.getClassLoader();
		this.tombstoneTtlMs = tombstoneTtlMs > 0 ? tombstoneTtlMs : DEFAULT_TOMBSTONE_TTL_MS;
	}

	public static CodeHotUpdateManager getInstance() {
		CodeHotUpdateManager current = instance;
		if (current == null) {
			synchronized (CodeHotUpdateManager.class) {
				current = instance;
				if (current == null) {
					current = new CodeHotUpdateManager();
					instance = current;
				}
			}
		}
		return current;
	}

	protected ClassRedefiner getRedefiner() {
		return customRedefiner != null ? customRedefiner : HotUpdateInstrumentationBridge.getActiveRedefiner();
	}

	public HotUpdateArtifactLoader getArtifactLoader() {
		return artifactLoader;
	}

	public HotUpdateSnapshotStore getSnapshotStore() {
		return snapshotStore;
	}

	/**
	 * 只读扫描受控目录候选热更新制品（不含物理目录路径泄漏，由调用方按 ADMIN 权限决定是否返回目录配置）。
	 */
	public List<Map<String, Object>> listAvailableArtifacts() {
		return artifactLoader.listAvailableArtifacts();
	}

	/**
	 * Phase 1：单节点 DryRun 结构兼容预检与基线摘要采集。
	 *
	 * @param artifactName 制品相对路径
	 * @param expectedSha256 预期 64 位小写 SHA-256
	 * @param operator 操作人
	 * @param reason 操作原因
	 * @return 节点预检结果 Map
	 */
	public Map<String, Object> dryRun(String artifactName, String expectedSha256, String operator, String reason) {
		String serverId = resolveCurrentServerId();
		stateLock.lock();
		try {
			ensureFeatureEnabled();
			ClassRedefiner redefiner = getRedefiner();
			if (redefiner == null || !redefiner.isAvailable()) {
				return failResult(serverId, "AGENT_UNAVAILABLE",
						"热更新 Agent 未挂载或 Instrumentation 不可用 (" + (redefiner != null ? redefiner.getStatusDetail() : "null") + ")");
			}

			LoadedArtifact artifact = artifactLoader.loadArtifact(artifactName, expectedSha256);
			Map<String, Class<?>> loadedByName = indexHostLoadedClasses(redefiner);

			List<Map<String, Object>> classReports = new ArrayList<>(artifact.classes().size());
			Map<String, String> currentSha256Map = new TreeMap<>();
			List<String> classNames = new ArrayList<>(artifact.classes().size());
			List<String> aggregatedErrors = new ArrayList<>();
			Set<String> aggregatedWarnings = new LinkedHashSet<>();

			for (LoadedClassEntry entry : artifact.classes()) {
				String className = entry.className();
				classNames.add(className);
				Map<String, Object> cr = new LinkedHashMap<>();
				cr.put("className", className);
				cr.put("candidateSha256", entry.bytecodeSha256());

				Class<?> targetClass = loadedByName.get(className);
				if (targetClass == null) {
					String err = "CLASS_NOT_LOADED: 目标类尚未在宿主类加载器中加载，拒绝热更新: " + className;
					cr.put("compatible", false);
					cr.put("errors", List.of(err));
					cr.put("warnings", Collections.emptyList());
					classReports.add(cr);
					aggregatedErrors.add(err);
					continue;
				}
				if (!redefiner.isModifiableClass(targetClass)) {
					String err = "CLASS_NOT_MODIFIABLE: 目标类不可被 JVM 修改 (isModifiableClass=false): " + className;
					cr.put("compatible", false);
					cr.put("errors", List.of(err));
					cr.put("warnings", Collections.emptyList());
					classReports.add(cr);
					aggregatedErrors.add(err);
					continue;
				}

				byte[] currentBytes;
				String currentSha;
				try {
					CurrentBytecodeSnapshot current = obtainCurrentBytecodeLocked(redefiner, targetClass);
					currentBytes = current.bytes();
					currentSha = current.sha256();
				} catch (Throwable t) {
					String err = "BASELINE_CAPTURE_FAILED: 捕获目标类当前实时字节码失败 " + className + ": " + describeThrowable(t);
					cr.put("compatible", false);
					cr.put("errors", List.of(err));
					cr.put("warnings", Collections.emptyList());
					classReports.add(cr);
					aggregatedErrors.add(err);
					continue;
				}

				currentSha256Map.put(className, currentSha);
				cr.put("currentSha256", currentSha);
				cr.put("unchanged", currentSha.equals(entry.bytecodeSha256()));

				CompatibilityReport report = compatibilityChecker.checkCompatibility(currentBytes, entry.bytecode());
				cr.put("compatible", report.isCompatible());
				cr.put("baselineMajorVersion", report.getBaselineMajorVersion());
				cr.put("candidateMajorVersion", report.getCandidateMajorVersion());
				cr.put("errors", report.getErrors());
				cr.put("warnings", report.getWarnings());
				classReports.add(cr);

				if (!report.isCompatible()) {
					for (String err : report.getErrors()) {
						aggregatedErrors.add(className + ": " + err);
					}
				}
				aggregatedWarnings.addAll(report.getWarnings());
			}

			boolean ok = aggregatedErrors.isEmpty();
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("ok", ok);
			result.put("status", ok ? "DRYRUN_PASSED" : "DRYRUN_REJECTED");
			result.put("serverId", serverId);
			result.put("artifactName", artifact.artifactName());
			result.put("artifactType", artifact.artifactType());
			result.put("expectedSha256", artifact.artifactSha256());
			result.put("classCount", classNames.size());
			result.put("classNames", classNames);
			result.put("classCurrentSha256Map", currentSha256Map);
			result.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
			result.put("classes", classReports);
			result.put("warnings", new ArrayList<>(aggregatedWarnings));
			result.put("errors", aggregatedErrors);
			result.put("summary", ok
					? "DryRun 预检通过: classes=" + classNames.size()
					: "DryRun 预检拒绝: " + aggregatedErrors.get(0));
			return result;
		} catch (Throwable t) {
			return failResult(serverId, "DRYRUN_ERROR", describeThrowable(t));
		} finally {
			stateLock.unlock();
		}
	}

	/**
	 * Phase 2：单节点受控事务应用（原子校验墓碑 -> 基线摘要防 TOCTOU -> 结构复核 -> 单次 {@code redefineClasses} -> 压栈快照与递增代数）。
	 *
	 * @param txId 集群事务 ID
	 * @param artifactName 制品相对路径
	 * @param expectedSha256 预期 64 位小写 SHA-256
	 * @param expectedClassCurrentSha256Map DryRun 阶段采集的各目标类基线摘要（防 TOCTOU）
	 * @param operator 操作人
	 * @param reason 操作原因
	 * @return 节点应用结果 Map
	 */
	public Map<String, Object> apply(
			String txId,
			String artifactName,
			String expectedSha256,
			Map<String, String> expectedClassCurrentSha256Map,
			String operator,
			String reason) {
		String serverId = resolveCurrentServerId();
		stateLock.lock();
		try {
			ensureFeatureEnabled();
			if (txId == null || txId.isBlank()) {
				return failResult(serverId, "INVALID_TX_ID", "txId 不能为空");
			}
			String cleanTxId = txId.trim();
			pruneExpiredTombstonesLocked();
			if (abortedTxIds.containsKey(cleanTxId)) {
				Map<String, Object> aborted = failResult(serverId, "ABORTED_BY_TOMBSTONE",
						"事务 txId=" + cleanTxId + " 已被超时补偿回滚标记为中止墓碑，拒绝迟到应用");
				aborted.put("txId", cleanTxId);
				aborted.put("tombstoned", true);
				return aborted;
			}
			if (snapshotStore.hasBatch(cleanTxId)) {
				Map<String, Object> dup = new LinkedHashMap<>();
				dup.put("ok", true);
				dup.put("status", "ALREADY_APPLIED");
				dup.put("serverId", serverId);
				dup.put("txId", cleanTxId);
				dup.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
				dup.put("summary", "事务已在本节点生效 (幂等跳过): txId=" + cleanTxId);
				return dup;
			}

			ClassRedefiner redefiner = getRedefiner();
			if (redefiner == null || !redefiner.isAvailable()) {
				return failResult(serverId, "AGENT_UNAVAILABLE",
						"热更新 Agent 未挂载或 Instrumentation 不可用 (" + (redefiner != null ? redefiner.getStatusDetail() : "null") + ")");
			}

			LoadedArtifact artifact = artifactLoader.loadArtifact(artifactName, expectedSha256);
			Map<String, Class<?>> loadedByName = indexHostLoadedClasses(redefiner);

			if (expectedClassCurrentSha256Map == null || expectedClassCurrentSha256Map.isEmpty()) {
				return failResult(serverId, "MISSING_BASELINE_DIGEST", "缺少 DryRun 阶段采集的基线摘要映射");
			}
			if (expectedClassCurrentSha256Map.size() != artifact.classes().size()) {
				return failResult(serverId, "BASELINE_CLASS_SET_MISMATCH",
						"Apply 目标类集合与 DryRun 摘要不一致: expected=" + expectedClassCurrentSha256Map.size()
								+ ", actual=" + artifact.classes().size());
			}

			List<ClassDefinition> definitions = new ArrayList<>(artifact.classes().size());
			Map<String, ClassRevisionEntry> revisionEntries = new LinkedHashMap<>();
			List<String> affectedClasses = new ArrayList<>(artifact.classes().size());

			for (LoadedClassEntry entry : artifact.classes()) {
				String className = entry.className();
				Class<?> targetClass = loadedByName.get(className);
				if (targetClass == null) {
					return failResult(serverId, "CLASS_NOT_LOADED", "目标类未加载: " + className);
				}
				if (!redefiner.isModifiableClass(targetClass)) {
					return failResult(serverId, "CLASS_NOT_MODIFIABLE", "目标类不可修改: " + className);
				}
				CurrentBytecodeSnapshot current = obtainCurrentBytecodeLocked(redefiner, targetClass);
				String expectedCurrentSha = expectedClassCurrentSha256Map.get(className);
				if (expectedCurrentSha == null || !expectedCurrentSha.equals(current.sha256())) {
					return failResult(serverId, "BASELINE_DRIFT_DETECTED",
							"类 " + className + " 当前生效字节码摘要与 DryRun 阶段不一致（可能存在并发变更），拒绝应用: expected="
									+ expectedCurrentSha + ", actual=" + current.sha256());
				}
				CompatibilityReport report = compatibilityChecker.checkCompatibility(current.bytes(), entry.bytecode());
				if (!report.isCompatible()) {
					return failResult(serverId, "INCOMPATIBLE_BYTECODE",
							"类 " + className + " 结构兼容预检未通过: " + report.getErrors());
				}
				definitions.add(new ClassDefinition(targetClass, entry.bytecode()));
				revisionEntries.put(className, new ClassRevisionEntry(
						className, current.bytes(), current.sha256(), entry.bytecode(), entry.bytecodeSha256()));
				affectedClasses.add(className);
			}

			// 单次原子调用 Instrumentation.redefineClasses
			redefiner.redefineClasses(definitions.toArray(new ClassDefinition[0]));
			List<String> guardFailedClasses = collectGuardRecoveryFailures(affectedClasses);
			if (!guardFailedClasses.isEmpty()) {
				log.error("节点代码热更新后检测到串行域守卫恢复失败类 serverId={}, txId={}, guardRecoveryFailedClasses={}",
						serverId, cleanTxId, guardFailedClasses);
			}
			long newGen = HotUpdateRuntimeState.incrementRedefineGeneration();
			BatchRecord batch = snapshotStore.recordAppliedBatch(
					cleanTxId,
					artifact.artifactName(),
					artifact.artifactSha256(),
					operator,
					reason,
					revisionEntries);

			log.info("节点代码热更新生效 serverId={}, txId={}, revisionId={}, artifact={}, classes={}, gen={}, operator={}, reason={}",
					serverId, cleanTxId, batch.getRevisionId(), artifact.artifactName(), affectedClasses, newGen, operator, reason);

			Map<String, Object> result = new LinkedHashMap<>();
			result.put("ok", true);
			result.put("status", guardFailedClasses.isEmpty() ? "APPLIED" : "APPLIED_WITH_GUARD_RECOVERY_FAILURE");
			result.put("serverId", serverId);
			result.put("txId", cleanTxId);
			result.put("revisionId", batch.getRevisionId());
			result.put("artifactName", artifact.artifactName());
			result.put("artifactSha256", artifact.artifactSha256());
			result.put("affectedClasses", affectedClasses);
			if (!guardFailedClasses.isEmpty()) {
				result.put("guardRecoveryDegraded", true);
				result.put("guardRecoveryFailedClasses", guardFailedClasses);
			}
			result.put("redefineGeneration", newGen);
			result.put("summary", guardFailedClasses.isEmpty()
					? "代码热更新应用成功: txId=" + cleanTxId + ", classes=" + affectedClasses.size()
					: "代码热更新已应用但串行域守卫恢复降级: txId=" + cleanTxId + ", failedGuardClasses=" + guardFailedClasses);
			return result;
		} catch (Throwable t) {
			log.error("节点代码热更新应用失败 serverId={}, txId={}, artifact={}", serverId, txId, artifactName, t);
			Map<String, Object> fail = failResult(serverId, "APPLY_FAILED", describeThrowable(t));
			if (txId != null) {
				fail.put("txId", txId.trim());
			}
			return fail;
		} finally {
			stateLock.unlock();
		}
	}

	/**
	 * 单节点受控回滚（支持 {@code TX} / {@code PREVIOUS} / {@code BASELINE}）。
	 * <p>
	 * 当 {@code mode=TX} 且本地未执行过该 {@code txId}（含超时迟到或节点重启场景）时，立即登记 {@code abortedTxIds} 墓碑
	 * 并返回 {@code ok=true, status="ALREADY_AT_BASELINE"}（幂等洁净）。
	 * </p>
	 *
	 * @param mode 回滚模式（TX / PREVIOUS / BASELINE）
	 * @param txId 事务 ID（mode=TX 时必填）
	 * @param operator 操作人
	 * @param reason 回滚原因
	 * @return 节点回滚结果 Map
	 */
	public Map<String, Object> rollback(String mode, String txId, String operator, String reason) {
		String serverId = resolveCurrentServerId();
		stateLock.lock();
		try {
			String normalizedMode = (mode != null && !mode.isBlank()) ? mode.trim().toUpperCase(Locale.ROOT) : "PREVIOUS";
			RollbackPlan plan;
			String cleanTxId = txId != null ? txId.trim() : "";

			if ("TX".equals(normalizedMode)) {
				if (cleanTxId.isEmpty()) {
					return failResult(serverId, "INVALID_TX_ID", "mode=TX 回滚必须指定 txId");
				}
				if (!snapshotStore.hasBatch(cleanTxId)) {
					// 关键防集群分裂机制：登记墓碑拦截可能迟到的 apply(txId)，并幂等返回 ALREADY_AT_BASELINE
					recordTombstoneLocked(cleanTxId);
					Map<String, Object> clean = new LinkedHashMap<>();
					clean.put("ok", true);
					clean.put("status", "ALREADY_AT_BASELINE");
					clean.put("serverId", serverId);
					clean.put("mode", "TX");
					clean.put("txId", cleanTxId);
					clean.put("tombstoned", true);
					clean.put("restoredClasses", Collections.emptyList());
					clean.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
					clean.put("summary", "节点未应用该事务（或已重启/已回滚），已登记墓碑并处于洁净基线状态: txId=" + cleanTxId);
					return clean;
				}
				plan = snapshotStore.planRollbackByTxId(cleanTxId);
			} else if ("PREVIOUS".equals(normalizedMode)) {
				plan = snapshotStore.planRollbackPrevious();
				if (plan == null) {
					Map<String, Object> clean = new LinkedHashMap<>();
					clean.put("ok", true);
					clean.put("status", "ALREADY_AT_BASELINE");
					clean.put("serverId", serverId);
					clean.put("mode", "PREVIOUS");
					clean.put("restoredClasses", Collections.emptyList());
					clean.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
					clean.put("summary", "当前节点无待回滚的热更新批次，已处于基线状态");
					return clean;
				}
			} else if ("BASELINE".equals(normalizedMode)) {
				plan = snapshotStore.planRollbackBaseline();
				if (plan == null) {
					Map<String, Object> clean = new LinkedHashMap<>();
					clean.put("ok", true);
					clean.put("status", "ALREADY_AT_BASELINE");
					clean.put("serverId", serverId);
					clean.put("mode", "BASELINE");
					clean.put("restoredClasses", Collections.emptyList());
					clean.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
					clean.put("summary", "当前节点所有类均已处于初始基线状态");
					return clean;
				}
			} else {
				return failResult(serverId, "INVALID_ROLLBACK_MODE", "不支持的回滚模式: " + normalizedMode + " (仅支持 TX/PREVIOUS/BASELINE)");
			}

			ClassRedefiner redefiner = getRedefiner();
			if (redefiner == null || !redefiner.isAvailable()) {
				return failResult(serverId, "AGENT_UNAVAILABLE", "热更新 Agent 不可用，无法执行字节码回滚");
			}
			Map<String, Class<?>> loadedByName = indexHostLoadedClasses(redefiner);
			List<ClassDefinition> definitions = new ArrayList<>(plan.getTargetBytesByClass().size());
			List<String> restoredClasses = new ArrayList<>(plan.getTargetBytesByClass().size());

			for (Map.Entry<String, byte[]> entry : plan.getTargetBytesByClass().entrySet()) {
				String className = entry.getKey();
				Class<?> targetClass = loadedByName.get(className);
				if (targetClass == null) {
					return failResult(serverId, "CLASS_NOT_LOADED", "回滚目标类未找到: " + className);
				}
				definitions.add(new ClassDefinition(targetClass, entry.getValue()));
				restoredClasses.add(className);
			}

			redefiner.redefineClasses(definitions.toArray(new ClassDefinition[0]));
			List<String> guardFailedClasses = collectGuardRecoveryFailures(restoredClasses);
			if (!guardFailedClasses.isEmpty()) {
				log.error("节点代码热更新回滚后检测到串行域守卫恢复失败类 serverId={}, mode={}, txId={}, guardRecoveryFailedClasses={}",
						serverId, normalizedMode, cleanTxId, guardFailedClasses);
			}
			long newGen = HotUpdateRuntimeState.incrementRedefineGeneration();
			snapshotStore.commitRollback(plan);
			if ("TX".equals(normalizedMode) && !cleanTxId.isEmpty()) {
				recordTombstoneLocked(cleanTxId);
			}

			String rolledTxId = plan.getTargetBatch() != null ? plan.getTargetBatch().getTxId() : cleanTxId;
			log.info("节点代码热更新回滚成功 serverId={}, mode={}, txId={}, restoredClasses={}, gen={}, operator={}, reason={}",
					serverId, normalizedMode, rolledTxId, restoredClasses, newGen, operator, reason);

			Map<String, Object> result = new LinkedHashMap<>();
			result.put("ok", true);
			result.put("status", guardFailedClasses.isEmpty() ? "ROLLED_BACK" : "ROLLED_BACK_WITH_GUARD_RECOVERY_FAILURE");
			result.put("serverId", serverId);
			result.put("mode", normalizedMode);
			result.put("txId", rolledTxId);
			result.put("restoredClasses", restoredClasses);
			if (!guardFailedClasses.isEmpty()) {
				result.put("guardRecoveryDegraded", true);
				result.put("guardRecoveryFailedClasses", guardFailedClasses);
			}
			result.put("restoredSha256Map", plan.getTargetSha256ByClass());
			result.put("redefineGeneration", newGen);
			result.put("summary", guardFailedClasses.isEmpty()
					? "代码热更新回滚成功 (mode=" + normalizedMode + ", classes=" + restoredClasses.size() + ")"
					: "代码热更新已回滚但串行域守卫恢复降级 (mode=" + normalizedMode + ", failedGuardClasses=" + guardFailedClasses + ")");
			return result;
		} catch (Throwable t) {
			log.error("节点代码热更新回滚失败 serverId={}, mode={}, txId={}", serverId, mode, txId, t);
			Map<String, Object> fail = failResult(serverId, "ROLLBACK_FAILED", describeThrowable(t));
			fail.put("mode", mode != null ? mode : "");
			if (txId != null) {
				fail.put("txId", txId.trim());
			}
			return fail;
		} finally {
			stateLock.unlock();
		}
	}

	private static List<String> collectGuardRecoveryFailures(List<String> targetClasses) {
		if (targetClasses == null || targetClasses.isEmpty()) {
			return Collections.emptyList();
		}
		Set<String> failedSet = HotUpdateInstrumentationBridge.getFailedRecoveryClasses();
		if (failedSet.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> matched = new ArrayList<>();
		for (String className : targetClasses) {
			if (failedSet.contains(className)) {
				matched.add(className);
			}
		}
		return matched;
	}

	/**
	 * 构建脱敏后的本节点热更新状态快照（严禁返回本地物理路径或任何原始字节码）。
	 *
	 * @param serverIdOverride 可选 serverId 覆盖
	 * @return 状态快照 Map
	 */
	public Map<String, Object> buildLocalStatusSnapshot(String serverIdOverride) {
		String serverId = (serverIdOverride != null && !serverIdOverride.isBlank())
				? serverIdOverride
				: resolveCurrentServerId();
		stateLock.lock();
		try {
			ClassRedefiner redefiner = getRedefiner();
			boolean available = redefiner != null && redefiner.isAvailable();
			Map<String, Object> snap = new LinkedHashMap<>();
			snap.put("ok", true);
			snap.put("serverId", serverId);
			snap.put("scope", "GAME_CLUSTER");
			snap.put("enabled", GmSecurityPolicy.isCodeHotUpdateEnabled());
			snap.put("agentAvailable", available);
			snap.put("attachStatus", HotUpdateRuntimeState.getStatus().name());
			snap.put("attachMode", available ? redefiner.getAttachMode() : HotUpdateRuntimeState.getAttachMode());
			snap.put("statusDetail", redefiner != null ? redefiner.getStatusDetail() : HotUpdateRuntimeState.getStatus().name());
			snap.put("retransformSupported", redefiner != null && redefiner.isRetransformSupported());
			snap.put("redefineGeneration", HotUpdateRuntimeState.redefineGeneration());
			snap.put("activeBatchCount", snapshotStore.getActiveBatchCount());
			snap.put("modifiedClassCount", snapshotStore.getModifiedClassNames().size());
			snap.put("snapshotCacheBytes", snapshotStore.getIntermediateCacheBytes());
			snap.put("maxSnapshotCacheBytes", GmSecurityPolicy.resolveCodeHotUpdateMaxSnapshotCacheBytes());
			snap.put("maxHistoryPerClass", GmSecurityPolicy.resolveCodeHotUpdateMaxHistoryPerClass());
			snap.put("allowedPackages", GmSecurityPolicy.resolveCodeHotUpdateAllowedPackages());
			snap.put("modifiedClasses", snapshotStore.listModifiedClassSummary());
			snap.put("batches", snapshotStore.listBatchMetadata());
			pruneExpiredTombstonesLocked();
			snap.put("abortedTxCount", abortedTxIds.size());
			return snap;
		} finally {
			stateLock.unlock();
		}
	}

	public boolean isTxTombstoned(String txId) {
		if (txId == null || txId.isBlank()) {
			return false;
		}
		stateLock.lock();
		try {
			pruneExpiredTombstonesLocked();
			return abortedTxIds.containsKey(txId.trim());
		} finally {
			stateLock.unlock();
		}
	}

	public void clearForTest() {
		stateLock.lock();
		try {
			snapshotStore.clearForTest();
			abortedTxIds.clear();
		} finally {
			stateLock.unlock();
		}
	}

	private void ensureFeatureEnabled() {
		if (!GmSecurityPolicy.isCodeHotUpdateEnabled()) {
			throw new LogicException(ErrorMsgEnum.production_gm_not_allow.getId(),
					"代码热更新开关未启用 (gm.hotupdate.enabled=false)");
		}
	}

	private Map<String, Class<?>> indexHostLoadedClasses(ClassRedefiner redefiner) {
		Class<?>[] all = redefiner.getAllLoadedClasses();
		Map<String, Class<?>> map = new LinkedHashMap<>();
		if (all == null) {
			return map;
		}
		for (Class<?> cls : all) {
			if (cls == null || cls.isArray() || cls.isPrimitive()) {
				continue;
			}
			ClassLoader loader = cls.getClassLoader();
			if (loader != hostClassLoader || loader instanceof HotRepairPatchClassLoader) {
				continue;
			}
			map.putIfAbsent(cls.getName(), cls);
		}
		return map;
	}

	private record CurrentBytecodeSnapshot(byte[] bytes, String sha256) {
	}

	private CurrentBytecodeSnapshot obtainCurrentBytecodeLocked(ClassRedefiner redefiner, Class<?> targetClass) throws Exception {
		String className = targetClass.getName();
		byte[] existing = snapshotStore.getCurrentBytes(className);
		if (existing != null) {
			return new CurrentBytecodeSnapshot(existing, snapshotStore.getCurrentSha256(className));
		}
		// 首次捕获实时基线字节码，严禁回退磁盘读取
		byte[] captured = redefiner.captureCurrentBytecode(targetClass, hostClassLoader);
		if (captured == null || captured.length == 0) {
			throw new IllegalStateException("捕获到的目标类基线字节码为空: " + className);
		}
		String sha = HotUpdateArtifactLoader.sha256Hex(captured);
		snapshotStore.recordBaselineIfAbsent(className, captured, sha);
		return new CurrentBytecodeSnapshot(captured, sha);
	}

	private void recordTombstoneLocked(String txId) {
		pruneExpiredTombstonesLocked();
		abortedTxIds.put(txId, System.currentTimeMillis() + tombstoneTtlMs);
		while (abortedTxIds.size() > MAX_TOMBSTONE_ENTRIES) {
			Iterator<String> it = abortedTxIds.keySet().iterator();
			if (it.hasNext()) {
				it.next();
				it.remove();
			} else {
				break;
			}
		}
	}

	private void pruneExpiredTombstonesLocked() {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<String, Long>> it = abortedTxIds.entrySet().iterator();
		while (it.hasNext()) {
			if (it.next().getValue() <= now) {
				it.remove();
			}
		}
	}

	private Map<String, Object> failResult(String serverId, String status, String error) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("ok", false);
		map.put("status", status);
		map.put("serverId", serverId);
		map.put("error", error);
		map.put("summary", error);
		return map;
	}

	private String resolveCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return (sid != null && !sid.isBlank()) ? sid : "local";
		} catch (Throwable t) {
			return "local";
		}
	}

	public static String describeThrowable(Throwable t) {
		if (t == null) {
			return "unknown error";
		}
		if (t instanceof LogicException le) {
			if (le.getErrorMessage() != null && !le.getErrorMessage().isBlank()) {
				return le.getErrorMessage();
			}
			return "LogicException(code=" + le.getErrorCode() + ")";
		}
		String msg = t.getMessage();
		if (msg != null && !msg.isBlank()) {
			return msg;
		}
		return t.getClass().getSimpleName();
	}
}
