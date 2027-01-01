package cn.game.games.core.dst.concurrency;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;

/**
 * JDK 25 共享内存并发组件三轨检验工具（因上游 JetBrains Lincheck 不兼容 JDK 25 classfile 69 而采用的诚实替代方案）。
 * <p>
 * 实测兼容诊断（已在本机 JDK 25.0.5.0.2 / classfile major version 69 实证）：
 * {@code org.jetbrains.kotlinx:lincheck-jvm:2.38} 内嵌 {@code org.ow2.asm:asm:9.6}，在转换 classfile 69 字节码时抛出
 * {@code java.lang.IllegalArgumentException: Unsupported class file major version 69 at org.objectweb.asm.ClassReader.<init>(ClassReader.java:200)}，
 * 导致 {@code LincheckClassFileTransformer} 跳过插桩并令故意竞态反例产生假绿灯。
 * 本工具不宣称具备 Lincheck 的全字节码 JMM 状态空间穷举能力，而是提供三轨可复现的诚实并发校验：
 * <ul>
 *   <li><b>有界种子确定性微步交错抽样</b>：按单一 64 位种子探索多逻辑线程在切点处的交错序列，违背时立即输出精确微步前缀与复现种子；</li>
 *   <li><b>真实平台线程 + JDK 25 虚拟线程（{@code Thread.ofVirtual()}）同步屏障与 Wing-Gong 线性一致性历史检验</b>：在真实物理并发上采集调用/返回时间戳区间并回溯验证实时偏序下的合法串行线性化点；</li>
 *   <li><b>生产类真实字节码热变异负例校准</b>（配合 {@code InJvmMutationEngine}）：直接变异真实生产类字节码验证并发测试套件的真实杀死率，消除玩具类“测试剧场”。</li>
 * </ul>
 */
public final class ConcurrencyModelCheckHarness {

	private static final Logger log = LoggerFactory.getLogger(ConcurrencyModelCheckHarness.class);

	/** 线性一致性历史回溯默认最大搜索节点上限（防止极端大历史组合爆炸） */
	public static final int DEFAULT_MAX_LINEARIZATION_NODES = 20_000;

	/** 并发检查实际运行引擎模式 */
	public enum EngineMode {
		/** JetBrains Lincheck（当前 JDK 25 classfile 69 下上游不兼容，未启用） */
		LINCHECK,
		/** JDK 25 微步交错抽样 + 虚拟/平台线程线性一致性历史检验 + 生产字节码热变异校准 */
		JDK25_DETERMINISTIC_INTERLEAVING
	}

	/** 本机 JDK 25 实测 Lincheck 2.38 不兼容诊断常量（供报告与日志诚实披露） */
	public static final String LINCHECK_JDK25_DIAGNOSTIC =
			"org.jetbrains.kotlinx:lincheck-jvm:2.38 bundles asm-9.6 and fails with "
					+ "IllegalArgumentException: Unsupported class file major version 69 on JDK 25 (25.0.5.0.2), "
					+ "silently skipping classfile-69 instrumentation; switched to JDK25_DETERMINISTIC_INTERLEAVING "
					+ "(micro-step sampling + platform/virtual-thread Wing-Gong linearizability history check + InJvmMutationEngine production bytecode calibration).";

	/**
	 * 单个逻辑线程在交错场景中的微步序列定义。
	 *
	 * @param name 逻辑线程名称
	 * @param microSteps 有序微步列表
	 * @param <T> 受测目标类型
	 */
	public record ThreadProgram<T>(String name, List<StepAction<T>> microSteps) {
	}

	/** 单个不可分割微步动作（对应一次共享字段读、写、CAS 或临界区进入） */
	@FunctionalInterface
	public interface StepAction<T> {
		/**
		 * 在受测实例上执行单个微步，返回可读事件标签（用于反例轨迹输出）。
		 *
		 * @param target 受测目标
		 * @return 事件摘要标签
		 */
		String run(T target);
	}

