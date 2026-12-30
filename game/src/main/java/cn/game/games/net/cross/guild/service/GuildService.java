package cn.game.games.net.cross.guild.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import com.google.protobuf.Message;

import cn.game.core.base.ServerContext;
import cn.game.core.exception.LogicException;
import cn.game.core.net.remote.RemoteProxy;
import cn.game.games.net.cross.guild.Guild;
import cn.game.games.net.cross.guild.GuildBargain;
import cn.game.games.net.cross.guild.GuildConstants;
import cn.game.games.net.cross.guild.GuildHelper;
import cn.game.games.net.cross.guild.GuildManager;
import cn.game.games.net.cross.guild.GuildMember;
import cn.game.games.net.cross.guild.GuildSetting;
import cn.game.games.net.cross.guild.dto.MemberAuthRequest;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.cross.guild.dto.GuildSettingRequest;
import cn.game.protocol.generated.config.GuildBargainConfig;
import cn.game.protocol.generated.config.GuildPermissionsConfig;
import cn.game.protocol.generated.manager.GuildBargainManager;
import cn.game.protocol.generated.manager.GuildPermissionsManager;
import cn.game.protocol.manual.ErrorMsgEnum;
import cn.game.protocol.protobuf.GuildMsg;
import cn.game.protocol.protobuf.GuildMsg.GuildServiceInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildShowInfo;
import cn.game.protocol.protobuf.PbProtocol;
import io.vertx.core.Future;

/**    
 * 公会服务 - 公会系统的核心业务逻辑服务
 * 2025年8月1日 13:33:44
 * @author SYQ
 */
@Component
public class GuildService implements RemoteProxy, GuildServiceInterface {
	private static final GuildServiceInterface INSTANCE  = new GuildService();
	private static final Logger log = LoggerFactory.getLogger(GuildService.class);

	protected GuildService() {
	}

	public static GuildServiceInterface getInstance() {
		return INSTANCE;
	}
	@Bean
	public static GuildServiceInterface guildService() {
		log.info("Spring is getting the bean from static @Bean factory method.");
		return INSTANCE;
	}
    
	/** 失败处理：抛出业务异常 */
	private void fail(ErrorMsgEnum errorMsgEnum) {
		throw new LogicException(errorMsgEnum.ID);
	}

	@Override
	public GuildServiceInfo createGuild(long createPlayerId, String name, String notice, String declaration, int icon, int joinType) {
		Guild guild = GuildManager.getInstance().createGuild(createPlayerId, name, notice, declaration, icon, joinType);
		if (guild == null) {
			fail(ErrorMsgEnum.unknown);
		}
		return guild.toProto();
	}

