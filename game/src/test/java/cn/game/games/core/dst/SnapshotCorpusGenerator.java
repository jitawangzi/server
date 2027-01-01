package cn.game.games.core.dst;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;

import cn.game.core.base.RunMode;
import cn.game.core.base.ServerContext;
import cn.game.games.core.event.EventTypeEnum;
import cn.game.games.core.event.PlayerEvent;
import cn.game.games.core.guard.host.HostActorScopeAdapter;
import cn.game.games.core.guard.host.HostPersistenceAndFaultAdapter;
import cn.game.games.core.guard.host.HostProtocolAndViewAdapter;
import io.agentsop.zerobug.spi.ProtocolDispatchResult;
import cn.game.games.core.guard.stateful.PlayerStatefulContext;
import cn.game.games.core.guard.stateful.PlayerStatefulTestBase;
import cn.game.games.net.game.gm.acceptance.ConditionSatisfier;
import cn.game.games.net.game.gm.acceptance.InProcessAcceptanceKit;
import cn.game.games.net.game.helper.PlayerHelper;
import cn.game.games.net.game.helper.PlayerWriteGuard;
import cn.game.games.net.game.module.shop.ShopHandler;
import cn.game.protocol.generated.config.GlobalConst;
import cn.game.protocol.generated.config.RandomGivenConfig;
import cn.game.protocol.generated.config.ShopConfig;
import cn.game.protocol.generated.enume.Asset;
import cn.game.protocol.generated.enume.InitialUI;
import cn.game.protocol.generated.manager.RandomGivenManager;
import cn.game.protocol.generated.manager.ShopManager;
import cn.game.protocol.manual.OpType;
import cn.game.protocol.protobuf.PbProtocol;
import cn.game.protocol.protobuf.ShopMsg.ShopBoxOpenRequest_15000040;
import cn.game.protocol.protobuf.ShopMsg.ShopHeishiRefreshRequest_15000005;
import cn.game.util.CborSnappyUtil;
import cn.game.util.Config;

/**
 * 历史版本 CBOR+Snappy 二进制存档语料固化生成器。
 * 用于向 {@code game/src/test/resources/snapshots/} 生成或追加历史版本二进制样本与 {@code corpus-manifest.json}，
 * 供 {@link SnapshotCompatCorpusVerifier} 与 {@link ActorEvictionAndSnapshotCompatTest} 长期回归守护向后兼容。
 */
public final class SnapshotCorpusGenerator {

	private static final int SHOP_MODULE_ID = 0x15;
	private static final long GENERATOR_SANDBOX_BASE_ID = 900_000_079_000L;
	private static final long FIXED_BASE_CLOCK = LocalDateTime.of(2026, 7, 20, 10, 0, 0)
			.atZone(DeterministicSimClock.DEFAULT_ZONE_ID).toInstant().toEpochMilli() + 100L;

	private SnapshotCorpusGenerator() {
	}

