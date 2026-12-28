package cn.game.games.core.dst;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.util.CborSnappyUtil;

/**
 * 确定性内存仿真数据库。
 * 同时承接：
 * <ul>
 *   <li>玩家主表 {@link PlayerData} 快照（严格复用生产 {@link CborSnappyUtil#compress}/{@link CborSnappyUtil#decompress} 实现真实二进制冷重载）；</li>
 *   <li>独立表 {@code DbEntity} 行存储（同样通过 CBOR+Snappy 二进制隔离内存引用，杜绝冷读共享可变对象）；</li>
 *   <li>跨服权威总账与幂等事务提交记录表；</li>
 *   <li>五类副作用切点“拔电源”断电崩溃触发器与节点级未提交暂存区丢弃语义。</li>
 * </ul>
 */
public final class SimulatedDB {

	/** 模拟断电崩溃异常（由武装切点抛出，触发节点销毁与冷启动恢复） */
	public static final class SimulatedPowerLossException extends RuntimeException {
		/** 序列化版本号 */
		private static final long serialVersionUID = 1L;
		/** 发生断电的节点 ID */
		private final String nodeId;
		/** 触发断电的副作用切点 */
		private final PowerLossCutPoint cutPoint;

		/**
		 * 构造模拟断电异常。
		 *
		 * @param nodeId 发生断电的节点 ID
		 * @param cutPoint 触发的副作用切点
		 */
		public SimulatedPowerLossException(String nodeId, PowerLossCutPoint cutPoint) {
			super("SIMULATED_POWER_LOSS node=" + nodeId + " cutPoint=" + cutPoint);
			this.nodeId = nodeId;
			this.cutPoint = cutPoint;
		}

		/**
		 * 获取发生断电的节点 ID。
		 *
		 * @return 节点 ID
		 */
		public String nodeId() {
			return nodeId;
		}

		/**
		 * 获取触发断电的副作用切点。
		 *
		 * @return 触发切点
		 */
		public PowerLossCutPoint cutPoint() {
			return cutPoint;
		}
	}

	/** 自定义 Mapper 仿真处理器接口 */
	@FunctionalInterface
	public interface SimulatedMapperHandler {
		/**
		 * 在仿真数据库上执行指定 Mapper 方法。
		 *
		 * @param db 当前仿真数据库
		 * @param method Mapper 方法名
		 * @param args 调用入参
		 * @return 模拟返回值
		 */
		Object invoke(SimulatedDB db, String method, Object[] args);
	}

	/** 带唯一暂存令牌的主表暂存快照载体（防止断电丢弃并再次暂存相同字节后旧回调 ABA 复活提交） */
	public record StagedMainSnapshot(long stageToken, byte[] bytes) {
	}

	/** 节点暂存区内部主表快照条目 */
	private record StagedMainEntry(long stageToken, byte[] bytes) {
	}

	/** 关联轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 已提交的玩家主表压缩快照（playerId -> CborSnappy 压缩字节） */
	private final Map<Long, byte[]> committedMainSnapshots = new LinkedHashMap<>();
	/** 未提交的节点级主表暂存快照（nodeId -> (playerId -> (stageToken, CborSnappy 压缩字节))） */
	private final Map<String, Map<Long, StagedMainEntry>> stagedMainSnapshots = new LinkedHashMap<>();
	/** 单调递增的主表暂存令牌序列 */
	private long nextStageToken = 1L;
	/** 已提交的独立表行数据（tableKey -> (rowKey -> CborSnappy 压缩字节)） */
	private final Map<String, Map<String, byte[]>> committedStandaloneTables = new LinkedHashMap<>();
	/** 未提交的节点级独立表暂存写入（nodeId -> 暂存操作描述集合） */
	private final Map<String, List<String>> stagedStandaloneOps = new LinkedHashMap<>();
	/** 已提交的跨服幂等事务 ID 集合 */
	private final Set<String> committedCrossTxIds = new HashSet<>();
	/** 已持久化写入的跨服撤销/退款墓碑事务 ID 集合（阻断退款后延迟旧 RPC 到达双花，节点崩溃冷启后不丢失） */
	private final Set<String> cancelledCrossTxIds = new HashSet<>();
	/** 跨服权威资产余额表（accountId -> balance） */
	private final Map<Long, Long> crossAccountBalances = new LinkedHashMap<>();
	/** 跨服每笔事务的入账次数计数（用于双花审计） */
	private final Map<String, Integer> crossTxCommitCounts = new LinkedHashMap<>();
	/** 已注册的自定义 Mapper 仿真处理器 */
	private final Map<Class<?>, SimulatedMapperHandler> mapperHandlers = new HashMap<>();
	/** 当前武装的一次性断电切点（nodeId -> cutPoint） */
	private final Map<String, PowerLossCutPoint> armedCutPoints = new HashMap<>();
	/** 统计主表提交次数 */
	private int mainCommitCount = 0;
	/** 统计独立表提交次数 */
	private int standaloneCommitCount = 0;

