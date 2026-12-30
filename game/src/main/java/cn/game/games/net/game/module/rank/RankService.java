package cn.game.games.net.game.module.rank;

import static java.util.stream.Collectors.toList;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.redisson.api.BatchResult;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RScoredSortedSetAsync;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.ScoredEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.cache.RedisLocalCache;
import cn.game.core.process.OffsetBatchQuery;
import cn.game.core.task.SchedulerService;
import cn.game.core.util.BatchQueryUtil;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.log.GameLogger;
import cn.game.games.net.cross.guild.SimpleGuild;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.ServerHelper;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.mail.MailRankInfo;
import cn.game.games.net.game.module.mail.MailType;
import cn.game.protocol.generated.config.DaShengNPCConfig;
import cn.game.protocol.generated.config.RankConfig;
import cn.game.protocol.generated.config.RankRewardConfig;
import cn.game.protocol.generated.enume.RankType;
import cn.game.protocol.generated.manager.DaShengNPCManager;
import cn.game.protocol.generated.manager.RankManager;
import cn.game.protocol.generated.manager.RankRewardManager;
import cn.game.protocol.protobuf.BaseMsg;
import cn.game.util.BinarySearchUtil;
import cn.game.util.DateUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.LuaScriptUtil;
import cn.game.util.RedisUtil;
import io.vertx.core.Future;

/**
 * 排行榜服务类，提供了各种操作排行榜的方法。
 * 2024年9月6日 下午8:53:27
 * @author SYQ
 */
public class RankService {
	private static final Logger log = LoggerFactory.getLogger(RankService.class);

	private static final RankService INSTANCE = new RankService();
    // 次要分数精度系数：5.0E-9 (0.000000005)
    // 作用：将秒级的时间差压缩到小数点后9位，防止溢出整数部分
    private static final double TIME_PRECISION_FACTOR = 5.0E-9;
    // 2030-01-01 00:00:00 UTC 的秒级时间戳 (作为基准结束时间)
    private static final long BASE_END_TIME_SECONDS = 1893427200L;
    // 安全分数上限：2000万
    // 原因：double 的精度有限，当整数部分超过约 2250万时，小数点后9位的精度会丢失，导致时间排序失效
    private static final long MAX_SAFE_INTEGER_SCORE = 20000000L;
	private static final int DEFAULT_PAGE_SIZE = 50;

	private RankService() {
	}

	public static RankService getInstance() {
		return INSTANCE;
	}

	/**
	 * 根据服务器ID和排行榜类型生成Redis键。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @return Redis键
	 */
	public String getKey(String serverId, RankType type) {
		return CacheType.SET_RANK.key("{" + serverId + "}", type.name());
	}

    /**
     * 计算合成后的 Double 分数
     * 统一了计算逻辑，避免重复代码
     *
     * @param primaryScore 主分数 (游戏得分)
     * @param timeDelta    时间差 (基准时间 - 当前时间)
     * @return 合成后的 Redis 分数
     */
    private double calculateCombinedScore(long primaryScore, long timeDelta) {
        // 1. 安全检查：如果分数超过 2000万，打印警告日志
        if (primaryScore > MAX_SAFE_INTEGER_SCORE) {
            log.warn("警告: 玩家分数 [{}] 超过了安全精度阈值 [{}]。时间排序可能不再准确！",
                    primaryScore, MAX_SAFE_INTEGER_SCORE);
        }

        // 2. 计算合成逻辑：将次要时间小数位严格钳制在 [0.0, 0.999999999]，杜绝负次要分倒扣 1 分或超大次要分进位污染主分
        double fraction = timeDelta <= 0L ? 0.0 : Math.min(timeDelta * TIME_PRECISION_FACTOR, 0.999999999);
        return primaryScore + fraction;
    }

    
    private double calculateTimeFraction(long nowSeconds) {
        long timeDelta = Math.max(0L, BASE_END_TIME_SECONDS - nowSeconds);
        double fraction = timeDelta * TIME_PRECISION_FACTOR;
        if (fraction < 0.0) {
            return 0.0;
        }
        return Math.min(fraction, 0.999999999);
    }

