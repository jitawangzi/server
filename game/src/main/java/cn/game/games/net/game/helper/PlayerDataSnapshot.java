package cn.game.games.net.game.helper;

import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.util.JsonUtil;
import cn.game.util.CborSnappyUtil;
import cn.game.core.execute.TimingMetrics;

/**
 * 封存一次玩家聚合表写入的全部 Mapper 参数，避免异步读取混入后续在线状态。
 * 当前映射值仅含基本类型和 String；模块图通过完整带类型 JSON 隔离。
 * 新增映射字段或可变类型须同步复制策略及 Mapper 覆盖测试，不负责跨次写入保序。
 */
final class PlayerDataSnapshot {
    /** 只随本次 Mapper 参数传递观测标量，不改变 PlayerData 持久字段或模块 JSON 格式。 */
    private static final class MeasuredData extends PlayerData {
        /** 封存时读取；回调线程不再访问在线模块。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private PaymentCapacityMonitor.Sample capacity;
        /** 与同一奖励快照绑定的完成正文，不改变 Mapper 或模块 JSON。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private PaymentDedupStore.Completion durablePayment;
    }
    /** 工具类不创建实例。 */
    private PlayerDataSnapshot() {}

    /**
     * 在玩家所属串行执行上下文捕获参数；调用期间不得并发修改在线数据或模块。
     * 成功捕获后同步释放在线对象的旧 JSON，返回对象仅交给本次 DAO，提交后不得改写。
     * @param player 模块已初始化、当前由调用方持有执行权的玩家
     * @return 与在线对象分离的 Mapper 参数，不表示数据库已提交
     */
    static PlayerData capture(Player player) {
        if (!cn.game.core.guard.MailboxExecutionScope.shouldBind()) {
            return captureInternal(player);
        }
        try {
            return cn.game.core.guard.MailboxExecutionScope.callWithExemption(
                    cn.game.core.guard.ExemptionReason.SAVE_SNAPSHOT,
                    () -> captureInternal(player));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(PlayerDataSnapshot.class).warn("捕获玩家保存快照异常 playerId={}",
                    player != null ? player.getPlayerId() : 0L, e);
            throw new RuntimeException("捕获玩家保存快照异常", e);
        }
    }

    private static PlayerData captureInternal(Player player) {
        PlayerData source = player.getData();
        source.beforeSave();

        // 在序列化压缩之前拦截损坏的模块内存态，避免脏状态静默刷入快照且不提前释放 source.modules
        cn.game.core.base.RunMode runMode = cn.game.core.base.ServerContext.getInstance().getRunMode();
        if (runMode != null && !runMode.isProduction() && !runMode.isPressure()) {
            cn.game.games.core.guard.RequestInvariantAuditor.verifyModuleInvariants(
                    player,
                    cn.game.core.guard.GuardEnforcementMode.resolveRequestMode(runMode),
                    "PLAYER_DATA_SNAPSHOT",
                    0);
        }

        TimingMetrics.Span serialization = TimingMetrics.start(TimingMetrics.Stage.SNAPSHOT);
        byte[] modules;
        boolean serialized = false;
        try { modules = CborSnappyUtil.compress(player.getModules()); serialized = true; }
        finally { serialization.end(serialized ? TimingMetrics.Outcome.SUCCESS : TimingMetrics.Outcome.FAILURE); }

        // 显式覆盖 insert 与 updateByPrimaryKey 实际读取的字段，不克隆整个玩家对象。
        MeasuredData snapshot = new MeasuredData();
        snapshot.setPlayerId(source.getPlayerId());
        snapshot.setUid(source.getUid());
        snapshot.setChannelId(source.getChannelId());
        snapshot.setDeviceId(source.getDeviceId());
        snapshot.setAccountId(source.getAccountId());
        snapshot.setIsGm(source.getIsGm());
        snapshot.setServerId(source.getServerId());
        snapshot.setGender(source.getGender());
        snapshot.setName(source.getName());
        snapshot.setRegion(source.getRegion());
        snapshot.setExp(source.getExp());
        snapshot.setLevel(source.getLevel());
        snapshot.setVipExpTotal(source.getVipExpTotal());
        snapshot.setVipLevel(source.getVipLevel());
        snapshot.setFightPower(source.getFightPower());
        snapshot.setHead(source.getHead());
        snapshot.setHeadFrame(source.getHeadFrame());
        snapshot.setImage(source.getImage());
        snapshot.setChatBox(source.getChatBox());
        snapshot.setCreateDate(source.getCreateDate());
        snapshot.setLoginDate(source.getLoginDate());
        snapshot.setOfflineTime(source.getOfflineTime());
        snapshot.setRefreshMonth(source.getRefreshMonth());
        snapshot.setRefreshWeek(source.getRefreshWeek());
        snapshot.setRefreshDay(source.getRefreshDay());
        snapshot.setRefreshFiveDay(source.getRefreshFiveDay());
        snapshot.setTitle(source.getTitle());
        snapshot.setUnionId(source.getUnionId());
        snapshot.setUnionName(source.getUnionName());
        snapshot.setCombat(source.getCombat());
        snapshot.setDay(source.getDay());
        snapshot.setGameTime(source.getGameTime());
        snapshot.setModules(modules);

        // 只携带当前发货附件，不扫描历史订单；正文与本次实际封存的热订单必须相同。
        var playerModule = player.getPlayerModule();
        if (playerModule != null && playerModule.getDurablePayment() != null) {
            var completion = playerModule.getDurablePayment();
            if (completion.claim().intent().playerId() != snapshot.getPlayerId()
                    || !completion.proof().equals(JsonUtil.toJsonString(
                            playerModule.getPayItems(completion.claim().intent().orderId())))) {
                throw new IllegalStateException("PAYMENT_DURABLE_SNAPSHOT_MISMATCH");
            }
            snapshot.durablePayment = completion;
        }

        // 复用唯一序列化结果，只在保存边界读 HashMap.size，不在支付请求上全扫订单。
        try {
            var module = player.getPlayerModule();
            if (module != null) {
                snapshot.capacity = new PaymentCapacityMonitor.Sample(source.getPlayerId(), module.retainedPaymentOrderCount(),
                        PaymentCapacityMonitor.bytes(modules));
            }
        } catch (Throwable failure) {
            cn.game.core.guard.ArchitectureInvariantError invariant =
                    cn.game.core.guard.ArchitectureInvariantError.findInChain(failure);
            if (invariant != null) {
                org.slf4j.LoggerFactory.getLogger(PlayerDataSnapshot.class)
                        .error("保存快照容量采样触发架构不变量违背 playerId={} code={}",
                                source.getPlayerId(), invariant.getInvariantCode(), invariant);
                throw invariant;
            }
            PaymentCapacityMonitor.reportFailure(failure);
        }

        // JSON 已由本次参数独占；异步完成或超时后都不能再清理任何提交对象。
        source.setModules(null);
        return snapshot;
    }

    /** @param data 原封存参数 @return 捕获标量；手工或非聚合保存没有容量观测 */
    static PaymentCapacityMonitor.Sample capacity(PlayerData data) {
        return data instanceof MeasuredData measured ? measured.capacity : null;
    }

    /** @param data 本次封存参数 @return 同事务凭证附件，普通保存为 null */
    static PaymentDedupStore.Completion durablePayment(PlayerData data) {
        return data instanceof MeasuredData measured ? measured.durablePayment : null;
    }
}
