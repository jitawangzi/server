package cn.game.games.net.game.handler;

import cn.game.games.net.game.gm.RequestTraceService;
import cn.game.core.base.ServerContext;
import cn.game.util.HexUtil;
import cn.game.util.log.LogContext;

import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.socket.handler.BaseHandler;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.protocol.protobuf.PbProtocol;
import java.util.ArrayDeque;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;

public abstract class GameBaseHandler extends BaseHandler {
    /** 跨 Handler 实例共享的全局协议分发嵌套深度（最外层归零即 remove，防御跨 Handler 嵌套 dispatch 误判 outermost）。 */
    private static final ThreadLocal<Integer> GLOBAL_DISPATCH_DEPTH = new ThreadLocal<>();
    /** 跨 Handler 嵌套分发时从内层向上冒泡至最外层的未预期异常（防止内层被 BaseHandler 兜底吸收后外层跳过自愈与现场固化）。 */
    private static final ThreadLocal<CaughtDispatchFailure> GLOBAL_BUBBLED_FAILURE = new ThreadLocal<>();
    /** 捕获由 BaseHandler 内部兜底转错误回包的未穿透异常快照（仅在异常发生时写入，正常请求零分配）。 */
    private record CaughtDispatchFailure(Exception exception, int errorCode) {}
    /** handler 为共享单例，作用域须随调用线程和嵌套dispatch隔离（懒分配，心跳/登出/未认证请求零额外分配）。 */
    private final ThreadLocal<ArrayDeque<PlayerWriteGuard.Scope>> scopes = new ThreadLocal<>();
    /** 记录每层 dispatch 进入时的 scopes 栈深（懒分配，生产模式与豁免协议零分配），供 beforeInvokerInvoke 精确判定是否开启了 PlayerWriteGuard */
    private final ThreadLocal<ArrayDeque<Integer>> entryDepths = new ThreadLocal<>();
    /** 保存当前层 dispatch 在 BaseHandler 内被捕获的异常（正常路径不分配）。 */
    private final ThreadLocal<CaughtDispatchFailure> caughtFailures = new ThreadLocal<>();
    @Override
    public void dispatch(NetClient client, IProtocol<?> protocol) {
        long playerId = client != null ? client.getPlayerId() : 0L;
        int msgId = protocol != null ? protocol.getMsgID() : 0;
        String accountId = null;
        String serverId = ServerContext.getInstance().getServerId();
        Player existingPlayer = null;
        if (playerId > 0) {
            existingPlayer = findPlayer(playerId);
            if (existingPlayer != null && existingPlayer.getData() != null) {
                serverId = existingPlayer.getData().getServerId();
                if (existingPlayer.getAccount() != null) {
                    accountId = existingPlayer.getAccount().accountId;
                }
            }
        }
        String existingTraceId = LogContext.currentTraceId();
        String msgIdHex = msgId != 0 ? HexUtil.toHexString(msgId) : null;
        boolean sameOuterProtocolContext = existingTraceId != null
                && msgIdHex != null
                && msgIdHex.equals(LogContext.currentMsgId())
                && LogContext.currentMsgName() != null;
        boolean hasExistingTrace = RequestTraceService.getInstance().getCurrentBuilder() != null;
        boolean record = !hasExistingTrace && RequestTraceService.getInstance().isRecording(playerId);
        // 外层已压入相同协议号的上下文时跳过重复计算；若嵌套分发不同协议号则正常覆盖并由 Scope.close() 恢复。
        String msgName = (record || !sameOuterProtocolContext)
                ? (protocol != null
                        ? (protocol.getData() != null ? protocol.getData().getClass().getSimpleName() : protocol.getClass().getSimpleName())
                        : "UnknownProtocol")
                : null;
        String traceId = sameOuterProtocolContext ? null : (existingTraceId != null ? existingTraceId : LogContext.newTraceId());
        String pushMsgIdHex = sameOuterProtocolContext ? null : msgIdHex;
        RequestTraceService.TraceBuilder trace = null;
        if (record) {
            int seq = protocol != null ? protocol.getSeq() : 0;
            trace = RequestTraceService.getInstance().beginTrace(playerId, msgId, msgName, seq);
        }
        ArrayDeque<PlayerWriteGuard.Scope> stack = scopes.get();
        int depth = stack != null ? stack.size() : 0;
        Integer prevGlobalDepthObj = GLOBAL_DISPATCH_DEPTH.get();
        int globalDepth = prevGlobalDepthObj != null ? prevGlobalDepthObj : 0;
        // 真实入站协议经 IdVirtualThreadProcessor 预置 LogContext 后再进 dispatch，sameOuterProtocolContext 仅用于避免重复 push，绝不可参与 outermost 判定
        boolean outermost = (globalDepth == 0) && (depth == 0);
        boolean managedBySharedRegistry = outermost
                && existingPlayer != null
                && PlayerManager.getInstance().getPlayer(playerId) == existingPlayer;
        boolean cleanBeforeRequest = managedBySharedRegistry
                && !PlayerSaveCoordinator.shared().hasUnconfirmedChanges(playerId, existingPlayer)
                && !cn.game.games.util.DAO.hasPendingWrites(playerId);
        long initialConfirmedVersion = cleanBeforeRequest
                ? PlayerSaveCoordinator.shared().confirmedVersion(playerId, existingPlayer)
                : -1L;
        long initialDaoWriteEpoch = cleanBeforeRequest
                ? cn.game.games.util.DAO.standaloneWriteEpochFor(playerId)
                : 0L;
        long initialThreadDaoWriteEpoch = cleanBeforeRequest
                ? cn.game.games.util.DAO.currentThreadWriteEpoch()
                : 0L;
        CaughtDispatchFailure prevCaught = caughtFailures.get();
        if (prevCaught != null) {
            caughtFailures.remove();
        }
        if (outermost) {
            GLOBAL_BUBBLED_FAILURE.remove();
        }
        ArrayDeque<Integer> depthStack = null;
        boolean depthPushed = false;
        cn.game.games.core.guard.RequestInvariantAuditor.RequestAuditSession auditSession = null;
        cn.game.games.core.guard.PlayerFlightRecorder.RecordingScope flightScope = null;
        int errCode = 0;
        Throwable thrown = null;
        Throwable activeFailure = null;
        try (LogContext.Scope logScope = LogContext.push(
                playerId > 0 ? Long.toString(playerId) : null,
                accountId,
                serverId,
                traceId,
                pushMsgIdHex,
                msgName)) {
            GLOBAL_DISPATCH_DEPTH.set(globalDepth + 1);
            try {
                flightScope = cn.game.games.core.guard.PlayerFlightRecorder.beginRequest(playerId, existingPlayer, protocol, outermost);
                cn.game.games.core.guard.ModuleMailboxGuardInstaller.installIfEligible();
                auditSession = cn.game.games.core.guard.RequestInvariantAuditor.beginRequest(this, existingPlayer, protocol);
                // 仅在真正启用请求审计时懒分配 entryDepths，确保 PRODUCTION/PRESSURE 与豁免协议零额外分配
                if (auditSession != null) {
                    depthStack = entryDepths.get();
                    if (depthStack == null) {
                        depthStack = new ArrayDeque<>();
                        entryDepths.set(depthStack);
                    }
                    depthStack.push(depth);
                    depthPushed = true;
                }
                super.dispatch(client, protocol);
                CaughtDispatchFailure caught = caughtFailures.get();
                if (caught != null) {
                    caughtFailures.remove();
                    errCode = caught.errorCode();
                    activeFailure = caught.exception();
                    if (!outermost && cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(caught.exception())) {
                        // 跨 Handler 嵌套分发时将内层被 BaseHandler 吸收的未知运行时异常冒泡给最外层以触发自愈与案发现场固化
                        GLOBAL_BUBBLED_FAILURE.set(caught);
                    }
                    if (trace != null) {
                        trace.recordException(caught.exception());
                    } else if (hasExistingTrace) {
                        RequestTraceService.recordException(caught.exception());
                    }
                }
                if (outermost && (activeFailure == null
                        || !cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(activeFailure))) {
                    CaughtDispatchFailure bubbled = GLOBAL_BUBBLED_FAILURE.get();
                    if (bubbled != null) {
                        GLOBAL_BUBBLED_FAILURE.remove();
                        errCode = bubbled.errorCode();
                        activeFailure = bubbled.exception();
                    }
                }
            } catch (Throwable t) {
                caughtFailures.remove();
                thrown = t;
                activeFailure = t;
                if (trace != null) {
                    trace.recordException(t);
                } else if (hasExistingTrace) {
                    RequestTraceService.recordException(t);
                }
                cn.game.core.exception.LogicException le = cn.game.core.util.ExceptionHelper.findCause(t, cn.game.core.exception.LogicException.class);
                if (le != null) {
                    errCode = le.getErrorCode();
                } else {
                    errCode = cn.game.protocol.manual.ErrorMsgEnum.unknown.ID;
                }
                if (outermost && !cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(activeFailure)) {
                    CaughtDispatchFailure bubbled = GLOBAL_BUBBLED_FAILURE.get();
                    if (bubbled != null && cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(bubbled.exception())) {
                        GLOBAL_BUBBLED_FAILURE.remove();
                        activeFailure = bubbled.exception();
                    }
                }
                throw t;
            } finally {
                try {
                    try {
                        // 在 PlayerWriteGuard.Scope 关闭前及 LogContext/Trace 作用域内完成审计，对齐穿透异常与 BaseHandler 已捕获异常
                        Throwable observedFailure = (thrown != null
                                && cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(thrown))
                                ? thrown
                                : (activeFailure != null ? activeFailure : thrown);
                        cn.game.games.core.guard.RequestInvariantAuditor.endRequestAndVerify(auditSession, observedFailure);
                    } catch (Throwable verifyError) {
                        if (thrown == null && activeFailure != null && activeFailure != verifyError) {
                            verifyError.addSuppressed(activeFailure);
                        }
                        if (trace != null) {
                            trace.recordException(verifyError);
                        } else if (hasExistingTrace) {
                            RequestTraceService.recordException(verifyError);
                        }
                        if (thrown == null || thrown == verifyError) {
                            cn.game.core.exception.LogicException verifyLe = cn.game.core.util.ExceptionHelper.findCause(verifyError, cn.game.core.exception.LogicException.class);
                            if (verifyLe != null) {
                                errCode = verifyLe.getErrorCode();
                            } else {
                                errCode = cn.game.protocol.manual.ErrorMsgEnum.unknown.ID;
                            }
                        }
                        if (thrown != null && thrown != verifyError) {
                            // 若审计检出架构不变量违背而原异常并非架构不变量违背，必须优先重抛不变量错误防被 BaseHandler 按业务异常吞没
                            boolean verifyIsInvariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(verifyError) != null;
                            boolean thrownIsInvariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(thrown) != null;
                            if (verifyIsInvariant && !thrownIsInvariant) {
                                verifyError.addSuppressed(thrown);
                                activeFailure = verifyError;
                                throw verifyError;
                            }
                            if (thrown instanceof RuntimeException re) {
                                re.addSuppressed(verifyError);
                                activeFailure = re;
                                throw re;
                            }
                            if (thrown instanceof Error err) {
                                err.addSuppressed(verifyError);
                                activeFailure = err;
                                throw err;
                            }
                            verifyError.addSuppressed(thrown);
                        }
                        activeFailure = verifyError;
                        throw verifyError;
                    }
                } finally {
                    try {
                        stack = scopes.get();
                        if (stack != null) {
                            cn.game.core.guard.ArchitectureInvariantError firstInvariant = null;
                            while (stack.size() > depth) {
                                try {
                                    stack.pop().close();
                                } catch (Throwable closeErr) {
                                    cn.game.core.guard.ArchitectureInvariantError invariant =
                                            cn.game.core.guard.ArchitectureInvariantError.findInChain(closeErr);
                                    if (invariant != null) {
                                        log.error("关闭 PlayerWriteGuard.Scope 触发架构不变量违背 playerId={} cmd={}",
                                                playerId, protocol != null ? protocol.getMsgID() : 0, invariant);
                                        if (firstInvariant == null) {
                                            firstInvariant = invariant;
                                        } else if (firstInvariant != invariant) {
                                            firstInvariant.addSuppressed(invariant);
                                        }
                                    } else {
                                        log.error("关闭 PlayerWriteGuard.Scope 异常 playerId={} cmd={}",
                                                playerId, protocol != null ? protocol.getMsgID() : 0, closeErr);
                                    }
                                }
                            }
                            if (firstInvariant != null) {
                                if (activeFailure != null && activeFailure != firstInvariant) {
                                    firstInvariant.addSuppressed(activeFailure);
                                }
                                activeFailure = firstInvariant;
                                throw firstInvariant;
                            }
                        }
                    } finally {
                        if (stack != null && stack.isEmpty()) { scopes.remove(); }
                        if (depthPushed && depthStack != null && !depthStack.isEmpty()) { depthStack.pop(); }
                        if (depthStack != null && depthStack.isEmpty()) { entryDepths.remove(); }
                        if (prevCaught != null) {
                            caughtFailures.set(prevCaught);
                        } else {
                            caughtFailures.remove();
                        }
                        try {
                            cn.game.games.core.guard.PlayerFlightRecorder.finishRequest(flightScope, errCode, activeFailure);
                            if (outermost && activeFailure != null) {
                                cn.game.games.core.guard.PlayerFlightRecorder.recordObservedDispatchFailure(activeFailure);
                            }
                            if (outermost
                                    && activeFailure != null
                                    && msgId != PbProtocol.PlayerHeartbeatRequest_01000005
                                    && cn.game.games.net.game.helper.PlayerHelper.isUnexpectedRuntimeAnomaly(activeFailure)) {
                                String maskedMsg = LogContext.maskSensitiveText(String.valueOf(activeFailure.getMessage()));
                                cn.game.games.core.guard.PlayerFlightRecorder.preserveAnomalySnapshot(
                                        playerId,
                                        activeFailure.getClass().getSimpleName() + ": " + maskedMsg);
                                if (managedBySharedRegistry) {
                                    boolean noStandaloneWriteDuringRequest = cleanBeforeRequest
                                            && !cn.game.games.util.DAO.hasPendingWrites(playerId)
                                            && cn.game.games.util.DAO.standaloneWriteEpochFor(playerId) == initialDaoWriteEpoch
                                            && cn.game.games.util.DAO.currentThreadWriteEpoch() == initialThreadDaoWriteEpoch;
                                    cn.game.games.net.game.helper.PlayerHelper.handleUnexpectedProtocolException(
                                            existingPlayer,
                                            client,
                                            noStandaloneWriteDuringRequest,
                                            initialConfirmedVersion,
                                            activeFailure);
                                }
                            }
                        } catch (Throwable selfHealErr) {
                            log.error("请求收尾记录飞行轨迹或执行脏实例安全自愈异常 playerId={} cmd={}",
                                    playerId, msgId, selfHealErr);
                        }
                        if (trace != null) {
                            RequestTraceService.getInstance().endTrace(trace, errCode);
                        }
                        if (outermost) {
                            GLOBAL_BUBBLED_FAILURE.remove();
                        }
                        if (globalDepth == 0) {
                            GLOBAL_DISPATCH_DEPTH.remove();
                        } else {
                            GLOBAL_DISPATCH_DEPTH.set(globalDepth);
                        }
                    }
                }
            }
        }
    }

