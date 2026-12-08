package cn.game.core.hotupdate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 代码热更新运行时全局状态与单调递增重定义代数（供 {@code RuntimeIdentityInventory} 与控制台状态查询共用）。
 * <p>
 * 参照 {@code WatchServiceManager.resourceVersion()} 设计：{@link #REDEFINE_GENERATION} 在每次成功执行
 * {@code redefineClasses}（包含正常热更与回滚）时严格单调递增且永不回退，确保严格运行身份模式不会因为回滚到旧字节码而被绕过，
 * 同时避免静态布尔位污染同 JVM 内后续新建的 {@code RuntimeIdentityInventory} 测试实例。
 * </p>
 *
 * @author shuyongqiang
 */
public final class HotUpdateRuntimeState {

	/**
	 * Agent 挂载状态枚举。
	 */
	public enum AttachStatus {
		NOT_CONFIGURED,
		PREMAIN_ACTIVE,
		ATTACHING,
		AGENTMAIN_ACTIVE,
		JAR_NOT_FOUND,
		ATTACH_FAILED
	}

	private static final AtomicReference<AttachStatus> STATUS = new AtomicReference<>(AttachStatus.NOT_CONFIGURED);
	private static final AtomicReference<String> ATTACH_MODE = new AtomicReference<>("NONE");
	private static final AtomicReference<String> AGENT_CLASS_NAME = new AtomicReference<>("");
	private static final AtomicReference<String> LAST_ERROR = new AtomicReference<>("");
	private static final AtomicLong ATTACHED_AT_EPOCH_MS = new AtomicLong(0L);
	private static final AtomicLong REDEFINE_GENERATION = new AtomicLong(0L);

	private HotUpdateRuntimeState() {
	}

	/**
	 * 获取当前进程累计成功执行的字节码重定义代数（含回滚，单调递增）。
	 *
	 * @return 当前重定义代数
	 */
	public static long redefineGeneration() {
		return REDEFINE_GENERATION.get();
	}

	/**
	 * 递增字节码重定义代数并返回新代数值。
	 *
	 * @return 递增后的重定义代数
	 */
	public static long incrementRedefineGeneration() {
		return REDEFINE_GENERATION.incrementAndGet();
	}

	public static AttachStatus getStatus() {
		return STATUS.get();
	}

	public static String getAttachMode() {
		return ATTACH_MODE.get();
	}

	public static String getAgentClassName() {
		return AGENT_CLASS_NAME.get();
	}

	public static String getLastError() {
		return LAST_ERROR.get();
	}

	public static long getAttachedAtEpochMs() {
		return ATTACHED_AT_EPOCH_MS.get();
	}

	public static void markNotConfigured() {
		STATUS.set(AttachStatus.NOT_CONFIGURED);
		ATTACH_MODE.set("NONE");
		AGENT_CLASS_NAME.set("");
		LAST_ERROR.set("");
		ATTACHED_AT_EPOCH_MS.set(0L);
	}

	public static void markPremainActive(String agentClassName, long attachedAtEpochMs) {
		STATUS.set(AttachStatus.PREMAIN_ACTIVE);
		ATTACH_MODE.set("PREMAIN");
		AGENT_CLASS_NAME.set(agentClassName != null ? agentClassName : "");
		LAST_ERROR.set("");
		ATTACHED_AT_EPOCH_MS.set(attachedAtEpochMs > 0L ? attachedAtEpochMs : System.currentTimeMillis());
	}

	public static void markAttaching(String detail) {
		STATUS.set(AttachStatus.ATTACHING);
		LAST_ERROR.set(detail != null ? detail : "");
	}

	public static void markAgentmainActive(String agentClassName, long attachedAtEpochMs) {
		STATUS.set(AttachStatus.AGENTMAIN_ACTIVE);
		ATTACH_MODE.set("AGENTMAIN");
		AGENT_CLASS_NAME.set(agentClassName != null ? agentClassName : "");
		LAST_ERROR.set("");
		ATTACHED_AT_EPOCH_MS.set(attachedAtEpochMs > 0L ? attachedAtEpochMs : System.currentTimeMillis());
	}

	public static void markJarNotFound(String detail) {
		STATUS.set(AttachStatus.JAR_NOT_FOUND);
		ATTACH_MODE.set("NONE");
		AGENT_CLASS_NAME.set("");
		LAST_ERROR.set(detail != null ? detail : "hotupdate-1.0.jar not found");
	}

	public static void markAttachFailed(String error) {
		STATUS.set(AttachStatus.ATTACH_FAILED);
		ATTACH_MODE.set("NONE");
		AGENT_CLASS_NAME.set("");
		LAST_ERROR.set(error != null ? error : "attach failed");
	}

	/**
	 * 仅重置 Agent 挂载状态字段（不重置单调递增的 {@code REDEFINE_GENERATION}），供单元测试隔离使用。
	 */
	public static void resetStatusForTest() {
		markNotConfigured();
	}

	/**
	 * 生成脱敏状态快照 Map（不包含任何本地物理路径）。
	 *
	 * @return 状态 Map
	 */
	public static Map<String, Object> snapshotMap() {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("attachStatus", STATUS.get().name());
		map.put("attachMode", ATTACH_MODE.get());
		map.put("agentClassName", AGENT_CLASS_NAME.get());
		map.put("attachedAtEpochMs", ATTACHED_AT_EPOCH_MS.get());
		map.put("lastError", LAST_ERROR.get());
		map.put("redefineGeneration", REDEFINE_GENERATION.get());
		return map;
	}
}
