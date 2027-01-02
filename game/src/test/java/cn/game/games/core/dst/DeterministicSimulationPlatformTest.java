package cn.game.games.core.dst;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.dst.AsyncSimulationHooks;
import cn.game.core.dst.RpcSimulationHooks;
import cn.game.core.execute.ActorMailboxConcurrencySpec;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.remote.RemoteLoginServerInterface;
import cn.game.core.net.rpc.CallType;
import cn.game.core.net.rpc.RpcFactory;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.base.DbEntity;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.core.dst.concurrency.ConcurrencyModelCheckHarness;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.net.cross.CrossServer;
import cn.game.games.net.cross.activity.CrossActivityRouteMissingException;
import cn.game.games.net.cross.activity.service.CrossActivityServiceInterface;
import cn.game.games.net.cross.guild.service.GuildServiceInterface;
import cn.game.games.net.cross.remote.CrossServerInterface;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerSaveCoordinatorConcurrencySpec;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.DAO;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.LockUtil;
import cn.game.util.Rnd;
import cn.game.util.ServerType;
import cn.game.util.dst.DstNonProdGuard;
import cn.game.util.dst.LockSimulationHooks;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * 第四阶段单 JVM 确定性仿真平台（DST）全量标杆与防线校准测试套件。
 * 覆盖 {@code TC-DST-01}、{@code TC-DST-02}、{@code TC-DST-03}、{@code TC-DST-04}、{@code TC-DST-05} 与 {@code TC-DST-06}，
 * 并支持通过 {@code -Ddst.replay.seed=<seed>} 一键精确重放指定失败种子。
 */
public class DeterministicSimulationPlatformTest {

	private static final Logger log = LoggerFactory.getLogger(DeterministicSimulationPlatformTest.class);

	/** 一键单种子重放系统属性键 */
	private static final String REPLAY_SEED_PROP = "dst.replay.seed";
	/** 批量探索基准种子系统属性键（供夜间 Fuzzing 滚动探索） */
	private static final String BASE_SEED_PROP = "dst.baseSeed";
	/** 批量探索种子数量系统属性键（供夜间 Fuzzing 调整每轮样本数） */
	private static final String DEFAULT_SEEDS_PROP = "dst.defaultSeeds";
	/** 基线保存协调器单例（用于 @AfterEach 校验零覆写残留） */
	private static volatile PlayerSaveCoordinator baselineSaveCoordinator;
	/** 复用常量无害检查器（避免多次测试向只增不删的 DstNonProdGuard 重复追加新实例） */
	private static final java.util.function.BooleanSupplier NOOP_TEST_CHECKER = () -> false;

