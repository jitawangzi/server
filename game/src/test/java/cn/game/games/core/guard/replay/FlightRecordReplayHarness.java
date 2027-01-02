package cn.game.games.core.guard.replay;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.core.guard.ExemptionReason;
import cn.game.core.guard.GuardEnforcementMode;
import cn.game.core.guard.MailboxExecutionScope;
import cn.game.core.net.protocol.object.ProtobufProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.net.socket.controller.DispatcherImpl;
import cn.game.core.util.ExceptionHelper;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.games.core.guard.ModuleMailboxGuardInstaller;
import cn.game.games.core.guard.PlayerFlightRecorder;
import cn.game.games.core.guard.PlayerFlightRecorder.FlightBundle;
import cn.game.games.core.guard.PlayerFlightRecorder.FlightFrame;
import cn.game.games.core.guard.host.HostGuardPreconditions;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.client.GameClient;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.proto.ProtocolCaptureSession;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.util.CborSnappyUtil;
import cn.game.util.DateUtil;
import cn.game.util.Rnd;

/**
 * 玩家线上飞行记录轨迹（{@link PlayerFlightRecorder.FlightBundle}）本地一键确定性重放转 {@code RED} 基座。
 * <p>
 * 在隔离沙盒与 {@code FAIL_FAST} 运行时不变量守卫（{@code RequestInvariantAuditor} + 串行域织入）全开模式下：
 * <ol>
 *   <li>加载线上导出的基准 CBOR 玩家模块快照（或通过自定义前置钩子初始化起点状态）；</li>
 *   <li>逐帧精确对齐每条请求的入口毫秒时钟（{@link DateUtil#setTimeOffsetMillis}）与随机采样序列（{@link Rnd#setControlledRandomSequence}）；</li>
 *   <li>通过正式 {@link Dispatcher} 重放原始 Protobuf 请求字节流，将线上偶发/跨点/概率类缺陷秒级转化为 100% 必现的本地 {@code RED} 断言报告。</li>
 * </ol>
 * </p>
 *
 * @author shuyongqiang
 */
public final class FlightRecordReplayHarness {

	private static final Logger log = LoggerFactory.getLogger(FlightRecordReplayHarness.class);
	private static final long REPLAY_SANDBOX_PLAYER_BASE = 900_000_770_000L;
	/** 复用 PlayerStatefulContext 全局状态互斥锁，避免并发重放与有状态属性测试互踩全局时钟/随机源 */
	private static final java.util.concurrent.locks.ReentrantLock GLOBAL_STATE_LOCK =
			cn.game.games.core.guard.stateful.PlayerStatefulContext.globalStateLock();

	private FlightRecordReplayHarness() {
	}

	/**
	 * 单帧重放结果明细。
	 *
	 * @param frameOrder 原始帧序号
	 * @param msgId 协议号
	 * @param recordedErrorCode 线上录制的错误码
	 * @param replayedErrorCode 本地重放产出的错误码
	 * @param thrown 本地重放捕获到的未处理异常或 {@link ArchitectureInvariantError}
	 */
	public record ReplayedFrameOutcome(
			long frameOrder,
			int msgId,
			int recordedErrorCode,
			int replayedErrorCode,
			Throwable thrown) {

		public boolean hasUnhandledFailure() {
			return thrown != null && ExceptionHelper.findCause(thrown, LogicException.class) == null;
		}
	}

	/**
	 * 整包飞行轨迹确定性重放汇总报告。
	 *
	 * @param sandboxPlayerId 本地沙盒重放玩家 ID
	 * @param outcomes 逐帧重放结果
	 * @param firstRedFailure 首个触发未预期崩溃或架构不变量违背（{@code RED}）的异常，全部正常时为 null
	 */
	public record ReplayReport(
			long sandboxPlayerId,
			List<ReplayedFrameOutcome> outcomes,
			Throwable firstRedFailure) {

		public boolean isRedReproduced() {
			return firstRedFailure != null;
		}
	}

	/**
	 * 从导出的飞行记录 JSON 字符串直接执行本地确定性重放。
	 *
	 * @param bundleJson 由 {@link PlayerFlightRecorder#exportBundleJson} 导出的 JSON
	 * @param targetModuleId 目标模块号（如 {@code 0x15}）
	 * @param preReplayInitializer 可选重放前玩家沙盒补充初始化钩子
	 * @return 重放报告
	 */
	public static ReplayReport replayFromJson(
			String bundleJson,
			int targetModuleId,
			Consumer<Player> preReplayInitializer) {
		FlightBundle bundle = PlayerFlightRecorder.importBundleJson(bundleJson);
		return replayBundle(bundle, targetModuleId, preReplayInitializer, true);
	}

