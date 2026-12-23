package cn.game.login.net.clientpacket.vertx;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.InvalidProtocolBufferException;

import cn.game.core.base.ActiveServerListManager;
import cn.game.core.base.ServerContext;
import cn.game.core.base.ServerList;
import cn.game.core.base.ServerListManager;
import cn.game.core.base.VirtualServerRegistry.VirtualServerView;
import cn.game.core.cache.CacheType;
import cn.game.core.zookeeper.server.ValidServerService;
import cn.game.login.cache.entity.User;
import cn.game.login.cache.entity.UserServer;
import cn.game.login.mapper.UserServerMapper;
import cn.game.login.net.clientpacket.vertx.gm.IpWhitelistManger;
import cn.game.protocol.custom.ServerItem;
import cn.game.protocol.protobuf.Account.AccountErrorCode;
import cn.game.protocol.protobuf.Account.AccountServerList;
import cn.game.protocol.protobuf.Account.AccountServerListResponse;
import cn.game.protocol.protobuf.Account.HttpResult;
import cn.game.protocol.protobuf.Account.MyServerInfo;
import cn.game.protocol.protobuf.Account.ServerInfo;
import cn.game.util.DateUtil;
import cn.game.util.RedisUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringContextLoader;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;

@VertxRoute("/account/server_list")
public class VertxServerListReq implements BaseVertxHandler {

	protected static final Logger log = LoggerFactory.getLogger(VertxServerListReq.class);

	@Override
	public void handle(RoutingContext context) {
//		ServerListResp resp = new ServerListResp();
//		HttpServerRequest request = context.request();

//		JsonObject bodyAsJson = context.getBodyAsJson();
//		String passportSessionId = bodyAsJson.getString("passport_session_id");
//		log.info("服务器列表，sessionId: " + passportSessionId);
		HttpServerResponse response = context.response().putHeader("content-type", "application/octet-stream");
		SocketAddress remoteAddress = context.request().remoteAddress();
		byte[] bytes = context.body().buffer().getBytes();
		AccountServerList from = null;
		try {
			from = AccountServerList.parseFrom(bytes);
		} catch (InvalidProtocolBufferException e) {
			log.error("AccountServerList parseFrom failed, remote={}, errClass={}\n{}",
					remoteAddress, e.getClass().getName(), cn.game.util.log.LogContext.formatMaskedThrowable(e));
			context.fail(400, e);
			return;
		}
		String passportSessionId = from.getPassportSessionId();
		AccountServerListResponse.Builder resp = AccountServerListResponse.newBuilder();
		// 查询用户
		User user = UserHelper.getUserBySessionId(passportSessionId);

		if (user == null) {
			HttpResult httpResult = HttpResult.newBuilder()
					.setErrorMsg("可能未登陆")
					.setErrorCode(AccountErrorCode.PASSPORT_SESSION_ERROR)
					.build();
			response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
			return;
		}
//		String myServerId  = RedisUtil.get(CacheType.PLAYER_SERVER_ID.key(user.getId())); 
		// 所有配置的服务器
		Collection<ServerList> serversList = ServerListManager.getInstance().getServerList();
		Collection<String> activeServerSet = ActiveServerListManager.getInstance().getServerSet(ServerType.Game);

		List<ServerInfo> serverItems = new ArrayList<>();
//		List<ServerItem> myServerItems = new ArrayList<>();
//		List<ServerList> myServerList = new ArrayList<>();
		ServerInfo item;

//		java.util.Collections.sort(serversList);
		for (ServerList server : serversList) {
//			if (type != server.getType()) {
//				continue;
//			}
			// 检查开服时间：当前时间在开服时间之后的服务器才显示
			Date openTime = DateUtil.parseDate(server.getServerOpenTime());
			if (openTime.after(new Date())) {
				continue;
			}
			int status = server.getStatus();
			// 实际没有启动的服务器，不下发。
			if (!activeServerSet.contains(server.getServerId())) {
				if (ServerContext.getInstance().getRunMode().isTest()) {
					status = ServerList.STATUS_SHUTDOWN;
				} else {
					continue;
				}
			}
			// 设置为停服状态的先不发下去
			if (status == ServerList.STATUS_SHUTDOWN) {
				continue;
			}
			if (server.getMaxOnline() != null && server.getMaxOnline() > 0 && status == ServerList.STATUS_RUN) {
				int playerCount = ActiveServerListManager.getInstance().getPlayerCount(server.getServerId());
				if (playerCount >= server.getMaxOnline()) {
					status = ServerList.STATUS_FULL;
					// 满了先不发下去。
					continue;
				}
			}

			// 设置为维护状态的，或者已满的， 仅ip白名单可进
			if (status == ServerList.STATUS_MAINTANCE || status == ServerList.STATUS_FULL) {
				if (!IpWhitelistManger.getInstance().isIpWhitelist(remoteAddress.hostAddress())) {
					continue;
				}
			}
			boolean isGm = false;
			if (user != null) {
				// 非gm跳过不开放的服务器
//				if (u.getIsGm() == 0 && server.getStatus() != ServerList.STATUS_RUN) {
//					continue;
//				}
				isGm = user.getIsGm();
			}
			item = formatProto(server, status, isGm);
			serverItems.add(item);
		}

		ValidServerService validGameService = ServerContext.getInstance().getValidGameService();
		List<VirtualServerView> validServers = validGameService.getValidServerList();
		resp.setTotalServerCount(validServers.size());
		UserServerMapper bean = SpringContextLoader.getContext().getBean(UserServerMapper.class); 
		List<UserServer> userServers = bean.selectByUserId(user.getId()); 
		for (UserServer userServer : userServers) {
			MyServerInfo.Builder myBuilder = MyServerInfo.newBuilder();
			myBuilder.setLastEnterTime((int) (userServer.getUpdatedAt().getTime() /1000)) ;
			myBuilder.setLevel(userServer.getPlayerLevel()); 
			myBuilder.setName(userServer.getPlayerName());
			myBuilder.setServerId(userServer.getServerId()); 
			myBuilder.setPlayerId(userServer.getPlayerId()+""); 
			resp.addMyServerList(myBuilder.build());
		}
		response.end(Buffer.buffer(resp.addAllServers(serverItems).build().toByteArray()));

	}

