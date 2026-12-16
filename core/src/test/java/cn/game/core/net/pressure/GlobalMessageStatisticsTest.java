package cn.game.core.net.pressure;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Collections;

import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import cn.game.core.net.client.AbstractNetClient;
import cn.game.core.net.protocol.IProtocol;

/**
 * GlobalMessageStatistics 稳态窗口隔离与单调纳秒过期清理回归测试
 *
 * @author shuyongqiang
 */
public class GlobalMessageStatisticsTest {

	private static class DummyClient extends AbstractNetClient {
		@Override
		public void sendProtocol(Object message) {
		}

		@Override
		public void sendProtocol(Object message, int errorCode) {
		}

		@Override
		public void close() {
		}

		@Override
		public boolean beginProtocolSubmission(IProtocol<?> protocol) {
			return true;
		}

		@Override
		public void endProtocolSubmission(IProtocol<?> protocol) {
		}

		@Override
		public void rejectProtocol(IProtocol<?> protocol, int errorCode) {
		}
	}

	@BeforeEach
	public void setUp() {
		GlobalMessageStatistics.getInstance().reset();
	}

	@AfterEach
	public void tearDown() {
		GlobalMessageStatistics.getInstance().reset();
	}

	@Test
	public void excludesPreWarmupPacketsAndRetainsFreshNanoWindows() {
		GlobalMessageStatistics stats = GlobalMessageStatistics.getInstance();
		// 模拟刚开机不到 1 分钟的 Linux 压测机（System.nanoTime 远小于 System.currentTimeMillis）
		long bootNano = 10_000_000_000L; // 10s
		long steadyCutoff = bootNano + 15_000_000_000L; // 预热 15s -> 25s 起进入稳态
		stats.setSteadyStartNano(steadyCutoff);

		DummyClient client = new DummyClient();
		// 序号 1、2 为预热期内登录与首包（应被排除）
		client.sendMessages.put(1, Pair.of("PlayerLoginRequest_01000001", bootNano + 1_000_000_000L));
		client.recvMessages.put(1, Pair.of("PlayerLoginResponse_01000002", bootNano + 1_200_000_000L));
		client.sendMessages.put(2, Pair.of("GuildListRequest_40000001", steadyCutoff - 1_000_000L));
		client.recvMessages.put(2, Pair.of("GuildListResponse_40000002", steadyCutoff + 2_000_000L));

		// 序号 3、4 为稳态窗口内消息（应被统计，且不应被 cleanExpiredData 误删）
		client.sendMessages.put(3, Pair.of("GuildListRequest_40000001", steadyCutoff));
		client.recvMessages.put(3, Pair.of("GuildListResponse_40000002", steadyCutoff + 5_000_000L));
		client.sendMessages.put(4, Pair.of("GuildListRequest_40000001", steadyCutoff + 10_000_000_000L));
		// 模拟序号 4 尚未收到响应
		stats.mergeClientData(Collections.singletonList(client), steadyCutoff + 20_000_000_000L);

		assertEquals(2L, stats.getWarmupExcludedCount(), "预热期内 2 条请求应被排除并计数");
		assertEquals(2L, stats.getSteadyRequestCount(), "稳态窗口内应记录 2 条请求");
		assertEquals(1L, stats.getSteadyResponseCount(), "稳态窗口内应记录 1 条已完成响应");
	}
}