    /**
     * 同步设置玩家分数
     * 自动计算当前时间作为排序依据
     *
     * @param serverId     服务器ID
     * @param type         排行榜类型
     * @param playerId     玩家ID
     * @param primaryScore 主要分数
     */
    public void setScore(String serverId, RankType type, long playerId, long primaryScore) {
        if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId) || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return;
        }
        // 计算时间差：2030年 - 当前秒（下界钳位 >= 0 防止 2030 年后负小数位导致 floor 少 1 分）
        long nowSeconds = DateUtil.currentTimeSeconds();
        long timeDelta = Math.max(0L, BASE_END_TIME_SECONDS - nowSeconds);

        // 调用核心计算逻辑
        double combinedScore = calculateCombinedScore(primaryScore, timeDelta);

        RScoredSortedSet<Long> rank = getRankSet(serverId, type);
        rank.add(combinedScore, playerId);
    }

    /**
     * 异步设置玩家分数（仅主要分数）
     * 最常用的方法：自动使用当前时间计算“先到先得”
     *
     * @param serverId 服务器ID
     * @param type     排行榜类型
     * @param playerId 玩家ID
     * @param score    分数
     * @return 异步操作的Future
     */
    public CompletionStage<Boolean> setScoreAsync(String serverId, RankType type, long playerId, long score) {
        // 获取当前秒数
        long nowSeconds = DateUtil.currentTimeSeconds();
        // 计算时间差作为次要权重（下界钳位 >= 0）
        long timeDelta = Math.max(0L, BASE_END_TIME_SECONDS - nowSeconds);

        return setScoreAsyncInternal(serverId, type, playerId, score, timeDelta);
    }

    /**
     * 异步设置玩家分数（主要分数 + 自定义次要权重）
     * 注意：这里的 secondaryScore 在你的上下文中通常就是 timeDelta
     *
     * @param serverId       服务器ID
     * @param type           排行榜类型
     * @param playerId       玩家ID
     * @param primaryScore   主要分数
     * @param secondaryScore 次要分数 (在这里通常指：基准时间 - 达成时间)
     * @return 异步操作的Future
     */
    public CompletionStage<Boolean> setScoreAsync(String serverId, RankType type, long playerId, long primaryScore, long secondaryScore) {
        return setScoreAsyncInternal(serverId, type, playerId, primaryScore, secondaryScore);
    }
    
    /**
     * 内部私有实现：执行真正的 Redis 异步写入
     */
    private CompletionStage<Boolean> setScoreAsyncInternal(String serverId, RankType type, long playerId, long primaryScore, long secondaryScore) {
        if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId) || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return java.util.concurrent.CompletableFuture.completedFuture(true);
        }
        // 统一计算
        double combinedScore = calculateCombinedScore(primaryScore, secondaryScore);
        
        RScoredSortedSet<Long> rank = getRankSet(serverId, type);
        return rank.addAsync(combinedScore, playerId).whenComplete((result, ex) -> {
            // 异常处理优化：ex 不为空说明有错
            if (ex != null) {
                log.error("setScoreAsync 失败: serverId={}, type={}, playerId={}, score={}", 
                          serverId, type, playerId, primaryScore, ex);
            } else {
                // 正常日志 (建议仅在调试模式开启，防止生产环境日志过多)
                if (log.isDebugEnabled()) {
                    log.debug("setScoreAsync 成功: playerId={}, combinedScore={}", playerId, combinedScore);
                }
            }
        });
    }
    

	/**
	 * 单条原子分数调整描述（支持缺失初始化底分、下限钳位与时间小数位权重）。
	 *
	 * @param serverId 逻辑服 ID
	 * @param type 排行榜类型
	 * @param playerId 玩家或机器人 ID
	 * @param delta 整数分增量（可为负）
	 * @param defaultInitScore 成员不存在时的默认初始底分
	 * @param minScore 最低整数分数下限
	 */
	public record ScoreAdjustment(String serverId, RankType type, long playerId, long delta, long defaultInitScore, long minScore) {
	}

	/**
	 * 批量通过 Lua 脚本原子增减多个排行榜成员分数（单次管道提交，支持缺失底分初始化、下限钳位与时间小数位权重）。
	 *
	 * @param adjustments 分数调整列表
	 * @return 与入参顺序一致的更新后整数分数数组（被沙盒跳过或 Redis 未初始化时为 0）
	 */
	public long[] adjustScoresBatch(List<ScoreAdjustment> adjustments) {
		cn.game.core.util.AsyncUtils.checkEventLoop();
		if (adjustments == null || adjustments.isEmpty()) {
			return new long[0];
		}
		long[] results = new long[adjustments.size()];
		if (RedisUtil.getRedis() == null || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return results;
		}
		long nowSeconds = DateUtil.currentTimeSeconds();
		double timeFraction = calculateTimeFraction(nowSeconds);
		String timeFractionStr = Double.toString(timeFraction);

		List<Integer> activeIndices = new ArrayList<>(adjustments.size());
		List<List<Object>> batchedKeys = new ArrayList<>(adjustments.size());
		List<Object[]> batchedValues = new ArrayList<>(adjustments.size());
		for (int i = 0; i < adjustments.size(); i++) {
			ScoreAdjustment adj = adjustments.get(i);
			if (adj == null || adj.playerId() <= 0L
					|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(adj.playerId())) {
				continue;
			}
			activeIndices.add(i);
			batchedKeys.add(List.of(getKey(adj.serverId(), adj.type())));
			batchedValues.add(new Object[] {
					String.valueOf(adj.playerId()),
					String.valueOf(adj.delta()),
					String.valueOf(adj.defaultInitScore()),
					String.valueOf(adj.minScore()),
					timeFractionStr
			});
		}
		if (activeIndices.isEmpty()) {
			return results;
		}
		long timeoutSec = Math.max(5L, cn.game.util.Config.remoteCallTimeOut);
		List<Object> rawResults = cn.game.core.util.AsyncUtils.await(
				Future.fromCompletionStage(LuaScriptUtil.executeLuaScriptBatchAsync(
						LuaScriptUtil.LuaScript.ZSET_ADJUST_SCORE,
						org.redisson.client.codec.StringCodec.INSTANCE,
						batchedKeys,
						batchedValues)),
				timeoutSec,
				TimeUnit.SECONDS);
		if (rawResults == null || rawResults.size() != activeIndices.size()) {
			throw new IllegalStateException("adjustScoresBatch result size mismatch: expected="
					+ activeIndices.size() + ", actual=" + (rawResults == null ? -1 : rawResults.size()));
		}
		for (int i = 0; i < activeIndices.size(); i++) {
			Object raw = rawResults.get(i);
			if (raw == null) {
				throw new IllegalStateException("adjustScoresBatch received null element at index=" + i);
			}
			long scoreVal;
			if (raw instanceof Number num) {
				scoreVal = num.longValue();
			} else {
				scoreVal = (long) Double.parseDouble(raw.toString());
			}
			results[activeIndices.get(i)] = scoreVal;
		}
		return results;
	}

	/**
	 * 单次管道幂等初始化指定玩家在多个榜单中的初始分（仅当成员不存在时执行 {@code ZADD NX}，重跑不叠加）。
	 *
	 * @param serverId 逻辑服 ID
	 * @param playerId 玩家 ID
	 * @param initScore 初始整数分
	 * @param types 目标排行榜类型数组
	 */
	public void initScoresIfAbsentBatch(String serverId, long playerId, long initScore, RankType... types) {
		if (types == null || types.length == 0 || playerId <= 0L
				|| RedisUtil.getRedis() == null
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		long timeDelta = Math.max(0L, BASE_END_TIME_SECONDS - DateUtil.currentTimeSeconds());
		double combinedScore = calculateCombinedScore(initScore, timeDelta);
		RBatch batch = RedisUtil.getRedis().createBatch();
		for (RankType type : types) {
			if (type == null) {
				continue;
			}
			RScoredSortedSetAsync<Long> rankSet = batch.getScoredSortedSet(getKey(serverId, type), LongCodec.INSTANCE);
			rankSet.addIfAbsentAsync(combinedScore, playerId);
		}
		batch.execute();
	}

	/**
	 * 增加或减少玩家某排行分数
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param playerId 玩家ID
	 * @param score 更新的分数，正数为增加，负数为减少
	 * @return 返回更新后的最终分数
	 */
	public double updateScore(String serverId, RankType type, long playerId, long score) {
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId) || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return 0.0;
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.addScore(playerId, score);
	}

	/**
	 * 异步增加或减少玩家某排行分数
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param playerId 玩家ID
	 * @param score 更新的分数，正数为增加，负数为减少
	 * @return 返回更新后的最终分数
	 */
	public CompletionStage<Double> updateScoreAsync(String serverId, RankType type, long playerId, long score) {
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId) || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return java.util.concurrent.CompletableFuture.completedFuture(0.0);
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.addScoreAsync(playerId, score);
	}
	
	/**
	 * 批量增加或减少一组玩家的排行榜分数 (同步)
	 * <p>
	 * 将所有玩家的分数更新命令打包，一次性发送给Redis执行。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param playerIds 玩家ID集合
	 * @param score 要增加或减少的分数 (正数为增加，负数为减少)
	 */
	public void batchUpdateScore(String serverId, RankType type, Collection<Long> playerIds, long score) {
	    if (playerIds == null || playerIds.isEmpty()
	            || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
	        return;
	    }
	    List<Long> filteredIds = new ArrayList<>(playerIds.size());
	    for (Long playerId : playerIds) {
	        if (playerId != null && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
	            filteredIds.add(playerId);
	        }
	    }
	    if (filteredIds.isEmpty()) {
	        return;
	    }
	    String rankKey = getKey(serverId, type);
	    
	    // 1. 从Redisson客户端创建RBatch实例
	    RBatch batch = RedisUtil.getRedis().createBatch();
	    
	    // 2. 从batch实例中获取异步的ScoredSortedSet
	    // 在批处理模式下，所有命令都使用其异步接口
	    RScoredSortedSetAsync<Long> rankSet = batch.getScoredSortedSet(rankKey, LongCodec.INSTANCE);

	    // 3. 将所有更新分数的命令添加到batch中
	    for (Long playerId : filteredIds) {
	        // 这里调用的是异步方法，但它不会立即执行，而是被添加到批处理队列中
	        rankSet.addScoreAsync(playerId, score);
	    }
	    // 4. 同步执行批处理中的所有命令
	    // Redisson会将队列中的所有命令一次性发送到Redis
	    batch.execute();
	}

	/**
	 * 异步批量增加或减少一组玩家的排行榜分数
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param playerIds 玩家ID集合
	 * @param score 要增加或减少的分数 (正数为增加，负数为减少)
	 * @return 返回一个RFuture，当批量操作完成时，可以通过它获取结果
	 */
	public RFuture<BatchResult<?>> batchUpdateScoreAsync(String serverId, RankType type, Collection<Long> playerIds, long score) {
	    // 1. 先检查空集合与沙盒静默上下文并过滤沙盒玩家，避免无谓创建 RBatch 或离线空 Redis 下 NPE
	    if (playerIds == null || playerIds.isEmpty()
	            || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
	        return RedisUtil.getRedis() != null ? RedisUtil.getRedis().createBatch().executeAsync() : null;
	    }
	    List<Long> filteredIds = new ArrayList<>(playerIds.size());
	    for (Long playerId : playerIds) {
	        if (playerId != null && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
	            filteredIds.add(playerId);
	        }
	    }
	    if (filteredIds.isEmpty()) {
	        return RedisUtil.getRedis() != null ? RedisUtil.getRedis().createBatch().executeAsync() : null;
	    }

	    // 2. 创建 RBatch 并添加真实玩家命令
	    RBatch batch = RedisUtil.getRedis().createBatch();
	    String rankKey = getKey(serverId, type);
	    RScoredSortedSetAsync<Long> rankSet = batch.getScoredSortedSet(rankKey, LongCodec.INSTANCE);

	    for (Long playerId : filteredIds) {
	        rankSet.addScoreAsync(playerId, score);
	    }
	    // 3. 异步执行批处理
	    return batch.executeAsync();
	}

	/**
	 * 获取排行榜前N名的玩家信息。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param n 获取的玩家数量
	 * @return 前N名玩家的排行信息列表
	 */
	public List<RankEntry> getTopN(String serverId, RankType type, int n) {
		if (n <= 0) {
			return Collections.emptyList();
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		Collection<ScoredEntry<Long>> entrys = rank.entryRangeReversed(0, n - 1);
		return convertToRankEntries(entrys, 1, n);
	}

	/**
	 * 异步获取排行榜前N名的玩家信息。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param n 获取的玩家数量
	 * @return 异步操作的Future，包含前N名玩家的RankEntry集合
	 */
	public CompletionStage<List<RankEntry>> getTopNAsync(String serverId, RankType type, int n) {
		if (n <= 0) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.entryRangeReversedAsync(0, n - 1).thenApply(entrys -> convertToRankEntries(entrys, 1, n));
	}
	
	/**
	 * 将 Redisson 返回的 entries 转换为 RankEntry，名次从 startRank 开始递增。
	 */
	public List<RankEntry> convertToRankEntriesByStartRank(Collection<ScoredEntry<Long>> entries, int startRank) {
	    int rank = Math.max(1, startRank);
	    List<RankEntry> result = new ArrayList<>(entries.size());
	    for (ScoredEntry<Long> e : entries) {
	        result.add(new RankEntry(rank++, e.getValue(), (long) e.getScore().doubleValue()));
	    }
	    return result;
	}

	/**
	 * 获取排行榜指定名次区间的玩家信息（包含端点），按名次从高到低。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param startRank 起始名次（1-based，>=1）
	 * @param endRank 结束名次（1-based，>= startRank）
	 * @return 指定区间的排行信息列表
	 */
	public List<RankEntry> getRange(String serverId, RankType type, int startRank, int endRank) {
	    return getRange(getKey(serverId, type), startRank, endRank);
	}

	public List<RankEntry> getRange(String rankKey, int startRank, int endRank) {
	    if (startRank < 1 || endRank < startRank) {
	        return Collections.emptyList();
	    }
	    RScoredSortedSet<Long> rank = getRankSet(rankKey);

	    int fromIndex = startRank - 1; // 0-based
	    int toIndex = endRank - 1;     // 0-based

	    Collection<ScoredEntry<Long>> entries = rank.entryRangeReversed(fromIndex, toIndex);
	    return convertToRankEntriesByStartRank(entries, startRank);
	}
	/**
	 * 异步获取排行榜指定名次区间的玩家信息（包含端点），按名次从高到低。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param startRank 起始名次（1-based，>=1）
	 * @param endRank 结束名次（1-based，>= startRank）
	 * @return 异步操作的Future，包含指定区间的RankEntry集合
	 */
	public CompletionStage<List<RankEntry>> getRangeAsync(String serverId, RankType type, int startRank, int endRank) {
	    if (startRank < 1 || endRank < startRank) {
	        return CompletableFuture.completedFuture(Collections.emptyList());
	    }
	    RScoredSortedSet<Long> rank = getRankSet(serverId, type);

	    int fromIndex = startRank - 1;
	    int toIndex = endRank - 1;

	    return rank.entryRangeReversedAsync(fromIndex, toIndex)
	               .thenApply(entries -> convertToRankEntriesByStartRank(entries, startRank));
	}
	/**
	 * 按 1-based 名次同步获取指定排名的玩家信息，显式消除与按 {@code long playerId} 查询的重载歧义。
	 *
	 * @param serverId 服务器 ID
	 * @param type 排行榜类型
	 * @param rankId 排名（>= 1）
	 * @return 排行条目，超界或为空时返回 null
	 */
	public RankEntry getRankEntryByRank(String serverId, RankType type, int rankId) {
		return getRankEntry(serverId, type, rankId);
	}

	/**
	 * 同步获取指定排名的玩家信息（1-based 排名，不存在时返回 null）。
	 *
	 * @param serverId 服务器 ID
	 * @param type 排行榜类型
	 * @param rankId 排名（>= 1）
	 * @return 排行条目，超界或为空时返回 null
	 */
	public RankEntry getRankEntry(String serverId, RankType type, int rankId) {
		if (rankId < 1) {
			return null;
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		List<RankEntry> list = convertToRankEntries(rank.entryRangeReversed(rankId - 1, rankId - 1), rankId);
		return list.isEmpty() ? null : list.get(0);
	}

	/**
	 * 异步获取指定排名的玩家信息。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param rankId 排名
	 * @return 异步操作的Future，包含指定排名的玩家信息
	 */
	public CompletionStage<RankEntry> getRankEntryAsync(String serverId, RankType type, int rankId) {
		if (rankId < 1) {
			return CompletableFuture.completedFuture(null);
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.entryRangeReversedAsync(rankId - 1, rankId - 1)
				.thenApply(entrys -> convertToRankEntries(entrys, rankId))
				.thenApply(list -> list.isEmpty() ? null : list.get(0));
	}

	/**
	 * 同步获取排行榜末尾最多 N 名玩家信息（保持真实名次）。
	 *
	 * @param serverId 服务器 ID
	 * @param type 排行榜类型
	 * @param n 期望数量
	 * @return 末尾排行条目列表
	 */
	public List<RankEntry> getLastN(String serverId, RankType type, int n) {
		if (n <= 0) {
			return Collections.emptyList();
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		int size = rank.size();
		if (size <= 0) {
			return Collections.emptyList();
		}
		int actualN = Math.min(n, size);
		int startIndex = size - actualN;
		int endIndex = size - 1;
		Collection<ScoredEntry<Long>> entries = rank.entryRangeReversed(startIndex, endIndex);
		List<RankEntry> rankEntries = new ArrayList<>(entries.size());
		int rankBegin = startIndex + 1;
		for (ScoredEntry<Long> entry : entries) {
			rankEntries.add(new RankEntry(rankBegin++, entry.getValue(), (long) entry.getScore().doubleValue()));
		}
		return rankEntries;
	}
	/**
	 * 异步获取排行榜的最后N个玩家信息（排名最低的玩家）。
	 *
	 * @param serverId 服务器ID
	 * @param type 排行榜类型
	 * @param n 获取的玩家数量
	 * @return 异步操作的Future，包含最后N个玩家信息
	 */
	public CompletionStage<List<RankEntry>> getLastNAsync(String serverId, RankType type, int n) {
		if (n <= 0) {
			return CompletableFuture.completedFuture(new ArrayList<>());
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.sizeAsync().thenCompose(size -> {
			if (size <= 0) {
				return CompletableFuture.completedFuture(new ArrayList<>());
			}

			int actualN = Math.min(n, size);
			int startIndex = size - actualN;
			int endIndex = size - 1;

			return rank.entryRangeReversedAsync(startIndex, endIndex)
					.thenApply(
							entries ->
							{
								List<RankEntry> rankEntries = new ArrayList<>();
								int rankBegin =startIndex + 1; // 从当前页的起始排名开始
								for (ScoredEntry<Long> entry : entries) {
									rankEntries.add(new RankEntry(rankBegin++, entry.getValue(), (long) entry.getScore().doubleValue()));
								}
								return rankEntries;
							}
					);
		});
	}

	/**
	 * 同步获取排行榜的指定页面。
	 *
	 * @param serverId 服务器ID
	 * @param page 页码
	 * @param pageSize 每页大小
	 * @return 指定页面的玩家排行信息列表
	 */
	public List<RankEntry> getPage(String serverId, RankType rankType, int page, int pageSize) {
		return getPage(getKey(serverId, rankType), page, pageSize);
	}

	public List<RankEntry> getPage(String rankKey, int page, int pageSize) {
		if (page < 1 || pageSize <= 0) {
			return Collections.emptyList();
		}
		long startLong = (long) (page - 1) * pageSize;
		long endLong = startLong + pageSize - 1L;
		if (startLong < 0L || endLong > Integer.MAX_VALUE) {
			return Collections.emptyList();
		}
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		Collection<ScoredEntry<Long>> players = rank.entryRangeReversed((int) startLong, (int) endLong);
		return convertToRankEntries(players, page, pageSize);
	}

	/**
	 * 同步获取排行榜总条目数。
	 *
	 * @param serverId 服务器 ID
	 * @param type 排行榜类型
	 * @return 条目总数
	 */
	public int getRankSize(String serverId, RankType type) {
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.size();
	}

	/**
	 * 异步获取排行榜总条目数。
	 */
	public CompletionStage<Integer> getRankSizeAsync(String serverId, RankType type) {
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.sizeAsync();
	}

	private RScoredSortedSet<Long> getRankSet(String serverId, RankType type) {
		return getRankSet(getKey(serverId, type));
	}

	/** 仅限非生产环境测试注入的离线有序榜仿真提供器（Redis 为 null 时接管 getRankSet） */
	private static final java.util.concurrent.atomic.AtomicReference<java.util.function.Function<String, RScoredSortedSet<Long>>> OFFLINE_RANK_SET_PROVIDER =
			new java.util.concurrent.atomic.AtomicReference<>();

	static void setOfflineRankSetProvider(java.util.function.Function<String, RScoredSortedSet<Long>> provider) {
		if (provider != null && ServerContext.getInstance().getRunMode() != null
				&& ServerContext.getInstance().getRunMode().isProduction()) {
			throw new IllegalStateException("offlineRankSetProvider is forbidden in production mode");
		}
		OFFLINE_RANK_SET_PROVIDER.set(provider);
	}

	private RScoredSortedSet<Long> getRankSet(String rankKey) {
		java.util.function.Function<String, RScoredSortedSet<Long>> provider = OFFLINE_RANK_SET_PROVIDER.get();
		if (RedisUtil.getRedis() == null && provider != null) {
			return provider.apply(rankKey);
		}
		return RedisUtil.getRedis().getScoredSortedSet(rankKey, LongCodec.INSTANCE);
	}

	public CompletionStage<List<RankEntry>> getPageAsync(String serverId, RankType type, int page, int pageSize) {
		return getPageAsync(getKey(serverId, type), page, pageSize);
	}

	public CompletionStage<List<RankEntry>> getPageAsync(String rankKey, int page, int pageSize) {
		if (page < 1 || pageSize <= 0) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		long startLong = (long) (page - 1) * pageSize;
		long endLong = startLong + pageSize - 1L;
		if (startLong < 0L || endLong > Integer.MAX_VALUE) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		return rank.entryRangeReversedAsync((int) startLong, (int) endLong).thenApply(players -> convertToRankEntries(players, page, pageSize));
	}

	public int getRank(String serverId, RankType type, long playerId) {
		return getRank(getKey(serverId, type), playerId);
	}

	public int getRank(String rankKey, long playerId) {
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		Integer playerRank = rank.revRank(playerId);
		return playerRank != null ? playerRank + 1 : -1;
	}

	public CompletionStage<Integer> getRankAsync(String serverId, RankType type, long playerId) {
		return getRankAsync(getKey(serverId, type), playerId);
	}

	public CompletionStage<Integer> getRankAsync(String rankKey, long playerId) {
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		return rank.revRankAsync(playerId).thenApply(r -> r != null ? r + 1 : -1);
	}

	public CompletionStage<Long> getScoreAsync(String serverId, RankType type, long playerId) {
		return getScoreAsync(getKey(serverId, type), playerId);
	}

	public CompletionStage<Long> getScoreAsync(String rankKey, long playerId) {
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		return rank.getScoreAsync(playerId).thenApply(score -> score == null ? 0 : (long) score.doubleValue());
	}

	public long getScore(String serverId, RankType type, long playerId) {
		return getScore(getKey(serverId, type), playerId);
	}

	public long getScore(String rankKey, long playerId) {
		RScoredSortedSet<Long> rank = getRankSet(rankKey);
		Double score = rank.getScore(playerId);
		return score != null ? score.longValue() : 0L;
	}

	public CompletionStage<RankEntry> getRankEntryAsync(String serverId, RankType type, long playerId) {
		return getRankEntryAsync(getKey(serverId, type), playerId);
	}

	public CompletionStage<RankEntry> getRankEntryAsync(String rankKey, long playerId) {
		CompletionStage<Long> scoreAsync = getScoreAsync(rankKey, playerId);
		CompletionStage<Integer> rankAsync = getRankAsync(rankKey, playerId);
		return scoreAsync.thenCombine(rankAsync, (score, rank) -> new RankEntry(rank, playerId, score));
	}

	public RankEntry getRankEntry(String serverId, RankType type, long playerId) {
		return getRankEntry(getKey(serverId, type), playerId);
	}

	public RankEntry getRankEntry(String rankKey, long playerId) {
		return getRankEntryAsync(rankKey, playerId).toCompletableFuture().join();
	}

	public void removeRank(RankType type) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		String[] serverIds = ServerHelper.getServerIds();
		for (String serverId : serverIds) {
			RedisUtil.delete(getKey(serverId, type));
		}
	}

	public void removeRank(RankType type, String serverId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		RedisUtil.delete(getKey(serverId, type));
	}

	public boolean removeRank(RankType type, String serverId, long targetId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(targetId)
				|| (type == RankType.Guild && cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(targetId))) {
			return false;
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.remove(targetId);
	}

	public CompletableFuture<Void> removeRankAsync(RankType type) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return CompletableFuture.completedFuture(null);
		}
		String[] serverIds = ServerHelper.getServerIds();
		CompletableFuture<Boolean>[] futures = new CompletableFuture[serverIds.length];
		for (int i = 0; i < futures.length; i++) {
			String serverId = serverIds[i];
			futures[i] = removeRankAsync(type, serverId).toCompletableFuture();
		}
		return CompletableFuture.allOf(futures);
	}

	public CompletableFuture<Boolean> removeRankAsync(RankType type, String serverId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return CompletableFuture.completedFuture(Boolean.FALSE);
		}
		String key = getKey(serverId, type);
		RFuture<Boolean> rank = RedisUtil.deleteAsync(key);
		return rank.toCompletableFuture();
	}

	public RFuture<Boolean> removeRankAsync(RankType type, String serverId, long targetId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(targetId)
				|| (type == RankType.Guild && cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(targetId))) {
			return new org.redisson.misc.CompletableFutureWrapper<>(Boolean.FALSE);
		}
		RScoredSortedSet<Long> rank = getRankSet(serverId, type);
		return rank.removeAsync(targetId);
	}

	public void removeRank(long playerId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
			return;
		}
		try {
			String serverId = PlayerHelper.getServerId(playerId);
			if (serverId == null) {
				return;
			}
			removeRank(serverId, playerId);
		} catch (Exception e) {
			log.error("removeRank error playerId={}", playerId, e);
		}
	}

	/**
	 * 通过单次 {@link org.redisson.api.RBatch} 管道批量从指定区服的全部排行榜中移除目标玩家。
	 *
	 * @param serverId 逻辑区服 ID
	 * @param playerId 玩家 ID
	 */
	public void removeRank(String serverId, long playerId) {
		if (serverId == null || RedisUtil.getRedis() == null
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()
				|| cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)) {
			return;
		}
		org.redisson.api.RBatch batch = RedisUtil.getRedis().createBatch();
		for (RankType rankType : RankType.values()) {
			batch.getScoredSortedSet(getKey(serverId, rankType), LongCodec.INSTANCE).removeAsync(playerId);
		}
		batch.execute();
	}

	public void removeRankAsync(long playerId) {
		removeRank(playerId);
	}

	public List<RankEntry> convertToRankEntriesWithoutRank(Collection<ScoredEntry<Long>> entrys) {
		return entrys.stream().map(entry -> new RankEntry(0, entry.getValue(), (long) entry.getScore().doubleValue())).collect(Collectors.toList());
	}

	public List<RankEntry> convertToRankEntries(Collection<ScoredEntry<Long>> entrys, int page, int pageSize) {
		int rankOffset = (page - 1) * pageSize;
		List<RankEntry> rankEntries = new ArrayList<>();
		int rank = rankOffset + 1;
		for (ScoredEntry<Long> entry : entrys) {
			rankEntries.add(new RankEntry(rank++, entry.getValue(), (long) entry.getScore().doubleValue()));
		}
		return rankEntries;
	}

	public List<RankEntry> convertToRankEntries(Collection<ScoredEntry<Long>> entrys, int rankId) {
		List<RankEntry> rankEntries = new ArrayList<>();
		for (ScoredEntry<Long> entry : entrys) {
			rankEntries.add(new RankEntry(rankId, entry.getValue(), (long) entry.getScore().doubleValue()));
		}
		return rankEntries;
	}

	public List<PlayerRank> convertToPlayerRankEntries(List<RankEntry> rankEntries) {
		if (rankEntries == null || rankEntries.isEmpty()) {
			return Collections.emptyList();
		}
		String[] playerIds = rankEntries.stream().map(RankEntry::getId).map(String::valueOf).toArray(String[]::new);
		List<SimplePlayer> simplePlayers = RedisLocalCache.getInstance().multiGet(CacheType.PLAYER_SIMPLE, playerIds);
		List<PlayerRank> retList = new ArrayList<>(rankEntries.size());
		for (int i = 0; i < rankEntries.size(); i++) {
			SimplePlayer sp = i < simplePlayers.size() ? simplePlayers.get(i) : null;
			retList.add(new PlayerRank(rankEntries.get(i), sp));
		}
		return retList;
	}

	public List<GuildRank> convertToGuildRankEntries(List<RankEntry> rankEntries) {
		if (rankEntries == null || rankEntries.isEmpty()) {
			return Collections.emptyList();
		}
		String[] ids = rankEntries.stream().map(RankEntry::getId).map(String::valueOf).toArray(String[]::new);
		List<SimpleGuild> simpleGuilds = RedisLocalCache.getInstance().multiGet(CacheType.ZONG_MEN_SIMPLE_DATA, ids);
		List<GuildRank> retList = new ArrayList<>(rankEntries.size());
		for (int i = 0; i < rankEntries.size(); i++) {
			SimpleGuild sg = i < simpleGuilds.size() ? simpleGuilds.get(i) : null;
			retList.add(new GuildRank(rankEntries.get(i), sg));
		}
		return retList;
	}

	public PlayerRank convertToPlayerRankEntry(RankEntry rankEntry) {
		if (rankEntry == null) {
			return null;
		}
		SimplePlayer simplePlayer = RedisLocalCache.getInstance().get(CacheType.PLAYER_SIMPLE.key(rankEntry.getId()));
		return new PlayerRank(rankEntry, simplePlayer);
	}

	public GuildRank convertToGuildRankEntry(RankEntry rankEntry) {
		if (rankEntry == null) {
			return null;
		}
		SimpleGuild simpleGuild = RedisLocalCache.getInstance().get(CacheType.ZONG_MEN_SIMPLE_DATA.key(rankEntry.getId()));
		return new GuildRank(rankEntry, simpleGuild);
	}

	public Collection<Long> searchRankEntryByScore(String serverId, RankType type, long scoreStart, long scoreEnd, int count) {
		if (count <= 0 || scoreStart > scoreEnd) {
			return Collections.emptyList();
		}
		RScoredSortedSet<Long> scoredSortedSet = getRankSet(serverId, type);
		return scoredSortedSet.valueRange(scoreStart, true, scoreEnd, true, 0, count);
	}

	public CompletionStage<Collection<Long>> searchRankEntryByScoreAsync(String serverId, RankType type, long scoreStart, long scoreEnd, int count) {
		if (count <= 0 || scoreStart > scoreEnd) {
			return CompletableFuture.completedFuture(Collections.emptyList());
		}
		RScoredSortedSet<Long> scoredSortedSet = getRankSet(serverId, type);
		return scoredSortedSet.valueRangeAsync(scoreStart, true, scoreEnd, true, 0, count);
	}

	/**
	 * 如果当前值大于历史值则更新，注意不能并发调用。 
	 * @param serverId
	 * @param type
	 * @param playerId
	 * @param newValue
	 * @return
	 */
	public CompletableFuture<Double> updateMaxValueAsync(String serverId, RankType type, long playerId, double newValue) {
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return CompletableFuture.completedFuture(0.0);
		}
		String key = getKey(serverId, type);
		RScoredSortedSet<Long> sortedSet = RedisUtil.getRedis().getScoredSortedSet(key, LongCodec.INSTANCE);

		CompletableFuture<Double> resultFuture = new CompletableFuture<>();

		sortedSet.getScoreAsync(playerId).thenCompose(currentScore -> {
			if (currentScore == null) {
				return sortedSet.addScoreAsync(playerId, newValue);
			} else {
				if (newValue > currentScore) {
					return sortedSet.addScoreAsync(playerId, newValue - currentScore);
				}
				return CompletableFuture.completedFuture(currentScore);
			}
		}).whenComplete((score, throwable) -> {
			if (throwable != null) {
				resultFuture.completeExceptionally(throwable);
			} else {
				resultFuture.complete(score);
			}
		});

		return resultFuture;
	}

	/**
	 * 如果当前值大于历史值则更新,使用lua脚本实现,保证原子性
	 * @param serverId
	 * @param type
	 * @param playerId
	 * @param newValue
	 * @return
	 */
	public CompletionStage<Double> updateMaxValueAsyncRScript(String serverId, RankType type, long playerId, double newValue) {
		if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return CompletableFuture.completedFuture(0.0);
		}
		String key = getKey(serverId, type);
		return LuaScriptUtil.updateScoreIfGreater(key, playerId, newValue);
	}


	/**
	 * 初始化排行榜结算任务
	 */
	public void initRewardTask() {
		Collection<RankConfig> list = RankManager.instance().list();
		for (RankConfig rankConfig : list) {
			initRewardTask(rankConfig.ID);
		}
	}

	/**
	 * 结算排行榜
	 * @param rankId
	 */
	public void rewardGm(int rankId) {
		if (ServerContext.getInstance().getRunMode() == null
				|| ServerContext.getInstance().getRunMode().isProduction()) {
			throw new cn.game.core.exception.LogicException(cn.game.protocol.manual.ErrorMsgEnum.production_gm_not_allow.ID);
		}
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		reward(rankId,true);
	}
	private void reward(int rankId,boolean gm) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return;
		}
		log.info("pre rank reward,rankId[{}] server[{}]", rankId, ServerContext.getInstance().getServerId());

		RankConfig rankConfig = RankManager.instance().getNullable(rankId);
		RankType rankType = RankType.getNullable(rankId);
		List<RankRewardConfig> rewardList = RankRewardManager.instance().getTypeList(rankId);
		if (rankConfig == null || rankType == null || rewardList == null || rewardList.isEmpty()) {
			return;
		}
		boolean acquire = LockUtil.acquire(CacheType.RANK_REWARD_ACQUIRE.key(rankId),30, TimeUnit.MINUTES);
		if (!gm && !acquire) {
			return;
		}
		String[] serverIds = ServerHelper.getServerIds();
		reward(serverIds, rankId);
		if (rankConfig.ResetRank) {
			log.info("removeRank, rankId:{}", rankId);
			if (rankType == RankType.DaShengLeiTaiSeason) {
				long start=DateUtil.currentTimeMillis();
				long end = DateUtil.addWeekBeginTimer(1);
				for (String serverId : serverIds) {
					try {
						List<MailRankInfo> playerRank = new ArrayList<>();
						List<BaseMsg.PlayerRankInfo> rankPagePlayerInfos = RankHelper.getRankPagePlayerInfos(serverId, RankType.DaShengLeiTaiSeason, 1, 5);
						for (BaseMsg.PlayerRankInfo p : rankPagePlayerInfos) {
							playerRank.add(new MailRankInfo(p.getPlayer().getName(), p.getRank(), p.getPlayer().getFigure(), p.getPlayer().getId()));
						}
						String content = JsonUtil.toJsonStringWithType(playerRank);
						MailHelper.addGlobalGmMail(content, serverId, start, end, (byte) MailType.DASHENG_XUN_SHAN.getValue());
						log.info("removeRank1 serverId:{}", serverId);
						RedisUtil.delete(getKey(serverId, RankType.DaShengLeiTaiSeason));
						RedisUtil.delete(getKey(serverId, RankType.DaShengLeiTaiDay));
						setNpcToRankTest(serverId).toCompletableFuture().join();
					} catch (Throwable t) {
						log.error("setNpcToRankTest failed: serverId={}, rankType={}", serverId, rankType, t);
					}
				}
			}else {
				removeRank(rankType);
			}
		}else
		{
			if (rankType==RankType.DaDaoZhengFengDay) {
				if (DateUtil.nowDateTime().getDayOfWeek().getValue() == 1) {
					removeRank(rankType);
				}
			}
		}
	}
	public void setNpcToRank() {
		// 准备NPC数据
		Map<Long, Long> npcScores = new HashMap<>();
		List<DaShengNPCConfig> list2 = DaShengNPCManager.instance().list();
		for (DaShengNPCConfig config : list2) {
			npcScores.put((long)config.ID, (long) config.Integral);
		}
		String[] serverIds = ServerHelper.getServerIds();
		RankType[] rankTypes = {RankType.DaShengLeiTaiDay, RankType.DaShengLeiTaiSeason};
		for (String serverId : serverIds) {
			for (RankType rankType : rankTypes) {
				var key = RankService.getInstance().getKey(serverId, rankType);
				if (!RedisLocalCache.getInstance().exists(key)) {
					// 异步批量设置
					batchSetScoreAsync(serverId, rankType, npcScores)
							.whenComplete((result, throwable) -> {
								if (throwable != null) {
									log.error("NPC批量初始化失败: serverId={}, rankType={}", serverId, rankType, throwable);
								} else {
									log.info("NPC批量初始化成功: serverId={}, rankType={}, count={}", serverId, rankType, npcScores.size());
								}
							});
				}
			}
		}
	}

	public void setNpcToRank(String serverId, RankType rankType) {
		// 准备NPC数据
		Map<Long, Long> npcScores = new HashMap<>();
		List<DaShengNPCConfig> list2 = DaShengNPCManager.instance().list();
		for (DaShengNPCConfig config : list2) {
			npcScores.put((long)config.ID, (long) config.Integral);
		}
		var key = RankService.getInstance().getKey(serverId, rankType);
		// 异步批量设置
		batchSetScoreAsync(serverId, rankType, npcScores)
				.whenComplete((result, throwable) -> {
					if (throwable != null) {
						log.error("NPC批量初始化失败: serverId={}, rankType={}", serverId, rankType, throwable);
					} else {
						log.info("NPC批量初始化成功: serverId={}, rankType={}, count={}", serverId, rankType, npcScores.size());
					}
				});
	}
	public CompletionStage<Void> setNpcToRankTest(String serverId) {
		if (cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
			return CompletableFuture.completedFuture(null);
		}
		// 准备NPC数据
		Map<Long, Long> npcScores = new HashMap<>();
		List<DaShengNPCConfig> list2 = DaShengNPCManager.instance().list();
		for (DaShengNPCConfig config : list2) {
			npcScores.put((long)config.ID, (long) config.Integral);
		}
		Map<RankType, Map<Long, Long>> allScore = new HashMap<>();
		allScore.put(RankType.DaShengLeiTaiDay, npcScores);
		allScore.put(RankType.DaShengLeiTaiSeason, npcScores);
		CompletableFuture<?>[] futures = allScore.entrySet().stream()
				.flatMap(entry -> entry.getValue().entrySet().stream()
						.map(innerEntry -> setScoreAsync(serverId, entry.getKey(), innerEntry.getKey(), innerEntry.getValue())
								.toCompletableFuture()))
				.toArray(CompletableFuture[]::new);
		return CompletableFuture.allOf(futures);

	}
	/**
	 * 批量设置玩家分数
	 * @param serverId 服务器ID
	 * * @param type 排行榜类型
	 * @param playerScores 玩家ID和分数的映射
	 * @return 异步操作结果
	 */
	public CompletionStage<Void> batchSetScoreAsync(String serverId, RankType type, Map<Long, Long> playerScores) {
		CompletableFuture<?>[] futures = playerScores.entrySet().stream()
				.map(entry -> setScoreAsync(serverId, type, entry.getKey(), entry.getValue()).toCompletableFuture())
				.toArray(CompletableFuture[]::new);

		return CompletableFuture.allOf(futures)
				.thenRun(() -> log.debug("批量设置分数完成: serverId={}, type={}, count={}",
						serverId, type, playerScores.size()));
	}
	public void reward(String[] serverIds, int... rankIds) {
		log.info("start rank reward,rankIds[{}]serverIds[{}] server[{}]", rankIds, serverIds, ServerContext.getInstance().getServerId());

		final int pageSize = 100;
		final int maxConcurrentMails = 16;
		for (int rankId : rankIds) {
			List<RankRewardConfig> rewardList = RankRewardManager.instance().getTypeList(rankId);
			RankConfig rankConfig = RankManager.instance().get(rankId);
			RankType rankType = RankType.get(rankId);
			for (String serverId : serverIds) {
				long start = cn.game.util.DateUtil.currentTimeMillis();
				int totalQueryCount = 0;
				AtomicInteger totalProcessCount = new AtomicInteger();
				log.info("exec rank reward,rankId[{}] serverId[{}]", rankId, serverId);
				List<RankEntry> rewardedEntries = Collections.synchronizedList(new ArrayList<>());
				List<Long> failedPlayerIds = Collections.synchronizedList(new ArrayList<>());
				java.util.concurrent.Semaphore mailConcurrency = new java.util.concurrent.Semaphore(maxConcurrentMails);

				String liveKey = getKey(serverId, rankType);
				String snapshotKey = liveKey + ":reward_snap:" + start;
				boolean snapshotCreated = false;
				String queryKey = liveKey;
				try {
					int maxRewardRank = 0;
					if (rewardList != null) {
						for (RankRewardConfig rc : rewardList) {
							if (rc != null && rc.RewardStage > maxRewardRank) {
								maxRewardRank = rc.RewardStage;
							}
						}
					}
					if (RedisUtil.getRedis() != null) {
						int topN = maxRewardRank > 0 ? maxRewardRank : getRankSize(serverId, rankType);
						if (topN > 0) {
							try {
								// 先将活跃榜单冻结到同槽位临时快照键再分页发奖，避免发奖期间排名变动引起跨页漏发或重复发奖
								LuaScriptUtil.copyZSetTopN(liveKey, snapshotKey, topN, true, 3600);
								snapshotCreated = true;
								queryKey = snapshotKey;
							} catch (Exception snapErr) {
								log.warn("rank reward snapshot failed, falling back to live key: serverId={}, rankId={}",
										serverId, rankId, snapErr);
							}
						}
					}

					int page = 1;
					boolean interrupted = false;
					while (!interrupted) {
						List<RankEntry> entries = RankService.getInstance().getPage(queryKey, page, pageSize);
						if (entries == null || entries.isEmpty()) {
							break;
						}
						totalQueryCount += entries.size();
						List<CompletableFuture<Void>> pageFutures = new ArrayList<>(entries.size());
						for (RankEntry rankEntry : entries) {
							try {
								if (PlayerHelper.isRobot(rankEntry.getId())) {
									continue;
								}
								RankRewardConfig rankStageConfig = BinarySearchUtil.findFirstGreaterThanOrEqual(
										rewardList, rankEntry.getRank(), r -> r.RewardStage);
								if (rankStageConfig == null) {
									continue;
								}
								List<Goods> goods = PlayerHelper.randomReward(rankStageConfig.Reward);
								// 每页采用有界虚拟线程扇出并发投递邮件，消除千人发奖串行 N+1 RTT 长尾
								mailConcurrency.acquire();
								CompletableFuture<Void> taskFuture = new CompletableFuture<>();
								pageFutures.add(taskFuture);
								try {
									Thread.ofVirtual().name("rank-reward-mail-" + rankEntry.getId()).start(() -> {
										try {
											if (MailHelper.sendMail(rankEntry.getId(), rankConfig.RewardMailId, goods, false)) {
												totalProcessCount.incrementAndGet();
												rewardedEntries.add(rankEntry);
											} else {
												failedPlayerIds.add(rankEntry.getId());
												log.error("serverId[{}]rankId[{}] playerId[{}]rank[{}] rank reward mail error",
														serverId, rankId, rankEntry.getId(), rankEntry.getRank());
											}
										} catch (Exception itemErr) {
											failedPlayerIds.add(rankEntry.getId());
											log.error("rank reward item error serverId[{}]rankId[{}] playerId[{}]rank[{}]",
													serverId, rankId, rankEntry.getId(), rankEntry.getRank(), itemErr);
										} finally {
											mailConcurrency.release();
											taskFuture.complete(null);
										}
									});
								} catch (Throwable startErr) {
									mailConcurrency.release();
									taskFuture.complete(null);
									failedPlayerIds.add(rankEntry.getId());
									throw startErr;
								}
							} catch (InterruptedException ie) {
								Thread.currentThread().interrupt();
								interrupted = true;
								log.error("rank reward interrupted serverId[{}]rankId[{}]", serverId, rankId, ie);
								break;
							} catch (Exception itemErr) {
								failedPlayerIds.add(rankEntry.getId());
								log.error("rank reward item prepare error serverId[{}]rankId[{}] playerId[{}]rank[{}]",
										serverId, rankId, rankEntry.getId(), rankEntry.getRank(), itemErr);
							}
						}
						if (!pageFutures.isEmpty()) {
							CompletableFuture.allOf(pageFutures.toArray(CompletableFuture[]::new)).join();
						}
						page++;
					}
				} catch (Exception e) {
					log.error("rank reward pagination error serverId[{}]rankId[{}]", serverId, rankId, e);
				} finally {
					if (snapshotCreated) {
						try {
							RedisUtil.delete(snapshotKey);
						} catch (Exception delErr) {
							log.warn("rank reward snapshot cleanup failed (will expire via TTL): key={}", snapshotKey, delErr);
						}
					}
					List<RankEntry> sortedRewarded = new ArrayList<>(rewardedEntries);
					sortedRewarded.sort(java.util.Comparator.comparingInt(RankEntry::getRank));
					StringBuilder rankContent = new StringBuilder();
					StringBuilder scoreContent = new StringBuilder();
					for (RankEntry entry : sortedRewarded) {
						rankContent.append(entry.getId()).append(",");
						scoreContent.append(entry.getScore()).append(",");
					}
					if (rankContent.length() > 0) {
						rankContent.deleteCharAt(rankContent.length() - 1);
					} else {
						rankContent.append("null");
					}
					if (scoreContent.length() > 0) {
						scoreContent.deleteCharAt(scoreContent.length() - 1);
					} else {
						scoreContent.append("null");
					}
					GameLogger.rank(rankType.ID, rankContent.toString(), scoreContent.toString());
					if (!failedPlayerIds.isEmpty()) {
						log.error("rank reward failed playerIds summary: serverId={}, rankId={}, failedCount={}, failedPlayerIds={}",
								serverId, rankId, failedPlayerIds.size(), failedPlayerIds);
					}
				}

				log.info("serverId[{}]rankId[{}]queryCount[{}]processCount[{}]failedCount[{}] reward completed, use time[{}] ms",
						serverId, rankId, totalQueryCount, totalProcessCount.get(), failedPlayerIds.size(),
						(cn.game.util.DateUtil.currentTimeMillis() - start));
			}
		}

	}
	public void serverOpenActivityReward(String[] serverIds, int... rankIds) {
		log.info("start serverOpenActivity rank reward,rankIds[{}]serverIds[{}] server[{}]", rankIds, serverIds, ServerContext.getInstance().getServerId());
		final int maxConcurrentMails = 16;
		for (int rankId : rankIds) {
			List<RankRewardConfig> rewardList = RankRewardManager.instance().getTypeList(rankId);
			RankConfig rankConfig = RankManager.instance().getNullable(rankId);
			RankType rankType = RankType.getNullable(rankId);
			if (rewardList == null || rewardList.isEmpty() || rankConfig == null || rankType == null) {
				continue;
			}
			int maxRewardRank = 0;
			for (RankRewardConfig rc : rewardList) {
				if (rc != null && rc.RewardStage > maxRewardRank) {
					maxRewardRank = rc.RewardStage;
				}
			}
			for (String serverId : serverIds) {
				long start = DateUtil.currentTimeMillis();
				if (RedisUtil.getRedis() != null
						&& !LockUtil.acquire(CacheType.RANK_REWARD_ACQUIRE.key("serverOpen:" + serverId + ":" + rankId), 30, TimeUnit.MINUTES)) {
					log.info("serverOpenActivity reward already acquired by another node: serverId={}, rankId={}", serverId, rankId);
					continue;
				}
				String liveKey = getKey(serverId, rankType);
				String snapshotKey = liveKey + ":open_reward_snap:" + start;
				boolean snapshotCreated = false;
				String queryKey = liveKey;
				List<Long> failedPlayerIds = Collections.synchronizedList(new ArrayList<>());
				java.util.concurrent.Semaphore mailConcurrency = new java.util.concurrent.Semaphore(maxConcurrentMails);
				try {
					if (RedisUtil.getRedis() != null && maxRewardRank > 0) {
						try {
							LuaScriptUtil.copyZSetTopN(liveKey, snapshotKey, maxRewardRank, true, 3600);
							snapshotCreated = true;
							queryKey = snapshotKey;
						} catch (Exception snapErr) {
							log.warn("serverOpenActivity reward snapshot failed, falling back to live key: serverId={}, rankId={}",
									serverId, rankId, snapErr);
						}
					}
					boolean interrupted = false;
					for (RankRewardConfig rewardConfig : rewardList) {
						if (interrupted || rewardConfig == null) {
							break;
						}
						List<RankEntry> range = getRange(queryKey, rewardConfig.RewardStageMin, rewardConfig.RewardStage);
						if (range == null || range.isEmpty()) {
							continue;
						}
						List<CompletableFuture<Void>> stageFutures = new ArrayList<>(range.size());
						List<Long> realPlayerIds = new ArrayList<>(range.size());
						for (RankEntry rankEntry : range) {
							try {
								if (PlayerHelper.isRobot(rankEntry.getId())) {
									continue;
								}
								realPlayerIds.add(rankEntry.getId());
								List<Goods> goods = PlayerHelper.randomReward(rewardConfig.Reward);
								mailConcurrency.acquire();
								CompletableFuture<Void> taskFuture = new CompletableFuture<>();
								stageFutures.add(taskFuture);
								try {
									Thread.ofVirtual().name("open-rank-mail-" + rankEntry.getId()).start(() -> {
										try {
											if (!MailHelper.sendMail(rankEntry.getId(), rankConfig.RewardMailId, goods, true)) {
												failedPlayerIds.add(rankEntry.getId());
												log.error("serverOpenActivity sendMail returned false: serverId={}, rankId={}, playerId={}, rank={}",
														serverId, rankId, rankEntry.getId(), rankEntry.getRank());
											}
										} catch (Exception itemErr) {
											failedPlayerIds.add(rankEntry.getId());
											log.error("serverOpenActivity sendMail error: serverId={}, rankId={}, playerId={}, rank={}",
													serverId, rankId, rankEntry.getId(), rankEntry.getRank(), itemErr);
										} finally {
											mailConcurrency.release();
											taskFuture.complete(null);
										}
									});
								} catch (Throwable startErr) {
									mailConcurrency.release();
									taskFuture.complete(null);
									failedPlayerIds.add(rankEntry.getId());
									throw startErr;
								}
							} catch (InterruptedException ie) {
								Thread.currentThread().interrupt();
								interrupted = true;
								log.error("serverOpenActivity reward interrupted: serverId={}, rankId={}", serverId, rankId, ie);
								break;
							} catch (Exception prepErr) {
								failedPlayerIds.add(rankEntry.getId());
								log.error("serverOpenActivity item prepare error: serverId={}, rankId={}, playerId={}",
										serverId, rankId, rankEntry.getId(), prepErr);
							}
						}
						if (!stageFutures.isEmpty()) {
							CompletableFuture.allOf(stageFutures.toArray(CompletableFuture[]::new)).join();
						}
						// 仅将真实玩家计入活动总榜积分（跳过机器人）
						if (!realPlayerIds.isEmpty()) {
							batchUpdateScore(serverId, RankType.TotalServerOpenActivity, realPlayerIds, rewardConfig.SpecialReward);
						}
					}
				} catch (Exception e) {
					log.error("serverOpenActivity reward error: serverId={}, rankId={}", serverId, rankId, e);
				} finally {
					if (snapshotCreated) {
						try {
							RedisUtil.delete(snapshotKey);
						} catch (Exception delErr) {
							log.warn("serverOpenActivity snapshot cleanup failed: key={}", snapshotKey, delErr);
						}
					}
					if (!failedPlayerIds.isEmpty()) {
						log.error("serverOpenActivity failed playerIds summary: serverId={}, rankId={}, failedCount={}, failedPlayerIds={}",
								serverId, rankId, failedPlayerIds.size(), failedPlayerIds);
					}
				}
				log.info("serverOpenActivity serverId[{}]rankId[{}]failedCount[{}] reward completed, use time[{}] ms",
						serverId, rankId, failedPlayerIds.size(), (DateUtil.currentTimeMillis() - start));
			}
		}
	}

	private void initRewardTask(int rankId) {

		RankConfig rankConfig = RankManager.instance().get(rankId);
		if (rankConfig.RewardTime != null) {
			SchedulerService.getInstance().scheduleCronTask(() -> {
				reward(rankConfig.ID,false);
			}, rankConfig.RewardTime.getCronExpression());
		}
	}
	
	// ====================== 实时总榜（A+B）增量维护 BEGIN ======================

    /**
     * 根据传入的 RankType 生成 历史总榜(A) 的 key。
     */
    public String getHistKey(String serverId, RankType histType) {
        return getKey(serverId, histType);
    }

    /**
     * 根据传入的 RankType 生成 实时估分榜(B) 的 key（例如战力预估积分榜）。
     */
    public String getRealKey(String serverId, RankType realType) {
        return getKey(serverId, realType);
    }

    /**
     * 根据传入的 RankType 生成 实时总榜(S=A+B) 的 key（对外展示用）。
     */
    public String getSumKey(String serverId, RankType sumType) {
        return getKey(serverId, sumType);
    }

    /**
     * 初始化/重置某玩家的 A、B、S（一次性写入）。
     * 适用于新玩家或全量校准。
     *
     * @param serverId 服务器ID
     * @param playerId 玩家ID
     * @param histType 历史榜 RankType（A）
     * @param realType 实时估分榜 RankType（B）
     * @param sumType  实时总榜 RankType（S）
     * @param a 历史积分A
     * @param b 预估积分B
     */
    public void initOrResetABAndSum(String serverId, long playerId,
                                    RankType histType, RankType realType, RankType sumType,
                                    long a, long b) {
        // 写 A
        setScore(serverId, histType, playerId, a);
        // 写 B
        setScore(serverId, realType, playerId, b);
        // 写 S = A + B
        setScore(serverId, sumType, playerId, a + b);
    }

    /**
     * 当实时估分 B 变化时，增量同步 S（推荐）。
     * 流程：
     * 1) 读取旧B（没有当0）
     * 2) 写入新B
     * 3) delta = newB - oldB
     * 4) 对 S 执行 addScore(delta)
     *
     * @param serverId 服务器ID
     * @param playerId 玩家ID
     * @param realType 实时估分榜 RankType（B）
     * @param sumType  实时总榜 RankType（S）
     * @param newB 新的预估积分
     * @return 最新 S 分数（long）
     */
    public long onRealScoreChangedUpdateSum(String serverId, long playerId,
                                            RankType realType, RankType sumType,
                                            long newB) {
        if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
                || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return 0L;
        }
        String realKey = getRealKey(serverId, realType);
        String sumKey  = getSumKey(serverId, sumType);

        RScoredSortedSet<Long> real = getRankSet(realKey);
        RScoredSortedSet<Long> sum  = getRankSet(sumKey);

        Double oldBObj = real.getScore(playerId);
        long oldB = (oldBObj == null) ? 0L : oldBObj.longValue();

        if (oldB != newB) {
            // 1) 更新 B
            real.add((double) newB, playerId);
            // 2) 增量更新 S
            long delta = newB - oldB;
            double newSumScore = sum.addScore(playerId, (double) delta);
            return (long) newSumScore;
        } else {
            Double s = sum.getScore(playerId);
            return s == null ? 0L : s.longValue();
        }
    }

    /**
     * 异步版：当实时估分 B 变化时，增量同步 S。
     */
    public CompletionStage<Long> onRealScoreChangedUpdateSumAsync(String serverId, long playerId,
                                                                  RankType realType, RankType sumType,
                                                                  long newB) {
        if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
                || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return CompletableFuture.completedFuture(0L);
        }
        String realKey = getRealKey(serverId, realType);
        String sumKey  = getSumKey(serverId, sumType);

        RScoredSortedSet<Long> real = getRankSet(realKey);
        RScoredSortedSet<Long> sum  = getRankSet(sumKey);

        return real.getScoreAsync(playerId).thenCompose(oldBObj -> {
            long oldB = (oldBObj == null) ? 0L : oldBObj.longValue();
            if (oldB == newB) {
                return sum.getScoreAsync(playerId).thenApply(s -> s == null ? 0L : s.longValue());
            }
            // 先写 B，再增量 S
            return real.addAsync((double) newB, playerId)
                       .thenCompose(added -> sum.addScoreAsync(playerId, (double) (newB - oldB)))
                       .thenApply(newSumScore -> newSumScore == null ? 0L : newSumScore.longValue());
        });
    }

    /**
     * 当历史积分 A 变化时，增量同步 S。
     * 用于赛季结算、补发历史积分等场景。
     *
     * @param serverId 服务器ID
     * @param playerId 玩家ID
     * @param histType 历史榜 RankType（A）
     * @param sumType  实时总榜 RankType（S）
     * @param newA 新的历史积分
     * @return 最新 S 分数
     */
    public long onHistScoreChangedUpdateSum(String serverId, long playerId,
                                            RankType histType, RankType sumType,
                                            long newA) {
        if (cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
                || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return 0L;
        }
        String histKey = getHistKey(serverId, histType);
        String sumKey  = getSumKey(serverId, sumType);

        RScoredSortedSet<Long> hist = getRankSet(histKey);
        RScoredSortedSet<Long> sum  = getRankSet(sumKey);

        Double oldAObj = hist.getScore(playerId);
        long oldA = (oldAObj == null) ? 0L : oldAObj.longValue();

        if (oldA != newA) {
            hist.add((double) newA, playerId);
            long delta = newA - oldA;
            double newSumScore = sum.addScore(playerId, (double) delta);
            return (long) newSumScore;
        } else {
            Double s = sum.getScore(playerId);
            return s == null ? 0L : s.longValue();
        }
    }

    /**
     * 批量更新一批玩家的 B（预估分）并增量同步 S，使用 Redisson RBatch（pipeline）。
     *
     * @param serverId 服务器ID
     * @param realType 实时估分榜 RankType（B）
     * @param sumType  实时总榜 RankType（S）
     * @param newBMap  playerId -> newB
     */
    public void batchUpdateRealScoreAndSum(String serverId,
                                           RankType realType, RankType sumType,
                                           Map<Long, Long> newBMap) {
        if (newBMap == null || newBMap.isEmpty()
                || cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted()) {
            return;
        }
        Map<Long, Long> filteredMap = new HashMap<>(newBMap.size());
        for (Map.Entry<Long, Long> e : newBMap.entrySet()) {
            if (e.getKey() != null && e.getValue() != null
                    && !cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(e.getKey())) {
                filteredMap.put(e.getKey(), e.getValue());
            }
        }
        if (filteredMap.isEmpty()) {
            return;
        }
        String realKey = getRealKey(serverId, realType);
        String sumKey  = getSumKey(serverId, sumType);

        // 先读旧B（简单实现：逐个get；若QPS更高可做缓存或分片优化）
        Map<Long, Long> oldBMap = new HashMap<>(filteredMap.size());
        RScoredSortedSet<Long> real = getRankSet(realKey);
        for (Map.Entry<Long, Long> e : filteredMap.entrySet()) {
            Double b = real.getScore(e.getKey());
            oldBMap.put(e.getKey(), b == null ? 0L : b.longValue());
        }

        // 批处理：写B与增量S
        RBatch batch = RedisUtil.getRedis().createBatch();
        RScoredSortedSetAsync<Long> realAsync = batch.getScoredSortedSet(realKey, LongCodec.INSTANCE);
        RScoredSortedSetAsync<Long> sumAsync  = batch.getScoredSortedSet(sumKey,  LongCodec.INSTANCE);

        for (Map.Entry<Long, Long> e : filteredMap.entrySet()) {
            long pid = e.getKey();
            long newB = e.getValue();
            long oldB = oldBMap.getOrDefault(pid, 0L);
            if (oldB == newB) continue;

            realAsync.addAsync((double) newB, pid);
            long delta = newB - oldB;
            sumAsync.addScoreAsync(pid, (double) delta);
        }
        batch.execute();
    }

    /**
     * 读取：获取实时总榜 S 的前N名（传入 sumType）
     */
    public List<RankEntry> getRealTimeTotalTopN(String serverId, RankType sumType, int n) {
        return getTopN(serverId, sumType, n);
    }

    /**
     * 读取：获取某玩家在实时总榜 S 的名次与分数（传入 sumType）
     */
    public RankEntry getRealTimeTotalEntry(String serverId, RankType sumType, long playerId) {
        return getRankEntry(serverId, sumType, playerId);
    }

    /**
     * 读取：获取实时估分榜 B 的前N名（传入 realType）
     */
    public List<RankEntry> getRealTimeEstimateTopN(String serverId, RankType realType, int n) {
        return getTopN(serverId, realType, n);
    }

    // ====================== 实时总榜（A+B）增量维护 END ======================
	
	
}