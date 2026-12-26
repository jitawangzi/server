package cn.game.games.net.game.gm.acceptance;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.net.game.gm.proto.VirtualGameClient;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.account.Account;
import cn.game.util.DateUtil;
import cn.game.util.ObjUtil;

/**
 * 沙盒执行守卫与隔离核心门禁 (DC-01, DC-02, DC-03)
 * 统一管理自动化验收沙盒玩家生命周期、副作用静默标记与条件破障开关。
 *
 * @author shuyongqiang
 */
public class SandboxExecutionGuard {

    private static final Logger log = LoggerFactory.getLogger(SandboxExecutionGuard.class);

    /** 线程级副作用静默上下文，用于阻断全局跑马灯广播、排行榜Redis写入与DAO分表写入 */
    private static final ThreadLocal<Boolean> SANDBOX_MUTED_SCOPE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 处于条件豁免破障状态的沙盒玩家集合 (仅用于 MATRIX_SCAN 模式) */
    private static final Set<Long> CONDITION_BYPASS_PLAYERS = ConcurrentHashMap.newKeySet();

    /**
     * 判断当前线程是否处于沙盒副作用静默作用域
     *
     * @return true表示处于静默状态
     */
    public static boolean isSandboxThreadMuted() {
        return Boolean.TRUE.equals(SANDBOX_MUTED_SCOPE.get());
    }

    /**
     * 设置当前线程的沙盒副作用静默状态
     *
     * @param muted true开启静默，false恢复常规
     */
    public static void setSandboxThreadMuted(boolean muted) {
        if (muted) {
            SANDBOX_MUTED_SCOPE.set(Boolean.TRUE);
        } else {
            SANDBOX_MUTED_SCOPE.remove();
        }
    }

    /**
     * 判断指定玩家当前是否开启了全量配表扫描条件豁免破障
     *
     * @param playerId 玩家ID
     * @return true表示开启破障
     */
    public static boolean isConditionBypassEnabled(long playerId) {
        return PlayerSaveCoordinator.isSandboxPlayerId(playerId) && CONDITION_BYPASS_PLAYERS.contains(playerId);
    }

    /**
     * 开启或关闭指定玩家的配表扫描条件豁免破障
     *
     * @param playerId 玩家ID
     * @param enable true开启，false关闭
     */
    public static void enableConditionBypass(long playerId, boolean enable) {
        if (enable) {
            CONDITION_BYPASS_PLAYERS.add(playerId);
        } else {
            CONDITION_BYPASS_PLAYERS.remove(playerId);
        }
    }

    /**
     * 检查当前DAO写操作方法是否应该被静默旁路
     *
     * @param method 方法名
     * @param args DAO调用参数（用于在跨服或异步工作线程上识别沙盒实体）
     * @return true表示应旁路直接返回空成功Future
     */
    public static boolean shouldBypassDaoMethod(String method, Object... args) {
        return shouldBypassDaoMethod((Class<?>) null, method, args);
    }

