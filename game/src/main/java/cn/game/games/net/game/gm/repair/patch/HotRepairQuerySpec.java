package cn.game.games.net.game.gm.repair.patch;

import java.util.Collections;
import java.util.Map;

import cn.game.games.cache.entity.PlayerData;

/**
 * 可选只读筛查扩展 SPI：允许热补丁声明只读轻量摘要过滤规格（仅基于 PlayerData 标量字段，严禁写入或触发外部 IO）。
 * 返回结构限定 JDK 基础类型（Map/List/String/Number/Boolean），避免补丁自定义类泄漏至宿主缓存。
 *
 * @author shuyongqiang
 */
public interface HotRepairQuerySpec {

	/**
	 * 筛查规格唯一 ID
	 *
	 * @return 规格 ID
	 */
	String queryId();

	/**
	 * 筛查规格描述
	 *
	 * @return 描述文本
	 */
	String description();

	/**
	 * 声明式筛查条件 UI Schema（仅允许纯 JDK 基础类型）
	 *
	 * @return UI Schema Map
	 */
	default Map<String, Object> uiSchema() {
		return Collections.emptyMap();
	}

	/**
	 * 基于轻量标量摘要判断目标玩家是否命中候选集（严格只读、无副作用）
	 *
	 * @param playerData 玩家标量数据摘要（不含 modules BLOB）
	 * @param filterParams 筛查入参
	 * @return true 表示命中
	 */
	boolean matches(PlayerData playerData, Map<String, Object> filterParams);
}
