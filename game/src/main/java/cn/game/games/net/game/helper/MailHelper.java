package cn.game.games.net.game.helper;

import java.text.ParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map.Entry;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.id.IdUtil;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.util.AsyncUtils;
import cn.game.games.cache.entity.GmMail;
import cn.game.games.cache.entity.Mail;
import cn.game.games.cache.entity.Player;
import cn.game.games.net.data.mapper.GmMailMapper;
import cn.game.games.net.game.constant.MapperConstant;
import cn.game.games.net.game.gm.GmHelper;
import cn.game.games.net.game.manager.PlayerManager;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.remote.GameServerInterface;
import cn.game.games.util.DAO;
import cn.game.protocol.generated.config.MailConfig;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.protobuf.ServerMsg;
import cn.game.util.DateUtil;
import cn.game.util.ServerType;

/**
 * 邮件发送与全服邮件管理帮助类（同步调用接口，跨玩家通知自动在目标节点单向入队玩家邮箱）。
 */
public class MailHelper {

	private static final Logger log = LoggerFactory.getLogger(MailHelper.class);

	/** 全服邮件内存快照。 */
	static List<GmMail> globalMailList = new CopyOnWriteArrayList<>();

	public static boolean sendMail(long receiverId, int mailId, boolean notify) {
		if (mailId == 0) {
			log.warn("sendMail rejected: mailId cannot be 0, receiverId={}", receiverId);
			return false;
		}
		return sendMail(receiverId, mailId, null, null, null, null, 0, null, notify);
	}

	public static boolean sendMail(long receiverId, int mailId, boolean notify, Object... contentArguments) {
		if (mailId == 0) {
			log.warn("sendMail rejected: mailId cannot be 0, receiverId={}", receiverId);
			return false;
		}
		return sendMail(receiverId, mailId, contentArguments, null, null, null, 0, null, notify);
	}

	public static boolean sendMail(long receiverId, int mailId, List<Goods> goods, boolean notify) {
		if (mailId == 0) {
			log.warn("sendMail rejected: mailId cannot be 0, receiverId={}", receiverId);
			return false;
		}
		return sendMail(receiverId, mailId, null, null, null, null, 0, goods, notify);
	}

	/**
	 * 通用同步发邮件入口：跨节点走非实体阻塞节点代理（{@code objectId=0}），由目标节点内部通过 {@link PlayerWriteGuard} 单向投递或有序落盘，消除跨玩家互锁。
	 */
	public static boolean sendMail(long receiverId, int mailId, Object[] contentArguments, String sender, String title,
			String content, int type, List<Goods> attachmentList, boolean notify) {
		try {
			GameServerInterface remoteInterfaceProxy = ServerHelper.getPlayerNodeProxy(receiverId);
			return remoteInterfaceProxy.addMail(receiverId, mailId, contentArguments, sender, title, content, type, attachmentList, notify);
		} catch (Exception e) {
			log.error("发送邮件失败，receiverId = {}, mailId = {}, sender = {}, title = {}, content = {}, type = {}, attachmentList = {}",
					receiverId, mailId, sender, title, content, type, attachmentList, e);
			return false;
		}
	}

	public static boolean sendMailFromPlayer(long receiverId, String sender, String title, String content) {
		return sendMail(receiverId, 0, null, sender, title, content, 3, null, true);
	}

	public static boolean sendPromptMail(long receiverId, int type, String content) {
		return sendMail(receiverId, 0, null, "", "", content, type, null, true);
	}

	@Deprecated
	public static void sendMail2(long receiverId, String sender, String title, String content, byte type,
			List<Entry<Integer, Integer>> rewards, boolean notify) {
		List<Goods> attachmentList = new ArrayList<>();
		for (Entry<Integer, Integer> entry : rewards) {
			Goods goods = new Goods();
			goods.setId(entry.getKey());
			goods.setCount(entry.getValue());
			attachmentList.add(goods);
		}
		sendMail(receiverId, 0, null, sender, title, content, type, attachmentList, notify);
	}

	@Deprecated
	public static void sendMailMultiLanguage(long receiverId, int senderId, int titleId, int contentId, byte type,
			List<Entry<Integer, Integer>> rewards) {
		sendMail2(receiverId, senderId + "", titleId + "", contentId + "", type, rewards, true);
	}

	public static int getNoticeMailId() {
		List<MailConfig> typeList = MailManager.instance().getTypeList(1);
		if (typeList.isEmpty()) {
			return 0;
		}
		return typeList.get(typeList.size() - 1).ID;
	}

