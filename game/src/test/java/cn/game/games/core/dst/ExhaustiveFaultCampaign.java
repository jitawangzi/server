package cn.game.games.core.dst;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.spi.PersistenceAndFaultSpi;

/**
 * SQLite 式第 k 副作用切点确定性穷举故障循环引擎（S6 核心）。
 * <p>
 * 运行机制：
 * <ol>
 *   <li><strong>Pass 0（录制探路）</strong>：零故障完整运行目标场景 1 遍，记录整条链路经历的全部副作用切点总数 {@code N}；
 *       若 {@code N <= 0} 则 Fail-Closed 抛出 {@code NO_FAULT_CUT_POINTS_RECORDED} 防止假绿灯；</li>
 *   <li><strong>Pass 1..N（逐点狙击）</strong>：确定性循环 {@code k = 1..N}，第 {@code k} 轮先重置为干净初始态，
 *       精确且仅在第 {@code k} 个切点注入目标故障（{@code TIMEOUT} / {@code COMMITTED_BUT_TIMEOUT} / {@code POWER_LOSS}），
 *       随后执行恢复/重试流程并对账全局总账与业务状态守恒；</li>
 *   <li>任一切点对账失败统一抛出标准不变量码 {@link #CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED}，
 *       携带确定性 {@code seed}、{@code faultKind}、精确切点序号 {@code k/N} 与切点名称。</li>
 * </ol>
 */
public final class ExhaustiveFaultCampaign {

	private static final Logger log = LoggerFactory.getLogger(ExhaustiveFaultCampaign.class);

	/** 第七章双轨握手约定的标准穷举故障对账失败不变量码 */
	public static final String CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED = "EXHAUSTIVE_FAULT_RECONCILIATION_FAILED";

	private final PersistenceAndFaultSpi faultSpi;

	/**
	 * 构造第 k 切点穷举故障循环引擎。
	 *
	 * @param faultSpi 持久化与切点故障注入 SPI
	 */
	public ExhaustiveFaultCampaign(PersistenceAndFaultSpi faultSpi) {
		this.faultSpi = Objects.requireNonNull(faultSpi, "faultSpi 不允许为 null");
	}

	/**
	 * 穷举故障循环完成摘要。
	 *
	 * @param seed 确定性根种子
	 * @param faultKind 本轮注入的故障类型
	 * @param totalCutPoints Pass 0 探测到的总切点数 N
	 * @param executedPasses 实际完成的穷举轮数（成功时必等于 N）
	 * @param cutPointLabels 切点标签列表（若 SPI 支持采集）
	 */
	public record CampaignSummary(
			long seed,
			String faultKind,
			int totalCutPoints,
			int executedPasses,
			List<String> cutPointLabels) {
	}

