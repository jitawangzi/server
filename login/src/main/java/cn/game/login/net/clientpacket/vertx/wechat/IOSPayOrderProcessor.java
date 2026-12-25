package cn.game.login.net.clientpacket.vertx.wechat;

import org.apache.commons.lang3.StringUtils;

import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson2.JSON;
import com.google.gson.JsonObject;
import com.wechat.pay.java.core.Config;
import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.notification.NotificationConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.jsapi.JsapiService;
import com.wechat.pay.java.service.payments.jsapi.model.Amount;
import com.wechat.pay.java.service.payments.jsapi.model.Payer;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayRequest;
import com.wechat.pay.java.service.payments.jsapi.model.PrepayResponse;
import com.wechat.pay.java.service.payments.model.Transaction;

import cn.game.core.base.ServerContext;
import cn.game.core.cache.CacheType;
import cn.game.core.id.IdUtil;
import cn.game.core.net.vertx.VxHolder;
import cn.game.login.cache.entity.PayOrder;
import cn.game.login.cache.entity.User;
import cn.game.login.mapper.PayOrderMapper;
import cn.game.login.net.clientpacket.vertx.UserHelper;
import cn.game.protocol.protobuf.ServerMsg;
import cn.game.util.DateUtil;
import cn.game.util.HttpUtil;
import cn.game.util.JsonUtil;
import cn.game.util.LockUtil;
import cn.game.util.ServerType;
import cn.game.util.SpringContextLoader;
import io.vertx.core.Future;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**
 * @ClassName IOSPayOrderProcessor
 *
 * @description:
 * @author: ly
 * @create: 2024-09-24 15:45 @Version 1.0
 */
public class IOSPayOrderProcessor extends BasePayOrderProcessor {
	public static final String SEND_URL = "https://api.weixin.qq.com/cgi-bin/message/custom/send";
	/** 商户号 */
	public static String merchantId = "1502514891";
	public static String appId = "wx06cbd7d8a5cf0da3";
	/** 小程序唯一凭证密钥，即 AppSecret，获取方式同 appid */
	public static String AppSecret = "cd4c3da6d0d1489b3303dc81228ce834";

	/** 商户API私钥路径 */
	public static String privateKeyPath = IOSPayOrderProcessor.class.getClassLoader().getResource("apiclient_key.pem").getPath();
//      "D:\\Party\\server\\server\\login\\src\\main\\resources\\apiclient_key.pem";

	/** 商户证书序列号 */
	public static String merchantSerialNumber = "580431AE81584BB7E7B0266180D5893C12F2B31A";
	/** 商户APIV3密钥 */
	public static String apiV3Key = "WxNtZmE1dXth7Qxffpz9swHFrkio2bfh";
    /** 仅真实验签及创单时初始化证书，加载处理器不触发外部平台请求。 */
    private static final class PaymentConfig {
	private static final Config config = new RSAAutoCertificateConfig.Builder().merchantId(merchantId)
			.privateKeyFromPath(privateKeyPath)
			.merchantSerialNumber(merchantSerialNumber)
			.apiV3Key(apiV3Key)
			.build();
    }

    /** @return 首次使用时初始化的支付 SDK 配置，调用可能访问证书服务 */
    public static Config paymentConfig() { return PaymentConfig.config; }

	/**客服消息的TOKEN      */
	public static String CustomerToken = "qwerqwer";
	public static String encodingAesKey = "kI8SLJSbyHfXad5KMPGpwDDV8BEYVjTSl7zGV12niFh";

	// 使用自动更新平台证书的RSA配置
	// 一个商户号只能初始化一个配置，否则会因为重复的下载任务报错
	/***https://developers.weixin.qq.com/miniprogram/dev/framework/server-ability/message-push.html#%E5%BC%80%E5%8F%91%E8%80%85%E6%9C%8D%E5%8A%A1%E5%99%A8%E6%8E%A5%E6%94%B6%E6%B6%88%E6%81%AF%E6%8E%A8%E9%80%81*/
	public static volatile String accessToken = "ggsaPOLW05QpMfA1w5SotegFUQgpMb";
	public static volatile long accessTokenExpiresTimer = 0;
	/** https://developers.weixin.qq.com/doc/offiaccount/OA_Web_Apps/JS-SDK.html#58*/
	public static volatile String jsapiTicket = "ggsaPOLW05QpMfA1w5SotegFUQgpMb";
	public static volatile long jsapiTicketExpiresTimer = 0;

