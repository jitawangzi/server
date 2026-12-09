package cn.game.games.net.game.gm;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import cn.game.core.net.vertx.VxHolder;
import cn.game.games.cache.entity.Player;
import cn.game.games.cache.entity.PlayerData;
import cn.game.games.core.clazz.ClassManager;
import cn.game.games.net.data.mapper.PlayerDataMapper;
import cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard;
import cn.game.games.net.game.gm.repair.OpsRepairService;
import cn.game.games.net.game.gm.repair.OpsRepairService.RepairOperator;
import cn.game.games.net.game.helper.PlayerSaveCoordinator;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.util.DAO;
import cn.game.util.ObjUtil;
import io.vertx.core.Vertx;

/**
 * M2 DryRun 与沙盒 DAO 写旁路彻底封闭测试：
 * 验证 OpsRepairService DryRun 期间开启 SandboxExecutionGuard 静默、DAO.executeSync / DAO.invoke / DAO.execute(Callable)
 * 写操作被拦截零落库、退出后 ThreadLocal 状态精确恢复（兼容嵌套静默上下文）。(A-006, A-012)
 *
 * @author shuyongqiang
 */
@Isolated
@DisplayName("OpsRepairDryRunSandboxGuardTest DryRun与DAO写旁路封闭测试")
public class OpsRepairDryRunSandboxGuardTest {

	@TempDir
	Path tempRoot;

	private Vertx vertx;
	private Vertx prevVxHolderVertx;
	private Player player;

	@BeforeEach
	public void setUp() throws Exception {
		ClassManager.getInstance().init();
		SandboxExecutionGuard.setSandboxThreadMuted(false);
		System.setProperty(OpsRepairService.PROP_AUDIT_FILE, tempRoot.resolve("dryrun-dao-audit.jsonl").toString());

		prevVxHolderVertx = VxHolder.vertx;
		vertx = Vertx.vertx();
		VxHolder.vertx = vertx;

		long pid = 99977001L;
		cleanLane(pid);
		PlayerData pd = new PlayerData();
		ObjUtil.setDefaultValue(pd);
		pd.setPlayerId(pid);
		pd.setUid(pid);
		pd.setName("DryRunGuardPlayer");
		pd.setServerId("game_1");
		pd.setLevel(15);
		player = new Player(pd);
		player.setOnline(true);
		PlayerManager.getInstance().initAdd(player);
	}