	/**
	 * 构造仿真数据库。
	 *
	 * @param trace 仿真事件轨迹记录器
	 */
	public SimulatedDB(SimTraceRecorder trace) {
		this.trace = Objects.requireNonNull(trace, "trace must not be null");
	}

	/**
	 * 武装指定节点在命中目标副作用切点时立即触发一次性模拟断电。
	 *
	 * @param nodeId 目标节点 ID
	 * @param cutPoint 目标副作用切点
	 */
	public void armPowerLoss(String nodeId, PowerLossCutPoint cutPoint) {
		Objects.requireNonNull(cutPoint, "cutPoint must not be null");
		String normalized = normalizeNodeId(nodeId);
		armedCutPoints.put(normalized, cutPoint);
		trace.record(normalized, "ARM_POWER_LOSS", "cutPoint=" + cutPoint.name());
	}

	/**
	 * 解除指定节点的模拟断电武装。
	 *
	 * @param nodeId 节点 ID
	 */
	public void disarmPowerLoss(String nodeId) {
		armedCutPoints.remove(normalizeNodeId(nodeId));
	}

	/**
	 * 检查当前副作用切点是否命中模拟断电；命中时丢弃该节点全部未提交暂存并抛出 {@link SimulatedPowerLossException}。
	 *
	 * @param nodeId 节点 ID
	 * @param cutPoint 当前副作用切点
	 */
	public void checkCutPoint(String nodeId, PowerLossCutPoint cutPoint) {
		if (cutPoint == null) {
			return;
		}
		String normalized = normalizeNodeId(nodeId);
		PowerLossCutPoint armed = armedCutPoints.get(normalized);
		if (armed == cutPoint) {
			armedCutPoints.remove(normalized);
			discardUncommittedForNode(normalized);
			trace.record(normalized, "POWER_LOSS_CUTPOINT", "triggered=" + cutPoint.name());
			throw new SimulatedPowerLossException(normalized, cutPoint);
		}
	}

	/**
	 * 丢弃指定节点全部尚未提交至持久层的主表与独立表暂存写。
	 *
	 * @param nodeId 节点 ID
	 */
	public void discardUncommittedForNode(String nodeId) {
		String normalizedNode = normalizeNodeId(nodeId);
		Map<Long, StagedMainEntry> droppedMain = stagedMainSnapshots.remove(normalizedNode);
		List<String> droppedStandalone = stagedStandaloneOps.remove(normalizedNode);
		int mainCount = droppedMain == null ? 0 : droppedMain.size();
		int standaloneCount = droppedStandalone == null ? 0 : droppedStandalone.size();
		trace.record(normalizedNode, "DB_DISCARD_UNCOMMITTED", "main=" + mainCount + ",standalone=" + standaloneCount);
	}

	/**
	 * 将玩家主表快照以真实 {@link CborSnappyUtil#compress} 序列化写入节点暂存区（尚未提交），
	 * 并分配唯一递增 {@code stageToken} 与压缩字节副本，杜绝延迟窗口内可变引用篡改与同字节 ABA 覆盖。
	 *
	 * @param nodeId 节点 ID
	 * @param data 玩家主表快照
	 * @return 含唯一暂存令牌与压缩字节副本的暂存快照载体
	 */
	public StagedMainSnapshot stageMainSnapshotWithToken(String nodeId, PlayerData data) {
		Objects.requireNonNull(data, "PlayerData must not be null");
		rejectSandboxPlayerId(data.getPlayerId());
		String normalizedNode = normalizeNodeId(nodeId);
		byte[] compressed = CborSnappyUtil.compress(data);
		long token = nextStageToken++;
		stagedMainSnapshots.computeIfAbsent(normalizedNode, k -> new LinkedHashMap<>())
				.put(data.getPlayerId(), new StagedMainEntry(token, compressed));
		trace.record(normalizedNode, "DB_STAGE_MAIN",
				"playerId=" + data.getPlayerId() + ",token=" + token + ",bytes=" + (compressed == null ? 0 : compressed.length));
		return new StagedMainSnapshot(token, compressed == null ? null : compressed.clone());
	}