	public static boolean isNoticeMail(Mail mail) {
		MailConfig mailConfig = MailManager.instance().getNullable(mail.getMailId());
		return mailConfig != null && mailConfig.Type == 1;
	}

	public static void addGlobalMail(GmMail gmMail) {
		synchronized (globalMailList) {
			for (GmMail mail : globalMailList) {
				if (mail.getId() == gmMail.getId()) {
					return;
				}
			}
			globalMailList.add(gmMail);
			globalMailList.sort(Comparator.comparingLong(GmMail::getId));
		}
		List<Goods> attachmentList = GmHelper.getAttachment(gmMail);
		int mailType = gmMailTypeToPlayerMailType(gmMail.getMailopttype());
		PlayerManager.getInstance().getAllPlayer().values().forEach(player -> {
			long pid = player.getPlayerId();
			PlayerWriteGuard.runOrSubmitAsync(player, () -> {
				try {
					if (PlayerManager.getInstance().getPlayer(pid) != player || player.isIslogouting()) {
						return;
					}
					if (canAddMail(player, gmMail)) {
						List<Goods> playerAttachments = attachmentList == null ? java.util.Collections.emptyList() : new ArrayList<>(attachmentList);
						Mail mail = Mail.valueOf(pid, 0, null, "系统管理员", gmMail.getTitle(),
								gmMail.getContext(), mailType, playerAttachments);
						io.vertx.core.Future<?> sendFuture = player.getMailModule().sendOnline(mail, true);
						if (sendFuture == null || sendFuture.succeeded()) {
							if (player.getMailModule().getGlobalMailId() < gmMail.getId()) {
								player.getMailModule().setGlobalMailId(gmMail.getId());
							}
							log.info("addGlobalMail playerId = {}, mailId = {}", pid, gmMail.getId());
						} else {
							// 仅在邮件确切落库后再在目标玩家邮箱内单调递增推进 globalMailId，避免乱序或下线竞态永久丢全服邮件
							sendFuture.onSuccess(v -> {
								PlayerWriteGuard.runOrSubmitAsync(player, () -> {
									if (PlayerManager.getInstance().getPlayer(pid) == player
											&& !player.isIslogouting()
											&& player.getMailModule().getGlobalMailId() < gmMail.getId()) {
										player.getMailModule().setGlobalMailId(gmMail.getId());
									}
								}).onFailure(advErr -> log.warn("addGlobalMail advance globalMailId dispatch failed: playerId={}, mailId={}",
										pid, gmMail.getId(), advErr));
								log.info("addGlobalMail playerId = {}, mailId = {}", pid, gmMail.getId());
							}).onFailure(dbErr -> log.error("addGlobalMail DB persist failed (globalMailId unchanged): playerId={}, mailId={}",
									pid, gmMail.getId(), dbErr));
						}
					}
				} catch (ParseException e) {
					log.error("addGlobalMail parse time failed: playerId={}, mailId={}", pid, gmMail.getId(), e);
				}
			}).onFailure(err -> log.warn("addGlobalMail dispatch failed: playerId={}, mailId={}", pid, gmMail.getId(), err));
		});
	}

	public static void addGlobalMail(long mailId) {
		GmMail gmMail = DAO.executeSync(GmMailMapper.class, MapperConstant.selectByPrimaryKey, mailId);
		if (gmMail != null) {
			addGlobalMail(gmMail);
		}
	}

	public static void onLoginAddGlobalMail(Player player) {
		for (GmMail gmMail : globalMailList) {
			try {
				if (canAddMail(player, gmMail)) {
					List<Goods> attachmentList = GmHelper.getAttachment(gmMail);
					int mailType = gmMailTypeToPlayerMailType(gmMail.getMailopttype());
					Mail mail = Mail.valueOf(player.getPlayerId(), 0, null, "系统管理员", gmMail.getTitle(),
							gmMail.getContext(), mailType, attachmentList);
					io.vertx.core.Future<?> sendFuture = player.getMailModule().sendOnline(mail, true);
					if (sendFuture != null) {
						cn.game.core.util.AsyncUtils.await(sendFuture);
					}
					player.getMailModule().setGlobalMailId(gmMail.getId());
					log.info("onLoginAddGlobalMail playerId = {}, mailId = {}", player.getPlayerId(), gmMail.getId());
				}
			} catch (ParseException e) {
				log.error("onLoginAddGlobalMail parse time failed: playerId={}, mailId={}", player.getPlayerId(), gmMail.getId(), e);
				throw new RuntimeException(e);
			} catch (Exception dbErr) {
				log.error("onLoginAddGlobalMail DB persist failed, stop advancing globalMailId: playerId={}, mailId={}",
						player.getPlayerId(), gmMail.getId(), dbErr);
				break;
			}
		}
	}

