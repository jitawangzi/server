package cn.game.games.core.guard.view;

import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

import com.google.protobuf.Message;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.core.guard.spi.ProtocolAndViewSpi;
import cn.game.games.core.guard.spi.ProtocolDispatchResult;

/**
 * 通用客户端三态视图全等预言机内核。
 * 维护基于初始全量与历次协议响应/推送增量折叠出的客户端本地视图 {@code View A}，
 * 并在校验时刻严格按「内生不变量自检 → 内存重登全量 View B → 真实冷重载全量 View C → 结构化差分」顺序核验
 * {@code View A == View B == View C}，精确区分增量推送/重登构造漏填（{@link #MISMATCH_A_VS_B}）与持久化/冷重载丢字段
 * （{@link #MISMATCH_B_VS_C}）。
 *
 * @param <TView> 规范化客户端视图类型
 */
public final class ClientViewEquivalenceOracle<TView> {

	/** 三态客户端视图不等标准不变量码（跨轨握手锁定） */
	public static final String CODE_CLIENT_VIEW_TRI_STATE_MISMATCH = "CLIENT_VIEW_TRI_STATE_MISMATCH";
	/** 增量折叠视图 View A 与内存重登全量视图 View B 不一致分类标记 */
	public static final String MISMATCH_A_VS_B = "VIEW_A_VS_B_MISMATCH";
	/** 内存重登全量视图 View B 与真实冷重载全量视图 View C 不一致分类标记 */
	public static final String MISMATCH_B_VS_C = "VIEW_B_VS_C_MISMATCH";
	/** 仅 View A 与 View C 不一致兜底分类标记（防范非传递自定义差分器漏洞） */
	public static final String MISMATCH_A_VS_C = "VIEW_A_VS_C_MISMATCH";
	/** 单个差异段落最大展示条目上限，防止巨型视图差分淹没诊断信息 */
	public static final int MAX_REPORTED_DIFFS = 50;

	private final ProtocolAndViewSpi<TView> protocolSpi;
	private final ClientViewFolder<TView> folder;
	private final ClientViewDiffer<TView> differ;

	private long entityId;
	private TView viewA;
	private int stepCount;
	private boolean initialized;

	/**
	 * 使用内置默认结构化差分器构造三态视图预言机。
	 *
	 * @param protocolSpi 协议分发与视图采集 SPI
	 * @param folder 客户端增量视图折叠器
	 */
	public ClientViewEquivalenceOracle(ProtocolAndViewSpi<TView> protocolSpi, ClientViewFolder<TView> folder) {
		this(protocolSpi, folder, ClientViewDiffer.structuralDefault());
	}

	/**
	 * 使用自定义视图差分器构造三态视图预言机。
	 *
	 * @param protocolSpi 协议分发与视图采集 SPI
	 * @param folder 客户端增量视图折叠器
	 * @param differ 视图结构化差分比较器
	 */
	public ClientViewEquivalenceOracle(
			ProtocolAndViewSpi<TView> protocolSpi,
			ClientViewFolder<TView> folder,
			ClientViewDiffer<TView> differ) {
		this.protocolSpi = Objects.requireNonNull(protocolSpi, "protocolSpi 不允许为 null");
		this.folder = Objects.requireNonNull(folder, "folder 不允许为 null");
		this.differ = Objects.requireNonNull(differ, "differ 不允许为 null");
	}

	/**
	 * 使用显式给定的初始客户端视图初始化预言机基线，并将已折叠步数归零。
	 *
	 * @param entityId 目标实体 ID，必须大于 0
	 * @param initialView 初始客户端全量视图，不允许为 null
	 */
	public void initialize(long entityId, TView initialView) {
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		this.entityId = entityId;
		this.viewA = Objects.requireNonNull(initialView, "initialView 不允许为 null");
		this.stepCount = 0;
		this.initialized = true;
	}

	/**
	 * 通过内存重登全量采集接口建立预言机初始视图 {@code View A}。
	 *
	 * @param entityId 目标实体 ID，必须大于 0
	 * @return 采集并登记为初始 {@code View A} 的全量视图
	 */
	public TView initializeFromRelogin(long entityId) {
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		TView initialView = protocolSpi.captureReloginFullView(entityId);
		initialize(entityId, initialView);
		return initialView;
	}

	/**
	 * 仅执行单步协议分发并将结果折叠推进至本地视图 {@code View A}，不立即触发三态全等核验。
	 * 适用于连续多步操作后再统一核验，或在系统事件间插入校验的场景。
	 *
	 * @param msgId 请求协议号
	 * @param request 请求 Protobuf 消息
	 * @return 服务端协议分发观测结果
	 */
	public ProtocolDispatchResult dispatchOnly(int msgId, Message request) {
		ensureInitialized();
		Objects.requireNonNull(request, "request 不允许为 null");
		ProtocolDispatchResult result = protocolSpi.sendProtocol(entityId, msgId, request);
		Objects.requireNonNull(result, "protocolSpi.sendProtocol 返回值不允许为 null");
		TView nextView = folder.fold(viewA, msgId, request, result);
		this.viewA = Objects.requireNonNull(nextView, "folder.fold 返回的新视图不允许为 null");
		this.stepCount++;
		return result;
	}

	/**
	 * 执行单步协议分发、折叠推进 {@code View A}，并立即校验三态视图全等与实体内生不变量。
	 *
	 * @param msgId 请求协议号
	 * @param request 请求 Protobuf 消息
	 * @return 服务端协议分发观测结果
	 */
	public ProtocolDispatchResult dispatchAndVerify(int msgId, Message request) {
		ProtocolDispatchResult result = dispatchOnly(msgId, request);
		verifyTriStateEquivalence();
		return result;
	}

