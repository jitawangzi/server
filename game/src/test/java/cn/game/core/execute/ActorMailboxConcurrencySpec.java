package cn.game.core.execute;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.execute.error.ErrorHandler;
import cn.game.games.core.dst.concurrency.ConcurrencyModelCheckHarness;
import cn.game.games.core.guard.mutation.InJvmMutationEngine;
import cn.game.games.core.guard.mutation.MutationGateConfig;
import cn.game.games.core.guard.mutation.MutationGateReport;
import cn.game.games.core.guard.mutation.MutationOperator;
import cn.game.games.core.guard.mutation.VerificationProbe;
import io.vertx.core.Promise;

/**
 * {@link ActorMailbox} 同包共享内存并发模型检查规约（零生产 API 扩容、零反射）。
 * 直接访问包私有 {@code processingGeneration()}、{@code enterProcessing(long)}、
 * {@code finishProcessing(long, boolean)}、{@code ownsProcessing(long)} 与 {@code retireIfIdle(long, long)}，
 * 通过「有界种子确定性微步交错（生产正例双消费者 + 生产者 + 退役扫描）」与「真实 4 线程同步屏障压测（含延迟重试交接）」双轨验证：
 * <ol>
 *   <li>同刻至多 1 个消费者进入执行态；</li>
 *   <li>消费权代次单调递增且延迟重试交接后过期代次不可复用；</li>
 *   <li>空闲退役成功后队列必为空、未处于处理态且后续新任务/抢占消费权一律拒绝。</li>
 * </ol>
 * 同时提供独立 TOCTOU 反例模型（缺少互斥与代次校验）校准模型检查器的缺陷检出能力。
 */
public final class ActorMailboxConcurrencySpec {

	private static final Logger log = LoggerFactory.getLogger(ActorMailboxConcurrencySpec.class);

	/** 无副作用任务桩（供邮箱队列入队与出队消费） */
	private static final Task<Void> NOOP_TASK = new Task<>() {
		@Override
		public Void execute() {
			return null;
		}

		@Override
		public boolean isFast() {
			return false;
		}

		@Override
		public long getTimeoutMs() {
			return 0L;
		}

		@Override
		public String getDescription() {
			return "dst-mailbox-noop";
		}

		@Override
		public ErrorHandler getErrorHandler() {
			return null;
		}
	};

	private ActorMailboxConcurrencySpec() {
	}

	/** 生产真实 {@link ActorMailbox} 线性一致性与并发不变量测试上下文 */
	private static final class ProductionMailboxContext {
		/** 被测生产真实邮箱实例 */
		private final ActorMailbox mailbox = new ActorMailbox(1001L, 8, () -> 1_000L);
		/** 同刻并发消费者数探针（不变量：恒 <= 1） */
		private final AtomicInteger activeConsumers = new AtomicInteger(0);
		/** 历史观测到的最大消费权代次 */
		private final AtomicLong maxGeneration = new AtomicLong(0L);
		/** 记录是否已成功退役 */
		private final AtomicBoolean retiredSucceeded = new AtomicBoolean(false);
		/** 若发生任意并发不变量违背则锁存违背原因 */
		private volatile String violation;
		/** 主消费者捕获的代次 */
		private long mainGen;
		/** 主消费者是否成功占得消费权 */
		private boolean mainAcquired;
		/** 主消费者延迟重试交接后的新代次 */
		private long delayedHandoffGen;
		/** 竞争消费者是否成功占得消费权 */
		private boolean contenderAcquired;
		/** 竞争消费者捕获的代次 */
		private long contenderGen;

		private void recordViolation(String reason) {
			if (this.violation == null) {
				this.violation = reason;
			}
		}

		private void observeGeneration(long gen) {
			long prev = maxGeneration.getAndAccumulate(gen, Math::max);
			if (gen < prev) {
				recordViolation("GENERATION_REGRESSION current=" + gen + " < prev=" + prev);
			}
		}
	}

	/** 独立 TOCTOU 反例模型：缺少同步锁与代次校验，用于校准检查器必然抓出并发违例 */
	private static final class RacyBrokenMailbox {
		/** 缺陷实现：非原子队列大小 */
		private int queueSize = 0;
		/** 缺陷实现：非原子退役标志 */
		private boolean retired = false;
		/** 缺陷实现：非原子消费中标志 */
		private boolean processing = false;
		/** 缺陷实现：非原子代次号 */
		private long generation = 1L;
		/** 同刻并发消费者数探针 */
		private int activeConsumers = 0;
		/** 是否曾观察到双消费者违例 */
		private boolean doubleConsumerDetected = false;
		/** 是否曾观察到过期代次覆盖新代次违例 */
		private boolean staleGenerationOverwrite = false;
		/** 生产者局部缓存快照 */
		private boolean producerSawNotRetired;
		/** 退役器局部缓存快照 */
		private boolean retirerSawIdle;
		/** 消费者 A 局部缓存快照 */
		private boolean consumerASawFree;
		/** 消费者 A 捕获的旧代次 */
		private long consumerAGen;
		/** 消费者 B 局部缓存快照 */
		private boolean consumerBSawFree;