	public IOSPayOrderProcessor() {
		super(PayOrderPlatformEnum.IOS_WECAHT);
	}

//    HTTP 头 Wechatpay-Signature。应答的微信支付签名。
//    HTTP 头 Wechatpay-Serial。微信支付平台证书的序列号，验签必须使用序列号对应的微信支付平台证书。
//    HTTP 头 Wechatpay-Nonce。签名中的随机数。
//    HTTP 头 Wechatpay-Timestamp。签名中的时间戳。
//    HTTP 头 Wechatpay-Signature-Type。签名类型。
//    初始化 RSAAutoCertificateConfig。微信支付平台证书由 SDK 的自动更新平台能力提供，也可以使用本地证书。
//    初始化 NotificationParser。
//    调用 NotificationParser.parse() 验签、解密并将 JSON 转换成具体的通知回调对象。如果验签失败，SDK 会抛出 ValidationException。
//    接下来可以执行你的业务逻辑了。如果执行成功，你应返回 200 OK 的状态码。如果执行失败，你应返回 4xx 或者 5xx的状态码，例如数据库操作失败建议返回 500 Internal Server Error。
    /** @param context 原微信支付 HTTP 请求；验签及同步异常统一结束响应 */
    public static void notifyPayOrder(RoutingContext context) {
        notifyPayOrder(context, parameter -> new NotificationParser((NotificationConfig) PaymentConfig.config).parse(parameter, Transaction.class),
                () -> SpringContextLoader.getContext().getBean(PayOrderMapper.class), request -> {
                    String serverId = UserHelper.getServerId(request.getPlayerId());
                    return StringUtils.isEmpty(serverId) ? VxHolder.requestRemoteServer(ServerType.Game, request) : VxHolder.requestRemoteServer(serverId, request);
                }, (transaction, order) -> {
                    if (UserHelper.getUserByName(transaction.getPayer().getOpenid()) == null) {
                        throw new IllegalArgumentException("PAYMENT_USER_NOT_FOUND");
                    }
                    WeChatCustomerServiceReq.delRunOrderData(transaction.getPayer().getOpenid(), String.valueOf(order.getId()));
                });
    }

    /** @param context HTTP 请求 @param parser 验签解密边界 @param storage 订单存储 @param ship Game RPC 边界；生产与测试共用完整处理链 */
    static void notifyPayOrder(RoutingContext context, java.util.function.Function<RequestParam, Transaction> parser,
            java.util.function.Supplier<PayOrderMapper> storage,
            java.util.function.Function<ServerMsg.PaymentOrderShipRequest_7d000022, Future<ServerMsg.PaymentOrderShipResponse_7d000023>> ship) {
        notifyPayOrder(context, parser, storage, ship, (transaction, order) -> {});
    }