	/**
	 * 生成并固化 v1 历史存档二进制语料集至指定目录（默认 {@code game/src/test/resources/snapshots}）。
	 *
	 * @param args 可选第 0 个参数为目标输出目录
	 * @throws Exception 生成异常
	 */
	@SuppressWarnings("unchecked")
	public static void main(String[] args) throws Exception {
		Path outDir = args != null && args.length > 0
				? Path.of(args[0])
				: Path.of("game/src/test/resources/snapshots");
		Files.createDirectories(outDir);

		if (Config.disableIosPayClientVersion == null) {
			Config.disableIosPayClientVersion = "";
		}
		System.setProperty(ServerContext.SERVER_RUN_MODE, RunMode.TEST.name());
		ServerContext.getInstance().setRunMode();
		PlayerStatefulTestBase.ensureStatefulRuntimeBootstrapped();
		InProcessAcceptanceKit.ensureHandlerRegistered(SHOP_MODULE_ID, ShopHandler::new);
		ensureValidBoxRandomConfig();

		int heishiShopId = findHeishiShopId();
		HostPersistenceAndFaultAdapter persistenceSpi = new HostPersistenceAndFaultAdapter();
		JSONArray manifestSnapshots = new JSONArray();

		// 1. v1_minimal_legacy_player.cbor.snappy：仅保留核心 3 个模块的精简旧版本快照（模拟新增模块前的历史存档）
		byte[] minimalBytes;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				GENERATOR_SANDBOX_BASE_ID + 1L, SHOP_MODULE_ID, 2026122981L, FIXED_BASE_CLOCK)) {
			initPlayer(ctx);
			ctx.runInMailbox(player -> PlayerHelper.addResources(player, Asset.gold.ID, 1_500, OpType.None));
			byte[] full = persistenceSpi.encodeSnapshot(GENERATOR_SANDBOX_BASE_ID + 1L);
			Object decoded = CborSnappyUtil.decompress(full, Object.class);
			if (decoded instanceof Map<?, ?> rawMap) {
				Map<Object, Object> subset = new LinkedHashMap<>();
				for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
					String keyStr = String.valueOf(entry.getKey());
					if (keyStr.endsWith(".PlayerModule")
							|| keyStr.endsWith(".CurrencyModule")
							|| keyStr.endsWith(".ShopModule")
							|| keyStr.endsWith(".ItemModule")) {
						subset.put(entry.getKey(), entry.getValue());
					}
				}
				if (subset.size() < 3) {
					throw new IllegalStateException("极简旧版语料未能匹配到至少 3 个真实核心 BasePlayerModule 子类: " + subset.keySet());
				}
				minimalBytes = CborSnappyUtil.compress(subset);
			} else {
				throw new IllegalStateException("快照根对象不是模块 Map");
			}
		}
		writeCorpusSample(
				outDir,
				manifestSnapshots,
				"v1_minimal_legacy_player.cbor.snappy",
				"v1.0-minimal-subset",
				"仅含核心基础模块的旧版存档子集，验证当前版本能为缺失新模块无损补齐默认值并通过不变量校验",
				minimalBytes,
				new JSONObject()
						.fluentPut("expectedMinGold", 1_500L)
						.fluentPut("expectedMinModuleCount", 3)
						.fluentPut("expectedRequiredModules", JSONArray.of("PlayerModule", "CurrencyModule", "ShopModule")));

		// 2. v1_shop_active_state.cbor.snappy：经真实协议触发黑市刷新与免费开箱后的商店活跃态快照
		byte[] shopActiveBytes;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				GENERATOR_SANDBOX_BASE_ID + 2L, SHOP_MODULE_ID, 2026122982L, FIXED_BASE_CLOCK)) {
			initPlayer(ctx);
			ctx.runInMailbox(player -> PlayerHelper.addResources(player, Asset.gold.ID, 5_000, OpType.None));
			HostActorScopeAdapter scopeAdapter = new HostActorScopeAdapter();
			HostProtocolAndViewAdapter<Integer> protoAdapter = new HostProtocolAndViewAdapter<>(
					ctx, scopeAdapter, (allInfo, ignored) -> allInfo.getHeishiFreshTimesCount());
			ProtocolDispatchResult refreshRes = protoAdapter.sendProtocol(
					GENERATOR_SANDBOX_BASE_ID + 2L,
					PbProtocol.ShopHeishiRefreshRequest_15000005,
					ShopHeishiRefreshRequest_15000005.newBuilder().setShopId(heishiShopId).build());
			if (refreshRes.errorCode() != 0) {
				throw new IllegalStateException("生成商店活跃语料刷新黑市失败 err=" + refreshRes.errorCode());
			}
			ProtocolDispatchResult boxRes = protoAdapter.sendProtocol(
					GENERATOR_SANDBOX_BASE_ID + 2L,
					PbProtocol.ShopBoxOpenRequest_15000040,
					ShopBoxOpenRequest_15000040.newBuilder().setWatchAds(true).build());
			if (boxRes.errorCode() != 0) {
				throw new IllegalStateException("生成商店活跃语料广告开箱失败 err=" + boxRes.errorCode());
			}
			shopActiveBytes = persistenceSpi.encodeSnapshot(GENERATOR_SANDBOX_BASE_ID + 2L);
		}
		writeCorpusSample(
				outDir,
				manifestSnapshots,
				"v1_shop_active_state.cbor.snappy",
				"v1.0-shop-active",
				"包含真实黑市刷新计数与广告开箱冷却计数的商店模块活跃态历史快照",
				shopActiveBytes,
				new JSONObject()
						.fluentPut("expectedHeishiShopId", heishiShopId)
						.fluentPut("expectedHeishiRefreshTimes", 1)
						.fluentPut("expectedFreeOpenBoxCount", 1)
						.fluentPut("expectedMinGold", 5_000L));

		// 3. v1_full_baseline_player.cbor.snappy：全模块初始化完成的标准基线玩家历史快照
		byte[] fullBaselineBytes;
		try (PlayerStatefulContext ctx = new PlayerStatefulContext(
				GENERATOR_SANDBOX_BASE_ID + 3L, SHOP_MODULE_ID, 2026122983L, FIXED_BASE_CLOCK)) {
			initPlayer(ctx);
			ctx.runInMailbox(player -> {
				PlayerHelper.addResources(player, Asset.gold.ID, 12_000, OpType.None);
				PlayerHelper.addResources(player, Asset.diamond.ID, 888, OpType.None);
			});
			fullBaselineBytes = persistenceSpi.encodeSnapshot(GENERATOR_SANDBOX_BASE_ID + 3L);
		}
		writeCorpusSample(
				outDir,
				manifestSnapshots,
				"v1_full_baseline_player.cbor.snappy",
				"v1.0-full-baseline",
				"完整初始化后的全模块基线玩家历史快照，用于守护全模块向后兼容反序列化",
				fullBaselineBytes,
				new JSONObject()
						.fluentPut("expectedFreeOpenBoxCount", 0)
						.fluentPut("expectedMinGold", 12_000L)
						.fluentPut("expectedMinDiamond", 888L)
						.fluentPut("expectedMinModuleCount", 10)
						.fluentPut("expectedRequiredModules", JSONArray.of("PlayerModule", "CurrencyModule", "ShopModule", "ItemModule")));

		JSONObject manifest = new JSONObject();
		manifest.put("schemaVersion", "1.0");
		manifest.put("description", "Wave 3 / S7 历史版本 CBOR+Snappy 存档二进制兼容回归语料清单");
		manifest.put("snapshots", manifestSnapshots);
		String prettyManifest = JSON.toJSONString(manifest, JSONWriter.Feature.PrettyFormat) + "\n";
		Files.writeString(outDir.resolve(SnapshotCompatCorpusVerifier.MANIFEST_FILE_NAME), prettyManifest, StandardCharsets.UTF_8);

		// 立刻用校验器自检刚生成的语料确保 100% 合法
		SnapshotCompatCorpusVerifier verifier = new SnapshotCompatCorpusVerifier(persistenceSpi);
		List<SnapshotCompatCorpusVerifier.VerifiedSnapshotEntry> verified = verifier.verifyCorpus(outDir, GENERATOR_SANDBOX_BASE_ID + 100L);
		if (verified.size() != 3) {
			throw new IllegalStateException("语料自检数量异常: " + verified.size());
		}
		// 显式退出避免后台守护线程池（如 Apollo 轮询）拖延进程退出
		System.exit(0);
	}

	private static void writeCorpusSample(
			Path outDir,
			JSONArray manifestSnapshots,
			String fileName,
			String schemaVersion,
			String description,
			byte[] bytes,
			JSONObject expectedSemantics) throws Exception {
		Files.write(outDir.resolve(fileName), bytes);
		JSONObject entry = new JSONObject();
		entry.put("file", fileName);
		entry.put("schemaVersion", schemaVersion);
		entry.put("description", description);
		entry.put("byteLength", bytes.length);
		entry.put("sha256", SnapshotCompatCorpusVerifier.sha256Hex(bytes));
		entry.put("expectedSemantics", expectedSemantics);
		manifestSnapshots.add(entry);
	}

	private static void initPlayer(PlayerStatefulContext ctx) {
		ctx.runInMailbox(player -> {
			ConditionSatisfier.satisfyAllFunctionsAndBaseLevel(player, 100, 14, 100);
			PlayerWriteGuard.run(player, () -> {
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Shop);
				player.fireAndHandleEvent(EventTypeEnum.FuncOpen, InitialUI.Passport);
				player.getShopModule().handleEvent(new PlayerEvent(EventTypeEnum.LoginFinish, player));
			});
		});
	}

	private static int findHeishiShopId() {
		for (ShopConfig cfg : ShopManager.instance().list()) {
			if (cfg != null && cfg.Type == 2) {
				return cfg.ID;
			}
		}
		throw new IllegalStateException("未找到 Type==2 黑市商店配置");
	}

	private static void ensureValidBoxRandomConfig() {
		int[][] current = GlobalConst.BoxRandomId;
		boolean valid = current != null && current.length > 0;
		if (valid) {
			for (int[] row : current) {
				if (row == null || row.length < 2 || RandomGivenManager.instance().getNullable(row[1]) == null) {
					valid = false;
					break;
				}
			}
		}
		if (!valid) {
			Collection<RandomGivenConfig> all = RandomGivenManager.instance().list();
			RandomGivenConfig fallback = all.stream().findFirst()
					.orElseThrow(() -> new IllegalStateException("RandomGivenManager 配表为空"));
			GlobalConst.BoxRandomId = new int[][] { { 0, fallback.ID } };
		}
	}
}