    /**
     * 按 Mapper 类型与参数检查当前 DAO 写操作方法是否应该被静默旁路。
     * 传入 {@code mapperClass} 时，仅对公会相关 Mapper 按 {@link #SANDBOX_GUILD_IDS} 匹配数值主键，避免跨表主键碰撞误拦。
     *
     * @param mapperClass Mapper 接口类型（可为 null，兼容既有无 Mapper 签名）
     * @param method 方法名
     * @param args DAO调用参数（用于在跨服或异步工作线程上识别沙盒实体）
     * @return true表示应旁路直接返回空成功Future
     */
    public static boolean shouldBypassDaoMethod(Class<?> mapperClass, String method, Object... args) {
        if (method == null) {
            return false;
        }
        // 复用审计器的读写前缀单一口径；对未识别自定义方法维持 Fail-Safe 旁路防止沙盒误写生产库
        boolean isWriteMethod = cn.game.games.core.guard.RequestInvariantAuditor.isKnownWriteDaoMethod(method)
                || !cn.game.games.core.guard.RequestInvariantAuditor.isKnownReadDaoMethod(method);
        if (!isWriteMethod) {
            return false;
        }
        if (isSandboxThreadMuted()) {
            return true;
        }
        if (args != null) {
            for (Object arg : args) {
                if (isSandboxEntity(mapperClass, arg)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 记录由沙盒玩家创建的跨服沙盒公会ID，确保即便公会改名或触发定时保存也能被 DAO 旁路识别 */
    private static final Set<Long> SANDBOX_GUILD_IDS = ConcurrentHashMap.newKeySet();
    /** 按沙盒玩家维度索引其关联的沙盒公会 ID，在释放沙盒玩家时同步回收防内存泄漏 */
    private static final java.util.Map<Long, Set<Long>> SANDBOX_PLAYER_GUILDS = new ConcurrentHashMap<>();
    /** 沙盒公会 ID -> 归属沙盒玩家 ID 反向索引，确保 unregisterSandboxGuild 同步回收 SANDBOX_PLAYER_GUILDS */
    private static final java.util.Map<Long, Long> SANDBOX_GUILD_OWNER = new ConcurrentHashMap<>();
    /** 跨服活动沙盒专用 scopeKey 固定清单（与自动化验收套件隔离战区一致） */
    private static final Set<String> SANDBOX_ACTIVITY_SCOPE_KEYS = Set.of("group_9999", "group_9998", "group_9997");
    /** 记录沙盒跨服活动实例 UID，确保 deleteByPrimaryKey(activityUid) 异步/跨服线程也能精准旁路 */
    private static final Set<Long> SANDBOX_ACTIVITY_UIDS = ConcurrentHashMap.newKeySet();
    /** 容器递归识别沙盒实体的最大嵌套深度上限（配合环路保护防 StackOverflowError） */
    private static final int MAX_ENTITY_SCAN_DEPTH = 8;

    private static boolean isGuildMapper(Class<?> mapperClass) {
        if (mapperClass == null) {
            return false;
        }
        String simpleName = mapperClass.getSimpleName();
        return simpleName.contains("Guild") || simpleName.contains("Union");
    }

    private static boolean isActivityMapper(Class<?> mapperClass) {
        if (mapperClass == null) {
            return false;
        }
        return mapperClass.getSimpleName().contains("Activity");
    }

    /**
     * 判断跨服活动 {@code scopeKey / serverId} 是否属于验收沙盒战区。
     *
     * @param scopeKey 活动作用域键（{@code GameActivity#getServerId()}）
     * @return true 表示沙盒活动作用域
     */
    public static boolean isSandboxActivityScope(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return false;
        }
        return SANDBOX_ACTIVITY_SCOPE_KEYS.contains(scopeKey) || scopeKey.startsWith("sandbox_");
    }

    /**
     * 显式登记由沙盒玩家创建的跨服公会 ID（供跨服公会创建入口与沙盒 DAO 旁路协同使用）。
     *
     * @param sandboxPlayerId 创建者沙盒玩家 ID（<= 0 时仅记录 guildId）
     * @param guildId 沙盒公会 ID
     */
    public static void recordSandboxGuild(long sandboxPlayerId, long guildId) {
        if (guildId <= 0L) {
            return;
        }
        SANDBOX_GUILD_IDS.add(guildId);
        if (sandboxPlayerId > 0L) {
            SANDBOX_GUILD_OWNER.put(guildId, sandboxPlayerId);
            SANDBOX_PLAYER_GUILDS.computeIfAbsent(sandboxPlayerId, ignored -> ConcurrentHashMap.newKeySet()).add(guildId);
        }
    }

    /**
     * 注销已解散的跨服沙盒公会 ID，并同步清理归属玩家索引防止内存长期滞留。
     *
     * @param guildId 已解散的公会 ID
     */
    public static void unregisterSandboxGuild(long guildId) {
        if (guildId <= 0L) {
            return;
        }
        SANDBOX_GUILD_IDS.remove(guildId);
        Long ownerPid = SANDBOX_GUILD_OWNER.remove(guildId);
        if (ownerPid != null) {
            Set<Long> owned = SANDBOX_PLAYER_GUILDS.get(ownerPid);
            if (owned != null) {
                owned.remove(guildId);
                if (owned.isEmpty()) {
                    SANDBOX_PLAYER_GUILDS.remove(ownerPid, owned);
                }
            }
        }
    }

    /**
     * 判断指定公会 ID 是否属于已登记的沙盒公会。
     *
     * @param guildId 公会 ID
     * @return true 表示沙盒公会
     */
    public static boolean isSandboxGuildId(long guildId) {
        return guildId > 0L && SANDBOX_GUILD_IDS.contains(guildId);
    }

    /**
     * 登记沙盒跨服活动实例 UID（用于 deleteByPrimaryKey 等按主键写入的异步旁路）。
     *
     * @param activityUid 跨服活动 UID
     */
    public static void recordSandboxActivityUid(long activityUid) {
        if (activityUid > 0L) {
            SANDBOX_ACTIVITY_UIDS.add(activityUid);
        }
    }

    /**
     * 注销已清理的沙盒跨服活动实例 UID。
     *
     * @param activityUid 跨服活动 UID
     */
    public static void unregisterSandboxActivityUid(long activityUid) {
        if (activityUid > 0L) {
            SANDBOX_ACTIVITY_UIDS.remove(activityUid);
        }
    }

    private static void cleanupSandboxGuilds(Player player, long sandboxPlayerId) {
        Set<Long> ownedGuildIds = SANDBOX_PLAYER_GUILDS.remove(sandboxPlayerId);
        if (ownedGuildIds != null && !ownedGuildIds.isEmpty()) {
            SANDBOX_GUILD_IDS.removeAll(ownedGuildIds);
            for (Long gid : ownedGuildIds) {
                if (gid != null) {
                    SANDBOX_GUILD_OWNER.remove(gid);
                }
            }
        }
        if (player != null) {
            try {
                cn.game.games.net.game.module.guild.GuildModule guildModule = player.getGuildModule();
                if (guildModule != null && guildModule.getGuildId() > 0L) {
                    unregisterSandboxGuild(guildModule.getGuildId());
                }
            } catch (Throwable t) {
                cn.game.core.guard.ArchitectureInvariantError invariant =
                        cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
                if (invariant != null) {
                    throw invariant;
                }
                log.warn("清理沙盒玩家关联公会 ID 缓存失败: playerId={}", sandboxPlayerId, t);
            }
        }
    }

    private static boolean isSandboxEntity(Class<?> mapperClass, Object arg) {
        return isSandboxEntity(mapperClass, arg, 0, null);
    }

    private static boolean isSandboxEntity(
            Class<?> mapperClass,
            Object arg,
            int depth,
            java.util.IdentityHashMap<Object, Boolean> visited) {
        if (arg == null || depth > MAX_ENTITY_SCAN_DEPTH) {
            return false;
        }
        if (arg instanceof Number num) {
            long val = num.longValue();
            if (PlayerSaveCoordinator.isSandboxPlayerId(val)) {
                return true;
            }
            if (isGuildMapper(mapperClass) && SANDBOX_GUILD_IDS.contains(val)) {
                return true;
            }
            return isActivityMapper(mapperClass) && SANDBOX_ACTIVITY_UIDS.contains(val);
        }
        if (arg instanceof PlayerData pd) {
            return PlayerSaveCoordinator.isSandboxPlayerId(pd.getPlayerId());
        }
        if (arg instanceof cn.game.games.cache.entity.FriendApplication fa) {
            return PlayerSaveCoordinator.isSandboxPlayerId(fa.getPlayerId())
                    || PlayerSaveCoordinator.isSandboxPlayerId(fa.getApplyPlayerId());
        }
        if (arg instanceof cn.game.games.cache.entity.Friend fr) {
            return PlayerSaveCoordinator.isSandboxPlayerId(fr.getPlayerId())
                    || PlayerSaveCoordinator.isSandboxPlayerId(fr.getFriendId());
        }
        if (arg instanceof cn.game.games.cache.entity.GameActivity ga) {
            if (isSandboxActivityScope(ga.getServerId())) {
                recordSandboxActivityUid(ga.getId());
                return true;
            }
            return ga.getId() > 0L && SANDBOX_ACTIVITY_UIDS.contains(ga.getId());
        }
        if (arg instanceof cn.game.games.cache.entity.GuildJoin gj) {
            // 严禁在此按 gj.getGuildId() 反向登记 SANDBOX_GUILD_IDS，防止沙盒玩家关联真实公会时永久毒化真实公会持久化
            return PlayerSaveCoordinator.isSandboxPlayerId(gj.getPlayerId());
        }
        if (arg instanceof cn.game.games.cache.entity.UnionApplication ua) {
            if (ua.getPlayerId() != null && PlayerSaveCoordinator.isSandboxPlayerId(ua.getPlayerId())) {
                return true;
            }
            return ua.getUnionId() != null && SANDBOX_GUILD_IDS.contains(ua.getUnionId());
        }
        if (arg instanceof cn.game.games.cache.entity.GuildData gd) {
            if (gd.getId() > 0 && SANDBOX_GUILD_IDS.contains(gd.getId())) {
                return true;
            }
            // 仅在当前线程确属沙盒玩家邮箱作用域（ownerPid > 0）时才允许按"沙盒"前缀兜底登记，杜绝真实公会误杀与 ownerPid=0 无法回收泄漏
            Long currentPid = cn.game.core.guard.MailboxExecutionScope.currentEntityId();
            if (gd.getName() != null && gd.getName().startsWith("沙盒")
                    && currentPid != null && PlayerSaveCoordinator.isSandboxPlayerId(currentPid)) {
                recordSandboxGuild(currentPid, gd.getId());
                return true;
            }
            return false;
        }
        if (arg instanceof Iterable<?> || arg instanceof Object[] || arg instanceof java.util.Map<?, ?>) {
            java.util.IdentityHashMap<Object, Boolean> seen = visited != null ? visited : new java.util.IdentityHashMap<>();
            if (seen.put(arg, Boolean.TRUE) != null) {
                return false;
            }
            try {
                boolean hasSandbox = false;
                boolean hasRealDbEntity = false;
                if (arg instanceof Iterable<?> iterable) {
                    boolean allNonNullAreLong = true;
                    boolean hasSandboxLong = false;
                    boolean hasRealPositiveLong = false;
                    for (Object item : iterable) {
                        if (item != null && !(item instanceof Long)) {
                            allNonNullAreLong = false;
                        }
                        boolean itemSandbox = isSandboxEntity(mapperClass, item, depth + 1, seen);
                        if (itemSandbox) {
                            hasSandbox = true;
                            if (item instanceof Long) {
                                hasSandboxLong = true;
                            }
                        } else if (item instanceof cn.game.games.cache.base.DbEntity) {
                            hasRealDbEntity = true;
                        } else if (item instanceof Long l && l > 0L) {
                            hasRealPositiveLong = true;
                        }
                        if (hasSandbox && hasRealDbEntity) {
                            throw new IllegalStateException("禁止在单次批量 DAO 写入中混入沙盒实体与真实玩家实体 mapper="
                                    + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                        }
                    }
                    if (allNonNullAreLong && hasSandboxLong && hasRealPositiveLong) {
                        throw new IllegalStateException("禁止在单次批量主键集合中混入沙盒 ID 与真实主键 ID mapper="
                                + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                    }
                    return hasSandbox;
                }
                if (arg instanceof Object[] arr) {
                    boolean typedLongArray = arr instanceof Long[];
                    boolean hasSandboxLong = false;
                    boolean hasRealPositiveLong = false;
                    for (Object item : arr) {
                        boolean itemSandbox = isSandboxEntity(mapperClass, item, depth + 1, seen);
                        if (itemSandbox) {
                            hasSandbox = true;
                            if (typedLongArray && item instanceof Long) {
                                hasSandboxLong = true;
                            }
                        } else if (item instanceof cn.game.games.cache.base.DbEntity) {
                            hasRealDbEntity = true;
                        } else if (typedLongArray && item instanceof Long l && l > 0L) {
                            hasRealPositiveLong = true;
                        }
                        if (hasSandbox && hasRealDbEntity) {
                            throw new IllegalStateException("禁止在单次批量 DAO 写入中混入沙盒实体与真实玩家实体 mapper="
                                    + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                        }
                    }
                    // 仅对显式 Long[] 批量主键数组触发混合 ID 快速失败，保留 Object[] 复合主键（如 {sandboxPid, friendId}）兼容
                    if (typedLongArray && hasSandboxLong && hasRealPositiveLong) {
                        throw new IllegalStateException("禁止在单次批量主键数组中混入沙盒 ID 与真实主键 ID mapper="
                                + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                    }
                    return hasSandbox;
                }
                java.util.Map<?, ?> map = (java.util.Map<?, ?>) arg;
                boolean allNonNullKeysAreLong = !map.isEmpty();
                boolean hasSandboxLongKey = false;
                boolean hasRealPositiveLongKey = false;
                for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
                    Object key = entry.getKey();
                    Object val = entry.getValue();
                    if (key != null && !(key instanceof Long)) {
                        allNonNullKeysAreLong = false;
                    }
                    boolean keySandbox = isSandboxEntity(mapperClass, key, depth + 1, seen);
                    boolean valSandbox = isSandboxEntity(mapperClass, val, depth + 1, seen);
                    if (keySandbox || valSandbox) {
                        hasSandbox = true;
                    }
                    if (keySandbox && key instanceof Long) {
                        hasSandboxLongKey = true;
                    } else if (!keySandbox && key instanceof Long l && l > 0L) {
                        hasRealPositiveLongKey = true;
                    }
                    if ((!keySandbox && key instanceof cn.game.games.cache.base.DbEntity)
                            || (!valSandbox && val instanceof cn.game.games.cache.base.DbEntity)) {
                        hasRealDbEntity = true;
                    }
                    if (hasSandbox && hasRealDbEntity) {
                        throw new IllegalStateException("禁止在单次批量 DAO 写入中混入沙盒实体与真实玩家实体 mapper="
                                + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                    }
                }
                // 仅对全 Long 键 Map（如 Map<Long, Score>）触发混合主键快速失败，保留 Map<String, Object> MyBatis 参数表兼容
                if (allNonNullKeysAreLong && hasSandboxLongKey && hasRealPositiveLongKey) {
                    throw new IllegalStateException("禁止在单次批量主键映射中混入沙盒 ID 与真实主键 ID mapper="
                            + (mapperClass != null ? mapperClass.getSimpleName() : "unknown"));
                }
                return hasSandbox;
            } finally {
                seen.remove(arg);
            }
        }
        return false;
    }

    private static void registerLiveClusterRouting(Player player) {
        if (player == null) {
            return;
        }
        long pid = player.getPlayerId();
        try {
            String serverId = ServerContext.getInstance().getServerId();
            if (cn.game.core.net.vertx.VxHolder.vertx != null
                    && cn.game.util.RedisUtil.getRedis() != null
                    && serverId != null && !serverId.isBlank()) {
                String idKey = cn.game.core.cache.id.IdCache.generateRedisKey(cn.game.core.cache.id.DistributedObjectType.PLAYER, pid);
                // 强制覆盖刷新当前沙盒玩家所在 GameServer 节点路由，防止跨节点重启后 initServerId 因旧键存在而静默失败
                cn.game.util.RedisUtil.set(idKey, serverId);
                cn.game.core.cache.id.IdCache.initServerId(cn.game.core.cache.id.DistributedObjectType.PLAYER, pid);
                cn.game.games.core.SimplePlayer simplePlayer = new cn.game.games.core.SimplePlayer(player);
                cn.game.core.cache.RedisLocalCache.getInstance().put(cn.game.core.cache.CacheType.PLAYER_SIMPLE.key(pid), simplePlayer);
            }
        } catch (Throwable t) {
            log.warn("注册沙盒玩家跨服路由与SimplePlayer缓存警告: playerId={}", pid, t);
        }
    }

    /**
     * 清理沙盒玩家在真实集群 Redis 中的跨服路由与 SimplePlayer 缓存
     *
     * @param pid 沙盒玩家ID
     */
    public static void unregisterLiveClusterRouting(long pid) {
        try {
            if (cn.game.core.net.vertx.VxHolder.vertx != null
                    && cn.game.util.RedisUtil.getRedis() != null
                    && ServerContext.getInstance().getServerId() != null) {
                String redisKey = cn.game.core.cache.id.IdCache.generateRedisKey(cn.game.core.cache.id.DistributedObjectType.PLAYER, pid);
                cn.game.util.RedisUtil.delete(redisKey);
                String simpleKey = cn.game.core.cache.CacheType.PLAYER_SIMPLE.key(pid);
                cn.game.core.cache.RedisLocalCache.getInstance().deleteAsync(simpleKey);
                cn.game.util.RedisUtil.delete(simpleKey);
            }
        } catch (Throwable t) {
            log.warn("清理沙盒玩家跨服路由缓存失败: playerId={}", pid, t);
        }
    }

    /**
     * 获取或创建专用的沙盒免落盘测试玩家（默认模块号为0）
     *
     * @param preferredPlayerId 期望的玩家ID
     * @return 沙盒角色
     */
    public static Player acquireSandboxPlayer(long preferredPlayerId) {
        return acquireSandboxPlayer(preferredPlayerId, 0);
    }

    /**
     * 获取或创建专用的沙盒免落盘测试玩家
     *
     * @param preferredPlayerId 期望的玩家ID，若小于沙盒起始号段则自动分配
     * @param moduleId 当前执行的模块号
     * @return 已完全初始化、挂载虚拟客户端并注册在内存管理器中的沙盒角色
     */
    public static Player acquireSandboxPlayer(long preferredPlayerId, int moduleId) {
        if (cn.game.games.net.game.gm.GmSecurityPolicy.currentRunMode().isProduction()) {
            throw new cn.game.core.exception.LogicException(cn.game.protocol.manual.ErrorMsgEnum.production_gm_not_allow.getId(), "生产环境严禁创建或获取沙盒测试角色");
        }
        long effectiveId = preferredPlayerId >= PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN
                ? preferredPlayerId
                : PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN + Math.max(1L, (long) moduleId);
        Long currentEntityId = cn.game.core.guard.MailboxExecutionScope.currentEntityId();
        if (currentEntityId == null || currentEntityId.longValue() != effectiveId) {
            try {
                return cn.game.core.guard.MailboxExecutionScope.callWithEntity(
                        effectiveId,
                        () -> acquireSandboxPlayerInternal(effectiveId, moduleId));
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                log.warn("获取沙盒玩家异常 effectiveId={} moduleId={}", effectiveId, moduleId, e);
                throw new RuntimeException("获取沙盒玩家异常", e);
            }
        }
        return acquireSandboxPlayerInternal(effectiveId, moduleId);
    }

    private static Player acquireSandboxPlayerInternal(long effectiveId, int moduleId) {
        Player existing = PlayerManager.getInstance().getPlayer(effectiveId);
        if (existing != null) {
            existing.setOnline(true);
            existing.setIslogouting(false);
            if (existing.getGameClient() == null || !existing.getGameClient().isActive()) {
                existing.setGameClient(new VirtualGameClient(effectiveId));
            }
            cn.game.games.net.game.manager.GameClientManager.getInstance().addGameClientPlayer(existing.getGameClient());
            if (existing.getAccount() == null) {
                Account defaultAccount = new Account();
                defaultAccount.sdkPayChannel = "0010";
                defaultAccount.platform = 1;
                defaultAccount.version = "";
                defaultAccount.openid = "sandbox_openid_" + effectiveId;
                existing.setAccount(defaultAccount);
            }
            registerLiveClusterRouting(existing);
            return existing;
        }

        PlayerData data = new PlayerData();
        ObjUtil.setDefaultValue(data);
        data.setPlayerId(effectiveId);
        data.setUid(effectiveId);
        data.setAccountId("sandbox_" + effectiveId);
        data.setName("Sandbox_" + moduleId);
        String serverId = ServerContext.getInstance().getServerId();
        data.setServerId(serverId != null ? serverId : "1");
        data.setLevel(100);
        data.setVipLevel(14);
        data.setRefreshDay(DateUtil.getDay());
        String nowStr = DateUtil.getTimeByPattern(new java.util.Date(), DateUtil.pattern_en);
        data.setCreateDate(nowStr);
        data.setLoginDate(nowStr);

        Player player = new Player(data);
        Account account = new Account();
        account.sdkPayChannel = "0010";
        account.platform = 1;
        account.version = "";
        account.openid = "sandbox_openid_" + effectiveId;
        player.setAccount(account);

        try {
            player.initPlayerModule();
        } catch (Throwable t) {
            cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                log.error("沙盒角色初始化模块触发架构不变量违背: playerId={} code={}", effectiveId, invariant.getInvariantCode(), invariant);
                throw invariant;
            }
            log.warn("沙盒角色初始化模块警告: playerId={}", effectiveId, t);
        }

        player.setOnline(true);
        player.setIslogining(false);
        player.setIslogouting(false);
        VirtualGameClient vClient = new VirtualGameClient(effectiveId);
        player.setGameClient(vClient);
        cn.game.games.net.game.manager.GameClientManager.getInstance().addGameClientPlayer(vClient);

        PlayerManager.getInstance().initAdd(player);

        ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
        registerLiveClusterRouting(player);

        return player;
    }

    /**
     * 释放并销毁沙盒玩家内存对象
     *
     * @param player 待清理的沙盒角色
     */
    public static void releaseSandboxPlayer(Player player) {
        if (player == null) {
            return;
        }
        long pid = player.getPlayerId();
        Long currentEntityId = cn.game.core.guard.MailboxExecutionScope.currentEntityId();
        if (currentEntityId == null || currentEntityId.longValue() != pid) {
            cn.game.core.guard.MailboxExecutionScope.runWithEntity(pid, () -> releaseSandboxPlayerInternal(player, pid));
            return;
        }
        releaseSandboxPlayerInternal(player, pid);
    }

    private static void releaseSandboxPlayerInternal(Player player, long pid) {
        enableConditionBypass(pid, false);
        unregisterLiveClusterRouting(pid);
        cn.game.core.guard.ArchitectureInvariantError firstInvariant = null;
        try {
            cleanupSandboxGuilds(player, pid);
        } catch (Throwable t) {
            cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                log.error("清理沙盒玩家关联公会 ID 触发架构不变量违背: playerId={} code={}", pid, invariant.getInvariantCode(), invariant);
                firstInvariant = invariant;
            } else {
                log.warn("清理沙盒玩家关联公会 ID 失败: playerId={}", pid, t);
            }
        }
        try {
            if (player.getGameClient() != null) {
                cn.game.games.net.game.manager.GameClientManager.getInstance().removeGameClient(player.getGameClient(), cn.game.core.net.client.LogoutType.ServerClose);
            }
        } catch (Throwable t) {
            cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                log.error("从客户端管理器删除沙盒连接触发架构不变量违背: playerId={} code={}", pid, invariant.getInvariantCode(), invariant);
                if (firstInvariant == null) {
                    firstInvariant = invariant;
                } else if (firstInvariant != invariant) {
                    firstInvariant.addSuppressed(invariant);
                }
            } else {
                log.warn("从客户端管理器删除沙盒连接失败: playerId={}", pid, t);
            }
        }
        try {
            player.cancelAllTimer();
        } catch (Throwable t) {
            cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                log.error("取消沙盒角色定时器触发架构不变量违背: playerId={} code={}", pid, invariant.getInvariantCode(), invariant);
                if (firstInvariant == null) {
                    firstInvariant = invariant;
                } else if (firstInvariant != invariant) {
                    firstInvariant.addSuppressed(invariant);
                }
            } else {
                log.warn("取消沙盒角色定时器失败: playerId={}", pid, t);
            }
        }
        try {
            PlayerManager.getInstance().deletePlayer(player);
        } catch (Throwable t) {
            cn.game.core.guard.ArchitectureInvariantError invariant = cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
            if (invariant != null) {
                log.error("从玩家管理器删除沙盒角色触发架构不变量违背: playerId={} code={}", pid, invariant.getInvariantCode(), invariant);
                if (firstInvariant == null) {
                    firstInvariant = invariant;
                } else if (firstInvariant != invariant) {
                    firstInvariant.addSuppressed(invariant);
                }
            } else {
                log.warn("从玩家管理器删除沙盒角色失败: playerId={}", pid, t);
            }
        }
        if (firstInvariant != null) {
            throw firstInvariant;
        }
    }
}