	/**
	 * 将玩家主表快照以真实 {@link CborSnappyUtil#compress} 序列化写入节点暂存区（尚未提交），
	 * 并返回封存后的压缩字节供延迟提交直接原子落盘，杜绝延迟期间可变对象二次篡改。
	 *
	 * @param nodeId 节点 ID
	 * @param data 玩家主表快照
	 * @return 压缩后的暂存字节副本
	 */
	public byte[] stageMainSnapshot(String nodeId, PlayerData data) {
		return stageMainSnapshotWithToken(nodeId, data).bytes();
	}

	/**
	 * 将已暂存封存的主表压缩字节按唯一 {@code stageToken} 原子提交至持久区：
	 * 强制校验节点对应玩家的暂存条目依然存在、令牌一致且字节匹配，防止断电丢弃并再次暂存相同字节时的 ABA 复活提交。
	 *
	 * @param nodeId 节点 ID
	 * @param playerId 玩家 ID
	 * @param expectedStageToken 期望的暂存令牌
	 * @param stagedBytes 已封存压缩字节
	 * @throws IllegalStateException 若对应暂存记录已被丢弃、令牌已变更或字节不匹配
	 */
	public void commitStagedMainBytes(String nodeId, long playerId, long expectedStageToken, byte[] stagedBytes) {
		commitStagedMainBytesInternal(nodeId, playerId, Long.valueOf(expectedStageToken), stagedBytes);
	}

	/**
	 * 将已暂存封存的主表压缩字节原子提交至持久区，避免延迟窗口二次压缩可变引用；
	 * 默认强制校验该节点对应玩家的暂存条目依然存在且字节匹配，防止断电丢弃后旧回调持字节副本复活提交。
	 *
	 * @param nodeId 节点 ID
	 * @param playerId 玩家 ID
	 * @param stagedBytes 已封存压缩字节
	 * @throws IllegalStateException 若对应暂存记录已被断电丢弃或不匹配
	 */
	public void commitStagedMainBytes(String nodeId, long playerId, byte[] stagedBytes) {
		commitStagedMainBytesInternal(nodeId, playerId, null, stagedBytes);
	}

	private void commitStagedMainBytesInternal(String nodeId, long playerId, Long expectedStageToken, byte[] stagedBytes) {
		rejectSandboxPlayerId(playerId);
		String normalizedNode = normalizeNodeId(nodeId);
		Map<Long, StagedMainEntry> staged = stagedMainSnapshots.get(normalizedNode);
		if (staged == null || !staged.containsKey(playerId)) {
			throw new IllegalStateException("DST_STAGED_MAIN_DISCARDED: no active staged snapshot for node="
					+ normalizedNode + ", playerId=" + playerId);
		}
		StagedMainEntry entry = staged.get(playerId);
		if (expectedStageToken != null && entry.stageToken() != expectedStageToken.longValue()) {
			throw new IllegalStateException("DST_STAGED_MAIN_TOKEN_MISMATCH: expectedToken=" + expectedStageToken
					+ ", actualToken=" + entry.stageToken() + ", node=" + normalizedNode + ", playerId=" + playerId);
		}
		if (!Arrays.equals(entry.bytes(), stagedBytes)) {
			throw new IllegalStateException("DST_STAGED_MAIN_MISMATCH: staged bytes superseded or corrupted for node="
					+ normalizedNode + ", playerId=" + playerId);
		}
		staged.remove(playerId);
		if (staged.isEmpty()) {
			stagedMainSnapshots.remove(normalizedNode);
		}
		committedMainSnapshots.put(playerId, stagedBytes == null ? null : stagedBytes.clone());
		mainCommitCount++;
		trace.record(normalizedNode, "DB_COMMIT_MAIN",
				"playerId=" + playerId + ",token=" + entry.stageToken() + ",bytes=" + (stagedBytes == null ? 0 : stagedBytes.length));
	}