	@BeforeAll
	static void ensureTestRunMode() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, "TEST");
		ServerContext.getInstance().setRunMode();
		ClassManager.getInstance().init();
		baselineSaveCoordinator = PlayerSaveCoordinator.shared();
	}

	@AfterEach
	void ensureGlobalHooksAndTestModeClean() {
		System.setProperty(ServerContext.SERVER_RUN_MODE, "TEST");
		ServerContext.getInstance().setRunMode();
		Assertions.assertNull(AsyncSimulationHooks.current(), "@AfterEach: AsyncSimulationHooks 不得残留");
		Assertions.assertNull(LockSimulationHooks.current(), "@AfterEach: LockSimulationHooks 不得残留");
		Assertions.assertNull(RpcSimulationHooks.current(), "@AfterEach: RpcSimulationHooks 不得残留");
		Assertions.assertNull(DaoSimulationHooks.current(), "@AfterEach: DaoSimulationHooks 不得残留");
		Assertions.assertFalse(DateUtil.isFixedClockActive(), "@AfterEach: DateUtil 固定虚拟时钟不得残留");
		Assertions.assertFalse(DateUtil.isFixedZoneActive(), "@AfterEach: DateUtil 固定虚拟时区不得残留");
		Assertions.assertFalse(Rnd.isControlledRandomEnabled(), "@AfterEach: Rnd 受控随机源不得残留");
		Assertions.assertSame(baselineSaveCoordinator, PlayerSaveCoordinator.shared(),
				"@AfterEach: PlayerSaveCoordinator.shared() 必须还原至基线实例");
	}

	private static Long parseReplaySeed() {
		String raw = System.getProperty(REPLAY_SEED_PROP);
		if (raw == null || raw.isBlank()) {
			return null;
		}
		return Long.parseLong(raw.trim());
	}

	private static long parseBaseSeed(long defaultBaseSeed) {
		String raw = System.getProperty(BASE_SEED_PROP);
		if (raw == null || raw.isBlank()) {
			return defaultBaseSeed;
		}
		return Long.parseLong(raw.trim());
	}

	private static int parseSeedCount(int defaultCount) {
		String raw = System.getProperty(DEFAULT_SEEDS_PROP);
		if (raw == null || raw.isBlank()) {
			return defaultCount;
		}
		int parsed = Integer.parseInt(raw.trim());
		if (parsed <= 0) {
			throw new IllegalArgumentException(DEFAULT_SEEDS_PROP + " must be > 0, actual=" + parsed);
		}
		return parsed;
	}

	/** 跨服资产转移仿真 RPC 契约接口 */
	public interface CrossTransferRpc {
		/**
		 * 幂等转入跨服账户。
		 *
		 * @param txId 事务幂等键
		 * @param playerId 玩家 ID
		 * @param amount 转入金额
		 * @return 是否首次提交
		 */
		Future<Boolean> creditIdempotent(String txId, long playerId, long amount);

		/**
		 * 非幂等转入跨服账户（反例对照）。
		 *
		 * @param txId 事务标识
		 * @param playerId 玩家 ID
		 * @param amount 转入金额
		 * @return 恒返回 true
		 */
		Future<Boolean> creditNonIdempotent(String txId, long playerId, long amount);

		/**
		 * 查询远端幂等事务提交状态（用于超时后对账恢复）。
		 *
		 * @param txId 事务幂等键
		 * @return {@code true} 表示远端已提交
		 */
		Future<Boolean> queryCommitted(String txId);

		/**
		 * 触发远端同步架构不变量错误（用于验证 RPC 同步透传防线）。
		 *
		 * @return 永不正常返回
		 */
		Future<String> triggerInvariantError();

		/**
		 * 触发远端异步 Future 阶段架构不变量错误（用于验证 COMMITTED_BUT_TIMEOUT 异步透传防线）。
		 *
		 * @return 异步失败的 Future
		 */
		Future<String> triggerAsyncInvariantError();

		/**
		 * 原子尝试在远端写入撤销/退款墓碑（若远端已提交则返回 {@code false} 阻止误退款；否则写入墓碑返回 {@code true}）。
		 *
		 * @param txId 事务幂等键
		 * @return {@code true} 表示写入墓碑成功可安全退款，{@code false} 表示远端已提交不得退款
		 */
		default Future<Boolean> cancelIfNotCommitted(String txId) {
			return Future.succeededFuture(Boolean.FALSE);
		}

		/**
		 * 回显任意载荷（用于验证跨节点 RPC 序列化深拷贝 Fail-Closed 防线与非 Serializable Kryo 隔离）。
		 *
		 * @param payload 载荷对象
		 * @return 回显结果
		 */
		default Future<Object> echoPayload(Object payload) {
			return Future.succeededFuture(payload);
		}

		/**
		 * 异步返回一个损坏的 Serializable 载荷（用于验证异步 RPC 响应深拷贝失败绝不悬空 promise）。
		 *
		 * @return 携带损坏载荷的 Future
		 */
		default Future<Object> returnBrokenAsyncPayload() {
			return Future.succeededFuture(new BrokenSerializablePayload());
		}
	}

	/** 故意嵌套不可序列化字段的 Serializable 载荷（用于验证 P2-5 / P1-1 深拷贝 Fail-Closed 拒绝） */
	public static final class BrokenSerializablePayload implements Serializable {
		private static final long serialVersionUID = 1L;
		private final Object nonSerializableField = new Object();

		public Object getNonSerializableField() {
			return nonSerializableField;
		}
	}

	/** 非 Serializable 可变普通 DTO（用于验证 Q3/P2-3 经 CborSnappyUtil 深拷贝隔离引用） */
	public static class NonSerializableMutableDto {
		private String label;
		private int count;

		/** 无参构造供 CBOR 反序列化使用 */
		public NonSerializableMutableDto() {
		}

		public NonSerializableMutableDto(String label, int count) {
			this.label = label;
			this.count = count;
		}

		public String getLabel() {
			return label;
		}

		public void setLabel(String label) {
			this.label = label;
		}

		public int getCount() {
			return count;
		}

		public void setCount(int count) {
			this.count = count;
		}
	}

	/** ByteBuddy 具体类代理探针服务 */
	public static class ConcreteCrossProbeService {
		/**
		 * 返回当前执行节点 ID（验证具体类代理与 ScopedValue 节点身份）。
		 *
		 * @param tag 标记
		 * @return 响应串
		 */
		public Future<String> ping(String tag) {
			String node = RpcSimulationHooks.current() == null ? "NONE" : RpcSimulationHooks.current().currentCallerServerId();
			return Future.succeededFuture(node + ":" + tag);
		}
	}

	/** 独立表订单记录测试实体（非 final 以匹配真实 MBG 实体并兼容 CborSnappyUtil 多态类型包装） */
	public static class TestOrderEntity implements Serializable, DbEntity {
		/** 序列化版本号 */
		private static final long serialVersionUID = 1L;
		/** 订单幂等主键 */
		private String orderId;
		/** 归属玩家 ID */
		private long playerId;
		/** 订单金额 */
		private long amount;
		/** 落盘前回调 {@code beforeSave()} 执行标记 */
		private boolean beforeSaveInvoked;

		/** 无参构造供 CBOR 反序列化使用 */
		public TestOrderEntity() {
		}

		/**
		 * 构造测试订单实体。
		 *
		 * @param orderId 订单号
		 * @param playerId 玩家 ID
		 * @param amount 订单金额
		 */
		public TestOrderEntity(String orderId, long playerId, long amount) {
			this.orderId = orderId;
			this.playerId = playerId;
			this.amount = amount;
		}

		@Override
		public Class<?> getMapperClass() {
			return TestOrderMapper.class;
		}

		@Override
		public void beforeSave() {
			this.beforeSaveInvoked = true;
		}

		@Override
		public long ownerId() {
			return playerId;
		}

		@Override
		public Object primaryKey() {
			return orderId;
		}

		/**
		 * 获取订单主键。
		 *
		 * @return 订单号
		 */
		public String getOrderId() {
			return orderId;
		}

		/**
		 * 获取归属玩家 ID。
		 *
		 * @return 玩家 ID
		 */
		public long getPlayerId() {
			return playerId;
		}

		/**
		 * 获取订单金额。
		 *
		 * @return 订单金额
		 */
		public long getAmount() {
			return amount;
		}

		/**
		 * 判断是否已执行 {@link #beforeSave()}。
		 *
		 * @return {@code true} 表示已执行
		 */
		public boolean isBeforeSaveInvoked() {
			return beforeSaveInvoked;
		}
	}

	/** 独立表测试 Mapper 标记接口 */
	public interface TestOrderMapper {
	}

	/** 单次确定性重放结果快照 */
	private record ReplaySnapshot(
			String traceDigest,
			List<Long> timestamps,
			byte[] committedMainBytes,
			int leaseExpiryCount,
			int rndValue,
			long crossBalance) {
	}

	/**
	 * 验证同 seed 连续三次（含跨物理线程）比特级确定性重放、跨 seed 分支差异性、
	 * LockUtil 全量虚拟时钟入口以及多键错峰租约到期唤醒。
	 */
	@Test
	void testDeterministicSameSeedReplayAndCrossSeedExploration() throws Exception {
		long seedA = 20261227L;
		long seedB = 948271L;

		ReplaySnapshot run1 = executeBaselineReplayScenario(seedA);
		ReplaySnapshot run2 = executeBaselineReplayScenario(seedA);
		// 第三次在独立线程中运行同 seed，证明脱离 JVM 物理线程 ID 仍比特级一致
		AtomicReference<ReplaySnapshot> crossThreadRun = new AtomicReference<>();
		AtomicReference<Throwable> crossThreadErr = new AtomicReference<>();
		Thread runner = new Thread(() -> {
			try {
				crossThreadRun.set(executeBaselineReplayScenario(seedA));
			} catch (Throwable t) {
				log.error("跨线程确定性重放执行失败", t);
				crossThreadErr.set(t);
			}
		}, "dst-cross-thread-replay");
		runner.start();
		runner.join(10_000L);
		Assertions.assertFalse(runner.isAlive(), "跨线程确定性重放线程必须在 10s 超时前正常结束");
		Assertions.assertNull(crossThreadErr.get(), "跨线程重放不应抛出异常");
		ReplaySnapshot run3 = crossThreadRun.get();
		Assertions.assertNotNull(run3);

		ReplaySnapshot runB = executeBaselineReplayScenario(seedB);

		Assertions.assertEquals(run1.traceDigest(), run2.traceDigest(), "同 seed 第 1/2 次轨迹摘要必须比特级一致");
		Assertions.assertEquals(run2.traceDigest(), run3.traceDigest(), "同 seed 跨物理线程轨迹摘要必须比特级一致");
		Assertions.assertEquals(run1.timestamps(), run2.timestamps(), "同 seed 虚拟时间戳序列必须完全一致");
		Assertions.assertEquals(run2.timestamps(), run3.timestamps(), "同 seed 跨线程虚拟时间戳序列必须完全一致");
		Assertions.assertArrayEquals(run1.committedMainBytes(), run2.committedMainBytes(), "同 seed 主表压缩快照必须一致");
		Assertions.assertArrayEquals(run2.committedMainBytes(), run3.committedMainBytes(), "同 seed 跨线程主表快照必须一致");
		Assertions.assertEquals(run1.rndValue(), run2.rndValue(), "同 seed 业务随机值必须一致");
		Assertions.assertEquals(run1.crossBalance(), run2.crossBalance(), "同 seed 跨服余额必须一致");
		Assertions.assertTrue(run1.leaseExpiryCount() >= 3, "虚拟时钟推进必须触发单键及多键错峰锁租约过期");

		Assertions.assertNotEquals(run1.traceDigest(), runB.traceDigest(), "不同 seed 必须探索差异分支");
		Assertions.assertFalse(DateUtil.isFixedClockActive(), "仿真结束后必须卸载 DateUtil 固定虚拟时钟");
		Assertions.assertFalse(Rnd.isControlledRandomEnabled(), "仿真结束后必须重置 Rnd 受控随机源");

		// 补充审计加固边界回归（时区固定、整数防溢出、摘要抗换行注入、分区键防碰撞、多键锁部分过期、DAO 批量与跨日排空）
		verifyDstRuntimeBoundaryHardening();
	}

	private void verifyDstRuntimeBoundaryHardening() throws Exception {
		// F-09 & F-21: nextIntBetween 大区间无 int 溢出、NaN 概率拒绝、LinkKey 无 "->" 拼接碰撞
		DeterministicRandomStream rng = new DeterministicRandomStream(777L);
		int fullPos = rng.nextIntBetween(0, Integer.MAX_VALUE);
		Assertions.assertTrue(fullPos >= 0);
		rng.nextIntBetween(Integer.MIN_VALUE, Integer.MAX_VALUE);
		Assertions.assertThrows(IllegalArgumentException.class, () -> rng.chance(Double.NaN));
		Assertions.assertThrows(IllegalArgumentException.class, () -> rng.chance(Double.POSITIVE_INFINITY));
		Assertions.assertThrows(IllegalArgumentException.class, () -> rng.chance(Double.NEGATIVE_INFINITY));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> SimChaosPolicy.builder().rpcDropProbability(Double.NaN));
		SimChaosPolicy linkPolicy = SimChaosPolicy.builder().partitionOneWay("A->B", "C").build();
		Assertions.assertTrue(linkPolicy.isPartitioned("A->B", "C"));
		Assertions.assertFalse(linkPolicy.isPartitioned("A", "B->C"), "LinkKey 不得发生 '->' 字符串拼接碰撞");

		// P2-7: 05:00:00.500 时 peekNextBusinessDay5Millis 应指向当日 05:00:01.000 而非跳过整整 24 小时
		long msAt050000500 = LocalDateTime.of(2026, 1, 16, 5, 0, 0, 500_000_000)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		DeterministicSimClock clock05 = new DeterministicSimClock(msAt050000500);
		Assertions.assertEquals(msAt050000500 + 500L, clock05.peekNextBusinessDay5Millis(),
				"P2-7: 05:00:00.500 必须跳至当日 05:00:01.000，而非次日");

		// F-20 & P3-4: SimTraceRecorder.traceDigest 长度前缀防换行注入碰撞 + 失败报告保留头 10 尾 40
		DeterministicSimClock c1 = new DeterministicSimClock(1_000L);
		DeterministicSimClock c2 = new DeterministicSimClock(1_000L);
		SimTraceRecorder r1 = new SimTraceRecorder(1L, c1);
		SimTraceRecorder r2 = new SimTraceRecorder(1L, c2);
		r1.record("N", "A", "x\n2|1000|N|B|y");
		r2.record("N", "A", "x");
		r2.record("N", "B", "y");
		Assertions.assertNotEquals(r1.traceDigest(), r2.traceDigest(), "含换行符 detail 不得与两条独立事件产生相同 SHA-256");
		SimTraceRecorder longTrace = new SimTraceRecorder(9L, new DeterministicSimClock(1_000L));
		for (int i = 1; i <= 60; i++) {
			longTrace.record("N", "EV_" + i, "seq=" + i);
		}
		String report60 = longTrace.formatFailureReport("INV-01", "summary", "diff");
		Assertions.assertTrue(report60.contains("EV_1") && report60.contains("EV_60") && report60.contains("omitted 10 events"),
				"P3-4: 超过 50 条事件时失败报告必须保留头 10 条与尾 40 条");

		try (DeterministicClusterSim sim = DeterministicClusterSim.open(202699L).withDefaultTopology()) {
			// F-06: DateUtil 时区已固定对齐 DeterministicSimClock.DEFAULT_ZONE_ID
			Assertions.assertEquals(DeterministicSimClock.DEFAULT_ZONE_ID, DateUtil.currentZoneId());

			// F-23: advanceAcrossMidnight 必须按原排期时间触发窗口内排期事件，不得跳过后以未来时间执行
			long tStart = sim.clock().nowMillis();
			AtomicLong firedAt = new AtomicLong(-1L);
			sim.scheduler().scheduleAfter(500L, "pre.midnight.event", () -> firedAt.set(sim.clock().nowMillis()));
			long midnightTarget = sim.advanceAcrossMidnight();
			Assertions.assertEquals(tStart + 500L, firedAt.get(), "跨自然日推进必须先在原定时点排空窗口内事件");
			Assertions.assertEquals(midnightTarget, sim.clock().nowMillis());

			// F-13, F-25 & P2-10: initLock 拒绝空键、亚毫秒正租约向上取整 1ms、非持有者 RLock.unlock 抛 IllegalMonitorStateException
			Assertions.assertThrows(IllegalArgumentException.class, () -> LockUtil.initLock());
			Assertions.assertThrows(IllegalArgumentException.class, () -> LockUtil.initLock(" "));
			RLock subMsLock = LockUtil.tryLockSync(0L, 100L, TimeUnit.MICROSECONDS, "dst:subms:key");
			Assertions.assertNotNull(subMsLock, "P2-10: 亚毫秒正租约加锁应成功");
			Assertions.assertEquals(1L, subMsLock.remainTimeToLive(), "P2-10: 100us 正租约必须向上取整为 1ms，绝不误变永不过期");
			DeterministicScheduler.runAsActor(999L, () -> Assertions.assertThrows(IllegalMonitorStateException.class,
					subMsLock::unlock, "P2-10: 非持有者直调 RLock.unlock 必须按 Redisson 语义抛出 IllegalMonitorStateException"));
			sim.advanceVirtualMillis(2L);
			Assertions.assertFalse(subMsLock.isLocked(), "P2-10: 亚毫秒锁在 2ms 后必须正常过期");
			LockUtil.unlock(subMsLock);

			Assertions.assertNotNull(LockUtil.tryLockSync(0L, 10_000L, TimeUnit.MILLISECONDS, "dst:partial:A"));
			Assertions.assertNotNull(LockUtil.tryLockSync(0L, 2_000L, TimeUnit.MILLISECONDS, "dst:partial:B"));
			RLock partialMulti = LockUtil.initLock("dst:partial:A", "dst:partial:B");
			Assertions.assertTrue(partialMulti.isHeldByCurrentThread());
			Assertions.assertEquals(1, partialMulti.getHoldCount());
			Assertions.assertEquals(2_000L, partialMulti.remainTimeToLive());
			sim.advanceVirtualMillis(3_000L);
			Assertions.assertFalse(partialMulti.isHeldByCurrentThread(), "子键 B 过期后 MultiLock 不可仍视为持有");
			Assertions.assertEquals(0, partialMulti.getHoldCount(), "部分过期后 getHoldCount 必须返回 0");
			Assertions.assertEquals(-2L, partialMulti.remainTimeToLive(), "部分过期后 remainTimeToLive 必须返回 -2");
			LockUtil.unlock(partialMulti);

			// P1-1 & P2-9: 节点崩溃必须取消在途等待者防幽灵持锁，且存活异步锁回调保留原 actorId
			AtomicBoolean ghostCallbackFired = new AtomicBoolean(false);
			sim.callAsNode("GameServer-2", () -> {
				Assertions.assertNotNull(LockUtil.tryLockNoWait(60, "dst:ghost:wait"));
				return null;
			});
			sim.callAsNode("GameServer-1", () -> {
				DeterministicScheduler.runAsActor(888L, () -> LockUtil.lockAndRunAsync(ok -> ghostCallbackFired.set(true), "dst:ghost:wait"));
				return null;
			});
			sim.advanceVirtualMillis(5L);
			sim.crashAndColdBoot("GameServer-1");
			sim.callAsNode("GameServer-2", () -> {
				LockUtil.unlock(LockUtil.initLock("dst:ghost:wait"));
				return null;
			});
			sim.advanceVirtualMillis(100L);
			sim.drainAll();
			Assertions.assertFalse(ghostCallbackFired.get(), "P1-1: 崩溃节点的在途异步等锁回调绝不得在释放后复活执行");
			Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:ghost:wait"), "P1-1: 崩溃节点的在途等待者绝不得幽灵持锁");

			AtomicLong callbackActorId = new AtomicLong(-1L);
			DeterministicScheduler.runAsActor(777L, () -> LockUtil.lockAndRunAsync(ok -> {
				if (Boolean.TRUE.equals(ok)) {
					callbackActorId.set(DeterministicScheduler.currentActorId());
				}
			}, "dst:actor:ctx"));
			sim.drainAll();
			Assertions.assertEquals(777L, callbackActorId.get(), "P2-9: 异步锁回调必须恢复发起方 actorId 上下文");

			// P1-2: lockAndRunAsync(batch) 单层 LOCK_ 前缀与 tryLockNoWait 互斥，且 failAction=null 安全无 NPE
			sim.lockManager().putSimulatedKv("dst:batch:k1", "v1");
			AtomicBoolean batchRan = new AtomicBoolean(false);
			RLock heldSinglePrefix = LockUtil.tryLockNoWait(30, "dst:batch:k1");
			Assertions.assertNotNull(heldSinglePrefix);
			DeterministicScheduler.runAsActor(555L, () ->
					LockUtil.lockAndRunAsync((List<?> vals) -> batchRan.set(true), (java.util.function.Consumer<?>) null, "dst:batch:k1"));
			sim.advanceVirtualMillis(6_000L);
			sim.drainAll();
			Assertions.assertFalse(batchRan.get(), "P1-2: lockAndRunAsync(batch) 必须与 tryLockNoWait 共享单层 LOCK_ 前缀互斥且 null failAction 不抛 NPE");
			LockUtil.unlock(heldSinglePrefix);

			// F-12 & P2-11: DAO 空列表返回 null、deleteBatch/insertBatch 真实行数、主键冲突阻断、update 缺行返回 0
			Assertions.assertNull(AsyncUtils.join(DAO.insertBatch(TestOrderMapper.class, List.of())));
			Assertions.assertNull(AsyncUtils.join(DAO.deleteBatch(TestOrderMapper.class, List.of())));
			TestOrderEntity existing = new TestOrderEntity("batch-del-1", 101L, 50L);
			TestOrderEntity missing = new TestOrderEntity("batch-del-missing", 101L, 50L);
			List<TestOrderEntity> insertMixed = new ArrayList<>();
			insertMixed.add(existing);
			insertMixed.add(null);
			Assertions.assertEquals(1, AsyncUtils.join(DAO.insertBatch(TestOrderMapper.class, insertMixed)),
					"P2-11: insertBatch 跳过 null 后必须返回真实插入行数 1");
			Assertions.assertThrows(IllegalStateException.class, () -> AsyncUtils.join(DAO.insert(existing)),
					"P2-11: 重复主键 DAO.insert 必须报 DST_DAO_DUPLICATE_PRIMARY_KEY");
			Assertions.assertEquals(0, AsyncUtils.join(DAO.update(missing)),
					"P2-11: DAO.update 不存在的行必须返回 0");
			List<TestOrderEntity> mixed = new ArrayList<>();
			mixed.add(existing);
			mixed.add(missing);
			mixed.add(null);
			Object deletedRows = AsyncUtils.join(DAO.deleteBatch(TestOrderMapper.class, mixed));
			Assertions.assertEquals(1, deletedRows, "deleteBatch 必须返回真实删除行数 1，而非列表长度 3");

			// P1-4: insertBatch 遇重复主键必须两阶段原子失败，绝不部分落盘
			TestOrderEntity batchA = new TestOrderEntity("batch-atomic-1", 10L, 100L);
			TestOrderEntity batchB = new TestOrderEntity("batch-atomic-2", 10L, 200L);
			TestOrderEntity batchDup = new TestOrderEntity("batch-atomic-1", 10L, 300L);
			Assertions.assertThrows(IllegalStateException.class,
					() -> AsyncUtils.join(DAO.insertBatch(TestOrderMapper.class, List.of(batchA, batchB, batchDup))),
					"P1-4: insertBatch 批内主键冲突必须抛出 DST_DAO_DUPLICATE_PRIMARY_KEY");
			Assertions.assertNull(sim.db().getStandaloneRow(TestOrderMapper.class.getName(), "batch-atomic-1"),
					"P1-4: 原子失败后第 1 条记录绝不得部分落盘");
			Assertions.assertNull(sim.db().getStandaloneRow(TestOrderMapper.class.getName(), "batch-atomic-2"),
					"P1-4: 原子失败后第 2 条记录绝不得部分落盘");

			// P1-3: SimulatedRFuture.cancel() 必须联动取消排期抢锁任务与 ContentionWaiter，绝不泄漏锁
			RFuture<Boolean> cancelledAsync = LockUtil.lockAsync("dst:r3:cancel:immediate");
			Assertions.assertTrue(cancelledAsync.cancel(true), "未完成的 lockAsync RFuture 必须允许 cancel");
			sim.advanceVirtualMillis(50L);
			sim.drainAll();
			Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:r3:cancel:immediate"),
					"P1-3: cancel() 后排期抢锁任务绝不得继续加锁造成漏锁");

			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:r3:cancel:contended", -101L, 1_000L));
			RLock contendedCancelLock = LockUtil.initLock("dst:r3:cancel:contended");
			RFuture<Boolean> contendedFuture = contendedCancelLock.tryLockAsync(5_000L, 30_000L, TimeUnit.MILLISECONDS);
			sim.advanceVirtualMillis(10L);
			Assertions.assertTrue(contendedFuture.cancel(true), "等待中的 ContentionWaiter RFuture 必须允许 cancel");
			sim.lockManager().releaseForExternalOwner("dst:r3:cancel:contended", -101L);
			sim.drainAll();
			Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:r3:cancel:contended"),
					"P1-3: cancel() 后原 ContentionWaiter 绝不得在锁释放时复活抢锁泄漏");

			// R5 P1-1 & P2-5: 锁归属严格对齐 Redisson (ownerNodeId, ownerActorId)——不同节点即便是同一默认 Actor 也必须互斥不可重入，同节点同主体允许重入；外部持有者不随当前节点崩溃被误释
			sim.runAsNode("GameServer-1", () -> {
				Assertions.assertTrue(LockUtil.initLock("dst:r5:crossmutex").tryLock(), "GameServer-1 首次加锁应成功");
				Assertions.assertTrue(LockUtil.initLock("dst:r5:crossmutex").tryLock(), "同节点同主体允许重入加锁");
				Assertions.assertEquals(2, LockUtil.initLock("dst:r5:crossmutex").getHoldCount());
			});
			sim.runAsNode("GameServer-2", () -> {
				Assertions.assertFalse(LockUtil.initLock("dst:r5:crossmutex").tryLock(),
						"R5 P1-1: 不同节点（即便同为 DEFAULT_ACTOR_ID）绝不得静默重入 GameServer-1 持有的锁");
				Assertions.assertFalse(LockUtil.initLock("dst:r5:crossmutex").isHeldByCurrentThread());
				Assertions.assertEquals(0, LockUtil.initLock("dst:r5:crossmutex").getHoldCount());
				Assertions.assertThrows(IllegalMonitorStateException.class,
						() -> LockUtil.initLock("dst:r5:crossmutex").unlock(),
						"R5 P1-1: 跨节点非持有者调用 unlock 必须抛 IllegalMonitorStateException");
			});
			sim.runAsNode("GameServer-1", () -> Assertions.assertTrue(
					sim.lockManager().acquireForExternalOwner("dst:r3:extowner", -102L, 60_000L)));
			sim.crashAndColdBoot("GameServer-1");
			Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:r5:crossmutex"),
					"默认 releaseLocksOnNodeCrash=true 时崩溃节点独占持有的 RLock 应释放");
			Assertions.assertTrue(sim.lockManager().isKeyLocked("dst:r3:extowner"),
					"P2-5: 外部哨兵持有者的锁绝不得随 GameServer-1 崩溃被误释");
			sim.lockManager().releaseForExternalOwner("dst:r3:extowner", -102L);

			// P2-7: releaseLocksOnNodeCrash=false 时，Watchdog 无限期锁在存活期间 60s 不过期，崩溃后降级 30s 到期释放
			sim.lockManager().setReleaseLocksOnNodeCrash(false);
			try {
				sim.runAsNode("GameServer-2", () -> Assertions.assertNotNull(
						LockUtil.tryLockNoExpiredNoWaitSync("dst:r3:watchdog")));
				sim.advanceVirtualMillis(60_000L);
				Assertions.assertTrue(sim.lockManager().isKeyLocked("dst:r3:watchdog"),
						"P2-7: 节点存活期间 Watchdog 锁（lease<=0）必须持续有效");
				sim.crashAndColdBoot("GameServer-2");
				Assertions.assertTrue(sim.lockManager().isKeyLocked("dst:r3:watchdog"),
						"P2-7: 崩溃瞬间（未满 30s Watchdog TTL）锁仍应残留");
				sim.advanceVirtualMillis(30_000L);
				Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:r3:watchdog"),
						"P2-7: 崩溃节点停止续期 30s 后 Watchdog 锁必须自动过期释放，避免伪死锁");
			} finally {
				sim.lockManager().setReleaseLocksOnNodeCrash(true);
			}

			// P2-6: SimulatedDB stageToken 防同字节 ABA 覆盖提交
			long abaPid = sim.requireNonSandboxPlayerId(19991L);
			PlayerData abaData = new PlayerData();
			abaData.setPlayerId(abaPid);
			abaData.setName("aba-same");
			SimulatedDB.StagedMainSnapshot staged1 = sim.db().stageMainSnapshotWithToken("GameServer-1", abaData);
			sim.db().discardUncommittedForNode("GameServer-1");
			SimulatedDB.StagedMainSnapshot staged2 = sim.db().stageMainSnapshotWithToken("GameServer-1", abaData);
			Assertions.assertNotEquals(staged1.stageToken(), staged2.stageToken());
			Assertions.assertThrows(IllegalStateException.class,
					() -> sim.db().commitStagedMainBytes("GameServer-1", abaPid, staged1.stageToken(), staged1.bytes()),
					"P2-6: 旧 stageToken 即使携带相同压缩字节也必须被拒绝，杜绝 ABA 复活提交");
			sim.db().commitStagedMainBytes("GameServer-1", abaPid, staged2.stageToken(), staged2.bytes());

			// P3-4: DeterministicRpcTransport.enqueueForcedFault 拒绝非 RPC 类别故障枚举
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.AWAIT_REENTRANT_REQUEST),
					"P3-4: 非 RPC 类别故障传入 enqueueForcedFault 必须抛出 IllegalArgumentException");

			// P1-2: crashAndColdBoot 在触发同步失败回调前必须已完成易失内存清空、bootEpoch 递增与旧保存协调器移除
			sim.node("GameServer-2").putMemory("dirty-key", "stale-value");
			int epochBeforeCrash = sim.node("GameServer-2").bootEpoch();
			PlayerSaveCoordinator oldCoord = sim.saveBridge().coordinatorForNode("GameServer-2");
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder().rpcDelayMs(50, 50).build());
			sim.node("GameServer-2").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));
			AtomicBoolean callbackObservedCleanState = new AtomicBoolean(false);
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "GameServer-2", ServerType.Game, 1L);
				rpc.queryCommitted("p1-2-check").onComplete(ar -> {
					boolean memCleared = sim.node("GameServer-2").getMemory("dirty-key") == null;
					boolean epochAdvanced = sim.node("GameServer-2").bootEpoch() == epochBeforeCrash + 1;
					boolean coordReplaced = sim.saveBridge().coordinatorForNode("GameServer-2") != oldCoord;
					boolean stillOfflineDuringCallback = !sim.node("GameServer-2").isOnline();
					callbackObservedCleanState.set(memCleared && epochAdvanced && coordReplaced && stillOfflineDuringCallback);
				});
				return null;
			});
			sim.crashAndColdBoot("GameServer-2");
			Assertions.assertTrue(callbackObservedCleanState.get(),
					"P1-2: crashAndColdBoot 同步失败回调触发时必须已清空易失内存、递增 bootEpoch、移除旧协调器且节点保持离线");
			Assertions.assertTrue(sim.node("GameServer-2").isOnline(), "P1-2: 崩溃回调排空后目标节点应恢复在线");

			// R4 P1-2: 调用方节点崩溃必须立即失败化其发出的在途 RPC 并阻断僵尸回调（同时健康远端仍可正常完成执行）
			AtomicBoolean zombieCallbackInvoked = new AtomicBoolean(false);
			AtomicBoolean callerCrashFailedImmediately = new AtomicBoolean(false);
			sim.db().initCrossAccount(77771L, 0L);
			sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 77771L);
				rpc.creditIdempotent("r4-caller-crash-tx", 77771L, 88L).onComplete(ar -> {
					if (ar.succeeded()) {
						zombieCallbackInvoked.set(true);
					} else if (ar.cause() instanceof TimeoutException te && te.getMessage().contains("DST_RPC_CALLER_CRASHED")) {
						callerCrashFailedImmediately.set(true);
					}
				});
				return null;
			});
			sim.crashAndColdBoot("GameServer-1");
			Assertions.assertTrue(callerCrashFailedImmediately.get(),
					"R4 P1-2: 调用方崩溃时其发出的在途 RPC 承诺必须立即以 DST_RPC_CALLER_CRASHED 失败");
			sim.advanceVirtualMillis(100L);
			sim.drainAll();
			Assertions.assertFalse(zombieCallbackInvoked.get(),
					"R4 P1-2: 调用方崩溃冷启后绝不得向旧回调投递成功响应");
			Assertions.assertTrue(sim.db().isCrossTxCommitted("r4-caller-crash-tx"),
					"R4 P1-2: 已入网的健康远端执行应真实提交，还原分布式调用方崩溃远端已入账语义");

			// R5 P1-1 & R4 P1-3: 同节点有限租期重入 Watchdog 后节点崩溃(releaseLocksOnNodeCrash=false)，锁须在 30s Watchdog TTL 后自动过期不永久泄漏
			sim.lockManager().setReleaseLocksOnNodeCrash(false);
			try {
				sim.runAsNode("GameServer-1", () -> {
					Assertions.assertNotNull(LockUtil.tryLockSync(0L, 10L, TimeUnit.SECONDS, "dst:r5:reentrant:watchdog"));
					Assertions.assertNotNull(LockUtil.tryLockNoExpiredNoWaitSync("dst:r5:reentrant:watchdog"));
					Assertions.assertEquals(2, LockUtil.initLock("dst:r5:reentrant:watchdog").getHoldCount());
				});
				sim.runAsNode("GameServer-2", () -> Assertions.assertNull(
						LockUtil.tryLockNoWait(5, "dst:r5:reentrant:watchdog"),
						"R5 P1-1: 跨节点 GameServer-2 必须被 GameServer-1 持有的 Watchdog 锁互斥阻塞"));
				sim.crashAndColdBoot("GameServer-1");
				Assertions.assertTrue(sim.lockManager().isKeyLocked("dst:r5:reentrant:watchdog"),
						"崩溃瞬间尚未满 30s Watchdog TTL，锁仍应残留");
				sim.advanceVirtualMillis(30_000L);
				Assertions.assertFalse(sim.lockManager().isKeyLocked("dst:r5:reentrant:watchdog"),
						"崩溃 30s 后 Watchdog 锁必须自动过期，绝不永久泄漏");
			} finally {
				sim.lockManager().setReleaseLocksOnNodeCrash(true);
			}

			// R5 P2-5: LockUtil.tryLockSync(wait, lease, null, key) 必须与生产一致按 SECONDS 等待，而非误按 MILLISECONDS
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:r5:nullunit", -105L, 5_000L));
			long beforeNullUnit = DateUtil.currentTimeMillis();
			Assertions.assertNull(LockUtil.tryLockSync(1L, 5L, null, "dst:r5:nullunit"));
			Assertions.assertEquals(1_000L, DateUtil.currentTimeMillis() - beforeNullUnit,
					"R5 P2-5: unit == null 时 DST 必须与生产对齐按 SECONDS 等待 1000ms 而非 1ms");
			sim.lockManager().releaseForExternalOwner("dst:r5:nullunit", -105L);

			// R5 P2-6: CrossServer#getCrossServerInterfaceForInit 必须接入 RpcSimulationHooks，未路由返回代理、已路由返回 null
			sim.node("CrossServer-1").registerService(CrossServerInterface.class,
					(CrossServerInterface) Proxy.newProxyInstance(CrossServerInterface.class.getClassLoader(),
							new Class<?>[] { CrossServerInterface.class }, (p, m, a) -> null));
			CrossServerInterface initProxy = CrossServer.getInstance()
					.getCrossServerInterfaceForInit(DistributedObjectType.CROSS_ACTIVITY, 8801L);
			Assertions.assertNotNull(initProxy, "R5 P2-6: 未路由对象应经 DST 返回 CrossServerInterface 仿真代理");
			sim.rpcTransport().bindObjectRoute(DistributedObjectType.CROSS_ACTIVITY, 8801L, "CrossServer-1");
			Assertions.assertNull(
					CrossServer.getInstance().getCrossServerInterfaceForInit(DistributedObjectType.CROSS_ACTIVITY, 8801L),
					"R5 P2-6: 已在 DST 路由表存在的对象 getCrossServerInterfaceForInit 应与生产一致返回 null");

			// R5 P2-7: SimulatedDaoBackend#executeDbTaskListAsync 必须恢复发起时的 CURRENT_ACTOR_ID 上下文
			interface TaskListActorMapper {
			}
			AtomicLong taskListActorObserved = new AtomicLong(-1L);
			sim.db().registerMapperHandler(TaskListActorMapper.class, (dbRef, method, args) -> {
				taskListActorObserved.set(DeterministicScheduler.currentActorId());
				return 1;
			});
			AtomicReference<Future<List<Object>>> taskListFutureRef = new AtomicReference<>();
			DeterministicScheduler.runAsActor(7373L, () -> taskListFutureRef.set(
					DAO.executeDbTaskList(List.of(new cn.game.games.net.game.db.DbTask(
							TaskListActorMapper.class, "insert", new TestOrderEntity("task-list-1", 7373L, 10L))))));
			AsyncUtils.join(taskListFutureRef.get());
			Assertions.assertEquals(7373L, taskListActorObserved.get(),
					"R5 P2-7: executeDbTaskListAsync 必须恢复发起时的 DeterministicScheduler.currentActorId()");

			// R5 P2-8: 调用方先崩溃后目标也崩溃时，pendingByTargetNode 保留的在途事件必须被精准取消并计入 targetCancelled
			AtomicInteger dualCrashRemoteCalls = new AtomicInteger(0);
			sim.node("CrossServer-1").registerService(CrossTransferRpc.class, new CrossTransferRpc() {
				@Override
				public Future<Boolean> creditIdempotent(String txId, long playerId, long amount) {
					dualCrashRemoteCalls.incrementAndGet();
					return Future.succeededFuture(Boolean.TRUE);
				}

				@Override
				public Future<Boolean> creditNonIdempotent(String txId, long playerId, long amount) {
					return Future.succeededFuture(Boolean.TRUE);
				}

				@Override
				public Future<Boolean> queryCommitted(String txId) {
					return Future.succeededFuture(Boolean.FALSE);
				}

				@Override
				public Future<String> triggerInvariantError() {
					return Future.succeededFuture("ok");
				}

				@Override
				public Future<String> triggerAsyncInvariantError() {
					return Future.succeededFuture("ok");
				}
			});
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder().rpcDelayMs(80, 80).build());
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 1L);
				rpc.creditIdempotent("r5-dual-crash-tx", 1L, 10L);
				return null;
			});
			sim.crashAndColdBoot("GameServer-1");
			int targetDiscardedAfterCallerCrash = sim.rpcTransport().discardPendingForNode("CrossServer-1");
			Assertions.assertTrue(targetDiscardedAfterCallerCrash >= 1,
					"R5 P2-8: 调用方崩溃后若目标节点紧接着崩溃，pendingByTargetNode 必须保留条目以便精准取消远端排期事件");
			sim.advanceVirtualMillis(120L);
			sim.drainAll();
			Assertions.assertEquals(0, dualCrashRemoteCalls.get(),
					"R5 P2-8: 目标节点取消后在途 RPC 绝不得再执行");

			// R5 Opt-1: SimChaosPolicy.rpcDropTimeoutMs 可精确模拟生产 30s 尺度丢包超时
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder()
					.rpcDropProbability(1.0)
					.rpcDropTimeoutMs(25_000)
					.build());
			long beforeCustomDrop = DateUtil.currentTimeMillis();
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 1L);
				java.util.concurrent.ExecutionException ex = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(rpc.queryCommitted("drop-scale"), 30_000L, TimeUnit.MILLISECONDS));
				Assertions.assertInstanceOf(TimeoutException.class, ex.getCause());
				return null;
			});
			Assertions.assertEquals(25_000L, DateUtil.currentTimeMillis() - beforeCustomDrop,
					"R5 Opt-1: rpcDropTimeoutMs(25_000) 必须在精确 +25_000ms 触发超时");
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());

			// R4 P2-5: SimulatedDaoBackend 异步回调必须恢复发起时的 actorId 上下文
			AtomicLong daoObservedActorId = new AtomicLong(-1L);
			AtomicReference<Future<Long>> actorCheckFutureRef = new AtomicReference<>();
			DeterministicScheduler.runAsActor(4242L, () -> actorCheckFutureRef.set(
					DAO.execute(4242L, () -> {
						long cur = DeterministicScheduler.currentActorId();
						daoObservedActorId.set(cur);
						return cur;
					})));
			Assertions.assertEquals(4242L, AsyncUtils.join(actorCheckFutureRef.get()),
					"R4 P2-5: DAO 异步回调必须恢复发起时的 DeterministicScheduler.currentActorId()");
			Assertions.assertEquals(4242L, daoObservedActorId.get());

			// R4 P2-7: insertBatch/deleteBatch 拒绝非 null 且非 DbEntity 元素
			List<Object> badBatch = new ArrayList<>();
			badBatch.add("not-a-db-entity");
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> AsyncUtils.join(DAO.execute(TestOrderMapper.class, "insertBatch", badBatch)),
					"R4 P2-7: insertBatch 遇到非 DbEntity 元素必须抛出 IllegalArgumentException");
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> AsyncUtils.join(DAO.execute(TestOrderMapper.class, "deleteBatch", badBatch)),
					"R4 P2-7: deleteBatch 遇到非 DbEntity 元素必须抛出 IllegalArgumentException");

			// R4 P3-3 & P3-4: advanceVirtualMillis 拒绝负数；awaitWithException 亚毫秒正超时向上取整 1ms
			Assertions.assertThrows(IllegalArgumentException.class, () -> sim.advanceVirtualMillis(-1L),
					"R4 P3-3: advanceVirtualMillis 必须拒绝负增量");
			long beforeSubMsAwait = DateUtil.currentTimeMillis();
			Assertions.assertThrows(TimeoutException.class,
					() -> AsyncUtils.awaitWithException(Promise.<String>promise().future(), 500L, TimeUnit.MICROSECONDS));
			Assertions.assertEquals(1L, DateUtil.currentTimeMillis() - beforeSubMsAwait,
					"R4 P3-4: 500us 亚毫秒正超时必须向上取整为 1ms，绝不静默截断为 0ms");
		}
		// R4 P2-1: SimChaosPolicy 配置 awaitMidnightProbability=1.0 时无需手动安装 injector 即可自动触发跨日
		long beforeDefaultMidnight = LocalDateTime.of(2026, 4, 1, 23, 59, 55)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		try (DeterministicClusterSim clockSim = DeterministicClusterSim.open(
				19999L,
				beforeDefaultMidnight,
				SimChaosPolicy.builder().awaitMidnightProbability(1.0).build())) {
			int dayBefore = DateUtil.getDay();
			Promise<String> pending = Promise.promise();
			clockSim.scheduler().scheduleAfter(5L, "complete", () -> pending.tryComplete("ok"));
			Assertions.assertEquals("ok", AsyncUtils.await(pending.future()));
			Assertions.assertNotEquals(dayBefore, DateUtil.getDay(),
					"R4 P2-1: 未显式注册自定义 AwaitChaosInjector 时，默认纯时钟混沌注入器必须自动推进跨日");
		}
		// R5 P2-11: 短 maxVirtualMillis 预算下默认跨日混沌注入器必须跳过超预算跨日跳跃，绝不误抛 MAX_VIRTUAL_TIME_EXCEEDED
		long morningOrigin = LocalDateTime.of(2026, 4, 1, 10, 0, 0)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		try (DeterministicClusterSim shortBudgetSim = DeterministicClusterSim.open(
				20001L,
				morningOrigin,
				SimChaosPolicy.builder().awaitMidnightProbability(1.0).awaitBusinessDay5Probability(1.0).build(),
				5_000,
				10_000L)) {
			Promise<String> pending = Promise.promise();
			shortBudgetSim.scheduler().scheduleAfter(5L, "complete", () -> pending.tryComplete("budget-ok"));
			Assertions.assertEquals("budget-ok", AsyncUtils.await(pending.future()),
					"R5 P2-11: 10s 预算下跨日跳跃超预算时默认注入器必须安全跳过而非触发假死锁");
			Assertions.assertTrue(
					shortBudgetSim.trace().snapshot().stream().anyMatch(e -> "SKIP_DEFAULT_CHAOS_MIDNIGHT_BUDGET".equals(e.category())),
					"R5 P2-11: 跳过超预算跨日注入时应留存诊断轨迹");
		}
		// R5 P2-10: SimulatedRFuture#hashCode() 跨独立仿真会话同种子完全确定性（告别 System.identityHashCode）
		int rfHash1;
		int rfHash2;
		try (DeterministicClusterSim hSim1 = DeterministicClusterSim.open(20002L)) {
			RFuture<Boolean> f1 = LockUtil.lockAsync("dst:r5:hash");
			rfHash1 = f1.hashCode();
			hSim1.drainAll();
		}
		try (DeterministicClusterSim hSim2 = DeterministicClusterSim.open(20002L)) {
			RFuture<Boolean> f2 = LockUtil.lockAsync("dst:r5:hash");
			rfHash2 = f2.hashCode();
			hSim2.drainAll();
		}
		Assertions.assertEquals(rfHash1, rfHash2, "R5 P2-10: 同种子下 SimulatedRFuture#hashCode() 必须严格确定性相等");

		// R5 Opt-2: RpcFactory 在 DST 激活态若钩子返回 null 必须 Fail-Closed 抛 DST_RPC_PROXY_NULL，绝不穿透至真实 Vert.x
		cn.game.core.dst.RpcSimulationHook nullProxyHook = new cn.game.core.dst.RpcSimulationHook() {
			@Override
			public String currentCallerServerId() {
				return "GameServer-1";
			}

			@Override
			public String resolveObjectServerId(DistributedObjectType objectType, long targetId) {
				return null;
			}

			@Override
			public <T> T resolveProxy(Class<T> clazz, CallType callType, String serverId, ServerType serverType, long objectId) {
				return null;
			}

			@Override
			public <T> List<T> resolveAllProxies(ServerType serverType, Class<T> clazz) {
				return List.of();
			}
		};
		RpcSimulationHooks.install(nullProxyHook);
		try {
			IllegalStateException proxyNullEx = Assertions.assertThrows(IllegalStateException.class,
					() -> RpcFactory.getImpl(CrossTransferRpc.class, null, CallType.LoadBalancer, null, ServerType.Cross, 0L));
			Assertions.assertTrue(proxyNullEx.getMessage().contains("DST_RPC_PROXY_NULL"),
					"R5 Opt-2: DST 模式下空代理必须 Fail-Closed 报错而非回退真实网络");
		} finally {
			RpcSimulationHooks.uninstall(nullProxyHook);
		}

		Assertions.assertEquals(ZoneId.systemDefault(), DateUtil.currentZoneId(), "关闭仿真后 DateUtil 时区必须恢复系统默认");
	}

	private ReplaySnapshot executeBaselineReplayScenario(long seed) throws Exception {
		SimChaosPolicy policy = SimChaosPolicy.builder()
				.rpcDelayMs(3, 18)
				.rpcReorderProbability(0.45)
				.build();
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(
				seed, DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, policy).withDefaultTopology()) {
			// 验证未推进时钟期间 DateUtil 绝对零漂移
			long t0 = DateUtil.currentTimeMillis();
			long t1 = DateUtil.currentTimeMillis();
			Assertions.assertEquals(t0, t1, "固定虚拟时钟在未推进期间必须零漂移");

			sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));

			// 验证 LockUtil 全入口（initLock / tryLockNoWait / tryLockNoExpiredNoWaitSync / acquire / acquireAsync / lockAsync / lockAndRunAsync / unlock(null)）
			LockUtil.unlock(null);
			RLock initLock = LockUtil.initLock("dst:init:" + seed);
			Assertions.assertTrue(initLock.tryLock());
			Assertions.assertTrue(initLock.isHeldByCurrentThread());
			RFuture<Void> unlockFuture = initLock.unlockAsync(DeterministicScheduler.currentActorId());
			unlockFuture.sync();
			Assertions.assertFalse(initLock.isLocked());

			RLock noWaitLock = LockUtil.tryLockNoWait(5, "dst:nowait:key");
			Assertions.assertNotNull(noWaitLock, "tryLockNoWait 空闲键必须加锁成功");
			DeterministicScheduler.runAsActor(2L, () ->
					Assertions.assertNull(LockUtil.tryLockNoWait(5, "dst:nowait:key"), "不同逻辑主体抢占已持有锁必须失败"));
			LockUtil.unlock(noWaitLock);

			RLock noExpLock = LockUtil.tryLockNoExpiredNoWaitSync("dst:noexp:key");
			Assertions.assertNotNull(noExpLock, "tryLockNoExpiredNoWaitSync 必须加锁成功");
			Assertions.assertEquals(-1L, noExpLock.remainTimeToLive(), "永不过期锁剩余 TTL 应为 -1");
			LockUtil.unlock(noExpLock);

			Assertions.assertTrue(LockUtil.acquire("dst:bucket:key", 5, TimeUnit.SECONDS));
			Assertions.assertFalse(LockUtil.acquire("dst:bucket:key", 5, TimeUnit.SECONDS), "租约未过期前重复 acquire 必须失败");
			sim.advanceVirtualMillis(5_001L);
			Assertions.assertTrue(LockUtil.acquire("dst:bucket:key", 5, TimeUnit.SECONDS), "虚拟时钟跨过租约后必须允许重新抢占");

			RFuture<Boolean> acquireAsyncFuture = LockUtil.acquireAsync("dst:bucket:async", 3, TimeUnit.SECONDS);
			acquireAsyncFuture.sync();
			Assertions.assertTrue(Boolean.TRUE.equals(acquireAsyncFuture.getNow()), "acquireAsync 必须成功返回");

			// 四键错峰租约到期唤醒测试（1s/2s/3s/4s，验证去重 ContentionWaiter 线性步数精准在 4s 唤醒而非指数级放大）
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:multi:A", -91L, 1_000L));
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:multi:B", -92L, 2_000L));
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:multi:C", -93L, 3_000L));
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner("dst:multi:D", -94L, 4_000L));
			long beforeMultiWait = DateUtil.currentTimeMillis();
			int stepsBeforeMulti = sim.scheduler().stepsExecuted();
			RLock multiContended = LockUtil.tryLockSync(6, 5, TimeUnit.SECONDS, "dst:multi:A", "dst:multi:B", "dst:multi:C", "dst:multi:D");
			Assertions.assertNotNull(multiContended, "四键错峰租约全部到期后 tryLockSync 必须成功唤醒抢锁");
			Assertions.assertEquals(4_000L, DateUtil.currentTimeMillis() - beforeMultiWait, "多键锁应在最晚租约到期毫秒精准唤醒");
			Assertions.assertTrue(sim.scheduler().stepsExecuted() - stepsBeforeMulti < 25, "四键错峰唤醒步数必须保持线性有界");
			LockUtil.unlock(multiContended);

			// 验证 tryLockAsync 超时与锁释放同 tick 竞态绝不泄漏锁（含 4 参重载）
			String raceKey = "dst:trylockasync:race";
			Assertions.assertTrue(sim.lockManager().acquireForExternalOwner(raceKey, -95L, 5_000L));
			RLock raceLock = LockUtil.initLock(raceKey);
			RFuture<Boolean> raceFuture = raceLock.tryLockAsync(100L, 5_000L, TimeUnit.MILLISECONDS, 77L);
			sim.scheduler().scheduleAfter(100L, "race.sameTickRelease",
					() -> sim.lockManager().releaseForExternalOwner(raceKey, -95L));
			sim.advanceVirtualMillis(200L);
			if (Boolean.FALSE.equals(raceFuture.getNow())) {
				Assertions.assertFalse(sim.lockManager().isKeyLocked(raceKey),
						"tryLockAsync 超时返回 FALSE 后绝不允许同 tick 释放竞态偷偷占锁导致永久泄漏");
			} else {
				raceLock.unlockAsync(77L).sync();
			}

			// 验证无 Redis 模拟 KV 批读 lockAndRunAsync(action, failAction, keys)
			sim.lockManager().putSimulatedKv("kv:a", "alpha");
			sim.lockManager().putSimulatedKv("kv:b", 42);
			AtomicReference<List<?>> batchValues = new AtomicReference<>();
			LockUtil.lockAndRunAsync(batchValues::set, fail -> Assertions.fail("不应加锁失败"), "kv:a", "kv:b");
			AtomicBoolean asyncLockRan = new AtomicBoolean(false);
			LockUtil.lockAndRunAsync(ok -> asyncLockRan.set(Boolean.TRUE.equals(ok)), "dst:async:run");
			RFuture<Boolean> lockAsyncFuture = LockUtil.lockAsync("dst:async:raw");
			sim.drainAll();
			Assertions.assertTrue(asyncLockRan.get(), "lockAndRunAsync 必须在仿真调度中执行");
			Assertions.assertTrue(Boolean.TRUE.equals(lockAsyncFuture.getNow()), "lockAsync 必须成功返回");
			Assertions.assertEquals(List.of("alpha", 42), batchValues.get(), "lockAndRunAsync 批读必须从内置模拟 KV 读取");

			long playerId = sim.requireNonSandboxPlayerId(10086L);
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, playerId);
				Future<Boolean> f1 = rpc.creditIdempotent("tx-1", playerId, 50L);
				Future<Boolean> f2 = rpc.creditIdempotent("tx-2", playerId, 75L);
				Assertions.assertTrue(AsyncUtils.await(f1));
				Assertions.assertTrue(AsyncUtils.await(f2));
				return null;
			});

			int rndValue = Rnd.nextInt(100_000);
			PlayerData pd = new PlayerData();
			pd.setPlayerId(playerId);
			pd.setName("hero-" + rndValue);
			pd.setLevel(10 + (rndValue % 50));
			Object owner = new Object();
			PlayerSaveCoordinator.Submission sub = PlayerSaveCoordinator.shared().submit(owner, pd, true);
			PlayerSaveCoordinator.Receipt receipt = AsyncUtils.await(sub.result());
			Assertions.assertNotNull(receipt);
			sim.drainAll();

			return new ReplaySnapshot(
					sim.trace().traceDigest(),
					sim.trace().virtualTimestamps(),
					sim.db().getCommittedMainBytes(playerId),
					sim.lockManager().leaseExpiryCount(),
					rndValue,
					sim.db().getCrossAccountBalance(playerId));
		}
	}

	/** 每日限购业务对照状态（用于挂起窗口并发重入、跨日、后台保存与断线重登守恒验证） */
	private static final class DailyShopState {
		/** 单次购买消耗金币 */
		private static final int UNIT_PRICE = 100;
		/** 每业务日限购上限 */
		private static final int DAILY_LIMIT = 1;

		/** 当前剩余金币 */
		private long gold;
		/** 初始金币基线 */
		private final long initialGold;
		/** 当前业务日已购次数 */
		private int dailyBuyCount;
		/** 上次记录的自然日锚点 */
		private int lastNaturalDay;
		/** 上次记录的 05:00 业务日锚点 */
		private int lastBusinessDay5;
		/** 历史累计发放奖励总数 */
		private int totalRewardsGranted;
		/** 当前业务日内购买次数 */
		private int totalPurchasesInCurrentPeriod;
		/** 玩家串行域防重入在途占位标记 */
		private boolean inFlight;
		/** 累计断线重登恢复次数 */
		private int reloginCount;
		/** 累计后台保存已提交次数 */
		private int backgroundSaveConfirmedCount;

		private DailyShopState(long initialGold, int naturalDay, int businessDay5) {
			this.gold = initialGold;
			this.initialGold = initialGold;
			this.lastNaturalDay = naturalDay;
			this.lastBusinessDay5 = businessDay5;
		}

		private void refreshDayBoundariesIfNeeded() {
			int currentNatural = DateUtil.getDay();
			int currentBusiness5 = DateUtil.getDayCustom();
			if (currentNatural != lastNaturalDay) {
				lastNaturalDay = currentNatural;
			}
			if (currentBusiness5 != lastBusinessDay5) {
				lastBusinessDay5 = currentBusiness5;
				dailyBuyCount = 0;
				totalPurchasesInCurrentPeriod = 0;
			}
		}

		private PlayerData snapshotToPlayerData(long playerId) {
			PlayerData snap = new PlayerData();
			snap.setPlayerId(playerId);
			snap.setExp((int) gold);
			snap.setLevel(dailyBuyCount);
			snap.setVipExpTotal(totalRewardsGranted);
			return snap;
		}

		private void reloadFromCommittedSnapshot(PlayerData committed) {
			if (committed == null) {
				return;
			}
			// 仅同步已持久化的最新基线状态并执行登录跨日刷新
			if (committed.getVipExpTotal() >= totalRewardsGranted) {
				this.gold = committed.getExp();
				this.dailyBuyCount = committed.getLevel();
				this.totalRewardsGranted = committed.getVipExpTotal();
			}
			refreshDayBoundariesIfNeeded();
		}

		/** 缺陷实现：挂起前检查余额与限购，恢复后未重检状态与业务日锚点即扣费发奖 */
		private void buyBuggy(DeterministicClusterSim sim, long playerId, String reqId, boolean useLockSuspend) {
			refreshDayBoundariesIfNeeded();
			if (gold < UNIT_PRICE || dailyBuyCount >= DAILY_LIMIT) {
				return;
			}
			suspendWindow(sim, reqId, useLockSuspend);
			gold -= UNIT_PRICE;
			dailyBuyCount++;
			totalPurchasesInCurrentPeriod++;
			totalRewardsGranted++;
			sim.trace().record("GameServer-1", "BUGGY_BUY_COMMIT",
					"req=" + reqId + ",gold=" + gold + ",daily=" + dailyBuyCount + ",rewards=" + totalRewardsGranted);
		}

		/** 正确实现：在挂起前占串行防重入位，恢复后重刷 05:00 业务日锚点并二次校验余额与限购上限 */
		private void buyFixed(DeterministicClusterSim sim, long playerId, String reqId, boolean useLockSuspend) {
			if (inFlight) {
				sim.trace().record("GameServer-1", "FIXED_BUY_REJECT_REENTRANT", "req=" + reqId);
				return;
			}
			inFlight = true;
			try {
				refreshDayBoundariesIfNeeded();
				if (gold < UNIT_PRICE || dailyBuyCount >= DAILY_LIMIT) {
					return;
				}
				suspendWindow(sim, reqId, useLockSuspend);
				refreshDayBoundariesIfNeeded();
				if (gold < UNIT_PRICE || dailyBuyCount >= DAILY_LIMIT) {
					sim.trace().record("GameServer-1", "FIXED_BUY_RECHECK_REJECT", "req=" + reqId);
					return;
				}
				gold -= UNIT_PRICE;
				dailyBuyCount++;
				totalPurchasesInCurrentPeriod++;
				totalRewardsGranted++;
				sim.trace().record("GameServer-1", "FIXED_BUY_COMMIT",
						"req=" + reqId + ",gold=" + gold + ",daily=" + dailyBuyCount + ",rewards=" + totalRewardsGranted);
			} finally {
				inFlight = false;
			}
		}

		private void suspendWindow(DeterministicClusterSim sim, String reqId, boolean useLockSuspend) {
			if (useLockSuspend) {
				String lockKey = "dst:shop:suspend:" + reqId;
				sim.lockManager().acquireForExternalOwner(lockKey, -55L, 8L);
				RLock lock = LockUtil.tryLockSync(50L, 1_000L, TimeUnit.MILLISECONDS, lockKey);
				LockUtil.unlock(lock);
				return;
			}
			Promise<Boolean> remoteCheck = Promise.promise();
			sim.scheduler().scheduleAfter(10L, "shop.remoteCheck:" + reqId, () -> remoteCheck.tryComplete(Boolean.TRUE));
			AsyncUtils.await(remoteCheck.future());
		}

		private String checkInvariant() {
			long deducted = initialGold - gold;
			long expectedDeducted = (long) UNIT_PRICE * totalRewardsGranted;
			if (gold < 0L) {
				return "negative gold=" + gold;
			}
			if (deducted != expectedDeducted) {
				return "deducted=" + deducted + " != expected=" + expectedDeducted;
			}
			if (dailyBuyCount < 0 || dailyBuyCount > DAILY_LIMIT) {
				return "dailyBuyCount out of range: " + dailyBuyCount + " > limit " + DAILY_LIMIT;
			}
			if (totalPurchasesInCurrentPeriod < 0 || totalPurchasesInCurrentPeriod > DAILY_LIMIT) {
				return "period purchases out of range: " + totalPurchasesInCurrentPeriod;
			}
			return null;
		}
	}

	/**
	 * 验证 AsyncUtils.await 与 LockUtil 双挂起窗口的重入/跨日/后台保存/断线重登混沌校准。
	 */
	@Test
	void testAsyncAwaitAndLockSuspensionChaosCalibration() {
		// 验证虚拟超时确定性触发 TimeoutException，零物理等待
		try (DeterministicClusterSim timeoutSim = DeterministicClusterSim.open(42L)) {
			Promise<String> never = Promise.promise();
			long wallStart = System.nanoTime();
			Assertions.assertThrows(TimeoutException.class,
					() -> AsyncUtils.awaitWithException(never.future(), 5_000L, TimeUnit.MILLISECONDS));
			long wallElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
			Assertions.assertTrue(wallElapsedMs < 2_000L, "虚拟超时不应阻塞物理时钟，实际耗时=" + wallElapsedMs + "ms");
		}

		// 验证自然日与 05:00 业务日在虚拟时钟跃迁下严格区分
		long beforeMidnight = LocalDateTime.of(2026, 2, 10, 23, 59, 55)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		try (DeterministicClusterSim daySim = DeterministicClusterSim.open(77L, beforeMidnight, SimChaosPolicy.clean())) {
			int nat0 = DateUtil.getDay();
			int biz0 = DateUtil.getDayCustom();
			daySim.advanceAcrossMidnight();
			int nat1 = DateUtil.getDay();
			int biz1 = DateUtil.getDayCustom();
			Assertions.assertNotEquals(nat0, nat1, "跨自然日午夜后 DateUtil.getDay() 必须前进");
			Assertions.assertEquals(biz0, biz1, "跨自然日午夜但未跨 05:00 业务日时 DateUtil.getDayCustom() 必须不变");
			daySim.advanceAcrossBusinessDay5();
			int biz2 = DateUtil.getDayCustom();
			Assertions.assertNotEquals(biz1, biz2, "跨 05:00 业务日后 DateUtil.getDayCustom() 必须前进");
		}

		// 反例校准（AsyncUtils.await 路径与 LockUtil.tryLockSync 路径均能抓出缺陷样本并同种子稳定复现）
		Long buggyAwaitSeed = findFirstBuggySeed(1000L, 1200L, false);
		Assertions.assertNotNull(buggyAwaitSeed, "AsyncUtils.await 挂起混沌必须捕获缺陷样本 INV-02 违背");
		String awaitReport1 = runShopSuspensionScenario(buggyAwaitSeed, true, false);
		String awaitReport2 = runShopSuspensionScenario(buggyAwaitSeed, true, false);
		Assertions.assertEquals(awaitReport1, awaitReport2, "同种子失败诊断报告必须比特级一致");
		Assertions.assertTrue(awaitReport1.contains("seed=" + buggyAwaitSeed));
		Assertions.assertTrue(awaitReport1.contains("run-dst-gate.ps1 -Seed " + buggyAwaitSeed));

		Long buggyLockSeed = findFirstBuggySeed(2000L, 2200L, true);
		Assertions.assertNotNull(buggyLockSeed, "LockUtil.tryLockSync 挂起混沌同样必须捕获缺陷样本 INV-02 违背");

		// 正例校准：连续 >= 500 个不同 seed 交替覆盖 await 与 LockUtil 挂起窗口，全部满足 INV-02
		Long replaySeed = parseReplaySeed();
		if (replaySeed != null) {
			String report = runShopSuspensionScenario(replaySeed, false, (replaySeed & 1L) != 0L);
			Assertions.assertNull(report, () -> "指定重放种子违背不变量:\n" + report);
		} else {
			int[] chaosHits = new int[5];
			long baseSeed = parseBaseSeed(50_000L);
			int totalSeeds = parseSeedCount(500);
			for (int i = 0; i < totalSeeds; i++) {
				long seed = baseSeed + i;
				boolean useLockSuspend = (i % 2) == 1;
				String report = runShopSuspensionScenario(seed, false, useLockSuspend, chaosHits);
				Assertions.assertNull(report, () -> "修复样本在 seed=" + seed + " 违背 INV-02:\n" + report);
			}
			if (totalSeeds >= 50) {
				Assertions.assertTrue(chaosHits[0] > 0, "P2-9: TC-DST-02 必须真实触发并发重入混沌注入");
				Assertions.assertTrue(chaosHits[1] > 0, "P2-9: TC-DST-02 必须真实触发跨 00:00 自然日混沌注入");
				Assertions.assertTrue(chaosHits[2] > 0, "P2-9: TC-DST-02 必须真实触发跨 05:00 业务日混沌注入");
				Assertions.assertTrue(chaosHits[3] > 0, "P2-9: TC-DST-02 必须真实触发后台保存混沌注入");
				Assertions.assertTrue(chaosHits[4] > 0, "P2-9: TC-DST-02 必须真实触发断线重登混沌注入");
			}
		}
	}

	private Long findFirstBuggySeed(long fromSeed, long toSeedExclusive, boolean useLockSuspend) {
		for (long seed = fromSeed; seed < toSeedExclusive; seed++) {
			if (runShopSuspensionScenario(seed, true, useLockSuspend) != null) {
				return seed;
			}
		}
		return null;
	}

	private String runShopSuspensionScenario(long seed, boolean buggyMode, boolean useLockSuspend) {
		return runShopSuspensionScenario(seed, buggyMode, useLockSuspend, null);
	}

	private String runShopSuspensionScenario(long seed, boolean buggyMode, boolean useLockSuspend, int[] chaosHits) {
		long startTime = LocalDateTime.of(2026, 3, 1, 23, 59, 55)
				.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli();
		SimChaosPolicy policy = SimChaosPolicy.builder()
				.awaitReentrancyProbability(0.65)
				.awaitMidnightProbability(0.35)
				.awaitBusinessDay5Probability(0.35)
				.awaitBackgroundSaveProbability(0.45)
				.awaitDisconnectReloginProbability(0.30)
				.build();

		try (DeterministicClusterSim sim = DeterministicClusterSim.open(seed, startTime, policy).withDefaultTopology()) {
			long playerId = sim.requireNonSandboxPlayerId(10001L);
			DailyShopState state = new DailyShopState(1000L, DateUtil.getDay(), DateUtil.getDayCustom());
			DeterministicRandomStream chaosRng = sim.random().derive(0xCAFE_BABEL);
			Object saveOwner = new Object();

			sim.scheduler().setAwaitChaosInjector((sched, ctx, timeoutMs) -> {
				if (chaosRng.chance(policy.awaitReentrancyProbability())) {
					sched.scheduleAfter(2L, "chaos.reentrantBuy", () -> {
						if (chaosHits != null) {
							chaosHits[0]++;
						}
						sim.trace().record("GameServer-1", "AWAIT_REENTRANT_REQUEST", "buggy=" + buggyMode);
						if (buggyMode) {
							state.buyBuggy(sim, playerId, "reentrant", false);
						} else {
							state.buyFixed(sim, playerId, "reentrant", false);
						}
					});
				}
				if (chaosRng.chance(policy.awaitMidnightProbability())) {
					sched.scheduleAfter(3L, "chaos.midnight", () -> {
						if (chaosHits != null) {
							chaosHits[1]++;
						}
						sim.advanceAcrossMidnight();
						sim.trace().record("GameServer-1", "AWAIT_MIDNIGHT_NEW_DAY", "day=" + DateUtil.getDay());
					});
				}
				if (chaosRng.chance(policy.awaitBusinessDay5Probability())) {
					sched.scheduleAfter(4L, "chaos.business5", () -> {
						if (chaosHits != null) {
							chaosHits[2]++;
						}
						sim.advanceAcrossBusinessDay5();
						sim.trace().record("GameServer-1", "AWAIT_BUSINESS_NEW_DAY5", "bizDay=" + DateUtil.getDayCustom());
					});
				}
				if (chaosRng.chance(policy.awaitBackgroundSaveProbability())) {
					sched.scheduleAfter(5L, "chaos.bgSave", () -> {
						if (chaosHits != null) {
							chaosHits[3]++;
						}
						PlayerData snap = state.snapshotToPlayerData(playerId);
						PlayerSaveCoordinator.shared().submit(saveOwner, snap, !sim.db().hasCommittedMainSnapshot(playerId))
								.result()
								.onSuccess(receipt -> {
									state.backgroundSaveConfirmedCount++;
									sim.trace().record("GameServer-1", "AWAIT_BACKGROUND_SAVE_OK",
											"gen=" + receipt.generation() + ",count=" + state.backgroundSaveConfirmedCount);
								});
					});
				}
				if (chaosRng.chance(policy.awaitDisconnectReloginProbability())) {
					sched.scheduleAfter(6L, "chaos.relogin", () -> {
						if (chaosHits != null) {
							chaosHits[4]++;
						}
						PlayerData cold = sim.db().loadCommittedMainSnapshot(playerId);
						state.reloadFromCommittedSnapshot(cold);
						state.reloginCount++;
						sim.trace().record("GameServer-1", "AWAIT_DISCONNECT_RELOGIN",
								"reloginCount=" + state.reloginCount + ",loaded=" + (cold != null));
					});
				}
			});

			for (int step = 0; step < 3; step++) {
				if (buggyMode) {
					state.buyBuggy(sim, playerId, "req-" + step, useLockSuspend);
				} else {
					state.buyFixed(sim, playerId, "req-" + step, useLockSuspend);
				}
				String violation = state.checkInvariant();
				if (violation != null) {
					return sim.trace().formatFailureReport("INV-02", violation,
							"gold=" + state.gold + ",daily=" + state.dailyBuyCount + ",rewards=" + state.totalRewardsGranted);
				}
			}
			sim.drainAll();
			if (state.backgroundSaveConfirmedCount > 0) {
				PlayerData persisted = sim.db().loadCommittedMainSnapshot(playerId);
				if (persisted == null || persisted.getPlayerId() != playerId) {
					return sim.trace().formatFailureReport("INV-02", "background save confirmed but cold load missing", "playerId=" + playerId);
				}
			}
			String finalViolation = state.checkInvariant();
			if (finalViolation != null) {
				return sim.trace().formatFailureReport("INV-02", finalViolation,
						"gold=" + state.gold + ",daily=" + state.dailyBuyCount + ",rewards=" + state.totalRewardsGranted);
			}
			return null;
		}
	}

	/**
	 * 验证单 JVM 多节点跨服 RPC COMMITTED_BUT_TIMEOUT、乱序、显式网络分区与 ServerHelper 全入口路由边界。
	 */
	@Test
	void testCrossServerRpcCommittedButTimeoutAndPartitionChaos() throws Exception {
		// 验证 ServerHelper 全边界、真实代理调用与单向/双向网络分区
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(3030L).withDefaultTopology()) {
			List<String> invokedOnNodes = new ArrayList<>();
			registerTrackingRpcStubs(sim, invokedOnNodes);
			sim.bindObjectRoute(DistributedObjectType.CROSS_ACTIVITY, 7001L, "CrossServer-1");
			sim.bindObjectRoute(DistributedObjectType.GUILD, 8001L, "CrossServer-1");
			sim.bindObjectRoute(DistributedObjectType.PLAYER, 9001L, "GameServer-2");

			Assertions.assertThrows(CrossActivityRouteMissingException.class, () -> ServerHelper.getCrossActivityProxy(0L));
			Assertions.assertThrows(CrossActivityRouteMissingException.class, () -> ServerHelper.getCrossActivityProxy(999999L));

			sim.callAsNode("GameServer-1", () -> {
				Assertions.assertEquals("GameServer-1", RpcSimulationHooks.current().currentCallerServerId());
				Assertions.assertThrows(IllegalArgumentException.class, () -> ServerHelper.getGameServerProxy(""));
				Assertions.assertThrows(IllegalArgumentException.class, () -> ServerHelper.getGameServerProxy("GameServer-1"));
				Assertions.assertThrows(IllegalArgumentException.class, () -> ServerHelper.getGameServerProxy("  GameServer-1  "));

				// 对全部 ServerHelper 代理执行真实远程调用并断言目标节点与路由语义生效
				ServerHelper.getCrossActivityProxy(7001L).queryActivitySnapshot(7001L, 1L);
				ServerHelper.getCrossActivityBalanceProxy().queryActivitySnapshot(7001L, 2L);
				Assertions.assertEquals("CrossServer-1:guild", ServerHelper.getGuildProxy(8001L).getGuildName(8001L));
				Assertions.assertTrue(ServerHelper.getPlayerProxy(9001L).addFriend(9001L, 1L, "GameServer-1"));
				Assertions.assertTrue(ServerHelper.getPlayerNodeProxy(9001L).addFriend(9001L, 2L, "GameServer-1"));
				Assertions.assertTrue(ServerHelper.getGameServerProxy("GameServer-2").addFriend(9001L, 3L, "GameServer-1"));
				Assertions.assertTrue(ServerHelper.getRemoteLoginInterfaceProxy().isAvailable());
				Assertions.assertEquals("CrossServer-1:guild",
						ServerHelper.getRemoteInterfaceProxy(ServerType.Cross, GuildServiceInterface.class, DistributedObjectType.GUILD, 8001L)
								.getGuildName(8001L));

				List<GameServerInterface> allGames = ServerHelper.getAllServerInterface(ServerType.Game, GameServerInterface.class);
				Assertions.assertEquals(2, allGames.size(), "在线 GameServer 应返回 2 个代理");

				// 验证具体类 ByteBuddy 代理的 equals 自反性、确定性 hashCode 与跨节点 ScopedValue 身份切换
				ConcreteCrossProbeService probe = RpcFactory.getImpl(
						ConcreteCrossProbeService.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 1L);
				ConcreteCrossProbeService probe2 = RpcFactory.getImpl(
						ConcreteCrossProbeService.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 1L);
				Assertions.assertEquals(probe, probe, "ByteBuddy 代理 equals 自反性必须成立");
				Assertions.assertEquals(probe.hashCode(), probe2.hashCode(), "P2-6: ByteBuddy 具体类代理必须具备确定性 hashCode");
				String pong = AsyncUtils.await(probe.ping("hello"));
				Assertions.assertEquals("CrossServer-1:hello", pong, "远端执行期间 ScopedValue 必须切换至目标节点身份");
				Assertions.assertEquals("GameServer-1", RpcSimulationHooks.current().currentCallerServerId(), "调用返回后调用方节点身份必须保持不变");

				// P2-2: 验证 CrossServer#getCrossServerInterface(DistributedObjectType, long) 接入 RpcSimulationHooks
				CrossServerInterface crossByObj = CrossServer.getInstance().getCrossServerInterface(DistributedObjectType.CROSS_ACTIVITY, 7001L);
				Assertions.assertNotNull(crossByObj, "P2-2: CrossServer.getCrossServerInterface 必须经 RpcSimulationHooks 返回仿真代理");
				Assertions.assertTrue(crossByObj.toString().contains("SimRpcProxy"), "P2-2: 代理必须由 DeterministicRpcTransport 构造");

				// P2-5 & P1-1 & P2-3: 校验损坏 Serializable 载荷在同步入参与异步响应路径均 Fail-Closed 不悬空，且非 Serializable POJO/JsonObject 经 Kryo/copy 深度隔离
				sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));
				CrossTransferRpc brokenRpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 1L);
				Assertions.assertThrows(IllegalStateException.class,
						() -> brokenRpc.echoPayload(new BrokenSerializablePayload()),
						"P2-5: 跨节点 RPC 入参序列化深拷贝失败必须 Fail-Closed 抛出 IllegalStateException");
				java.util.concurrent.ExecutionException asyncCopyEx = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(brokenRpc.returnBrokenAsyncPayload(), 1_000L, TimeUnit.MILLISECONDS),
						"P1-1: 异步 RPC 响应深拷贝失败必须立即 fail promise 而绝不悬空");
				Assertions.assertInstanceOf(IllegalStateException.class, asyncCopyEx.getCause());
				Assertions.assertTrue(asyncCopyEx.getCause().getMessage().contains("DST_RPC_DEEP_COPY_FAILED"));

				NonSerializableMutableDto localDto = new NonSerializableMutableDto("orig", 7);
				NonSerializableMutableDto echoedDto = (NonSerializableMutableDto) AsyncUtils.await(brokenRpc.echoPayload(localDto));
				Assertions.assertNotSame(localDto, echoedDto, "P2-3: 非 Serializable 可变 DTO 必须经 Kryo 深拷贝隔离引用");
				Assertions.assertEquals("orig", echoedDto.getLabel());
				echoedDto.setLabel("mutated");
				Assertions.assertEquals("orig", localDto.getLabel(), "P2-3: 修改跨节点返回 DTO 不得污染调用方本地对象");

				io.vertx.core.json.JsonObject localJson = new io.vertx.core.json.JsonObject().put("k", "v1");
				io.vertx.core.json.JsonObject echoedJson = (io.vertx.core.json.JsonObject) AsyncUtils.await(brokenRpc.echoPayload(localJson));
				Assertions.assertNotSame(localJson, echoedJson, "P2-3: Vert.x JsonObject 跨节点传递必须深拷贝隔离");
				echoedJson.put("k", "v2");
				Assertions.assertEquals("v1", localJson.getString("k"));

				// 验证显式单向/双向网络分区拦截（含 P2-2 反向单向分区拦截响应回包）
				sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder()
						.partitionOneWay("GameServer-1", "CrossServer-1")
						.build());
				java.util.concurrent.ExecutionException partEx1 = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(probe.ping("blocked"), 1_000L, TimeUnit.MILLISECONDS));
				Assertions.assertInstanceOf(TimeoutException.class, partEx1.getCause(), "单向分区异步 RPC 根因必须为 TimeoutException");

				sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder()
						.partitionOneWay("CrossServer-1", "GameServer-1")
						.build());
				sim.db().initCrossAccount(8888L, 0L);
				java.util.concurrent.ExecutionException revPartEx = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(brokenRpc.creditIdempotent("rev-part-tx", 8888L, 50L), 1_000L, TimeUnit.MILLISECONDS),
						"P2-2: 反向单向分区（Cross->Game）必须阻断回包并返回 TimeoutException");
				Assertions.assertInstanceOf(TimeoutException.class, revPartEx.getCause());
				Assertions.assertTrue(revPartEx.getCause().getMessage().contains("DST_RPC_RESPONSE_PARTITIONED"));
				Assertions.assertTrue(sim.db().isCrossTxCommitted("rev-part-tx"),
						"P2-2: 反向单向分区下远端应已真实执行并提交，仅回包被分区丢弃");

				sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder()
						.partitionBidirectional("GameServer-1", "GameServer-2")
						.build());
				Throwable partEx2 = Assertions.assertThrows(Throwable.class,
						() -> ServerHelper.getGameServerProxy("GameServer-2").addFriend(9001L, 4L, "GameServer-1"));
				Throwable partRoot2 = partEx2 instanceof TimeoutException ? partEx2 : partEx2.getCause();
				Assertions.assertInstanceOf(TimeoutException.class, partRoot2, "双向分区同步 RPC 根因必须为 TimeoutException");
				return null;
			});

			Assertions.assertTrue(invokedOnNodes.contains("CrossServer-1:CrossActivity"));
			Assertions.assertTrue(invokedOnNodes.contains("GameServer-2:GameServer"));
			Assertions.assertTrue(invokedOnNodes.contains("Login-1:Login"));
		}
		Assertions.assertNull(RpcSimulationHooks.current(), "关闭 DST 会话后 RpcSimulationHooks 必须清空恢复");

		// 反例校准：非幂等跨服重试在 COMMITTED_BUT_TIMEOUT 下必被捕获双花
		String nonIdempotentViolation = runCrossTransferScenario(88001L, false, true);
		Assertions.assertNotNull(nonIdempotentViolation, "非幂等实现在 COMMITTED_BUT_TIMEOUT 下必须检出 INV-03 双花违背");

		// 正例校准：>= 300 个混沌 seed（含延迟/乱序/分区/COMMITTED_BUT_TIMEOUT）全部守恒
		Long replaySeed = parseReplaySeed();
		AtomicInteger totalCommittedButTimeouts = new AtomicInteger(0);
		AtomicInteger totalDrops = new AtomicInteger(0);
		AtomicInteger totalReorders = new AtomicInteger(0);
		if (replaySeed != null) {
			String report = runCrossTransferScenario(replaySeed, true, false, totalCommittedButTimeouts, totalDrops, totalReorders);
			Assertions.assertNull(report, () -> "指定重放种子违背跨服守恒:\n" + report);
		} else {
			long baseSeed = parseBaseSeed(30_000L);
			int totalSeeds = parseSeedCount(300);
			for (int i = 0; i < totalSeeds; i++) {
				long seed = baseSeed + i;
				String report = runCrossTransferScenario(seed, true, false, totalCommittedButTimeouts, totalDrops, totalReorders);
				Assertions.assertNull(report, () -> "幂等跨服实现在 seed=" + seed + " 违背 INV-03:\n" + report);
			}
			if (totalSeeds >= 50) {
				Assertions.assertTrue(totalCommittedButTimeouts.get() > 0, "300 种子扫描必须真实注入 COMMITTED_BUT_TIMEOUT 故障");
				Assertions.assertTrue(totalDrops.get() > 0, "P2-9: 300 种子扫描必须真实注入 RPC_DROP_PARTITION 故障");
				Assertions.assertTrue(totalReorders.get() > 0, "P2-9: 300 种子扫描必须真实注入 RPC_REORDER 故障");
			}
		}

		// 补充 F-01 崩溃在途僵尸 RPC 防护、F-04/P1-7 持久化 cancelledCrossTxIds 墓碑跨崩溃拦截与 F-08 硬分区不吞定点故障回归
		verifyCrashZombieRpcPreventionAndTombstoneLateRpc();
	}

	private void verifyCrashZombieRpcPreventionAndTombstoneLateRpc() throws Exception {
		// F-01 & F-08: 节点崩溃必须取消在途 RPC 且硬分区不消耗 forcedFaultQueue
		SimChaosPolicy delayedPolicy = SimChaosPolicy.builder().rpcDelayMs(20, 20).build();
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(31001L,
				DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, delayedPolicy).withDefaultTopology()) {
			AtomicInteger deliveredCount = new AtomicInteger(0);
			sim.node("GameServer-2").registerService(CrossTransferRpc.class, new CrossTransferRpc() {
				@Override
				public Future<Boolean> creditIdempotent(String txId, long playerId, long amount) {
					deliveredCount.incrementAndGet();
					return Future.succeededFuture(Boolean.TRUE);
				}

				@Override
				public Future<Boolean> creditNonIdempotent(String txId, long playerId, long amount) {
					return Future.succeededFuture(Boolean.TRUE);
				}

				@Override
				public Future<Boolean> queryCommitted(String txId) {
					return Future.succeededFuture(Boolean.FALSE);
				}

				@Override
				public Future<String> triggerInvariantError() {
					return Future.succeededFuture("ok");
				}

				@Override
				public Future<String> triggerAsyncInvariantError() {
					return Future.succeededFuture("ok");
				}
			});

			AtomicReference<Future<Boolean>> inFlightRef = new AtomicReference<>();
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "GameServer-2", ServerType.Game, 1L);
				inFlightRef.set(rpc.creditIdempotent("zombie-tx", 1L, 100L));
				return null;
			});

			// 在 20ms 投递到期前对目标节点执行崩溃冷启，随后推进时钟 50ms
			sim.crashAndColdBoot("GameServer-2");
			sim.advanceVirtualMillis(50L);
			sim.drainAll();

			Assertions.assertTrue(inFlightRef.get().failed(), "崩溃前在途 RPC 必须失败，不得悬空");
			Assertions.assertInstanceOf(TimeoutException.class, inFlightRef.get().cause());
			Assertions.assertEquals(0, deliveredCount.get(), "F-01: 崩溃前旧代次僵尸 RPC 绝不得在冷启后的新节点复活执行");

			// F-08: 硬分区阻断时不得提前消费 forcedFaultQueue
			sim.rpcTransport().setChaosPolicy(SimChaosPolicy.builder()
					.partitionOneWay("GameServer-1", "GameServer-2")
					.build());
			sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT);
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "GameServer-2", ServerType.Game, 1L);
				Future<Boolean> blocked = rpc.creditIdempotent("part-tx", 1L, 10L);
				java.util.concurrent.ExecutionException partDropEx = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(blocked, 1_000L, TimeUnit.MILLISECONDS));
				Assertions.assertInstanceOf(TimeoutException.class, partDropEx.getCause());
				// 恢复分区后，刚才入队的定点 COMMITTED_BUT_TIMEOUT 仍应完整生效
				sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());
				java.util.concurrent.ExecutionException ex = Assertions.assertThrows(
						java.util.concurrent.ExecutionException.class,
						() -> AsyncUtils.awaitWithException(rpc.creditIdempotent("after-part-tx", 1L, 10L), 1_000L, TimeUnit.MILLISECONDS));
				Assertions.assertInstanceOf(TimeoutException.class, ex.getCause());
				Assertions.assertEquals(1, deliveredCount.get(), "恢复分区后保留的定点 COMMITTED_BUT_TIMEOUT 必须精准命中");
				return null;
			});
		}

		// F-04 & P1-7: 对应 Quint 模型 pendingMsgs + 持久化 cancelledCrossTxIds 墓碑：
		// 调用方超时并写入持久墓碑退款，即使 CrossServer-1 随后崩溃冷启、延迟旧 RPC 或晚到重发请求仍必被持久化墓碑拦截零双花
		SimChaosPolicy slowPolicy = SimChaosPolicy.builder().rpcDelayMs(50, 50).build();
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(31002L,
				DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, slowPolicy).withDefaultTopology()) {
			long playerId = sim.requireNonSandboxPlayerId(20999L);
			long initialTotal = 300L;
			long txAmount = 100L;
			AtomicLong gameBalance = new AtomicLong(initialTotal);
			AtomicLong frozenEscrow = new AtomicLong(0L);
			sim.db().initCrossAccount(playerId, 0L);
			sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));

			String txId = "tx-late-after-refund";
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, playerId);
				// 1. 预扣冻结至 frozenEscrow 并发出跨服 RPC（网络延迟 50ms）
				gameBalance.addAndGet(-txAmount);
				frozenEscrow.addAndGet(txAmount);
				Future<Boolean> delayedRpc = rpc.creditIdempotent(txId, playerId, txAmount);

				// 2. 在 10ms 处调用方触发超时，经对账确认 CrossServer 未提交 -> 持久化写入 SimulatedDB 取消墓碑并退款解冻
				Assertions.assertThrows(TimeoutException.class,
						() -> AsyncUtils.awaitWithException(delayedRpc, 10L, TimeUnit.MILLISECONDS));
				Assertions.assertFalse(sim.db().isCrossTxCommitted(txId));
				Assertions.assertTrue(sim.db().cancelCrossTxIfNotCommitted(txId), "未提交事务落持久墓碑必须成功");
				Assertions.assertTrue(sim.db().isCrossTxCancelled(txId));
				frozenEscrow.addAndGet(-txAmount);
				gameBalance.addAndGet(txAmount);

				// 3. 推进虚拟时间 100ms 让滞留于网络中的旧 RPC 晚到 CrossServer
				sim.advanceVirtualMillis(100L);
				sim.drainAll();

				// 4. P1-7: CrossServer-1 崩溃冷启并重新注册全新无状态服务实例后，再次收到迟到旧请求仍须被持久化墓碑拦截
				sim.crashAndColdBoot("CrossServer-1");
				sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));
				Boolean postCrashRetry = AsyncUtils.await(rpc.creditIdempotent(txId, playerId, txAmount));
				Assertions.assertFalse(Boolean.TRUE.equals(postCrashRetry),
						"P1-7: CrossServer 崩溃冷启后持久化墓碑仍必须拦截迟到旧事务入账");
				return null;
			});

			Assertions.assertEquals(initialTotal, gameBalance.get() + frozenEscrow.get() + sim.db().getCrossAccountBalance(playerId),
					"F-04/P1-7: 退款后延迟旧 RPC 晚到与跨崩溃重发均必须被持久墓碑拦截，总账严格守恒");
			Assertions.assertEquals(0, sim.db().getCrossTxCommitCount(txId), "写入墓碑后滞留旧 RPC 绝不得再次提交入账");
			Assertions.assertEquals(0L, frozenEscrow.get(), "对账退款后托管余额必须清零");

			// R5 P3-15: 对齐 Quint crashAfterDeductBeforeSend 动作——扣款冻结落盘后、发出 RPC 前 GameServer-1 崩溃冷启，经墓碑对账安全退款守恒
			String crashBeforeSendTx = "tx-crash-before-send-1";
			gameBalance.addAndGet(-txAmount);
			frozenEscrow.addAndGet(txAmount);
			Assertions.assertEquals(initialTotal, gameBalance.get() + frozenEscrow.get() + sim.db().getCrossAccountBalance(playerId));
			sim.crashAndColdBoot("GameServer-1");
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, playerId);
				Boolean cancelled = AsyncUtils.await(rpc.cancelIfNotCommitted(crashBeforeSendTx));
				Assertions.assertTrue(Boolean.TRUE.equals(cancelled),
						"R5 P3-15: 扣款后发 RPC 前崩溃场景对账取消墓碑必须成功并退款");
				frozenEscrow.addAndGet(-txAmount);
				gameBalance.addAndGet(txAmount);
				return null;
			});
			Assertions.assertEquals(initialTotal, gameBalance.get() + frozenEscrow.get() + sim.db().getCrossAccountBalance(playerId),
					"R5 P3-15: crashAfterDeductBeforeSend 恢复后全服总账严格守恒");
			Assertions.assertEquals(0L, frozenEscrow.get());
		}
	}

	private String runCrossTransferScenario(long seed, boolean idempotent, boolean forceFirstCommitTimeout) throws Exception {
		return runCrossTransferScenario(seed, idempotent, forceFirstCommitTimeout,
				new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
	}

	private String runCrossTransferScenario(
			long seed,
			boolean idempotent,
			boolean forceFirstCommitTimeout,
			AtomicInteger committedButTimeoutAccumulator,
			AtomicInteger dropAccumulator,
			AtomicInteger reorderAccumulator) throws Exception {
		SimChaosPolicy policy = SimChaosPolicy.builder()
				.rpcDelayMs(2, 20)
				.rpcReorderProbability(0.35)
				.rpcDropProbability(0.15)
				.rpcCommittedButTimeoutProbability(0.35)
				.build();
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(
				seed, DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, policy).withDefaultTopology()) {
			long playerId = sim.requireNonSandboxPlayerId(20088L);
			long initialTotal = 1_000L;
			AtomicLong gameBalance = new AtomicLong(initialTotal);
			AtomicLong frozenEscrow = new AtomicLong(0L);
			sim.db().initCrossAccount(playerId, 0L);
			sim.node("CrossServer-1").registerService(CrossTransferRpc.class, createCrossTransferImpl(sim.db()));

			if (forceFirstCommitTimeout) {
				sim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT);
			}

			List<String> txIds = List.of("tx-" + seed + "-1", "tx-" + seed + "-2", "tx-" + seed + "-3");
			sim.callAsNode("GameServer-1", () -> {
				CrossTransferRpc rpc = RpcFactory.getImpl(
						CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, playerId);
				for (String txId : txIds) {
					long transferAmount = 100L;
					gameBalance.addAndGet(-transferAmount);
					frozenEscrow.addAndGet(transferAmount);
					boolean settled = false;
					for (int attempt = 0; attempt < 5 && !settled; attempt++) {
						try {
							Future<Boolean> call = idempotent
									? rpc.creditIdempotent(txId, playerId, transferAmount)
									: rpc.creditNonIdempotent(txId, playerId, transferAmount);
							AsyncUtils.awaitWithException(call, 1_000L, TimeUnit.MILLISECONDS);
							settled = true;
						} catch (Exception e) {
							log.warn("跨服转账尝试触发异常，转入对账/重试 txId={} attempt={}", txId, attempt, e);
							if (idempotent) {
								try {
									Boolean remoteDone = AsyncUtils.awaitWithException(rpc.queryCommitted(txId), 1_000L, TimeUnit.MILLISECONDS);
									if (Boolean.TRUE.equals(remoteDone)) {
										settled = true;
									}
								} catch (Exception queryEx) {
									log.warn("跨服对账查询超时，继续下次幂等重试 txId={}", txId, queryEx);
								}
							}
						}
					}
					if (settled) {
						frozenEscrow.addAndGet(-transferAmount);
					} else {
						if (idempotent) {
							// R5 P3-15: 持续混沌策略下最多 12 次幂等取消墓碑重试，仅全部超时（模拟分区恢复）才做最终收敛
							Boolean cancelled = null;
							for (int cancelAttempt = 0; cancelAttempt < 12 && cancelled == null; cancelAttempt++) {
								try {
									cancelled = AsyncUtils.awaitWithException(rpc.cancelIfNotCommitted(txId), 1_000L, TimeUnit.MILLISECONDS);
								} catch (Exception cancelEx) {
									log.warn("跨服取消墓碑 RPC 混沌重试 txId={} attempt={}", txId, cancelAttempt, cancelEx);
								}
							}
							if (cancelled == null) {
								sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());
								cancelled = AsyncUtils.await(rpc.cancelIfNotCommitted(txId));
								sim.rpcTransport().setChaosPolicy(policy);
							}
							frozenEscrow.addAndGet(-transferAmount);
							if (Boolean.TRUE.equals(cancelled)) {
								gameBalance.addAndGet(transferAmount);
							}
						} else {
							sim.rpcTransport().setChaosPolicy(SimChaosPolicy.clean());
							Boolean remoteDone = AsyncUtils.await(rpc.queryCommitted(txId));
							frozenEscrow.addAndGet(-transferAmount);
							if (!Boolean.TRUE.equals(remoteDone)) {
								gameBalance.addAndGet(transferAmount);
							}
							sim.rpcTransport().setChaosPolicy(policy);
						}
					}
					if (idempotent) {
						long midTotal = gameBalance.get() + frozenEscrow.get() + sim.db().getCrossAccountBalance(playerId);
						Assertions.assertEquals(initialTotal, midTotal,
								"R5 P3-15: 单笔事务收敛后 gameBalance + frozenEscrow + crossBalance 必须严格守恒");
					}
				}
				return null;
			});

			// 排空全部网络中滞留的延迟旧 RPC，确保退款后晚到消息均被取消墓碑拦截、绝不双花
			sim.advanceVirtualMillis(500L);
			sim.drainAll();

			committedButTimeoutAccumulator.addAndGet(sim.rpcTransport().committedButTimeoutCount());
			dropAccumulator.addAndGet(sim.rpcTransport().droppedOrPartitionedCount());
			reorderAccumulator.addAndGet(sim.rpcTransport().reorderedCount());
			long totalAfter = gameBalance.get() + frozenEscrow.get() + sim.db().getCrossAccountBalance(playerId);
			if (totalAfter != initialTotal || frozenEscrow.get() != 0L) {
				return sim.trace().formatFailureReport("INV-03",
						"cross-server ledger mismatch: game=" + gameBalance.get()
								+ ", escrow=" + frozenEscrow.get()
								+ ", cross=" + sim.db().getCrossAccountBalance(playerId)
								+ ", expectedTotal=" + initialTotal,
						"totalAfter=" + totalAfter);
			}
			for (String txId : txIds) {
				int count = sim.db().getCrossTxCommitCount(txId);
				if (count > 1) {
					return sim.trace().formatFailureReport("INV-03",
							"duplicate cross tx commit detected: txId=" + txId + ", count=" + count,
							"totalAfter=" + totalAfter);
				}
			}
			return null;
		}
	}

	/**
	 * 验证五切点同步断电、异步在途写入窗口断电防复活、多节点崩溃隔离以及真实 CborSnappyUtil 冷重载恢复。
	 */
	@Test
	void testFiveCutpointPowerLossCrashAndColdReloadRecovery() throws Exception {
		// 沙盒号段与纯内存沙盒标记玩家均被 Fail-Closed 拒绝
		try (DeterministicClusterSim guardSim = DeterministicClusterSim.open(4001L)) {
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> guardSim.requireNonSandboxPlayerId(PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN));
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> guardSim.requireNonSandboxPlayerId(PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + 123L));

			long tempSandboxId = 88_888L;
			PlayerSaveCoordinator.markMemoryOnlySandboxPlayer(tempSandboxId);
			try {
				Assertions.assertThrows(IllegalArgumentException.class,
						() -> guardSim.requireNonSandboxPlayerId(tempSandboxId));
			} finally {
				PlayerSaveCoordinator.unmarkMemoryOnlySandboxPlayer(tempSandboxId);
			}
		}

		PlayerSaveCoordinator originalShared = PlayerSaveCoordinator.shared();

		for (PowerLossCutPoint cutPoint : PowerLossCutPoint.values()) {
			verifySinglePowerLossCutPoint(cutPoint);
		}
		verifyAsyncInFlightCrashNoResurrectionAndNodeIsolation();
		verifyMultiNodeMigrationCrashIsolationAndLockRelease();

		// 显式核验已提交主表原始 CBOR+Snappy 字节经 CborSnappyUtil.decompress 冷重载后与落盘对象完全一致
		try (DeterministicClusterSim coldSim = DeterministicClusterSim.open(4888L).withDefaultTopology()) {
			long coldPid = coldSim.requireNonSandboxPlayerId(20888L);
			PlayerData expectedCold = new PlayerData();
			expectedCold.setPlayerId(coldPid);
			expectedCold.setExp(888);
			expectedCold.setName("cold-cbor-verify");
			coldSim.db().commitMainSnapshot("GameServer-1", expectedCold);
			byte[] committedRawBytes = coldSim.db().getCommittedMainBytes(coldPid);
			Assertions.assertNotNull(committedRawBytes, "SimulatedDB 必须保留真实 CBOR+Snappy 已提交字节");
			PlayerData decompressedCold = CborSnappyUtil.decompress(committedRawBytes);
			Assertions.assertEquals(coldPid, decompressedCold.getPlayerId());
			Assertions.assertEquals(888, decompressedCold.getExp());
			Assertions.assertEquals("cold-cbor-verify", decompressedCold.getName());
		}

		Assertions.assertSame(originalShared, PlayerSaveCoordinator.shared(), "仿真结束后 PlayerSaveCoordinator.shared() 必须恢复原单例");
	}

	private void verifyAsyncInFlightCrashNoResurrectionAndNodeIsolation() throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(4999L).withDefaultTopology()) {
			long p1 = sim.requireNonSandboxPlayerId(20501L);
			long p2 = sim.requireNonSandboxPlayerId(20502L);

			// 为 GameServer-1 的玩家先落一版已提交基线快照
			PlayerData baseP1 = new PlayerData();
			baseP1.setPlayerId(p1);
			baseP1.setExp(500);
			baseP1.setName("committed-v1");
			sim.db().commitMainSnapshot("GameServer-1", baseP1);

			// 拉长异步保存延迟：GameServer-1 对 p1 连续提交 active + queued 双笔主表保存与独立表写；
			// 同时存活节点 GameServer-2 并发提交在途主表保存（p2）与独立表写
			sim.saveBridge().setWriteDelayMs(15L);
			Object ownerP1 = new Object();
			Object ownerP2 = new Object();
			sim.callAsNode("GameServer-1", () -> {
				PlayerData dirtyP1First = sim.db().loadCommittedMainSnapshot(p1);
				dirtyP1First.setExp(9991);
				dirtyP1First.setName("uncommitted-ghost-active");
				PlayerSaveCoordinator.shared().submit(ownerP1, dirtyP1First, false);

				PlayerData dirtyP1Queued = sim.db().loadCommittedMainSnapshot(p1);
				dirtyP1Queued.setExp(9992);
				dirtyP1Queued.setName("uncommitted-ghost-queued");
				PlayerSaveCoordinator.shared().submit(ownerP1, dirtyP1Queued, false);

				DAO.insert(new TestOrderEntity("ghost-order-gs1", p1, 999L));
				return null;
			});
			sim.callAsNode("GameServer-2", () -> {
				PlayerData gs2Data = new PlayerData();
				gs2Data.setPlayerId(p2);
				gs2Data.setExp(777);
				gs2Data.setName("surviving-main-gs2");
				PlayerSaveCoordinator.shared().submit(ownerP2, gs2Data, true);
				DAO.insert(new TestOrderEntity("surviving-order-gs2", p2, 333L));
				return null;
			});

			// 在延迟未到期前仅拔掉 GameServer-1 电源，然后推进时钟排空所有剩余事件
			sim.crashAndColdBoot("GameServer-1");
			sim.advanceVirtualMillis(200L);
			sim.drainAll();

			// 断言 GameServer-1 的 active 与 queued 两笔旧主表写及独立表写全部取消、绝不复活提交
			PlayerData afterP1 = sim.db().loadCommittedMainSnapshot(p1);
			Assertions.assertEquals(500, afterP1.getExp(), "GameServer-1 断电前在途与排队主表写均不得在冷启后复活提交");
			Assertions.assertEquals("committed-v1", afterP1.getName());
			Assertions.assertNull(sim.db().getStandaloneRow(TestOrderMapper.class.getName(), "ghost-order-gs1"),
					"GameServer-1 断电前未提交独立表写不得复活落盘");

			// 断言存活节点 GameServer-2 的在途主表保存与独立表写均毫发无损正常落盘
			PlayerData survivingMainP2 = sim.db().loadCommittedMainSnapshot(p2);
			Assertions.assertNotNull(survivingMainP2, "仅崩溃 GameServer-1 不得破坏存活节点 GameServer-2 的在途主表保存");
			Assertions.assertEquals(777, survivingMainP2.getExp());
			Assertions.assertEquals("surviving-main-gs2", survivingMainP2.getName());
			TestOrderEntity survivingOrder = sim.db().getStandaloneRow(TestOrderMapper.class.getName(), "surviving-order-gs2");
			Assertions.assertNotNull(survivingOrder, "仅崩溃 GameServer-1 不得误清存活节点 GameServer-2 的独立表写队列");
			Assertions.assertEquals(333L, survivingOrder.getAmount());

			// 断言冷启后的 GameServer-1 可立即以全新权威对象提交 p1 新快照，绝不报 OWNER_CHANGED
			Object boot2OwnerP1 = new Object();
			sim.callAsNode("GameServer-1", () -> {
				PlayerData coldP1 = sim.db().loadCommittedMainSnapshot(p1);
				coldP1.setExp(600);
				coldP1.setName("coldboot-v2");
				PlayerSaveCoordinator.Receipt receipt = AsyncUtils.join(
						PlayerSaveCoordinator.shared().submit(boot2OwnerP1, coldP1, false).result());
				Assertions.assertNotNull(receipt, "多节点场景下崩溃节点冷启后必须能凭新权威对象正常提交保存");
				return null;
			});
			Assertions.assertEquals(600, sim.db().loadCommittedMainSnapshot(p1).getExp());
		}
	}

	private void verifyMultiNodeMigrationCrashIsolationAndLockRelease() throws Exception {
		// F-02: 玩家从 GameServer-1 迁移至 GameServer-2 后，旧节点 GameServer-1 崩溃不得误清退存活节点 GameServer-2 的活跃 Lane
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(4998L).withDefaultTopology()) {
			long migratedPid = sim.requireNonSandboxPlayerId(20599L);
			Object gs1Owner = new Object();
			sim.callAsNode("GameServer-1", () -> {
				PlayerData v1 = new PlayerData();
				v1.setPlayerId(migratedPid);
				v1.setExp(100);
				v1.setName("gs1-v1");
				PlayerSaveCoordinator.Receipt r1 = AsyncUtils.join(
						PlayerSaveCoordinator.shared().submit(gs1Owner, v1, true).result());
				Assertions.assertNotNull(r1);
				Assertions.assertTrue(PlayerSaveCoordinator.shared().release(migratedPid, gs1Owner, () -> true));
				return null;
			});

			// P2-12: 即使旧节点 GameServer-1 仍有同一玩家的在途保存未落盘，新节点 GameServer-2 并发提交的新保存与活跃 Lane 也完全物理隔离
			sim.saveBridge().setWriteDelayMs(20L);
			Object gs2Owner = new Object();
			AtomicReference<PlayerSaveCoordinator.Submission> gs1InFlightRef = new AtomicReference<>();
			AtomicReference<PlayerSaveCoordinator.Submission> gs2SubRef = new AtomicReference<>();
			sim.callAsNode("GameServer-1", () -> {
				PlayerData staleGs1 = sim.db().loadCommittedMainSnapshot(migratedPid);
				staleGs1.setExp(999);
				staleGs1.setName("gs1-stale-inflight");
				gs1InFlightRef.set(PlayerSaveCoordinator.shared().submit(gs1Owner, staleGs1, false));
				return null;
			});
			sim.callAsNode("GameServer-2", () -> {
				PlayerData v2 = sim.db().loadCommittedMainSnapshot(migratedPid);
				v2.setExp(200);
				v2.setName("gs2-migrated-v2");
				gs2SubRef.set(PlayerSaveCoordinator.shared().submit(gs2Owner, v2, false));
				return null;
			});

			// 此时旧节点 GameServer-1 发生断电崩溃，但 GameServer-2 的在途保存与活跃 Lane 必须完全不受影响
			sim.crashAndColdBoot("GameServer-1");
			sim.advanceVirtualMillis(50L);
			sim.drainAll();

			Assertions.assertTrue(gs1InFlightRef.get().result().failed(), "P2-12: 崩溃旧节点 GameServer-1 的在途保存必须以失败排空");
			Assertions.assertTrue(gs2SubRef.get().result().succeeded(), "F-02/P2-12: 旧节点崩溃绝不得误杀已迁移至存活节点的在途保存");
			PlayerData persisted = sim.db().loadCommittedMainSnapshot(migratedPid);
			Assertions.assertEquals(200, persisted.getExp());
			Assertions.assertEquals("gs2-migrated-v2", persisted.getName());
			PlayerSaveCoordinator.Status gs2Status = sim.callAsNode("GameServer-2",
					() -> PlayerSaveCoordinator.shared().status(migratedPid));
			Assertions.assertNotNull(gs2Status, "F-02/P2-12: 旧节点崩溃绝不得误删存活节点的活跃 Lane");

			// R5 P1-2 & F-11: 默认 releaseExclusiveBucketsOnNodeCrash=false 忠实还原 Redis RBucket.trySet 纯 TTL 租约；RLock 默认崩溃释放；显式开启排他桶释放开关后崩溃立即释放
			sim.callAsNode("GameServer-1", () -> {
				Assertions.assertTrue(LockUtil.acquire("dst:crash:bucket", 60, TimeUnit.SECONDS));
				Assertions.assertNotNull(LockUtil.tryLockNoWait(60, "dst:crash:rlock"));
				return null;
			});
			sim.crashAndColdBoot("GameServer-1");
			sim.callAsNode("GameServer-2", () -> {
				Assertions.assertFalse(LockUtil.acquire("dst:crash:bucket", 10, TimeUnit.SECONDS),
						"R5 P1-2: 默认模式必须还原 Redis RBucket.trySet 纯 TTL 语义，节点崩溃后租约未到期前不可抢占");
				RLock recovered = LockUtil.tryLockNoWait(10, "dst:crash:rlock");
				Assertions.assertNotNull(recovered, "F-11: 默认 releaseLocksOnNodeCrash=true 时持锁节点崩溃后存活节点应立即获取 RLock");
				LockUtil.unlock(recovered);
				return null;
			});
			sim.advanceVirtualMillis(60_001L);
			sim.callAsNode("GameServer-2", () -> {
				Assertions.assertTrue(LockUtil.acquire("dst:crash:bucket", 10, TimeUnit.SECONDS),
						"R5 P1-2: 虚拟时钟越过 60s TTL 后存活节点必须可重新获取排他桶租约");
				return null;
			});
			// 显式开启 setReleaseExclusiveBucketsOnNodeCrash(true) 时崩溃立即释放排他桶
			sim.lockManager().setReleaseExclusiveBucketsOnNodeCrash(true);
			try {
				sim.runAsNode("GameServer-1", () -> Assertions.assertTrue(LockUtil.acquire("dst:crash:bucket:optin", 60, TimeUnit.SECONDS)));
				sim.crashAndColdBoot("GameServer-1");
				sim.runAsNode("GameServer-2", () -> Assertions.assertTrue(
						LockUtil.acquire("dst:crash:bucket:optin", 10, TimeUnit.SECONDS),
						"显式开启 releaseExclusiveBucketsOnNodeCrash=true 时崩溃应立即释放排他桶"));
			} finally {
				sim.lockManager().setReleaseExclusiveBucketsOnNodeCrash(false);
			}

			// F-14 & R4 P2-6: discardUncommittedForNode 清空暂存后，旧调用持 stageToken 与克隆字节调用 commitStagedMainBytes 必须被拒绝
			PlayerData staleSnap = new PlayerData();
			staleSnap.setPlayerId(migratedPid);
			staleSnap.setExp(9999);
			staleSnap.setName("stale-resurrect");
			SimulatedDB.StagedMainSnapshot stagedSnap = sim.db().stageMainSnapshotWithToken("GameServer-1", staleSnap);
			sim.db().discardUncommittedForNode("GameServer-1");
			Assertions.assertThrows(IllegalStateException.class,
					() -> sim.db().commitStagedMainBytes("GameServer-1", migratedPid, stagedSnap.stageToken(), stagedSnap.bytes()),
					"F-14/P2-6: 已丢弃的未提交暂存字节绝不得被旧调用复活提交");
			Assertions.assertEquals(200, sim.db().loadCommittedMainSnapshot(migratedPid).getExp());
		}
	}

	private void verifySinglePowerLossCutPoint(PowerLossCutPoint cutPoint) throws Exception {
		try (DeterministicClusterSim sim = DeterministicClusterSim.open(4100L + cutPoint.ordinal()).withDefaultTopology()) {
			long playerId = sim.requireNonSandboxPlayerId(20001L);
			String txId = "order-" + cutPoint.name();
			int initialGold = 500;
			int price = 120;

			PlayerData baseline = new PlayerData();
			baseline.setPlayerId(playerId);
			baseline.setName("player-init");
			baseline.setExp(initialGold);
			baseline.setLevel(1);
			baseline.setRegion("NONE");
			Object boot1Owner = new Object();
			PlayerSaveCoordinator.Receipt initReceipt = AsyncUtils.await(
					PlayerSaveCoordinator.shared().submit(boot1Owner, baseline, true).result());
			Assertions.assertNotNull(initReceipt);

			sim.db().armPowerLoss("GameServer-1", cutPoint);

			SimulatedDB.SimulatedPowerLossException caughtCrash = null;
			try {
				sim.callAsNode("GameServer-1", () -> {
					executeOrderPurchaseFlow(sim, boot1Owner, playerId, txId, price);
					return null;
				});
			} catch (SimulatedDB.SimulatedPowerLossException crash) {
				log.warn("命中预期模拟断电切点 cutPoint={}", cutPoint, crash);
				caughtCrash = crash;
			} catch (RuntimeException wrapped) {
				Throwable root = wrapped;
				java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
				while (root != null && visited.add(root) && !(root instanceof SimulatedDB.SimulatedPowerLossException)) {
					root = root.getCause();
				}
				if (root instanceof SimulatedDB.SimulatedPowerLossException crash) {
					log.warn("命中包装后的预期模拟断电切点 cutPoint={}", cutPoint, crash);
					caughtCrash = crash;
				} else {
					log.error("断电切点测试出现非预期运行时异常 cutPoint={}", cutPoint, wrapped);
					throw wrapped;
				}
			}
			Assertions.assertNotNull(caughtCrash, "切点 " + cutPoint + " 必须触发模拟断电异常");
			Assertions.assertEquals(cutPoint, caughtCrash.cutPoint());

			int epochBefore = sim.node("GameServer-1").bootEpoch();
			sim.crashAndColdBoot("GameServer-1");
			Assertions.assertEquals(epochBefore + 1, sim.node("GameServer-1").bootEpoch(), "冷启后节点代次必须递增");
			Assertions.assertNull(sim.node("GameServer-1").getMemory("player:" + playerId), "崩溃后节点易失内存必须清空");

			PlayerData coldLoaded = sim.db().loadCommittedMainSnapshot(playerId);
			Assertions.assertNotNull(coldLoaded, "冷启后必须能从已提交压缩字节解压恢复 PlayerData");
			TestOrderEntity coldOrder = sim.db().getStandaloneRow(TestOrderMapper.class.getName(), txId);

			if (cutPoint == PowerLossCutPoint.AFTER_DEDUCT
					|| cutPoint == PowerLossCutPoint.AFTER_REWARD
					|| cutPoint == PowerLossCutPoint.BEFORE_MAIN_SAVE) {
				Assertions.assertEquals(initialGold, coldLoaded.getExp(), cutPoint + " 未提交扣费必须随崩溃回滚");
				Assertions.assertEquals(1, coldLoaded.getLevel(), cutPoint + " 未提交发奖必须随崩溃回滚");
				Assertions.assertEquals("NONE", coldLoaded.getRegion(), cutPoint + " 未提交幂等标记不得残留");
				Assertions.assertNull(coldOrder, cutPoint + " 独立表订单不得存在");
			} else if (cutPoint == PowerLossCutPoint.BEFORE_STANDALONE_DAO) {
				Assertions.assertEquals(initialGold - price, coldLoaded.getExp(), "BEFORE_STANDALONE_DAO 主表已提交扣费必须保留");
				Assertions.assertEquals(2, coldLoaded.getLevel(), "BEFORE_STANDALONE_DAO 主表已提交发奖必须保留");
				Assertions.assertEquals(txId, coldLoaded.getRegion(), "BEFORE_STANDALONE_DAO 主表幂等键必须保留");
				Assertions.assertNull(coldOrder, "BEFORE_STANDALONE_DAO 独立表行尚未落盘");
			} else if (cutPoint == PowerLossCutPoint.AFTER_COMMIT_BEFORE_RESPONSE) {
				Assertions.assertEquals(initialGold - price, coldLoaded.getExp(), "AFTER_COMMIT_BEFORE_RESPONSE 主表扣费必须完整保留");
				Assertions.assertEquals(2, coldLoaded.getLevel(), "AFTER_COMMIT_BEFORE_RESPONSE 主表发奖必须完整保留");
				Assertions.assertEquals(txId, coldLoaded.getRegion(), "AFTER_COMMIT_BEFORE_RESPONSE 主表幂等键必须保留");
				Assertions.assertNotNull(coldOrder, "AFTER_COMMIT_BEFORE_RESPONSE 独立表行必须完整保留");
				Assertions.assertTrue(coldOrder.isBeforeSaveInvoked(), "独立表实体插入前必须执行过 beforeSave()");
			}

			Object boot2Owner = new Object();
			sim.callAsNode("GameServer-1", () -> {
				replayIdempotentOrderAfterColdBoot(sim, boot2Owner, playerId, txId, price);
				return null;
			});

			PlayerData finalMain = sim.db().loadCommittedMainSnapshot(playerId);
			TestOrderEntity finalOrder = sim.db().getStandaloneRow(TestOrderMapper.class.getName(), txId);
			Assertions.assertEquals(initialGold - price, finalMain.getExp(), cutPoint + " 恢复后余额必须精确扣费一次");
			Assertions.assertEquals(2, finalMain.getLevel(), cutPoint + " 恢复后奖励等级必须精确发放一次");
			Assertions.assertEquals(txId, finalMain.getRegion(), cutPoint + " 恢复后主表必须记录幂等键");
			Assertions.assertNotNull(finalOrder, cutPoint + " 恢复后独立表订单必须完整落盘");
			Assertions.assertEquals(price, finalOrder.getAmount());
			Assertions.assertTrue(finalOrder.isBeforeSaveInvoked(), "恢复路径独立表写入也必须执行 beforeSave()");
		}
	}

	private void executeOrderPurchaseFlow(
			DeterministicClusterSim sim,
			Object owner,
			long playerId,
			String txId,
			int price) {
		PlayerData working = sim.db().loadCommittedMainSnapshot(playerId);
		sim.node("GameServer-1").putMemory("player:" + playerId, working);

		// 扣费副作用后检查断电切点
		working.setExp(working.getExp() - price);
		sim.db().checkCutPoint("GameServer-1", PowerLossCutPoint.AFTER_DEDUCT);

		// 发奖副作用后检查断电切点
		working.setLevel(working.getLevel() + 1);
		working.setRegion(txId);
		sim.db().checkCutPoint("GameServer-1", PowerLossCutPoint.AFTER_REWARD);

		// 主表提交（内部在 stageMainSnapshot 后检查 BEFORE_MAIN_SAVE 切点）
		PlayerSaveCoordinator.Receipt receipt = AsyncUtils.join(
				PlayerSaveCoordinator.shared().submit(owner, working, false).result());
		Assertions.assertNotNull(receipt);

		// 独立表 DAO 写入（同时验证 RequestInvariantAuditor 先于 DaoSimulationHooks 登记写意图）
		TestOrderEntity order = new TestOrderEntity(txId, playerId, price);
		Player auditPlayer = new Player();
		auditPlayer.setPlayerId(playerId);
		IProtocol<?> stubProtocol = createNoOpProtocol(0x02000001);
		RequestInvariantAuditor.RequestAuditSession auditSession = RequestInvariantAuditor.beginRequest(null, auditPlayer, stubProtocol);
		Assertions.assertNotNull(auditSession, "非生产测试态应开启 RequestAuditSession");
		RequestInvariantAuditor.markInvokerEntered(true);
		Throwable daoThrown = null;
		try {
			Future<Object> daoFuture = DAO.insert(order);
			assertAuditSessionRecordedMapper(auditSession, TestOrderMapper.class);
			AsyncUtils.join(daoFuture);
		} catch (Throwable t) {
			log.warn("独立表 DAO 写入阶段捕获预期或运行异常 txId={}", txId, t);
			daoThrown = t;
			throw t;
		} finally {
			// SimulatedPowerLossException 模拟节点硬件断电（生产 JVM 瞬间失电不会执行请求尾审计），
			// 仅安全清退 ThreadLocal 会话避免测试泄漏，不按存活节点业务失败触发 FAILED_REQUEST_PARTIAL_MUTATION
			Throwable effectiveAuditFailure = containsPowerLossException(daoThrown) ? null : daoThrown;
			RequestInvariantAuditor.endRequestAndVerify(auditSession, effectiveAuditFailure);
		}
		DAO.flushSync(playerId, 5_000L, TimeUnit.MILLISECONDS);
		DAO.flushAll(5_000L, TimeUnit.MILLISECONDS);

		// 双表落盘完成后、响应发回前检查断电切点
		sim.db().checkCutPoint("GameServer-1", PowerLossCutPoint.AFTER_COMMIT_BEFORE_RESPONSE);
	}

	private static boolean containsPowerLossException(Throwable root) {
		java.util.Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		Throwable cur = root;
		while (cur != null && visited.add(cur)) {
			if (cur instanceof SimulatedDB.SimulatedPowerLossException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	private void replayIdempotentOrderAfterColdBoot(
			DeterministicClusterSim sim,
			Object owner,
			long playerId,
			String txId,
			int price) {
		PlayerData current = sim.db().loadCommittedMainSnapshot(playerId);
		TestOrderEntity existingOrder = sim.db().getStandaloneRow(TestOrderMapper.class.getName(), txId);

		if (txId.equals(current.getRegion())) {
			if (existingOrder == null) {
				AsyncUtils.join(DAO.insert(new TestOrderEntity(txId, playerId, price)));
				DAO.flushAll(5_000L, TimeUnit.MILLISECONDS);
			}
			return;
		}
		current.setExp(current.getExp() - price);
		current.setLevel(current.getLevel() + 1);
		current.setRegion(txId);
		AsyncUtils.await(PlayerSaveCoordinator.shared().submit(owner, current, false).result());
		if (existingOrder == null) {
			AsyncUtils.join(DAO.insert(new TestOrderEntity(txId, playerId, price)));
			DAO.flushAll(5_000L, TimeUnit.MILLISECONDS);
		}
	}

	/**
	 * TC-DST-05: 底层共享内存并发组件模型检查双边校准（PlayerSaveCoordinator 与 ActorMailbox 正反例）。
	 */
	@Test
	void testSharedMemoryConcurrencyModelCheckingCalibration() {
		ConcurrencyModelCheckHarness.CheckReport mailboxPositive = ActorMailboxConcurrencySpec.verifyProductionPositive();
		Assertions.assertTrue(mailboxPositive.passed(),
				() -> "ActorMailbox 生产实现并发模型检查必须通过: " + mailboxPositive.diagnosticSummary()
						+ "\n" + mailboxPositive.counterexampleTrace());

		ConcurrencyModelCheckHarness.CheckReport mailboxNegative = ActorMailboxConcurrencySpec.verifyRacyNegativeCaught();
		Assertions.assertTrue(mailboxNegative.passed(),
				() -> "ActorMailbox 故意竞态反例必须被模型检查器捕获: " + mailboxNegative.diagnosticSummary());
		Assertions.assertFalse(mailboxNegative.counterexampleTrace().isBlank(),
				"ActorMailbox 反例报告必须包含最小反例交错轨迹");

		ConcurrencyModelCheckHarness.CheckReport savePositive = PlayerSaveCoordinatorConcurrencySpec.verifyProductionPositive();
		Assertions.assertTrue(savePositive.passed(),
				() -> "PlayerSaveCoordinator 生产实现并发模型检查必须通过: " + savePositive.diagnosticSummary()
						+ "\n" + savePositive.counterexampleTrace());

		ConcurrencyModelCheckHarness.CheckReport saveNegative = PlayerSaveCoordinatorConcurrencySpec.verifyRacyNegativeCaught();
		Assertions.assertTrue(saveNegative.passed(),
				() -> "PlayerSaveCoordinator 故意竞态反例必须被模型检查器捕获: " + saveNegative.diagnosticSummary());
		Assertions.assertFalse(saveNegative.counterexampleTrace().isBlank(),
				"PlayerSaveCoordinator 反例报告必须包含最小反例交错轨迹");

		for (ConcurrencyModelCheckHarness.CheckReport report : List.of(mailboxPositive, mailboxNegative, savePositive, saveNegative)) {
			Assertions.assertEquals(ConcurrencyModelCheckHarness.EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					report.engineMode(), "全部 4 份报告均须明确披露实际并发模型检查引擎模式: " + report.targetName());
			Assertions.assertTrue(report.schedulesExplored() > 0,
					"探索调度数必须大于 0: " + report.targetName());
		}
		Assertions.assertEquals(720, mailboxPositive.schedulesExplored(),
				"P3-10: ActorMailbox 三轨正例报告必须汇总 400+200+120=720 轮探索计数");
		Assertions.assertEquals(720, savePositive.schedulesExplored(),
				"P3-10: PlayerSaveCoordinator 三轨正例报告必须汇总 400+200+120=720 轮探索计数");
		Assertions.assertTrue(mailboxNegative.failingSeed() >= 0L, "ActorMailbox 反例必须返回合法复现 seed");
		Assertions.assertTrue(saveNegative.failingSeed() >= 0L, "PlayerSaveCoordinator 反例必须返回合法复现 seed");
		Assertions.assertTrue(mailboxNegative.counterexampleTrace().contains("seed="),
				"ActorMailbox 反例报告必须携带复现 seed");
		Assertions.assertTrue(saveNegative.counterexampleTrace().contains("seed="),
				"PlayerSaveCoordinator 反例报告必须携带复现 seed");

		// 验证反例失败种子单次重放 100% 比特级一致复现同一交错轨迹
		ConcurrencyModelCheckHarness.CheckReport mailboxReplay =
				ActorMailboxConcurrencySpec.verifyRacyNegativeAtSeed(mailboxNegative.failingSeed(), 1);
		Assertions.assertTrue(mailboxReplay.passed(), "ActorMailbox 失败种子单次重放必须 100% 稳定复现违背");
		Assertions.assertEquals(mailboxNegative.counterexampleTrace(), mailboxReplay.counterexampleTrace(),
				"ActorMailbox 同种子反例交错轨迹必须完全一致");

		ConcurrencyModelCheckHarness.CheckReport saveReplay =
				PlayerSaveCoordinatorConcurrencySpec.verifyRacyNegativeAtSeed(saveNegative.failingSeed(), 1);
		Assertions.assertTrue(saveReplay.passed(), "PlayerSaveCoordinator 失败种子单次重放必须 100% 稳定复现违背");
		Assertions.assertEquals(saveNegative.counterexampleTrace(), saveReplay.counterexampleTrace(),
				"PlayerSaveCoordinator 同种子反例交错轨迹必须完全一致");

		Assertions.assertTrue(ConcurrencyModelCheckHarness.LINCHECK_JDK25_DIAGNOSTIC.contains("major version 69"),
				"JDK 25 降级诊断必须诚实披露 Lincheck classfile 69 实测证据");

		// F-03: 真实生产字节码热变异负例校准（直接变异 ActorMailbox.class / PlayerSaveCoordinator.class，消除纯玩具类测试剧场）
		ConcurrencyModelCheckHarness.CheckReport mailboxMutation =
				ActorMailboxConcurrencySpec.verifyProductionBytecodeMutationCalibration();
		Assertions.assertTrue(mailboxMutation.passed(),
				() -> "ActorMailbox 生产类真实字节码变异负例校准必须至少杀死 1 个变异体并 100% 恢复字节码: "
						+ mailboxMutation.diagnosticSummary() + "\n" + mailboxMutation.counterexampleTrace());

		ConcurrencyModelCheckHarness.CheckReport saveMutation =
				PlayerSaveCoordinatorConcurrencySpec.verifyProductionBytecodeMutationCalibration();
		Assertions.assertTrue(saveMutation.passed(),
				() -> "PlayerSaveCoordinator 生产类真实字节码变异负例校准必须至少杀死 1 个变异体并 100% 恢复字节码: "
						+ saveMutation.diagnosticSummary() + "\n" + saveMutation.counterexampleTrace());

		// P2-15: 反向校准 Wing-Gong 线性一致性历史检验器（覆盖顺序非法、区间重叠非线性化、畸形区间与搜索预算耗尽）
		ConcurrencyModelCheckHarness.SequentialStepOracle<Integer> registerOracle = (state, ev) -> switch (ev.opName()) {
			case "SET_ONE" -> 1;
			case "SET_TWO" -> 2;
			case "READ" -> String.valueOf(state).equals(ev.result()) ? state : null;
			default -> null;
		};
		List<ConcurrencyModelCheckHarness.HistoryEvent> illegalHistory = List.of(
				new ConcurrencyModelCheckHarness.HistoryEvent(1, "vt-1", "SET_ONE", 1L, 2L, "OK"),
				new ConcurrencyModelCheckHarness.HistoryEvent(2, "vt-2", "READ", 3L, 4L, "0"));
		String linViolation = ConcurrencyModelCheckHarness.verifyLinearizability(
				illegalHistory, 0, registerOracle, ConcurrencyModelCheckHarness.DEFAULT_MAX_LINEARIZATION_NODES);
		Assertions.assertNotNull(linViolation, "Wing-Gong 线性一致性检验器必须检出违背实时偏序的非法历史");
		Assertions.assertTrue(linViolation.contains("NON_LINEARIZABLE_HISTORY"), "诊断信息必须包含 NON_LINEARIZABLE_HISTORY");

		// 区间重叠场景：SET_ONE[1..6] 与 READ(1)[2..3]、READ(0)[4..5] 存在重叠，但 READ(1) 完成后 READ(0) 不可能再读回旧值 0
		List<ConcurrencyModelCheckHarness.HistoryEvent> overlappingIllegal = List.of(
				new ConcurrencyModelCheckHarness.HistoryEvent(1, "vt-1", "SET_ONE", 1L, 6L, "OK"),
				new ConcurrencyModelCheckHarness.HistoryEvent(2, "vt-2", "READ", 2L, 3L, "1"),
				new ConcurrencyModelCheckHarness.HistoryEvent(3, "vt-3", "READ", 4L, 5L, "0"));
		String overlapViolation = ConcurrencyModelCheckHarness.verifyLinearizability(
				overlappingIllegal, 0, registerOracle, ConcurrencyModelCheckHarness.DEFAULT_MAX_LINEARIZATION_NODES);
		Assertions.assertNotNull(overlapViolation, "P2-15: 重叠区间不可线性化历史必须被 Wing-Gong 回溯检验检出");
		Assertions.assertTrue(overlapViolation.contains("NON_LINEARIZABLE_HISTORY"));

		// 畸形区间 invokeSeq >= returnSeq 与搜索预算耗尽分支校验
		String malformedDiag = ConcurrencyModelCheckHarness.verifyLinearizability(
				List.of(new ConcurrencyModelCheckHarness.HistoryEvent(1, "vt-1", "READ", 5L, 5L, "0")),
				0, registerOracle, 100);
		Assertions.assertNotNull(malformedDiag);
		Assertions.assertTrue(malformedDiag.contains("MALFORMED_HISTORY_INTERVAL"), "P2-15: 畸形区间必须返回 MALFORMED_HISTORY_INTERVAL");

		// R5 Opt-4: 使用合法重叠历史（READ(0) -> SET_ONE -> READ(1) 可线性化）校验搜索预算耗尽分支
		List<ConcurrencyModelCheckHarness.HistoryEvent> overlappingLegal = List.of(
				new ConcurrencyModelCheckHarness.HistoryEvent(1, "vt-1", "SET_ONE", 1L, 6L, "OK"),
				new ConcurrencyModelCheckHarness.HistoryEvent(2, "vt-2", "READ", 2L, 3L, "0"),
				new ConcurrencyModelCheckHarness.HistoryEvent(3, "vt-3", "READ", 4L, 5L, "1"));
		Assertions.assertNull(
				ConcurrencyModelCheckHarness.verifyLinearizability(overlappingLegal, 0, registerOracle, 100),
				"R5 Opt-4: 合法重叠历史在充足预算下必须判定为线性化通过");
		String budgetDiag = ConcurrencyModelCheckHarness.verifyLinearizability(overlappingLegal, 0, registerOracle, 1);
		Assertions.assertNotNull(budgetDiag);
		Assertions.assertTrue(budgetDiag.contains("LINEARIZABILITY_SEARCH_BUDGET_EXCEEDED"), "P2-15: 合法历史搜索预算耗尽必须返回 LINEARIZABILITY_SEARCH_BUDGET_EXCEEDED");

		// P1-5: 超过 64 个操作的历史使用精确 BitSet 死状态键（零 32 位哈希碰撞假反例）
		List<ConcurrencyModelCheckHarness.HistoryEvent> largeLegalHistory = new ArrayList<>(66);
		for (int i = 0; i < 66; i++) {
			long inv = (i * 2L) + 1L;
			long ret = inv + 1L;
			if (i == 0) {
				largeLegalHistory.add(new ConcurrencyModelCheckHarness.HistoryEvent(i + 1, "vt-" + i, "SET_ONE", inv, ret, "OK"));
			} else {
				largeLegalHistory.add(new ConcurrencyModelCheckHarness.HistoryEvent(i + 1, "vt-" + i, "READ", inv, ret, "1"));
			}
		}
		Assertions.assertNull(
				ConcurrencyModelCheckHarness.verifyLinearizability(largeLegalHistory, 0, registerOracle, 2_000),
				"P1-5: n=66 (>64) 合法历史在精确 BitSet 记忆化下必须返回线性化通过");

		log.info("TC-DST-05 三轨校准完成: mailboxMode={} saveMode={} mailboxMut={} saveMut={}",
				mailboxPositive.engineMode(), savePositive.engineMode(),
				mailboxMutation.diagnosticSummary(), saveMutation.diagnosticSummary());
	}

	/**
	 * 验证 Fail-Closed 安全门禁（PRODUCTION/PRESSURE/非法/空白模式硬拒、构造参数异常防锁死、防嵌套、
	 * 虚拟死锁/maxSteps/maxVirtualMillis 边界、全链路 ArchitectureInvariantError 透传与逆序零残留）。
	 */
	@Test
	void testFailClosedProdShortCircuitDeadlockInvariantPassthroughAndCleanup() {
		String savedMode = System.getProperty(ServerContext.SERVER_RUN_MODE);
		try {
			// 受保护运行模式、空白模式与非法模式全入口 Fail-Closed 硬拒绝
			for (String forbiddenMode : List.of("PRODUCTION", "PRESSURE", "", "INVALID_MODE")) {
				if (forbiddenMode.isEmpty()) {
					// 空白/缺失模式应保持受保护默认 PRODUCTION 语义并被 Fail-Closed 拒绝
					System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
					ServerContext.getInstance().setRunMode();
					System.setProperty(ServerContext.SERVER_RUN_MODE, "   ");
					ServerContext.getInstance().setRunMode();
				} else {
					if ("INVALID_MODE".equals(forbiddenMode)) {
						// P3-1: 先显式复位至 TEST 再注入非法模式，确保不依赖上一轮 PRODUCTION 残留态独立验证 INVALID_MODE 门禁
						System.setProperty(ServerContext.SERVER_RUN_MODE, "TEST");
						ServerContext.getInstance().setRunMode();
						System.setProperty(ServerContext.SERVER_RUN_MODE, forbiddenMode);
						Assertions.assertThrows(IllegalArgumentException.class, () -> ServerContext.getInstance().setRunMode());
					} else {
						System.setProperty(ServerContext.SERVER_RUN_MODE, forbiddenMode);
						ServerContext.getInstance().setRunMode();
					}
				}

				assertForbiddenInProd(() -> DateUtil.setFixedClock(() -> 1L), forbiddenMode + ":DateUtil");
				assertForbiddenInProd(() -> Rnd.setControlledRandomSeed(1L), forbiddenMode + ":RndSeed");
				assertForbiddenInProd(() -> AsyncSimulationHooks.install(new DeterministicScheduler(
						1L, new DeterministicSimClock(1L), new DeterministicRandomStream(1L),
						new SimTraceRecorder(1L, new DeterministicSimClock(1L)))), forbiddenMode + ":Async");
				assertForbiddenInProd(() -> LockSimulationHooks.install(createDummyLockHook()), forbiddenMode + ":Lock");
				assertForbiddenInProd(() -> RpcSimulationHooks.install(createDummyRpcHook()), forbiddenMode + ":Rpc");
				assertForbiddenInProd(() -> DaoSimulationHooks.install(createDummyDaoHook()), forbiddenMode + ":Dao");
				assertForbiddenInProd(() -> PlayerSaveCoordinator.installSimulationOverride(PlayerSaveCoordinator.shared()),
						forbiddenMode + ":PlayerSave");
				assertForbiddenInProd(() -> {
					DeterministicSimClock dummyClock = new DeterministicSimClock(1L);
					SimTraceRecorder dummyTrace = new SimTraceRecorder(1L, dummyClock);
					DeterministicScheduler dummySched = new DeterministicScheduler(1L, dummyClock, new DeterministicRandomStream(1L), dummyTrace);
					new cn.game.games.net.game.helper.PlayerSaveSimulationBridge(dummySched, dummyClock, new SimulatedDB(dummyTrace), () -> "GameServer-1").install();
				}, forbiddenMode + ":PlayerSaveProvider");
				assertForbiddenInProd(() -> {
					try (DeterministicClusterSim sim = DeterministicClusterSim.open(1L)) {
						Assertions.fail("受保护模式不应打开仿真集群: " + sim.seed());
					}
				}, forbiddenMode + ":ClusterSim");

				Assertions.assertFalse(DateUtil.isFixedClockActive(), "受保护模式 isFixedClockActive 必须无异常返回 false");
				Assertions.assertNull(AsyncSimulationHooks.current());
				Assertions.assertNull(LockSimulationHooks.current());
				Assertions.assertNull(RpcSimulationHooks.current());
				Assertions.assertNull(DaoSimulationHooks.current());
			}
		} finally {
			if (savedMode == null) {
				System.setProperty(ServerContext.SERVER_RUN_MODE, "TEST");
			} else {
				System.setProperty(ServerContext.SERVER_RUN_MODE, savedMode);
			}
			ServerContext.getInstance().setRunMode();
		}

		// 非法构造参数（maxSteps <= 0）绝不能泄漏锁死全局 SESSION_ACTIVE 槽
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> DeterministicClusterSim.open(6000L, DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, SimChaosPolicy.clean(), 0, 60_000L));

		// 防嵌套打开与外层 DateUtil/Rnd 占用 Fail-Closed 冲突检测
		try (DeterministicClusterSim outer = DeterministicClusterSim.open(6001L)) {
			IllegalStateException nestedEx = Assertions.assertThrows(IllegalStateException.class,
					() -> DeterministicClusterSim.open(6002L));
			Assertions.assertTrue(nestedEx.getMessage().contains(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE),
					"嵌套打开必须抛出 DST_SESSION_ALREADY_ACTIVE");
		}
		LongSupplier externalClock = () -> 123_456_789L;
		DateUtil.setFixedClock(externalClock);
		try {
			IllegalStateException clockConflict = Assertions.assertThrows(IllegalStateException.class,
					() -> DeterministicClusterSim.open(6003L));
			Assertions.assertTrue(clockConflict.getMessage().contains(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE));
		} finally {
			DateUtil.clearFixedClock(externalClock);
		}
		ZoneId externalZone = ZoneId.of("UTC");
		DateUtil.setFixedZone(externalZone);
		try {
			IllegalStateException zoneConflict = Assertions.assertThrows(IllegalStateException.class,
					() -> DeterministicClusterSim.open(6008L));
			Assertions.assertTrue(zoneConflict.getMessage().contains(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE),
					"P3-2: 外层固定时区已激活时 open 必须拒绝并报 DST_SESSION_ALREADY_ACTIVE");
		} finally {
			DateUtil.clearFixedZone(externalZone);
		}
		Rnd.setControlledRandomSeed(99L);
		try {
			IllegalStateException rndConflict = Assertions.assertThrows(IllegalStateException.class,
					() -> DeterministicClusterSim.open(6004L));
			Assertions.assertTrue(rndConflict.getMessage().contains(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE));
		} finally {
			Rnd.resetControlledRandom();
		}

		// 虚拟死锁、maxSteps 上限与 maxVirtualMillis 上限 Fail-Closed 探针
		try (DeterministicClusterSim deadlockSim = DeterministicClusterSim.open(
				6005L, DeterministicClusterSim.DEFAULT_INITIAL_VIRTUAL_MILLIS, SimChaosPolicy.clean(), 50, 5_000L)) {
			Promise<String> p1 = Promise.promise();
			Promise<String> p2 = Promise.promise();
			p1.future().onSuccess(p2::tryComplete);
			p2.future().onSuccess(p1::tryComplete);
			DeterministicDeadlockException dlEx = Assertions.assertThrows(DeterministicDeadlockException.class,
					() -> AsyncUtils.join(p1.future()));
			Assertions.assertEquals("VIRTUAL_DEADLOCK", dlEx.getReasonCode());
			Assertions.assertEquals(6005L, dlEx.getSeed());

			DeterministicDeadlockException maxTimeEx = Assertions.assertThrows(DeterministicDeadlockException.class,
					() -> deadlockSim.advanceVirtualMillis(60_000L));
			Assertions.assertEquals("MAX_VIRTUAL_TIME_EXCEEDED", maxTimeEx.getReasonCode());

			AtomicReference<Runnable> selfLoop = new AtomicReference<>();
			selfLoop.set(() -> deadlockSim.scheduler().scheduleAfter(1L, "infinite.loop", selfLoop.get()));
			deadlockSim.scheduler().enqueueImmediate("infinite.start", selfLoop.get());
			DeterministicDeadlockException maxStepEx = Assertions.assertThrows(DeterministicDeadlockException.class,
					deadlockSim::drainAll);
			Assertions.assertEquals("MAX_STEPS_EXCEEDED", maxStepEx.getReasonCode());
			Assertions.assertEquals(50, maxStepEx.getStepsExecuted());
			Assertions.assertTrue(maxStepEx.getMessage().contains("nextEvents=") && maxStepEx.getMessage().contains("infinite.loop"),
					"步数超限死锁异常诊断必须附带队首待执行事件标签");
		}

		// A2: 验证 LockUtil.tryLockSync 尊重传入的 TimeUnit.MILLISECONDS（而非硬编码 SECONDS）
		try (DeterministicClusterSim msSim = DeterministicClusterSim.open(6007L)) {
			Assertions.assertTrue(msSim.lockManager().acquireForExternalOwner("dst:unit:ms", -77L, 500L));
			long beforeMsLock = DateUtil.currentTimeMillis();
			RLock msFailed = LockUtil.tryLockSync(100L, 500L, TimeUnit.MILLISECONDS, "dst:unit:ms");
			Assertions.assertNull(msFailed, "等待 100ms 期间锁未到期（500ms）应超时返回 null");
			Assertions.assertEquals(100L, DateUtil.currentTimeMillis() - beforeMsLock, "tryLockSync 必须精确按 MILLISECONDS 等待 100ms");
		}

		// F-17 & R5 P2-12: DstNonProdGuard 多检查器列表——复用静态常量无害检查器（addIfAbsent 零重复增长），绝不得屏蔽生产阻断检查器
		DstNonProdGuard.registerProductionChecker(NOOP_TEST_CHECKER);
		System.setProperty(ServerContext.SERVER_RUN_MODE, "PRODUCTION");
		ServerContext.getInstance().setRunMode();
		try {
			Assertions.assertTrue(DstNonProdGuard.isProductionOrPressure(),
					"F-17: 额外注册 () -> false 检查器绝不得屏蔽生产态保护");
		} finally {
			System.setProperty(ServerContext.SERVER_RUN_MODE, "TEST");
			ServerContext.getInstance().setRunMode();
		}

		// 全路径 ArchitectureInvariantError 原样透传（含 AsyncUtils / RpcFactory / COMMITTED_BUT_TIMEOUT 异步 / PlayerSaveCoordinator 双路径 / LockUtil & RFuture.onComplete）
		PlayerSaveCoordinator beforeSaveSingleton = PlayerSaveCoordinator.shared();
		try (DeterministicClusterSim passthroughSim = DeterministicClusterSim.open(6006L).withDefaultTopology()) {
			ArchitectureInvariantError errAsyncAwait = new ArchitectureInvariantError("INV_ASYNC_AWAIT", 1L, "await");
			Assertions.assertSame(errAsyncAwait, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> AsyncUtils.await(Future.failedFuture(errAsyncAwait))));

			ArchitectureInvariantError errAsyncJoin = new ArchitectureInvariantError("INV_ASYNC_JOIN", 2L, "join");
			Assertions.assertSame(errAsyncJoin, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> AsyncUtils.join(Future.failedFuture(errAsyncJoin))));

			// RPC 正常与 COMMITTED_BUT_TIMEOUT 异步路径透传
			ArchitectureInvariantError errRpc = new ArchitectureInvariantError("INV_RPC_TEST", 3L, "rpc");
			passthroughSim.node("CrossServer-1").registerService(CrossTransferRpc.class,
					createCrossTransferImplWithError(passthroughSim.db(), errRpc));
			CrossTransferRpc rpcProxy = RpcFactory.getImpl(
					CrossTransferRpc.class, null, CallType.PointToPoint, "CrossServer-1", ServerType.Cross, 3L);
			Assertions.assertSame(errRpc, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> AsyncUtils.await(rpcProxy.triggerInvariantError())));

			passthroughSim.rpcTransport().enqueueForcedFault(ChaosFaultKind.RPC_COMMITTED_BUT_TIMEOUT);
			Assertions.assertSame(errRpc, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> AsyncUtils.await(rpcProxy.triggerAsyncInvariantError())));

			// PlayerSaveCoordinator 同步与异步双路径透传（绝不降级 UNKNOWN）
			long pidSync = passthroughSim.requireNonSandboxPlayerId(30001L);
			PlayerData pdSync = new PlayerData();
			pdSync.setPlayerId(pidSync);
			Object ownerSync = new Object();
			ArchitectureInvariantError errSaveSync = new ArchitectureInvariantError("INV_SAVE_SYNC", pidSync, "saveSync");
			passthroughSim.saveBridge().armNextSyncThrow(errSaveSync);
			Assertions.assertSame(errSaveSync, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> PlayerSaveCoordinator.shared().submit(ownerSync, pdSync, true)));
			Assertions.assertNotEquals("UNKNOWN", PlayerSaveCoordinator.shared().status(pidSync).state());

			long pidAsync = passthroughSim.requireNonSandboxPlayerId(30002L);
			PlayerData pdAsync = new PlayerData();
			pdAsync.setPlayerId(pidAsync);
			Object ownerAsync = new Object();
			ArchitectureInvariantError errSaveAsync = new ArchitectureInvariantError("INV_SAVE_ASYNC", pidAsync, "saveAsync");
			passthroughSim.saveBridge().armNextAsyncFailure(errSaveAsync);
			PlayerSaveCoordinator.Submission asyncSub = PlayerSaveCoordinator.shared().submit(ownerAsync, pdAsync, true);
			Assertions.assertSame(errSaveAsync, Assertions.assertThrows(ArchitectureInvariantError.class,
					() -> AsyncUtils.await(asyncSub.result())));
			Assertions.assertNotEquals("UNKNOWN", PlayerSaveCoordinator.shared().status(pidAsync).state());

			// SimulatedLockManager lockAndRunAsync 与 RFuture.onComplete 双路径透传
			ArchitectureInvariantError errLock = new ArchitectureInvariantError("INV_LOCK_CALLBACK", 5L, "lock");
			LockUtil.lockAndRunAsync(ok -> {
				throw errLock;
			}, "dst:inv:lock");
			Assertions.assertSame(errLock, Assertions.assertThrows(ArchitectureInvariantError.class,
					passthroughSim::drainAll));

			ArchitectureInvariantError errRFuture = new ArchitectureInvariantError("INV_RFUTURE_ONCOMPLETE", 6L, "rfuture");
			RFuture<Boolean> lockFuture = LockUtil.lockAsync("dst:inv:rfuture");
			lockFuture.onComplete((ok, err) -> {
				throw errRFuture;
			});
			Assertions.assertSame(errRFuture, Assertions.assertThrows(ArchitectureInvariantError.class,
					passthroughSim::drainAll));
		}

		// 关闭后全部全局静态钩子与时钟/随机源彻底归零无残留
		Assertions.assertNull(AsyncSimulationHooks.current());
		Assertions.assertNull(LockSimulationHooks.current());
		Assertions.assertNull(RpcSimulationHooks.current());
		Assertions.assertNull(DaoSimulationHooks.current());
		Assertions.assertFalse(DateUtil.isFixedClockActive());
		Assertions.assertFalse(Rnd.isControlledRandomEnabled());
		Assertions.assertSame(beforeSaveSingleton, PlayerSaveCoordinator.shared());
	}

	private static void assertForbiddenInProd(Runnable action, String context) {
		IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, action::run,
				"受保护运行态必须拒绝 " + context);
		Assertions.assertTrue(ex.getMessage() != null && ex.getMessage().contains(DstNonProdGuard.CODE_FORBIDDEN_IN_PROD),
				"异常消息必须包含 DST_FORBIDDEN_IN_PROD，实际=" + ex.getMessage());
	}

	private static CrossTransferRpc createCrossTransferImpl(SimulatedDB db) {
		return createCrossTransferImplWithError(db, null);
	}

	private static CrossTransferRpc createCrossTransferImplWithError(SimulatedDB db, ArchitectureInvariantError errorToThrow) {
		return new CrossTransferRpc() {
			@Override
			public Future<Boolean> creditIdempotent(String txId, long playerId, long amount) {
				boolean committed = db.commitCrossTxIdempotent(txId, playerId, amount);
				return Future.succeededFuture(committed);
			}

			@Override
			public Future<Boolean> creditNonIdempotent(String txId, long playerId, long amount) {
				db.commitCrossTxNonIdempotent(txId, playerId, amount);
				return Future.succeededFuture(Boolean.TRUE);
			}

			@Override
			public Future<Boolean> queryCommitted(String txId) {
				return Future.succeededFuture(db.isCrossTxCommitted(txId));
			}

			@Override
			public Future<Boolean> cancelIfNotCommitted(String txId) {
				return Future.succeededFuture(db.cancelCrossTxIfNotCommitted(txId));
			}

			@Override
			public Future<String> triggerInvariantError() {
				if (errorToThrow != null) {
					throw errorToThrow;
				}
				return Future.succeededFuture("ok");
			}

			@Override
			public Future<String> triggerAsyncInvariantError() {
				if (errorToThrow != null) {
					return Future.failedFuture(errorToThrow);
				}
				return Future.succeededFuture("ok");
			}
		};
	}

	private static void registerTrackingRpcStubs(DeterministicClusterSim sim, List<String> invokedOnNodes) {
		sim.node("CrossServer-1").registerService(CrossActivityServiceInterface.class,
				createTrackingProxy(CrossActivityServiceInterface.class, "CrossActivity", invokedOnNodes));
		sim.node("CrossServer-1").registerService(GuildServiceInterface.class,
				createTrackingProxy(GuildServiceInterface.class, "guild", invokedOnNodes));
		sim.node("CrossServer-1").registerService(ConcreteCrossProbeService.class,
				new ConcreteCrossProbeService());
		sim.node("GameServer-1").registerService(GameServerInterface.class,
				createTrackingProxy(GameServerInterface.class, "GameServer", invokedOnNodes));
		sim.node("GameServer-2").registerService(GameServerInterface.class,
				createTrackingProxy(GameServerInterface.class, "GameServer", invokedOnNodes));
		sim.node("Login-1").registerService(RemoteLoginServerInterface.class,
				createTrackingProxy(RemoteLoginServerInterface.class, "Login", invokedOnNodes));
	}

	@SuppressWarnings("unchecked")
	private static <T> T createTrackingProxy(Class<T> iface, String serviceTag, List<String> invokedOnNodes) {
		return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] { iface }, (proxy, method, args) -> {
			String currentNode = RpcSimulationHooks.current() == null ? "NONE" : RpcSimulationHooks.current().currentCallerServerId();
			invokedOnNodes.add(currentNode + ":" + serviceTag);
			if (method.getReturnType() == String.class) {
				return currentNode + ":" + serviceTag;
			}
			if (Future.class.isAssignableFrom(method.getReturnType())) {
				return Future.succeededFuture();
			}
			if (method.getReturnType() == boolean.class) {
				return true;
			}
			if (method.getReturnType().isPrimitive()) {
				return 1;
			}
			return null;
		});
	}

	private static IProtocol<?> createNoOpProtocol(int msgId) {
		return (IProtocol<?>) Proxy.newProxyInstance(
				IProtocol.class.getClassLoader(),
				new Class<?>[] { IProtocol.class },
				(proxy, method, args) -> {
					if ("getMsgID".equals(method.getName())) {
						return msgId;
					}
					if ("getSeq".equals(method.getName())) {
						return 1;
					}
					if (method.getReturnType() == boolean.class) {
						return false;
					}
					if (method.getReturnType().isPrimitive()) {
						return 0;
					}
					return null;
				});
	}

	@SuppressWarnings("unchecked")
	private static void assertAuditSessionRecordedMapper(
			RequestInvariantAuditor.RequestAuditSession session,
			Class<?> expectedMapper) {
		try {
			Field f = RequestInvariantAuditor.RequestAuditSession.class.getDeclaredField("recordedWriteMappers");
			f.setAccessible(true);
			Set<Class<?>> recorded = (Set<Class<?>>) f.get(session);
			Assertions.assertTrue(recorded != null && recorded.contains(expectedMapper),
					"RequestInvariantAuditor 必须在 DaoSimulationHooks 之前记录 Mapper 写意图: " + expectedMapper.getName());
		} catch (Exception e) {
			log.error("校验 RequestAuditSession recordedWriteMappers 失败", e);
			Assertions.fail("无法读取 RequestAuditSession.recordedWriteMappers: " + e.getMessage());
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T createNoOpProxy(Class<T> iface) {
		return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] { iface }, (proxy, method, args) -> {
			if (Future.class.isAssignableFrom(method.getReturnType())) {
				return Future.succeededFuture();
			}
			if (method.getReturnType() == boolean.class) {
				return false;
			}
			if (method.getReturnType().isPrimitive()) {
				return 0;
			}
			return null;
		});
	}

	private static cn.game.util.dst.LockSimulationHook createDummyLockHook() {
		return createNoOpProxy(cn.game.util.dst.LockSimulationHook.class);
	}

	private static cn.game.core.dst.RpcSimulationHook createDummyRpcHook() {
		return createNoOpProxy(cn.game.core.dst.RpcSimulationHook.class);
	}

	private static cn.game.games.core.dst.DaoSimulationHook createDummyDaoHook() {
		return createNoOpProxy(cn.game.games.core.dst.DaoSimulationHook.class);
	}
}
