package cn.game.simulation.client;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.net.ssl.SSLException;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.validator.routines.InetAddressValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.TextFormat;

import cn.game.core.exception.LogicException;
import cn.game.core.net.client.AbstractNetClient;
import cn.game.core.net.protocol.IProtocol;
import cn.game.core.net.socket.controller.Dispatcher;
import cn.game.core.util.AsyncUtils;
import cn.game.protocol.protobuf.Account.AccountChannelType;
import cn.game.protocol.protobuf.Account.AccountErrorCode;
import cn.game.protocol.protobuf.Account.AccountLogicServerList;
import cn.game.protocol.protobuf.Account.AccountLogicServerListResponse;
import cn.game.protocol.protobuf.Account.AccountLogin;
import cn.game.protocol.protobuf.Account.AccountLoginResponse;
import cn.game.protocol.protobuf.Account.AccountRegister;
import cn.game.protocol.protobuf.Account.AccountRegisterResponse;
import cn.game.protocol.protobuf.Account.AccountServerList;
import cn.game.protocol.protobuf.Account.AccountServerListResponse;
import cn.game.protocol.protobuf.Account.HttpResult;
import cn.game.protocol.protobuf.Account.LogicServerInfo;
import cn.game.protocol.protobuf.Account.MyServerInfo;
import cn.game.protocol.protobuf.Account.ServerInfo;
import cn.game.protocol.protobuf.BaseMsg;
import java.util.Arrays;
import java.util.Collections;
import cn.game.protocol.protobuf.TestMsg.TestConfigQueryRequest_6f000104;
import cn.game.protocol.protobuf.TestMsg.TestConfigQueryResponse_6f000105;
import cn.game.protocol.protobuf.TestMsg.TestGmCmdRequest_6f000001;
import cn.game.protocol.protobuf.TestMsg.TestGmSchemaRequest_6f000100;
import cn.game.protocol.protobuf.TestMsg.TestGmSchemaResponse_6f000101;
import cn.game.protocol.protobuf.TestMsg.TestInspectPlayerRequest_6f000108;
import cn.game.protocol.protobuf.TestMsg.TestInspectPlayerResponse_6f000109;
import cn.game.protocol.protobuf.TestMsg.TestProtoCatalogRequest_6f000106;
import cn.game.protocol.protobuf.TestMsg.TestProtoCatalogResponse_6f000107;
import cn.game.protocol.protobuf.TestMsg.TestGmExecRequest_6f000102;
import cn.game.protocol.protobuf.TestMsg.TestGmExecResponse_6f000103;
import cn.game.protocol.protobuf.BaseMsg.HeroInfo;
import cn.game.protocol.protobuf.BaseMsg.ItemInfo;
import cn.game.protocol.protobuf.BaseMsg.SimplePlayerInfo;
import cn.game.protocol.protobuf.BattleMsg;
import cn.game.protocol.protobuf.FriendMsg.FriendInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildAllInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildMemberInfo;
import cn.game.protocol.protobuf.GuildMsg.GuildPersonalInfo;
import cn.game.protocol.protobuf.MailMsg.MailInfo;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.PlayerMsg.PlayerAllInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerErrorPush_01000099;
import cn.game.protocol.protobuf.PlayerMsg.PlayerHeartbeatRequest_01000005;
import cn.game.protocol.protobuf.PlayerMsg.PlayerInfo;
import cn.game.protocol.protobuf.PlayerMsg.PlayerLoginRequest_01000001;
import cn.game.protocol.protobuf.ShopMsg.ShopItemProto;
import cn.game.simulation.client.handler.WebSocketClientHandler;
import cn.game.simulation.socket.ClientHandler;
import cn.game.util.HexUtil;
import cn.game.util.HttpUtil;
import cn.game.util.IdWorker;
import cn.game.util.Rnd;
import cn.game.util.SpringContextLoader;
import cn.game.util.log.LoggerType;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.Attribute;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.Promise;
import io.vertx.core.Future;

/**
 * 模拟的客户端数据
* 2016-6-13 下午5:15:18
 * @author SYQ
 */
public class Client extends AbstractNetClient {

//	static final String URL = System.getProperty("url", "ws://127.0.0.1:7011/");
	public static final AttributeKey<Client> NETTY_CHANNEL_KEY = AttributeKey.valueOf("client");

	public static Logger logger = LoggerFactory.getLogger(Client.class);
	public static Logger netLogger = LoggerFactory.getLogger("Net");
	public static Logger systemOutLog = LoggerFactory.getLogger("SystemOut");
	/** GM结构化参数序列化复用的ObjectMapper */
	private static final ObjectMapper GM_JSON_MAPPER = new ObjectMapper();

	private Channel channel;
	private String passportSessionId;
	public static IdWorker idWorker = new IdWorker(1, 0);

	public String name;
	private String pwd;
	// private String gameIp ;
	// private int gamePort ;
	// private String loginIp ;
	// private int loginPort ;
	// private String logbackFile ;
	// private String args;

	public int accountId;
	public int roleId;
	public volatile String sign;
	public int gameServerId;
	public Properties initialProp;
	public String headImageUrl;
	public int sex;

	/** 要登录的serverId */
	private String serverId;
	/** 要登录的logicServerId  分服： 1服  2服 等*/
	private String logicServerId;
	private String playerIdInLogicServer;
	private String version;
	/** 要登录的server ip */
	private String serverIp;
	/** 要登录的server 端口 */
	private int serverPort;
	/** 是否是pc端 */
	private boolean isPc;
	/** 存档列表 */
	// List<PlayerArchiveInfo> archivesList;
	public volatile int messageType = (byte) 0x01;

	public static Map<String, Client> clients = new ConcurrentHashMap<>();

	public static Map<Integer, String> callbacks = new ConcurrentHashMap<>();

	private AtomicBoolean init = new AtomicBoolean(false);

	public static final String defaultChannel = "official";
//	public static final String defaultChannel = "changyou";
//	public static final String defaultChannel = "wechat";
//	public static final String defaultChannel = "steam";
//	int seq = 0;
	public static boolean exitOnClientClose = true;

	/** 发送中的消息组 */
	public int sendingGroup;
	public int sendingGroupIndex;
//	/** 上一次发送的消息名 */
//	public String msgNameSend;

	// 消息序号: 消息名，消息发送时间，纳秒
//	public Map<Integer, Pair<String, Long>> sendMessages = new ConcurrentHashMap<>();
//	 消息序号: 消息名，消息接收时间，纳秒
//	public Map<Integer, Pair<String, Long>> recvMessages = new ConcurrentHashMap<>();