	/**
	 * 单次并发操作的调用/返回区间事件（供 Wing-Gong 线性一致性历史检验使用）。
	 *
	 * @param opId 操作唯一递增编号
	 * @param threadName 执行线程名
	 * @param opName 操作名
	 * @param invokeSeq 进入操作前采集的单调序号
	 * @param returnSeq 操作返回后采集的单调序号（必严格大于 {@code invokeSeq}）
	 * @param result 观测到的返回值或异常代码摘要
	 */
	public record HistoryEvent(
			int opId,
			String threadName,
			String opName,
			long invokeSeq,
			long returnSeq,
			String result) {
	}

	/**
	 * 纯函数式顺序规约步进预言机：给定当前参考模型状态与一次历史事件，
	 * 若在该状态下执行该操作能够合法产出 {@code event.result()}，返回迁移后的新状态；否则返回 {@code null}。
	 *
	 * @param <S> 不可变参考模型状态类型
	 */
	@FunctionalInterface
	public interface SequentialStepOracle<S> {
		/**
		 * 尝试在顺序模型上单步线性化指定历史事件。
		 *
		 * @param state 当前顺序模型状态
		 * @param event 待线性化的历史事件
		 * @return 合法迁移后的下一状态；不可匹配时返回 {@code null}
		 */
		S tryStep(S state, HistoryEvent event);
	}

	/**
	 * 线程安全的并发调用/返回区间历史记录器。
	 */
	public static final class LinearizabilityHistory {
		private final AtomicLong seq = new AtomicLong(0L);
		private final AtomicInteger opIds = new AtomicInteger(0);
		private final List<HistoryEvent> events = Collections.synchronizedList(new ArrayList<>());

		/**
		 * 在调用受测并发操作前调用，返回本次操作的进入序号。
		 *
		 * @return 单调递增的进入序号
		 */
		public long markInvoke() {
			return seq.incrementAndGet();
		}

		/**
		 * 在受测并发操作返回后调用，登记完整的调用/返回区间与观测结果。
		 *
		 * @param opName 操作名称
		 * @param invokeSeq {@link #markInvoke()} 返回的进入序号
		 * @param result 返回值或错误码摘要
		 */
		public void recordReturn(String opName, long invokeSeq, String result) {
			long returnSeq = seq.incrementAndGet();
			int id = opIds.incrementAndGet();
			String tName = Thread.currentThread().getName();
			if (tName == null || tName.isBlank()) {
				tName = "vt-" + Thread.currentThread().threadId();
			}
			events.add(new HistoryEvent(id, tName, opName, invokeSeq, returnSeq, result));
		}

		/**
		 * 返回当前历史事件的不可变快照列表。
		 *
		 * @return 历史事件快照
		 */
		public List<HistoryEvent> snapshot() {
			synchronized (events) {
				return List.copyOf(events);
			}
		}
	}

	/**
	 * 并发检查执行结果报告。
	 *
	 * @param targetName 受测目标名称
	 * @param engineMode 实际执行引擎模式
	 * @param passed 是否通过（对负例校准封装方法而言 {@code true} 表示成功捕获预期竞态）
	 * @param failingSeed 失败复现种子或轮次编号（未失败时为 {@code -1L}）
	 * @param schedulesExplored 实际探索调度/轮次数
	 * @param diagnosticSummary 诊断摘要
	 * @param counterexampleTrace 最小反例交错轨迹
	 */
	public record CheckReport(
			String targetName,
			EngineMode engineMode,
			boolean passed,
			long failingSeed,
			int schedulesExplored,
			String diagnosticSummary,
			String counterexampleTrace) {
	}

	private ConcurrencyModelCheckHarness() {
	}

	/**
	 * 返回当前生效的并发检查引擎模式。
	 *
	 * @return {@link EngineMode#JDK25_DETERMINISTIC_INTERLEAVING}
	 */
	public static EngineMode activeEngineMode() {
		return EngineMode.JDK25_DETERMINISTIC_INTERLEAVING;
	}

