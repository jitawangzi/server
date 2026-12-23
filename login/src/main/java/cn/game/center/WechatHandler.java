package cn.game.center;

import com.alibaba.fastjson2.JSON;
import cn.game.util.log.LogContext;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

import java.util.HashMap;
import java.util.Map;

/**
 * @ClassName WechatHandler
 *
 * @description:
 * @author: ly
 * @create: 2025-01-10 17:34 @Version 1.0
 */
public class WechatHandler implements Handler<RoutingContext> {

    @Override
    public void handle(RoutingContext context) {
        HttpServerResponse response = context.response().putHeader("content-type", "application/json; charset=utf-8");
        Map<String,String> result = new HashMap<>();
        String accessToken = WeiXinParamManager.getInstance().getAccessToken();
        long expiresAt = WeiXinParamManager.getInstance().getAccessTokenExpiresTimer();
        result.put("access_token", accessToken);
        result.put("expires_in", expiresAt + "");
        WeiXinParamManager.log.info("WechatHandler accessToken={}, expiresIn={}",
                LogContext.maskSecret(accessToken), expiresAt);
        response.end(JSON.toJSONString(result));
    }
}
