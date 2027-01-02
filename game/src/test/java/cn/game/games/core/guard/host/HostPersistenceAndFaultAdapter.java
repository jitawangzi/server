package cn.game.games.core.guard.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.guard.RequestInvariantAuditor;
import io.agentsop.zerobug.spi.InjectedCutPointFaultException;
import io.agentsop.zerobug.spi.PersistenceAndFaultSpi;
import cn.game.games.net.game.helper.PlayerDataSnapshotTestBridge;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.util.CborSnappyUtil;
import cn.game.util.ObjUtil;

/**
 * 持久化快照编解码与第 k 切点确定性故障注入的本服薄适配实现（实现 {@link PersistenceAndFaultSpi}）。
 * <ul>
 *   <li>快照编解码：对接 {@link PlayerDataSnapshotTestBridge} 与 {@link CborSnappyUtil} 完成真实 CBOR+Snappy 往返，并触发内生不变量校验；</li>
 *   <li>切点故障注入：通过线程级 {@link CutPointSession} 在 Pass 0 探测记录全部副作用切点序号与名称，在 Pass k 精确且仅在第 k 个切点注入
 *       {@code TIMEOUT}、{@code COMMITTED_BUT_TIMEOUT} 或 {@code POWER_LOSS} 故障。</li>
 * </ul>
 */
public final class HostPersistenceAndFaultAdapter implements PersistenceAndFaultSpi {

	private static final Logger log = LoggerFactory.getLogger(HostPersistenceAndFaultAdapter.class);

	/** 标准故障类型：远端/存储未提交即超时失败 */
	public static final String FAULT_TIMEOUT = "TIMEOUT";
	/** 标准故障类型：远端/存储已真实提交落盘但调用方收到超时异常 */
	public static final String FAULT_COMMITTED_BUT_TIMEOUT = "COMMITTED_BUT_TIMEOUT";
	/** 标准故障类型：节点在当前切点“拔电源”断电崩溃 */
	public static final String FAULT_POWER_LOSS = "POWER_LOSS";

	/** 线程级活跃切点追踪/注入上下文 */
	private static final ThreadLocal<CutPointSession> ACTIVE_SESSION = new ThreadLocal<>();

	/** 注入 POWER_LOSS 故障时可选触发的节点断电回调（如 DeterministicClusterSim#crashAndColdBoot） */
	private final Runnable powerLossHook;
	/** 最近一次 Pass 0 探测记录到的有序切点标签列表 */
	private volatile List<String> lastRecordedCutPointLabels = List.of();

	/**
	 * 构造无额外断电回调的默认适配器。
	 */
	public HostPersistenceAndFaultAdapter() {
		this(null);
	}

	/**
	 * 构造绑定节点断电回调的适配器。
	 *
	 * @param powerLossHook 在注入 {@code POWER_LOSS} 时执行的节点崩溃回调（如调用 {@code clusterSim.crashAndColdBoot(nodeId)}）
	 */
	public HostPersistenceAndFaultAdapter(Runnable powerLossHook) {
		this.powerLossHook = powerLossHook;
	}

	/**
	 * 返回最近一次 {@link #recordFaultCutPoints(Runnable)} 探测到的有序切点名称列表（1-based 对应下标 0..N-1）。
	 *
	 * @return 有序切点标签列表
	 */
	public List<String> lastRecordedCutPointLabels() {
		return lastRecordedCutPointLabels;
	}

	/**
	 * 在业务仿真场景的副作用边界埋设确定性切点（供 Pass 0 录制与 Pass k 精准狙击）。
	 *
	 * @param label 切点名称（如 {@code RPC_CREDIT_CROSS_SERVER}）
	 * @param commitAction 该切点对应的真实副作用动作
	 */
	public static void executeAtCutPoint(String label, Runnable commitAction) {
		Objects.requireNonNull(label, "label 不允许为 null");
		Objects.requireNonNull(commitAction, "commitAction 不允许为 null");
		CutPointSession session = ACTIVE_SESSION.get();
		if (session == null) {
			commitAction.run();
			return;
		}
		int index = ++session.currentIndex;
		if (session.recordingMode) {
			session.recordedLabels.add(label);
			commitAction.run();
			return;
		}
		// 严格校验 Pass k 切点标签与 Pass 0 录制序列一致，阻断非确定性重排导致的切点漂移假绿灯
		if (session.expectedLabels != null && (index - 1) < session.expectedLabels.size()) {
			String expectedLabel = session.expectedLabels.get(index - 1);
			if (!expectedLabel.equals(label)) {
				throw new IllegalStateException(
						"CUT_POINT_DRIFT_DETECTED: 第 " + index + " 个切点发生非确定性漂移，expectedLabel="
								+ expectedLabel + ", actualLabel=" + label);
			}
		}
		if (index != session.targetCutPointIndex) {
			commitAction.run();
			return;
		}

		// 精确命中第 k 个切点（先校验合法故障类型，避免未知类型错误置位 faultTriggered）
		String faultKind = session.faultKind;
		if (FAULT_TIMEOUT.equals(faultKind)) {
			session.faultTriggered = true;
			throw new InjectedCutPointFaultException(index, label, faultKind);
		}
		if (FAULT_COMMITTED_BUT_TIMEOUT.equals(faultKind)) {
			session.faultTriggered = true;
			// 先真实提交副作用，再向调用方抛出超时，精确模拟远端已落盘但调用方以为失败的窗口
			commitAction.run();
			throw new InjectedCutPointFaultException(index, label, faultKind);
		}
		if (FAULT_POWER_LOSS.equals(faultKind)) {
			session.faultTriggered = true;
			if (session.powerLossHook != null) {
				session.powerLossHook.run();
			}
			throw new InjectedCutPointFaultException(index, label, faultKind);
		}
		throw new IllegalArgumentException("UNKNOWN_FAULT_KIND: 不支持的故障注入类型=" + faultKind);
	}