		private String checkInvariants() {
			if (doubleConsumerDetected || activeConsumers > 1) {
				return "DOUBLE_CONSUMER_VIOLATION activeConsumers=" + activeConsumers;
			}
			if (staleGenerationOverwrite) {
				return "STALE_GENERATION_OVERWRITE";
			}
			if (retired && queueSize > 0) {
				return "ORPHAN_TASK_AFTER_RETIRE retired=true, queueSize=" + queueSize;
			}
			return null;
		}
	}

	/**
	 * 运行生产真实 {@link ActorMailbox} 的双轨并发检查（确定性微步交错 400 调度 + 真实 4 线程同步屏障 200 轮）。
	 *
	 * @return 综合模型检查报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyProductionPositive() {
		log.info("开始执行 ActorMailbox 生产实现共享内存并发模型检查（引擎={}）", ConcurrencyModelCheckHarness.activeEngineMode());

		ConcurrencyModelCheckHarness.CheckReport interleavingReport = ConcurrencyModelCheckHarness.exploreDeterministicInterleavings(
				"ActorMailbox(Production-Interleaving)",
				10_000L,
				400,
				ProductionMailboxContext::new,
				ctx -> List.of(
						new ConcurrencyModelCheckHarness.ThreadProgram<>("Producer", List.of(
								c -> {
									boolean ok = c.mailbox.offerTask(new TaskWrapper<>(NOOP_TASK, Promise.promise()));
									if (c.retiredSucceeded.get() && ok) {
										c.recordViolation("OFFER_SUCCEEDED_AFTER_RETIRE");
									}
									return "offer1=" + ok;
								},
								c -> {
									boolean ok = c.mailbox.offerTask(new TaskWrapper<>(NOOP_TASK, Promise.promise()));
									if (c.retiredSucceeded.get() && ok) {
										c.recordViolation("OFFER_SUCCEEDED_AFTER_RETIRE");
									}
									return "offer2=" + ok;
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("Consumer-Main", List.of(
								c -> {
									c.mainAcquired = c.mailbox.compareAndSetProcessing(false, true);
									if (c.retiredSucceeded.get() && c.mainAcquired) {
										c.recordViolation("PROCESSING_ACQUIRED_AFTER_RETIRE_MAIN");
									}
									if (c.mainAcquired) {
										c.mainGen = c.mailbox.processingGeneration();
										c.observeGeneration(c.mainGen);
									}
									return "mainAcquire=" + c.mainAcquired + ",gen=" + c.mainGen;
								},
								c -> {
									if (!c.mainAcquired) {
										return "mainSkipEnter";
									}
									if (!c.mailbox.enterProcessing(c.mainGen)) {
										c.recordViolation("OWNER_ENTER_FAILED gen=" + c.mainGen);
										return "mainEnterFailed";
									}
									int active = c.activeConsumers.incrementAndGet();
									if (active > 1) {
										c.recordViolation("DOUBLE_CONSUMER active=" + active);
									}
									if (c.mailbox.enterProcessing(c.mainGen)) {
										c.recordViolation("REENTRANT_ENTER_ALLOWED gen=" + c.mainGen);
									}
									c.mailbox.pollTask();
									return "mainEnteredAndPolled";
								},
								c -> {
									if (!c.mainAcquired) {
										return "mainSkipFinish";
									}
									long nextGen = c.mailbox.finishProcessing(c.mainGen, true);
									c.activeConsumers.decrementAndGet();
									if (nextGen > 0L) {
										if (nextGen <= c.mainGen) {
											c.recordViolation("DELAYED_GEN_NOT_INCREASED " + nextGen + "<=" + c.mainGen);
										}
										c.observeGeneration(nextGen);
										if (c.mailbox.ownsProcessing(c.mainGen) || c.mailbox.enterProcessing(c.mainGen)) {
											c.recordViolation("STALE_GEN_ACCEPTED gen=" + c.mainGen);
										}
										c.delayedHandoffGen = nextGen;
									}
									return "mainFinishDelayed nextGen=" + nextGen;
								},
								c -> {
									if (c.delayedHandoffGen <= 0L) {
										return "noDelayedHandoff";
									}
									// 有效延迟交接代次必须被 enterProcessing 接受，绝不允许静默跳过
									if (!c.mailbox.enterProcessing(c.delayedHandoffGen)) {
										c.recordViolation("DELAYED_HANDOFF_ENTER_FAILED gen=" + c.delayedHandoffGen);
										return "handoffEnterFailed";
									}
									int active = c.activeConsumers.incrementAndGet();
									if (active > 1) {
										c.recordViolation("DOUBLE_CONSUMER_HANDOFF active=" + active);
									}
									c.mailbox.pollTask();
									long endGen = c.mailbox.finishProcessing(c.delayedHandoffGen, false);
									c.activeConsumers.decrementAndGet();
									if (endGen != 0L) {
										c.recordViolation("EXPECTED_ZERO_END_GEN actual=" + endGen);
									}
									return "handoffFinished";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("Consumer-Contender", List.of(
								c -> {
									c.contenderAcquired = c.mailbox.compareAndSetProcessing(false, true);
									if (c.retiredSucceeded.get() && c.contenderAcquired) {
										c.recordViolation("PROCESSING_ACQUIRED_AFTER_RETIRE_CONTENDER");
									}
									if (c.contenderAcquired && c.activeConsumers.get() > 0) {
										c.recordViolation("CONTENDER_ACQUIRED_WHILE_ACTIVE");
									}
									if (c.contenderAcquired) {
										c.contenderGen = c.mailbox.processingGeneration();
										c.observeGeneration(c.contenderGen);
									}
									return "contenderAcquire=" + c.contenderAcquired + ",gen=" + c.contenderGen;
								},
								c -> {
									if (!c.contenderAcquired) {
										return "contenderSkip";
									}
									if (!c.mailbox.enterProcessing(c.contenderGen)) {
										c.recordViolation("CONTENDER_ENTER_FAILED gen=" + c.contenderGen);
										return "contenderEnterFailed";
									}
									int active = c.activeConsumers.incrementAndGet();
									if (active > 1) {
										c.recordViolation("DOUBLE_CONSUMER_CONTENDER active=" + active);
									}
									c.mailbox.pollTask();
									long endGen = c.mailbox.finishProcessing(c.contenderGen, false);
									c.activeConsumers.decrementAndGet();
									if (endGen != 0L) {
										c.recordViolation("CONTENDER_EXPECTED_ZERO_END_GEN actual=" + endGen);
									}
									return "contenderFinished";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RetireScanner", List.of(
								c -> {
									boolean retired = c.mailbox.retireIfIdle(2_000L, 0L);
									if (retired) {
										if (!c.mailbox.isEmpty() || c.mailbox.isProcessing()) {
											c.recordViolation("RETIRED_WHILE_NON_IDLE");
										}
										c.retiredSucceeded.set(true);
									}
									return "retire1=" + retired;
								},
								c -> {
									boolean retired = c.mailbox.retireIfIdle(3_000L, 0L);
									if (retired) {
										if (!c.mailbox.isEmpty() || c.mailbox.isProcessing()) {
											c.recordViolation("RETIRED_WHILE_NON_IDLE");
										}
										c.retiredSucceeded.set(true);
									}
									return "retire2=" + retired;
								}
						))
				),
				ctx -> {
					if (ctx.violation != null) {
						return ctx.violation;
					}
					if (ctx.activeConsumers.get() > 1) {
						return "ACTIVE_CONSUMERS_EXCEEDED=" + ctx.activeConsumers.get();
					}
					if (ctx.retiredSucceeded.get() && (!ctx.mailbox.isEmpty() || ctx.mailbox.isProcessing())) {
						return "RETIRED_MAILBOX_INVALID_STATE size=" + ctx.mailbox.getQueueSize()
								+ ",processing=" + ctx.mailbox.isProcessing();
					}
					return null;
				});
		if (!interleavingReport.passed()) {
			return interleavingReport;
		}

		// 第二轨：真实 4 平台线程同步屏障并发验证生产 ActorMailbox（含延迟重试交接与退役后状态核验）
		ConcurrencyModelCheckHarness.CheckReport mtReport = ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck(
				"ActorMailbox(Production-RealMT)",
				200,
				4,
				round -> {
					ActorMailbox mailbox = new ActorMailbox(2000L + round, 16, () -> 1_000L);
					AtomicInteger concurrentConsumers = new AtomicInteger(0);
					AtomicBoolean retiredFlag = new AtomicBoolean(false);
					AtomicLong maxGen = new AtomicLong(0L);
					List<Callable<String>> workers = new ArrayList<>();

					workers.add(() -> {
						for (int k = 0; k < 10; k++) {
							// 必须在 offerTask 前采样 retiredFlag，避免 offerTask 先成功随后被消费并退役造成假阳性
							boolean wasRetiredBeforeOffer = retiredFlag.get();
							boolean offered = mailbox.offerTask(new TaskWrapper<>(NOOP_TASK, Promise.promise()));
							if (wasRetiredBeforeOffer && offered) {
								return "MT_OFFER_AFTER_RETIRE";
							}
						}
						return null;
					});
					for (int cIdx = 0; cIdx < 2; cIdx++) {
						workers.add(() -> {
							for (int k = 0; k < 12; k++) {
								if (mailbox.compareAndSetProcessing(false, true)) {
									long gen = mailbox.processingGeneration();
									long prev = maxGen.getAndAccumulate(gen, Math::max);
									if (gen < prev) {
										return "MT_GENERATION_REGRESSION " + gen + " < " + prev;
									}
									if (!mailbox.enterProcessing(gen)) {
										return "MT_ENTER_PROCESSING_FAILED gen=" + gen;
									}
									int active = concurrentConsumers.incrementAndGet();
									boolean delayed = (k % 3 == 0);
									long handoffGen;
									try {
										if (active > 1) {
											return "MT_DOUBLE_CONSUMER active=" + active;
										}
										mailbox.pollTask();
									} finally {
										concurrentConsumers.decrementAndGet();
										handoffGen = mailbox.finishProcessing(gen, delayed);
									}
									if (handoffGen > 0L) {
										if (handoffGen <= gen) {
											return "MT_DELAYED_GEN_NOT_INCREASED " + handoffGen + "<=" + gen;
										}
										if (mailbox.enterProcessing(gen)) {
											return "MT_STALE_GEN_ACCEPTED gen=" + gen;
										}
										if (!mailbox.enterProcessing(handoffGen)) {
											return "MT_HANDOFF_ENTER_FAILED gen=" + handoffGen;
										}
										int active2 = concurrentConsumers.incrementAndGet();
										try {
											if (active2 > 1) {
												return "MT_DOUBLE_CONSUMER_HANDOFF active=" + active2;
											}
											mailbox.pollTask();
										} finally {
											concurrentConsumers.decrementAndGet();
											mailbox.finishProcessing(handoffGen, false);
										}
									}
								}
							}
							return null;
						});
					}
					workers.add(() -> {
						for (int k = 0; k < 10; k++) {
							if (mailbox.retireIfIdle(5_000L, 0L)) {
								retiredFlag.set(true);
								if (!mailbox.isEmpty() || mailbox.isProcessing()) {
									return "MT_RETIRED_NON_IDLE";
								}
								if (mailbox.offerTask(new TaskWrapper<>(NOOP_TASK, Promise.promise()))) {
									return "MT_OFFER_ACCEPTED_POST_RETIRE";
								}
								if (mailbox.compareAndSetProcessing(false, true)) {
									return "MT_PROCESSING_ACQUIRED_POST_RETIRE";
								}
							}
						}
						return null;
					});

					return new ConcurrencyModelCheckHarness.ConcurrentRound(workers, () -> {
						if (retiredFlag.get() && (!mailbox.isEmpty() || mailbox.isProcessing())) {
							return "POST_RETIRED_INVALID size=" + mailbox.getQueueSize() + ",processing=" + mailbox.isProcessing();
						}
						return null;
					});
				});
		if (!mtReport.passed()) {
			return mtReport;
		}

		// 第三轨：JDK 25 虚拟线程屏障 + Wing-Gong 线性一致性历史检验（120 轮）
		ConcurrencyModelCheckHarness.CheckReport vtReport = verifyVirtualThreadLinearizability(120);
		if (!vtReport.passed()) {
			return vtReport;
		}
		int totalExplored = interleavingReport.schedulesExplored()
				+ mtReport.schedulesExplored()
				+ vtReport.schedulesExplored();
		return new ConcurrencyModelCheckHarness.CheckReport(
				"ActorMailbox(Production-3Track)",
				vtReport.engineMode(),
				true,
				-1L,
				totalExplored,
				"ActorMailbox 3-track passed: interleaving=" + interleavingReport.schedulesExplored()
						+ ", mt=" + mtReport.schedulesExplored()
						+ ", vt=" + vtReport.schedulesExplored()
						+ ", total=" + totalExplored,
				"");
	}

	/** 顺序线性一致性参考状态（显式追踪 FIFO 队列任务 ID 序列，校验防丢/防重/保序） */
	private record MailboxSeqState(List<String> queue, boolean processing, boolean retired, int capacity, boolean idleEligible) {
	}

