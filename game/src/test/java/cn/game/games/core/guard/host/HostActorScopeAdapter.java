package cn.game.games.core.guard.host;

import java.util.Objects;
import java.util.concurrent.Callable;

import cn.game.core.guard.MailboxExecutionScope;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.guard.spi.ActorScopeSpi;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;

/**
 * 单实体串行域与生命周期的本服薄适配实现。
 * 委托 {@link MailboxExecutionScope} 绑定单玩家邮箱作用域，并限制仅允许驱逐沙盒号段玩家，
 * 与 {@code PlayerStatefulContext#close()} 保持双向幂等安全。
 */
public final class HostActorScopeAdapter implements ActorScopeSpi {

	@Override
	public <T> T callInEntityScope(long entityId, Callable<T> action) throws Exception {
		HostGuardPreconditions.requireNonProdNonPressure("HostActorScopeAdapter#callInEntityScope");
		Objects.requireNonNull(action, "action 不允许为 null");
		return MailboxExecutionScope.callWithEntity(entityId, action);
	}

	@Override
	public void evictEntity(long entityId) {
		HostGuardPreconditions.requireNonProdNonPressure("HostActorScopeAdapter#evictEntity");
		if (entityId < PlayerSaveCoordinator.SANDBOX_PLAYER_ID_MIN) {
			throw new IllegalStateException(
					"SANDBOX_EVICT_ONLY: 仅允许驱逐沙盒号段玩家 entityId=" + entityId);
		}
		Player player = PlayerManager.getInstance().getPlayer(entityId);
		// 目标已不在内存管理器中时静默返回，保证与 PlayerStatefulContext#close() 双向幂等
		if (player == null) {
			return;
		}
		SandboxExecutionGuard.releaseSandboxPlayer(player);
	}
}