	@Override
	public byte[] encodeSnapshot(long entityId) {
		HostGuardPreconditions.requireNonProdNonPressure("HostPersistenceAndFaultAdapter#encodeSnapshot");
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		Player player = PlayerManager.getInstance().getPlayer(entityId);
		if (player == null) {
			throw new IllegalStateException("PLAYER_NOT_LOADED: 无法对未加载玩家编码快照 entityId=" + entityId);
		}
		try {
			return MailboxExecutionScope.callWithEntity(entityId, () -> {
				PlayerData snapshot = PlayerDataSnapshotTestBridge.capture(player);
				byte[] bytes = snapshot != null ? snapshot.getModules() : null;
				if (bytes == null || bytes.length == 0) {
					throw new IllegalStateException("SNAPSHOT_BYTES_EMPTY: 快照编码结果为空 entityId=" + entityId);
				}
				return bytes.clone();
			});
		} catch (RuntimeException | Error e) {
			if (e instanceof Error) {
				log.error("编码玩家快照触发严重错误 entityId={}", entityId, e);
			} else {
				log.warn("编码玩家快照触发运行期异常 entityId={}", entityId, e);
			}
			throw e;
		} catch (Exception e) {
			log.warn("编码玩家快照触发受检异常 entityId={}", entityId, e);
			throw new IllegalStateException("编码玩家快照失败 entityId=" + entityId, e);
		}
	}

	/**
	 * 单次 CBOR+Snappy 冷解压并装配独立 {@link Player} 后的结构化结果，供快照兼容性语料库复用，避免重复解压与重复装配。
	 *
	 * @param rebuiltPlayer 已完成模块加载、{@code initFromDbAfter} 与内生不变量校验的独立玩家实例（调用方须负责在 finally 中 {@code cancelAllTimer()}）
	 * @param rawDecodedModuleKeys 原始 CBOR 快照根 Map 中真实反序列化出的全部模块全限定类名集合
	 */
	public record DecodedSnapshot(Player rebuiltPlayer, java.util.Set<String> rawDecodedModuleKeys) {
	}