	private static final EventLoopGroup group = new NioEventLoopGroup();

	private BattleMsg.BattlePvPTargetListResponse_13000112 targetListResponse;
	private long inPvPBattlePid;

	private Map<Integer, Message> sendingMessageMap = new HashMap<>();


	public static long startTime;
	public static long startConnectTime;
	public static long startLoginTime;
	
	// 消息发送相关记录
	public AtomicInteger attemptSendCount = new AtomicInteger(0);
	public AtomicInteger succeedSendCount = new AtomicInteger(0);
	public AtomicInteger recvCount = new AtomicInteger(0);
	public AtomicInteger seq = new AtomicInteger(1);

	private volatile int resendCount = 0;
	private final AtomicInteger totalResendCount = new AtomicInteger(0);
	private java.util.Random protocolRandom;
	/** 当前处理的消息序号 */
	private volatile int lastMessageSeq;
	/** 最后一次发消息的时间 */
	private volatile long lastSendMessageTime;
	/** 最后一次发消息的整个消息内容，用来重发 */
	private volatile byte[] lastSendMessageContent;
	/** 最后一次发的消息 */
	public volatile Message lastSendMessage;
	/** 最后一次发的消息id */
	public volatile int lastSendMessageId;
	
	private volatile io.vertx.core.Promise respPromise;
	private final Object respPromiseLock = new Object();
	// 上一次心跳时间
	private long lastHeartbeatTime = System.currentTimeMillis();

	// 玩家的游戏数据
	/** 玩家登陆返回数据 **/
	private PlayerAllInfo playerAllInfo;
	public int guideType = 1;
	public int guideStep = 1;
	/** 好友列表 */
	public List<FriendInfo> friendsList = new ArrayList<>();
	/** 黑名单列表 */
	public List<String> blackList = new ArrayList<>();
	/** 好友申请列表 */
	public List<String> applicationList = new ArrayList<>();
	// 商店
	public Map<Integer, List<ShopItemProto>> shopItemMap = new HashMap<>();

	/** 自己在工会中的成员数据 */
	public GuildMemberInfo guildMember;
	public GuildPersonalInfo guildPersonalInfo;
	public GuildAllInfo guildAllInfo;
	public List<MailInfo> mailsList = new ArrayList<>();
	/** 玩家的一些数据，可以保存这个Map中，key:  value:自己根据key决定保存什么数据 */
	public Map<String, Object> dataMap = new HashMap<String, Object>(); 

	// 保存一些临时数据，用在后续的测试模拟协议数据
	public List<SimplePlayerInfo> recommendList = new ArrayList<>();;
	/** 排行榜中看到的公会id，可以作为申请使用 */
	public List<Integer> guildIds = new ArrayList<>();
	// 踏碎凌霄 助战奖励信息
	public List<BaseMsg.EquipTowerHelpRewardInfo> helpRewardList = new ArrayList<>();
	

	public static Client getClient(int callback) {
		String string = callbacks.get(callback);
		return clients.get(string);
	}

	public Client(String name) {
		this.name = name;
		startTime = System.currentTimeMillis();
	}

	public Client(String name, String pwd) {
		this.name = name;
		this.pwd = pwd;
		startTime = System.currentTimeMillis();
	}

	public Client(String name, String pwd, String serverId, String version) {
		this.name = name;
		this.pwd = pwd;
		this.serverId = serverId;
		this.version = version;
		startTime = System.currentTimeMillis();
	}

	public void setProtocolSeed(long seed) {
		this.protocolRandom = new java.util.Random(seed);
	}

	public java.util.Random getProtocolRandom() {
		return this.protocolRandom;
	}

	public int getTotalResendCount() {
		return this.totalResendCount.get();
	}

	public Client() {
		startTime = System.currentTimeMillis();
	}

	public void loginPassport(String url) {

		JSONObject jsonObject = new JSONObject();

		if (name == null || name.trim().length() == 0) {
			register(url);
		}
//		map.put("username", name);
//		map.put("channel", "lk");
//		map.put("gameId", 0 + "");
//		map.put("pwd", pwd);
//		jsonObject.put("username", name);
		jsonObject.put("channel", defaultChannel);
		if (defaultChannel == "official") {
			jsonObject.put("token", this.name + " " + this.pwd);
		} else {
			jsonObject.put("token", "0b1FJSll2terle4UMhll23wScx3FJSlu");
		}
		jsonObject.put("gameId", 0 + "");
		String resp = HttpUtil.postJSON(url + "/account/third_party_confirm", jsonObject.toJSONString(), "UTF-8", null);
		if (StringUtils.isEmpty(resp) || resp.indexOf("帐号不存在") > -1) {
			register(url, name, pwd);
			loginPassport(url);
			return;
		}

		JSONObject respJsonObject = JSONObject.parseObject(resp);
		systemOutLog.info("登陆返回: " + respJsonObject);
		String passport = respJsonObject.getString("passport_session_id");
		setPassportSessionId(passport);
//		map = new HashMap<>();
		jsonObject = new JSONObject();
//		map.put("passport_session_id", passport+"");
		jsonObject = new JSONObject();
		jsonObject.put("passport_session_id", passport + "");
		resp = HttpUtil.postJSON(url + "/account/server_list", jsonObject.toJSONString(), "UTF-8", null);

		JSONObject serverList = JSONObject.parseObject(resp);
		JSONArray jsonArray = serverList.getJSONArray("serverList");
		for (int i = 0; i < jsonArray.size(); i++) {
			JSONObject obj = jsonArray.getJSONObject(i);
			String sid = obj.getString("server_id");
			if (serverId != null && serverId.equals(sid)) {
				this.serverIp = obj.getString("ip");
				this.serverPort = obj.getIntValue("port");
				break;
			}
		}
		systemOutLog.info(resp);

	}