	/**
	 * 基于 Wing-Gong 实时偏序回溯算法，校验并发历史事件集合是否存在至少一条满足实时先后关系（若 {@code A.returnSeq < B.invokeSeq} 则 {@code A} 必须先于 {@code B}）
	 * 且符合顺序参考模型规约的合法线性化序列。
	 *
	 * @param events 本轮采集到的全部调用/返回历史事件
	 * @param initialState 顺序参考模型初始状态
	 * @param oracle 顺序规约单步预言机
	 * @param maxSearchNodes 最大回溯搜索节点数上限
	 * @param <S> 不可变参考模型状态类型
	 * @return 若存在合法线性化则返回 {@code null}；否则返回含完整历史区间的违背诊断字符串
	 */
	public static <S> String verifyLinearizability(
			List<HistoryEvent> events,
			S initialState,
			SequentialStepOracle<S> oracle,
			int maxSearchNodes) {
		Objects.requireNonNull(events, "events must not be null");
		Objects.requireNonNull(oracle, "oracle must not be null");
		if (maxSearchNodes <= 0) {
			throw new IllegalArgumentException("maxSearchNodes must be > 0, actual=" + maxSearchNodes);
		}
		if (events.isEmpty()) {
			return null;
		}
		int n = events.size();
		for (HistoryEvent e : events) {
			if (e.invokeSeq() >= e.returnSeq()) {
				return "MALFORMED_HISTORY_INTERVAL event=" + e;
			}
		}
		boolean[] used = new boolean[n];
		int[] budget = new int[] { maxSearchNodes };
		java.util.Set<Object> visitedDeadStates = new java.util.HashSet<>();
		boolean linearizable = searchLinearization(events, used, 0L, 0, initialState, oracle, budget, visitedDeadStates);
		if (linearizable) {
			return null;
		}
		StringBuilder sb = new StringBuilder();
		if (budget[0] <= 0) {
			sb.append("LINEARIZABILITY_SEARCH_BUDGET_EXCEEDED(").append(maxSearchNodes).append("): ");
		} else {
			sb.append("NON_LINEARIZABLE_HISTORY(ops=").append(n).append("): ");
		}
		for (int i = 0; i < n; i++) {
			if (i > 0) {
				sb.append("; ");
			}
			HistoryEvent e = events.get(i);
			sb.append('#').append(e.opId()).append('[')
					.append(e.invokeSeq()).append("..").append(e.returnSeq()).append("] ")
					.append(e.opName()).append("->").append(e.result());
		}
		return sb.toString();
	}

	private record MemoKey<S>(Object maskKey, S state) {
	}

	private static <S> boolean searchLinearization(
			List<HistoryEvent> events,
			boolean[] used,
			long usedMask,
			int depth,
			S currentState,
			SequentialStepOracle<S> oracle,
			int[] remainingBudget,
			java.util.Set<Object> visitedDeadStates) {
		int n = events.size();
		if (depth == n) {
			return true;
		}
		Object maskKey;
		if (n <= 64) {
			maskKey = Long.valueOf(usedMask);
		} else {
			java.util.BitSet exactBits = new java.util.BitSet(n);
			for (int i = 0; i < n; i++) {
				if (used[i]) {
					exactBits.set(i);
				}
			}
			maskKey = exactBits;
		}
		MemoKey<S> memo = new MemoKey<>(maskKey, currentState);
		if (visitedDeadStates.contains(memo)) {
			return false;
		}
		if (remainingBudget[0] <= 0) {
			return false;
		}
		remainingBudget[0]--;

		// 找出当前未线性化集合中所有最小元（不存在未线性化的其他操作 x 满足 x.returnSeq < candidate.invokeSeq）
		long minReturnAmongUnused = Long.MAX_VALUE;
		for (int i = 0; i < n; i++) {
			if (!used[i]) {
				long ret = events.get(i).returnSeq();
				if (ret < minReturnAmongUnused) {
					minReturnAmongUnused = ret;
				}
			}
		}

		for (int i = 0; i < n; i++) {
			if (used[i]) {
				continue;
			}
			HistoryEvent candidate = events.get(i);
			// 若 candidate 在某个未线性化操作返回之后才开始调用，则它不可能是下一个线性化点
			if (candidate.invokeSeq() > minReturnAmongUnused) {
				continue;
			}
			S nextState = oracle.tryStep(currentState, candidate);
			if (nextState == null) {
				continue;
			}
			used[i] = true;
			long nextMask = n <= 64 ? (usedMask | (1L << i)) : 0L;
			if (searchLinearization(events, used, nextMask, depth + 1, nextState, oracle, remainingBudget, visitedDeadStates)) {
				return true;
			}
			used[i] = false;
			if (remainingBudget[0] <= 0) {
				return false;
			}
		}
		visitedDeadStates.add(memo);
		return false;
	}

