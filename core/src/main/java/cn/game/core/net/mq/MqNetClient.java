package cn.game.core.net.mq;

import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.utils.MessageUtil;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.game.core.net.client.AbstractNetClient;
import cn.game.util.KryoUtils;

public class MqNetClient extends AbstractNetClient {

	private static final Logger log = LoggerFactory.getLogger(MqNetClient.class);

	private Message message;

	public MqNetClient(Message message) {
		this.message = message;
	}
	@Override
	public void sendProtocol(Object message) {
		byte[] body = KryoUtils.serializeClassAndObject(message);
		Message replyMessage = null;
		try {
			replyMessage = MessageUtil.createReplyMessage(this.message, body);
		} catch (MQClientException e) {
			log.error("createReplyMessage failed: {}\n{}",
					cn.game.util.log.LogContext.maskSensitiveText(e.getMessage()),
					cn.game.util.log.LogContext.formatMaskedThrowable(e));
			return;
		}
		RocketMQRpcClient.send(replyMessage);
	}

	@Override
	public boolean isActive() {
		return true;
	}
	@Override
	public void sendProtocol(Object message, int errorCode) {
		throw new UnsupportedOperationException();
	}
	@Override
	public void close() {
		// TODO Auto-generated method stub
		
	}


}