	public void loginPassportProto(String url) throws Exception {

		if (name == null || name.trim().length() == 0) {
			registerProto(url);
		}
		AccountLogin.Builder loginBuilder = AccountLogin.newBuilder();
		if (defaultChannel == "official") {
			loginBuilder.setToken(this.name + " " + this.pwd);
			loginBuilder.setChannel(AccountChannelType.OFFICIAL);
		} else if (defaultChannel == "changyou") {
			loginBuilder.setToken(
					"{\"validateInfo\":\"be82a5a1d9720cffc6ffd5c84dff7e38793cdb1f949ed022c125012ad17c10bbf3ee8f02d95098bcb3eaa04892c5121ebd1998c5cd017e1da2000381ff5a087bd3647c680bec8f6f0f405e17ccda13378caf72c97e437c44c281b8503e45ce119ae1d960ccaced18469a9eaf7a41d28eabf79d7586b66ca461f551f6d09bb287e73d92360b457b0987e17770b2236f8e9c8777fc291529851220c93d73e7bf8375b794afa5420795c47d441ff4afcd6308105c989f48c9c2227208d76c3b3545266eb4851bb9d00e88d4cdce855667cd236be3168216eacc852cac6a4d056269fa5c3ce21b7b45c267c791cc1c1e5b078cf483d785c69f0\", \"channel_id\": \"3013\", \"opcode\": \"10001\"}");
			loginBuilder.setChannel(AccountChannelType.CHANGYOU);
		} else if (defaultChannel == "wechat") {
			loginBuilder.setToken("0d1Nbq000lqL7S1niE1005gzLB3Nbq0n");
			loginBuilder.setChannel(AccountChannelType.WECHAT);
		}
		byte[] resp = HttpUtil.postBinary(url + "/account/third_party_confirm", loginBuilder.build().toByteArray());
		AccountLoginResponse from = AccountLoginResponse.parseFrom(resp);
		HttpResult result = from.getResult();
		systemOutLog.info("登陆返回: " + result);
		systemOutLog.info(from.getResult().getErrorMsg());
		// 账号不存在，则注册
		if (from.hasResult() && from.getResult().getErrorCode() == AccountErrorCode.ACCOUNT_NOT_EXIST) {
			registerProto(url, name, pwd);
			loginPassportProto(url);
			return;
		}
		// 其他错误则中断流程
		if (from.hasResult() && from.getResult().getErrorCode() != null) {
			throw new RuntimeException(name+ " 登陆失败： "+ from.getResult().getErrorCode())  ; 
		}

		String passport = from.getPassportSessionId();
		setPassportSessionId(passport);

		// 请求服务器列表
		resp = HttpUtil.postBinary(url + "/account/server_list",
				AccountServerList.newBuilder().setPassportSessionId(passport).build().toByteArray());
		AccountServerListResponse serverListResponse = AccountServerListResponse.parseFrom(resp);
		systemOutLog.info(serverListResponse.toString());

		chooseServerConnect(serverListResponse.getServersList());
		// 总服务器数量
		int totalServerCount = serverListResponse.getTotalServerCount(); 
		// 我进入过的逻辑服务器
		List<MyServerInfo> myServerListList = serverListResponse.getMyServerListList(); 
		chooseLogicServer(url, passport, totalServerCount, myServerListList);

	}

	private void chooseLogicServer(String url, String passport, int totalServerCount, List<MyServerInfo> myServerListList)
			throws InvalidProtocolBufferException {
		// 严格场景显式选定逻辑区服，避免自动选择最近登录或最新开服的数据范围。
		String requestedLogicServer = System.getProperty("scenario.logicServerId", "");
		if (!requestedLogicServer.isBlank()) {
			logicServerId = requestedLogicServer;
			playerIdInLogicServer = null;
			for (MyServerInfo info : myServerListList) {
				if (requestedLogicServer.equals(info.getServerId())) { playerIdInLogicServer = info.getPlayerId(); }
			}
			return;
		}
		byte[] resp;
		if (!myServerListList.isEmpty()) {
			int lastEnterTime = 0; 
			for (MyServerInfo myServerInfo : myServerListList) {
				if (myServerInfo.getLastEnterTime() > lastEnterTime) {
					lastEnterTime = myServerInfo.getLastEnterTime() ; 
					logicServerId = myServerInfo.getServerId(); 
					playerIdInLogicServer = myServerInfo.getPlayerId(); 
				}
			}
//			myServerListList.sort((a, b) -> Long.compare(a.getLastEnterTime(), b.getLastEnterTime()));
//			logicServerId = myServerListList.getLast().getServerId();
		}else {
			// 如果没有进入过任何逻辑服务器，则选择最新的服务器
			if (totalServerCount > 0) {
				// 请求逻辑服务器列表
				resp = HttpUtil.postBinary(url + "/account/logic_server_list",
						AccountLogicServerList.newBuilder().setPassportSessionId(passport)
						.setPageSize(10).setPage(totalServerCount/10 + 1)
						.build().toByteArray());
				AccountLogicServerListResponse logicServerListResponse = AccountLogicServerListResponse.parseFrom(resp);
				List<LogicServerInfo> logicServerListList = logicServerListResponse.getLogicServerListList();
				if (logicServerListList.isEmpty()) {
					throw new IllegalArgumentException("没有可用的逻辑服务器");
				}
//				logicServerListList.sort((a, b) -> Integer.compare(b.getOpenTime(), a.getOpenTime()));
				int openTime = 0; 
				for (LogicServerInfo logicServerInfo : logicServerListList) {
					if (logicServerInfo.getOpenTime() > openTime) {
						openTime = logicServerInfo.getOpenTime() ; 
						logicServerId = logicServerInfo.getServerId(); 
					}
				}
			}
		}
	}

	private void chooseServerConnect(List<cn.game.protocol.protobuf.Account.ServerInfo> list) {

		List<ServerInfo> ret = new ArrayList<>();
		for (ServerInfo serverInfo : list) {
			if (serverInfo.getStatus() != 1) {
				continue;
			}
			ret.add(serverInfo);
		}
		if (ret.isEmpty()) {
			logger.warn("没有合适的Game服务器");
//			throw new IllegalArgumentException("没有合适的Game服务器");
		}
		ServerInfo serverInfo = null;
		if (serverId == null && !ret.isEmpty()) {
			serverInfo = Rnd.randomElement(ret);
		} else {
			for (ServerInfo info : ret) {
				if (serverId.equalsIgnoreCase(info.getServerId())) {
					serverInfo = info;
					break;
				}
			}
		}
		if (serverInfo != null) {
			this.serverIp = serverInfo.getIp();
			this.serverPort = serverInfo.getPort();
		}
	}

	public void register(String url) {

		register(url, null, null);
	}

	public void register(String url, String name, String pwd) {

		Map<String, String> map = new HashMap<>();
		JSONObject jsonObject = new JSONObject();
		if (name == null) {
			this.name = UUID.randomUUID().toString();
			if (pwd != null && pwd.length() > 0) {
				this.pwd = pwd;
			} else {
				this.pwd = "pass";
			}
		}
//		map.put("account", this.name);
//		map.put("channel", "official");
//		map.put("pwd", this.pwd);
//		map.put(name, pwd);
		jsonObject.put("account", this.name);
//		jsonObject.put("channel", "official");
		jsonObject.put("pwd", this.pwd);
//		String resp = HttpUtil.postJSON(url + "/account/register", jsonObject.toJSONString(),"UTF-8",null);
		byte[] resp = HttpUtil.postBinary(url + "/account/register",
				AccountRegister.newBuilder().setAccount(this.name).setPwd(this.pwd).build().toByteArray());
//		System.out.println(resp);
		try {
			String errorMsg = AccountRegisterResponse.parseFrom(resp).getResult().getErrorMsg();
			System.out.println(errorMsg);
		} catch (InvalidProtocolBufferException e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}

	}

