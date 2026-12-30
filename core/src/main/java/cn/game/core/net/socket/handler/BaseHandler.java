package cn.game.core.net.socket.handler;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PostConstruct;

import org.apache.commons.lang.exception.ExceptionUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import cn.game.core.exception.LogicException;
import cn.game.core.net.client.NetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.util.ExceptionHelper;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.util.GameUtil;
import cn.game.util.HexUtil;
import cn.game.util.log.LogContext;

public abstract class BaseHandler implements Handler {

	protected Logger log = LoggerFactory.getLogger(this.getClass());

	@Autowired
	protected Dispatcher dispatcher;

	protected final PbProtocol protocolParser = PbProtocol.getInstance();

	protected final Map<Integer, Invoker> CMD_INVOKERS = new java.util.concurrent.ConcurrentHashMap<Integer, Invoker>();

	protected abstract void inititialize();

	protected abstract int getModule();

	/** 
	 * 是否应该处理当前协议的 额外的一些检查
	 * @param client
	 * @param protocol
	 * @return
	 */
	public boolean checkExt(NetClient client, IProtocol<?> protocol) {
		return true;
	}

	/**
	 * 即将实际进入业务 Invoker 执行前触发的扩展钩子。
	 * 仅在 {@code client.needProcess(protocol)} 与 {@code checkExt} 均通过后调用，重复 seq 缓存重放不会触发。
	 *
	 * @param client 当前请求连接
	 * @param protocol 已解码的请求协议
	 */
	protected void beforeInvokerInvoke(NetClient client, IProtocol<?> protocol) {
	}

	/**
	 * 协议处理期间捕获到未穿透异常（含业务异常与未知运行时异常）时触发的扩展通知钩子，
	 * 供子类记录飞行轨迹现场与执行脏内存实例自愈隔离。
	 *
	 * @param client 当前请求连接
	 * @param protocol 已解码的请求协议
	 * @param exception 捕获到的异常实例
	 * @param errorCode 映射后的出站错误码
	 */
	protected void onDispatchException(NetClient client, IProtocol<?> protocol, Exception exception, int errorCode) {
	}

	@PostConstruct
	public final void init() {
		this.dispatcher.put(getModule(), this);
		inititialize();
	}
	@Override
	public void dispatch(NetClient client, IProtocol<?> protocol) {
		if (protocol != null) {
			int cmd = protocol.getMsgID();
			int seq = protocol.getSeq();
			Invoker invoker = this.CMD_INVOKERS.get(cmd);
			if (invoker != null) {
				try {
					Object message = protocol.getData();
					if (client.needProcess(protocol) && this.checkExt(client, protocol)) {
						this.beforeInvokerInvoke(client, protocol);
						invoker.invoke(client, message);
						client.afterProcess(protocol);
					}
				}catch (Exception e) {
					cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(e);
					if (invariant != null) {
						log.error("协议处理捕获被包装的架构不变量违背，原样重抛 msgId={}", HexUtil.toHexString(protocol.getMsgID()), invariant);
						throw invariant;
					}
					int errorCode = ErrorMsgEnum.unknown.getId() ; 
					Object protocolData = protocol.getData();
					String safeData = protocolData != null ? LogContext.maskSensitiveText(String.valueOf(protocolData)) : "null";
					String errorMsg = client + "run msg:" + HexUtil.toHexString(protocol.getMsgID()) + " err" + "data:" + safeData; 
			        LogicException le = (e instanceof LogicException)
			                ? (LogicException) e
			                : ExceptionHelper.findCause(e, LogicException.class);
					if (le != null) {
						errorCode = le.getErrorCode();
						log.error(errorMsg + " ,errorcode: " + errorCode);
					}else {
						log.error(errorMsg, e);
					}
					var runMode = cn.game.core.base.ServerContext.getInstance().getRunMode();
					boolean isProd = runMode != null && runMode.isProduction();
					String pushError;
					if (le != null) {
						pushError = le.getMessage() != null ? le.getMessage() : "";
					} else if (isProd) {
						pushError = "";
					} else {
						pushError = e.getMessage() != null ? LogContext.maskSensitiveText(e.getMessage()) : e.getClass().getSimpleName();
					}
					this.onDispatchException(client, protocol, e, errorCode);
					client.sendProtocol(PlayerErrorPush_01000099.newBuilder()
							.setError(pushError)
							.build(), errorCode);
//					CompletableFuture.runAsync(() -> {
//						try {
//							MailUtil.reportException("玩家:" + client + "请求处理异常", ExceptionUtils.getFullStackTrace(e));
//						} catch (Exception e1) {
//							e1.printStackTrace();
//						}
//					});
				}
			} else {
				this.log.warn(String.format("No Invoker for cmd:[%d]", cmd));
			}
		}
	}

	public void putInvoker(int cmd, Invoker invoker) {
		if (this.CMD_INVOKERS.containsKey(cmd)) {
			throw new IllegalArgumentException(String.format("Error: cmd[%s] duplicated key[%s] ",
					new Object[] { Integer.toHexString(getModule()), HexUtil.toHexString(cmd) }));
		}

		this.CMD_INVOKERS.put(Integer.valueOf(cmd), invoker);
	}

	/**
	 * 获取当前处理器已注册命令字只读集合
	 *
	 * @return 不可变命令字集合
	 * @author shuyongqiang
	 */
	public Set<Integer> getRegisteredCmds() {
		return Collections.unmodifiableSet(new HashSet<>(this.CMD_INVOKERS.keySet()));
	}

}
