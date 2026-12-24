package cn.game.login.net.clientpacket.vertx;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.google.protobuf.InvalidProtocolBufferException;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.id.IdUtil;
import cn.game.core.net.steam.SteamAPI;
import cn.game.core.net.vertx.VxHolder;
import cn.game.core.sdk.ChangYouSdk;
import cn.game.login.cache.entity.User;
import cn.game.login.mapper.UserMapper;
import cn.game.login.net.clientpacket.vertx.wechat.WechatHelper;
import cn.game.login.util.PasswordUtil;
import cn.game.protocol.protobuf.Account.AccountChannelType;
import cn.game.protocol.protobuf.Account.AccountErrorCode;
import cn.game.protocol.protobuf.Account.AccountLogin;
import cn.game.protocol.protobuf.Account.AccountLoginResponse;
import cn.game.protocol.protobuf.Account.HttpResult;
import cn.game.util.Config;
import cn.game.util.DateUtil;
import cn.game.util.RedisUtil;
import cn.game.util.SpringContextLoader;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

@VertxRoute("/account/third_party_confirm")
public class VertxThirdPartyConfirmReq implements BaseVertxHandler {

	private static final Logger log = LoggerFactory.getLogger(VertxThirdPartyConfirmReq.class);
	private final Map<AccountChannelType, ThirdPartyAuthHandler> handlers = new EnumMap<>(AccountChannelType.class);
	private final UserMapper userMapper;

	public VertxThirdPartyConfirmReq() {
		this.userMapper = SpringContextLoader.getContext().getBean(UserMapper.class);
		initHandlers();
	}

	private void initHandlers() {
		handlers.put(AccountChannelType.OFFICIAL, new OfficialAuthHandler());
		handlers.put(AccountChannelType.WECHAT, new WechatAuthHandler());
		handlers.put(AccountChannelType.CHANGYOU, new ChangyouAuthHandler());
		handlers.put(AccountChannelType.CHANNEL_TYPE_NONE, new NoneAuthHandler());
	}

	@Override
	public void handle(RoutingContext context) {

//		JsonObject bodyAsJson = context.getBodyAsJson();
//		String platform = bodyAsJson.getString("platform");
//		String channel = bodyAsJson.getString("channel");
//		String token = bodyAsJson.getString("token");
		final AccountLogin request;
		try {
			request = AccountLogin.parseFrom(context.body().buffer().getBytes());
		} catch (InvalidProtocolBufferException e) {
			sendErrorResponse(context, "Invalid request format", AccountErrorCode.INVALID_REQUEST);
			return;
		}

		final AccountChannelType channel = request.getChannel();
		final String token = request.getToken();
		final HttpServerResponse response = context.response().putHeader("content-type", "text/json");

		log.info("VertxThirdPartyConfirmReq : Processing channel[{}] login request token[{}]", channel,
				cn.game.util.log.LogContext.maskSecret(token));

		ThirdPartyAuthHandler handler = handlers.get(channel);
		if (handler == null) {
			sendErrorResponse(context, "Unsupported channel", AccountErrorCode.CHANNEL_NOT_SUPPORT);
			return;
		}

		handler.handleAuth(context, token, (user, error) -> {
			if (error != null) {
				sendErrorResponse(context, error.getMessage(), error.getCode());
			} else {
				sendSuccessResponse(response, user);
			}
		});
	}

	private interface ThirdPartyAuthHandler {
		void handleAuth(RoutingContext context, String token, BiConsumer<User, AccountError> callback);
	}

	private class OfficialAuthHandler implements ThirdPartyAuthHandler {
		@Override
		public void handleAuth(RoutingContext context, String token, BiConsumer<User, AccountError> callback) {
			String[] credentials = token.split(" ");
			if (credentials.length == 0 || credentials.length > 2) {
				callback.accept(null, new AccountError("Invalid credentials", AccountErrorCode.INVALID_REQUEST));
				return;
			}

			String username = credentials[0];
			String password = credentials.length > 1 ? credentials[1] : "";
			VertxRouterConfig.bindAccount(context, username);
			cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();

			RedisUtil.getAsync(CacheType.F_USER_NAME_ID.key(username)).onComplete(logSnap.wrapBiConsumer((asyncResult, e) -> {
				if (e != null) {
					callback.accept(null, new AccountError("Cache load failed", AccountErrorCode.SYSTEM_ERROR));
					return;
				}

				User user = (User) asyncResult;
				if (user == null) {
					user = userMapper.selectByNameAndChannel(username, AccountChannelType.OFFICIAL.name().toLowerCase());
					if (user == null) {
						callback.accept(null, new AccountError("Account not exists", AccountErrorCode.ACCOUNT_NOT_EXIST));
						return;
					}
					cacheAndCreateSession(user);
				}

				if (!validatePassword(password, user.getPass())) {
					callback.accept(null, new AccountError("Password error", AccountErrorCode.PASSWORD_ERROR));
					return;
				}
				updateLoginInfo(user);
				callback.accept(user, null);
			}));
		}
	}