	public void registerProto(String url, String name, String pwd) {

		systemOutLog.info("注册账号: ");

		if (name == null) {
			this.name = UUID.randomUUID().toString();
			if (pwd != null && pwd.length() > 0) {
				this.pwd = pwd;
			} else {
				this.pwd = "pass";
			}
		}
		byte[] resp = HttpUtil.postBinary(url + "/account/register",
				AccountRegister.newBuilder().setAccount(this.name).setPwd(this.pwd).build().toByteArray());
		try {
			String errorMsg = AccountRegisterResponse.parseFrom(resp).getResult().getErrorMsg();
			systemOutLog.info(errorMsg);
		} catch (Exception e) {
			e.printStackTrace();
			throw new RuntimeException(e);
		}
	}

	public void registerProto(String url) {

		registerProto(url, null, null);

	}

	public void loginGateway(String ip, int port, String sourceIp) throws URISyntaxException, UnknownHostException, SSLException {

		startConnectTime = System.currentTimeMillis();
		connect(ip, port, sourceIp);

//		PlayerMsg.PlayerLoginRequest_01000001.Builder builder = PlayerMsg.PlayerLoginRequest_01000001.newBuilder();
//		builder.setServerId(ServerTestContext.serverId);
//		builder.setSessionId(passportSessionId + "");
//
//		sendProtocol(builder.build());
	}

	public void loginGateway(String ip, int port) throws URISyntaxException, UnknownHostException, SSLException {

		startConnectTime = System.currentTimeMillis();
		connect(ip, port, null);
	}

	public boolean run() {
		if (getInit() == false) {
			return false;
		}
		Object req = null;
//		seq.getAndIncrement();
		return true;
	}

	public void afterLogin(PlayerAllInfo allInfo) {
		setPlayerAllInfo(allInfo);
		PlayerInfo player = allInfo.getPlayer();
		if (player.getId()  > 0) {
			setPlayerId(player.getId());
			setInit();
		}else {
			logger.error("玩家登录后，playerId为0，没有正常初始化，登录失败！ ");
		}
	}

	public static void main(String args[]) throws Exception {

		SpringContextLoader.loadWithFile(args);

		Client client = new Client();
		client.connect("localhost", 7011, null);

		// FriendApplyRequest_05000005.Builder builder =
		// cn.game.protocol.protobuf.FriendMsg.FriendApplyProcessor_05000005.newBuilder();

		// builder.addFriendId(22386);

		System.exit(0);

	}

	/**
	 * 连接之后登录
	 * @param serverIp
	 * @param port
	 * @throws URISyntaxException
	 * @throws UnknownHostException 
	 * @throws SSLException 
	 */
	public void connect(String serverIp, int port, String sourceIp) throws URISyntaxException, UnknownHostException, SSLException {
		connect(serverIp, port, sourceIp, true);
	}

	public Promise<Client> connect(String serverIp, int port, boolean login) throws URISyntaxException, UnknownHostException, SSLException {
		return connect(serverIp, port, null, true);
	}

	/**
	 * 连接游戏服务器
	 * @param serverIp
	 * @param port
	 * @param login
	 *            连接之后是否登录
	 * @throws URISyntaxException
	 * @throws UnknownHostException 
	 * @throws SSLException 
	 */
	public Promise<Client> connect(String serverIp, int port, String sourceIp, boolean login)
			throws URISyntaxException, UnknownHostException, SSLException {
		if (StringUtils.isEmpty(serverIp)) {
			serverIp = this.serverIp;
			port = this.serverPort;
		}
		if (StringUtils.isEmpty(serverIp) || port == 0) {
			throw new IllegalArgumentException("serverIp or port is null,没有指定game ip和端口，也没有可用的指定id的game服务器");
		}
		InetAddressValidator validator = InetAddressValidator.getInstance();
		boolean validInet4Address = validator.isValidInet4Address(serverIp);
		boolean wss = !validInet4Address;
		// 如果配置了域名，则使用wss连接，如果是ip则用ws
		String url = (wss ? "wss://" : "ws://") + serverIp + ":" + port + "/";
		URI uri = new URI(url);
		final WebSocketClientHandler handler = new WebSocketClientHandler(
				WebSocketClientHandshakerFactory.newHandshaker(uri, WebSocketVersion.V13, null, true, new DefaultHttpHeaders()));
		Bootstrap bootstrap = new Bootstrap().group(group)
				.channel(NioSocketChannel.class)
				.option(ChannelOption.SO_REUSEADDR, true)
				.option(ChannelOption.TCP_NODELAY, true);

		bootstrap.handler(new ChannelInitializer<SocketChannel>() {
			@Override
			protected void initChannel(SocketChannel ch) throws SSLException {
				ChannelPipeline p = ch.pipeline();
				if (wss) {
					SslContext sslCtx = SslContextBuilder.forClient().build();
					p.addLast(sslCtx.newHandler(ch.alloc(), uri.getHost(), uri.getPort()));
				}
				// 客户端的消息处理器
				ClientHandler clientHandler = new ClientHandler();
				clientHandler.setDispatcher(SpringContextLoader.getContext().getBean(Dispatcher.class));
				// 支持大点的数据包。5m
				p.addLast(new HttpClientCodec(), new HttpObjectAggregator(5 * 1024 * 1024), new WebSocketFrameAggregator(5 * 1024 * 1024),
						handler, clientHandler);
			}
		});

		// 连接到服务器：
		Promise<Client> promise = group.next().newPromise();
		ChannelFuture connectFuture = bootstrap.connect(new InetSocketAddress(uri.getHost(), port),
			StringUtils.isEmpty(sourceIp)? null : new InetSocketAddress(InetAddress.getByName(sourceIp), 0));
//		ChannelFuture connectFuture = bootstrap.connect(new InetSocketAddress(uri.getHost(), port),
//				sourceIp == null ? null : new InetSocketAddress(InetAddress.getByName(sourceIp), 0));

		connectFuture.addListener(f -> {
			ChannelFuture handshakeFuture = handler.handshakeFuture();
			handshakeFuture.addListener(f2 -> {
				if (!f2.isSuccess()) {
					Throwable cause = f2.cause();
					logger.warn("WS handshake failed: {}", url, cause);
					promise.tryFailure(cause);
					return;
				}
				this.channel = connectFuture.channel();
				Attribute<Client> attr = this.channel.attr(NETTY_CHANNEL_KEY);
				attr.set(this);
				promise.trySuccess(this);
				if (login) {
					// 登录到游戏服
					startLoginTime = System.currentTimeMillis();
//					ServerLoginRequest_01000051.Builder builder = PlayerMsg.ServerLoginRequest_01000051.newBuilder();
					PlayerLoginRequest_01000001.Builder builder = PlayerLoginRequest_01000001.newBuilder();
					builder.setSessionId(passportSessionId + "");
					builder.setVerstion(version);
					builder.setDeviceId("testdevice");

					builder.setAdChannel("4019392002");
					builder.setPlatform(5);
					builder.setSdkPayChannel("0010");
					builder.setSdkVersion("NULL");
					builder.setSystem("system");
					builder.setClueToken("{}");
					
					builder.setAccountId(name) ; 
					builder.setServerId(logicServerId==null ? "" : logicServerId);
					builder.setPlayerId(playerIdInLogicServer == null ? "" : playerIdInLogicServer);

					sendProtocol(builder.build());
				}
			});
		});

		return promise;
	}