	/**
	 * 执行飞行轨迹包本地确定性重放。
	 *
	 * @param bundle 飞行轨迹包
	 * @param targetModuleId 目标模块号
	 * @param preReplayInitializer 可选起点补充初始化回调（在 CBOR 模块快照恢复之后、首帧协议重放之前执行）
	 * @param stopOnFirstRed 遇到首个未预期异常或架构不变量违背时是否立即停机保留现场
	 * @return 重放报告
	 */
	public static ReplayReport replayBundle(
			FlightBundle bundle,
			int targetModuleId,
			Consumer<Player> preReplayInitializer,
			boolean stopOnFirstRed) {
		return replayBundle(bundle, targetModuleId, preReplayInitializer, null, stopOnFirstRed);
	}

	/**
	 * 执行飞行轨迹包本地确定性重放（支持可选注入自定义协议分发器以便单测隔离验证特定 Handler）。
	 *
	 * @param bundle 飞行轨迹包
	 * @param targetModuleId 目标模块号
	 * @param preReplayInitializer 可选起点补充初始化回调
	 * @param customDispatcher 可选自定义分发回调（为 null 时使用标准 {@link DispatcherImpl}）
	 * @param stopOnFirstRed 遇到首个未预期异常或架构不变量违背时是否立即停机
	 * @return 重放报告
	 */
	public static ReplayReport replayBundle(
			FlightBundle bundle,
			int targetModuleId,
			Consumer<Player> preReplayInitializer,
			BiConsumer<GameClient, ProtobufProtocol> customDispatcher,
			boolean stopOnFirstRed) {
		Objects.requireNonNull(bundle, "bundle must not be null");
		HostGuardPreconditions.requireNonProdNonPressure("FlightRecordReplayHarness#replayBundle");
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		ModuleMailboxGuardInstaller.installIfEligible();

		GLOBAL_STATE_LOCK.lock();
		try {
			if (DateUtil.isFixedClockActive()) {
				throw new IllegalStateException(
						"EXTERNAL_FIXED_CLOCK_ACTIVE: 检测到外部固定时钟处于激活态，禁止执行确定性飞行记录重放以免时钟冲突");
			}
			String prevGlobalProp = System.getProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
			String prevRunModeProp = System.getProperty(ServerContext.SERVER_RUN_MODE);
			RunMode prevMode = ServerContext.getInstance().getRunMode();
			long prevOffset = DateUtil.getTimeOffsetMillis();
			Map<String, Object> prevRndStatus = Rnd.getControlledRandomStatus();
			boolean prevFlightEnabled = PlayerFlightRecorder.isEnabled();
			boolean prevMuted = SandboxExecutionGuard.isSandboxThreadMuted();

			long sandboxPlayerId = REPLAY_SANDBOX_PLAYER_BASE + Math.abs(bundle.playerId() % 100_000L) + 1L;
			List<FlightFrame> frames = bundle.frames() != null ? bundle.frames() : List.of();
			long initialClockMs = DateUtil.currentTimeMillis();
			for (FlightFrame f : frames) {
				if (f != null && f.serverTimestampMs() > 0L) {
					initialClockMs = f.serverTimestampMs();
					break;
				}
			}
			final java.util.concurrent.atomic.AtomicLong replayFixedClockMs = new java.util.concurrent.atomic.AtomicLong(initialClockMs);
			java.util.function.LongSupplier fixedClockSupplier = null;
			Player player = null;
			List<ReplayedFrameOutcome> outcomes = new ArrayList<>();
			Throwable firstRed = null;
			Dispatcher dispatcher = new DispatcherImpl();

			try {
				System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
				ServerContext.getInstance().setRunMode();
				System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, GuardEnforcementMode.FAIL_FAST.name());
				PlayerFlightRecorder.setEnabled(false);
				SandboxExecutionGuard.setSandboxThreadMuted(true);

				fixedClockSupplier = replayFixedClockMs::get;
				DateUtil.setFixedClock(fixedClockSupplier);

				Player stale = PlayerManager.getInstance().getPlayer(sandboxPlayerId);
				if (stale != null) {
					SandboxExecutionGuard.releaseSandboxPlayer(stale);
				}

				PlayerFlightRecorder.PlayerScalarBaseline baseline = bundle.playerBaseline();
				boolean hasCborBaseline = bundle.baseCborModules() != null && bundle.baseCborModules().length > 0;

				PlayerData coldData = new PlayerData();
				cn.game.util.ObjUtil.setDefaultValue(coldData);
				coldData.setPlayerId(sandboxPlayerId);
				coldData.setUid(sandboxPlayerId);
				coldData.setAccountId("sandbox_" + sandboxPlayerId);
				coldData.setName("Replay_" + sandboxPlayerId + "_" + targetModuleId);
				String defaultServerId = ServerContext.getInstance().getServerId();
				coldData.setServerId(defaultServerId != null && !defaultServerId.isBlank() ? defaultServerId : "1");
				coldData.setLevel(1);
				coldData.setExp(0);
				coldData.setVipExpTotal(0);
				coldData.setVipLevel(0);
				coldData.setRefreshDay(DateUtil.getDay());
				int fiveTime = (int) (DateUtil.getDayHourTimestamp(5) / 1000);
				long nowSec = DateUtil.currentTimeSeconds();
				coldData.setRefreshFiveDay(nowSec < fiveTime ? (int) (fiveTime - DateUtil.DAY_SECONDS) : fiveTime);
				coldData.setRefreshWeek(DateUtil.getWeek());
				coldData.setRefreshMonth(DateUtil.getMonth());
				String nowDateStr = DateUtil.getStringDate();
				coldData.setCreateDate(nowDateStr);
				coldData.setLoginDate(nowDateStr);
				if (baseline != null) {
					coldData.setLevel(baseline.level());
					coldData.setExp(baseline.exp());
					coldData.setVipExpTotal(baseline.vipExpTotal());
					coldData.setRefreshDay(baseline.refreshDay());
					coldData.setRefreshFiveDay(baseline.refreshFiveDay());
					coldData.setRefreshWeek(baseline.refreshWeek());
					coldData.setRefreshMonth(baseline.refreshMonth());
					if (baseline.serverId() != null && !baseline.serverId().isBlank()) {
						coldData.setServerId(baseline.serverId());
					}
				}
				if (hasCborBaseline) {
					coldData.setModules(bundle.baseCborModules().clone());
				}

				final Player[] rebuiltHolder = new Player[1];
				MailboxExecutionScope.runWithEntity(sandboxPlayerId, () -> {
					MailboxExecutionScope.runWithExemption(ExemptionReason.INIT_AND_LOAD, () -> {
						Player rebuilt = new Player(coldData);
						Account defaultAccount = new Account();
						defaultAccount.sdkPayChannel = "0010";
						defaultAccount.platform = 1;
						defaultAccount.version = "";
						defaultAccount.openid = "sandbox_openid_" + sandboxPlayerId;
						rebuilt.setAccount(defaultAccount);
						rebuilt.setOnline(true);
						rebuilt.setIslogining(false);
						rebuilt.setIslogouting(false);
						VirtualGameClient vClient = new VirtualGameClient(sandboxPlayerId);
						rebuilt.setGameClient(vClient);
						try {
							GameClientManager.getInstance().addGameClientPlayer(vClient);
							PlayerManager.getInstance().initAdd(rebuilt);
							for (BasePlayerModule mod : rebuilt.getModuleSorted()) {
								if (mod == null) {
									continue;
								}
								try {
									mod.initFromDbAfter();
								} catch (RuntimeException e) {
									ArchitectureInvariantError inv = ArchitectureInvariantError.findInChain(e);
									if (inv != null) {
										throw inv;
									}
									log.warn("沙盒飞行记录冷恢复模块 initFromDbAfter 忽略离线夹具异常 module={}",
											mod.getClass().getSimpleName(), e);
								}
							}
							rebuiltHolder[0] = rebuilt;
						} catch (Throwable initErr) {
							try {
								SandboxExecutionGuard.releaseSandboxPlayer(rebuilt);
							} catch (Throwable cleanupErr) {
								if (cleanupErr != initErr) {
									initErr.addSuppressed(cleanupErr);
								}
							}
							throw initErr;
						}
					});
				});
				player = rebuiltHolder[0];

				final Player activePlayer = player;
				if (preReplayInitializer != null) {
					MailboxExecutionScope.runWithEntity(sandboxPlayerId, () -> preReplayInitializer.accept(activePlayer));
				}

				for (FlightFrame frame : frames) {
					if (frame == null) {
						continue;
					}
					if (!frame.invokerEntered() && (frame.exceptionType() == null || frame.exceptionType().isBlank())) {
						log.info("跳过未进入业务 Invoker 的去重或前置拦截帧 sandboxPlayerId={}, frameOrder={}, msgId=0x{}",
								sandboxPlayerId, frame.frameOrder(), Integer.toHexString(frame.msgId()));
						continue;
					}
					if (frame.payloadTruncated()) {
						throw new IllegalArgumentException("无法精确重放载荷已被截断的飞行帧 frameOrder=" + frame.frameOrder()
								+ ", msgId=0x" + Integer.toHexString(frame.msgId()));
					}
					// 使用确定性固定时钟（无墙钟漂移）对齐该帧入口时间戳（仅正时间戳更新锚点）
					if (frame.serverTimestampMs() > 0L) {
						if (fixedClockSupplier != null) {
							replayFixedClockMs.set(frame.serverTimestampMs());
						} else {
							DateUtil.resetTimeOffset();
							long baseNow = DateUtil.currentTimeMillis();
							DateUtil.setTimeOffsetMillis(frame.serverTimestampMs() - baseNow);
						}
					}
					if (frame.rngTruncated()) {
						log.warn("飞行记录帧随机采样超过 {} 次上限发生截断，超出部分将回退至帧时间戳种子 frameOrder={}, msgId=0x{}",
								Rnd.MAX_TAP_SAMPLES, frame.frameOrder(), Integer.toHexString(frame.msgId()));
					}
					installRecordedRng(frame);

					Message reqMsg = parseRequestBytes(frame.msgId(), frame.requestBytes());
					ProtobufProtocol proto = new ProtobufProtocol(frame.msgId(), reqMsg, frame.clientSeq());
					GameClient client = activePlayer.getGameClient();
					ProtocolCaptureSession capture = new ProtocolCaptureSession(sandboxPlayerId, client, false);

					Throwable stepThrown = null;
					int actualErrCode = 0;
					ProtocolCaptureSession prevCapture = GameClient.pushThreadLocalCapture(capture);
					PlayerFlightRecorder.beginReplayFrameObservation();
					Throwable observedInsideHandler = null;
					try {
						MailboxExecutionScope.runWithEntity(sandboxPlayerId, () -> {
							if (customDispatcher != null) {
								customDispatcher.accept(client, proto);
							} else {
								dispatcher.dispatch(client, proto);
							}
						});
						actualErrCode = extractFirstNonZeroErrorCode(capture);
					} catch (Throwable t) {
						if (t instanceof VirtualMachineError vme) {
							throw vme;
						}
						stepThrown = t;
						LogicException le = ExceptionHelper.findCause(t, LogicException.class);
						if (le != null) {
							actualErrCode = le.getErrorCode();
						} else {
							actualErrCode = -1;
							log.warn("飞行记录重放捕获穿透 RED 异常 sandboxPlayerId={}, frameOrder={}, msgId=0x{}",
									sandboxPlayerId, frame.frameOrder(), Integer.toHexString(frame.msgId()), t);
						}
					} finally {
						observedInsideHandler = PlayerFlightRecorder.endReplayFrameObservation();
						GameClient.popThreadLocalCapture(prevCapture);
						Rnd.resetControlledRandom();
					}
					if (stepThrown == null && observedInsideHandler != null) {
						if (observedInsideHandler instanceof VirtualMachineError vme) {
							throw vme;
						}
						stepThrown = observedInsideHandler;
						LogicException le = ExceptionHelper.findCause(observedInsideHandler, LogicException.class);
						if (le != null) {
							if (actualErrCode == 0) {
								actualErrCode = le.getErrorCode();
							}
						} else {
							if (actualErrCode == 0) {
								actualErrCode = -1;
							}
							log.warn("飞行记录重放捕获处理器内未预期 RED 异常 sandboxPlayerId={}, frameOrder={}, msgId=0x{}",
									sandboxPlayerId, frame.frameOrder(), Integer.toHexString(frame.msgId()), observedInsideHandler);
						}
					}

					ReplayedFrameOutcome outcome = new ReplayedFrameOutcome(
							frame.frameOrder(),
							frame.msgId(),
							frame.responseErrorCode(),
							actualErrCode,
							stepThrown);
					outcomes.add(outcome);

					if (outcome.hasUnhandledFailure() || ArchitectureInvariantError.findInChain(stepThrown) != null) {
						if (firstRed == null) {
							firstRed = stepThrown;
						}
						if (stopOnFirstRed) {
							break;
						}
					}
				}
				return new ReplayReport(sandboxPlayerId, Collections.unmodifiableList(outcomes), firstRed);
			} finally {
				// 按安全逆序清理：先无条件卸除固定时钟与恢复 RunMode，再恢复 Rnd 与释放沙盒玩家，避免异常短路引发全局状态泄漏
				try {
					if (fixedClockSupplier != null) {
						DateUtil.clearFixedClock(fixedClockSupplier);
					}
				} finally {
					try {
						DateUtil.setTimeOffsetMillis(prevOffset);
					} finally {
						try {
							if (prevMode != null) {
								System.setProperty(ServerContext.SERVER_RUN_MODE, prevMode.name());
								ServerContext.getInstance().setRunMode();
							}
							if (prevRunModeProp == null) {
								System.clearProperty(ServerContext.SERVER_RUN_MODE);
							} else {
								System.setProperty(ServerContext.SERVER_RUN_MODE, prevRunModeProp);
							}
						} finally {
							try {
								if (prevRndStatus != null && "SEED".equals(prevRndStatus.get("mode")) && prevRndStatus.get("seed") instanceof Number num) {
									Rnd.setControlledRandomSeed(num.longValue());
								} else {
									Rnd.resetControlledRandom();
								}
							} catch (Throwable rndErr) {
								log.warn("飞行记录重放恢复 Rnd 状态失败 sandboxPlayerId={}", sandboxPlayerId, rndErr);
								Rnd.resetControlledRandom();
							} finally {
								PlayerFlightRecorder.setEnabled(prevFlightEnabled);
								try {
									if (player != null) {
										SandboxExecutionGuard.releaseSandboxPlayer(player);
									}
								} finally {
									PlayerFlightRecorder.clearAllForPlayer(sandboxPlayerId);
									cn.game.games.core.guard.ProductionAssetFuse.removePlayerWindow(sandboxPlayerId);
									SandboxExecutionGuard.setSandboxThreadMuted(prevMuted);
									if (prevGlobalProp == null) {
										System.clearProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT);
									} else {
										System.setProperty(GuardEnforcementMode.PROP_GLOBAL_ENFORCEMENT, prevGlobalProp);
									}
								}
							}
						}
					}
				}
			}
		} finally {
			GLOBAL_STATE_LOCK.unlock();
		}
	}

	private static void installRecordedRng(FlightFrame frame) {
		Rnd.resetControlledRandom();
		int[] ints = frame.rngInts();
		double[] doubles = frame.rngDoubles();
		long[] longs = frame.rngLongs();
		boolean hasInts = ints != null && ints.length > 0;
		boolean hasDoubles = doubles != null && doubles.length > 0;
		boolean hasLongs = longs != null && longs.length > 0;
		if (!hasInts && !hasDoubles && !hasLongs) {
			return;
		}
		List<Integer> intList = new ArrayList<>(hasInts ? ints.length : 0);
		if (hasInts) {
			for (int v : ints) {
				intList.add(v);
			}
		}
		List<Double> doubleList = new ArrayList<>(hasDoubles ? doubles.length : 0);
		if (hasDoubles) {
			for (double d : doubles) {
				if (d >= 0.0 && d < 1.0) {
					doubleList.add(d);
				}
			}
		}
		List<Long> longList = new ArrayList<>(hasLongs ? longs.length : 0);
		if (hasLongs) {
			for (long lv : longs) {
				longList.add(lv);
			}
		}
		if (!intList.isEmpty() || !doubleList.isEmpty() || !longList.isEmpty()) {
			Rnd.setControlledRandomSequence(intList, doubleList, longList, frame.serverTimestampMs());
		}
	}

	private static int extractFirstNonZeroErrorCode(ProtocolCaptureSession capture) {
		for (ProtocolCaptureSession.CapturedPacket packet : capture.getCapturedPackets()) {
			if (packet.getErrorCode() != 0) {
				return packet.getErrorCode();
			}
		}
		return 0;
	}

	private static Message parseRequestBytes(int msgId, byte[] bytes) {
		Parser<?> parser = PbProtocol.parsersMap != null ? PbProtocol.parsersMap.get(msgId) : null;
		if (parser == null) {
			throw new IllegalArgumentException("未在 PbProtocol.parsersMap 中找到协议解析器 msgId=0x"
					+ Integer.toHexString(msgId));
		}
		try {
			byte[] safeBytes = bytes != null ? bytes : new byte[0];
			Object parsed = parser.parseFrom(safeBytes);
			if (parsed instanceof Message msg) {
				return msg;
			}
			throw new IllegalStateException("协议解析结果不是 Protobuf Message: msgId=0x" + Integer.toHexString(msgId));
		} catch (Exception e) {
			log.warn("重放解析请求 Protobuf 字节失败 msgId=0x{}", Integer.toHexString(msgId), e);
			throw new IllegalArgumentException("重放解析请求 Protobuf 字节失败 msgId=0x" + Integer.toHexString(msgId), e);
		}
	}
}