    @Override
    protected void onDispatchException(NetClient client, IProtocol<?> protocol, Exception exception, int errorCode) {
        if (exception != null) {
            caughtFailures.set(new CaughtDispatchFailure(exception, errorCode));
        }
    }

    @Override
    protected void beforeInvokerInvoke(NetClient client, IProtocol<?> protocol) {
        cn.game.games.core.guard.PlayerFlightRecorder.markInvokerEntered(client != null ? client.getPlayerId() : 0L);
        ArrayDeque<Integer> depthStack = entryDepths.get();
        if (depthStack == null || depthStack.isEmpty()) {
            return;
        }
        int depth = depthStack.peek();
        ArrayDeque<PlayerWriteGuard.Scope> curScopes = scopes.get();
        boolean writeGuardEntered = curScopes != null && curScopes.size() > depth;
        cn.game.games.core.guard.RequestInvariantAuditor.markInvokerEntered(writeGuardEntered);
    }
    /** 测试可注入独立协调器，不替换进程共享实例。 */
    protected PlayerWriteGuard.Scope beginWrite(Player player) { return PlayerWriteGuard.begin(player); }
    /** 异步业务回调按目标玩家重新投递，供协议入口共享。 */
    protected io.vertx.core.Future<Void> submitPlayerMutation(Player player, Runnable action) {
        return PlayerWriteGuard.submit(player, action);
    }
    /** 查找当前权威玩家。 */
    protected Player findPlayer(long id) { return PlayerManager.getInstance().getPlayer(id); }