	/**
	 * 执行完整 SQLite 式 Pass 0 + Pass 1..N 确定性穷举故障循环。
	 *
	 * @param seed 确定性根种子（写入故障诊断上下文便于单种子精确重放）
	 * @param entityId 关联实体 ID
	 * @param faultKind 故障类型（如 {@code TIMEOUT} / {@code COMMITTED_BUT_TIMEOUT} / {@code POWER_LOSS}）
	 * @param resetBeforePass 每轮（含 Pass 0 与 Pass 1..N）开始前执行的干净状态初始化回调（参数为轮次序号，0 表示 Pass 0）
	 * @param targetScenario 包含副作用切点的目标业务场景
	 * @param recoveryAndRetry 切点注入故障后执行的客户端重试/节点重启恢复流程
	 * @param reconcileInvariant 恢复完成后执行的全局总账与业务状态守恒断言（违背时抛出 {@link AssertionError} 或运行期异常）
	 * @return 穷举循环摘要
	 */
	public CampaignSummary runExhaustive(
			long seed,
			long entityId,
			String faultKind,
			IntConsumer resetBeforePass,
			Runnable targetScenario,
			Runnable recoveryAndRetry,
			Runnable reconcileInvariant) {
		Objects.requireNonNull(faultKind, "faultKind 不允许为 null");
		Objects.requireNonNull(resetBeforePass, "resetBeforePass 不允许为 null");
		Objects.requireNonNull(targetScenario, "targetScenario 不允许为 null");
		Objects.requireNonNull(recoveryAndRetry, "recoveryAndRetry 不允许为 null");
		Objects.requireNonNull(reconcileInvariant, "reconcileInvariant 不允许为 null");

		// Pass 0：零故障探测录制切点总数 N
		resetBeforePass.accept(0);
		int totalCutPoints = faultSpi.recordFaultCutPoints(targetScenario);
		if (totalCutPoints <= 0) {
			throw new IllegalStateException(
					"NO_FAULT_CUT_POINTS_RECORDED: Pass 0 未录制到任何副作用切点，拒绝假绿灯 seed=" + seed);
		}
		// Pass 0 自身也必须满足基线守恒
		verifyReconciliation(seed, entityId, faultKind, 0, totalCutPoints, "PASS_0_CLEAN", reconcileInvariant);

		List<String> labels = (faultSpi instanceof HostPersistenceAndFaultAdapter hostAdapter)
				? hostAdapter.lastRecordedCutPointLabels()
				: List.of();

		// Pass 1..N：逐个切点精确注入故障 -> 恢复/重试 -> 总账与状态守恒对账
		for (int k = 1; k <= totalCutPoints; k++) {
			String cutLabel = (k - 1 < labels.size()) ? labels.get(k - 1) : ("CUT_POINT_" + k);
			resetBeforePass.accept(k);
			boolean caughtExpectedFault = false;
			try {
				faultSpi.runWithFaultAt(k, faultKind, targetScenario);
			} catch (Throwable caught) {
				// 致命 JVM Error 与架构不变量违背（含退栈抑制异常）必须优先穿透，严禁因异常链中同时含注入故障而被静默吞没
				VirtualMachineError vme = findVirtualMachineErrorInChain(caught);
				if (vme != null) {
					throw vme;
				}
				ArchitectureInvariantError aie = ArchitectureInvariantError.findInChain(caught);
				if (aie != null) {
					throw aie;
				}
				HostPersistenceAndFaultAdapter.InjectedCutPointFaultException expectedFault = HostPersistenceAndFaultAdapter
						.findInjectedFaultInChain(caught);
				if (expectedFault != null) {
					if (expectedFault.cutPointIndex() != k
							|| (k - 1 < labels.size() && !cutLabel.equals(expectedFault.cutPointLabel()))) {
						throw new ArchitectureInvariantError(
								CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
								entityId,
								"seed=" + seed + ", faultKind=" + faultKind
										+ ", cutPoint=" + k + "/" + totalCutPoints
										+ ", expectedLabel=" + cutLabel
										+ ", actualIndex=" + expectedFault.cutPointIndex()
										+ ", actualLabel=" + expectedFault.cutPointLabel()
										+ ", phase=FAULT_INJECTION, detail=切点注入漂移",
								expectedFault);
					}
					// 预期命中第 k 个切点故障（兼容业务层包装后重抛），进入恢复与重试阶段
					log.debug("穷举循环命中第 {}/{} 切点故障 label={} kind={}",
							k, totalCutPoints, cutLabel, faultKind, expectedFault);
					caughtExpectedFault = true;
				} else {
					log.error("穷举循环在第 {}/{} 切点执行阶段抛出非预期异常 label={} kind={}",
							k, totalCutPoints, cutLabel, faultKind, caught);
					throw new ArchitectureInvariantError(
							CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
							entityId,
							"seed=" + seed + ", faultKind=" + faultKind
									+ ", cutPoint=" + k + "/" + totalCutPoints
									+ ", label=" + cutLabel
									+ ", phase=FAULT_INJECTION, detail=" + caught.getMessage(),
							caught);
				}
			}
			if (!caughtExpectedFault) {
				throw new ArchitectureInvariantError(
						CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
						entityId,
						"seed=" + seed + ", faultKind=" + faultKind
								+ ", cutPoint=" + k + "/" + totalCutPoints
								+ ", label=" + cutLabel
								+ ", phase=FAULT_INJECTION, detail=预期切点故障被业务吞没未抛出");
			}

			try {
				recoveryAndRetry.run();
			} catch (Throwable recoveryErr) {
				log.error("穷举循环在第 {}/{} 切点恢复/重试阶段失败 label={} kind={}",
						k, totalCutPoints, cutLabel, faultKind, recoveryErr);
				throw new ArchitectureInvariantError(
						CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
						entityId,
						"seed=" + seed + ", faultKind=" + faultKind
								+ ", cutPoint=" + k + "/" + totalCutPoints
								+ ", label=" + cutLabel
								+ ", phase=RECOVERY_RETRY, detail=" + recoveryErr.getMessage(),
						recoveryErr);
			}

			verifyReconciliation(seed, entityId, faultKind, k, totalCutPoints, cutLabel, reconcileInvariant);
		}

		return new CampaignSummary(seed, faultKind, totalCutPoints, totalCutPoints, labels);
	}

	private static void verifyReconciliation(
			long seed,
			long entityId,
			String faultKind,
			int cutPoint,
			int totalCutPoints,
			String cutLabel,
			Runnable reconcileInvariant) {
		try {
			reconcileInvariant.run();
		} catch (ArchitectureInvariantError aie) {
			if (CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED.equals(aie.getInvariantCode())) {
				throw aie;
			}
			log.error("第 {}/{} 切点对账触发底层架构不变量违背 seed={} label={}",
					cutPoint, totalCutPoints, seed, cutLabel, aie);
			throw new ArchitectureInvariantError(
					CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
					entityId,
					"seed=" + seed + ", faultKind=" + faultKind
							+ ", cutPoint=" + cutPoint + "/" + totalCutPoints
							+ ", label=" + cutLabel
							+ ", innerCode=" + aie.getInvariantCode()
							+ ", detail=" + aie.getContextSummary(),
					aie);
		} catch (Throwable t) {
			VirtualMachineError vme = findVirtualMachineErrorInChain(t);
			if (vme != null) {
				throw vme;
			}
			log.error("第 {}/{} 切点总账与状态守恒对账失败 seed={} label={} kind={}",
					cutPoint, totalCutPoints, seed, cutLabel, faultKind, t);
			throw new ArchitectureInvariantError(
					CODE_EXHAUSTIVE_FAULT_RECONCILIATION_FAILED,
					entityId,
					"seed=" + seed + ", faultKind=" + faultKind
							+ ", cutPoint=" + cutPoint + "/" + totalCutPoints
							+ ", label=" + cutLabel
							+ ", detail=" + t.getMessage(),
					t);
		}
	}

	private static VirtualMachineError findVirtualMachineErrorInChain(Throwable root) {
		java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		java.util.ArrayDeque<Throwable> stack = new java.util.ArrayDeque<>();
		stack.push(root);
		while (!stack.isEmpty()) {
			Throwable cur = stack.pop();
			if (cur == null || !visited.add(cur)) {
				continue;
			}
			if (cur instanceof VirtualMachineError vme) {
				return vme;
			}
			if (cur.getCause() != null) {
				stack.push(cur.getCause());
			}
			for (Throwable sup : cur.getSuppressed()) {
				if (sup != null) {
					stack.push(sup);
				}
			}
		}
		return null;
	}
}
