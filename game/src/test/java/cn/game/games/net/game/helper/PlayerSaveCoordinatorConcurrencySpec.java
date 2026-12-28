package cn.game.games.net.game.helper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.dst.concurrency.ConcurrencyModelCheckHarness;
import cn.game.games.core.guard.mutation.InJvmMutationEngine;
import cn.game.games.core.guard.mutation.MutationGateConfig;
import cn.game.games.core.guard.mutation.MutationGateReport;
import cn.game.games.core.guard.mutation.MutationOperator;
import cn.game.games.core.guard.mutation.VerificationProbe;
import cn.game.games.net.game.module.player.PlayerModule;
import cn.game.games.net.game.module.recharge.PayItem;
import cn.game.games.net.game.module.recharge.PayType;
import io.vertx.core.Future;
import io.vertx.core.Promise;

/**
 * {@link PlayerSaveCoordinator} 同包共享内存并发模型检查规约（零生产 API 扩容、零反射）。
 * 位于 {@code cn.game.games.net.game.helper} 包内直接访问 8 参包私有构造重载、{@code Writer}、
 * {@code Timer}、{@code WriteResult} 与 {@code Outcome}，通过「有界种子确定性微步交错」与「真实 4 线程同步屏障」双轨验证：
 * <ol>
 *   <li>结果不明 {@code UNKNOWN} 一旦确立则不可被并发/后继保存覆盖，且后续 {@code submit} 必以 {@code UNKNOWN_BLOCKED} 失败、{@code beginMutation} 必抛 {@code WRITE_PROTECTED}（{@code INV-05}）；</li>
 *   <li>确证未写入 {@code NOT_WRITTEN} 绝不误置 {@code UNKNOWN} 且允许后续提交恢复；</li>
 *   <li>活动 {@code Mutation}、在途写入或未确认脏状态存在期间，{@code release} 绝不能提前释放通道；</li>
 *   <li>提交代次与已确认代次严格单调递增，且单玩家写通道按 FIFO 串行落盘、绝不并发同时执行两笔写入。</li>
 * </ol>
 * 同时提供独立 TOCTOU 反例模型校准模型检查器的缺陷检出能力。
 */
public final class PlayerSaveCoordinatorConcurrencySpec {

	private static final Logger log = LoggerFactory.getLogger(PlayerSaveCoordinatorConcurrencySpec.class);

	private PlayerSaveCoordinatorConcurrencySpec() {
	}

	/** 生产真实 {@link PlayerSaveCoordinator} 确定性交错测试上下文 */
	private static final class ProductionSaveContext {
		/** 被测玩家 ID（真实非沙盒号段） */
		private static final long PLAYER_ID = 50_001L;
		/** 权威玩家对象身份 */
		private final Object owner = new Object();
		/** 挂起的当前在途写入结果 Promise 与对应写入顺序号 */
		private final AtomicReference<Promise<PlayerSaveCoordinator.WriteResult>> inFlightPromise = new AtomicReference<>();
		/** 同刻并发进入 Writer#write 的写入数量（不变量：恒 <= 1） */
		private final AtomicLong concurrentWriters = new AtomicLong(0L);
		/** 按提交先后记录的已入队标签列表（用于验证 FIFO 落盘顺序） */
		private final List<String> submittedWriteOrder = Collections.synchronizedList(new ArrayList<>());
		/** 实际进入 Writer#write 的标签列表（必须为 submittedWriteOrder 前缀） */
		private final List<String> executedWriteOrder = Collections.synchronizedList(new ArrayList<>());
		/** 已观测到的最大提交代次 */
		private final AtomicLong maxSubmittedGen = new AtomicLong(0L);
		/** 已观测到的最大确认代次 */
		private final AtomicLong maxConfirmedGen = new AtomicLong(0L);
		/** 是否已正式确立 UNKNOWN 状态 */
		private final AtomicBoolean unknownObserved = new AtomicBoolean(false);
		/** 锁存违背原因 */
		private volatile String violation;
		/** 线程 0 持有的活动 Mutation */
		private PlayerSaveCoordinator.Mutation activeMutation;

		/** 使用可控挂起 Writer 与 Runnable::run 通知器的真实生产 PlayerSaveCoordinator */
		private final PlayerSaveCoordinator coordinator = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> {
					long active = concurrentWriters.incrementAndGet();
					if (active > 1L) {
						recordViolation("CONCURRENT_WRITER_VIOLATION active=" + active);
					}
					executedWriteOrder.add(data.getName());
					Promise<PlayerSaveCoordinator.WriteResult> p = Promise.promise();
					if (!inFlightPromise.compareAndSet(null, p)) {
						recordViolation("DOUBLE_INFLIGHT_WRITE_DETECTED");
					}
					p.future().onComplete(ar -> {
						inFlightPromise.compareAndSet(p, null);
						concurrentWriters.decrementAndGet();
					});
					return p.future();
				},
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);

		private ProductionSaveContext() {
			this.coordinator.register(PLAYER_ID, owner, () -> {
			});
		}

		private void recordViolation(String reason) {
			if (this.violation == null) {
				this.violation = reason;
			}
		}

		private void recordSubmissionOrder(String tag, PlayerSaveCoordinator.Submission sub) {
			long prev = maxSubmittedGen.getAndAccumulate(sub.generation(), Math::max);
			if (sub.generation() <= prev) {
				recordViolation("GENERATION_NOT_STRICTLY_INCREASING " + sub.generation() + "<=" + prev);
			}
			// 仅对未被同步拒绝的已受理写入记入 FIFO 预期队列
			if (!sub.result().failed()) {
				submittedWriteOrder.add(tag);
			}
			sub.result().onSuccess(receipt -> {
				long prevConfirmed = maxConfirmedGen.getAndAccumulate(receipt.generation(), Math::max);
				if (receipt.generation() < prevConfirmed) {
					recordViolation("CONFIRMED_GEN_REGRESSION " + receipt.generation() + "<" + prevConfirmed);
				}
			});
		}

		private void verifyFifoOrder() {
			int executedSize = executedWriteOrder.size();
			if (executedSize > submittedWriteOrder.size()) {
				recordViolation("EXECUTED_EXCEEDS_SUBMITTED " + executedSize + ">" + submittedWriteOrder.size());
				return;
			}
			for (int i = 0; i < executedSize; i++) {
				if (!executedWriteOrder.get(i).equals(submittedWriteOrder.get(i))) {
					recordViolation("FIFO_ORDER_BROKEN at=" + i + " expected=" + submittedWriteOrder.get(i)
							+ " actual=" + executedWriteOrder.get(i));
					return;
				}
			}
		}