    /** @param context HTTP 请求 @param parser 验签边界 @param storage 存储边界 @param ship RPC 边界 @param beforeShip 原账号校验与客服待付缓存清理 */
    private static void notifyPayOrder(RoutingContext context, java.util.function.Function<RequestParam, Transaction> parser,
            java.util.function.Supplier<PayOrderMapper> storage,
            java.util.function.Function<ServerMsg.PaymentOrderShipRequest_7d000022, Future<ServerMsg.PaymentOrderShipResponse_7d000023>> ship,
            java.util.function.BiConsumer<Transaction, PayOrder> beforeShip) {
        HttpServerResponse response = context.response().putHeader("content-type", "text/json");
        try {
            var request = context.request();
            String body = context.body().asString();
            RequestParam parameter = new RequestParam.Builder().serialNumber(request.getHeader("Wechatpay-Serial"))
                    .nonce(request.getHeader("Wechatpay-Nonce")).signature(request.getHeader("Wechatpay-Signature"))
                    .timestamp(request.getHeader("Wechatpay-Timestamp")).body(body).build();
            Transaction transaction;
            try { transaction = parser.apply(parameter); }
            catch (Exception failure) {
                log.warn("微信支付验签失败 errClass={} err={}\n{}", failure.getClass().getName(),
                        cn.game.util.log.LogContext.maskSensitiveText(failure.getMessage()),
                        cn.game.util.log.LogContext.formatMaskedThrowable(failure));
                onFail(response, 401, "sign verification failed"); return;
            }
            if (transaction == null || transaction.getPayer() == null || transaction.getAmount() == null
                    || StringUtils.isBlank(transaction.getTransactionId()) || StringUtils.isBlank(transaction.getPayer().getOpenid())) {
                onFail(response, 500, "invalid transaction"); return;
            }
            PayOrderMapper mapper = storage.get();
            PayOrder order = mapper.selectByPrimaryKey(Long.parseLong(transaction.getOutTradeNo()));
            if (!PaymentOrderState.canShip(order) || !"SUCCESS".equals(String.valueOf(transaction.getTradeState()))
                    || !java.util.Objects.equals(order.getThirdUid(), transaction.getPayer().getOpenid())
                    || !java.util.Objects.equals(order.getPrice(), transaction.getAmount().getTotal())
                    || !PaymentOrderState.matches(order.getTransactionId(), transaction.getTransactionId())
                    || !PaymentOrderState.matches(order.getMchOrderNo(), transaction.getOutTradeNo())) {
                onFail(response, 500, "payment mismatch"); return;
            }
            cn.game.login.net.clientpacket.vertx.VertxRouterConfig.bindPlayer(context, order.getPlayerId(), order.getThirdUid());
            String orderPlayerId = order.getPlayerId() != null ? Long.toString(order.getPlayerId()) : null;
            try (cn.game.util.log.LogContext.Scope payScope = cn.game.util.log.LogContext.push(
                    orderPlayerId, order.getThirdUid(), null, null, null, null)) {
                cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
                beforeShip.accept(transaction, order);
                // thirdOrderId 是创单 prepayId，不能与支付 transactionId 比较或覆盖。
                order.setTransactionId(transaction.getTransactionId()); order.setMchOrderNo(transaction.getOutTradeNo());
                updatePayOrder(order, body);
                PaymentOrderState.record(mapper, order, false);
                var message = ServerMsg.PaymentOrderShipRequest_7d000022.newBuilder().setPlayerId(order.getPlayerId()).setUid(order.getId())
                        .setSdkOrderId(PaymentOrderState.sdkOrderId(order)).build();
                ship.apply(message).map(result -> {
                    try (cn.game.util.log.LogContext.Scope s = logSnap.attach()) {
                        PaymentOrderState.record(mapper, order, result.getSuccess()); return result.getSuccess();
                    }
                }).onSuccess(success -> {
                    try (cn.game.util.log.LogContext.Scope s = logSnap.attach()) {
                        if (success) { onSuccess(response); } else { onFail(response, 500, "发货未确认"); }
                    }
                }).onFailure(failure -> {
                    try (cn.game.util.log.LogContext.Scope s = logSnap.attach()) {
                        log.warn("微信支付发货或订单保存未确认 orderId={} errClass={} err={}\n{}", order.getId(),
                                failure != null ? failure.getClass().getName() : "",
                                failure != null ? cn.game.util.log.LogContext.maskSensitiveText(failure.getMessage()) : "",
                                cn.game.util.log.LogContext.formatMaskedThrowable(failure));
                        onFail(response, 500, "发货未确认");
                    }
                });
            }
        } catch (Exception failure) {
            log.warn("微信支付回执受理失败 errClass={} err={}\n{}", failure.getClass().getName(),
                    cn.game.util.log.LogContext.maskSensitiveText(failure.getMessage()),
                    cn.game.util.log.LogContext.formatMaskedThrowable(failure));
            onFail(response, 500, "invalid payment notification");
        }
    }

