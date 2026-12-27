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
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.guard.ArchitectureInvariantError;

/**
 * JDK 25 共享内存并发组件确定性交错模型检查器（等价替代上游不兼容 JDK 25 的 JetBrains Lincheck）。
 * <p>
 * 实测兼容诊断（已在本机 JDK 25.0.5.0.2 / classfile major version 69 实证）：
 * {@code org.jetbrains.kotlinx:lincheck-jvm:2.38} 内嵌 {@code org.ow2.asm:asm:9.6}，在转换 classfile 69 字节码时抛出
 * {@code java.lang.IllegalArgumentException: Unsupported class file major version 69 at org.objectweb.asm.ClassReader.<init>(ClassReader.java:200)}，
 * 导致 {@code LincheckClassFileTransformer} 跳过插桩并令故意竞态反例产生假绿灯。
 * 因此按 {@code DC-06}/{@code EX-05} 移除上游不兼容依赖，本检查器提供双轨确定性并发检验：
 * <ul>
 *   <li><b>有界种子确定性微步交错抽样</b>：按单一 64 位种子探索多逻辑线程在每个共享状态读/写切点处的交错序列，并对照不变量预言机逐步证伪，违背时立即输出最小反例交错前缀与复现种子；</li>
 *   <li><b>真实多线程并发屏障压测</b>：在真实 JVM 并发线程上以 {@link CountDownLatch} 同步起跑多轮交错驱动生产真实类，校验全局不变量与线性一致性结果。</li>
 * </ul>
 */
public final class ConcurrencyModelCheckHarness {

	private static final Logger log = LoggerFactory.getLogger(ConcurrencyModelCheckHarness.class);

	/** 并发模型检查实际运行引擎模式 */
	public enum EngineMode {
		/** JetBrains Lincheck（当前 JDK 25 classfile 69 下上游不兼容，未启用） */
		LINCHECK,
		/** JDK 25 原生确定性交错 + 线性一致性预言机检查器 */
		JDK25_DETERMINISTIC_INTERLEAVING
	}