	/**
	 * 执行单次 CBOR+Snappy 冷解压、根 Map 契约校验、独立 {@link Player} 重建与模块内生不变量检验，并返回重建实例与原始模块键集合。
	 *
	 * @param entityId 探针玩家 ID
	 * @param rawBytes 原始 CBOR+Snappy 二进制快照字节
	 * @return 重建后的独立玩家实例与原始解码模块键集合
	 */
	public DecodedSnapshot decodeAndRebuildSnapshot(long entityId, byte[] rawBytes) {
		HostGuardPreconditions.requireNonProdNonPressure("HostPersistenceAndFaultAdapter#decodeAndVerifySnapshot");
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		if (rawBytes == null || rawBytes.length == 0) {
			throw new IllegalArgumentException("rawBytes 不允许为空 entityId=" + entityId);
		}
		Object decoded;
		try {
			decoded = CborSnappyUtil.decompress(rawBytes, Object.class);
		} catch (Throwable t) {
			if (t instanceof VirtualMachineError vme) {
				throw vme;
			}
			log.warn("CBOR+Snappy 冷反序列化历史快照失败 entityId={} len={}", entityId, rawBytes.length, t);
			throw new IllegalStateException("SNAPSHOT_DECOMPRESS_FAILED: entityId=" + entityId, t);
		}
		if (decoded == null) {
			throw new IllegalStateException("SNAPSHOT_DECODED_NULL: 反序列化结果为 null entityId=" + entityId);
		}
		// 严格校验 CBOR 解压结果必须为非空 Map<String, BasePlayerModule>，防空 Map/重命名模块/脏键值被 Player 默认 newInstance() 静默掩盖假绿
		if (!(decoded instanceof java.util.Map<?, ?> rawMap) || rawMap.isEmpty()) {
			throw new IllegalStateException(
					"SNAPSHOT_EMPTY_OR_INVALID_ROOT_MAP: 反序列化根对象必须为非空模块 Map，actual="
							+ decoded.getClass().getName() + ", entityId=" + entityId);
		}
		java.util.List<Class<? extends BasePlayerModule>> decodedModuleClasses = new ArrayList<>(rawMap.size());
		java.util.Set<String> rawDecodedModuleKeys = new java.util.LinkedHashSet<>(rawMap.size());
		for (java.util.Map.Entry<?, ?> entry : rawMap.entrySet()) {
			Object key = entry.getKey();
			Object val = entry.getValue();
			if (!(key instanceof String keyStr) || keyStr.isBlank()) {
				throw new IllegalStateException(
						"SNAPSHOT_INVALID_MODULE_KEY: 快照模块键必须为非空字符串，actual=" + key + ", entityId=" + entityId);
			}
			if (!(val instanceof BasePlayerModule mod)) {
				throw new IllegalStateException(
						"SNAPSHOT_INVALID_MODULE_VALUE: 模块键 '" + keyStr + "' 的值不是 BasePlayerModule，actual="
								+ (val != null ? val.getClass().getName() : "null") + ", entityId=" + entityId);
			}
			String fullName = mod.getClass().getName();
			if (!keyStr.equals(fullName)) {
				throw new IllegalStateException(
						"SNAPSHOT_MODULE_KEY_MISMATCH: 模块键 '" + keyStr + "' 与实际全限定类名 '" + fullName
								+ "' 不匹配（Player 仅按 clazz.getName() 读取），entityId=" + entityId);
			}
			decodedModuleClasses.add(mod.getClass());
			rawDecodedModuleKeys.add(keyStr);
		}

		// 重新装配为独立 Player 实例（Player(PlayerData) 构造器内部完成 initPlayerModule 与 CBOR 反序列化）并执行内生不变量校验
		try {
			Player rebuiltPlayer = MailboxExecutionScope.callWithEntity(entityId, () -> {
				PlayerData probeData = new PlayerData();
				ObjUtil.setDefaultValue(probeData);
				probeData.setPlayerId(entityId);
				probeData.setUid(entityId);
				probeData.setAccountId("snapshot_probe_" + entityId);
				probeData.setName("SnapshotProbe_" + entityId);
				String srvId = cn.game.core.base.ServerContext.getInstance().getServerId();
				probeData.setServerId(srvId != null && !srvId.isBlank() ? srvId : "1");
				String nowStr = cn.game.util.DateUtil.getStringDate();
				probeData.setCreateDate(nowStr);
				probeData.setLoginDate(nowStr);
				probeData.setRefreshDay(cn.game.util.DateUtil.getDay());
				probeData.setRefreshWeek(cn.game.util.DateUtil.getWeek());
				probeData.setRefreshMonth(cn.game.util.DateUtil.getMonth());
				probeData.setModules(rawBytes.clone());

				Player rebuilt = MailboxExecutionScope.callWithExemption(
						ExemptionReason.INIT_AND_LOAD,
						() -> new Player(probeData));
				boolean succeeded = false;
				try {
					for (Class<? extends BasePlayerModule> modClass : decodedModuleClasses) {
						if (rebuilt.getModule(modClass) == null) {
							throw new IllegalStateException(
									"SNAPSHOT_UNREGISTERED_MODULE_CLASS: 历史快照模块未注册到当前 Player 运行时: "
											+ modClass.getName() + ", entityId=" + entityId);
						}
					}
					MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
						List<BasePlayerModule> modules = rebuilt.getModuleSorted();
						if (modules != null) {
							for (BasePlayerModule m : modules) {
								// 跳过其他测试类留在 test-classes classpath 上的故障注入内部夹具模块，仅对真实业务模块执行 initFromDbAfter
								if (m != null && !m.getClass().getName().contains("Test$")) {
									m.initFromDbAfter();
								}
							}
						}
					});
					RequestInvariantAuditor.verifyModuleInvariants(
							rebuilt, GuardEnforcementMode.FAIL_FAST, "SNAPSHOT_COMPAT_VERIFY", 0);
					succeeded = true;
					return rebuilt;
				} finally {
					if (!succeeded) {
						try {
							rebuilt.cancelAllTimer();
						} catch (Throwable ignored) {
							// 忽略失败路径探测实例定时器清理异常
						}
					}
				}
			});
			return new DecodedSnapshot(rebuiltPlayer, java.util.Collections.unmodifiableSet(rawDecodedModuleKeys));
		} catch (ArchitectureInvariantError aie) {
			log.error("快照冷反序列化后触发模块内生不变量违背 entityId={} code={}",
					entityId, aie.getInvariantCode(), aie);
			throw aie;
		} catch (VirtualMachineError | AssertionError err) {
			throw err;
		} catch (Throwable t) {
			log.warn("快照冷反序列化装配 Player 失败 entityId={}", entityId, t);
			throw new IllegalStateException(
					"SNAPSHOT_INIT_FROM_DB_FAILED: entityId=" + entityId + ", cause=" + t.getMessage(), t);
		}
	}

	@Override
	public void decodeAndVerifySnapshot(long entityId, byte[] rawBytes) {
		DecodedSnapshot decoded = decodeAndRebuildSnapshot(entityId, rawBytes);
		try {
			decoded.rebuiltPlayer().cancelAllTimer();
		} catch (Throwable ignored) {
			// 忽略探测实例定时器清理异常
		}
	}

	@Override
	public int recordFaultCutPoints(Runnable scenario) {
		HostGuardPreconditions.requireNonProdNonPressure("HostPersistenceAndFaultAdapter#recordFaultCutPoints");
		Objects.requireNonNull(scenario, "scenario 不允许为 null");
		CutPointSession previous = ACTIVE_SESSION.get();
		if (previous != null) {
			throw new IllegalStateException("CUT_POINT_SESSION_NESTED: 禁止嵌套开启切点录制会话");
		}
		CutPointSession session = new CutPointSession(true, -1, null, null, null);
		ACTIVE_SESSION.set(session);
		try {
			scenario.run();
			this.lastRecordedCutPointLabels = List.copyOf(session.recordedLabels);
			return session.currentIndex;
		} finally {
			ACTIVE_SESSION.remove();
		}
	}

	@Override
	public void runWithFaultAt(int cutPointIndex, String faultKind, Runnable scenario) {
		HostGuardPreconditions.requireNonProdNonPressure("HostPersistenceAndFaultAdapter#runWithFaultAt");
		Objects.requireNonNull(scenario, "scenario 不允许为 null");
		if (cutPointIndex <= 0) {
			throw new IllegalArgumentException("cutPointIndex 必须从 1 开始，实际值=" + cutPointIndex);
		}
		if (faultKind == null || faultKind.isBlank()) {
			throw new IllegalArgumentException("faultKind 不允许为空");
		}
		if (!FAULT_TIMEOUT.equals(faultKind)
				&& !FAULT_COMMITTED_BUT_TIMEOUT.equals(faultKind)
				&& !FAULT_POWER_LOSS.equals(faultKind)) {
			throw new IllegalArgumentException("UNKNOWN_FAULT_KIND: 不支持的故障注入类型=" + faultKind);
		}
		CutPointSession previous = ACTIVE_SESSION.get();
		if (previous != null) {
			throw new IllegalStateException("CUT_POINT_SESSION_NESTED: 禁止嵌套开启切点注入会话");
		}
		List<String> expectedLabelsSnapshot = this.lastRecordedCutPointLabels;
		CutPointSession session = new CutPointSession(
				false, cutPointIndex, faultKind, powerLossHook, expectedLabelsSnapshot);
		ACTIVE_SESSION.set(session);
		try {
			scenario.run();
		} finally {
			ACTIVE_SESSION.remove();
		}
		if (!session.faultTriggered) {
			throw new IllegalStateException(
					"CUT_POINT_NOT_REACHED: 预期在第 " + cutPointIndex + " 个切点注入 " + faultKind
							+ "，但本次运行仅经过 " + session.currentIndex + " 个切点");
		}
	}

	/**
	 * 沿异常因果链与 suppressed 链检索首个受控切点注入异常（委托至 {@link InjectedCutPointFaultException#findInChain(Throwable)}）。
	 *
	 * @param root 异常根节点
	 * @return 命中的 {@link InjectedCutPointFaultException}，未命中返回 null
	 */
	public static InjectedCutPointFaultException findInjectedFaultInChain(Throwable root) {
		return InjectedCutPointFaultException.findInChain(root);
	}

	private static final class CutPointSession {
		private final boolean recordingMode;
		private final int targetCutPointIndex;
		private final String faultKind;
		private final Runnable powerLossHook;
		private final List<String> expectedLabels;
		private final List<String> recordedLabels = new ArrayList<>();
		private int currentIndex;
		private boolean faultTriggered;

		private CutPointSession(
				boolean recordingMode,
				int targetCutPointIndex,
				String faultKind,
				Runnable powerLossHook,
				List<String> expectedLabels) {
			this.recordingMode = recordingMode;
			this.targetCutPointIndex = targetCutPointIndex;
			this.faultKind = faultKind;
			this.powerLossHook = powerLossHook;
			this.expectedLabels = expectedLabels;
		}
	}
}
