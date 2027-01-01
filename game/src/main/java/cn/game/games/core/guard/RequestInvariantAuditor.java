package cn.game.games.core.guard;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.guard.ArchitectureGuardExempt;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.socket.handler.BaseHandler;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.net.game.handler.GmBaseHandler;
import cn.game.games.net.game.handler.ServerHandler;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.CborSnappyUtil;
import cn.game.util.HexUtil;

/**
 * 七段请求链路运行时不变量审计器。
 * 在非生产模式下校验主表 CBOR 冷读往返闭环、{@code PlayerWriteGuard} 写保护、
 * 独立分表 {@code Mapper} {@code DAO} 写意图以及回包 {@link RewardInfo} 双向账本守恒。
 */
public final class RequestInvariantAuditor {

	private static final Logger log = LoggerFactory.getLogger(RequestInvariantAuditor.class);

	/** 主表 CBOR 冷读往返不一致不变量码 */
	public static final String CODE_PERSISTENCE_ROUNDTRIP_MISMATCH = "PERSISTENCE_ROUNDTRIP_MISMATCH";
	/** 独立分表字段发生变更但未调用关联 Mapper DAO 写方法不变量码 */
	public static final String CODE_STANDALONE_TABLE_UNPERSISTED = "STANDALONE_TABLE_UNPERSISTED_MUTATION";
	/** 回包奖励超出权威入账账本不变量码 */
	public static final String CODE_REWARD_EXCEEDS_LEDGER = "REWARD_RESPONSE_EXCEEDS_LEDGER";
	/** 主链路未通知奖励在含 RewardInfo 字段的回包中漏填不变量码 */
	public static final String CODE_REWARD_OMITTED = "REWARD_RESPONSE_OMITTED";
	/** 奖励数量出现负数的不变量码 */
	public static final String CODE_REWARD_NEGATIVE_COUNT = "REWARD_NEGATIVE_COUNT";
	/** 模块内生不变量自检违背不变量码 */
	public static final String CODE_MODULE_INVARIANT_VIOLATION = "MODULE_INVARIANT_VIOLATION";

	/** 明确属于写库语义的 Mapper 方法名前缀白名单（替代易误判 batchSelect/batchGet 的裸 batch 前缀；executeSql 实际用于 DataFixManager DDL 写入） */
	private static final String[] DAO_WRITE_METHOD_PREFIXES = {
			"insert", "update", "delete", "save", "replace", "merge", "upsert",
			"batchinsert", "batchupdate", "batchdelete", "batchsave", "batchreplace", "batchmerge", "batchupsert",
			"remove", "clear", "del", "discard", "executesql", "addjson", "setjson", "addtojsonarray"
	};

	/** 已知只读 Mapper 方法名前缀（用于区分只读与未知命名告警） */
	private static final String[] DAO_READ_METHOD_PREFIXES = {
			"select", "get", "find", "count", "query", "list", "load", "exists", "has", "check", "search"
	};

	/** 失败响应却已产生权威入账的半截事务不变量码 */
	public static final String CODE_FAILED_REQUEST_PARTIAL_CREDIT = "FAILED_REQUEST_PARTIAL_CREDIT";
	/** 失败响应却已真实扣减玩家资源的半截事务不变量码 */
	public static final String CODE_FAILED_REQUEST_PARTIAL_DEBIT = "FAILED_REQUEST_PARTIAL_DEBIT";
	/** 失败响应却已修改玩家常驻内存态或触发独立表 DAO 写操作的半截事务不变量码 */
	public static final String CODE_FAILED_REQUEST_PARTIAL_MUTATION = "FAILED_REQUEST_PARTIAL_MUTATION";

	/** 豁免审计的 4 个玩家生命周期协议 */
	private static final Set<Integer> EXEMPT_LIFECYCLE_MSG_IDS = Set.of(
			PbProtocol.PlayerLoginRequest_01000001,
			PbProtocol.PlayerReconnecRequest_01000065,
			PbProtocol.PlayerHeartbeatRequest_01000005,
			PbProtocol.PlayerLogoutRequest_01000003);

	/** 豁免审计的内部/管理模块号（高 8 位）：ServerHandler=0x7d、GmBaseHandler=0x77、TestHandler=0x6f */
	private static final Set<Integer> EXEMPT_MODULE_IDS = Set.of(0x7d, 0x77, 0x6f);

	/** 当前线程活跃的最外层请求审计会话 */
	private static final ThreadLocal<RequestAuditSession> ACTIVE_SESSION = new ThreadLocal<>();

	/** 开发模式限频告警间隔（纳秒） */
	private static final long DEV_LOG_INTERVAL_NANOS = 1_000_000_000L;
	/** 开发模式分桶限频最大桶容量，防止异常动态协议导致内存膨胀 */
	private static final int MAX_DEV_LOG_BUCKETS = 1024;
	/** 超出桶容量上限后的汇总兜底桶键 */
	private static final String DEV_LOG_OVERFLOW_BUCKET = "__OVERFLOW__";
	/** 按 invariantCode:msgId 分桶记录的开发模式限频状态 */
	private static final ConcurrentHashMap<String, DevLogBucket> DEV_LOG_BUCKETS = new ConcurrentHashMap<>();

	/** 单个开发模式审计告警限频桶 */
	private static final class DevLogBucket {
		/** 上次输出日志的单调时间戳（预减一个间隔，兼容负数 nanoTime 原点并保证首次必出） */
		private final AtomicLong lastLogNanos;
		/** 上次输出后被限频抑制的累计次数 */
		private final AtomicLong suppressedCount = new AtomicLong(0L);

		private DevLogBucket(long initialNowNanos) {
			this.lastLogNanos = new AtomicLong(initialNowNanos - DEV_LOG_INTERVAL_NANOS);
		}
	}

	private RequestInvariantAuditor() {
	}