	/**
	 * 针对跨自然日等带外系统事件，在不重置已折叠步数的前提下同步更新客户端本地视图 {@code View A}。
	 *
	 * @param updater 基于当前 {@code View A} 计算新视图的纯转换函数
	 * @return 更新后的 {@code View A}
	 */
	public TView applyExternalViewUpdate(UnaryOperator<TView> updater) {
		ensureInitialized();
		Objects.requireNonNull(updater, "updater 不允许为 null");
		TView updated = updater.apply(viewA);
		this.viewA = Objects.requireNonNull(updated, "updater 返回的新视图不允许为 null");
		return this.viewA;
	}

	/**
	 * 执行一次完整的三态视图全等核验。
	 * 固定顺序：先执行实体内生不变量自检（优先暴露状态机破损），再依次采集内存重登全量 {@code View B}
	 * 与真实冷重载全量 {@code View C}，最后执行精确差分分类；任一不等均抛出 {@link ArchitectureInvariantError}。
	 *
	 * @return 三态视图全等通过报告
	 * @throws ArchitectureInvariantError 实体不变量违背或三态视图任一组合不等时抛出
	 */
	public TriStateComparisonReport<TView> verifyTriStateEquivalence() {
		ensureInitialized();

		// 先核验模块内生不变量，确保状态机损坏时优先抛出 MODULE_INVARIANT_VIOLATION 而非模糊的视图差异
		protocolSpi.assertEntityInvariants(entityId);

		// 依次采集内存重登全量视图 View B 与真实持久化冷重载视图 View C
		TView viewB = Objects.requireNonNull(
				protocolSpi.captureReloginFullView(entityId),
				"protocolSpi.captureReloginFullView 返回值不允许为 null");
		TView viewC = Objects.requireNonNull(
				protocolSpi.coldReloadAndCaptureFullView(entityId),
				"protocolSpi.coldReloadAndCaptureFullView 返回值不允许为 null");

		List<String> diffsAB = normalizeDiffs(differ.diff(viewA, viewB));
		List<String> diffsBC = normalizeDiffs(differ.diff(viewB, viewC));
		// 仅当 A==B 且 B==C 时执行 A vs C 兜底比对，防范自定义非传递差分器漏报差异
		List<String> diffsAC = (diffsAB.isEmpty() && diffsBC.isEmpty())
				? normalizeDiffs(differ.diff(viewA, viewC))
				: List.of();

		if (diffsAB.isEmpty() && diffsBC.isEmpty() && diffsAC.isEmpty()) {
			// 三态视图表面全等时，对冷重载重建后的新实体复检内生不变量，防止非视图持久/瞬态字段破损形成假绿灯
			protocolSpi.assertEntityInvariants(entityId);
			return new TriStateComparisonReport<>(entityId, stepCount, viewA, viewB, viewC);
		}

		String summary = formatMismatchSummary(diffsAB, diffsBC, diffsAC);
		throw new ArchitectureInvariantError(CODE_CLIENT_VIEW_TRI_STATE_MISMATCH, entityId, summary);
	}

	/**
	 * 获取当前客户端增量折叠视图 {@code View A}。
	 *
	 * @return 当前 {@code View A}
	 */
	public TView currentViewA() {
		ensureInitialized();
		return viewA;
	}

	/**
	 * 获取截至当前已通过预言机折叠的协议步数。
	 *
	 * @return 已折叠步数
	 */
	public int getStepCount() {
		return stepCount;
	}

	/**
	 * 获取当前预言机绑定的目标实体 ID。
	 *
	 * @return 实体 ID
	 */
	public long getEntityId() {
		return entityId;
	}

	private void ensureInitialized() {
		if (!initialized) {
			throw new IllegalStateException("ClientViewEquivalenceOracle 尚未初始化，请先调用 initialize 或 initializeFromRelogin");
		}
	}

	private static List<String> normalizeDiffs(List<String> rawDiffs) {
		// 严禁将自定义差分器返回的 null 静默视作空差异，避免缺陷差分器制造假绿灯
		return Objects.requireNonNull(rawDiffs, "differ.diff 返回值不允许为 null");
	}

	private String formatMismatchSummary(List<String> diffsAB, List<String> diffsBC, List<String> diffsAC) {
		StringBuilder sb = new StringBuilder();
		sb.append("stepsFolded=").append(stepCount);
		if (!diffsAB.isEmpty() && diffsBC.isEmpty()) {
			appendSection(sb, MISMATCH_A_VS_B, diffsAB);
		} else if (diffsAB.isEmpty() && !diffsBC.isEmpty()) {
			appendSection(sb, MISMATCH_B_VS_C, diffsBC);
		} else if (!diffsAB.isEmpty() && !diffsBC.isEmpty()) {
			appendSection(sb, MISMATCH_A_VS_B, diffsAB);
			appendSection(sb, MISMATCH_B_VS_C, diffsBC);
		} else {
			appendSection(sb, MISMATCH_A_VS_C, diffsAC);
		}
		return sb.toString();
	}

	private static void appendSection(StringBuilder sb, String tag, List<String> diffs) {
		sb.append("; ").append(tag).append("(count=").append(diffs.size()).append(")=[");
		int limit = Math.min(diffs.size(), MAX_REPORTED_DIFFS);
		for (int i = 0; i < limit; i++) {
			if (i > 0) {
				sb.append(" | ");
			}
			sb.append(diffs.get(i));
		}
		if (diffs.size() > MAX_REPORTED_DIFFS) {
			sb.append(" | ...(+").append(diffs.size() - MAX_REPORTED_DIFFS).append(" more)");
		}
		sb.append(']');
	}
}
