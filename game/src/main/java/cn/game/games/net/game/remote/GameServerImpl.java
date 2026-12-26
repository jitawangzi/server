package cn.game.games.net.game.remote;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.id.DistributedObjectType;
import cn.game.core.cache.id.IdCache;
import cn.game.core.exception.LogicException;
import cn.game.core.execute.MailboxProcessor;
import cn.game.core.net.remote.ServerStatus;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.EquiptowerHelp;
import cn.game.games.cache.entity.Friend;
import cn.game.games.cache.entity.Item;
import cn.game.games.cache.entity.Mail;
import cn.game.games.cache.entity.Player;
import cn.game.games.core.GoodsModule;
import cn.game.games.core.SimplePlayer;
import cn.game.games.core.log.GameSSLogger;
import cn.game.games.net.game.gm.hotupdate.CodeHotUpdateManager;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchBundle;
import cn.game.games.net.game.gm.repair.patch.HotRepairPatchRegistry;
import cn.game.games.net.game.helper.FriendHelper;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.manager.GameClientManager;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.manager.PlayerNameManager;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.battle.EquipTowerBattle;
import cn.game.games.net.game.module.mail.MailModule;
import cn.game.protocol.manual.DungeonTypeEnum;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.manual.OpType;
import cn.game.util.JsonUtil;
import io.vertx.core.Future;
import io.vertx.core.Promise;

@Component
public class GameServerImpl implements GameServerInterface {
	private static final Logger log = LoggerFactory.getLogger(GameServerImpl.class);

	@Override
	public boolean addFriend(long playerId, long friendId, String serverId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		java.util.function.Supplier<Boolean> apply = () -> {
			boolean ret = FriendHelper.addFriend(playerId, friendId, serverId, Friend.FRIEND);
			FriendHelper.removeMyApplication(playerId, friendId);
			FriendHelper.removeApplication(playerId, friendId);
			return ret;
		};
		if (player == null) {
			return apply.get();
		}
		if (PlayerWriteGuard.isInPlayerMailbox(playerId)) {
			return PlayerWriteGuard.call(player, apply);
		}
		if (PlayerWriteGuard.isInOtherPlayerMailbox(playerId)) {
			// 跨玩家同进程调用：异步投递进目标玩家邮箱，绝不双向阻塞玩家邮箱造成 A<->B 死锁
			PlayerWriteGuard.submit(player, apply::get)
					.onFailure(err -> log.error("跨玩家邮箱异步投递添加好友失败 playerId={}, friendId={}", playerId, friendId, err));
			return true;
		}
		return PlayerWriteGuard.callInPlayerMailbox(player, apply);
	}

	@Override
	public boolean addResources(long playerId, int id, int value) {
		Player online = PlayerManager.getInstance().getPlayer(playerId);
		if (online != null && PlayerWriteGuard.isInPlayerMailbox(playerId)) {
			PlayerWriteGuard.run(online, () -> PlayerHelper.addResources(online, id, value, OpType.GM));
			return true;
		}
		if (PlayerWriteGuard.isInOtherPlayerMailbox(playerId)) {
			if (online != null) {
				PlayerWriteGuard.submit(online, () -> PlayerHelper.addResources(online, id, value, OpType.GM))
						.onFailure(err -> log.error("跨玩家邮箱异步投递 addResources 失败 playerId={}, id={}, value={}",
								playerId, id, value, err));
			} else {
				PlayerHelper.modifyPlayer(playerId, player -> {
					PlayerHelper.addResources(player, id, value, OpType.GM);
					return true;
				}).onFailure(err -> log.error("跨玩家邮箱异步离线 addResources 失败 playerId={}, id={}, value={}",
						playerId, id, value, err));
			}
			return true;
		}
		AsyncUtils.await(PlayerHelper.modifyPlayer(playerId, player -> {
			PlayerHelper.addResources(player, id, value, OpType.GM);
			return true;
		}));
		return true;
	}

