package cn.game.login.net.clientpacket.vertx.gm;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.google.gson.JsonObject;

import cn.game.core.net.vertx.VxHolder;
import cn.game.login.cache.entity.PayOrder;
import cn.game.login.mapper.PayOrderMapper;
import cn.game.login.net.clientpacket.vertx.BaseVertxHandler;
import cn.game.util.JsonUtil;
import cn.game.util.SpringContextLoader;
import cn.game.util.log.LogContext;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**
 * @ClassName GmSelectOrderReq
 *
 * @description: GM 订单查询接口
 * @author: ly
 * @create: 2024-09-13 20:21 @Version 1.0
 */
@Component
public class GmSelectOrderReq implements BaseVertxHandler {
    private static final Logger log = LoggerFactory.getLogger(GmSelectOrderReq.class);
    @Override
    public void handle(RoutingContext context) {
        HttpServerResponse response = context.response().putHeader("content-type", "application/json");
//        String orderId = context.request().getParam("orderId"); //第三方订单id
        String selfOrderId = context.request().getParam("selfOrderId"); //自己订单id
        String playerId = context.request().getParam("playerId"); //玩家id
        if (playerId == null || playerId.trim().isEmpty()){
            playerId = null;
        }

        Integer status = Integer.parseInt(context.request().getParam("status")); //订单状态
        Integer page = Integer.parseInt(context.request().getParam("page")); //页数
        Integer pageSize = Integer.parseInt(context.request().getParam("pageSize")); //每页数量
        page = page == null ? 0 : page - 1;
        pageSize = pageSize == null ? 10 : pageSize;
        PayOrderMapper mapper = SpringContextLoader.getContext().getBean(PayOrderMapper.class);
        Integer finalPage = page * pageSize;
        Integer finalPageSize = pageSize;
        JSONObject result = getResultData();
        String finalPlayerId = playerId;
        cn.game.util.log.LogContext.Snapshot logSnap = cn.game.util.log.LogContext.capture();
		VxHolder.vertx.executeBlocking(() -> {
			try (cn.game.util.log.LogContext.Scope s = logSnap.attach()) {
				return mapper.selectOrderList(finalPlayerId == null ? null : Long.parseLong(finalPlayerId), status,
						selfOrderId == null ? null : selfOrderId, finalPage, finalPageSize);
			}
		}, false).onComplete(res -> {
            try (cn.game.util.log.LogContext.Scope s = logSnap.attach()) {
                if (res.succeeded()) {
                    String resJson = "";
                    JSONArray arrJson = new JSONArray();
                    if (res.result() != null) {
                        List<PayOrder> list = (List<PayOrder>) res.result();
                        list.forEach(payOrder -> {
                            arrJson.add(jsonPayPrder(payOrder));
                        });
                        resJson = JsonUtil.toJsonStr(arrJson);
                    }
                    result.put("data", resJson);
                    response.end(result.toString());
                } else {
                    log.error("GmSelectOrderReq selectOrderList failed, errClass={}\n{}",
                            res.cause() != null ? res.cause().getClass().getName() : "unknown",
                            LogContext.formatMaskedThrowable(res.cause()));
                    result.put("result","fail");
                    response.end(result.toString());
                }
            }
        });
    }

    private static JsonObject jsonPayPrder(PayOrder payOrder) {
        JsonObject json =  new JsonObject();
        try {
            json = JsonUtil.parserJson(JsonUtil.toJsonStr(payOrder));
            json.addProperty("id",payOrder.getId()+"");
        } catch (Exception e) {
            log.error("GmSelectOrderReq jsonPayPrder failed, errClass={}\n{}", e.getClass().getName(), LogContext.formatMaskedThrowable(e));
        }
        return json;
    }

    static JSONObject getResultData(){
        JSONObject result = new JSONObject();
        result.put("result","success");
        return result;
    }

    public static void main(String[] args){
        PayOrder order = new PayOrder();
        order.setId(12312312313123123L);
    System.out.println(JsonUtil.toJsonStr(jsonPayPrder(order)));
    }

	@Override
	public String getPath() {
		return "/gm/order_list";
	}
}
