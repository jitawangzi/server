package cn.game.games.net.game.module.mail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.ListIterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.annotation.JsonIgnore;

import cn.game.core.guard.ArchitectureInvariantError;
import cn.game.games.cache.entity.Mail;
import cn.game.games.core.BasePlayerModule;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.RequestInvariantAuditor;
import cn.game.games.net.data.mapper.MailMapper;
import cn.game.games.net.game.helper.MailHelper;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.module.award.Goods;
import cn.game.games.net.game.module.award.RewardHelper;
import cn.game.games.util.PbBuilder;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.MailConfig;
import cn.game.protocol.generated.manager.MailManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.MailMsg.MailInfo;
import cn.game.protocol.protobuf.MailMsg.MailNewPush_12010001;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo.Builder;
import cn.game.protocol.protobuf.RewardMsg.RewardInfo;
import cn.game.util.DateUtil;
import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;

/** 邮件独立表状态与查询；分页只读取已装载邮箱，写入口沿用显式DbEntity存储。 */
public class MailModule extends BasePlayerModule  {
	private static EventTypeEnum[] events = new EventTypeEnum[] { EventTypeEnum.LoginSuccess };

	@JsonIgnore
	private Map<Long, Mail> mails = new ConcurrentHashMap<>();

	/** 公告邮件比较特殊，保存一个不删除。设置删除标记位，为了服务器一次更新只发一次公告邮件  */
	@JsonIgnore
	private volatile Mail notice;
	/**
	 * 领取过的全服邮件版本号
	 */
	private volatile long globalMailId;

	public Future<@Nullable Object> sendOnline(Mail mail, boolean notify) {
		Future<@Nullable Object> mailFuture = mail.insert();
		if (mailFuture == null || mailFuture.succeeded()) {
			// 同步直通/沙盒静音路径已直接完成，立即挂载内存并按需推送
			attachPersistedOnline(mail, notify);
			return mailFuture;
		}
		// 仅在数据库落库确认成功后，回到目标玩家串行邮箱挂载内存并推送客户端，杜绝落库失败产生可领取幽灵邮件
		mailFuture.onSuccess(v -> {
			cn.game.games.net.game.helper.PlayerWriteGuard.runOrSubmitAsync(player, () -> {
				if (cn.game.games.net.game.manager.PlayerManager.getInstance().getPlayer(playerId) == player
						&& !player.isIslogouting()) {
					attachPersistedOnline(mail, notify);
				}
			}).onFailure(dispatchErr -> log.warn("在线邮件落库后入箱推送失败（玩家重登可完整加载）: playerId={}, mailId={}",
					playerId, mail.getId(), dispatchErr));
		}).onFailure(err -> log.error("在线邮件异步落库失败（未挂载内存亦未推送客户端）: playerId={}, mailId={}",
				playerId, mail.getId(), err));
		return mailFuture;
	}

	/**
	 * 挂载已完成数据库落盘的邮件至在线玩家内存并按需推送客户端（不重复执行 {@code mail.insert()}）。
	 *
	 * @param mail 已确切入库的邮件实体
	 * @param notify 是否推送 {@code MailNewPush_12010001}
	 */
	public void attachPersistedOnline(Mail mail, boolean notify) {
		putMailInMemory(mail);
		pushOnlineMail(mail, notify);
	}

	private void pushOnlineMail(Mail mail, boolean notify) {
		if (notify && player.getGameClient() != null) {
			try {
				MailInfo mailInfo = PbBuilder.buildMailInfo(mail);
				player.getGameClient().sendProtocol(MailNewPush_12010001.newBuilder().setMail(mailInfo).build());
			} catch (Throwable t) {
				log.warn("在线邮件推送客户端失败（邮件已入库）: playerId={}, mailId={}", playerId, mail.getId(), t);
			}
		}
	}

	private void putMailInMemory(Mail mail) {
		if (MailHelper.isNoticeMail(mail)) {
			if (notice != null) {
				forceDeleteSystemMail(notice);
				notice = mail;
			} else {
				notice = mail;
			}
		}
		mails.put(mail.getId(), mail);
	}

	public Mail get(long id) {

		return this.mails.get(id);
	}