	/** 
	 * 在发送成功后记录发送的消息
	 * @param msg
	 * @return
	 */
	@SuppressWarnings("unchecked")
	private ChannelFuture sendWsPackOld(Message msg) {
		if (msg == null) {
			throw new IllegalArgumentException("发送的消息不能为空！");
		}
		lastSendMessage = msg; 
		byte[] byteArray = msg.toByteArray();
		CompositeByteBuf compositeBuffer = Unpooled.compositeBuffer(2);
		ByteBuf headerBuf = Unpooled.buffer(12);
		headerBuf.writeInt(byteArray.length);
		int seqSend = seq.getAndIncrement();
		headerBuf.writeInt(seqSend);
//		headerBuf.writeInt(111);
		headerBuf.writeInt(PbProtocol.getInstance().getMsgId(msg.getClass().getSimpleName()));
		ByteBuf bodyBuf = Unpooled.wrappedBuffer(byteArray);
		compositeBuffer.addComponents(headerBuf, bodyBuf);
		ByteBuf copiedBuffer = Unpooled.copiedBuffer(headerBuf.array(), bodyBuf.array());

		compositeBuffer.writerIndex(headerBuf.readableBytes() + bodyBuf.readableBytes());
		long sendTime = System.nanoTime();
		if (this.channel != null && this.channel.isActive() && this.channel.isWritable()) {
			BinaryWebSocketFrame binaryWebSocketFrame = new BinaryWebSocketFrame(compositeBuffer);
			ChannelFuture future = this.channel.writeAndFlush(binaryWebSocketFrame);
			future.addListeners(f -> {
				if (f.isSuccess()) {
//					System.out.print("==============================消息发送成功==========================");
					if (netLogger.isInfoEnabled() && !msg.getClass().getSimpleName().equals("PlayerHeartbeatRequest_01000005")) {
						netLogger.info("opType[send]playerId[{}]name[{}]msgName[{}]msgData[{}]seq[{}]", playerId, name,
								msg.getClass().getSimpleName(), TextFormat.shortDebugString(msg), seqSend);
					}
					// 先不记录这个数据了
//					sendingMessageMap.put(seqSend, msg);
					succeedSendCount.incrementAndGet();
					sendMessages.put(seqSend, Pair.of(msg.getClass().getSimpleName(), sendTime));
					lastSendMessageContent = copiedBuffer.array();
					resendCount = 0;

				} else {
					logger.error("消息发送失败：   opType[send]playerId[{}]name[{}]msgName[{}]msgData[{}]seq[{}]cause[{}]", playerId, name,
							msg.getClass().getSimpleName(), TextFormat.shortDebugString(msg), seqSend, f.cause());
				}
			});
			return future;
//			logger.info("【send】: " + msg.getClass().getSimpleName() + "  " + TextFormat.shortDebugString(msg));
		} else {
			logger.warn("player[{}] write message[{}] err,session[{}]", this, TextFormat.shortDebugString(msg), channel);
			return null;
		}

	}
	@SuppressWarnings("unchecked")
	private ChannelFuture sendWsPack(Message msg) {
	    if (msg == null) {
	        throw new IllegalArgumentException("发送的消息不能为空！");
	    }
	    if (this.channel == null || !this.channel.isActive() || !this.channel.isWritable()) {
	        logger.warn("player[{}] write message[{}] err, session[{}]", this, TextFormat.shortDebugString(msg), channel);
	        return null;
	    }

	    // 1) 计算必要数据
	    final String msgName = msg.getClass().getSimpleName();
	    final int msgId = PbProtocol.getInstance().getMsgId(msgName);
	    final byte[] body = msg.toByteArray();
	    final int bodyLen = body.length;

	    // 序号在此生成，确保和统计一致
	    final int seqSend = seq.getAndIncrement();

	    // 2) 组装 header（12 字节：len, seq, msgId），然后拼出完整 bytes
	    final byte[] header = new byte[12];
	    // 按大端序写入
	    writeIntBE(header, 0, bodyLen);
	    writeIntBE(header, 4, seqSend);
	    writeIntBE(header, 8, msgId);

	    final byte[] bytes = new byte[header.length + bodyLen];
	    System.arraycopy(header, 0, bytes, 0, header.length);
	    System.arraycopy(body, 0, bytes, header.length, bodyLen);

	    // 3) 发送前：原子地记录“尝试发送”的状态
	    final long sendTime = System.nanoTime();
	    lastSendMessage = msg;
	    lastSendMessageId = msgId;
	    lastSendMessageContent = bytes;           // 用于重发
	    lastSendMessageTime = System.currentTimeMillis();
	    sendMessages.put(seqSend, Pair.of(msgName, sendTime));
	    attemptSendCount.incrementAndGet();
	    // 4) 发送
	    BinaryWebSocketFrame frame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(bytes));
	    ChannelFuture future = this.channel.writeAndFlush(frame);

	    this.lastMessageSeq = seqSend;
	    // 5) 回调：只记录“成功发送”的统计与日志
	    future.addListener(f -> {
	        if (f.isSuccess()) {
	            if (netLogger.isInfoEnabled() && !"PlayerHeartbeatRequest_01000005".equals(msgName)) {
	                netLogger.info("opType[send]playerId[{}]name[{}]msgName[{}]msgData[{}]seq[{}]",
	                        playerId, name, msgName, TextFormat.shortDebugString(msg), seqSend);
	            }
	            succeedSendCount.incrementAndGet();
	            resendCount = 0;
	        } else {
	            logger.error("消息发送失败： opType[send]playerId[{}]name[{}]msgName[{}]msgData[{}]seq[{}]cause[{}]",
	                    playerId, name, msgName, TextFormat.shortDebugString(msg), seqSend, f.cause());
	        }
	    });

