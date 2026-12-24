package cn.game.games.net.data.remote;

import java.io.UnsupportedEncodingException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import javax.mail.MessagingException;

import org.apache.commons.lang.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.serializer.SerializeConfig;

import cn.game.core.task.TaskManager;
import cn.game.games.net.game.db.DbTask;
import cn.game.util.MailUtil;
import cn.game.util.SpringContextLoader;
import cn.game.util.reflect.ClassHelper;
import io.vertx.core.Future;
import io.vertx.core.Promise;

public class DataGameServerImpl implements DataGameServerInterface {

	private static final Logger log = LoggerFactory.getLogger("Db");
	/** 只序列化字段，不调用get()序列化 */
	private static final boolean fieldBased = true;
	private static transient SerializeConfig serializeConfig = new SerializeConfig(fieldBased);
	private static String safeJson(Object obj) {
		try {
			String raw = JSON.toJSONString(obj, serializeConfig);
			String masked = cn.game.util.log.LogContext.maskSensitiveText(raw);
			if (masked != null && masked.length() > 8192) {
				return masked.substring(0, 8192) + "...(truncated)";
			}
			return masked;
		} catch (Throwable t) {
			return "<serialize-error:" + t.getClass().getSimpleName() + ">";
		}
	}

	@Override
	public Object exec(Class<?> mapperClass, String method, Object args) {

		// StopWatch watch = new StopWatch();
		// watch.start();
		Object ret = null;
		long start = System.currentTimeMillis();
		long start1 = start;
		try {
			Object mapper = SpringContextLoader.getContext().getBean(mapperClass);
			Method me = ClassHelper.findMethodByArgs(mapper.getClass(), method, args);
			ret = me.invoke(mapper, args);
		} catch (Exception e) {
			String safeArgs = safeJson(args);
			log.error("调用mapper:{} 异常Method:{} args:{}", mapperClass.getSimpleName(), method, safeArgs, e);

			TaskManager.getInstance().addBlockTask(() -> {
				try {
					MailUtil.reportException("数据库操作异常", cn.game.util.log.LogContext.formatMaskedThrowable(e));
				} catch (UnsupportedEncodingException | MessagingException e1) {
					log.error("发送数据库操作异常邮件失败", e1);
				}
			});

			throw new RuntimeException(e);
		}
		// watch.stop();
		long time = System.currentTimeMillis() - start;
		if (log.isDebugEnabled()) {
			String safeArgs = safeJson(args);
			String safeRet = safeJson(ret);
			log.debug("调用mapper[{}]method[{}]args[{}]dbPre[{}]ret[{}]timeConsuming[{}]",
					mapperClass.getSimpleName(), method, safeArgs, start1, safeRet, time);
		}
		return ret;

	}

	@Override
	public Object execMutiTasks(List<DbTask> tasks) {
		long start = System.currentTimeMillis();

		List<Object> list = new ArrayList<>();
		for (DbTask dbTask : tasks) {
			list.add(exec(dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg()));
		}
		log.info("muti task cost[{}] ms", System.currentTimeMillis() - start);

		return list;
	}

	@Override
	public void shutdown() {

		try {
			SpringContextLoader.close();
		} catch (Exception e) {
			log.error("spring close err :", e);
		}

		log.info("dataServer shutdown ");
	}

	@Override
	public Future<?> execAsync(Class<?> mapperClass, String method, Object args) {
		Promise<Object> promise = Promise.promise();
		promise.complete(exec(mapperClass, method, args));
		return promise.future();
	}

	@Override
	public Future<List<Object>> execAsync(List<DbTask> tasks) {
		Promise<List<Object>> promise = Promise.promise();
		List<Object> ret = new ArrayList<>();
		for (DbTask dbTask : tasks) {
			ret.add(exec(dbTask.getMapper(), dbTask.getMethod(), dbTask.getArg()));
		}
		promise.complete(ret);
		return promise.future();
	}
}
