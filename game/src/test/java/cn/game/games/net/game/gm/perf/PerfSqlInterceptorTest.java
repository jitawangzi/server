package cn.game.games.net.game.gm.perf;

import java.lang.reflect.Method;
import java.util.Map;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import cn.game.core.execute.TimingMetrics;
import cn.game.util.perf.PerfTelemetry;

/**
 * {@link PerfSqlInterceptor} 开关短路与 SQL 统计透传单测。
 *
 * @author shuyongqiang
 */
class PerfSqlInterceptorTest {

	@AfterEach
	void tearDown() {
		PerfTelemetry.reset(false);
		TimingMetrics.reset(false);
	}

	@Test
	@SuppressWarnings("unchecked")
	void interceptorRecordsSqlTelemetryAndTimingMetricsWhenEnabled() throws Throwable {
		PerfSqlInterceptor interceptor = new PerfSqlInterceptor();
		Configuration cfg = new Configuration();
		MappedStatement ms = new MappedStatement.Builder(cfg, "cn.game.mapper.PlayerDataMapper.updateByPrimaryKey",
				parameterObject -> null, SqlCommandType.UPDATE).build();
		Method updateMethod = Executor.class.getMethod("update", MappedStatement.class, Object.class);

		Executor stubExecutor = ( Executor ) java.lang.reflect.Proxy.newProxyInstance(
				Executor.class.getClassLoader(),
				new Class<?>[] { Executor.class },
				(proxy, method, args) -> 1);

		// 1. 关闭态直接放行且不计数
		PerfTelemetry.reset(false);
		TimingMetrics.reset(false);
		Object resOff = interceptor.intercept(new Invocation(stubExecutor, updateMethod, new Object[] { ms, new Object() }));
		Assertions.assertEquals(1, resOff);
		Assertions.assertEquals(0L, ((Map<String, Object>) PerfTelemetry.snapshot(5).get("sql")).get("count"));

		// 2. 开启态同时记录 PerfTelemetry 与 TimingMetrics.Stage.SQL
		PerfTelemetry.reset(true);
		TimingMetrics.reset(true);
		Object resOn = interceptor.intercept(new Invocation(stubExecutor, updateMethod, new Object[] { ms, new Object() }));
		Assertions.assertEquals(1, resOn);

		Map<String, Object> sql = (Map<String, Object>) PerfTelemetry.snapshot(5).get("sql");
		Assertions.assertEquals(1L, sql.get("count"));
		Assertions.assertEquals(0L, sql.get("errors"));
		long tmSqlCount = TimingMetrics.current().snapshot().rows().stream()
				.filter(r -> r.stage() == TimingMetrics.Stage.SQL && r.outcome() == TimingMetrics.Outcome.SUCCESS)
				.mapToLong(TimingMetrics.Row::count)
				.sum();
		Assertions.assertEquals(1L, tmSqlCount);
	}
}