	    return future;
	}

	/**
	 * 将 int 以大端序写入 byte[]
	 */
	private static void writeIntBE(byte[] arr, int offset, int value) {
	    arr[offset    ] = (byte) ((value >>> 24) & 0xFF);
	    arr[offset + 1] = (byte) ((value >>> 16) & 0xFF);
	    arr[offset + 2] = (byte) ((value >>>  8) & 0xFF);
	    arr[offset + 3] = (byte) ( value         & 0xFF);
	}

	/** 
	 * 一般是当消息没有收到回复时，用来重发某个消息
	 * @param binaryWebSocketFrame
	 * return 是否到达了最大重发次数
	 */
	private boolean resendWsPack(BinaryWebSocketFrame binaryWebSocketFrame) {
		if (resendCount++ >= 3 ) {
			return false; 
		}
		if (this.channel != null && this.channel.isActive() && this.channel.isWritable()) {
			ChannelFuture future = this.channel.writeAndFlush(binaryWebSocketFrame);
		}
		totalResendCount.incrementAndGet();
		logger.warn("[{}]resend message[{}]seq[{}],count[{}]", this,lastSendMessage,seq.get(), resendCount);
		return true; 
	}

	@Override
	public boolean needProcess(IProtocol<?> protocol) {
//		this.curMessageSeq = protocol.getSeq();
		return true;
	}

//	@Override
//	public void afterProcess(IProtocol<?> protocol) {
//		this.sendingMessageMap.remove(this.curMessageSeq);
//
//	}

	@Override
	public long getPlayerId() {
		return playerId;
	}

	@Override
	public void setPlayerId(long playerId) {
		this.playerId = playerId;
	}

	public String getPassportSessionId() {
		return passportSessionId;
	}

	public void setPassportSessionId(String passportSessionId) {
		this.passportSessionId = passportSessionId;
	}

	public boolean getInit() {
		return init.get();
	}

	public void setInit() {
		this.init.getAndSet(true);
	}

	public void heartbeat() {
		long currentTime = System.currentTimeMillis();
		if (getInit() == false) {
			long waitLoginTime = currentTime - startTime;
			if (waitLoginTime > 60000) {
				LoggerType.Stdout.logger.error(this.name + " 登录Game初始化超时： " + waitLoginTime / 1000 + " s");
				return;
			}
			return;
		}
		if (currentTime - lastHeartbeatTime > 15000 && isLastMessageReturn()) {
			sendWsPack(PlayerHeartbeatRequest_01000005.getDefaultInstance());
			lastHeartbeatTime = currentTime;
		}
	}

	/** 
	 * 一个请求收到返回包后，才能发下一个请求
	 * @return
	 */
	public boolean isLastMessageReturn() {
		int i = seq.get();
		if (i == 1) {
			return true;
		}
		return recvMessages.get(i - 1) != null;
	}

	public void waitLastMessageReturn() throws TimeoutException {
		int loop = 0;
		while (!isLastMessageReturn()) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				e.printStackTrace();
			}
			loop++;
			if (loop > 30000) {
				throw new TimeoutException("");
			}
		}
	}

	/** 
	 * 
	 * @return 如果重发了消息，返回true，否则返回false
	 */
	public boolean resendLastMessage() {
		// 如果5秒都没有收到返回，那就重发
		if (lastSendMessageContent != null &&  System.currentTimeMillis() - lastSendMessageTime > 5000) {
			boolean resendWsPack = resendWsPack(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(lastSendMessageContent)));
			if (!resendWsPack) {
				return false;
			}
			setLastSendMessageTime(System.currentTimeMillis());
			return true; 
		}
		return false;
	}

	public ChannelFuture sendProtocol(Message message) {
		setLastSendMessageTime(System.currentTimeMillis());
		return sendWsPack(message);
	}
	public <T> T sendProtocolAndWait(Message message) {
		return sendProtocolAndWait(message, 5);
	}
	/** 严格制品核对可读取较多文件，允许调用者单独设置有界等待，不改变普通协议默认时限。 */
	public <T> T sendProtocolAndWait(Message message, int timeoutSeconds) {
		if (timeoutSeconds < 1 || timeoutSeconds > 60) { throw new IllegalArgumentException("请求等待时限应为1至60秒"); }
		io.vertx.core.Promise promise = io.vertx.core.Promise.promise();
		synchronized (respPromiseLock) {
			if (this.respPromise != null && !this.respPromise.future().isComplete()) {
				throw new IllegalStateException("已有进行中的同步等待请求，禁止并发覆盖respPromise");
			}
			this.respPromise = promise;
		}
		try {
			ChannelFuture cf = sendProtocol(message);
			if (cf == null) {
				if (!promise.future().isComplete()) {
					promise.tryFail(new IllegalStateException("协议发送失败：连接通道不可用"));
				}
			} else {
				cf.addListener(future -> {
					if (!future.isSuccess()) {
						Throwable cause = future.cause();
						promise.tryFail(cause != null ? cause : new IllegalStateException("协议发送失败"));
					}
				});
			}
			Future future = promise.future().timeout(timeoutSeconds, TimeUnit.SECONDS);
			Object resp = AsyncUtils.await(future);
			return (T) resp;
		} finally {
			synchronized (respPromiseLock) {
				if (this.respPromise == promise) {
					this.respPromise = null;
				}
			}
		}
	}