	@AfterEach
	public void tearDown() throws Exception {
		SandboxExecutionGuard.setSandboxThreadMuted(false);
		System.clearProperty(OpsRepairService.PROP_AUDIT_FILE);
		VxHolder.vertx = prevVxHolderVertx;
		if (vertx != null) {
			vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
		if (player != null) {
			cleanLane(player.getPlayerId());
		}
	}

	@Test
	@DisplayName("1. DAO.invoke / DAO.executeSync 在静默态下直接旁路写操作并返回基本类型安全默认值（零 NPE、零触库）")
	public void testDaoInvokeAndExecuteSyncBypassedWhenMuted() {
		SandboxExecutionGuard.setSandboxThreadMuted(true);
		try {
			// SpringContextLoader 未初始化：若未旁路必定抛出 NullPointerException；旁路后对 int 返回类型安全返回 0
			int updated = DAO.executeSync(PlayerDataMapper.class, "updateByPrimaryKey", new PlayerData());
			Assertions.assertEquals(0, updated);

			int deleted = DAO.invoke(PlayerDataMapper.class, "deleteByPrimaryKey", 12345L);
			Assertions.assertEquals(0, deleted);
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
		Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted());
	}

	@Test
	@DisplayName("2. DAO.execute(Callable) 将静默标志透传至 Vert.x Worker 线程并在结束后恢复，阻断异步回调内写库")
	public void testDaoExecuteCallablePropagatesMuteToWorkerAndRestores() throws Exception {
		AtomicBoolean workerSawMuted = new AtomicBoolean(false);
		AtomicInteger bypassedRet = new AtomicInteger(-1);

		SandboxExecutionGuard.setSandboxThreadMuted(true);
		try {
			Integer res = DAO.execute(() -> {
				workerSawMuted.set(SandboxExecutionGuard.isSandboxThreadMuted());
				int r = DAO.executeSync(PlayerDataMapper.class, "updateByPrimaryKey", new PlayerData());
				bypassedRet.set(r);
				return r;
			}).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			Assertions.assertEquals(0, res);
			Assertions.assertTrue(workerSawMuted.get(), "Vert.x Worker 线程必须透传 SandboxExecutionGuard 静默态");
			Assertions.assertEquals(0, bypassedRet.get(), "Worker 线程内的 DAO.executeSync 写操作必须被旁路");
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}

		// 确认后续非静默任务在 Vert.x Worker 线程上不会残留静默污染
		Boolean subsequentWorkerMuted = DAO.execute(SandboxExecutionGuard::isSandboxThreadMuted)
				.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		Assertions.assertEquals(Boolean.FALSE, subsequentWorkerMuted, "Worker 线程退出后不得残留静默状态");
	}

	@Test
	@DisplayName("3. OpsRepairService DryRun 自动开启静默保护并精确恢复（含嵌套静默兼容）")
	@SuppressWarnings("unchecked")
	public void testOpsRepairDryRunEnablesMuteAndRestoresExactPreviousState() throws Exception {
		AtomicBoolean observedMutedInsideDryRun = new AtomicBoolean(false);
		AtomicInteger daoWriteReturn = new AtomicInteger(-1);

		OpsRepairService svc = new OpsRepairService();
		Field opsField = OpsRepairService.class.getDeclaredField("operators");
		opsField.setAccessible(true);
		Map<String, RepairOperator> ops = (Map<String, RepairOperator>) opsField.get(svc);
		ops.put("testDaoWriteOp", new RepairOperator(
				"testDaoWriteOp",
				"触发同步写库的测试算子",
				List.of(),
				List.of(),
				true,
				List.of("PlayerData"),
				(p, params) -> {
					observedMutedInsideDryRun.set(SandboxExecutionGuard.isSandboxThreadMuted());
					// 模拟算子在 DryRun 中调用 DAO.executeSync 写库，必须被静默旁路零落库
					int rows = DAO.executeSync(PlayerDataMapper.class, "updateByPrimaryKey", p.getData());
					daoWriteReturn.set(rows);
					p.getData().setLevel(99);
					return "ok";
				}));

		// 3a) 外层未静默 -> DryRun 内为 true -> 退出恢复 false
		Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted());
		GmResult dryRes = svc.execute("testDaoWriteOp", player.getPlayerId(), "{}", "dryrun guard test", true, "tester");
		Assertions.assertTrue(dryRes.isOk(), dryRes.getSummary());
		Assertions.assertTrue(observedMutedInsideDryRun.get(), "DryRun 期间必须开启 SandboxExecutionGuard 静默");
		Assertions.assertEquals(0, daoWriteReturn.get(), "DryRun 内 DAO 写操作必须被拦截返回 0 零落库");
		Assertions.assertFalse(SandboxExecutionGuard.isSandboxThreadMuted(), "DryRun 退出后必须恢复为 false");
		Assertions.assertEquals(15, player.getData().getLevel(), "在线玩家内存等级零污染");

		// 3b) 嵌套场景：外层已处于静默态 -> DryRun 结束后保持 true（不被错清为 false）
		SandboxExecutionGuard.setSandboxThreadMuted(true);
		try {
			GmResult nestedRes = svc.execute("testDaoWriteOp", player.getPlayerId(), "{}", "nested muted", true, "tester");
			Assertions.assertTrue(nestedRes.isOk());
			Assertions.assertTrue(SandboxExecutionGuard.isSandboxThreadMuted(), "嵌套沙盒静默上下文不得被内层 DryRun 错误清除");
		} finally {
			SandboxExecutionGuard.setSandboxThreadMuted(false);
		}
	}

	private void cleanLane(long pid) {
		try {
			PlayerSaveCoordinator coord = PlayerSaveCoordinator.shared();
			Field lanesField = PlayerSaveCoordinator.class.getDeclaredField("lanes");
			lanesField.setAccessible(true);
			Map<?, ?> lanes = (Map<?, ?>) lanesField.get(coord);
			if (lanes != null) lanes.remove(pid);
		} catch (Throwable ignored) {
		}
		try {
			PlayerManager.getInstance().getAllPlayer().remove(pid);
		} catch (Throwable ignored) {
		}
	}
}
