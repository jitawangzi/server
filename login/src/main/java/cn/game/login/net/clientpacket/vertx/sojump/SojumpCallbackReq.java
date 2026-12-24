package cn.game.login.net.clientpacket.vertx.sojump;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.google.gson.JsonObject;

import cn.game.core.net.vertx.VxHolder;
import cn.game.login.net.clientpacket.vertx.BaseVertxHandler;
import cn.game.login.net.clientpacket.vertx.UserHelper;
import cn.game.protocol.protobuf.ServerMsg.LoginGameQuestionnairePush_7d000090;
import cn.game.util.JsonUtil;
import cn.game.util.ServerType;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;

/**
 * @ClassName SojumpCallbackReq
 *
 * @description: 问卷星回调接口
 * @author: ly
 * @create: 2024-09-13 20:21 @Version 1.0
 */
@Component
public class SojumpCallbackReq implements BaseVertxHandler {
    private static final Logger logger = LoggerFactory.getLogger(SojumpCallbackReq.class);
    static final String SECURITY_KEY = "9359aa7c4ccf4dcf93a04de421482fe3";
    private static final String ALGO = "AES";
    private static final String ALGO_MODE = "AES/CBC/NoPadding";

  @Override
  public void handle(RoutingContext context) {
    HttpServerResponse response = context.response();
	String rawString = context.body().asString();
    logger.info("sojump callback received len={}", rawString != null ? rawString.length() : 0);
    try {
      if (StringUtils.isNotEmpty(rawString)) {
        String jsonString = StringUtils.EMPTY;

        // 问卷星传过来的格式有两种, 一种有content=, 一种没有
        if (rawString.startsWith("content=")) {
          String content = rawString.substring(8);
            content = URLDecoder.decode(content, "UTF-8");
          if (StringUtils.isNotEmpty(content)) {
            jsonString = aesDecrypt(content, SECURITY_KEY);
          } else {
            logger.info("sojump content is empty.");
            response.end("fail");
            return;
          }
        } else {
          jsonString = aesDecrypt(rawString, SECURITY_KEY);
        }
        if (StringUtils.isNotBlank(jsonString)) {
          logger.info("sojump decrypted payload len={}", jsonString.length());
          JsonObject json = null;
            json = JsonUtil.parserJson(jsonString);
          if (json != null) {
              JsonObject answer = json.get("answer").getAsJsonObject();
            String param =  answer.get("sojumpparm").getAsString();
            String[] arr = param.split("_");
            long pid =  Long.parseLong(arr[0]);
            int type = Integer.parseInt(arr[1]);
            logger.info("sojump callback parsed playerId={} type={}", pid, type);
			String serverId = UserHelper.getServerId(pid);
			LoginGameQuestionnairePush_7d000090 loginGameQuestionnairePush_7d000090 = LoginGameQuestionnairePush_7d000090.newBuilder()
					.setPlayerId(pid)
					.setType(type)
					.build();
			if (StringUtils.isEmpty(serverId)) {
				VxHolder.sendRemoteServer(ServerType.Game, loginGameQuestionnairePush_7d000090);
			} else {
				VxHolder.sendRemoteServer(serverId, loginGameQuestionnairePush_7d000090);
			}
          } else {
            logger.info("sojump param json is empty.");
            response.end("fail");
            return;
          }
        } else {
          logger.info("sojump aes decrypt result is empty.");
            response.end("fail");
            return;
        }
          response.end("success");
      } else {
        logger.info("sojump not found content.");
          response.end("fail");
      }
    } catch (Exception e) {
      logger.error("sojump callback handle failed, errClass={}\n{}",
              e.getClass().getName(), cn.game.util.log.LogContext.formatMaskedThrowable(e));
      if (!response.ended()) {
        response.end("fail");
      }
    }
  }

    static String aesDecrypt(String encryptedData, String securityKey) {
        try {
            byte[] data = Base64.getDecoder().decode(encryptedData);
            byte[] iv = Arrays.copyOfRange(data, 0, 16);
            Cipher cipher = Cipher.getInstance(ALGO_MODE);
            SecretKeySpec keySpec = new SecretKeySpec(securityKey.getBytes(StandardCharsets.UTF_8), ALGO);
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
            byte[] countent = Arrays.copyOfRange(data, 16, data.length);
            byte[] original = cipher.doFinal(countent);
            String originalString = new String(original);
            return originalString.trim();
        } catch (Exception e) {
            logger.error("sojump aesDecrypt failed, errClass={}\n{}",
                    e.getClass().getName(), cn.game.util.log.LogContext.formatMaskedThrowable(e));
            return null;
        }
    }

	@Override
	public String getPath() {
		return "/sojump_callback";
	}

}