	/**
	 * 开启最外层请求审计会话。
	 * 生产/压测模式、豁免协议/处理器、嵌套重入或无效玩家均立即返回 {@code null}。
	 *
	 * @param handler 当前协议处理器
	 * @param player 目标玩家
	 * @param protocol 请求协议对象
	 * @return 新建的最外层会话；无需审计时返回 null
	 */
	public static RequestAuditSession beginRequest(BaseHandler handler, Player player, IProtocol<?> protocol) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		GuardEnforcementMode mode = GuardEnforcementMode.resolveRequestMode(runMode);
		if (mode == GuardEnforcementMode.DISABLED) {
			return null;
		}
		if (ACTIVE_SESSION.get() != null) {
			// 嵌套子分发由最外层会话统一收口审计，避免提前清理会话状态
			return null;
		}
		if (player == null || player.getPlayerId() <= 0L || protocol == null) {
			return null;
		}
		int msgId = protocol.getMsgID();
		if (isExemptRequest(handler, msgId)) {
			return null;
		}
		boolean rewardAuditExempt = handler != null && GuardEnforcementMode.isExemptForRule(
				handler.getClass(), ArchitectureGuardExempt.RULE_RUNTIME_REWARD_AUDIT);
		RequestAuditSession session = new RequestAuditSession(player, msgId, protocol.getSeq(), mode, rewardAuditExempt);
		captureBeforeSnapshots(session);
		ACTIVE_SESSION.set(session);
		return session;
	}

	/**
	 * 标记当前请求已实际通过 {@code needProcess} 与 {@code checkExt} 进入业务 Invoker。
	 *
	 * @param writeGuardEntered 当前请求是否处于 {@code PlayerWriteGuard} 保护作用域内
	 */
	public static void markInvokerEntered(boolean writeGuardEntered) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed) {
			return;
		}
		synchronized (session) {
			if (session.closed) {
				return;
			}
			if (!session.invokerEntered) {
				session.invokerEntered = true;
				session.writeGuardEntered = writeGuardEntered;
			}
		}
	}

	/**
	 * 在业务方法内部显式开启 {@code PlayerWriteGuard.begin(player)} 时补充锁存写保护标记，
	 * 避免绕过 {@code super.checkExt} 的 Handler 在业务体内手动加写保护却被误判未受保护。
	 *
	 * @param playerId 写保护目标玩家 ID
	 */
	public static void markWriteGuardEntered(long playerId) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || session.player.getPlayerId() != playerId) {
			return;
		}
		synchronized (session) {
			if (!session.closed && session.player.getPlayerId() == playerId) {
				session.writeGuardEntered = true;
			}
		}
	}

	/**
	 * 进入玩家事件传播作用域，隔离事件监听器级联发放或推送的衍生奖励。
	 */
	public static void enterEventDispatch() {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed) {
			return;
		}
		synchronized (session) {
			if (!session.closed) {
				session.eventDispatchDepth++;
			}
		}
	}

	/**
	 * 退出玩家事件传播作用域，保证计数不会因异常变为负数。
	 */
	public static void exitEventDispatch() {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed) {
			return;
		}
		synchronized (session) {
			if (!session.closed && session.eventDispatchDepth > 0) {
				session.eventDispatchDepth--;
			}
		}
	}

	/**
	 * 记录 {@code PlayerHelper.addResources} 真实入账的权威奖励清单。
	 *
	 * @param playerId 入账目标玩家 ID
	 * @param rewards 真实产出的奖励列表
	 * @param opType 业务操作类型
	 * @param notify 是否已由调用方触发统一奖励推送
	 */
	public static void recordCreditedRewards(long playerId, List<RewardInfo> rewards, OpType opType, boolean notify) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || session.player.getPlayerId() != playerId) {
			return;
		}
		if (rewards == null || rewards.isEmpty()) {
			return;
		}
		synchronized (session) {
			if (session.closed || !session.invokerEntered) {
				return;
			}
			RewardLedgerNormalizer.accumulateWithExact(
					rewards,
					session.totalCreditedLedger,
					session.creditedOverflowExact,
					(key, count) -> handleViolation(
							session,
							CODE_REWARD_NEGATIVE_COUNT,
							"source=CREDITED, rewardKey=" + key + ", count=" + count));
			// 主链路（非事件衍生、非 Init）全部权威发奖统一计入未通知直接账本，由实际发出的 RewardPush/Response 自然抵扣，避免混用 notify=false/true 双重抵扣漏报
			// 负数已在上一步通过 negativeHandler 统一裁决，此处传空回调避免 DEV 模式下重复打印无节流 warn
			if (session.eventDispatchDepth == 0 && opType != OpType.Init) {
				RewardLedgerNormalizer.accumulateWithExact(
						rewards, session.unnotifiedDirectLedger, session.unnotifiedOverflowExact, (k, c) -> {
						});
			}
		}
	}

	/**
	 * 记录 {@code PlayerHelper.delResources} 真实扣减成功（{@code goodsModule.del == true}）的权威消耗账本。
	 * 在请求最终以异常或非零错误码失败时用于拦截“先扣费后校验报错吞资产”的半截事务漏洞。
	 *
	 * @param playerId 扣费目标玩家 ID
	 * @param resourceId 资源或物品配置 ID
	 * @param count 实际扣除数量（正数）
	 * @param opType 业务消耗类型
	 */
	public static void recordDebitedResource(long playerId, int resourceId, long count, OpType opType) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || session.player.getPlayerId() != playerId || count <= 0L) {
			return;
		}
		synchronized (session) {
			if (session.closed || !session.invokerEntered || opType == OpType.Init) {
				return;
			}
			String key = Integer.toString(resourceId);
			long prev = session.totalDebitedLedger.getOrDefault(key, 0L);
			BigInteger prevExact = session.debitedOverflowExact.get(key);
			if (prevExact != null) {
				session.debitedOverflowExact.put(key, prevExact.add(BigInteger.valueOf(count)));
				session.totalDebitedLedger.put(key, Long.MAX_VALUE);
			} else if (Long.MAX_VALUE - prev < count) {
				BigInteger exact = BigInteger.valueOf(prev).add(BigInteger.valueOf(count));
				session.debitedOverflowExact.put(key, exact);
				session.totalDebitedLedger.put(key, Long.MAX_VALUE);
			} else {
				session.totalDebitedLedger.put(key, prev + count);
			}
		}
	}

	/**
	 * 在写入口完成合法的幂等周期懒重置（如跨自然日 {@code refreshDay} 或跨 5 点业务日 {@code refreshFiveDay}）后，
	 * 刷新当前请求审计会话的变更前基准快照，使“先自愈重置旧周期计数、后因余额/限额不足报错”的合法流程不误报半途脏改。
	 * <p>
	 * 安全防作弊约束：一旦当前会话已发生任何权威发奖、权威扣费或独立表 DAO 写操作，一律拒绝刷新基准快照，
	 * 严防业务代码借重置作用域掩盖真实的半截扣费或脏写。
	 * </p>
	 *
	 * @param player 当前执行幂等重置的玩家实例
	 */
	public static void refreshBaselineAfterIdempotentReset(Player player) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || player == null || session.player.getPlayerId() != player.getPlayerId()) {
			return;
		}
		synchronized (session) {
			if (session.closed
					|| !session.totalCreditedLedger.isEmpty()
					|| !session.totalDebitedLedger.isEmpty()
					|| !session.recordedWriteMappers.isEmpty()) {
				return;
			}
			// 仅刷新失败路径允许的懒重置基线，保留 beforeMainByModule/beforeStandaloneByModule 原始入口基线供成功路径双域持久化审计
			captureFailedBaselineSnapshots(session);
		}
	}

	/**
	 * 在受控幂等懒重置作用域内执行模块周期自愈逻辑，并仅吸收该作用域内部对原本干净模块产生的状态迁移，
	 * 严防重置前已被业务代码提前改脏的模块借重置操作“洗白”基线。
	 *
	 * @param player 目标玩家
	 * @param resetAction 零资产增减的纯周期/惰性初始化逻辑
	 */
	public static void runIdempotentLazyReset(Player player, Runnable resetAction) {
		Objects.requireNonNull(resetAction, "resetAction must not be null");
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || player == null || session.player.getPlayerId() != player.getPlayerId()) {
			resetAction.run();
			return;
		}
		Set<String> cleanMainModulesBeforeReset = new HashSet<>();
		Set<String> cleanStandaloneModulesBeforeReset = new HashSet<>();
		synchronized (session) {
			if (!session.closed
					&& session.totalCreditedLedger.isEmpty()
					&& session.totalDebitedLedger.isEmpty()
					&& session.recordedWriteMappers.isEmpty()) {
				Map<String, BasePlayerModule> modules = session.player.getModules();
				if (modules != null) {
					MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
						for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
							String key = entry.getKey();
							BasePlayerModule mod = entry.getValue();
							if (mod == null) {
								continue;
							}
							Map<String, Object> curMain = PersistenceAuditSnapshotter.extractMainDomainSnapshot(mod);
							if (Objects.equals(session.failedBaselineMainByModule.get(key), curMain)) {
								cleanMainModulesBeforeReset.add(key);
							}
							Map<Class<?>, Map<String, Object>> curStandalone = PersistenceAuditSnapshotter.extractStandaloneByMapper(mod);
							if (Objects.equals(session.failedBaselineStandaloneByModule.getOrDefault(key, Map.of()), curStandalone)) {
								cleanStandaloneModulesBeforeReset.add(key);
							}
						}
					});
				}
			}
		}
		resetAction.run();
		synchronized (session) {
			if (session.closed
					|| !session.totalCreditedLedger.isEmpty()
					|| !session.totalDebitedLedger.isEmpty()
					|| !session.recordedWriteMappers.isEmpty()) {
				return;
			}
			Map<String, BasePlayerModule> modules = session.player.getModules();
			if (modules == null) {
				return;
			}
			MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
				for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
					String key = entry.getKey();
					BasePlayerModule mod = entry.getValue();
					if (mod == null) {
						continue;
					}
					// 仅更新失败请求允许的懒重置基线，严禁覆盖 beforeMainByModule/beforeStandaloneByModule 导致成功路径跳过持久化往返审计
					if (cleanMainModulesBeforeReset.contains(key)) {
						Map<String, Object> updatedMain = PersistenceAuditSnapshotter.extractMainDomainSnapshot(mod);
						if (updatedMain != null) {
							session.failedBaselineMainByModule.put(key, updatedMain);
						}
					}
					if (cleanStandaloneModulesBeforeReset.contains(key)) {
						Map<Class<?>, Map<String, Object>> updatedStandalone = PersistenceAuditSnapshotter.extractStandaloneByMapper(mod);
						if (!updatedStandalone.isEmpty()) {
							session.failedBaselineStandaloneByModule.put(key, updatedStandalone);
						} else {
							session.failedBaselineStandaloneByModule.remove(key);
						}
					}
				}
			});
		}
	}

	/**
	 * 在异步 Worker 线程临时继承调用方审计会话执行阻塞回调（供 {@code DAO.execute(Callable)} 透传写意图）。
	 *
	 * @param inherited 调用方捕获的会话引用，为 null 或已关闭时直接执行
	 * @param action 阻塞回调
	 * @param <T> 返回值类型
	 * @return 回调结果
	 * @throws Exception 回调抛出的异常原样透传
	 */
	public static <T> T callWithInheritedSession(RequestAuditSession inherited, java.util.concurrent.Callable<T> action) throws Exception {
		if (inherited == null) {
			return action.call();
		}
		if (inherited.closed) {
			log.warn("异步 DAO.execute(Callable) 执行时调用方请求审计会话已关闭，请勿在 DAO.execute(Callable) 内包裹同步请求的独立表写入 msgId={}, playerId={}",
					HexUtil.toHexString(inherited.msgId), inherited.player.getPlayerId());
			// 隔离当前复用线程可能承载的其他活跃请求会话，防止晚到回调污染他人账本/写意图
			RequestAuditSession previous = ACTIVE_SESSION.get();
			ACTIVE_SESSION.remove();
			try {
				return action.call();
			} finally {
				if (previous != null) {
					ACTIVE_SESSION.set(previous);
				}
			}
		}
		RequestAuditSession previous = ACTIVE_SESSION.get();
		ACTIVE_SESSION.set(inherited);
		try {
			return action.call();
		} finally {
			if (previous == null) {
				ACTIVE_SESSION.remove();
			} else {
				ACTIVE_SESSION.set(previous);
			}
		}
	}

	/**
	 * 记录 {@code DAO} 写库意图（必须在沙盒免落库短路之前回调，兼容沙盒号段验收玩家）。
	 * 采用显式写方法白名单，避免 {@code searchPlayers}/{@code searchSummaryFuzzy} 等只读查询误放行独立表未落库变更。
	 *
	 * @param mapperClass 操作的 Mapper 接口类
	 * @param method 方法名
	 * @param args 调用参数
	 */
	public static void recordDaoOperation(Class<?> mapperClass, String method, Object... args) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || mapperClass == null || method == null) {
			return;
		}
		// 先在锁内确认会话活跃且已进入 invoker，避免关闭后或重放前对未识别 DAO 方法误打 WARN 和无效小写转换
		boolean active;
		synchronized (session) {
			active = !session.closed && session.invokerEntered;
		}
		if (!active) {
			return;
		}
		String lower = method.toLowerCase(Locale.ROOT);
		boolean isWrite = matchesAnyPrefix(lower, DAO_WRITE_METHOD_PREFIXES);
		boolean isRead = !isWrite && isKnownReadDaoMethod(method);
		if (!isWrite && !isRead) {
			log.warn("未识别的 DAO Mapper 方法命名，按只读处理避免误放行独立表写校验 mapper={} method={}",
					mapperClass.getName(), method);
		}
		if (isWrite) {
			synchronized (session) {
				if (!session.closed && session.invokerEntered) {
					session.recordedWriteMappers.add(mapperClass);
				}
			}
		}
	}

	/**
	 * 检查 Mapper 方法名是否命中已知写前缀白名单（与 {@link #isKnownReadDaoMethod(String)} 共同构成单一口径）。
	 *
	 * @param methodName Mapper 接口方法名
	 * @return true 表示明确属于写方法
	 */
	public static boolean isKnownWriteDaoMethod(String methodName) {
		if (methodName == null || methodName.isBlank()) {
			return false;
		}
		return matchesAnyPrefix(methodName.toLowerCase(Locale.ROOT), DAO_WRITE_METHOD_PREFIXES);
	}

	/**
	 * 检查 Mapper 方法名是否命中已知只读前缀白名单（供 {@code SandboxExecutionGuard} 等组件共享单一语义源）。
	 *
	 * @param methodName Mapper 接口方法名
	 * @return true 表示明确属于只读查询方法
	 */
	public static boolean isKnownReadDaoMethod(String methodName) {
		if (methodName == null || methodName.isBlank()) {
			return false;
		}
		return matchesAnyPrefix(methodName.toLowerCase(Locale.ROOT), DAO_READ_METHOD_PREFIXES);
	}

	private static boolean matchesAnyPrefix(String lowerMethod, String[] prefixes) {
		for (String prefix : prefixes) {
			if (lowerMethod.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 记录 {@code GameClient#sendProtocol} 出站数据包。
	 * 必须位于早退分支之前调用；任何非零 {@code errorCode} 均先记录 {@code lastErrorCode}。
	 *
	 * @param playerId 接收方玩家 ID
	 * @param msgId 出站协议 ID
	 * @param seq 出站序号
	 * @param data 序列化后的 Protobuf 字节数组
	 * @param errorCode 出站错误码
	 */
	public static void recordOutboundPacket(long playerId, int msgId, int seq, byte[] data, int errorCode) {
		RequestAuditSession session = ACTIVE_SESSION.get();
		if (session == null || session.closed || session.player.getPlayerId() != playerId) {
			return;
		}
		synchronized (session) {
			if (session.closed || !session.invokerEntered) {
				return;
			}
			// 无论后续是否忽略该包，非零错误码都必须优先落入会话；同时若错误回包夹带 RewardInfo 仍须记入出站总额与负数核验
			if (errorCode != 0) {
				session.lastErrorCode = errorCode;
				if (data != null && data.length > 0) {
					Message errMsg = parseMessage(msgId, data);
					if (errMsg != null && RewardLedgerNormalizer.hasAnyRewardInfoField(errMsg.getDescriptorForType())) {
						Map<String, Long> errRewards = new LinkedHashMap<>();
						Map<String, BigInteger> errExact = new HashMap<>();
						RewardLedgerNormalizer.extractFromMessageWithExact(
								errMsg,
								errRewards,
								errExact,
								(key, count) -> handleViolation(
										session,
										CODE_REWARD_NEGATIVE_COUNT,
										"source=ERROR_RESPONSE, msg=" + HexUtil.toHexString(msgId)
												+ ", errorCode=" + errorCode + ", rewardKey=" + key + ", count=" + count));
						RewardLedgerNormalizer.mergeAllExact(
								session.totalOutboundNotifiedLedger, session.outboundOverflowExact, errRewards, errExact);
					}
				}
				return;
			}
			if (msgId == PbProtocol.PlayerErrorPush_01000099
					|| msgId == PbProtocol.SpendPush_55001501
					|| msgId == PbProtocol.GoodsUpdatePush_55003501) {
				return;
			}
			if (msgId == PbProtocol.RewardPush_55000501 || msgId == PbProtocol.RewardShowPush_55002501) {
				recordPushRewards(session, msgId, data, "REWARD_PUSH", HexUtil.toHexString(msgId), false);
				return;
			}
			String msgName = PbProtocol.idNameMap != null ? PbProtocol.idNameMap.get(msgId) : null;
			if (msgName != null && msgName.contains("Push_")) {
				recordPushRewards(session, msgId, data, "CUSTOM_PUSH",
						msgName + "(" + HexUtil.toHexString(msgId) + ")", true);
				return;
			}
			if (msgName != null && msgName.contains("Response")) {
				session.responseCaptured = true;
				String label = msgName + "(" + HexUtil.toHexString(msgId) + ")";
				if (!session.responseMsgLabels.contains(label)) {
					session.responseMsgLabels.add(label);
				}
				Message respMsg = parseMessage(msgId, data != null ? data : new byte[0]);
				if (respMsg != null) {
					Descriptors.Descriptor descriptor = respMsg.getDescriptorForType();
					// 任一业务 Response 定义了 RewardInfo（含嵌套子消息）即锁存，避免多回包覆盖
					if (RewardLedgerNormalizer.hasAnyRewardInfoField(descriptor)) {
						session.anyResponseHasRewardField = true;
					}
					Map<String, Long> respLedger = new LinkedHashMap<>();
					Map<String, BigInteger> respExact = new HashMap<>();
					RewardLedgerNormalizer.extractFromMessageWithExact(
							respMsg,
							respLedger,
							respExact,
							(key, count) -> handleViolation(
									session,
									CODE_REWARD_NEGATIVE_COUNT,
									"source=RESPONSE, msg=" + msgName + "(" + HexUtil.toHexString(msgId) + ")"
											+ ", rewardKey=" + key + ", count=" + count));
					RewardLedgerNormalizer.mergeAllExact(
							session.responseRewardLedger, session.responseOverflowExact, respLedger, respExact);
					RewardLedgerNormalizer.mergeAllExact(
							session.totalOutboundNotifiedLedger, session.outboundOverflowExact, respLedger, respExact);
				}
			}
		}
	}

	private static void recordPushRewards(
			RequestAuditSession session,
			int msgId,
			byte[] data,
			String source,
			String msgLabel,
			boolean requireRewardFieldCheck) {
		if (data == null || data.length == 0) {
			return;
		}
		Message pushMsg = parseMessage(msgId, data);
		if (pushMsg == null) {
			return;
		}
		if (requireRewardFieldCheck && !RewardLedgerNormalizer.hasAnyRewardInfoField(pushMsg.getDescriptorForType())) {
			return;
		}
		Map<String, Long> pushed = new LinkedHashMap<>();
		Map<String, BigInteger> pushedExact = new HashMap<>();
		RewardLedgerNormalizer.extractFromMessageWithExact(
				pushMsg,
				pushed,
				pushedExact,
				(key, count) -> handleViolation(
						session,
						CODE_REWARD_NEGATIVE_COUNT,
						"source=" + source + ", msg=" + msgLabel + ", rewardKey=" + key + ", count=" + count));
		// 推送奖励一律计入出站通知总额，拦截伪造推送或与 Response 双重发奖（使用精确溢出跟踪防钳制掩盖超发）
		RewardLedgerNormalizer.mergeAllExact(
				session.totalOutboundNotifiedLedger, session.outboundOverflowExact, pushed, pushedExact);
		// 仅在事件传播深度为 0 时允许推送抵扣主链路账本，防止事件衍生推送掩盖主响应漏填
		if (session.eventDispatchDepth == 0) {
			RewardLedgerNormalizer.deductExact(
					session.unnotifiedDirectLedger, session.unnotifiedOverflowExact, pushed, pushedExact);
		}
	}

	/**
	 * 结束最外层请求审计会话并执行双域持久化闭环与奖励守恒对账。
	 * 无论是否抛出异常，均无条件标记 {@code closed = true} 并清理 {@link #ACTIVE_SESSION}。
	 *
	 * @param session 由 {@link #beginRequest(BaseHandler, Player, IProtocol)} 返回的会话对象
	 * @param thrown 请求执行期抛出的异常，正常完成时为 null
	 */
	public static void endRequestAndVerify(RequestAuditSession session, Throwable thrown) {
		if (session == null) {
			return;
		}
		try {
			synchronized (session) {
				session.closed = true;
				if (!session.invokerEntered) {
					return;
				}
				// 无论是抛出异常还是发送了非零错误码，均须校验半截事务发奖、半截扣费、半截内存/独立表脏改与出站奖励上限
				if (thrown != null || session.lastErrorCode != 0) {
					// 致命 JVM 错误（如 OOM / StackOverflowError）立即放行，避免分配检查结构或降级覆盖原致命错误
					if (thrown != null && isVirtualMachineErrorInChain(thrown)) {
						return;
					}
					String reason = thrown != null
							? "thrown=" + thrown.getClass().getSimpleName()
							: "errorCode=" + session.lastErrorCode;
					boolean noRootInvariantError = thrown == null || ArchitectureInvariantError.findInChain(thrown) == null;
					if (noRootInvariantError) {
						if (!session.totalCreditedLedger.isEmpty()) {
							handleViolation(
									session,
									CODE_FAILED_REQUEST_PARTIAL_CREDIT,
									"msg=" + HexUtil.toHexString(session.msgId)
											+ ", " + reason
											+ ", creditedLedger=" + session.totalCreditedLedger);
						}
						if (!session.totalDebitedLedger.isEmpty()) {
							handleViolation(
									session,
									CODE_FAILED_REQUEST_PARTIAL_DEBIT,
									"msg=" + HexUtil.toHexString(session.msgId)
											+ ", " + reason
											+ ", debitedLedger=" + formatDebitedLedger(session));
						}
					}
					verifyOutboundNotExceedCredited(session);
					// 失败/抛异常分支同样校验半截内存/独立表脏改与模块内生不变量（原异常本身已是架构不变量错误时不覆盖根因）
					if (noRootInvariantError) {
						verifyFailedRequestNoPartialMutation(session, reason);
						verifyModuleInvariants(session.player, session.enforcementMode, "REQUEST_END_FAILED", session.msgId);
					}
					return;
				}
				verifyRewardConservation(session);
				verifyDualDomainPersistence(session);
				// 后置于双域持久化检查，确保未进 PlayerWriteGuard 的主表变更仍优先抛出 PERSISTENCE_ROUNDTRIP_MISMATCH
				verifyModuleInvariants(session.player, session.enforcementMode, "REQUEST_END", session.msgId);
			}
		} finally {
			ACTIVE_SESSION.remove();
		}
	}

	/**
	 * 沿异常 cause 与 suppressed 图安全检测是否包含致命 {@link VirtualMachineError}（防循环引用）。
	 */
	private static boolean isVirtualMachineErrorInChain(Throwable root) {
		java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		java.util.ArrayDeque<Throwable> stack = new java.util.ArrayDeque<>();
		stack.push(root);
		while (!stack.isEmpty()) {
			Throwable cur = stack.pop();
			if (cur == null || !visited.add(cur)) {
				continue;
			}
			if (cur instanceof VirtualMachineError) {
				return true;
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
		return false;
	}

	/**
	 * 按当前运行模式解析出的请求审计强度执行玩家已初始化模块的内生不变量自检。
	 *
	 * @param player 目标玩家实例
	 * @param triggerSource 触发来源标识（如保存快照、请求收尾或测试 SPI）
	 * @throws ArchitectureInvariantError 在非生产态且生效强度为 FAIL_FAST（或触发不可降级的写越界守卫）时，若任一已初始化模块违背内生不变量则抛出
	 */
	public static void verifyModuleInvariants(Player player, String triggerSource) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == null || runMode.isProduction() || runMode.isPressure() || player == null) {
			return;
		}
		verifyModuleInvariants(player, GuardEnforcementMode.resolveRequestMode(runMode), triggerSource, 0);
	}

	/**
	 * 执行玩家全部已初始化模块的内生不变量只读自检。
	 * 生产、压测、运行模式未初始化或审计关闭时首行物理短路，零模块遍历与零对象分配；
	 * 非生产态在 {@link ExemptionReason#GM_AND_INSPECT} 只读豁免作用域内逐模块执行，
	 * 避免读取字段时误触发跨线程读告警，同时保持对意外写操作的拦截。
	 *
	 * @param player 目标玩家实例
	 * @param enforcementMode 本次自检生效的守卫强度
	 * @param triggerSource 触发来源标识
	 * @param msgId 关联协议 ID，非协议触发时传 0
	 * @throws ArchitectureInvariantError 在非生产态且生效强度为 FAIL_FAST（或触发不可降级的写越界守卫）时，若任一已初始化模块违背内生不变量则抛出
	 */
	public static void verifyModuleInvariants(
			Player player,
			GuardEnforcementMode enforcementMode,
			String triggerSource,
			int msgId) {
		RunMode runMode = ServerContext.getInstance().getRunMode();
		if (runMode == null || runMode.isProduction() || runMode.isPressure()
				|| enforcementMode == null || enforcementMode == GuardEnforcementMode.DISABLED
				|| player == null) {
			return;
		}
		Map<String, BasePlayerModule> modules = player.getModules();
		if (modules == null || modules.isEmpty()) {
			return;
		}
		String effectiveTrigger = (triggerSource == null || triggerSource.isBlank()) ? "UNKNOWN" : triggerSource;
		long playerId = player.getPlayerId();
		// 使用 GM_AND_INSPECT 只读豁免避免外层 SAVE_SNAPSHOT 或测试入口误报读违背，同时保持对非邮箱写操作的拦截
		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (BasePlayerModule module : modules.values()) {
				// 仅校验已完成 initDefault 的模块，保护未初始化的存量测试桩模块
				if (module == null || !module.isInitializedForGuard()) {
					continue;
				}
				try {
					module.checkModuleInvariants();
				} catch (VirtualMachineError vmError) {
					log.error("模块内生不变量自检遇到 JVM 致命错误 playerId={}, trigger={}, module={}",
							playerId, effectiveTrigger, module.getClass().getSimpleName(), vmError);
					throw vmError;
				} catch (Throwable t) {
					ArchitectureInvariantError existing = ArchitectureInvariantError.findInChain(t);
					ArchitectureInvariantError error;
					if (existing != null) {
						error = existing;
					} else {
						String summary = buildModuleInvariantSummary(effectiveTrigger, module, msgId, t);
						error = new ArchitectureInvariantError(CODE_MODULE_INVARIANT_VIOLATION, playerId, summary, t);
					}
					handleModuleInvariantViolation(enforcementMode, playerId, effectiveTrigger, msgId, module, error);
				}
			}
		});
	}

	/**
	 * 获取当前线程活跃的审计会话（仅供内部守卫或测试核验）。
	 *
	 * @return 当前会话，无活跃会话时返回 null
	 */
	public static RequestAuditSession currentSession() {
		return ACTIVE_SESSION.get();
	}

	private static boolean isExemptRequest(BaseHandler handler, int msgId) {
		if (EXEMPT_LIFECYCLE_MSG_IDS.contains(msgId)) {
			return true;
		}
		int moduleId = (msgId >>> 24) & 0xFF;
		if (EXEMPT_MODULE_IDS.contains(moduleId)) {
			return true;
		}
		if (handler instanceof GmBaseHandler || handler instanceof ServerHandler) {
			return true;
		}
		if (handler != null && GuardEnforcementMode.isExemptForRule(
				handler.getClass(), ArchitectureGuardExempt.RULE_RUNTIME_REQUEST_AUDIT)) {
			return true;
		}
		return false;
	}

	private static void captureBeforeSnapshots(RequestAuditSession session) {
		Map<String, BasePlayerModule> modules = session.player.getModules();
		if (modules == null || modules.isEmpty()) {
			return;
		}
		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
				BasePlayerModule module = entry.getValue();
				if (module == null) {
					continue;
				}
				Map<String, Object> mainSnap = PersistenceAuditSnapshotter.extractMainDomainSnapshot(module);
				if (mainSnap != null) {
					session.beforeMainByModule.put(entry.getKey(), mainSnap);
					session.failedBaselineMainByModule.put(entry.getKey(), mainSnap);
				}
				Map<Class<?>, Map<String, Object>> standaloneSnap = PersistenceAuditSnapshotter.extractStandaloneByMapper(module);
				if (!standaloneSnap.isEmpty()) {
					session.beforeStandaloneByModule.put(entry.getKey(), standaloneSnap);
					session.failedBaselineStandaloneByModule.put(entry.getKey(), standaloneSnap);
				}
			}
		});
	}

	private static void captureFailedBaselineSnapshots(RequestAuditSession session) {
		session.failedBaselineMainByModule.clear();
		session.failedBaselineStandaloneByModule.clear();
		Map<String, BasePlayerModule> modules = session.player.getModules();
		if (modules == null || modules.isEmpty()) {
			return;
		}
		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
				BasePlayerModule module = entry.getValue();
				if (module == null) {
					continue;
				}
				Map<String, Object> mainSnap = PersistenceAuditSnapshotter.extractMainDomainSnapshot(module);
				if (mainSnap != null) {
					session.failedBaselineMainByModule.put(entry.getKey(), mainSnap);
				}
				Map<Class<?>, Map<String, Object>> standaloneSnap = PersistenceAuditSnapshotter.extractStandaloneByMapper(module);
				if (!standaloneSnap.isEmpty()) {
					session.failedBaselineStandaloneByModule.put(entry.getKey(), standaloneSnap);
				}
			}
		});
	}

	private static Map<String, String> formatDebitedLedger(RequestAuditSession session) {
		Map<String, String> formatted = new LinkedHashMap<>();
		for (Map.Entry<String, Long> entry : session.totalDebitedLedger.entrySet()) {
			String key = entry.getKey();
			BigInteger exact = session.debitedOverflowExact.get(key);
			formatted.put(key, exact != null ? exact.toString() : String.valueOf(entry.getValue()));
		}
		return formatted;
	}

	/**
	 * 校验失败请求（抛出业务/运行时异常或返回非零错误码）未留下未回滚的独立表 DAO 写入、独立表实体脏改或主表常驻内存半脏状态。
	 */
	private static void verifyFailedRequestNoPartialMutation(RequestAuditSession session, String failureReason) {
		if (!session.recordedWriteMappers.isEmpty()) {
			List<String> mapperNames = new java.util.ArrayList<>();
			for (Class<?> mc : session.recordedWriteMappers) {
				mapperNames.add(mc.getSimpleName());
			}
			java.util.Collections.sort(mapperNames);
			handleViolation(
					session,
					CODE_FAILED_REQUEST_PARTIAL_MUTATION,
					"msg=" + HexUtil.toHexString(session.msgId)
							+ ", " + failureReason
							+ ", domain=STANDALONE_DAO_WRITE, mappers=" + mapperNames);
		}
		Map<String, BasePlayerModule> modules = session.player.getModules();
		if (modules == null || modules.isEmpty()) {
			return;
		}
		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
				String key = entry.getKey();
				BasePlayerModule module = entry.getValue();
				if (module == null) {
					continue;
				}
				Map<Class<?>, Map<String, Object>> afterStandalone = PersistenceAuditSnapshotter.extractStandaloneByMapper(module);
				Map<Class<?>, Map<String, Object>> beforeStandalone = session.failedBaselineStandaloneByModule.getOrDefault(key, Map.of());
				Set<Class<?>> allMappers = new java.util.LinkedHashSet<>(beforeStandalone.keySet());
				allMappers.addAll(afterStandalone.keySet());
				for (Class<?> mapperClass : allMappers) {
					Map<String, Object> beforeFields = beforeStandalone.get(mapperClass);
					Map<String, Object> afterFields = afterStandalone.get(mapperClass);
					if (!Objects.equals(beforeFields, afterFields)) {
						handleViolation(
								session,
								CODE_FAILED_REQUEST_PARTIAL_MUTATION,
								"msg=" + HexUtil.toHexString(session.msgId)
										+ ", " + failureReason
										+ ", domain=STANDALONE_MEMORY, module=" + module.getClass().getSimpleName()
										+ ", mapper=" + mapperClass.getSimpleName()
										+ ", dirtyFields=" + diffKeys(beforeFields, afterFields));
					}
				}
				Map<String, Object> beforeMain = session.failedBaselineMainByModule.get(key);
				Map<String, Object> afterMain = PersistenceAuditSnapshotter.extractMainDomainSnapshot(module);
				if (afterMain != null && !Objects.equals(beforeMain, afterMain)) {
					handleViolation(
							session,
							CODE_FAILED_REQUEST_PARTIAL_MUTATION,
							"msg=" + HexUtil.toHexString(session.msgId)
									+ ", " + failureReason
									+ ", domain=MAIN_MEMORY, module=" + module.getClass().getSimpleName()
									+ ", dirtyFields=" + diffKeys(beforeMain, afterMain));
				}
			}
		});
	}

	private static void verifyDualDomainPersistence(RequestAuditSession session) {
		Map<String, BasePlayerModule> modules = session.player.getModules();
		if (modules == null || modules.isEmpty()) {
			return;
		}
		Map<String, BasePlayerModule> changedMainModules = new HashMap<>();
		Map<String, Map<String, Object>> afterMainSnapshots = new HashMap<>();

		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (Map.Entry<String, BasePlayerModule> entry : modules.entrySet()) {
				String key = entry.getKey();
				BasePlayerModule module = entry.getValue();
				if (module == null) {
					continue;
				}
				Map<String, Object> beforeMain = session.beforeMainByModule.get(key);
				Map<String, Object> afterMain = PersistenceAuditSnapshotter.extractMainDomainSnapshot(module);
				if (afterMain != null && (beforeMain == null || !Objects.equals(beforeMain, afterMain))) {
					changedMainModules.put(key, module);
					afterMainSnapshots.put(key, afterMain);
				}
				Map<Class<?>, Map<String, Object>> afterStandalone = PersistenceAuditSnapshotter.extractStandaloneByMapper(module);
				Map<Class<?>, Map<String, Object>> beforeStandalone = session.failedBaselineStandaloneByModule.getOrDefault(key, Map.of());
				java.util.Set<Class<?>> allStandaloneMappers = new java.util.LinkedHashSet<>(beforeStandalone.keySet());
				allStandaloneMappers.addAll(afterStandalone.keySet());
				for (Class<?> mapperClass : allStandaloneMappers) {
					Map<String, Object> beforeFields = beforeStandalone.get(mapperClass);
					Map<String, Object> afterFields = afterStandalone.get(mapperClass);
					if (!Objects.equals(beforeFields, afterFields) && !session.recordedWriteMappers.contains(mapperClass)) {
						handleViolation(
								session,
								CODE_STANDALONE_TABLE_UNPERSISTED,
								"msg=" + HexUtil.toHexString(session.msgId)
										+ ", module=" + module.getClass().getSimpleName()
										+ ", mapper=" + mapperClass.getSimpleName()
										+ ", changedFields=" + diffKeys(beforeFields, afterFields));
					}
				}
			}
		});

		if (changedMainModules.isEmpty()) {
			return;
		}
		if (!session.writeGuardEntered) {
			handleViolation(
					session,
					CODE_PERSISTENCE_ROUNDTRIP_MISMATCH,
					"msg=" + HexUtil.toHexString(session.msgId)
							+ ", modules=" + changedMainModules.keySet()
							+ ", reason=主表状态发生变更但未进入 PlayerWriteGuard 保护作用域");
			// 仅在 FAIL_FAST 模式下已抛错终止；WARN_ONLY 模式下继续执行 CBOR 冷读往返核验以暴露真实序列化缺陷
		}

		// 仅对本次发生变更的主表模块子集执行 CBOR+Snappy 压缩与冷读往返比对
		byte[] compressed = captureCompressedSubset(session, changedMainModules);
		if (compressed == null) {
			return;
		}
		HashMap<String, BasePlayerModule> reloaded = decompressSubset(session, compressed);
		if (reloaded == null) {
			return;
		}
		MailboxExecutionScope.runWithExemption(ExemptionReason.GM_AND_INSPECT, () -> {
			for (Map.Entry<String, Map<String, Object>> entry : afterMainSnapshots.entrySet()) {
				String key = entry.getKey();
				Map<String, Object> afterMain = entry.getValue();
				BasePlayerModule reloadedModule = reloaded.get(key);
				if (reloadedModule == null) {
					handleViolation(
							session,
							CODE_PERSISTENCE_ROUNDTRIP_MISMATCH,
							"msg=" + HexUtil.toHexString(session.msgId)
									+ ", module=" + key
									+ ", reason=CBOR 冷读重建后模块缺失");
					continue;
				}
				Map<String, Object> reloadedMain = PersistenceAuditSnapshotter.extractMainDomainSnapshot(reloadedModule);
				if (!Objects.equals(afterMain, reloadedMain)) {
					handleViolation(
							session,
							CODE_PERSISTENCE_ROUNDTRIP_MISMATCH,
							"msg=" + HexUtil.toHexString(session.msgId)
									+ ", module=" + reloadedModule.getClass().getSimpleName()
									+ ", diffFields=" + diffKeys(afterMain, reloadedMain));
				}
			}
		});
	}

	private static byte[] captureCompressedSubset(RequestAuditSession session, Map<String, BasePlayerModule> changedMainModules) {
		try {
			return MailboxExecutionScope.callWithExemption(
					ExemptionReason.SAVE_SNAPSHOT,
					() -> CborSnappyUtil.compress(new HashMap<>(changedMainModules)));
		} catch (Exception e) {
			log.warn("主表审计子集 CBOR 压缩失败 modules={}", changedMainModules.keySet(), e);
			handleViolation(
					session,
					CODE_PERSISTENCE_ROUNDTRIP_MISMATCH,
					"msg=" + HexUtil.toHexString(session.msgId)
							+ ", modules=" + changedMainModules.keySet()
							+ ", reason=CBOR 压缩失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private static HashMap<String, BasePlayerModule> decompressSubset(RequestAuditSession session, byte[] compressed) {
		try {
			return MailboxExecutionScope.callWithExemption(
					ExemptionReason.INIT_AND_LOAD,
					() -> (HashMap<String, BasePlayerModule>) CborSnappyUtil.decompress(compressed));
		} catch (Exception e) {
			log.warn("主表审计子集 CBOR 冷读解压失败", e);
			handleViolation(
					session,
					CODE_PERSISTENCE_ROUNDTRIP_MISMATCH,
					"msg=" + HexUtil.toHexString(session.msgId)
							+ ", reason=CBOR 冷读解压失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
			return null;
		}
	}

	private static void verifyRewardConservation(RequestAuditSession session) {
		if (session.rewardAuditExempt) {
			return;
		}
		verifyOutboundNotExceedCredited(session);
		if (!session.responseCaptured) {
			return;
		}
		if (!session.unnotifiedDirectLedger.isEmpty() && session.anyResponseHasRewardField) {
			Map<String, String> omitted = new LinkedHashMap<>();
			for (Map.Entry<String, Long> entry : session.unnotifiedDirectLedger.entrySet()) {
				String key = entry.getKey();
				long expected = entry.getValue() != null ? entry.getValue() : 0L;
				long actualInResp = session.responseRewardLedger.getOrDefault(key, 0L);
				if (expected == Long.MAX_VALUE || actualInResp == Long.MAX_VALUE) {
					BigInteger exactExpected = session.exactUnnotifiedOrDefault(key, expected);
					BigInteger exactActual = session.exactResponseOrDefault(key, actualInResp);
					if (exactActual.compareTo(exactExpected) < 0) {
						omitted.put(key, exactExpected.subtract(exactActual).toString());
					}
				} else if (actualInResp < expected) {
					omitted.put(key, Long.toString(expected - actualInResp));
				}
			}
			if (!omitted.isEmpty()) {
				handleViolation(
						session,
						CODE_REWARD_OMITTED,
						"msg=" + String.join(",", session.responseMsgLabels)
								+ ", omittedRewards=" + omitted
								+ ", unnotifiedDirectLedger=" + session.unnotifiedDirectLedger
								+ ", responseRewardLedger=" + session.responseRewardLedger);
			}
		}
	}

	private static void verifyOutboundNotExceedCredited(RequestAuditSession session) {
		if (session.rewardAuditExempt) {
			return;
		}
		// 无论是否捕获到业务 Response 或是否以非零错误码结束，出站总通知量（Response + RewardPush/RewardShowPush + 含奖励自定义 Push）不得超过权威入账总额
		for (Map.Entry<String, Long> entry : session.totalOutboundNotifiedLedger.entrySet()) {
			String key = entry.getKey();
			long notifiedCount = entry.getValue() != null ? entry.getValue() : 0L;
			long creditedCount = session.totalCreditedLedger.getOrDefault(key, 0L);
			boolean exceeded;
			if (notifiedCount == Long.MAX_VALUE || creditedCount == Long.MAX_VALUE) {
				// 饱和区间改用精确 BigInteger 对比，避免双方同时钳制在 Long.MAX_VALUE 时掩盖真实超发
				BigInteger exactNotified = session.exactOutboundOrDefault(key, notifiedCount);
				BigInteger exactCredited = session.exactCreditedOrDefault(key, creditedCount);
				exceeded = exactNotified.compareTo(exactCredited) > 0;
			} else {
				exceeded = notifiedCount > creditedCount;
			}
			if (exceeded) {
				String msgInfo = session.responseCaptured
						? String.join(",", session.responseMsgLabels)
						: HexUtil.toHexString(session.msgId);
				handleViolation(
						session,
						CODE_REWARD_EXCEEDS_LEDGER,
						"msg=" + msgInfo
								+ ", rewardKey=" + key
								+ ", outboundNotifiedCount=" + session.exactOutboundOrDefault(key, notifiedCount)
								+ ", responseCount=" + session.exactResponseOrDefault(key, session.responseRewardLedger.getOrDefault(key, 0L))
								+ ", creditedCount=" + session.exactCreditedOrDefault(key, creditedCount));
			}
		}
	}

	private static void handleViolation(RequestAuditSession session, String invariantCode, String summary) {
		long playerId = session.player.getPlayerId();
		if (session.enforcementMode == GuardEnforcementMode.FAIL_FAST) {
			throw new ArchitectureInvariantError(invariantCode, playerId, summary);
		}
		String bucketKey = invariantCode + ":" + HexUtil.toHexString(session.msgId);
		logRateLimitedDevViolation(bucketKey, invariantCode, playerId, summary, null);
	}

	private static String buildModuleInvariantSummary(
			String triggerSource,
			BasePlayerModule module,
			int msgId,
			Throwable cause) {
		StringBuilder sb = new StringBuilder();
		sb.append("trigger=").append(triggerSource);
		sb.append(", module=").append(module.getClass().getSimpleName());
		sb.append(", msg=").append(msgId != 0 ? HexUtil.toHexString(msgId) : "0");
		sb.append(", cause=").append(cause.getClass().getSimpleName());
		if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
			sb.append(": ").append(cause.getMessage());
		}
		return sb.toString();
	}

	private static void handleModuleInvariantViolation(
			GuardEnforcementMode enforcementMode,
			long playerId,
			String triggerSource,
			int msgId,
			BasePlayerModule module,
			ArchitectureInvariantError error) {
		String moduleName = module.getClass().getSimpleName();
		// 写越界违背在非生产态按架构红线不可降级，即使 WARN_ONLY 也必须记录日志并立即阻断
		if (enforcementMode == GuardEnforcementMode.FAIL_FAST
				|| ModuleFieldAccessGuard.CODE_MAILBOX_WRITE_VIOLATION.equals(error.getInvariantCode())) {
			log.error("[ARCHITECTURE_INVARIANT_VIOLATION] code={}, playerId={}, trigger={}, module={}, context={}",
					error.getInvariantCode(), playerId, triggerSource, moduleName,
					error.getContextSummary(), error);
			throw error;
		}
		// WARN_ONLY 模式下按模块细分限频桶并逐一留痕且不提前中断循环，避免多模块同码违背时相互抑制
		String bucketKey = error.getInvariantCode()
				+ ":" + (msgId != 0 ? HexUtil.toHexString(msgId) : triggerSource)
				+ ":" + moduleName;
		String rawSummary = error.getContextSummary();
		String contextSummary = (rawSummary != null && rawSummary.contains("trigger="))
				? rawSummary
				: "trigger=" + triggerSource + ", module=" + moduleName + ", context=" + rawSummary;
		logRateLimitedDevViolation(bucketKey, error.getInvariantCode(), playerId, contextSummary, error);
	}

	private static void logRateLimitedDevViolation(
			String bucketKey,
			String invariantCode,
			long playerId,
			String summary,
			Throwable error) {
		long nowNanos = System.nanoTime();
		// 按业务分桶键限频（容量上限 1024），避免不同协议或触发点互相吞掉 DEV 告警
		DevLogBucket bucket = DEV_LOG_BUCKETS.get(bucketKey);
		if (bucket == null) {
			String effectiveKey = DEV_LOG_BUCKETS.size() >= MAX_DEV_LOG_BUCKETS
					? DEV_LOG_OVERFLOW_BUCKET
					: bucketKey;
			bucket = DEV_LOG_BUCKETS.computeIfAbsent(effectiveKey, ignored -> new DevLogBucket(nowNanos));
		}
		long prev = bucket.lastLogNanos.get();
		if (nowNanos - prev < DEV_LOG_INTERVAL_NANOS || !bucket.lastLogNanos.compareAndSet(prev, nowNanos)) {
			bucket.suppressedCount.incrementAndGet();
			return;
		}
		long suppressed = bucket.suppressedCount.getAndSet(0L);
		if (error != null) {
			log.error("[ARCHITECTURE_INVARIANT_VIOLATION] code={}, playerId={}, suppressedSinceLast={}, context={}",
					invariantCode, playerId, suppressed, summary, error);
		} else {
			log.error("[ARCHITECTURE_INVARIANT_VIOLATION] code={}, playerId={}, suppressedSinceLast={}, context={}",
					invariantCode, playerId, suppressed, summary);
		}
	}

	/**
	 * 检查 Mapper 方法名是否命中已知读写前缀白名单（供静态守卫或单测核对独立表 Mapper 命名规范）。
	 *
	 * @param methodName Mapper 接口方法名
	 * @return true 表示已明确归类为写方法或只读方法
	 */
	public static boolean isRecognizedDaoMethodName(String methodName) {
		if (methodName == null || methodName.isBlank()) {
			return false;
		}
		String lower = methodName.toLowerCase(Locale.ROOT);
		return matchesAnyPrefix(lower, DAO_WRITE_METHOD_PREFIXES)
				|| isKnownReadDaoMethod(methodName);
	}

	private static Message parseMessage(int msgId, byte[] data) {
		if (PbProtocol.parsersMap == null) {
			return null;
		}
		Parser<?> parser = PbProtocol.parsersMap.get(msgId);
		if (parser == null) {
			return null;
		}
		try {
			Object parsed = parser.parseFrom(data);
			return parsed instanceof Message msg ? msg : null;
		} catch (Exception e) {
			log.warn("审计器解析出站 Protobuf 包失败 msgId={}", HexUtil.toHexString(msgId), e);
			return null;
		}
	}

	private static Set<String> diffKeys(Map<String, Object> left, Map<String, Object> right) {
		Set<String> diffs = new HashSet<>();
		Set<String> allKeys = new HashSet<>();
		if (left != null) {
			allKeys.addAll(left.keySet());
		}
		if (right != null) {
			allKeys.addAll(right.keySet());
		}
		for (String key : allKeys) {
			Object lv = left != null ? left.get(key) : null;
			Object rv = right != null ? right.get(key) : null;
			if (!Objects.equals(lv, rv)) {
				diffs.add(key);
			}
		}
		return diffs;
	}

	/**
	 * 单次最外层业务请求的运行时审计上下文。
	 */
	public static final class RequestAuditSession {
		/** 当前请求归属玩家 */
		private final Player player;
		/** 请求协议 ID */
		private final int msgId;
		/** 请求协议序号 */
		private final int seq;
		/** 本次请求生效的审计强度 */
		private final GuardEnforcementMode enforcementMode;
		/** Handler 类是否显式豁免运行时奖励守恒对账 */
		private final boolean rewardAuditExempt;
		/** 会话是否已结束（防止异步 Worker 线程在请求结束后继续向已关闭会话写入） */
		private volatile boolean closed;
		/** 是否实际进入业务 Invoker（排除重复 seq 重放及前置拦截） */
		private boolean invokerEntered;
		/** 是否进入 PlayerWriteGuard 保护作用域 */
		private boolean writeGuardEntered;
		/** 当前请求内事件传播嵌套深度 */
		private int eventDispatchDepth;
		/** 出站协议记录的首个或最新非零错误码 */
		private int lastErrorCode;
		/** 是否已捕获同步业务 Response */
		private boolean responseCaptured;
		/** 捕获到的响应协议标签列表（按到达顺序去重保留，避免多回包覆盖误导诊断） */
		private final List<String> responseMsgLabels = new java.util.ArrayList<>();
		/** 本次请求任意业务 Response 定义中是否包含 RewardInfo 字段（含嵌套子消息） */
		private boolean anyResponseHasRewardField;
		/** 本次请求全部权威入账奖励总量 */
		private final Map<String, Long> totalCreditedLedger = new LinkedHashMap<>();
		/** 仅在权威入账发生 long 上溢时记录精确 BigInteger 总量 */
		private final Map<String, BigInteger> creditedOverflowExact = new HashMap<>();
		/** 主链路未通过推送通知的直接奖励账本 */
		private final Map<String, Long> unnotifiedDirectLedger = new LinkedHashMap<>();
		/** 仅在未通知直接账本发生 long 上溢时记录精确 BigInteger 总量 */
		private final Map<String, BigInteger> unnotifiedOverflowExact = new HashMap<>();
		/** 业务回包响应中携带的奖励账本 */
		private final Map<String, Long> responseRewardLedger = new LinkedHashMap<>();
		/** 仅在业务回包响应账本发生 long 上溢时记录精确 BigInteger 总量 */
		private final Map<String, BigInteger> responseOverflowExact = new HashMap<>();
		/** 本次请求全部出站通知奖励总量（Response + RewardPush/RewardShowPush，用于防伪造推送与双重发奖） */
		private final Map<String, Long> totalOutboundNotifiedLedger = new LinkedHashMap<>();
		/** 仅在出站通知发生 long 上溢时记录精确 BigInteger 总量 */
		private final Map<String, BigInteger> outboundOverflowExact = new HashMap<>();
		/** 本次请求全部权威扣减资源总量（用于失败请求拦截半途扣费吞资产） */
		private final Map<String, Long> totalDebitedLedger = new LinkedHashMap<>();
		/** 仅在权威扣减发生 long 上溢时记录精确 BigInteger 总量 */
		private final Map<String, BigInteger> debitedOverflowExact = new HashMap<>();
		/** 本次请求登记的独立表写意图 Mapper 集合（支持 Worker 线程继承写入） */
		private final Set<Class<?>> recordedWriteMappers = ConcurrentHashMap.newKeySet();
		/** 请求前各模块主表 CBOR 域原始入口快照（仅用于成功请求双域持久化往返审计，不被幂等懒重置覆盖） */
		private final Map<String, Map<String, Object>> beforeMainByModule = new HashMap<>();
		/** 请求前各独立/混合模块按 Mapper 分组的原始 DbEntity 快照（仅用于成功请求独立表持久化审计） */
		private final Map<String, Map<Class<?>, Map<String, Object>>> beforeStandaloneByModule = new HashMap<>();
		/** 失败请求半截脏改检查专用主表基线（允许经 runIdempotentLazyReset 吸收干净模块的合法跨周期重置） */
		private final Map<String, Map<String, Object>> failedBaselineMainByModule = new HashMap<>();
		/** 失败请求半截脏改检查专用独立表基线 */
		private final Map<String, Map<Class<?>, Map<String, Object>>> failedBaselineStandaloneByModule = new HashMap<>();

		private RequestAuditSession(
				Player player,
				int msgId,
				int seq,
				GuardEnforcementMode enforcementMode,
				boolean rewardAuditExempt) {
			this.player = player;
			this.msgId = msgId;
			this.seq = seq;
			this.enforcementMode = enforcementMode;
			this.rewardAuditExempt = rewardAuditExempt;
		}

		/**
		 * 获取是否已实际进入业务 Invoker。
		 *
		 * @return true 表示已进入业务处理器方法
		 */
		public boolean isInvokerEntered() {
			return invokerEntered;
		}

		/**
		 * 获取是否已进入 {@code PlayerWriteGuard} 保护作用域。
		 *
		 * @return true 表示受写保护覆盖
		 */
		public boolean isWriteGuardEntered() {
			return writeGuardEntered;
		}

		/**
		 * 获取当前出站记录的非零错误码。
		 *
		 * @return 错误码，0 表示未记录失败
		 */
		public int getLastErrorCode() {
			return lastErrorCode;
		}

		/**
		 * 获取当前事件传播嵌套深度。
		 *
		 * @return 嵌套深度，非负
		 */
		public int getEventDispatchDepth() {
			return eventDispatchDepth;
		}

		private BigInteger exactCreditedOrDefault(String key, long fallback) {
			BigInteger exact = creditedOverflowExact.get(key);
			return exact != null ? exact : BigInteger.valueOf(fallback);
		}

		private BigInteger exactOutboundOrDefault(String key, long fallback) {
			BigInteger exact = outboundOverflowExact.get(key);
			return exact != null ? exact : BigInteger.valueOf(fallback);
		}

		private BigInteger exactUnnotifiedOrDefault(String key, long fallback) {
			BigInteger exact = unnotifiedOverflowExact.get(key);
			return exact != null ? exact : BigInteger.valueOf(fallback);
		}

		private BigInteger exactResponseOrDefault(String key, long fallback) {
			BigInteger exact = responseOverflowExact.get(key);
			return exact != null ? exact : BigInteger.valueOf(fallback);
		}
	}
}