	public boolean delete(long id) {
//		Mail mail = get(id);
//		if(mail!=null&&mail.getType()==MailType.DASHENG_XUN_SHAN.getValue()) {
//			return true;
//		}
		Mail remove = this.mails.get(id); 
		return delete(remove);
	}

	public boolean delete(Mail mail) {
		if (mail != null) {
			if (!mail.getSee()) {
				// 未查看邮件不能删除
				return false; 
			}
			if (MailRewards.claimable(mail, DateUtil.currentTimeSeconds())) {
				// 仍有未领取的有效附件邮件不得被删除，防止玩家一键删已读误销毁未领奖励
				return false;
			}
			this.mails.remove(mail.getId());
			if (mail == notice) {
				mail.setIsDeleted(true);
				mail.update();
			} else {
				mail.delete();
			}
			return true;
		}
		return false;
	}

	/**
	 * 系统级邮件清理（用于过期邮件回收、超上限淘汰与公告版本替换），不受玩家未读守卫阻塞并确保持久化落盘。
	 */
	private void forceDeleteSystemMail(Mail mail) {
		if (mail == null) {
			return;
		}
		this.mails.remove(mail.getId());
		if (mail == notice) {
			mail.setIsDeleted(true);
			mail.update();
		} else {
			mail.delete();
		}
	}

	/** 
	 * 按类型删除邮件
	 * @param type
	 * @return
	 */
	public void deleteByType(int type) {
		List<Mail> delList = new ArrayList<>();
		for (Mail mail : this.mails.values()) {
			if (mail.getType() == type) {
				delList.add(mail);
			}
		}
		for (Mail mail : delList) {
			delete(mail);
		}
	}
	public void deleteAll() {
		List<Mail> delList = new ArrayList<>(this.mails.values());
		for (Mail mail : delList) {
			delete(mail);
		}
	}

	public Collection<Mail> list() {

		return this.mails.values();
	}

	/**
	 * 查询当前玩家邮箱，不更新已读、领取、数据库或其他模块。
	 * @param filter 0全部、1未读、2当前可领取
	 * @param size 已解析的有限页大小
	 * @param cursor 相同玩家及筛选的分页游标
	 * @return 有序邮件和后续游标
	 */
	public MailPage.Result page(int filter, int size, String cursor) {
		return MailPage.select(mails.values(), playerId, filter, size, cursor, DateUtil.currentTimeSeconds());
	}

	/**
	 * 兼容没有任何已知字段的旧请求，保留完整ALL列表；新客户端须显式设置筛选或页大小启用有界分页。
	 * @return 当前玩家可见邮件的稳定倒序列表，不更新实体
	 */
	public List<Mail> legacyList() {
		return mails.values().stream().filter(mail -> mail.getPlayerId() == playerId && !mail.getIsDeleted())
				.sorted(Comparator.comparingInt(Mail::getCreateTime).thenComparingLong(Mail::getId).reversed()).toList();
	}

	public boolean hasNoRead() {

		for (Mail mail : this.mails.values())
		{
			if (!mail.getSee())
			{
				return true ; 
			}
		}
		return false;
	}

	public Mail see(long id) {

		Mail mail = get(id);
		if (mail == null) {
			return null;
		}
		if (!mail.getSee()) {
			mail.setSee(true);
			mail.setSeeTime(DateUtil.currentTimeSeconds());
			mail.update();
		}
		return mail ; 
	}

	public void seeBatch() {
		Collection<Mail> values = this.mails.values();
		for (Mail mail : values) {
			if (!mail.getSee()) {
				see(mail.getId());
			}
		}
	}