	/**
	 * 获取公会信息
	 * @param guildId 公会ID
	 * @param playerId 玩家ID
	 * @return 公会信息
	 */
	@Override
	public Guild getGuild(long guildId) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		return guildInfo;
	}
	
	@Override
	public GuildShowInfo getGuildShowInfo(long guildId) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			return null; 
		}
		return guild.toShowProto();
	}
	@Override
	public String getGuildName(long guildId) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			return null; 
		}
		return guild.getName();
	}
	@Override
	public GuildServiceInfo getGuildAllInfoForMember(long guildId) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		return guild.toProto();
	}

	/**
	 * 申请加入公会
	 * @param guildId 公会ID
	 * @param playerId 玩家ID
	 * @param playerName 玩家名称
	 * @param power 战斗力
	 * @return 公会信息
	 */
	@Override
	public GuildServiceInfo applyJoinGuild(long guildId, long playerId) {
		boolean isSandboxPlayer = cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId);
		boolean isSandboxGuild = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(guildId);
		if (isSandboxPlayer != isSandboxGuild) {
			fail(ErrorMsgEnum.illegal_request);
		}
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		if (guildInfo.isHasMember(playerId)) {
			fail(ErrorMsgEnum.zong_men_player_in);
		}
		if (guildInfo.isFull()) {
			fail(ErrorMsgEnum.zong_men_full);
		}
		if (guildInfo.hasApply(playerId) && !guildInfo.isAutoJoin()) {
			fail(ErrorMsgEnum.zong_men_apply_exist);
		}
		if (guildInfo.isApplyFull()) {
			fail(ErrorMsgEnum.zong_men_apply_max);
		}
		// 开启自动加入 则直接加入公会
		if (guildInfo.isAutoJoin() && !guildInfo.isFull()) {
			boolean joinGuild = guildInfo.joinGuild(playerId, GuildConstants.ZONG_MEN_POSITION_BANG_ZHONG);
			if (joinGuild) {
				return guildInfo.toProto(); 
			}
		} else if (guildInfo.getModule().setting.getAutoJoin() == 2) {
			guildInfo.applyJoin(playerId);
		} else {
			fail(ErrorMsgEnum.zong_men_not_allow_join);
		}
		return null;
	}

	/**
	 * 解散公会
	 * @param guildId 公会ID
	 * @param playerId 操作玩家ID
	 * @return 是否成功
	 */
	@Override
	public void dissolveGuild(long guildId, long playerId) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember member = guildInfo.getMember(playerId);
		if (member == null || member.getPosition() != GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		guildInfo.dissolveGuild(2);
	}

	/**
	 * 设置公会配置
	 * @param guildId 公会ID
	 * @param request 设置请求
	 * @return 是否成功
	 */
	@Override
	public boolean setGuildSetting(long guildId, GuildSettingRequest request) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}

		GuildSetting setting = guildInfo.getModule().setting;
		GuildMember member = guildInfo.getMember(request.getOperatorId());
		if (member == null) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		GuildPermissionsConfig permissionsConfig = GuildPermissionsManager.instance().get(member.position);
		if (permissionsConfig == null) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}

		boolean wantRename = !StringUtils.isEmpty(request.getName());
		boolean wantWx = !StringUtils.isEmpty(request.getWx());
		boolean wantNotice = !StringUtils.isEmpty(request.getNotice());
		boolean wantDeclaration = !StringUtils.isEmpty(request.getDeclaration());
		boolean wantIcon = request.getIcon() != 0 && setting.unlockIconMap.containsKey(request.getIcon());
		boolean wantAutoJoin = request.getAutoJoin() == 1 || request.getAutoJoin() == 2 || request.getAutoJoin() == 3;
		boolean wantTianDao = request.getTianDaoLevel() != 0;

		// 阶段一：纯只读权限前置全量校验，防止组合修改在中途失败导致前面字段（如改名）脏写白嫖
		if (wantRename && !permissionsConfig.Rename) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (wantWx && !permissionsConfig.Notice) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (wantNotice && !permissionsConfig.Notice) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (wantDeclaration && !permissionsConfig.Manifesto) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (wantIcon && !permissionsConfig.Icon) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if ((wantAutoJoin || wantTianDao) && !permissionsConfig.Approval) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}

		// 阶段二：权限全部通过后执行原子状态更新
		if (wantRename && !setting.changeGuildName(guildInfo, request.getName(), request.getOperatorName())) {
			fail(ErrorMsgEnum.zong_men_name_repeat);
		}
		if (wantWx) {
			setting.changeWx(request.getWx());
		}
		if (wantNotice) {
			setting.changeNotice(guildInfo, request.getNotice(), request.getOperatorName());
		}
		if (wantDeclaration) {
			setting.changeDeclaration(guildInfo, request.getDeclaration(), request.getOperatorName());
		}
		if (wantIcon) {
			setting.changeIcon(guildInfo, request.getIcon());
		}
		if (wantAutoJoin) {
			setting.setAutoJoin(request.getAutoJoin());
		}
		if (wantTianDao) {
			setting.setTianDaoLevel(request.getTianDaoLevel());
		}
		GuildManager.getInstance().saveSimpleData(guildInfo);
		return true;
	}

	/**
	 * 设置成员职位
	 * @param guildId 公会ID
	 * @param operatorId 操作者ID
	 * @param targetPlayerId 目标玩家ID
	 * @param position 新职位
	 * @return 变更前的旧职位
	 */
	@Override
	public int setMemberPosition(long guildId, long operatorId, long targetPlayerId, int position) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember operator = guildInfo.getMember(operatorId);
		GuildMember targetMember = guildInfo.getMember(targetPlayerId);
		if (operator == null || targetMember == null) {
			fail(ErrorMsgEnum.zong_men_player_member_not_exist);
		}
		GuildPermissionsConfig permissionsConfig = GuildPermissionsManager.instance().get(operator.position);
		if (permissionsConfig == null) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (!permissionsConfig.Posts) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		GuildPermissionsConfig targetPermissionsConfig = GuildPermissionsManager.instance().getNullable(position);
		if (targetPermissionsConfig == null) {
			fail(ErrorMsgEnum.request_parameter_error);
		}
		if (operator == targetMember || position == targetMember.getPosition()) {
			fail(ErrorMsgEnum.request_parameter_error);
		}
		// 严控职级层级：仅现任宗主可转让宗主；非转让场景操作者职级须严格高于目标现职级与目标新职级
		if (position == GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU) {
			if (operator.position != GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU) {
				fail(ErrorMsgEnum.zong_men_permission_not_enough);
			}
		} else {
			if (operator.position >= targetMember.position || operator.position >= position) {
				fail(ErrorMsgEnum.zong_men_permission_not_enough);
			}
			int targetPositionNum = guildInfo.getPositionMemberNum(position);
			if (targetPositionNum >= targetPermissionsConfig.Number) {
				fail(ErrorMsgEnum.zong_men_position_member_num_not_enough);
			}
		}

		int oldPosition = targetMember.getPosition();
		if (position == GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU) {
			// 转让宗主
			guildInfo.zongZhuTransfer(operator, targetMember);
		} else {
			targetMember.setPosition(position);
			guildInfo.handleEvent(GuildConstants.GuildEvenType.ZONG_MEN_POSITION_CHANGE, targetMember.playerId, oldPosition,
					position);
		}
		return oldPosition;
	}

	/**
	 * 退出公会
	 * @param guildId 公会ID
	 * @param playerId 玩家ID
	 * @param playerName 玩家名称
	 * @return 是否成功
	 */
	@Override
	public void quitGuild(long guildId, long playerId, String playerName) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember member = guildInfo.getMember(playerId);
		if (member == null) {
			fail(ErrorMsgEnum.zong_men_player_member_not_exist);
		}
		// 对宗主的处理
		if (member.getPosition() == GuildConstants.ZONG_MEN_POSITION_ZONG_ZHU) {
			// 公会没人了 直接解散
			if (guildInfo.getModule().menMemberMap.size() <= 1) {
				guildInfo.dissolveGuild(4);
			} else {
				// 公会有人存在 则不可退出 需要先把宗主转让出去
				fail(ErrorMsgEnum.zong_men_permission_not_enough);
			}
		} else {
			guildInfo.quitGuild(member, playerName);
		}
	}

	/**
	 * 成员权限管理
	 * @param guildId 公会ID
	 * @param request 权限请求
	 * @return 是否成功
	 */
	@Override
	public void updateMemberAuth(long guildId, long operatorId,String operatorName, int optType, List<Long> targetPidList) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember operator = guildInfo.getMember(operatorId);
		if (operator == null) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		GuildPermissionsConfig permissionsConfig = GuildPermissionsManager.instance().get(operator.position);
		if (permissionsConfig == null) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}

		if (targetPidList == null || targetPidList.isEmpty()) {
			fail(ErrorMsgEnum.request_parameter_error);
		}
		// 权限检查（踢人对应 GuildPermissions.Remove，而非 Rename）
		if ((optType == 1 || optType == 2) && !permissionsConfig.Approval) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}
		if (optType == 3 && !permissionsConfig.Remove) {
			fail(ErrorMsgEnum.zong_men_permission_not_enough);
		}

		// 数据与职级校验（禁止重复目标、禁止操作自身、踢人禁止踢同级或上级）
		java.util.Set<Long> seenPids = new java.util.HashSet<>(targetPidList.size());
		for (Long targetPidObj : targetPidList) {
			if (targetPidObj == null || targetPidObj <= 0L || targetPidObj == operatorId) {
				fail(ErrorMsgEnum.request_parameter_error);
			}
			long targetPid = targetPidObj;
			if (!seenPids.add(targetPid)) {
				fail(ErrorMsgEnum.repeat_request);
			}
			if ((optType == 1 || optType == 2) && !guildInfo.hasApply(targetPid)) {
				fail(ErrorMsgEnum.request_parameter_error);
			}
			if (optType == 3) {
				GuildMember targetMember = guildInfo.getMember(targetPid);
				if (targetMember == null) {
					fail(ErrorMsgEnum.zong_men_player_member_not_exist);
				}
				if (operator.position >= targetMember.position) {
					fail(ErrorMsgEnum.zong_men_permission_not_enough);
				}
			}
		}

		if (optType == 1 && guildInfo.isFull()) {
			for (Long targetPid : targetPidList) {
				guildInfo.getModule().removeApply(targetPid);
			}
			fail(ErrorMsgEnum.zong_men_full);
		}
		// 执行操作
		switch (optType) {
		case 1: // 审批同意添加成员
			guildInfo.addMemberAuth(targetPidList, operatorName);
			break;
		case 2: // 审批拒绝添加成员
			guildInfo.removeApplyAuth(targetPidList, operatorName);
			break;
		case 3: // 踢人
			guildInfo.kickMember(targetPidList, operatorName);
			break;
		}
	}

	@Override
	public int addGuildAsset(long guildId, long playerId, int assetId, int value) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			if (isOfflineVirtualSandboxGuild(guildId, playerId)) {
				return 0;
			}
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		int oldLevel = guildInfo.getLv(); 
		guildInfo.addGuildAsset(playerId, assetId, value);
		int newLevel = guildInfo.getLv(); 

		return newLevel > oldLevel ? newLevel : 0;
	}

	@Override
	public void addMemberContribute(long guildId, long playerId, int value) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember member = guildInfo.getMember(playerId); 
		if (member != null) {
			member.addcontribution(value);
		}
	}

	@Override
	public int[] bargain(long guildId, long playerId) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember member = guildInfo.getMember(playerId);
		if (member == null) {
			fail(ErrorMsgEnum.zong_men_player_member_not_exist);
		}

		GuildBargain bargain = guildInfo.getModule().getBargain();
		int bargainCount = bargain.performBargain(playerId,guildInfo.getLv());
		return new int[] {bargain.getBargainItemId(), bargainCount,bargain.getBargainLogMap().size()};
	}

	@Override
	public GuildServiceInfo randomJoin(long playerId) {
		boolean isSandboxPlayer = cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId);
		String serverId = PlayerHelper.getServerId(playerId); 
		Collection<Guild> allGuild = GuildManager.getInstance().getAllGuild(); 
		for (Guild guild : allGuild) {
            boolean isSandboxGuild = cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(guild.getId());
            if (isSandboxPlayer != isSandboxGuild) {
                continue;
            }
            if (guild.getData().getServerId().equals(serverId) && guild.canAutoJoin()) {
                return ServerContext.getInstance().getProcessor().process(guild.getId(), () -> {
                	if (guild.isFull()) {
                		return null ; 
					}
                	guild.addMember(List.of(playerId)); 
                	return guild.toProto() ; 
                }) ; 
            }
		}
		return null ; 
	}
	

	@Override
	public int[] getBargainPrice(long guildId) {
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null || guildInfo.getModule() == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildBargain bargain = guildInfo.getModule().getBargain();
		if (bargain == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildBargainConfig guildBargainConfig = GuildBargainManager.instance().get(bargain.getBargainItemId());
		if (guildBargainConfig == null) {
			fail(ErrorMsgEnum.config_data_not_found);
		}
		int bargainTotalNum = Math.max(0, bargain.getBargainTotalNum());
		int floorPrice = guildBargainConfig.PriceLow != null && guildBargainConfig.PriceLow.length >= 2
				? guildBargainConfig.PriceLow[1]
				: 0;
		int price = Math.max(floorPrice, guildBargainConfig.Price[1] - bargainTotalNum);
		return new int[] { guildBargainConfig.ID, price };
	}

	@Override
	public void donate(long guildId, long playerId, int donateType) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			if (isOfflineVirtualSandboxGuild(guildId, playerId)) {
				return;
			}
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildMember member = guild.getMember(playerId); 
		if (member != null) {
			member.setTotalDonateCount(member.getTotalDonateCount() + 1);
		}
	}

	private static boolean isOfflineVirtualSandboxGuild(long guildId, long playerId) {
		return cn.game.core.net.vertx.VxHolder.vertx == null
				&& guildId > 0L
				&& cn.game.games.net.game.helper.PlayerSaveCoordinator.isSandboxPlayerId(playerId);
	}

	@Override
	public GuildMsg.GuildLogResponse_40000026 getGuildLogs(long guildId) {
		Guild guild = getGuild(guildId);
		GuildMsg.GuildLogResponse_40000026.Builder res = GuildMsg.GuildLogResponse_40000026.newBuilder();
		if (guild != null && guild.getModule() != null && guild.getModule().optLog != null) {
			List<GuildMsg.GuildLogProto> protoLogs = guild.getModule().optLog.toProto();
			if (protoLogs != null) {
				res.addAllLogList(protoLogs);
			}
		}
		return res.build();
	}

	@Override
	public void broadcastGuildMessage(long guildId, int msgId, byte[] data) {
		Guild info = getGuild(guildId);
		if (info != null) {
			List<Long> memberIdList = new ArrayList<>(info.getModule().menMemberMap.keySet());
			Message message = PbProtocol.getInstance().parseFrom(msgId, data);
			GuildHelper.broadcastNotifyMsgToPlayer(message, msgId, memberIdList);
		}
	}

	@Override
	public boolean hasPendingApplication(long guildId, long playerId) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			return false;
		}
		GuildMember member = guild.getMember(playerId); 
		if (member == null) {
			return false;
		}
		GuildPermissionsConfig guildPermissionsConfig = GuildPermissionsManager.instance().get(member.position); 
		if (guildPermissionsConfig == null || !guildPermissionsConfig.Approval) {
			return false; 
		}
		return guild.hasApply();
	}

	@Override
	public GuildMember getMember(long guildId, long playerId) {
		Guild guild = GuildManager.getInstance().getGuild(guildId);
		if (guild == null) {
			return null;
		}
		return guild.getMember(playerId); 
	}

	@Override
	public void testGuildNewDay() {
		testGuildNewDay(cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxThreadMuted());
	}

	@Override
	public void testGuildNewDay(boolean sandboxOnly) {
		if (ServerContext.getInstance().getRunMode() == null
				|| ServerContext.getInstance().getRunMode().isProduction()) {
			fail(ErrorMsgEnum.production_gm_not_allow);
		}
		Collection<Guild> allGuild = GuildManager.getInstance().getAllGuild();
		for (Guild guild : allGuild) {
			if (sandboxOnly != cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(guild.getId())) {
				continue;
			}
			guild.handleEvent(GuildConstants.GuildEvenType.CROSS_DAY);
		}
	}

	@Override
	public void prepareBargainForAcceptance(long guildId, int bargainItemId, int bargainTotalNum) {
		if (ServerContext.getInstance().getRunMode() == null
				|| ServerContext.getInstance().getRunMode().isProduction()) {
			fail(ErrorMsgEnum.production_gm_not_allow);
		}
		if (!cn.game.games.net.game.gm.acceptance.SandboxExecutionGuard.isSandboxGuildId(guildId)) {
			fail(ErrorMsgEnum.illegal_request);
		}
		Guild guildInfo = GuildManager.getInstance().getGuild(guildId);
		if (guildInfo == null) {
			fail(ErrorMsgEnum.zong_men_not_exist);
		}
		GuildBargain bargain = guildInfo.getModule().getBargain();
		bargain.setBargainItemId(bargainItemId);
		bargain.setBargainTotalNum(bargainTotalNum);
	}
}