	@Override
	public boolean delResources(long playerId, int itemId, int count) {
		java.util.function.Function<Player, Boolean> mutator = player -> {
			if (itemId > 0) {
				GoodsModule<? extends Item> goodsModule = player.getGoodsModule(itemId);
				long totalCount = goodsModule.getCount(itemId);
				long countDel = count > totalCount ? totalCount : count;
				if (count == 0) {
					countDel = totalCount;
				}
				PlayerHelper.delResources(player, itemId, countDel, OpType.Test);
			} else {
				player.getCurrencyModule().getCurrencyMap().clear();
				player.getItemModule().getId_items().clear();
			}
			return true;
		};
		Player online = PlayerManager.getInstance().getPlayer(playerId);
		if (online != null && PlayerWriteGuard.isInPlayerMailbox(playerId)) {
			return PlayerWriteGuard.call(online, () -> mutator.apply(online));
		}
		if (PlayerWriteGuard.isInOtherPlayerMailbox(playerId)) {
			if (online != null) {
				PlayerWriteGuard.submit(online, () -> mutator.apply(online))
						.onFailure(err -> log.error("跨玩家邮箱异步投递 delResources 失败 playerId={}, itemId={}, count={}",
								playerId, itemId, count, err));
			} else {
				PlayerHelper.modifyPlayer(playerId, mutator)
						.onFailure(err -> log.error("跨玩家邮箱异步离线 delResources 失败 playerId={}, itemId={}, count={}",
								playerId, itemId, count, err));
			}
			return true;
		}
		AsyncUtils.await(PlayerHelper.modifyPlayer(playerId, mutator));
		return true;
	}

	@Override
	public boolean alive() {
		return true;
	}

