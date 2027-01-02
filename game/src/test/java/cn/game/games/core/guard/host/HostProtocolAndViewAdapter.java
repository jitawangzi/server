package cn.game.games.core.guard.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;

import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.games.cache.entity.Player;
import cn.game.core.util.ExceptionHelper;
import cn.game.games.core.guard.PlayerFlightRecorder;
import cn.game.games.core.guard.RequestInvariantAuditor;
import io.agentsop.zerobug.spi.ActorScopeSpi;
import io.agentsop.zerobug.spi.ProtocolAndViewSpi;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.ProtoCatalogService;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.proto.ProtocolCaptureSession;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.util.DateUtil;
import cn.game.util.HexUtil;

/**
 * 协议执行与三态视图采集的本服薄适配实现。
 * 全部公开入口首行执行 Fail-Closed 校验；分发路径强制经由真实 {@link Dispatcher}、
 * {@link GameClient#pushThreadLocalCapture(ProtocolCaptureSession)} 与 {@link RequestInvariantAuditor}，
 * 并使用 {@link PbProtocol#parsersMap} 无损解析原始 Protobuf 字节流为标准 {@link Message}。
 *
 * @param <TView> 规范化客户端视图类型
 */
public final class HostProtocolAndViewAdapter<TView> implements ProtocolAndViewSpi<TView> {

	private static final Logger log = LoggerFactory.getLogger(HostProtocolAndViewAdapter.class);

	/** 单次并发齐射允许的最大并发度 */
	private static final int MAX_CONCURRENCY = 64;
	/** 并发齐射工作线程就绪等待超时（秒） */
	private static final long CONCURRENT_READY_TIMEOUT_SECONDS = 3L;
	/** 并发齐射全部执行完成等待超时（秒） */
	private static final long CONCURRENT_DONE_TIMEOUT_SECONDS = 15L;

	/** 单实体串行互斥锁表，保护直调 Dispatcher 时同玩家并发请求的串行语义（派生实例共享同一锁表） */
	private final ConcurrentHashMap<Long, Object> entityDispatchLocks;
	/** 单调递增协议序号生成器（派生实例共享同一序号源） */
	private final AtomicInteger seqGenerator;

	private final PlayerStatefulContext statefulContext;
	private final ActorScopeSpi actorScopeSpi;
	private final Dispatcher dispatcher;
	private final Function<Player, PlayerAllInfo> allInfoBuilder;
	private final BiFunction<PlayerAllInfo, ProtocolAndViewSpi<TView>, TView> fullViewExtractor;
	private final Consumer<Player> postColdReloadHook;
	private final UnaryOperator<ProtocolDispatchResult> dispatchResultFilter;

	/**
	 * 构造本服协议与三态视图适配器。
	 *
	 * @param statefulContext 可选沙盒状态机上下文（冷重载 View C 必填）
	 * @param actorScopeSpi 单实体串行作用域适配器
	 * @param dispatcher 协议分发器，为 null 时默认使用 {@link DispatcherImpl}
	 * @param allInfoBuilder 玩家全量视图构建器，为 null 时默认使用 {@link PbBuilder#buildPlayerInfo(Player)}
	 * @param fullViewExtractor 将权威 {@link PlayerAllInfo} 与按需协议查询组合为目标视图的提取器
	 * @param postColdReloadHook 可选冷重载后测试故障注入钩子（仅用于反例校准）
	 * @param dispatchResultFilter 可选协议分发结果过滤器（仅用于丢包反例校准）
	 */
	public HostProtocolAndViewAdapter(
			PlayerStatefulContext statefulContext,
			ActorScopeSpi actorScopeSpi,
			Dispatcher dispatcher,
			Function<Player, PlayerAllInfo> allInfoBuilder,
			BiFunction<PlayerAllInfo, ProtocolAndViewSpi<TView>, TView> fullViewExtractor,
			Consumer<Player> postColdReloadHook,
			UnaryOperator<ProtocolDispatchResult> dispatchResultFilter) {
		this(statefulContext, actorScopeSpi, dispatcher, allInfoBuilder, fullViewExtractor,
				postColdReloadHook, dispatchResultFilter, new ConcurrentHashMap<>(), new AtomicInteger(1));
	}

