package cn.game.games.net.game.gm.repair.patch;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import cn.game.games.cache.entity.Player;

/**
 * 生产受控热补丁修数算子 SPI 接口（父加载器持有，仅暴露 JDK 与宿主基础类型，避免补丁自定义类型泄漏进 Jackson 缓存）。
 * 所有补丁算子强制 supportsDryRun=true 且 globalScope=false（仅允许单玩家 playerId &gt; 0，纳入沙箱克隆与 PlayerWriteGuard 保护）。
 * 严禁补丁实现类自行启动后台线程或向宿主静态集合/ThreadLocal 注册引用。
 *
 * @author shuyongqiang
 */
public interface HotRepairPatch {

	/**
	 * 唯一修数算子 ID（必须匹配 ^[a-zA-Z0-9._-]{1,64}$，不得与内置算子及历史别名冲突）
	 *
	 * @return 算子 ID
	 */
	String repairId();

	/**
	 * 算子中文/业务描述
	 *
	 * @return 描述文本
	 */
	String description();

	/**
	 * 必填参数键名列表
	 *
	 * @return 参数键名列表
	 */
	List<String> requiredParams();

	/**
	 * 可选参数键名列表
	 *
	 * @return 参数键名列表
	 */
	List<String> optionalParams();

	/**
	 * 受影响模块简名列表（强制非空，避免快照采集退化为全模块扫描）
	 *
	 * @return 模块简名列表（如 DevelopModule、ItemModule）
	 */
	List<String> affectedModules();

	/**
	 * 声明式控制台 UI 表单 Schema（仅允许纯 JDK 基础类型：Map/List/String/Number/Boolean，
	 * 由宿主加载阶段递归深拷贝净化，严禁返回补丁自定义类防止 Metaspace 泄漏）
	 *
	 * @return 声明式 UI Schema Map（默认空 Map，100% 兼容既有二期补丁 JAR）
	 */
	default Map<String, Object> uiSchema() {
		return Collections.emptyMap();
	}

	/**
	 * 对单个目标玩家（DryRun 为沙箱克隆，真实执行在 PlayerWriteGuard 内）执行数据修复逻辑
	 *
	 * @param player 目标玩家实例
	 * @param params 已解析的入参 Map
	 * @return 本次修复结果摘要
	 * @throws Exception 业务校验或执行异常
	 */
	String apply(Player player, Map<String, Object> params) throws Exception;
}