	@Override
	public void shutdown() {
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		CompletableFuture.runAsync(() -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				log.warn("收到远程 RPC GameServerImpl.shutdown 停服指令: serverId={}", ServerContext.getInstance().getServerId());
				System.exit(0);
			}
		});
	}

	@Override
	public ServerStatus status() {
		ServerStatus status = new ServerStatus();
		status.setOnline(GameClientManager.getInstance().getOnlineCount());
		return status;
	}

	@Override
	public boolean addMail(long receiverId, int mailId, Object[] contentArguments, String sender, String title,
			String content, int type, List<Goods> attachmentList, boolean notify) {
		Mail mail = Mail.valueOf(receiverId, mailId, contentArguments, sender, title, content, type, attachmentList);
		Player player = PlayerManager.getInstance().getPlayer(receiverId);
		if (player != null && player.isOnline() && !player.isIslogouting()) {
			if (PlayerWriteGuard.isInPlayerMailbox(receiverId)) {
				// 玩家自身协议触发的发邮（如背包满补发）：直接在当前邮箱入队异步落库，避免协议内同步阻塞等待 MySQL RTT
				Future<?> insertFuture = PlayerWriteGuard.call(player, () ->
						(PlayerManager.getInstance().getPlayer(receiverId) == player && !player.isIslogouting())
								? player.getMailModule().sendOnline(mail, notify)
								: mail.insert());
				if (insertFuture != null) {
					insertFuture.onFailure(err -> log.error("同邮箱发邮异步落库失败 receiverId={}, mailId={}", receiverId, mailId, err));
				}
				return true;
			}
			if (PlayerWriteGuard.isInOtherPlayerMailbox(receiverId)) {
				// 跨玩家邮箱发邮：异步入箱避免 A<->B 互锁，同时对内层 DAO 落库与兜底写入均挂 ERROR 告警
				java.util.concurrent.atomic.AtomicBoolean persisted = new java.util.concurrent.atomic.AtomicBoolean(false);
				PlayerWriteGuard.runOrSubmitAsync(player, () -> {
					Future<?> insertFuture;
					if (PlayerManager.getInstance().getPlayer(receiverId) == player && !player.isIslogouting()) {
						insertFuture = player.getMailModule().sendOnline(mail, notify);
					} else {
						insertFuture = mail.insert();
					}
					persisted.set(true);
					if (insertFuture != null) {
						insertFuture.onFailure(err -> log.error("跨玩家在线邮件异步落库失败 receiverId={}, mailId={}", receiverId, mailId, err));
					}
				}).onFailure(err -> {
					if (persisted.compareAndSet(false, true)) {
						log.warn("跨玩家在线投递邮件入箱被拒，回退至该玩家有序异步写库通道 receiverId={}, mailId={}", receiverId, mailId, err);
						mail.insert().onFailure(dbErr -> log.error("跨玩家邮件回退落库失败 receiverId={}, mailId={}", receiverId, mailId, dbErr));
					} else {
						log.error("跨玩家在线投递邮件后续阶段异常 receiverId={}, mailId={}", receiverId, mailId, err);
					}
				});
				return true;
			}
			// 非玩家邮箱上下文（GM 审核发邮、排行榜发奖、跨服 RPC 匿名池等）：先确切落库再进入目标邮箱做内存挂载与推送，彻底消除幽灵可领邮件与入箱异常重复落库
			AsyncUtils.await(mail.insert());
			Player latest = PlayerManager.getInstance().getPlayer(receiverId);
			if (latest != null && latest.isOnline() && !latest.isIslogouting()) {
				try {
					PlayerWriteGuard.callInPlayerMailbox(latest, () -> {
						if (PlayerManager.getInstance().getPlayer(receiverId) == latest && !latest.isIslogouting()) {
							latest.getMailModule().attachPersistedOnline(mail, notify);
						}
						return null;
					});
				} catch (Throwable attachErr) {
					log.warn("在线邮件已落库但内存挂载/推送失败（玩家重登可完整加载）: receiverId={}, mailId={}", receiverId, mailId, attachErr);
				}
			}
			return true;
		}
		AsyncUtils.await(mail.insert());
		return true;
	}

	@Override
	public void notifyAddForbidAccount(List<Long> pids, String reason, String timer) {
		pids.forEach(pid -> PlayerManager.getInstance().forbidAccount(pid, reason, timer + "", 0));
	}

	@Override
	public void addGlobalGmMail(int mailId) {
		MailHelper.addGlobalMail(mailId);
	}

	@Override
	public void delGlobalGmMail(int mailId) {
		MailHelper.removeGlobalMail(mailId);
	}

	@Override
	public void notifyDelForbidAccount(List<Long> pids) {
		pids.forEach(pid -> PlayerManager.getInstance().unblockAccount(pid));
	}

	@Override
	public boolean isObjectInCurrentServer(DistributedObjectType type, long objectId) {
		return IdCache.getManager(type).isObjectInCurrentServer(objectId);
	}

	@Override
	public boolean rename(long playerId, String newName) {
		if (PlayerWriteGuard.isInOtherPlayerMailbox(playerId)) {
			throw new IllegalStateException("禁止在另一玩家邮箱内同步调用 rename: currentEntityId="
					+ MailboxProcessor.currentEntityId() + ", targetPlayerId=" + playerId);
		}
		final boolean sandboxRename = cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId)
				|| cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted();
		java.util.function.BiFunction<Player, Boolean, Boolean> doRename = (player, skipContentCheck) -> {
			if (!skipContentCheck && !PlayerHelper.checkContextDataSync(player, newName)) {
				throw new LogicException(ErrorMsgEnum.player_name_illegal.ID);
			}
			String oldName = player.getData().getName();
			if (!sandboxRename) {
				if (!PlayerNameManager.getInstance().tryCreateUser(newName)) {
					throw new LogicException(ErrorMsgEnum.player_name_repeat.ID);
				}
				try {
					PlayerNameManager.getInstance().saveName2Id(newName, playerId);
					player.getData().setName(newName);
				} catch (Throwable t) {
					player.getData().setName(oldName);
					PlayerNameManager.getInstance().removeName(newName);
					throw t;
				}
				if (oldName != null && !oldName.equals(newName)) {
					PlayerNameManager.getInstance().removeName(oldName);
				}
				// 新名已提交且旧名已释放，后续展示缓存与登录服同步均作非致命容错，杜绝瞬时 Redis 抖动导致外层跳过扣费（白嫖改名）
				try {
					PlayerHelper.saveSimplePlayerToRedisSync(player);
				} catch (Throwable t) {
					log.warn("rename saveSimplePlayerToRedisSync failed: playerId={}, newName={}", playerId, newName, t);
				}
				try {
					PlayerHelper.updateUserServerSync(player);
				} catch (Throwable t) {
					log.warn("rename updateUserServerSync failed: playerId={}, newName={}", playerId, newName, t);
				}
			} else {
				player.getData().setName(newName);
			}
			GameSSLogger.getInstance().logrolename(player, newName);
			return true;
		};
		Player online = PlayerManager.getInstance().getPlayer(playerId);
		if (online != null) {
			// 在进入 PlayerWriteGuard 之前执行外部微信内容安全 HTTP 校验，避免持写保护锁跨网络 I/O
			if (!PlayerHelper.checkContextDataSync(online, newName)) {
				throw new LogicException(ErrorMsgEnum.player_name_illegal.ID);
			}
			return PlayerWriteGuard.callInPlayerMailbox(online, () -> doRename.apply(online, true));
		}
		AsyncUtils.await(PlayerHelper.modifyPlayer(playerId, p -> doRename.apply(p, false)));
		return true;
	}

	@Override
	public void addEquipTowerHelp(long playerId, EquiptowerHelp help) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			return;
		}
		PlayerWriteGuard.runOrSubmitAsync(player, () -> {
			EquipTowerBattle equipTower = player.getBattleModule().getBattle(DungeonTypeEnum.EquipTower);
			if (equipTower != null) {
				equipTower.addHelpReward_onLine(help);
			}
		}).onFailure(err -> log.warn("投递装备塔助战在线通知失败 playerId={}", playerId, err));
	}

	@Override
	public SimplePlayer getSimplePlayer(long playerId) {
		Player player = PlayerManager.getInstance().getPlayer(playerId);
		if (player == null) {
			throw new LogicException(ErrorMsgEnum.player_data_not_found.ID);
		}
		return new SimplePlayer(player);
	}

	@Override
	public Future<String> executeOpsRepair(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		// 毫秒级切出 0 号邮箱，防止万级内置算子跨服转发阻塞目标服 0 号邮箱
		Thread.ofVirtual()
				.name("ops-repair-remote-exec-" + playerId)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attachForEntity(playerId)) {
						try {
							cn.game.games.net.game.gm.GmResult result = cn.game.games.net.game.gm.repair.OpsRepairService.getInstance()
									.executeOnlineRemote(repairId, playerId, paramsJson, reason, dryRun, operator, kickAfterRepair, traceId);
							promise.complete(JsonUtil.toJsonString(result));
						} catch (Throwable t) {
							cn.game.core.guard.ArchitectureInvariantError invariant =
									cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
							if (invariant != null) {
								log.error("远端节点执行在线修数触发架构不变量违背 repairId={} playerId={} code={}",
										repairId, playerId, invariant.getInvariantCode(), invariant);
								promise.fail(invariant);
								return;
							}
							cn.game.games.net.game.gm.GmResult fail = cn.game.games.net.game.gm.GmResult.fail(
									ErrorMsgEnum.unknown, "远端节点执行在线修数异常: " + t.getMessage());
							fail.withTraceId(traceId).withDryRun(dryRun);
							promise.complete(JsonUtil.toJsonString(fail));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> executeOpsRepairWithPatch(String repairId, long playerId, String paramsJson, String reason,
			boolean dryRun, String operator, boolean kickAfterRepair, String traceId, String expectedPatchSha256) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		Thread.ofVirtual()
				.name("ops-patch-remote-exec-" + playerId)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attachForEntity(playerId)) {
						try {
							cn.game.games.net.game.gm.GmResult result = cn.game.games.net.game.gm.repair.OpsRepairService.getInstance()
									.executeOnlineRemoteWithPatch(repairId, playerId, paramsJson, reason, dryRun,
											operator, kickAfterRepair, traceId, expectedPatchSha256);
							promise.complete(JsonUtil.toJsonString(result));
						} catch (Throwable t) {
							cn.game.core.guard.ArchitectureInvariantError invariant =
									cn.game.core.guard.ArchitectureInvariantError.findInChain(t);
							if (invariant != null) {
								log.error("远端节点执行热补丁在线修数触发架构不变量违背 repairId={} playerId={} code={}",
										repairId, playerId, invariant.getInvariantCode(), invariant);
								promise.fail(invariant);
								return;
							}
							cn.game.games.net.game.gm.GmResult fail = cn.game.games.net.game.gm.GmResult.fail(
									ErrorMsgEnum.unknown, "远端节点执行热补丁在线修数异常: " + t.getMessage());
							fail.withTraceId(traceId).withDryRun(dryRun);
							promise.complete(JsonUtil.toJsonString(fail));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> loadOpsRepairPatch(String jarFileName, String expectedSha256, String operator, String traceId) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		// 严格移出 0 号邮箱：在独立虚拟线程中执行本地磁盘 I/O、SHA-256 校验、JAR 预扫描与隔离加载
		Thread.ofVirtual()
				.name("ops-patch-remote-load-" + (jarFileName != null ? jarFileName : "unknown"))
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						String serverId = resolveCurrentServerId();
						Map<String, Object> nodeResult = new LinkedHashMap<>();
						nodeResult.put("serverId", serverId);
						nodeResult.put("traceId", traceId != null ? traceId : "");
						try {
							HotRepairPatchBundle bundle = HotRepairPatchRegistry.getInstance()
									.loadLocalPatch(jarFileName, expectedSha256, operator);
							nodeResult.put("ok", true);
							nodeResult.put("patchId", bundle.getPatchId());
							nodeResult.put("jarFileName", bundle.getJarFileName());
							nodeResult.put("sha256", bundle.getSha256());
							nodeResult.put("state", bundle.getState().name());
							nodeResult.put("repairIds", bundle.getRepairIds());
							nodeResult.put("message", "ok");
						} catch (Throwable t) {
							nodeResult.put("ok", false);
							nodeResult.put("error", HotRepairPatchRegistry.describeThrowable(t));
						}
						promise.complete(JsonUtil.toJsonString(nodeResult));
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> unloadOpsRepairPatch(String patchIdOrSha256, String operator, String traceId) {
		String serverId = resolveCurrentServerId();
		try {
			HotRepairPatchRegistry.UnloadResult result = HotRepairPatchRegistry.getInstance()
					.unloadLocalPatch(patchIdOrSha256, operator);
			Map<String, Object> nodeResult = result.toResultMap(serverId);
			nodeResult.put("traceId", traceId != null ? traceId : "");
			return Future.succeededFuture(JsonUtil.toJsonString(nodeResult));
		} catch (Throwable t) {
			Map<String, Object> nodeResult = new LinkedHashMap<>();
			nodeResult.put("serverId", serverId);
			nodeResult.put("ok", false);
			nodeResult.put("error", HotRepairPatchRegistry.describeThrowable(t));
			return Future.succeededFuture(JsonUtil.toJsonString(nodeResult));
		}
	}

	@Override
	public Future<String> listOpsRepairPatches() {
		String serverId = resolveCurrentServerId();
		try {
			Map<String, Object> snap = HotRepairPatchRegistry.getInstance().buildLocalStatusSnapshot(serverId);
			return Future.succeededFuture(JsonUtil.toJsonString(snap));
		} catch (Throwable t) {
			Map<String, Object> fail = new LinkedHashMap<>();
			fail.put("serverId", serverId);
			fail.put("ok", false);
			fail.put("error", HotRepairPatchRegistry.describeThrowable(t));
			return Future.succeededFuture(JsonUtil.toJsonString(fail));
		}
	}

	@Override
	public Future<String> screenOnlinePlayers(String filterJson, String traceId) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		// 毫秒级切出 0 号邮箱，只读扫描本服在线内存玩家轻量摘要
		Thread.ofVirtual()
				.name("ops-screening-remote-" + (traceId != null ? traceId : "0"))
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						try {
							String json = cn.game.games.net.game.gm.repair.OpsPlayerScreeningService.getInstance()
									.screenLocalOnlinePlayers(filterJson, traceId);
							promise.complete(json);
						} catch (Throwable t) {
							Map<String, Object> fail = new LinkedHashMap<>();
							fail.put("serverId", resolveCurrentServerId());
							fail.put("ok", false);
							fail.put("error", HotRepairPatchRegistry.describeThrowable(t));
							fail.put("items", List.of());
							promise.complete(JsonUtil.toJsonString(fail));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> loadOpsRepairPatchFromArtifact(
			String artifactKey,
			String artifactName,
			String expectedSha256,
			String operator,
			String traceId) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		// 毫秒级切出 0 号邮箱，在独立虚拟线程拉取 Redis 制品槽并执行内存隔离加载
		Thread.ofVirtual()
				.name("ops-patch-remote-artifact-" + (artifactName != null ? artifactName : "unknown"))
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						try {
							Map<String, Object> res = cn.game.games.net.game.gm.repair.patch.HotRepairPatchClusterCoordinator
									.getInstance()
									.loadFromArtifactSlot(artifactKey, artifactName, expectedSha256, operator, traceId);
							promise.complete(JsonUtil.toJsonString(res));
						} catch (Throwable t) {
							Map<String, Object> fail = new LinkedHashMap<>();
							fail.put("serverId", resolveCurrentServerId());
							fail.put("ok", false);
							fail.put("error", HotRepairPatchRegistry.describeThrowable(t));
							promise.complete(JsonUtil.toJsonString(fail));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> dryRunCodeHotUpdate(String requestJson) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		// 严格毫秒级切出 0 号邮箱，避免磁盘 IO / ASM 预检 / retransform 阻塞 VertxRPCService
		Thread.ofVirtual()
				.name("gm-hotupdate-rpc-", 0)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						String serverId = resolveCurrentServerId();
						try {
							Map<String, Object> req = parseRpcRequestMap(requestJson);
							String artifactName = asString(req.get("artifactName"));
							String expectedSha256 = asString(req.get("expectedSha256"));
							String operator = asString(req.get("operator"));
							String reason = asString(req.get("reason"));
							Map<String, Object> res = CodeHotUpdateManager.getInstance()
									.dryRun(artifactName, expectedSha256, operator, reason);
							promise.complete(JsonUtil.toJsonString(res));
						} catch (Throwable t) {
							promise.complete(JsonUtil.toJsonString(buildHotUpdateRpcError(serverId, "DRYRUN_RPC_ERROR", t)));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> applyCodeHotUpdate(String requestJson) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		Thread.ofVirtual()
				.name("gm-hotupdate-rpc-", 0)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						String serverId = resolveCurrentServerId();
						try {
							Map<String, Object> req = parseRpcRequestMap(requestJson);
							String txId = asString(req.get("txId"));
							String artifactName = asString(req.get("artifactName"));
							String expectedSha256 = asString(req.get("expectedSha256"));
							String operator = asString(req.get("operator"));
							String reason = asString(req.get("reason"));
							Map<String, String> baselineMap = asStringMap(req.get("expectedClassCurrentSha256Map"));
							Map<String, Object> res = CodeHotUpdateManager.getInstance()
									.apply(txId, artifactName, expectedSha256, baselineMap, operator, reason);
							promise.complete(JsonUtil.toJsonString(res));
						} catch (Throwable t) {
							promise.complete(JsonUtil.toJsonString(buildHotUpdateRpcError(serverId, "APPLY_RPC_ERROR", t)));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> rollbackCodeHotUpdate(String requestJson) {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		Thread.ofVirtual()
				.name("gm-hotupdate-rpc-", 0)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						String serverId = resolveCurrentServerId();
						try {
							Map<String, Object> req = parseRpcRequestMap(requestJson);
							String mode = asString(req.get("mode"));
							String txId = asString(req.get("txId"));
							String operator = asString(req.get("operator"));
							String reason = asString(req.get("reason"));
							Map<String, Object> res = CodeHotUpdateManager.getInstance()
									.rollback(mode, txId, operator, reason);
							promise.complete(JsonUtil.toJsonString(res));
						} catch (Throwable t) {
							promise.complete(JsonUtil.toJsonString(buildHotUpdateRpcError(serverId, "ROLLBACK_RPC_ERROR", t)));
						}
					}
				});
		return promise.future();
	}

	@Override
	public Future<String> queryCodeHotUpdateStatus() {
		Promise<String> promise = Promise.promise();
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		Thread.ofVirtual()
				.name("gm-hotupdate-rpc-", 0)
				.start(() -> {
					try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
						String serverId = resolveCurrentServerId();
						try {
							Map<String, Object> snap = CodeHotUpdateManager.getInstance().buildLocalStatusSnapshot(serverId);
							promise.complete(JsonUtil.toJsonString(snap));
						} catch (Throwable t) {
							promise.complete(JsonUtil.toJsonString(buildHotUpdateRpcError(serverId, "STATUS_RPC_ERROR", t)));
						}
					}
				});
		return promise.future();
	}

	private Map<String, Object> parseRpcRequestMap(String requestJson) {
		if (requestJson == null || requestJson.isBlank()) {
			return new LinkedHashMap<>();
		}
		Map<String, Object> parsed = JsonUtil.parseObject(requestJson, new TypeReference<Map<String, Object>>() {
		});
		return parsed != null ? parsed : new LinkedHashMap<>();
	}

	private Map<String, String> asStringMap(Object raw) {
		Map<String, String> out = new LinkedHashMap<>();
		if (raw instanceof Map<?, ?> map) {
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				if (entry.getKey() != null && entry.getValue() != null) {
					out.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
				}
			}
		}
		return out;
	}

	private String asString(Object raw) {
		return raw != null ? String.valueOf(raw) : "";
	}

	private Map<String, Object> buildHotUpdateRpcError(String serverId, String status, Throwable t) {
		Map<String, Object> fail = new LinkedHashMap<>();
		fail.put("ok", false);
		fail.put("status", status);
		fail.put("serverId", serverId);
		fail.put("error", CodeHotUpdateManager.describeThrowable(t));
		fail.put("summary", CodeHotUpdateManager.describeThrowable(t));
		return fail;
	}

	private String resolveCurrentServerId() {
		try {
			String sid = ServerContext.getInstance().getServerId();
			return sid != null ? sid : "";
		} catch (Throwable t) {
			return "";
		}
	}
}
