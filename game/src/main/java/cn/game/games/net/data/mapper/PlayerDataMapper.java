package cn.game.games.net.data.mapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.annotations.Param;

import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.SimplePlayer;

public interface PlayerDataMapper {
	/**
	 * @mbg.generated
	 */
	int deleteByPrimaryKey(long playerId);

	/**
	 * @mbg.generated
	 */
	int insert(PlayerData row);

	/**
	 * @mbg.generated
	 */
	PlayerData selectByPrimaryKey(long playerId);

	/**
	 * @mbg.generated
	 */
	int updateByPrimaryKey(PlayerData row);

	/**
	 * @mbg.generated
	 */
	PlayerData selectByUkUidServerid(@Param("uid") long uid, @Param("serverId") String serverId);

	/**
	 * @mbg.generated
	 */
	int deleteByUkUidServerid(@Param("uid") long uid, @Param("serverId") String serverId);

	/**
	 * @mbg.generated
	 */
	List<PlayerData> selectAll();

	/**
	 * @mbg.generated
	 */
	List<PlayerData> getBatchOffset(@Param("offset") int offset, @Param("limit") int limit);

	/**
	 * @mbg.generated
	 */
	List<PlayerData> getBatchCursor(@Param("lastId") long lastId, @Param("limit") int limit);

	/**
	 * @mbg.generated
	 */
	long getTotal();

	/**
	 * @mbg.generated
	 */
	int insertBatch(List<PlayerData> records);

	/**
	 * @mbg.generated
	 */
	int deleteBatch(List<PlayerData> records);

	/**
	 * @mbg.generated
	 */
	int updateBatch(@Param("recordList") List<PlayerData> recordList);

	/**
	 * @mbg.generated
	 */
	Long getLastIdOfBatch(@Param("lastId") long lastId, @Param("limit") int limit);

	/**
	 * 根据主键动态更新指定字段 <p>通过Map参数指定要更新的字段名和对应的值，只更新Map中包含的字段</p>
	 * @param playerId  player_id（主键）
	 * @param params  要更新的字段Map，key为数据库字段名，value为新值
	 * @return  更新的记录数
	 * @note   1. 字段名必须与数据库列名一致 2. 字段值类型需要与数据库字段类型兼容 3. 主键字段不会被更新 4. 如果params为空或不包含任何有效字段，将不执行更新操作
	 * @mbg.generated
	 */
	int updateColumnsByPrimaryKey(@Param("playerId") long playerId,
			@Param("params") java.util.Map<String, Object> params);

	/**
	 * @mbg.generated
	 */
	int insertOrUpdate(PlayerData record);

	List<Player> selectPlayersByUid(Long uid);

	int discardPlayer(Long id);

	List<Long> selectAllId();

	Long selectOffLineTime(Long id);

	Long selectMaxId();

	SimplePlayer selectSimplePlayer(Long id);

	List<SimplePlayer> selectSimplePlayers(HashMap<String, Object> hashMap);

	List<SimplePlayer> searchPlayers(HashMap<String, Object> hashMap);

	List<SimplePlayer> selectSimplePlayersLimit(HashMap<String, Object> hashMap);

	Long selectIdByName(String name);

	/** 
	 * 更新某个玩家的公会信息
	 * @param playerId
	 * @param unionId
	 * @param unionName
	 * @return
	 */
	int updatePlayerUnion(@Param("playerId") long playerId, @Param("unionId") long unionId, @Param("unionName") String unionName);

	/**
	 * 运维检索专用的轻量主键查询（不读取 modules BLOB）
	 */
	PlayerData selectSummaryByPrimaryKey(@Param("playerId") long playerId);

	/**
	 * 生产环境受控精确检索（仅允许按 UID / 精确昵称 / 精确账号查询，禁止全表模糊扫描，不读取 modules BLOB）
	 */
	List<PlayerData> selectSummaryByExactMatch(@Param("uid") Long uid, @Param("name") String name,
			@Param("accountId") String accountId, @Param("limit") int limit);

	/**
	 * 非生产环境全库轻量模糊检索（按昵称或账号模糊匹配，按离线时间倒序，不读取 modules BLOB）
	 */
	List<PlayerData> searchSummaryFuzzy(@Param("keyword") String keyword, @Param("limit") int limit);

	/**
	 * 两步固定主键物理窗口切片游标 Step 1：仅走主键覆盖索引获取下一批物理 player_id 窗口（上限由调用方钳位 <= 200）
	 */
	List<Long> selectNextPlayerIdWindow(@Param("lastId") long lastId, @Param("windowSize") int windowSize);

	/**
	 * 两步固定主键物理窗口切片游标 Step 2：仅在 [minId, maxId] 物理主键区间内投影 Base_Column_List（严禁读取 modules BLOB）并应用结构化白名单标量过滤
	 */
	List<PlayerData> selectSummaryByIdWindow(
			@Param("minId") long minId,
			@Param("maxId") long maxId,
			@Param("serverId") String serverId,
			@Param("minLevel") Integer minLevel,
			@Param("maxLevel") Integer maxLevel,
			@Param("minVipLevel") Integer minVipLevel,
			@Param("maxVipLevel") Integer maxVipLevel,
			@Param("minFightPower") Integer minFightPower,
			@Param("maxFightPower") Integer maxFightPower,
			@Param("createDateFrom") String createDateFrom,
			@Param("createDateTo") String createDateTo,
			@Param("loginDateFrom") String loginDateFrom,
			@Param("loginDateTo") String loginDateTo,
			@Param("offlineTimeFrom") Long offlineTimeFrom,
			@Param("offlineTimeTo") Long offlineTimeTo,
			@Param("unionId") Long unionId,
			@Param("channelId") String channelId);

	/**
	 * @Description 执行一条sql语句
	 * @param sql
	 * @return
	 */
	List<Map> executeSql(@Param("sql") String sql);
}