	/**
	 * 对受测并发模型执行有界种子确定性微步交错抽样：
	 * 在多个种子下按随机交错次序驱动多逻辑线程的微步序列（覆盖读-切-写竞态窗口），每走完一步即由不变量预言机裁决。
	 *
	 * @param targetName 受测组件名称
	 * @param baseSeed 起始 64 位种子
	 * @param scheduleCount 探索的不同交错调度总数（必须 {@code > 0}）
	 * @param instanceFactory 每次调度构造全新干净受测实例的工厂
	 * @param programsFactory 为每个受测实例生成多逻辑线程微步程序列表的工厂
	 * @param invariantOracle 不变量与终态预言机；返回 {@code null} 或空串表示通过，非空字符串表示违背原因
	 * @param <T> 受测目标类型
	 * @return 检查结果报告（违背时包含复现种子与精确微步交错轨迹）
	 */
	public static <T> CheckReport exploreDeterministicInterleavings(
			String targetName,
			long baseSeed,
			int scheduleCount,
			Supplier<T> instanceFactory,
			Function<T, List<ThreadProgram<T>>> programsFactory,
			Function<T, String> invariantOracle) {
		Objects.requireNonNull(instanceFactory, "instanceFactory must not be null");
		Objects.requireNonNull(programsFactory, "programsFactory must not be null");
		Objects.requireNonNull(invariantOracle, "invariantOracle must not be null");
		if (scheduleCount <= 0) {
			throw new IllegalArgumentException("scheduleCount must be > 0, actual=" + scheduleCount);
		}

		for (int i = 0; i < scheduleCount; i++) {
			long seed = baseSeed + i;
			SplittableRandom rng = new SplittableRandom(seed);
			T target = instanceFactory.get();
			List<ThreadProgram<T>> programs = programsFactory.apply(target);
			int[] pc = new int[programs.size()];
			List<String> trace = new ArrayList<>();

			while (true) {
				List<Integer> runnableThreads = new ArrayList<>(programs.size());
				for (int t = 0; t < programs.size(); t++) {
					if (pc[t] < programs.get(t).microSteps().size()) {
						runnableThreads.add(t);
					}
				}
				if (runnableThreads.isEmpty()) {
					break;
				}
				int chosen = runnableThreads.get(rng.nextInt(runnableThreads.size()));
				ThreadProgram<T> prog = programs.get(chosen);
				int stepIdx = pc[chosen]++;
				String stepLabel;
				try {
					stepLabel = prog.microSteps().get(stepIdx).run(target);
				} catch (Throwable t) {
					ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(t);
					if (invariant != null) {
						log.error("确定性交错透传架构不变量违背 target={} seed={} code={}",
								targetName, seed, invariant.getInvariantCode(), invariant);
						throw invariant;
					}
					if (t instanceof VirtualMachineError vmErr) {
						log.error("确定性交错遇到致命 JVM 错误 target={} seed={}", targetName, seed, vmErr);
						throw vmErr;
					}
					log.warn("确定性交错执行抛出异常 target={} seed={} thread={} step={}", targetName, seed, prog.name(), stepIdx, t);
					trace.add("T" + chosen + "(" + prog.name() + ")#" + stepIdx + " THREW " + formatThrowable(t));
					String reportTrace = formatCounterexample(targetName, seed, "EXCEPTION: " + formatThrowable(t), trace);
					return new CheckReport(
							targetName,
							EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false,
							seed,
							i + 1,
							"Exception in schedule seed=" + seed + ": " + formatThrowable(t),
							reportTrace);
				}
				trace.add("T" + chosen + "(" + prog.name() + ")#" + stepIdx + " -> " + stepLabel);

				String midViolation = invariantOracle.apply(target);
				if (midViolation != null && !midViolation.isBlank()) {
					String reportTrace = formatCounterexample(targetName, seed, midViolation, trace);
					log.warn("确定性交错抽样捕获并发违背 target={} seed={} violation={}", targetName, seed, midViolation);
					return new CheckReport(
							targetName,
							EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false,
							seed,
							i + 1,
							midViolation,
							reportTrace);
				}
			}

			String finalViolation = invariantOracle.apply(target);
			if (finalViolation != null && !finalViolation.isBlank()) {
				String reportTrace = formatCounterexample(targetName, seed, finalViolation, trace);
				log.warn("确定性交错终态预言机捕获违背 target={} seed={} violation={}", targetName, seed, finalViolation);
				return new CheckReport(
						targetName,
						EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
						false,
						seed,
						i + 1,
						finalViolation,
						reportTrace);
			}
		}

		String summary = "target=" + targetName + ", engine=" + EngineMode.JDK25_DETERMINISTIC_INTERLEAVING
				+ ", schedules=" + scheduleCount + ", lincheckFallback=" + LINCHECK_JDK25_DIAGNOSTIC;
		log.info("CONCURRENCY_MODEL_CHECK_PASS {}", summary);
		return new CheckReport(
				targetName,
				EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
				true,
				-1L,
				scheduleCount,
				summary,
				"");
	}