	private class WechatAuthHandler implements ThirdPartyAuthHandler {
		@Override
		public void handleAuth(RoutingContext context, String token, BiConsumer<User, AccountError> callback) {
			String encodedToken = java.net.URLEncoder.encode(token != null ? token : "", java.nio.charset.StandardCharsets.UTF_8);
			String url = String.format(WechatHelper.WX_AUTH_URL_STRING, Config.wechat_appid, Config.wechat_secret, encodedToken);
			cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();

			VxHolder.get(url, authResult -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					Integer errcode = authResult.getInteger("errcode");
					if (errcode != null && errcode != 0) {
						// -1 系统繁忙，此时请开发者稍候再试
//					0	请求成功	
//					40029	code 无效	
//					45011	频率限制，每个用户每分钟100次	
//					40226	高风险等级用户，小程序登录拦截 。风险等级详见用户安全解方案
						callback.accept(null, new AccountError("Wechat auth failed: " + errcode, AccountErrorCode.CHANNEL_CHECK_FAIL));
						return;
					}

					String openid = authResult.getString("openid");
					processThirdPartyAuth(context, openid, AccountChannelType.WECHAT, authResult.getString("session_key"),
							authResult.getString("unionid"), openid, callback);
				}
			}, error -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					handleChannelCommunicationError(error, callback);
				}
			});
		}
	}

	private class ChangyouAuthHandler implements ThirdPartyAuthHandler {
		@Override
		public void handleAuth(RoutingContext context, String token, BiConsumer<User, AccountError> callback) {
			JSONObject tokenObject = JSON.parseObject(token);
			String channelId = tokenObject.getString("channel_id");
			tokenObject.remove("channel_id");
			tokenObject.remove("opcode");

			cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
			ChangYouSdk.getInstance()
					.accountVerification(channelId, 0, tokenObject.toJSONString())
					.onSuccess(response -> {
						try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
							processChangyouResponse(response, context, callback);
						}
					})
					.onFailure(error -> {
						try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
							handleChannelCommunicationError(error, callback);
						}
					});
		}

		private void processChangyouResponse(String response, RoutingContext context, BiConsumer<User, AccountError> callback) {
			log.info("Changyou auth response: {}", cn.game.util.log.LogContext.maskSensitiveText(response));
			JSONObject respObj = JSON.parseObject(response);
			if (!"200".equals(respObj.getString("state"))) {
				callback.accept(null, new AccountError("Changyou auth failed", AccountErrorCode.CHANNEL_CHECK_FAIL));
				return;
			}
			JSONObject data = respObj.getJSONObject("data");
			String dataStatus = data.getString("status");

			if (!dataStatus.equals("1")) {
				AccountErrorCode errorCode = AccountErrorCode.CHANNEL_CHECK_FAIL;
				if (dataStatus.equals("2")) {
					errorCode = AccountErrorCode.ACCOUNT_BANNED;
				}
				callback.accept(null, new AccountError("Changyou auth failed", errorCode));
				return;
			}

			processThirdPartyAuth(context, data.getString("userid"), AccountChannelType.CHANGYOU, "", data.getString("oid"),
					data.toJSONString(), callback);
		}
	}

	private class NoneAuthHandler implements ThirdPartyAuthHandler {
		@Override
		public void handleAuth(RoutingContext context, String token, BiConsumer<User, AccountError> callback) {
			cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
			SteamAPI.ISteamUserAuth.AuthenticateUserTicket(SteamAPI.KEY, SteamAPI.APP_ID, token,
					result -> {
						try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
							processSteamResponse(context, result, callback);
						}
					}, error -> {
						try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
							handleChannelCommunicationError(error, callback);
						}
					});
		}

		private void processSteamResponse(RoutingContext context, JsonObject result, BiConsumer<User, AccountError> callback) {
			JsonObject params = result.getJsonObject("response").getJsonObject("params");
			String steamId = params.getString("steamid");
			processThirdPartyAuth(context, steamId, AccountChannelType.CHANNEL_TYPE_NONE, "", steamId, "", callback);
		}
	}

	private void processThirdPartyAuth(RoutingContext context, String username, AccountChannelType channel, String sessionKey,
			String unionId, String ext, BiConsumer<User, AccountError> callback) {
		VertxRouterConfig.bindAccount(context, username);
		cn.game.util.log.LogContext.Snapshot authSnap = cn.game.util.log.LogContext.capture();
		RedisUtil.getAsync(CacheType.F_USER_NAME_ID.key(username)).onComplete(authSnap.wrapBiConsumer((asyncResult, e) -> {
			if (e != null) {
				log.warn("Redis query F_USER_NAME_ID failed for account={}, fallback to DB: errClass={} err={}\n{}",
						username, e.getClass().getName(),
						cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
						cn.game.util.log.LogContext.formatMaskedThrowable(e));
			}
			User user = (User) asyncResult;
			if (user != null) {
				user.setExtInfo(ext);
				updateSessionIfNeeded(user, sessionKey);
				updateLoginInfo(user);
				callback.accept(user, null);
			} else {
				createOrLoadUser(username, channel, unionId, sessionKey, ext, callback);
			}
		}));
	}

	private void createOrLoadUser(String username, AccountChannelType channel, String unionId, String sessionKey, String ext,
			BiConsumer<User, AccountError> callback) {
		cn.game.util.log.LogContext.Snapshot createSnap = cn.game.util.log.LogContext.capture();
		VxHolder.vertx.executeBlocking(createSnap.wrapCallable(() -> {
			User user = userMapper.selectByNameAndChannel(username, channel.name().toLowerCase());
			if (user == null) {
				user = UserHelper.createUser(username, "", channel.name().toLowerCase(), unionId, sessionKey);
			} else {
				cacheAndCreateSession(user);
			}
			user.setExtInfo(ext);
			updateLoginInfo(user);
			return user;
		}), false)
				.onSuccess(user -> {
					try (cn.game.util.log.LogContext.Scope logScope = createSnap.attach()) {
						callback.accept((User) user, null);
					}
				})
				.onFailure(error -> {
					try (cn.game.util.log.LogContext.Scope logScope = createSnap.attach()) {
						log.error("Account creation failed, errClass={}\n{}",
								error != null ? error.getClass().getName() : "unknown",
								cn.game.util.log.LogContext.formatMaskedThrowable(error));
						callback.accept(null, new AccountError("Account creation failed", AccountErrorCode.ACCOUNT_CREATE_FAIL));
					}
				});
	}

	private void updateSessionIfNeeded(User user, String newSessionKey) {
		if (!StringUtils.isEmpty(newSessionKey) && !StringUtils.equals(user.getSessionKey(), newSessionKey)) {
			UserHelper.removeUser(user.getSessionId());
			user.setSessionId(IdUtil.getId());
			user.setSessionKey(newSessionKey);
			UserHelper.setUserBySession(user);
		}
	}

	private void cacheAndCreateSession(User user) {
		long sessionId = IdUtil.getId();
		user.setSessionId(sessionId);
		UserHelper.setUserNewCache(user);
	}

	private void updateLoginInfo(User user) {
		user.setLoginDate(DateUtil.nowDateStr());
		user.setLoginTime(DateUtil.nowTimeStr());
		userMapper.updateByPrimaryKey(user);
	}

	private boolean validatePassword(String input, String stored) {
		return ServerContext.getInstance().getRunMode().isProduction() ? PasswordUtil.checkPassword(input, stored)
				: Objects.equals(input, stored);
	}

	private void sendErrorResponse(RoutingContext context, String message, AccountErrorCode code) {
		HttpResult result = HttpResult.newBuilder().setErrorMsg(message).setErrorCode(code).build();
		context.response().end(Buffer.buffer(AccountLoginResponse.newBuilder().setResult(result).build().toByteArray()));
	}

	private void sendSuccessResponse(HttpServerResponse response, User user) {
		AccountLoginResponse responseProto = AccountLoginResponse.newBuilder()
				.setPassportSessionId(String.valueOf(user.getSessionId()))
				.setUserId(String.valueOf(user.getId()))
				.setSdkUserId(user.getUsername())
				.setExt(user.getExtInfo() == null ? "" : user.getExtInfo())
				.build();
		response.end(Buffer.buffer(responseProto.toByteArray()));
	}

	private void handleChannelCommunicationError(Throwable error, BiConsumer<User, AccountError> callback) {
		if (error != null) {
			log.error("Channel communication error: {} errClass={}\n{}",
					cn.game.util.log.LogContext.maskSensitiveText(error.getMessage()),
					error.getClass().getName(),
					cn.game.util.log.LogContext.formatMaskedThrowable(error));
		} else {
			log.error("Channel communication error: unknown");
		}
		callback.accept(null, new AccountError("Channel communication error", AccountErrorCode.CHANNEL_CHECK_FAIL));
	}

	private static class AccountError {
		final String message;
		final AccountErrorCode code;

		AccountError(String message, AccountErrorCode code) {
			this.message = message;
			this.code = code;
		}

		String getMessage() {
			return message;
		}

		AccountErrorCode getCode() {
			return code;
		}
	}
}