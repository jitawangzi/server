package cn.game.games.net.game.gm.perf;

import java.util.Properties;

import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

import cn.game.core.execute.TimingMetrics;
import cn.game.util.SpringContextLoader;
import cn.game.util.perf.PerfTelemetry;

/**
 * 面向云托管 MySQL（无 RDS 宿主机权限）的客户端侧轻量级 MyBatis SQL 观测拦截器。
 * <p>
 * 关闭态且未录制 JFR 时直接放行 {@code invocation.proceed()}，零附加分配；
 * 开启态自动记录 {@link PerfTelemetry#recordSql}、{@link TimingMetrics.Stage#SQL} 与自定义 JFR 事件 {@code cn.game.perf.SqlOp}。
 *
 * @author shuyongqiang
 */
@Component
@Intercepts({
		@Signature(type = Executor.class, method = "update", args = { MappedStatement.class, Object.class }),
		@Signature(type = Executor.class, method = "query", args = { MappedStatement.class, Object.class, RowBounds.class,
				ResultHandler.class }),
		@Signature(type = Executor.class, method = "query", args = { MappedStatement.class, Object.class, RowBounds.class,
				ResultHandler.class, CacheKey.class, BoundSql.class })
})
public class PerfSqlInterceptor implements Interceptor, SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(PerfSqlInterceptor.class);

	@Override
	public void afterSingletonsInstantiated() {
		ensureInstalledFromSpring();
	}

	/**
	 * 幂等挂载至当前 Spring 上下文中的所有 {@link SqlSessionFactory}。
	 */
	public static void ensureInstalledFromSpring() {
		try {
			if (SpringContextLoader.getContext() == null) {
				return;
			}
			MapOfFactoriesHolder.installAll();
		} catch (Throwable t) {
			log.warn("自动挂载 PerfSqlInterceptor 异常（不影响业务 SQL 执行）", t);
		}
	}

	/**
	 * 幂等向指定 {@link SqlSessionFactory} 注册拦截器。
	 *
	 * @param factory 目标 SqlSessionFactory
	 */
	public static void ensureInstalled(SqlSessionFactory factory) {
		if (factory == null || factory.getConfiguration() == null) {
			return;
		}
		Configuration cfg = factory.getConfiguration();
		synchronized (cfg) {
			for (Interceptor existing : cfg.getInterceptors()) {
				if (existing instanceof PerfSqlInterceptor) {
					return;
				}
			}
			cfg.addInterceptor(new PerfSqlInterceptor());
			log.info("已挂载 MyBatis SQL 性能遥测拦截器 (PerfSqlInterceptor)");
		}
	}

	@Override
	public Object intercept(Invocation invocation) throws Throwable {
		boolean telemetryOn = PerfTelemetry.isEnabled();
		boolean timingOn = TimingMetrics.current().enabled();
		PerfTelemetry.SqlOpEvent jfr = PerfTelemetry.beginSqlJfr();
		if (!telemetryOn && !timingOn && jfr == null) {
			return invocation.proceed();
		}

		Object[] args = invocation.getArgs();
		MappedStatement ms = (args != null && args.length > 0 && args[0] instanceof MappedStatement m) ? m : null;
		String statementId = ms != null ? ms.getId() : invocation.getMethod().getName();
		String cmdType = (ms != null && ms.getSqlCommandType() != null) ? ms.getSqlCommandType().name() : "UNKNOWN";

		TimingMetrics.Span span = timingOn ? TimingMetrics.start(TimingMetrics.Stage.SQL) : null;
		long startNs = System.nanoTime();
		boolean ok = false;
		try {
			Object result = invocation.proceed();
			ok = true;
			return result;
		} finally {
			long elapsedNs = System.nanoTime() - startNs;
			if (span != null) {
				span.end(ok ? TimingMetrics.Outcome.SUCCESS : TimingMetrics.Outcome.FAILURE);
			}
			if (telemetryOn) {
				PerfTelemetry.recordSql(statementId, cmdType, elapsedNs, ok);
			}
			PerfTelemetry.commitSqlJfr(jfr, statementId, cmdType, ok);
		}
	}

	@Override
	public Object plugin(Object target) {
		if (target instanceof Executor) {
			return Plugin.wrap(target, this);
		}
		return target;
	}

	@Override
	public void setProperties(Properties properties) {
	}

	private static final class MapOfFactoriesHolder {
		static void installAll() {
			var beans = SpringContextLoader.getContext().getBeansOfType(SqlSessionFactory.class, false, false);
			if (beans != null) {
				for (SqlSessionFactory factory : beans.values()) {
					ensureInstalled(factory);
				}
			}
		}
	}
}
