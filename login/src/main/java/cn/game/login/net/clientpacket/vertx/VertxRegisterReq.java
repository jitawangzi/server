package cn.game.login.net.clientpacket.vertx;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.InvalidProtocolBufferException;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.net.vertx.VxHolder;
import cn.game.protocol.protobuf.Account.AccountErrorCode;
import cn.game.protocol.protobuf.Account.AccountRegister;
import cn.game.protocol.protobuf.Account.AccountRegisterResponse;
import cn.game.protocol.protobuf.Account.HttpResult;
import cn.game.util.RedisUtil;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**    
 * 这里账号没有考虑分表情况，或者先用redis把所有账号都存上并且持久化
 * 2024年3月26日 下午5:53:10
 * @author SYQ
 */
@VertxRoute("/account/register")
public class VertxRegisterReq implements BaseVertxHandler {
	protected static final Logger log = LoggerFactory.getLogger(VertxRegisterReq.class);

	@Override
	public void handle(RoutingContext context) {
		HttpServerRequest request = context.request();
		byte[] bytes = context.body().buffer().getBytes();
		HttpServerResponse response = context.response().putHeader("content-type", "application/octet-stream");
		AccountRegisterResponse.Builder resp = AccountRegisterResponse.newBuilder();
		AccountRegister from;
		try {
			from = AccountRegister.parseFrom(bytes);
		} catch (InvalidProtocolBufferException e) {
			log.warn("VertxRegisterReq parse AccountRegister failed errClass={}\n{}",
					e.getClass().getName(), cn.game.util.log.LogContext.formatMaskedThrowable(e));
			HttpResult httpResult = HttpResult.newBuilder().setErrorMsg("请求参数格式错误").setErrorCode(AccountErrorCode.ACCOUNT_NOT_EXIST).build();
			response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
			return;
		}

		// 方便测试，先停用
//		if (ServerContext.getInstance().getRunMode().isProduction()) {
//			log.error("正式环境不能自己注册账号") ; 
//			HttpResult httpResult = HttpResult.newBuilder().setErrorMsg("正式环境不能自己注册账号").setErrorCode(AccountErrorCode.ACCOUNT_REGISTER_NOT_ALLOWED).build();
//			response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
//			return;
//		}
		String account = from.getAccount();
		String pwd = from.getPwd();
		VertxRouterConfig.bindAccount(context, account);
//		System.err.println(account);
//		System.err.println(pwd);
//		JsonObject bodyAsJson = context.getBodyAsJson();
//		String account = bodyAsJson.getString("account");
//		String pwd = bodyAsJson.getString("pwd");
//		ServerListResp resp = new ServerListResp();

		if (StringUtils.isEmpty(account)) {
			HttpResult httpResult = HttpResult.newBuilder().setErrorMsg("账号不能为空").setErrorCode(AccountErrorCode.ACCOUNT_NOT_EXIST).build();
			response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
			return;
		}

		cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		RedisUtil.getAndRunAsync(CacheType.F_USER_NAME_ID.key(account), logSnap.wrapConsumer(ret -> {
			if (ret != null) {
				HttpResult httpResult = HttpResult.newBuilder().setErrorMsg("账号已经存在").setErrorCode(AccountErrorCode.ACCOUNT_EXIST).build();
				response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
				return;
			}
			VxHolder.vertx.executeBlocking(logSnap.wrapCallable(() -> {
				return UserHelper.createUser(account, pwd, "official", account, "");
			}), false).onComplete(ar -> {
				try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
					if (ar.succeeded()) {
						response.end(Buffer.buffer(resp.build().toByteArray()));
					} else {
						Throwable cause = ar.cause();
						log.error("createUser error errClass={}\n{}",
								cause != null ? cause.getClass().getName() : "null",
								cn.game.util.log.LogContext.formatMaskedThrowable(cause));
						HttpResult httpResult = HttpResult.newBuilder()
								.setErrorMsg("账号可能已经存在")
								.setErrorCode(AccountErrorCode.ACCOUNT_EXIST)
								.build();
						response.end(Buffer.buffer(resp.setResult(httpResult).build().toByteArray()));
					}
				}
			});
		}));
	}

//	@Override
//	public String getPath() {
//		return "/account/register";
//	}
}
