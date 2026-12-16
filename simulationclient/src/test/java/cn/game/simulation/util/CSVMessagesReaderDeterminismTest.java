package cn.game.simulation.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.game.simulation.client.ServerTestContext;
import cn.game.simulation.util.CSVMessagesReader.CSVMessage;

/**
 * 每机器人独立随机源协议抽取确定性回归测试（防多机器人异步抖动导致协议比例漂移）
 *
 * @author shuyongqiang
 */
public class CSVMessagesReaderDeterminismTest {

	@TempDir
	Path tempDir;

	@AfterEach
	public void tearDown() {
		CSVMessagesReader.clear();
	}

	@Test
	public void perBotRandomProducesIdenticalSequenceRegardlessOfInterleaving() throws Exception {
		Path csv = tempDir.resolve("messages.csv");
		String content = String.join("\n",
				"序号,协议名,协议号,模块,功能组,组顺序,权重,描述",
				"1,PlayerHeartbeatRequest_01000005,0x01000005,player,1,1,30,100",
				"2,GuildListRequest_40000001,0x40000001,guild,2,1,50,80",
				"3,GuildInfoRequest_40000021,0x40000021,guild,2,2,0,50",
				"4,ShopListRequest_15000001,0x15000001,shop,3,1,20,0"
		) + "\n";
		Files.writeString(csv, content, StandardCharsets.UTF_8);
		CSVMessagesReader.read(csv.toString());

		long baseSeed = 20261217L;
		int botA = 90000001;
		int botB = 90000002;

		// Run 1：先让 botA 连续抽 40 步，再让 botB 抽 40 步
		List<String> botASolo = sampleSequence(new Random(ServerTestContext.mixBotSeed(baseSeed, botA)), 40);
		List<String> botBSolo = sampleSequence(new Random(ServerTestContext.mixBotSeed(baseSeed, botB)), 40);

		// Run 2：模拟异步网络回包乱序交错（botB 抽 3 步、botA 抽 1 步交替推进）
		Random rngA = new Random(ServerTestContext.mixBotSeed(baseSeed, botA));
		Random rngB = new Random(ServerTestContext.mixBotSeed(baseSeed, botB));
		int[] stateA = new int[] { 0, 0 };
		int[] stateB = new int[] { 0, 0 };
		List<String> botAInterleaved = new ArrayList<>();
		List<String> botBInterleaved = new ArrayList<>();

		while (botAInterleaved.size() < 40 || botBInterleaved.size() < 40) {
			for (int k = 0; k < 3 && botBInterleaved.size() < 40; k++) {
				botBInterleaved.add(nextPickedMessage(stateB, rngB));
			}
			if (botAInterleaved.size() < 40) {
				botAInterleaved.add(nextPickedMessage(stateA, rngA));
			}
		}

		assertEquals(botASolo, botAInterleaved, "BotA 协议序列不应受其他机器人交错快慢影响");
		assertEquals(botBSolo, botBInterleaved, "BotB 协议序列不应受其他机器人交错快慢影响");
	}

	private static List<String> sampleSequence(Random rng, int count) {
		int[] state = new int[] { 0, 0 };
		List<String> out = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			out.add(nextPickedMessage(state, rng));
		}
		return out;
	}

	private static String nextPickedMessage(int[] state, Random rng) {
		for (int guard = 0; guard < 64; guard++) {
			CSVMessage msg = CSVMessagesReader.randomGroupMessage(state[0], state[1], rng);
			if (msg == null) {
				state[0] = 0;
				state[1] = 0;
				continue;
			}
			state[0] = msg.group;
			state[1]++;
			return msg.msgName;
		}
		throw new IllegalStateException("Failed to pick message");
	}
}