	private ServerItem format(ServerList server, boolean isGm) {
		ServerItem item = new ServerItem();
		item.setServerId(server.getServerId());
		item.setName(server.getName());
		item.setIp(server.getIp());
//		item.setInternalIp(server.getScenseInternalIp());
		item.setPort(server.getPort());
//		item.setInternalPort(server.getScenseInternalPort());
		item.setStatus(server.getStatus());

		switch (server.getStatus()) {
		// 开启
		case ServerList.STATUS_RUN:
			// TODO 需要区分4种状态

			item.setVisible(1);
			item.setCanEnter(1);
			item.setName(item.getName());
			item.setNameColor(0x00ff00);
			break;
		// 维护
		case ServerList.STATUS_MAINTANCE:
			item.setVisible(1);
			if (isGm)
				item.setCanEnter(1);
			else
				item.setCanEnter(0);

			item.setName(item.getName());
			item.setNameColor(0xefefef);
			break;

		// 新服
		case ServerList.STATUS_NEW_SERVER:
			if (isGm)
				item.setVisible(1);
			else
				item.setVisible(0);

			if (isGm)
				item.setCanEnter(1);
			else
				item.setCanEnter(0);

			item.setName(item.getName());
			item.setNameColor(0xffffff);
			break;

		// 停机
		case ServerList.STATUS_SHUTDOWN:
			item.setVisible(1);
			item.setCanEnter(0);
			item.setName(item.getName());
			item.setNameColor(0xefefefe);
			break;
		default:

		}
		return item;
	}

	private ServerInfo formatProto(ServerList server, int status, boolean isGmint) {
		ServerInfo.Builder item = ServerInfo.newBuilder();
		item.setServerId(server.getServerId());
		item.setName(server.getName());
		item.setIp(server.getIp());
//		item.setInternalIp(server.getScenseInternalIp());
		item.setPort(server.getPort());
//		item.setInternalPort(server.getScenseInternalPort());
		item.setStatus(status);
		item.setVersion(server.getVersion());

		switch (server.getStatus()) {

		// 开启，
		case ServerList.STATUS_RUN:
			// TODO 需要区分4种状态

//			item.setVisible(1);
//			item.setCanEnter(1);
//			item.setNameColor(0x00ff00);
			break;
		// 维护，可能启动中，老的版本服务器。
		case ServerList.STATUS_MAINTANCE:
//			item.setVisible(1);
//			if (isGm)
//				item.setCanEnter(1);
//			else
//				item.setCanEnter(0);

//			item.setNameColor(0xefefef);
			break;

		// 新服
		case ServerList.STATUS_NEW_SERVER:
//			if (isGm)
//				item.setVisible(1);
//			else
//				item.setVisible(0);
//
//			if (isGm)
//				item.setCanEnter(1);
//			else
//				item.setCanEnter(0);

//			item.setNameColor(0xffffff);
			break;

		// 停机，服务器关了，一般不发给客户端
		case ServerList.STATUS_SHUTDOWN:
//			item.setVisible(1);
//			item.setCanEnter(0);
			item.setName(item.getName());
			break;
		default:
		}
		return item.build();
	}

//	@Override
//	public String getPath() {
//		return "/account/server_list";
//	}
}