	/**
	 * 在真实 JVM 平台线程池上通过同步起跑屏障执行多轮并发操作，验证真实生产类在物理并发交错下的线程安全与线性一致性不变量。
	 *
	 * @param targetName 受测组件名称
	 * @param rounds 并发轮次（必须 {@code > 0}）
	 * @param workerCount 并发线程池大小（必须 {@code > 0} 且 {@code >= workers.size()}）
	 * @param roundFactory 每轮生成并发任务列表与终态校验器的工厂
	 * @return 并发检查报告
	 */
	public static CheckReport runRealMultithreadBarrierCheck(
			String targetName,
			int rounds,
			int workerCount,
			Function<Integer, ConcurrentRound> roundFactory) {
		return runRealMultithreadBarrierCheck(targetName, rounds, workerCount, 10_000L, roundFactory);
	}

	/**
	 * 在真实 JVM 平台线程池上以自定义单轮超时执行多轮并发操作，超时时自动调用 {@link ThreadMXBean#findDeadlockedThreads()} 诊断死锁。
	 */
	public static CheckReport runRealMultithreadBarrierCheck(
			String targetName,
			int rounds,
			int workerCount,
			long workerTimeoutMillis,
			Function<Integer, ConcurrentRound> roundFactory) {
		Objects.requireNonNull(roundFactory, "roundFactory must not be null");
		if (rounds <= 0) {
			throw new IllegalArgumentException("rounds must be > 0, actual=" + rounds);
		}
		if (workerCount <= 0) {
			throw new IllegalArgumentException("workerCount must be > 0, actual=" + workerCount);
		}
		if (workerTimeoutMillis <= 0L) {
			throw new IllegalArgumentException("workerTimeoutMillis must be > 0, actual=" + workerTimeoutMillis);
		}
		ExecutorService pool = Executors.newFixedThreadPool(workerCount);
		return runBarrierCheckInternal(targetName, rounds, workerCount, workerTimeoutMillis, "platform", pool, roundFactory);
	}

	/**
	 * 在 JDK 25 虚拟线程（{@link Executors#newVirtualThreadPerTaskExecutor()}）上通过同步起跑屏障执行多轮并发操作，
	 * 贴合游戏服真实虚拟线程邮箱与保存调度拓扑，并可配合 {@link LinearizabilityHistory} 执行 Wing-Gong 线性一致性校验。
	 *
	 * @param targetName 受测组件名称
	 * @param rounds 并发轮次（必须 {@code > 0}）
	 * @param roundFactory 每轮生成并发任务列表与终态/线性一致性校验器的工厂
	 * @return 并发检查报告
	 */
	public static CheckReport runVirtualThreadBarrierCheck(
			String targetName,
			int rounds,
			Function<Integer, ConcurrentRound> roundFactory) {
		return runVirtualThreadBarrierCheck(targetName, rounds, 10_000L, roundFactory);
	}