	/**
	 * 将玩家主表快照经真实 {@link CborSnappyUtil#compress} 原子提交至持久区。
	 *
	 * @param nodeId 节点 ID
	 * @param data 玩家主表快照
	 */
	public void commitMainSnapshot(String nodeId, PlayerData data) {
		Objects.requireNonNull(data, "PlayerData must not be null");
		rejectSandboxPlayerId(data.getPlayerId());
		StagedMainSnapshot staged = stageMainSnapshotWithToken(nodeId, data);
		commitStagedMainBytes(nodeId, data.getPlayerId(), staged.stageToken(), staged.bytes());
	}

	/**
	 * 从持久区读取并经真实 {@link CborSnappyUtil#decompress} 冷重载全新的 {@link PlayerData} 对象。
	 *
	 * @param playerId 玩家 ID
	 * @return 冷重载后的全新 {@link PlayerData} 实例，若无记录返回 {@code null}
	 */
	public PlayerData loadCommittedMainSnapshot(long playerId) {
		byte[] compressed = committedMainSnapshots.get(playerId);
		if (compressed == null) {
			return null;
		}
		PlayerData restored = CborSnappyUtil.decompress(compressed);
		trace.record("DB", "DB_COLD_LOAD_MAIN", "playerId=" + playerId + ",bytes=" + compressed.length);
		return restored;
	}

	/**
	 * 读取主表原始压缩字节副本（用于同种子终态比特级快照比对）。
	 *
	 * @param playerId 玩家 ID
	 * @return 压缩字节副本或 {@code null}
	 */
	public byte[] getCommittedMainBytes(long playerId) {
		byte[] compressed = committedMainSnapshots.get(playerId);
		return compressed == null ? null : compressed.clone();
	}

	/**
	 * 判断指定玩家是否存在已提交的主表快照。
	 *
	 * @param playerId 玩家 ID
	 * @return {@code true} 表示已提交存在
	 */
	public boolean hasCommittedMainSnapshot(long playerId) {
		return committedMainSnapshots.containsKey(playerId);
	}

	/**
	 * 记录节点级未提交独立表暂存标记。
	 *
	 * @param nodeId 节点 ID
	 * @param description 暂存操作描述
	 */
	public void stageStandaloneOp(String nodeId, String description) {
		stagedStandaloneOps.computeIfAbsent(normalizeNodeId(nodeId), k -> new ArrayList<>())
				.add(description);
	}

	/**
	 * 在独立表操作提交完成后清理对应暂存标记。
	 *
	 * @param nodeId 节点 ID
	 * @param description 暂存操作描述
	 */
	public void completeStagedStandaloneOp(String nodeId, String description) {
		List<String> list = stagedStandaloneOps.get(normalizeNodeId(nodeId));
		if (list != null) {
			list.remove(description);
			if (list.isEmpty()) {
				stagedStandaloneOps.remove(normalizeNodeId(nodeId));
			}
		}
	}

	/**
	 * 向独立表持久区原子提交一条实体记录（经 {@link CborSnappyUtil#compress} 序列化隔离内存引用）。
	 *
	 * @param tableKey 逻辑表名或 Mapper 类名
	 * @param rowKey 行主键
	 * @param entity 独立表实体对象
	 */
	public void putStandaloneRow(String tableKey, String rowKey, Object entity) {
		Objects.requireNonNull(tableKey, "tableKey must not be null");
		Objects.requireNonNull(rowKey, "rowKey must not be null");
		byte[] compressed = CborSnappyUtil.compress(entity);
		committedStandaloneTables.computeIfAbsent(tableKey, k -> new LinkedHashMap<>()).put(rowKey, compressed);
		standaloneCommitCount++;
		trace.record("DB", "DB_COMMIT_STANDALONE", "table=" + tableKey + ",rowKey=" + rowKey);
	}

	/**
	 * 从独立表持久区删除指定行。
	 *
	 * @param tableKey 逻辑表名或 Mapper 类名
	 * @param rowKey 行主键
	 * @return {@code true} 表示命中并删除
	 */
	public boolean deleteStandaloneRow(String tableKey, String rowKey) {
		Map<String, byte[]> table = committedStandaloneTables.get(tableKey);
		if (table == null) {
			return false;
		}
		boolean removed = table.remove(rowKey) != null;
		if (removed) {
			standaloneCommitCount++;
			trace.record("DB", "DB_DELETE_STANDALONE", "table=" + tableKey + ",rowKey=" + rowKey);
		}
		return removed;
	}