//	public boolean checkResponse(pri) {
//		
//		
//	}
	public void onResponse(int id,int seq ,int errorCode, Message respMessage) {
		io.vertx.core.Promise promise = this.respPromise;
		if (promise == null) {
			return ; 
		}
		// 服务器主动推送的
		if (seq == 0) {
			return; 
		}
		if (id <= 0) {
			promise.tryFail(new LogicException(errorCode, "Response id is " + id));
			return;
		}
		if (errorCode > 0 ||  respMessage instanceof PlayerErrorPush_01000099) {
			promise.tryFail(new LogicException(errorCode, "Response id:"+HexUtil.toHexString(id)+" fail,errorCode:" + errorCode));
			return;
		}
		if (id - 1 == lastSendMessageId) {// 请求对应的返回包
			promise.tryComplete(respMessage); 
		}
		// 返回包之前的一些推送
	}

	public void sendProtocolAfterInit(Message message) {
		sendProtocolAfterInit(message, false);
	}

	public void sendProtocolAfterInit(Message message, boolean wait) {

		if (wait) {
			waitInit();
		}
		if (!getInit())
			return;
		if (message != null) {
			sendWsPack(message);
		}
	}

	public void sendProtocolAfterInit(Supplier<Message> supplier, boolean wait) {

		if (wait) {
			waitInit();
		}
		if (!getInit()) {
			logger.warn("发送消息失败，玩家数据还没有初始化. message[{}]", supplier.get());
			return;
		}
		if (supplier != null) {
			sendProtocol(supplier.get());
		}
	}

	public void waitInit() {
		int loop = 0;
		while (!getInit()) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				e.printStackTrace();
			}
			loop++;
			if (loop > 30000) {
				break;
			}
		}

	}

	@Override
	public void sendProtocol(Object message) {

		sendWsPack((Message) message);
	}

	@Override
	public void sendProtocol(Object message, int errorCode) {
		// TODO Auto-generated method stub

	}

	public PlayerAllInfo getPlayerAllInfo() {
		return playerAllInfo;
	}

	public void setPlayerAllInfo(PlayerAllInfo playerAllInfo) {
		this.playerAllInfo = playerAllInfo;
	}

	public void setPc(boolean isPc) {
		this.isPc = isPc;
	}

	// public List<PlayerArchiveInfo> getArchivesList() {
	// return archivesList;
	// }
	//
	// public void setArchivesList(List<PlayerArchiveInfo> archivesList) {
	// this.archivesList = archivesList;
	// }

	public long getLastSendMessageTime() {
		return lastSendMessageTime;
	}

	public void setLastSendMessageTime(long lastSendMessageTime) {
		this.lastSendMessageTime = lastSendMessageTime;
	}

//	public Message getCurRequest() {
//
//		return this.sendingMessageMap.get(curMessageSeq);
//	}

	@Override
	public String toString() {
		return "Client:playerId[" + playerId + "]name[" + name + "]";
	}

//	@Override
//	public void sendProtocol(PDUProtocol message, Consumer<PDUProtocol> consumer) {
	// TODO Auto-generated method stub