	private static void updatePayOrder(PayOrder payOrder, String desc) {
		if (payOrder.getCallback() == null) {
			payOrder.setCallback(JSON.toJSONString(desc));
		}
		if (payOrder.getPayState() == 1) {
			payOrder.setPayState((byte) 2);
			payOrder.setPayDate(DateUtil.nowDateStr());
			payOrder.setPayTime(DateUtil.nowTimeStr());
		}
	}

	private static void onFail(HttpServerResponse response, int code, String errMsg) {
		response.setStatusCode(code);
		JSONObject jsonObject = new JSONObject();
		jsonObject.put("code", "fail");
		jsonObject.put("message", errMsg);
        response.end(jsonObject.toJSONString());

	}

	private static void onSuccess(HttpServerResponse response) {
		response.setStatusCode(200);
		response.end();
	}

	public static String tokenUrl = "https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid=%s&secret=%s&force_refresh=false";
	public static String centerTokenUrl = "";
	static String jsapiTicketUrl = "https://api.weixin.qq.com/cgi-bin/ticket/getticket?access_token=%s&type=jsapi";

	private static volatile Thread refreshAccessTokenThread;
	private static volatile boolean refreshTaskStopped = false;

	public static void stopRefreshAccessTokenTask() {
		refreshTaskStopped = true;
		Thread t = refreshAccessTokenThread;
		if (t != null) {
			t.interrupt();
		}
	}

