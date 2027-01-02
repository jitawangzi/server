package cn.game.games.core.dst;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.dst.AsyncSimulationHooks;
import cn.game.core.dst.RpcSimulationHooks;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.helper.PlayerSaveSimulationBridge;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;
import cn.game.util.ServerType;
import cn.game.util.dst.DstNonProdGuard;
import cn.game.util.dst.LockSimulationHooks;

/**
 * 单 JVM 多节点确定性仿真集群运行时（DST 核心门面）。
 * 由单一 64 位 {@code seed} 统一派生虚拟时钟、可控随机流、事件调度器、模拟锁、模拟跨服 RPC、
 * 模拟独立表 DAO 与 {@link PlayerSaveCoordinator} 仿真桥接器，支持多节点拓扑、混沌注入与单节点断电冷重载，
 * 并严格保证非生产 Fail-Closed、防嵌套会话、构造异常全链路回滚以及 {@link #close()} 分步逆序零残留清理。
 */
public final class DeterministicClusterSim implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(DeterministicClusterSim.class);

	/** 默认初始虚拟时间基准（按固定业务时区取自然日午夜前十秒，彻底消除跨时区 CI 漂移） */
	public static final long DEFAULT_INITIAL_VIRTUAL_MILLIS = LocalDateTime.of(2026, 1, 15, 23, 59, 50)
			.atZone(DeterministicSimClock.DEFAULT_ZONE_ID)
			.toInstant()
			.toEpochMilli();

	/** 全局单会话活跃互斥标记（禁止同 JVM 嵌套打开多个仿真集群） */
	private static final AtomicBoolean SESSION_ACTIVE = new AtomicBoolean(false);

	/** 调度器随机子流派生盐值 */
	private static final long SALT_SCHEDULER = 0x1111_2222_3333_4444L;
	/** 锁管理器随机子流派生盐值 */
	private static final long SALT_LOCK = 0x2222_3333_4444_5555L;
	/** RPC 传输层随机子流派生盐值 */
	private static final long SALT_RPC = 0x3333_4444_5555_6666L;
	/** DAO 仿真后端随机子流派生盐值 */
	private static final long SALT_DAO = 0x4444_5555_6666_7777L;
	/** 业务 Rnd 受控随机源派生盐值 */
	private static final long SALT_RND = 0x5555_6666_7777_8888L;

	/** 本次仿真根种子 */
	private final long seed;
	/** 确定性虚拟时钟 */
	private final DeterministicSimClock clock;
	/** 注册至 DateUtil 的固定时钟提供者引用（用于精准 CAS 卸载） */
	private final LongSupplier clockSupplier;
	/** 根确定性随机流 */
	private final DeterministicRandomStream rootRandom;
	/** 事件轨迹记录器 */
	private final SimTraceRecorder trace;
	/** 确定性事件调度器 */
	private final DeterministicScheduler scheduler;
	/** 内存仿真数据库 */
	private final SimulatedDB db;
	/** 虚拟时钟分布式锁管理器 */
	private final SimulatedLockManager lockManager;
	/** 单 JVM 多节点确定性 RPC 传输层 */
	private final DeterministicRpcTransport rpcTransport;
	/** 确定性独立表 DAO 仿真后端 */
	private final SimulatedDaoBackend daoBackend;
	/** PlayerSaveCoordinator 同包仿真桥接器 */
	private final PlayerSaveSimulationBridge saveBridge;

	/** 是否已占有全局会话互斥锁 */
	private boolean sessionAcquired;
	/** DateUtil 固定虚拟时钟是否已安装 */
	private boolean clockInstalled;
	/** DateUtil 固定虚拟时区是否已安装 */
	private boolean zoneInstalled;
	/** Rnd 受控随机源是否已安装 */
	private boolean rndInstalled;
	/** AsyncSimulationHooks 是否已安装 */
	private boolean asyncInstalled;
	/** LockSimulationHooks 是否已安装 */
	private boolean lockInstalled;
	/** RpcSimulationHooks 是否已安装 */
	private boolean rpcInstalled;
	/** DaoSimulationHooks 是否已安装 */
	private boolean daoInstalled;
	/** PlayerSaveSimulationBridge 是否已安装 */
	private boolean saveInstalled;
	/** 幂等关闭标记 */
	private final AtomicBoolean closed = new AtomicBoolean(false);

	private DeterministicClusterSim(
			long seed,
			long initialVirtualMillis,
			SimChaosPolicy chaosPolicy,
			int maxSteps,
			long maxVirtualMillis) {
		DstNonProdGuard.requireNonProduction("DeterministicClusterSim#open");

		// 参数校验严格前置到占位全局 SESSION_ACTIVE 之前，防止非法参数触发构造异常后锁死全局会话槽
		if (maxSteps <= 0) {
			throw new IllegalArgumentException("maxSteps must be > 0, actual=" + maxSteps);
		}
		if (maxVirtualMillis <= 0L) {
			throw new IllegalArgumentException("maxVirtualMillis must be > 0, actual=" + maxVirtualMillis);
		}
		if (DateUtil.isFixedClockActive()) {
			throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": DateUtil fixed clock already active");
		}
		if (DateUtil.isFixedZoneActive()) {
			throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": DateUtil fixed zone already active");
		}
		if (Rnd.isControlledRandomEnabled()) {
			throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": Rnd controlled random already active");
		}
		if (!SESSION_ACTIVE.compareAndSet(false, true)) {
			throw new IllegalStateException(DstNonProdGuard.CODE_SESSION_ALREADY_ACTIVE + ": DeterministicClusterSim already active");
		}
		this.sessionAcquired = true;

		try {
			this.seed = seed;
			this.clock = new DeterministicSimClock(initialVirtualMillis);
			this.clockSupplier = this.clock::nowMillis;
			this.rootRandom = new DeterministicRandomStream(seed);
			this.trace = new SimTraceRecorder(seed, this.clock);
			this.scheduler = new DeterministicScheduler(
					seed,
					this.clock,
					this.rootRandom.derive(SALT_SCHEDULER),
					this.trace,
					maxSteps,
					maxVirtualMillis);
			this.db = new SimulatedDB(this.trace);
			this.rpcTransport = new DeterministicRpcTransport(
					this.scheduler,
					this.rootRandom.derive(SALT_RPC),
					this.trace,
					chaosPolicy);
			this.scheduler.setStepContextIsolator(this.rpcTransport::runInDetachedNodeContext);
			this.lockManager = new SimulatedLockManager(
					this.scheduler,
					this.clock,
					this.rootRandom.derive(SALT_LOCK),
					this.trace,
					this.rpcTransport::currentCallerServerId,
					this.rpcTransport::runInNodeContext);
			this.daoBackend = new SimulatedDaoBackend(
					this.scheduler,
					this.db,
					this.rootRandom.derive(SALT_DAO),
					this.trace,
					this.rpcTransport::currentCallerServerId,
					this.rpcTransport::runInNodeContext);
			this.saveBridge = new PlayerSaveSimulationBridge(
					this.scheduler,
					this.clock,
					this.db,
					this.rpcTransport::currentCallerServerId,
					this.rpcTransport::runInNodeContext);

			installDefaultAwaitClockChaosIfConfigured(chaosPolicy);

			DateUtil.setFixedClock(this.clockSupplier);
			this.clockInstalled = true;

			DateUtil.setFixedZone(this.clock.zoneId());
			this.zoneInstalled = true;

			Rnd.setControlledRandomSeed(this.rootRandom.derive(SALT_RND).nextLong());
			this.rndInstalled = true;

			AsyncSimulationHooks.install(this.scheduler);
			this.asyncInstalled = true;

			LockSimulationHooks.install(this.lockManager);
			this.lockInstalled = true;

			RpcSimulationHooks.install(this.rpcTransport);
			this.rpcInstalled = true;

			DaoSimulationHooks.install(this.daoBackend);
			this.daoInstalled = true;

			this.saveBridge.install();
			this.saveInstalled = true;

			this.trace.record("CLUSTER", "SIM_OPEN", "seed=" + seed + ",initialMs=" + initialVirtualMillis);
		} catch (Throwable t) {
			log.warn("DST 仿真会话初始化中途失败，立即逆序回滚已安装钩子与会话占位 seed={}", seed, t);
			close();
			throw t;
		}
	}

	/**
	 * 以默认时间原点与零混沌策略打开确定性仿真集群。
	 *
	 * @param seed 64 位根种子
	 * @return 已激活的仿真集群实例
	 */
	public static DeterministicClusterSim open(long seed) {
		return open(seed, DEFAULT_INITIAL_VIRTUAL_MILLIS, SimChaosPolicy.clean());
	}

	/**
	 * 以指定虚拟时间原点与混沌策略打开确定性仿真集群。
	 *
	 * @param seed 64 位根种子
	 * @param initialVirtualMillis 初始虚拟毫秒时间戳
	 * @param chaosPolicy 混沌注入策略
	 * @return 已激活的仿真集群实例
	 */
	public static DeterministicClusterSim open(long seed, long initialVirtualMillis, SimChaosPolicy chaosPolicy) {
		return new DeterministicClusterSim(
				seed,
				initialVirtualMillis,
				chaosPolicy,
				DeterministicScheduler.DEFAULT_MAX_STEPS,
				DeterministicScheduler.DEFAULT_MAX_VIRTUAL_MILLIS);
	}

	/**
	 * 以自定义调度上限打开确定性仿真集群（用于死锁/步数上限探针）。
	 *
	 * @param seed 64 位根种子
	 * @param initialVirtualMillis 初始虚拟毫秒时间戳
	 * @param chaosPolicy 混沌注入策略
	 * @param maxSteps 最大事件步数上限
	 * @param maxVirtualMillis 最大虚拟推进毫秒上限
	 * @return 已激活的仿真集群实例
	 */
	public static DeterministicClusterSim open(
			long seed,
			long initialVirtualMillis,
			SimChaosPolicy chaosPolicy,
			int maxSteps,
			long maxVirtualMillis) {
		return new DeterministicClusterSim(seed, initialVirtualMillis, chaosPolicy, maxSteps, maxVirtualMillis);
	}

	/**
	 * 装配标准四节点多服拓扑（Login-1 / GameServer-1 / GameServer-2 / CrossServer-1）。
	 *
	 * @return 当前仿真集群实例
	 */
	public DeterministicClusterSim withDefaultTopology() {
		addNode("Login-1", ServerType.Login);
		addNode("GameServer-1", ServerType.Game);
		addNode("GameServer-2", ServerType.Game);
		addNode("CrossServer-1", ServerType.Cross);
		return this;
	}

	/**
	 * 校验并拒绝自动化验收沙盒玩家号段进入 DST 持久化仿真（Fail-Closed）。
	 *
	 * @param playerId 玩家 ID
	 * @return 通过校验的真实非沙盒玩家 ID
	 * @throws IllegalArgumentException 若 playerId 属于沙盒免落盘号段或非正数
	 */
	public long requireNonSandboxPlayerId(long playerId) {
		if (playerId <= 0L) {
			throw new IllegalArgumentException("DST_INVALID_PLAYER_ID: playerId must be > 0, actual=" + playerId);
		}
		if (PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
			throw new IllegalArgumentException("DST_SANDBOX_PLAYER_ID_FORBIDDEN: sandbox playerId skips real persistence, actual=" + playerId);
		}
		return playerId;
	}

	/**
	 * 注册一个逻辑服务节点。
	 *
	 * @param nodeId 节点 ID
	 * @param serverType 服务类型
	 * @return 新建仿真节点
	 */
	public SimNode addNode(String nodeId, ServerType serverType) {
		SimNode node = new SimNode(nodeId, serverType);
		rpcTransport.registerNode(node);
		trace.record(nodeId, "NODE_REGISTERED", "type=" + serverType.name());
		return node;
	}

	/**
	 * 查询已注册的逻辑服务节点。
	 *
	 * @param nodeId 节点 ID
	 * @return 仿真节点
	 */
	public SimNode node(String nodeId) {
		SimNode node = rpcTransport.getNode(nodeId);
		if (node == null) {
			throw new IllegalArgumentException("Unknown SimNode: " + nodeId);
		}
		return node;
	}

	/**
	 * 绑定分布式对象到目标节点路由表。
	 *
	 * @param type 对象类型
	 * @param objectId 对象 ID
	 * @param nodeId 宿主节点 ID
	 */
	public void bindObjectRoute(DistributedObjectType type, long objectId, String nodeId) {
		rpcTransport.bindObjectRoute(type, objectId, nodeId);
	}

	/**
	 * 在指定仿真节点身份上下文中运行无返回值动作。
	 *
	 * @param nodeId 节点 ID
	 * @param action 执行动作
	 */
	public void runAsNode(String nodeId, Runnable action) {
		rpcTransport.runAsNode(node(nodeId), action);
	}

	/**
	 * 在指定仿真节点身份上下文中运行带返回值任务。
	 *
	 * @param nodeId 节点 ID
	 * @param callable 执行任务
	 * @param <V> 返回值类型
	 * @return 执行结果
	 * @throws Exception 任务执行异常
	 */
	public <V> V callAsNode(String nodeId, Callable<V> callable) throws Exception {
		return rpcTransport.callAsNode(node(nodeId), callable);
	}

	/**
	 * 对目标节点执行“拔电源”断电崩溃并冷启动：
	 * 仅销毁目标节点易失内存、丢弃该节点未提交暂存写、精准取消该节点在途独立表/主表/RPC 排期句柄，
	 * 并在默认模式下释放该崩溃节点持有的分布式锁与排他租约，绝不误伤集群中其余存活节点的在途状态，
	 * 随后递增启动代次并恢复在线。
	 *
	 * @param nodeId 目标节点 ID
	 */
	public void crashAndColdBoot(String nodeId) {
		SimNode target = node(nodeId);
		target.setOnline(false);
		// 第一阶段（全组件纯状态销毁）：在触发任何同步失败回调之前，统一完成易失内存销毁、bootEpoch 递增、
		// 未提交写丢弃以及锁/RPC/DAO/保存协调器四大组件的代次推进与句柄摘除，杜绝任意回调观测到旧态或跳过后续组件清理
		target.wipeMemoryAndAdvanceEpoch();
		db.discardUncommittedForNode(nodeId);
		var preparedLockCrash = lockManager.prepareNodeCrash(nodeId);
		var preparedRpcCrash = rpcTransport.prepareNodeCrash(nodeId);
		var preparedDaoCrash = daoBackend.prepareNodeCrash(nodeId);
		var pendingSaves = saveBridge.prepareColdBoot(nodeId);

		// 第二阶段（全组件失败回调派发）+ 第三阶段（finally 保底冷启上线）：
		// 即使早先回调抛出 VirtualMachineError / ArchitectureInvariantError 或普通异常，仍完整排空其余组件并恢复节点在线，随后按 VME > Invariant > 普通异常 优先级重抛
		VirtualMachineError fatalVme = null;
		cn.game.core.guard.ArchitectureInvariantError highestInvariant = null;
		Throwable firstError = null;
		try {
			Runnable[] drainSteps = new Runnable[] {
					() -> lockManager.drainPreparedNodeCrash(preparedLockCrash),
					() -> rpcTransport.drainPreparedNodeCrash(preparedRpcCrash),
					() -> daoBackend.drainPreparedNodeCrash(preparedDaoCrash),
					() -> saveBridge.drainPreparedColdBoot(nodeId, pendingSaves)
			};
			for (Runnable step : drainSteps) {
				try {
					step.run();
				} catch (Throwable t) {
					if (t instanceof VirtualMachineError vme) {
						if (fatalVme == null) {
							fatalVme = vme;
						} else if (fatalVme != vme) {
							fatalVme.addSuppressed(vme);
						}
					} else {
						cn.game.core.guard.ArchitectureInvariantError inv = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
						if (inv != null) {
							if (highestInvariant == null) {
								highestInvariant = inv;
							} else if (highestInvariant != inv) {
								highestInvariant.addSuppressed(inv);
							}
						} else if (firstError == null) {
							firstError = t;
						}
					}
				}
			}
		} finally {
			target.setOnline(true);
			trace.record(nodeId, "NODE_CRASH_AND_COLD_BOOT", "bootEpoch=" + target.bootEpoch());
		}
		if (fatalVme != null) {
			if (highestInvariant != null) {
				fatalVme.addSuppressed(highestInvariant);
			}
			throw fatalVme;
		}
		if (highestInvariant != null) {
			throw highestInvariant;
		}
		if (firstError != null) {
			if (firstError instanceof RuntimeException re) {
				throw re;
			}
			if (firstError instanceof Error err) {
				throw err;
			}
			throw new RuntimeException("crashAndColdBoot drain failed node=" + nodeId, firstError);
		}
	}

	/**
	 * 排空当前调度器所有待执行事件。
	 */
	public void drainAll() {
		scheduler.drainAll();
	}

	/**
	 * 为配置了 {@code await*Probability > 0} 的 {@link SimChaosPolicy} 安装默认纯时钟挂起混沌注入器：
	 * <ul>
	 *   <li>自动按概率在挂起窗口注入 {@link #advanceAcrossMidnight()} 与 {@link #advanceAcrossBusinessDay5()}；</li>
	 *   <li>若配置了依赖具体业务状态的 {@code awaitReentrancy/awaitBackgroundSave/awaitDisconnectRelogin > 0} 但未覆盖自定义注入器，
	 *       首次挂起时记一次 {@code warn} 告警防止静默失效；</li>
	 *   <li>调用方显式执行 {@code scheduler().setAwaitChaosInjector(...)} 时直接覆盖本默认注入器。</li>
	 * </ul>
	 */
	private void installDefaultAwaitClockChaosIfConfigured(SimChaosPolicy policy) {
		if (policy == null) {
			return;
		}
		boolean hasClockChaos = policy.awaitMidnightProbability() > 0.0 || policy.awaitBusinessDay5Probability() > 0.0;
		boolean hasBusinessChaos = policy.awaitReentrancyProbability() > 0.0
				|| policy.awaitBackgroundSaveProbability() > 0.0
				|| policy.awaitDisconnectReloginProbability() > 0.0;
		if (!hasClockChaos && !hasBusinessChaos) {
			return;
		}
		DeterministicRandomStream awaitRng = this.rootRandom.derive(0xA4A1_7C05L);
		java.util.concurrent.atomic.AtomicBoolean warnedBusiness = new java.util.concurrent.atomic.AtomicBoolean(false);
		this.scheduler.setAwaitChaosInjector((sched, ctx, timeoutMs) -> {
			if (hasBusinessChaos && warnedBusiness.compareAndSet(false, true)) {
				log.warn("SimChaosPolicy 配置了业务态 await*Probability (>0) 但未调用 scheduler().setAwaitChaosInjector(...) 注册业务回调，默认仅自动注入纯时钟跨日事件");
			}
			long awaitDeadline = timeoutMs == Long.MAX_VALUE
					? Long.MAX_VALUE
					: DeterministicScheduler.saturatedAdd(clock.nowMillis(), timeoutMs);
			if (policy.awaitMidnightProbability() > 0.0 && awaitRng.chance(policy.awaitMidnightProbability())) {
				sched.scheduleAfter(1L, "defaultChaos.midnight", () -> {
					long target = clock.peekNextMidnightMillis();
					if (!sched.canAdvanceTo(target)) {
						trace.record("CLOCK", "SKIP_DEFAULT_CHAOS_MIDNIGHT_BUDGET", "targetMs=" + target);
						return;
					}
					if (awaitDeadline != Long.MAX_VALUE && target > awaitDeadline) {
						trace.record("CLOCK", "SKIP_DEFAULT_CHAOS_MIDNIGHT_DEADLINE",
								"targetMs=" + target + ",deadlineMs=" + awaitDeadline);
						return;
					}
					advanceAcrossMidnight();
				});
			}
			if (policy.awaitBusinessDay5Probability() > 0.0 && awaitRng.chance(policy.awaitBusinessDay5Probability())) {
				sched.scheduleAfter(2L, "defaultChaos.businessDay5", () -> {
					long target = clock.peekNextBusinessDay5Millis();
					if (!sched.canAdvanceTo(target)) {
						trace.record("CLOCK", "SKIP_DEFAULT_CHAOS_BUSINESS_DAY5_BUDGET", "targetMs=" + target);
						return;
					}
					if (awaitDeadline != Long.MAX_VALUE && target > awaitDeadline) {
						trace.record("CLOCK", "SKIP_DEFAULT_CHAOS_BUSINESS_DAY5_DEADLINE",
								"targetMs=" + target + ",deadlineMs=" + awaitDeadline);
						return;
					}
					advanceAcrossBusinessDay5();
				});
			}
		});
	}

	/**
	 * 推进虚拟时钟指定毫秒并执行区间内的排期事件（采用防溢出饱和加法；拒绝负数回拨）。
	 *
	 * @param deltaMillis 增量毫秒数（必须 {@code >= 0}）
	 * @throws IllegalArgumentException 当 {@code deltaMillis < 0} 时抛出
	 */
	public void advanceVirtualMillis(long deltaMillis) {
		if (deltaMillis < 0L) {
			throw new IllegalArgumentException("deltaMillis must be >= 0, actual=" + deltaMillis);
		}
		long target = DeterministicScheduler.saturatedAdd(clock.nowMillis(), deltaMillis);
		scheduler.drainUntil(target);
	}

	/**
	 * 推进虚拟时钟跨过下一个 {@code 00:00:01} 自然日边界，并按原始预定时间戳依次排空区间内已排期事件（受最大虚拟跨度上限保护）。
	 *
	 * @return 推进后的虚拟毫秒时间
	 */
	public long advanceAcrossMidnight() {
		long next = clock.peekNextMidnightMillis();
		scheduler.drainUntil(next);
		trace.record("CLOCK", "CROSS_MIDNIGHT", "virtualTimeMs=" + next);
		return next;
	}

	/**
	 * 推进虚拟时钟跨过下一个 {@code 05:00:01} 业务日边界，并按原始预定时间戳依次排空区间内已排期事件（受最大虚拟跨度上限保护）。
	 *
	 * @return 推进后的虚拟毫秒时间
	 */
	public long advanceAcrossBusinessDay5() {
		long next = clock.peekNextBusinessDay5Millis();
		scheduler.drainUntil(next);
		trace.record("CLOCK", "CROSS_BUSINESS_DAY5", "virtualTimeMs=" + next);
		return next;
	}

	/**
	 * 返回本次仿真根种子。
	 *
	 * @return 64 位根种子
	 */
	public long seed() {
		return seed;
	}

	/**
	 * 返回仿真虚拟时钟。
	 *
	 * @return 确定性虚拟时钟
	 */
	public DeterministicSimClock clock() {
		return clock;
	}

	/**
	 * 返回根确定性随机流。
	 *
	 * @return 确定性随机流
	 */
	public DeterministicRandomStream random() {
		return rootRandom;
	}

	/**
	 * 返回事件轨迹记录器。
	 *
	 * @return 轨迹记录器
	 */
	public SimTraceRecorder trace() {
		return trace;
	}

	/**
	 * 返回确定性事件调度器。
	 *
	 * @return 事件调度器
	 */
	public DeterministicScheduler scheduler() {
		return scheduler;
	}

	/**
	 * 返回内存仿真数据库。
	 *
	 * @return 仿真数据库
	 */
	public SimulatedDB db() {
		return db;
	}

	/**
	 * 返回仿真分布式锁管理器。
	 *
	 * @return 仿真锁管理器
	 */
	public SimulatedLockManager lockManager() {
		return lockManager;
	}

	/**
	 * 返回单 JVM 多节点 RPC 传输层。
	 *
	 * @return 仿真 RPC 传输层
	 */
	public DeterministicRpcTransport rpcTransport() {
		return rpcTransport;
	}

	/**
	 * 返回独立表 DAO 仿真后端。
	 *
	 * @return 仿真 DAO 后端
	 */
	public SimulatedDaoBackend daoBackend() {
		return daoBackend;
	}

	/**
	 * 返回 {@link PlayerSaveCoordinator} 同包桥接器。
	 *
	 * @return 保存仿真桥接器
	 */
	public PlayerSaveSimulationBridge saveBridge() {
		return saveBridge;
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		// 严格按安装逆序分步独立 try/catch 清理，确保任何单步异常都不会阻断其余全局钩子卸载
		if (saveInstalled && saveBridge != null) {
			try {
				saveBridge.uninstall();
			} catch (Throwable t) {
				log.warn("卸载 PlayerSaveSimulationBridge 失败", t);
			} finally {
				saveInstalled = false;
			}
		}
		if (daoInstalled && daoBackend != null) {
			try {
				DaoSimulationHooks.uninstall(daoBackend);
			} catch (Throwable t) {
				log.warn("卸载 DaoSimulationHooks 失败", t);
			} finally {
				daoInstalled = false;
			}
		}
		if (rpcInstalled && rpcTransport != null) {
			try {
				RpcSimulationHooks.uninstall(rpcTransport);
			} catch (Throwable t) {
				log.warn("卸载 RpcSimulationHooks 失败", t);
			} finally {
				rpcInstalled = false;
			}
		}
		if (lockInstalled && lockManager != null) {
			try {
				LockSimulationHooks.uninstall(lockManager);
			} catch (Throwable t) {
				log.warn("卸载 LockSimulationHooks 失败", t);
			} finally {
				lockInstalled = false;
			}
		}
		if (asyncInstalled && scheduler != null) {
			try {
				AsyncSimulationHooks.uninstall(scheduler);
			} catch (Throwable t) {
				log.warn("卸载 AsyncSimulationHooks 失败", t);
			} finally {
				asyncInstalled = false;
			}
		}
		if (rndInstalled) {
			try {
				Rnd.resetControlledRandom();
			} catch (Throwable t) {
				log.warn("重置 Rnd 受控随机源失败", t);
			} finally {
				rndInstalled = false;
			}
		}
		if (zoneInstalled && clock != null) {
			try {
				DateUtil.clearFixedZone(clock.zoneId());
			} catch (Throwable t) {
				log.warn("卸载 DateUtil 固定虚拟时区失败", t);
			} finally {
				zoneInstalled = false;
			}
		}
		if (clockInstalled && clockSupplier != null) {
			try {
				DateUtil.clearFixedClock(clockSupplier);
			} catch (Throwable t) {
				log.warn("卸载 DateUtil 固定虚拟时钟失败", t);
			} finally {
				clockInstalled = false;
			}
		}
		if (sessionAcquired) {
			SESSION_ACTIVE.set(false);
			sessionAcquired = false;
		}
	}

	/**
	 * 将当前多节点确定性仿真集群包装为 {@code zero-bug-game-kit} 标准 {@link io.agentsop.zerobug.dst.SimEventScheduler}。
	 *
	 * @return 标准离散事件调度器视图
	 */
	public io.agentsop.zerobug.dst.SimEventScheduler asSimEventScheduler() {
		return new io.agentsop.zerobug.dst.SimEventScheduler() {
			@Override
			public long seed() {
				return DeterministicClusterSim.this.seed();
			}

			@Override
			public long scheduleAfter(long delayMillis, String label, Runnable task) {
				return DeterministicClusterSim.this.scheduler().scheduleAfterReturningSeq(delayMillis, label, task);
			}

			@Override
			public int drainAll() {
				int before = DeterministicClusterSim.this.scheduler().stepsExecuted();
				DeterministicClusterSim.this.drainAll();
				return DeterministicClusterSim.this.scheduler().stepsExecuted() - before;
			}
		};
	}
}
