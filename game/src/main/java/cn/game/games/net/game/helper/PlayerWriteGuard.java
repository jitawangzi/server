package cn.game.games.net.game.helper;

import java.util.function.Supplier;

import cn.game.core.base.ServerContext;
import cn.game.core.execute.MailboxProcessor;
import cn.game.core.net.process.Processor;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.Player;
import io.vertx.core.Future;

/** 玩家聚合表的保守写作用域；跨线程/跨实体修改须进入目标玩家邮箱串行执行。 */
public final class PlayerWriteGuard {
	private PlayerWriteGuard() {
	}

	/** 可用于 try-with-resources 的同步范围，不跨外部 Future 生命周期。 */
	public record Scope(PlayerSaveCoordinator.Mutation mutation) implements AutoCloseable {
		@Override
		public void close() {
			if (mutation != null) {
				mutation.close();
			}
		}
	}

	/** 独立表模式沿用原机制，不把主表确认冒充独立表已持久化。 */
	public static Scope begin(Player player) {
		java.util.Objects.requireNonNull(player, "player must not be null");
		cn.game.games.core.guard.ModuleFieldAccessGuard.verifyExplicitMutationOwnership(player, "PlayerWriteGuard#begin");
		cn.game.games.core.guard.RequestInvariantAuditor.markWriteGuardEntered(player.getPlayerId());
		return new Scope(ServerContext.getInstance().isSinglePlayerTable()
				? PlayerSaveCoordinator.shared().beginMutation(player.getPlayerId(), player)
				: null);
	}

	/** 在已有玩家任务内执行同步变化，异常也关闭作用域。 */
	public static <T> T call(Player player, Supplier<T> action) {
		try (Scope ignored = begin(player)) {
			return action.get();
		}
	}

	/** 同步无返回值业务入口。 */
	public static void run(Player player, Runnable action) {
		call(player, () -> {
			action.run();
			return null;
		});
	}

	/**
	 * 判断当前线程是否正处于指定玩家的串行邮箱消费上下文中。
	 *
	 * @param playerId 目标玩家 ID
	 * @return true 表示当前线程已持有该玩家邮箱消费权
	 */
	public static boolean isInPlayerMailbox(long playerId) {
		Long currentId = MailboxProcessor.currentEntityId();
		return currentId != null && currentId.longValue() == playerId;
	}

	/**
	 * 判断当前线程是否正处于另一名真实业务实体的串行邮箱中（排除 {@code entityId == 0} 映射的高位无状态匿名分片池）。
	 *
	 * @param targetPlayerId 目标玩家 ID
	 * @return true 表示当前线程正持有其他真实业务实体的邮箱锁，不可对目标玩家发起阻塞等待
	 */
	public static boolean isInOtherPlayerMailbox(long targetPlayerId) {
		Long currentId = MailboxProcessor.currentEntityId();
		if (currentId == null) {
			return false;
		}
		long id = currentId.longValue();
		return id > 0L && id != targetPlayerId && !cn.game.core.execute.OneToOneMailboxManager.isAnonymousPoolMailboxId(id);
	}

	/**
	 * 确保动作在目标玩家邮箱与写保护作用域内同步执行并返回结果：
	 * 若当前已在该玩家邮箱内则直接原地重入执行（防止同邮箱排队自死锁），否则投递至该玩家邮箱并在当前虚拟线程同步等待完成。
	 *
	 * @param player 目标在线玩家
	 * @param action 业务修改逻辑
	 * @param <T> 返回类型
	 * @return 执行结果
	 */
	public static <T> T callInPlayerMailbox(Player player, Supplier<T> action) {
		if (isInPlayerMailbox(player.getPlayerId())) {
			return call(player, action);
		}
		if (isInOtherPlayerMailbox(player.getPlayerId())) {
			throw new IllegalStateException("禁止跨玩家邮箱同步阻塞互等: currentEntityId="
					+ MailboxProcessor.currentEntityId() + ", targetPlayerId=" + player.getPlayerId());
		}
		AsyncUtils.checkEventLoop();
		return AsyncUtils.await(submitValue(player, action));
	}

	/**
	 * 单向投递或原地执行玩家内存变更：
	 * 若当前已在目标玩家邮箱内则直接同步执行；若来自其他玩家邮箱或外部线程则异步投递至目标玩家邮箱排队，绝不跨玩家邮箱阻塞互等。
	 *
	 * @param player 目标在线玩家
	 * @param action 业务修改逻辑
	 * @return 投递任务终态 Future（调用方可按需记录失败日志，禁止跨玩家邮箱双向同步等待）
	 */
	public static Future<Void> runOrSubmitAsync(Player player, Runnable action) {
		if (isInPlayerMailbox(player.getPlayerId())) {
			try {
				run(player, action);
				return Future.succeededFuture();
			} catch (Throwable t) {
				return Future.failedFuture(t);
			}
		}
		return submit(player, action);
	}

	/** 迟到回调重新排队，在实际执行时核对原对象身份与风险预算。 */
	public static Future<Void> submit(Player player, Runnable action) {
		return submit(player, action, ServerContext.getInstance().getProcessor(), () -> begin(player));
	}

	/** 生产提交路径的依赖接缝，用真实邮箱测试排队后的门禁。 */
	static Future<Void> submit(Player player, Runnable action, Processor processor, Supplier<Scope> scope) {
		return processor.processAsync(player.getPlayerId(), () -> {
			try (Scope ignored = scope.get()) {
				action.run();
			}
		}, false);
	}

	/** 一次性 timer 只有开始前保护拒绝可延期；执行后的异常不自动重放。 */
	public static void runTimer(Player player, Runnable action) {
		if (ServerContext.getInstance().isSinglePlayerTable()) {
			PlayerSaveCoordinator.shared().runOrDeferTimer(player.getPlayerId(), player, action);
		} else {
			action.run();
		}
	}

	/** 带结果的迟到回调；调用者应传播返回 Future 的失败。 */
	public static <T> Future<T> submitValue(Player player, Supplier<T> action) {
		return ServerContext.getInstance().getProcessor().process(player.getPlayerId(), () -> call(player, action), null);
	}
}