	/**
	 * 按与筛选一致的邮件资格领取，合格项才标记已读及已领并发起原独立表异步更新。
	 * @param id 当前玩家邮箱内的唯一邮件ID
	 * @return 实际奖励结果；不合格时为空，本返回不代表异步数据库更新已确认
	 */
	public List<RewardInfo> receive(long id) {
		List<RewardInfo> list = new ArrayList<>();

		Mail mail = get(id);
		// 筛选和实际领取共用资格，避免空奖励、坏配置或过期邮件先被标记领取。
		if (mail != null && mail.getPlayerId() == playerId && MailRewards.claimable(mail, DateUtil.currentTimeSeconds())) {
			List<Goods> attachmentList = MailRewards.attachments(mail);
			{

				mail.setReceive(true);
				mail.setReceiveTime(DateUtil.currentTimeSeconds());

				if (!mail.getSee()) {
					mail.setSee(true);
					mail.setSeeTime(DateUtil.currentTimeSeconds());
				}

				/*for (Goods goods : attachmentList) {
					List<RewardItem> addResources = PlayerHelper.addResources(player, goods.getId(), goods.getCount(), false);
					list.addAll(addResources);
				}*/
				if (attachmentList != null && !attachmentList.isEmpty()) {
					list = PlayerHelper.addResources(player, attachmentList, OpType.Mail);
				} else {
					MailConfig mailConfig = MailManager.instance().get(mail.getMailId());
					list = PlayerHelper.addResources(player, mailConfig.Reward, OpType.Mail);
				}
				mail.update();
			}
		}
		return list;
	}

	public List<RewardInfo> receiveBatch() {

		List<RewardInfo> list = new ArrayList<RewardInfo>();
		Collection<Mail> values = this.mails.values();

		for (Mail mail : values) {
			if (!mail.getReceive()) {
				List<RewardInfo> receive = receive(mail.getId());
				list.addAll(receive);
			}
		}
		RewardHelper.mergeRewards(list);
		return list;
	}

	@Override
	public EventTypeEnum[] getEventTypes() {
		return events;
	}

	@Override
	public void handleEvent(PlayerEvent event) {

		switch (event.getType()) {

			case LoginSuccess : {
			checkNoticeMail();
			break;
		}
		}

	}

	@Override
	public Class<?>[] defaultDbMapperClass() {
		return new Class<?>[] { MailMapper.class };
	}

	@Override
	protected void initFromDb(ListIterator<?> iterator) {
		List<Mail> mails = (List<Mail>) iterator.next(); 
		for (Mail mail : mails)
		{
			this.mails.put(mail.getId(), mail) ; 
		}
	}
	@Override
	public void initFromDbAfter() {
		// 恢复公告引用、移除已软删公告与清理已过期邮件（不依赖玩家已读标记，防过期未读邮件永久堆积）
		int nowTimeSeconds = DateUtil.currentTimeSeconds();
		List<Mail> expiredMails = new ArrayList<>();
		List<Long> softDeletedIds = new ArrayList<>();
		for (Mail mail : this.mails.values()) {
			MailConfig mailConfig = MailManager.instance().getNullable(mail.getMailId());
			boolean isNotice = mail.getType() == 1 || (mailConfig != null && mailConfig.Type == 1);
			if (isNotice) {
				notice = mail;
				if (mail.getIsDeleted()) {
					softDeletedIds.add(mail.getId());
				}
				continue;
			}
			if (mail.getIsDeleted()) {
				softDeletedIds.add(mail.getId());
				continue;
			}
			int expireTime = mail.getExpireTime();
			if (expireTime <= 0) {
				continue;
			}
			if (mailConfig != null && nowTimeSeconds > expireTime) {
				expiredMails.add(mail);
			}
		}
		for (Long softDeletedId : softDeletedIds) {
			this.mails.remove(softDeletedId);
		}
		for (Mail expired : expiredMails) {
			forceDeleteSystemMail(expired);
		}
		if (mails.size() > GlobalConst.MailMax) {
			int delCount = mails.size() - GlobalConst.MailMax;
			List<Mail> list = new ArrayList<>(mails.values());
			Collections.sort(list, new Comparator<Mail>() {
				@Override
				public int compare(Mail o1, Mail o2) {
					return o1.getCreateTime() - o2.getCreateTime();
				}
			});

			for (int i = 0; i < delCount; i++) {
				forceDeleteSystemMail(list.get(i));
			}
		}
	}

	private void checkNoticeMail() {

		//检测 是否有新的全服邮件待领取
		MailHelper.onLoginAddGlobalMail(player);

		int noticeMailId = MailHelper.getNoticeMailId();
		if (noticeMailId > 0) {
//			MailConfig mailConfig = MailManager.instance().get(noticeMailId); 
			if (notice == null) {
				Mail mail = Mail.valueOfMailId(playerId, noticeMailId);
				sendOnline(mail, false);
			} else {
				// 更新公告邮件
				if (notice.getMailId() != 0 && notice.getMailId() != noticeMailId) {
					Mail mail = Mail.valueOfMailId(playerId, noticeMailId);
					this.mails.remove(notice.getId());
					notice = null;
					sendOnline(mail, false);
				}
			}
		}
	};