	private HostProtocolAndViewAdapter(
			PlayerStatefulContext statefulContext,
			ActorScopeSpi actorScopeSpi,
			Dispatcher dispatcher,
			Function<Player, PlayerAllInfo> allInfoBuilder,
			BiFunction<PlayerAllInfo, ProtocolAndViewSpi<TView>, TView> fullViewExtractor,
			Consumer<Player> postColdReloadHook,
			UnaryOperator<ProtocolDispatchResult> dispatchResultFilter,
			ConcurrentHashMap<Long, Object> sharedDispatchLocks,
			AtomicInteger sharedSeqGenerator) {
		this.statefulContext = statefulContext;
		this.actorScopeSpi = Objects.requireNonNull(actorScopeSpi, "actorScopeSpi 不允许为 null");
		this.dispatcher = dispatcher != null ? dispatcher : new DispatcherImpl();
		this.allInfoBuilder = allInfoBuilder != null ? allInfoBuilder : PbBuilder::buildPlayerInfo;
		this.fullViewExtractor = Objects.requireNonNull(fullViewExtractor, "fullViewExtractor 不允许为 null");
		this.postColdReloadHook = postColdReloadHook;
		this.dispatchResultFilter = dispatchResultFilter != null ? dispatchResultFilter : UnaryOperator.identity();
		this.entityDispatchLocks = sharedDispatchLocks;
		this.seqGenerator = sharedSeqGenerator;
	}

	/**
	 * 使用默认分发器、权威 {@link PbBuilder#buildPlayerInfo(Player)} 且无故障注入钩子构造适配器。
	 *
	 * @param statefulContext 沙盒状态机上下文
	 * @param actorScopeSpi 单实体串行作用域适配器
	 * @param fullViewExtractor 全量视图提取器
	 */
	public HostProtocolAndViewAdapter(
			PlayerStatefulContext statefulContext,
			ActorScopeSpi actorScopeSpi,
			BiFunction<PlayerAllInfo, ProtocolAndViewSpi<TView>, TView> fullViewExtractor) {
		this(statefulContext, actorScopeSpi, null, null, fullViewExtractor, null, null);
	}