	/** 
	 * 对应的业务功能,主要用来判断功能是否开启
	 * @return
	 */
	protected InitialUI getInitialUI() {
		return null;
	}
	@Override
	public boolean checkExt(NetClient client, IProtocol<?> protocol) {
		long playerId = client.getPlayerId();
		if (playerId <= 0) {
			return true;
		}
		Player player = findPlayer(playerId);
		if (player != null) {
            // 即使上次退出保存失败，仍允许心跳和再次进入退出保存通道。
            if (protocol.getMsgID() == PbProtocol.PlayerHeartbeatRequest_01000005
                    || protocol.getMsgID() == PbProtocol.PlayerLogoutRequest_01000003) { return true; }
			if (player.isIslogouting()) {
				client.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), ErrorMsgEnum.player_logouting.getId());
				return false;
			}
			if (getInitialUI() != null && !player.isFuncOpen(getInitialUI())) {
				client.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), ErrorMsgEnum.func_not_open.getId());
				return false;
			}
            // 心跳无聚合业务变化；退出属于保存恢复通道，不被写保护拦住。
            if (protocol.getMsgID() != PbProtocol.PlayerHeartbeatRequest_01000005
                    && protocol.getMsgID() != PbProtocol.PlayerLogoutRequest_01000003) {
                try {
                    PlayerWriteGuard.Scope scope = beginWrite(player);
                    ArrayDeque<PlayerWriteGuard.Scope> stack = scopes.get();
                    if (stack == null) {
                        stack = new ArrayDeque<>();
                        scopes.set(stack);
                    }
                    stack.push(scope);
                } catch (PlayerSaveCoordinator.SaveFailure failure) {
                    log.warn("玩家业务因保存风险被拒绝 playerId={}", playerId, failure);
                    if (client instanceof cn.game.games.net.client.GameClient gameClient) {
                        // 已通过needProcess，必须按队列内响应发送；队列外reject会抑制当前序号。
                        gameClient.sendProtocol(PbProtocol.PlayerErrorPush_01000099, protocol.getSeq(),
                                PlayerErrorPush_01000099.newBuilder().setError(failure.code).build().toByteArray(),
                                ErrorMsgEnum.system_overload.getId(), true);
                    } else { client.sendProtocol(PlayerErrorPush_01000099.getDefaultInstance(), ErrorMsgEnum.system_overload.getId()); }
                    return false;
                }
            }
        }
        return true;
    }

}
