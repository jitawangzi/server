package cn.game.core.net.process;

import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;

import cn.game.core.base.ServerContext;
import cn.game.core.execute.TaskExecutorService;
import cn.game.core.execute.TaskSubmission;
import cn.game.core.execute.TaskNotExecutedException;
import cn.game.core.execute.RequestTiming;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.vertx.ServerClient;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.util.HexUtil;
import cn.game.util.log.LogContext;
import io.vertx.core.Future;

/** 将网络与 RPC 任务送入实体邮箱，并将开始前拒绝明确反馈到原调用者。 */
public class IdVirtualThreadProcessor extends AbstractProcessor {

	/** 保持生产单例延迟获取；测试或独立服务可注入自有执行器。 */
	private final Supplier<TaskExecutorService> executor;

	/** 使用现有全局执行服务，构造时不启动其后台资源。 */
	public IdVirtualThreadProcessor() {
		this.executor = TaskExecutorService::getInstance;
	}

	/** @param executor 本处理器使用的执行服务，close 时沿用原关闭契约 */
	public IdVirtualThreadProcessor(TaskExecutorService executor) {
		this.executor = () -> executor;
	}

	@Override
	public void process(final NetClient netClient, final IProtocol<?> protocol) {
		process(netClient.getPlayerId(), netClient, protocol);
	}

	@Override
	public void process(long objectId, Runnable task) {
		process(objectId, task, false);
	}
	
	@Override
	public void process(long objectId, Runnable task,boolean fast) {
		final LogContext.Snapshot callerSnap = LogContext.capture();
		processAsync(objectId, task, fast).onFailure(failure -> {
			try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
				log.error("Task failed for {}", objectId, failure);
			}
		});
	}

	@Override
	public Future<Void> processAsync(long objectId, Runnable task, boolean fast) {
		final LogContext.Snapshot callerSnap = LogContext.capture();
		Runnable wrappedTask = callerSnap.isEmpty() ? task : () -> {
			try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
				task.run();
			}
		};
		TaskSubmission<Void> submission = executor.get().submitTaskWithResult(objectId, wrappedTask, fast, "processor task");
		return submission.result().recover(failure -> Future.failedFuture(submission.hasStarted()
				? Processor.executionFailure(objectId, failure) : new TaskNotExecutedException(failure)));
	}

	@Override
	public void process(long objectId, NetClient netClient, IProtocol<?> protocol) {
		if (!netClient.beginProtocolSubmission(protocol)) { return; }
		RequestTiming timing = RequestTiming.start(protocol.getMsgID());
		final String headerTraceId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_TRACE_ID) : null;
		final String effectiveTraceId = (headerTraceId != null && !headerTraceId.isBlank())
				? headerTraceId.trim()
				: (LogContext.currentTraceId() != null ? LogContext.currentTraceId() : LogContext.newTraceId());
		final String headerPlayerId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_PLAYER_ID) : null;
		final String headerAccountId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_ACCOUNT_ID) : null;
		final String headerServerId = netClient instanceof ServerClient sc ? sc.getHeader(LogContext.HDR_SERVER_ID) : null;
		final String effectiveServerId = (headerServerId != null && !headerServerId.isBlank())
				? headerServerId
				: ServerContext.getInstance().getServerId();
		final String normHeaderPlayerId = (headerPlayerId != null && !headerPlayerId.isBlank()) ? headerPlayerId.trim() : null;
		final String effectivePlayerId = objectId > 0 ? Long.toString(objectId) : normHeaderPlayerId;
		final String effectiveAccountId = (objectId > 0 && normHeaderPlayerId != null && !normHeaderPlayerId.equals(effectivePlayerId))
				? null : headerAccountId;
		final String msgIdHex = protocol.getMsgID() != 0 ? HexUtil.toHexString(protocol.getMsgID()) : null;
		final String msgName = protocol.getData() != null ? protocol.getData().getClass().getSimpleName() : protocol.getClass().getSimpleName();
		Future<Void> execution;
		try {
			execution = processAsync(objectId, () -> {
				try (LogContext.Scope logScope = LogContext.pushFromHeaders(effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, msgIdHex, msgName)) {
					timing.run(netClient, protocol.getSeq(), () -> super.process(netClient, protocol));
				} finally { timing.finished(false); }
			}, false);
		} catch (RuntimeException | Error failure) {
			try (LogContext.Scope logScope = LogContext.pushFromHeaders(effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, msgIdHex, msgName)) {
				log.error("Network submission failed before returning a result for {}", objectId, failure);
			}
			netClient.endProtocolSubmission(protocol);
			timing.finished(true);
			throw failure;
		}
		execution.onComplete(result -> {
			try (LogContext.Scope logScope = LogContext.pushFromHeaders(effectiveTraceId, effectivePlayerId, effectiveAccountId, effectiveServerId, msgIdHex, msgName)) {
				try {
					if (result.failed()) {
						Throwable failure = result.cause();
						log.warn("Network task failed for {}, message {}", objectId, protocol.getMsgID(), failure);
						if (failure instanceof TaskNotExecutedException) {
							timing.finished(true);
							// 登记保留至拒绝发送结束，防止同序号重入先执行成功再收到旧拒绝。
							netClient.rejectProtocol(protocol, ErrorMsgEnum.system_overload.getId());
						}
					}
				} catch (RuntimeException replyFailure) {
					log.error("Network rejection reply failed for {}, message {}", objectId, protocol.getMsgID(), replyFailure);
				} finally {
					netClient.endProtocolSubmission(protocol);
				}
			}
		});
	}

	@Override
	public <T> T process(long objectId, Callable<T> supplier) {
		final LogContext.Snapshot callerSnap = LogContext.capture();
		Callable<T> wrappedSupplier = callerSnap.isEmpty() ? supplier : () -> {
			try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
				return supplier.call();
			}
		};
		try {
			return executor.get().executeAndAwait(objectId, wrappedSupplier,false,"", 10000);
		} catch (Exception e) {
			try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
				log.error("Callable failed for {}", objectId, e);
			}
			throw new RuntimeException("Error processing callable for objectId: " + objectId, e);
		}
	}
	

	@Override
	public <T, R> Future<T> process(long objectId, Callable<R> supplier, Function<R, Future<T>> mapper) {
		final LogContext.Snapshot callerSnap = LogContext.capture();
		Callable<R> wrappedSupplier = callerSnap.isEmpty() ? supplier : () -> {
			try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
				return supplier.call();
			}
		};
		Future<R> execute = executor.get().execute(objectId, wrappedSupplier,false,"", 10000);
		if (mapper != null) {
			Function<R, Future<T>> wrappedMapper = callerSnap.isEmpty() ? mapper : r -> {
				try (LogContext.Scope logScope = callerSnap.attachForEntity(objectId)) {
					return mapper.apply(r);
				}
			};
			return execute.compose(wrappedMapper);
		}
		return execute.map(r -> (T) r) ; 
	}
	
	@Override
	public void close() {
		executor.get().close();
	}
}
