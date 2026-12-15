package cn.game.util.perf;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * {@link PerfTelemetry} 有界窗口统计、高基数 Key 归一化与无锁去重单测。
 *
 * @author shuyongqiang
 */
class PerfTelemetryTest {

	@AfterEach
	void tearDown() {
		PerfTelemetry.reset(false);
	}

	@Test
	void disabledWindowRecordsNothingAndResetIsolatesWindows() {
		PerfTelemetry.reset(false);
		PerfTelemetry.recordSql("PlayerDataMapper.selectByPrimaryKey", "SELECT", 5_000_000L, true);
		Map<String, Object> snapOff = PerfTelemetry.snapshot(10);
		Assertions.assertEquals(false, snapOff.get("enabled"));
		Assertions.assertEquals(0L, ((Map<?, ?>) snapOff.get("sql")).get("count"));

		PerfTelemetry.reset(true);
		PerfTelemetry.recordSql("PlayerDataMapper.selectByPrimaryKey", "SELECT", 12_000_000L, true);
		PerfTelemetry.recordSql("PlayerDataMapper.updateByPrimaryKey", "UPDATE", 2_000_000L, false);

		@SuppressWarnings("unchecked")
		Map<String, Object> sql = (Map<String, Object>) PerfTelemetry.snapshot(10).get("sql");
		Assertions.assertEquals(2L, sql.get("count"));
		Assertions.assertEquals(1L, sql.get("errors"));
		Assertions.assertEquals(1L, sql.get("over10ms"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void highCardinalityKeysAreNormalizedAndBounded() {
		Assertions.assertEquals("PLAYER_DATA:*", PerfTelemetry.normalizeKeyPrefix("PLAYER_DATA:1210001"));
		Assertions.assertEquals("GUILD_*_INFO:*", PerfTelemetry.normalizeKeyPrefix("GUILD_998877_INFO:42"));

		PerfTelemetry.reset(true);
		for (int i = 0; i < 200; i++) {
			PerfTelemetry.recordSql("Mapper_" + i + ".query", "SELECT", 100_000L, true);
		}
		Map<String, Object> sql = (Map<String, Object>) PerfTelemetry.snapshot(50).get("sql");
		Assertions.assertEquals(200L, sql.get("count"));
		List<Map<String, Object>> top = (List<Map<String, Object>>) sql.get("topItems");
		Assertions.assertTrue(top.size() <= 50);
	}

	@Test
	@SuppressWarnings("unchecked")
	void observedRedisFutureIsNotDoubleCountedByDirectStageFallback() {
		PerfTelemetry.reset(true);
		CompletableFuture<String> cf = new CompletableFuture<>();
		PerfTelemetry.observeRedisFuture("GET", "PLAYER:1210001", cf);
		PerfTelemetry.observeDirectRedisStageIfUnseen(cf);
		cf.complete("ok");

		Map<String, Object> redis = (Map<String, Object>) PerfTelemetry.snapshot(10).get("redis");
		Assertions.assertEquals(1L, redis.get("count"));
		List<Map<String, Object>> top = (List<Map<String, Object>>) redis.get("topItems");
		Assertions.assertEquals("GET:PLAYER:*", top.get(0).get("key"));
	}
}