		private PlayerData newSnapshot(String tag) {
			PlayerData pd = new PlayerData();
			pd.setPlayerId(PLAYER_ID);
			pd.setName(tag);
			return pd;
		}
	}

	/** 独立 TOCTOU 反例模型：无原子临界区保护 UNKNOWN 隔离与活动 Mutation 释放 */
	private static final class RacyBrokenSaveCoordinator {
		/** 缺陷实现：非原子 UNKNOWN 标记 */
		private boolean unknown = false;
		/** 缺陷实现：非原子活动修改计数 */
		private int activeMutations = 0;
		/** 缺陷实现：非原子已释放标记 */
		private boolean released = false;
		/** 是否观测到 UNKNOWN 被非法覆写提交 */
		private boolean unknownBypassed = false;
		/** 是否观测到在活动 Mutation 期间被提前释放 */
		private boolean releasedDuringMutation = false;
		/** 线程 0 局部快照 */
		private boolean t0SawNotUnknown;
		/** 线程 2 局部快照 */
		private boolean t2SawZeroMutations;

		private String checkInvariants() {
			if (unknownBypassed) {
				return "UNKNOWN_BYPASSED_CONCURRENT_COMMIT";
			}
			if (releasedDuringMutation || (released && activeMutations > 0)) {
				return "PREMATURE_RELEASE_DURING_ACTIVE_MUTATION activeMutations=" + activeMutations;
			}
			return null;
		}
	}

	/**
	 * 运行生产真实 {@link PlayerSaveCoordinator} 的双轨并发检查（确定性微步交错 400 调度 + 真实 4 线程同步屏障 200 轮）。
	 *
	 * @return 综合模型检查报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyProductionPositive() {
		log.info("开始执行 PlayerSaveCoordinator 生产实现共享内存并发模型检查（引擎={}）",
				ConcurrencyModelCheckHarness.activeEngineMode());

		// 先专项验证 NOT_WRITTEN 不误置 UNKNOWN 且可恢复 COMMITTED，以及 durablePayment finish 内联冻结与过期回调防误冻
		ConcurrencyModelCheckHarness.CheckReport notWrittenReport = verifyNotWrittenRecoverability();
		if (!notWrittenReport.passed()) {
			return notWrittenReport;
		}
		ConcurrencyModelCheckHarness.CheckReport durableReport = verifyDurablePaymentFinishFreeze();
		if (!durableReport.passed()) {
			return durableReport;
		}

		ConcurrencyModelCheckHarness.CheckReport interleavingReport = ConcurrencyModelCheckHarness.exploreDeterministicInterleavings(
				"PlayerSaveCoordinator(Production-Interleaving)",
				30_000L,
				400,
				ProductionSaveContext::new,
				ctx -> List.of(
						new ConcurrencyModelCheckHarness.ThreadProgram<>("MutationActor", List.of(
								c -> {
									boolean wasUnknown = c.unknownObserved.get();
									try {
										c.activeMutation = c.coordinator.beginMutation(ProductionSaveContext.PLAYER_ID, c.owner);
									} catch (PlayerSaveCoordinator.SaveFailure sf) {
										log.warn("并发交错 beginMutation 命中通道保护 code={}", sf.code, sf);
										boolean validProtected = "PLAYER_NOT_REGISTERED".equals(sf.code)
												|| ("WRITE_PROTECTED".equals(sf.code) && wasUnknown);
										if (!validProtected) {
											c.recordViolation("UNEXPECTED_BEGIN_MUTATION_ERROR code=" + sf.code);
										}
										return "beginMutationRejected=" + sf.code;
									}
									if (wasUnknown) {
										// UNKNOWN 确立后 beginMutation 必须抛 WRITE_PROTECTED，绝不允许静默放行
										c.recordViolation("BEGIN_MUTATION_BYPASSED_UNKNOWN");
									}
									if (c.coordinator.release(ProductionSaveContext.PLAYER_ID, c.owner, () -> true)) {
										c.recordViolation("RELEASE_ALLOWED_DURING_ACTIVE_MUTATION");
									}
									return "beginMutation";
								},
								c -> {
									if (c.activeMutation != null) {
										c.activeMutation.close();
										c.activeMutation = null;
									}
									return "closeMutation";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("Submitter-Unknown", List.of(
								c -> {
									boolean wasUnknown = c.unknownObserved.get();
									PlayerSaveCoordinator.Capture cap;
									try {
										cap = c.coordinator.preparing(c.owner, ProductionSaveContext.PLAYER_ID);
									} catch (PlayerSaveCoordinator.SaveFailure sf) {
										log.warn("并发交错 sub-1 preparing 命中通道状态 code={}", sf.code, sf);
										if (!"PLAYER_NOT_REGISTERED".equals(sf.code)) {
											c.recordViolation("UNEXPECTED_PREPARING_ERROR_SUB1 code=" + sf.code);
										}
										return "preparing1Rejected=" + sf.code;
									}
									PlayerSaveCoordinator.Submission sub = c.coordinator.submit(c.owner, c.newSnapshot("sub-1"), true, cap);
									c.recordSubmissionOrder("sub-1", sub);
									if (wasUnknown) {
										assertUnknownBlockedFailure(c, sub, "sub-1");
									}
									return "submit1 gen=" + sub.generation();
								},
								c -> {
									Promise<PlayerSaveCoordinator.WriteResult> p = c.inFlightPromise.get();
									if (p != null) {
										boolean completed = p.tryComplete(new PlayerSaveCoordinator.WriteResult(
												PlayerSaveCoordinator.Outcome.UNKNOWN, new RuntimeException("sim-unknown")));
										if (completed) {
											c.unknownObserved.set(true);
											return "completeInFlight=UNKNOWN";
										}
										return "inFlightAlreadyCompleted";
									}
									return "noInFlightForUnknown";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("Submitter-CommitOrNotWritten", List.of(
								c -> {
									boolean wasUnknown = c.unknownObserved.get();
									PlayerSaveCoordinator.Capture cap;
									try {
										cap = c.coordinator.preparing(c.owner, ProductionSaveContext.PLAYER_ID);
									} catch (PlayerSaveCoordinator.SaveFailure sf) {
										log.warn("并发交错 sub-2 preparing 命中通道状态 code={}", sf.code, sf);
										if (!"PLAYER_NOT_REGISTERED".equals(sf.code)) {
											c.recordViolation("UNEXPECTED_PREPARING_ERROR_SUB2 code=" + sf.code);
										}
										return "preparing2Rejected=" + sf.code;
									}
									PlayerSaveCoordinator.Submission sub = c.coordinator.submit(c.owner, c.newSnapshot("sub-2"), false, cap);
									c.recordSubmissionOrder("sub-2", sub);
									if (wasUnknown) {
										assertUnknownBlockedFailure(c, sub, "sub-2");
									}
									return "submit2 gen=" + sub.generation();
								},
								c -> {
									Promise<PlayerSaveCoordinator.WriteResult> p = c.inFlightPromise.get();
									if (p != null) {
										// 在尚未进入 UNKNOWN 时交替验证 NOT_WRITTEN 与 COMMITTED 终态
										boolean doNotWritten = c.executedWriteOrder.size() == 1 && !c.unknownObserved.get();
										if (doNotWritten) {
											p.tryComplete(new PlayerSaveCoordinator.WriteResult(
													PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("sim-not-written")));
											return "completeInFlight=NOT_WRITTEN";
										}
										p.tryComplete(new PlayerSaveCoordinator.WriteResult(
												PlayerSaveCoordinator.Outcome.COMMITTED, null));
										return "completeInFlight=COMMITTED";
									}
									return "noInFlightForCommit";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("ReleaseAndProbe", List.of(
								c -> {
									boolean rel = c.coordinator.release(ProductionSaveContext.PLAYER_ID, c.owner, () -> true);
									if (rel && (c.activeMutation != null || c.inFlightPromise.get() != null || c.unknownObserved.get())) {
										c.recordViolation("PREMATURE_RELEASE_SUCCEEDED");
									}
									return "release1=" + rel;
								},
								c -> {
									PlayerSaveCoordinator.Status st = c.coordinator.status(ProductionSaveContext.PLAYER_ID);
									String state = st == null ? "NOT_TRACKED" : st.state();
									if (c.unknownObserved.get() && !"UNKNOWN".equals(state)) {
										c.recordViolation("UNKNOWN_REVERTED_TO_" + state);
									}
									return "status=" + state;
								}
						))
				),
				ctx -> {
					ctx.verifyFifoOrder();
					if (ctx.violation != null) {
						return ctx.violation;
					}
					if (ctx.concurrentWriters.get() > 1L) {
						return "CONCURRENT_WRITERS_EXCEEDED=" + ctx.concurrentWriters.get();
					}
					if (ctx.unknownObserved.get()) {
						PlayerSaveCoordinator.Status st = ctx.coordinator.status(ProductionSaveContext.PLAYER_ID);
						String state = st == null ? "NOT_TRACKED" : st.state();
						if (!"UNKNOWN".equals(state)) {
							return "EXPECTED_UNKNOWN_STATE_AFTER_UNKNOWN_OUTCOME actual=" + state;
						}
					}
					return null;
				});
		if (!interleavingReport.passed()) {
			return interleavingReport;
		}

		// 第二轨：真实 4 平台线程同步屏障并发验证生产 PlayerSaveCoordinator（全程走 preparing -> submit(capture) 契约）
		AtomicInteger mtUnknownRounds = new AtomicInteger(0);
		ConcurrencyModelCheckHarness.CheckReport mtReport = ConcurrencyModelCheckHarness.runRealMultithreadBarrierCheck(
				"PlayerSaveCoordinator(Production-RealMT)",
				200,
				4,
				round -> {
					long pid = 60_000L + round;
					Object owner = new Object();
					AtomicLong activeWriters = new AtomicLong(0L);
					AtomicBoolean writerViolation = new AtomicBoolean(false);
					AtomicBoolean unknownEstablished = new AtomicBoolean(false);
					AtomicLong maxConfirmed = new AtomicLong(0L);
					PlayerSaveCoordinator coord = new PlayerSaveCoordinator(
							16,
							30_000L,
							(data, insert) -> {
								if (activeWriters.incrementAndGet() > 1L) {
									writerViolation.set(true);
								}
								try {
									if ("UNKNOWN".equals(data.getName())) {
										return Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
												PlayerSaveCoordinator.Outcome.UNKNOWN, new RuntimeException("mt-unknown")));
									}
									if ("NOT_WRITTEN".equals(data.getName())) {
										return Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
												PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("mt-not-written")));
									}
									return Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
											PlayerSaveCoordinator.Outcome.COMMITTED, null));
								} finally {
									activeWriters.decrementAndGet();
								}
							},
							(action, delayMillis) -> () -> {
							},
							() -> 10_000L,
							PlayerSaveCoordinator.RiskPolicy.defaults(),
							sample -> {
							},
							Runnable::run);
					coord.register(pid, owner, () -> {
					});
					// 起跑前标记一次脏变更，确保本轮必然经历真实保存与并发释放竞争
					try (PlayerSaveCoordinator.Mutation initDirty = coord.beginMutation(pid, owner)) {
						// 标记初始脏态后立即退出作用域
					}

					List<Callable<String>> workers = new ArrayList<>();
					workers.add(() -> {
						for (int k = 0; k < 6; k++) {
							boolean wasUnknown = unknownEstablished.get();
							try (PlayerSaveCoordinator.Mutation m = coord.beginMutation(pid, owner)) {
								if (wasUnknown) {
									return "MT_BEGIN_MUTATION_BYPASSED_UNKNOWN";
								}
								if (coord.release(pid, owner, () -> true)) {
									return "MT_RELEASE_DURING_MUTATION";
								}
							} catch (PlayerSaveCoordinator.SaveFailure sf) {
								log.warn("多线程并发 beginMutation 命中通道保护 pid={} code={}", pid, sf.code, sf);
								if (!"PLAYER_NOT_REGISTERED".equals(sf.code) && !"WRITE_PROTECTED".equals(sf.code)) {
									return "MT_UNEXPECTED_MUTATION_ERROR:" + sf.code;
								}
							}
						}
						return null;
					});
					workers.add(() -> {
						for (int k = 0; k < 6; k++) {
							PlayerData pd = new PlayerData();
							pd.setPlayerId(pid);
							pd.setName(k == 2 ? "NOT_WRITTEN" : "COMMIT");
							PlayerSaveCoordinator.Capture cap;
							try {
								cap = coord.preparing(owner, pid);
							} catch (PlayerSaveCoordinator.SaveFailure sf) {
								log.warn("多线程并发 worker2 preparing 命中通道保护 pid={} code={}", pid, sf.code, sf);
								if (!"PLAYER_NOT_REGISTERED".equals(sf.code)) {
									return "MT_WORKER2_UNEXPECTED_PREPARING_ERROR:" + sf.code;
								}
								return null;
							}
							PlayerSaveCoordinator.Submission sub = coord.submit(owner, pd, false, cap);
							if (sub.result().succeeded()) {
								PlayerSaveCoordinator.Receipt receipt = sub.result().result();
								long prev = maxConfirmed.getAndAccumulate(receipt.generation(), Math::max);
								if (receipt.generation() < prev) {
									return "MT_CONFIRMED_GEN_REGRESSION";
								}
							}
						}
						return null;
					});
					workers.add(() -> {
						PlayerData pd = new PlayerData();
						pd.setPlayerId(pid);
						pd.setName("UNKNOWN");
						PlayerSaveCoordinator.Capture cap;
						try {
							cap = coord.preparing(owner, pid);
						} catch (PlayerSaveCoordinator.SaveFailure sf) {
							log.warn("多线程并发 UNKNOWN preparing 命中通道已释放 pid={} code={}", pid, sf.code, sf);
							if (!"PLAYER_NOT_REGISTERED".equals(sf.code)) {
								return "MT_UNKNOWN_UNEXPECTED_PREPARING_ERROR:" + sf.code;
							}
							return null;
						}
						PlayerSaveCoordinator.Submission unknownSub = coord.submit(owner, pd, false, cap);
						// 有界阻塞等待 UNKNOWN 提交在临界区完成，确保本轮必然进入 UNKNOWN 校验
						try {
							unknownSub.result().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
							return "MT_UNKNOWN_UNEXPECTEDLY_SUCCEEDED";
						} catch (java.util.concurrent.ExecutionException expectedFail) {
							log.warn("多线程 UNKNOWN 提交按预期失败返回 pid={}", pid, expectedFail);
							Throwable root = expectedFail.getCause();
							if (!(root instanceof PlayerSaveCoordinator.SaveFailure sf) || !"UNKNOWN".equals(sf.code)) {
								return "MT_UNKNOWN_WRONG_FAILURE:" + root;
							}
						}
						unknownEstablished.set(true);
						mtUnknownRounds.incrementAndGet();

						// 确立 UNKNOWN 后：后续 preparing -> submit 必须精确报 UNKNOWN_BLOCKED、release 必须为 false、beginMutation 必抛 WRITE_PROTECTED
						PlayerData after = new PlayerData();
						after.setPlayerId(pid);
						after.setName("COMMIT");
						PlayerSaveCoordinator.Capture afterCap = coord.preparing(owner, pid);
						PlayerSaveCoordinator.Submission blocked = coord.submit(owner, after, false, afterCap);
						if (!blocked.result().failed()
								|| !(blocked.result().cause() instanceof PlayerSaveCoordinator.SaveFailure bsf)
								|| !"UNKNOWN_BLOCKED".equals(bsf.code)) {
							return "MT_COMMIT_NOT_UNKNOWN_BLOCKED cause=" + blocked.result().cause();
						}
						if (coord.release(pid, owner, () -> true)) {
							return "MT_RELEASE_BYPASSED_UNKNOWN";
						}
						try (PlayerSaveCoordinator.Mutation ignored = coord.beginMutation(pid, owner)) {
							return "MT_MUTATION_NOT_WRITE_PROTECTED_AFTER_UNKNOWN";
						} catch (PlayerSaveCoordinator.SaveFailure expectedProtected) {
							log.warn("多线程 UNKNOWN 后 beginMutation 按预期触发写保护 pid={} code={}", pid, expectedProtected.code, expectedProtected);
							if (!"WRITE_PROTECTED".equals(expectedProtected.code)) {
								return "MT_WRONG_MUTATION_CODE_AFTER_UNKNOWN:" + expectedProtected.code;
							}
						}
						return null;
					});
					workers.add(() -> {
						for (int k = 0; k < 8; k++) {
							coord.status(pid);
							coord.release(pid, owner, () -> true);
						}
						return null;
					});

					return new ConcurrencyModelCheckHarness.ConcurrentRound(workers, () -> {
						if (writerViolation.get()) {
							return "MT_CONCURRENT_WRITER_VIOLATION";
						}
						if (unknownEstablished.get()) {
							PlayerSaveCoordinator.Status st = coord.status(pid);
							String state = st == null ? "NOT_TRACKED" : st.state();
							if (!"UNKNOWN".equals(state)) {
								return "MT_FINAL_STATE_NOT_UNKNOWN actual=" + state;
							}
						}
						return null;
					});
				});
		if (!mtReport.passed()) {
			return mtReport;
		}
		if (mtUnknownRounds.get() <= 0) {
			return new ConcurrencyModelCheckHarness.CheckReport(
					"PlayerSaveCoordinator(Production-RealMT)",
					mtReport.engineMode(),
					false,
					-1L,
					mtReport.schedulesExplored(),
					"MT_UNKNOWN_NEVER_ESTABLISHED across 200 rounds",
					"");
		}

		// 第三轨：JDK 25 虚拟线程屏障 + Wing-Gong 线性一致性历史检验（120 轮，交替覆盖 UNKNOWN / COMMITTED / NOT_WRITTEN）
		ConcurrencyModelCheckHarness.CheckReport vtReport = verifyVirtualThreadLinearizability(120);
		if (!vtReport.passed()) {
			return vtReport;
		}
		int totalExplored = interleavingReport.schedulesExplored()
				+ mtReport.schedulesExplored()
				+ vtReport.schedulesExplored();
		return new ConcurrencyModelCheckHarness.CheckReport(
				"PlayerSaveCoordinator(Production-3Track)",
				vtReport.engineMode(),
				true,
				-1L,
				totalExplored,
				"PlayerSaveCoordinator 3-track passed: interleaving=" + interleavingReport.schedulesExplored()
						+ ", mt=" + mtReport.schedulesExplored()
						+ ", vt=" + vtReport.schedulesExplored()
						+ ", total=" + totalExplored,
				"");
	}

	/** 顺序线性一致性参考状态 */
	private record SaveSeqState(boolean registered, boolean dirty, boolean unknown) {
	}

	private static String awaitSubmitOutcomeCode(PlayerSaveCoordinator.Submission sub, long pid) throws Exception {
		try {
			sub.result().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			return "COMMITTED";
		} catch (java.util.concurrent.ExecutionException ex) {
			log.warn("虚拟线程线性一致性 submit 按预期失败返回 pid={}", pid, ex);
			Throwable cause = ex.getCause();
			return cause instanceof PlayerSaveCoordinator.SaveFailure sf ? sf.code : cause.getClass().getSimpleName();
		}
	}

	/**
	 * 在 JDK 25 虚拟线程上并发执行生产 {@link PlayerSaveCoordinator} 关键状态转移并运行 Wing-Gong 线性一致性历史检验，
	 * 按轮次交替覆盖 {@code UNKNOWN}（写保护封锁）、{@code COMMITTED}（确认清脏可释放）与 {@code NOT_WRITTEN}（可重试恢复）三类终态。
	 *
	 * @param rounds 并发轮次数
	 * @return 线性一致性校验报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyVirtualThreadLinearizability(int rounds) {
		return ConcurrencyModelCheckHarness.runVirtualThreadBarrierCheck(
				"PlayerSaveCoordinator(Production-VirtualThread-Linearizability)",
				rounds,
				round -> {
					long pid = 70_000L + round;
					int mode = round % 3;
					Object owner = new Object();
					PlayerSaveCoordinator coord = new PlayerSaveCoordinator(
							16,
							30_000L,
							(data, insert) -> switch (data.getName()) {
								case "COMMITTED" -> Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
										PlayerSaveCoordinator.Outcome.COMMITTED, null));
								case "NOT_WRITTEN" -> Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
										PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("vt-not-written")));
								default -> Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
										PlayerSaveCoordinator.Outcome.UNKNOWN, new RuntimeException("vt-unknown")));
							},
							(action, delayMillis) -> () -> {
							},
							() -> 10_000L,
							PlayerSaveCoordinator.RiskPolicy.defaults(),
							sample -> {
							},
							Runnable::run);
					coord.register(pid, owner, () -> {
					});
					ConcurrencyModelCheckHarness.LinearizabilityHistory history =
							new ConcurrencyModelCheckHarness.LinearizabilityHistory();
					List<Callable<String>> workers = new ArrayList<>();

					for (int m = 0; m < 2; m++) {
						workers.add(() -> {
							long inv = history.markInvoke();
							String res;
							try (PlayerSaveCoordinator.Mutation ignored = coord.beginMutation(pid, owner)) {
								// 主动让出执行权，使活动 Mutation 与并发 RELEASE / SUBMIT 产生真实重叠窗口
								Thread.yield();
								res = "OK";
							} catch (PlayerSaveCoordinator.SaveFailure sf) {
								log.warn("虚拟线程线性一致性 beginMutation 命中保护 pid={} code={}", pid, sf.code, sf);
								res = sf.code;
							}
							history.recordReturn("BEGIN_MUTATION", inv, res);
							return null;
						});
					}
					workers.add(() -> {
						long inv = history.markInvoke();
						boolean released = coord.release(pid, owner, () -> true);
						history.recordReturn("RELEASE", inv, released ? "RELEASED" : "KEPT");
						return null;
					});
					workers.add(() -> {
						PlayerData pd = new PlayerData();
						pd.setPlayerId(pid);
						String firstOutcome = mode == 0 ? "UNKNOWN" : (mode == 1 ? "COMMITTED" : "NOT_WRITTEN");
						String firstOpName = "SUBMIT_" + firstOutcome;
						pd.setName(firstOutcome);
						long inv1 = history.markInvoke();
						String res1;
						try {
							// 走真实生产 preparing -> submit(capture) 契约，避免已释放通道被无 capture submit 静默复活
							PlayerSaveCoordinator.Capture cap = coord.preparing(owner, pid);
							PlayerSaveCoordinator.Submission sub1 = coord.submit(owner, pd, false, cap);
							res1 = awaitSubmitOutcomeCode(sub1, pid);
						} catch (PlayerSaveCoordinator.SaveFailure sf) {
							log.warn("虚拟线程线性一致性 preparing 命中保护 pid={} code={}", pid, sf.code, sf);
							res1 = sf.code;
						}
						history.recordReturn(firstOpName, inv1, res1);

						if (mode == 0 && "UNKNOWN".equals(res1)) {
							// 确立 UNKNOWN 后再次走 preparing -> submit(capture)，验证严格线性返回 UNKNOWN_BLOCKED
							PlayerData pd2 = new PlayerData();
							pd2.setPlayerId(pid);
							pd2.setName("UNKNOWN");
							long inv2 = history.markInvoke();
							String res2;
							try {
								PlayerSaveCoordinator.Capture cap2 = coord.preparing(owner, pid);
								PlayerSaveCoordinator.Submission sub2 = coord.submit(owner, pd2, false, cap2);
								res2 = awaitSubmitOutcomeCode(sub2, pid);
							} catch (PlayerSaveCoordinator.SaveFailure sf) {
								log.warn("虚拟线程线性一致性 UNKNOWN 二次 preparing 命中保护 pid={} code={}", pid, sf.code, sf);
								res2 = sf.code;
							}
							history.recordReturn("SUBMIT_UNKNOWN", inv2, res2);
						} else if (mode == 2 && "NOT_WRITTEN".equals(res1)) {
							// NOT_WRITTEN 不锁定通道，立即重试 COMMITTED 验证线性可恢复
							PlayerData pd2 = new PlayerData();
							pd2.setPlayerId(pid);
							pd2.setName("COMMITTED");
							long inv2 = history.markInvoke();
							String res2;
							try {
								PlayerSaveCoordinator.Capture cap2 = coord.preparing(owner, pid);
								PlayerSaveCoordinator.Submission sub2 = coord.submit(owner, pd2, false, cap2);
								res2 = awaitSubmitOutcomeCode(sub2, pid);
							} catch (PlayerSaveCoordinator.SaveFailure sf) {
								log.warn("虚拟线程线性一致性 NOT_WRITTEN 重试 preparing 命中保护 pid={} code={}", pid, sf.code, sf);
								res2 = sf.code;
							}
							history.recordReturn("SUBMIT_COMMITTED", inv2, res2);
						}
						return null;
					});

					return new ConcurrencyModelCheckHarness.ConcurrentRound(workers, () -> ConcurrencyModelCheckHarness.verifyLinearizability(
							history.snapshot(),
							new SaveSeqState(true, false, false),
							(state, ev) -> switch (ev.opName()) {
								case "BEGIN_MUTATION" -> {
									if (!state.registered()) {
										yield "PLAYER_NOT_REGISTERED".equals(ev.result()) ? state : null;
									}
									if (state.unknown()) {
										yield "WRITE_PROTECTED".equals(ev.result()) ? state : null;
									}
									yield "OK".equals(ev.result()) ? new SaveSeqState(true, true, false) : null;
								}
								case "RELEASE" -> {
									boolean canRelease = state.registered() && !state.dirty() && !state.unknown();
									if (canRelease) {
										yield "RELEASED".equals(ev.result()) ? new SaveSeqState(false, false, false) : null;
									}
									yield "KEPT".equals(ev.result()) ? state : null;
								}
								case "SUBMIT_UNKNOWN" -> {
									if (!state.registered()) {
										yield "PLAYER_NOT_REGISTERED".equals(ev.result()) ? state : null;
									}
									if (state.unknown()) {
										yield "UNKNOWN_BLOCKED".equals(ev.result()) ? state : null;
									}
									yield "UNKNOWN".equals(ev.result()) ? new SaveSeqState(true, true, true) : null;
								}
								case "SUBMIT_COMMITTED" -> {
									if (!state.registered()) {
										yield "PLAYER_NOT_REGISTERED".equals(ev.result()) ? state : null;
									}
									if (state.unknown()) {
										yield "UNKNOWN_BLOCKED".equals(ev.result()) ? state : null;
									}
									yield "COMMITTED".equals(ev.result()) ? new SaveSeqState(true, false, false) : null;
								}
								case "SUBMIT_NOT_WRITTEN" -> {
									if (!state.registered()) {
										yield "PLAYER_NOT_REGISTERED".equals(ev.result()) ? state : null;
									}
									if (state.unknown()) {
										yield "UNKNOWN_BLOCKED".equals(ev.result()) ? state : null;
									}
									yield "NOT_WRITTEN".equals(ev.result()) ? new SaveSeqState(true, true, false) : null;
								}
								default -> null;
							},
							ConcurrencyModelCheckHarness.DEFAULT_MAX_LINEARIZATION_NODES));
				});
	}

	/**
	 * 复用第二阶段 JDK 25 {@link InJvmMutationEngine} 对真实生产类 {@link PlayerSaveCoordinator} 实施双批内存字节码热变异负例校准：
	 * <ul>
	 *   <li>批次一（核心并发与通道门禁）：覆盖 {@code beginMutation}/{@code preparing}/{@code release}/{@code submit}；</li>
	 *   <li>批次二（终态结算与支付冻结）：覆盖 {@code finish}/{@code freezePayment}（含 {@code durablePayment} 内联冻结与过期回调防误冻）。</li>
	 * </ul>
	 *
	 * @return 生产字节码变异校准报告（两批均达标且原版字节码 100% 恢复方为通过）
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyProductionBytecodeMutationCalibration() {
		log.info("开始执行 PlayerSaveCoordinator 生产类真实字节码热变异负例校准...");
		VerificationProbe coreProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "PlayerSaveCoordinator-CoreMutationProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					ConcurrencyModelCheckHarness.CheckReport notWritten = verifyNotWrittenRecoverability();
					if (!notWritten.passed()) {
						return ProbeExecutionResult.failure(1, notWritten.targetName(), new AssertionError(notWritten.diagnosticSummary()));
					}
					ConcurrencyModelCheckHarness.CheckReport guards = verifyCoreBoundaryGuards();
					if (!guards.passed()) {
						return ProbeExecutionResult.failure(2, guards.targetName(), new AssertionError(guards.diagnosticSummary()));
					}
					ConcurrencyModelCheckHarness.CheckReport vt = verifyVirtualThreadLinearizability(25);
					if (!vt.passed()) {
						return ProbeExecutionResult.failure(3, vt.targetName(), new AssertionError(vt.diagnosticSummary() + " | " + vt.counterexampleTrace()));
					}
					return ProbeExecutionResult.success(3);
				} catch (LinkageError | OutOfMemoryError fatal) {
					log.error("PlayerSaveCoordinator 核心变异探针遇到 JVM 致命错误", fatal);
					throw fatal;
				} catch (Throwable killed) {
					log.warn("PlayerSaveCoordinator 核心变异探针捕获预期变异异常（计为 KILLED）", killed);
					return ProbeExecutionResult.failure(1, "PlayerSaveCoordinator-CoreMutantException", killed);
				}
			}
		};

		MutationGateConfig coreConfig = new MutationGateConfig(
				List.of(PlayerSaveCoordinator.class),
				coreProbe,
				Set.of("beginMutation", "preparing", "release", "submit"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS, MutationOperator.RETURN_VALUES),
				0.75,
				false,
				5_000L,
				16,
				true,
				0.25);
		MutationGateReport coreReport = InJvmMutationEngine.execute(coreConfig);
		boolean corePassed = coreReport.isGatePassed() && coreReport.getKilledCount() >= 1;
		if (!corePassed) {
			return new ConcurrencyModelCheckHarness.CheckReport(
					"PlayerSaveCoordinator(CoreBytecodeMutation)",
					ConcurrencyModelCheckHarness.activeEngineMode(),
					false,
					0L,
					coreReport.getTotalMutants(),
					"PlayerSaveCoordinator core mutation gate failed: killed=" + coreReport.getKilledCount()
							+ "/" + coreReport.getTotalMutants()
							+ ", reasons=" + coreReport.getFailureReasons(),
					coreReport.formatCleanRoomDiagnosticReport());
		}

		VerificationProbe finishFreezeProbe = new VerificationProbe() {
			@Override
			public String getProbeName() {
				return "PlayerSaveCoordinator-FinishAndFreezeMutationProbe";
			}

			@Override
			public ProbeExecutionResult execute() {
				try {
					ConcurrencyModelCheckHarness.CheckReport notWritten = verifyNotWrittenRecoverability();
					if (!notWritten.passed()) {
						return ProbeExecutionResult.failure(1, notWritten.targetName(), new AssertionError(notWritten.diagnosticSummary()));
					}
					ConcurrencyModelCheckHarness.CheckReport durable = verifyDurablePaymentFinishFreeze();
					if (!durable.passed()) {
						return ProbeExecutionResult.failure(2, durable.targetName(), new AssertionError(durable.diagnosticSummary() + " | " + durable.counterexampleTrace()));
					}
					return ProbeExecutionResult.success(2);
				} catch (LinkageError | OutOfMemoryError fatal) {
					log.error("PlayerSaveCoordinator finish/freezePayment 变异探针遇到 JVM 致命错误", fatal);
					throw fatal;
				} catch (Throwable killed) {
					log.warn("PlayerSaveCoordinator finish/freezePayment 变异探针捕获预期变异异常（计为 KILLED）", killed);
					return ProbeExecutionResult.failure(1, "PlayerSaveCoordinator-FinishFreezeMutantException", killed);
				}
			}
		};

		MutationGateConfig finishFreezeConfig = new MutationGateConfig(
				List.of(PlayerSaveCoordinator.class),
				finishFreezeProbe,
				Set.of("finish", "freezePayment"),
				Set.of(MutationOperator.NEGATE_CONDITIONALS, MutationOperator.RETURN_VALUES),
				0.75,
				false,
				5_000L,
				16,
				true,
				0.25);
		MutationGateReport finishReport = InJvmMutationEngine.execute(finishFreezeConfig);
		boolean caught = corePassed && finishReport.isGatePassed() && finishReport.getKilledCount() >= 1;
		String summary = "PlayerSaveCoordinator production bytecode mutation calibration: core="
				+ coreReport.getKilledCount() + "/" + coreReport.getTotalMutants()
				+ "(" + String.format(java.util.Locale.ROOT, "%.2f", coreReport.getMutationScore()) + ")"
				+ ", finishFreeze=" + finishReport.getKilledCount() + "/" + finishReport.getTotalMutants()
				+ "(" + String.format(java.util.Locale.ROOT, "%.2f", finishReport.getMutationScore()) + ")"
				+ ", restored=" + (coreReport.isBytecodeRestoredCleanly() && finishReport.isBytecodeRestoredCleanly());
		return new ConcurrencyModelCheckHarness.CheckReport(
				"PlayerSaveCoordinator(ProductionBytecodeMutation)",
				ConcurrencyModelCheckHarness.activeEngineMode(),
				caught,
				0L,
				coreReport.getTotalMutants() + finishReport.getTotalMutants(),
				summary,
				caught ? summary : finishReport.formatCleanRoomDiagnosticReport());
	}

	private static PlayerData captureDurablePaymentSnapshot(long pid, long orderId) {
		PlayerModule module = new PlayerModule();
		PayItem item = new PayItem();
		item.setOrderId(orderId);
		item.setRmb(6);
		item.setPayType(PayType.FirstCharge);
		item.setPayId(11);
		item.setSdkGoodsId(22);
		item.setSdkOrderId("sdk-" + orderId);
		item.setAddId(100);
		item.setAddCount(1);
		item.finish();
		item.setCompletionState("REWARDS_COMPLETED");
		item.prepareCompletionProof(pid);
		module.addPayItems(item);
		PaymentDedupStore.Claim claim = new PaymentDedupStore.Claim(
				new PaymentDedupStore(() -> null, "a".repeat(32)),
				PaymentDedupStore.intent(pid, item, "sdk-" + orderId),
				"tok-" + orderId);
		module.setDurablePayment(PaymentDedupStore.completed(claim, item));

		Player player = new Player() {
			private final PlayerData data = new PlayerData();
			{
				data.setPlayerId(pid);
				getModules().put(PlayerModule.class.getName(), module);
			}

			@Override
			public PlayerData getData() {
				return data;
			}

			@Override
			public long getPlayerId() {
				return data.getPlayerId();
			}
		};
		return PlayerDataSnapshot.capture(player);
	}

	/**
	 * 验证 {@link PlayerSaveCoordinator#finish} 内联 {@code durablePayment} 支付冻结分支（P1-3 / R4 P2-8）：
	 * <ol>
	 *   <li>携带 {@code durablePayment} 的在途保存返回 {@code NOT_WRITTEN} 时：冻结通道、将全部排队任务以 {@code PAYMENT_FROZEN} 失败化、
	 *       置空 {@code lane.active} 且绝不启动排队后继，并拒绝后续 {@code preparing}；</li>
	 *   <li>返回 {@code UNKNOWN} 时：进入 {@code UNKNOWN} 且同步冻结支付与失败化排队任务；</li>
	 *   <li>已超时并经 {@code reconcile} 恢复后启动新保存任务时，迟到/重复的旧 {@code durablePayment} {@code finish} 回调绝不误冻结新活跃通道。</li>
	 * </ol>
	 *
	 * @return 校验报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyDurablePaymentFinishFreeze() {
		// 场景 1：durablePayment 保存返回 NOT_WRITTEN -> 冻结通道 + 排队任务 PAYMENT_FROZEN + 不误启后继
		long pid1 = 55_601L;
		Object owner1 = new Object();
		Promise<PlayerSaveCoordinator.WriteResult> activeWrite1 = Promise.promise();
		AtomicInteger writerStarts1 = new AtomicInteger(0);
		AtomicInteger queuedCancelCalls1 = new AtomicInteger(0);
		PlayerSaveCoordinator coord1 = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> {
					writerStarts1.incrementAndGet();
					return activeWrite1.future();
				},
				(action, delayMillis) -> queuedCancelCalls1::incrementAndGet,
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		coord1.register(pid1, owner1, () -> {
		});
		PlayerData durableSnap1 = captureDurablePaymentSnapshot(pid1, 9001L);
		if (PlayerDataSnapshot.durablePayment(durableSnap1) == null) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Fixture snapshot must carry non-null durablePayment", "");
		}
		PlayerSaveCoordinator.Capture cap1 = coord1.preparing(owner1, pid1);
		PlayerSaveCoordinator.Submission sub1 = coord1.submit(owner1, durableSnap1, false, cap1);
		PlayerData queuedData1 = new PlayerData();
		queuedData1.setPlayerId(pid1);
		PlayerData queuedData2 = new PlayerData();
		queuedData2.setPlayerId(pid1);
		PlayerSaveCoordinator.Submission q1 = coord1.submit(owner1, queuedData1, false, coord1.preparing(owner1, pid1));
		PlayerSaveCoordinator.Submission q2 = coord1.submit(owner1, queuedData2, false, coord1.preparing(owner1, pid1));

		activeWrite1.tryComplete(new PlayerSaveCoordinator.WriteResult(
				PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("durable-not-written")));
		if (!sub1.result().failed()
				|| !(sub1.result().cause() instanceof PlayerSaveCoordinator.SaveFailure s1f)
				|| !"NOT_WRITTEN".equals(s1f.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"durablePayment NOT_WRITTEN primary job must fail with NOT_WRITTEN", String.valueOf(sub1.result().cause()));
		}
		if (!q1.result().failed() || !(q1.result().cause() instanceof PlayerSaveCoordinator.SaveFailure q1f)
				|| !"PAYMENT_FROZEN".equals(q1f.code)
				|| !q2.result().failed() || !(q2.result().cause() instanceof PlayerSaveCoordinator.SaveFailure q2f)
				|| !"PAYMENT_FROZEN".equals(q2f.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"durablePayment NOT_WRITTEN must fail all queued jobs with PAYMENT_FROZEN",
					"q1=" + q1.result().cause() + ",q2=" + q2.result().cause());
		}
		if (writerStarts1.get() != 1) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"lane.active must become null after durablePayment NOT_WRITTEN freeze and never start queued successor",
					"writerStarts=" + writerStarts1.get());
		}
		PlayerSaveCoordinator.Status st1 = coord1.status(pid1);
		if (st1 == null || !st1.writeProtected() || !"PAYMENT_FROZEN".equals(st1.failure())) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"lane must be writeProtected with failure=PAYMENT_FROZEN after durablePayment NOT_WRITTEN", String.valueOf(st1));
		}
		try {
			coord1.preparing(owner1, pid1);
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"preparing must throw PAYMENT_FROZEN after durablePayment finish freeze", "");
		} catch (PlayerSaveCoordinator.SaveFailure expected) {
			log.warn("durablePayment NOT_WRITTEN 冻结后 preparing 按预期拒绝 code={}", expected.code, expected);
			if (!"PAYMENT_FROZEN".equals(expected.code)) {
				return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
						ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
						"Expected PAYMENT_FROZEN from preparing, actual=" + expected.code, "");
			}
		}

		// 场景 2：durablePayment 保存返回 UNKNOWN -> UNKNOWN + 冻结支付 + 排队任务 PAYMENT_FROZEN
		long pid2 = 55_602L;
		Object owner2 = new Object();
		Promise<PlayerSaveCoordinator.WriteResult> activeWrite2 = Promise.promise();
		PlayerSaveCoordinator coord2 = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> activeWrite2.future(),
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		coord2.register(pid2, owner2, () -> {
		});
		PlayerSaveCoordinator.Submission sub2 = coord2.submit(
				owner2, captureDurablePaymentSnapshot(pid2, 9002L), false, coord2.preparing(owner2, pid2));
		PlayerData queuedData3 = new PlayerData();
		queuedData3.setPlayerId(pid2);
		PlayerSaveCoordinator.Submission q3 = coord2.submit(owner2, queuedData3, false, coord2.preparing(owner2, pid2));
		activeWrite2.tryComplete(new PlayerSaveCoordinator.WriteResult(
				PlayerSaveCoordinator.Outcome.UNKNOWN, new RuntimeException("durable-unknown")));
		PlayerSaveCoordinator.Status st2 = coord2.status(pid2);
		if (!sub2.result().failed() || !q3.result().failed()
				|| !(q3.result().cause() instanceof PlayerSaveCoordinator.SaveFailure q3f)
				|| !"PAYMENT_FROZEN".equals(q3f.code)
				|| st2 == null || !"UNKNOWN".equals(st2.state()) || !st2.writeProtected()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH_UNKNOWN)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"durablePayment UNKNOWN must set UNKNOWN + PAYMENT_FROZEN and fail queued jobs",
					"st2=" + st2 + ",q3=" + q3.result().cause());
		}

		// 场景 3（R4 P2-8 核心防线）：旧 durablePayment 保存已完成后新保存启动，重复/迟到的旧 finish(NOT_WRITTEN) 回调绝不得误冻新活跃通道
		long pid3 = 55_603L;
		Object owner3 = new Object();
		AtomicReference<io.vertx.core.Handler<io.vertx.core.AsyncResult<PlayerSaveCoordinator.WriteResult>>> staleCallbackRef = new AtomicReference<>();
		@SuppressWarnings("unchecked")
		Future<PlayerSaveCoordinator.WriteResult> replayableFuture3 = (Future<PlayerSaveCoordinator.WriteResult>) java.lang.reflect.Proxy.newProxyInstance(
				Future.class.getClassLoader(),
				new Class<?>[] { Future.class },
				(proxy, method, args) -> {
					if ("onComplete".equals(method.getName()) && args != null && args.length == 1
							&& args[0] instanceof io.vertx.core.Handler<?> handler) {
						staleCallbackRef.set((io.vertx.core.Handler<io.vertx.core.AsyncResult<PlayerSaveCoordinator.WriteResult>>) handler);
						return proxy;
					}
					return null;
				});
		Promise<PlayerSaveCoordinator.WriteResult> freshWrite3 = Promise.promise();
		AtomicInteger callIdx3 = new AtomicInteger(0);
		PlayerSaveCoordinator coord3 = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> callIdx3.getAndIncrement() == 0 ? replayableFuture3 : freshWrite3.future(),
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		coord3.register(pid3, owner3, () -> {
		});
		PlayerSaveCoordinator.Submission staleSub = coord3.submit(
				owner3, captureDurablePaymentSnapshot(pid3, 9003L), false, coord3.preparing(owner3, pid3));
		if (staleCallbackRef.get() == null) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(STALE_DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Expected onComplete callback to be registered for first save", "");
		}
		// 首次回调正常 COMMITTED 完成，随后启动一笔全新普通保存
		staleCallbackRef.get().handle(Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
				PlayerSaveCoordinator.Outcome.COMMITTED, null)));
		if (!staleSub.result().succeeded()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(STALE_DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Initial durablePayment save should have committed cleanly", String.valueOf(staleSub.result().cause()));
		}
		PlayerData freshSnap = new PlayerData();
		freshSnap.setPlayerId(pid3);
		PlayerSaveCoordinator.Submission freshSub = coord3.submit(owner3, freshSnap, false, coord3.preparing(owner3, pid3));
		// 此时旧 durablePayment 写入的重复/迟到 finish(NOT_WRITTEN) 到达，必须被 lane.active != job 拦截且绝不误冻结当前通道
		staleCallbackRef.get().handle(Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
				PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("stale-duplicate-not-written"))));
		freshWrite3.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.COMMITTED, null));
		PlayerSaveCoordinator.Status st3 = coord3.status(pid3);
		if (!freshSub.result().succeeded() || st3 == null || st3.writeProtected()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(STALE_DURABLE_FINISH)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"R4 P2-8: stale durablePayment finish callback must never freeze active recovered lane",
					"freshSucceeded=" + freshSub.result().succeeded() + ",st3=" + st3);
		}

		// 场景 4：freezePayment 传入错误 owner 时绝不得冻结通道（杀死 lambda$freezePayment$0 owner 校验变异），
		// 且普通非 durablePayment 保存返回 NOT_WRITTEN 时必须记录 failures 并继续启动排队后继任务（杀死 lambda$finish$0 后继推进变异）
		long pid4 = 55_604L;
		Object owner4 = new Object();
		Object wrongOwner4 = new Object();
		Promise<PlayerSaveCoordinator.WriteResult> firstWrite4 = Promise.promise();
		Promise<PlayerSaveCoordinator.WriteResult> secondWrite4 = Promise.promise();
		AtomicInteger writerStarts4 = new AtomicInteger(0);
		PlayerSaveCoordinator coord4 = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> writerStarts4.getAndIncrement() == 0 ? firstWrite4.future() : secondWrite4.future(),
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		coord4.register(pid4, owner4, () -> {
		});
		coord4.freezePayment(pid4, wrongOwner4, new RuntimeException("wrong-owner-freeze"));
		PlayerSaveCoordinator.Status afterWrongFreeze = coord4.status(pid4);
		if (afterWrongFreeze == null || afterWrongFreeze.writeProtected()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(WRONG_OWNER_FREEZE)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"freezePayment with wrong owner must not freeze lane", String.valueOf(afterWrongFreeze));
		}
		PlayerData normalData1 = new PlayerData();
		normalData1.setPlayerId(pid4);
		PlayerData normalData2 = new PlayerData();
		normalData2.setPlayerId(pid4);
		PlayerSaveCoordinator.Submission nSub1 = coord4.submit(owner4, normalData1, false, coord4.preparing(owner4, pid4));
		PlayerSaveCoordinator.Submission nSub2 = coord4.submit(owner4, normalData2, false, coord4.preparing(owner4, pid4));
		firstWrite4.tryComplete(new PlayerSaveCoordinator.WriteResult(
				PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("normal-not-written")));
		PlayerSaveCoordinator.Status midStatus4 = coord4.status(pid4);
		if (!nSub1.result().failed() || writerStarts4.get() != 2
				|| midStatus4 == null || midStatus4.consecutiveFailures() < 1 || midStatus4.retryAt() <= 0L) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NORMAL_FINISH_NEXT)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Normal NOT_WRITTEN finish must record failure and advance queued successor",
					"writerStarts=" + writerStarts4.get() + ",status=" + midStatus4);
		}
		secondWrite4.tryComplete(new PlayerSaveCoordinator.WriteResult(PlayerSaveCoordinator.Outcome.COMMITTED, null));
		if (!nSub2.result().succeeded()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NORMAL_FINISH_NEXT)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Queued successor after normal NOT_WRITTEN must commit cleanly", String.valueOf(nSub2.result().cause()));
		}

		return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(DURABLE_FINISH)",
				ConcurrencyModelCheckHarness.activeEngineMode(), true, -1L, 3,
				"durablePayment finish inline freeze (NOT_WRITTEN/UNKNOWN) and stale callback guard verified", "");
	}

	private static ConcurrencyModelCheckHarness.CheckReport verifyCoreBoundaryGuards() {
		Object owner = new Object();
		Object otherOwner = new Object();
		AtomicInteger cancelCalls = new AtomicInteger(0);
		PlayerSaveCoordinator coord = new PlayerSaveCoordinator(
				2,
				30_000L,
				(data, insert) -> Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
						PlayerSaveCoordinator.Outcome.COMMITTED, null)),
				(action, delayMillis) -> {
					if ("SYNC_TIMEOUT".equals(Thread.currentThread().getName())) {
						action.run();
					}
					return cancelCalls::incrementAndGet;
				},
				() -> 9_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);

		// 1. 普通玩家 owner 校验、release(otherOwner / remove=false / paymentFrozen) 守卫
		long pid = 55_701L;
		coord.register(pid, owner, () -> {
		});
		PlayerData pd = new PlayerData();
		pd.setPlayerId(pid);
		PlayerSaveCoordinator.Submission wrongOwnerSub = coord.submit(otherOwner, pd, false);
		if (!wrongOwnerSub.result().failed()
				|| !(wrongOwnerSub.result().cause() instanceof PlayerSaveCoordinator.SaveFailure wsf)
				|| !"OWNER_CHANGED".equals(wsf.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"submit with wrong owner must fail with OWNER_CHANGED", String.valueOf(wrongOwnerSub.result().cause()));
		}
		if (coord.release(pid, otherOwner, () -> true)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"release with wrong owner must return false", "");
		}
		if (coord.release(pid, owner, () -> false) || coord.status(pid) == null) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"release when remove callback returns false must keep lane alive", "");
		}
		coord.freezePayment(pid, owner, new RuntimeException("guard-freeze"));
		if (coord.release(pid, owner, () -> true)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"release on paymentFrozen lane must return false", "");
		}

		// 2. 沙盒玩家快速路径（lane 创建、capture.at 透传、owner 校验）
		long sandboxPid = 900_000_000_001L;
		PlayerData sbData = new PlayerData();
		sbData.setPlayerId(sandboxPid);
		PlayerSaveCoordinator.Capture sbCap = new PlayerSaveCoordinator.Capture(1L, 1234L);
		PlayerSaveCoordinator.Submission sbOk = coord.submit(owner, sbData, false, sbCap);
		if (!sbOk.result().succeeded() || sbOk.result().result().capturedAt() != 1234L) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"sandbox submit must preserve capture.at timestamp", String.valueOf(sbOk.result().result()));
		}
		PlayerSaveCoordinator.Submission sbWrongOwner = coord.submit(otherOwner, sbData, false);
		if (!sbWrongOwner.result().failed()
				|| !(sbWrongOwner.result().cause() instanceof PlayerSaveCoordinator.SaveFailure sbs)
				|| !"OWNER_CHANGED".equals(sbs.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"sandbox submit with wrong owner must fail with OWNER_CHANGED", String.valueOf(sbWrongOwner.result().cause()));
		}

		// 3. timer.schedule 同步完成 waiter 时立即调用 cancelTimer
		long syncPid = 55_702L;
		AtomicInteger syncCancelCalls = new AtomicInteger(0);
		PlayerSaveCoordinator syncCoord = new PlayerSaveCoordinator(
				2,
				10L,
				(data, insert) -> Promise.<PlayerSaveCoordinator.WriteResult>promise().future(),
				(action, delayMillis) -> {
					action.run();
					return syncCancelCalls::incrementAndGet;
				},
				() -> 9_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		syncCoord.register(syncPid, owner, () -> {
		});
		PlayerData syncData = new PlayerData();
		syncData.setPlayerId(syncPid);
		syncCoord.submit(owner, syncData, false, syncCoord.preparing(owner, syncPid));
		if (syncCancelCalls.get() <= 0) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"submit must invoke cancelTimer when waiter already completed during timer.schedule", "");
		}

		return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(CORE_GUARDS)",
				ConcurrencyModelCheckHarness.activeEngineMode(), true, -1L, 1,
				"Core boundary guards verified", "");
	}

	private static ConcurrencyModelCheckHarness.CheckReport verifyNotWrittenRecoverability() {
		long pid = 55_555L;
		Object owner = new Object();
		PlayerSaveCoordinator coord = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> "NOT_WRITTEN".equals(data.getName())
						? Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
								PlayerSaveCoordinator.Outcome.NOT_WRITTEN, new RuntimeException("sim-not-written")))
						: Future.succeededFuture(new PlayerSaveCoordinator.WriteResult(
								PlayerSaveCoordinator.Outcome.COMMITTED, null)),
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		coord.register(pid, owner, () -> {
		});

		PlayerData failSnap = new PlayerData();
		failSnap.setPlayerId(pid);
		failSnap.setName("NOT_WRITTEN");
		PlayerSaveCoordinator.Submission failSub = coord.submit(owner, failSnap, true);
		if (!failSub.result().failed()
				|| !(failSub.result().cause() instanceof PlayerSaveCoordinator.SaveFailure sf)
				|| !"NOT_WRITTEN".equals(sf.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NOT_WRITTEN)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"NOT_WRITTEN did not fail with code=NOT_WRITTEN", String.valueOf(failSub.result().cause()));
		}
		PlayerSaveCoordinator.Status afterFail = coord.status(pid);
		if (afterFail == null || "UNKNOWN".equals(afterFail.state())) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NOT_WRITTEN)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"NOT_WRITTEN must not poison lane into UNKNOWN", String.valueOf(afterFail));
		}

		PlayerData okSnap = new PlayerData();
		okSnap.setPlayerId(pid);
		okSnap.setName("COMMIT");
		PlayerSaveCoordinator.Submission okSub = coord.submit(owner, okSnap, true);
		if (!okSub.result().succeeded() || okSub.generation() <= failSub.generation()) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NOT_WRITTEN)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Subsequent COMMIT after NOT_WRITTEN must succeed with higher generation",
					String.valueOf(okSub.result().cause()));
		}

		// P2-1: 验证 Writer 返回 Future.succeededFuture(null) 时归一化为 UNKNOWN 且绝不抛 NPE 永久卡死通道
		long nullPid = 55_556L;
		Object nullOwner = new Object();
		PlayerSaveCoordinator nullCoord = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> Future.succeededFuture(null),
				(action, delayMillis) -> () -> {
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		nullCoord.register(nullPid, nullOwner, () -> {
		});
		PlayerData nullSnap = new PlayerData();
		nullSnap.setPlayerId(nullPid);
		PlayerSaveCoordinator.Submission nullSub = nullCoord.submit(nullOwner, nullSnap, true);
		if (!nullSub.result().failed()
				|| !(nullSub.result().cause() instanceof PlayerSaveCoordinator.SaveFailure nsf)
				|| !"UNKNOWN".equals(nsf.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NULL_RESULT)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Null WriteResult must normalize to SaveFailure(UNKNOWN) without wedging lane",
					String.valueOf(nullSub.result().cause()));
		}
		PlayerSaveCoordinator.Status nullStatus = nullCoord.status(nullPid);
		if (nullStatus == null || !"UNKNOWN".equals(nullStatus.state())) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NULL_RESULT)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"Null WriteResult must transition lane cleanly to UNKNOWN", String.valueOf(nullStatus));
		}

		// R4 P2-9: 验证 freezePayment 遇到首个排队任务的 cancelTimer 抛出 RuntimeException 时，绝不阻断后续排队任务收到 PAYMENT_FROZEN
		long fpPid = 55_557L;
		Object fpOwner = new Object();
		Promise<PlayerSaveCoordinator.WriteResult> fpActivePromise = Promise.promise();
		AtomicInteger cancelCount = new AtomicInteger(0);
		PlayerSaveCoordinator fpCoord = new PlayerSaveCoordinator(
				8,
				30_000L,
				(data, insert) -> fpActivePromise.future(),
				(action, delayMillis) -> () -> {
					if (cancelCount.incrementAndGet() == 1) {
						throw new RuntimeException("simulated-cancel-timer-failure");
					}
				},
				() -> 10_000L,
				PlayerSaveCoordinator.RiskPolicy.defaults(),
				sample -> {
				},
				Runnable::run);
		fpCoord.register(fpPid, fpOwner, () -> {
		});
		PlayerData fpData1 = new PlayerData();
		fpData1.setPlayerId(fpPid);
		PlayerData fpData2 = new PlayerData();
		fpData2.setPlayerId(fpPid);
		PlayerData fpData3 = new PlayerData();
		fpData3.setPlayerId(fpPid);
		fpCoord.submit(fpOwner, fpData1, true);
		PlayerSaveCoordinator.Submission fpQueued1 = fpCoord.submit(fpOwner, fpData2, false);
		PlayerSaveCoordinator.Submission fpQueued2 = fpCoord.submit(fpOwner, fpData3, false);
		fpCoord.freezePayment(fpPid, fpOwner, new RuntimeException("payment-freeze-test"));
		if (!fpQueued1.result().failed() || !fpQueued2.result().failed()
				|| !(fpQueued2.result().cause() instanceof PlayerSaveCoordinator.SaveFailure q2sf)
				|| !"PAYMENT_FROZEN".equals(q2sf.code)) {
			return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(FREEZE_PAYMENT_TIMER)",
					ConcurrencyModelCheckHarness.activeEngineMode(), false, -1L, 1,
					"R4 P2-9: freezePayment must fail all queued jobs even when first cancelTimer throws",
					"q1Failed=" + fpQueued1.result().failed() + ",q2Cause=" + fpQueued2.result().cause());
		}

		return new ConcurrencyModelCheckHarness.CheckReport("PlayerSaveCoordinator(NOT_WRITTEN)",
				ConcurrencyModelCheckHarness.activeEngineMode(), true, -1L, 1,
				"NOT_WRITTEN recoverability, null-result UNKNOWN normalization and freezePayment timer safety verified", "");
	}

	private static void assertUnknownBlockedFailure(
			ProductionSaveContext ctx,
			PlayerSaveCoordinator.Submission sub,
			String tag) {
		if (!sub.result().failed()) {
			ctx.recordViolation("SUBMIT_NOT_FAILED_AFTER_UNKNOWN tag=" + tag);
			return;
		}
		Throwable cause = sub.result().cause();
		if (!(cause instanceof PlayerSaveCoordinator.SaveFailure sf) || !"UNKNOWN_BLOCKED".equals(sf.code)) {
			ctx.recordViolation("SUBMIT_WRONG_CODE_AFTER_UNKNOWN tag=" + tag + " cause=" + cause);
		}
	}

	/**
	 * 运行独立 TOCTOU 反例模型 {@link RacyBrokenSaveCoordinator}，严格断言命中预期并发违背码。
	 *
	 * @return 反例校准报告（{@code passed == true} 表示精准捕获目标并发竞态）
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyRacyNegativeCaught() {
		return verifyRacyNegativeAtSeed(40_000L, 200);
	}

	/**
	 * 从指定起始种子运行反例模型校准（供单种子重放一致性验证调用）。
	 *
	 * @param baseSeed 起始种子
	 * @param scheduleCount 探索调度数
	 * @return 反例校准报告
	 */
	public static ConcurrencyModelCheckHarness.CheckReport verifyRacyNegativeAtSeed(long baseSeed, int scheduleCount) {
		log.info("开始执行 PlayerSaveCoordinator 独立 TOCTOU 反例模型检查校准 baseSeed={}", baseSeed);
		ConcurrencyModelCheckHarness.CheckReport raw = ConcurrencyModelCheckHarness.exploreDeterministicInterleavings(
				"PlayerSaveCoordinator(RacyNegative)",
				baseSeed,
				scheduleCount,
				RacyBrokenSaveCoordinator::new,
				r -> List.of(
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyCommitter", List.of(
								b -> {
									b.t0SawNotUnknown = !b.unknown;
									return "checkNotUnknown=" + b.t0SawNotUnknown;
								},
								b -> {
									if (b.t0SawNotUnknown && b.unknown) {
										b.unknownBypassed = true;
									}
									return "commitWrite bypassed=" + b.unknownBypassed;
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyUnknownMarker", List.of(
								b -> {
									b.unknown = true;
									return "markUnknown=true";
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyReleaser", List.of(
								b -> {
									b.t2SawZeroMutations = (b.activeMutations == 0);
									return "checkZeroMutations=" + b.t2SawZeroMutations;
								},
								b -> {
									if (b.t2SawZeroMutations) {
										b.released = true;
										if (b.activeMutations > 0) {
											b.releasedDuringMutation = true;
										}
									}
									return "release premature=" + b.releasedDuringMutation;
								}
						)),
						new ConcurrencyModelCheckHarness.ThreadProgram<>("RacyMutator", List.of(
								b -> {
									b.activeMutations++;
									return "beginMutation=" + b.activeMutations;
								},
								b -> {
									b.activeMutations--;
									return "endMutation=" + b.activeMutations;
								}
						))
				),
				RacyBrokenSaveCoordinator::checkInvariants);

		String diag = raw.diagnosticSummary() == null ? "" : raw.diagnosticSummary();
		boolean expectedRace = diag.contains("UNKNOWN_BYPASSED_CONCURRENT_COMMIT")
				|| diag.contains("PREMATURE_RELEASE_DURING_ACTIVE_MUTATION");
		boolean caught = !raw.passed() && expectedRace && !raw.counterexampleTrace().isBlank();
		return new ConcurrencyModelCheckHarness.CheckReport(
				"PlayerSaveCoordinator(RacyNegative)",
				raw.engineMode(),
				caught,
				raw.failingSeed(),
				raw.schedulesExplored(),
				caught ? "Caught intentional PlayerSaveCoordinator race (" + diag + ") at seed=" + raw.failingSeed()
						: "Unexpected negative result: passed=" + raw.passed() + ", diag=" + diag,
				raw.counterexampleTrace());
	}
}