//	}

	public BattleMsg.BattlePvPTargetListResponse_13000112 getTargetListResponse() {
		return targetListResponse;
	}

	public void setTargetListResponse(BattleMsg.BattlePvPTargetListResponse_13000112 targetListResponse) {
		this.targetListResponse = targetListResponse;
	}

	public boolean isInPvPBattle() {
		return inPvPBattlePid > 0;
	}

	public void setInPvPBattle(long inPvPBattlePid) {
		this.inPvPBattlePid = inPvPBattlePid;
	}

	public String getinPvPBattlePid() {
		return inPvPBattlePid + "";
	}
	
	public boolean hasHero(int id) {
		List<HeroInfo> herosList = getPlayerAllInfo().getHerosList(); 
		for (HeroInfo heroInfo : herosList) {
			if (heroInfo.getConfigId() == id) {
				return true; 
			}
		}
		return false; 
	}
	public boolean hasItem(int id,int count) {
		List<ItemInfo> itemsList = getPlayerAllInfo().getItemsList(); 
		for (ItemInfo itemInfo : itemsList) {
			if (itemInfo.getId() == id && itemInfo.getCount() >= count) {
				return true; 
			}
		}
		return false; 
	}
	public boolean hasHero(String uid) {
		List<HeroInfo> herosList = getPlayerAllInfo().getHerosList(); 
		for (HeroInfo heroInfo : herosList) {
			if (heroInfo.getUid().equals(uid)) {
				return true; 
			}
		}
		return false; 
	}

	/**
	 * 以无参方式发送结构化GM动作并阻塞等待响应
	 *
	 * @param action GM动作名或别名
	 * @return 结构化GM执行结果
	 */
	public GmClientResult gm(String action) {
		return gm(action, "{}");
	}

	/**
	 * 以Map命名参数方式发送结构化GM动作并阻塞等待响应
	 *
	 * @param action GM动作名或别名
	 * @param args 参数键值对
	 * @return 结构化GM执行结果
	 */
	public GmClientResult gm(String action, Map<String, Object> args) {
		try {
			String jsonArgs = args == null || args.isEmpty() ? "{}" : GM_JSON_MAPPER.writeValueAsString(args);
			return gm(action, jsonArgs);
		} catch (Exception e) {
			logger.warn("序列化GM参数失败 action={}", action, e);
			throw new IllegalArgumentException("序列化GM参数失败: " + e.getMessage(), e);
		}
	}

	/**
	 * 发送0x6f000102结构化GM动作并阻塞等待0x6f000103响应
	 *
	 * @param action GM动作名或别名
	 * @param jsonArgs JSON格式参数字符串
	 * @return 解析后的结构化GM执行结果
	 */
	public GmClientResult gm(String action, String jsonArgs) {
		String safeAction = action == null ? "" : action.trim();
		String safeParams = (jsonArgs == null || jsonArgs.isBlank()) ? "{}" : jsonArgs;
		TestGmExecRequest_6f000102 req = TestGmExecRequest_6f000102.newBuilder()
				.setAction(safeAction)
				.setParamsJson(safeParams)
				.setTargetPlayerId(getPlayerId())
				.setTraceId(UUID.randomUUID().toString())
				.build();
		TestGmExecResponse_6f000103 resp = sendProtocolAndWait(req);
		return GmClientResult.fromResponse(resp);
	}
	/**
	 * 拉取GM元数据目录定义并解析为Map
	 *
	 * @param groupFilter GM分组名过滤，传入null或空串表示返回全部分组
	 * @return 解析后的元数据Schema Map
	 */
	public Map<String, Object> fetchGmSchema(String groupFilter) {
		String safeFilter = groupFilter == null ? "" : groupFilter.trim();
		TestGmSchemaRequest_6f000100 req = TestGmSchemaRequest_6f000100.newBuilder()
				.setGroupFilter(safeFilter)
				.build();
		TestGmSchemaResponse_6f000101 resp = sendProtocolAndWait(req);
		return parseJsonToMap("fetchGmSchema", resp == null ? null : resp.getSchemaJson());
	}

	/**
	 * 拉取全量GM元数据目录定义并解析为Map
	 *
	 * @return 解析后的元数据Schema Map
	 */
	public Map<String, Object> fetchGmSchema() {
		return fetchGmSchema("");
	}

	/**
	 * 查询服务端所有已注册的静态配置表名列表
	 *
	 * @return 包含表名列表的结果Map
	 */
	public Map<String, Object> queryConfigTables() {
		TestConfigQueryRequest_6f000104 req = TestConfigQueryRequest_6f000104.newBuilder()
				.setOp("tables")
				.build();
		TestConfigQueryResponse_6f000105 resp = sendProtocolAndWait(req);
		return parseJsonToMap("queryConfigTables", resp == null ? null : resp.getResultJson());
	}

	/**
	 * 分页与条件过滤查询指定静态配置表
	 *
	 * @param table 配置表名称
	 * @param page 分页页码（1基）
	 * @param pageSize 每页条数
	 * @param filterJson 过滤条件JSON串
	 * @return 包含分页数据的结果Map
	 */
	public Map<String, Object> queryConfigList(String table, int page, int pageSize, String filterJson) {
		TestConfigQueryRequest_6f000104 req = TestConfigQueryRequest_6f000104.newBuilder()
				.setOp("list")
				.setTable(table == null ? "" : table.trim())
				.setPage(page)
				.setPageSize(pageSize)
				.setFilterJson(filterJson == null ? "" : filterJson.trim())
				.build();
		TestConfigQueryResponse_6f000105 resp = sendProtocolAndWait(req);
		return parseJsonToMap("queryConfigList", resp == null ? null : resp.getResultJson());
	}

	/**
	 * 查询指定静态配置表的单个记录
	 *
	 * @param table 配置表名称
	 * @param id 记录ID或配置行ID
	 * @param filterJson 可选过滤条件JSON串
	 * @return 包含单条配置行数据的结果Map
	 */
	public Map<String, Object> queryConfigGet(String table, int id, String filterJson) {
		TestConfigQueryRequest_6f000104 req = TestConfigQueryRequest_6f000104.newBuilder()
				.setOp("get")
				.setTable(table == null ? "" : table.trim())
				.setId(id)
				.setFilterJson(filterJson == null ? "" : filterJson.trim())
				.build();
		TestConfigQueryResponse_6f000105 resp = sendProtocolAndWait(req);
		return parseJsonToMap("queryConfigGet", resp == null ? null : resp.getResultJson());
	}

	/**
	 * 获取服务端全量协议元信息目录与错误码字典
	 *
	 * @param moduleFilter 高8位模块ID过滤，<=0表示不过滤
	 * @param includeSchemas 是否包含字段级JSON Schema
	 * @return 包含协议元信息目录的结果Map
	 */
	public Map<String, Object> fetchProtoCatalog(int moduleFilter, boolean includeSchemas) {
		TestProtoCatalogRequest_6f000106 req = TestProtoCatalogRequest_6f000106.newBuilder()
				.setModuleFilter(moduleFilter)
				.setIncludeSchemas(includeSchemas)
				.build();
		TestProtoCatalogResponse_6f000107 resp = sendProtocolAndWait(req);
		return parseJsonToMap("fetchProtoCatalog", resp == null ? null : resp.getCatalogJson());
	}

	/**
	 * 获取服务端全量协议元信息目录（默认不过滤模块且不包含字段Schema）
	 *
	 * @return 包含协议元信息目录的结果Map
	 */
	public Map<String, Object> fetchProtoCatalog() {
		return fetchProtoCatalog(0, false);
	}

	/**
	 * 白盒自省指定在线玩家指定模块的内存状态
	 *
	 * @param targetPlayerId 目标玩家ID，<=0时默认取当前客户端玩家ID
	 * @param modules 要观测的模块名列表，为null或空集合表示观测全量模块
	 * @return 包含模块自省状态快照的结果Map
	 */
	public Map<String, Object> inspectPlayer(long targetPlayerId, List<String> modules) {
		long effectivePlayerId = targetPlayerId <= 0 ? getPlayerId() : targetPlayerId;
		TestInspectPlayerRequest_6f000108.Builder builder = TestInspectPlayerRequest_6f000108.newBuilder()
				.setTargetPlayerId(effectivePlayerId)
				.setScope("player");
		if (modules != null && !modules.isEmpty()) {
			builder.addAllModules(modules);
		}
		TestInspectPlayerResponse_6f000109 resp = sendProtocolAndWait(builder.build());
		return parseJsonToMap("inspectPlayer", resp == null ? null : resp.getResultJson());
	}

	/**
	 * 白盒自省当前在线玩家指定模块的内存状态
	 *
	 * @param modules 要观测的模块名列表，为空表示观测全量模块
	 * @return 包含模块自省状态快照的结果Map
	 */
	public Map<String, Object> inspectPlayer(String... modules) {
		return inspectPlayer(getPlayerId(), modules);
	}

	/**
	 * 白盒自省指定在线玩家指定模块的内存状态
	 *
	 * @param targetPlayerId 目标玩家ID，<=0时默认取当前客户端玩家ID
	 * @param modules 要观测的模块名列表，为空表示观测全量模块
	 * @return 包含模块自省状态快照的结果Map
	 */
	public Map<String, Object> inspectPlayer(long targetPlayerId, String... modules) {
		List<String> list = (modules == null || modules.length == 0) ? Collections.emptyList() : Arrays.asList(modules);
		return inspectPlayer(targetPlayerId, list);
	}

	/**
	 * 统一解析0x6f响应JSON字符串为Map结构，严格执行空与格式拦截
	 *
	 * @param protocolName 协议或方法标识名，用于错误定位
	 * @param json 服务端下发的JSON文本
	 * @return 反序列化后的Map结果
	 * @throws IllegalStateException JSON为空、blank或反序列化失败时抛出（EX-13）
	 */
	private Map<String, Object> parseJsonToMap(String protocolName, String json) {
		// 检查响应文本是否为空
		if (json == null || json.isBlank()) {
			throw new IllegalStateException(protocolName + " 响应JSON为空 (EX-13)");
		}

		// 执行Jackson反序列化
		try {
			Map<String, Object> result = GM_JSON_MAPPER.readValue(json,
					new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
			if (result == null) {
				throw new IllegalStateException(protocolName + " 反序列化JSON为空 (EX-13)");
			}
			return result;
		} catch (Exception e) {
			logger.warn("{} 反序列化JSON失败 raw={}", protocolName, json, e);
			throw new IllegalStateException(protocolName + " 反序列化JSON失败 (EX-13): " + e.getMessage(), e);
		}
	}
	
	@Override
	public void close() {
		channel.close().addListener(r -> {
//			if (exitOnClientClose) {
//				System.exit(0);
//			}
		});
	}

	// @Override
//	public String getIp() {
//		return null;
//	}
//
//	@Override
//	public int getPort() {
//		return 0;
//	}

}