	/**
	 * 在 JDK 25 虚拟线程上以自定义单轮超时执行多轮并发操作。
	 */
	public static CheckReport runVirtualThreadBarrierCheck(
			String targetName,
			int rounds,
			long workerTimeoutMillis,
			Function<Integer, ConcurrentRound> roundFactory) {
		Objects.requireNonNull(roundFactory, "roundFactory must not be null");
		if (rounds <= 0) {
			throw new IllegalArgumentException("rounds must be > 0, actual=" + rounds);
		}
		if (workerTimeoutMillis <= 0L) {
			throw new IllegalArgumentException("workerTimeoutMillis must be > 0, actual=" + workerTimeoutMillis);
		}
		ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
		return runBarrierCheckInternal(targetName, rounds, Integer.MAX_VALUE, workerTimeoutMillis, "virtual", pool, roundFactory);
	}

	private static CheckReport runBarrierCheckInternal(
			String targetName,
			int rounds,
			int maxWorkers,
			long workerTimeoutMillis,
			String threadKind,
			ExecutorService pool,
			Function<Integer, ConcurrentRound> roundFactory) {
		int currentRound = 0;
		List<Future<String>> activeFutures = Collections.emptyList();
		try {
			Objects.requireNonNull(roundFactory, "roundFactory must not be null");
			if (rounds <= 0) {
				throw new IllegalArgumentException("rounds must be > 0, actual=" + rounds);
			}
			for (int round = 0; round < rounds; round++) {
				currentRound = round;
				ConcurrentRound spec = roundFactory.apply(round);
				List<Callable<String>> workers = spec.workers();
				if (workers.isEmpty() || workers.size() > maxWorkers) {
					throw new IllegalArgumentException("workers.size() must be in [1, " + maxWorkers + "], actual=" + workers.size());
				}
				CountDownLatch ready = new CountDownLatch(workers.size());
				CountDownLatch start = new CountDownLatch(1);
				List<Future<String>> futures = new ArrayList<>(workers.size());
				activeFutures = futures;
				final int yieldRound = round;
				for (Callable<String> worker : workers) {
					futures.add(pool.submit(() -> {
						ready.countDown();
						start.await();
						if ((yieldRound & 1) == 1) {
							Thread.yield();
						}
						return worker.call();
					}));
				}
				if (!ready.await(Math.min(5_000L, Math.max(500L, workerTimeoutMillis)), TimeUnit.MILLISECONDS)) {
					String deadlockDiag = detectJvmDeadlockDiagnostic();
					cancelAll(futures);
					String msg = deadlockDiag != null
							? deadlockDiag
							: ("virtual".equals(threadKind)
									? "VIRTUAL_THREAD_TIMEOUT_POSSIBLE_DEADLOCK: Workers(virtual) failed to reach start barrier (ThreadMXBean does not report virtual-thread deadlocks)"
									: ("Workers(" + threadKind + ") failed to reach start barrier"));
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1, msg, "round=" + round + " detail=" + msg);
				}
				start.countDown();

				// 优先扫描全量 worker，确保任意线程抛出的 ArchitectureInvariantError 与 VirtualMachineError 享有最高重抛优先级
				ArchitectureInvariantError highestPriorityInvariant = null;
				VirtualMachineError firstVmError = null;
				Throwable firstWorkerCause = null;
				String firstWorkerViolation = null;
				TimeoutException firstTimeout = null;
				long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(workerTimeoutMillis);
				for (Future<String> future : futures) {
					long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
					try {
						String workerViolation = future.get(remainingNanos, TimeUnit.NANOSECONDS);
						if (firstWorkerViolation == null && workerViolation != null && !workerViolation.isBlank()) {
							firstWorkerViolation = workerViolation;
						}
					} catch (ExecutionException ee) {
						Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
						ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
						if (invariant != null && highestPriorityInvariant == null) {
							highestPriorityInvariant = invariant;
						} else if (cause instanceof VirtualMachineError vmErr && firstVmError == null) {
							firstVmError = vmErr;
						} else if (firstWorkerCause == null) {
							firstWorkerCause = cause;
						}
					} catch (TimeoutException te) {
						if (firstTimeout == null) {
							firstTimeout = te;
						}
					}
				}
				if (highestPriorityInvariant != null) {
					cancelAll(futures);
					log.error("并发屏障({})透传最高优先级架构不变量违背 target={} round={} code={}",
							threadKind, targetName, round, highestPriorityInvariant.getInvariantCode(), highestPriorityInvariant);
					throw highestPriorityInvariant;
				}
				if (firstVmError != null) {
					cancelAll(futures);
					log.error("并发屏障({})遇到致命 JVM 错误 target={} round={}", threadKind, targetName, round, firstVmError);
					throw firstVmError;
				}
				if (firstTimeout != null) {
					String deadlockDiag = detectJvmDeadlockDiagnostic();
					cancelAll(futures);
					if (deadlockDiag != null) {
						log.error("并发屏障({})检测到真实 JVM 死锁 target={} round={} {}", threadKind, targetName, round, deadlockDiag);
						return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
								false, round, round + 1, deadlockDiag,
								"round=" + round + " threadKind=" + threadKind + " " + deadlockDiag);
					}
					String timeoutSummary = "virtual".equals(threadKind)
							? ("VIRTUAL_THREAD_TIMEOUT_POSSIBLE_DEADLOCK(" + threadKind + ") at round=" + round + " after "
									+ workerTimeoutMillis + "ms (ThreadMXBean does not report virtual-thread deadlocks)")
							: ("WorkerTimeout(" + threadKind + ") at round=" + round + " after " + workerTimeoutMillis + "ms");
					log.error("并发屏障({})工作线程等待超时 target={} round={} timeoutMs={}",
							threadKind, targetName, round, workerTimeoutMillis, firstTimeout);
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1,
							timeoutSummary,
							"round=" + round + " cause=" + formatThrowable(firstTimeout));
				}
				if (firstWorkerCause != null) {
					cancelAll(futures);
					log.error("并发屏障({})工作线程抛出异常 target={} round={}", threadKind, targetName, round, firstWorkerCause);
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1,
							"WorkerExecutionException(" + threadKind + ") at round=" + round + ": " + formatThrowable(firstWorkerCause),
							"round=" + round + " cause=" + formatThrowable(firstWorkerCause));
				}
				if (firstWorkerViolation != null) {
					cancelAll(futures);
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1, firstWorkerViolation,
							"round=" + round + " threadKind=" + threadKind + " workerViolation=" + firstWorkerViolation);
				}

				String postViolation = spec.postRoundVerifier().get();
				if (postViolation != null && !postViolation.isBlank()) {
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1, postViolation,
							"round=" + round + " threadKind=" + threadKind + " postViolation=" + postViolation);
				}
			}
			String summary = "target=" + targetName + ", engine=" + EngineMode.JDK25_DETERMINISTIC_INTERLEAVING
					+ ", threadKind=" + threadKind + ", rounds=" + rounds;
			log.info("CONCURRENCY_MT_BARRIER_PASS {}", summary);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					true, -1L, rounds, summary, "");
		} catch (InterruptedException e) {
			cancelAll(activeFutures);
			Thread.currentThread().interrupt();
			log.warn("并发屏障({})检查被中断 target={} round={}", threadKind, targetName, currentRound, e);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					false, currentRound, currentRound + 1,
					"Interrupted(" + threadKind + ") at round=" + currentRound,
					"round=" + currentRound + " cause=" + formatThrowable(e));
		} catch (Throwable t) {
			// roundFactory / 参数契约 / postRoundVerifier / Error 异常绝不伪装为普通竞态失败报告（防止负例校准假绿灯）
			cancelAll(activeFutures);
			throw t;
		} finally {
			pool.shutdownNow();
			// 先清除当前线程中断位再 awaitTermination，避免已被中断时立即跳过等待导致活跃工作线程泄漏
			boolean wasInterrupted = Thread.interrupted();
			try {
				if (!pool.awaitTermination(3, TimeUnit.SECONDS)) {
					log.warn("并发屏障({})线程池在 3 秒内未完全退出 target={}", threadKind, targetName);
				}
			} catch (InterruptedException e) {
				wasInterrupted = true;
				log.warn("等待并发屏障({})线程池退出时被中断 target={}", threadKind, targetName, e);
			} finally {
				if (wasInterrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

	/**
	 * 借助 {@link ThreadMXBean#findDeadlockedThreads()}（回退 {@link ThreadMXBean#findMonitorDeadlockedThreads()}）
	 * 检测真实 JVM 线程死锁（含 synchronized 监视器与 AbstractOwnableSynchronizer 显式锁）。
	 *
	 * @return 若存在死锁则返回含 {@code JVM_DEADLOCK_DETECTED} 的诊断详情；否则返回 {@code null}
	 */
	private static String detectJvmDeadlockDiagnostic() {
		ThreadMXBean mxBean = ManagementFactory.getThreadMXBean();
		long[] deadlockedIds = mxBean.findDeadlockedThreads();
		if (deadlockedIds == null || deadlockedIds.length == 0) {
			deadlockedIds = mxBean.findMonitorDeadlockedThreads();
		}
		if (deadlockedIds == null || deadlockedIds.length == 0) {
			return null;
		}
		ThreadInfo[] infos = mxBean.getThreadInfo(deadlockedIds, true, true);
		StringBuilder sb = new StringBuilder("JVM_DEADLOCK_DETECTED(threads=").append(deadlockedIds.length).append("): ");
		if (infos != null) {
			for (int i = 0; i < infos.length; i++) {
				ThreadInfo info = infos[i];
				if (info == null) {
					continue;
				}
				if (i > 0) {
					sb.append(" | ");
				}
				sb.append(info.getThreadName())
						.append("[").append(info.getThreadState()).append("]")
						.append(" waitingOn=").append(info.getLockName())
						.append(" ownedBy=").append(info.getLockOwnerName());
			}
		}
		return sb.toString();
	}

	private static String formatThrowable(Throwable t) {
		if (t == null) {
			return "unknown";
		}
		String msg = t.getMessage();
		return (msg == null || msg.isBlank())
				? t.getClass().getSimpleName()
				: (t.getClass().getSimpleName() + ": " + msg);
	}

	private static void cancelAll(List<Future<String>> futures) {
		for (Future<String> future : futures) {
			if (!future.isDone()) {
				future.cancel(true);
			}
		}
	}

	/**
	 * 单轮真实多线程/虚拟线程并发测试定义。
	 *
	 * @param workers 各线程并发执行体列表（返回 null/空串表示无违背）
	 * @param postRoundVerifier 全部线程汇聚后的终态与线性一致性预言机
	 */
	public record ConcurrentRound(List<Callable<String>> workers, Supplier<String> postRoundVerifier) {
		public ConcurrentRound {
			workers = Collections.unmodifiableList(new ArrayList<>(Objects.requireNonNull(workers)));
			Objects.requireNonNull(postRoundVerifier);
		}
	}

	private static String formatCounterexample(String targetName, long seed, String violation, List<String> trace) {
		StringBuilder sb = new StringBuilder();
		sb.append("=== CONCURRENCY MODEL CHECK VIOLATION ===\n");
		sb.append("engine=").append(EngineMode.JDK25_DETERMINISTIC_INTERLEAVING).append('\n');
		sb.append("target=").append(targetName).append('\n');
		sb.append("seed=").append(seed).append('\n');
		sb.append("violation=").append(violation).append('\n');
		sb.append("interleavingTrace(").append(trace.size()).append(" micro-steps):\n");
		for (int i = 0; i < trace.size(); i++) {
			sb.append("  [").append(i).append("] ").append(trace.get(i)).append('\n');
		}
		return sb.toString();
	}
}