	/**
	 * 派生一份仅替换全量构建器的适配器实例（用于重登漏填字段反例校准），与原实例共享单实体互斥锁表。
	 *
	 * @param customAllInfoBuilder 自定义全量信息构建器
	 * @return 新适配器实例
	 */
	public HostProtocolAndViewAdapter<TView> withAllInfoBuilder(Function<Player, PlayerAllInfo> customAllInfoBuilder) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#withAllInfoBuilder");
		return new HostProtocolAndViewAdapter<>(
				statefulContext, actorScopeSpi, dispatcher, customAllInfoBuilder,
				fullViewExtractor, postColdReloadHook, dispatchResultFilter,
				entityDispatchLocks, seqGenerator);
	}

	/**
	 * 派生一份仅替换冷重载后钩子的适配器实例（用于冷重载丢字段反例校准），与原实例共享单实体互斥锁表。
	 *
	 * @param customPostColdReloadHook 冷重载新实例回调钩子
	 * @return 新适配器实例
	 */
	public HostProtocolAndViewAdapter<TView> withPostColdReloadHook(Consumer<Player> customPostColdReloadHook) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#withPostColdReloadHook");
		return new HostProtocolAndViewAdapter<>(
				statefulContext, actorScopeSpi, dispatcher, allInfoBuilder,
				fullViewExtractor, customPostColdReloadHook, dispatchResultFilter,
				entityDispatchLocks, seqGenerator);
	}

	/**
	 * 派生一份仅替换协议结果过滤器的适配器实例（用于丢弃增量 Push 反例校准），与原实例共享单实体互斥锁表。
	 *
	 * @param customFilter 协议结果过滤器
	 * @return 新适配器实例
	 */
	public HostProtocolAndViewAdapter<TView> withDispatchResultFilter(UnaryOperator<ProtocolDispatchResult> customFilter) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#withDispatchResultFilter");
		return new HostProtocolAndViewAdapter<>(
				statefulContext, actorScopeSpi, dispatcher, allInfoBuilder,
				fullViewExtractor, postColdReloadHook, customFilter,
				entityDispatchLocks, seqGenerator);
	}

	@Override
	public ProtocolDispatchResult sendProtocol(long entityId, int msgId, Message request) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#sendProtocol");
		alignClockOnceIfOffsetMode();
		return dispatchSingleWithoutClockSync(entityId, msgId, request, seqGenerator.getAndIncrement());
	}

	@Override
	public List<ProtocolDispatchResult> sendProtocolConcurrent(
			long entityId,
			int msgId,
			Message request,
			int concurrency) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#sendProtocolConcurrent");
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		Objects.requireNonNull(request, "request 不允许为 null");
		if (concurrency < 1 || concurrency > MAX_CONCURRENCY) {
			throw new IllegalArgumentException(
					"concurrency 必须位于 [1, " + MAX_CONCURRENCY + "]，实际值=" + concurrency);
		}
		List<Long> entityIds = new ArrayList<>(concurrency);
		for (int i = 0; i < concurrency; i++) {
			entityIds.add(entityId);
		}
		return dispatchConcurrentBatch(entityIds, msgId, ignored -> request);
	}

	/**
	 * EXP-05 跨玩家共享实体真并发探测入口：传入多个不同 {@code entityId} 在同一虚拟线程起跑门闩后并行齐发同一请求。
	 * <p>
	 * 单玩家仍由 {@code entityDispatchLocks} 按实体串行保护（模拟单玩家邮箱语义，单玩家异步重入窗口由 DST 覆盖）；
	 * 不同玩家持有各自独立实体锁，可在公会、排行榜、跨服活动等共享实体上真实暴露跨玩家 TOCTOU 竞态漏洞。
	 * </p>
	 *
	 * @param entityIds 参与并发齐射的玩家实体 ID 列表（1..64 个；不同 ID 并行执行，重复 ID 自动串行）
	 * @param msgId Protobuf 请求协议号
	 * @param request 共享的不可变 Protobuf 请求体
	 * @return 与 {@code entityIds} 顺序一一对应的协议分发结果列表
	 */
	@Override
	public boolean supportsCrossEntityConcurrentDispatch() {
		return true;
	}

	@Override
	public List<ProtocolDispatchResult> sendProtocolConcurrentAcrossEntities(
			List<Long> entityIds,
			int msgId,
			Message request) {
		Objects.requireNonNull(request, "request 不允许为 null");
		return sendProtocolConcurrentAcrossEntities(entityIds, msgId, ignored -> request);
	}

	/**
	 * EXP-05 跨玩家共享实体真并发探测入口（支持按玩家定制请求载荷）：
	 * 不同 {@code entityId} 在起跑门闩放行后并行进入各自实体作用域，真实探测共享状态 TOCTOU。
	 *
	 * @param entityIds 参与并发齐射的玩家实体 ID 列表（1..64 个）
	 * @param msgId Protobuf 请求协议号
	 * @param requestFactory 为每个玩家生成对应 Protobuf 请求体的工厂函数
	 * @return 与 {@code entityIds} 顺序一一对应的协议分发结果列表
	 */
	public List<ProtocolDispatchResult> sendProtocolConcurrentAcrossEntities(
			List<Long> entityIds,
			int msgId,
			Function<Long, Message> requestFactory) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#sendProtocolConcurrentAcrossEntities");
		Objects.requireNonNull(entityIds, "entityIds 不允许为 null");
		Objects.requireNonNull(requestFactory, "requestFactory 不允许为 null");
		if (entityIds.isEmpty() || entityIds.size() > MAX_CONCURRENCY) {
			throw new IllegalArgumentException(
					"entityIds 数量必须位于 [1, " + MAX_CONCURRENCY + "]，实际值=" + entityIds.size());
		}
		for (Long eid : entityIds) {
			if (eid == null || eid <= 0L) {
				throw new IllegalArgumentException("entityIds 含非法 entityId=" + eid);
			}
		}
		return dispatchConcurrentBatch(entityIds, msgId, requestFactory);
	}

	private List<ProtocolDispatchResult> dispatchConcurrentBatch(
			List<Long> entityIds,
			int msgId,
			Function<Long, Message> requestFactory) {
		int concurrency = entityIds.size();
		Message[] preparedRequests = new Message[concurrency];
		for (int i = 0; i < concurrency; i++) {
			preparedRequests[i] = Objects.requireNonNull(
					requestFactory.apply(entityIds.get(i)),
					"requestFactory 返回值不允许为 null (index=" + i + ")");
		}

		// 在并发起跑门闩前统一对齐一次时钟，禁止各工作线程并发改写全局 DateUtil 偏移量
		alignClockOnceIfOffsetMode();

		CountDownLatch readyLatch = new CountDownLatch(concurrency);
		CountDownLatch startLatch = new CountDownLatch(1);
		CountDownLatch doneLatch = new CountDownLatch(concurrency);
		java.util.concurrent.atomic.AtomicBoolean aborted = new java.util.concurrent.atomic.AtomicBoolean(false);
		Thread[] workerThreads = new Thread[concurrency];
		ProtocolDispatchResult[] results = new ProtocolDispatchResult[concurrency];
		AtomicReference<ArchitectureInvariantError> firstInvariantError = new AtomicReference<>();
		AtomicReference<Throwable> firstFailure = new AtomicReference<>();

		for (int i = 0; i < concurrency; i++) {
			final int index = i;
			final long targetEntityId = entityIds.get(i);
			final Message req = preparedRequests[i];
			final int seq = seqGenerator.getAndIncrement();
			workerThreads[i] = Thread.startVirtualThread(() -> {
				readyLatch.countDown();
				try {
					startLatch.await();
					if (aborted.get()) {
						return;
					}
					results[index] = dispatchSingleWithoutClockSync(targetEntityId, msgId, req, seq);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					log.warn("并发协议分发工作线程被中断 entityId={} msgId={} idx={}",
							targetEntityId, HexUtil.toHexString(msgId), index, ie);
					recordFailure(firstFailure, ie);
				} catch (Throwable t) {
					VirtualMachineError vme = io.agentsop.zerobug.core.QualityInvariantError.findVirtualMachineErrorInChain(t);
					if (vme != null) {
						recordFailure(firstFailure, vme);
						return;
					}
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("并发协议分发工作线程捕获架构不变量违背 entityId={} msgId={} idx={} code={}",
								targetEntityId, HexUtil.toHexString(msgId), index, invariant.getInvariantCode(), invariant);
						recordInvariant(firstInvariantError, invariant);
					} else {
						log.warn("并发协议分发工作线程异常 entityId={} msgId={} idx={}",
								targetEntityId, HexUtil.toHexString(msgId), index, t);
						recordFailure(firstFailure, t);
					}
				} finally {
					doneLatch.countDown();
				}
			});
		}

		try {
			boolean allReady = readyLatch.await(CONCURRENT_READY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			if (!allReady) {
				aborted.set(true);
				startLatch.countDown();
				interruptWorkers(workerThreads);
				log.error("并发协议分发等待工作线程就绪超时 entityIds={} msgId={} remaining={}",
						entityIds, HexUtil.toHexString(msgId), readyLatch.getCount());
				throw new IllegalStateException("CONCURRENT_DISPATCH_TIMEOUT: readyLatch 超时 remaining="
						+ readyLatch.getCount());
			}
			startLatch.countDown();
			boolean allDone = doneLatch.await(CONCURRENT_DONE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			if (!allDone) {
				aborted.set(true);
				interruptWorkers(workerThreads);
				log.error("并发协议分发等待全部工作线程完成超时 entityIds={} msgId={} remaining={}",
						entityIds, HexUtil.toHexString(msgId), doneLatch.getCount());
				throw new IllegalStateException("CONCURRENT_DISPATCH_TIMEOUT: doneLatch 超时 remaining="
						+ doneLatch.getCount());
			}
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			aborted.set(true);
			startLatch.countDown();
			interruptWorkers(workerThreads);
			log.warn("等待并发协议分发完成时主线程被中断 entityIds={} msgId={}",
					entityIds, HexUtil.toHexString(msgId), ie);
			throw new IllegalStateException("CONCURRENT_DISPATCH_INTERRUPTED: entityIds=" + entityIds, ie);
		}

		Throwable failure = firstFailure.get();
		if (failure != null) {
			VirtualMachineError vme = io.agentsop.zerobug.core.QualityInvariantError.findVirtualMachineErrorInChain(failure);
			if (vme != null) {
				throw vme;
			}
		}
		ArchitectureInvariantError invariant = firstInvariantError.get();
		if (invariant != null) {
			if (failure != null && failure != invariant) {
				invariant.addSuppressed(failure);
			}
			throw invariant;
		}
		if (failure != null) {
			if (failure instanceof RuntimeException re) {
				throw re;
			}
			if (failure instanceof Error err) {
				throw err;
			}
			throw new IllegalStateException("并发协议分发失败 entityIds=" + entityIds, failure);
		}
		return List.of(results);
	}

	private static void interruptWorkers(Thread[] workers) {
		if (workers == null) {
			return;
		}
		for (Thread t : workers) {
			if (t != null) {
				t.interrupt();
			}
		}
	}

	@Override
	public TView captureReloginFullView(long entityId) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#captureReloginFullView");
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		Object entityLock = entityDispatchLocks.computeIfAbsent(entityId, ignored -> new Object());
		synchronized (entityLock) {
			alignClockOnceIfOffsetMode();
			Player player = requireOnlinePlayer(entityId);
			return captureFullViewOnPlayer(entityId, player);
		}
	}

	@Override
	public TView coldReloadAndCaptureFullView(long entityId) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#coldReloadAndCaptureFullView");
		if (entityId < PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN) {
			throw new IllegalStateException(
					"COLD_RELOAD_NON_SANDBOX_FORBIDDEN: 冷重载仅允许作用于沙盒号段玩家 entityId=" + entityId);
		}
		if (statefulContext == null) {
			throw new IllegalStateException(
					"COLD_RELOAD_CONTEXT_MISSING: 未绑定 PlayerStatefulContext，无法执行真实 CBOR 冷重载");
		}
		if (statefulContext.getPlayerId() != entityId) {
			throw new IllegalStateException(
					"COLD_RELOAD_ENTITY_MISMATCH: 上下文玩家 ID=" + statefulContext.getPlayerId()
							+ " 与请求 entityId=" + entityId + " 不一致");
		}
		Object entityLock = entityDispatchLocks.computeIfAbsent(entityId, ignored -> new Object());
		synchronized (entityLock) {
			alignClockOnceIfOffsetMode();

			// 强校验冷重载必须经 CBOR+Snappy 构建全新 Player 内存实例，防止同实例假冷重载
			Player oldPlayer = statefulContext.getPlayer();
			Player reloaded = statefulContext.flushAndColdReload();
			if (reloaded == null || reloaded == oldPlayer) {
				throw new IllegalStateException("COLD_RELOAD_INSTANCE_NOT_REPLACED: entityId=" + entityId);
			}

			if (postColdReloadHook != null) {
				runInScopeUnchecked(entityId, () -> {
					MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD,
							() -> postColdReloadHook.accept(reloaded));
					return null;
				});
			}

			return captureFullViewOnPlayer(entityId, reloaded);
		}
	}

	@Override
	public void assertEntityInvariants(long entityId) {
		HostGuardPreconditions.requireNonProdNonPressure("HostProtocolAndViewAdapter#assertEntityInvariants");
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		Object entityLock = entityDispatchLocks.computeIfAbsent(entityId, ignored -> new Object());
		synchronized (entityLock) {
			Player player = requireOnlinePlayer(entityId);
			runInScopeUnchecked(entityId, () -> {
				RequestInvariantAuditor.verifyModuleInvariants(
						player, GuardEnforcementMode.FAIL_FAST, "SPI_ASSERT", 0);
				return null;
			});
		}
	}

	private void alignClockOnceIfOffsetMode() {
		// 遵守唯一虚拟时钟真源规则：固定时钟激活时 DateUtil 忽略偏移量，避免同时驱动两套虚拟时钟源
		if (!DateUtil.isFixedClockActive() && statefulContext != null) {
			statefulContext.syncVirtualClockToDateUtil();
		}
	}

	private ProtocolDispatchResult dispatchSingleWithoutClockSync(
			long entityId,
			int msgId,
			Message request,
			int seq) {
		if (entityId <= 0L) {
			throw new IllegalArgumentException("entityId 必须大于 0，实际值=" + entityId);
		}
		Objects.requireNonNull(request, "request 不允许为 null");

		Object entityLock = entityDispatchLocks.computeIfAbsent(entityId, ignored -> new Object());
		synchronized (entityLock) {
			Player player = requireOnlinePlayer(entityId);
			GameClient client = player.getGameClient();
			// Fail-Fast 要求玩家已挂载可管理 GameClient，避免临时新建未登记连接导致泄漏
			if (client == null) {
				throw new IllegalStateException("PLAYER_GAME_CLIENT_MISSING: entityId=" + entityId);
			}

			ProtocolDispatchResult rawResult = runInScopeUnchecked(entityId, () -> {
				boolean isSandbox = PlayerSaveCoordinator.isSandboxPlayerId(entityId);
				boolean prevMuted = SandboxExecutionGuard.isSandboxThreadMuted();
				if (isSandbox && !prevMuted) {
					SandboxExecutionGuard.setSandboxThreadMuted(true);
				}

				ProtocolCaptureSession captureSession = new ProtocolCaptureSession(entityId, client, false);
				ProtocolCaptureSession prevCapture = GameClient.pushThreadLocalCapture(captureSession);
				int explicitErrorCode = 0;
				Throwable observedInsideHandler = null;
				PlayerFlightRecorder.beginReplayFrameObservation();
				try {
					IProtocol<?> protocol = new ProtobufProtocol(msgId, request, seq);
					dispatcher.dispatch(client, protocol);
					observedInsideHandler = PlayerFlightRecorder.endReplayFrameObservation();
				} catch (LogicException le) {
					PlayerFlightRecorder.endReplayFrameObservation();
					log.warn("宿主协议分发捕获业务异常 LogicException entityId={} msgId={} errorCode={}",
							entityId, HexUtil.toHexString(msgId), le.getErrorCode(), le);
					explicitErrorCode = le.getErrorCode();
				} catch (Throwable t) {
					PlayerFlightRecorder.endReplayFrameObservation();
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("宿主协议分发触发架构不变量违背 entityId={} msgId={} code={}",
								entityId, HexUtil.toHexString(msgId), invariant.getInvariantCode(), invariant);
						throw invariant;
					}
					log.error("宿主协议分发抛出非业务异常 entityId={} msgId={}",
							entityId, HexUtil.toHexString(msgId), t);
					if (t instanceof RuntimeException re) {
						throw re;
					}
					if (t instanceof Error err) {
						throw err;
					}
					throw new IllegalStateException(
							"宿主协议分发异常 entityId=" + entityId + ", msgId=" + HexUtil.toHexString(msgId), t);
				} finally {
					GameClient.popThreadLocalCapture(prevCapture);
					if (isSandbox && !prevMuted) {
						SandboxExecutionGuard.setSandboxThreadMuted(false);
					}
				}
				if (observedInsideHandler != null) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(observedInsideHandler);
					if (invariant != null) {
						throw invariant;
					}
					LogicException le = ExceptionHelper.findCause(observedInsideHandler, LogicException.class);
					if (le == null) {
						if (observedInsideHandler instanceof RuntimeException re) {
							throw re;
						}
						if (observedInsideHandler instanceof Error err) {
							throw err;
						}
						throw new IllegalStateException(
								"宿主协议处理器内部发生未预期异常 entityId=" + entityId + ", msgId=" + HexUtil.toHexString(msgId),
								observedInsideHandler);
					} else if (explicitErrorCode == 0) {
						explicitErrorCode = le.getErrorCode();
					}
				}
				return assembleDispatchResult(msgId, captureSession, explicitErrorCode);
			});

			ProtocolDispatchResult filtered = dispatchResultFilter.apply(rawResult);
			return Objects.requireNonNull(filtered, "dispatchResultFilter 返回值不允许为 null");
		}
	}

	private ProtocolDispatchResult assembleDispatchResult(
			int reqMsgId,
			ProtocolCaptureSession captureSession,
			int explicitErrorCode) {
		List<ProtocolCaptureSession.CapturedPacket> captured = captureSession.getCapturedPackets();
		Integer pairedRespId = ProtoCatalogService.resolvePairedResponseId(reqMsgId, PbProtocol.idNameMap);

		ProtocolCaptureSession.CapturedPacket mainRespPacket = null;
		ProtocolCaptureSession.CapturedPacket errorPushPacket = null;
		List<ProtocolCaptureSession.CapturedPacket> pushPackets = new ArrayList<>();

		// 先精确匹配配对 Response 协议号，避免前置辅助 *Response 抢占主回包位置
		if (pairedRespId != null) {
			for (ProtocolCaptureSession.CapturedPacket packet : captured) {
				if (packet.getMsgId() == pairedRespId) {
					mainRespPacket = packet;
					break;
				}
			}
		}
		for (ProtocolCaptureSession.CapturedPacket packet : captured) {
			if (packet == mainRespPacket) {
				continue;
			}
			if (packet.getMsgId() == PbProtocol.PlayerErrorPush_01000099) {
				if (errorPushPacket == null || (errorPushPacket.getErrorCode() == 0 && packet.getErrorCode() != 0)) {
					errorPushPacket = packet;
				}
				continue;
			}
			if (mainRespPacket == null && packet.getMsgName() != null && packet.getMsgName().contains("Response")) {
				mainRespPacket = packet;
				continue;
			}
			pushPackets.add(packet);
		}

		// 错误码裁决优先级与 ProtocolSimulationService#assembleOutcome 保持完全一致
		int finalErrorCode = resolveErrorCode(explicitErrorCode, mainRespPacket, errorPushPacket, captured);

		Message mainRespMsg = mainRespPacket != null ? parseCapturedPacket(mainRespPacket) : null;
		List<Message> parsedPushes = new ArrayList<>(pushPackets.size());
		for (ProtocolCaptureSession.CapturedPacket pushPacket : pushPackets) {
			parsedPushes.add(parseCapturedPacket(pushPacket));
		}
		return new ProtocolDispatchResult(reqMsgId, finalErrorCode, mainRespMsg, parsedPushes);
	}

	private static int resolveErrorCode(
			int explicitErrorCode,
			ProtocolCaptureSession.CapturedPacket mainRespPacket,
			ProtocolCaptureSession.CapturedPacket errorPushPacket,
			List<ProtocolCaptureSession.CapturedPacket> captured) {
		if (explicitErrorCode != 0) {
			return explicitErrorCode;
		}
		if (errorPushPacket != null && errorPushPacket.getErrorCode() != 0
				&& (mainRespPacket == null
						|| mainRespPacket.getErrorCode() == 0
						|| mainRespPacket.getErrorCode() == ErrorMsgEnum.unknown.getId())) {
			return errorPushPacket.getErrorCode();
		}
		if (mainRespPacket != null && mainRespPacket.getErrorCode() != 0) {
			return mainRespPacket.getErrorCode();
		}
		if (errorPushPacket != null && errorPushPacket.getErrorCode() != 0) {
			return errorPushPacket.getErrorCode();
		}
		for (ProtocolCaptureSession.CapturedPacket packet : captured) {
			if (packet.getErrorCode() != 0) {
				return packet.getErrorCode();
			}
		}
		return 0;
	}

	private static Message parseCapturedPacket(ProtocolCaptureSession.CapturedPacket packet) {
		int msgId = packet.getMsgId();
		Parser<?> parser = PbProtocol.parsersMap != null ? PbProtocol.parsersMap.get(msgId) : null;
		if (parser == null) {
			IllegalStateException missing = new IllegalStateException(
					"PROTO_PARSER_MISSING: 缺少协议解析器 msgId=" + HexUtil.toHexString(msgId)
							+ ", msgName=" + packet.getMsgName());
			log.warn("捕获协议包缺少解析器，拒绝静默丢包 msgId={} msgName={}",
					HexUtil.toHexString(msgId), packet.getMsgName(), missing);
			throw missing;
		}
		byte[] rawBytes = packet.getData() != null ? packet.getData() : new byte[0];
		Object parsed;
		try {
			// 仅包裹 parser.parseFrom，避免后续类型校验抛出的异常被同一 catch 块二次捕获与重复记日志
			parsed = parser.parseFrom(rawBytes);
		} catch (Exception e) {
			log.warn("反序列化捕获的原始 Protobuf 字节流失败 msgId={} msgName={} len={}",
					HexUtil.toHexString(msgId), packet.getMsgName(), rawBytes.length, e);
			throw new IllegalStateException(
					"PROTO_PARSE_FAILED: 反序列化协议包失败 msgId=" + HexUtil.toHexString(msgId), e);
		}
		if (parsed instanceof Message msg) {
			return msg;
		}
		IllegalStateException notMessage = new IllegalStateException(
				"PROTO_NOT_MESSAGE: 解析结果不是标准 Message msgId=" + HexUtil.toHexString(msgId)
						+ ", type=" + (parsed != null ? parsed.getClass().getName() : "null"));
		log.warn("捕获协议包反序列化类型异常 msgId={}", HexUtil.toHexString(msgId), notMessage);
		throw notMessage;
	}

	private TView captureFullViewOnPlayer(long entityId, Player player) {
		return runInScopeUnchecked(entityId, () -> {
			PlayerAllInfo allInfo = MailboxExecutionScope.callWithExemption(
					ExemptionReason.GM_AND_INSPECT,
					() -> allInfoBuilder.apply(player));
			Objects.requireNonNull(allInfo, "allInfoBuilder 返回的 PlayerAllInfo 不允许为 null");
			ProtocolAndViewSpi<TView> unfilteredSpi = new HostProtocolAndViewAdapter<>(
					statefulContext, actorScopeSpi, dispatcher, allInfoBuilder,
					fullViewExtractor, postColdReloadHook, UnaryOperator.identity(),
					entityDispatchLocks, seqGenerator);
			TView view = fullViewExtractor.apply(allInfo, unfilteredSpi);
			return Objects.requireNonNull(view, "fullViewExtractor 返回的视图不允许为 null");
		});
	}

	private Player requireOnlinePlayer(long entityId) {
		Player player = PlayerManager.getInstance().getPlayer(entityId);
		if (player == null || player.isIslogouting() || !player.isOnline()) {
			throw new IllegalStateException("PLAYER_NOT_ONLINE: 目标玩家不存在、未在线或正在登出 entityId=" + entityId);
		}
		return player;
	}

	private <R> R runInScopeUnchecked(long entityId, java.util.concurrent.Callable<R> action) {
		try {
			return actorScopeSpi.callInEntityScope(entityId, action);
		} catch (RuntimeException | Error e) {
			if (e instanceof Error) {
				log.error("实体串行作用域内执行动作抛出错误 entityId={}", entityId, e);
			} else {
				log.warn("实体串行作用域内执行动作抛出运行期异常 entityId={}", entityId, e);
			}
			throw e;
		} catch (Exception e) {
			log.warn("实体串行作用域内执行动作抛出受检异常 entityId={}", entityId, e);
			throw new IllegalStateException("实体串行作用域执行异常 entityId=" + entityId, e);
		}
	}

	private static void recordInvariant(
			AtomicReference<ArchitectureInvariantError> holder,
			ArchitectureInvariantError error) {
		if (!holder.compareAndSet(null, error)) {
			ArchitectureInvariantError existing = holder.get();
			if (existing != null && existing != error) {
				existing.addSuppressed(error);
			}
		}
	}

	private static void recordFailure(AtomicReference<Throwable> holder, Throwable error) {
		if (!holder.compareAndSet(null, error)) {
			Throwable existing = holder.get();
			if (existing != null && existing != error) {
				existing.addSuppressed(error);
			}
		}
	}
}