	@Override
	public void buildPlayerAllInfo(Builder builder) {

	}
	
	@Override
	public boolean alwaysStoreDataInStandaloneTable() {
		return true ;
	}

	public long getGlobalMailId() {
		return globalMailId;
	}

	public void setGlobalMailId(long globalMailId) {
		this.globalMailId = globalMailId;
	}

	@Override
	public Object inspectState() {
		Map<String, Object> snapshot = new LinkedHashMap<>();
		snapshot.put("globalMailId", globalMailId);
		snapshot.put("noticeMailId", notice != null ? notice.getMailId() : 0);
		snapshot.put("mailCount", mails != null ? mails.size() : 0);
		snapshotBoundedList(mails != null ? mails.values() : null, mail -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", mail.getId());
			item.put("mailId", mail.getMailId());
			item.put("type", mail.getType());
			item.put("title", mail.getTitle());
			item.put("see", mail.getSee());
			item.put("receive", mail.getReceive());
			item.put("isDeleted", mail.getIsDeleted());
			item.put("createTime", mail.getCreateTime());
			item.put("expireTime", mail.getExpireTime());
			return item;
		}, snapshot, "mails", "mailsTruncated");
		return snapshot;
	}

	/**
	 * 只读自检邮件模块内生业务不变量，拦截跨玩家串号、键与实体 ID 失配、负版本号/负时间戳、
	 * 已领奖却未读非法态以及未删公告邮件脱离主索引。
	 */
	@Override
	public void checkModuleInvariants() {
		if (this.mails == null) {
			failMailInvariant("mails 容器为 null");
		}
		if (this.globalMailId < 0L) {
			failMailInvariant("globalMailId 为负数 globalMailId=" + this.globalMailId);
		}
		Mail currentNotice = this.notice;
		if (currentNotice != null) {
			if (this.playerId != 0L && currentNotice.getPlayerId() != 0L
					&& currentNotice.getPlayerId() != this.playerId) {
				failMailInvariant("公告邮件归属玩家不一致 owner=" + this.playerId
						+ ", noticePlayerId=" + currentNotice.getPlayerId());
			}
			if (!currentNotice.getIsDeleted() && this.mails.get(currentNotice.getId()) != currentNotice) {
				failMailInvariant("未删除的公告邮件未挂载于 mails 索引 mailId=" + currentNotice.getId());
			}
		}
		for (Map.Entry<Long, Mail> entry : this.mails.entrySet()) {
			Long key = entry.getKey();
			Mail mail = entry.getValue();
			if (key == null || mail == null) {
				failMailInvariant("mails 存在空键值条目 key=" + key + ", mail=" + mail);
			}
			if (mail.getId() <= 0L || mail.getId() != key) {
				failMailInvariant("邮件主键非法或与索引键不一致 key=" + key + ", entityId=" + mail.getId());
			}
			if (this.playerId != 0L && mail.getPlayerId() != 0L && mail.getPlayerId() != this.playerId) {
				failMailInvariant("邮件归属 playerId 与当前模块不一致 mailId=" + key
						+ ", owner=" + this.playerId + ", mailPlayerId=" + mail.getPlayerId());
			}
			if (mail.getCreateTime() < 0 || mail.getSeeTime() < 0 || mail.getReceiveTime() < 0) {
				failMailInvariant("邮件时间戳为负数 mailId=" + key
						+ ", createTime=" + mail.getCreateTime()
						+ ", seeTime=" + mail.getSeeTime()
						+ ", receiveTime=" + mail.getReceiveTime());
			}
			if (mail.getReceive() && mail.getReceiveTime() > 0 && !mail.getSee()) {
				failMailInvariant("已领取邮件处于未读非法状态 mailId=" + key
						+ ", receiveTime=" + mail.getReceiveTime());
			}
		}
	}

	private void failMailInvariant(String detail) {
		throw new ArchitectureInvariantError(
				RequestInvariantAuditor.CODE_MODULE_INVARIANT_VIOLATION,
				this.playerId,
				"MailModule: " + detail);
	}
}