	public static void startRefreshAccessTokenTask() {
		// 正式环境的才会更新accessToken
		/*if (!cn.game.util.Config.wechat_pay_page_url.endsWith("https://dhpartylogin.changyou.com/wx_pay")){
		    return;
		}*/
		if (!cn.game.util.Config.use_wechat_access_token_flag) {
			return;
		}
		if (ServerContext.getInstance().getServerType() != ServerType.Login) {
			return;
		}
		if (refreshTaskStopped) {
			return;
		}
		try {
			refreshOnceAccessToken(System.currentTimeMillis());
		} catch (Exception e) {
			log.error("wx-access-token initial refresh error errClass={} err={}\n{}", e.getClass().getName(),
					cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
					cn.game.util.log.LogContext.formatMaskedThrowable(e));
		}
		if (refreshTaskStopped) {
			return;
		}
		Thread refreshThread = new Thread(() -> {
			long lastRefreshTimer = 0;

			while (!refreshTaskStopped && !Thread.currentThread().isInterrupted()) {
				try {
					long now = System.currentTimeMillis();
					long difTimer = 2 * DateUtil.MINUTE_MILLIS;
					if (now - lastRefreshTimer >= difTimer) {
						lastRefreshTimer = now;
						if (refreshOnceAccessToken(now))
							continue;
					} else {
						Thread.sleep(1 * DateUtil.MINUTE_MILLIS);
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				} catch (Exception e) {
					log.error("wx-access-token-refresh error: {}\n{}",
							cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
							cn.game.util.log.LogContext.formatMaskedThrowable(e));
				}
			}
		}, "wx-access-token-refresh");
		refreshThread.setDaemon(true);
		refreshAccessTokenThread = refreshThread;
		if (refreshTaskStopped) {
			refreshThread.interrupt();
			return;
		}
		refreshThread.start();
	}

	static boolean refreshOnceAccessToken(long now) throws Exception {
		if (ServerContext.getInstance().getServerType() != ServerType.Login) {
			return false;
		}

		boolean lock = LockUtil.acquire(CacheType.IOS_WE_CHAT_ACCESS_TOKEN_REFRESH_LOCK.key());
		if (!lock) {
			log.info("startRefreshAccessTokenTask not lock");
			return true;
		}
		if (!StringUtils.isEmpty(cn.game.util.Config.center_server_url)) {
			String url = cn.game.util.Config.center_server_url + "/wechat/getWxAccessToken";
			log.info("startRefreshAccessTokenTask url:{}", VxHolder.sanitizeRequestUri(url));
			String result = HttpUtil.get(url);
			if (result != null) {
				JsonObject jsonObject = JsonUtil.parserJson(result);
				if (jsonObject == null
						|| !jsonObject.has("access_token") || jsonObject.get("access_token").isJsonNull()
						|| !jsonObject.has("expires_in") || jsonObject.get("expires_in").isJsonNull()) {
					String rawErrMsg = jsonObject != null && jsonObject.has("errmsg") && !jsonObject.get("errmsg").isJsonNull()
							? jsonObject.get("errmsg").getAsString() : null;
					log.warn("startRefreshAccessTokenTask invalid access_token response errcode={}, errmsg={}",
							jsonObject != null && jsonObject.has("errcode") ? jsonObject.get("errcode") : null,
							rawErrMsg != null ? cn.game.util.log.LogContext.maskSensitiveText(rawErrMsg) : null);
					return false;
				}
				String accessToken = jsonObject.get("access_token").getAsString();
				String expires_in = jsonObject.get("expires_in").getAsString();
				// 注意：WechatHandler (/wechat/getWxAccessToken) 返回的 expires_in 字段已是绝对毫秒时间戳（WeiXinParamManager.accessTokenExpiresTimer）
				updateAccessToken(accessToken, Long.parseLong(expires_in));
				// 获取 jsapi_ticket jsapi_ticket是公众号用于调用微信JS接口的临时票据
				url = String.format(jsapiTicketUrl, accessToken);
				result = HttpUtil.get(url);
				if (result != null) {
					jsonObject = JsonUtil.parserJson(result);
					if (jsonObject == null
							|| !jsonObject.has("ticket") || jsonObject.get("ticket").isJsonNull()
							|| !jsonObject.has("expires_in") || jsonObject.get("expires_in").isJsonNull()) {
						String rawErrMsg = jsonObject != null && jsonObject.has("errmsg") && !jsonObject.get("errmsg").isJsonNull()
								? jsonObject.get("errmsg").getAsString() : null;
						log.warn("startRefreshAccessTokenTask invalid jsapi_ticket response errcode={}, errmsg={}",
								jsonObject != null && jsonObject.has("errcode") ? jsonObject.get("errcode") : null,
								rawErrMsg != null ? cn.game.util.log.LogContext.maskSensitiveText(rawErrMsg) : null);
					} else {
						String jsapiTicket = jsonObject.get("ticket").getAsString();
						expires_in = jsonObject.get("expires_in").getAsString();
						updateJsapiTicket(jsapiTicket, now + Long.parseLong(expires_in) * DateUtil.SECOND_MILLIS);
					}
				}

				// 通知其他节点
				VxHolder.broadcastRemoteServer(ServerType.Login,
						ServerMsg.LoginUpdateIOSAccessTokenRequest_7d000074.newBuilder()
								.setAccessToken(accessToken)
								.setExpireTime(accessTokenExpiresTimer)
								.setJsapiTicket(jsapiTicket)
								.setTickExpireTime(jsapiTicketExpiresTimer)
								.build());

				VxHolder.broadcastRemoteServer(ServerType.Game,
						ServerMsg.LoginUpdateIOSAccessTokenRequest_7d000074.newBuilder()
								.setAccessToken(accessToken)
								.setExpireTime(accessTokenExpiresTimer)
								.setJsapiTicket(jsapiTicket)
								.setTickExpireTime(jsapiTicketExpiresTimer)
								.build());
			}

		}
		return false;
	}

	public static void updateJsapiTicket(String jsapiTicket, long l) {
		if (java.util.Objects.equals(IOSPayOrderProcessor.jsapiTicket, jsapiTicket)) {
			if (l > IOSPayOrderProcessor.jsapiTicketExpiresTimer) {
				IOSPayOrderProcessor.jsapiTicketExpiresTimer = l;
			}
			return;
		}
		IOSPayOrderProcessor.jsapiTicket = jsapiTicket;
		IOSPayOrderProcessor.jsapiTicketExpiresTimer = l;
		log.info(String.format("更新jsapiTicket成功 jsapiTicket:%s, jsapiTicketExpiresTimer:%s",
				cn.game.util.log.LogContext.maskSecret(jsapiTicket), jsapiTicketExpiresTimer));

	}

	public static void updateAccessToken(String accessToken, long accessTokenExpiresTimer) {
		if (java.util.Objects.equals(IOSPayOrderProcessor.accessToken, accessToken)) {
			if (accessTokenExpiresTimer > IOSPayOrderProcessor.accessTokenExpiresTimer) {
				IOSPayOrderProcessor.accessTokenExpiresTimer = accessTokenExpiresTimer;
			}
			return;
		}
		IOSPayOrderProcessor.accessToken = accessToken;
		IOSPayOrderProcessor.accessTokenExpiresTimer = accessTokenExpiresTimer;
		log.info(String.format("更新access_token成功 accessToken:%s, accessTokenExpiresTimer:%s",
				cn.game.util.log.LogContext.maskSecret(accessToken), accessTokenExpiresTimer));
	}

	@Override
	public Future<PayOrder> createPayOrder(ServerMsg.PaymentOrderCreateRequest_7d000020 req) {
		final int goodPrice = req.getGoodsPrice();
//        final  int goodPrice = 1;
		long playerId = req.getPlayerId();
        long userId = req.getUserId(); 
		String sessionId = req.getSessionId();
		User user = UserHelper.getUserBySessionId(sessionId);
		long outTradeNo = IdUtil.genOrderId(playerId);
		// 创建一个订单
		PayOrder payOrder = new PayOrder();
		payOrder.setId(outTradeNo);
		payOrder.setCreateDate(DateUtil.nowDateStr());
		payOrder.setCreateTime(DateUtil.nowTimeStr());
		payOrder.setEnv(cn.game.util.Config.wechat_midas_env);
		payOrder.setIsDeliver(false);
		payOrder.setPayState((byte) 1);
		payOrder.setPrice(goodPrice);
		payOrder.setPlayerId(playerId);
		payOrder.setUserId(userId);
		payOrder.setThirdUid(user.getUsername());
		final cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		return VxHolder.vertx.executeBlocking(() -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				// 构建service
				JsapiService service = new JsapiService.Builder().config(PaymentConfig.config).build();
				// request.setXxx(val)设置所需参数，具体参数可见Request定义
				PrepayRequest request = new PrepayRequest();
				Amount amount = new Amount();
				amount.setTotal(goodPrice);
				Payer p = new Payer();
				p.setOpenid(user.getUsername());

				request.setPayer(p);
				request.setAmount(amount);
				request.setAppid(cn.game.util.Config.wechat_appid);
				request.setMchid(merchantId);
				request.setDescription(req.getItemId());
				request.setNotifyUrl(cn.game.util.Config.wechat_pay_callback_url);
				request.setOutTradeNo(payOrder.getId() + "");
				// 调用下单方法，得到应答

				PrepayResponse response = service.prepay(request);
				log.info(String.format("下单成功，prepayId=%s", response.getPrepayId()));
				payOrder.setThirdOrderId(response.getPrepayId());
				PayOrderMapper mapper = SpringContextLoader.getContext().getBean(PayOrderMapper.class);
				mapper.insert(payOrder);
				return payOrder;
			}
		}).onFailure(e -> {
			try (cn.game.util.log.LogContext.Scope logScope = logSnap.attach()) {
				log.error("createPayOrder failed playerId={}, outTradeNo={} errClass={} err={}\n{}", playerId, outTradeNo,
						e != null ? e.getClass().getName() : "",
						e != null ? cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()) : "",
						cn.game.util.log.LogContext.formatMaskedThrowable(e));
			}
		});
		// 使用微信扫描 code_url 对应的二维码，即可体验Native支付
//        System.out.println(response.getCodeUrl());
	}

	public static void main(String[] args) {
		IOSPayOrderProcessor payOrderProcessor = new IOSPayOrderProcessor();
		ServerMsg.PaymentOrderCreateRequest_7d000020 req = ServerMsg.PaymentOrderCreateRequest_7d000020.newBuilder()
				.setPlayerId(1231)
				.setItemId(111 + "")
				.setGoodsPrice(100)
				.setSessionId("111")
				.setPlatform("")
				.build();

		ServerMsg.PaymentOrderCreateResponse_7d000021.Builder resp = ServerMsg.PaymentOrderCreateResponse_7d000021.newBuilder();
		payOrderProcessor.createPayOrder(req);
	}
}