	private static int gmMailTypeToPlayerMailType(byte mailopttype) {
		int mailType;
		if (mailopttype > 2) {
			mailType = mailopttype;
		} else if (mailopttype == 0 || mailopttype == 1) {
			mailType = 2;
		} else {
			mailType = 1;
		}
		return mailType;
	}

	private static boolean canAddMail(Player player, GmMail gmMail) throws ParseException {
		long now = DateUtil.currentTimeMillis();
		if (now < DateUtil.getLongDate(gmMail.getSendStartTimer()) || now > DateUtil.getLongDate(gmMail.getSendEndTimer())) {
			return false;
		}
		if (player.getMailModule().getGlobalMailId() >= gmMail.getId()) {
			return false;
		}

		List<String> serverids = new ArrayList<>();
		if (gmMail.getServerids() != null) {
			String[] serveridStr = gmMail.getServerids().replace("[", "").replace("]", "").split(",");
			for (String serverid : serveridStr) {
				if (serverid.isEmpty()) {
					continue;
				}
				serverids.add(serverid);
			}
			if (!serverids.isEmpty() && !serverids.contains(player.getServerId())) {
				return false;
			}
		}
		long sendStart = DateUtil.getLongDate(gmMail.getSendStartTimer());
		long sendEnd = DateUtil.getLongDate(gmMail.getSendEndTimer());
		if (gmMail.getTimeCheckType() == 0 && (player.getLastLoginTimer() < sendStart || player.getLastLoginTimer() > sendEnd)) {
			return false;
		}
		if (gmMail.getTimeCheckType() == 1 && (player.getCreateTimer() < sendStart || player.getCreateTimer() > sendEnd)) {
			return false;
		}

		if (player.getLevel() < gmMail.getMinLevel() || player.getLevel() > gmMail.getMaxLevel()) {
			return false;
		}
		return true;
	}

	@SuppressWarnings("unchecked")
	public static void initLoadGlobalMail() {
		try {
			List<GmMail> list = (List<GmMail>) DAO.executeSync(GmMailMapper.class, "selectGlobalMailList");
			if (list != null && !list.isEmpty()) {
				globalMailList.clear();
				globalMailList.addAll(list);
				globalMailList.sort(Comparator.comparingLong(GmMail::getId));
			}
		} catch (Exception e) {
			log.error("加载全服邮件失败", e);
		}
	}

	public static boolean removeGlobalMail(long gmMailId) {
		return globalMailList.removeIf(gmMail -> gmMail.getId() == gmMailId);
	}

	public static boolean removeGlobalMail(Integer gmMailId) {
		return gmMailId != null && removeGlobalMail(gmMailId.longValue());
	}

	public static List<GmMail> getGlobalMailList() {
		return globalMailList;
	}

	public static void clearGlobalMail() {
		globalMailList.clear();
	}

	public static void addGlobalGmMail(String content, String serverIds,
			long sendStartTime, long sendEndTime, byte mailType) {
		if (mailType <= 1) {
			throw new RuntimeException("邮件类型错误");
		}
		GmMail gmMail = new GmMail();
		gmMail.setId(IdUtil.getId());
		gmMail.setTitle("");
		gmMail.setContext(content);
		gmMail.setCreateTime(DateUtil.nowDateObj());
		gmMail.setSendName("");
		gmMail.setServerids(serverIds);
		gmMail.setSendStartTimer(DateUtil.getTimeByPattern(new Date(sendStartTime), DateUtil.pattern_en));
		gmMail.setSendEndTimer(DateUtil.getTimeByPattern(new Date(sendEndTime), DateUtil.pattern_en));
		gmMail.setMinLevel(0);
		gmMail.setMaxLevel(999);
		gmMail.setOptFlag((byte) 1);
		gmMail.setTimeCheckType((byte) 2);
		gmMail.setMailopttype(mailType);
		AsyncUtils.await(gmMail.insert());
		addGlobalMail(gmMail);
		VxHolder.broadcastRemoteServer(ServerType.Game,
				ServerMsg.NotifyAddGlobalGmMailRequest_7d000060.newBuilder().setAddGmMailId(gmMail.getId()).build());
	}
}