	private static Task<Void> taggedTask(String tag) {
		return new Task<>() {
			@Override
			public Void execute() {
				return null;
			}

			@Override
			public boolean isFast() {
				return false;
			}

			@Override
			public long getTimeoutMs() {
				return 0L;
			}

			@Override
			public String getDescription() {
				return tag;
			}

			@Override
			public ErrorHandler getErrorHandler() {
				return null;
			}
		};
	}

	/**
	 * 在 JDK 25 虚拟线程上并发执行生产 {@link ActorMailbox} 原子操作并运行 Wing-Gong 线性一致性历史检验。
	 * 同时覆盖容量满拒绝（3 生产者 vs 容量 2）、{@code pollTask} FIFO 任务 ID 防丢防重校验、并发双退役互斥与空闲门槛 {@code idleTimeoutMs >= 0} 边界。
	 *
	 * @param rounds 并发轮次数
	 * @return 线性一致性校验报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyVirtualThreadLinearizability(int rounds) {
		return ConcurrencyModelCheckHarness.runVirtualThreadBarrierCheck(
				"ActorMailbox(Production-VirtualThread-Linearizability)",
				rounds,
				round -> {
					int capacity = 2;
					// 轮次分两类：偶数轮为 7 虚拟线程全重叠并发风暴（容量满 + 并发消费/FIFO 出队 + 并发退役）；
					// 奇数轮为两阶段并发（阶段一双虚拟线程并发竞态退役，阶段二并发 OFFER/ACQUIRE/POLL），消除重叠掩盖让 retireIfIdle 变异 100% 确定性杀死
					boolean twoPhaseRetireRound = (round % 2 == 1);
					boolean idleEligible = !twoPhaseRetireRound || (round % 4 == 1);
					long retireNow = idleEligible ? 5_000L : 1_500L;
					long retireIdleTimeout = idleEligible ? 0L : 5_000L;
					ActorMailbox mailbox = new ActorMailbox(3000L + round, capacity, () -> 1_000L);
					ConcurrencyModelCheckHarness.LinearizabilityHistory history =
							new ConcurrencyModelCheckHarness.LinearizabilityHistory();
					List<Callable<String>> workers = new ArrayList<>();

					if (twoPhaseRetireRound) {
						java.util.concurrent.CountDownLatch phase1Done = new java.util.concurrent.CountDownLatch(2);
						for (int r = 0; r < 2; r++) {
							workers.add(() -> {
								try {
									long inv = history.markInvoke();
									boolean retired = mailbox.retireIfIdle(retireNow, retireIdleTimeout);
									history.recordReturn("RETIRE", inv, String.valueOf(retired));
								} finally {
									phase1Done.countDown();
								}
								return null;
							});
						}
						String tag0 = "T" + round + "-0";
						workers.add(() -> {
							phase1Done.await();
							long inv = history.markInvoke();
							boolean offered = mailbox.offerTask(new TaskWrapper<>(taggedTask(tag0), Promise.promise()));
							history.recordReturn("OFFER:" + tag0, inv, String.valueOf(offered));
							return null;
						});
						workers.add(() -> {
							phase1Done.await();
							long invAcq = history.markInvoke();
							boolean acquired = mailbox.compareAndSetProcessing(false, true);
							history.recordReturn("ACQUIRE", invAcq, String.valueOf(acquired));
							if (acquired) {
								long invPoll = history.markInvoke();
								TaskWrapper<?> polled = mailbox.pollTask();
								history.recordReturn("POLL", invPoll, polled == null ? "EMPTY" : polled.getTask().getDescription());
								long invRel = history.markInvoke();
								boolean released = mailbox.compareAndSetProcessing(true, false);
								history.recordReturn("RELEASE", invRel, String.valueOf(released));
							}
							return null;
						});
					} else {
						for (int p = 0; p < 3; p++) {
							String tag = "T" + round + "-" + p;
							workers.add(() -> {
								long inv = history.markInvoke();
								boolean offered = mailbox.offerTask(new TaskWrapper<>(taggedTask(tag), Promise.promise()));
								history.recordReturn("OFFER:" + tag, inv, String.valueOf(offered));
								return null;
							});
						}
						for (int r = 0; r < 2; r++) {
							workers.add(() -> {
								long inv = history.markInvoke();
								boolean retired = mailbox.retireIfIdle(retireNow, retireIdleTimeout);
								history.recordReturn("RETIRE", inv, String.valueOf(retired));
								return null;
							});
						}
						for (int c = 0; c < 2; c++) {
							workers.add(() -> {
								long invAcq = history.markInvoke();
								boolean acquired = mailbox.compareAndSetProcessing(false, true);
								history.recordReturn("ACQUIRE", invAcq, String.valueOf(acquired));
								if (acquired) {
									long invPoll = history.markInvoke();
									TaskWrapper<?> polled = mailbox.pollTask();
									history.recordReturn("POLL", invPoll, polled == null ? "EMPTY" : polled.getTask().getDescription());
									long invRel = history.markInvoke();
									boolean released = mailbox.compareAndSetProcessing(true, false);
									history.recordReturn("RELEASE", invRel, String.valueOf(released));
								}
								return null;
							});
						}
					}

					return new ConcurrencyModelCheckHarness.ConcurrentRound(workers, () -> ConcurrencyModelCheckHarness.verifyLinearizability(
							history.snapshot(),
							new MailboxSeqState(List.of(), false, false, capacity, idleEligible),
							(state, ev) -> {
								if (ev.opName().startsWith("OFFER:")) {
									String tag = ev.opName().substring("OFFER:".length());
									boolean actual = Boolean.parseBoolean(ev.result());
									boolean expected = !state.retired() && state.queue().size() < state.capacity();
									if (actual != expected) {
										return null;
									}
									if (!expected) {
										return state;
									}
									List<String> nextQueue = new ArrayList<>(state.queue().size() + 1);
									nextQueue.addAll(state.queue());
									nextQueue.add(tag);
									return new MailboxSeqState(List.copyOf(nextQueue), state.processing(), state.retired(), state.capacity(), state.idleEligible());
								}
								if ("POLL".equals(ev.opName())) {
									if (state.retired() || !state.processing()) {
										return null;
									}
									if (state.queue().isEmpty()) {
										return "EMPTY".equals(ev.result()) ? state : null;
									}
									if (!state.queue().get(0).equals(ev.result())) {
										return null;
									}
									return new MailboxSeqState(
											List.copyOf(state.queue().subList(1, state.queue().size())),
											state.processing(),
											state.retired(),
											state.capacity(),
											state.idleEligible());
								}
								boolean actual = Boolean.parseBoolean(ev.result());
								return switch (ev.opName()) {
									case "ACQUIRE" -> {
										boolean expected = !state.retired() && !state.processing();
										if (actual != expected) {
											yield null;
										}
										yield expected
												? new MailboxSeqState(state.queue(), true, state.retired(), state.capacity(), state.idleEligible())
												: state;
									}
									case "RELEASE" -> {
										boolean expected = !state.retired() && state.processing();
										if (actual != expected) {
											yield null;
										}
										yield expected
												? new MailboxSeqState(state.queue(), false, state.retired(), state.capacity(), state.idleEligible())
												: state;
									}
									case "RETIRE" -> {
										boolean expected = state.idleEligible() && !state.retired() && !state.processing() && state.queue().isEmpty();
										if (actual != expected) {
											yield null;
										}
										yield expected
												? new MailboxSeqState(state.queue(), state.processing(), true, state.capacity(), state.idleEligible())
												: state;
									}
									default -> null;
								};
							},
							ConcurrencyModelCheckHarness.DEFAULT_MAX_LINEARIZATION_NODES));
				});
	}

	/**
	 * 复用第二阶段 JDK 25 {@link InJvmMutationEngine} 对真实生产类 {@link ActorMailbox} 的并发原子方法
	 * （{@code offerTask}/{@code pollTask}/{@code compareAndSetProcessing}/{@code retireIfIdle}）实施纯并发线性一致性热变异负例校准，
	 * 并独立校准 {@code offerTaskFirstRetry}/{@code enterProcessing}/{@code finishProcessing}/{@code ownsProcessing}/{@code drainPending}
	 * 代次与队列生命周期方法，严格以 {@link MutationGateReport#isGatePassed()}（阈值 {@code >= 0.75}）作为裁决门禁。
	 *
	 * @return 生产并发方法字节码变异校准报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyProductionBytecodeMutationCalibration() {
		log.info("开始执行 ActorMailbox 生产类并发原子方法真实字节码热变异负例校准...");
		VerificationProbe concurrentProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "ActorMailbox-ConcurrentLinearizabilityMutationProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					ConcurrencyModelCheckHarness.CheckReport vt = verifyVirtualThreadLinearizability(50);
					if (!vt.passed()) {
						return ProbeExecutionResult.failure(1, vt.targetName(),
								new AssertionError(vt.diagnosticSummary() + " | " + vt.counterexampleTrace()));
					}
					return ProbeExecutionResult.success(1);
				} catch (LinkageError | OutOfMemoryError fatal) {
					log.error("ActorMailbox 并发变异探针遇到 JVM 致命错误", fatal);
					throw fatal;
				} catch (Throwable killed) {
					log.warn("ActorMailbox 并发变异探针捕获预期变异异常（计为 KILLED）", killed);
					return ProbeExecutionResult.failure(1, "ActorMailbox-ConcurrentMutantException", killed);
				}
			}
		};

		MutationGateConfig concurrentConfig = new MutationGateConfig(
				List.of(ActorMailbox.class),
				concurrentProbe,
				Set.of("offerTask", "pollTask", "compareAndSetProcessing", "retireIfIdle"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS, MutationOperator.RETURN_VALUES),
				0.75,
				false,
				5_000L,
				16,
				true,
				0.25);
		MutationGateReport concurrentReport = InJvmMutationEngine.execute(concurrentConfig);
		boolean concurrentPassed = concurrentReport.isGatePassed() && concurrentReport.getKilledCount() >= 1;
		if (!concurrentPassed) {
			return new ConcurrencyModelCheckHarness.CheckReport(
					"ActorMailbox(ProductionConcurrentBytecodeMutation)",
					ConcurrencyModelCheckHarness.activeEngineMode(),
					false,
					0L,
					concurrentReport.getTotalMutants(),
					"ActorMailbox concurrent mutation gate failed: killed=" + concurrentReport.getKilledCount()
							+ "/" + concurrentReport.getTotalMutants()
							+ ", reasons=" + concurrentReport.getFailureReasons(),
					concurrentReport.formatCleanRoomDiagnosticReport());
		}

		// 独立校验消费权代次与队列生命周期方法（offerTaskFirstRetry / enterProcessing / finishProcessing / ownsProcessing / drainPending）
		VerificationProbe lifecycleProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "ActorMailbox-GenerationLifecycleMutationProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					ActorMailbox mb = new ActorMailbox(9901L, 2, () -> 1_000L);
					if (!mb.offerTask(new TaskWrapper<>(taggedTask("normal-1"), Promise.promise()))) {
						return ProbeExecutionResult.failure(1, "offerTask", new AssertionError("offerTask failed on fresh mailbox"));
					}
					if (!mb.offerTaskFirstRetry(new TaskWrapper<>(taggedTask("retry-head"), Promise.promise()))) {
						return ProbeExecutionResult.failure(1, "offerTaskFirstRetry", new AssertionError("offerTaskFirstRetry failed with spare capacity"));
					}
					if (mb.offerTaskFirstRetry(new TaskWrapper<>(taggedTask("overflow"), Promise.promise()))) {
						return ProbeExecutionResult.failure(1, "offerTaskFirstRetryFull", new AssertionError("offerTaskFirstRetry must reject when full"));
					}
					if (!mb.compareAndSetProcessing(false, true)) {
						return ProbeExecutionResult.failure(1, "casProcessing", new AssertionError("casProcessing failed"));
					}
					long gen = mb.processingGeneration();
					if (!mb.ownsProcessing(gen) || mb.ownsProcessing(gen + 1L)) {
						return ProbeExecutionResult.failure(1, "ownsProcessing", new AssertionError("ownsProcessing generation check broken"));
					}
					if (!mb.enterProcessing(gen) || mb.enterProcessing(gen)) {
						return ProbeExecutionResult.failure(1, "enterProcessing", new AssertionError("enterProcessing mutual exclusion broken"));
					}
					if (!mb.drainPending(gen, false).isEmpty()) {
						return ProbeExecutionResult.failure(1, "drainWhileRunning", new AssertionError("drainPending(shutdown=false) must refuse while processingThread active"));
					}
					TaskWrapper<?> first = mb.pollTask();
					if (first == null || !"retry-head".equals(first.getTask().getDescription())) {
						return ProbeExecutionResult.failure(1, "retryHeadOrder", new AssertionError("offerTaskFirstRetry did not place task at queue head"));
					}
					long handoff = mb.finishProcessing(gen, true);
					if (handoff <= gen || mb.ownsProcessing(gen) || !mb.ownsProcessing(handoff)
							|| mb.enterProcessing(gen)) {
						return ProbeExecutionResult.failure(1, "delayedHandoff", new AssertionError("delayed handoff generation contract broken"));
					}
					if (!mb.drainPending(gen, false).isEmpty()) {
						return ProbeExecutionResult.failure(1, "drainStaleGen", new AssertionError("drainPending must reject stale generation"));
					}
					List<TaskWrapper<?>> drained = mb.drainPending(handoff, false);
					if (drained.size() != 1 || !"normal-1".equals(drained.get(0).getTask().getDescription()) || mb.isProcessing()) {
						return ProbeExecutionResult.failure(1, "drainPending", new AssertionError("drainPending failed to drain remaining task and release processing"));
					}
					// 再验证正常 enterProcessing -> finishProcessing(false) 释放路径与 shutdown=true 强制排空路径
					if (!mb.offerTask(new TaskWrapper<>(taggedTask("shutdown-1"), Promise.promise()))
							|| !mb.compareAndSetProcessing(false, true)) {
						return ProbeExecutionResult.failure(1, "reacquire", new AssertionError("reacquire after drain failed"));
					}
					long gen2 = mb.processingGeneration();
					if (!mb.enterProcessing(gen2) || mb.finishProcessing(gen2, false) != 0L || mb.isProcessing()) {
						return ProbeExecutionResult.failure(1, "finishRelease", new AssertionError("finishProcessing(false) release contract broken"));
					}
					List<TaskWrapper<?>> shutdownDrained = mb.drainPending(0L, true);
					if (shutdownDrained.size() != 1 || !"shutdown-1".equals(shutdownDrained.get(0).getTask().getDescription())) {
						return ProbeExecutionResult.failure(1, "drainShutdown", new AssertionError("drainPending(shutdown=true) failed"));
					}
					if (!mb.retireIfIdle(5_000L, 0L) || mb.offerTaskFirstRetry(new TaskWrapper<>(taggedTask("after-retire"), Promise.promise()))) {
						return ProbeExecutionResult.failure(1, "retryAfterRetire", new AssertionError("offerTaskFirstRetry must reject retired mailbox"));
					}
					return ProbeExecutionResult.success(1);
				} catch (LinkageError | OutOfMemoryError fatal) {
					log.error("ActorMailbox 生命周期变异探针遇到 JVM 致命错误", fatal);
					throw fatal;
				} catch (Throwable killed) {
					log.warn("ActorMailbox 生命周期变异探针捕获预期变异异常（计为 KILLED）", killed);
					return ProbeExecutionResult.failure(1, "ActorMailbox-LifecycleMutantException", killed);
				}
			}
		};

		MutationGateConfig lifecycleConfig = new MutationGateConfig(
				List.of(ActorMailbox.class),
				lifecycleProbe,
				Set.of("offerTaskFirstRetry", "enterProcessing", "finishProcessing", "ownsProcessing", "drainPending"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS, MutationOperator.RETURN_VALUES),
				0.75,
				false,
				5_000L,
				16,
				true,
				0.25);
		MutationGateReport lifecycleReport = InJvmMutationEngine.execute(lifecycleConfig);
		boolean passed = concurrentPassed && lifecycleReport.isGatePassed() && lifecycleReport.getKilledCount() >= 1;
		String summary = "ActorMailbox production mutation calibration: concurrent="
				+ concurrentReport.getKilledCount() + "/" + concurrentReport.getTotalMutants()
				+ "(" + String.format(java.util.Locale.ROOT, "%.2f", concurrentReport.getMutationScore()) + ")"
				+ ", lifecycle=" + lifecycleReport.getKilledCount() + "/" + lifecycleReport.getTotalMutants()
				+ "(" + String.format(java.util.Locale.ROOT, "%.2f", lifecycleReport.getMutationScore()) + ")"
				+ ", restored=" + (concurrentReport.isBytecodeRestoredCleanly() && lifecycleReport.isBytecodeRestoredCleanly());
		return new ConcurrencyModelCheckHarness.CheckReport(
				"ActorMailbox(ProductionBytecodeMutation)",
				ConcurrencyModelCheckHarness.activeEngineMode(),
				passed,
				0L,
				concurrentReport.getTotalMutants() + lifecycleReport.getTotalMutants(),
				summary,
				passed ? summary : lifecycleReport.formatCleanRoomDiagnosticReport());
	}

	/**
	 * 运行独立 TOCTOU 反例模型 {@link RacyBrokenMailbox}（支持单种子重放），严格断言命中预期并发违背码。
	 *
	 * @return 反例校准报告（{@code passed == true} 表示精准捕获目标并发竞态）
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyRacyNegativeCaught() {
		return verifyRacyNegativeAtSeed(20_000L, 200);
	}

	/**
	 * 从指定起始种子运行反例模型校准（供单种子重放一致性验证调用）。
	 *
	 * @param baseSeed 起始种子
	 * @param scheduleCount 探索调度数
	 * @return 反例校准报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyRacyNegativeAtSeed(long baseSeed, int scheduleCount) {
		log.info("开始执行 ActorMailbox 独立 TOCTOU 反例模型检查校准 baseSeed={}", baseSeed);
		ConcurrencyModelCheckHarness.CheckReport raw = ConcurrencyModelCheckHarness.exploreDeterministicInterleavings(
				"ActorMailbox(RacyNegative)",
				baseSeed,
				scheduleCount,
				RacyBrokenMailbox::new,
				m -> List.of(
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyProducer", List.of(
								b -> {
									b.producerSawNotRetired = !b.retired;
									return "checkNotRetired=" + b.producerSawNotRetired;
								},
								b -> {
									if (b.producerSawNotRetired) {
										b.queueSize++;
									}
									return "incrementQueue=" + b.queueSize;
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyRetirer", List.of(
								b -> {
									b.retirerSawIdle = !b.retired && !b.processing && b.queueSize == 0;
									return "checkIdle=" + b.retirerSawIdle;
								},
								b -> {
									if (b.retirerSawIdle) {
										b.retired = true;
									}
									return "setRetired=" + b.retired;
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyConsumerA", List.of(
								b -> {
									b.consumerASawFree = !b.retired && !b.processing;
									b.consumerAGen = b.generation;
									return "checkFreeA=" + b.consumerASawFree + ",gen=" + b.consumerAGen;
								},
								b -> {
									if (b.consumerASawFree) {
										if (b.generation != b.consumerAGen) {
											b.staleGenerationOverwrite = true;
										}
										b.generation++;
										b.processing = true;
										b.activeConsumers++;
										if (b.activeConsumers > 1) {
											b.doubleConsumerDetected = true;
										}
									}
									return "enterA active=" + b.activeConsumers;
								},
								b -> {
									if (b.consumerASawFree) {
										b.activeConsumers--;
										b.processing = false;
									}
									return "exitA";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyConsumerB", List.of(
								b -> {
									b.consumerBSawFree = !b.retired && !b.processing;
									return "checkFreeB=" + b.consumerBSawFree;
								},
								b -> {
									if (b.consumerBSawFree) {
										b.generation++;
										b.processing = true;
										b.activeConsumers++;
										if (b.activeConsumers > 1) {
											b.doubleConsumerDetected = true;
										}
									}
									return "enterB active=" + b.activeConsumers;
								},
								b -> {
									if (b.consumerBSawFree) {
										b.activeConsumers--;
										b.processing = false;
									}
									return "exitB";
								}
						))
				),
				RacyBrokenMailbox::checkInvariants);

		String diag = raw.diagnosticSummary() == null ? "" : raw.diagnosticSummary();
		boolean expectedRace = diag.contains("DOUBLE_CONSUMER_VIOLATION")
				|| diag.contains("ORPHAN_TASK_AFTER_RETIRE")
				|| diag.contains("STALE_GENERATION_OVERWRITE");
		boolean caught = !raw.passed() && expectedRace && !raw.counterexampleTrace().isBlank();
		return new ConcurrencyModelCheckHarness.CheckReport(
				"ActorMailbox(RacyNegative)",
				raw.engineMode(),
				caught,
				raw.failingSeed(),
				raw.schedulesExplored(),
				caught ? "Caught intentional ActorMailbox race (" + diag + ") at seed=" + raw.failingSeed()
						: "Unexpected negative result: passed=" + raw.passed() + ", diag=" + diag,
				raw.counterexampleTrace());
	}
}