	/**
	 * 从独立表持久区冷读并反序列化单行实体。
	 *
	 * @param tableKey 逻辑表名或 Mapper 类名
	 * @param rowKey 行主键
	 * @param <T> 实体类型
	 * @return 反序列化后的全新实体对象，不存在返回 {@code null}
	 */
	public <T> T getStandaloneRow(String tableKey, String rowKey) {
		Map<String, byte[]> table = committedStandaloneTables.get(tableKey);
		if (table == null) {
			return null;
		}
		byte[] compressed = table.get(rowKey);
		if (compressed == null) {
			return null;
		}
		return CborSnappyUtil.decompress(compressed);
	}

	/**
	 * 冷读指定独立表的全部已提交行记录。
	 *
	 * @param tableKey 逻辑表名或 Mapper 类名
	 * @param <T> 实体类型
	 * @return 反序列化后的行列表
	 */
	public <T> List<T> listStandaloneRows(String tableKey) {
		Map<String, byte[]> table = committedStandaloneTables.get(tableKey);
		if (table == null || table.isEmpty()) {
			return Collections.emptyList();
		}
		List<T> result = new ArrayList<>(table.size());
		for (byte[] bytes : table.values()) {
			result.add(CborSnappyUtil.decompress(bytes));
		}
		return result;
	}

	/**
	 * 注册自定义 Mapper 仿真处理器。
	 *
	 * @param mapperClass Mapper 接口类型
	 * @param handler 仿真处理器
	 */
	public void registerMapperHandler(Class<?> mapperClass, SimulatedMapperHandler handler) {
		Objects.requireNonNull(mapperClass, "mapperClass must not be null");
		Objects.requireNonNull(handler, "handler must not be null");
		mapperHandlers.put(mapperClass, handler);
	}

	/**
	 * 查询已注册的 Mapper 仿真处理器。
	 *
	 * @param mapperClass Mapper 接口类型
	 * @return 处理器实例或 {@code null}
	 */
	public SimulatedMapperHandler getMapperHandler(Class<?> mapperClass) {
		return mapperHandlers.get(mapperClass);
	}

	/**
	 * 初始化跨服权威账户余额。
	 *
	 * @param accountId 账户/玩家 ID
	 * @param initialBalance 初始余额
	 */
	public void initCrossAccount(long accountId, long initialBalance) {
		crossAccountBalances.put(accountId, initialBalance);
	}

	/**
	 * 查询跨服权威账户余额。
	 *
	 * @param accountId 账户/玩家 ID
	 * @return 当前余额
	 */
	public long getCrossAccountBalance(long accountId) {
		return crossAccountBalances.getOrDefault(accountId, 0L);
	}

	/**
	 * 判断指定跨服幂等事务是否已提交。
	 *
	 * @param txId 事务幂等键
	 * @return {@code true} 表示已提交
	 */
	public synchronized boolean isCrossTxCommitted(String txId) {
		return committedCrossTxIds.contains(txId);
	}

	/**
	 * 判断指定跨服幂等事务是否已持久化写入撤销/退款墓碑。
	 *
	 * @param txId 事务幂等键
	 * @return {@code true} 表示已写入取消墓碑
	 */
	public synchronized boolean isCrossTxCancelled(String txId) {
		return cancelledCrossTxIds.contains(txId);
	}

	/**
	 * 在持久层原子检查并写入跨服事务撤销墓碑（与 {@link #commitCrossTxIdempotent} 严格互斥且幂等，节点崩溃冷启后持久化保留）：
	 * <ul>
	 *   <li>若事务已提交则返回 {@code false}（严禁退款）；</li>
	 *   <li>若事务未提交（含已幂等写入过墓碑）则持久化记录墓碑并返回 {@code true}，后续任何延迟旧 RPC 均被永久拒绝。</li>
	 * </ul>
	 *
	 * @param txId 事务幂等键
	 * @return {@code true} 表示确认未提交并已落墓碑（可安全退款），{@code false} 表示事务早已提交（不可退款）
	 */
	public synchronized boolean cancelCrossTxIfNotCommitted(String txId) {
		Objects.requireNonNull(txId, "txId must not be null");
		if (committedCrossTxIds.contains(txId)) {
			trace.record("CROSS_DB", "CROSS_TX_CANCEL_REJECTED_COMMITTED", "txId=" + txId);
			return false;
		}
		boolean firstCancel = cancelledCrossTxIds.add(txId);
		trace.record("CROSS_DB", firstCancel ? "CROSS_TX_CANCELLED" : "CROSS_TX_CANCEL_IDEMPOTENT_HIT", "txId=" + txId);
		return true;
	}

