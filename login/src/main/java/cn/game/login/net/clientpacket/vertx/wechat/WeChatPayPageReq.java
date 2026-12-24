package cn.game.login.net.clientpacket.vertx.wechat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.apache.commons.codec.digest.DigestUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import cn.game.core.net.vertx.VxHolder;
import cn.game.login.cache.entity.PayOrder;
import cn.game.login.mapper.PayOrderMapper;
import cn.game.login.net.clientpacket.vertx.BaseVertxHandler;
import cn.game.login.net.clientpacket.vertx.VertxRouterConfig;
import cn.game.util.Config;
import cn.game.util.SpringContextLoader;
import cn.game.util.log.LogContext;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.templ.freemarker.FreeMarkerTemplateEngine;

/**
 * @ClassName WeChatPayPageReq
 *
 * @description: iOS 支付  wx_pay.ftl 跳转的页面的参数
 * @author: ly
 * @create: 2024-09-29 10:08 @Version 1.0
 */
@Component
public class WeChatPayPageReq implements BaseVertxHandler {
    protected static final Logger log = LoggerFactory.getLogger(WeChatPayPageReq.class);

    @Override
    public void handle(RoutingContext ctx) {
        HttpServerRequest req = ctx.request();
        String orderId = req.getParam("orderId");
        String openId = req.getParam("openId");
        String safeOrderId = VertxRouterConfig.sanitizeForLog(orderId);
        String safeOpenId = VertxRouterConfig.sanitizeForLog(openId);
        if (orderId == null || orderId.trim().isEmpty() || openId == null || openId.trim().isEmpty()) {
            log.warn("微信支付页缺少必要参数 orderId={}, openId={}", safeOrderId, safeOpenId);
            failPage(ctx, "订单参数缺失，请重新下单");
            return;
        }
        long parsedOrderId;
        try {
            parsedOrderId = Long.parseLong(orderId.trim());
        } catch (NumberFormatException e) {
            log.warn("微信支付页订单号格式非法 orderId={}", safeOrderId);
            failPage(ctx, "订单号非法，请重新下单");
            return;
        }
        PayOrderMapper mapper = SpringContextLoader.getContext().getBean(PayOrderMapper.class);
        PayOrder payOrder = mapper.selectByPrimaryKey(parsedOrderId);
        if (payOrder == null) {
            log.error("订单不存在 orderId={}", safeOrderId);
            failPage(ctx, "订单不存在");
            return;
        }
        if (payOrder.getPayState() == 2){//该订单已经支付
            log.error("订单已经支付 orderId={}", safeOrderId);
            failPage(ctx, "该订单已经完成支付");
            return;
        }
        String runOrderId = WeChatCustomerServiceReq.getRunOrderId(openId);
        if (runOrderId == null || !runOrderId.trim().equals(orderId.trim())){
            log.error("订单与orderId不匹配 orderId={}, openId={}, findRunOrderId={}", safeOrderId, safeOpenId,
                    VertxRouterConfig.sanitizeForLog(runOrderId));
            failPage(ctx, "该订单已经过期，请从新下单");
            return;
        }
        Map<String,String> sign = sign(req.absoluteURI(), UUID.randomUUID().toString().replace("-", ""), System.currentTimeMillis()/1000);
        FreeMarkerTemplateEngine engine = FreeMarkerTemplateEngine.create(VxHolder.vertx);
        Map<String,Object> data = new HashMap<>();
        data.put("timestamp", sign.get("timestamp"));
        data.put("nonceStr", sign.get("nonceStr"));
        data.put("prepay_id", payOrder.getThirdOrderId());
        data.put("paySign", genPaySign(sign.get("timestamp"), sign.get("nonceStr"), payOrder.getThirdOrderId()));
        data.put("jsApiList", new ArrayList<String>());
        data.put("appId", Config.wechat_appid);
        data.put("signature",sign.get("signature"));
        data.put("price", (double)payOrder.getPrice()/100);
        data.put("itemName", payOrder.getItemName());
        LogContext.Snapshot logSnap = LogContext.capture();
		engine.render(data, "/template/wx_pay.ftl").onComplete(res -> {
            try (LogContext.Scope scope = logSnap.attach()) {
                if (res.succeeded()) {
                    if (!ctx.response().ended()) {
                        ctx.response().end(res.result());
                    }
                } else {
                    ctx.fail(res.cause());
                }
            }
        });

    }

    private void failPage(RoutingContext ctx, String failMsg) {
        FreeMarkerTemplateEngine engine = FreeMarkerTemplateEngine.create(VxHolder.vertx);
        Map<String,Object> data = new HashMap<>();
        data.put("failMsg", failMsg);
        LogContext.Snapshot logSnap = LogContext.capture();
		engine.render(data, "/template/pay_error.ftl").onComplete(res -> {
            try (LogContext.Scope scope = logSnap.attach()) {
                if (res.succeeded()) {
                    if (!ctx.response().ended()) {
                        ctx.response().end(res.result());
                    }
                } else {
                    ctx.fail(res.cause());
                }
            }
        });
    }

    /**
     * 生成paySign
     */
    public String genPaySign(String timestamp, String nonce_str, String prepay_id){
        String baseStr = Config.wechat_appid + "\n" +
                timestamp + "\n" +
                nonce_str + "\n" +
                "prepay_id=" +  prepay_id + "\n";
        return IOSPayOrderProcessor.paymentConfig().createSigner().sign(baseStr).getSign();
    }

    public Map<String, String> sign(String url,String nonce_str, long timestamp) {
        Map<String, String> ret = new HashMap<>();
        String string1;
        String signature = "";
        String jsapi_ticket = IOSPayOrderProcessor.jsapiTicket;
        //注意这里参数名必须全部小写，且必须有序
        string1 = "jsapi_ticket=" + jsapi_ticket +
                "&noncestr=" + nonce_str +
                "&timestamp=" + timestamp +
                "&url=" + url;
        signature = DigestUtils.sha1Hex(string1);

        ret.put("url", url);
        ret.put("jsapi_ticket", jsapi_ticket);
        ret.put("nonceStr", nonce_str);
        ret.put("timestamp", timestamp+"");
        ret.put("signature", signature);

        return ret;
    }

	@Override
	public String getPath() {
		return "/wx_pay";
	}

}