	/** 本机 JDK 25 实测 Lincheck 2.38 不兼容诊断常量（供报告与日志诚实披露） */
	public static final String LINCHECK_JDK25_DIAGNOSTIC =
			"org.jetbrains.kotlinx:lincheck-jvm:2.38 bundles asm-9.6 and fails with "
					+ "IllegalArgumentException: Unsupported class file major version 69 on JDK 25 (25.0.5.0.2), "
					+ "silently skipping classfile-69 instrumentation; switched to JDK25_DETERMINISTIC_INTERLEAVING.";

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
	 * 模型检查执行结果报告。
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
	 * 返回当前生效的并发模型检查引擎模式。
	 *
	 * @return {@link EngineMode#JDK25_DETERMINISTIC_INTERLEAVING}
	 */
	public static EngineMode activeEngineMode() {
		return EngineMode.JDK25_DETERMINISTIC_INTERLEAVING;
	}

	/**
	 * 对受测并发模型执行有界种子确定性微步交错探索：
	 * 在多个种子下按随机交错次序驱动多逻辑线程的微步序列（覆盖读-切-写竞态窗口），每走完一步即由不变量预言机裁决。
	 *
	 * @param targetName 受测组件名称
	 * @param baseSeed 起始 64 位种子
	 * @param scheduleCount 探索的不同交错调度总数（必须 {@code > 0}）
	 * @param instanceFactory 每次调度构造全新干净受测实例的工厂
	 * @param programsFactory 为每个受测实例生成多逻辑线程微步程序列表的工厂
	 * @param invariantOracle 不变量与终态预言机；返回 {@code null} 或空串表示通过，非空字符串表示违背原因
	 * @param <T> 受测目标类型
	 * @return 模型检查结果报告（违背时包含复现种子与精确微步交错轨迹）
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
					trace.add("T" + chosen + "(" + prog.name() + ")#" + stepIdx + " THREW " + t.getClass().getSimpleName() + ": " + t.getMessage());
					String reportTrace = formatCounterexample(targetName, seed, "EXCEPTION: " + t, trace);
					return new CheckReport(
							targetName,
							EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false,
							seed,
							i + 1,
							"Exception in schedule seed=" + seed + ": " + t.getClass().getSimpleName(),
							reportTrace);
				}
				trace.add("T" + chosen + "(" + prog.name() + ")#" + stepIdx + " -> " + stepLabel);

				String midViolation = invariantOracle.apply(target);
				if (midViolation != null && !midViolation.isBlank()) {
					String reportTrace = formatCounterexample(targetName, seed, midViolation, trace);
					log.warn("确定性交错模型检查捕获并发违背 target={} seed={} violation={}", targetName, seed, midViolation);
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
				log.warn("确定性交错模型检查终态预言机捕获违背 target={} seed={} violation={}", targetName, seed, finalViolation);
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
	 * 在真实 JVM 多线程上通过同步起跑屏障执行多轮并发操作，验证真实生产类在物理并发交错下的线程安全与线性一致性不变量。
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
		Objects.requireNonNull(roundFactory, "roundFactory must not be null");
		if (rounds <= 0) {
			throw new IllegalArgumentException("rounds must be > 0, actual=" + rounds);
		}
		if (workerCount <= 0) {
			throw new IllegalArgumentException("workerCount must be > 0, actual=" + workerCount);
		}
		ExecutorService pool = Executors.newFixedThreadPool(workerCount);
		int currentRound = 0;
		List<Future<String>> activeFutures = Collections.emptyList();
		try {
			for (int round = 0; round < rounds; round++) {
				currentRound = round;
				ConcurrentRound spec = roundFactory.apply(round);
				List<Callable<String>> workers = spec.workers();
				if (workers.isEmpty() || workers.size() > workerCount) {
					throw new IllegalArgumentException("workers.size() must be in [1, " + workerCount + "], actual=" + workers.size());
				}
				CountDownLatch ready = new CountDownLatch(workers.size());
				CountDownLatch start = new CountDownLatch(1);
				List<Future<String>> futures = new ArrayList<>(workers.size());
				activeFutures = futures;
				for (Callable<String> worker : workers) {
					futures.add(pool.submit(() -> {
						ready.countDown();
						start.await();
						return worker.call();
					}));
				}
				if (!ready.await(5, TimeUnit.SECONDS)) {
					cancelAll(futures);
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1, "Workers failed to reach start barrier", "round=" + round);
				}
				start.countDown();
				for (Future<String> future : futures) {
					String workerViolation = future.get(10, TimeUnit.SECONDS);
					if (workerViolation != null && !workerViolation.isBlank()) {
						cancelAll(futures);
						return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
								false, round, round + 1, workerViolation,
								"round=" + round + " workerViolation=" + workerViolation);
					}
				}
				String postViolation = spec.postRoundVerifier().get();
				if (postViolation != null && !postViolation.isBlank()) {
					return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
							false, round, round + 1, postViolation,
							"round=" + round + " postViolation=" + postViolation);
				}
			}
			String summary = "target=" + targetName + ", engine=" + EngineMode.JDK25_DETERMINISTIC_INTERLEAVING
					+ ", realMtRounds=" + rounds + ", workers=" + workerCount;
			log.info("CONCURRENCY_MT_BARRIER_PASS {}", summary);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					true, -1L, rounds, summary, "");
		} catch (ExecutionException e) {
			cancelAll(activeFutures);
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			ArchitectureInvariantError invariant = ArchitectureInvariantError.findInChain(cause);
			if (invariant != null) {
				log.error("真实多线程屏障透传架构不变量违背 target={} round={} code={}",
						targetName, currentRound, invariant.getInvariantCode(), invariant);
				throw invariant;
			}
			log.error("真实多线程并发屏障工作线程抛出异常 target={} round={}", targetName, currentRound, cause);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					false, currentRound, currentRound + 1,
					"WorkerExecutionException at round=" + currentRound + ": " + cause.getClass().getSimpleName(),
					"round=" + currentRound + " cause=" + cause);
		} catch (InterruptedException e) {
			cancelAll(activeFutures);
			Thread.currentThread().interrupt();
			log.warn("真实多线程并发屏障检查被中断 target={} round={}", targetName, currentRound, e);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					false, currentRound, currentRound + 1,
					"Interrupted at round=" + currentRound,
					"round=" + currentRound + " cause=" + e);
		} catch (Exception e) {
			cancelAll(activeFutures);
			log.error("真实多线程并发屏障检查捕获异常 target={} round={}", targetName, currentRound, e);
			return new CheckReport(targetName, EngineMode.JDK25_DETERMINISTIC_INTERLEAVING,
					false, currentRound, currentRound + 1,
					"Exception at round=" + currentRound + ": " + e.getMessage(),
					"round=" + currentRound + " cause=" + e);
		} finally {
			pool.shutdownNow();
			try {
				if (!pool.awaitTermination(3, TimeUnit.SECONDS)) {
					log.warn("并发屏障线程池在 3 秒内未完全退出 target={}", targetName);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				log.warn("等待并发屏障线程池退出时被中断 target={}", targetName, e);
			}
		}
	}

	private static void cancelAll(List<Future<String>> futures) {
		for (Future<String> future : futures) {
			if (!future.isDone()) {
				future.cancel(true);
			}
		}
	}

	/**
	 * 单轮真实多线程并发测试定义。
	 *
	 * @param workers 各线程并发执行体列表（返回 null/空串表示无违背）
	 * @param postRoundVerifier 全部线程汇聚后的终态线性一致性预言机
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