	/**
	 * 幂等提交一笔跨服入账事务（同 {@code txId} 至多提交一次，且与 {@link #cancelCrossTxIfNotCommitted} 严格原子互斥）。
	 *
	 * @param txId 事务幂等键
	 * @param accountId 目标账户 ID
	 * @param delta 变更金额
	 * @return {@code true} 表示首次提交，{@code false} 表示命中撤销墓碑拒绝或幂等重放跳过
	 */
	public synchronized boolean commitCrossTxIdempotent(String txId, long accountId, long delta) {
		Objects.requireNonNull(txId, "txId must not be null");
		if (cancelledCrossTxIds.contains(txId)) {
			trace.record("CROSS_DB", "CROSS_TX_REJECTED_BY_TOMBSTONE", "txId=" + txId + ",accountId=" + accountId);
			return false;
		}
		if (!committedCrossTxIds.add(txId)) {
			trace.record("CROSS_DB", "CROSS_TX_IDEMPOTENT_HIT", "txId=" + txId + ",accountId=" + accountId);
			return false;
		}
		long next = crossAccountBalances.getOrDefault(accountId, 0L) + delta;
		crossAccountBalances.put(accountId, next);
		crossTxCommitCounts.merge(txId, 1, Integer::sum);
		trace.record("CROSS_DB", "CROSS_TX_COMMITTED", "txId=" + txId + ",accountId=" + accountId + ",delta=" + delta + ",balance=" + next);
		return true;
	}

	/**
	 * 非幂等提交一笔跨服入账事务（仅供反例对照验证 {@code COMMITTED_BUT_TIMEOUT} 下双花检测能力）。
	 *
	 * @param txId 事务标识
	 * @param accountId 目标账户 ID
	 * @param delta 变更金额
	 */
	public void commitCrossTxNonIdempotent(String txId, long accountId, long delta) {
		committedCrossTxIds.add(txId);
		long next = crossAccountBalances.getOrDefault(accountId, 0L) + delta;
		crossAccountBalances.put(accountId, next);
		int count = crossTxCommitCounts.merge(txId, 1, Integer::sum);
		trace.record("CROSS_DB", "CROSS_TX_NON_IDEMPOTENT_COMMIT",
				"txId=" + txId + ",accountId=" + accountId + ",delta=" + delta + ",commitCount=" + count + ",balance=" + next);
	}

	/**
	 * 返回指定跨服事务的实际入账提交次数（幂等正确实现应恒为 {@code <= 1}）。
	 *
	 * @param txId 事务标识
	 * @return 提交次数
	 */
	public int getCrossTxCommitCount(String txId) {
		return crossTxCommitCounts.getOrDefault(txId, 0);
	}

	/**
	 * 返回跨服账户余额总和。
	 *
	 * @return 跨服所有账户总余额
	 */
	public long totalCrossAccountBalance() {
		long sum = 0L;
		for (Long val : crossAccountBalances.values()) {
			sum += val;
		}
		return sum;
	}

	/**
	 * 返回主表累计提交次数。
	 *
	 * @return 主表累计提交次数
	 */
	public int mainCommitCount() {
		return mainCommitCount;
	}

	/**
	 * 返回独立表累计提交次数。
	 *
	 * @return 独立表累计提交次数
	 */
	public int standaloneCommitCount() {
		return standaloneCommitCount;
	}

	private static String normalizeNodeId(String nodeId) {
		return (nodeId == null || nodeId.isBlank()) ? "DEFAULT" : nodeId;
	}

	private static void rejectSandboxPlayerId(long playerId) {
		if (PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
			throw new IllegalArgumentException("DST_SANDBOX_PLAYER_ID_FORBIDDEN: SimulatedDB rejects sandbox playerId=" + playerId);
		}
	}
}
